<script setup>
import RowDelete from '../components/RowDelete.vue'
import TeamName from '../components/TeamName.vue'
import { locale, tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ArrowRightLeft, CheckCircle2, Pencil, Plus, RefreshCw, Search, Trash2, X } from 'lucide-vue-next'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import PricingPreview from '../components/PricingPreview.vue'
import PricingCardFields from '../components/PricingCardFields.vue'
import { cardVersion, hasTextRates, missingRateNames, purchaseGaps, quoteModes, requiredDecString } from '../utils/pricingCard.js'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import { repeatedLabels, routeLabel } from '../components/catalog/catalogOptions.js'
import HistoryFilter from '../components/catalog/HistoryFilter.vue'
import { canSearchTeams, endpointPage, publicationPage, teamPage } from '../components/catalog/routingChoices.js'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { CURRENCY_OPTIONS, currencyFilterOptions, ElAlert, ElButton, ElCheckbox, ElDatePicker, ElDisclosure, ElInput, ElOption, ElSegmented, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'
import { useControlPage } from '../api/useControlPage.js'
import { useWorkspace } from '../utils/workspace.js'
import {
  buildPriceSyncApplyItems,
  buildPriceSyncPreviewPayload,
  currencySymbol,
  formatExactDecimal,
  formatNativeMetric,
  formatPriceChangeType,
  formatPriceRate,
  isUnknownSentinel,
  priceSyncRowKey,
} from '../utils/format.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const packages = useWorkspace()
const emit = defineEmits(['toast', 'navigate'])

const syncCurrencyOptions = computed(() => currencyFilterOptions(tr('随卡')))
const syncPurposeOptions = computed(() => [
  { value: '', label: tr('全部用途') },
  { value: 'PURCHASE', label: tr('采购成本') },
  { value: 'SALE', label: tr('对客售价') },
])
const endpointSchemeOptions = computed(() => [
  { value: 'PURCHASE:CARD', label: tr('采购成本 · 价目卡') },
  { value: 'SALE:CARD', label: tr('对客售价 · 价目卡') },
  { value: 'SALE:COST_PLUS', label: tr('对客售价 · 采购加成') },
])
const guestModeOptions = computed(() => [
  { value: 'NONE', label: tr('隐藏报价') },
  { value: 'FIXED_LIST', label: tr('固定价目卡') },
  { value: 'ENDPOINT_LIST', label: tr('跟随渠道报价') },
])
const undeliveredOptions = computed(() => [
  { value: 'WAIVE', label: tr('免收') },
  { value: 'REVIEW', label: tr('待人工复核') },
])

const canPricing = computed(() => hasPerm('pricing'))
const PRICING_TABS = ['cards', 'endpoints', 'models', 'groups', 'teams', 'prepaidMedia', 'sync']

function contextTab(filter = props.initialFilter) {
  const { tab: nextTab, model, teamId, endpointId } = filter || {}
  if (nextTab === 'sync') return canPricing.value ? 'sync' : 'cards'
  if (PRICING_TABS.includes(nextTab)) return nextTab
  return model ? 'models' : teamId ? 'teams' : endpointId ? 'endpoints' : 'cards'
}

function contextId() {
  const { endpointId, model, teamId } = props.initialFilter
  return { endpoints: endpointId, models: model, teams: teamId }[contextTab()] || ''
}
const tab = ref(contextTab()) // cards | endpoints | models | groups | teams | prepaidMedia | sync
const page = ref(1)
const pageSize = ref(10)
const filterId = ref(contextId())
const appliedId = ref(contextId())
const { items: rows, total, loading, load: loadPaged } = useControlPage(
  () => controlApi.getPricingPage(tab.value, appliedId.value, page.value, pageSize.value),
  error => emit('toast', error.message, 'danger'),
)
const mediaLimits = ref([])
const mediaLoading = ref(false)
const mediaRemoval = ref(null)
const removingMedia = ref(false)
const publishDialog = ref(null)
const publishError = ref('')
const costApproval = ref(null)
const publishing = ref(false)
const currentCosts = ref(null)
const plannedCosts = ref(null)
const missingCost = () => tr('成本未知，无法按采购加成报价')
const uncheckedCost = () => tr('未能核实采购价卡，请检查成本后再发布。')

// Pricing history without an ID returns distinct IDs, not full price versions.
const knownTeams = ref([])
const knownCards = ref([])
const knownGroups = ref([])
const canReadCatalog = computed(() => hasAnyPerm(['catalog', 'audit']))
const canReadTeams = computed(() => hasPerm('accounts'))
const contracts = computed(() => packages.value.contracts || adminSession.sitePreset === 'b2b')
const retail = computed(() => !contracts.value && adminSession.sitePreset === 'b2c' && tab.value === 'models')
const firstOffer = computed(() => retail.value && appliedId.value && !loading.value && !total.value)
const basicRoute = computed(() => !packages.value.routing && tab.value === 'endpoints')
const routeChoices = computed(() => {
  const costs = currentCosts.value || []
  const duplicates = repeatedLabels(costs, row => routeLabel(row))
  return costs.map(row => ({
    id: row.endpointId,
    name: routeLabel(row) || tr('线路待核对'),
    disabled: !row.providerName || !row.upstreamModel || duplicates.has(routeLabel(row)),
  }))
})
const routeNames = computed(() => new Map(routeChoices.value.map(row => [row.id, row])))
const endpointOptions = computed(() => basicRoute.value
  ? { kind: 'endpoint', namesOnly: true, items: routeChoices.value, placeholder: tr('选择供应商与型号') }
  : { kind: 'endpoint', loadPage: canReadCatalog.value ? endpointPage : undefined })
function routeName(id) {
  return packages.value.routing ? id : routeNames.value.get(id)?.name || tr('线路待核对')
}
const filterChoices = computed(() => {
  if (tab.value === 'cards') return { kind: 'card', items: knownCards.value }
  if (tab.value === 'groups') return { kind: 'group', items: knownGroups.value }
  if (tab.value === 'teams') return { kind: 'team', loadPage: canSearchTeams() ? teamPage : undefined, label: tr('目标团队') }
  if (tab.value === 'models') return { kind: 'model', loadPage: canReadCatalog.value ? publicationPage : undefined }
  if (tab.value === 'endpoints') return endpointOptions.value
  return { kind: 'card', label: tr('按目标 ID 过滤…') }
})
const pricingPageMeta = computed(() => {
  const internal = adminSession.sitePreset === 'internal'
  const meta = {
    cards: {
      title: tr('价目卡'),
      subtitle: tr('按生效时间维护基础价目卡，统一管理文本 Token 与多模态原生计费单价。'),
      actionLabel: tr('发布价目卡'),
    },
    endpoints: {
      title: internal ? tr('接入点采购价') : tr('采购与对客定价'),
      subtitle: internal
        ? tr('内部部门只统计用量和采购成本，无需对客报价。')
        : tr('为各接入点按生效时间绑定采购成本价卡，并配置对客定价或采购加成倍率。'),
      actionLabel: tr('绑定接入点价格'),
    },
    models: {
      title: tr('模型发布报价策略'),
      subtitle: contracts.value ? tr('设置公开模型的游客展示口径、未交付请求收费策略，以及客户组与合同标签匹配规则。')
        : retail.value ? tr('选择调用名并查询，再为尚无报价的模型设置首价。已有或计划中的报价请在扩展能力中打开合同定价后核对。')
          : internal ? tr('内部部门只统计用量和采购成本，无需对客报价。')
            : tr('如需设置或修改报价规则，请在扩展能力中打开合同定价。'),
      actionLabel: contracts.value ? tr('发布模型报价') : firstOffer.value ? tr('设置首价') : '',
    },
    groups: {
      title: tr('客户组折扣'),
      subtitle: tr('按生效时间维护不同客户组的实付折扣系数，自动叠加在模型刊例报价之上。'),
      actionLabel: tr('发布客户组折扣'),
    },
    teams: {
      title: tr('团队合同条款'),
      subtitle: tr('为签约团队绑定所属客户组与合同标签，精准匹配对应的模型报价规则与折扣。'),
      actionLabel: tr('发布团队合同'),
    },
    prepaidMedia: {
      title: tr('媒体预扣上界'),
      subtitle: tr('为预付团队调用图片、视频等异步媒体模型配置单次最大预扣金额上界。'),
      actionLabel: tr('新增预扣上界'),
    },
    sync: {
      title: tr('上游盯价同步'),
      subtitle: tr('拉取 OpenRouter、models.dev 或 One API 最新价格，与本地价目卡比对差异后批量发布。'),
      actionLabel: '',
    },
  }
  return meta[tab.value] || meta.cards
})

// Upstream Pricing Sync state
const syncSources = {
  openrouter: { name: 'OpenRouter', path: '/api/v1/models' },
  models_dev: { name: 'models.dev', path: '/api.json' },
  oneapi: { name: 'One API / New API', path: '/api/pricing' },
}
const syncForm = reactive({
  source: 'openrouter',
  sourceUrl: '',
  currency: '',
  fxRate: '',
  multiplier: '',
  purpose: '',
  page: 1,
  size: 50,
  targets: [], // [{ provider, modelId, cardId }]
})
const syncTargetDraft = reactive({ provider: '', modelId: '', cardId: '' })
const syncLoading = ref(false)
const syncApplying = ref(false)
const syncError = ref('')
const syncPreview = ref(null)
const syncSelectedKeys = ref([])
const syncEffectiveAt = ref('')
const syncPublishedVersions = ref(null)

const syncRows = computed(() => syncPreview.value?.items || [])
const syncApplicableKeys = computed(() =>
  syncRows.value.filter(r => r.applyItem).map(priceSyncRowKey),
)
const syncAllSelected = computed(() =>
  syncApplicableKeys.value.length > 0 && syncApplicableKeys.value.every(k => syncSelectedKeys.value.includes(k)),
)
const syncHasCandidateBindings = computed(() =>
  syncRows.value.some(r => Array.isArray(r.candidateBindings) && r.candidateBindings.length > 0),
)

const TOKEN_FIELDS = [
  { key: 'cacheMiss', get label() { return tr('输入(未命中)') } },
  { key: 'output', get label() { return tr('输出') } },
  { key: 'cacheHit', get label() { return tr('缓存命中') } },
  { key: 'cacheWrite', get label() { return tr('缓存写5m') } },
  { key: 'cacheWrite1h', get label() { return tr('缓存写1h') } },
]

const priceCards = computed(() => rows.value.map(row => {
  const native = Object.entries(parseNativeRates(row.nativeRates ?? row.rates?.native))
  const showText = TOKEN_FIELDS.some(({ key }) =>
    row[key] != null && (!native.length || !isUnknownSentinel(row[key])))
  return { row, native, showText }
}))

function addSyncTargetRow() {
  const modelId = syncTargetDraft.modelId.trim()
  const cardId = syncTargetDraft.cardId.trim()
  const provider = syncTargetDraft.provider.trim()
  if (!modelId || !cardId) {
    syncError.value = tr('请填写上游模型 ID 和本地价目卡 ID')
    return
  }
  if (syncForm.targets.some(t => t.cardId === cardId)) {
    syncError.value = tr('目标价卡 {0} 已在映射列表中', cardId)
    return
  }
  syncError.value = ''
  syncForm.targets.push({ provider, modelId, cardId })
  syncTargetDraft.modelId = ''
  syncTargetDraft.cardId = ''
}

function quickBindTarget(row, cardId) {
  const cid = String(cardId || '').trim()
  if (!cid) return
  if (syncForm.targets.some(t => t.cardId === cid)) {
    emit('toast', tr('价卡 {0} 已加入目标列表', cid), 'info')
    return
  }
  syncForm.targets.push({ provider: row.provider || '', modelId: row.modelId, cardId: cid })
  emit('toast', tr('已加入映射：{0} → {1}，点击「拉取并对比」查看价格变化', row.modelId, cid))
}

async function bindRecommendedAndPreview() {
  const added = []
  const seen = new Set(syncForm.targets.map(t => t.cardId))
  for (const row of syncRows.value) {
    for (const b of row.candidateBindings || []) {
      if (!b?.cardId || seen.has(b.cardId)) continue
      seen.add(b.cardId)
      added.push({ provider: row.provider || '', modelId: row.modelId, cardId: b.cardId })
    }
  }
  if (!added.length) {
    emit('toast', tr('当前预览页暂无新的推荐绑定可添加'), 'info')
    return
  }
  syncForm.targets.push(...added)
  syncForm.page = 1
  await runPriceSyncPreview()
}

function removeSyncTarget(idx) {
  syncForm.targets.splice(idx, 1)
}

function toggleSyncSelectAll(checked) {
  syncSelectedKeys.value = checked ? [...syncApplicableKeys.value] : []
}

function toggleSyncRow(row, checked) {
  const key = priceSyncRowKey(row)
  if (checked) {
    if (!syncSelectedKeys.value.includes(key)) syncSelectedKeys.value = [...syncSelectedKeys.value, key]
  } else {
    syncSelectedKeys.value = syncSelectedKeys.value.filter(k => k !== key)
  }
}

function badgeClassToTagType(cls) {
  if (cls === 'badge-ok') return 'success'
  if (cls === 'badge-warn') return 'warning'
  if (cls === 'badge-danger') return 'danger'
  if (cls === 'badge-brand' || cls === 'badge-info') return 'primary'
  return 'info'
}

function fieldDiffArrow(dir) {
  if (dir === 'increased') return { sym: '↑', cls: 'diff-up' }
  if (dir === 'decreased') return { sym: '↓', cls: 'diff-down' }
  if (dir === 'added') return { sym: '+', cls: 'diff-add' }
  return { sym: '=', cls: 'diff-same' }
}

function rowDiffFields(row) {
  return TOKEN_FIELDS.filter(f =>
    row?.converted?.[f.key] != null || row?.current?.rates?.[f.key] != null || row?.upstream?.[f.key] != null,
  )
}

async function runPriceSyncPreview() {
  syncError.value = ''
  syncPublishedVersions.value = null
  let payload
  try {
    payload = buildPriceSyncPreviewPayload(syncForm)
  } catch (e) {
    syncError.value = e.message
    return
  }
  syncLoading.value = true
  try {
    const res = await controlApi.previewPriceSync(payload)
    syncPreview.value = res
    // Auto-select all changed rows that carry a valid applyItem
    syncSelectedKeys.value = (res?.items || [])
      .filter(r => r.applyItem && r.changeType !== 'unchanged')
      .map(priceSyncRowKey)
  } catch (e) {
    syncPreview.value = null
    syncSelectedKeys.value = []
    syncError.value = e.message || tr('上游盯价预览失败')
  } finally {
    syncLoading.value = false
  }
}

async function submitPriceSyncApply() {
  syncError.value = ''
  let items
  try {
    items = buildPriceSyncApplyItems(syncRows.value, syncSelectedKeys.value, isoOrNull(syncEffectiveAt.value))
  } catch (e) {
    syncError.value = e.message
    return
  }
  syncApplying.value = true
  try {
    const res = await controlApi.applyPriceSync(items)
    syncPublishedVersions.value = res?.versions || {}
    syncSelectedKeys.value = []
    emit('toast', tr('已发布 {0} 张价目卡的新版本', Object.keys(syncPublishedVersions.value).length))
    await loadLookups()
  } catch (e) {
    syncError.value = e.status === 409
      ? tr('版本冲突 (409)：{0}', e.message || tr('目标价卡已被更新，请重新预览后再确认发布。'))
      : (e.message || tr('批量发布价卡失败'))
  } finally {
    syncApplying.value = false
  }
}

const cardForm = reactive({
  id: '',
  effectiveAt: '',
  currency: 'CNY',
  multiplier: '1',
  cacheHit: '',
  cacheMiss: '',
  cacheWrite: '',
  cacheWrite1h: '',
  output: '',
  nativeRows: [],
})

const endpointForm = reactive({
  id: '',
  purpose: 'PURCHASE',
  effectiveAt: '',
  mode: 'CARD',
  cardId: '',
  currency: 'CNY',
  multiplier: '1',
})

const endpointScheme = computed({
  get: () => (endpointForm.purpose === 'SALE' && endpointForm.mode === 'COST_PLUS')
    ? 'SALE:COST_PLUS'
    : (endpointForm.purpose === 'SALE' ? 'SALE:CARD' : 'PURCHASE:CARD'),
  set: value => {
    if (value === 'SALE:COST_PLUS') {
      endpointForm.purpose = 'SALE'
      endpointForm.mode = 'COST_PLUS'
      return
    }
    endpointForm.purpose = value === 'SALE:CARD' ? 'SALE' : 'PURCHASE'
    endpointForm.mode = 'CARD'
  },
})
let editorRevision = 0
function invalidatePriceReview() {
  ++editorRevision
  costApproval.value = null
}
watch([endpointForm, locale], invalidatePriceReview, { flush: 'sync' })
onBeforeUnmount(invalidatePriceReview)

const modelForm = reactive({
  id: '',
  effectiveAt: '',
  guestMode: 'FIXED_LIST',
  guestCardId: '',
  undeliveredPolicy: 'WAIVE',
  rules: [],
})

const retailCardId = ref('')
const retailReview = ref(null)
const reviewingOffer = ref(false)
async function reviewOffer(id) {
  const revision = ++editorRevision
  retailCardId.value = id
  retailReview.value = null
  reviewingOffer.value = false
  publishError.value = ''
  if (!id || !firstOffer.value || !canPricing.value) return
  const publicModel = modelForm.id
  reviewingOffer.value = true
  try {
    const [history, cards, preview] = await Promise.all([
      controlApi.listPricingHistory('models', publicModel),
      controlApi.listPricingHistory('cards', id),
      controlApi.pricingPreview({ targetMode: 'personal_product', publicModel }),
    ])
    if (revision !== editorRevision) return
    if (!Array.isArray(history) || history.length) throw new Error(tr('该模型已有或计划发布报价，请刷新并核对完整规则。'))
    const model = preview?.models?.find(row => row.publicModel === publicModel)
    if (preview?.targetMode !== 'personal_product' || preview.teamId || !preview.catalogRevision ||
        !model?.authorized || !preview.settlementCurrency || model.ruleId || !model.apis?.length) {
      throw new Error(model?.reasons?.[0] || tr('请先核对目标调用名及线路。'))
    }
    const card = cards?.find(row => row.started === true && row.cardId === id)
    if (!card?.versionId || !hasTextRates(card) || card.currency !== preview.settlementCurrency) {
      throw new Error(tr('请选用生效中、文本单价齐全的 {0} 价目卡。', preview.settlementCurrency))
    }
    const routes = model.apis.flatMap(api => api.endpoints || [])
    if (model.apis.some(api => !api.endpoints?.length || api.reasons?.length) ||
        routes.some(row => !row.purchaseReady || !row.purchaseCardId || row.priceSource !== 'CARD')) {
      throw new Error(tr('请先核对全部候选线路的采购价和可用协议。'))
    }
    retailReview.value = { publicModel, card, revision: preview.catalogRevision,
      routes: [...new Set(routes.map(row => row.endpointId))], future: cards.findLast(row => !row.started) }
  } catch (e) {
    if (revision === editorRevision) publishError.value = e.message
  } finally {
    if (revision === editorRevision) reviewingOffer.value = false
  }
}

const groupForm = reactive({
  id: '',
  effectiveAt: '',
  discount: '0.85',
})

const teamForm = reactive({
  id: '',
  effectiveAt: '',
  groupId: '',
  tagsText: '',
})

const mediaForm = reactive({
  id: '',
  publicModel: '',
  endpointId: '',
  protocol: '',
  currency: 'CNY',
  maxChargePerRequest: '',
})

let mediaRevision = 0
async function loadMediaLimits() {
  const revision = ++mediaRevision
  mediaRemoval.value = null
  mediaLoading.value = true
  try {
    const res = await controlApi.listPrepaidMediaLimits()
    if (revision !== mediaRevision) return
    const list = Array.isArray(res) ? res : (res?.items || [])
    const q = appliedId.value.toLowerCase()
    mediaLimits.value = q
      ? list.filter(x => [x.id, x.publicModel, x.endpointId, x.protocol].some(v => v && String(v).toLowerCase().includes(q)))
      : list
  } catch (e) {
    if (revision !== mediaRevision) return
    mediaLimits.value = []
    emit('toast', e.message, 'danger')
  } finally {
    if (revision === mediaRevision) mediaLoading.value = false
  }
}

async function load() {
  if (tab.value === 'sync') return
  if (tab.value === 'prepaidMedia') {
    await loadMediaLimits()
    return
  }
  if (tab.value === 'endpoints' || tab.value === 'models') {
    await Promise.all([loadPaged(), loadCurrentCosts()])
  } else {
    await loadPaged()
  }
}

let costRequest = 0
async function loadCurrentCosts() {
  const request = ++costRequest
  const costs = await controlApi.getEndpointCosts().catch(() => null)
  if (request === costRequest) currentCosts.value = costs
}

let lookupRevision = 0
async function loadLookups() {
  const revision = ++lookupRevision
  const [teamOptions, cards, groups] = await Promise.all([
    canReadTeams.value ? teamPage({ page: 1, size: 50, q: '' }).catch(() => null) : null,
    controlApi.listPricingHistory('cards').catch(() => []),
    controlApi.listPricingHistory('groups').catch(() => []),
  ])
  if (revision !== lookupRevision) return
  knownTeams.value = teamOptions?.items || []
  knownCards.value = Array.from(new Set(cards.map(c => c.id ?? c.card_id ?? c.cardId).filter(Boolean)), id => ({ id }))
  knownGroups.value = Array.from(new Set(groups.map(g => g.id ?? g.group_id ?? g.groupId).filter(Boolean)), id => ({ id }))
}

function rememberTeam(item) {
  if (canSearchTeams() && item?.name && !knownTeams.value.some(team => team.id === item.id)) {
    knownTeams.value.push({ id: item.id, name: item.name, diagnostic: item.diagnostic })
  }
}

function applyFilter() {
  appliedId.value = filterId.value.trim()
  if (tab.value === 'sync') return
  if (tab.value === 'prepaidMedia') {
    loadMediaLimits()
    return
  }
  if (page.value === 1) load()
  else page.value = 1
}

function formatDiscountLabel(raw) {
  if (raw === null || raw === undefined || raw === '') return '—'
  const rawStr = String(raw).trim()
  const n = Number(rawStr)
  if (!Number.isFinite(n)) return rawStr
  if (n >= 1) return tr('原价 ({0})', rawStr)
  const fold = (n * 10).toFixed(2)
  const clean = fold.endsWith('0') ? fold.slice(0, -1) : fold
  const finalText = clean.endsWith('.0') ? clean.slice(0, -2) : clean
  return tr('{0} 折 ({1})', finalText, rawStr)
}

function knownTeam(id) {
  return knownTeams.value.find(t => t.id === id)
}

function parseNativeRates(raw) {
  if (!raw) return {}
  if (typeof raw === 'object') return raw
  try { return JSON.parse(raw) } catch { return {} }
}

function parseRules(raw) {
  if (Array.isArray(raw)) return raw
  try { return JSON.parse(raw || '[]') } catch { return [] }
}

function usesChannels(row) {
  return row.guestMode === 'ENDPOINT_LIST' || parseRules(row.rules).some(rule => rule.mode === 'ENDPOINT_LIST')
}

function costWarning(cost, currency) {
  if (cost?.priceSource === 'DEFAULT_ZERO') return tr('{0}。请先补充采购价卡。', missingCost())
  if (cost?.priceSource !== 'CARD') return uncheckedCost()
  if (cost.currency !== currency) return tr('采购价卡以 {0} 计价，与 {1} 不符，无法生成同币种报价。', cost.currency, currency)
  return ''
}

function channelWarning(model, costs) {
  if (!model) return ''
  if (!costs) return uncheckedCost()
  const unknown = costs.filter(row => row.publicModels.includes(model) && row.priceSource === 'DEFAULT_ZERO')
  if (!unknown.length) return ''
  const missing = unknown.map(row => routeName(row.endpointId)).join(tr('、'))
  const atRisk = unknown.filter(row => row.saleMode === 'COST_PLUS').map(row => routeName(row.endpointId))
  const impact = atRisk.length ? tr('其中 {0} 使用采购加成。', atRisk.join(tr('、'))) : tr('这些接入点当前未使用采购加成。')
  return tr('{0}。接入点 {1} 缺采购价卡。{2}', missingCost(), missing, impact)
}

const costByEndpoint = computed(() => new Map((currentCosts.value || []).map(cost => [cost.endpointId, cost])))
const gaps = computed(() => purchaseGaps(currentCosts.value, tab.value, appliedId.value))
const affectedModels = computed(() => new Set(gaps.value.map(gap => gap.model)).size)

function rowCostWarning(row) {
  if (row.purpose === 'SALE' && row.mode === 'COST_PLUS') {
    return costWarning(costByEndpoint.value.get(row.endpointId), row.currency)
  }
  if (row.publicModel && usesChannels(row)) return channelWarning(row.publicModel, currentCosts.value)
  return ''
}

function rowCostBadge(row) {
  if (!rowCostWarning(row)) return ''
  if (row.purpose === 'SALE' && row.mode === 'COST_PLUS') {
    const cost = costByEndpoint.value.get(row.endpointId)
    if (cost?.priceSource === 'DEFAULT_ZERO') return tr('缺采购价')
    if (cost?.priceSource !== 'CARD') return tr('成本待核')
    if (cost.currency !== row.currency) return tr('币种不符')
    return tr('成本待核')
  }
  if (row.publicModel && usesChannels(row)) {
    return currentCosts.value ? tr('缺采购价') : tr('成本待核')
  }
  return ''
}

// 列表说明当前成本；预约发布按生效时间预览，保存前再向服务端核对该接入点。
const editingCostPlus = computed(() => tab.value === 'endpoints' && endpointForm.purpose === 'SALE' && endpointForm.mode === 'COST_PLUS')
const editingChannels = computed(() => tab.value === 'models' && usesChannels(modelForm))
const scheduledAt = computed(() => {
  if (editingCostPlus.value) return isoOrNull(endpointForm.effectiveAt)
  return editingChannels.value ? isoOrNull(modelForm.effectiveAt) : null
})
watch(scheduledAt, async (at, previous, cleanup) => {
  plannedCosts.value = null
  if (!at) return
  let active = true
  cleanup(() => { active = false })
  const costs = await controlApi.getEndpointCosts(at).catch(() => null)
  if (active) plannedCosts.value = costs
})

const formCosts = computed(() => scheduledAt.value ? plannedCosts.value : currentCosts.value)
const purchase = computed(() => formCosts.value?.find(row => row.endpointId === endpointForm.id.trim()))
const formWarning = computed(() => {
  if (editingCostPlus.value && endpointForm.id.trim()) return costWarning(purchase.value, endpointForm.currency.trim().toUpperCase())
  if (editingChannels.value) return channelWarning(modelForm.id.trim(), formCosts.value)
  return ''
})

function openPublish(seedRow = null) {
  if (publishing.value || !canPricing.value || removingMedia.value) return
  if (tab.value === 'models' && !contracts.value && (!firstOffer.value || seedRow)) return
  const target = tab.value === contextTab() && appliedId.value === contextId() ? contextId() : ''
  publishError.value = ''
  invalidatePriceReview()
  mediaRemoval.value = null
  if (tab.value === 'cards') {
    cardForm.id = seedRow?.cardId || ''
    cardForm.effectiveAt = ''
    cardForm.currency = seedRow?.currency || 'CNY'
    cardForm.multiplier = seedRow?.multiplier != null ? String(seedRow.multiplier) : '1'
    cardForm.cacheHit = seedRow?.cacheHit != null ? String(seedRow.cacheHit) : ''
    cardForm.cacheMiss = seedRow?.cacheMiss != null ? String(seedRow.cacheMiss) : ''
    cardForm.cacheWrite = seedRow?.cacheWrite != null ? String(seedRow.cacheWrite) : ''
    cardForm.cacheWrite1h = seedRow?.cacheWrite1h != null ? String(seedRow.cacheWrite1h) : ''
    cardForm.output = seedRow?.output != null ? String(seedRow.output) : ''
    const nativeObj = parseNativeRates(seedRow?.nativeRates ?? seedRow?.rates?.native)
    cardForm.nativeRows = Object.entries(nativeObj).map(([key, value]) => ({ key, value: String(value) }))
  } else if (tab.value === 'endpoints') {
    endpointForm.id = seedRow?.endpointId || target
    endpointForm.purpose = seedRow?.purpose || 'PURCHASE'
    endpointForm.effectiveAt = ''
    endpointForm.mode = seedRow?.mode || 'CARD'
    endpointForm.cardId = seedRow?.cardId || ''
    endpointForm.currency = seedRow?.currency || 'CNY'
    endpointForm.multiplier = seedRow?.multiplier != null ? String(seedRow.multiplier) : '1'
  } else if (retail.value) {
    modelForm.id = appliedId.value
    reviewOffer('')
  } else if (tab.value === 'models') {
    modelForm.id = seedRow?.publicModel || target
    modelForm.effectiveAt = ''
    modelForm.guestMode = seedRow?.guestMode || 'FIXED_LIST'
    modelForm.guestCardId = seedRow?.guestCardId || ''
    modelForm.undeliveredPolicy = seedRow?.undeliveredPolicy || 'WAIVE'
    modelForm.rules = parseRules(seedRow?.rules).map(r => ({
      id: r.id || r.ruleId || '',
      selectorType: r.tag ? 'tag' : r.groupId ? 'group' : 'default',
      groupId: r.groupId || '',
      tag: r.tag || '',
      mode: r.mode || 'FIXED_LIST',
      cardId: r.cardId || '',
    }))
  } else if (tab.value === 'groups') {
    groupForm.id = seedRow?.groupId || ''
    groupForm.effectiveAt = ''
    groupForm.discount = seedRow?.discount != null ? String(seedRow.discount) : '0.85'
  } else if (tab.value === 'teams') {
    teamForm.id = seedRow?.teamId || target
    teamForm.effectiveAt = ''
    teamForm.groupId = seedRow?.groupId || ''
    teamForm.tagsText = Array.isArray(seedRow?.tags) ? seedRow.tags.join(', ') : ''
  } else {
    mediaForm.id = seedRow?.id || ''
    mediaForm.publicModel = seedRow?.publicModel || ''
    mediaForm.endpointId = seedRow?.endpointId || ''
    mediaForm.protocol = seedRow?.protocol || ''
    mediaForm.currency = seedRow?.currency || 'CNY'
    mediaForm.maxChargePerRequest = seedRow?.maxChargePerRequest != null ? String(seedRow.maxChargePerRequest) : ''
  }
  if (!publishDialog.value?.open) publishDialog.value?.showModal()
}

function dismissPublish() {
  if (publishing.value) return
  if (costApproval.value) invalidatePriceReview()
  else publishDialog.value?.close()
}

function isoOrNull(localDt) {
  if (!localDt) return null
  const d = new Date(localDt)
  return Number.isNaN(d.getTime()) ? null : d.toISOString()
}

function mediaDeletionMessage(row) {
  return tr('确认删除媒体预扣上界「{0}」？', row.id) + ' ' +
    tr('模型 {0} · 接入点 {1} · 协议 {2}。删除后若没有其他匹配上界，预付调用可能被拒绝，仍按实际用量计费。',
      row.publicModel || tr('全部'), row.endpointId || tr('全部'), row.protocol || tr('全部'))
}

async function deleteMediaLimit(row) {
  if (!canPricing.value || removingMedia.value || mediaLoading.value || tab.value !== 'prepaidMedia' ||
      !row?.id || !mediaLimits.value.includes(row) || mediaRemoval.value !== row) return
  removingMedia.value = true
  const revision = mediaRevision
  try {
    await controlApi.deletePrepaidMediaLimit(row.id)
    if (revision === mediaRevision) emit('toast', tr('已删除 {0}', row.id))
  } catch (e) {
    if (revision === mediaRevision) emit('toast', tr('删除结果待核对，请查看最新规则。{0}', e.message), 'danger')
  } finally {
    if (revision === mediaRevision) await loadMediaLimits()
    removingMedia.value = false
  }
}

function confirmCostPlus(params, payload, cost) {
  const warning = costWarning(cost, payload.currency)
  const snapshot = JSON.stringify([params, payload, cost])
  if (costApproval.value?.snapshot === snapshot || (!warning && !costApproval.value)) {
    costApproval.value = null
    return true
  }
  const message = tr('{0} · {1}\n仍要发布 {2} 采购加成价（×{3}）吗？', routeName(params.id),
    warning || tr('采购价卡已变化，请重新核对。'), payload.currency, payload.multiplier)
  costApproval.value = { snapshot, message }
  return false
}

async function submitPublish() {
  if (!canPricing.value || publishing.value) return
  const revision = editorRevision
  publishing.value = true
  publishError.value = ''
  try {
    if (tab.value === 'cards') {
      if (!cardForm.id.trim()) throw new Error(tr('请填写价目卡 ID'))
      await controlApi.publishPricing('cards', { id: cardForm.id.trim() }, cardVersion(cardForm, isoOrNull(cardForm.effectiveAt)))
    } else if (tab.value === 'endpoints') {
      if (basicRoute.value && routeNames.value.get(endpointForm.id)?.disabled !== false) throw new Error(tr('请选择一条可确认的供应商线路。'))
      if (!endpointForm.id.trim()) throw new Error(tr('请选择或填写接入点 ID'))
      const isCostPlus = editingCostPlus.value
      const params = { id: endpointForm.id.trim(), purpose: endpointForm.purpose }
      const payload = {
        effectiveAt: isoOrNull(endpointForm.effectiveAt),
        mode: isCostPlus ? 'COST_PLUS' : 'CARD',
        cardId: isCostPlus ? null : endpointForm.cardId.trim(),
        currency: isCostPlus ? endpointForm.currency.trim().toUpperCase() : null,
        multiplier: isCostPlus ? requiredDecString(endpointForm.multiplier || '1', tr('采购加成倍率')) : '1',
      }
      if (isCostPlus) {
        const costs = await controlApi.getEndpointCosts(payload.effectiveAt, params.id).catch(() => null)
        if (revision !== editorRevision || !canPricing.value || !editingCostPlus.value || publishDialog.value?.open === false) return
        if (!confirmCostPlus(params, payload, costs?.find(row => row.endpointId === params.id))) return
      }
      await controlApi.publishPricing('endpoints', params, payload)
    } else if (retail.value) {
      const reviewed = retailReview.value
      if (!firstOffer.value || !reviewed || reviewed.publicModel !== appliedId.value ||
          reviewed.card.cardId !== retailCardId.value || reviewed.publicModel !== modelForm.id) return
      await controlApi.publishPricing('models', {
        id: reviewed.publicModel, createOnly: true, expectedCatalogRevision: reviewed.revision,
        expectedCardVersionId: reviewed.card.versionId,
      }, { guestMode: 'NONE', undeliveredPolicy: 'WAIVE',
        rules: [{ id: 'standard', mode: 'FIXED_LIST', cardId: reviewed.card.cardId }] })
    } else if (tab.value === 'models') {
      if (!contracts.value) return
      if (!modelForm.id.trim()) throw new Error(tr('请选择公开模型'))
      const rules = modelForm.rules.map(r => ({
        id: r.id.trim(),
        groupId: r.selectorType === 'group' ? (r.groupId.trim() || null) : null,
        tag: r.selectorType === 'tag' ? (r.tag.trim() || null) : null,
        mode: r.mode,
        cardId: r.mode === 'ENDPOINT_LIST' ? null : (r.cardId.trim() || null),
      }))
      await controlApi.publishPricing('models', { id: modelForm.id.trim() }, {
        effectiveAt: isoOrNull(modelForm.effectiveAt),
        guestMode: modelForm.guestMode,
        guestCardId: modelForm.guestMode === 'FIXED_LIST' ? modelForm.guestCardId.trim() : null,
        undeliveredPolicy: modelForm.undeliveredPolicy,
        rules,
      })
    } else if (tab.value === 'groups') {
      if (!groupForm.id.trim()) throw new Error(tr('请填写客户组 ID'))
      await controlApi.publishPricing('groups', { id: groupForm.id.trim() }, {
        effectiveAt: isoOrNull(groupForm.effectiveAt),
        discount: requiredDecString(groupForm.discount, tr('实付折扣系数')),
      })
    } else if (tab.value === 'teams') {
      if (!teamForm.id.trim()) throw new Error(tr('请选择团队'))
      const tags = teamForm.tagsText.split(',').map(s => s.trim()).filter(Boolean)
      await controlApi.publishPricing('teams', { id: teamForm.id.trim() }, {
        effectiveAt: isoOrNull(teamForm.effectiveAt),
        groupId: teamForm.groupId.trim() || null,
        tags,
      })
    } else {
      const id = mediaForm.id.trim()
      if (!id) throw new Error(tr('请填写规则 ID'))
      await controlApi.savePrepaidMediaLimit(id, {
        publicModel: mediaForm.publicModel.trim() || null,
        endpointId: mediaForm.endpointId.trim() || null,
        protocol: mediaForm.protocol.trim() || null,
        currency: mediaForm.currency.trim().toUpperCase(),
        maxChargePerRequest: requiredDecString(mediaForm.maxChargePerRequest, tr('单次最大预扣金额')),
      })
    }
    if (revision !== editorRevision || !canPricing.value) return
    publishDialog.value?.close()
    await Promise.all([load(), loadLookups()])
    emit('toast', tab.value === 'prepaidMedia' ? tr('媒体预扣上界已保存') : tr('新定价版本已发布（不回溯已发生的旧事件）'))
  } catch (e) {
    if (revision === editorRevision) publishError.value = e.message
    if (revision === editorRevision && retail.value) {
      retailReview.value = null
      await load()
    }
  } finally {
    publishing.value = false
  }
}

onMounted(async () => {
  await Promise.all([loadLookups(), load()])
})
watch(locale, () => {
  if (retail.value && reviewingOffer.value) reviewOffer(retailCardId.value)
  if (adminSession.mode === 'demo') Promise.all([loadLookups(), load()])
  else if (basicRoute.value) loadCurrentCosts()
})
watch([() => adminSession.mode, () => adminSession.userId, () => adminSession.signedIn, canReadTeams, canPricing,
  () => packages.value.contracts, () => packages.value.routing, () => adminSession.sitePreset], () => {
  invalidatePriceReview()
  ++mediaRevision
  mediaRemoval.value = null
  mediaLoading.value = false
  publishDialog.value?.close()
  if (!canPricing.value && tab.value === 'sync') tab.value = 'cards'
  knownTeams.value = []
  loadLookups()
}, { flush: 'sync' })
watch(() => props.initialFilter, () => {
  tab.value = contextTab()
}, { deep: true })
watch(() => [tab.value, adminSession.mode, contextId()], () => {
  invalidatePriceReview()
  publishDialog.value?.close()
  mediaRemoval.value = null
  filterId.value = tab.value === contextTab() ? contextId() : ''
  applyFilter()
})
watch([page, pageSize], () => { if (tab.value !== 'prepaidMedia' && tab.value !== 'sync') load() })
watch([() => syncForm.page, () => syncForm.size], () => {
  if (tab.value === 'sync' && syncPreview.value && !syncForm.targets.length) runPriceSyncPreview()
})
</script>

<template>
  <section :aria-label="tr('价目与定价策略')">
    <div class="page-head">
      <div>
        <h1>{{ pricingPageMeta.title }}</h1>
        <p>{{ pricingPageMeta.subtitle }}</p>
      </div>
      <div v-if="tab !== 'sync'" class="pricing-head-actions">
        <PricingPreview :teams="knownTeams"
                        :initial-team-id="tab === 'teams' && appliedId || initialFilter.teamId"
                        :initial-model="tab === 'models' && appliedId || initialFilter.model" />
        <ElButton v-if="canPricing && pricingPageMeta.actionLabel" class="btn btn-primary" @click="openPublish()">
          <Plus :size="15" :stroke-width="2" />
          <span>{{ pricingPageMeta.actionLabel }}</span>
        </ElButton>
      </div>
    </div>

    <div v-if="tab !== 'sync'" class="pricing-toolbar">
      <div class="pricing-filter-bar">
        <HistoryFilter :key="tab" v-model="filterId" :placeholder="tr('按目标 ID 过滤…')" v-bind="filterChoices"
          @select="tab === 'teams' && rememberTeam($event)" @submit="applyFilter" />
        <ElButton class="btn" @click="applyFilter" :disabled="loading || mediaLoading">
          <Search :size="14" :stroke-width="1.8" />
          <span>{{ tr('查询') }}</span>
        </ElButton>
      </div>
    </div>

    <p v-if="basicRoute && routeChoices.some(row => row.disabled)" class="sub" role="status">
      {{ tr('同一型号有多条相似线路，请在扩展能力中打开「多上游主备与路由治理」后选择。') }}
    </p>

    <ElDisclosure v-if="gaps.length" class="pricing-gaps" :title="tr('采购缺价排查 · 影响 {0} 个已发布模型', affectedModels)">
      <p class="sub">{{ tr('按当前生效价格检查各线路的基础费项。零价已配置，未计入缺项。具体用量请用报价试算核对。') }}</p>
      <div v-for="gap in gaps" :key="JSON.stringify([gap.model, gap.cost.endpointId, gap.protocols])" class="pricing-gap">
        <div>
          <strong>{{ gap.model }}</strong> · {{ routeLabel(gap.cost) }}
          <div class="sub">
            <span v-if="packages.routing">{{ gap.cost.endpointId }} · </span>{{ gap.protocols.join(tr('、')) }}
            · {{ gap.cost.cardId || tr('缺采购价卡') }}
          </div>
        </div>
        <span>{{ tr('缺少采购单价 · {0}', missingRateNames(gap.rates)) }}</span>
      </div>
    </ElDisclosure>

    <!-- 7. Upstream Pricing Sync & Diff Preview (pricing) -->
    <div v-if="tab === 'sync' && canPricing" class="u-stack u-gap-5">
      <form class="card" @submit.prevent="syncForm.page = 1; runPriceSyncPreview()">
        <div class="card-header">
          <div>
            <h2 class="u-inline-row-group">
              <ArrowRightLeft :size="15" class="u-accent" />
              <span>{{ tr('上游价格对比') }}</span>
            </h2>
            <div class="sub">{{ tr('对比上游与本地价格，确认后一起发布新版本。保留现有媒体单价和上游未提供的缓存写入单价。') }}</div>
          </div>
        </div>
        <div class="card-body u-stack u-gap-4">
          <div class="sync-form-grid form-grid">
            <div class="field">
              <label>{{ tr('上游数据源') }}</label>
              <ElSelect v-model="syncForm.source" popper-class="zw-select-popper" :aria-label="tr('上游数据源')">
                <ElOption v-for="(source, id) in syncSources" :key="id" :value="id" :label="source.name" />
              </ElSelect>
            </div>
            <div class="field form-wide">
              <label>{{ tr('数据源 URL') }}</label>
              <ElInput
                v-model="syncForm.sourceUrl"
                class="mono"
                :required="syncForm.source === 'oneapi'"
                :placeholder="syncForm.source === 'oneapi' ? tr('如 https://…{0}', syncSources.oneapi.path) : tr('默认路径 {0}', syncSources[syncForm.source].path)"
              />
              <span class="field-focus-tip">{{ syncForm.source === 'oneapi' ? tr('必填，完整 /api/pricing 地址') : tr('可选，留空走官方地址') }}</span>
            </div>
            <div class="field">
              <label>{{ tr('推荐用途') }}</label>
              <ElSegmented v-model="syncForm.purpose" :options="syncPurposeOptions" :aria-label="tr('推荐用途')" />
            </div>
            <div class="field">
              <label>{{ tr('目标币种') }}</label>
              <ElSegmented v-model="syncForm.currency" :options="syncCurrencyOptions" :aria-label="tr('目标币种')" />
              <span class="field-focus-tip">{{ tr('可选，默认随各价目卡原币种') }}</span>
            </div>
            <div class="field">
              <label>{{ tr('美元汇率') }}</label>
              <ElInput v-model="syncForm.fxRate" class="num" type="text" inputmode="decimal" :placeholder="tr('外币必填，如 7.25')" />
            </div>
            <div class="field">
              <label>{{ tr('覆盖倍率') }}</label>
              <ElInput v-model="syncForm.multiplier" class="num" type="text" inputmode="decimal" :placeholder="tr('留空沿用原卡倍率')" />
              <span class="field-focus-tip">{{ tr('可选，留空沿用原卡倍率') }}</span>
            </div>
            <div class="field">
              <label>{{ tr('每页条数') }}</label>
              <ElSelect v-model="syncForm.size" popper-class="zw-select-popper" :aria-label="tr('每页条数')">
                <ElOption :value="20" :label="tr('20 / 页')" />
                <ElOption :value="50" :label="tr('50 / 页')" />
                <ElOption :value="100" :label="tr('100 / 页')" />
                <ElOption :value="200" :label="tr('200 / 页')" />
              </ElSelect>
              <span class="field-focus-tip">{{ tr('仅在未指定映射的浏览模式下生效') }}</span>
            </div>
          </div>

          <!-- Target Card Mapping Builder -->
          <div class="sub-box">
            <div class="u-actions-group u-between u-mb-3">
              <div class="sub-box-title u-m-0">
                {{ tr('价目卡映射（{0}）', syncForm.targets.length) }}
                <div class="sub">{{ tr('不填写映射时，可分页浏览全部上游价格与推荐绑定。') }}</div>
              </div>
              <div class="u-flex u-gap-2 u-wrap">
                <ElButton v-if="syncHasCandidateBindings" class="btn btn-sm btn-soft" :disabled="syncLoading" @click="bindRecommendedAndPreview">
                  {{ tr('按本页推荐映射对比') }}
                </ElButton>
                <ElButton v-if="syncForm.targets.length" class="btn btn-sm" @click="syncForm.targets = []">
                  {{ tr('清空映射（切回浏览）') }}
                </ElButton>
              </div>
            </div>
            <div class="sync-target-adder">
              <ElInput v-model="syncTargetDraft.provider" class="mono" :placeholder="syncForm.source === 'models_dev' ? tr('供应商（必填）') : tr('供应商（可选）')" />
              <ElInput v-model="syncTargetDraft.modelId" class="mono" :placeholder="tr('上游模型 ID')" />
              <HistoryFilter kind="card" v-model="syncTargetDraft.cardId" :items="knownCards" :label="tr('目标价目卡 ID')" />
              <ElButton class="btn btn-sm" @click="addSyncTargetRow"><Plus :size="13" /> {{ tr('添加映射') }}</ElButton>
            </div>
            <div v-if="syncForm.targets.length" class="sync-target-chips">
              <ElTag v-for="(t, idx) in syncForm.targets" :key="`${t.cardId}-${idx}`" type="primary" effect="light" size="small" class="mono sync-target-chip">
                <span>{{ t.provider ? `${t.provider}/` : '' }}{{ t.modelId }} → {{ t.cardId }}</span>
                <button type="button" class="chip-rm-btn" :aria-label="tr('移除映射')" @click="removeSyncTarget(idx)">×</button>
              </ElTag>
            </div>
          </div>

          <ElAlert v-if="syncError" type="error" :closable="false" show-icon role="alert">{{ syncError }}</ElAlert>
          <div class="u-flex u-end u-pt-2">
            <ElButton class="btn btn-primary" native-type="submit" :disabled="syncLoading">
              <RefreshCw :size="14" :class="{ spin: syncLoading }" />
              <span>{{ syncLoading ? tr('拉取比对中…') : tr('拉取并对比') }}</span>
            </ElButton>
          </div>
        </div>
      </form>

      <ElAlert v-if="syncPublishedVersions" type="success" :closable="false" show-icon>
        <strong>{{ tr('已发布 {0} 张价目卡的新版本：', Object.keys(syncPublishedVersions).length) }}</strong>
        <ElTag v-for="(stamp, cid) in syncPublishedVersions" :key="cid" type="primary" effect="light" size="small" class="mono u-ml-2">
          {{ cid }} · {{ String(stamp.versionId || '').slice(-8) }} ({{ fmtTime(stamp.effectiveAt) }})
        </ElTag>
      </ElAlert>

      <div v-if="syncPreview" class="card">
        <div class="card-header u-wrap u-gap-3">
          <div>
            <h2>
              {{ tr('差异预览结果') }}
              <ElTag type="info" effect="light" size="small" class="u-ml-2">{{ syncPreview.source }}</ElTag>
              <ElTag type="primary" effect="light" size="small" class="u-ml-2">{{ tr('共 {0} 条 · 单位：每百万 Tokens', syncPreview.total) }}</ElTag>
            </h2>
            <div class="sub">{{ tr('只可发布已绑定价目卡且无需人工核查的行。任一项失败，本批价格均不生效。') }}</div>
          </div>
          <div class="u-actions-group">
            <ElDatePicker
              v-model="syncEffectiveAt"
              class="sync-effective-picker"
              type="datetime"
              value-format="YYYY-MM-DDTHH:mm"
              format="YYYY-MM-DD HH:mm"
              value-on-clear=""
              :placeholder="tr('选择日期')"
              :aria-label="tr('生效时间（留空立即生效）')"
              :title="tr('生效时间（留空立即生效）')"
            />
            <ElButton
              class="btn btn-primary btn-sm"
              :disabled="!syncSelectedKeys.length || syncApplying"
              @click="submitPriceSyncApply"
            >
              <CheckCircle2 :size="13" />
              <span>{{ syncApplying ? tr('发布中…') : tr('确认发布所选 ({0})', syncSelectedKeys.length) }}</span>
            </ElButton>
          </div>
        </div>

        <div class="table-wrap">
          <ElTable class="zw-table sync-table" table-layout="auto" :data="syncRows" :row-key="priceSyncRowKey"
            :empty-text="syncLoading ? tr('加载中…') : tr('未返回任何上游报价项。')">
            <ElTableColumn width="36">
              <template #header>
                <ElCheckbox
                  :aria-label="tr('全选可发布价卡')"
                  :disabled="!syncApplicableKeys.length"
                  :model-value="syncAllSelected"
                  @change="val => toggleSyncSelectAll(Boolean(val))"
                />
              </template>
              <template #default="{ row }">
                <ElTooltip :content="row.applyItem ? tr('勾选加入批量发布') : tr('未绑定目标价卡或需人工核查，不可直接发布')">
                  <span class="u-inline-flex">
                    <ElCheckbox
                      :disabled="!row.applyItem"
                      :model-value="syncSelectedKeys.includes(priceSyncRowKey(row))"
                      @change="val => toggleSyncRow(row, Boolean(val))"
                    />
                  </span>
                </ElTooltip>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('上游模型 / 目标价卡')">
              <template #default="{ row }">
                <div class="mono u-semibold u-break-word">
                  <span v-if="row.provider" class="u-muted">{{ row.provider }}/</span>{{ row.modelId }}
                </div>
                <div class="u-actions u-gap-2 u-mt-1">
                  <ElTag v-if="row.cardId" type="primary" effect="light" size="small" class="mono">{{ row.cardId }}</ElTag>
                  <ElTag v-else type="info" effect="light" size="small">{{ tr('未绑定目标卡') }}</ElTag>
                  <ElTag type="info" effect="light" size="small" class="mono">{{ row.currency }} ×{{ row.multiplier }}</ElTag>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('变化类型')">
              <template #default="{ row }">
                <div class="u-nowrap">
                  <ElTag :type="badgeClassToTagType(formatPriceChangeType(row.changeType).cls)" effect="light" size="small">
                    {{ formatPriceChangeType(row.changeType).label }}
                  </ElTag>
                  <div v-if="row.nativeMultiplierChanged" class="u-mt-2">
                    <ElTag type="warning" effect="light" size="small">{{ tr('原生费项倍率变动') }}</ElTag>
                  </div>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('现行价 → 换算新价（每 1M Tokens）')">
              <template #default="{ row }">
                <div v-if="rowDiffFields(row).length" class="sync-diff-list">
                  <div v-for="f in rowDiffFields(row)" :key="f.key" class="sync-diff-chip num">
                    <span class="diff-lbl">{{ f.label }}</span>
                    <span v-if="row.current" class="mono diff-old">{{ row.current.rates?.[f.key] ?? '—' }}</span>
                    <span v-if="row.current" class="diff-sep">→</span>
                    <strong class="mono">{{ row.converted?.[f.key] ?? (row.upstream?.[f.key] ? `$${row.upstream[f.key]}` : tr('保留原值')) }}</strong>
                    <span v-if="row.fieldChanges?.[f.key] && row.fieldChanges[f.key] !== 'unknown'" :class="fieldDiffArrow(row.fieldChanges[f.key]).cls">
                      {{ fieldDiffArrow(row.fieldChanges[f.key]).sym }}
                    </span>
                  </div>
                </div>
                <span v-else class="sub">{{ tr('无有效 token 单价') }}</span>
                <div v-if="row.current?.native && Object.keys(row.current.native).length" class="sub u-mt-2">
                  {{ tr('自动保留原生费项：{0}', Object.keys(row.current.native).map(formatNativeMetric).join(', ')) }}
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('核查说明 / 推荐绑定')">
              <template #default="{ row }">
                <div class="u-size-12 u-limit-w-entity">
                  <div v-if="row.reason" class="u-danger u-readable">{{ row.reason }}</div>
                  <div v-else-if="row.applyItem" class="sub mono" :title="row.applyItem.expectedVersionId">
                    {{ tr('可发布 · 基准版本 {0}', String(row.applyItem.expectedVersionId || '').slice(-8)) }}
                  </div>
                  <div v-if="!row.cardId && (row.candidateBindings || []).length" class="u-flex u-wrap u-gap-2 u-mt-2">
                    <ElButton
                      v-for="b in row.candidateBindings"
                      :key="`${b.endpointId}-${b.purpose}-${b.cardId}`"
                      class="btn btn-sm btn-soft u-compact-action"
                      @click="quickBindTarget(row, b.cardId)"
                    >
                      + {{ b.cardId }} ({{ b.purpose === 'PURCHASE' ? tr('采购成本') : tr('对客售价') }})
                    </ElButton>
                  </div>
                  <div v-else-if="!row.cardId && knownCards.length" class="u-mt-2">
                    <CatalogPicker append :items="knownCards" :label="tr('手工选择绑定价卡…')" @select="quickBindTarget(row, $event.id)" />
                  </div>
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
        <PaginationBar
          v-if="!syncForm.targets.length && syncPreview.total > syncForm.size"
          v-model:page="syncForm.page"
          v-model:page-size="syncForm.size"
          :total="syncPreview.total"
        />
      </div>
    </div>

    <div v-else class="card">
      <div class="table-wrap">
        <!-- 1. Price Cards -->
        <ElTable v-if="tab === 'cards'" class="zw-table" table-layout="auto" :data="priceCards"
          :empty-text="loading ? tr('加载中…') : tr('暂无价目卡版本。')">
          <ElTableColumn :label="tr('价目卡 ID')">
            <template #default="{ row: { row } }">
              <span class="mono u-semibold u-nowrap">{{ row.cardId }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('币种 / 倍率')">
            <template #default="{ row: { row } }">
              <div class="u-nowrap">
                <ElTag type="primary" effect="light" size="small">{{ row.currency }}</ElTag>
                <ElTag type="info" effect="light" size="small" class="num u-ml-2">×{{ row.multiplier ?? '1' }}</ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('单价明细（文本 / 多模态）')">
            <template #default="{ row: { row, native, showText } }">
              <div class="num">
                <div v-if="showText" class="rate-pills">
                  <span v-if="row.cacheHit != null" class="rate-chip">{{ tr('命中 {0}', formatPriceRate(row.cacheHit, row.currency)) }}</span>
                  <span v-if="row.cacheMiss != null" class="rate-chip">{{ tr('未命中 {0}', formatPriceRate(row.cacheMiss, row.currency)) }}</span>
                  <span v-if="row.cacheWrite != null" class="rate-chip">{{ tr('写入 {0}', formatPriceRate(row.cacheWrite, row.currency)) }}</span>
                  <span v-if="row.cacheWrite1h != null" class="rate-chip">{{ tr('1h写入 {0}', formatPriceRate(row.cacheWrite1h, row.currency)) }}</span>
                  <span v-if="row.output != null" class="rate-chip rate-chip-strong">{{ tr('输出 {0}', formatPriceRate(row.output, row.currency)) }}</span>
                </div>
                <div v-if="native.length" class="rate-pills" :class="{ 'u-mt-2': showText }">
                  <ElTag v-for="[k, val] in native" :key="k" :title="k" type="info" effect="light" size="small" class="mono">
                    {{ formatNativeMetric(k) }}: {{ formatPriceRate(val, row.currency) }}
                  </ElTag>
                </div>
                <span v-if="!showText && !native.length" class="u-muted">—</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('生效时间')">
            <template #default="{ row: { row } }">
              <span class="num u-nowrap">{{ fmtTime(row.effectiveAt) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn v-if="canPricing" :label="tr('操作')">
            <template #default="{ row: { row } }">
              <div class="u-nowrap">
                <ElTooltip :content="tr('基于此版发布调价')">
                  <ElButton class="btn btn-sm" @click="openPublish(row)">
                    <Pencil :size="13" :stroke-width="1.8" />
                    <span>{{ tr('调价') }}</span>
                  </ElButton>
                </ElTooltip>
              </div>
            </template>
          </ElTableColumn>
        </ElTable>

        <!-- 2. Endpoint Purchase / Sale -->
        <ElTable v-else-if="tab === 'endpoints'" class="zw-table" table-layout="auto" :data="rows"
          :empty-text="loading ? tr('加载中…') : tr('暂无接入点定价记录。')">
          <ElTableColumn :label="tr('接入点')">
            <template #default="{ row }">
              <span class="mono u-semibold">{{ routeName(row.endpointId) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('用途')">
            <template #default="{ row }">
              <ElTag :type="row.purpose === 'PURCHASE' ? 'info' : 'primary'" effect="light" size="small">
                {{ row.purpose === 'PURCHASE' ? tr('采购成本') : tr('对客售价') }}
              </ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('计价方式')">
            <template #default="{ row }">
              <ElTag type="info" effect="light" size="small">{{ row.mode === 'COST_PLUS' ? tr('采购加成') : tr('引用价目卡') }}</ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('关联价目卡 / 采购加成')">
            <template #default="{ row }">
              <div class="num">
                <template v-if="row.mode === 'COST_PLUS'">
                  <div class="cost-inline">
                    <span>{{ tr('同币种') }} <strong class="mono">{{ row.currency }}</strong> {{ tr('采购价 ×') }} <strong>{{ row.multiplier }}</strong></span>
                    <ElTooltip v-if="rowCostWarning(row)" :content="tr('当前 · {0}', rowCostWarning(row))">
                      <ElTag type="warning" effect="light" size="small" class="cost-badge" tabindex="0">{{ rowCostBadge(row) }}</ElTag>
                    </ElTooltip>
                  </div>
                  <div v-if="!rowCostWarning(row)" class="sub">{{ tr('当前采购价卡 {0}', costByEndpoint.get(row.endpointId)?.cardId) }}</div>
                </template>
                <template v-else>
                  <span class="mono u-medium">{{ row.cardId }}</span>
                </template>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('生效时间')">
            <template #default="{ row }">
              <span class="num u-nowrap">{{ fmtTime(row.effectiveAt) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn v-if="canPricing" :label="tr('操作')">
            <template #default="{ row }">
              <ElButton class="btn btn-sm" @click="openPublish(row)">
                <Pencil :size="13" :stroke-width="1.8" />
                <span>{{ tr('发布新版本') }}</span>
              </ElButton>
            </template>
          </ElTableColumn>
        </ElTable>

        <!-- 3. Model Policies -->
        <ElTable v-else-if="tab === 'models'" class="zw-table" table-layout="auto" :data="rows"
          :empty-text="loading ? tr('加载中…') : tr('暂无模型报价策略。')">
          <ElTableColumn :label="tr('公开模型')">
            <template #default="{ row }">
              <div class="cost-inline">
                <strong class="mono">{{ row.publicModel }}</strong>
                <ElTooltip v-if="rowCostWarning(row)" :content="tr('当前 · {0}', rowCostWarning(row))">
                  <ElTag type="warning" effect="light" size="small" class="cost-badge" tabindex="0">{{ rowCostBadge(row) }}</ElTag>
                </ElTooltip>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('游客展示口径')">
            <template #default="{ row }">
              <ElTag type="info" effect="light" size="small">{{ quoteModes[row.guestMode] || row.guestMode }}</ElTag>
              <span v-if="row.guestCardId" class="mono u-ml-2 u-secondary">{{ row.guestCardId }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('未交付收费策略')">
            <template #default="{ row }">
              <ElTag :type="row.undeliveredPolicy === 'REVIEW' ? 'warning' : 'success'" effect="light" size="small">
                {{ row.undeliveredPolicy === 'REVIEW' ? tr('待人工复核') : tr('免收') }}
              </ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="contracts ? tr('客户组 / 合同标签报价规则') : tr('报价范围')">
            <template #default="{ row }">
              <span v-if="!contracts && parseRules(row.rules).length">{{ tr('已设置报价规则') }}</span>
              <div v-else-if="parseRules(row.rules).length" class="rate-pills">
                <span v-for="r in parseRules(row.rules)" :key="r.id || r.ruleId" class="rate-chip">
                  <strong>{{ r.id || r.ruleId }}</strong>
                  · {{ r.groupId ? tr('组:{0}', r.groupId) : r.tag ? tr('标:{0}', r.tag) : tr('默认') }}
                  → {{ quoteModes[r.mode] || r.mode }}<template v-if="r.cardId"> ({{ r.cardId }})</template>
                </span>
              </div>
              <span v-else class="u-muted">{{ tr('无额外规则') }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('生效时间')">
            <template #default="{ row }">
              <span class="num u-nowrap">{{ fmtTime(row.effectiveAt) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn v-if="canPricing && contracts" :label="tr('操作')">
            <template #default="{ row }">
              <ElButton class="btn btn-sm" @click="openPublish(row)">
                <Pencil :size="13" :stroke-width="1.8" />
                <span>{{ tr('编辑新版本') }}</span>
              </ElButton>
            </template>
          </ElTableColumn>
        </ElTable>

        <!-- 4. Customer Groups -->
        <ElTable v-else-if="tab === 'groups'" class="zw-table" table-layout="auto" :data="rows"
          :empty-text="loading ? tr('加载中…') : tr('暂无客户组折扣。')">
          <ElTableColumn :label="tr('客户组 ID')">
            <template #default="{ row }">
              <span class="mono u-semibold">{{ row.groupId }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('实付折扣')">
            <template #default="{ row }">
              <div class="num">
                <ElTag type="success" effect="light" size="small">{{ formatDiscountLabel(row.discount) }}</ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('生效时间')">
            <template #default="{ row }">
              <span class="num u-nowrap">{{ fmtTime(row.effectiveAt) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn v-if="canPricing" :label="tr('操作')">
            <template #default="{ row }">
              <ElButton class="btn btn-sm" @click="openPublish(row)">
                <Pencil :size="13" :stroke-width="1.8" />
                <span>{{ tr('调整折扣') }}</span>
              </ElButton>
            </template>
          </ElTableColumn>
        </ElTable>

        <!-- 5. Team Terms -->
        <ElTable v-else-if="tab === 'teams'" class="zw-table" table-layout="auto" :data="rows"
          :empty-text="loading ? tr('加载中…') : tr('暂无团队合同条款。')">
          <ElTableColumn :label="tr('团队')">
            <template #default="{ row }">
              <div class="u-semibold"><TeamName :name="knownTeam(row.teamId)?.name || row.teamId" :diagnostic="knownTeam(row.teamId)?.diagnostic" /></div>
              <div class="mono u-muted">{{ row.teamId }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('所属客户组')">
            <template #default="{ row }">
              <ElTag v-if="row.groupId" type="primary" effect="light" size="small">{{ row.groupId }}</ElTag>
              <span v-else class="u-muted">{{ tr('无') }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('合同标签')">
            <template #default="{ row }">
              <ElTag v-for="tg in row.tags || []" :key="tg" type="info" effect="light" size="small" class="u-mr-2">{{ tg }}</ElTag>
              <span v-if="!(row.tags || []).length" class="u-muted">—</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('生效时间')">
            <template #default="{ row }">
              <span class="num u-nowrap">{{ fmtTime(row.effectiveAt) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn v-if="canPricing" :label="tr('操作')">
            <template #default="{ row }">
              <ElButton class="btn btn-sm" @click="openPublish(row)">
                <Pencil :size="13" :stroke-width="1.8" />
                <span>{{ tr('变更条款') }}</span>
              </ElButton>
            </template>
          </ElTableColumn>
        </ElTable>

        <!-- 6. Prepaid Media Limits -->
        <template v-else>
          <ElTable :data="mediaLimits" class="u-width-full" :empty-text="mediaLoading ? tr('加载中…') : tr('暂无媒体预扣上界配置。')">
            <ElTableColumn :label="tr('规则 ID')" min-width="160">
              <template #default="{ row: m }">
                <span class="mono u-semibold">{{ m.id }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('公开模型 / 接入点')" min-width="210">
              <template #default="{ row: m }">
                <span class="mono">{{ m.publicModel || '—' }} <span v-if="m.endpointId" class="u-muted">/ {{ m.endpointId }}</span></span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('协议')" min-width="145">
              <template #default="{ row: m }">
                <span class="mono">{{ m.protocol || tr('全部') }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('单次最大预扣金额')" width="165">
              <template #default="{ row: m }">
                <ElTag type="primary" effect="light" size="small" class="num">{{ formatExactDecimal(m.maxChargePerRequest, m.currency || 'CNY') }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="canPricing" :label="tr('操作')" width="175">
              <template #default="{ row: m }">
                <div class="pricing-row-actions">
                  <ElButton size="small" @click="openPublish(m)">
                    <Pencil :size="13" />
                    <span>{{ tr('编辑') }}</span>
                  </ElButton>
                  <RowDelete :key="m.id" :disabled="!canPricing || removingMedia || mediaLoading"
                    :label="tr('确认删除媒体预扣上界「{0}」？', m.id)" :confirm-text="tr('确认删除上界')"
                    :message="mediaDeletionMessage(m)" @review="mediaRemoval = m" @confirm="deleteMediaLimit(m)" />
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
        </template>
      </div>
      <PaginationBar v-if="tab !== 'prepaidMedia'" v-model:page="page" v-model:page-size="pageSize" :total="total" />
    </div>

    <!-- Structured Publish Modal -->
    <EditorDialog ref="publishDialog" class="modal" :class="{ 'modal-lg': tab === 'cards' || tab === 'models' || tab === 'endpoints' || tab === 'prepaidMedia' }" @cancel="dismissPublish">
      <form class="modal-inner" :inert="publishing" @submit.prevent="submitPublish">
        <div class="modal-header">
          <h3>{{ tab === 'prepaidMedia' ? tr('配置媒体预扣上界') : tr('发布新版本') }} · {{ pricingPageMeta.title }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :disabled="publishing" :aria-label="tr('关闭')" @click="dismissPublish">
            <X :size="16" :stroke-width="1.8" />
          </ElButton>
        </div>

        <div class="modal-body">
          <ElAlert v-if="formWarning" type="warning" :closable="false" show-icon role="alert" class="cost-note">
            <strong>{{ scheduledAt ? tr('生效时') : tr('当前') }} · {{ formWarning }}</strong>
          </ElAlert>
          <ElAlert v-else-if="editingCostPlus && purchase" type="info" :closable="false" show-icon role="status">
            {{ tr('{0}采购价卡 {1} · {2}', scheduledAt ? tr('生效时') : tr('当前'), purchase.cardId, purchase.currency) }}
          </ElAlert>
          <!-- Cards Form -->
          <template v-if="tab === 'cards'">
            <PricingCardFields :card-form="cardForm">
              <div class="field"><label>{{ tr('价目卡 ID') }}</label>
                <HistoryFilter kind="card" v-model="cardForm.id" :items="knownCards" required :placeholder="tr('例如：chat-list')" />
              </div>
              <div class="field"><label>{{ tr('生效时间') }}</label><ElDatePicker v-model="cardForm.effectiveAt" type="datetime" value-format="YYYY-MM-DDTHH:mm" format="YYYY-MM-DD HH:mm" value-on-clear="" :placeholder="tr('选择日期')" :aria-label="tr('生效时间')" :teleported="false" /><span class="field-focus-tip">{{ tr('留空立即生效') }}</span></div>
            </PricingCardFields>
            <div class="sub-box">
              <div class="u-row u-between u-mb-3">
                <div class="sub-box-title u-m-0">{{ tr('多模态单价') }}</div>
                <ElButton class="btn btn-sm" @click="cardForm.nativeRows.push({ key: '', value: '' })">
                  <Plus :size="13" :stroke-width="2" />
                  <span>{{ tr('添加费率项') }}</span>
                </ElButton>
              </div>
              <div class="sub">{{ tr('按上游计费项填入单价，例如每张图片、每秒视频或每次搜索的价格。') }}</div>
              <div v-for="(nr, idx) in cardForm.nativeRows" :key="idx" class="inline-pair">
                <ElInput v-model="nr.key" class="mono" :placeholder="tr('计费项，如 imageOutput')" />
                <ElInput v-model="nr.value" class="num" type="text" inputmode="decimal" :placeholder="tr('单价')" />
                <ElButton class="btn btn-sm btn-danger btn-icon" :aria-label="tr('移除')" @click="cardForm.nativeRows.splice(idx, 1)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </ElButton>
              </div>
              <div v-if="!cardForm.nativeRows.length" class="hint">{{ tr('例如，百炼 720p 视频按秒计费，计费项填 videoSecond.720p。') }}</div>
            </div>
          </template>

          <!-- Endpoints Form -->
          <template v-else-if="tab === 'endpoints'">
            <ElAlert v-if="adminSession.sitePreset === 'internal' && endpointForm.purpose === 'SALE'" type="info" :closable="false" show-icon role="status">
              {{ tr('售价只影响有结算约定的团队，内部部门不收费。') }}
            </ElAlert>
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('接入点') }}</label>
                <HistoryFilter v-model="endpointForm.id" v-bind="endpointOptions" required />
                <span v-if="basicRoute && endpointForm.id && routeNames.get(endpointForm.id)?.disabled !== false" class="hint">
                  {{ tr('请选择一条可确认的供应商线路。') }}
                </span>
              </div>
              <div class="field"><label>{{ tr('生效时间') }}</label><ElDatePicker v-model="endpointForm.effectiveAt" type="datetime" value-format="YYYY-MM-DDTHH:mm" format="YYYY-MM-DD HH:mm" value-on-clear="" :placeholder="tr('选择日期')" :aria-label="tr('生效时间')" :teleported="false" /><span class="field-focus-tip">{{ tr('留空立即生效') }}</span></div>
              <div class="field form-wide">
                <label>{{ tr('定价类型') }}</label>
                <ElSegmented v-model="endpointScheme" :options="endpointSchemeOptions" :aria-label="tr('定价类型')" />
              </div>
              <template v-if="endpointForm.purpose === 'SALE' && endpointForm.mode === 'COST_PLUS'">
                <div class="field"><label>{{ tr('结算币种') }}</label><ElSegmented v-model="endpointForm.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('结算币种')" /></div>
                <div class="field"><label>{{ tr('采购加成倍率') }}</label><ElInput v-model="endpointForm.multiplier" class="num" type="text" inputmode="decimal" required :placeholder="tr('如：{0}', '1.25')" /></div>
              </template>
              <div v-else class="field form-wide">
                <label>{{ tr('引用价目卡 ID') }}</label>
                <HistoryFilter kind="card" v-model="endpointForm.cardId" :items="knownCards" :label="tr('引用价目卡 ID')" required :placeholder="tr('例如：chat-buy')" />
              </div>
            </div>
          </template>

          <!-- Model Policy Form -->
          <template v-else-if="retail">
            <div class="form-stack">
              <div class="field"><label>{{ tr('调用名') }}</label><strong class="mono">{{ modelForm.id }}</strong></div>
              <div class="field"><label>{{ tr('对客售价') }}</label>
                <HistoryFilter kind="card" :model-value="retailCardId" :items="knownCards" :label="tr('价目卡')" required
                  @update:model-value="reviewOffer" />
              </div>
              <p v-if="reviewingOffer" role="status" class="sub">{{ tr('读取中…') }}</p>
              <template v-if="retailReview">
                <div class="sub">{{ tr('已核对采购价：{0}', retailReview.routes.map(routeName).join(tr('、'))) }}</div>
                <div class="cost-inline">
                  <span>{{ retailReview.card.currency }} · {{ tr('每百万 Token') }}</span>
                  <span class="rate-chip" v-for="field in TOKEN_FIELDS" :key="field.key">
                    {{ field.label }} {{ formatPriceRate(retailReview.card[field.key], retailReview.card.currency) }}
                  </span>
                  <span>{{ tr('价目倍率') }} ×{{ retailReview.card.multiplier }}</span>
                </div>
                <p v-if="retailReview.future" class="sub">{{ tr('这张价目卡将于 {0} 切换版本，后续请求随之调价。', fmtTime(retailReview.future.effectiveAt)) }}</p>
                <ElAlert :closable="false" type="warning" show-icon>
                  {{ tr('立即适用于当前及未来获权的所有计费团队。未交付免收，不改变模型授权或游客展示。') }}
                </ElAlert>
              </template>
            </div>
          </template>
          <template v-else-if="tab === 'models' && contracts">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('公开模型') }}</label>
                <HistoryFilter kind="model" v-model="modelForm.id" :load-page="canReadCatalog ? publicationPage : undefined" required />
              </div>
              <div class="field"><label>{{ tr('生效时间') }}</label><ElDatePicker v-model="modelForm.effectiveAt" type="datetime" value-format="YYYY-MM-DDTHH:mm" format="YYYY-MM-DD HH:mm" value-on-clear="" :placeholder="tr('选择日期')" :aria-label="tr('生效时间')" :teleported="false" /><span class="field-focus-tip">{{ tr('留空立即生效') }}</span></div>
              <div class="field">
                <label>{{ tr('游客报价模式') }}</label>
                <ElSegmented v-model="modelForm.guestMode" :options="guestModeOptions" :aria-label="tr('游客报价模式')" />
                <span class="hint">
                  <template v-if="modelForm.guestMode === 'ENDPOINT_LIST'">
                    {{ tr('在「模型接入管理 → 模型发布」设置游客看到的渠道起价、均价或最高价。') }}
                  </template>
                  <template v-else-if="modelForm.guestMode === 'FIXED_LIST'">
                    {{ tr('游客在模型广场看到的是下方价目卡的单价，不受渠道价格波动影响。') }}
                  </template>
                  <template v-else>
                    {{ tr('前台游客卡片将不显示价格，仅提示「登录后查看报价」。') }}
                  </template>
                </span>
              </div>
              <div class="field">
                <label>{{ tr('未交付请求收费策略') }}</label>
                <ElSegmented v-model="modelForm.undeliveredPolicy" :options="undeliveredOptions" :aria-label="tr('未交付请求收费策略')" />
              </div>
              <div v-if="modelForm.guestMode === 'FIXED_LIST'" class="field form-wide">
                <label>{{ tr('游客价目卡 ID') }}</label>
                <HistoryFilter kind="card" v-model="modelForm.guestCardId" :items="knownCards" :label="tr('游客价目卡 ID')" required />
              </div>
            </div>

            <div class="sub-box">
              <div class="u-row u-between u-mb-3">
                <div class="sub-box-title u-m-0">{{ tr('客户组与合同标签定价') }}</div>
                <ElButton class="btn btn-sm" @click="modelForm.rules.push({ id: `rule-${modelForm.rules.length + 1}`, selectorType: 'group', groupId: '', tag: '', mode: 'FIXED_LIST', cardId: '' })">
                  <Plus :size="13" :stroke-width="2" />
                  <span>{{ tr('添加规则') }}</span>
                </ElButton>
              </div>
              <div class="sub">{{ tr('按从上到下的顺序采用第一条匹配规则。') }}</div>
              <div v-for="(r, idx) in modelForm.rules" :key="idx" class="rule-builder-row">
                <ElInput v-model="r.id" class="mono" :placeholder="tr('规则 ID')" required />
                <ElSelect v-model="r.selectorType" popper-class="zw-select-popper" :teleported="false">
                  <ElOption value="group" :label="tr('按客户组')" />
                  <ElOption value="tag" :label="tr('按合同标签')" />
                  <ElOption value="default" :label="tr('兜底默认')" />
                </ElSelect>
                <HistoryFilter v-if="r.selectorType === 'group'" kind="group" v-model="r.groupId" :items="knownGroups" required />
                <ElInput v-else-if="r.selectorType === 'tag'" v-model="r.tag" class="mono" :placeholder="tr('合同标签')" />
                <ElInput v-else :model-value="tr('全部团队')" disabled />
                <ElSelect v-model="r.mode" popper-class="zw-select-popper" :teleported="false">
                  <ElOption value="FIXED_LIST" :label="quoteModes.FIXED_LIST" />
                  <ElOption value="ENDPOINT_LIST" :label="quoteModes.ENDPOINT_LIST" />
                  <ElOption value="CONTRACT_NET" :label="quoteModes.CONTRACT_NET" />
                </ElSelect>
                <HistoryFilter kind="card" v-model="r.cardId" :items="knownCards" :disabled="r.mode === 'ENDPOINT_LIST'"
                  :required="r.mode !== 'ENDPOINT_LIST'" :placeholder="r.mode === 'ENDPOINT_LIST' ? tr('随交付渠道') : tr('价目卡 ID')" />
                <ElButton class="btn btn-sm btn-danger btn-icon" :aria-label="tr('删除')" @click="modelForm.rules.splice(idx, 1)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </ElButton>
              </div>
            </div>
          </template>

          <!-- Group Discount Form -->
          <template v-else-if="tab === 'groups'">
            <div class="form-stack">
              <div class="field"><label>{{ tr('客户组 ID') }}</label>
                <HistoryFilter kind="group" v-model="groupForm.id" :items="knownGroups" required :placeholder="tr('例如：enterprise-vip')" />
              </div>
              <div class="field"><label>{{ tr('实付折扣系数') }}</label><ElInput v-model="groupForm.discount" class="num" type="text" inputmode="decimal" required /><span class="field-focus-tip">{{ tr('0–1，2 折填 0.20') }}</span></div>
              <div class="field"><label>{{ tr('生效时间') }}</label><ElDatePicker v-model="groupForm.effectiveAt" type="datetime" value-format="YYYY-MM-DDTHH:mm" format="YYYY-MM-DD HH:mm" value-on-clear="" :placeholder="tr('选择日期')" :aria-label="tr('生效时间')" :teleported="false" /><span class="field-focus-tip">{{ tr('留空立即生效') }}</span></div>
            </div>
          </template>

          <!-- Team Terms Form -->
          <template v-else-if="tab === 'teams'">
            <div class="form-stack">
              <div class="field">
                <label>{{ tr('目标团队') }}</label>
                <HistoryFilter kind="team" v-model="teamForm.id" :load-page="canSearchTeams() ? teamPage : undefined"
                  :label="tr('目标团队')" required @select="rememberTeam" />
                <span v-if="!canSearchTeams()" class="hint">{{ tr('搜索团队需要账号管理权限，可填写已知团队 ID。') }}</span>
                <TeamName v-else-if="teamForm.id && knownTeam(teamForm.id)" class="hint"
                  :name="knownTeam(teamForm.id).name" :diagnostic="knownTeam(teamForm.id).diagnostic" />
              </div>
              <div class="field">
                <label>{{ tr('绑定客户组 ID') }}</label>
                <HistoryFilter kind="group" v-model="teamForm.groupId" :items="knownGroups" :placeholder="tr('例如：growth-tier')" />
                <span class="field-focus-tip">{{ tr('留空解除') }}</span>
              </div>
              <div class="field"><label>{{ tr('合同标签') }}</label><ElInput v-model="teamForm.tagsText" class="mono" :placeholder="tr('如：{0}', 'standard-sla, batch-enabled')" /><span class="field-focus-tip">{{ tr('多个标签用逗号分隔') }}</span></div>
              <div class="field"><label>{{ tr('生效时间') }}</label><ElDatePicker v-model="teamForm.effectiveAt" type="datetime" value-format="YYYY-MM-DDTHH:mm" format="YYYY-MM-DD HH:mm" value-on-clear="" :placeholder="tr('选择日期')" :aria-label="tr('生效时间')" :teleported="false" /><span class="field-focus-tip">{{ tr('留空立即生效') }}</span></div>
            </div>
          </template>

          <!-- Prepaid Media Limit Form -->
          <template v-else>
            <div class="form-grid">
              <div class="field"><label>{{ tr('规则 ID') }}</label><ElInput v-model="mediaForm.id" class="mono" required :placeholder="tr('例如：wan-video-cap')" /></div>
              <div class="field"><label>{{ tr('币种') }}</label><ElSegmented v-model="mediaForm.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('币种')" /></div>
              <div class="field">
                <label>{{ tr('公开模型') }}</label>
                <HistoryFilter kind="model" v-model="mediaForm.publicModel" :load-page="canReadCatalog ? publicationPage : undefined"
                  :placeholder="tr('例如 wan2.1-t2v')" />
              </div>
              <div class="field">
                <label>{{ tr('接入点') }}</label>
                <HistoryFilter kind="endpoint" v-model="mediaForm.endpointId" :load-page="canReadCatalog ? endpointPage : undefined"
                  :placeholder="tr('留空表示按公开模型兜底')" />
              </div>
              <div class="field"><label>{{ tr('协议') }}</label><ElInput v-model="mediaForm.protocol" class="mono" :placeholder="tr('例如 dashscope-video / ark-video')" /><span class="field-focus-tip">{{ tr('可选，留空表示适用全部协议') }}</span></div>
              <div class="field"><label>{{ tr('单次最大预扣金额') }}</label><ElInput v-model="mediaForm.maxChargePerRequest" class="num" type="text" inputmode="decimal" required :placeholder="tr('例如 18.50')" /></div>
            </div>
          </template>

          <ElAlert v-if="publishError" type="error" :closable="false" show-icon role="alert">{{ publishError }}</ElAlert>
        </div>

        <div class="modal-footer">
          <ElAlert v-if="costApproval" type="warning" :closable="false" show-icon role="alert" class="cost-review">{{ costApproval.message }} · {{ scheduledAt ? fmtTime(scheduledAt) + ' ' + adminSession.timeZone : tr('立即生效') }}</ElAlert>
          <ElButton class="btn" :disabled="publishing" @click="dismissPublish">{{ costApproval ? tr('不发布，返回修改') : tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit" :disabled="publishing || retail && !retailReview">{{ publishing ? tr('正在保存…') : costApproval || retail ? tr('确认发布') : tab === 'prepaidMedia' ? tr('保存规则') : tr('发布新版本') }}</ElButton>
        </div>
      </form>
    </EditorDialog>
  </section>
</template>

<style scoped>
.alert-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-3);
}
.alert-actions .btn { flex-shrink: 0; }
.modal-footer { flex-wrap: wrap; }
.cost-review { flex: 1 0 100%; margin: 0; white-space: pre-line; overflow-wrap: anywhere; }
.pricing-head-actions { display: flex; gap: var(--space-3); flex-wrap: nowrap; align-items: center; flex-shrink: 0; }
.pricing-toolbar { display: flex; align-items: center; justify-content: flex-start; gap: var(--space-3); margin-bottom: var(--space-5); flex-wrap: wrap; }
.pricing-gaps { margin-bottom: var(--space-4); }
.pricing-gap {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--space-3);
  padding: var(--space-3) 0;
  overflow-wrap: anywhere;
  border-bottom: 1px solid var(--border);
}
.pricing-filter-bar { display: flex; align-items: center; gap: var(--space-3); max-width: 100%; }
.cost-note { margin: var(--space-2) 0 0; overflow-wrap: anywhere; white-space: normal; }
.cost-inline { display: inline-flex; align-items: center; gap: var(--space-2); flex-wrap: nowrap; }
.cost-badge { white-space: nowrap; flex-shrink: 0; cursor: help; }
.rate-pills { display: flex; flex-wrap: wrap; gap: var(--space-2); }
.rate-chip {
  display: inline-flex;
  align-items: center;
  padding: var(--space-1) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border);
  font-size: var(--font-size-12);
  color: var(--text-secondary);
}
.rate-chip-strong {
  background: var(--accent-soft);
  border-color: transparent;
  color: var(--accent-soft-text);
  font-weight: var(--weight-medium);
}
.sub-box {
  padding: var(--space-5);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
.sub-box-title {
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  color: var(--text-secondary);
  margin-bottom: var(--space-3);
}
.inline-pair {
  display: grid;
  grid-template-columns: 1.5fr 1fr auto;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
}
.rule-builder-row {
  display: grid;
  grid-template-columns: minmax(0, .8fr) minmax(0, 1fr) minmax(0, 1.2fr) minmax(0, 1.2fr) minmax(0, 1.2fr) auto;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}
@media (width < 840px) {
  .inline-pair, .rule-builder-row { grid-template-columns: 1fr; }
}
.sync-form-grid { max-width: 960px; }
.card-header :deep(.el-date-editor.sync-effective-picker) { width: 196px; --el-date-editor-width: 196px; flex: 0 0 196px; }
.sync-target-adder {
  display: grid;
  grid-template-columns: 1fr 1.2fr 1.2fr auto;
  gap: var(--space-3);
}
.sync-target-chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  margin-top: var(--space-3);
}
.sync-target-chip :deep(.el-tag__content) {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}
.chip-rm-btn {
  border: 0;
  background: transparent;
  color: inherit;
  cursor: pointer;
  font-size: var(--font-size-13);
  line-height: 1;
  padding: 0 var(--space-1);
}
.sync-table :deep(:is(th, td)) {
  padding: var(--space-3);
}
.sync-diff-list {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
.sync-diff-chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-1) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border);
  font-size: var(--font-size-12);
}
.diff-lbl { color: var(--text-muted); }
.diff-old { color: var(--text-muted); text-decoration: line-through; }
.diff-sep { color: var(--text-muted); }
.diff-up { color: var(--warn); font-weight: var(--weight-bold); }
.diff-down { color: var(--ok); font-weight: var(--weight-bold); }
.diff-add { color: var(--accent-soft-text); font-weight: var(--weight-bold); }
.diff-same { color: var(--text-muted); }
@media (width < 1200px) {
  .sync-target-adder {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (width < 600px) {
  .sync-target-adder {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
