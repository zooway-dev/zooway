<script setup>
import { locale, tr } from '../../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { AlertTriangle, ArrowDown, ArrowUp, ChevronLeft, Compass, KeyRound, Plus, Trash2, X } from 'lucide-vue-next'
import CatalogPicker from './CatalogPicker.vue'
import { adminSession, controlApi, hasPerm } from '../../api/client.js'
import { bailianLocation, bailianOrigin, bailianRegions, selectBailianRegion } from '../../utils/bailian.js'
import { buildCredentialPatch, formatCredentialSummary, formatDateInput, isEpochDate } from '../../utils/format.js'
import { allProtocols, catalogEntityNames, guestPriceHintMap, modelBadges, modelBadgesFor, toggleArrayItem } from './catalogOptions.js'

const { data, loadAll } = defineProps({ data: Object, loadAll: Function })
const emit = defineEmits(['toast', 'discover'])

const allModalities = ['text', 'image', 'audio', 'video']
const allCapabilities = ['streaming', 'tool-calling', 'reasoning', 'vision', 'prompt-caching', 'batch', 'async-task', 'realtime-websocket']

const editorDialog = ref(null)
const editorBody = ref(null)
const editorKind = ref('publications')
const editorIsNew = ref(true)
const editorError = ref('')
const saving = ref(false)
const canManage = computed(() => hasPerm('catalog'))
const editorTitle = computed(() => {
  const name = catalogEntityNames[editorKind.value]
  if (!canManage.value) return tr('查看{0}', name)
  return editorIsNew.value ? tr('新增{0}', name) : tr('编辑{0}', name)
})
let revision = 0
let disposed = false
const prevModelReleaseDate = ref('')
const choices = { publications: ['models', 'endpoints'], endpoints: ['providers', 'models'], models: ['vendors'] }
// The dependency paths are acyclic. Each form can stay in memory while a child
// is open, so there is no need to copy (or persist) drafts containing credentials.
const parents = ref([])
const importTarget = ref(null)
const parentKind = computed(() => parents.value.at(-1)?.kind)

const knownValidationProfiles = [
  'openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini',
  'deepseek-chat', 'bailian-chat', 'bailian-responses', 'bailian-messages',
  'ark-chat', 'ark-responses', 'ark-messages', 'ark-kimi-chat', 'ark-system-one',
  'kimi-chat', 'kimi-responses', 'kimi-messages',
]

// Structured form states per entity kind
const pubForm = reactive({
  publicModel: '', modelId: '', active: true, guestVisible: true, guestPriceMode: 'MIN',
  groupIdsText: '', contractTagsText: '', endpoints: [], requestProfilesRows: [], apiEndpointsRows: [],
})
const epForm = reactive({
  id: '', providerId: '', modelId: '', upstreamModel: '', providerEndpointId: '',
  protocols: [], enabled: true, profile: '', apiKeyEnv: '', requestStreamUsage: 'default',
  credAction: 'keep', managedApiKey: '', currentCredentialMode: 'inherit', currentCredentialMask: '', currentCredentialKeyVersion: '',
  requestProfilesRows: [],
  protocolConversions: [], // [{ inboundProtocol, outboundProtocol }]
  capabilitySupportText: '',
  batchTimeoutReleaseConcurrency: false,
})
const modelForm = reactive({
  id: '', vendorId: '', displayName: '', modelCode: '', category: 'chat', version: '',
  description: '', contextWindow: '', maxOutputTokens: '', inputModalities: ['text'],
  outputModalities: ['text'], capabilities: ['streaming'], releaseDate: '', releaseMonth: '',
  lifecycle: 'active', tagsText: '', documentationUrl: '', license: '',
})
const modelTags = computed(() => {
  const values = modelForm.tagsText.replaceAll('，', ',').split(',').map(tag => tag.trim().toLowerCase())
  return [...new Set(values.filter(Boolean))]
})
const selectedBadges = computed(() => modelBadgesFor(modelTags.value))

function toggleModelBadge(badge) {
  const next = selectedBadges.value.includes(badge)
    ? modelTags.value.filter(tag => tag !== badge.tag && tag !== badge.alias)
    : [...modelTags.value, badge.tag]
  modelForm.tagsText = next.join(', ')
}

// 对比回填后的表单，只改标签时不把生命周期等字段的界面默认值写回目录。
let initialModelFields
function modelFieldsSnapshot() {
  const { tagsText, ...fields } = modelForm
  return JSON.stringify(fields)
}

const modelLimitWarning = computed(() => {
  if (editorKind.value !== 'models' || modelForm.category !== 'chat') return ''
  const missing = []
  if (!(Number(modelForm.contextWindow) > 0)) missing.push(tr('上下文窗口'))
  if (!(Number(modelForm.maxOutputTokens) > 0)) missing.push(tr('最大输出 Token'))
  return missing.length ? tr('尚未填写{0}，启用预付费时可能导致预授权失败。', missing.join(tr('和'))) : ''
})
const provForm = reactive({
  id: '', name: '', baseUrl: '', apiKeyEnv: '', description: '',
  region: null, workspace: '', suggestedName: '',
  credAction: 'keep', managedApiKey: '', currentCredentialMode: 'none', currentCredentialMask: '', currentCredentialKeyVersion: '',
})
const regionAddress = computed(() => {
  if (!provForm.region) return ''
  try { return bailianOrigin(provForm.region, provForm.workspace) } catch { return '' }
})
const vendForm = reactive({ id: '', name: '', description: '', logoUrl: '' })

const matchingEndpoints = computed(() => (data.endpoints || []).filter(e => e.modelId === pubForm.modelId))
const usedEndpointIds = computed(() => new Set(pubForm.endpoints.map(row => row.endpointId)))
const unusedEndpoints = computed(() => endpointOptions())
function endpointOptions(currentId) {
  return matchingEndpoints.value.filter(e => e.id === currentId || !usedEndpointIds.value.has(e.id))
}
const routeProtocols = allProtocols.filter(api => api !== 'bedrock-converse')
const routesByModel = new Map()

function routeChoices(api) {
  return matchingEndpoints.value.filter(ep => usedEndpointIds.value.has(ep.id)
    && (!ep.protocols || ep.protocols.includes(api)
      || conversionsToRows(ep.protocolConversions).some(c => c.inboundProtocol === api)))
}

function addRoute() {
  const api = routeProtocols.find(pr => !pubForm.apiEndpointsRows.some(r => r.api === pr))
  if (api) pubForm.apiEndpointsRows.push({ api, endpointIds: [] })
}

function publicationRoutes() {
  const routes = {}
  for (const { api, endpointIds } of pubForm.apiEndpointsRows) {
    if (Object.hasOwn(routes, api)) throw new Error(tr('请合并重复的 {0} 路由。', api))
    const available = new Set(routeChoices(api).map(e => e.id))
    const invalid = endpointIds.filter(id => !available.has(id))
    if (invalid.length) throw new Error(tr('请检查 {0} 路由中的无效接入点：{1}', api, invalid.join(', ')))
    routes[api] = [...endpointIds]
  }
  return routes
}

function selectModel(id) {
  if (pubForm.modelId === id) return
  // Both the ordered candidates and protocol overrides refer to one model.
  // Switching back during this edit restores the exact draft, including quote flags.
  routesByModel.set(pubForm.modelId, { endpoints: pubForm.endpoints, apiEndpointsRows: pubForm.apiEndpointsRows })
  const draft = routesByModel.get(id)
  pubForm.modelId = id
  pubForm.endpoints = draft?.endpoints || []
  pubForm.apiEndpointsRows = draft?.apiEndpointsRows || []
}

// Refresh choice labels only. Editing and saving always use the original fields.
watch(locale, () => {
  if (editorDialog.value?.open) loadEditorChoices(editorKind.value, parents.value)
})

async function loadEditorChoices(kind, ancestors = []) {
  if (saving.value) return false
  const current = ++revision
  try {
    const keys = [...new Set([kind, ...ancestors.map(p => p.kind)].flatMap(k => choices[k] || []))]
    const lists = await Promise.all(keys.map(key => controlApi.listCatalog(key)))
    if (current !== revision) return false
    keys.forEach((key, i) => { data[key] = lists[i] })
    return true
  } catch (e) {
    if (current === revision) emit('toast', e.message, 'danger')
    return false
  }
}

function mapToRows(obj) {
  return Object.entries(obj || {}).map(([key, value]) => ({ key, value: String(value) }))
}

function rowsToMap(rows) {
  const out = {}
  for (const r of rows) {
    if (r.key.trim() && r.value.trim()) out[r.key.trim()] = r.value.trim()
  }
  return out
}

function conversionsToRows(raw) {
  if (!raw) return []
  if (Array.isArray(raw)) {
    return raw.map(c => ({ inboundProtocol: c.inboundProtocol || '', outboundProtocol: c.outboundProtocol || '' }))
  }
  if (typeof raw === 'object') {
    return Object.entries(raw).map(([inboundProtocol, outboundProtocol]) => ({
      inboundProtocol,
      outboundProtocol: String(outboundProtocol || ''),
    }))
  }
  return []
}

function rowsToConversions(rows) {
  const out = {}
  for (const c of rows || []) {
    const src = String(c.inboundProtocol || '').trim()
    const dst = String(c.outboundProtocol || '').trim()
    if (src && dst) out[src] = dst
  }
  return out
}

function clearManagedSecretInputs(kind) {
  if (!kind || kind === 'endpoints') epForm.managedApiKey = ''
  if (!kind || kind === 'providers') provForm.managedApiKey = ''
}

function closeEditor() {
  if (!saving.value) finishEditor()
}

function finishEditor() {
  revision++
  const parent = parents.value.pop()
  if (parent) {
    const child = editorKind.value
    clearManagedSecretInputs(child)
    editorKind.value = parent.kind
    editorIsNew.value = parent.isNew
    editorError.value = parent.error
    nextTick(() => {
      if (!editorBody.value) return
      editorBody.value.scrollTop = parent.scroll
      const target = parent.route ? 'route-' + pubForm.apiEndpointsRows.indexOf(parent.route) : child
      editorBody.value.querySelector(`[data-create="${target}"]`)?.focus({ preventScroll: true })
    })
    return
  }
  routesByModel.clear()
  clearManagedSecretInputs()
  editorDialog.value?.close()
  importTarget.value?.trigger?.focus({ preventScroll: true })
  importTarget.value = null
}

function discoverProviderModels() {
  const provider = { id: provForm.id, name: provForm.name }
  closeEditor()
  emit('discover', provider)
}

function createRelated(kind, route) {
  if (!choices[editorKind.value]?.includes(kind)) return
  if (editorKind.value === 'endpoints' && (!editorIsNew.value || (parentKind.value && kind === 'models'))) return
  if (kind === 'endpoints' && !pubForm.modelId) return
  return openCreate(kind, true, undefined, route)
}

async function openCreate(kind, related = false, accept, route) {
  if (!Object.hasOwn(catalogEntityNames, kind) || !hasPerm('catalog')) return
  const trigger = accept && globalThis.document?.activeElement
  if (!await loadEditorChoices(kind) || !hasPerm('catalog')) return
  if (accept && trigger && !trigger.isConnected) return
  if (!related) importTarget.value = accept ? { accept, trigger } : null
  if (related) {
    parents.value.push({
      kind: editorKind.value, isNew: editorIsNew.value, route,
      error: editorError.value, scroll: editorBody.value?.scrollTop || 0,
    })
  }
  editorKind.value = kind
  editorIsNew.value = true
  editorError.value = ''
  if (kind === 'publications') {
    routesByModel.clear()
    pubForm.publicModel = ''
    pubForm.modelId = data.models[0]?.id || ''
    pubForm.active = true
    pubForm.guestVisible = true
    pubForm.guestPriceMode = 'MIN'
    pubForm.groupIdsText = ''
    pubForm.contractTagsText = ''
    const firstEp = data.endpoints.find(e => e.modelId === pubForm.modelId)
    pubForm.endpoints = firstEp ? [{ endpointId: firstEp.id, publicQuote: true }] : []
    pubForm.requestProfilesRows = []
    pubForm.apiEndpointsRows = []
  } else if (kind === 'endpoints') {
    epForm.id = ''
    epForm.providerId = data.providers[0]?.id || ''
    epForm.modelId = related ? pubForm.modelId : data.models[0]?.id || ''
    epForm.upstreamModel = ''
    epForm.providerEndpointId = ''
    epForm.protocols = [route?.api || 'openai-chat']
    epForm.enabled = true
    epForm.profile = ''
    epForm.apiKeyEnv = ''
    epForm.credAction = 'keep'
    epForm.managedApiKey = ''
    epForm.currentCredentialMode = 'inherit'
    epForm.currentCredentialMask = ''
    epForm.currentCredentialKeyVersion = ''
    epForm.requestStreamUsage = 'default'
    epForm.requestProfilesRows = []
    epForm.protocolConversions = []
    epForm.capabilitySupportText = ''
    epForm.batchTimeoutReleaseConcurrency = false
  } else if (kind === 'models') {
    prevModelReleaseDate.value = ''
    modelForm.id = ''
    modelForm.vendorId = data.vendors[0]?.id || ''
    modelForm.displayName = ''
    modelForm.modelCode = ''
    modelForm.category = 'chat'
    modelForm.version = ''
    modelForm.description = ''
    modelForm.contextWindow = ''
    modelForm.maxOutputTokens = ''
    modelForm.inputModalities = ['text']
    modelForm.outputModalities = ['text']
    modelForm.capabilities = ['streaming', 'tool-calling']
    modelForm.releaseDate = formatDateInput(new Date(), adminSession.timeZone)
    modelForm.releaseMonth = ''
    modelForm.lifecycle = 'active'
    modelForm.tagsText = ''
    modelForm.documentationUrl = ''
    modelForm.license = ''
  } else if (kind === 'providers') {
    provForm.id = ''; provForm.name = ''; provForm.baseUrl = ''; provForm.apiKeyEnv = ''; provForm.description = ''
    provForm.region = null; provForm.workspace = ''; provForm.suggestedName = ''
    provForm.credAction = 'keep'; provForm.managedApiKey = ''
    provForm.currentCredentialMode = 'none'; provForm.currentCredentialMask = ''; provForm.currentCredentialKeyVersion = ''
  } else {
    vendForm.id = ''; vendForm.name = ''; vendForm.description = ''; vendForm.logoUrl = ''
  }
  if (!related) editorDialog.value?.showModal()
  await nextTick()
  if (editorBody.value) {
    editorBody.value.scrollTop = 0
    editorBody.value.querySelector('input:not(:disabled)')?.focus({ preventScroll: true })
  }
}

async function openEdit(kind, row) {
  if (!await loadEditorChoices(kind)) return
  editorKind.value = kind
  editorIsNew.value = false
  editorError.value = ''
  if (kind === 'publications') {
    routesByModel.clear()
    pubForm.publicModel = row.publicModel
    pubForm.modelId = row.modelId || ''
    pubForm.active = Boolean(row.active)
    pubForm.guestVisible = Boolean(row.guestVisible)
    pubForm.guestPriceMode = row.guestPriceMode || 'NONE'
    pubForm.groupIdsText = (row.groupIds || []).join(', ')
    pubForm.contractTagsText = (row.contractTags || []).join(', ')
    pubForm.endpoints = (row.endpoints || []).map(ep => ({ endpointId: ep.endpointId, publicQuote: Boolean(ep.publicQuote) }))
    pubForm.requestProfilesRows = mapToRows(row.requestProfiles)
    pubForm.apiEndpointsRows = Object.entries(row.apiEndpoints || {}).map(([api, list]) => ({
      api,
      endpointIds: [...(list || [])],
    }))
  } else if (kind === 'endpoints') {
    epForm.id = row.id
    epForm.providerId = row.providerId || ''
    epForm.modelId = row.modelId || ''
    epForm.upstreamModel = row.upstreamModel || ''
    epForm.providerEndpointId = row.providerEndpointId || ''
    epForm.protocols = [...(row.protocols || [])]
    epForm.enabled = Boolean(row.enabled)
    epForm.profile = row.profile || ''
    epForm.apiKeyEnv = row.apiKeyEnv || ''
    const epCred = formatCredentialSummary(row, true)
    epForm.credAction = 'keep'
    epForm.managedApiKey = ''
    epForm.currentCredentialMode = epCred.mode
    epForm.currentCredentialMask = row.credentialMask || ''
    epForm.currentCredentialKeyVersion = row.credentialKeyVersion || ''
    epForm.requestStreamUsage = row.requestStreamUsage === true ? 'true' : row.requestStreamUsage === false ? 'false' : 'default'
    epForm.requestProfilesRows = mapToRows(row.requestProfiles)
    epForm.protocolConversions = conversionsToRows(row.protocolConversions)
    epForm.capabilitySupportText = row.capabilitySupport && Object.keys(row.capabilitySupport).length
      ? JSON.stringify(row.capabilitySupport, null, 2)
      : ''
    epForm.batchTimeoutReleaseConcurrency = Boolean(row.batchTimeoutReleaseConcurrency)
  } else if (kind === 'models') {
    modelForm.id = row.id
    modelForm.vendorId = row.vendorId || ''
    modelForm.displayName = row.displayName || ''
    modelForm.modelCode = row.modelCode || ''
    modelForm.category = row.category || 'chat'
    modelForm.version = row.version || ''
    modelForm.description = row.description || ''
    modelForm.contextWindow = row.contextWindow != null && Number(row.contextWindow) >= 0 ? String(row.contextWindow) : ''
    modelForm.maxOutputTokens = row.maxOutputTokens != null && Number(row.maxOutputTokens) >= 0 ? String(row.maxOutputTokens) : ''
    modelForm.inputModalities = [...(row.inputModalities || [])]
    modelForm.outputModalities = [...(row.outputModalities || [])]
    modelForm.capabilities = [...(row.capabilities || [])]
    const cleanDate = isEpochDate(row.releaseDate) ? '' : String(row.releaseDate)
    modelForm.releaseDate = cleanDate
    prevModelReleaseDate.value = cleanDate
    modelForm.releaseMonth = row.releaseMonth || ''
    modelForm.lifecycle = row.lifecycle || 'active'
    modelForm.tagsText = (row.tags || []).join(', ')
    modelForm.documentationUrl = row.documentationUrl || ''
    modelForm.license = row.license || ''
    initialModelFields = modelFieldsSnapshot()
  } else if (kind === 'providers') {
    const location = bailianLocation(row)
    provForm.region = location?.region || null
    provForm.suggestedName = ''
    provForm.workspace = location?.workspace || ''
    provForm.id = row.id
    provForm.name = row.name || ''
    provForm.baseUrl = row.baseUrl || ''
    provForm.apiKeyEnv = row.apiKeyEnv || ''
    provForm.description = row.description || ''
    const provCred = formatCredentialSummary(row, false)
    provForm.credAction = 'keep'
    provForm.managedApiKey = ''
    provForm.currentCredentialMode = provCred.mode
    provForm.currentCredentialMask = row.credentialMask || ''
    provForm.currentCredentialKeyVersion = row.credentialKeyVersion || ''
  } else {
    vendForm.id = row.id
    vendForm.name = row.name || ''
    vendForm.description = row.description || ''
    vendForm.logoUrl = row.logoUrl || ''
  }
  editorDialog.value?.showModal()
}

function movePubEp(idx, delta, order = pubForm.endpoints) {
  const [item] = order.splice(idx, 1)
  order.splice(idx + delta, 0, item)
}

function addPubEp(id) {
  if (unusedEndpoints.value.some(e => e.id === id)) pubForm.endpoints.push({ endpointId: id, publicQuote: false })
}

async function saveChoice(kind, id, payload) {
  const parent = parentKind.value
  // The local check gives immediate feedback. Control checks again inside the write transaction.
  const createOnly = editorIsNew.value
  const fromImport = !parent && importTarget.value
  const exists = fromImport ? await controlApi.catalogChoice(kind, id) : parent && data[kind].some(item => item.id === id)
  if (disposed || !hasPerm('catalog')) return
  if (exists) {
    throw new Error(tr('此 ID 已存在，请返回选择已有项或更换 ID。'))
  }
  await controlApi.saveCatalog(kind, id, payload, { createOnly })
  if (disposed || !hasPerm('catalog')) return
  if (fromImport) {
    fromImport.accept({ id, name: payload.name, displayName: payload.displayName })
    return
  }
  if (!parent) return
  // Keep only the picker fields. A successful create needs no second request to select the new item.
  const { name, displayName, modelCode, modelId, providerId, upstreamModel } = payload
  data[kind].unshift({ id, name, displayName, modelCode, modelId, providerId, upstreamModel })
  if (kind === 'endpoints') {
    Object.assign(data[kind][0], { protocols: payload.protocols, protocolConversions: payload.protocolConversions })
    addPubEp(id)
    const route = parents.value.at(-1).route
    if (route && routeChoices(route.api).some(ep => ep.id === id)) route.endpointIds.push(id)
  } else if (kind === 'providers') epForm.providerId = id
  else if (kind === 'vendors') modelForm.vendorId = id
  else if (parent === 'publications') selectModel(id)
  else epForm.modelId = id
}

function optText(raw, isEdit) {
  const trimmed = String(raw || '').trim()
  if (trimmed) return trimmed
  return isEdit ? '' : null
}

async function refreshChoices() {
  try {
    if (await loadAll() !== false) return
  } catch {
    // The write was already confirmed. Never re-enable Save on a completed child form.
  }
  if (!disposed) emit('toast', tr('已保存，但列表刷新失败，请稍后手动刷新。'), 'warn')
}

async function saveEditor() {
  if (saving.value || !hasPerm('catalog')) return
  const current = ++revision
  editorError.value = ''
  saving.value = true
  const isEdit = !editorIsNew.value
  try {
    if (editorKind.value === 'publications') {
      const id = pubForm.publicModel.trim()
      if (!id) throw new Error(tr('请填写公开模型名'))
      if (!pubForm.modelId) throw new Error(tr('请选择底层型号 (modelId)'))
      const apiEndpoints = publicationRoutes()
      await saveChoice('publications', id, {
        modelId: pubForm.modelId,
        active: pubForm.active,
        guestVisible: pubForm.guestVisible,
        guestPriceMode: pubForm.guestPriceMode,
        groupIds: pubForm.groupIdsText.split(',').map(s => s.trim()).filter(Boolean),
        contractTags: pubForm.contractTagsText.split(',').map(s => s.trim()).filter(Boolean),
        endpoints: pubForm.endpoints.filter(e => e.endpointId.trim()),
        requestProfiles: rowsToMap(pubForm.requestProfilesRows),
        apiEndpoints,
      })
    } else if (editorKind.value === 'endpoints') {
      const id = epForm.id.trim()
      if (!id) throw new Error(tr('请填写 Endpoint ID'))
      if (!epForm.providerId) throw new Error(tr('请选择目标供应商 (providerId)'))
      if (!epForm.modelId) throw new Error(tr('请选择底层型号 (modelId)'))
      if (!epForm.protocols.length) throw new Error(tr('请至少勾选一个开放协议'))
      let capabilitySupport
      const capText = epForm.capabilitySupportText.trim()
      if (capText) {
        try { capabilitySupport = JSON.parse(capText) } catch { throw new Error(tr('能力支持明细 (capabilitySupport) 不是合法 JSON')) }
      } else if (isEdit) {
        capabilitySupport = {}
      }
      const credPatch = buildCredentialPatch({
        action: epForm.credAction,
        managedApiKey: epForm.managedApiKey,
        apiKeyEnv: epForm.apiKeyEnv,
        currentMode: epForm.currentCredentialMode,
      })
      const payload = {
        providerId: epForm.providerId,
        modelId: epForm.modelId,
        upstreamModel: optText(epForm.upstreamModel, isEdit),
        providerEndpointId: optText(epForm.providerEndpointId, isEdit),
        protocols: [...epForm.protocols],
        enabled: epForm.enabled,
        profile: optText(epForm.profile, isEdit),
        requestProfiles: rowsToMap(epForm.requestProfilesRows),
        protocolConversions: rowsToConversions(epForm.protocolConversions),
        batchTimeoutReleaseConcurrency: Boolean(epForm.batchTimeoutReleaseConcurrency),
        ...credPatch,
      }
      if (capabilitySupport !== undefined) payload.capabilitySupport = capabilitySupport
      if (epForm.requestStreamUsage === 'true') payload.requestStreamUsage = true
      else if (epForm.requestStreamUsage === 'false') payload.requestStreamUsage = false
      else if (isEdit) payload.inheritStreamUsage = true
      await saveChoice('endpoints', id, payload)
    } else if (editorKind.value === 'models') {
      const id = modelForm.id.trim()
      if (!id) throw new Error(tr('请填写型号 ID'))
      if (!modelForm.vendorId) throw new Error(tr('请选择模型厂商'))
      const ctxStr = String(modelForm.contextWindow ?? '').trim()
      const outStr = String(modelForm.maxOutputTokens ?? '').trim()
      const tags = modelTags.value
      const payload = isEdit && initialModelFields === modelFieldsSnapshot() ? { tags } : {
        vendorId: modelForm.vendorId,
        displayName: modelForm.displayName.trim(),
        modelCode: modelForm.modelCode.trim() || id,
        category: modelForm.category,
        version: optText(modelForm.version, isEdit),
        description: optText(modelForm.description, isEdit),
        contextWindow: ctxStr ? Number(ctxStr) : (isEdit ? -1 : null),
        maxOutputTokens: outStr ? Number(outStr) : (isEdit ? -1 : null),
        inputModalities: [...modelForm.inputModalities],
        outputModalities: [...modelForm.outputModalities],
        capabilities: [...modelForm.capabilities],
        releaseDate: modelForm.releaseDate || null,
        releaseMonth: optText(modelForm.releaseMonth, isEdit),
        lifecycle: modelForm.lifecycle || null,
        tags,
        documentationUrl: optText(modelForm.documentationUrl, isEdit),
        license: optText(modelForm.license, isEdit),
      }
      if (isEdit && prevModelReleaseDate.value && !modelForm.releaseDate) {
        payload.clearReleaseDate = true
      }
      await saveChoice('models', id, payload)
    } else if (editorKind.value === 'providers') {
      const id = provForm.id.trim()
      if (!id) throw new Error(tr('请填写 Provider ID'))
      if (editorIsNew.value && provForm.region && (!id.startsWith('bailian.') || !id.slice('bailian.'.length).trim())) {
        throw new Error(tr('百炼供应商 ID 需保留 bailian. 前缀并填写唯一名称'))
      }
      const baseUrl = provForm.region && !isEdit
        ? bailianOrigin(provForm.region, provForm.workspace)
        : optText(provForm.baseUrl, isEdit)
      const credPatch = buildCredentialPatch({
        action: provForm.credAction,
        managedApiKey: provForm.managedApiKey,
        apiKeyEnv: provForm.apiKeyEnv,
        currentMode: provForm.currentCredentialMode,
      })
      const payload = {
        name: provForm.name.trim(),
        baseUrl,
        description: optText(provForm.description, isEdit),
        ...credPatch,
      }
      if (!isEdit && !importTarget.value && (id.startsWith('bailian.') || id === 'bailian-beijing')) {
        const existing = await controlApi.listCatalog('providers')
        if (current !== revision || !hasPerm('catalog')) return
        if (existing.some(p => p.id === id)) throw new Error(tr('该供应商 ID 已存在，请编辑已有供应商或换一个 ID。'))
      }
      await saveChoice('providers', id, payload)
    } else {
      const id = vendForm.id.trim()
      if (!id) throw new Error(tr('请填写 Vendor ID'))
      await saveChoice('vendors', id, {
        name: vendForm.name.trim(),
        description: optText(vendForm.description, isEdit),
        logoUrl: optText(vendForm.logoUrl, isEdit),
      })
    }
    if (disposed || !hasPerm('catalog')) return
    const warning = modelLimitWarning.value
    const related = !!parentKind.value || !!importTarget.value
    finishEditor()
    if (related) {
      // The parent stays editable while the table and tab counts refresh behind the dialog.
      if (warning) emit('toast', tr('型号已保存。{0}', warning), 'warn')
      refreshChoices()
      return
    }
    await loadAll()
    if (warning) emit('toast', tr('型号已保存。{0}', warning), 'warn')
    else emit('toast', tr('配置已保存，网关和协议服务将在下次刷新时应用。'))
  } catch (e) {
    if (current !== revision) return
    editorError.value = e.status === 409 ? tr('业务冲突 (409)：{0}', e.message) : e.message
  } finally {
    saving.value = false
  }
}

onBeforeUnmount(() => {
  disposed = true
  revision++
  clearManagedSecretInputs()
})
defineExpose({ openCreate, openEdit })
</script>

<template>
  <dialog ref="editorDialog" class="modal modal-lg" aria-labelledby="catalog-editor-title" @click.self="closeEditor" @cancel.prevent="closeEditor">
    <form class="modal-inner" @submit.prevent="saveEditor">
      <div class="modal-header">
        <div class="editor-heading">
          <button v-if="parentKind" class="btn btn-ghost btn-sm editor-back" type="button" :disabled="saving" @click="closeEditor">
            <ChevronLeft :size="15" />
            <span>{{ tr('返回{0}', catalogEntityNames[parentKind]) }}</span>
          </button>
          <h3 id="catalog-editor-title">{{ editorTitle }}</h3>
        </div>
        <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" :disabled="saving" @click="closeEditor">
          <X :size="16" :stroke-width="1.8" />
        </button>
      </div>

      <div ref="editorBody" class="modal-body">
        <fieldset class="editor-fields" :disabled="!canManage">
        <!-- Publications Form -->
        <template v-if="editorKind === 'publications'">
          <div class="form-grid">
            <div class="field"><label>{{ tr('公开模型名 (publicModel)') }}</label><input v-model="pubForm.publicModel" class="input mono" :disabled="!editorIsNew" required :placeholder="tr('例如：deepseek-v4-pro')" /></div>
            <div class="field">
              <label>{{ tr('底层型号 (modelId)') }}</label>
              <CatalogPicker :model-value="pubForm.modelId" :items="data.models" :label="tr('底层型号 (modelId)')"
                :disabled="saving" :create-kind="canManage ? 'models' : undefined" @update:model-value="selectModel" @create="createRelated" />
            </div>
            <div class="field">
              <label>{{ tr('游客价格展示口径 (guestPriceMode)') }}</label>
              <select v-model="pubForm.guestPriceMode" class="select">
                <option value="MIN">{{ tr('MIN · 最低价（前台展示「¥xx 起」）') }}</option>
                <option value="AVG">{{ tr('AVG · 算术均价（前台展示「平均 ¥xx」）') }}</option>
                <option value="MAX">{{ tr('MAX · 最高价（前台直接展示「¥xx」）') }}</option>
                <option value="NONE">{{ tr('NONE · 隐藏价格（提示「登录后查看报价」）') }}</option>
              </select>
            </div>
            <div class="field" style="justify-content: flex-end">
              <div style="display: flex; gap: 18px; padding-bottom: 6px">
                <label class="inline-check"><input v-model="pubForm.active" class="switch" type="checkbox" role="switch" /> <span>{{ tr('已上架') }}</span></label>
                <label class="inline-check"><input v-model="pubForm.guestVisible" class="switch" type="checkbox" role="switch" /> <span>{{ tr('对游客可见') }}</span></label>
              </div>
            </div>
            <div v-if="pubForm.guestVisible" class="alert alert-info" style="grid-column: 1 / -1; display: flex; flex-direction: column; gap: 3px">
              <strong>{{ guestPriceHintMap[pubForm.guestPriceMode]?.title }}</strong>
              <span class="num">{{ tr('前台效果示例：{0}', guestPriceHintMap[pubForm.guestPriceMode]?.preview) }}</span>
              <span style="font-size: 11.5px; opacity: 0.85">{{ guestPriceHintMap[pubForm.guestPriceMode]?.note }}</span>
            </div>
            <div class="field"><label>{{ tr('授权客户组（逗号分隔）') }}</label><input v-model="pubForm.groupIdsText" class="input mono" placeholder="growth-tier, enterprise-vip" /></div>
            <div class="field"><label>{{ tr('授权合同标签（逗号分隔）') }}</label><input v-model="pubForm.contractTagsText" class="input mono" placeholder="standard-sla" /></div>
          </div>

          <div class="sub-box">
            <div class="candidate-heading">
              <div class="sub-box-title" style="margin: 0">{{ tr('候选接入点顺序') }}</div>
              <CatalogPicker append :label="tr('添加已有渠道')" :items="unusedEndpoints"
                :disabled="saving || !unusedEndpoints.length" @update:model-value="addPubEp" />
              <button v-if="canManage" class="btn btn-sm" type="button" data-create="endpoints" :disabled="saving || !pubForm.modelId" @click="createRelated('endpoints')">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('新增{0}', catalogEntityNames.endpoints) }}</span>
              </button>
            </div>
            <div class="sub">{{ tr('按列表顺序尝试接入点。调整顺序不会改变协议单独指定的路由。') }}</div>
            <div v-for="(ep, idx) in pubForm.endpoints" :key="ep.endpointId" class="ep-order-row">
              <span class="badge num">#{{ idx + 1 }}</span>
              <CatalogPicker v-model="ep.endpointId" :label="tr('候选接入点 {0}', idx + 1)" :disabled="saving"
                :items="endpointOptions(ep.endpointId)" />
              <label class="inline-check"><input v-model="ep.publicQuote" type="checkbox" /> <span>{{ tr('参与游客报价') }}</span></label>
              <div style="display: flex; gap: 4px">
                <button class="btn btn-sm btn-icon" type="button" :title="tr('上移')" :disabled="idx === 0" @click="movePubEp(idx, -1)">
                  <ArrowUp :size="13" :stroke-width="1.8" />
                </button>
                <button class="btn btn-sm btn-icon" type="button" :title="tr('下移')" :disabled="idx === pubForm.endpoints.length - 1" @click="movePubEp(idx, 1)">
                  <ArrowDown :size="13" :stroke-width="1.8" />
                </button>
                <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('删除')" @click="pubForm.endpoints.splice(idx, 1)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </div>
            </div>
            <div v-if="!pubForm.modelId" class="hint">{{ tr('请先选择或新增底层型号。') }}</div>
            <div v-else-if="!matchingEndpoints.length" class="hint">{{ tr('该型号暂无接入点，可直接新增。') }}</div>
            <div v-else-if="!pubForm.endpoints.length" class="hint">{{ tr('上架状态至少需要绑定一个 Endpoint。') }}</div>
            <div v-else-if="!unusedEndpoints.length" class="hint">{{ tr('已添加该型号的全部接入点。') }}</div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">{{ tr('按协议指定路由') }}</div>
              <button class="btn btn-sm" type="button" :disabled="saving || pubForm.apiEndpointsRows.length >= routeProtocols.length" @click="addRoute">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('添加协议覆盖') }}</span>
              </button>
            </div>
            <div class="hint">{{ tr('未设置时使用默认顺序。设置后仅开放列出的协议，每个协议只按下方顺序尝试。') }}</div>
            <div v-for="(r, idx) in pubForm.apiEndpointsRows" :key="idx" class="protocol-order">
              <div class="protocol-controls">
                <select v-model="r.api" class="select mono" :aria-label="tr('协议')" :disabled="saving">
                  <option v-for="pr in routeProtocols" :key="pr" :value="pr"
                    :disabled="pubForm.apiEndpointsRows.some(other => other !== r && other.api === pr)">{{ pr }}</option>
                </select>
                <CatalogPicker :key="r.api" v-model="r.endpointIds" :items="routeChoices(r.api)"
                  :label="tr('选择 {0} 的候选接入点', r.api)" :disabled="saving" />
                <button v-if="canManage" class="btn btn-sm btn-icon" type="button" :data-create="'route-' + idx"
                  :title="tr('新增接入点并加入此协议')" :aria-label="tr('新增接入点并加入此协议')"
                  :disabled="saving || !pubForm.modelId" @click="createRelated('endpoints', r)">
                  <Plus :size="15" />
                </button>
                <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('移除 {0}', r.api)"
                  :aria-label="tr('移除 {0}', r.api)" :disabled="saving" @click="pubForm.apiEndpointsRows.splice(idx, 1)">
                  <Trash2 :size="13" />
                </button>
              </div>
              <div v-if="!r.endpointIds.length" class="hint">{{ tr('此协议未选择接入点，保存后将没有可用路由。') }}</div>
              <div v-for="(id, i) in r.endpointIds" :key="id" class="protocol-hop">
                <span class="badge num">#{{ i + 1 }}</span>
                <span class="mono">{{ id }}</span>
                <span v-if="!routeChoices(r.api).some(e => e.id === id)" class="badge badge-danger">{{ tr('不在候选范围') }}</span>
                <button type="button" class="btn btn-sm btn-icon" :aria-label="tr('上移 {0}', id)"
                  :disabled="saving || i === 0" @click="movePubEp(i, -1, r.endpointIds)"><ArrowUp :size="14" /></button>
                <button type="button" class="btn btn-sm btn-icon" :aria-label="tr('下移 {0}', id)"
                  :disabled="saving || i === r.endpointIds.length - 1" @click="movePubEp(i, 1, r.endpointIds)"><ArrowDown :size="14" /></button>
                <button type="button" class="btn btn-sm btn-icon btn-danger" :aria-label="tr('移除 {0}', id)"
                  :disabled="saving" @click="r.endpointIds.splice(i, 1)"><Trash2 :size="13" /></button>
              </div>
            </div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">{{ tr('公开模型请求校验') }}</div>
              <button class="btn btn-sm" type="button" @click="pubForm.requestProfilesRows.push({ key: 'openai-chat', value: 'deepseek-chat' })">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('添加校验规则') }}</span>
              </button>
            </div>
            <div class="sub">{{ tr('可选。按协议选择供调用方使用的 JSON Schema 校验规则。') }}</div>
            <div v-for="(r, idx) in pubForm.requestProfilesRows" :key="idx" class="kv-row">
              <select v-model="r.key" class="select mono">
                <option v-for="pr in allProtocols" :key="pr" :value="pr">{{ pr }}</option>
              </select>
              <input v-model="r.value" list="profile-list" class="input mono" :placeholder="tr('JSON Schema Profile 名，如 deepseek-chat')" />
              <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('移除')" @click="pubForm.requestProfilesRows.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
            <datalist id="profile-list"><option v-for="pf in knownValidationProfiles" :key="pf" :value="pf" /></datalist>
            <div v-if="!pubForm.requestProfilesRows.length" class="hint">{{ tr('按协议绑定对客公布的 JSON Schema 入参校验规则（例如限制中转站不支持的字段）。') }}</div>
          </div>
        </template>

        <!-- Endpoints Form -->
        <template v-else-if="editorKind === 'endpoints'">
          <div class="form-grid">
            <div class="field"><label>Endpoint ID</label><input v-model="epForm.id" class="input mono" :disabled="!editorIsNew" required :placeholder="tr('例如：backup-chat')" /></div>
            <div class="field" style="justify-content: flex-end">
              <label class="inline-check" style="padding-bottom: 6px"><input v-model="epForm.enabled" type="checkbox" /> <span>{{ tr('启用该接入点 (enabled)') }}</span></label>
            </div>
            <div class="field">
              <label>{{ tr('所属供应商 (providerId)') }}</label>
              <CatalogPicker v-model="epForm.providerId" :label="tr('所属供应商 (providerId)')" :items="data.providers"
                :disabled="saving || !editorIsNew" :create-kind="editorIsNew ? 'providers' : undefined" @create="createRelated" />
            </div>
            <div class="field">
              <label>{{ tr('所属型号 (modelId)') }}</label>
              <CatalogPicker v-model="epForm.modelId" :label="tr('所属型号 (modelId)')" :items="data.models"
                :disabled="saving || !editorIsNew || !!parentKind" :create-kind="editorIsNew && !parentKind ? 'models' : undefined" @create="createRelated" />
            </div>
            <div class="field"><label>{{ tr('上游模型名 (upstreamModel，可选)') }}</label><input v-model="epForm.upstreamModel" class="input mono" :placeholder="tr('留空则使用型号默认 modelCode')" /></div>
            <div class="field"><label>{{ tr('厂商推理接入点 ID (providerEndpointId)') }}</label><input v-model="epForm.providerEndpointId" class="input mono" :placeholder="tr('如火山方舟 ep-xxxx，可选')" /></div>
            <div class="field"><label>{{ tr('默认协议 Profile (profile，可选)') }}</label><input v-model="epForm.profile" list="ep-profile-list" class="input mono" :placeholder="tr('如 deepseek-chat / bailian-chat')" /></div>
            <div class="field">
              <label>{{ tr('流式自动补 include_usage') }}</label>
              <select v-model="epForm.requestStreamUsage" class="select">
                <option value="default">{{ tr('跟随默认') }}</option>
                <option value="true">{{ tr('强制开启 (true)') }}</option>
                <option value="false">{{ tr('关闭 (false)') }}</option>
              </select>
            </div>
            <div class="field" style="justify-content: flex-end; grid-column: 1 / -1">
              <label class="inline-check" style="padding-bottom: 6px">
                <input v-model="epForm.batchTimeoutReleaseConcurrency" type="checkbox" />
                <span>{{ tr('Batch 超时自动释放持久并发名额') }}</span>
              </label>
            </div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px">
              <div class="sub-box-title" style="margin: 0; display: inline-flex; align-items: center; gap: 6px">
                <KeyRound :size="14" style="color: var(--accent)" />
                <span>{{ tr('接入点凭据') }}</span>
              </div>
              <div v-if="!editorIsNew" style="display: inline-flex; align-items: center; gap: 6px">
                <span class="badge" :class="formatCredentialSummary({ credentialMode: epForm.currentCredentialMode, credentialMask: epForm.currentCredentialMask, credentialKeyVersion: epForm.currentCredentialKeyVersion, apiKeyEnv: epForm.apiKeyEnv }, true).badgeClass">
                  {{ formatCredentialSummary({ credentialMode: epForm.currentCredentialMode, credentialMask: epForm.currentCredentialMask, credentialKeyVersion: epForm.currentCredentialKeyVersion, apiKeyEnv: epForm.apiKeyEnv }, true).badgeLabel }}
                </span>
                <span class="mono" style="font-size: 11.5px; color: var(--text-muted)">
                  {{ formatCredentialSummary({ credentialMode: epForm.currentCredentialMode, credentialMask: epForm.currentCredentialMask, credentialKeyVersion: epForm.currentCredentialKeyVersion, apiKeyEnv: epForm.apiKeyEnv }, true).detail }}
                </span>
              </div>
            </div>
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('凭据操作') }}</label>
                <select v-model="epForm.credAction" class="select">
                  <option value="keep">{{ editorIsNew ? tr('继承所属 Provider 凭据（默认）') : tr('保留当前凭据（不改动）') }}</option>
                  <option value="managed">{{ epForm.currentCredentialMode === 'managed' ? tr('轮换托管加密 API Key') : tr('设置托管加密 API Key') }}</option>
                  <option value="env">{{ tr('使用环境变量名 (apiKeyEnv)') }}</option>
                  <option v-if="!editorIsNew && epForm.currentCredentialMode !== 'inherit'" value="clear">{{ tr('清除覆盖（恢复继承 Provider）') }}</option>
                </select>
              </div>
              <div v-if="epForm.credAction === 'managed'" class="field">
                <label>{{ tr('新托管 API Key（写专用，保存后立即清空）') }}</label>
                <input
                  v-model="epForm.managedApiKey"
                  class="input mono"
                  type="password"
                  autocomplete="new-password"
                  :placeholder="tr('输入上游明文 API Key（1～8192 可见 ASCII）')"
                  required
                />
              </div>
              <div v-else-if="epForm.credAction === 'env'" class="field">
                <label>{{ tr('环境变量名 (apiKeyEnv)') }}</label>
                <input v-model="epForm.apiKeyEnv" class="input mono" :placeholder="tr('例如 DEEPSEEK_API_KEY_B')" required />
              </div>
              <div v-else-if="epForm.credAction === 'clear'" class="field" style="justify-content: center">
                <div class="hint">{{ tr('保存后将{0}，该 Endpoint 恢复继承所属 Provider 的凭据。', epForm.currentCredentialMode === 'managed' ? tr('提交 clearManagedApiKey:true 清除托管密文') : tr('清空环境变量覆盖')) }}</div>
              </div>
            </div>
          </div>
          <div v-if="!editorIsNew" class="alert alert-info">{{ tr('已创建的 Endpoint 不可变更 providerId 与 modelId（历史采购账单依赖原绑定）。') }}</div>
          <div class="sub-box">
            <div class="sub-box-title">{{ tr('开放协议') }}</div>
            <div class="chip-grid">
              <button
                v-for="pr in allProtocols"
                :key="pr"
                type="button"
                class="chip-toggle mono"
                :class="{ active: epForm.protocols.includes(pr) }"
                @click="toggleArrayItem(epForm.protocols, pr)"
              >
                {{ pr }}
              </button>
            </div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">{{ tr('协议转换') }}</div>
              <button class="btn btn-sm" type="button" @click="epForm.protocolConversions.push({ inboundProtocol: 'anthropic-messages', outboundProtocol: 'openai-chat' })">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('添加协议转换') }}</span>
              </button>
            </div>
            <div class="sub">{{ tr('可选。左侧为客户请求协议，右侧为上游原生协议。') }}</div>
            <div v-for="(c, idx) in epForm.protocolConversions" :key="idx" class="kv-row">
              <select v-model="c.inboundProtocol" class="select mono">
                <option v-for="pr in allProtocols" :key="`in-${pr}`" :value="pr">{{ tr('入站: {0}', pr) }}</option>
              </select>
              <select v-model="c.outboundProtocol" class="select mono">
                <option v-for="pr in allProtocols" :key="`out-${pr}`" :value="pr">{{ tr('出站: {0}', pr) }}</option>
              </select>
              <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('移除')" @click="epForm.protocolConversions.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
            <div v-if="!epForm.protocolConversions.length" class="hint">{{ tr('发布后需由客户在团队与 Key 两级开启协议转换开关才会命中转换路由。') }}</div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">{{ tr('接入点请求校验') }}</div>
              <button class="btn btn-sm" type="button" @click="epForm.requestProfilesRows.push({ key: epForm.protocols[0] || 'openai-chat', value: '' })">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('添加渠道校验') }}</span>
              </button>
            </div>
            <div class="sub">{{ tr('可选。这里的请求校验仅适用于当前接入点。') }}</div>
            <div v-for="(r, idx) in epForm.requestProfilesRows" :key="idx" class="kv-row">
              <select v-model="r.key" class="select mono">
                <option v-for="pr in epForm.protocols.length ? epForm.protocols : allProtocols" :key="pr" :value="pr">{{ pr }}</option>
              </select>
              <input v-model="r.value" list="ep-profile-list" class="input mono" :placeholder="tr('如 ark-chat / bailian-chat / relay-chat')" />
              <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('移除')" @click="epForm.requestProfilesRows.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
            <datalist id="ep-profile-list"><option v-for="pf in knownValidationProfiles" :key="pf" :value="pf" /></datalist>
            <div v-if="!epForm.requestProfilesRows.length" class="hint">{{ tr('若需配置自定义出站请求头、时间生成器或 HTTP/SOCKS5 代理，请前往左侧「出站与信息隔离」。') }}</div>
          </div>

          <div class="sub-box">
            <div class="sub-box-title">{{ tr('接入点能力') }}</div>
            <div class="sub">{{ tr('可选。用 JSON 声明此接入点支持的能力。') }}</div>
            <textarea v-model="epForm.capabilitySupportText" class="textarea mono" rows="3" placeholder='{"tools": true, "reasoning": true, "promptCaching": true}'></textarea>
          </div>
        </template>

        <!-- Models Form -->
        <template v-else-if="editorKind === 'models'">
          <div class="form-grid">
            <div class="field"><label>{{ tr('型号 ID') }}</label><input v-model="modelForm.id" class="input mono" :disabled="!editorIsNew" required /></div>
            <div class="field">
              <label>{{ tr('模型厂商 (vendorId)') }}</label>
              <CatalogPicker v-model="modelForm.vendorId" :label="tr('模型厂商 (vendorId)')" :items="data.vendors"
                :disabled="saving" :create-kind="canManage ? 'vendors' : undefined" @create="createRelated" />
            </div>
            <div class="field"><label for="model-display-name">{{ tr('展示名称 (displayName)') }}</label><input id="model-display-name" v-model="modelForm.displayName" class="input" aria-describedby="model-language-hint" required /></div>
            <div class="field"><label>{{ tr('模型代码 (modelCode)') }}</label><input v-model="modelForm.modelCode" class="input mono" :placeholder="tr('留空默认同 ID')" /></div>
            <div id="model-language-hint" class="sub" style="grid-column: 1 / -1">
              {{ tr('出厂名称和简介随界面语言切换。自定义的字段在所有语言下都显示你填写的原文。') }}
            </div>
            <div class="field model-tags">
              <label for="model-tags">{{ tr('模型广场角标与标签（逗号分隔）') }}</label>
              <div class="model-tag-controls">
                <div class="chip-grid" role="group" :aria-label="tr('模型广场角标')" aria-describedby="model-badge-hint">
                  <label v-for="badge in modelBadges" :key="badge.tag" class="inline-check model-badge-choice">
                    <input type="checkbox" :checked="selectedBadges.includes(badge)" @change="toggleModelBadge(badge)" />
                    {{ badge.action || badge.label }} <span class="mono">{{ badge.tag }}</span>
                  </label>
                </div>
                <input id="model-tags" v-model="modelForm.tagsText" class="input mono" placeholder="reasoning, flagship"
                  @blur="modelForm.tagsText = modelTags.join(', ')" />
              </div>
              <span id="model-badge-hint" class="hint">{{ tr('综合推荐按「推荐、热门、上新」排序。卡片只显示一个角标，优先顺序为「推荐、新、热门」。近 30 天发布的模型也会显示「新」。') }}</span>
            </div>
            <div class="field"><label>{{ tr('版本号 (version，可选)') }}</label><input v-model="modelForm.version" class="input mono" :placeholder="tr('例如 2026-03')" /></div>
            <div class="field">
              <label>{{ tr('分类 (category)') }}</label>
              <select v-model="modelForm.category" class="select">
                <option value="chat">{{ tr('chat（对话推理）') }}</option>
                <option value="image">{{ tr('image（图像）') }}</option>
                <option value="video">{{ tr('video（视频）') }}</option>
                <option value="realtime">{{ tr('realtime（实时语音）') }}</option>
                <option value="embedding">{{ tr('embedding（向量嵌入）') }}</option>
                <option value="rerank">{{ tr('rerank（语义重排）') }}</option>
                <option value="audio">{{ tr('audio（语音合成/识别）') }}</option>
              </select>
            </div>
            <div class="field">
              <label>{{ tr('生命周期 (lifecycle)') }}</label>
              <select v-model="modelForm.lifecycle" class="select">
                <option value="active">{{ tr('正常使用') }}</option>
                <option value="preview">{{ tr('预览中') }}</option>
                <option value="deprecated">{{ tr('已弃用') }}</option>
              </select>
            </div>
            <div class="field">
              <label for="model-context-window">{{ tr('上下文窗口（Token）') }}</label>
              <input id="model-context-window" v-model="modelForm.contextWindow" class="input num" type="number" min="1" :placeholder="tr('留空为未知')" />
            </div>
            <div class="field">
              <label for="model-output-limit">{{ tr('最大输出（Token）') }}</label>
              <input id="model-output-limit" v-model="modelForm.maxOutputTokens" class="input num" type="number" min="1" :placeholder="tr('留空为未知')" />
            </div>
            <div v-if="modelLimitWarning" class="alert alert-warn" role="status" style="grid-column: 1 / -1">
              <AlertTriangle :size="14" aria-hidden="true" style="vertical-align: -2px" />
              {{ tr('{0}可以先保存，稍后补充。', modelLimitWarning) }}
            </div>
            <div class="field"><label>{{ tr('上架日期 (YYYY-MM-DD)') }}</label><input v-model="modelForm.releaseDate" class="input" type="date" /></div>
            <div class="field"><label>{{ tr('发布月份 (releaseMonth，可选)') }}</label><input v-model="modelForm.releaseMonth" class="input mono" :placeholder="tr('例如 2026-03')" /></div>
            <div class="field"><label for="model-description">{{ tr('模型简介') }}</label><input id="model-description" v-model="modelForm.description" class="input" aria-describedby="model-language-hint" /></div>
            <div class="field"><label>{{ tr('官方文档链接 (documentationUrl)') }}</label><input v-model="modelForm.documentationUrl" class="input mono" placeholder="https://docs.example.com/..." /></div>
            <div class="field"><label>{{ tr('开源协议 / 许可 (license)') }}</label><input v-model="modelForm.license" class="input mono" placeholder="MIT / Apache-2.0 / Commercial" /></div>
          </div>
          <div class="sub-box">
            <div class="sub-box-title">{{ tr('输入 / 输出模态') }}</div>
            <div style="display: flex; gap: 18px; flex-wrap: wrap">
              <div>
                <div class="hint" style="margin-bottom: 5px">{{ tr('输入模态') }}</div>
                <div class="chip-grid">
                  <button v-for="mod in allModalities" :key="`in-${mod}`" type="button" class="chip-toggle" :class="{ active: modelForm.inputModalities.includes(mod) }" @click="toggleArrayItem(modelForm.inputModalities, mod)">{{ mod }}</button>
                </div>
              </div>
              <div>
                <div class="hint" style="margin-bottom: 5px">{{ tr('输出模态') }}</div>
                <div class="chip-grid">
                  <button v-for="mod in allModalities" :key="`out-${mod}`" type="button" class="chip-toggle" :class="{ active: modelForm.outputModalities.includes(mod) }" @click="toggleArrayItem(modelForm.outputModalities, mod)">{{ mod }}</button>
                </div>
              </div>
            </div>
          </div>
          <div class="sub-box">
            <div class="sub-box-title">{{ tr('支持能力') }}</div>
            <div class="chip-grid">
              <button v-for="cap in allCapabilities" :key="cap" type="button" class="chip-toggle" :class="{ active: modelForm.capabilities.includes(cap) }" @click="toggleArrayItem(modelForm.capabilities, cap)">{{ cap }}</button>
            </div>
          </div>
        </template>

        <!-- Providers Form -->
        <template v-else-if="editorKind === 'providers'">
          <div class="form-grid">
            <div v-if="editorIsNew || provForm.region" class="field" style="grid-column: 1 / -1">
              <label for="provider-region">{{ tr('供应商与地域') }}</label>
              <select id="provider-region" class="select" :value="provForm.region?.code || ''" :disabled="!editorIsNew"
                @change="selectBailianRegion(provForm, bailianRegions.find(r => r.code === $event.target.value) || null)">
                <option value="">{{ tr('通用或手动配置') }}</option>
                <option v-for="r in bailianRegions" :key="r.code" :value="r.code">{{ tr('阿里云百炼 · {0}', r.name) }}</option>
              </select>
            </div>
            <div class="field">
              <label for="provider-id">{{ tr('供应商 ID') }}</label>
              <input id="provider-id" v-model="provForm.id" class="input mono" :disabled="!editorIsNew" required
                :placeholder="provForm.region ? tr('例如 bailian.') + provForm.region.code : tr('例如 deepseek-official')" />
              <div v-if="editorIsNew && provForm.region" class="hint">{{ tr('已自动填写。同地域新增第二条线路时，可修改 bailian. 后面的名称。') }}</div>
            </div>
            <div class="field"><label>{{ tr('显示名称') }}</label><input v-model="provForm.name" class="input" required /></div>
            <div v-if="provForm.region" class="field" style="grid-column: 1 / -1">
              <label for="provider-workspace">{{ tr('业务空间 ID{0}', provForm.region.shared ? tr('（推荐）') : tr('（必填）')) }}</label>
              <input id="provider-workspace" v-model="provForm.workspace" class="input mono" :required="!provForm.region.shared"
                :readonly="!editorIsNew" maxlength="63" :placeholder="tr('从百炼控制台的业务空间管理中复制')" />
              <div v-if="regionAddress" class="hint mono" style="overflow-wrap: anywhere">{{ regionAddress }}</div>
              <div class="hint" v-if="editorIsNew">{{ tr('请使用{0}地域的 Key，模型和价格按该地域单独配置。{1}', provForm.region.name, provForm.region.shared && !provForm.workspace ? tr('留空将使用共享域名。') : '') }}</div>
              <div class="hint" v-else>{{ tr('切换地域或业务空间请新增供应商，已有任务仍从原地址查询。') }}</div>
            </div>
            <div v-else class="field" style="grid-column: 1 / -1">
              <label>{{ tr('默认 Base URL') }}</label><input v-model="provForm.baseUrl" class="input mono" placeholder="https://api.example.com" />
              <div v-if="provForm.id === 'bailian-beijing'" class="hint">{{ tr('留空沿用部署地址，默认为北京。接入其他地域请新增供应商并选择地域。') }}</div>
            </div>
          </div>
          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px">
              <div class="sub-box-title" style="margin: 0; display: inline-flex; align-items: center; gap: 6px">
                <KeyRound :size="14" style="color: var(--accent)" />
                <span>{{ tr('供应商默认凭据') }}</span>
              </div>
              <div v-if="!editorIsNew" style="display: inline-flex; align-items: center; gap: 6px">
                <span class="badge" :class="formatCredentialSummary({ credentialMode: provForm.currentCredentialMode, credentialMask: provForm.currentCredentialMask, credentialKeyVersion: provForm.currentCredentialKeyVersion, apiKeyEnv: provForm.apiKeyEnv }, false).badgeClass">
                  {{ formatCredentialSummary({ credentialMode: provForm.currentCredentialMode, credentialMask: provForm.currentCredentialMask, credentialKeyVersion: provForm.currentCredentialKeyVersion, apiKeyEnv: provForm.apiKeyEnv }, false).badgeLabel }}
                </span>
                <span class="mono" style="font-size: 11.5px; color: var(--text-muted)">
                  {{ formatCredentialSummary({ credentialMode: provForm.currentCredentialMode, credentialMask: provForm.currentCredentialMask, credentialKeyVersion: provForm.currentCredentialKeyVersion, apiKeyEnv: provForm.apiKeyEnv }, false).detail }}
                </span>
              </div>
            </div>
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('凭据操作') }}</label>
                <select v-model="provForm.credAction" class="select">
                  <option value="keep">{{ editorIsNew ? (provForm.region ? tr('暂不设置（由接入点提供）') : tr('暂不设置（沿用默认配置）')) : tr('保留当前凭据（不改动）') }}</option>
                  <option value="managed">{{ provForm.currentCredentialMode === 'managed' ? tr('轮换托管加密 API Key') : tr('设置托管加密 API Key') }}</option>
                  <option value="env">{{ tr('切回 / 使用环境变量 (apiKeyEnv)') }}</option>
                  <option v-if="!editorIsNew && provForm.currentCredentialMode !== 'none'" value="clear">{{ tr('清除凭据配置') }}</option>
                </select>
              </div>
              <div v-if="provForm.credAction === 'managed'" class="field">
                <label>{{ tr('新托管 API Key（写专用，保存后立即清空）') }}</label>
                <input
                  v-model="provForm.managedApiKey"
                  class="input mono"
                  type="password"
                  autocomplete="new-password"
                  :placeholder="tr('输入供应商明文 API Key（1～8192 可见 ASCII）')"
                  required
                />
              </div>
              <div v-else-if="provForm.credAction === 'env'" class="field">
                <label>{{ tr('环境变量名 (apiKeyEnv)') }}</label>
                <input v-model="provForm.apiKeyEnv" class="input mono" :placeholder="provForm.region ? tr('例如 DASHSCOPE_API_KEY_') + provForm.region.code.toUpperCase().replaceAll('-', '_') : tr('例如 DEEPSEEK_API_KEY')" required />
              </div>
              <div v-else-if="provForm.credAction === 'clear'" class="field" style="justify-content: center">
                <div class="hint">{{ tr('保存后将{0}。', provForm.currentCredentialMode === 'managed' ? tr('提交 clearManagedApiKey:true 清除托管密文') : tr('提交空字符串清空 apiKeyEnv')) }}</div>
              </div>
            </div>
          </div>
          <div class="field"><label>{{ tr('说明') }}</label><input v-model="provForm.description" class="input" /></div>
        </template>

        <!-- Vendors Form -->
        <template v-else>
          <div class="form-grid">
            <div class="field"><label>Vendor ID</label><input v-model="vendForm.id" class="input mono" :disabled="!editorIsNew" required :placeholder="tr('例如：deepseek')" /></div>
            <div class="field"><label for="vendor-name">{{ tr('厂商名称') }}</label><input id="vendor-name" v-model="vendForm.name" class="input" aria-describedby="vendor-language-hint" required /></div>
            <div id="vendor-language-hint" class="sub" style="grid-column: 1 / -1">
              {{ tr('内置厂商的默认名称随界面语言切换。自定义名称在所有语言下均按原文显示。') }}
            </div>
            <div class="field" style="grid-column: 1 / -1"><label>{{ tr('厂商 Logo URL (logoUrl，可选)') }}</label><input v-model="vendForm.logoUrl" class="input mono" placeholder="https://cdn.example.com/logos/deepseek.svg" /></div>
          </div>
          <div class="field"><label>{{ tr('说明') }}</label><input v-model="vendForm.description" class="input" /></div>
        </template>

        </fieldset>
        <p v-if="editorError" class="alert alert-danger" role="alert" style="margin: 0">{{ editorError }}</p>
      </div>

      <div class="modal-footer" :style="{ justifyContent: (!editorIsNew && editorKind === 'providers' && hasPerm('catalog')) ? 'space-between' : 'flex-end' }">
        <span v-if="parentKind || importTarget" class="sub related-hint">{{ tr('只保存当前项，原表单不会提交。') }}</span>
        <button
          v-if="!editorIsNew && editorKind === 'providers' && hasPerm('catalog')"
          class="btn btn-soft"
          type="button"
          @click="discoverProviderModels"
        >
          <Compass :size="14" />
          <span>{{ tr('发现上游模型') }}</span>
        </button>
        <div style="display: flex; gap: 8px">
          <button class="btn" type="button" :disabled="saving" @click="closeEditor">{{ canManage ? tr('取消') : tr('关闭') }}</button>
          <button v-if="canManage" class="btn btn-primary" type="submit" :disabled="saving">{{ saving ? tr('保存中…') : parentKind || importTarget ? tr('保存并选用') : tr('保存变更') }}</button>
        </div>
      </div>
    </form>
  </dialog>
</template>

<style scoped src="./catalog.css"></style>
<style scoped>
.editor-fields { display: contents; }
.editor-heading, .candidate-heading { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.editor-back { color: var(--accent); padding-inline-start: 0; }
.editor-heading h3:not(:first-child) { border-left: 1px solid var(--border-strong); padding-left: 14px; }
.related-hint { margin-right: auto; }
.candidate-heading { margin-bottom: 10px; }
.candidate-heading .sub-box-title { flex: 1 1 auto; }
.candidate-heading .btn { white-space: nowrap; }
.sub-box > .hint { color: var(--text-muted); font-size: 12px; }
.model-tags { grid-column: 1 / -1; }
.model-tag-controls { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.model-tag-controls .input { flex: 1 1 240px; min-width: 0; }
.model-badge-choice {
  padding: 6px 10px;
  min-height: 34px;
  border: 1px solid var(--border-strong);
  border-radius: 999px;
  white-space: nowrap;
}
.model-badge-choice:has(:checked) {
  color: var(--accent-soft-text);
  background: var(--accent-soft);
  border-color: var(--accent);
}
.model-badge-choice:focus-within { outline: 2px solid var(--accent); outline-offset: 2px; }
@media (pointer: coarse) {
  .model-badge-choice { min-height: 44px; }
}
.protocol-order { margin-top: 12px; }
.protocol-controls, .protocol-hop { display: flex; gap: 6px; align-items: center; flex-wrap: wrap; }
.protocol-controls > .select, .protocol-controls > :nth-child(2) { flex: 1 1 180px; min-width: 0; }
.protocol-hop { padding: 6px 0 0 12px; }
.protocol-hop .mono { flex: 1 1 100px; min-width: 0; overflow-wrap: anywhere; }
.ep-order-row {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto auto;
  gap: 8px;
  align-items: center;
  margin-bottom: 8px;
}
.kv-row {
  display: grid;
  grid-template-columns: 185px 1fr auto;
  gap: 8px;
  align-items: center;
  margin-bottom: 8px;
}
@media (max-width: 720px) {
  .form-grid { grid-template-columns: minmax(0, 1fr); }
  .ep-order-row { grid-template-columns: auto minmax(0, 1fr) auto; }
  .ep-order-row .catalog-picker { grid-column: 2 / -1; }
  .ep-order-row .inline-check { grid-column: 1 / 3; }
  .candidate-heading .sub-box-title { flex-basis: 100%; }
  .modal-footer { flex-wrap: wrap; }
}
</style>
