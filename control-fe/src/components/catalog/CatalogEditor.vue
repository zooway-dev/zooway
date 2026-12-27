<script setup>
import { locale, tr } from '../../i18n/index.js'
import { CURRENCY_OPTIONS, ElAlert, ElButton, ElCheckbox, ElDatePicker, ElDisclosure, ElInput, ElOption, ElSegmented, ElSelect, ElSwitch, ElTag } from '../../utils/ui.js'
import { computed, nextTick, onBeforeUnmount, reactive, ref, shallowRef, useId, watch } from 'vue'
import { ArrowDown, ArrowUp, ArrowUpRight, Check, ChevronLeft, Compass, KeyRound, Plus, Trash2, X } from 'lucide-vue-next'
import CatalogPicker from './CatalogPicker.vue'
import ContextTip from '../../../../common-fe/src/components/ContextTip.vue'
import { explicitRoutes, publicationDraft, verifyMixedPreview } from './publicationDraft.js'
import MixedRoutesPreview from './MixedRoutesPreview.vue'
import { adminSession, controlApi, hasPerm, uuid } from '../../api/client.js'
import { useWorkspace } from '../../utils/workspace.js'
import { bailianLocation, bailianOrigin, bailianRegions, selectBailianRegion } from '../../utils/bailian.js'
import { azureAddress, azureDeployment, azureProtocols, azureSummary } from './azure.js'
import TokenLimitInput from '../../../../common-fe/src/components/TokenLimitInput.vue'
import { buildCredentialPatch, formatCredentialSummary, formatDateInput, formatTokenLimit, isEpochDate, parseOptionalPositiveInt } from '../../utils/format.js'
import { mergePurchaseReference, purchaseReference, referenceRates } from '../../utils/purchaseReference.js'
import { routeHash } from '../../utils/routeContext.js'
import { allProtocols, catalogEntityNames, defaultProtocolForModel, guestPriceHintMap, modelBadges, modelBadgesFor, protocolsForCategory, repeatedLabels, routeLabel, toggleArrayItem } from './catalogOptions.js'

const { data, loadAll, returnLabel, visible } = defineProps({
  data: Object, loadAll: Function, returnLabel: String, visible: { type: Boolean, default: true },
})
const emit = defineEmits(['toast', 'discover', 'open', 'close', 'busy'])
const packages = useWorkspace()

const licenses = ['Commercial', 'Apache-2.0', 'MIT', 'Llama Community', 'Proprietary']
const allModalities = ['text', 'image', 'audio', 'video']
const allCapabilities = ['streaming', 'tool-calling', 'reasoning', 'vision', 'prompt-caching', 'batch', 'async-task', 'realtime-websocket']
const COMMON_PROTOCOLS = ['openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini']
const modalityLabels = {
  get text() { return tr('文本') },
  get image() { return tr('图片') },
  get audio() { return tr('音频') },
  get video() { return tr('视频') },
}
const capabilityLabels = {
  get streaming() { return tr('流式输出') },
  get 'tool-calling'() { return tr('函数调用') },
  get reasoning() { return tr('深度思考') },
  get vision() { return tr('视觉理解') },
  get 'prompt-caching'() { return tr('提示词缓存') },
  get batch() { return tr('批处理') },
  get 'async-task'() { return tr('异步任务') },
  get 'realtime-websocket'() { return tr('实时语音') },
}
const categoryLabels = {
  get chat() { return tr('对话推理') },
  get image() { return tr('图像生成') },
  get 'image-generation'() { return tr('图像生成') },
  get video() { return tr('视频生成') },
  get 'video-generation'() { return tr('视频生成') },
  get realtime() { return tr('实时语音') },
  get embedding() { return tr('向量嵌入') },
  get rerank() { return tr('语义重排') },
  get audio() { return tr('语音合成/识别') },
  get 'speech-to-text'() { return tr('语音合成/识别') },
}
const badgeTagSet = new Set(modelBadges.flatMap(b => [b.tag, b.alias].filter(Boolean)))

const titleId = useId()
const active = ref(false)
const dirty = ref(false)
const departure = ref('')
const continueEditing = ref(null)
const editorBody = ref(null)
const discoverButton = ref(null)
let supplierScroll = 0
const editorKind = ref('publications')
const editorIsNew = ref(true)
const editorError = ref('')
const saving = ref(false)
const pubAdvancedOpen = ref(false)
const epAdvancedOpen = ref(false)
const epCostOpen = ref(false)
const modelAdvancedOpen = ref(false)
const showAllProtocols = ref(false)
const customTagDraft = ref('')
const canManage = computed(() => hasPerm('catalog'))
const canManageAccess = computed(() => hasPerm('catalog') && hasPerm('accounts'))
const canManagePricing = computed(() => hasPerm('pricing'))
const commercialPreset = computed(() => !['internal', 'solo'].includes(adminSession.sitePreset))
const editorTitle = computed(() => {
  const name = catalogEntityNames[editorKind.value]
  if (!canManage.value) return tr('查看{0}', name)
  return editorIsNew.value ? tr('新增{0}', name) : tr('编辑{0}', name)
})
let revision = 0
let disposed = false
const prevModelReleaseDate = ref('')
const choices = { publications: ['models', 'endpoints', 'providers'], endpoints: ['providers', 'models'], models: ['vendors'] }
// The dependency paths are acyclic. Each form can stay in memory while a child
// is open, so there is no need to copy (or persist) drafts containing credentials.
const parents = ref([])
const importTarget = ref(null)
const publishSource = ref(null)
const existingPublications = ref([])
const publishTargetMode = ref('new')
const selectedExistingPub = ref('')
const parentKind = computed(() => parents.value.at(-1)?.kind)

const knownValidationProfiles = [
  'openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini',
  'deepseek-chat', 'bailian-chat', 'bailian-responses', 'bailian-messages',
  'ark-chat', 'ark-responses', 'ark-messages', 'ark-kimi-chat', 'ark-system-one',
  'kimi-chat', 'kimi-responses', 'kimi-messages',
]

// Structured form states per entity kind
const pubForm = reactive({
  publicModel: '', modelId: '', active: true, openToAllTeams: false, guestVisible: false, guestPriceMode: 'NONE',
  allowMixedModels: false,
  badges: null, lifecycle: 'inherit',
  groupIdsText: '', contractTagsText: '', endpoints: [], requestProfilesRows: [], apiEndpointsRows: [],
})
const pubOpenOptions = computed(() => [
  { value: true, label: tr('全部团队可用') },
  { value: false, label: tr('仅显式授权团队') },
])
const publicationModel = computed(() => data.models?.find(item => item.id === pubForm.modelId))
const pubSelectedBadges = computed(() => modelBadgesFor(pubForm.badges ?? publicationModel.value?.tags))
function lifecycleLabel(value) {
  if (value === 'preview') return tr('预览中')
  if (value === 'deprecated') return tr('已弃用')
  if (value === 'active') return tr('正常使用')
  return value || tr('不显示')
}
function togglePubModelBadge(badge) {
  const next = pubSelectedBadges.value.map(item => item.tag)
  toggleArrayItem(next, badge.tag)
  pubForm.badges = next
}
const reviewed = ref(null)
const mixedPreview = computed(() => reviewed.value?.draft === JSON.stringify(pubForm) ? reviewed.value.preview : null)
const mixedPanel = ref(null)
const originalPublication = shallowRef(null)
const guestSettings = computed(() => originalPublication.value?.guestVisible ||
  commercialPreset.value && (adminSession.sitePreset !== 'b2b' || packages.value.growth))
const contractSettings = computed(() => adminSession.sitePreset === 'b2b' || packages.value.contracts &&
  (commercialPreset.value || originalPublication.value?.groupIds?.length || originalPublication.value?.contractTags?.length))
const confirmAll = ref(false)
const needsAllConfirmation = computed(() => {
  const previous = originalPublication.value
  return canManageAccess.value && pubForm.openToAllTeams && (!previous?.openToAllTeams || contractSettings.value &&
    (pubForm.groupIdsText !== (previous.groupIds || []).join(', ') || pubForm.contractTagsText !== (previous.contractTags || []).join(', ')))
})
watch(() => [pubForm.publicModel, pubForm.modelId, pubForm.openToAllTeams, pubForm.groupIdsText, pubForm.contractTagsText],
  () => { confirmAll.value = false }, { flush: 'sync' })
let publicationEdit = 0
const epForm = reactive({
  id: '', providerId: '', modelId: '', upstreamModel: '', providerEndpointId: '',
  protocols: [], enabled: true, profile: '', apiKeyEnv: '', requestStreamUsage: 'default',
  credAction: 'keep', managedApiKey: '', currentCredentialMode: 'inherit', currentCredentialMask: '', currentCredentialKeyVersion: '',
  requestProfilesRows: [],
  protocolConversions: [], // [{ inboundProtocol, outboundProtocol }]
  capabilitySupportText: '',
  batchTimeoutReleaseConcurrency: false,
})
const epCostForm = reactive({
  currency: 'CNY', cacheMiss: '', cacheHit: '', output: '',
  applyOnSave: false, dirty: false, state: '', cardId: '', source: '',
})
const modelCostForm = reactive({
  currency: 'CNY', cacheMiss: '', cacheHit: '', output: '', dirty: false,
})
let initialReference
let costCheck = 0

function formatRateTriple(form) {
  const parts = []
  if (String(form.cacheMiss ?? '').trim() !== '') parts.push(tr('输入 {0}', form.cacheMiss))
  if (String(form.cacheHit ?? '').trim() !== '') parts.push(tr('命中 {0}', form.cacheHit))
  if (String(form.output ?? '').trim() !== '') parts.push(tr('输出 {0}', form.output))
  return parts.length ? `${form.currency} · ${parts.join(' / ')}` : ''
}
const canCreatePurchase = computed(() => canManagePricing.value && canManage.value && epCostForm.state === 'unbound')
const epCostSummary = computed(() => {
  if (epCostForm.state === 'checking') return tr('正在核对…')
  if (epCostForm.state === 'failed') return tr('未能核对采购绑定')
  if (epCostForm.state === 'bound') return epCostForm.cardId
    ? tr('当前采购价卡 · {0}', epCostForm.cardId) : tr('已有采购绑定或预约')
  const triple = formatRateTriple(epCostForm)
  if (!triple) return tr('未配置（可随时在价目与定价中补充）')
  if (epCostForm.applyOnSave) return tr('将同步写入 · {0}', triple)
  return epCostForm.source === 'model' ? tr('已继承型号参考价 · {0}', triple) : triple
})
const modelCostSummary = computed(() => formatRateTriple(modelCostForm))
function loadModelCost(row) {
  initialReference = canManagePricing.value ? row.purchaseReference : null
  const price = canManagePricing.value && purchaseReference(row.id, initialReference)
  modelCostForm.currency = price?.currency || 'CNY'
  for (const key of referenceRates) modelCostForm[key] = price?.[key] ?? ''
  modelCostForm.dirty = false
}
function referenceChanges() {
  const patch = {}
  for (const key of ['currency', ...referenceRates]) {
    const value = modelCostForm[key].trim()
    if (!initialReference || value !== (initialReference[key] ?? '')) patch[key] = value
  }
  mergePurchaseReference(initialReference, patch)
  return patch
}
function markModelCostEdited() {
  modelCostForm.dirty = true
  dirty.value = true
}
function prefillEndpointCostFromModel(modelId) {
  if (epCostForm.dirty) return
  const shared = data.models?.find(model => model.id === modelId)?.purchaseReference
  const price = canManagePricing.value && purchaseReference(modelId, shared)
  epCostForm.currency = price?.currency || 'CNY'
  for (const key of referenceRates) epCostForm[key] = price?.[key] ?? ''
  epCostForm.source = price ? 'model' : ''
  epCostForm.applyOnSave = false
}
function markEndpointCostEdited() {
  epCostForm.dirty = true
  epCostForm.source = ''
  dirty.value = true
}
function resetCostCheck() {
  costCheck++
  epCostForm.state = ''
  epCostForm.cardId = ''
  epCostForm.applyOnSave = false
}
async function purchaseBindings(id) {
  const rows = await controlApi.listPricingHistory('endpoints', id)
  if (!Array.isArray(rows) || rows.some(row => row.endpointId !== id || !['PURCHASE', 'SALE'].includes(row.purpose))) {
    throw new Error(tr('未能核对采购绑定'))
  }
  return rows.filter(row => row.purpose === 'PURCHASE')
}
async function checkEndpointCost() {
  const id = epForm.id.trim()
  if (!canManagePricing.value || !id || epCostForm.state === 'checking') return
  const check = ++costCheck
  const editing = !editorIsNew.value
  epCostForm.state = 'checking'
  epCostForm.applyOnSave = false
  try {
    const [bindings, costs] = await Promise.all([purchaseBindings(id), editing ? controlApi.getEndpointCosts(null, id) : null])
    if (disposed || check !== costCheck || !canManagePricing.value) return
    const current = costs?.find(row => row.endpointId === id)
    if (editing && !current) throw new Error(tr('未能核对采购绑定'))
    epCostForm.cardId = current?.cardId || ''
    epCostForm.state = bindings.length || current?.cardId ? 'bound' : 'unbound'
    if (editing && epCostForm.state === 'unbound') prefillEndpointCostFromModel(epForm.modelId)
  } catch {
    if (!disposed && check === costCheck) epCostForm.state = 'failed'
  }
}
function openEndpointCost(open) {
  if (open && !epCostForm.state) checkEndpointCost()
}
function purchaseDraft() {
  if (!epCostForm.applyOnSave) return null
  if (!canCreatePurchase.value) throw new Error(tr('未能核对采购绑定'))
  const rates = Object.fromEntries(referenceRates.map(key => [key, epCostForm[key].trim()]))
  if (referenceRates.some(key => !rates[key])) {
    throw new Error(tr('同步写入采购成本时，请填写非负的未命中输入、缓存命中输入与输出单价'))
  }
  const currency = epCostForm.currency
  mergePurchaseReference(null, { currency, ...rates })
  return { currency, multiplier: '1', rates: { ...rates, cacheWrite: null, cacheWrite1h: null, native: {} } }
}
async function createPurchase(id, draft) {
  let created = false
  try {
    const [current, bindings] = await Promise.all([controlApi.catalogDetail('endpoints', id), purchaseBindings(id)])
    if (disposed || !canCreatePurchase.value) return
    if (bindings.length || current?.modelId !== epForm.modelId || current.providerId !== epForm.providerId ||
        current.catalogRevision == null) throw new Error(tr('配置已变化，请刷新后重新确认。'))
    const cardId = 'buy-' + id
    const stamp = await controlApi.publishPricing('cards', { id: cardId, createOnly: true }, draft)
    created = true
    if (disposed || !canCreatePurchase.value) return
    if (!stamp?.versionId) throw new Error(tr('配置已变化，请刷新后重新确认。'))
    await controlApi.publishPricing('endpoints', {
      id, purpose: 'PURCHASE', createOnly: true,
      expectedCatalogRevision: current.catalogRevision, expectedCardVersionId: stamp.versionId,
    }, { mode: 'CARD', cardId })
  } catch (error) {
    return created ? tr('接入模型和价卡已保存，请到定价页核对绑定。{0}', error.message)
      : tr('接入模型已保存，请到定价页核对采购价。{0}', error.message)
  }
}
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
const customModelTags = computed(() => modelTags.value.filter(tag => !badgeTagSet.has(tag)))

function toggleModelBadge(badge) {
  const next = selectedBadges.value.includes(badge)
    ? modelTags.value.filter(tag => tag !== badge.tag && tag !== badge.alias)
    : [...modelTags.value, badge.tag]
  modelForm.tagsText = next.join(', ')
}

function addCustomTag() {
  const raw = customTagDraft.value.trim()
  if (!raw) return
  const incoming = raw.replaceAll('，', ',').split(',').map(tag => tag.trim().toLowerCase()).filter(Boolean)
  if (incoming.length) {
    modelForm.tagsText = [...new Set([...modelTags.value, ...incoming])].join(', ')
  }
  customTagDraft.value = ''
}

function removeCustomTag(tag) {
  modelForm.tagsText = modelTags.value.filter(item => item !== tag).join(', ')
}

const pubAdvancedCount = computed(() => {
  let count = 0
  if (pubForm.badges !== null || pubForm.lifecycle !== 'inherit') count++
  if (contractSettings.value && pubForm.groupIdsText.trim()) count++
  if (contractSettings.value && pubForm.contractTagsText.trim()) count++
  if (packages.value.routing && pubForm.apiEndpointsRows.length > 0) count++
  if (packages.value.routing && pubForm.requestProfilesRows.length > 0) count++
  return count
})

const pubGuestSummary = computed(() => {
  if (!pubForm.guestVisible) return tr('游客展示 · 不展示')
  if (pubForm.guestPriceMode === 'NONE') return tr('游客展示 · 展示 · 不展示价格')
  if (pubForm.guestPriceMode === 'AVG') return tr('游客展示 · 展示均价')
  if (pubForm.guestPriceMode === 'MAX') return tr('游客展示 · 展示最高价')
  return tr('游客展示 · 展示最低价')
})

const pubAdvancedSummary = computed(() => {
  const parts = []
  if (canManageAccess.value) {
    parts.push(pubForm.openToAllTeams ? tr('全部团队可用') : tr('仅显式授权团队'))
  }
  if (guestSettings.value) {
    parts.push(pubGuestSummary.value)
  }
  if (pubSelectedBadges.value.length) parts.push(pubSelectedBadges.value.map(b => b.label).join('/'))
  else if (pubForm.badges !== null) parts.push(tr('不显示角标'))
  if (pubForm.lifecycle !== 'inherit') parts.push(lifecycleLabel(pubForm.lifecycle === 'hidden' ? '' : pubForm.lifecycle))
  if (pubForm.groupIdsText.trim()) parts.push(tr('已限客户组'))
  if (pubForm.contractTagsText.trim()) parts.push(tr('已限合同标签'))
  if (packages.value.routing && pubForm.apiEndpointsRows.length > 0) parts.push(tr('{0} 条协议路由', pubForm.apiEndpointsRows.length))
  if (packages.value.routing && pubForm.requestProfilesRows.length > 0) parts.push(tr('{0} 条入参校验', pubForm.requestProfilesRows.length))
  return parts.join(' · ')
})

const advancedRoutes = computed(() => pubForm.endpoints.length > 1 || pubForm.apiEndpointsRows.length > 0 || pubForm.allowMixedModels)
const lockedRoutes = computed(() => !packages.value.routing && advancedRoutes.value && !publishSource.value)
const publishModeOptions = computed(() => [
  { value: 'new', label: tr('发布为新公开模型') },
  { value: 'existing', label: tr('加入已有公开模型') },
])
const compatiblePublications = computed(() => {
  const ep = publishSource.value
  if (!ep) return []
  const all = existingPublications.value || []
  return [...all].sort((a, b) =>
    Number(b.modelId === ep.modelId) - Number(a.modelId === ep.modelId)
    || String(a.publicModel || '').localeCompare(String(b.publicModel || '')))
})
function publishTargetLabel(pub) {
  const count = tr('{0} 条线路', pub.endpoints?.length || 0)
  const cross = publishSource.value?.modelId && pub.modelId && pub.modelId !== publishSource.value.modelId
  return cross
    ? `${pub.publicModel} · ${pub.modelId} (${tr('跨型号')} · ${count})`
    : `${pub.publicModel} · ${pub.modelId} (${count})`
}
const publishSourceLabel = computed(() => {
  const ep = publishSource.value
  if (!ep) return ''
  const prov = providerById.value.get(ep.providerId)
  const provName = (locale.value === 'en' && prov?.localized?.name) || prov?.name || ep.providerId
  const modelName = ep.upstreamModel || ep.modelId
  return [provName, modelName].filter(Boolean).join(' · ')
})
const sourceAlreadyInTarget = computed(() =>
  publishTargetMode.value === 'existing' &&
  Boolean(publishSource.value?.id) &&
  Boolean(originalPublication.value?.endpoints?.some(link => link.endpointId === publishSource.value.id)),
)
const hiddenRules = computed(() => lockedRoutes.value ||
  (!packages.value.routing && pubForm.requestProfilesRows.length > 0) ||
  (!contractSettings.value && (pubForm.groupIdsText.trim() || pubForm.contractTagsText.trim())))
const selectedEndpointModel = computed(() => (data.models || []).find(m => m.id === epForm.modelId))
const endpointModelCode = computed(() => selectedEndpointModel.value?.modelCode || selectedEndpointModel.value?.id || '')
const modelPickerItems = computed(() => (data.models || []).map(model => {
  const title = model.localized?.displayName || model.displayName || model.name || model.id
  const code = model.modelCode || model.id
  return {
    ...model,
    displayName: code && code !== title && code !== model.id ? `${title} (${code})` : title,
  }
}))
const endpointCategoryLabel = computed(() => {
  const key = String(selectedEndpointModel.value?.category || '').trim().toLowerCase()
  return key && Object.hasOwn(categoryLabels, key) ? categoryLabels[key] : ''
})
const endpointAzure = computed(() => providerById.value.get(epForm.providerId)?.providerAuth?.azure)
const categoryProtocols = computed(() => endpointAzure.value
  ? azureProtocols(endpointAzure.value) : protocolsForCategory(selectedEndpointModel.value?.category))
const endpointProtocolPool = computed(() => [...new Set([...categoryProtocols.value, ...epForm.protocols])])
const visibleProtocols = computed(() => (
  showAllProtocols.value || endpointProtocolPool.value.length <= 5
    ? endpointProtocolPool.value
    : endpointProtocolPool.value.filter(pr => COMMON_PROTOCOLS.includes(pr) || epForm.protocols.includes(pr))
))
const hiddenProtocolCount = computed(() => endpointProtocolPool.value.length - visibleProtocols.value.length)

const showPublicQuoteOption = computed(() => (
  pubForm.guestVisible && pubForm.guestPriceMode !== 'NONE' &&
    (pubAdvancedOpen.value || commercialPreset.value && (pubForm.endpoints.length > 1 || adminSession.sitePreset === 'b2c'))
))

const epCredSummary = computed(() => formatCredentialSummary({
  credentialMode: epForm.currentCredentialMode,
  credentialMask: epForm.currentCredentialMask,
  credentialKeyVersion: epForm.currentCredentialKeyVersion,
  apiKeyEnv: epForm.apiKeyEnv,
}, true))

function badgeTagType(cls) {
  if (cls === 'badge-ok') return 'success'
  if (cls === 'badge-warn') return 'warning'
  if (cls === 'badge-danger') return 'danger'
  if (cls === 'badge-brand' || cls === 'badge-info') return 'primary'
  return 'info'
}

const streamUsageOptions = computed(() => [
  { value: 'default', label: tr('跟随默认') },
  { value: 'true', label: tr('开启') },
  { value: 'false', label: tr('关闭') },
])

const epAdvancedCount = computed(() => {
  let count = 0
  if ((!editorIsNew.value && epForm.currentCredentialMode !== 'inherit') || epForm.credAction !== 'keep') count++
  if (epForm.providerEndpointId.trim()) count++
  if (epForm.profile.trim()) count++
  if (epForm.requestStreamUsage !== 'default') count++
  if (epForm.batchTimeoutReleaseConcurrency) count++
  if (epForm.protocolConversions.length > 0) count++
  if (epForm.requestProfilesRows.length > 0) count++
  if (epForm.capabilitySupportText.trim()) count++
  return count
})

const epAdvancedSummary = computed(() => {
  const parts = []
  if (epForm.credAction === 'managed') parts.push(tr('将覆盖托管密钥'))
  else if (epForm.credAction === 'env') parts.push(tr('将覆盖环境变量'))
  else if (epForm.credAction === 'clear') parts.push(tr('将恢复沿用供应商凭据'))
  else if (!editorIsNew.value && epForm.currentCredentialMode !== 'inherit') parts.push(epCredSummary.value.badgeLabel)
  else parts.push(tr('沿用供应商凭据'))
  if (epForm.requestStreamUsage === 'true') parts.push(tr('流式用量强制开启'))
  else if (epForm.requestStreamUsage === 'false') parts.push(tr('流式用量已关闭'))
  if (epForm.batchTimeoutReleaseConcurrency) parts.push(tr('Batch 超时释放并发'))
  if (epForm.protocolConversions.length > 0) parts.push(tr('{0} 条协议转换', epForm.protocolConversions.length))
  if (epForm.providerEndpointId.trim()) parts.push(tr('厂商接入点 {0}', epForm.providerEndpointId.trim()))
  if (epForm.requestProfilesRows.length > 0) parts.push(tr('{0} 条入参校验', epForm.requestProfilesRows.length))
  if (epForm.capabilitySupportText.trim()) parts.push(tr('已覆盖能力声明'))
  return parts.join(' · ')
})

const modelAdvancedCount = computed(() => {
  let count = 0
  if (modelForm.modelCode.trim() && modelForm.modelCode !== modelForm.id) count++
  if (modelForm.releaseMonth.trim()) count++
  if (modelForm.description.trim()) count++
  if (selectedBadges.value.length > 0) count++
  if (modelForm.lifecycle && modelForm.lifecycle !== 'active') count++
  if (modelForm.version.trim()) count++
  if (modelForm.documentationUrl.trim()) count++
  if (modelForm.license.trim()) count++
  return count
})

const modelAdvancedSummary = computed(() => {
  const parts = []
  if (canManagePricing.value && modelCostSummary.value) parts.push(tr('参考价 · {0}', modelCostSummary.value))
  if (selectedBadges.value.length) parts.push(selectedBadges.value.map(b => b.label).join('/'))
  if (modelForm.lifecycle === 'preview') parts.push(tr('预览中'))
  else if (modelForm.lifecycle === 'deprecated') parts.push(tr('已弃用'))
  if (!parts.length && modelAdvancedCount.value > 0) return tr('已配置 {0} 项', modelAdvancedCount.value)
  return parts.join(' · ')
})

// 对比回填后的表单，只改标签时不把生命周期等字段的界面默认值写回目录。
let initialModelFields
let initialModelTags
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
  azure: false, savedAzure: null, savedOrigin: '', savedRevision: null,
  authHeader: '', savedAuthHeader: '',
  region: null, workspace: '', suggestedName: '',
  credAction: 'keep', managedApiKey: '', currentCredentialMode: 'none', currentCredentialMask: '', currentCredentialKeyVersion: '',
})
const factoryProviders = new Set(['deepseek-official', 'kimi-official', 'bailian-beijing', 'volcengine-ark-beijing',
  'amazon-bedrock', 'google-vertex', 'openrouter', 'google-official', 'anthropic-official'])
const customProvider = computed(() => !provForm.azure && !provForm.region && !factoryProviders.has(provForm.id.trim()) &&
  !provForm.id.trim().startsWith('bailian.'))
const showAuthHeader = computed(() => customProvider.value && (['managed', 'env'].includes(provForm.credAction) ||
  provForm.credAction === 'keep' && ['managed', 'env'].includes(provForm.currentCredentialMode)))
watch(customProvider, enabled => {
  if (enabled) return
  provForm.authHeader = ''
  if (provForm.credAction === 'anonymous') provForm.credAction = 'keep'
})
const regionAddress = computed(() => {
  if (!provForm.region) return ''
  try { return bailianOrigin(provForm.region, provForm.workspace) } catch { return '' }
})
const resource = computed(() => provForm.azure ? azureAddress(provForm.baseUrl, provForm.savedAzure?.version) : null)
const azureAliases = ref([])
const aliasesUnavailable = ref(false)
const azureAlias = computed(() => provForm.credAction.startsWith('identity:') ? provForm.credAction.slice(9)
  : provForm.credAction === 'keep' ? provForm.savedAzure?.identity || '' : '')
watch(() => active.value && editorKind.value === 'providers' && resource.value?.host, (host, prior, invalidate) => {
  azureAliases.value = []
  aliasesUnavailable.value = false
  if (prior && provForm.azure && active.value && editorKind.value === 'providers') {
    provForm.managedApiKey = provForm.apiKeyEnv = ''
    if (provForm.credAction.startsWith('identity:')) provForm.credAction = 'managed'
  }
  if (!host || !canManage.value) return
  let current = true
  invalidate(() => { current = false })
  controlApi.azureIdentities(host).then(result => {
    if (current) azureAliases.value = result.aliases.filter(azureDeployment)
  }).catch(() => { if (current) aliasesUnavailable.value = true })
})

function switchConnection(azure) {
  provForm.azure = azure
  provForm.managedApiKey = provForm.apiKeyEnv = provForm.authHeader = ''
  provForm.credAction = 'managed'
  if (!provForm.id && azure) provForm.id = 'azure-' + uuid()
}

const providerAuthHeaderHint = computed(() => {
  if (provForm.azure) {
    if (!resource.value?.host) return tr('身份选项仅显示已授权给该资源的别名。')
    if (azureAlias.value && provForm.credAction !== 'keep') return tr('保存后将清除供应商原密钥，改用身份 {0}。', azureAlias.value)
    if (aliasesUnavailable.value) return tr('暂时无法查询身份，请重试或使用资源 API Key。')
    return azureAlias.value ? tr('当前使用身份 {0}。', azureAlias.value) : tr('资源 API Key 仅通过 api-key 请求头发送。')
  }
  if (provForm.credAction === 'anonymous') return tr('保存后清除供应商密钥，连接此供应商时不发送认证信息。')
  if (provForm.credAction === 'keep' && provForm.currentCredentialMode === 'anonymous') return tr('此供应商使用免密连接。')
  if (showAuthHeader.value && provForm.authHeader.trim()) return tr('直接用此请求头发送密钥，不添加 Bearer 前缀。')
  const id = String(provForm.id || '').toLowerCase()
  const url = String(provForm.baseUrl || '').toLowerCase()
  if (id === 'google-official' || url.includes('googleapis.com')) {
    return tr('默认出站认证头：x-goog-api-key（OpenAI 兼容接口使用 Authorization: Bearer）')
  }
  if (id === 'anthropic-official' || url.includes('anthropic.com')) {
    return tr('默认出站认证头：x-api-key（OpenAI 兼容接口使用 Authorization: Bearer）')
  }
  return tr('默认出站认证头：Authorization: Bearer <API Key>（Anthropic 原生接口用 x-api-key，Google Gemini 原生接口用 x-goog-api-key）')
})
const vendForm = reactive({ id: '', name: '', description: '', logoUrl: '' })

const providerById = computed(() => new Map((data.providers || []).map(p => [p.id, p])))
watch(() => epForm.providerId, () => {
  if (!editorIsNew.value || !endpointAzure.value || editorKind.value !== 'endpoints') return
  epForm.protocols = ['openai-chat']
  epForm.providerEndpointId = ''
  if (endpointAzure.value.identity) {
    epForm.credAction = 'keep'
    epForm.managedApiKey = epForm.apiKeyEnv = ''
  }
})
function decorateEndpoint(ep) {
  const prov = providerById.value.get(ep.providerId)
  const provName = (locale.value === 'en' && prov?.localized?.name) || prov?.name || ep.providerId
  if (!packages.value.routing) return { ...ep, displayName: routeLabel(ep, provName) }
  if (pubForm.allowMixedModels) return { ...ep, displayName: [provName, ep.modelId].filter(Boolean).join(' · ') }
  return provName ? { ...ep, displayName: provName } : ep
}
const endpointsById = computed(() => new Map((data.endpoints || []).map(ep => [ep.id, ep])))
const mixed = computed(() => (packages.value.routing || Boolean(publishSource.value)) && pubForm.endpoints.some(link => {
  const ep = endpointsById.value.get(link.endpointId)
  return ep && ep.modelId !== pubForm.modelId
}))
const matchingEndpoints = computed(() => (data.endpoints || []).filter(e =>
  e.modelId === pubForm.modelId || pubForm.allowMixedModels && pubForm.modelId && (usedEndpointIds.value.has(e.id) ||
    e.enabled && e.validationStatus === 'passed' && COMMON_PROTOCOLS.some(api =>
      e.protocols?.includes(api) && e.approvedProtocols?.includes(api)))).map(decorateEndpoint))
const usedEndpointIds = computed(() => new Set(pubForm.endpoints.map(row => row.endpointId)))
const ambiguousRoutes = computed(() => packages.value.routing ? new Set()
  : repeatedLabels(matchingEndpoints.value, ep => ep.displayName))
const unusedEndpoints = computed(() => endpointOptions())
function endpointOptions(currentId) {
  return matchingEndpoints.value.filter(e => e.id === currentId ||
    !usedEndpointIds.value.has(e.id) && !ambiguousRoutes.value.has(e.displayName))
}
const routeProtocols = allProtocols.filter(api => api !== 'bedrock-converse')
const routesByModel = new Map()

function routeChoices(api) {
  return matchingEndpoints.value.filter(ep => usedEndpointIds.value.has(ep.id)
    && (ep.modelId === pubForm.modelId || COMMON_PROTOCOLS.includes(api) && ep.approvedProtocols?.includes(api) && ep.protocols?.includes(api))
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
    if (invalid.length) throw new Error(packages.value.routing
      ? tr('请检查 {0} 路由中的无效接入点：{1}', api, invalid.join(', ')) : tr('线路配置不一致，请在路由治理中核对。'))
    routes[api] = [...endpointIds]
  }
  return routes
}

function selectModel(id) {
  if (pubForm.modelId === id) return
  // Each primary model owns a separate draft, including its candidate consent.
  routesByModel.set(pubForm.modelId, { endpoints: pubForm.endpoints, apiEndpointsRows: pubForm.apiEndpointsRows,
    allowMixedModels: pubForm.allowMixedModels })
  const draft = routesByModel.get(id)
  pubForm.modelId = id
  pubForm.allowMixedModels = draft?.allowMixedModels || false
  pubForm.endpoints = draft?.endpoints || []
  pubForm.apiEndpointsRows = draft?.apiEndpointsRows || []
}

function selectEndpointModel(id) {
  epForm.modelId = id
  if (!editorIsNew.value) return
  epCostForm.applyOnSave = false
  const allowed = new Set(categoryProtocols.value)
  const kept = epForm.protocols.filter(pr => allowed.has(pr))
  epForm.protocols = kept.length ? kept : [defaultProtocolForModel(selectedEndpointModel.value, epForm.providerId)]
  showAllProtocols.value = false
  prefillEndpointCostFromModel(id)
}

// Refresh choice labels only. Editing and saving always use the original fields.
watch(locale, () => {
  if (active.value) loadEditorChoices(editorKind.value, parents.value)
})
watch(saving, value => emit('busy', value), { flush: 'sync' })
watch(() => epForm.id, resetCostCheck, { flush: 'sync' })
watch([() => packages.value.routing, () => packages.value.contracts], () => {
  publicationEdit++
  reviewed.value = null
  if (!packages.value.routing) epForm.managedApiKey = ''
}, { flush: 'sync' })
watch(pubForm, () => {
  publicationEdit++
  reviewed.value = null
  if (active.value) dirty.value = true
}, { flush: 'sync' })
watch([epForm, provForm, modelForm, vendForm], () => {
  if (active.value) dirty.value = true
}, { flush: 'sync' })

function cancelPending() {
  if (!saving.value) revision++
}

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

function closeEditor(cancel = false) {
  if (saving.value) return
  if (departure.value) departure.value = ''
  else if (returnLabel && dirty.value && !cancel) {
    departure.value = 'discard'
    nextTick(() => continueEditing.value?.$el?.focus())
  } else finishEditor()
}

function finishEditor() {
  revision++
  departure.value = ''
  const parent = parents.value.pop()
  if (parent) {
    const child = editorKind.value
    clearManagedSecretInputs(child)
    editorKind.value = parent.kind
    editorIsNew.value = parent.isNew
    editorError.value = parent.error
    dirty.value = parent.dirty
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
  publishSource.value = null
  existingPublications.value = []
  publishTargetMode.value = 'new'
  selectedExistingPub.value = ''
  active.value = false
  const trigger = importTarget.value?.trigger
  importTarget.value = null
  emit('close')
  nextTick(() => {
    if (disposed || active.value || !trigger?.isConnected) return
    trigger.focus({ preventScroll: true })
    trigger.scrollIntoView({ block: 'nearest' })
  })
}

function discoverProviderModels(confirmed = false) {
  if (saving.value || !canManage.value || editorIsNew.value || editorKind.value !== 'providers') return
  if (dirty.value && !confirmed) {
    departure.value = 'discovery'
    return
  }
  departure.value = ''
  supplierScroll = editorBody.value?.scrollTop || 0
  emit('discover', { id: provForm.id }, dirty.value)
}

function focusProvider() {
  if (editorBody.value) editorBody.value.scrollTop = supplierScroll
  discoverButton.value?.$el?.focus({ preventScroll: true })
}

function createRelated(kind, route) {
  if (!choices[editorKind.value]?.includes(kind)) return
  if (editorKind.value === 'endpoints' && (!editorIsNew.value || (parentKind.value && kind === 'models'))) return
  if (kind === 'endpoints' && !pubForm.modelId) return
  return openCreate(kind, true, undefined, route)
}

async function openCreate(kind, related = false, accept, route) {
  if (!Object.hasOwn(catalogEntityNames, kind) || !hasPerm('catalog')) return
  const trigger = globalThis.document?.activeElement
  const request = revision + 1
  if (!await loadEditorChoices(kind) || request !== revision || !hasPerm('catalog')) return
  if (trigger && !trigger.isConnected) return
  if (!related) {
    importTarget.value = accept ? { accept, trigger } : null
    publishSource.value = null
    existingPublications.value = []
    publishTargetMode.value = 'new'
    selectedExistingPub.value = ''
  }
  if (related) {
    parents.value.push({
      kind: editorKind.value, isNew: editorIsNew.value, route,
      error: editorError.value, dirty: dirty.value, scroll: editorBody.value?.scrollTop || 0,
    })
  }
  editorKind.value = kind
  editorIsNew.value = true
  departure.value = ''
  editorError.value = ''
  if (kind === 'publications') {
    const modelId = data.models[0]?.id || ''
    const routes = data.endpoints.filter(e => e.modelId === modelId)
    const firstEp = packages.value.routing || routes.length === 1 ? routes[0] : null
    fillPublication(publicationDraft(modelId, firstEp?.id))
    pubAdvancedOpen.value = false
  } else if (kind === 'endpoints') {
    epForm.id = packages.value.routing ? '' : 'route-' + uuid()
    epForm.providerId = data.providers[0]?.id || ''
    epForm.modelId = related ? pubForm.modelId : data.models[0]?.id || ''
    epForm.upstreamModel = ''
    epForm.providerEndpointId = ''
    const initModel = (data.models || []).find(m => m.id === epForm.modelId)
    epForm.protocols = [route?.api || defaultProtocolForModel(initModel, epForm.providerId)]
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
    epForm.batchTimeoutReleaseConcurrency = true
    showAllProtocols.value = false
    epAdvancedOpen.value = false
    epCostOpen.value = false
    epCostForm.dirty = false
    resetCostCheck()
    prefillEndpointCostFromModel(epForm.modelId)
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
    customTagDraft.value = ''
    modelAdvancedOpen.value = false
    loadModelCost({})
  } else if (kind === 'providers') {
    provForm.id = packages.value.routing ? '' : 'provider-' + uuid()
    provForm.name = ''; provForm.baseUrl = ''; provForm.apiKeyEnv = ''; provForm.description = ''
    provForm.azure = false; provForm.savedOrigin = ''; provForm.savedAzure = provForm.savedRevision = null
    provForm.authHeader = provForm.savedAuthHeader = ''
    provForm.region = null; provForm.workspace = ''; provForm.suggestedName = ''
    provForm.credAction = 'managed'; provForm.managedApiKey = ''
    provForm.currentCredentialMode = 'none'; provForm.currentCredentialMask = ''; provForm.currentCredentialKeyVersion = ''
  } else {
    vendForm.id = ''; vendForm.name = ''; vendForm.description = ''; vendForm.logoUrl = ''
  }
  dirty.value = false
  active.value = true
  if (!related) emit('open')
  await nextTick()
  if (editorBody.value && active.value && request === revision) {
    editorBody.value.scrollTop = 0
    editorBody.value.querySelector('input:not(:disabled)')?.focus({ preventScroll: true })
  }
}

function fillPublication(row) {
  routesByModel.clear()
  reviewed.value = null
  originalPublication.value = row.publicModel ? row : null
  confirmAll.value = false
  pubForm.allowMixedModels = row.allowMixedModels === true
  pubForm.publicModel = row.publicModel || ''
  pubForm.modelId = row.modelId || ''
  pubForm.active = Boolean(row.active)
  pubForm.openToAllTeams = row.openToAllTeams === true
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
  pubForm.badges = row.badges ? [...row.badges] : null
  pubForm.lifecycle = row.lifecycle === '' ? 'hidden' : row.lifecycle ?? 'inherit'
}

function applyPublishMode(mode, targetName = selectedExistingPub.value) {
  const ep = publishSource.value
  if (!ep) return
  publishTargetMode.value = mode
  editorError.value = ''
  if (mode === 'existing') {
    const target = compatiblePublications.value.find(p => p.publicModel === targetName) || compatiblePublications.value[0]
    if (target) {
      selectedExistingPub.value = target.publicModel
      editorIsNew.value = false
      fillPublication(target)
      if (!pubForm.endpoints.some(link => link.endpointId === ep.id)) {
        const isCrossModel = Boolean(ep.modelId && target.modelId && ep.modelId !== target.modelId)
        if (isCrossModel) {
          pubForm.allowMixedModels = true
          const prior = pubForm.endpoints.map(row => endpointsById.value.get(row.endpointId))
          let routes = null
          try {
            routes = pubForm.apiEndpointsRows.length ? publicationRoutes() : explicitRoutes(prior)
          } catch {
            routes = null
          }
          const epRecord = endpointsById.value.get(ep.id) || ep
          const shared = routes && COMMON_PROTOCOLS.find(api =>
            epRecord.approvedProtocols?.includes(api) && epRecord.protocols?.includes(api) &&
            routes[api]?.some(key => endpointsById.value.get(key)?.modelId === pubForm.modelId) &&
            routes[api].every(key => {
              const item = endpointsById.value.get(key)
              return item?.enabled && item.validationStatus === 'passed' && item.protocols?.includes(api) && item.approvedProtocols?.includes(api)
            }))
          if (shared) {
            routes[shared] = [...routes[shared], ep.id]
            pubForm.apiEndpointsRows = Object.entries(routes).map(([api, endpointIds]) => ({ api, endpointIds }))
          } else {
            editorError.value = tr('目标公开模型缺少共同的已验证原生文本协议，暂无法直接加入跨型号备选。')
          }
        }
        pubForm.endpoints.push({ endpointId: ep.id, publicQuote: false })
      }
      pubAdvancedOpen.value = false
      return
    }
    publishTargetMode.value = 'new'
  }
  editorIsNew.value = true
  const usedNames = new Set((existingPublications.value || []).map(p => p.publicModel))
  const draft = publicationDraft(ep.modelId || '', ep.id)
  if (draft.publicModel && usedNames.has(draft.publicModel)) draft.publicModel = ''
  fillPublication(draft)
  pubAdvancedOpen.value = false
}

async function openPublishFromEndpoint(endpoint) {
  if (!endpoint?.id || !hasPerm('catalog')) return
  const request = revision + 1
  const [ok, pubs] = await Promise.all([
    loadEditorChoices('publications'),
    controlApi.listCatalog('publications').catch(() => []),
  ])
  if (!ok || request !== revision || disposed || !hasPerm('catalog')) return
  importTarget.value = null
  parents.value = []
  editorKind.value = 'publications'
  departure.value = ''
  editorError.value = ''
  publishSource.value = endpoint
  existingPublications.value = Array.isArray(pubs) ? pubs : []
  selectedExistingPub.value = compatiblePublications.value[0]?.publicModel || ''
  applyPublishMode('new')
  dirty.value = false
  active.value = true
  emit('open')
  await nextTick()
  if (editorBody.value && active.value && request === revision) {
    editorBody.value.scrollTop = 0
    editorBody.value.querySelector('input:not(:disabled)')?.focus({ preventScroll: true })
  }
}

async function openEdit(kind, row) {
  const trigger = globalThis.document?.activeElement
  const request = revision + 1
  if (!await loadEditorChoices(kind) || request !== revision || disposed || trigger && !trigger.isConnected) return
  if (kind === 'providers' && row.providerAuth?.azure) {
    try {
      row = await controlApi.catalogDetail(kind, row.id)
      if (request !== revision || disposed || !hasPerm('catalog')) return
      if (!row?.providerAuth?.azure || !Number.isSafeInteger(row.catalogRevision)) throw new Error(tr('配置已变化，请刷新后重新确认。'))
    } catch (e) {
      if (request === revision && !disposed) emit('toast', e.message, 'danger')
      return
    }
  }
  publishSource.value = null
  existingPublications.value = []
  publishTargetMode.value = 'new'
  selectedExistingPub.value = ''
  editorKind.value = kind
  editorIsNew.value = false
  departure.value = ''
  editorError.value = ''
  if (kind === 'publications') {
    fillPublication(row)
    pubAdvancedOpen.value = pubAdvancedCount.value > 0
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
    showAllProtocols.value = false
    epAdvancedOpen.value = epAdvancedCount.value > 0
    epCostOpen.value = false
    epCostForm.dirty = false
    resetCostCheck()
    epCostForm.source = ''
    epCostForm.cacheMiss = ''
    epCostForm.cacheHit = ''
    epCostForm.output = ''
    epCostForm.currency = 'CNY'
    checkEndpointCost()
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
    customTagDraft.value = ''
    modelAdvancedOpen.value = modelForm.category !== 'chat'
    loadModelCost(row)
    initialModelTags = modelForm.tagsText
    initialModelFields = modelFieldsSnapshot()
  } else if (kind === 'providers') {
    const location = bailianLocation(row)
    provForm.region = location?.region || null
    provForm.suggestedName = ''
    provForm.workspace = location?.workspace || ''
    provForm.id = row.id
    provForm.name = row.name || ''
    provForm.baseUrl = row.baseUrl || ''
    provForm.savedAzure = row.providerAuth?.azure || null
    provForm.azure = !!provForm.savedAzure
    provForm.savedOrigin = provForm.baseUrl
    provForm.savedRevision = provForm.azure ? row.catalogRevision : null
    provForm.apiKeyEnv = row.apiKeyEnv || ''
    provForm.authHeader = provForm.savedAuthHeader = row.providerAuth?.header || ''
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
  dirty.value = false
  active.value = true
  emit('open')
  await nextTick()
  if (editorBody.value && active.value && request === revision) {
    editorBody.value.scrollTop = 0
    editorBody.value.querySelector('input:not(:disabled)')?.focus({ preventScroll: true })
  }
}

function movePubEp(idx, delta, order = pubForm.endpoints) {
  const [item] = order.splice(idx, 1)
  order.splice(idx + delta, 0, item)
}

function addPubEp(id, created) {
  const endpoint = created || unusedEndpoints.value.find(e => e.id === id)
  if (!endpoint) return
  if (endpoint.modelId !== pubForm.modelId) {
    const prior = pubForm.endpoints.map(row => endpointsById.value.get(row.endpointId))
    let routes
    try {
      routes = pubForm.apiEndpointsRows.length ? publicationRoutes() : explicitRoutes(prior)
    } catch (error) {
      editorError.value = error.message
      return
    }
    const shared = COMMON_PROTOCOLS.find(api => endpoint.approvedProtocols?.includes(api) && endpoint.protocols?.includes(api) &&
      routes?.[api]?.some(key => endpointsById.value.get(key)?.modelId === pubForm.modelId) && routes[api].every(key => {
        const ep = endpointsById.value.get(key)
        return ep?.enabled && ep.validationStatus === 'passed' && ep.protocols?.includes(api) && ep.approvedProtocols?.includes(api)
      }))
    if (!shared) {
      editorError.value = tr('先添加主型号的已验证接入点，再选择支持同一原生文本协议的备选。')
      return
    }
    routes[shared] = [...routes[shared], id]
    pubForm.apiEndpointsRows = Object.entries(routes).map(([api, endpointIds]) => ({ api, endpointIds }))
    pubAdvancedOpen.value = true
    editorError.value = ''
  }
  pubForm.endpoints.push({ endpointId: id, publicQuote: false })
}

function removePubEp(index) {
  const [removed] = pubForm.endpoints.splice(index, 1)
  for (const route of pubForm.apiEndpointsRows) route.endpointIds = route.endpointIds.filter(id => id !== removed.endpointId)
}

function changePubEp(link, id) {
  if (link.endpointId === id || !unusedEndpoints.value.some(ep => ep.id === id)) return
  for (const route of pubForm.apiEndpointsRows) {
    const index = route.endpointIds.indexOf(link.endpointId)
    if (index >= 0) route.endpointIds[index] = id
  }
  link.endpointId = id
}

function publicationState(row) {
  return JSON.stringify([row.modelId, row.active, !!row.openToAllTeams, row.guestVisible, row.guestPriceMode, row.groupIds || [], row.contractTags || [],
    row.requestProfiles || {}, row.apiEndpoints || {}, row.allowMixedModels === true, row.badges, row.lifecycle,
    row.endpoints?.map(ep => [ep.endpointId, ep.modelId || row.modelId, !!ep.publicQuote])])
}

async function previewMixed(id, payload) {
  const edit = publicationEdit
  const draft = JSON.stringify(pubForm)
  const original = originalPublication.value
  const [result, prior] = await Promise.all([
    controlApi.previewPublication(id, payload),
    original ? controlApi.catalogDetail('publications', id) : null,
  ])
  if (disposed || edit !== publicationEdit || draft !== JSON.stringify(pubForm) || !hasPerm('catalog')) return
  if (original && (!prior || publicationState(prior) !== publicationState(original))) throw new Error(tr('配置已变化，请刷新后重新确认。'))
  const preview = verifyMixedPreview(result, payload, prior?.catalogRevision)
  reviewed.value = { draft, preview, payload: JSON.stringify(payload) }
  await nextTick()
  mixedPanel.value?.focus()
}

async function saveChoice(kind, id, payload, expectedRevision) {
  const parent = parentKind.value
  // The local check gives immediate feedback. Control checks again inside the write transaction.
  const createOnly = editorIsNew.value
  const fromImport = !parent && importTarget.value
  const exists = fromImport ? await controlApi.catalogChoice(kind, id) : parent && data[kind].some(item => item.id === id)
  if (disposed || !hasPerm('catalog')) return
  if (exists) {
    throw new Error(tr('此 ID 已存在，请返回选择已有项或更换 ID。'))
  }
  const options = expectedRevision == null ? { createOnly } : { createOnly, expectedRevision }
  await controlApi.saveCatalog(kind, id, payload, options)
  if (disposed || !hasPerm('catalog')) return
  if (fromImport) {
    const deployment = kind === 'providers' && payload.providerAuth?.azure && resource.value?.deployment
    fromImport.accept({ id, name: payload.name, displayName: payload.displayName, ...(deployment ? { deployment } : {}) })
    return
  }
  if (!parent) return
  parents.value.at(-1).dirty = true
  // Keep only the picker fields. A successful create needs no second request to select the new item.
  const { name, displayName, modelCode, category, modelId, providerId, upstreamModel } = payload
  data[kind].unshift({ id, name, displayName, modelCode, category, modelId, providerId, upstreamModel })
  if (kind === 'endpoints') {
    Object.assign(data[kind][0], { protocols: payload.protocols, protocolConversions: payload.protocolConversions })
    addPubEp(id, data[kind][0])
    const route = parents.value.at(-1).route
    if (route && routeChoices(route.api).some(ep => ep.id === id)) route.endpointIds.push(id)
  } else if (kind === 'providers') {
    data[kind][0].providerAuth = payload.providerAuth
    epForm.providerId = id
    if (payload.providerAuth?.azure && resource.value.deployment) epForm.upstreamModel = resource.value.deployment
  }
  else if (kind === 'vendors') modelForm.vendorId = id
  else {
    Object.assign(data[kind][0], { tags: payload.tags, lifecycle: payload.lifecycle, purchaseReference: payload.purchaseReference })
    if (parent === 'publications') selectModel(id)
    else selectEndpointModel(id)
  }
}

function optText(raw, isEdit) {
  const trimmed = String(raw || '').trim()
  if (trimmed) return trimmed
  return isEdit ? '' : null
}

// Omitted fields retain the values in Control's write transaction. Never round-trip an
// invisible condition through an old copy of the form or a comma-separated label.
function publicationPayload() {
  const original = originalPublication.value
  const payload = {}
  if (!original || guestSettings.value && (pubForm.guestVisible !== !!original.guestVisible ||
      pubForm.guestPriceMode !== (original.guestPriceMode || 'NONE'))) {
    payload.guestVisible = pubForm.guestVisible
    payload.guestPriceMode = pubForm.guestPriceMode
  }
  if (JSON.stringify(pubForm.badges) !== JSON.stringify(original?.badges ?? null)) {
    if (pubForm.badges === null) payload.inheritBadges = true
    else payload.badges = [...pubForm.badges]
  }
  const lifecycle = pubForm.lifecycle === 'hidden' ? '' : pubForm.lifecycle
  if (lifecycle !== (original?.lifecycle ?? 'inherit')) {
    if (lifecycle === 'inherit') payload.inheritLifecycle = true
    else payload.lifecycle = lifecycle
  }
  if (!original || pubForm.active !== original.active) payload.active = pubForm.active
  if (canManageAccess.value && (!original || pubForm.openToAllTeams !== Boolean(original.openToAllTeams))) {
    payload.openToAllTeams = pubForm.openToAllTeams
  }
  if (contractSettings.value) {
    for (const key of ['groupIds', 'contractTags']) {
      const text = pubForm[key + 'Text']
      if (!original || text !== (original[key] || []).join(', ')) {
        payload[key] = text.split(',').map(value => value.trim()).filter(Boolean)
      }
    }
  }
  if (packages.value.routing || (publishSource.value && pubForm.apiEndpointsRows.length)) {
    payload.apiEndpoints = publicationRoutes()
  }
  if (packages.value.routing) {
    payload.requestProfiles = rowsToMap(pubForm.requestProfilesRows)
  }
  if (lockedRoutes.value) {
    if (!original || (payload.active && original.allowMixedModels)) {
      throw new Error(tr('请在扩展能力中打开路由治理，核对主备线路后再上架。'))
    }
    return payload
  }
  const links = pubForm.endpoints.filter(link => link.endpointId.trim()).map(link => ({ ...link }))
  const sameLinks = original?.endpoints?.length === links.length && links.every((link, index) => {
    const previous = original.endpoints[index]
    return link.endpointId === previous.endpointId && link.publicQuote === Boolean(previous.publicQuote)
  })
  if (packages.value.routing || !sameLinks || original?.modelId !== pubForm.modelId) {
    payload.modelId = pubForm.modelId
    payload.endpoints = links
  }
  return payload
}

function endpointOverrides(isEdit) {
  if (!packages.value.routing) return {}
  const fields = {
    providerEndpointId: optText(epForm.providerEndpointId, isEdit),
    profile: optText(epForm.profile, isEdit),
    requestProfiles: rowsToMap(epForm.requestProfilesRows),
    protocolConversions: rowsToConversions(epForm.protocolConversions),
    batchTimeoutReleaseConcurrency: Boolean(epForm.batchTimeoutReleaseConcurrency),
    ...buildCredentialPatch({
      action: epForm.credAction,
      managedApiKey: epForm.managedApiKey,
      apiKeyEnv: epForm.apiKeyEnv,
      currentMode: epForm.currentCredentialMode,
    }),
  }
  const text = epForm.capabilitySupportText.trim()
  if (text) {
    try { fields.capabilitySupport = JSON.parse(text) } catch { throw new Error(tr('能力支持明细 (capabilitySupport) 不是合法 JSON')) }
  } else if (isEdit) fields.capabilitySupport = {}
  if (epForm.requestStreamUsage === 'true') fields.requestStreamUsage = true
  else if (epForm.requestStreamUsage === 'false') fields.requestStreamUsage = false
  else if (isEdit) fields.inheritStreamUsage = true
  return fields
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
  if (saving.value || departure.value || !hasPerm('catalog')) return
  const current = ++revision
  editorError.value = ''
  saving.value = true
  const isEdit = !editorIsNew.value
  let purchaseWarning
  try {
    if (editorKind.value === 'publications') {
      const id = pubForm.publicModel.trim()
      if (!id) throw new Error(tr('请填写公开模型名'))
      if (needsAllConfirmation.value && !confirmAll.value) throw new Error(tr('请确认将此调用名向当前和未来所有符合条件的团队开放。'))
      if (!pubForm.modelId) throw new Error(tr('请选择底层型号 (modelId)'))
      const edit = publicationEdit
      const payload = publicationPayload()
      if (mixed.value) {
        if (!pubForm.allowMixedModels) throw new Error(tr('请先预览跨型号主备并确认。'))
        payload.allowMixedModels = true
        for (const link of payload.endpoints) link.modelId = endpointsById.value.get(link.endpointId)?.modelId
        if (!mixedPreview.value || reviewed.value?.payload !== JSON.stringify(payload)) {
          await previewMixed(id, payload)
          return
        }
      } else if (packages.value.routing && originalPublication.value?.allowMixedModels) payload.allowMixedModels = false
      let expected = mixedPreview.value?.catalogRevision
      // Replacing even a single candidate must not discard another operator's newly added backup.
      if (originalPublication.value && !mixed.value && (payload.allowMixedModels === false || needsAllConfirmation.value ||
          (!packages.value.routing && payload.endpoints))) {
        const prior = await controlApi.catalogDetail('publications', id)
        if (edit !== publicationEdit || prior?.catalogRevision == null || publicationState(prior) !== publicationState(originalPublication.value)) {
          throw new Error(tr('配置已变化，请刷新后重新确认。'))
        }
        expected = prior.catalogRevision
      }
      reviewed.value = null
      await saveChoice('publications', id, payload, expected)
    } else if (editorKind.value === 'endpoints') {
      if (!packages.value.routing && !isEdit && !epForm.id) epForm.id = 'route-' + uuid()
      const id = epForm.id.trim()
      if (!id) throw new Error(tr('请填写接入点 ID'))
      if (!epForm.providerId) throw new Error(tr('请选择所属供应商'))
      if (!epForm.modelId) throw new Error(tr('请选择模型型号'))
      if (!epForm.protocols.length) throw new Error(tr('请至少勾选一个开放协议'))
      if (endpointAzure.value && !azureDeployment(epForm.upstreamModel.trim())) throw new Error(tr('请填写有效的 Azure 部署名。'))
      const purchase = purchaseDraft()
      if (purchase && id.length > 252) throw new Error(tr('接入点 ID 较长，请单独到定价页设置采购价。'))
      const payload = {
        providerId: epForm.providerId,
        modelId: epForm.modelId,
        upstreamModel: optText(epForm.upstreamModel, isEdit),
        protocols: [...epForm.protocols],
        enabled: epForm.enabled,
        ...endpointOverrides(isEdit),
      }
      await saveChoice('endpoints', id, payload)
      if (purchase && !disposed && canCreatePurchase.value) purchaseWarning = await createPurchase(id, purchase)
    } else if (editorKind.value === 'models') {
      addCustomTag()
      const id = modelForm.id.trim()
      if (!id) throw new Error(tr('请填写型号 ID'))
      if (!modelForm.vendorId) throw new Error(tr('请选择模型厂商'))
      const ctxStr = String(modelForm.contextWindow ?? '').trim()
      const outStr = String(modelForm.maxOutputTokens ?? '').trim()
      if ([modelForm.contextWindow, modelForm.maxOutputTokens].some(v => v !== '' && parseOptionalPositiveInt(v) == null)) {
        throw new Error(tr('请输入已确认的正整数上限。'))
      }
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
      if (isEdit && initialModelTags === modelForm.tagsText) delete payload.tags
      if (canManagePricing.value && modelCostForm.dirty) {
        const patch = referenceChanges()
        if (Object.keys(patch).length) payload.purchaseReference = patch
      }
      await saveChoice('models', id, payload)
    } else if (editorKind.value === 'providers') {
      if (!packages.value.routing && !isEdit && !provForm.id) provForm.id = 'provider-' + uuid()
      const id = provForm.id.trim()
      if (!id) throw new Error(tr('请填写供应商 ID'))
      if (editorIsNew.value && provForm.region && (!id.startsWith('bailian.') || !id.slice('bailian.'.length).trim())) {
        throw new Error(tr('百炼供应商 ID 需保留 bailian. 前缀并填写唯一名称'))
      }
      const azure = resource.value
      if (azure?.error) throw new Error(azure.error)
      if (azure && isEdit && provForm.savedOrigin !== azure.origin && provForm.credAction === 'keep')
        throw new Error(tr('更换资源后，请重新选择身份或填写资源 API Key。'))
      const baseUrl = azure ? azure.origin : provForm.region && !isEdit
        ? bailianOrigin(provForm.region, provForm.workspace)
        : optText(provForm.baseUrl, isEdit)
      const anonymous = provForm.credAction === 'anonymous'
      const credPatch = buildCredentialPatch({
        action: anonymous || provForm.credAction.startsWith('identity:') ? 'clear' : provForm.credAction,
        managedApiKey: provForm.managedApiKey,
        apiKeyEnv: provForm.apiKeyEnv,
        currentMode: provForm.currentCredentialMode,
      })
      const header = showAuthHeader.value ? provForm.authHeader.trim() : ''
      if (azure) credPatch.providerAuth = { mode: 'azure', azure: { version: azure.version, identity: azureAlias.value } }
      else if (anonymous) credPatch.providerAuth = { mode: 'none' }
      else if (header !== provForm.savedAuthHeader ||
          (provForm.currentCredentialMode === 'anonymous' && provForm.credAction !== 'keep')) {
        credPatch.providerAuth = header ? { mode: 'header', header } : { mode: 'default' }
      }
      const payload = {
        name: provForm.name.trim() || azure?.host,
        baseUrl,
        description: optText(provForm.description, isEdit),
        ...credPatch,
      }
      if (!isEdit && !importTarget.value && (id.startsWith('bailian.') || id === 'bailian-beijing')) {
        const existing = await controlApi.listCatalog('providers')
        if (current !== revision || !hasPerm('catalog')) return
        if (existing.some(p => p.id === id)) throw new Error(tr('该供应商 ID 已存在，请编辑已有供应商或换一个 ID。'))
      }
      await saveChoice('providers', id, payload, provForm.savedRevision)
    } else {
      const id = vendForm.id.trim()
      if (!id) throw new Error(tr('请填写厂商 ID'))
      await saveChoice('vendors', id, {
        name: vendForm.name.trim(),
        description: optText(vendForm.description, isEdit),
        logoUrl: optText(vendForm.logoUrl, isEdit),
      })
    }
    if (disposed || !hasPerm('catalog')) return
    const warning = purchaseWarning || (modelLimitWarning.value && tr('型号已保存。{0}', modelLimitWarning.value))
    const related = !!parentKind.value || !!importTarget.value
    finishEditor()
    if (related) {
      // The parent stays editable while the table and tab counts refresh behind the dialog.
      if (warning) emit('toast', warning, 'warn')
      refreshChoices()
      return
    }
    await loadAll()
    if (warning) emit('toast', warning, 'warn')
    else emit('toast', tr('配置已保存，网关和协议服务将在下次刷新时应用。'))
  } catch (e) {
    if (current !== revision) return
    if (editorKind.value === 'models' && modelForm.id.trim() && modelForm.vendorId) modelAdvancedOpen.value = true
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
defineExpose({ openCreate, openEdit, openPublishFromEndpoint, closeEditor, cancelPending, focusProvider })
</script>

<template>
    <form v-if="visible" class="modal-inner catalog-inline-editor step-reveal" :aria-labelledby="titleId" @submit.prevent="saveEditor">
      <div class="modal-header">
        <div class="editor-heading">
          <ElButton v-if="parentKind || returnLabel" class="btn btn-ghost btn-sm editor-back modal-back" native-type="button" :disabled="saving" @click="closeEditor()">
            <ChevronLeft :size="16" />
            <span>{{ tr('返回{0}', parentKind ? catalogEntityNames[parentKind] : returnLabel) }}</span>
          </ElButton>
          <h3 :id="titleId">{{ editorTitle }}</h3>
        </div>
        <ElButton class="btn btn-ghost btn-sm btn-icon" native-type="button" :aria-label="tr('关闭')" :disabled="saving" @click="closeEditor()">
          <X :size="16" :stroke-width="1.8" />
        </ElButton>
      </div>

      <div ref="editorBody" class="modal-body">
        <fieldset class="editor-fields" :disabled="!canManage || saving">
        <!-- Publications Form -->
        <template v-if="editorKind === 'publications'">
          <div v-if="publishSource" class="publish-source-box">
            <div class="publish-source-head">
              <div class="publish-source-info">
                <span class="publish-source-label">{{ tr('待发布线路') }}</span>
                <strong class="mono">{{ publishSourceLabel }}</strong>
              </div>
              <ElSegmented
                v-if="compatiblePublications.length"
                :model-value="publishTargetMode"
                size="small"
                :options="publishModeOptions"
                :aria-label="tr('发布方式')"
                @change="val => applyPublishMode(val)"
              />
            </div>
            <div v-if="publishTargetMode === 'existing' && compatiblePublications.length" class="field publish-target-field">
              <label for="publish-existing-target">{{ tr('目标公开模型') }}</label>
              <ElSelect
                id="publish-existing-target"
                :model-value="selectedExistingPub"
                filterable
                :teleported="false"
                popper-class="zw-select-popper"
                :aria-label="tr('目标公开模型')"
                @change="val => applyPublishMode('existing', val)"
              >
                <ElOption
                  v-for="pub in compatiblePublications"
                  :key="pub.publicModel"
                  :value="pub.publicModel"
                  :label="publishTargetLabel(pub)"
                />
              </ElSelect>
            </div>
            <div v-if="sourceAlreadyInTarget" class="hint" role="status">
              {{ tr('该公开模型已包含此接入模型，可直接检查配置或切换为发布新模型。') }}
            </div>
          </div>

          <div class="form-grid">
            <div class="field"><label>{{ tr('公开模型名') }}</label><ElInput v-model="pubForm.publicModel" class="mono" :disabled="!editorIsNew" required :placeholder="tr('例如：deepseek-v4-pro')" /></div>
            <div class="field">
              <label>{{ tr('模型型号') }}</label>
              <CatalogPicker :model-value="pubForm.modelId" :items="modelPickerItems" :label="tr('模型型号')" name-first
                :disabled="saving || lockedRoutes" :create-kind="canManage && !lockedRoutes ? 'models' : undefined" @update:model-value="selectModel" @create="createRelated" />
            </div>
            <div class="field" style="grid-column: 1 / -1">
              <label :for="`${titleId}-pub-active`">{{ tr('对外开放') }}</label>
              <div class="pub-active-control">
                <ElSwitch :id="`${titleId}-pub-active`" v-model="pubForm.active" :disabled="!canManage" :aria-label="tr('对外开放')" />
                <span class="pub-active-note">
                  {{ pubForm.active
                    ? (editorIsNew ? tr('保存后立即上架，授权团队可按此公开模型名调用') : tr('已上架，授权团队可按此公开模型名调用'))
                    : (editorIsNew ? tr('暂不上架，先保存为下架草稿，网关不接收调用') : tr('已下架，暂停接收新调用，保留配置')) }}
                </span>
              </div>
            </div>
            <div v-if="canManageAccess" class="field" style="grid-column: 1 / -1">
              <label>{{ tr('团队访问范围') }}</label>
              <div class="pub-active-control">
                <ElSegmented v-model="pubForm.openToAllTeams" :options="pubOpenOptions" :disabled="!canManage" :aria-label="tr('团队访问范围')" />
                <ElCheckbox v-if="needsAllConfirmation" v-model="confirmAll" class="inline-check" :disabled="saving">{{ tr('确认向当前和未来符合条件的团队开放') }}</ElCheckbox>
                <span v-else class="pub-active-note">
                  {{ pubForm.openToAllTeams
                    ? tr('向当前和未来所有符合条件的团队开放。')
                    : tr('仅已获授权的团队可调用。') }}
                </span>
              </div>
            </div>
            <div v-else class="field" style="grid-column: 1 / -1">
              <label>{{ tr('团队访问范围') }}</label>
              <span>{{ pubForm.openToAllTeams ? tr('全部团队可用') : tr('仅显式授权团队') }}</span>
            </div>
            <template v-if="guestSettings && (commercialPreset || pubAdvancedOpen)">
              <div class="field">
                <label :for="`${titleId}-pub-guest`">{{ tr('对游客可见') }}</label>
                <ElSwitch :id="`${titleId}-pub-guest`" v-model="pubForm.guestVisible" :disabled="!canManage" :aria-label="tr('对游客可见')" />
              </div>
              <div v-if="pubForm.guestVisible" class="field">
                <label>{{ tr('游客价格展示口径') }}</label>
                <ElSelect
                  v-model="pubForm.guestPriceMode"
                  :disabled="!canManage"
                  :aria-label="tr('游客价格展示口径')"
                  :teleported="false"
                  popper-class="zw-select-popper"
                >
                  <ElOption value="MIN" :label="tr('MIN · 最低价（前台展示「¥xx 起」）')" />
                  <ElOption value="AVG" :label="tr('AVG · 算术均价（前台展示「平均 ¥xx」）')" />
                  <ElOption value="MAX" :label="tr('MAX · 最高价（前台直接展示「¥xx」）')" />
                  <ElOption value="NONE" :label="tr('NONE · 隐藏价格（提示「登录后查看报价」）')" />
                </ElSelect>
              </div>
              <ElAlert v-if="pubForm.guestVisible" type="info" :closable="false" show-icon style="grid-column: 1 / -1">
                <div class="guest-price-preview">
                  <strong>{{ guestPriceHintMap[pubForm.guestPriceMode]?.title }}</strong>
                  <span class="num">{{ tr('前台效果示例：{0}', guestPriceHintMap[pubForm.guestPriceMode]?.preview) }}</span>
                  <span v-if="editorIsNew && pubForm.guestPriceMode !== 'NONE'">{{ tr('以上仅为展示示例。发布后还需设置游客报价，前台才会显示价格。') }}</span>
                  <span v-else style="font-size: 11.5px; opacity: 0.85">{{ guestPriceHintMap[pubForm.guestPriceMode]?.note }}</span>
                </div>
              </ElAlert>
            </template>
          </div>

          <p v-if="hiddenRules" class="sub" role="status">{{ tr('已有高级规则仍生效。可在扩展能力中打开对应选项查看。') }}</p>
          <div v-if="!lockedRoutes" class="sub-box">
            <div class="candidate-heading">
              <div class="sub-box-title" style="margin: 0">{{ !packages.routing ? tr('上游线路') : pubForm.apiEndpointsRows.length ? tr('接入点清单（按协议分别排序）') : tr('绑定上游接入点（主备顺序）') }}</div>
              <CatalogPicker v-if="packages.routing || !pubForm.endpoints.length" append :names-only="!packages.routing" :label="tr('添加已有接入点')" :items="unusedEndpoints"
                :disabled="saving || !unusedEndpoints.length" @update:model-value="addPubEp" />
              <ElButton v-if="canManage && (packages.routing || !pubForm.endpoints.length)" class="btn btn-sm" native-type="button" data-create="endpoints" :disabled="saving || !pubForm.modelId" @click="createRelated('endpoints')">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('新增{0}', catalogEntityNames.endpoints) }}</span>
              </ElButton>
            </div>
            <ElCheckbox v-if="packages.routing" v-model="pubForm.allowMixedModels" class="inline-check" :disabled="mixed || !pubForm.modelId">
              {{ tr('允许添加其他型号作为备选') }}
            </ElCheckbox>
            <div v-if="pubForm.allowMixedModels" class="sub">{{ tr('默认追加到首个共同的原生文本协议。请在高级设置中核对各协议顺序。移除其他型号后可关闭。') }}</div>
            <div v-else-if="pubForm.apiEndpointsRows.length" class="sub">{{ tr('已按协议分配接入点，实际主备顺序请在高级设置中调整。') }}</div>
            <div v-else-if="packages.routing" class="sub">{{ tr('调用该公开模型名时，按从上到下顺序转发到对应上游接入点；前一条失败自动切换下一条。') }}</div>
            <div v-for="(ep, idx) in pubForm.endpoints" :key="ep.endpointId" class="ep-order-row" :class="{ 'ep-order-row--compact': !showPublicQuoteOption }">
              <ElTag v-if="pubForm.apiEndpointsRows.length" type="info" effect="light" size="small" class="num">{{ idx + 1 }}</ElTag>
              <ElTag v-else :type="idx === 0 ? 'primary' : 'info'" effect="light" size="small" class="num">{{ idx === 0 ? tr('主用 #{0}', idx + 1) : tr('备选 #{0}', idx + 1) }}</ElTag>
              <CatalogPicker :model-value="ep.endpointId" @update:model-value="id => changePubEp(ep, id)" name-first :label="tr('候选接入点 {0}', idx + 1)" :disabled="saving"
                :items="endpointOptions(ep.endpointId)" :names-only="!packages.routing" />
              <span v-if="showPublicQuoteOption" class="quote-check-wrap">
                <ElCheckbox v-model="ep.publicQuote" class="inline-check">{{ tr('计入前台展示价') }}</ElCheckbox>
                <ContextTip
                  :title="tr('计入前台展示价')"
                  :summary="tr('未登录访客在模型广场查看参考价时，只按勾选了此项的已启用接入点汇总展示最低价、均价或最高价。')"
                  :width="320"
                />
              </span>
              <div style="display: flex; gap: 4px">
                <ElButton v-if="packages.routing && !pubForm.apiEndpointsRows.length" class="btn btn-sm btn-icon" native-type="button" :aria-label="tr('上移')" :disabled="idx === 0" @click="movePubEp(idx, -1)">
                  <ArrowUp :size="13" :stroke-width="1.8" />
                </ElButton>
                <ElButton v-if="packages.routing && !pubForm.apiEndpointsRows.length" class="btn btn-sm btn-icon" native-type="button" :aria-label="tr('下移')" :disabled="idx === pubForm.endpoints.length - 1" @click="movePubEp(idx, 1)">
                  <ArrowDown :size="13" :stroke-width="1.8" />
                </ElButton>
                <ElButton class="btn btn-sm btn-danger btn-icon" native-type="button" :aria-label="tr('删除')" @click="removePubEp(idx)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </ElButton>
              </div>
            </div>
            <div v-if="ambiguousRoutes.size" class="hint" role="status">{{ tr('同一型号有多条相似线路，请在扩展能力中打开「多上游主备与路由治理」后选择。') }}</div>
            <div v-else-if="!pubForm.modelId" class="hint">{{ tr('请先选择或新增模型型号。') }}</div>
            <div v-else-if="!matchingEndpoints.length" class="hint">{{ tr('该型号暂无接入点，可直接新增。') }}</div>
            <div v-else-if="!pubForm.endpoints.length" class="hint">{{ tr('开启对外开放时，至少需要绑定一个上游接入点。') }}</div>
            <div v-else-if="!pubForm.allowMixedModels && !unusedEndpoints.length" class="hint">{{ tr('已添加该型号的全部接入点。') }}</div>
          </div>

          <ElDisclosure
            class="adv-disclosure"
            data-advanced="publication"
            v-model:open="pubAdvancedOpen"
          >
            <template #title>
              <div class="adv-summary-main">
                <span class="adv-title">{{ tr('高级设置') }}</span>
                <span class="adv-subtitle">{{ pubAdvancedSummary }}</span>
              </div>
              <div class="adv-summary-side">
                <ElTag v-if="pubAdvancedCount > 0" type="primary" effect="light" size="small">{{ tr('已配置 {0} 项', pubAdvancedCount) }}</ElTag>
              </div>
            </template>
            <div class="adv-body">
              <div class="form-grid">
                <div v-if="pubForm.modelId" class="field" style="grid-column: 1 / -1">
                  <label>{{ tr('广场角标') }}</label>
                  <div class="pub-active-control">
                    <div class="chip-grid" role="group" :aria-label="tr('模型广场角标')">
                      <ElCheckbox
                        v-for="badge in modelBadges"
                        :key="`pub-badge-${badge.tag}`"
                        class="inline-check model-badge-choice"
                        :model-value="pubSelectedBadges.includes(badge)"
                        :disabled="!canManage"
                        @change="togglePubModelBadge(badge)"
                      >
                        {{ badge.action || badge.label }}
                      </ElCheckbox>
                      <ElButton class="btn btn-sm" native-type="button" :disabled="!canManage || pubForm.badges?.length === 0"
                        @click="pubForm.badges = []">{{ tr('不显示角标') }}</ElButton>
                      <ElButton class="btn btn-sm" native-type="button" :disabled="!canManage || pubForm.badges === null"
                        @click="pubForm.badges = null">{{ tr('恢复继承') }}</ElButton>
                    </div>
                    <span class="pub-active-note" role="status">
                      {{ pubForm.badges === null ? tr('继承型号角标，近 30 天发布的型号会自动显示「新」。')
                        : pubForm.badges.length ? tr('仅此调用名使用所选角标，普通标签不变。')
                          : tr('此调用名不显示角标，包括自动显示的「新」。') }}
                    </span>
                  </div>
                </div>
                <div v-if="pubForm.modelId" class="field">
                  <label>{{ tr('生命周期') }}</label>
                  <ElSelect
                    v-model="pubForm.lifecycle"
                    :disabled="!canManage"
                    :aria-label="tr('生命周期')"
                    :teleported="false"
                    popper-class="zw-select-popper"
                  >
                    <ElOption value="inherit" :label="tr('继承型号 · {0}', lifecycleLabel(publicationModel?.lifecycle))" />
                    <ElOption value="active" :label="tr('正常使用')" />
                    <ElOption value="preview" :label="tr('预览中')" />
                    <ElOption value="deprecated" :label="tr('已弃用')" />
                    <ElOption value="hidden" :label="tr('不显示')" />
                  </ElSelect>
                  <span class="hint">{{ tr('仅影响此调用名的展示，不改变上下架状态。') }}</span>
                </div>
                <div v-if="contractSettings" class="field"><label>{{ tr('授权客户组') }}</label><ElInput v-model="pubForm.groupIdsText" class="mono" :disabled="pubForm.openToAllTeams && !canManageAccess" :placeholder="tr('如：{0}', 'growth-tier, enterprise-vip')" /><span class="field-focus-tip">{{ tr('多个客户组 ID 用英文逗号分隔') }}</span></div>
                <div v-if="contractSettings" class="field"><label>{{ tr('授权合同标签') }}</label><ElInput v-model="pubForm.contractTagsText" class="mono" :disabled="pubForm.openToAllTeams && !canManageAccess" :placeholder="tr('如：{0}', 'standard-sla')" /><span class="field-focus-tip">{{ tr('多个标签用英文逗号分隔') }}</span></div>
              </div>

              <div v-if="packages.routing" class="sub-box">
                <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
                  <div class="sub-box-title" style="margin: 0">{{ tr('按协议指定路由') }}</div>
                  <ElButton class="btn btn-sm" native-type="button" :disabled="saving || pubForm.apiEndpointsRows.length >= routeProtocols.length" @click="addRoute">
                    <Plus :size="13" :stroke-width="2" />
                    <span>{{ tr('添加协议覆盖') }}</span>
                  </ElButton>
                </div>
                <div class="hint">{{ tr('未设置时使用默认顺序。设置后仅开放列出的协议，每个协议只按下方顺序尝试。') }}</div>
                <div v-for="(r, idx) in pubForm.apiEndpointsRows" :key="idx" class="protocol-order">
                  <div class="protocol-controls">
                    <ElSelect
                      v-model="r.api"
                      class="mono"
                      :aria-label="tr('协议')"
                      :disabled="!canManage || saving"
                      :teleported="false"
                      popper-class="zw-select-popper"
                    >
                      <ElOption
                        v-for="pr in routeProtocols"
                        :key="pr"
                        :value="pr"
                        :label="pr"
                        :disabled="pubForm.apiEndpointsRows.some(other => other !== r && other.api === pr)"
                      />
                    </ElSelect>
                    <CatalogPicker :key="r.api" v-model="r.endpointIds" :items="routeChoices(r.api)"
                      :label="tr('选择 {0} 的候选接入点', r.api)" :disabled="saving" />
                    <ElButton v-if="canManage" class="btn btn-sm btn-icon" native-type="button" :data-create="'route-' + idx"
                      :aria-label="tr('新增接入点并加入此协议')"
                      :disabled="saving || !pubForm.modelId" @click="createRelated('endpoints', r)">
                      <Plus :size="15" />
                    </ElButton>
                    <ElButton class="btn btn-sm btn-danger btn-icon" native-type="button"
                      :aria-label="tr('移除 {0}', r.api)" :disabled="saving" @click="pubForm.apiEndpointsRows.splice(idx, 1)">
                      <Trash2 :size="13" />
                    </ElButton>
                  </div>
                  <div v-if="!r.endpointIds.length" class="hint">{{ tr('此协议未选择接入点，保存后将没有可用路由。') }}</div>
                  <div v-for="(id, i) in r.endpointIds" :key="id" class="protocol-hop">
                    <ElTag type="info" effect="light" size="small" class="num">#{{ i + 1 }}</ElTag>
                    <span class="mono">{{ id }}</span>
                    <ElTag v-if="!routeChoices(r.api).some(e => e.id === id)" type="danger" effect="light" size="small">{{ tr('不在候选范围') }}</ElTag>
                    <ElButton native-type="button" class="btn btn-sm btn-icon" :aria-label="tr('上移 {0}', id)"
                      :disabled="saving || i === 0" @click="movePubEp(i, -1, r.endpointIds)"><ArrowUp :size="14" /></ElButton>
                    <ElButton native-type="button" class="btn btn-sm btn-icon" :aria-label="tr('下移 {0}', id)"
                      :disabled="saving || i === r.endpointIds.length - 1" @click="movePubEp(i, 1, r.endpointIds)"><ArrowDown :size="14" /></ElButton>
                    <ElButton native-type="button" class="btn btn-sm btn-icon btn-danger" :aria-label="tr('移除 {0}', id)"
                      :disabled="saving" @click="r.endpointIds.splice(i, 1)"><Trash2 :size="13" /></ElButton>
                  </div>
                </div>
              </div>

              <div v-if="packages.routing" class="sub-box">
                <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
                  <div class="sub-box-title" style="margin: 0">{{ tr('公开模型请求校验') }}</div>
                  <ElButton class="btn btn-sm" native-type="button" @click="pubForm.requestProfilesRows.push({ key: 'openai-chat', value: 'deepseek-chat' })">
                    <Plus :size="13" :stroke-width="2" />
                    <span>{{ tr('添加校验规则') }}</span>
                  </ElButton>
                </div>
                <div class="sub">{{ tr('可选。按协议选择供调用方使用的 JSON Schema 校验规则。') }}</div>
                <div v-for="(r, idx) in pubForm.requestProfilesRows" :key="idx" class="kv-row">
                  <ElSelect
                    v-model="r.key"
                    class="mono"
                    :disabled="!canManage"
                    :aria-label="tr('协议')"
                    :teleported="false"
                    popper-class="zw-select-popper"
                  >
                    <ElOption v-for="pr in allProtocols" :key="pr" :value="pr" :label="pr" />
                  </ElSelect>
                  <ElInput v-model="r.value" list="profile-list" class="mono" :placeholder="tr('如 deepseek-chat')" />
                  <ElButton class="btn btn-sm btn-danger btn-icon" native-type="button" :aria-label="tr('移除')" @click="pubForm.requestProfilesRows.splice(idx, 1)">
                    <Trash2 :size="13" :stroke-width="1.8" />
                  </ElButton>
                </div>
                <datalist id="profile-list"><option v-for="pf in knownValidationProfiles" :key="pf" :value="pf" /></datalist>
                <div v-if="!pubForm.requestProfilesRows.length" class="hint">{{ tr('按协议绑定对客公布的 JSON Schema 入参校验规则（例如限制中转站不支持的字段）。') }}</div>
              </div>
            </div>
          </ElDisclosure>
        </template>

        <!-- Endpoints Form -->
        <template v-else-if="editorKind === 'endpoints'">
          <div class="form-grid">
            <div v-if="packages.routing" class="field"><label>{{ tr('接入点 ID') }}</label><ElInput v-model="epForm.id" class="mono" :disabled="!editorIsNew" required :placeholder="tr('例如：backup-chat')" @blur="openEndpointCost(epCostOpen)" /></div>
            <div class="field">
              <label>{{ tr('所属供应商') }}</label>
              <CatalogPicker v-model="epForm.providerId" :label="tr('所属供应商')" :items="data.providers" :names-only="!packages.routing"
                :disabled="saving || !editorIsNew" :create-kind="editorIsNew ? 'providers' : undefined" @create="createRelated" />
            </div>
            <div class="field">
              <label>{{ tr('模型型号') }}</label>
              <CatalogPicker :model-value="epForm.modelId" :label="tr('模型型号')" :items="modelPickerItems" name-first
                :disabled="saving || !editorIsNew || !!parentKind" :create-kind="editorIsNew && !parentKind ? 'models' : undefined"
                @update:model-value="selectEndpointModel" @create="createRelated" />
            </div>
            <div v-if="endpointAzure" class="field">
              <label for="endpoint-azure-deployment">{{ tr('Azure 部署名') }}</label>
              <ElInput id="endpoint-azure-deployment" v-model="epForm.upstreamModel" class="mono" maxlength="64" required />
            </div>
            <div v-else class="field"><label>{{ tr('上游模型名') }}</label><ElInput v-model="epForm.upstreamModel" class="mono" :placeholder="endpointModelCode ? tr('留空沿用：{0}', endpointModelCode) : tr('留空沿用型号代码')" /><span class="field-focus-tip">{{ endpointModelCode ? tr('可选，留空则沿用型号代码 {0}', endpointModelCode) : tr('可选，留空则沿用型号代码') }}</span></div>
            <div class="field" style="grid-column: 1 / -1">
              <label :for="`${titleId}-ep-enabled`">{{ tr('允许接单') }}</label>
              <div class="pub-active-control">
                <ElSwitch :id="`${titleId}-ep-enabled`" v-model="epForm.enabled" :disabled="!canManage" :aria-label="tr('允许接单')" />
                <span class="pub-active-note">
                  {{ epForm.enabled
                    ? (editorIsNew ? tr('保存并通过校验后，立即加入路由转发') : tr('运行中，通过校验后参与路由转发'))
                    : (editorIsNew ? tr('暂不启用，先保存为停用草稿，不承接任何请求') : tr('已停用，不再接收新请求（维护或删减协议前需先关闭）')) }}
                </span>
              </div>
            </div>
          </div>

          <ElAlert v-if="!editorIsNew" type="info" :closable="false" show-icon>{{ tr('已创建的接入模型不可变更所属供应商与模型型号（历史采购账单依赖原绑定）。') }}</ElAlert>

          <div class="sub-box">
            <div class="sub-box-title" style="display: flex; align-items: center; gap: 8px">
              <span>{{ tr('开放协议') }}</span>
              <ElTag v-if="endpointCategoryLabel" type="info" effect="light" size="small">{{ endpointCategoryLabel }}</ElTag>
              <ElButton
                v-if="showAllProtocols || hiddenProtocolCount > 0"
                native-type="button"
                class="chip-toggle chip-more"
                :aria-expanded="showAllProtocols"
                :aria-controls="`${titleId}-protocols`"
                @click="showAllProtocols = !showAllProtocols"
              >
                {{ showAllProtocols ? tr('收起更多协议') : tr('+{0} 更多协议', hiddenProtocolCount) }}
              </ElButton>
            </div>
            <div :id="`${titleId}-protocols`" class="chip-grid">
              <ElButton
                v-for="pr in visibleProtocols"
                :key="pr"
                native-type="button"
                class="chip-toggle mono"
                :class="{ active: epForm.protocols.includes(pr) }"
                :aria-pressed="epForm.protocols.includes(pr)"
                @click="toggleArrayItem(epForm.protocols, pr)"
              >
                <Check v-if="epForm.protocols.includes(pr)" :size="12" :stroke-width="2.4" aria-hidden="true" />
                <span>{{ pr }}</span>
              </ElButton>
            </div>
          </div>

          <ElDisclosure
            v-if="canManagePricing"
            class="adv-disclosure"
            data-advanced="endpoint-cost"
            v-model:open="epCostOpen"
            @toggle="openEndpointCost"
          >
            <template #title>
              <div class="adv-summary-main">
                <span class="adv-title">{{ tr('采购成本（选填）') }}</span>
                <span class="adv-subtitle">{{ epCostSummary }}</span>
              </div>
              <div class="adv-summary-side">
                <ElTag v-if="epCostForm.applyOnSave" type="primary" effect="light" size="small">{{ tr('保存时生效') }}</ElTag>
              </div>
            </template>
            <div v-if="epCostForm.state === 'bound' || epCostForm.state === 'failed'" class="adv-body">
              <p role="status">{{ epCostForm.state === 'bound'
                ? tr('该接入点已有采购绑定或预约，请到定价页核对和修改。')
                : tr('未能核对采购绑定，可以仅保存接入模型。请重试或到定价页核对。') }}</p>
              <div class="chip-grid">
                <ElButton v-if="epCostForm.state === 'failed'" class="btn btn-sm" native-type="button"
                  :disabled="saving" @click="checkEndpointCost">{{ tr('重新检查') }}</ElButton>
                <a class="btn btn-sm" :href="routeHash('pricing', { tab: 'endpoints', endpointId: epForm.id.trim() })"
                  target="_blank" rel="opener">{{ tr('打开完整定价') }}<ArrowUpRight :size="14" /></a>
              </div>
            </div>
            <div v-else-if="epCostForm.state === 'checking'" class="adv-body" role="status">{{ tr('正在核对…') }}</div>
            <div v-else class="adv-body">
              <div class="form-grid">
                <div class="field" style="grid-column: 1 / -1">
                  <label :for="`${titleId}-ep-cost-apply`">{{ tr('同步保存采购价') }}</label>
                  <div class="pub-active-control">
                    <ElSwitch :id="`${titleId}-ep-cost-apply`" v-model="epCostForm.applyOnSave" :disabled="!canCreatePurchase"
                      :aria-label="tr('同步保存采购价')" @change="dirty = true" />
                    <span class="pub-active-note">
                      {{ !epForm.id.trim() ? tr('填写接入点 ID 后可核对采购绑定。') : epCostForm.applyOnSave
                        ? tr('保存时会新建采购价卡并绑定此接入点，新请求将按下方单价核算采购成本。')
                        : tr('下方单价仅作草稿。核对合同并打开开关后，保存才会写入采购价。') }}
                    </span>
                  </div>
                </div>
                <div class="field" style="grid-column: 1 / -1">
                  <label>{{ tr('币种') }}</label>
                  <ElSegmented v-model="epCostForm.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('币种')" @change="markEndpointCostEdited" />
                </div>
              </div>
              <div class="form-grid-3">
                <div class="field">
                  <label>{{ tr('未命中输入') }}</label>
                  <ElInput v-model="epCostForm.cacheMiss" class="num" type="text" inputmode="decimal" :placeholder="tr('如：{0}', '0.00')" @input="markEndpointCostEdited" />
                  <span class="field-focus-tip">{{ tr('每百万 Token 单价，免费填 0') }}</span>
                </div>
                <div class="field">
                  <label>{{ tr('缓存命中输入') }}</label>
                  <ElInput v-model="epCostForm.cacheHit" class="num" type="text" inputmode="decimal" :placeholder="tr('如：{0}', '0.00')" @input="markEndpointCostEdited" />
                  <span class="field-focus-tip">{{ tr('每百万 Token 单价，免费填 0') }}</span>
                </div>
                <div class="field">
                  <label>{{ tr('输出生成') }}</label>
                  <ElInput v-model="epCostForm.output" class="num" type="text" inputmode="decimal" :placeholder="tr('如：{0}', '0.00')" @input="markEndpointCostEdited" />
                  <span class="field-focus-tip">{{ tr('每百万 Token 单价，免费填 0') }}</span>
                </div>
              </div>
            </div>
          </ElDisclosure>

          <p v-if="!packages.routing && epAdvancedCount" class="sub" role="status">{{ tr('已有高级规则仍生效。可在扩展能力中打开对应选项查看。') }}</p>
          <ElDisclosure v-if="packages.routing"
            class="adv-disclosure"
            data-advanced="endpoint"
            v-model:open="epAdvancedOpen"
          >
            <template #title>
              <div class="adv-summary-main">
                <span class="adv-title">{{ tr('高级设置') }}</span>
                <span class="adv-subtitle">{{ epAdvancedSummary }}</span>
              </div>
              <div class="adv-summary-side">
                <ElTag v-if="epAdvancedCount > 0" type="primary" effect="light" size="small">{{ tr('已配置 {0} 项', epAdvancedCount) }}</ElTag>
                <span v-else class="adv-default-hint">{{ tr('默认') }}</span>
              </div>
            </template>
            <div class="adv-body">
              <div v-if="!endpointAzure?.identity" class="sub-box">
                <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 6px">
                  <div class="sub-box-title" style="margin: 0; display: inline-flex; align-items: center; gap: 6px">
                    <KeyRound :size="14" style="color: var(--accent)" aria-hidden="true" />
                    <span>{{ tr('独立凭据覆盖') }}</span>
                    <ContextTip
                      :title="tr('何时按接入模型覆盖凭据')"
                      :summary="tr('默认沿用所属供应商的 API Key，常规更换或轮换凭据请直接修改供应商。仅在同一供应商下需要为不同线路隔离账号、权限或配额凭据时，才在此单独覆盖。')"
                      :width="340"
                    />
                  </div>
                  <div v-if="!editorIsNew && epForm.currentCredentialMode !== 'inherit'" style="display: inline-flex; align-items: center; gap: 6px">
                    <ElTag :type="badgeTagType(epCredSummary.badgeClass)" effect="light" size="small">{{ epCredSummary.badgeLabel }}</ElTag>
                    <span v-if="epCredSummary.detail" class="mono adv-cred-detail">{{ epCredSummary.detail }}</span>
                  </div>
                </div>
                <div class="sub" style="margin-bottom: 10px">{{ tr('默认沿用所属供应商凭据；同一供应商下需要区分不同凭据时可在此覆盖。') }}</div>
                <div class="form-grid">
                  <div class="field" :class="{ 'provider-action-wide': epForm.credAction === 'keep' }">
                    <label>{{ tr('凭据操作') }}</label>
                    <ElSelect
                      v-model="epForm.credAction"
                      :disabled="!canManage"
                      :aria-label="tr('凭据操作')"
                      :teleported="false"
                      popper-class="zw-select-popper"
                    >
                      <ElOption value="keep" :label="editorIsNew ? tr('沿用所属供应商凭据（默认）') : tr('保留当前凭据（不改动）')" />
                      <ElOption value="managed" :label="epForm.currentCredentialMode === 'managed' ? tr('轮换托管加密 API Key') : tr('设置托管加密 API Key')" />
                      <ElOption value="env" :label="tr('使用环境变量')" />
                      <ElOption v-if="!editorIsNew && epForm.currentCredentialMode !== 'inherit'" value="clear" :label="tr('清除覆盖（恢复沿用供应商凭据）')" />
                    </ElSelect>
                  </div>
                  <div v-if="epForm.credAction === 'managed'" class="field">
                    <label>{{ tr('新托管 API Key') }}</label>
                    <ElInput
                      v-model="epForm.managedApiKey"
                      class="mono"
                      type="password"
                      show-password
                      autocomplete="new-password"
                      :placeholder="tr('粘贴上游 API Key')"
                      required
                    />
                    <span class="field-focus-tip">{{ tr('写专用，1～8192 可见 ASCII，保存后立即清空') }}</span>
                  </div>
                  <div v-else-if="epForm.credAction === 'env'" class="field">
                    <label>{{ tr('环境变量名') }}</label>
                    <ElInput v-model="epForm.apiKeyEnv" class="mono" :placeholder="tr('例如 DEEPSEEK_API_KEY_B')" required />
                  </div>
                  <div v-else-if="epForm.credAction === 'clear'" class="field" style="justify-content: center">
                    <div class="hint">{{ tr('保存后将{0}，该接入模型恢复沿用所属供应商的凭据。', epForm.currentCredentialMode === 'managed' ? tr('清除托管密文') : tr('清空环境变量覆盖')) }}</div>
                  </div>
                </div>
              </div>

              <div class="sub-box adv-wide-labels">
                <div class="sub-box-title">{{ tr('流式用量与异步并发') }}</div>
                <div class="form-grid">
                  <div class="field" style="grid-column: 1 / -1">
                    <label class="label-with-tip">
                      <span>{{ tr('流式自动补 include_usage') }}</span>
                      <ContextTip
                        :title="tr('流式自动补 include_usage')"
                        :summary="tr('OpenAI Chat 流式接口默认不回传 Token 用量。选择「跟随默认」时按供应商适配器与预付规则自动补发 stream_options.include_usage=true；若遇到拒收该字段的老旧中转站，可显式切换为「关闭」。')"
                        :width="340"
                      />
                    </label>
                    <ElSegmented
                      v-model="epForm.requestStreamUsage"
                      :options="streamUsageOptions"
                      :disabled="!canManage"
                      :aria-label="tr('流式自动补 include_usage')"
                    />
                  </div>
                  <div class="field" style="grid-column: 1 / -1">
                    <label class="label-with-tip" :for="`${titleId}-ep-batch-release`">
                      <span>{{ tr('Batch 超时释放并发') }}</span>
                      <ContextTip
                        :title="tr('Batch 超时自动释放持久并发名额')"
                        :summary="tr('文件 Batch 异步任务超过轮询截止时间仍未返回终态时，自动释放该任务占用的供应商与客户持久并发名额，避免长期阻塞队列；若上游后续完成，账务仍按原单正常核销。')"
                        :width="340"
                      />
                    </label>
                    <div class="pub-active-control">
                      <ElSwitch :id="`${titleId}-ep-batch-release`" v-model="epForm.batchTimeoutReleaseConcurrency" :disabled="!canManage" :aria-label="tr('Batch 超时自动释放持久并发名额')" />
                      <span class="pub-active-note">
                        {{ epForm.batchTimeoutReleaseConcurrency
                          ? tr('已开启：Batch 任务超时转待核时自动归还持久并发名额')
                          : tr('已关闭：超时后继续保留并发占位，直至终态或人工释放') }}
                      </span>
                    </div>
                  </div>
                </div>
              </div>

              <div class="sub-box">
                <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
                  <div class="sub-box-title" style="margin: 0; display: inline-flex; align-items: center; gap: 6px">
                    <span>{{ tr('协议转换') }}</span>
                    <ContextTip
                      :title="tr('协议转换')"
                      :summary="tr('允许调用方以左侧协议（如 Anthropic Messages）请求仅原生支持右侧协议（如 OpenAI Chat）的上游渠道，由网关自动转换请求与流式响应。')"
                      :width="340"
                    />
                  </div>
                  <ElButton size="small" native-type="button" @click="epForm.protocolConversions.push({ inboundProtocol: 'anthropic-messages', outboundProtocol: 'openai-chat' })">
                    <Plus :size="13" :stroke-width="2" />
                    <span>{{ tr('添加协议转换') }}</span>
                  </ElButton>
                </div>
                <div class="sub">{{ tr('可选。左侧为客户请求协议，右侧为上游原生协议。') }}</div>
                <div v-for="(c, idx) in epForm.protocolConversions" :key="idx" class="kv-row">
                  <ElSelect
                    v-model="c.inboundProtocol"
                    class="mono"
                    :disabled="!canManage"
                    :aria-label="tr('协议转换')"
                    :teleported="false"
                    popper-class="zw-select-popper"
                  >
                    <ElOption v-for="pr in allProtocols" :key="`in-${pr}`" :value="pr" :label="tr('入站: {0}', pr)" />
                  </ElSelect>
                  <ElSelect
                    v-model="c.outboundProtocol"
                    class="mono"
                    :disabled="!canManage"
                    :aria-label="tr('协议转换')"
                    :teleported="false"
                    popper-class="zw-select-popper"
                  >
                    <ElOption v-for="pr in allProtocols" :key="`out-${pr}`" :value="pr" :label="tr('出站: {0}', pr)" />
                  </ElSelect>
                  <ElButton size="small" type="danger" plain native-type="button" :aria-label="tr('移除')" @click="epForm.protocolConversions.splice(idx, 1)">
                    <Trash2 :size="13" :stroke-width="1.8" />
                  </ElButton>
                </div>
                <div v-if="!epForm.protocolConversions.length" class="hint">{{ tr('当前服务端默认需在团队与 Key 两级开启协议转换开关才会命中转换路由。') }}</div>
              </div>

              <div class="sub-box">
                <div class="sub-box-title" style="display: inline-flex; align-items: center; gap: 6px">
                  <span>{{ tr('底层兼容与协议参数（低频）') }}</span>
                  <ContextTip
                    :title="tr('何时调整底层兼容与协议参数')"
                    :summary="tr('常规 OpenAI / Anthropic / Gemini 兼容渠道均无需填写。仅在接入火山方舟 ep- 推理接入点、限制特定中转站入参字段，或手动覆盖渠道对话能力时按需配置。')"
                    :width="360"
                  />
                </div>
                <div class="form-grid adv-compat-grid" style="margin-bottom: 12px">
                  <div v-if="!endpointAzure" class="field">
                    <label class="label-with-tip">
                      <span>{{ tr('厂商推理接入点 ID') }}</span>
                      <ContextTip
                        :title="tr('厂商推理接入点 ID')"
                        :summary="tr('专为火山方舟等厂商分配独立推理接入点编号（如 ep-2026xxxx）的渠道提供。填写后出站请求的 model 字段将优先发送此值，普通按模型名调用的供应商留空即可。')"
                        :width="340"
                      />
                    </label>
                    <ElInput v-model="epForm.providerEndpointId" class="mono" :placeholder="tr('如 ep-xxxx（留空不覆写）')" />
                  </div>
                  <div class="field">
                    <label class="label-with-tip">
                      <span>{{ tr('默认协议 Profile') }}</span>
                      <ContextTip
                        :title="tr('默认协议 Profile')"
                        :summary="tr('用于记录供应商侧兼容配置标签（如百炼出厂预设的 standard）。实际入参校验以下方「渠道入参校验」与适配器规则为准，普通场景留空即可。')"
                        :width="340"
                      />
                    </label>
                    <ElInput v-model="epForm.profile" list="ep-profile-list" class="mono" :placeholder="tr('如 standard（通常留空）')" />
                  </div>
                </div>

                <div class="sub-box-divider">
                  <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 6px">
                    <div class="sub-box-title" style="margin: 0; display: inline-flex; align-items: center; gap: 6px">
                      <span>{{ tr('渠道入参校验') }}</span>
                      <ContextTip
                        :title="tr('渠道入参校验（requestProfiles）')"
                        :summary="tr('按协议引用 Protocol 侧预置的 JSON Schema 2020-12 校验规则（如 deepseek-chat、ark-chat 或自定义中转站规则），在请求发往上游前拦截该渠道不支持的字段或参数上限。标准渠道留空即沿用内置校验。')"
                        :width="360"
                      />
                    </div>
                    <ElButton size="small" native-type="button" @click="epForm.requestProfilesRows.push({ key: epForm.protocols[0] || 'openai-chat', value: '' })">
                      <Plus :size="13" :stroke-width="2" />
                      <span>{{ tr('添加渠道校验') }}</span>
                    </ElButton>
                  </div>
                  <div class="sub">{{ tr('可选。仅对当前线路生效，用于限制特定中转站不支持的请求字段。') }}</div>
                  <div v-for="(r, idx) in epForm.requestProfilesRows" :key="idx" class="kv-row">
                    <ElSelect
                      v-model="r.key"
                      class="mono"
                      :disabled="!canManage"
                      :aria-label="tr('协议')"
                      :teleported="false"
                      popper-class="zw-select-popper"
                    >
                      <ElOption v-for="pr in epForm.protocols.length ? epForm.protocols : categoryProtocols" :key="pr" :value="pr" :label="pr" />
                    </ElSelect>
                    <ElInput v-model="r.value" list="ep-profile-list" class="mono" :placeholder="tr('如 ark-chat')" />
                    <ElButton size="small" type="danger" plain native-type="button" :aria-label="tr('移除')" @click="epForm.requestProfilesRows.splice(idx, 1)">
                      <Trash2 :size="13" :stroke-width="1.8" />
                    </ElButton>
                  </div>
                  <datalist id="ep-profile-list"><option v-for="pf in knownValidationProfiles" :key="pf" :value="pf" /></datalist>
                  <div v-if="canManage && packages.security" class="hint" style="margin-top: 6px">
                    {{ tr('请求头、时间生成器和代理使用已保存的出站策略。') }}
                    <a href="#/outbound" target="_blank" rel="opener" class="outbound-inline-link">{{ tr('管理出站策略') }}<ArrowUpRight :size="13" /></a>
                  </div>
                </div>

                <div class="sub-box-divider">
                  <div class="sub-box-title" style="display: inline-flex; align-items: center; gap: 6px; margin-bottom: 6px">
                    <span>{{ tr('渠道能力覆盖') }}</span>
                    <ContextTip
                      :title="tr('渠道能力覆盖（capabilitySupport）')"
                      :summary="tr('按原生协议手动声明该线路是否支持 5 项对话能力（tools、vision、systemInstruction、structuredOutput、thinking）。多渠道选路时，网关会跳过已知不支持本次请求特征的渠道；手动声明优先于自动体检，留空则完全交给体检结果。')"
                      :width="360"
                    />
                  </div>
                  <div class="sub" style="margin-bottom: 6px">{{ tr('可选。按原生协议用 JSON 声明是否支持 tools / vision / systemInstruction / structuredOutput / thinking。') }}</div>
                  <ElInput v-model="epForm.capabilitySupportText" type="textarea" class="mono" :rows="3" placeholder='{"openai-chat": {"tools": true, "vision": false}}' />
                </div>
              </div>
            </div>
          </ElDisclosure>
        </template>

        <!-- Models Form -->
        <template v-else-if="editorKind === 'models'">
          <div class="form-grid">
            <div v-if="packages.routing || editorIsNew" class="field"><label>{{ tr('型号 ID') }}</label><ElInput v-model="modelForm.id" class="mono" :disabled="!editorIsNew" required /></div>
            <div class="field">
              <label>{{ tr('模型厂商') }}</label>
              <CatalogPicker v-model="modelForm.vendorId" :label="tr('模型厂商')" :items="data.vendors" :names-only="!packages.routing"
                :disabled="saving" :create-kind="canManage ? 'vendors' : undefined" @create="createRelated" />
            </div>
            <div class="field"><label for="model-display-name">{{ tr('展示名称') }}</label><ElInput id="model-display-name" v-model="modelForm.displayName" aria-describedby="model-language-hint" required /></div>
            <div class="field">
              <label>{{ tr('分类') }}</label>
              <ElSelect
                v-model="modelForm.category"
                @change="value => { if (value !== 'chat') modelAdvancedOpen = true }"
                :disabled="!canManage"
                :aria-label="tr('分类')"
                :teleported="false"
                popper-class="zw-select-popper"
              >
                <ElOption value="chat" :label="tr('对话推理')" />
                <ElOption value="image" :label="tr('图像生成')" />
                <ElOption value="video" :label="tr('视频生成')" />
                <ElOption value="realtime" :label="tr('实时语音')" />
                <ElOption value="embedding" :label="tr('向量嵌入')" />
                <ElOption value="rerank" :label="tr('语义重排')" />
                <ElOption value="audio" :label="tr('语音合成/识别')" />
              </ElSelect>
            </div>
            <div id="model-language-hint" class="sub" style="grid-column: 1 / -1">
              {{ tr('出厂名称和简介随界面语言切换。自定义的字段在所有语言下都显示你填写的原文。') }}
            </div>
            <div v-if="!editorIsNew && !modelAdvancedOpen && modelForm.contextWindow && modelForm.maxOutputTokens" class="field" style="grid-column: 1 / -1">
              <label>{{ tr('模型规格') }}</label>
              <ElButton native-type="button" text @click="modelAdvancedOpen = true">
                {{ tr('上下文 {0} Token，最多输出 {1} Token · 修改', formatTokenLimit(modelForm.contextWindow), formatTokenLimit(modelForm.maxOutputTokens)) }}
              </ElButton>
            </div>
            <template v-else>
              <div class="field">
                <label for="model-context-window">{{ tr('上下文窗口') }}</label>
                <TokenLimitInput id="model-context-window" v-model="modelForm.contextWindow" :placeholder="tr('留空为未知')" />
              </div>
              <div class="field">
                <label for="model-output-limit">{{ tr('最大输出') }}</label>
                <TokenLimitInput id="model-output-limit" v-model="modelForm.maxOutputTokens" :placeholder="tr('留空为未知')" />
              </div>
            </template>
            <ElAlert v-if="modelLimitWarning" type="warning" :closable="false" show-icon style="grid-column: 1 / -1">
              {{ tr('{0}可以先保存，稍后补充。', modelLimitWarning) }}
            </ElAlert>
          </div>

          <ElDisclosure
            class="adv-disclosure"
            data-advanced="model"
            v-model:open="modelAdvancedOpen"
          >
            <template #title>
              <div class="adv-summary-main">
                <span class="adv-title">{{ tr('高级与扩展信息') }}</span>
                <span class="adv-subtitle">{{ canManagePricing ? tr('型号资料、模态与能力、参考采购价、广场标签')
                  : tr('型号资料、模态与能力、广场标签') }}</span>
              </div>
              <div class="adv-summary-side">
                <ElTag v-if="modelAdvancedSummary" type="primary" effect="light" size="small">{{ modelAdvancedSummary }}</ElTag>
                <span v-else class="adv-default-hint">{{ tr('默认') }}</span>
              </div>
            </template>
            <div class="adv-body">
              <div class="form-grid">
                <div class="field"><label>{{ tr('模型代码') }}</label><ElInput v-model="modelForm.modelCode" class="mono" :placeholder="tr('留空默认同 ID')" /></div>
                <div class="field"><label>{{ tr('发布月份') }}</label><ElInput v-model="modelForm.releaseMonth" class="mono" :placeholder="tr('例如 2026-03')" /><span class="field-focus-tip">{{ tr('可选，格式 YYYY-MM，如 2026-03') }}</span></div>
                <div class="field" style="grid-column: 1 / -1">
                  <label for="model-description">{{ tr('模型简介') }}</label>
                  <ElInput id="model-description" v-model="modelForm.description" type="textarea" :rows="2" aria-describedby="model-language-hint" />
                  <span class="field-focus-tip">{{ tr('可选') }}</span>
                </div>
                <div class="sub-box form-wide">
                  <div class="sub-box-title">{{ tr('输入 / 输出模态') }}</div>
                  <div style="display: flex; gap: 18px; flex-wrap: wrap">
                    <div>
                      <div class="hint" style="margin-bottom: 5px">{{ tr('输入模态') }}</div>
                      <div class="chip-grid">
                        <ElButton v-for="mod in allModalities" :key="`in-${mod}`" native-type="button" class="chip-toggle" :class="{ active: modelForm.inputModalities.includes(mod) }" :aria-pressed="modelForm.inputModalities.includes(mod)" @click="toggleArrayItem(modelForm.inputModalities, mod)"><Check v-if="modelForm.inputModalities.includes(mod)" :size="12" :stroke-width="2.4" aria-hidden="true" /><span>{{ modalityLabels[mod] || mod }}</span></ElButton>
                      </div>
                    </div>
                    <div>
                      <div class="hint" style="margin-bottom: 5px">{{ tr('输出模态') }}</div>
                      <div class="chip-grid">
                        <ElButton v-for="mod in allModalities" :key="`out-${mod}`" native-type="button" class="chip-toggle" :class="{ active: modelForm.outputModalities.includes(mod) }" :aria-pressed="modelForm.outputModalities.includes(mod)" @click="toggleArrayItem(modelForm.outputModalities, mod)"><Check v-if="modelForm.outputModalities.includes(mod)" :size="12" :stroke-width="2.4" aria-hidden="true" /><span>{{ modalityLabels[mod] || mod }}</span></ElButton>
                      </div>
                    </div>
                  </div>
                </div>
                <div class="sub-box form-wide">
                  <div class="sub-box-title">{{ tr('支持能力') }}</div>
                  <div class="chip-grid">
                    <ElButton v-for="cap in allCapabilities" :key="cap" native-type="button" class="chip-toggle" :class="{ active: modelForm.capabilities.includes(cap) }" :aria-pressed="modelForm.capabilities.includes(cap)" @click="toggleArrayItem(modelForm.capabilities, cap)"><Check v-if="modelForm.capabilities.includes(cap)" :size="12" :stroke-width="2.4" aria-hidden="true" /><span>{{ capabilityLabels[cap] || cap }}</span></ElButton>
                  </div>
                </div>
                <div v-if="canManagePricing" class="sub-box form-wide">
                  <div class="sub-box-title">{{ tr('参考采购价（每百万 Token，选填）') }}</div>
                  <div class="hint" style="margin-bottom: 10px">{{ tr('有定价权限的管理员共享此参考价。仅预填首次采购草稿，不更改已生效的价格。清空三项可恢复内置参考价。') }}</div>
                  <div class="form-grid-3">
                    <div class="field" style="grid-column: 1 / -1">
                      <label>{{ tr('币种') }}</label>
                      <ElSegmented v-model="modelCostForm.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('币种')" @change="markModelCostEdited" />
                    </div>
                    <div class="field">
                      <label>{{ tr('未命中输入') }}</label>
                      <ElInput v-model="modelCostForm.cacheMiss" class="num" type="text" inputmode="decimal" :placeholder="tr('如：{0}', '0.00')" @input="markModelCostEdited" />
                    </div>
                    <div class="field">
                      <label>{{ tr('缓存命中输入') }}</label>
                      <ElInput v-model="modelCostForm.cacheHit" class="num" type="text" inputmode="decimal" :placeholder="tr('如：{0}', '0.00')" @input="markModelCostEdited" />
                    </div>
                    <div class="field">
                      <label>{{ tr('输出生成') }}</label>
                      <ElInput v-model="modelCostForm.output" class="num" type="text" inputmode="decimal" :placeholder="tr('如：{0}', '0.00')" @input="markModelCostEdited" />
                    </div>
                  </div>
                </div>
                <div class="field model-tags">
                  <label for="model-tags">{{ tr('角标与标签') }}</label>
                  <div class="model-tag-controls">
                    <div class="chip-grid" role="group" :aria-label="tr('模型广场角标')" aria-describedby="model-badge-hint">
                      <ElCheckbox v-for="badge in modelBadges" :key="badge.tag" class="inline-check model-badge-choice"
                        :model-value="selectedBadges.includes(badge)" @change="toggleModelBadge(badge)">
                        {{ badge.action || badge.label }}
                      </ElCheckbox>
                    </div>
                    <div class="custom-tag-area">
                      <div v-if="customModelTags.length" class="chip-grid">
                        <span v-for="tag in customModelTags" :key="tag" class="tag-chip mono">
                          <span>{{ tag }}</span>
                          <ElButton v-if="canManage" native-type="button" class="tag-chip-remove" :aria-label="tr('移除 {0}', tag)" @click="removeCustomTag(tag)">
                            <X :size="12" aria-hidden="true" />
                          </ElButton>
                        </span>
                      </div>
                      <div class="custom-tag-input-row">
                        <ElInput
                          id="model-tags"
                          v-model="customTagDraft"
                          class="mono"
                          :placeholder="tr('输入自定义标签后按回车添加')"
                          @keydown.enter.prevent="addCustomTag"
                          @blur="addCustomTag"
                        />
                        <ElButton v-if="canManage" native-type="button" class="btn btn-sm" :disabled="!customTagDraft.trim()" @click="addCustomTag">
                          <Plus :size="13" aria-hidden="true" />
                          <span>{{ tr('添加') }}</span>
                        </ElButton>
                      </div>
                    </div>
                  </div>
                  <span id="model-badge-hint" class="hint">{{ tr('综合推荐按「推荐、热门、上新」排序。卡片只显示一个角标，优先顺序为「推荐、新、热门」。近 30 天发布的模型也会显示「新」。') }}</span>
                </div>
                <div class="field"><label>{{ tr('版本号') }}</label><ElInput v-model="modelForm.version" class="mono" :placeholder="tr('例如 2026-03')" /><span class="field-focus-tip">{{ tr('可选') }}</span></div>
                <div class="field">
                  <label>{{ tr('生命周期') }}</label>
                  <ElSelect
                    v-model="modelForm.lifecycle"
                    :disabled="!canManage"
                    :aria-label="tr('生命周期')"
                    :teleported="false"
                    popper-class="zw-select-popper"
                  >
                    <ElOption value="active" :label="tr('正常使用')" />
                    <ElOption value="preview" :label="tr('预览中')" />
                    <ElOption value="deprecated" :label="tr('已弃用')" />
                  </ElSelect>
                </div>
                <div class="field"><label>{{ tr('上架日期') }}</label><ElDatePicker v-model="modelForm.releaseDate" type="date" value-format="YYYY-MM-DD" :placeholder="tr('选择日期')" :teleported="false" /></div>
                <div class="field"><label>{{ tr('官方文档链接') }}</label><ElInput v-model="modelForm.documentationUrl" class="mono" :placeholder="tr('如：{0}', 'https://docs.example.com')" /></div>
                <div class="field" style="grid-column: 1 / -1">
                  <label for="model-license">{{ tr('开源协议 / 许可') }}</label>
                  <ElSelect id="model-license" v-model="modelForm.license" filterable allow-create default-first-option clearable
                    value-on-clear="" :placeholder="tr('如：{0}', 'MIT / Apache-2.0 / Commercial')">
                    <ElOption v-for="license in licenses" :key="license" :label="license" :value="license" />
                  </ElSelect>
                </div>
              </div>
            </div>
          </ElDisclosure>
        </template>

        <!-- Providers Form -->
        <template v-else-if="editorKind === 'providers'">
          <ElDisclosure v-if="editorIsNew && !provForm.region && !provForm.azure" class="adv-panel provider-region-panel">
            <template #title>
              <div class="adv-summary-main">
                <span class="adv-title">{{ tr('地域快捷预设') }}</span>
                <span class="adv-subtitle">{{ tr('仅接入阿里云百炼多地域时按地域自动填充，其他供应商直接填写下方信息即可') }}</span>
              </div>
            </template>
            <div class="adv-body">
              <div class="field">
                <label for="provider-region">{{ tr('供应商与地域') }}</label>
                <ElSelect
                  id="provider-region"
                  :model-value="provForm.region?.code || ''"
                  :disabled="!canManage || !editorIsNew"
                  :empty-values="[null, undefined]"
                  :placeholder="tr('通用或手动配置')"
                  :aria-label="tr('供应商与地域')"
                  :teleported="false"
                  popper-class="zw-select-popper"
                  @update:model-value="selectBailianRegion(provForm, bailianRegions.find(r => r.code === $event) || null)"
                >
                  <ElOption value="" :label="tr('通用或手动配置')" />
                  <ElOption v-for="r in bailianRegions" :key="r.code" :value="r.code" :label="tr('阿里云百炼 · {0}', r.name)" />
                </ElSelect>
              </div>
            </div>
          </ElDisclosure>
          <div class="form-grid">
            <div v-if="editorIsNew && !provForm.region" class="field" style="grid-column: 1 / -1">
              <label for="provider-connection">{{ tr('接入方式') }}</label>
              <ElSelect id="provider-connection" :model-value="provForm.azure" :aria-label="tr('接入方式')"
                :disabled="!canManage" popper-class="zw-select-popper" @update:model-value="switchConnection">
                <ElOption :value="false" :label="tr('通用或手动配置')" />
                <ElOption :value="true" :label="tr('Azure OpenAI 与 Foundry')" />
              </ElSelect>
            </div>
            <div v-if="provForm.region" class="field" style="grid-column: 1 / -1">
              <label for="provider-region">{{ tr('供应商与地域') }}</label>
              <ElSelect
                id="provider-region"
                :model-value="provForm.region?.code || ''"
                :disabled="!canManage || !editorIsNew"
                :empty-values="[null, undefined]"
                :placeholder="tr('通用或手动配置')"
                :aria-label="tr('供应商与地域')"
                :teleported="false"
                popper-class="zw-select-popper"
                @update:model-value="selectBailianRegion(provForm, bailianRegions.find(r => r.code === $event) || null)"
              >
                <ElOption value="" :label="tr('通用或手动配置')" />
                <ElOption v-for="r in bailianRegions" :key="r.code" :value="r.code" :label="tr('阿里云百炼 · {0}', r.name)" />
              </ElSelect>
            </div>
            <div v-if="packages.routing" class="field">
              <label for="provider-id">{{ tr('供应商 ID') }}</label>
              <ElInput id="provider-id" v-model="provForm.id" class="mono" :disabled="!editorIsNew" required
                :placeholder="provForm.region ? tr('例如 bailian.') + provForm.region.code : tr('例如 deepseek-official')" />
              <span v-if="editorIsNew && provForm.region" class="field-focus-tip">{{ tr('已自动填写。同地域新增第二条线路时，可修改 bailian. 后面的名称。') }}</span>
            </div>
            <div class="field"><label>{{ tr('显示名称') }}</label><ElInput v-model="provForm.name" :required="!provForm.azure" :placeholder="resource?.host" /></div>
            <div v-if="provForm.region" class="field" style="grid-column: 1 / -1">
              <label for="provider-workspace">{{ tr('业务空间 ID') }}</label>
              <ElInput id="provider-workspace" v-model="provForm.workspace" class="mono" :required="!provForm.region.shared"
                :readonly="!editorIsNew" maxlength="63" :placeholder="tr('从百炼控制台的业务空间管理中复制')" />
              <span class="field-focus-tip">{{ provForm.region.shared ? tr('推荐填写；留空将使用共享域名') : tr('当前地域必填') }}</span>
              <div v-if="regionAddress" class="hint mono" style="overflow-wrap: anywhere">{{ regionAddress }}</div>
              <div class="hint" v-if="editorIsNew">{{ tr('请使用{0}地域的 Key，模型和价格按该地域单独配置。{1}', provForm.region.name, provForm.region.shared && !provForm.workspace ? tr('留空将使用共享域名。') : '') }}</div>
              <div class="hint" v-else>{{ tr('切换地域或业务空间请新增供应商，已有任务仍从原地址查询。') }}</div>
            </div>
            <div v-else class="field" style="grid-column: 1 / -1">
              <label for="provider-url">{{ provForm.azure ? tr('Azure 资源地址') : tr('默认 Base URL') }}</label>
              <ElInput id="provider-url" v-model="provForm.baseUrl" class="mono" :required="provForm.azure"
                :placeholder="tr('如：{0}', provForm.azure ? 'https://example.openai.azure.com/openai/v1/' : 'https://api.deepseek.com/v1')" />
              <div v-if="resource" class="hint" role="status">
                {{ resource.error || azureSummary(resource.host, resource.deployment, azureProtocols(resource), azureAlias) }}
              </div>
              <div v-else-if="provForm.id === 'bailian-beijing' || provForm.baseUrl.toLowerCase().includes('dashscope')" class="hint">{{ tr('阿里云百炼只需填写域名根地址（如 https://dashscope.aliyuncs.com，不要加 /v1），网关会按对话、文生图、视频等协议自动拼接对应路径。') }}</div>
              <div v-else-if="editorIsNew" class="hint">{{ tr('通用 OpenAI 兼容服务填写到版本路径（通常为 /v1，自动拼接 /chat/completions 或 /models）；阿里云百炼 / 火山方舟等多协议官方站只填域名根地址（勿加 /v1），网关按协议自动拼接路径。') }}</div>
            </div>
            <div class="sub-box form-wide">
              <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px">
                <div class="sub-box-title" style="margin: 0; display: inline-flex; align-items: center; gap: 6px">
                  <KeyRound :size="14" style="color: var(--accent)" />
                  <span>{{ tr('供应商默认凭据') }}</span>
                </div>
                <div v-if="!editorIsNew" style="display: inline-flex; align-items: center; gap: 6px">
                  <ElTag :type="badgeTagType(formatCredentialSummary({ credentialMode: provForm.currentCredentialMode, credentialMask: provForm.currentCredentialMask, credentialKeyVersion: provForm.currentCredentialKeyVersion, apiKeyEnv: provForm.apiKeyEnv }, false).badgeClass)" effect="light" size="small">
                    {{ formatCredentialSummary({ credentialMode: provForm.currentCredentialMode, credentialMask: provForm.currentCredentialMask, credentialKeyVersion: provForm.currentCredentialKeyVersion, apiKeyEnv: provForm.apiKeyEnv }, false).badgeLabel }}
                  </ElTag>
                  <span class="mono" style="font-size: 11.5px; color: var(--text-muted)">
                    {{ formatCredentialSummary({ credentialMode: provForm.currentCredentialMode, credentialMask: provForm.currentCredentialMask, credentialKeyVersion: provForm.currentCredentialKeyVersion, apiKeyEnv: provForm.apiKeyEnv }, false).detail }}
                  </span>
                </div>
              </div>
              <div class="form-grid">
                <div class="field" :class="{ 'provider-action-wide': provForm.credAction === 'keep' }">
                  <label for="provider-credential">{{ tr('凭据操作') }}</label>
                  <ElSelect
                    id="provider-credential"
                    v-model="provForm.credAction"
                    :disabled="!canManage"
                    :aria-label="tr('凭据操作')"
                    :teleported="false"
                    popper-class="zw-select-popper"
                    @change="provForm.managedApiKey = ''"
                  >
                    <ElOption value="keep" :label="editorIsNew ? (customProvider || provForm.azure ? tr('暂不设置（稍后配置密钥）') : tr('暂不设置（无需凭据，或由接入点 / 环境变量提供）')) : tr('保留当前凭据（不改动）')" />
                    <ElOption value="managed" :label="provForm.currentCredentialMode === 'managed' ? tr('轮换托管加密 API Key') : tr('设置托管加密 API Key')" />
                    <ElOption value="env" :label="tr('使用环境变量')" />
                    <ElOption v-for="alias in azureAliases" :key="alias" :value="'identity:' + alias" :label="tr('身份 · {0}', alias)" />
                    <ElOption v-if="customProvider" value="anonymous" :label="tr('免密')" />
                    <ElOption v-if="!editorIsNew && provForm.currentCredentialMode !== 'none'" value="clear" :label="tr('清除凭据配置')" />
                  </ElSelect>
                </div>
                <div v-if="provForm.credAction === 'managed'" class="field">
                  <label for="provider-managed-key">{{ tr('托管 API Key') }}</label>
                  <ElInput
                    id="provider-managed-key"
                    v-model="provForm.managedApiKey"
                    class="mono"
                    type="password"
                    show-password
                    autocomplete="new-password"
                    :placeholder="tr('粘贴供应商 API Key')"
                    required
                  />
                  <span class="field-focus-tip">{{ tr('加密保存，仅限写入。保存后立即清空输入框。') }}</span>
                </div>
                <div v-else-if="provForm.credAction === 'env'" class="field">
                  <label for="provider-key-env">{{ tr('环境变量名') }}</label>
                  <ElInput id="provider-key-env" v-model="provForm.apiKeyEnv" class="mono" :placeholder="provForm.region ? tr('例如 DASHSCOPE_API_KEY_') + provForm.region.code.toUpperCase().replaceAll('-', '_') : tr('例如 DEEPSEEK_API_KEY')" required />
                </div>
                <div v-else-if="provForm.credAction === 'clear'" class="field" style="justify-content: center">
                  <div class="hint">{{ tr('保存后将移除供应商凭据，可能影响所有继承该凭据的接入点。') }}</div>
                </div>
                <div v-if="showAuthHeader" class="field">
                  <label for="provider-auth-header">{{ tr('自定义认证头') }}</label>
                  <ElInput id="provider-auth-header" v-model="provForm.authHeader" class="mono" :disabled="!canManage"
                    :placeholder="tr('选填，例如 api-key')" autocomplete="off" maxlength="128" clearable />
                </div>
              </div>
              <div class="hint mono" style="margin-top: 8px">{{ providerAuthHeaderHint }}</div>
            </div>
            <div class="field form-wide"><label for="provider-description">{{ tr('供应商简介') }}</label><ElInput id="provider-description" v-model="provForm.description" /><span class="field-focus-tip">{{ tr('可选') }}</span></div>
          </div>
        </template>

        <!-- Vendors Form -->
        <template v-else>
          <div class="form-grid">
            <div class="field"><label>{{ tr('厂商 ID') }}</label><ElInput v-model="vendForm.id" class="mono" :disabled="!editorIsNew" required :placeholder="tr('例如：deepseek')" /></div>
            <div class="field"><label for="vendor-name">{{ tr('厂商名称') }}</label><ElInput id="vendor-name" v-model="vendForm.name" aria-describedby="vendor-language-hint" required /></div>
            <div id="vendor-language-hint" class="sub form-wide">
              {{ tr('内置厂商的默认名称随界面语言切换。自定义名称在所有语言下均按原文显示。') }}
            </div>
            <div class="field form-wide"><label>{{ tr('厂商 Logo URL') }}</label><ElInput v-model="vendForm.logoUrl" class="mono" :placeholder="tr('如：{0}', 'https://cdn.example.com/logos/deepseek.svg')" /><span class="field-focus-tip">{{ tr('可选') }}</span></div>
            <div class="field form-wide"><label for="vendor-description">{{ tr('厂商简介') }}</label><ElInput id="vendor-description" v-model="vendForm.description" /><span class="field-focus-tip">{{ tr('可选') }}</span></div>
          </div>
        </template>

        </fieldset>
        <div v-if="editorKind === 'publications' && mixedPreview" ref="mixedPanel" tabindex="-1">
          <MixedRoutesPreview :preview="mixedPreview" :public-model="pubForm.publicModel" />
        </div>
        <ElAlert v-if="editorError" type="error" :closable="false" show-icon>{{ editorError }}</ElAlert>
      </div>

      <div class="modal-footer" :style="{ justifyContent: (!editorIsNew && editorKind === 'providers' && hasPerm('catalog')) ? 'space-between' : 'flex-end' }">
        <span v-if="(parentKind || importTarget) && !departure" class="sub related-hint">{{ tr('只保存当前项，原表单不会提交。') }}</span>
        <ElButton
          v-if="!editorIsNew && editorKind === 'providers' && !provForm.azure && hasPerm('catalog')"
          ref="discoverButton"
          native-type="button"
          type="primary" plain
          :disabled="saving"
          @click="discoverProviderModels()"
        >
          <Compass :size="14" />
          <span>{{ tr('发现上游模型') }}</span>
        </ElButton>
        <div v-if="departure === 'discovery'" class="departure" role="status">
          {{ tr('发现模型只使用已保存的连接信息和凭据。当前修改保留在编辑中。') }}
          <ElButton class="btn btn-sm" native-type="button" @click="departure = ''">{{ tr('返回编辑') }}</ElButton>
          <ElButton class="btn btn-sm btn-primary" native-type="button" @click="discoverProviderModels(true)">{{ tr('按已保存配置发现') }}</ElButton>
        </div>
        <div v-else-if="departure === 'discard'" class="departure" role="alert">
          {{ tr('离开后会丢弃本次未保存的接入信息。') }}
          <ElButton ref="continueEditing" class="btn btn-sm" native-type="button" @click="departure = ''">{{ tr('继续编辑') }}</ElButton>
          <ElButton native-type="button" class="btn btn-sm btn-danger" @click="finishEditor">{{ tr('放弃并离开') }}</ElButton>
        </div>
        <div v-else style="display: flex; gap: 8px">
          <ElButton class="btn" native-type="button" :disabled="saving" @click="closeEditor(true)">{{ canManage ? tr('取消') : tr('关闭') }}</ElButton>
          <ElButton v-if="canManage" class="btn btn-primary" native-type="submit" :disabled="saving || !!departure">
            <template v-if="editorKind === 'publications' && mixed">
              {{ mixedPreview ? tr('确认保存跨型号主备') : tr('预览跨型号主备') }}
            </template>
            <template v-else>{{ saving ? tr('保存中…') : parentKind || importTarget ? tr('保存并选用') : tr('保存变更') }}</template>
          </ElButton>
        </div>
      </div>
    </form>
</template>

<style scoped src="./catalog.css"></style>
<style scoped>
.editor-fields { display: contents; }
.editor-fields a.btn { text-decoration: none; }
.pub-active-control { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.pub-active-note { font-size: 12px; color: var(--text-muted); line-height: 1.45; }
.quote-check-wrap { display: inline-flex; align-items: center; gap: 4px; }
.provider-action-wide { grid-column: 1 / -1; }
.switch-label-text { font-size: inherit; cursor: pointer; }
.departure { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; padding: 8px; font-size: 13px; }
.editor-heading, .candidate-heading { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.editor-back { color: var(--accent); padding-inline-start: 0; }
.editor-heading h3:not(:first-child) { border-left: 1px solid var(--border-strong); padding-left: 14px; }
.related-hint { margin-right: auto; }
.candidate-heading { margin-bottom: 10px; }
.candidate-heading .sub-box-title { flex: 1 1 auto; }
.candidate-heading .btn { white-space: nowrap; }
.sub-box > .hint { color: var(--text-muted); font-size: 12px; }
.model-tags { grid-column: 1 / -1; }
.model-tag-controls { display: flex; flex-direction: column; gap: 10px; }
.custom-tag-area { display: flex; flex-direction: column; gap: 8px; }
.custom-tag-input-row { display: flex; align-items: center; gap: 8px; }
.custom-tag-input-row .el-input { flex: 1 1 220px; min-width: 0; }
.guest-price-preview { display: flex; flex-direction: column; gap: 3px; }
.tag-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 8px 3px 10px;
  border-radius: 999px;
  border: 1px solid var(--border-strong);
  background: var(--surface);
  color: var(--text-secondary);
  font-size: 12px;
}
.tag-chip-remove {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  padding: 0;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: var(--text-muted);
  cursor: pointer;
}
.tag-chip-remove:hover { background: var(--surface-hover); color: var(--text); }
.chip-more {
  border-style: dashed;
  color: var(--accent);
  border-color: var(--accent);
  background: var(--accent-soft);
}
.adv-summary-main {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px 8px;
  min-width: 0;
}
.adv-title { font-size: 13px; font-weight: 600; color: var(--text); }
.adv-subtitle { font-size: 12px; color: var(--text-muted); }
.adv-summary-side {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}
.adv-default-hint { font-size: 11.5px; color: var(--text-muted); }
.adv-cred-detail { font-size: 11.5px; color: var(--text-muted); }
.adv-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.adv-body > .sub-box {
  background: var(--surface);
}
.label-with-tip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  white-space: nowrap;
}
.adv-wide-labels {
  --field-label-w: 192px;
  --field-label-wrap: nowrap;
}
.adv-compat-grid {
  --field-label-w: 148px;
  --field-label-wrap: nowrap;
}
.sub-box-divider {
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--border-subtle);
}
.outbound-inline-link {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  margin-left: 6px;
  color: var(--accent);
  font-weight: 500;
  text-decoration: none;
}
.outbound-inline-link:hover { text-decoration: underline; }
.model-badge-choice {
  padding: 6px 10px;
  min-height: 34px;
  border: 1px solid var(--border-strong);
  border-radius: 999px;
  white-space: nowrap;
}
.model-badge-choice:has(:checked),
.model-badge-choice.is-checked {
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
.protocol-controls > .el-select, .protocol-controls > :nth-child(2) { flex: 1 1 180px; min-width: 0; }
.protocol-hop { padding: 6px 0 0 12px; }
.protocol-hop .mono { flex: 1 1 100px; min-width: 0; overflow-wrap: anywhere; }
.ep-order-row {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto auto;
  gap: 8px;
  align-items: center;
  margin-bottom: 8px;
}
.ep-order-row--compact {
  grid-template-columns: auto minmax(0, 1fr) auto;
}
.kv-row {
  display: grid;
  grid-template-columns: 185px 1fr auto;
  gap: 8px;
  align-items: center;
  margin-bottom: 8px;
}
.publish-source-box {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px;
  border-radius: 10px;
  background: var(--accent-soft);
  border: 1px solid rgba(0, 113, 227, 0.22);
}
.publish-source-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 12px;
}
.publish-source-info {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  font-size: 13px;
}
.publish-source-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--accent-soft-text);
}
.publish-target-field {
  margin-top: 2px;
}
@media (max-width: 720px) {
  .form-grid { grid-template-columns: minmax(0, 1fr); }
  .ep-order-row { grid-template-columns: auto minmax(0, 1fr) auto; }
  .ep-order-row .catalog-picker { grid-column: 2 / -1; }
  .ep-order-row .quote-check-wrap { grid-column: 1 / 3; }
  .candidate-heading .sub-box-title { flex-basis: 100%; }
  .modal-footer { flex-wrap: wrap; }
}
@media (max-width: 540px) {
  .editor-heading { flex-direction: column; align-items: start; }
  .editor-heading h3:not(:first-child) { border-left: 0; padding-left: 0; }
}
</style>
