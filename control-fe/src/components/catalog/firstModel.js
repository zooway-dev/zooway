import { tr } from '../../i18n/index.js'
import { guideProtocols } from '../../utils/firstSteps.js'
import { containsModelSecret, formatCredentialSummary } from '../../utils/format.js'
import { importReport } from './importReport.js'
import {
  chatEndpoint, matchesImport, outboundModel, safeId, searchCatalog, suggestedId, validating,
} from './quickConnect.js'

export function validProviderAddress(value) {
  if (!value || value.length > 2048 || value.includes('?') || value.includes('#') || containsModelSecret(value)) return false
  try {
    const address = new URL(value)
    return ['https:', 'http:'].includes(address.protocol) && !address.username && !address.password
  } catch { return false }
}

// Explicit credentials take precedence. An unreadable probe must never invite an accidental override.
export function credentialState(provider, presets) {
  if (!provider) return 'missing'
  const mode = formatCredentialSummary(provider).mode
  if (mode === 'managed' || mode === 'anonymous') return 'configured'
  if (mode === 'env') return 'reference'
  if (!presets) return 'unknown'
  // A factory ID does not authorize sending a deployment key to a replacement destination.
  if (provider.baseUrl && Object.hasOwn(presets, provider.id)) return 'address'
  return presets[provider.id]?.configured === true ? 'preset' : 'missing'
}

function changed() {
  return new Error(tr('接入配置已变化，请刷新后再试。'))
}

// Normalization can map different names to one ID. Only disambiguate unrelated rows:
// the same model/route appearing after a lost write response needs a fresh read.
async function nextUnusedId(api, kind, base, sameTarget, current) {
  const rows = await searchCatalog(api, kind, base, current)
  if (!current()) return
  if (rows.some(sameTarget)) throw changed()
  const used = new Set(rows.map(row => row.id))
  for (let n = 1; n < 100; n++) {
    const id = n === 1 ? base : base + '-' + n
    if (!used.has(id)) return id
  }
  throw new Error(tr('同名配置过多，请在模型接入中手动选择或新增线路。'))
}

// A new model needs a vendor. Keep unrecognized upstream names separate from the official catalog.
async function resolveModel(api, providerId, upstream, current) {
  const rows = await searchCatalog(api, 'models', upstream, current)
  if (!current()) return
  const exact = rows.filter(row => row.id === upstream || row.modelCode === upstream)
  const matches = exact.filter(row => row.category === 'chat')
  if (matches.length === 1) return matches[0].id
  if (exact.length) throw new Error(tr('无法确定唯一的对话型号，请核对供应商给出的型号。'))
  const vendorId = 'site-custom'
  const vendor = await api.catalogDetail('vendors', vendorId)
  if (!current()) return
  if (!vendor) await api.saveCatalog('vendors', vendorId, { name: tr('自定义型号') }, { createOnly: true })
  if (!current()) return
  const id = await nextUnusedId(api, 'models', 'custom-' + suggestedId(providerId, upstream),
    row => row.modelCode === upstream, current)
  if (!current()) return
  await api.saveCatalog('models', id, {
    vendorId, displayName: upstream, category: 'chat', modelCode: upstream,
    inputModalities: ['text'], outputModalities: ['text'],
  }, { createOnly: true })
  return id
}

function sameProvider(before, after) {
  return ['id', 'baseUrl', 'credentialMode', 'credentialMask', 'apiKeyEnv'].every(key => before[key] === after?.[key])
}

async function importRoute(api, provider, upstreamModel, current) {
  const providerId = provider.id
  const modelId = await resolveModel(api, providerId, upstreamModel, current)
  if (!current()) return
  const id = await nextUnusedId(api, 'endpoints', suggestedId(providerId, upstreamModel),
    row => row.providerId === providerId && chatEndpoint(row) && outboundModel(row) === upstreamModel, current)
  if (!current()) return
  const saved = await api.catalogDetail('providers', providerId)
  if (!sameProvider(provider, saved) || saved.catalogRevision == null) throw changed()
  const protocols = [providerId === 'google-vertex' ? 'google-gemini' : 'openai-chat']
  const item = { kind: 'endpoint', id,
    config: { providerId, modelId, upstreamModel, protocols, enabled: true } }
  for (const dryRun of [true, false]) {
    if (!current()) return
    const report = await api.importChannels({ dryRun, items: [item], expectedRevision: saved.catalogRevision })
    const result = importReport(dryRun, [item], report)
    if (result.state !== (dryRun ? 'prechecked' : 'applied')) throw changed()
  }
  return item
}

// Never silently try another credential, inactive route or similarly named model. Only a previously
// selected provider and one approved native text endpoint can reach the billable request.
export async function prepareTrial(api, { provider, endpoints }, upstream, current) {
  if (!safeId(upstream) || !current()) return
  const lines = endpoints.filter(row => row.providerId === provider.id && chatEndpoint(row) && outboundModel(row) === upstream)
  if (lines.length > 1) throw new Error(tr('此型号有多条线路，请在模型接入中明确选择一条线路。'))
  const line = lines[0]
  if (line && !line.enabled) throw new Error(tr('此型号的线路已停用，请选择其他型号。'))
  const item = line ? null : await importRoute(api, provider, upstream, current)
  if (!current()) return
  // A successful import survives a later read timeout. A manual retry must not submit another import.
  if (item) endpoints.push({ id: item.id, ...item.config })
  const id = line?.id ?? item.id
  let endpoint = await api.catalogDetail('endpoints', id)
  if (!current()) return
  if (validating(endpoint)) {
    // Do not wait for a periodic refresh or replay the import. The sync only asks Protocol
    // to validate the catalog. A fresh detail still has to pass every check below.
    if (endpoint.id !== id || endpoint.providerId !== provider.id || endpoint.catalogRevision == null) throw changed()
    const synced = await api.syncTrialEndpoint(id, endpoint.catalogRevision)
    if (!current()) return
    if (synced !== true) throw changed()
    endpoint = await api.catalogDetail('endpoints', id)
  }
  if (!current()) return
  if (!endpoint?.enabled || endpoint.id !== id || endpoint.providerId !== provider.id || endpoint.catalogRevision == null ||
      (item && !matchesImport(endpoint, item)) || (line && line.modelId !== endpoint.modelId)) throw changed()
  const model = endpoint.upstreamModel || endpoint.providerEndpointId ? null : await api.catalogDetail('models', endpoint.modelId)
  if (!current()) return
  if (outboundModel(endpoint, model) !== upstream) throw changed()
  const source = formatCredentialSummary(endpoint, true).mode
  if (source !== 'inherit' && !(source === 'env' && provider.apiKeyEnv && provider.apiKeyEnv === endpoint.apiKeyEnv)) {
    throw new Error(tr('这条线路使用独立密钥，请在模型接入中核对后再试。'))
  }
  if (validating(endpoint)) throw new Error(tr('接入已保存，线路仍在校验。请稍后再试。'))
  if (endpoint.validationStatus !== 'passed' ||
      !guideProtocols.some(api => endpoint.protocols?.includes(api) && endpoint.approvedProtocols?.includes(api))) {
    throw new Error(tr('这条线路暂不能试用，请检查密钥和型号，或选择其他对话模型。'))
  }
  const saved = await api.catalogDetail('providers', provider.id)
  if (!sameProvider(provider, saved) || saved.catalogRevision !== endpoint.catalogRevision) throw changed()
  return endpoint
}
