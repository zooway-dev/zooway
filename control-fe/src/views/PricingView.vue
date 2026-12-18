<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ArrowRightLeft, CheckCircle2, Pencil, Plus, RefreshCw, Search, Trash2, X } from 'lucide-vue-next'
import PaginationBar from '../components/PaginationBar.vue'
import PricingPreview from '../components/PricingPreview.vue'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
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
const missingCost = '成本未知（可能导致零价出售）'
const uncheckedCost = '未能核实采购价卡，请检查成本后再发布。'

// Lookup lists for dropdowns
const knownEndpoints = ref([])
const knownPublications = ref([])
const knownTeams = ref([])
const knownCards = ref([])
const knownGroups = ref([])

const canPricing = computed(() => hasPerm('pricing'))
const tabs = computed(() => {
  const list = [
    { id: 'cards', label: '价目卡 (Cards)' },
    { id: 'endpoints', label: 'Endpoint 采购/对客价' },
    { id: 'models', label: '模型发布报价策略' },
    { id: 'groups', label: '客户组折扣' },
    { id: 'teams', label: '团队合同条款' },
    { id: 'prepaidMedia', label: '媒体预扣上界' },
  ]
  if (canPricing.value) list.push({ id: 'sync', label: '上游盯价同步' })
  return list
})

// Upstream Pricing Sync state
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
  { key: 'cacheMiss', label: '输入(未命中)' },
  { key: 'output', label: '输出' },
  { key: 'cacheHit', label: '缓存命中' },
  { key: 'cacheWrite', label: '缓存写5m' },
  { key: 'cacheWrite1h', label: '缓存写1h' },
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
    syncError.value = '添加目标映射需同时填写上游 modelId 与本地目标价卡 ID'
    return
  }
  if (syncForm.targets.some(t => t.cardId === cardId)) {
    syncError.value = `目标价卡 ${cardId} 已在映射列表中`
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
    emit('toast', `价卡 ${cid} 已加入目标列表`, 'info')
    return
  }
  syncForm.targets.push({ provider: row.provider || '', modelId: row.modelId, cardId: cid })
  emit('toast', `已加入映射：${row.modelId} → ${cid}，点击「拉取并预览 Diff」生成对比`)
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
    emit('toast', '当前预览页暂无新的推荐绑定可添加', 'info')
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
    syncError.value = e.message || '上游盯价预览失败'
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
    emit('toast', `已原子发布 ${Object.keys(syncPublishedVersions.value).length} 张价卡新版本`)
    await loadLookups()
  } catch (e) {
    syncError.value = e.status === 409
      ? `版本冲突 (409)：${e.message || '目标价卡已被更新，请重新预览后再确认发布。'}`
      : (e.message || '批量发布价卡失败')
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
  if (!isValidDecimalText(s)) throw new Error(`${fieldLabel} 必须是合法十进制数值字符串`)
  return s
}

function requiredDecString(raw, fieldLabel) {
  const s = String(raw ?? '').trim()
  if (!s || !isValidDecimalText(s)) throw new Error(`${fieldLabel} 必须是合法十进制数值字符串`)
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

async function loadLookups() {
  const [eps, pubs, tms, cds, grps] = await Promise.all([
    controlApi.listCatalog('endpoints').catch(() => []),
    controlApi.listCatalog('publications').catch(() => []),
    controlApi.listTeams().catch(() => []),
    controlApi.listPricingHistory('cards').catch(() => []),
    controlApi.listPricingHistory('groups').catch(() => []),
  ])
  knownEndpoints.value = eps || []
  knownPublications.value = pubs || []
  knownTeams.value = tms || []
  knownCards.value = Array.from(new Set((cds || []).map(c => c.id ?? c.card_id ?? c.cardId).filter(Boolean)))
  knownGroups.value = Array.from(new Set((grps || []).map(g => g.id ?? g.group_id ?? g.groupId).filter(Boolean)))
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
  if (n >= 1) return `原价 (${rawStr})`
  const fold = (n * 10).toFixed(2)
  const clean = fold.endsWith('0') ? fold.slice(0, -1) : fold
  const finalText = clean.endsWith('.0') ? clean.slice(0, -2) : clean
  return `${finalText} 折 (${rawStr})`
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
  if (cost?.priceSource === 'DEFAULT_ZERO') return `${missingCost}。请先补充采购价卡。`
  if (cost?.priceSource !== 'CARD') return uncheckedCost
  if (cost.currency !== currency) return `采购价卡以 ${cost.currency} 计价，与 ${currency} 不符，无法生成同币种报价。`
  return ''
}

function channelWarning(model, costs) {
  if (!model) return ''
  if (!costs) return uncheckedCost
  const unknown = costs.filter(row => row.publicModels.includes(model) && row.priceSource === 'DEFAULT_ZERO')
  if (!unknown.length) return ''
  const missing = unknown.map(row => row.endpointId).join('、')
  const atRisk = unknown.filter(row => row.saleMode === 'COST_PLUS').map(row => row.endpointId)
  const impact = atRisk.length ? `其中 ${atRisk.join('、')} 使用采购加成。` : '这些接入点当前未使用采购加成。'
  return `${missingCost}。接入点 ${missing} 缺采购价卡。${impact}`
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
    endpointForm.id = seedRow?.endpointId || knownEndpoints.value[0]?.id || ''
    endpointForm.purpose = seedRow?.purpose || 'PURCHASE'
    endpointForm.effectiveAt = ''
    endpointForm.mode = seedRow?.mode || 'CARD'
    endpointForm.cardId = seedRow?.cardId || knownCards.value[0] || ''
    endpointForm.currency = seedRow?.currency || 'CNY'
    endpointForm.multiplier = seedRow?.multiplier != null ? String(seedRow.multiplier) : '1'
  } else if (tab.value === 'models') {
    modelForm.id = seedRow?.publicModel || knownPublications.value[0]?.publicModel || ''
    modelForm.effectiveAt = ''
    modelForm.guestMode = seedRow?.guestMode || 'FIXED_LIST'
    modelForm.guestCardId = seedRow?.guestCardId || knownCards.value[0] || ''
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
    teamForm.id = seedRow?.teamId || knownTeams.value[0]?.id || ''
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
  if (!window.confirm(`确认删除媒体预扣上界「${row.id}」？`)) return
  try {
    await controlApi.deletePrepaidMediaLimit(row.id)
    await loadMediaLimits()
    emit('toast', `已删除 ${row.id}`)
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function submitPublish() {
  if (publishing.value) return
  publishing.value = true
  publishError.value = ''
  try {
    if (tab.value === 'cards') {
      if (!cardForm.id.trim()) throw new Error('请填写价目卡 ID')
      const native = {}
      for (const item of cardForm.nativeRows) {
        const k = item.key.trim()
        const v = String(item.value ?? '').trim()
        if (k && v !== '') {
          native[k] = requiredDecString(v, `原生费率 ${k}`)
        }
      }
      await controlApi.publishPricing('cards', { id: cardForm.id.trim() }, {
        effectiveAt: isoOrNull(cardForm.effectiveAt),
        currency: cardForm.currency.trim().toUpperCase(),
        multiplier: requiredDecString(cardForm.multiplier || '1', '价目倍率'),
        rates: {
          cacheHit: decStringOrNull(cardForm.cacheHit, '缓存命中单价'),
          cacheMiss: decStringOrNull(cardForm.cacheMiss, '未命中单价'),
          cacheWrite: decStringOrNull(cardForm.cacheWrite, '缓存写入 5m 单价'),
          cacheWrite1h: decStringOrNull(cardForm.cacheWrite1h, '缓存写入 1h 单价'),
          output: decStringOrNull(cardForm.output, '输出生成单价'),
          native,
        },
      })
    } else if (tab.value === 'endpoints') {
      if (!endpointForm.id.trim()) throw new Error('请选择或填写 Endpoint ID')
      const isCostPlus = editingCostPlus.value
      const params = { id: endpointForm.id.trim(), purpose: endpointForm.purpose }
      const payload = {
        effectiveAt: isoOrNull(endpointForm.effectiveAt),
        mode: isCostPlus ? 'COST_PLUS' : 'CARD',
        cardId: isCostPlus ? null : endpointForm.cardId.trim(),
        currency: isCostPlus ? endpointForm.currency.trim().toUpperCase() : null,
        multiplier: isCostPlus ? requiredDecString(endpointForm.multiplier || '1', '采购加成倍率') : '1',
      }
      if (isCostPlus) {
        const costs = await controlApi.getEndpointCosts(payload.effectiveAt, params.id).catch(() => null)
        const warning = costWarning(costs?.find(row => row.endpointId === params.id), payload.currency)
        if (warning && !window.confirm(`${params.id} · ${warning}\n仍要发布 ${payload.currency} 采购加成价（×${payload.multiplier}）吗？`)) return
      }
      await controlApi.publishPricing('endpoints', params, payload)
    } else if (tab.value === 'models') {
      if (!modelForm.id.trim()) throw new Error('请选择公开模型')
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
      if (!groupForm.id.trim()) throw new Error('请填写客户组 ID')
      await controlApi.publishPricing('groups', { id: groupForm.id.trim() }, {
        effectiveAt: isoOrNull(groupForm.effectiveAt),
        discount: requiredDecString(groupForm.discount, '实付折扣系数'),
      })
    } else if (tab.value === 'teams') {
      if (!teamForm.id.trim()) throw new Error('请选择团队')
      const tags = teamForm.tagsText.split(',').map(s => s.trim()).filter(Boolean)
      await controlApi.publishPricing('teams', { id: teamForm.id.trim() }, {
        effectiveAt: isoOrNull(teamForm.effectiveAt),
        groupId: teamForm.groupId.trim() || null,
        tags,
      })
    } else {
      const id = mediaForm.id.trim()
      if (!id) throw new Error('请填写规则 ID')
      await controlApi.savePrepaidMediaLimit(id, {
        publicModel: mediaForm.publicModel.trim() || null,
        endpointId: mediaForm.endpointId.trim() || null,
        protocol: mediaForm.protocol.trim() || null,
        currency: mediaForm.currency.trim().toUpperCase(),
        maxChargePerRequest: requiredDecString(mediaForm.maxChargePerRequest, '单次最大预扣金额'),
      })
    }
    publishDialog.value?.close()
    await Promise.all([load(), loadLookups()])
    emit('toast', tab.value === 'prepaidMedia' ? '媒体预扣上界已保存' : '新定价版本已发布（不回溯已发生的旧事件）')
  } catch (e) {
    publishError.value = e.message
  } finally {
    publishing.value = false
  }
}

onMounted(async () => {
  await Promise.all([loadLookups(), load()])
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
        <h1>价目与定价策略</h1>
        <p>按生效时间版本化维护价目卡、渠道采购/对客价、模型报价策略、客户组折扣、团队合同条款及预付媒体单次冻结上界（所有金融十进制原文保真）。</p>
      </div>
      <div v-if="tab !== 'sync'" style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center; flex-shrink: 0">
        <PricingPreview :teams="knownTeams" :models="knownPublications.map(item => item.publicModel)"
                        :initial-team-id="tab === 'teams' && appliedId || initialFilter.teamId"
                        :initial-model="tab === 'models' && appliedId || initialFilter.model" />
        <div class="search-field">
          <Search :size="14" :stroke-width="1.8" class="search-icon" />
          <input v-model="filterId" class="input mono search-input" style="width: 220px" placeholder="按目标 ID 过滤…" @keydown.enter="applyFilter" />
        </div>
        <button class="btn" type="button" @click="applyFilter" :disabled="loading || mediaLoading">
          <Search :size="14" :stroke-width="1.8" />
          <span>查询</span>
        </button>
        <button class="btn btn-primary" type="button" @click="openPublish()">
          <Plus :size="15" :stroke-width="2" />
          <span>{{ tab === 'prepaidMedia' ? '新增预扣上界' : '发布新版本' }}</span>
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
              <span>上游价卡盯价与 Diff 预览</span>
            </h2>
            <div class="sub">拉取 OpenRouter / models.dev / One-API 报价并与本地价卡逐字段比对；确认后在同一事务发布不可变新版本，原有原生媒体价与未覆盖缓存写价自动保留。</div>
          </div>
          <button class="btn btn-primary btn-sm" type="submit" :disabled="syncLoading">
            <RefreshCw :size="13" :class="{ spin: syncLoading }" />
            <span>{{ syncLoading ? '拉取比对中…' : '拉取并预览 Diff' }}</span>
          </button>
        </div>
        <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
          <div class="sync-form-grid">
            <div class="field">
              <label>上游数据源 (source)</label>
              <select v-model="syncForm.source" class="select">
                <option value="openrouter">openrouter · OpenRouter /api/v1/models</option>
                <option value="models_dev">models_dev · models.dev /api.json</option>
                <option value="oneapi">oneapi · New API 兼容 /api/pricing</option>
              </select>
            </div>
            <div class="field" style="grid-column: span 2">
              <label>数据源 URL ({{ syncForm.source === 'oneapi' ? '必填，完整 /api/pricing 地址' : '可选，留空走官方地址' }})</label>
              <input
                v-model="syncForm.sourceUrl"
                class="input mono"
                :required="syncForm.source === 'oneapi'"
                :placeholder="syncForm.source === 'oneapi' ? 'https://relay.example.com/api/pricing' : '留空使用默认官方源地址'"
              />
            </div>
            <div class="field">
              <label>用途推荐 (purpose)</label>
              <select v-model="syncForm.purpose" class="select">
                <option value="">全部用途</option>
                <option value="PURCHASE">采购成本 (PURCHASE)</option>
                <option value="SALE">对客价卡 (SALE)</option>
              </select>
            </div>
            <div class="field">
              <label>目标币种 (可选 3 位)</label>
              <input v-model="syncForm.currency" class="input mono" maxlength="3" placeholder="留空随卡或 USD" />
            </div>
            <div class="field">
              <label>USD 汇率 (fxRate)</label>
              <input v-model="syncForm.fxRate" class="input num" type="text" inputmode="decimal" placeholder="外币必填，如 7.25" />
            </div>
            <div class="field">
              <label>覆盖倍率 (可选)</label>
              <input v-model="syncForm.multiplier" class="input num" type="text" inputmode="decimal" placeholder="留空沿用原卡倍率" />
            </div>
            <div class="field">
              <label>每页条数 (浏览模式)</label>
              <select v-model.number="syncForm.size" class="select">
                <option :value="20">20 / 页</option>
                <option :value="50">50 / 页</option>
                <option :value="100">100 / 页</option>
                <option :value="200">200 / 页</option>
              </select>
            </div>
          </div>

          <!-- Target Card Mapping Builder -->
          <div class="sub-box">
            <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; margin-bottom: 8px">
              <div class="sub-box-title" style="margin: 0">
                目标价卡映射（targets，{{ syncForm.targets.length }} 条；留空则分页浏览全量上游并给出推荐绑定）
              </div>
              <div style="display: flex; gap: 6px; flex-wrap: wrap">
                <button v-if="syncHasCandidateBindings" type="button" class="btn btn-sm btn-soft" :disabled="syncLoading" @click="bindRecommendedAndPreview">
                  按本页推荐绑定生成 Diff
                </button>
                <button v-if="syncForm.targets.length" type="button" class="btn btn-sm" @click="syncForm.targets = []">
                  清空映射（切回浏览）
                </button>
              </div>
            </div>
            <div class="sync-target-adder">
              <input v-model="syncTargetDraft.provider" class="input mono" :placeholder="syncForm.source === 'models_dev' ? 'provider（models_dev 必填）' : 'provider（可选）'" />
              <input v-model="syncTargetDraft.modelId" class="input mono" placeholder="上游 modelId（如 chat / deepseek-chat）" />
              <input v-model="syncTargetDraft.cardId" list="sync-card-list" class="input mono" placeholder="目标本地 cardId" />
              <datalist id="sync-card-list"><option v-for="c in knownCards" :key="c" :value="c" /></datalist>
              <button type="button" class="btn btn-sm" @click="addSyncTargetRow"><Plus :size="13" /> 添加映射</button>
            </div>
            <div v-if="syncForm.targets.length" class="sync-target-chips">
              <span v-for="(t, idx) in syncForm.targets" :key="`${t.cardId}-${idx}`" class="badge badge-brand mono sync-target-chip">
                <span>{{ t.provider ? `${t.provider}/` : '' }}{{ t.modelId }} → {{ t.cardId }}</span>
                <button type="button" class="chip-rm-btn" aria-label="移除映射" @click="removeSyncTarget(idx)">×</button>
              </span>
            </div>
          </div>

          <p v-if="syncError" class="alert alert-danger" style="margin: 0">{{ syncError }}</p>
        </div>
      </form>

      <div v-if="syncPublishedVersions" class="alert alert-ok" style="margin: 0">
        <strong><CheckCircle2 :size="14" style="vertical-align: -2px; margin-right: 4px" />已原子发布 {{ Object.keys(syncPublishedVersions).length }} 张价卡新版本：</strong>
        <span v-for="(stamp, cid) in syncPublishedVersions" :key="cid" class="badge badge-brand mono" style="margin-left: 6px">
          {{ cid }} · {{ String(stamp.versionId || '').slice(-8) }} ({{ fmtTime(stamp.effectiveAt) }})
        </span>
      </div>

      <div v-if="syncPreview" class="card">
        <div class="card-header" style="flex-wrap: wrap; gap: 10px">
          <div>
            <h2>
              差异预览结果
              <span class="badge" style="margin-left: 6px">{{ syncPreview.source }}</span>
              <span class="badge badge-info" style="margin-left: 4px">共 {{ syncPreview.total }} 条 · 单位：每百万 Tokens</span>
            </h2>
            <div class="sub">仅包含有效 <code class="mono">applyItem</code>（已绑定目标价卡且无人工核查阻断）的行允许勾选发布。</div>
          </div>
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <input v-model="syncEffectiveAt" class="input" type="datetime-local" style="width: auto; height: 32px; font-size: 12px" title="生效时间（留空立即生效）" />
            <button
              type="button"
              class="btn btn-primary btn-sm"
              :disabled="!syncSelectedKeys.length || syncApplying"
              @click="submitPriceSyncApply"
            >
              <CheckCircle2 :size="13" />
              <span>{{ syncApplying ? '发布中…' : `确认发布所选 (${syncSelectedKeys.length})` }}</span>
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
                    aria-label="全选可发布价卡"
                    :disabled="!syncApplicableKeys.length"
                    :checked="syncAllSelected"
                    @change="toggleSyncSelectAll($event.target.checked)"
                  />
                </th>
                <th>上游模型 / 目标价卡</th>
                <th>变化类型</th>
                <th>现行价 → 换算新价（每 1M Tokens）</th>
                <th>核查说明 / 推荐绑定</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in syncRows" :key="priceSyncRowKey(row)">
                <td style="text-align: center">
                  <input
                    type="checkbox"
                    :disabled="!row.applyItem"
                    :checked="syncSelectedKeys.includes(priceSyncRowKey(row))"
                    :title="row.applyItem ? '勾选加入批量发布' : '未绑定目标价卡或需人工核查，不可直接发布'"
                    @change="toggleSyncRow(row, $event.target.checked)"
                  />
                </td>
                <td>
                  <div class="mono" style="font-weight: 600; word-break: break-word">
                    <span v-if="row.provider" style="color: var(--text-muted)">{{ row.provider }}/</span>{{ row.modelId }}
                  </div>
                  <div style="display: flex; align-items: center; gap: 4px; flex-wrap: wrap; margin-top: 3px">
                    <span v-if="row.cardId" class="badge badge-brand mono">{{ row.cardId }}</span>
                    <span v-else class="badge">未绑定目标卡</span>
                    <span class="badge mono">{{ row.currency }} ×{{ row.multiplier }}</span>
                  </div>
                </td>
                <td style="white-space: nowrap">
                  <span class="badge" :class="formatPriceChangeType(row.changeType).cls">
                    {{ formatPriceChangeType(row.changeType).label }}
                  </span>
                  <div v-if="row.nativeMultiplierChanged" class="badge badge-warn" style="margin-top: 4px">原生费项倍率变动</div>
                </td>
                <td>
                  <div v-if="rowDiffFields(row).length" class="sync-diff-list">
                    <div v-for="f in rowDiffFields(row)" :key="f.key" class="sync-diff-chip num">
                      <span class="diff-lbl">{{ f.label }}</span>
                      <span v-if="row.current" class="mono diff-old">{{ row.current.rates?.[f.key] ?? '—' }}</span>
                      <span v-if="row.current" class="diff-sep">→</span>
                      <strong class="mono">{{ row.converted?.[f.key] ?? (row.upstream?.[f.key] ? `$${row.upstream[f.key]}` : '保留原值') }}</strong>
                      <span v-if="row.fieldChanges?.[f.key] && row.fieldChanges[f.key] !== 'unknown'" :class="fieldDiffArrow(row.fieldChanges[f.key]).cls">
                        {{ fieldDiffArrow(row.fieldChanges[f.key]).sym }}
                      </span>
                    </div>
                  </div>
                  <span v-else class="sub">无有效 token 单价</span>
                  <div v-if="row.current?.native && Object.keys(row.current.native).length" class="sub" style="margin-top: 4px">
                    自动保留原生费项：{{ Object.keys(row.current.native).map(formatNativeMetric).join(', ') }}
                  </div>
                </td>
                <td style="font-size: 12px; max-width: 280px">
                  <div v-if="row.reason" style="color: var(--danger); line-height: 1.45">{{ row.reason }}</div>
                  <div v-else-if="row.applyItem" class="sub mono">
                    可发布 · 基准版本 {{ String(row.applyItem.expectedVersionId || '').slice(-8) }}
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
                    <select class="select" style="height: 26px; font-size: 11.5px; max-width: 190px" @change="quickBindTarget(row, $event.target.value); $event.target.value = ''">
                      <option value="">手工选择绑定价卡…</option>
                      <option v-for="c in knownCards" :key="c" :value="c">{{ c }}</option>
                    </select>
                  </div>
                </td>
              </tr>
              <tr v-if="!syncRows.length && !syncLoading">
                <td colspan="5" class="empty-state">未返回任何上游报价项。</td>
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
              <th>价目卡 ID</th>
              <th>币种 / 倍率</th>
              <th>单价明细（文本 / 多模态）</th>
              <th>生效时间</th>
              <th style="text-align: right">操作</th>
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
                  <span v-if="row.cacheHit != null" class="rate-chip">命中 {{ formatPriceRate(row.cacheHit, row.currency) }}</span>
                  <span v-if="row.cacheMiss != null" class="rate-chip">未命中 {{ formatPriceRate(row.cacheMiss, row.currency) }}</span>
                  <span v-if="row.cacheWrite != null" class="rate-chip">写入 {{ formatPriceRate(row.cacheWrite, row.currency) }}</span>
                  <span v-if="row.cacheWrite1h != null" class="rate-chip">1h写入 {{ formatPriceRate(row.cacheWrite1h, row.currency) }}</span>
                  <span v-if="row.output != null" class="rate-chip rate-chip-strong">输出 {{ formatPriceRate(row.output, row.currency) }}</span>
                </div>
                <div v-if="native.length" class="rate-pills" :style="{ marginTop: showText ? '4px' : 0 }">
                  <span v-for="[k, val] in native" :key="k" :title="k" class="badge mono">
                    {{ formatNativeMetric(k) }}: {{ formatPriceRate(val, row.currency) }}
                  </span>
                </div>
                <span v-if="!showText && !native.length" style="color: var(--text-muted)">—</span>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" title="基于此版发布调价" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>调价</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="5" class="empty-state">暂无价目卡版本。</td></tr>
          </tbody>
        </table>

        <!-- 2. Endpoint Purchase / Sale -->
        <table v-else-if="tab === 'endpoints'" class="data-table">
          <thead>
            <tr>
              <th>Endpoint ID</th>
              <th>用途</th>
              <th>计价方式</th>
              <th>关联价目卡 / 采购加成</th>
              <th>生效时间</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, idx) in rows" :key="idx">
              <td class="mono" style="font-weight: 600">{{ row.endpointId }}</td>
              <td>
                <span class="badge" :class="row.purpose === 'PURCHASE' ? 'badge-info' : 'badge-brand'">
                  {{ row.purpose === 'PURCHASE' ? '采购成本 (PURCHASE)' : '渠道对客 (SALE)' }}
                </span>
              </td>
              <td>
                <span class="badge">{{ row.mode === 'COST_PLUS' ? '采购加成 (COST_PLUS)' : '引用价目卡 (CARD)' }}</span>
              </td>
              <td class="num">
                <template v-if="row.mode === 'COST_PLUS'">
                  <span>同币种 <strong class="mono">{{ row.currency }}</strong> 采购价 × <strong>{{ row.multiplier }}</strong></span>
                  <div v-if="rowCostWarning(row)" class="alert alert-warn cost-note">当前 · {{ rowCostWarning(row) }}</div>
                  <div v-else class="sub">当前采购价卡 {{ costByEndpoint.get(row.endpointId)?.cardId }}</div>
                </template>
                <template v-else>
                  <span class="mono" style="font-weight: 500">{{ row.cardId }}</span>
                </template>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td style="text-align: right">
                <button class="btn btn-sm" type="button" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>发布新版本</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="6" class="empty-state">暂无 Endpoint 定价记录。</td></tr>
          </tbody>
        </table>

        <!-- 3. Model Policies -->
        <table v-else-if="tab === 'models'" class="data-table">
          <thead>
            <tr>
              <th>公开模型</th>
              <th>游客展示口径</th>
              <th>未交付收费策略</th>
              <th>客户组 / 合同标签报价规则</th>
              <th>生效时间</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, idx) in rows" :key="idx">
              <td>
                <strong class="mono">{{ row.publicModel }}</strong>
                <div v-if="rowCostWarning(row)" class="alert alert-warn cost-note">当前 · {{ rowCostWarning(row) }}</div>
              </td>
              <td>
                <span class="badge">{{ row.guestMode }}</span>
                <span v-if="row.guestCardId" class="mono" style="margin-left: 6px; color: var(--text-secondary)">{{ row.guestCardId }}</span>
              </td>
              <td>
                <span class="badge" :class="row.undeliveredPolicy === 'REVIEW' ? 'badge-warn' : 'badge-ok'">
                  {{ row.undeliveredPolicy === 'REVIEW' ? '进入待核 (REVIEW)' : '免收 (WAIVE)' }}
                </span>
              </td>
              <td>
                <div v-if="parseRules(row.rules).length" class="rate-pills">
                  <span v-for="r in parseRules(row.rules)" :key="r.id || r.ruleId" class="rate-chip">
                    <strong>{{ r.id || r.ruleId }}</strong>
                    · {{ r.groupId ? `组:${r.groupId}` : r.tag ? `标:${r.tag}` : '默认' }}
                    → {{ r.mode }}<template v-if="r.cardId"> ({{ r.cardId }})</template>
                  </span>
                </div>
                <span v-else style="color: var(--text-muted)">无额外规则</span>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td style="text-align: right">
                <button class="btn btn-sm" type="button" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>编辑新版本</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="6" class="empty-state">暂无模型报价策略。</td></tr>
          </tbody>
        </table>

        <!-- 4. Customer Groups -->
        <table v-else-if="tab === 'groups'" class="data-table">
          <thead>
            <tr>
              <th>客户组 ID</th>
              <th>实付折扣</th>
              <th>生效时间</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, idx) in rows" :key="idx">
              <td class="mono" style="font-weight: 600">{{ row.groupId }}</td>
              <td class="num">
                <span class="badge badge-ok">{{ formatDiscountLabel(row.discount) }}</span>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td style="text-align: right">
                <button class="btn btn-sm" type="button" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>调整折扣</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="4" class="empty-state">暂无客户组折扣。</td></tr>
          </tbody>
        </table>

        <!-- 5. Team Terms -->
        <table v-else-if="tab === 'teams'" class="data-table">
          <thead>
            <tr>
              <th>团队</th>
              <th>所属客户组</th>
              <th>合同标签 (Tags)</th>
              <th>生效时间</th>
              <th style="text-align: right">操作</th>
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
                <span v-else style="color: var(--text-muted)">无</span>
              </td>
              <td>
                <span v-for="tg in row.tags || []" :key="tg" class="badge" style="margin-right: 4px">{{ tg }}</span>
                <span v-if="!(row.tags || []).length" style="color: var(--text-muted)">—</span>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(row.effectiveAt) }}</td>
              <td style="text-align: right">
                <button class="btn btn-sm" type="button" @click="openPublish(row)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>变更条款</span>
                </button>
              </td>
            </tr>
            <tr v-if="!rows.length && !loading"><td colspan="5" class="empty-state">暂无团队合同条款。</td></tr>
          </tbody>
        </table>

        <!-- 6. Prepaid Media Limits -->
        <table v-else class="data-table">
          <thead>
            <tr>
              <th>规则 ID</th>
              <th>公开模型 / Endpoint</th>
              <th>协议</th>
              <th>单次最大预扣金额</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="m in mediaLimits" :key="m.id">
              <td class="mono" style="font-weight: 600">{{ m.id }}</td>
              <td class="mono">{{ m.publicModel || '—' }} <span v-if="m.endpointId" style="color: var(--text-muted)">/ {{ m.endpointId }}</span></td>
              <td class="mono">{{ m.protocol || '全部' }}</td>
              <td class="num">
                <span class="badge badge-brand">{{ formatExactDecimal(m.maxChargePerRequest, m.currency || 'CNY') }}</span>
              </td>
              <td style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" style="margin-right: 5px" @click="openPublish(m)">
                  <Pencil :size="13" /> <span>编辑</span>
                </button>
                <button class="btn btn-sm btn-danger btn-icon" type="button" title="删除" @click="deleteMediaLimit(m)">
                  <Trash2 :size="13" />
                </button>
              </td>
            </tr>
            <tr v-if="!mediaLimits.length && !mediaLoading"><td colspan="5" class="empty-state">暂无媒体预扣上界配置。</td></tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-if="tab !== 'prepaidMedia'" v-model:page="page" v-model:page-size="pageSize" :total="total" />
    </div>

    <!-- Structured Publish Modal -->
    <dialog ref="publishDialog" class="modal modal-lg" @click.self="!publishing && publishDialog?.close()" @cancel="publishing && $event.preventDefault()">
      <form class="modal-inner" :inert="publishing" @submit.prevent="submitPublish">
        <div class="modal-header">
          <h3>{{ tab === 'prepaidMedia' ? '配置媒体预扣上界' : '发布新版本' }} · {{ tabs.find(t => t.id === tab)?.label }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="publishDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>

        <div class="modal-body">
          <div v-if="formWarning" role="alert" class="alert alert-warn cost-note">
            <strong>{{ scheduledAt ? '生效时' : '当前' }} · {{ formWarning }}</strong>
          </div>
          <div v-else-if="editingCostPlus && purchase" class="alert alert-info" role="status">
            {{ scheduledAt ? '生效时' : '当前' }}采购价卡 {{ purchase.cardId }} · {{ purchase.currency }}
          </div>
          <!-- Cards Form -->
          <template v-if="tab === 'cards'">
            <div class="form-grid">
              <div class="field"><label>价目卡 ID</label><input v-model="cardForm.id" class="input mono" required placeholder="例如：chat-list" /></div>
              <div class="field"><label>生效时间（留空立即生效）</label><input v-model="cardForm.effectiveAt" class="input" type="datetime-local" /></div>
              <div class="field"><label>币种 (ISO 3字母)</label><input v-model="cardForm.currency" class="input mono" maxlength="3" required /></div>
              <div class="field"><label>价目倍率 (multiplier，十进制原文)</label><input v-model="cardForm.multiplier" class="input num" type="text" inputmode="decimal" required placeholder="1" /></div>
            </div>
            <div class="sub-box">
              <div class="sub-box-title">文本分项单价（每百万 tokens，留空表示不适用，-1 表示未配置，0 表示免费）</div>
              <div class="form-grid">
                <div class="field"><label>缓存命中输入 (cacheHit)</label><input v-model="cardForm.cacheHit" class="input num" type="text" inputmode="decimal" placeholder="如 0.500000" /></div>
                <div class="field"><label>未命中输入 (cacheMiss)</label><input v-model="cardForm.cacheMiss" class="input num" type="text" inputmode="decimal" placeholder="如 2.000000" /></div>
                <div class="field"><label>缓存写入 5m (cacheWrite)</label><input v-model="cardForm.cacheWrite" class="input num" type="text" inputmode="decimal" placeholder="可选" /></div>
                <div class="field"><label>缓存写入 1h (cacheWrite1h)</label><input v-model="cardForm.cacheWrite1h" class="input num" type="text" inputmode="decimal" placeholder="可选" /></div>
                <div class="field"><label>输出生成 (output)</label><input v-model="cardForm.output" class="input num" type="text" inputmode="decimal" placeholder="如 8.000000" /></div>
              </div>
            </div>
            <div class="sub-box">
              <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
                <div class="sub-box-title" style="margin: 0">原生多模态单价 (rates.native)</div>
                <button class="btn btn-sm" type="button" @click="cardForm.nativeRows.push({ key: '', value: '' })">
                  <Plus :size="13" :stroke-width="2" />
                  <span>添加费率项</span>
                </button>
              </div>
              <div v-for="(nr, idx) in cardForm.nativeRows" :key="idx" class="inline-pair">
                <input v-model="nr.key" class="input mono" placeholder="如 imageOutput / videoSecond720p / audioInput / audioOutput" />
                <input v-model="nr.value" class="input num" type="text" inputmode="decimal" placeholder="十进制单价原文" />
                <button class="btn btn-sm btn-danger btn-icon" type="button" title="移除" @click="cardForm.nativeRows.splice(idx, 1)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </div>
              <div v-if="!cardForm.nativeRows.length" class="hint">适用于图片张数、视频秒数、实时语音 token 或搜索次数，按后端原生 camelCase 键名录入。</div>
            </div>
          </template>

          <!-- Endpoints Form -->
          <template v-else-if="tab === 'endpoints'">
            <div class="form-grid">
              <div class="field">
                <label>Endpoint ID</label>
                <input v-model="endpointForm.id" list="ep-list" class="input mono" required />
                <datalist id="ep-list"><option v-for="ep in knownEndpoints" :key="ep.id" :value="ep.id" /></datalist>
              </div>
              <div class="field">
                <label>用途 (purpose)</label>
                <select v-model="endpointForm.purpose" class="select">
                  <option value="PURCHASE">采购成本 (PURCHASE)</option>
                  <option value="SALE">渠道对客 (SALE)</option>
                </select>
              </div>
              <div class="field">
                <label>计价模式</label>
                <select v-model="endpointForm.mode" class="select">
                  <option value="CARD">引用价目卡 (CARD)</option>
                  <option value="COST_PLUS" :disabled="endpointForm.purpose !== 'SALE'">采购加成 (COST_PLUS，仅对客)</option>
                </select>
              </div>
              <div class="field"><label>生效时间（留空立即生效）</label><input v-model="endpointForm.effectiveAt" class="input" type="datetime-local" /></div>
              <template v-if="endpointForm.purpose === 'SALE' && endpointForm.mode === 'COST_PLUS'">
                <div class="field"><label>结算币种</label><input v-model="endpointForm.currency" class="input mono" maxlength="3" required /></div>
                <div class="field"><label>采购加成倍率（十进制原文）</label><input v-model="endpointForm.multiplier" class="input num" type="text" inputmode="decimal" required placeholder="1.25" /></div>
              </template>
              <div v-else class="field" style="grid-column: 1 / -1">
                <label>引用价目卡 ID</label>
                <input v-model="endpointForm.cardId" list="card-list" class="input mono" required placeholder="例如：chat-buy" />
                <datalist id="card-list"><option v-for="c in knownCards" :key="c" :value="c" /></datalist>
              </div>
            </div>
          </template>

          <!-- Model Policy Form -->
          <template v-else-if="tab === 'models'">
            <div class="form-grid">
              <div class="field">
                <label>公开模型 (publicModel)</label>
                <input v-model="modelForm.id" list="pub-list" class="input mono" required />
                <datalist id="pub-list"><option v-for="p in knownPublications" :key="p.publicModel" :value="p.publicModel" /></datalist>
              </div>
              <div class="field"><label>生效时间（留空立即生效）</label><input v-model="modelForm.effectiveAt" class="input" type="datetime-local" /></div>
              <div class="field">
                <label>游客报价模式</label>
                <select v-model="modelForm.guestMode" class="select">
                  <option value="NONE">NONE（隐藏游客报价，提示登录查看）</option>
                  <option value="FIXED_LIST">FIXED_LIST（按固定价目卡直接展示单价）</option>
                  <option value="ENDPOINT_LIST">ENDPOINT_LIST（按发布口径 MIN 起 / AVG 均价 / MAX 汇总渠道价）</option>
                </select>
                <span class="hint">
                  <template v-if="modelForm.guestMode === 'ENDPOINT_LIST'">
                    前台将按「模型目录 → 公开模型发布」中配置的 guestPriceMode 展示为「¥xx 起」(MIN)、「平均 ¥xx」(AVG) 或直接列最高价 (MAX)。
                  </template>
                  <template v-else-if="modelForm.guestMode === 'FIXED_LIST'">
                    前台游客目录将直接展示下方指定价目卡的单价，不受渠道价格波动影响。
                  </template>
                  <template v-else>
                    前台游客卡片将不显示价格，仅提示「登录后查看报价」。
                  </template>
                </span>
              </div>
              <div class="field">
                <label>未交付请求收费策略</label>
                <select v-model="modelForm.undeliveredPolicy" class="select">
                  <option value="WAIVE">WAIVE（免收）</option>
                  <option value="REVIEW">REVIEW（人工复核）</option>
                </select>
              </div>
              <div v-if="modelForm.guestMode === 'FIXED_LIST'" class="field" style="grid-column: 1 / -1">
                <label>游客价目卡 ID</label>
                <input v-model="modelForm.guestCardId" list="card-list-m" class="input mono" required />
                <datalist id="card-list-m"><option v-for="c in knownCards" :key="c" :value="c" /></datalist>
              </div>
            </div>

            <div class="sub-box">
              <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
                <div class="sub-box-title" style="margin: 0">客户组 / 合同标签定价规则（按顺序命中第一条）</div>
                <button class="btn btn-sm" type="button" @click="modelForm.rules.push({ id: `rule-${modelForm.rules.length + 1}`, selectorType: 'group', groupId: '', tag: '', mode: 'FIXED_LIST', cardId: '' })">
                  <Plus :size="13" :stroke-width="2" />
                  <span>添加规则</span>
                </button>
              </div>
              <div v-for="(r, idx) in modelForm.rules" :key="idx" class="rule-builder-row">
                <input v-model="r.id" class="input mono" placeholder="规则ID" required />
                <select v-model="r.selectorType" class="select">
                  <option value="group">按客户组</option>
                  <option value="tag">按合同标签</option>
                  <option value="default">兜底默认</option>
                </select>
                <input v-if="r.selectorType === 'group'" v-model="r.groupId" class="input mono" placeholder="groupId" />
                <input v-else-if="r.selectorType === 'tag'" v-model="r.tag" class="input mono" placeholder="contractTag" />
                <input v-else class="input" value="全部团队" disabled />
                <select v-model="r.mode" class="select">
                  <option value="FIXED_LIST">FIXED_LIST</option>
                  <option value="ENDPOINT_LIST">ENDPOINT_LIST</option>
                  <option value="CONTRACT_NET">CONTRACT_NET</option>
                </select>
                <input v-model="r.cardId" class="input mono" :disabled="r.mode === 'ENDPOINT_LIST'" :placeholder="r.mode === 'ENDPOINT_LIST' ? '随交付渠道' : '价目卡ID'" />
                <button class="btn btn-sm btn-danger btn-icon" type="button" title="删除" @click="modelForm.rules.splice(idx, 1)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </div>
            </div>
          </template>

          <!-- Group Discount Form -->
          <template v-else-if="tab === 'groups'">
            <div class="form-grid">
              <div class="field"><label>客户组 ID</label><input v-model="groupForm.id" class="input mono" required placeholder="例如：enterprise-vip" /></div>
              <div class="field"><label>实付折扣系数（0–1，十进制原文，2 折填 0.20）</label><input v-model="groupForm.discount" class="input num" type="text" inputmode="decimal" required /></div>
              <div class="field" style="grid-column: 1 / -1"><label>生效时间（留空立即生效）</label><input v-model="groupForm.effectiveAt" class="input" type="datetime-local" /></div>
            </div>
          </template>

          <!-- Team Terms Form -->
          <template v-else-if="tab === 'teams'">
            <div class="form-grid">
              <div class="field">
                <label>目标团队</label>
                <select v-model="teamForm.id" class="select" required>
                  <option v-for="t in knownTeams" :key="t.id" :value="t.id">{{ t.name }} ({{ t.id.slice(-8) }})</option>
                </select>
              </div>
              <div class="field">
                <label>绑定客户组 ID（留空解除）</label>
                <input v-model="teamForm.groupId" list="grp-list" class="input mono" placeholder="例如：growth-tier" />
                <datalist id="grp-list"><option v-for="g in knownGroups" :key="g" :value="g" /></datalist>
              </div>
              <div class="field"><label>合同标签（逗号分隔）</label><input v-model="teamForm.tagsText" class="input mono" placeholder="standard-sla, batch-enabled" /></div>
              <div class="field"><label>生效时间（留空立即生效）</label><input v-model="teamForm.effectiveAt" class="input" type="datetime-local" /></div>
            </div>
          </template>

          <!-- Prepaid Media Limit Form -->
          <template v-else>
            <div class="form-grid">
              <div class="field"><label>规则 ID</label><input v-model="mediaForm.id" class="input mono" required placeholder="例如：wan-video-cap" /></div>
              <div class="field"><label>币种 (ISO 3字母)</label><input v-model="mediaForm.currency" class="input mono" maxlength="3" required /></div>
              <div class="field">
                <label>公开模型 (publicModel，可选)</label>
                <input v-model="mediaForm.publicModel" list="pub-list-media" class="input mono" placeholder="例如 wan2.1-t2v" />
                <datalist id="pub-list-media"><option v-for="p in knownPublications" :key="p.publicModel" :value="p.publicModel" /></datalist>
              </div>
              <div class="field">
                <label>Endpoint ID（可选）</label>
                <input v-model="mediaForm.endpointId" list="ep-list-media" class="input mono" placeholder="留空表示按公开模型兜底" />
                <datalist id="ep-list-media"><option v-for="ep in knownEndpoints" :key="ep.id" :value="ep.id" /></datalist>
              </div>
              <div class="field"><label>协议 (protocol，可选)</label><input v-model="mediaForm.protocol" class="input mono" placeholder="例如 dashscope-video / ark-video" /></div>
              <div class="field"><label>单次最大预扣金额（十进制原文）</label><input v-model="mediaForm.maxChargePerRequest" class="input num" type="text" inputmode="decimal" required placeholder="例如 18.50" /></div>
            </div>
          </template>

          <p v-if="publishError" class="alert alert-danger" style="margin: 0">{{ publishError }}</p>
        </div>

        <div class="modal-footer">
          <button class="btn" type="button" @click="publishDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit" :disabled="publishing">{{ publishing ? '正在保存…' : tab === 'prepaidMedia' ? '保存规则' : '发布新版本' }}</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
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
  grid-template-columns: 0.9fr 0.9fr 1fr 1.1fr 1fr auto;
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
@media (max-width: 960px) {
  .sync-form-grid,
  .sync-target-adder {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 600px) {
  .sync-form-grid,
  .sync-target-adder {
    grid-template-columns: 1fr;
  }
}
</style>
