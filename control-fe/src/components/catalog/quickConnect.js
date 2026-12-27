import { guideProtocols } from '../../utils/firstSteps.js'
import { containsModelSecret, sanitizeCatalogIdSegment } from '../../utils/format.js'

// The same provider or model can occur on several pages. A missing page cannot
// justify creating a second endpoint or omitting a route from the preview.
export async function searchCatalog(api, kind, q, current) {
  const rows = []
  for (let page = 1; current(); page++) {
    const result = await api.listCatalog(kind, { q, page, size: 200 })
    if (!Array.isArray(result?.items) || !Number.isInteger(result.total) || result.total < 0) throw new Error()
    rows.push(...result.items)
    if (rows.length === result.total) return rows
    if (!result.items.length || rows.length > result.total) throw new Error()
  }
  return []
}

export function safeId(value) {
  return typeof value === 'string' && value.trim() !== '' && value.length <= 256 && !containsModelSecret(value)
}

export function chatEndpoint(row) {
  return guideProtocols.some(protocol => row.protocols?.includes(protocol))
}

export function outboundModel(endpoint, model) {
  return endpoint.providerEndpointId || endpoint.upstreamModel || model?.modelCode || endpoint.modelId
}

export async function readProviderConnection(api, id, current) {
  const [provider, rows] = await Promise.all([
    api.catalogDetail('providers', id), searchCatalog(api, 'endpoints', id, current),
  ])
  if (!current()) return
  if (!provider || provider.id !== id) throw new Error()
  const endpoints = rows.filter(row => row.providerId === id)
  // A blank upstream_model inherits model_code. Resolve these rows in one read.
  if (endpoints.some(row => chatEndpoint(row) && !row.providerEndpointId && !row.upstreamModel)) {
    const models = await searchCatalog(api, 'models', '', current)
    if (!current()) return
    const codes = new Map(models.map(row => [row.id, row.modelCode]))
    endpoints.forEach((line, index) => {
      if (!line.providerEndpointId && !line.upstreamModel) endpoints[index] = { ...line, upstreamModel: codes.get(line.modelId) }
    })
  }
  return { provider, endpoints }
}

export function validating(endpoint) {
  return endpoint?.enabled && ['pending', 'rechecking'].includes(endpoint.validationStatus)
}

// Only poll the read-only detail. Never replay a credential write, import or model request.
export async function readEndpoint(api, id, current) {
  let endpoint = await api.catalogDetail('endpoints', id)
  for (let retry = 0; retry < 5 && current() && validating(endpoint); retry++) {
    await new Promise(resolve => window.setTimeout(resolve, 1000))
    if (!current()) return
    endpoint = await api.catalogDetail('endpoints', id)
  }
  return endpoint
}

// The picker groups by what Protocol sends upstream, not the local endpoint ID.
// A deployment may have several credentials/routes for the same upstream ID.
export function upstreamChoices(endpoints, discovered) {
  const choices = new Map()
  for (const endpoint of endpoints) {
    if (!chatEndpoint(endpoint)) continue
    const id = outboundModel(endpoint)
    if (!safeId(id)) continue
    if (!choices.has(id)) choices.set(id, { id, lines: [] })
    choices.get(id).lines.push(endpoint)
  }
  for (const id of discovered || []) {
    if (safeId(id) && !choices.has(id)) choices.set(id, { id, lines: [] })
  }
  return [...choices.values()]
}

// Only the plain chat protocols supported by the delivery/probe flow. Native
// protocols on *existing* endpoints always come from the endpoint itself.
export function chatProtocols(providerId) {
  if (providerId === 'google-vertex') return ['google-gemini', 'anthropic-messages']
  if (providerId === 'amazon-bedrock') return ['openai-chat']
  if (['deepseek-official', 'kimi-official', 'openrouter', 'volcengine-ark-beijing', 'bailian-beijing'].includes(providerId)
      || providerId.startsWith('bailian.')) return ['openai-chat', 'openai-responses', 'anthropic-messages']
  return guideProtocols
}

export function suggestedProtocols(providerId, model, endpoints) {
  const choices = chatProtocols(providerId)
  const known = endpoints.filter(ep => ep.providerId === providerId && ep.modelId === model?.id &&
    ep.enabled && ep.validationStatus === 'passed' && chatEndpoint(ep))
  const shared = known.length ? choices.filter(api => known.every(ep => ep.protocols.includes(api))) : []
  if (shared.length) return shared
  if (providerId === 'google-vertex') {
    const code = model?.modelCode || model?.id || ''
    return [model?.vendorId === 'anthropic' || code.startsWith('claude-') ? 'anthropic-messages' : 'google-gemini']
  }
  if (providerId === 'deepseek-official' && model?.vendorId === 'deepseek' ||
      providerId === 'kimi-official' && model?.vendorId === 'moonshot') return choices
  return ['openai-chat']
}

// An upstream alias can match a different model's code. Keep both candidates
// until the operator picks one, even when one ID looks like an exact match.
export async function matchingModels(api, endpoints, upstream, current) {
  const matches = await searchCatalog(api, 'models', upstream, current)
  const ids = new Set(matches.filter(row => row.category === 'chat' && (row.id === upstream || row.modelCode === upstream))
    .map(row => row.id))
  for (const row of endpoints) {
    if (chatEndpoint(row) && outboundModel(row) === upstream) ids.add(row.modelId)
  }
  return [...ids]
}

// A publication can route Chat and Messages to different endpoints. Group
// identical orders, but never imply the same failover path for every protocol.
export function routePreview(publications, endpoints, modelId, protocols) {
  const lines = new Map(endpoints.filter(row => row.modelId === modelId).map(row => [row.id, row]))
  const result = []
  for (const row of publications) {
    if (row.modelId !== modelId && !(row.allowMixedModels && row.endpoints.some(link => link.modelId === modelId))) continue
    const linked = new Set(row.endpoints.map(link => link.endpointId))
    const rules = row.apiEndpoints || {}
    const orders = new Map()
    for (const protocol of protocols) {
      const ids = Object.keys(rules).length ? rules[protocol] || [] : [...linked]
      const order = ids.filter(id => linked.has(id) && (row.allowMixedModels && rules[protocol] ||
        lines.get(id)?.protocols?.includes(protocol) || lines.get(id)?.protocolConversions?.[protocol]))
      if (!order.some(id => lines.has(id))) continue
      const key = JSON.stringify(order)
      if (!orders.has(key)) orders.set(key, { name: row.publicModel, active: row.active === true, order, protocols: [] })
      orders.get(key).protocols.push(protocol)
    }
    result.push(...orders.values())
  }
  return result
}

export function suggestedId(providerId, upstream) {
  return (sanitizeCatalogIdSegment(providerId) + '-' + sanitizeCatalogIdSegment(upstream)).slice(0, 240)
}

export function matchesImport(row, item) {
  const config = item.config
  const expected = new Set(config.protocols)
  return row?.id === item.id && row.providerId === config.providerId && row.modelId === config.modelId &&
    row.upstreamModel === config.upstreamModel && !row.providerEndpointId && row.enabled === true &&
    row.credentialMode === 'inherit' && !Object.keys(row.protocolConversions || {}).length &&
    expected.size > 0 && row.protocols?.length === expected.size && [...expected].every(api => row.protocols.includes(api))
}
