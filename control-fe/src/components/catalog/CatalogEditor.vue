<script setup>
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import { AlertTriangle, ArrowDown, ArrowUp, Compass, KeyRound, Plus, Trash2, X } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm } from '../../api/client.js'
import { bailianLocation, bailianOrigin, bailianRegions, selectBailianRegion } from '../../utils/bailian.js'
import { buildCredentialPatch, formatCredentialSummary, formatDateInput, isEpochDate } from '../../utils/format.js'
import { allProtocols, catalogEntityTabs, guestPriceHintMap, modelBadges, modelBadgesFor, toggleArrayItem } from './catalogOptions.js'

const { data, loadAll } = defineProps({ data: Object, loadAll: Function })
const emit = defineEmits(['toast', 'discover'])

const allModalities = ['text', 'image', 'audio', 'video']
const allCapabilities = ['streaming', 'tool-calling', 'reasoning', 'vision', 'prompt-caching', 'batch', 'async-task', 'realtime-websocket']

const editorDialog = ref(null)
const editorKind = ref('publications')
const editorIsNew = ref(true)
const editorError = ref('')
const saving = ref(false)
let revision = 0
let disposed = false
const prevModelReleaseDate = ref('')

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
  if (!(Number(modelForm.contextWindow) > 0)) missing.push('上下文窗口')
  if (!(Number(modelForm.maxOutputTokens) > 0)) missing.push('最大输出 Token')
  return missing.length ? `尚未填写${missing.join('和')}，启用预付费时可能导致预授权失败。` : ''
})
const provForm = reactive({
  id: '', name: '', baseUrl: '', apiKeyEnv: '', description: '',
  region: null, workspace: '',
  credAction: 'keep', managedApiKey: '', currentCredentialMode: 'none', currentCredentialMask: '', currentCredentialKeyVersion: '',
})
const regionAddress = computed(() => {
  if (!provForm.region) return ''
  try { return bailianOrigin(provForm.region, provForm.workspace) } catch { return '' }
})
const vendForm = reactive({ id: '', name: '', description: '', logoUrl: '' })

const matchingEndpointsForPub = computed(() =>
  data.endpoints.filter(e => !pubForm.modelId || e.modelId === pubForm.modelId),
)

async function loadEditorChoices(kind) {
  const choices = { publications: ['models', 'endpoints'], endpoints: ['providers', 'models'], models: ['vendors'] }
  if (saving.value) return false
  const current = ++revision
  try {
    const keys = choices[kind] || []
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

function clearManagedSecretInputs() {
  epForm.managedApiKey = ''
  provForm.managedApiKey = ''
}

function closeEditor() {
  revision++
  clearManagedSecretInputs()
  editorDialog.value?.close()
}

function discoverProviderModels() {
  const provider = { id: provForm.id, name: provForm.name }
  closeEditor()
  emit('discover', provider)
}

async function openCreate(kind) {
  if (!catalogEntityTabs.has(kind)) return
  if (!await loadEditorChoices(kind)) return
  editorKind.value = kind
  editorIsNew.value = true
  editorError.value = ''
  prevModelReleaseDate.value = ''
  if (kind === 'publications') {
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
    epForm.modelId = data.models[0]?.id || ''
    epForm.upstreamModel = ''
    epForm.providerEndpointId = ''
    epForm.protocols = ['openai-chat']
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
    provForm.region = null; provForm.workspace = ''
    provForm.credAction = 'keep'; provForm.managedApiKey = ''
    provForm.currentCredentialMode = 'none'; provForm.currentCredentialMask = ''; provForm.currentCredentialKeyVersion = ''
  } else {
    vendForm.id = ''; vendForm.name = ''; vendForm.description = ''; vendForm.logoUrl = ''
  }
  editorDialog.value?.showModal()
}

async function openEdit(kind, row) {
  if (!await loadEditorChoices(kind)) return
  editorKind.value = kind
  editorIsNew.value = false
  editorError.value = ''
  if (kind === 'publications') {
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
      endpointsText: (list || []).join(', '),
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

function movePubEp(idx, delta) {
  const [item] = pubForm.endpoints.splice(idx, 1)
  pubForm.endpoints.splice(idx + delta, 0, item)
}

function addPubEp() {
  const used = new Set(pubForm.endpoints.map(e => e.endpointId))
  const candidate = matchingEndpointsForPub.value.find(e => !used.has(e.id)) || data.endpoints.find(e => !used.has(e.id))
  pubForm.endpoints.push({ endpointId: candidate?.id || '', publicQuote: false })
}

function optText(raw, isEdit) {
  const trimmed = String(raw || '').trim()
  if (trimmed) return trimmed
  return isEdit ? '' : null
}

async function saveEditor() {
  if (saving.value || !hasPerm('catalog')) return
  const current = revision
  editorError.value = ''
  saving.value = true
  const isEdit = !editorIsNew.value
  try {
    if (editorKind.value === 'publications') {
      const id = pubForm.publicModel.trim()
      if (!id) throw new Error('请填写公开模型名')
      const apiEndpoints = {}
      for (const r of pubForm.apiEndpointsRows) {
        const list = r.endpointsText.split(',').map(s => s.trim()).filter(Boolean)
        if (r.api.trim() && list.length) apiEndpoints[r.api.trim()] = list
      }
      await controlApi.saveCatalog('publications', id, {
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
      if (!id) throw new Error('请填写 Endpoint ID')
      if (!epForm.protocols.length) throw new Error('请至少勾选一个开放协议')
      let capabilitySupport
      const capText = epForm.capabilitySupportText.trim()
      if (capText) {
        try { capabilitySupport = JSON.parse(capText) } catch { throw new Error('能力支持明细 (capabilitySupport) 不是合法 JSON') }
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
      await controlApi.saveCatalog('endpoints', id, payload)
      clearManagedSecretInputs()
    } else if (editorKind.value === 'models') {
      const id = modelForm.id.trim()
      if (!id) throw new Error('请填写型号 ID')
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
      await controlApi.saveCatalog('models', id, payload)
    } else if (editorKind.value === 'providers') {
      const id = provForm.id.trim()
      if (!id) throw new Error('请填写 Provider ID')
      if (editorIsNew.value && provForm.region && (!id.startsWith('bailian.') || !id.slice('bailian.'.length).trim())) {
        throw new Error('百炼供应商 ID 需保留 bailian. 前缀并填写唯一名称')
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
      if (!isEdit && (id.startsWith('bailian.') || id === 'bailian-beijing')) {
        const existing = await controlApi.listCatalog('providers')
        if (current !== revision || !hasPerm('catalog')) return
        if (existing.some(p => p.id === id)) throw new Error('该供应商 ID 已存在，请编辑已有供应商或换一个 ID。')
      }
      await controlApi.saveCatalog('providers', id, payload)
      clearManagedSecretInputs()
    } else {
      const id = vendForm.id.trim()
      if (!id) throw new Error('请填写 Vendor ID')
      await controlApi.saveCatalog('vendors', id, {
        name: vendForm.name.trim(),
        description: optText(vendForm.description, isEdit),
        logoUrl: optText(vendForm.logoUrl, isEdit),
      })
    }
    if (disposed) return
    const warning = modelLimitWarning.value
    closeEditor()
    await loadAll()
    if (warning) emit('toast', `型号已保存。${warning}`, 'warn')
    else emit('toast', '目录已保存，Gateway / Protocol 将在下一次 ETag 轮询生效')
  } catch (e) {
    if (current !== revision) return
    editorError.value = e.status === 409 ? `业务冲突 (409)：${e.message}` : e.message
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
  <dialog ref="editorDialog" class="modal modal-lg" @click.self="closeEditor" @cancel.prevent="closeEditor">
    <form class="modal-inner" @submit.prevent="saveEditor">
      <div class="modal-header">
        <h3>{{ editorIsNew ? '新增' : '编辑' }}{{ ({ publications: '公开模型发布', endpoints: '接入点 Endpoint', models: '模型库条目', providers: '供应商', vendors: '模型厂商' })[editorKind] || editorKind }}</h3>
        <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="closeEditor">
          <X :size="16" :stroke-width="1.8" />
        </button>
      </div>

      <div class="modal-body">
        <!-- Publications Form -->
        <template v-if="editorKind === 'publications'">
          <div class="form-grid">
            <div class="field"><label>公开模型名 (publicModel)</label><input v-model="pubForm.publicModel" class="input mono" :disabled="!editorIsNew" required placeholder="例如：deepseek-v4-pro" /></div>
            <div class="field">
              <label>底层型号 (modelId)</label>
              <select v-model="pubForm.modelId" class="select mono" required>
                <option v-for="m in data.models" :key="m.id" :value="m.id">{{ m.id }} · {{ m.displayName }}</option>
              </select>
            </div>
            <div class="field">
              <label>游客价格展示口径 (guestPriceMode)</label>
              <select v-model="pubForm.guestPriceMode" class="select">
                <option value="MIN">MIN · 最低价（前台展示「¥xx 起」）</option>
                <option value="AVG">AVG · 算术均价（前台展示「平均 ¥xx」）</option>
                <option value="MAX">MAX · 最高价（前台直接展示「¥xx」）</option>
                <option value="NONE">NONE · 隐藏价格（提示「登录后查看报价」）</option>
              </select>
            </div>
            <div class="field" style="justify-content: flex-end">
              <div style="display: flex; gap: 18px; padding-bottom: 6px">
                <label class="inline-check"><input v-model="pubForm.active" class="switch" type="checkbox" role="switch" /> <span>已上架</span></label>
                <label class="inline-check"><input v-model="pubForm.guestVisible" class="switch" type="checkbox" role="switch" /> <span>游客目录可见</span></label>
              </div>
            </div>
            <div v-if="pubForm.guestVisible" class="alert alert-info" style="grid-column: 1 / -1; display: flex; flex-direction: column; gap: 3px">
              <strong>{{ guestPriceHintMap[pubForm.guestPriceMode]?.title }}</strong>
              <span class="num">前台效果示例：{{ guestPriceHintMap[pubForm.guestPriceMode]?.preview }}</span>
              <span style="font-size: 11.5px; opacity: 0.85">{{ guestPriceHintMap[pubForm.guestPriceMode]?.note }}</span>
            </div>
            <div class="field"><label>授权客户组（逗号分隔）</label><input v-model="pubForm.groupIdsText" class="input mono" placeholder="growth-tier, enterprise-vip" /></div>
            <div class="field"><label>授权合同标签（逗号分隔）</label><input v-model="pubForm.contractTagsText" class="input mono" placeholder="standard-sla" /></div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">候选 Endpoint 有序路由列表</div>
              <button class="btn btn-sm" type="button" @click="addPubEp">
                <Plus :size="13" :stroke-width="2" />
                <span>添加候选渠道</span>
              </button>
            </div>
            <div v-for="(ep, idx) in pubForm.endpoints" :key="idx" class="ep-order-row">
              <span class="badge num">#{{ idx + 1 }}</span>
              <select v-model="ep.endpointId" class="select mono">
                <option v-for="cand in matchingEndpointsForPub.length ? matchingEndpointsForPub : data.endpoints" :key="cand.id" :value="cand.id">
                  {{ cand.id }} ({{ cand.providerId }})
                </option>
              </select>
              <label class="inline-check"><input v-model="ep.publicQuote" type="checkbox" /> <span>参与游客报价</span></label>
              <div style="display: flex; gap: 4px">
                <button class="btn btn-sm btn-icon" type="button" title="上移" :disabled="idx === 0" @click="movePubEp(idx, -1)">
                  <ArrowUp :size="13" :stroke-width="1.8" />
                </button>
                <button class="btn btn-sm btn-icon" type="button" title="下移" :disabled="idx === pubForm.endpoints.length - 1" @click="movePubEp(idx, 1)">
                  <ArrowDown :size="13" :stroke-width="1.8" />
                </button>
                <button class="btn btn-sm btn-danger btn-icon" type="button" title="删除" @click="pubForm.endpoints.splice(idx, 1)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </div>
            </div>
            <div v-if="!pubForm.endpoints.length" class="hint">上架状态至少需要绑定一个 Endpoint。</div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">按协议单独指定候选路由 (apiEndpoints，可选)</div>
              <button class="btn btn-sm" type="button" @click="pubForm.apiEndpointsRows.push({ api: 'openai-responses', endpointsText: '' })">
                <Plus :size="13" :stroke-width="2" />
                <span>添加协议覆盖</span>
              </button>
            </div>
            <div v-for="(r, idx) in pubForm.apiEndpointsRows" :key="idx" class="kv-row">
              <select v-model="r.api" class="select mono">
                <option v-for="pr in allProtocols" :key="pr" :value="pr">{{ pr }}</option>
              </select>
              <input v-model="r.endpointsText" class="input mono" placeholder="逗号分隔的有序 Endpoint ID" />
              <button class="btn btn-sm btn-danger btn-icon" type="button" title="移除" @click="pubForm.apiEndpointsRows.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
            <div v-if="!pubForm.apiEndpointsRows.length" class="hint">留空则所有已开放协议按上方默认 Endpoint 顺序路由。</div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">公开入参校验规则 (requestProfiles，可选)</div>
              <button class="btn btn-sm" type="button" @click="pubForm.requestProfilesRows.push({ key: 'openai-chat', value: 'deepseek-chat' })">
                <Plus :size="13" :stroke-width="2" />
                <span>添加校验规则</span>
              </button>
            </div>
            <div v-for="(r, idx) in pubForm.requestProfilesRows" :key="idx" class="kv-row">
              <select v-model="r.key" class="select mono">
                <option v-for="pr in allProtocols" :key="pr" :value="pr">{{ pr }}</option>
              </select>
              <input v-model="r.value" list="profile-list" class="input mono" placeholder="JSON Schema Profile 名，如 deepseek-chat" />
              <button class="btn btn-sm btn-danger btn-icon" type="button" title="移除" @click="pubForm.requestProfilesRows.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
            <datalist id="profile-list"><option v-for="pf in knownValidationProfiles" :key="pf" :value="pf" /></datalist>
            <div v-if="!pubForm.requestProfilesRows.length" class="hint">按协议绑定对客公布的 JSON Schema 入参校验规则（例如限制中转站不支持的字段）。</div>
          </div>
        </template>

        <!-- Endpoints Form -->
        <template v-else-if="editorKind === 'endpoints'">
          <div class="form-grid">
            <div class="field"><label>Endpoint ID</label><input v-model="epForm.id" class="input mono" :disabled="!editorIsNew" required placeholder="例如：backup-chat" /></div>
            <div class="field" style="justify-content: flex-end">
              <label class="inline-check" style="padding-bottom: 6px"><input v-model="epForm.enabled" type="checkbox" /> <span>启用该接入点 (enabled)</span></label>
            </div>
            <div class="field">
              <label>所属供应商 (providerId)</label>
              <select v-model="epForm.providerId" class="select mono" :disabled="!editorIsNew" required>
                <option v-for="p in data.providers" :key="p.id" :value="p.id">{{ p.id }} · {{ p.name }}</option>
              </select>
            </div>
            <div class="field">
              <label>所属型号 (modelId)</label>
              <select v-model="epForm.modelId" class="select mono" :disabled="!editorIsNew" required>
                <option v-for="m in data.models" :key="m.id" :value="m.id">{{ m.id }}</option>
              </select>
            </div>
            <div class="field"><label>上游模型名 (upstreamModel，可选)</label><input v-model="epForm.upstreamModel" class="input mono" placeholder="留空则使用型号默认 modelCode" /></div>
            <div class="field"><label>厂商推理接入点 ID (providerEndpointId)</label><input v-model="epForm.providerEndpointId" class="input mono" placeholder="如火山方舟 ep-xxxx，可选" /></div>
            <div class="field"><label>默认协议 Profile (profile，可选)</label><input v-model="epForm.profile" list="ep-profile-list" class="input mono" placeholder="如 deepseek-chat / bailian-chat" /></div>
            <div class="field">
              <label>流式自动补 include_usage</label>
              <select v-model="epForm.requestStreamUsage" class="select">
                <option value="default">跟随默认</option>
                <option value="true">强制开启 (true)</option>
                <option value="false">关闭 (false)</option>
              </select>
            </div>
            <div class="field" style="justify-content: flex-end; grid-column: 1 / -1">
              <label class="inline-check" style="padding-bottom: 6px">
                <input v-model="epForm.batchTimeoutReleaseConcurrency" type="checkbox" />
                <span>Batch 超时自动释放持久并发名额</span>
              </label>
            </div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px">
              <div class="sub-box-title" style="margin: 0; display: inline-flex; align-items: center; gap: 6px">
                <KeyRound :size="14" style="color: var(--accent)" />
                <span>上游 API 凭据（Endpoint 级覆盖，留空/清除后继承 Provider）</span>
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
                <label>凭据操作</label>
                <select v-model="epForm.credAction" class="select">
                  <option value="keep">{{ editorIsNew ? '继承所属 Provider 凭据（默认）' : '保留当前凭据（不改动）' }}</option>
                  <option value="managed">{{ epForm.currentCredentialMode === 'managed' ? '轮换托管加密 API Key' : '设置托管加密 API Key' }}</option>
                  <option value="env">使用环境变量名 (apiKeyEnv)</option>
                  <option v-if="!editorIsNew && epForm.currentCredentialMode !== 'inherit'" value="clear">清除覆盖（恢复继承 Provider）</option>
                </select>
              </div>
              <div v-if="epForm.credAction === 'managed'" class="field">
                <label>新托管 API Key（写专用，保存后立即清空）</label>
                <input
                  v-model="epForm.managedApiKey"
                  class="input mono"
                  type="password"
                  autocomplete="new-password"
                  placeholder="输入上游明文 API Key（1～8192 可见 ASCII）"
                  required
                />
              </div>
              <div v-else-if="epForm.credAction === 'env'" class="field">
                <label>环境变量名 (apiKeyEnv)</label>
                <input v-model="epForm.apiKeyEnv" class="input mono" placeholder="例如 DEEPSEEK_API_KEY_B" required />
              </div>
              <div v-else-if="epForm.credAction === 'clear'" class="field" style="justify-content: center">
                <div class="hint">保存后将{{ epForm.currentCredentialMode === 'managed' ? '提交 clearManagedApiKey:true 清除托管密文' : '清空环境变量覆盖' }}，该 Endpoint 恢复继承所属 Provider 的凭据。</div>
              </div>
            </div>
          </div>
          <div v-if="!editorIsNew" class="alert alert-info">已创建的 Endpoint 不可变更 providerId 与 modelId（历史采购账单依赖原绑定）。</div>
          <div class="sub-box">
            <div class="sub-box-title">支持开放协议（多选）</div>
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
              <div class="sub-box-title" style="margin: 0">渠道协议转换规则 (protocolConversions，可选)</div>
              <button class="btn btn-sm" type="button" @click="epForm.protocolConversions.push({ inboundProtocol: 'anthropic-messages', outboundProtocol: 'openai-chat' })">
                <Plus :size="13" :stroke-width="2" />
                <span>添加协议转换</span>
              </button>
            </div>
            <div v-for="(c, idx) in epForm.protocolConversions" :key="idx" class="kv-row">
              <select v-model="c.inboundProtocol" class="select mono">
                <option v-for="pr in allProtocols" :key="`in-${pr}`" :value="pr">入站: {{ pr }}</option>
              </select>
              <select v-model="c.outboundProtocol" class="select mono">
                <option v-for="pr in allProtocols" :key="`out-${pr}`" :value="pr">出站: {{ pr }}</option>
              </select>
              <button class="btn btn-sm btn-danger btn-icon" type="button" title="移除" @click="epForm.protocolConversions.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
            <div v-if="!epForm.protocolConversions.length" class="hint">发布后需由客户在团队与 Key 两级开启协议转换开关才会命中转换路由。</div>
          </div>

          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">渠道专属入参校验规则 (requestProfiles，可选)</div>
              <button class="btn btn-sm" type="button" @click="epForm.requestProfilesRows.push({ key: epForm.protocols[0] || 'openai-chat', value: '' })">
                <Plus :size="13" :stroke-width="2" />
                <span>添加渠道校验</span>
              </button>
            </div>
            <div v-for="(r, idx) in epForm.requestProfilesRows" :key="idx" class="kv-row">
              <select v-model="r.key" class="select mono">
                <option v-for="pr in epForm.protocols.length ? epForm.protocols : allProtocols" :key="pr" :value="pr">{{ pr }}</option>
              </select>
              <input v-model="r.value" list="ep-profile-list" class="input mono" placeholder="如 ark-chat / bailian-chat / relay-chat" />
              <button class="btn btn-sm btn-danger btn-icon" type="button" title="移除" @click="epForm.requestProfilesRows.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
            <datalist id="ep-profile-list"><option v-for="pf in knownValidationProfiles" :key="pf" :value="pf" /></datalist>
            <div v-if="!epForm.requestProfilesRows.length" class="hint">若需配置自定义出站请求头、时间生成器或 HTTP/SOCKS5 代理，请前往左侧「出站与信息隔离」。</div>
          </div>

          <div class="sub-box">
            <div class="sub-box-title">能力支持声明 (capabilitySupport JSON，可选)</div>
            <textarea v-model="epForm.capabilitySupportText" class="textarea mono" rows="3" placeholder='{"tools": true, "reasoning": true, "promptCaching": true}'></textarea>
          </div>
        </template>

        <!-- Models Form -->
        <template v-else-if="editorKind === 'models'">
          <div class="form-grid">
            <div class="field"><label>型号 ID</label><input v-model="modelForm.id" class="input mono" :disabled="!editorIsNew" required /></div>
            <div class="field">
              <label>模型厂商 (vendorId)</label>
              <select v-model="modelForm.vendorId" class="select mono" required>
                <option v-for="v in data.vendors" :key="v.id" :value="v.id">{{ v.id }} · {{ v.name }}</option>
              </select>
            </div>
            <div class="field"><label>展示名称 (displayName)</label><input v-model="modelForm.displayName" class="input" required /></div>
            <div class="field"><label>模型代码 (modelCode)</label><input v-model="modelForm.modelCode" class="input mono" placeholder="留空默认同 ID" /></div>
            <div class="field model-tags">
              <label for="model-tags">模型广场角标与标签（逗号分隔）</label>
              <div class="model-tag-controls">
                <div class="chip-grid" role="group" aria-label="模型广场角标" aria-describedby="model-badge-hint">
                  <label v-for="badge in modelBadges" :key="badge.tag" class="inline-check model-badge-choice">
                    <input type="checkbox" :checked="selectedBadges.includes(badge)" @change="toggleModelBadge(badge)" />
                    {{ badge.action || badge.label }} <span class="mono">{{ badge.tag }}</span>
                  </label>
                </div>
                <input id="model-tags" v-model="modelForm.tagsText" class="input mono" placeholder="reasoning, flagship"
                  @blur="modelForm.tagsText = modelTags.join(', ')" />
              </div>
              <span id="model-badge-hint" class="hint">综合推荐按「推荐、热门、上新」排序。卡片只显示一个角标，优先顺序为「推荐、新、热门」。近 30 天发布的模型也会显示「新」。</span>
            </div>
            <div class="field"><label>版本号 (version，可选)</label><input v-model="modelForm.version" class="input mono" placeholder="例如 2026-03" /></div>
            <div class="field">
              <label>分类 (category)</label>
              <select v-model="modelForm.category" class="select">
                <option value="chat">chat（对话推理）</option>
                <option value="image">image（图像）</option>
                <option value="video">video（视频）</option>
                <option value="realtime">realtime（实时语音）</option>
                <option value="embedding">embedding（向量嵌入）</option>
                <option value="rerank">rerank（语义重排）</option>
                <option value="audio">audio（语音合成/识别）</option>
              </select>
            </div>
            <div class="field">
              <label>生命周期 (lifecycle)</label>
              <select v-model="modelForm.lifecycle" class="select">
                <option value="active">active</option>
                <option value="preview">preview</option>
                <option value="deprecated">deprecated</option>
              </select>
            </div>
            <div class="field">
              <label for="model-context-window">上下文窗口（Token）</label>
              <input id="model-context-window" v-model="modelForm.contextWindow" class="input num" type="number" min="1" placeholder="留空为未知" />
            </div>
            <div class="field">
              <label for="model-output-limit">最大输出（Token）</label>
              <input id="model-output-limit" v-model="modelForm.maxOutputTokens" class="input num" type="number" min="1" placeholder="留空为未知" />
            </div>
            <div v-if="modelLimitWarning" class="alert alert-warn" role="status" style="grid-column: 1 / -1">
              <AlertTriangle :size="14" aria-hidden="true" style="vertical-align: -2px" />
              {{ modelLimitWarning }}可以先保存，稍后补充。
            </div>
            <div class="field"><label>上架日期 (YYYY-MM-DD)</label><input v-model="modelForm.releaseDate" class="input" type="date" /></div>
            <div class="field"><label>发布月份 (releaseMonth，可选)</label><input v-model="modelForm.releaseMonth" class="input mono" placeholder="例如 2026-03" /></div>
            <div class="field"><label>模型简介</label><input v-model="modelForm.description" class="input" /></div>
            <div class="field"><label>官方文档链接 (documentationUrl)</label><input v-model="modelForm.documentationUrl" class="input mono" placeholder="https://docs.example.com/..." /></div>
            <div class="field"><label>开源协议 / 许可 (license)</label><input v-model="modelForm.license" class="input mono" placeholder="MIT / Apache-2.0 / Commercial" /></div>
          </div>
          <div class="sub-box">
            <div class="sub-box-title">输入 / 输出模态</div>
            <div style="display: flex; gap: 18px; flex-wrap: wrap">
              <div>
                <div class="hint" style="margin-bottom: 5px">输入模态</div>
                <div class="chip-grid">
                  <button v-for="mod in allModalities" :key="`in-${mod}`" type="button" class="chip-toggle" :class="{ active: modelForm.inputModalities.includes(mod) }" @click="toggleArrayItem(modelForm.inputModalities, mod)">{{ mod }}</button>
                </div>
              </div>
              <div>
                <div class="hint" style="margin-bottom: 5px">输出模态</div>
                <div class="chip-grid">
                  <button v-for="mod in allModalities" :key="`out-${mod}`" type="button" class="chip-toggle" :class="{ active: modelForm.outputModalities.includes(mod) }" @click="toggleArrayItem(modelForm.outputModalities, mod)">{{ mod }}</button>
                </div>
              </div>
            </div>
          </div>
          <div class="sub-box">
            <div class="sub-box-title">支持能力</div>
            <div class="chip-grid">
              <button v-for="cap in allCapabilities" :key="cap" type="button" class="chip-toggle" :class="{ active: modelForm.capabilities.includes(cap) }" @click="toggleArrayItem(modelForm.capabilities, cap)">{{ cap }}</button>
            </div>
          </div>
        </template>

        <!-- Providers Form -->
        <template v-else-if="editorKind === 'providers'">
          <div class="form-grid">
            <div v-if="editorIsNew || provForm.region" class="field" style="grid-column: 1 / -1">
              <label for="provider-region">供应商与地域</label>
              <select id="provider-region" class="select" :value="provForm.region?.code || ''" :disabled="!editorIsNew"
                @change="selectBailianRegion(provForm, bailianRegions.find(r => r.code === $event.target.value) || null)">
                <option value="">通用或手动配置</option>
                <option v-for="r in bailianRegions" :key="r.code" :value="r.code">阿里云百炼 · {{ r.name }}</option>
              </select>
            </div>
            <div class="field">
              <label for="provider-id">供应商 ID</label>
              <input id="provider-id" v-model="provForm.id" class="input mono" :disabled="!editorIsNew" required
                :placeholder="provForm.region ? '例如 bailian.' + provForm.region.code : '例如 deepseek-official'" />
              <div v-if="editorIsNew && provForm.region" class="hint">已自动填写。同地域新增第二条线路时，可修改 bailian. 后面的名称。</div>
            </div>
            <div class="field"><label>显示名称</label><input v-model="provForm.name" class="input" required /></div>
            <div v-if="provForm.region" class="field" style="grid-column: 1 / -1">
              <label for="provider-workspace">业务空间 ID{{ provForm.region.shared ? '（推荐）' : '（必填）' }}</label>
              <input id="provider-workspace" v-model="provForm.workspace" class="input mono" :required="!provForm.region.shared"
                :readonly="!editorIsNew" maxlength="63" placeholder="从百炼控制台的业务空间管理中复制" />
              <div v-if="regionAddress" class="hint mono" style="overflow-wrap: anywhere">{{ regionAddress }}</div>
              <div class="hint" v-if="editorIsNew">请使用{{ provForm.region.name }}地域的 Key，模型和价格按该地域单独配置。{{ provForm.region.shared && !provForm.workspace ? '留空将使用共享域名。' : '' }}</div>
              <div class="hint" v-else>切换地域或业务空间请新增供应商，已有任务仍从原地址查询。</div>
            </div>
            <div v-else class="field" style="grid-column: 1 / -1">
              <label>默认 Base URL</label><input v-model="provForm.baseUrl" class="input mono" placeholder="https://api.example.com" />
              <div v-if="provForm.id === 'bailian-beijing'" class="hint">留空沿用部署地址，默认为北京。接入其他地域请新增供应商并选择地域。</div>
            </div>
          </div>
          <div class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px">
              <div class="sub-box-title" style="margin: 0; display: inline-flex; align-items: center; gap: 6px">
                <KeyRound :size="14" style="color: var(--accent)" />
                <span>供应商默认 API 凭据（数据库密文托管或环境变量）</span>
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
                <label>凭据操作</label>
                <select v-model="provForm.credAction" class="select">
                  <option value="keep">{{ editorIsNew ? (provForm.region ? '暂不设置（由接入点提供）' : '暂不设置（沿用默认配置）') : '保留当前凭据（不改动）' }}</option>
                  <option value="managed">{{ provForm.currentCredentialMode === 'managed' ? '轮换托管加密 API Key' : '设置托管加密 API Key' }}</option>
                  <option value="env">切回 / 使用环境变量 (apiKeyEnv)</option>
                  <option v-if="!editorIsNew && provForm.currentCredentialMode !== 'none'" value="clear">清除凭据配置</option>
                </select>
              </div>
              <div v-if="provForm.credAction === 'managed'" class="field">
                <label>新托管 API Key（写专用，保存后立即清空）</label>
                <input
                  v-model="provForm.managedApiKey"
                  class="input mono"
                  type="password"
                  autocomplete="new-password"
                  placeholder="输入供应商明文 API Key（1～8192 可见 ASCII）"
                  required
                />
              </div>
              <div v-else-if="provForm.credAction === 'env'" class="field">
                <label>环境变量名 (apiKeyEnv)</label>
                <input v-model="provForm.apiKeyEnv" class="input mono" :placeholder="provForm.region ? '例如 DASHSCOPE_API_KEY_' + provForm.region.code.toUpperCase().replaceAll('-', '_') : '例如 DEEPSEEK_API_KEY'" required />
              </div>
              <div v-else-if="provForm.credAction === 'clear'" class="field" style="justify-content: center">
                <div class="hint">保存后将{{ provForm.currentCredentialMode === 'managed' ? '提交 clearManagedApiKey:true 清除托管密文' : '提交空字符串清空 apiKeyEnv' }}。</div>
              </div>
            </div>
          </div>
          <div class="field"><label>说明</label><input v-model="provForm.description" class="input" /></div>
        </template>

        <!-- Vendors Form -->
        <template v-else>
          <div class="form-grid">
            <div class="field"><label>Vendor ID</label><input v-model="vendForm.id" class="input mono" :disabled="!editorIsNew" required placeholder="例如：deepseek" /></div>
            <div class="field"><label>厂商名称</label><input v-model="vendForm.name" class="input" required /></div>
            <div class="field" style="grid-column: 1 / -1"><label>厂商 Logo URL (logoUrl，可选)</label><input v-model="vendForm.logoUrl" class="input mono" placeholder="https://cdn.example.com/logos/deepseek.svg" /></div>
          </div>
          <div class="field"><label>说明</label><input v-model="vendForm.description" class="input" /></div>
        </template>

        <p v-if="editorError" class="alert alert-danger" role="alert" style="margin: 0">{{ editorError }}</p>
      </div>

      <div class="modal-footer" :style="{ justifyContent: (!editorIsNew && editorKind === 'providers' && hasPerm('catalog')) ? 'space-between' : 'flex-end' }">
        <button
          v-if="!editorIsNew && editorKind === 'providers' && hasPerm('catalog')"
          class="btn btn-soft"
          type="button"
          @click="discoverProviderModels"
        >
          <Compass :size="14" />
          <span>发现上游模型</span>
        </button>
        <div style="display: flex; gap: 8px">
          <button class="btn" type="button" @click="closeEditor">取消</button>
          <button class="btn btn-primary" type="submit" :disabled="saving || !hasPerm('catalog')">{{ saving ? '保存中…' : '保存变更' }}</button>
        </div>
      </div>
    </form>
  </dialog>
</template>

<style scoped src="./catalog.css"></style>
<style scoped>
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
.ep-order-row {
  display: grid;
  grid-template-columns: auto 1fr auto auto;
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
  .ep-order-row { grid-template-columns: 1fr; }
}
</style>
