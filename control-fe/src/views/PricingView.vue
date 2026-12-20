<script setup>
import { locale, tr } from '../i18n/index.js'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ArrowRightLeft, CheckCircle2, Pencil, Plus, RefreshCw, Search, Trash2, X } from 'lucide-vue-next'
import PaginationBar from '../components/PaginationBar.vue'
import PricingPreview from '../components/PricingPreview.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import HistoryFilter from '../components/catalog/HistoryFilter.vue'
import { endpointPage, publicationPage, teamPage } from '../components/catalog/routingChoices.js'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import { useControlPage } from '../api/useControlPage.js'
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
const emit = defineEmits(['toast', 'navigate'])

const contextTab = () => props.initialFilter.model ? 'models' : props.initialFilter.teamId ? 'teams' : 'cards'
const contextId = () => props.initialFilter.model || props.initialFilter.teamId || ''
const tab = ref(contextTab()) // cards | endpoints | models | groups | teams | prepaidMedia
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
const publishDialog = ref(null)
const publishError = ref('')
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
const filterChoices = computed(() => {
  if (tab.value === 'cards') return { items: knownCards.value, label: tr('价目卡 ID') }
  if (tab.value === 'groups') return { items: knownGroups.value, label: tr('客户组 ID') }
  if (tab.value === 'teams') return { loadPage: canReadTeams.value ? teamPage : undefined, label: tr('目标团队') }
  if (tab.value === 'models') return { loadPage: canReadCatalog.value ? publicationPage : undefined, label: tr('公开模型') }
  if (tab.value === 'endpoints') return { loadPage: canReadCatalog.value ? endpointPage : undefined, label: tr('接入点') }
  return { label: tr('按目标 ID 过滤…') }
})
const canPricing = computed(() => hasPerm('pricing'))
const tabs = computed(() => {
  const list = [
    { id: 'cards', label: tr('价目卡') },
    { id: 'endpoints', label: tr('接入点采购价与对客价') },
    { id: 'models', label: tr('模型发布报价策略') },
    { id: 'groups', label: tr('客户组折扣') },
    { id: 'teams', label: tr('团队合同条款') },
    { id: 'prepaidMedia', label: tr('媒体预扣上界') },
  ]
  if (canPricing.value) list.push({ id: 'sync', label: tr('上游盯价同步') })
  return list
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
    syncError.value = tr('添加目标映射需同时填写上游 modelId 与本地目标价卡 ID')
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
  emit('toast', tr('已加入映射：{0} → {1}，点击「拉取并预览 Diff」生成对比', row.modelId, cid))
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

const modelForm = reactive({
  id: '',
  effectiveAt: '',
  guestMode: 'FIXED_LIST',
  guestCardId: '',
  undeliveredPolicy: 'WAIVE',
  rules: [],
})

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

function isValidDecimalText(raw) {
  const s = String(raw ?? '').trim()
  if (!s) return false
  let i = s[0] === '-' || s[0] === '+' ? 1 : 0
  let sawDigit = false
  let sawDot = false
  for (; i < s.length; i++) {
    const c = s.charCodeAt(i)
    if (c >= 48 && c <= 57) { sawDigit = true; continue }
    if (c === 46 && !sawDot) { sawDot = true; continue }
    return false
  }
  return sawDigit
}

function decStringOrNull(raw, fieldLabel) {
  const s = String(raw ?? '').trim()
  if (s === '') return null
  if (!isValidDecimalText(s)) throw new Error(tr('{0} 必须是合法十进制数值字符串', fieldLabel))
  return s
}

function requiredDecString(raw, fieldLabel) {
  const s = String(raw ?? '').trim()
  if (!s || !isValidDecimalText(s)) throw new Error(tr('{0} 必须是合法十进制数值字符串', fieldLabel))
  return s
}

async function loadMediaLimits() {
  mediaLoading.value = true
  try {
    const res = await controlApi.listPrepaidMediaLimits()
    const list = Array.isArray(res) ? res : (res?.items || [])
    const q = appliedId.value.toLowerCase()
    mediaLimits.value = q
      ? list.filter(x => [x.id, x.publicModel, x.endpointId, x.protocol].some(v => v && String(v).toLowerCase().includes(q)))
      : list
  } catch (e) {
    mediaLimits.value = []
    emit('toast', e.message, 'danger')
  } finally {
    mediaLoading.value = false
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
  if (canReadTeams.value && item?.name && !knownTeams.value.some(team => team.id === item.id)) {
    knownTeams.value.push({ id: item.id, name: item.name })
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

function teamName(id) {
  return knownTeams.value.find(t => t.id === id)?.name || id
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
  const missing = unknown.map(row => row.endpointId).join(tr('、'))
  const atRisk = unknown.filter(row => row.saleMode === 'COST_PLUS').map(row => row.endpointId)
  const impact = atRisk.length ? tr('其中 {0} 使用采购加成。', atRisk.join(tr('、'))) : tr('这些接入点当前未使用采购加成。')
  return tr('{0}。接入点 {1} 缺采购价卡。{2}', missingCost(), missing, impact)
}

const costByEndpoint = computed(() => new Map((currentCosts.value || []).map(cost => [cost.endpointId, cost])))

function rowCostWarning(row) {
  if (row.purpose === 'SALE' && row.mode === 'COST_PLUS') {
    return costWarning(costByEndpoint.value.get(row.endpointId), row.currency)
  }
  if (row.publicModel && usesChannels(row)) return channelWarning(row.publicModel, currentCosts.value)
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
  publishError.value = ''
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
    endpointForm.id = seedRow?.endpointId || ''
    endpointForm.purpose = seedRow?.purpose || 'PURCHASE'
    endpointForm.effectiveAt = ''
    endpointForm.mode = seedRow?.mode || 'CARD'
    endpointForm.cardId = seedRow?.cardId || ''
    endpointForm.currency = seedRow?.currency || 'CNY'
    endpointForm.multiplier = seedRow?.multiplier != null ? String(seedRow.multiplier) : '1'
  } else if (tab.value === 'models') {
    modelForm.id = seedRow?.publicModel || ''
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
    teamForm.id = seedRow?.teamId || ''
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
  publishDialog.value?.showModal()
}

function isoOrNull(localDt) {
  if (!localDt) return null
  const d = new Date(localDt)
  return Number.isNaN(d.getTime()) ? null : d.toISOString()
}

async function deleteMediaLimit(row) {
  if (!window.confirm(tr('确认删除媒体预扣上界「{0}」？', row.id))) return
  try {
    await controlApi.deletePrepaidMediaLimit(row.id)
    await loadMediaLimits()
    emit('toast', tr('已删除 {0}', row.id))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function submitPublish() {
  if (!canPricing.value || publishing.value) return
  publishing.value = true
  publishError.value = ''
  try {
    if (tab.value === 'cards') {
      if (!cardForm.id.trim()) throw new Error(tr('请填写价目卡 ID'))
      const native = {}
      for (const item of cardForm.nativeRows) {
        const k = item.key.trim()
        const v = String(item.value ?? '').trim()
        if (k && v !== '') {
          native[k] = requiredDecString(v, tr('原生费率 {0}', k))
        }
      }
      await controlApi.publishPricing('cards', { id: cardForm.id.trim() }, {
        effectiveAt: isoOrNull(cardForm.effectiveAt),
        currency: cardForm.currency.trim().toUpperCase(),
        multiplier: requiredDecString(cardForm.multiplier || '1', tr('价目倍率')),
        rates: {
          cacheHit: decStringOrNull(cardForm.cacheHit, tr('缓存命中单价')),
          cacheMiss: decStringOrNull(cardForm.cacheMiss, tr('未命中单价')),
          cacheWrite: decStringOrNull(cardForm.cacheWrite, tr('缓存写入 5m 单价')),
          cacheWrite1h: decStringOrNull(cardForm.cacheWrite1h, tr('缓存写入 1h 单价')),
          output: decStringOrNull(cardForm.output, tr('输出生成单价')),
          native,
        },
      })
    } else if (tab.value === 'endpoints') {
      if (!endpointForm.id.trim()) throw new Error(tr('请选择或填写 Endpoint ID'))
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
        const warning = costWarning(costs?.find(row => row.endpointId === params.id), payload.currency)
        if (warning && !window.confirm(tr('{0} · {1}\n仍要发布 {2} 采购加成价（×{3}）吗？', params.id, warning, payload.currency, payload.multiplier))) return
      }
      await controlApi.publishPricing('endpoints', params, payload)
    } else if (tab.value === 'models') {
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
    publishDialog.value?.close()
    await Promise.all([load(), loadLookups()])
    emit('toast', tab.value === 'prepaidMedia' ? tr('媒体预扣上界已保存') : tr('新定价版本已发布（不回溯已发生的旧事件）'))
  } catch (e) {
    publishError.value = e.message
  } finally {
    publishing.value = false
  }
}

onMounted(async () => {
  await Promise.all([loadLookups(), load()])
})
watch(locale, () => {
  if (adminSession.mode === 'demo') Promise.all([loadLookups(), load()])
})
watch([() => adminSession.mode, () => adminSession.userId, canReadTeams, canPricing], () => {
  publishDialog.value?.close()
  if (!canPricing.value && tab.value === 'sync') tab.value = 'cards'
  knownTeams.value = []
  loadLookups()
})
watch(() => [props.initialFilter.model, props.initialFilter.teamId], () => {
  tab.value = contextTab()
})
watch(() => [tab.value, adminSession.mode, contextId()], () => {
  filterId.value = tab.value === contextTab() ? contextId() : ''
  applyFilter()
})
watch([page, pageSize], () => { if (tab.value !== 'prepaidMedia' && tab.value !== 'sync') load() })
watch([() => syncForm.page, () => syncForm.size], () => {
  if (tab.value === 'sync' && syncPreview.value && !syncForm.targets.length) runPriceSyncPreview()
})
</script>

<template>
  <div>
    <div class="page-head">
      <div style="flex: 1; min-width: 260px">
        <h1>{{ tr('价目与定价策略') }}</h1>
        <p>{{ tr('按生效时间版本化维护价目卡、渠道采购/对客价、模型报价策略、客户组折扣、团队合同条款及预付媒体单次冻结上界（所有金融十进制原文保真）。') }}</p>
      </div>
      <div v-if="tab !== 'sync'" class="pricing-actions">
        <PricingPreview :teams="knownTeams"
                        :initial-team-id="tab === 'teams' && appliedId || initialFilter.teamId"
                        :initial-model="tab === 'models' && appliedId || initialFilter.model" />
        <HistoryFilter :key="tab" v-model="filterId" v-bind="filterChoices" :placeholder="tr('按目标 ID 过滤…')"
          @select="tab === 'teams' && rememberTeam($event)" @submit="applyFilter" />
        <button class="btn" type="button" @click="applyFilter" :disabled="loading || mediaLoading">
          <Search :size="14" :stroke-width="1.8" />
          <span>{{ tr('查询') }}</span>
        </button>
        <button v-if="canPricing" class="btn btn-primary" type="button" @click="openPublish()">
          <Plus :size="15" :stroke-width="2" />
          <span>{{ tab === 'prepaidMedia' ? tr('新增预扣上界') : tr('发布新版本') }}</span>
        </button>
      </div>
    </div>

    <div class="tabs">
      <button v-for="t in tabs" :key="t.id" class="tab-btn" :class="{ active: tab === t.id }" type="button" @click="tab = t.id">
        {{ t.label }}
      </button>
    </div>

    <!-- 7. Upstream Pricing Sync & Diff Preview (pricing) -->
    <div v-if="tab === 'sync' && canPricing" style="display: flex; flex-direction: column; gap: 16px">
      <form class="card" @submit.prevent="syncForm.page = 1; runPriceSyncPreview()">
        <div class="card-header">
          <div>
            <h2 style="display: inline-flex; align-items: center; gap: 6px">
              <ArrowRightLeft :size="15" style="color: var(--accent)" />
              <span>{{ tr('上游价格对比') }}</span>
            </h2>
            <div class="sub">{{ tr('拉取 OpenRouter / models.dev / One-API 报价并与本地价卡逐字段比对；确认后在同一事务发布不可变新版本，原有原生媒体价与未覆盖缓存写价自动保留。') }}</div>
          </div>
          <button class="btn btn-primary btn-sm" type="submit" :disabled="syncLoading">
            <RefreshCw :size="13" :class="{ spin: syncLoading }" />
            <span>{{ syncLoading ? tr('拉取比对中…') : tr('拉取并预览 Diff') }}</span>
          </button>
        </div>
        <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
          <div class="sync-form-grid">
            <div class="field">
              <label>{{ tr('上游数据源 (source)') }}</label>
              <select v-model="syncForm.source" class="select">
                <option v-for="(source, id) in syncSources" :key="id" :value="id">{{ source.name }}</option>
              </select>
            </div>
            <div class="field source-url">
              <label>{{ tr('数据源 URL ({0})', syncForm.source === 'oneapi' ? tr('必填，完整 /api/pricing 地址') : tr('可选，留空走官方地址')) }}</label>
              <input
                v-model="syncForm.sourceUrl"
                class="input mono"
                :required="syncForm.source === 'oneapi'"
                :placeholder="syncForm.source === 'oneapi' ? tr('如 https://…{0}', syncSources.oneapi.path) : tr('默认路径 {0}', syncSources[syncForm.source].path)"
              />
            </div>
            <div class="field">
              <label>{{ tr('用途推荐 (purpose)') }}</label>
              <select v-model="syncForm.purpose" class="select">
                <option value="">{{ tr('全部用途') }}</option>
                <option value="PURCHASE">{{ tr('采购成本') }}</option>
                <option value="SALE">{{ tr('对客售价') }}</option>
              </select>
            </div>
            <div class="field">
              <label>{{ tr('目标币种 (可选 3 位)') }}</label>
              <input v-model="syncForm.currency" class="input mono" maxlength="3" :placeholder="tr('留空随卡或 USD')" />
            </div>
            <div class="field">
              <label>{{ tr('USD 汇率 (fxRate)') }}</label>
              <input v-model="syncForm.fxRate" class="input num" type="text" inputmode="decimal" :placeholder="tr('外币必填，如 7.25')" />
            </div>
            <div class="field">
              <label>{{ tr('覆盖倍率 (可选)') }}</label>
              <input v-model="syncForm.multiplier" class="input num" type="text" inputmode="decimal" :placeholder="tr('留空沿用原卡倍率')" />
            </div>
            <div class="field">
              <label>{{ tr('每页条数 (浏览模式)') }}</label>
              <select v-model.number="syncForm.size" class="select">
                <option :value="20">{{ tr('20 / 页') }}</option>
                <option :value="50">{{ tr('50 / 页') }}</option>
                <option :value="100">{{ tr('100 / 页') }}</option>
                <option :value="200">{{ tr('200 / 页') }}</option>
              </select>
            </div>
          </div>

          <!-- Target Card Mapping Builder -->
          <div class="sub-box">
            <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">
                {{ tr('价目卡映射（{0}）', syncForm.targets.length) }}
                <div class="sub">{{ tr('不填写映射时，可分页浏览全部上游价格与推荐绑定。') }}</div>
              </div>
              <div style="display: flex; gap: 6px; flex-wrap: wrap">
                <button v-if="syncHasCandidateBindings" type="button" class="btn btn-sm btn-soft" :disabled="syncLoading" @click="bindRecommendedAndPreview">
                  {{ tr('按本页推荐绑定生成 Diff') }}
                </button>
                <button v-if="syncForm.targets.length" type="button" class="btn btn-sm" @click="syncForm.targets = []">
                  {{ tr('清空映射（切回浏览）') }}
                </button>
              </div>
            </div>
            <div class="sync-target-adder">
              <input v-model="syncTargetDraft.provider" class="input mono" :placeholder="syncForm.source === 'models_dev' ? tr('provider（models_dev 必填）') : tr('provider（可选）')" />
              <input v-model="syncTargetDraft.modelId" class="input mono" :placeholder="tr('上游模型 ID')" />
              <HistoryFilter v-model="syncTargetDraft.cardId" :items="knownCards" :label="tr('目标价目卡 ID')" />
              <button type="button" class="btn btn-sm" @click="addSyncTargetRow"><Plus :size="13" /> {{ tr('添加映射') }}</button>
            </div>
            <div v-if="syncForm.targets.length" class="sync-target-chips">
              <span v-for="(t, idx) in syncForm.targets" :key="`${t.cardId}-${idx}`" class="badge badge-brand mono sync-target-chip">
                <span>{{ t.provider ? `${t.provider}/` : '' }}{{ t.modelId }} → {{ t.cardId }}</span>
                <button type="button" class="chip-rm-btn" :aria-label="tr('移除映射')" @click="removeSyncTarget(idx)">×</button>
              </span>
            </div>
          </div>

          <p v-if="syncError" class="alert alert-danger" style="margin: 0">{{ syncError }}</p>
        </div>
      </form>

      <div v-if="syncPublishedVersions" class="alert alert-ok" style="margin: 0">
        <strong><CheckCircle2 :size="14" style="vertical-align: -2px; margin-right: 4px" />{{ tr('已发布 {0} 张价目卡的新版本：', Object.keys(syncPublishedVersions).length) }}</strong>
        <span v-for="(stamp, cid) in syncPublishedVersions" :key="cid" class="badge badge-brand mono" style="margin-left: 6px">
          {{ cid }} · {{ String(stamp.versionId || '').slice(-8) }} ({{ fmtTime(stamp.effectiveAt) }})
        </span>
      </div>

      <div v-if="syncPreview" class="card">
        <div class="card-header" style="flex-wrap: wrap; gap: 10px">
          <div>
            <h2>
              {{ tr('差异预览结果') }}
              <span class="badge" style="margin-left: 6px">{{ syncPreview.source }}</span>
              <span class="badge badge-info" style="margin-left: 4px">{{ tr('共 {0} 条 · 单位：每百万 Tokens', syncPreview.total) }}</span>
            </h2>
            <div class="sub">{{ tr('只可发布已绑定价目卡且无需人工核查的行。任一项失败，本批价格均不生效。') }}</div>
          </div>
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <input v-model="syncEffectiveAt" class="input" type="datetime-local" style="width: auto; height: 32px; font-size: 12px" :title="tr('生效时间（留空立即生效）')" />
            <button
              type="button"
              class="btn btn-primary btn-sm"
              :disabled="!syncSelectedKeys.length || syncApplying"
              @click="submitPriceSyncApply"
            >
              <CheckCircle2 :size="13" />
              <span>{{ syncApplying ? tr('发布中…') : tr('确认发布所选 ({0})', syncSelectedKeys.length) }}</span>
            </button>
          </div>
        </div>

        <div class="table-wrap">
          <table class="data-table sync-table">
            <thead>
              <tr>
                <th style="width: 36px; text-align: center">
                  <input
                    type="checkbox"
                    :aria-label="tr('全选可发布价卡')"
                    :disabled="!syncApplicableKeys.length"
                    :checked="syncAllSelected"
                    @change="toggleSyncSelectAll($event.target.checked)"
                  />
                </th>
                <th>{{ tr('上游模型 / 目标价卡') }}</th>
                <th>{{ tr('变化类型') }}</th>
                <th>{{ tr('现行价 → 换算新价（每 1M Tokens）') }}</th>
                <th>{{ tr('核查说明 / 推荐绑定') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in syncRows" :key="priceSyncRowKey(row)">
                <td style="text-align: center">
                  <input
                    type="checkbox"
                    :disabled="!row.applyItem"
                    :checked="syncSelectedKeys.includes(priceSyncRowKey(row))"
                    :title="row.applyItem ? tr('勾选加入批量发布') : tr('未绑定目标价卡或需人工核查，不可直接发布')"
                    @change="toggleSyncRow(row, $event.target.checked)"
                  />
                </td>
                <td>
                  <div class="mono" style="font-weight: 600; word-break: break-word">
                    <span v-if="row.provider" style="color: var(--text-muted)">{{ row.provider }}/</span>{{ row.modelId }}
                  </div>
                  <div style="display: flex; align-items: center; gap: 4px; flex-wrap: wrap; margin-top: 3px">
                    <span v-if="row.cardId" class="badge badge-brand mono">{{ row.cardId }}</span>
                    <span v-else class="badge">{{ tr('未绑定目标卡') }}</span>
                    <span class="badge mono">{{ row.currency }} ×{{ row.multiplier }}</span>
                  </div>
                </td>
                <td style="white-space: nowrap">
                  <span class="badge" :class="formatPriceChangeType(row.changeType).cls">
                    {{ formatPriceChangeType(row.changeType).label }}
                  </span>
                  <div v-if="row.nativeMultiplierChanged" class="badge badge-warn" style="margin-top: 4px">{{ tr('原生费项倍率变动') }}</div>
                </td>
                <td>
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
                  <div v-if="row.current?.native && Object.keys(row.current.native).length" class="sub" style="margin-top: 4px">
                    {{ tr('自动保留原生费项：{0}', Object.keys(row.current.native).map(formatNativeMetric).join(', ')) }}
                  </div>
                </td>
                <td style="font-size: 12px; max-width: 280px">
                  <div v-if="row.reason" style="color: var(--danger); line-height: 1.45">{{ row.reason }}</div>
                  <div v-else-if="row.applyItem" class="sub mono">
                    {{ tr('可发布 · 基准版本 {0}', String(row.applyItem.expectedVersionId || '').slice(-8)) }}
                  </div>
                  <div v-if="!row.cardId && (row.candidateBindings || []).length" style="display: flex; flex-wrap: wrap; gap: 4px; margin-top: 4px">
                    <button
                      v-for="b in row.candidateBindings"
                      :key="`${b.endpointId}-${b.purpose}-${b.cardId}`"
                      type="button"
                      class="btn btn-sm btn-soft"
                      style="height: 24px; font-size: 11px; padding: 0 7px"
                      @click="quickBindTarget(row, b.cardId)"
                    >
                      + {{ b.cardId }} ({{ b.purpose }})
                    </button>
                  </div>
                  <div v-else-if="!row.cardId && knownCards.length" style="margin-top: 4px">
                    <CatalogPicker append :items="knownCards" :label="tr('手工选择绑定价卡…')" @select="quickBindTarget(row, $event.id)" />
                  </div>
                </td>
              </tr>
              <tr v-if="!syncRows.length && !syncLoading">
                <td colspan="5" class="empty-state">{{ tr('未返回任何上游报价项。') }}</td>
              </tr>
            </tbody>
          </table>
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
        <table v-if="tab === 'cards'" class="data-table">
          <thead>
            <tr>
              <th>{{ tr('价目卡 ID') }}</th>
              <th>{{ tr('币种 / 倍率') }}</th>
              <th>{{ tr('单价明细（文本 / 多模态）') }}</th>
              <th>{{ tr('生效时间') }}</th>
              <th v-if="canPricing" style="text-align: right">{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="({ row, native, showText }, idx) in priceCards" :key="idx">
              <td class="mono" style="font-weight: 600; white-space: nowrap">{{ row.cardId }}</td>
              <td style="white-space: nowrap">
                <span class="badge badge-brand">{{ row.currency }}</span>
                <span class="badge num" style="margin-left: 4px">×{{ row.multiplier ?? '1' }}</span>
              </td>
              <td class="num">
                <div v-if="showText" class="rate-pills">
                  <span v-if="row.cacheHit != null" class="rate-chip">{{ tr('命中 {0}', formatPriceRate(row.cacheHit, row.currency)) }}</span>
                  <span v-if="row.cacheMiss != null" class="rate-chip">{{ tr('未命中 {0}', formatPriceRate(row.cacheMiss, row.currency)) }}</span>
                  <span v-if="row.cacheWrite != null" class="rate-chip">{{ tr('写入 {0}', formatPriceRate(row.cacheWrite, row.currency)) }}</span>
                  <span v-if="row.cacheWrite1h != null" class="rate-chip">{{ tr('1h写入 {0}', formatPriceRate(row.cacheWrite1h, row.currency)) }}</span>
                  <span v-if="row.output != null" class="rate-chip rate-chip-strong">{{ tr('输出 {0}', formatPriceRate(row.output, row.currency)) }}</span>
                </div>
                <div v-if="native.length" class="rate-pills" :style="{ marginTop: showText ? '4px' : 0 }">
                  <span v-for="[k, val] in native" :key="k" :title="k" class="badge mono">
                    {{ formatNativeMetric(k) }}: {{ formatPriceRate(val, row.currency) }}
                  </span>
                </div>
                <span v-if="!showText && !native.length" style="color: var(--text-muted)">—</span>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td v-if="canPricing" style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" :title="tr('基于此版发布调价')" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>{{ tr('调价') }}</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="5" class="empty-state">{{ tr('暂无价目卡版本。') }}</td></tr>
          </tbody>
        </table>

        <!-- 2. Endpoint Purchase / Sale -->
        <table v-else-if="tab === 'endpoints'" class="data-table">
          <thead>
            <tr>
              <th>Endpoint ID</th>
              <th>{{ tr('用途') }}</th>
              <th>{{ tr('计价方式') }}</th>
              <th>{{ tr('关联价目卡 / 采购加成') }}</th>
              <th>{{ tr('生效时间') }}</th>
              <th v-if="canPricing" style="text-align: right">{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, idx) in rows" :key="idx">
              <td class="mono" style="font-weight: 600">{{ row.endpointId }}</td>
              <td>
                <span class="badge" :class="row.purpose === 'PURCHASE' ? 'badge-info' : 'badge-brand'">
                  {{ row.purpose === 'PURCHASE' ? tr('采购成本 (PURCHASE)') : tr('渠道对客 (SALE)') }}
                </span>
              </td>
              <td>
                <span class="badge">{{ row.mode === 'COST_PLUS' ? tr('采购加成 (COST_PLUS)') : tr('引用价目卡 (CARD)') }}</span>
              </td>
              <td class="num">
                <template v-if="row.mode === 'COST_PLUS'">
                  <span>{{ tr('同币种') }} <strong class="mono">{{ row.currency }}</strong> {{ tr('采购价 ×') }} <strong>{{ row.multiplier }}</strong></span>
                  <div v-if="rowCostWarning(row)" class="alert alert-warn cost-note">{{ tr('当前 · {0}', rowCostWarning(row)) }}</div>
                  <div v-else class="sub">{{ tr('当前采购价卡 {0}', costByEndpoint.get(row.endpointId)?.cardId) }}</div>
                </template>
                <template v-else>
                  <span class="mono" style="font-weight: 500">{{ row.cardId }}</span>
                </template>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td v-if="canPricing" style="text-align: right">
                <button class="btn btn-sm" type="button" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>{{ tr('发布新版本') }}</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="6" class="empty-state">{{ tr('暂无 Endpoint 定价记录。') }}</td></tr>
          </tbody>
        </table>

        <!-- 3. Model Policies -->
        <table v-else-if="tab === 'models'" class="data-table">
          <thead>
            <tr>
              <th>{{ tr('公开模型') }}</th>
              <th>{{ tr('游客展示口径') }}</th>
              <th>{{ tr('未交付收费策略') }}</th>
              <th>{{ tr('客户组 / 合同标签报价规则') }}</th>
              <th>{{ tr('生效时间') }}</th>
              <th v-if="canPricing" style="text-align: right">{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, idx) in rows" :key="idx">
              <td>
                <strong class="mono">{{ row.publicModel }}</strong>
                <div v-if="rowCostWarning(row)" class="alert alert-warn cost-note">{{ tr('当前 · {0}', rowCostWarning(row)) }}</div>
              </td>
              <td>
                <span class="badge">{{ row.guestMode }}</span>
                <span v-if="row.guestCardId" class="mono" style="margin-left: 6px; color: var(--text-secondary)">{{ row.guestCardId }}</span>
              </td>
              <td>
                <span class="badge" :class="row.undeliveredPolicy === 'REVIEW' ? 'badge-warn' : 'badge-ok'">
                  {{ row.undeliveredPolicy === 'REVIEW' ? tr('进入待核 (REVIEW)') : tr('免收 (WAIVE)') }}
                </span>
              </td>
              <td>
                <div v-if="parseRules(row.rules).length" class="rate-pills">
                  <span v-for="r in parseRules(row.rules)" :key="r.id || r.ruleId" class="rate-chip">
                    <strong>{{ r.id || r.ruleId }}</strong>
                    · {{ r.groupId ? tr('组:{0}', r.groupId) : r.tag ? tr('标:{0}', r.tag) : tr('默认') }}
                    → {{ r.mode }}<template v-if="r.cardId"> ({{ r.cardId }})</template>
                  </span>
                </div>
                <span v-else style="color: var(--text-muted)">{{ tr('无额外规则') }}</span>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td v-if="canPricing" style="text-align: right">
                <button class="btn btn-sm" type="button" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>{{ tr('编辑新版本') }}</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="6" class="empty-state">{{ tr('暂无模型报价策略。') }}</td></tr>
          </tbody>
        </table>

        <!-- 4. Customer Groups -->
        <table v-else-if="tab === 'groups'" class="data-table">
          <thead>
            <tr>
              <th>{{ tr('客户组 ID') }}</th>
              <th>{{ tr('实付折扣') }}</th>
              <th>{{ tr('生效时间') }}</th>
              <th v-if="canPricing" style="text-align: right">{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, idx) in rows" :key="idx">
              <td class="mono" style="font-weight: 600">{{ row.groupId }}</td>
              <td class="num">
                <span class="badge badge-ok">{{ formatDiscountLabel(row.discount) }}</span>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td v-if="canPricing" style="text-align: right">
                <button class="btn btn-sm" type="button" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>{{ tr('调整折扣') }}</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="4" class="empty-state">{{ tr('暂无客户组折扣。') }}</td></tr>
          </tbody>
        </table>

        <!-- 5. Team Terms -->
        <table v-else-if="tab === 'teams'" class="data-table">
          <thead>
            <tr>
              <th>{{ tr('团队') }}</th>
              <th>{{ tr('所属客户组') }}</th>
              <th>{{ tr('合同标签 (Tags)') }}</th>
              <th>{{ tr('生效时间') }}</th>
              <th v-if="canPricing" style="text-align: right">{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, idx) in rows" :key="idx">
              <td>
                <div style="font-weight: 600">{{ teamName(row.teamId) }}</div>
                <div class="mono" style="color: var(--text-muted)">{{ row.teamId }}</div>
              </td>
              <td>
                <span v-if="row.groupId" class="badge badge-brand">{{ row.groupId }}</span>
                <span v-else style="color: var(--text-muted)">{{ tr('无') }}</span>
              </td>
              <td>
                <span v-for="tg in row.tags || []" :key="tg" class="badge" style="margin-right: 4px">{{ tg }}</span>
                <span v-if="!(row.tags || []).length" style="color: var(--text-muted)">—</span>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td v-if="canPricing" style="text-align: right">
                <button class="btn btn-sm" type="button" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>{{ tr('变更条款') }}</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="5" class="empty-state">{{ tr('暂无团队合同条款。') }}</td></tr>
          </tbody>
        </table>

        <!-- 6. Prepaid Media Limits -->
        <table v-else class="data-table">
          <thead>
            <tr>
              <th>{{ tr('规则 ID') }}</th>
              <th>{{ tr('公开模型 / Endpoint') }}</th>
              <th>{{ tr('协议') }}</th>
              <th>{{ tr('单次最大预扣金额') }}</th>
              <th v-if="canPricing" style="text-align: right">{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="m in mediaLimits" :key="m.id">
              <td class="mono" style="font-weight: 600">{{ m.id }}</td>
              <td class="mono">{{ m.publicModel || '—' }} <span v-if="m.endpointId" style="color: var(--text-muted)">/ {{ m.endpointId }}</span></td>
              <td class="mono">{{ m.protocol || tr('全部') }}</td>
              <td class="num">
                <span class="badge badge-brand">{{ formatExactDecimal(m.maxChargePerRequest, m.currency || 'CNY') }}</span>
              </td>
              <td v-if="canPricing" style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" style="margin-right: 5px" @click="openPublish(m)">
                  <Pencil :size="13" /> <span>{{ tr('编辑') }}</span>
                </button>
                <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('删除')" @click="deleteMediaLimit(m)">
                  <Trash2 :size="13" />
                </button>
              </td>
            </tr>
            <tr v-if="!mediaLimits.length && !mediaLoading"><td colspan="5" class="empty-state">{{ tr('暂无媒体预扣上界配置。') }}</td></tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-if="tab !== 'prepaidMedia'" v-model:page="page" v-model:page-size="pageSize" :total="total" />
    </div>

    <!-- Structured Publish Modal -->
    <dialog ref="publishDialog" class="modal modal-lg" @click.self="!publishing && publishDialog?.close()" @cancel="publishing && $event.preventDefault()">
      <form class="modal-inner" :inert="publishing" @submit.prevent="submitPublish">
        <div class="modal-header">
          <h3>{{ tab === 'prepaidMedia' ? tr('配置媒体预扣上界') : tr('发布新版本') }} · {{ tabs.find(t => t.id === tab)?.label }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="publishDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>

        <div class="modal-body">
          <div v-if="formWarning" role="alert" class="alert alert-warn cost-note">
            <strong>{{ scheduledAt ? tr('生效时') : tr('当前') }} · {{ formWarning }}</strong>
          </div>
          <div v-else-if="editingCostPlus && purchase" class="alert alert-info" role="status">
            {{ tr('{0}采购价卡 {1} · {2}', scheduledAt ? tr('生效时') : tr('当前'), purchase.cardId, purchase.currency) }}
          </div>
          <!-- Cards Form -->
          <template v-if="tab === 'cards'">
            <div class="form-grid">
              <div class="field"><label>{{ tr('价目卡 ID') }}</label>
                <HistoryFilter v-model="cardForm.id" :items="knownCards" :label="tr('价目卡 ID')" required :placeholder="tr('例如：chat-list')" />
              </div>
              <div class="field"><label>{{ tr('生效时间（留空立即生效）') }}</label><input v-model="cardForm.effectiveAt" class="input" type="datetime-local" /></div>
              <div class="field"><label>{{ tr('币种 (ISO 3字母)') }}</label><input v-model="cardForm.currency" class="input mono" maxlength="3" required /></div>
              <div class="field"><label>{{ tr('价目倍率 (multiplier，十进制原文)') }}</label><input v-model="cardForm.multiplier" class="input num" type="text" inputmode="decimal" required placeholder="1" /></div>
            </div>
            <div class="sub-box">
              <div class="sub-box-title">{{ tr('文本单价（每百万 Token）') }}</div>
              <div class="sub">{{ tr('留空表示不适用，-1 表示未配置，0 表示免费。') }}</div>
              <div class="form-grid">
                <div class="field"><label>{{ tr('缓存命中输入 (cacheHit)') }}</label><input v-model="cardForm.cacheHit" class="input num" type="text" inputmode="decimal" :placeholder="tr('如 0.500000')" /></div>
                <div class="field"><label>{{ tr('未命中输入 (cacheMiss)') }}</label><input v-model="cardForm.cacheMiss" class="input num" type="text" inputmode="decimal" :placeholder="tr('如 2.000000')" /></div>
                <div class="field"><label>{{ tr('缓存写入 5m (cacheWrite)') }}</label><input v-model="cardForm.cacheWrite" class="input num" type="text" inputmode="decimal" :placeholder="tr('可选')" /></div>
                <div class="field"><label>{{ tr('缓存写入 1h (cacheWrite1h)') }}</label><input v-model="cardForm.cacheWrite1h" class="input num" type="text" inputmode="decimal" :placeholder="tr('可选')" /></div>
                <div class="field"><label>{{ tr('输出生成 (output)') }}</label><input v-model="cardForm.output" class="input num" type="text" inputmode="decimal" :placeholder="tr('如 8.000000')" /></div>
              </div>
            </div>
            <div class="sub-box">
              <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
                <div class="sub-box-title" style="margin: 0">{{ tr('多模态单价') }}</div>
                <button class="btn btn-sm" type="button" @click="cardForm.nativeRows.push({ key: '', value: '' })">
                  <Plus :size="13" :stroke-width="2" />
                  <span>{{ tr('添加费率项') }}</span>
                </button>
              </div>
              <div class="sub">{{ tr('按上游计量单位设置单价，对应 rates.native。') }}</div>
              <div v-for="(nr, idx) in cardForm.nativeRows" :key="idx" class="inline-pair">
                <input v-model="nr.key" class="input mono" :placeholder="tr('如 imageOutput / videoSecond720p / audioInput / audioOutput')" />
                <input v-model="nr.value" class="input num" type="text" inputmode="decimal" :placeholder="tr('十进制单价原文')" />
                <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('移除')" @click="cardForm.nativeRows.splice(idx, 1)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </div>
              <div v-if="!cardForm.nativeRows.length" class="hint">{{ tr('适用于图片张数、视频秒数、实时语音 token 或搜索次数，按后端原生 camelCase 键名录入。') }}</div>
            </div>
          </template>

          <!-- Endpoints Form -->
          <template v-else-if="tab === 'endpoints'">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('接入点') }}</label>
                <HistoryFilter v-model="endpointForm.id" :load-page="canReadCatalog ? endpointPage : undefined" :label="tr('接入点')" required />
              </div>
              <div class="field">
                <label>{{ tr('用途 (purpose)') }}</label>
                <select v-model="endpointForm.purpose" class="select">
                  <option value="PURCHASE">{{ tr('采购成本 (PURCHASE)') }}</option>
                  <option value="SALE">{{ tr('渠道对客 (SALE)') }}</option>
                </select>
              </div>
              <div class="field">
                <label>{{ tr('计价模式') }}</label>
                <select v-model="endpointForm.mode" class="select">
                  <option value="CARD">{{ tr('引用价目卡 (CARD)') }}</option>
                  <option value="COST_PLUS" :disabled="endpointForm.purpose !== 'SALE'">{{ tr('采购加成 (COST_PLUS，仅对客)') }}</option>
                </select>
              </div>
              <div class="field"><label>{{ tr('生效时间（留空立即生效）') }}</label><input v-model="endpointForm.effectiveAt" class="input" type="datetime-local" /></div>
              <template v-if="endpointForm.purpose === 'SALE' && endpointForm.mode === 'COST_PLUS'">
                <div class="field"><label>{{ tr('结算币种') }}</label><input v-model="endpointForm.currency" class="input mono" maxlength="3" required /></div>
                <div class="field"><label>{{ tr('采购加成倍率（十进制原文）') }}</label><input v-model="endpointForm.multiplier" class="input num" type="text" inputmode="decimal" required placeholder="1.25" /></div>
              </template>
              <div v-else class="field" style="grid-column: 1 / -1">
                <label>{{ tr('引用价目卡 ID') }}</label>
                <HistoryFilter v-model="endpointForm.cardId" :items="knownCards" :label="tr('引用价目卡 ID')" required :placeholder="tr('例如：chat-buy')" />
              </div>
            </div>
          </template>

          <!-- Model Policy Form -->
          <template v-else-if="tab === 'models'">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('公开模型') }}</label>
                <HistoryFilter v-model="modelForm.id" :load-page="canReadCatalog ? publicationPage : undefined" :label="tr('公开模型')" required />
              </div>
              <div class="field"><label>{{ tr('生效时间（留空立即生效）') }}</label><input v-model="modelForm.effectiveAt" class="input" type="datetime-local" /></div>
              <div class="field">
                <label>{{ tr('游客报价模式') }}</label>
                <select v-model="modelForm.guestMode" class="select">
                  <option value="NONE">{{ tr('NONE（隐藏游客报价，提示登录查看）') }}</option>
                  <option value="FIXED_LIST">{{ tr('FIXED_LIST（按固定价目卡直接展示单价）') }}</option>
                  <option value="ENDPOINT_LIST">{{ tr('ENDPOINT_LIST（按发布口径 MIN 起 / AVG 均价 / MAX 汇总渠道价）') }}</option>
                </select>
                <span class="hint">
                  <template v-if="modelForm.guestMode === 'ENDPOINT_LIST'">
                    {{ tr('游客看到的价格取决于「模型与渠道 → 公开模型发布」中的 guestPriceMode 设置，可展示起价 (MIN)、平均价 (AVG) 或最高价 (MAX)。') }}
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
                <select v-model="modelForm.undeliveredPolicy" class="select">
                  <option value="WAIVE">{{ tr('WAIVE（免收）') }}</option>
                  <option value="REVIEW">{{ tr('REVIEW（人工复核）') }}</option>
                </select>
              </div>
              <div v-if="modelForm.guestMode === 'FIXED_LIST'" class="field" style="grid-column: 1 / -1">
                <label>{{ tr('游客价目卡 ID') }}</label>
                <HistoryFilter v-model="modelForm.guestCardId" :items="knownCards" :label="tr('游客价目卡 ID')" required />
              </div>
            </div>

            <div class="sub-box">
              <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
                <div class="sub-box-title" style="margin: 0">{{ tr('客户组与合同标签定价') }}</div>
                <button class="btn btn-sm" type="button" @click="modelForm.rules.push({ id: `rule-${modelForm.rules.length + 1}`, selectorType: 'group', groupId: '', tag: '', mode: 'FIXED_LIST', cardId: '' })">
                  <Plus :size="13" :stroke-width="2" />
                  <span>{{ tr('添加规则') }}</span>
                </button>
              </div>
              <div class="sub">{{ tr('按从上到下的顺序采用第一条匹配规则。') }}</div>
              <div v-for="(r, idx) in modelForm.rules" :key="idx" class="rule-builder-row">
                <input v-model="r.id" class="input mono" :placeholder="tr('规则ID')" required />
                <select v-model="r.selectorType" class="select">
                  <option value="group">{{ tr('按客户组') }}</option>
                  <option value="tag">{{ tr('按合同标签') }}</option>
                  <option value="default">{{ tr('兜底默认') }}</option>
                </select>
                <HistoryFilter v-if="r.selectorType === 'group'" v-model="r.groupId" :items="knownGroups" :label="tr('客户组 ID')" required />
                <input v-else-if="r.selectorType === 'tag'" v-model="r.tag" class="input mono" placeholder="contractTag" />
                <input v-else class="input" :value="tr('全部团队')" disabled />
                <select v-model="r.mode" class="select">
                  <option value="FIXED_LIST">FIXED_LIST</option>
                  <option value="ENDPOINT_LIST">ENDPOINT_LIST</option>
                  <option value="CONTRACT_NET">CONTRACT_NET</option>
                </select>
                <HistoryFilter v-model="r.cardId" :items="knownCards" :label="tr('价目卡 ID')" :disabled="r.mode === 'ENDPOINT_LIST'"
                  :required="r.mode !== 'ENDPOINT_LIST'" :placeholder="r.mode === 'ENDPOINT_LIST' ? tr('随交付渠道') : tr('价目卡 ID')" />
                <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('删除')" @click="modelForm.rules.splice(idx, 1)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </div>
            </div>
          </template>

          <!-- Group Discount Form -->
          <template v-else-if="tab === 'groups'">
            <div class="form-grid">
              <div class="field"><label>{{ tr('客户组 ID') }}</label>
                <HistoryFilter v-model="groupForm.id" :items="knownGroups" :label="tr('客户组 ID')" required :placeholder="tr('例如：enterprise-vip')" />
              </div>
              <div class="field"><label>{{ tr('实付折扣系数（0–1，十进制原文，2 折填 0.20）') }}</label><input v-model="groupForm.discount" class="input num" type="text" inputmode="decimal" required /></div>
              <div class="field" style="grid-column: 1 / -1"><label>{{ tr('生效时间（留空立即生效）') }}</label><input v-model="groupForm.effectiveAt" class="input" type="datetime-local" /></div>
            </div>
          </template>

          <!-- Team Terms Form -->
          <template v-else-if="tab === 'teams'">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('目标团队') }}</label>
                <HistoryFilter v-model="teamForm.id" :load-page="canReadTeams ? teamPage : undefined"
                  :label="tr('目标团队')" required @select="rememberTeam" />
                <span v-if="!canReadTeams" class="hint">{{ tr('搜索团队需要账号管理权限，可填写已知团队 ID。') }}</span>
                <span v-else-if="teamForm.id && teamName(teamForm.id) !== teamForm.id" class="hint">{{ teamName(teamForm.id) }}</span>
              </div>
              <div class="field">
                <label>{{ tr('绑定客户组 ID（留空解除）') }}</label>
                <HistoryFilter v-model="teamForm.groupId" :items="knownGroups" :label="tr('客户组 ID')" :placeholder="tr('例如：growth-tier')" />
              </div>
              <div class="field"><label>{{ tr('合同标签（逗号分隔）') }}</label><input v-model="teamForm.tagsText" class="input mono" placeholder="standard-sla, batch-enabled" /></div>
              <div class="field"><label>{{ tr('生效时间（留空立即生效）') }}</label><input v-model="teamForm.effectiveAt" class="input" type="datetime-local" /></div>
            </div>
          </template>

          <!-- Prepaid Media Limit Form -->
          <template v-else>
            <div class="form-grid">
              <div class="field"><label>{{ tr('规则 ID') }}</label><input v-model="mediaForm.id" class="input mono" required :placeholder="tr('例如：wan-video-cap')" /></div>
              <div class="field"><label>{{ tr('币种 (ISO 3字母)') }}</label><input v-model="mediaForm.currency" class="input mono" maxlength="3" required /></div>
              <div class="field">
                <label>{{ tr('公开模型') }}</label>
                <HistoryFilter v-model="mediaForm.publicModel" :load-page="canReadCatalog ? publicationPage : undefined"
                  :label="tr('公开模型')" :placeholder="tr('例如 wan2.1-t2v')" />
              </div>
              <div class="field">
                <label>{{ tr('接入点') }}</label>
                <HistoryFilter v-model="mediaForm.endpointId" :load-page="canReadCatalog ? endpointPage : undefined"
                  :label="tr('接入点')" :placeholder="tr('留空表示按公开模型兜底')" />
              </div>
              <div class="field"><label>{{ tr('协议 (protocol，可选)') }}</label><input v-model="mediaForm.protocol" class="input mono" :placeholder="tr('例如 dashscope-video / ark-video')" /></div>
              <div class="field"><label>{{ tr('单次最大预扣金额（十进制原文）') }}</label><input v-model="mediaForm.maxChargePerRequest" class="input num" type="text" inputmode="decimal" required :placeholder="tr('例如 18.50')" /></div>
            </div>
          </template>

          <p v-if="publishError" class="alert alert-danger" style="margin: 0">{{ publishError }}</p>
        </div>

        <div class="modal-footer">
          <button class="btn" type="button" @click="publishDialog?.close()">{{ tr('取消') }}</button>
          <button class="btn btn-primary" type="submit" :disabled="publishing">{{ publishing ? tr('正在保存…') : tab === 'prepaidMedia' ? tr('保存规则') : tr('发布新版本') }}</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.pricing-actions { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; max-width: 100%; }
.pricing-actions .history-filter { flex: 1 1 220px; }
.cost-note { margin: 6px 0 0; overflow-wrap: anywhere; white-space: normal; }
td .cost-note { min-width: 190px; max-width: 320px; }
.rate-pills { display: flex; flex-wrap: wrap; gap: 5px; }
.rate-chip {
  display: inline-flex;
  align-items: center;
  padding: 2.5px 8px;
  border-radius: 6px;
  background: var(--surface-subtle);
  border: 1px solid var(--border);
  font-size: 12px;
  color: var(--text-secondary);
}
.rate-chip-strong {
  background: var(--accent-soft);
  border-color: transparent;
  color: var(--accent-soft-text);
  font-weight: 500;
}
.sub-box {
  padding: 14px;
  border-radius: 10px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
.sub-box-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-secondary);
  margin-bottom: 10px;
}
.inline-pair {
  display: grid;
  grid-template-columns: 1.5fr 1fr auto;
  gap: 8px;
  margin-bottom: 8px;
}
.rule-builder-row {
  display: grid;
  grid-template-columns: minmax(0, .8fr) minmax(0, 1fr) minmax(0, 1.2fr) minmax(0, 1.2fr) minmax(0, 1.2fr) auto;
  gap: 6px;
  margin-bottom: 8px;
}
@media (max-width: 780px) {
  .inline-pair, .rule-builder-row { grid-template-columns: 1fr; }
}
.sync-form-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px 12px;
}
.sync-form-grid .source-url { grid-column: span 2; }
.sync-target-adder {
  display: grid;
  grid-template-columns: 1fr 1.2fr 1.2fr auto;
  gap: 8px;
}
.sync-target-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}
.sync-target-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.chip-rm-btn {
  border: 0;
  background: transparent;
  color: inherit;
  cursor: pointer;
  font-size: 13px;
  line-height: 1;
  padding: 0 2px;
}
.sync-table th,
.sync-table td {
  padding: 9px 10px;
}
.sync-diff-list {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}
.sync-diff-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2.5px 7px;
  border-radius: 6px;
  background: var(--surface-subtle);
  border: 1px solid var(--border);
  font-size: 11.5px;
}
.diff-lbl { color: var(--text-muted); }
.diff-old { color: var(--text-muted); text-decoration: line-through; }
.diff-sep { color: var(--text-muted); }
.diff-up { color: #b45309; font-weight: 700; }
.diff-down { color: var(--ok); font-weight: 700; }
.diff-add { color: var(--accent); font-weight: 700; }
.diff-same { color: var(--text-muted); }
@media (max-width: 1150px) {
  .sync-form-grid,
  .sync-target-adder {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 600px) {
  .sync-form-grid,
  .sync-target-adder {
    grid-template-columns: minmax(0, 1fr);
  }
  .sync-form-grid .source-url { grid-column: auto; }
}
</style>
