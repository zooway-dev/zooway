<script setup>
import TeamName from '../components/TeamName.vue'
import { locale, tr } from '../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ArrowUpRight, AlertTriangle, ChevronLeft, Code2, Copy, Download, Eye, RefreshCw, RotateCw, Search, Unlock, X } from 'lucide-vue-next'
import PostpaidSummary from '../components/PostpaidSummary.vue'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import HistoryFilter from '../components/catalog/HistoryFilter.vue'
import { reportTeamItems, requestContext, teamChoices } from '../components/reports/reportChoices.js'
import { adminSession, controlApi, fmtMoney, fmtTime, hasAnyPerm, hasPerm, uuid } from '../api/client.js'
import { useControlPage } from '../api/useControlPage.js'
import { contextRange } from '../utils/routeContext.js'
import { reviewBillFilter } from '../utils/retailReview.js'
import { purchasePlaceholder } from '../utils/guideReceipt.js'
import {
  checkedAmount, checkedCurrency, compareDecimalStrings, dismissTip, formatBillingStatus, formatChargeMoney, formatExactDecimal, formatSummaryMoney,
  isTipDismissed, isUnknownSentinel, resolveTimeRange, triggerBlobDownload,
} from '../utils/format.js'
import SupplierTabs from '../components/billing/SupplierTabs.vue'
import TaskTabs from '../components/billing/TaskTabs.vue'
import PaymentSettingsTabs from '../components/billing/PaymentSettingsTabs.vue'
import RechargeOrdersTab from '../components/billing/RechargeOrdersTab.vue'
import RewardPolicyTabs from '../components/billing/RewardPolicyTabs.vue'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { CURRENCY_OPTIONS, ElAlert, ElButton, ElInput, ElOption, ElSegmented, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['toast', 'inspect-trace', 'navigate'])

const overdueTipDismissed = ref(isTipDismissed('billing-overdue-holds'))
function hideOverdueTip() {
  dismissTip('billing-overdue-holds')
  overdueTipDismissed.value = true
  emit('toast', tr('处置说明已收起，随时可悬停标题旁 (i) 图标查看'), 'info')
}

const overdueHoldTipSections = computed(() => [
  {
    heading: tr('为什么会出现超时冻结？（常见原因）'),
    items: [
      tr('网关或协议节点在请求在途时意外重启/失联，未能及时补报终态账务。'),
      tr('长耗时流式输出（SSE）在下游断连后上游连接异常中断，未收到最终 usage 尾帧。'),
      tr('异步图片/视频或 Batch 批处理任务上游受理不明（acceptance_unknown）或长时间未终态。'),
      tr('实际用量缺失、凭证冲突或应收金额超过本次冻结金额，系统会保留冻结供核查。'),
    ],
  },
  {
    heading: tr('推荐 3 步处置顺序（避免误释放）'),
    ordered: true,
    items: [
      tr('先点「查看账单」：核对上游尝试与采购成本；若迟到凭证已入库，优先点「重新核算」自动扣款并退回差额。'),
      tr('无法判断时点「全链路」：检查该请求是否未发往上游，或上游已明确 4xx / 5xx 失败未扣费。'),
      tr('最后再决定是否点「人工释放冻结」：释放后额度立即退回可用余额；若上游后续补报实际用量，该笔账单会自动转入「待核」清单，不会静默漏账。'),
    ],
  },
])

const canManageFinance = computed(() => hasPerm('finance'))
const canReadBilling = computed(() => hasAnyPerm(['finance', 'audit']))
const BILLING_GENERAL_TABS = ['requests', 'alerts', 'reconcile', 'nativeUsage', 'tasks', 'batches']
const BILLING_FINANCE_TABS = ['rechargeChannels', 'rechargeOffers', 'rechargeOrders', 'referrals', 'checkinPolicy']

function isPendingFilter(filter) {
  return filter?.tab === 'pending' || filter?.pending === '1' || filter?.pending === true
}

function resolveTab(filter = props.initialFilter) {
  if (!canReadBilling.value && hasPerm('operations')) return 'tasks'
  const raw = filter?.tab
  if (raw === 'holds') return 'alerts'
  if (raw === 'pending') return 'requests'
  if (BILLING_GENERAL_TABS.includes(raw)) return raw
  if (canManageFinance.value && BILLING_FINANCE_TABS.includes(raw)) return raw
  return 'requests'
}

const initialTab = props.initialFilter.tab
const tab = ref(resolveTab())
const orderFilter = computed(() => tab.value === 'rechargeOrders' && canManageFinance.value ? props.initialFilter : {})

const isBillTab = computed(() => ['requests', 'alerts'].includes(tab.value))

const billingPageMeta = computed(() => ({
  requests: {
    title: tr('全部账单'),
    subtitle: tr('按时间、团队与状态检索请求账单，支持一键筛选全历史待核异常并执行重算与调账。'),
  },
  alerts: {
    title: tr('超时冻结'),
    subtitle: tr('核查预扣冻结超时未结清的团队与挂起请求，支持排查并手工释放冻结。'),
  },
  reconcile: {
    title: tr('供应商对账'),
    subtitle: tr('按接入点比对供应商对账单与本地采购记录，留存账单快照以便复核差异。'),
  },
  nativeUsage: {
    title: tr('原生用量'),
    subtitle: tr('按时间窗、接入点与计费类别核查多模态与非 Token 原生计量明细。'),
  },
  tasks: {
    title: tr('异步任务'),
    subtitle: canReadBilling.value
      ? tr('追踪媒体生成与批处理异步任务状态及尝试历史，异常时可手动释放持久并发占位。')
      : tr('查看任务和尝试历史。确认上游已停止后，可释放异常任务占用的并发名额。'),
  },
  batches: {
    title: tr('Batch 详情与补查'),
    subtitle: tr('按批次 ID 核查文件 Batch 的截止时间、核销进度与并发归还记录，支持到期后手工补查。'),
  },
  rechargeChannels: {
    title: tr('支付设置'),
    subtitle: tr('配置易支付、Stripe Checkout 与 Creem 在线支付渠道参数及加密商户密钥。'),
  },
  rechargeOffers: {
    title: tr('充值档位'),
    subtitle: tr('配置固定档与自定义区间的充值金额、满赠规则及 Creem 商品映射。'),
  },
  rechargeOrders: {
    title: tr('充值订单'),
    subtitle: tr('按时间、渠道与状态检索团队充值订单，核对商户账单并执行人工补单。'),
  },
  referrals: {
    title: tr('邀请返佣'),
    subtitle: tr('配置邀请返佣触发规则、比例与金额上限，并核查返佣发放与跳过明细。'),
  },
  checkinPolicy: {
    title: tr('签到赠金'),
    subtitle: tr('配置个人钱包每日签到赠金的开关、币种与随机或固定发放区间。'),
  },
}[tab.value] || {
  title: tr('全部账单'),
  subtitle: tr('按时间、团队与状态检索请求账单，支持一键筛选全历史待核异常并执行重算与调账。'),
}))
const alerts = ref(null)
const billingPresets = ['24h', '7d', '30d', '90d', 'month', 'today', 'yesterday']

const onLoadError = error => emit('toast', error.message, 'danger')
const pendingList = useControlPage(() => controlApi.listBillingRequests({ pendingOnly: true, page: 1, size: 1 }), onLoadError)
const { total: pendingTotal } = pendingList

// All Billing Requests tab (unified with pending review filter)
const reqRange = ref(contextRange(props.initialFilter, '7d', adminSession.timeZone))
const reviewFilter = ref(canManageFinance.value ? reviewBillFilter(props.initialFilter) : null)
function clearReviewFilter() {
  reviewFilter.value = null
  if (reqPage.value === 1) loadBillingRequests()
  else reqPage.value = 1
}
const reqFilter = reactive({
  teamId: props.initialFilter.teamId || '',
  status: '',
  pendingOnly: isPendingFilter(props.initialFilter),
})
const reqScope = computed({
  get: () => (reqFilter.pendingOnly ? 'pending' : 'all'),
  set: val => {
    const next = val === 'pending'
    if (reqFilter.pendingOnly === next) return
    reqFilter.pendingOnly = next
    if (next && ['priced', 'not_billable', 'waived'].includes(reqFilter.status)) reqFilter.status = ''
    if (reqPage.value === 1) loadBillingRequests()
    else reqPage.value = 1
  },
})
const reqScopeOptions = computed(() => [
  { value: 'all', label: tr('全部') },
  { value: 'pending', label: pendingTotal.value > 0 ? tr('仅看待核异常 ({0})', pendingTotal.value) : tr('仅看待核异常') },
])
function isPendingRow(r) {
  if (!r) return false
  if (r.pendingSide) return true
  if (r.saleStatus && !['priced', 'not_billable', 'waived'].includes(r.saleStatus)) return true
  return (r.purchases || []).some(p => Number(p?.pendingAttempts || 0) > 0)
}
function billStatus(row) {
  if (!row.pendingSide || row.pendingSide === 'sale') return formatBillingStatus(row.saleStatus)
  const statuses = (row.purchases || []).flatMap(p => p.statuses || [])
    .filter(status => !['priced', 'not_billable', 'waived'].includes(status))
  if (row.pendingSide === 'both') statuses.unshift(row.saleStatus)
  return statuses.length ? [...new Set(statuses)].map(status => formatBillingStatus(status)).join(' / ') : formatBillingStatus(row.saleStatus)
}
const reqPage = ref(1)
const reqPageSize = ref(10)
const { items: reqRows, total: reqTotal, loading: reqLoading, load: fetchRequests } = useControlPage(async () => {
  if (reqFilter.pendingOnly) {
    const data = await controlApi.listBillingRequests({
      pendingOnly: true,
      teamId: reqFilter.teamId.trim() || undefined,
      status: reqFilter.status || undefined,
      page: reqPage.value,
      size: reqPageSize.value,
    })
    return { items: data?.items || [], total: data?.total ?? data?.items?.length ?? 0 }
  }
  const { from, to } = resolveTimeRange(reqRange.value, { timeZone: adminSession.timeZone })
  const data = await controlApi.listBillingRequests({
    teamId: reqFilter.teamId.trim() || undefined, status: reqFilter.status || undefined,
    ...reviewFilter.value,
    from, to, page: reqPage.value, size: reqPageSize.value,
  })
  return { items: data?.items || [], total: data?.total ?? data?.items?.length ?? 0 }
}, onLoadError)
const postpaidTeam = ref('')
const postpaidRows = ref(null)
const postpaidLoading = ref(false)

let summaryRevision = 0
async function showPostpaid(teamId, embedded = false) {
  if (!teamId || !hasAnyPerm(['finance', 'audit'])) return
  if (embedded && inspectData.value?.teamId !== teamId) return
  if (!embedded) clearInspect()
  const current = ++summaryRevision
  postpaidTeam.value = teamId
  postpaidRows.value = null
  postpaidLoading.value = true
  if (!embedded && !inspectDialog.value?.open) inspectDialog.value?.showModal()
  try {
    const rows = await controlApi.getPostpaidSummary(teamId)
    if (current === summaryRevision) postpaidRows.value = Array.isArray(rows) ? rows : null
  } catch (e) {
    if (current === summaryRevision) emit('toast', e.message, 'danger')
  } finally {
    if (current === summaryRevision) postpaidLoading.value = false
  }
}

function hidePostpaid() {
  ++summaryRevision
  postpaidRows.value = null
  postpaidLoading.value = false
  postpaidTeam.value = ''
}

// Native Financial CSV Export (finance)
const csvExportingKind = ref('') // '' | 'requests' | 'orders'
const csvExportError = ref('')

const supplierTabs = ref(null)
const taskTabs = ref(null)
const paymentSettings = ref(null)
const rechargeOrders = ref(null)
const rewardPolicies = ref(null)

const loading = computed(() =>
  pendingList.loading.value
  || reqLoading.value
  || taskTabs.value?.loading
  || supplierTabs.value?.loading
  || paymentSettings.value?.loading
  || rechargeOrders.value?.loading
  || rewardPolicies.value?.loading,
)

function toast(...args) {
  emit('toast', ...args)
}

// Request inspection + adjustment
const inspectId = ref('')
const inspectData = ref(null)
const siteTrial = computed(() => inspectData.value?.saleStatus === 'not_billable' &&
  inspectData.value.holdState === 'none' && inspectData.value.saleQuote?.reason === 'site_trial')
const inspectDialog = ref(null)
const showRawEvidence = ref(false)
const adjForm = reactive({ currency: 'CNY', amount: '', reason: '', attemptId: '' })
const pendingAdjustment = ref(null)
const resetReview = ref(null)
const adjReview = ref('')
const needsReview = ref(false)
const checkingAdjustment = ref(false)
const inspectError = ref('')
const readingBill = ref(false)
const traceReview = ref(false)
const hasDraft = computed(() => !!(adjForm.amount || adjForm.reason || adjForm.attemptId))
watch(adjForm, () => { adjReview.value = '' }, { flush: 'sync' })
const adjustmentKey = computed(() => `llm_control_adjustment/${adminSession.mode}/${adminSession.userId}/${inspectId.value}`)

function clearAdjustment(key, entries, id) {
  if (entries.get(key)?.id === id) entries.delete(key)
  if (sessionStorage.getItem(key) === id) sessionStorage.removeItem(key)
}

function loadAdjustment(data, preserve = false) {
  const key = adjustmentKey.value
  const entries = adminSession.pendingWalletEntries
  const pending = canManageFinance.value && entries.get(key)
  // Only the reference survives a reload. Do not persist amounts, reasons or upstream attempt IDs.
  const id = pending?.id || (canManageFinance.value && adminSession.mode === 'live' && adminSession.userId && sessionStorage.getItem(key))
  resetReview.value = null
  adjReview.value = ''
  needsReview.value = preserve && hasDraft.value && !id
  if (!needsReview.value && !(preserve && id && !pending?.payload)) {
    Object.assign(adjForm, { currency: data?.saleCurrency || 'CNY', amount: '', reason: '', attemptId: '' })
  }
  pendingAdjustment.value = null
  if (!id) return
  if (data.adjustments?.some(row => row.id === id)) {
    clearAdjustment(key, entries, id)
    Object.assign(adjForm, { currency: data.saleCurrency || 'CNY', amount: '', reason: '', attemptId: '' })
    emit('toast', tr('调账 {0} 已入账，无需重试。', id))
    return
  }
  pendingAdjustment.value = pending || { id }
  if (pending?.payload) Object.assign(adjForm, pending.payload, { attemptId: pending.payload.attemptId || '' })
}

async function resetAdjustment(confirmed = false) {
  if (!canManageFinance.value || adjusting.value || rechecking.value || checkingAdjustment.value || !pendingAdjustment.value) return
  const id = pendingAdjustment.value.id
  const key = adjustmentKey.value
  if (confirmed === true && resetReview.value?.key === key && resetReview.value.id === id) {
    clearAdjustment(key, adminSession.pendingWalletEntries, id)
    loadAdjustment(inspectData.value)
    return
  }
  checkingAdjustment.value = true
  const checked = await openInspect(inspectId.value, true)
  checkingAdjustment.value = false
  if (checked && Array.isArray(inspectData.value?.adjustments) && pendingAdjustment.value?.id === id &&
      key === adjustmentKey.value) resetReview.value = { key, id }
}

async function copyExact(val, label = tr('已复制完整十进制数值')) {
  try {
    await navigator.clipboard.writeText(String(val))
    emit('toast', label)
  } catch {
    emit('toast', String(val), 'info')
  }
}

function loadBillingRequests() {
  if (!reqFilter.pendingOnly) {
    const win = resolveTimeRange(reqRange.value, { timeZone: adminSession.timeZone })
    if (win.durationMs <= 0 || win.days > 93) {
      emit('toast', tr('全部账单查询范围必须在 93 天以内'), 'warn')
      return
    }
  }
  return fetchRequests()
}

async function exportFinanceCsv(kind, rangeSource = reqRange.value, filter = reqFilter) {
  if (!canManageFinance.value || csvExportingKind.value) return
  csvExportError.value = ''
  const win = resolveTimeRange(rangeSource, { timeZone: adminSession.timeZone })
  if (win.durationMs <= 0 || win.days > 93.001) {
    csvExportError.value = tr('CSV 导出时间跨度必须在 93 个自然日以内')
    emit('toast', csvExportError.value, 'warn')
    return
  }
  csvExportingKind.value = kind
  try {
    const params = { from: win.from, to: win.to, teamId: filter.teamId.trim() }
    const res = kind === 'orders'
      ? await controlApi.exportRechargeOrders({ ...params, channel: filter.channel, status: filter.status })
      : await controlApi.exportBillingRequests({ ...params, status: filter.status })
    if (!active || !canManageFinance.value) return
    triggerBlobDownload(res.blob, res.filename || (kind === 'orders' ? 'recharge-orders.csv' : 'billing-requests.csv'))
    emit('toast', tr('CSV 已开始下载（{0}）', res.filename || (kind === 'orders' ? 'recharge-orders.csv' : 'billing-requests.csv')))
  } catch (e) {
    const message = e.message || tr('CSV 导出失败')
    if (tab.value === (kind === 'orders' ? 'rechargeOrders' : 'requests')) csvExportError.value = message
    emit('toast', message, 'danger')
  } finally {
    csvExportingKind.value = ''
  }
}

function loadActiveTab() {
  if (!canReadBilling.value) return
  const next = tab.value
  if (next === 'requests') return loadBillingRequests()
  if (next === 'nativeUsage') return supplierTabs.value?.loadNativeUsage()
  if (next === 'reconcile') return supplierTabs.value?.loadSupplierStatements()
  if (!canManageFinance.value) return
  if (next === 'rechargeChannels') return paymentSettings.value?.loadPaymentChannels()
  if (next === 'rechargeOffers') return paymentSettings.value?.loadRechargeOffers()
  if (next === 'rechargeOrders') return rechargeOrders.value?.load()
  if (next === 'referrals') return rewardPolicies.value?.loadReferralPolicyAndRecords()
  if (next === 'checkinPolicy') return rewardPolicies.value?.loadCheckinPolicy()
}

let active = true
let loadRevision = 0
function loadAlerts() {
  const revision = ++loadRevision
  return controlApi.getBillingAlerts().then(data => {
    if (active && revision === loadRevision) alerts.value = data
  }).catch(onLoadError)
}
watch(locale, () => {
  if (!canReadBilling.value || adminSession.mode !== 'demo') return
  loadAlerts()
  if (tab.value === 'rechargeOffers') paymentSettings.value?.loadRechargeOffers()
})
async function load() {
  if (!active) return
  if (!canReadBilling.value) return hasPerm('operations') && taskTabs.value?.load()
  await Promise.all([
    pendingList.load(), taskTabs.value?.load(),
    loadAlerts(),
    loadActiveTab(),
  ])
}

let inspectRevision = 0
const rechecking = ref(false)
const adjusting = ref(false)
async function openInspect(requestId, refresh = false) {
  if (!requestId || !hasAnyPerm(['finance', 'audit'])) return false
  if (!refresh) clearInspect()
  const revision = ++inspectRevision
  inspectId.value = requestId
  readingBill.value = true
  inspectError.value = ''
  if (!refresh && !inspectDialog.value?.open) inspectDialog.value?.showModal()
  try {
    const data = await controlApi.getBillingRequest(requestId)
    if (revision !== inspectRevision || inspectId.value !== requestId || (inspectDialog.value && !inspectDialog.value.open)) return false
    if (!data || data.requestId && data.requestId !== requestId ||
        refresh && inspectData.value?.teamId && data.teamId !== inspectData.value.teamId ||
        releaseForm.value && data.teamId !== releaseForm.value.teamId) throw new Error(tr('账单对象已变化，请重新核对。'))
    if (refresh && pendingAdjustment.value && !Array.isArray(data.adjustments)) throw new Error(tr('请先核对流水。'))
    inspectData.value = data
    if (!releaseForm.value) loadAdjustment(data, refresh)
    if (postpaidTeam.value) showPostpaid(data.teamId, true)
    return true
  } catch (e) {
    if (revision !== inspectRevision) return false
    inspectError.value = e.message
    onLoadError(e)
    return false
  } finally {
    if (revision === inspectRevision) readingBill.value = false
  }
}

async function runRecheck(requestId) {
  if (!requestId || !canManageFinance.value || rechecking.value || adjusting.value || checkingAdjustment.value || readingBill.value) return
  if (inspectDialog.value?.open && inspectId.value !== requestId) return
  const revision = inspectRevision
  rechecking.value = true
  try {
    try {
      await controlApi.recheckBilling(requestId)
      if (revision === inspectRevision) emit('toast', tr('已触发 {0} 重新核算', requestId))
    } catch (e) {
      if (revision === inspectRevision) onLoadError(e)
    }
    // A lost response can still mean a new balance. Re-read before enabling either write.
    if (revision !== inspectRevision) return
    await load()
    if (revision === inspectRevision && inspectDialog.value?.open && inspectId.value === requestId) {
      await openInspect(requestId, true)
      if (releaseForm.value?.requestId === requestId) await verifyRelease()
    }
  } finally {
    rechecking.value = false
  }
}

async function submitAdjustment(confirmed = false) {
  const amt = String(adjForm.amount ?? '').trim()
  if (!amt || !canManageFinance.value || !inspectData.value || rechecking.value || adjusting.value ||
      readingBill.value || inspectError.value || checkingAdjustment.value || releaseForm.value || resetReview.value) return
  const key = adjustmentKey.value
  const entries = adminSession.pendingWalletEntries
  const pending = pendingAdjustment.value
  const id = pending?.id || uuid()
  if (pending) {
    const checked = await openInspect(inspectId.value, true)
    if (!checked || pendingAdjustment.value?.id !== id || key !== adjustmentKey.value || !canManageFinance.value) return
  }
  const revision = inspectRevision
  adjusting.value = true
  try {
    const payload = pending?.payload || {
      currency: checkedCurrency(adjForm.currency), amount: checkedAmount(amt, 'adjustment'),
      reason: adjForm.reason.trim(), attemptId: adjForm.attemptId.trim() || null,
    }
    if (!payload.reason) throw new Error(tr('请填写调账原因。'))
    if (needsReview.value) {
      const review = JSON.stringify([key, payload])
      if (confirmed !== true || adjReview.value !== review) {
        adjReview.value = review
        return
      }
      adjReview.value = ''
    }
    if (adminSession.mode === 'live' && adminSession.userId) sessionStorage.setItem(key, id)
    pendingAdjustment.value = { id, payload }
    entries.set(key, pendingAdjustment.value)
    await controlApi.adjustBilling(inspectId.value, id, payload)
    clearAdjustment(key, entries, id)
    if (entries !== adminSession.pendingWalletEntries) return
    emit('toast', tr('人工调账已入账'))
    if (revision !== inspectRevision || key !== adjustmentKey.value || pendingAdjustment.value?.id !== id) return
    pendingAdjustment.value = null
    Object.assign(adjForm, { amount: '', reason: '', attemptId: '' })
    if (revision !== inspectRevision || !inspectDialog.value?.open) return
    await openInspect(inspectId.value, true)
  } catch (e) {
    // A retry refusal cannot rule out a successful earlier write whose response was lost.
    if (!pending && e.httpStatus === 200 && [400, 404, 422].includes(e.status)) {
      clearAdjustment(key, entries, id)
      if (key === adjustmentKey.value && pendingAdjustment.value?.id === id) pendingAdjustment.value = null
    }
    onLoadError(e)
  } finally {
    adjusting.value = false
  }
}

// Manual release hold confirmation modal
const releaseBusy = ref(false)
const releaseForm = ref(null)
const releaseBill = ref(false)
const releaseBlocked = ref(false)
const releaseTrigger = ref(null)

function hasReleaseAmount(row) {
  return !!row?.teamId && !!row.oldestRequestId && !!row.currency && compareDecimalStrings(row.oldestHoldAmount, '0') > 0
}

function openReleaseModal(teamRow) {
  if (!canManageFinance.value || releaseBusy.value || !hasReleaseAmount(teamRow)) return
  clearInspect()
  releaseForm.value = {
    teamId: teamRow.teamId, teamName: teamRow.teamName || teamRow.teamId, diagnosticTeam: teamRow.diagnosticTeam,
    requestId: teamRow.oldestRequestId,
    amount: teamRow.oldestHoldAmount,
    currency: teamRow.currency,
    saleStatus: teamRow.oldestSaleStatus || 'unknown',
    gatewayInstance: teamRow.oldestGatewayInstance || '—',
    reason: '',
  }
  if (!inspectDialog.value?.open) inspectDialog.value?.showModal()
}

async function verifyRelease() {
  const form = releaseForm.value
  if (!form || !canManageFinance.value) return false
  const latest = await controlApi.getBillingAlerts().catch(() => null)
  if (form !== releaseForm.value) return false
  const row = latest?.frozenTeams?.find(r => r.teamId === form.teamId && r.oldestRequestId === form.requestId)
  releaseBlocked.value = !hasReleaseAmount(row) || row.currency !== form.currency ||
    compareDecimalStrings(row.oldestHoldAmount, form.amount) !== 0 || row.oldestSaleStatus === 'priced' ||
    (!!inspectData.value && (inspectData.value.holdState !== 'held' || inspectData.value.saleStatus === 'priced'))
  if (row) form.saleStatus = row.oldestSaleStatus
  if (latest) alerts.value = latest
  return !releaseBlocked.value
}

async function viewReleaseBill() {
  if (!releaseForm.value || readingBill.value || releaseBusy.value) return
  const loaded = await openInspect(releaseForm.value.requestId, true)
  if (!releaseForm.value || !loaded) return
  releaseBill.value = true
  if (inspectData.value.holdState !== 'held' || inspectData.value.saleStatus === 'priced') releaseBlocked.value = true
  await nextTick()
  inspectDialog.value?.querySelector?.('.release-bill .modal-header button')?.focus()
}

function backToRelease() {
  traceReview.value = false
  releaseBill.value = false
  hidePostpaid()
  nextTick(() => releaseTrigger.value?.ref?.focus({ preventScroll: true }))
}

async function confirmReleaseHold() {
  if (!canManageFinance.value || releaseBusy.value || !releaseForm.value || releaseBill.value ||
      readingBill.value || rechecking.value || inspectError.value || releaseBlocked.value) return
  const form = releaseForm.value
  const { teamId, requestId } = form
  const reason = form.reason.trim()
  if (!reason) {
    emit('toast', tr('请填写核查结论与操作原因（将写入审计日志）'), 'warn')
    return
  }
  releaseBusy.value = true
  try {
    if (!await verifyRelease() || form !== releaseForm.value || !canManageFinance.value || reason !== form.reason.trim()) return
    await controlApi.releaseWalletHold(teamId, requestId, reason)
    if (form !== releaseForm.value) return
    inspectDialog.value?.close()
    clearInspect()
    emit('toast', tr('已释放 {0} 的超时冻结额度', requestId))
    await load()
  } catch (e) {
    if (form !== releaseForm.value) return
    emit('toast', e.message, 'danger')
    await verifyRelease()
  } finally {
    releaseBusy.value = false
  }
}

function clearInspect() {
  ++inspectRevision
  hidePostpaid()
  inspectData.value = null
  inspectError.value = adjReview.value = ''
  readingBill.value = showRawEvidence.value = traceReview.value = releaseBill.value = releaseBlocked.value = false
  needsReview.value = false
  pendingAdjustment.value = releaseForm.value = resetReview.value = null
  Object.assign(adjForm, { currency: 'CNY', amount: '', reason: '', attemptId: '' })
}

function dismissInspect() {
  if (releaseBusy.value || adjusting.value || rechecking.value) return
  if (traceReview.value) traceReview.value = false
  else if (resetReview.value) resetReview.value = null
  else if (adjReview.value) adjReview.value = ''
  else if (releaseBill.value) backToRelease()
  else {
    inspectDialog.value?.close()
    clearInspect()
  }
}

function goTrace(requestId, row = {}, confirmed = false) {
  if (!requestId || !hasPerm('audit') || adjusting.value || releaseBusy.value || rechecking.value) return
  const inDialog = inspectDialog.value?.open
  if (inDialog && (releaseForm.value || hasDraft.value) && !(confirmed && traceReview.value)) {
    traceReview.value = true
    nextTick(() => inspectDialog.value?.querySelector?.('.trace-review button')?.focus())
    return
  }
  const range = tab.value === 'tasks' && taskTabs.value ? taskTabs.value.taskRange : reqRange.value
  const { from, to } = resolveTimeRange(range, { timeZone: adminSession.timeZone })
  const context = requestContext(requestId, row, props.initialFilter)
  if (tab.value === 'requests' && !context.teamId) context.teamId = reqFilter.teamId
  const filters = { ...context, from, to }
  if (inDialog) emit('inspect-trace', requestId, filters, { ...filters, tab: releaseForm.value ? 'holds' : 'requests' })
  else emit('inspect-trace', requestId, filters)
}

onMounted(async () => {
  if (!canReadBilling.value) return load()
  const current = inspectRevision
  const { requestId, teamId } = props.initialFilter
  if (initialTab !== 'holds' || !requestId) {
    load()
    if (requestId && !orderFilter.value.orderId) openInspect(requestId)
    return
  }
  await load()
  if (!active || current !== inspectRevision) return
  const row = alerts.value?.frozenTeams?.find(r => r.teamId === teamId && r.oldestRequestId === requestId)
  if (canManageFinance.value && hasReleaseAmount(row)) openReleaseModal(row)
  else openInspect(requestId)
})
onBeforeUnmount(() => { active = false; clearInspect() })
watch([canManageFinance, () => hasPerm('audit'), () => adminSession.userId, () => adminSession.mode,
  () => adminSession.pendingWalletEntries], ([allowed]) => {
  clearInspect()
  if (!allowed) reviewFilter.value = null
  inspectDialog.value?.close()
  if (!allowed && ['rechargeChannels', 'rechargeOffers', 'rechargeOrders', 'referrals', 'checkinPolicy'].includes(tab.value)) tab.value = 'requests'
}, { flush: 'sync' })
watch([reqPage, reqPageSize], () => { if (tab.value === 'requests') loadBillingRequests() })
watch(() => props.initialFilter, (filter) => {
  const next = resolveTab(filter)
  reviewFilter.value = canManageFinance.value ? reviewBillFilter(filter) : null
  const pendingNext = isPendingFilter(filter)
  if (next !== tab.value) tab.value = next
  if (next === 'requests' && (filter?.tab === 'pending' || filter?.tab === 'requests' || filter?.pending != null)) {
    const changed = reqFilter.pendingOnly !== pendingNext
    reqFilter.pendingOnly = pendingNext
    if (changed && tab.value === 'requests') {
      if (reqPage.value === 1) loadBillingRequests()
      else reqPage.value = 1
    }
  }
  if (filter?.teamId && next === 'requests') reqFilter.teamId = filter.teamId
  if (filter?.from) reqRange.value = contextRange(filter, '7d', adminSession.timeZone)
}, { deep: true })
watch(tab, () => {
  ++inspectRevision
  // On navigation the order panel applies its new filters after receiving props.
  // An earlier parent load here would also request the previous, unfiltered page.
  if (tab.value !== 'rechargeOrders') loadActiveTab()
  csvExportError.value = ''
})
</script>

<template>
  <div>
    <div class="page-head">
      <div class="u-grow u-min-w-entity">
        <h1>{{ billingPageMeta.title }}</h1>
        <p>{{ billingPageMeta.subtitle }}</p>
      </div>
      <div class="u-actions-group u-fixed">
        <template v-if="isBillTab">
          <ElInput
            v-model="inspectId"
            class="mono u-w-field"
            :placeholder="tr('按 Request ID 单查账单…')"
            @keydown.enter="openInspect(inspectId)"
          >
            <template #prefix><Search :size="14" :stroke-width="1.8" /></template>
          </ElInput>
          <ElButton class="btn" @click="openInspect(inspectId)">
            <Search :size="14" :stroke-width="1.8" />
            <span>{{ tr('查询账单') }}</span>
          </ElButton>
        </template>
        <ElButton class="btn" @click="load" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>
    </div>

    <!-- 1. All Billing Requests (with quick pending-review filter) -->
    <div v-if="tab === 'requests'" class="card">
      <div class="card-header u-wrap u-gap-3">
        <div class="u-inline-row u-gap-3 u-wrap">
          <h2 class="u-inline-row-group u-m-0">
            <span>{{ reqFilter.pendingOnly ? tr('待核账单队列') : tr('全部账单') }}</span>
            <ContextTip
              v-if="reqFilter.pendingOnly"
              :title="tr('哪些账单会进入「待核」队列？')"
              :summary="tr('系统宁可留待人工核查也不静默漏账或乱扣款。')"
              :width="420"
              :sections="[
                {
                  heading: tr('常见原因与建议动作'),
                  items: [
                    tr('等待用量回传 / 用量缺失待核：上游流式断连或异步任务尚未补报终态；先点「重算」或跳「全链路」核实上游返回。'),
                    tr('应收金额超过本次冻结金额时，系统保留冻结。请在「详情与调账」核对用量和单价。'),
                    tr('缺少价目待核 / 凭证冲突待核：补齐对应接入模型的价卡或核对上游原始凭证后点「重算」。'),
                    tr('普通文本请求即使输入或输出 Token 超限，只要计量完整、凭证一致且应收不超过冻结金额，就会按实结算并释放差额。历史上仅因 Token 超限待核的账单可以点「重算」。'),
                    tr('实时语音等按分项计价的请求若缺少必要的计量分项，需先核对上游回执。'),
                  ],
                },
              ]"
            />
          </h2>
          <ElSegmented v-model="reqScope" size="small" :options="reqScopeOptions" :aria-label="tr('账单范围')" />
        </div>
        <div class="u-actions-group u-min-w-zero">
          <template v-if="!reqFilter.pendingOnly">
            <TimeRangePicker
              v-model="reqRange"
              align="left"
              :presets="billingPresets"
              :time-zone="adminSession.timeZone"
              :max-days="93"
            />
            <span class="sub">{{ tr('最长 93 天') }}</span>
          </template>
          <span v-else class="sub">{{ tr('全历史未结清异常（含对客与采购侧）') }}</span>
          <HistoryFilter kind="team" v-model="reqFilter.teamId" :label="tr('团队 ID')" :load-page="teamChoices()" :items="reportTeamItems(reqRows)"
            @submit="reqPage === 1 ? loadBillingRequests() : reqPage = 1" />
          <ElSelect
            v-model="reqFilter.status"
            class="u-w-field"
            popper-class="zw-select-popper"
            :empty-values="[null, undefined]"
            :placeholder="reqFilter.pendingOnly ? tr('全部待核状态') : tr('全部对客状态')"
            :aria-label="tr('账单状态')"
          >
            <ElOption value="" :label="reqFilter.pendingOnly ? tr('全部待核状态') : tr('全部对客状态')" />
            <ElOption v-if="!reqFilter.pendingOnly" value="priced" :label="tr('已出账 (priced)')" />
            <ElOption value="awaiting_usage" :label="tr('等待用量回传 (awaiting_usage)')" />
            <ElOption value="missing_usage" :label="tr('用量缺失待核 (missing_usage)')" />
            <ElOption value="usage_unknown" :label="tr('用量未知待核 (usage_unknown)')" />
            <ElOption value="missing_price" :label="tr('缺少价目待核 (missing_price)')" />
            <ElOption value="conflicting_records" :label="tr('凭证冲突 (conflicting_records)')" />
            <ElOption value="wallet_above_reservation" :label="tr('实耗超预扣 (wallet_above_reservation)')" />
            <ElOption v-if="!reqFilter.pendingOnly" value="not_billable" :label="tr('不计费 (not_billable)')" />
            <ElOption v-if="!reqFilter.pendingOnly" value="waived" :label="tr('已豁免 (waived)')" />
          </ElSelect>
          <ElButton type="primary" size="small" native-type="button" :disabled="reqLoading" @click="reqPage === 1 ? loadBillingRequests() : reqPage = 1">{{ tr('查询') }}</ElButton>
          <ElButton v-if="canManageFinance && !reqFilter.pendingOnly && !reviewFilter" size="small" native-type="button" :disabled="!!csvExportingKind" @click="exportFinanceCsv('requests')">
            <Download :size="13" />
            <span>{{ csvExportingKind === 'requests' ? tr('导出中…') : tr('导出 CSV') }}</span>
          </ElButton>
        </div>
      </div>
      <div v-if="!reqFilter.pendingOnly && reviewFilter" class="u-inset-header u-actions-group">
        <span>{{ reviewFilter.publicModel }}</span>
        <span v-if="reviewFilter.lossEndpoint">{{ tr('采购渠道 {0} · {1}', reviewFilter.lossEndpoint, reviewFilter.lossCurrency) }}</span>
        <ElButton link type="primary" @click="clearReviewFilter">{{ tr('清除经营筛选') }}</ElButton>
        <span class="sub">{{ tr('清除后可按常规条件导出。') }}</span>
      </div>
      <div v-if="csvExportError" class="u-inset-header">
        <ElAlert type="error" :closable="false" show-icon role="alert">{{ csvExportError }}</ElAlert>
      </div>
      <div class="table-wrap">
        <ElTable :data="reqRows" class="zw-table requests-table" :empty-text="reqFilter.pendingOnly ? tr('当前无待核账单。') : tr('该筛选条件下无账单记录。')">
          <ElTableColumn label="Request ID" min-width="200">
            <template #default="{ row: r }">
              <div class="mono u-semibold">
                <ElTooltip v-if="hasPerm('audit')" :content="tr('点击跳转到全链路诊断：{0}', r.requestId)">
                  <button class="link-btn mono trace-link" type="button" :aria-label="tr('全链路诊断 · {0}', r.requestId)" @click="goTrace(r.requestId, r)">
                    <span class="id-ellipsis req-id-ell">{{ r.requestId }}</span> {{ tr('全链路') }} <ArrowUpRight :size="14" aria-hidden="true" />
                  </button>
                </ElTooltip>
                <span v-else class="mono id-ellipsis req-id-ell" :title="r.requestId">{{ r.requestId }}</span>
                <div v-if="r.attemptId" class="id-ellipsis id-sub" :title="r.attemptId">{{ r.attemptId }}</div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('团队 ID / 后付账款')" min-width="150">
            <template #default="{ row: r }">
              <span class="mono u-caption">
                <ElTooltip v-if="r.teamId && (canManageFinance || hasPerm('audit'))" :content="tr('查看 {0} 的团队累计后付账款', r.teamId)">
                  <button type="button" class="link-btn mono id-ellipsis team-id-ell" :disabled="postpaidLoading" @click="showPostpaid(r.teamId)">{{ r.teamId }}</button>
                </ElTooltip>
                <span v-else class="id-ellipsis team-id-ell" :title="r.teamId || '—'">{{ r.teamId || '—' }}</span>
              </span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('公开模型')" min-width="140">
            <template #default="{ row: r }">
              <span class="mono id-ellipsis model-ell" :title="r.publicModel || '—'">{{ r.publicModel || '—' }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('账单状态')" min-width="170">
            <template #default="{ row: r }">
              <div class="u-inline-row-group u-wrap">
                <ElTag v-if="r.pendingSide" type="info" effect="light" size="small">{{ r.pendingSide === 'sale' ? tr('对客') : r.pendingSide === 'purchase' ? tr('采购') : tr('对客') + ' / ' + tr('采购') }}</ElTag>
                <ElTag :type="!r.pendingSide && r.saleStatus === 'priced' ? 'success' : 'warning'" effect="light" size="small">{{ billStatus(r) }}</ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('应收金额')" min-width="120">
            <template #default="{ row: r }">
              <span class="num u-nowrap">
                <ElTooltip :content="isUnknownSentinel(r.saleAmount) ? tr('未知 / 不计费') : formatExactDecimal(r.saleAmount, r.saleCurrency || 'CNY')">
                  <span>{{ formatChargeMoney(r.saleAmount, r.saleCurrency || 'CNY') }}</span>
                </ElTooltip>
                <ElButton
                  v-if="r.saleAmount != null && !isUnknownSentinel(r.saleAmount)"
                  class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                  :aria-label="tr('复制完整精确值 {0}', r.saleAmount)"
                  @click="copyExact(r.saleAmount)"
                >
                  <Copy :size="11" />
                </ElButton>
              </span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('受理时间')" min-width="150">
            <template #default="{ row: r }">
              <span class="num u-nowrap">{{ fmtTime(r.acceptedAt) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')" min-width="210">
            <template #default="{ row: r }">
              <div class="row-actions">
                <ElButton size="small" native-type="button" @click="openInspect(r.requestId)">
                  <Eye :size="13" />
                  <span>{{ tr('详情') }}</span>
                </ElButton>
                <ElTooltip v-if="hasPerm('audit')" :content="tr('查全链路日志')">
                  <ElButton size="small" native-type="button" @click="goTrace(r.requestId, r)">
                    <ArrowUpRight :size="14" aria-hidden="true" />
                    <span>{{ tr('全链路') }}</span>
                  </ElButton>
                </ElTooltip>
                <ElButton v-if="canManageFinance && isPendingRow(r)" size="small" type="primary" plain native-type="button" :disabled="rechecking || adjusting" @click="runRecheck(r.requestId)">
                  <RotateCw :size="13" :stroke-width="1.8" />
                  <span>{{ tr('重算') }}</span>
                </ElButton>
              </div>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
      <PaginationBar v-model:page="reqPage" v-model:page-size="reqPageSize" :total="reqTotal" />
    </div>

    <!-- 3. Overdue Holds -->
    <div v-else-if="tab === 'alerts'" class="card">
      <div class="card-header">
        <div>
          <h2 class="u-inline-row-group">
            <span>{{ tr('超时未结清预扣冻结') }}</span>
            <ContextTip
              tone="warn"
              :title="tr('超时预扣冻结：可能原因与 3 步处置指南')"
              :summary="tr('预付请求超过告警时限仍有冻结金额时会出现在这里。请先查看账单，核对用量和应收金额。')"
              :sections="overdueHoldTipSections"
              :width="440"
            />
          </h2>
          <div class="sub">{{ tr('预付团队调用前按上限临时冻结余额（reserved）；鼠标悬停标题旁') }} <code class="mono">(i)</code> {{ tr('可随时查看可能原因与处置步骤。') }}</div>
        </div>
      </div>
      <div v-if="!overdueTipDismissed" class="scenario-guide">
        <div class="sg-head">
          <div class="sg-title">
            <AlertTriangle :size="14" class="u-warn u-fixed" />
            <strong>{{ tr('为什么会出现超时冻结？该如何 3 步处置？') }}</strong>
          </div>
          <ElTooltip :content="tr('关闭后记住选择，随时可悬停标题旁 (i) 图标重新查看')">
            <ElButton
              class="btn btn-ghost btn-sm u-compact-action u-secondary"
              @click="hideOverdueTip"
            >
              <span>{{ tr('不再自动展开') }}</span>
              <X :size="12" />
            </ElButton>
          </ElTooltip>
        </div>
        <div class="sg-cols">
          <div>
            <div class="sg-subhead">{{ tr('常见触发原因') }}</div>
            <ul class="sg-list">
              <li>{{ tr('网关/协议节点在请求在途时重启或失联，未能补报终态。') }}</li>
              <li>{{ tr('长流式输出（SSE）下游断连后上游异常中断，缺失 usage 尾帧。') }}</li>
              <li>{{ tr('异步媒体或 Batch 上游受理不明 / 长时间未回传终态。') }}</li>
              <li>{{ tr('实际用量缺失、凭证冲突或应收金额超过本次冻结金额。') }}</li>
            </ul>
          </div>
          <div>
            <div class="sg-subhead">{{ tr('建议 3 步处置顺序（避免误释放）') }}</div>
            <ol class="sg-steps">
              <li><strong>{{ tr('查看账单') }}</strong>{{ tr('：确认上游尝试与采购成本；已有迟到凭证优先点') }}<strong>{{ tr('「重新核算」') }}</strong>{{ tr('结清。') }}</li>
              <li><strong>{{ tr('查全链路') }}</strong>{{ tr('：确认是否未发往上游或上游明确 4xx/5xx 失败未扣费。') }}</li>
              <li><strong>{{ tr('人工释放冻结') }}</strong>{{ tr('：退回可用余额；若上游后续补报实际用量，账单自动转入「待核」，不会漏账。') }}</li>
            </ol>
          </div>
        </div>
      </div>
      <div class="table-wrap">
        <ElTable :data="alerts?.frozenTeams || []" class="zw-table" :empty-text="tr('无超时冻结告警。')">
          <ElTableColumn :label="tr('团队')" min-width="180">
            <template #default="{ row: t }"><TeamName :name="t.teamName" :diagnostic="t.diagnosticTeam" /></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('最早冻结请求')" min-width="160">
            <template #default="{ row: t }"><span class="mono">{{ t.oldestRequestId }}</span></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('团队超时合计')" min-width="130">
            <template #default="{ row: t }">
              <span class="num">
                <ElTooltip :content="formatExactDecimal(t.overdueAmount, t.currency)">
                  <span>{{ formatSummaryMoney(t.overdueAmount, t.currency) }}</span>
                </ElTooltip>
              </span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('网关节点 / 账单态')" min-width="210">
            <template #default="{ row: t }">
              <span class="mono">{{ t.oldestGatewayInstance || '—' }}</span> · <ElTag type="warning" effect="light" size="small" :title="t.oldestSaleStatus">{{ formatBillingStatus(t.oldestSaleStatus) }}</ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('核查与处置')" min-width="344">
            <template #default="{ row: t }">
              <div class="row-actions">
                <ElButton size="small" native-type="button" @click="openInspect(t.oldestRequestId)">
                  <Eye :size="13" :stroke-width="1.8" />
                  <span>{{ tr('查看账单') }}</span>
                </ElButton>
                <ElTooltip v-if="hasPerm('audit')" :content="tr('跳至全链路诊断查看该请求的网关与上游日志')">
                  <ElButton size="small" native-type="button" @click="goTrace(t.oldestRequestId, t)">
                    <ArrowUpRight :size="14" aria-hidden="true" />
                    <span>{{ tr('全链路') }}</span>
                  </ElButton>
                </ElTooltip>
                <ElTooltip v-if="canManageFinance" :content="hasReleaseAmount(t) ? '' : tr('无法确认单笔冻结金额，请刷新后核对。')" :disabled="hasReleaseAmount(t)">
                  <span class="u-inline-flex">
                    <ElButton size="small" type="danger" plain native-type="button"
                      :disabled="releaseBusy || !hasReleaseAmount(t)" @click="openReleaseModal(t)">
                      <Unlock :size="13" :stroke-width="1.8" />
                      <span>{{ tr('人工释放冻结') }}</span>
                    </ElButton>
                  </span>
                </ElTooltip>
              </div>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
    </div>

    <!-- 各组只渲染当前页签，切换时保留筛选、分页与在途操作状态。 -->
    <SupplierTabs v-if="canReadBilling" ref="supplierTabs" :tab="tab" :billing-presets="billingPresets" @toast="toast" @copy="copyExact" />
    <TaskTabs
      ref="taskTabs"
      :tab="tab" :billing-presets="billingPresets"
      :reload="load"
      @toast="toast"
      @trace="goTrace"
      @copy="copyExact"
    />
    <PaymentSettingsTabs v-if="canManageFinance" ref="paymentSettings" :tab="tab" :can-manage-finance="canManageFinance"
      @toast="toast" @navigate="(...args) => emit('navigate', ...args)" />
    <RechargeOrdersTab
      v-if="canManageFinance"
      ref="rechargeOrders" :tab="tab" :can-manage-finance="canManageFinance" :initial-team-id="orderFilter.teamId"
      :initial-order-id="orderFilter.orderId"
      :initial-filter="orderFilter"
      :billing-presets="billingPresets"
      :csv-export-error="csvExportError"
      :csv-exporting-kind="csvExportingKind"
      @toast="toast" @copy="copyExact"
      @navigate="(...args) => emit('navigate', ...args)"
      @export="exportFinanceCsv"
    />
    <RewardPolicyTabs v-if="canManageFinance" ref="rewardPolicies" :tab="tab" :can-manage-finance="canManageFinance" @toast="toast" />

    <EditorDialog v-if="canReadBilling" ref="inspectDialog" @close="!inspectDialog?.open && clearInspect()" class="modal modal-lg billing-dialog"
      @cancel="dismissInspect">
      <ElAlert v-if="traceReview && hasPerm('audit')" type="warning" :closable="false" show-icon role="alert" class="trace-review">
        <div class="alert-actions">
          <span>{{ tr('前往全链路诊断将丢失未保存的输入。返回时会重新核对原请求。') }}</span>
          <ElButton class="btn btn-sm" @click="traceReview = false">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-sm btn-primary" @click="goTrace(releaseForm?.requestId || inspectId, releaseForm || inspectData, true)">
            {{ tr('全链路诊断') }} <ArrowUpRight :size="14" aria-hidden="true" />
          </ElButton>
        </div>
      </ElAlert>
      <div v-if="!inspectData && !releaseForm && !postpaidTeam && (readingBill || inspectError)" class="modal-inner">
        <div class="modal-header">
          <h3>{{ tr('账单全景与调账') }} · <span class="mono">{{ inspectId }}</span></h3>
          <ElButton class="btn btn-sm" @click="dismissInspect">{{ tr('关闭') }}</ElButton>
        </div>
        <div class="modal-body">
          <span v-if="readingBill" class="loading-note" role="status">{{ tr('加载中…') }}</span>
          <ElAlert v-else type="error" :closable="false" show-icon role="alert">
            <div class="alert-actions">
              <span>{{ inspectError }}</span>
              <ElButton class="btn btn-sm" @click="openInspect(inspectId)">{{ tr('重试') }}</ElButton>
            </div>
          </ElAlert>
        </div>
      </div>
      <div v-if="postpaidTeam && !inspectData && !releaseForm" class="modal-inner">
        <div class="modal-header">
          <div>
            <h3 id="postpaid-header">{{ tr('后付账款 · 团队累计') }}</h3>
            <span class="mono">{{ postpaidTeam }}</span>
          </div>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="dismissInspect"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <PostpaidSummary :rows="postpaidRows" :loading="postpaidLoading" @retry="showPostpaid(postpaidTeam)" />
        </div>
      </div>
      <div v-if="inspectData && (!releaseForm || releaseBill)" class="modal-inner step-reveal" :class="{ 'release-bill': releaseBill }">
        <div class="modal-header">
          <ElButton v-if="releaseBill" class="btn btn-ghost btn-sm modal-back" :disabled="adjusting || rechecking" @click="dismissInspect">
            <ChevronLeft :size="16" />{{ tr('返回冻结核查') }}
          </ElButton>
          <div>
            <h3>{{ releaseBill ? tr('核对冻结请求的账单') : tr('账单全景与调账') }}</h3>
            <div class="mono u-muted u-mt-1">{{ inspectId }}</div>
          </div>
          <div class="u-row u-gap-3">
            <ElButton v-if="hasPerm('audit')" class="btn btn-sm" @click="goTrace(inspectId, inspectData || {})">
              <ArrowUpRight :size="14" aria-hidden="true" />
              <span>{{ tr('查全链路日志') }}</span>
            </ElButton>
            <ElButton v-if="!releaseBill" class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="dismissInspect">
              <X :size="16" :stroke-width="1.8" />
            </ElButton>
          </div>
        </div>
        <div class="modal-body">
          <!-- Scenario-driven Decision Hint -->
          <ElAlert v-if="inspectError" type="error" :closable="false" show-icon role="alert">
            <div class="alert-actions">
              <span>{{ inspectError }}</span>
              <ElButton class="btn btn-sm" :disabled="readingBill" @click="openInspect(inspectId, true)">{{ tr('重试') }}</ElButton>
            </div>
          </ElAlert>
          <ElAlert
            v-if="inspectData.holdState === 'released' && inspectData.saleStatus !== 'priced'"
            type="warning"
            :closable="false"
            show-icon
          >
            {{ tr('这笔冻结已释放，费用仍待核。请核对上游用量和账务凭证，再决定是否重新核算。') }}
          </ElAlert>
          <ElAlert
            v-else-if="inspectData.saleStatus !== 'priced' && !siteTrial"
            type="warning"
            :closable="false"
            show-icon
          >
            <strong>{{ tr('当前账单尚未最终结清（{0}）· 建议处置顺序：', inspectData.saleStatus || 'pending') }}</strong>
            {{ tr('① 先核对下方「上游尝试与采购成本」是否已收到用量；若有迟到凭证，点击') }}<strong>{{ tr('「重新核算」') }}</strong>{{ tr('自动扣款并释出冻结差额。 ② 若上游无记录或用量持续缺失，点右上角') }}<strong>{{ tr('「查全链路日志」') }}</strong>{{ tr('确认请求是否未出站或已明确失败，再决定是否返回列表执行「人工释放冻结」或按实际凭证追加调账。') }}
          </ElAlert>
          <ElAlert v-else-if="inspectData.saleStatus === 'priced'" type="info" :closable="false" show-icon>
            <strong>{{ tr('已出账（priced）') }}</strong>
            {{ tr('本笔应收已确定。预付扣款以钱包流水为准，后付可展开团队累计账款核对回款和欠款。') }}
          </ElAlert>

          <section v-if="inspectData.teamId" class="card">
            <div class="card-header">
              <span class="mono">{{ inspectData.teamId }}</span>
              <ElButton class="btn btn-sm" :aria-expanded="!!postpaidTeam" aria-controls="bill-postpaid"
                @click="postpaidTeam ? hidePostpaid() : showPostpaid(inspectData.teamId, true)">{{ postpaidTeam ? tr('收起团队账款') : tr('后付账款 · 团队累计') }}</ElButton>
            </div>
            <div v-if="postpaidTeam" id="bill-postpaid" class="card-body">
              <PostpaidSummary :rows="postpaidRows" :loading="postpaidLoading" @retry="showPostpaid(inspectData.teamId, true)" />
            </div>
          </section>

          <div class="summary-grid">
            <div class="summary-cell"><div class="hint">{{ tr('公开模型') }}</div><div class="mono">{{ inspectData.publicModel || '—' }}</div></div>
            <div class="summary-cell"><div class="hint">{{ tr('应收状态') }}</div><div><ElTag type="primary" effect="light" size="small">{{ formatBillingStatus(inspectData.saleStatus) }}</ElTag></div></div>
            <div class="summary-cell">
              <div class="hint">{{ tr('应收金额') }}</div>
              <div class="num u-semibold">
                <ElTooltip :content="isUnknownSentinel(inspectData.saleAmount) ? tr('未知 / 不计费') : formatExactDecimal(inspectData.saleAmount, inspectData.saleCurrency || 'CNY')">
                  <span>{{ fmtMoney(inspectData.saleAmount, inspectData.saleCurrency || 'CNY', { sentinelUnknown: true }) }}</span>
                </ElTooltip>
                <ElButton
                  v-if="inspectData.saleAmount != null && !isUnknownSentinel(inspectData.saleAmount)"
                  class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                  :aria-label="tr('复制完整精确值 {0}', inspectData.saleAmount)"
                  @click="copyExact(inspectData.saleAmount)"
                >
                  <Copy :size="11" />
                </ElButton>
              </div>
            </div>
            <div class="summary-cell"><div class="hint">{{ tr('交付尝试 / 受理时间') }}</div><div class="mono">{{ inspectData.deliveredAttemptId || '—' }} · {{ fmtTime(inspectData.acceptedAt) }}</div></div>
          </div>

          <section class="card">
            <div class="card-header">
              <h3>{{ tr('上游尝试与采购成本 ({0})', (inspectData.attempts || []).length) }}</h3>
              <ElButton class="btn btn-sm btn-primary" v-if="canManageFinance" :disabled="rechecking || adjusting || readingBill" @click="runRecheck(inspectId)">
                <RotateCw :size="13" :stroke-width="1.8" />
                <span>{{ tr('重新核算') }}</span>
              </ElButton>
            </div>
            <div class="table-wrap">
              <ElTable class="zw-table" table-layout="auto" :data="inspectData.attempts || []" row-key="attemptId"
                :empty-text="tr('暂无上游尝试记录（可能未发往上游或尚未补报凭证）。')">
                <ElTableColumn label="Attempt ID">
                  <template #default="{ row: att }">
                    <span class="mono">{{ att.attemptId }}</span>
                  </template>
                </ElTableColumn>
                <ElTableColumn :label="tr('供应商 / 接入模型')">
                  <template #default="{ row: att }">
                    <span class="mono">{{ att.providerId }} / {{ att.endpointId }}</span>
                  </template>
                </ElTableColumn>
                <ElTableColumn :label="tr('用量状态')">
                  <template #default="{ row: att }"><ElTag type="info" effect="light" size="small">{{ att.usageStatus }}</ElTag></template>
                </ElTableColumn>
                <ElTableColumn :label="tr('采购状态 / 成本')">
                  <template #default="{ row: att }">
                    <div class="num">
                      <ElTag v-if="purchasePlaceholder(att)" type="warning" effect="light" size="small">{{ purchasePlaceholder(att) }}</ElTag>
                      <template v-else>
                        <ElTag :type="att.purchaseStatus === 'priced' ? 'success' : 'warning'" effect="light" size="small">{{ formatBillingStatus(att.purchaseStatus) }}</ElTag>
                        <ElTooltip v-if="att.purchaseAmount != null" :content="isUnknownSentinel(att.purchaseAmount) ? tr('未知') : formatExactDecimal(att.purchaseAmount, att.purchaseCurrency || 'CNY')">
                          <span class="u-ml-2">{{ fmtMoney(att.purchaseAmount, att.purchaseCurrency || 'CNY', { sentinelUnknown: true }) }}</span>
                        </ElTooltip>
                        <ElButton v-if="att.purchaseAmount != null && !isUnknownSentinel(att.purchaseAmount)"
                          class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                          :aria-label="tr('复制完整精确值 ') + att.purchaseAmount" @click="copyExact(att.purchaseAmount)">
                          <Copy :size="11" />
                        </ElButton>
                      </template>
                    </div>
                  </template>
                </ElTableColumn>
              </ElTable>
            </div>
          </section>

          <form v-if="canManageFinance && !releaseBill" class="card" @submit.prevent="submitAdjustment()">
            <div class="card-header">
              <div>
                <h3>{{ tr('人工调账') }}</h3>
                <div class="sub">{{ tr('填负数（如') }} <code class="mono">-0.50</code>{{ tr('）表示向客户减免/退回，填正数（如') }} <code class="mono">1.20</code>{{ tr('）表示补收差额；所有调账均写入不可篡改流水。') }}</div>
              </div>
            </div>
            <ElAlert v-if="pendingAdjustment && !adjusting" type="warning" :closable="false" show-icon role="status" class="adjustment-note">
              <div class="alert-actions">
                <span>{{ pendingAdjustment.payload ? tr('调账 {0} 未确认。请核对记录，重试将使用原号和原内容。', pendingAdjustment.id)
                  : tr('调账 {0} 未确认。请核对记录，重试时重新填写原内容。', pendingAdjustment.id) }}</span>
                <ElButton class="btn btn-sm" :disabled="readingBill || rechecking" @click="openInspect(inspectId, true)">{{ tr('核对原调账') }}</ElButton>
                <ElButton class="btn btn-sm" :disabled="readingBill || rechecking" @click="resetAdjustment()">{{ tr('重置') }}</ElButton>
              </div>
            </ElAlert>
            <ElAlert v-if="resetReview" type="warning" :closable="false" show-icon role="alert" class="adjustment-note">
              <div class="alert-actions">
                <span>{{ tr('请求 {0} 未查到调账 {1}，入账结果仍未确认。重置会换号，可能重复扣款或退款。', inspectId, resetReview.id) }}</span>
                <ElButton class="btn btn-sm" @click="resetReview = null">{{ tr('保留原号') }}</ElButton>
                <ElButton class="btn btn-sm btn-danger" @click="resetAdjustment(true)">{{ tr('确认重置') }}</ElButton>
              </div>
            </ElAlert>
            <ElAlert v-if="needsReview" type="warning" :closable="false" show-icon role="alert" class="adjustment-note">
              <div class="alert-actions">
                <span>{{ tr('账单已更新，调账草稿已保留。请按最新账单重新核对。') }}</span>
                <template v-if="adjReview">
                  <strong>{{ inspectId }} · {{ adjForm.currency }} {{ adjForm.amount }} · {{ adjForm.reason }}</strong>
                  <ElButton class="btn btn-sm" @click="adjReview = ''">{{ tr('返回修改') }}</ElButton>
                  <ElButton class="btn btn-sm btn-danger" :disabled="readingBill || adjusting || rechecking" @click="submitAdjustment(true)">{{ tr('确认调账') }}</ElButton>
                </template>
              </div>
            </ElAlert>
            <div class="card-body adjustment-fields">
              <ElSegmented v-model="adjForm.currency" :options="CURRENCY_OPTIONS" :disabled="!!pendingAdjustment?.payload" :aria-label="tr('币种')" />
              <ElInput v-model="adjForm.amount" class="num" type="text" inputmode="decimal" required :readonly="!!pendingAdjustment?.payload" :aria-label="tr('金额')" :placeholder="tr('如：{0}', tr('-0.50 或 1.20'))" />
              <ElInput v-model="adjForm.attemptId" class="mono" :readonly="!!pendingAdjustment?.payload" :placeholder="tr('Attempt ID (可选)')" />
              <ElInput v-model="adjForm.reason" required maxlength="1000" :readonly="!!pendingAdjustment?.payload" :placeholder="tr('调账原因（留存审计）')" />
              <ElButton class="btn btn-primary" native-type="submit" :disabled="adjusting || rechecking || readingBill || !!inspectError || !!resetReview">{{ adjusting ? tr('提交中…') : pendingAdjustment ? tr('原号重试') : needsReview ? tr('复核调账') : tr('记账') }}</ElButton>
            </div>
          </form>

          <section v-if="(inspectData.adjustments || []).length" class="card">
            <div class="card-header"><h3>{{ tr('历史调账记录') }}</h3></div>
            <div class="table-wrap">
              <ElTable class="zw-table" table-layout="auto" :data="inspectData.adjustments" row-key="id">
                <ElTableColumn :label="tr('时间')">
                  <template #default="{ row: a }">
                    <span class="num">{{ fmtTime(a.recordedAt) }}</span>
                  </template>
                </ElTableColumn>
                <ElTableColumn :label="tr('金额')">
                  <template #default="{ row: a }">
                    <div class="num">
                      <ElTooltip :content="formatExactDecimal(a.amount, a.currency)">
                        <span>{{ formatChargeMoney(a.amount, a.currency, { sentinelUnknown: false }) }}</span>
                      </ElTooltip>
                      <ElButton v-if="a.amount != null" class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                        :aria-label="tr('复制完整精确值 ') + a.amount" @click="copyExact(a.amount)">
                        <Copy :size="11" />
                      </ElButton>
                    </div>
                  </template>
                </ElTableColumn>
                <ElTableColumn :label="tr('尝试')">
                  <template #default="{ row: a }">
                    <span class="mono u-size-12">{{ a.attemptId || '—' }}</span>
                  </template>
                </ElTableColumn>
                <ElTableColumn :label="tr('原因')">
                  <template #default="{ row: a }">{{ a.reason }}<div class="hint mono">{{ a.id }}</div></template>
                </ElTableColumn>
              </ElTable>
            </div>
          </section>

          <div class="u-flex u-end">
            <ElButton class="btn btn-sm btn-ghost" :aria-expanded="showRawEvidence" aria-controls="bill-evidence" @click="showRawEvidence = !showRawEvidence">
              <Code2 :size="13" :stroke-width="1.8" />
              <span>{{ showRawEvidence ? tr('收起原始取证快照') : tr('展开原始取证快照 ({0} 条)', (inspectData.evidence || []).length) }}</span>
            </ElButton>
          </div>
          <pre v-if="showRawEvidence" id="bill-evidence" class="code-block"><code>{{ JSON.stringify(inspectData.evidence || [], null, 2) }}</code></pre>
        </div>
        <div v-if="!releaseBill" class="modal-footer">
          <ElButton class="btn" :disabled="adjusting || rechecking" @click="dismissInspect">{{ tr('关闭') }}</ElButton>
        </div>
      </div>
      <form v-if="releaseForm && canManageFinance" v-show="!releaseBill" class="modal-inner" @submit.prevent="confirmReleaseHold">
        <div class="modal-header">
          <div>
            <h3>{{ tr('确认人工释放超时预扣冻结') }}</h3>
            <div class="mono u-caption u-mt-1">{{ releaseForm.requestId }}</div>
          </div>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="dismissInspect"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <div class="summary-grid">
            <div class="summary-cell"><div class="hint">{{ tr('受影响团队') }}</div><div><TeamName :name="releaseForm.teamName" :diagnostic="releaseForm.diagnosticTeam" /></div></div>
            <div class="summary-cell"><div class="hint">{{ tr('待释放冻结金额') }}</div><div class="num u-bold u-danger">{{ formatExactDecimal(releaseForm.amount, releaseForm.currency) }}</div></div>
            <div class="summary-cell"><div class="hint">{{ tr('账单当前状态') }}</div><div><ElTag type="warning" effect="light" size="small">{{ formatBillingStatus(releaseForm.saleStatus) }}</ElTag></div></div>
            <div class="summary-cell"><div class="hint">{{ tr('关联网关节点') }}</div><div class="mono">{{ releaseForm.gatewayInstance }}</div></div>
          </div>

          <ElAlert type="warning" :closable="false" show-icon>
            <strong>{{ tr('释放前核查与后果说明：') }}</strong>
            <ul class="u-before-hint u-pl-5 u-readable">
              <li>{{ tr('确认已先排查账单详情或全链路日志，且未能在账单内通过「重新核算」正常结清。') }}</li>
              <li>{{ tr('释放后，这笔冻结额度会') }}<strong>{{ tr('立即退回团队可用余额') }}</strong>{{ tr('；如确认客户未实际消费（如请求未发往上游或上游报错），属于正常恢复。') }}</li>
              <li>{{ tr('若上游后续迟到回传了有效用量，该笔账单会自动转入') }}<strong>{{ tr('「待核」') }}</strong>{{ tr('清单并提醒人工复核，不会静默漏账。') }}</li>
            </ul>
          </ElAlert>

          <div class="u-flex u-gap-3 u-wrap">
            <ElButton ref="releaseTrigger" class="btn btn-sm" :disabled="releaseBusy || readingBill" @click="viewReleaseBill">
              <Eye :size="13" /><span>{{ tr('先去查看账单') }}</span>
            </ElButton>
            <ElButton v-if="hasPerm('audit')" class="btn btn-sm" @click="goTrace(releaseForm.requestId, releaseForm)">
              <ArrowUpRight :size="14" aria-hidden="true" /><span>{{ tr('先去查全链路日志') }}</span>
            </ElButton>
          </div>

          <div class="field">
            <label for="rel-reason">{{ tr('核查结论与操作原因') }}</label>
            <ElInput id="rel-reason" v-model="releaseForm.reason" type="textarea" :rows="3" required :disabled="releaseBusy" maxlength="1000" :placeholder="tr('例如：已查全链路日志，网关发往上游前超时取消且无采购凭证，人工释放冻结…')" />
            <span class="field-focus-tip">{{ tr('必填，将留存运维审计') }}</span>
          </div>
          <ElAlert v-if="inspectError" type="error" :closable="false" show-icon role="alert">{{ inspectError }}</ElAlert>
          <ElAlert v-if="releaseBlocked" type="warning" :closable="false" show-icon role="alert">
            <div class="alert-actions">
              <span>{{ tr('冻结记录已变化，请重新核对。') }}</span>
              <ElButton class="btn btn-sm" @click="verifyRelease">{{ tr('重新核对冻结') }}</ElButton>
            </div>
          </ElAlert>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" :disabled="releaseBusy" @click="dismissInspect">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-danger" native-type="submit" :disabled="releaseBusy || releaseBlocked || readingBill || !!inspectError || !releaseForm.reason.trim()">
            <Unlock :size="13" />
            <span>{{ releaseBusy ? tr('释放中…') : tr('确认释放冻结额度') }}</span>
          </ElButton>
        </div>
      </form>
    </EditorDialog>
  </div>
</template>

<style scoped>
.billing-dialog .modal-body > * { flex-shrink: 0; }
.billing-dialog .modal-header, .billing-dialog .card-header, .adjustment-note, .trace-review { flex-wrap: wrap; gap: var(--space-3); }
.billing-dialog .mono { overflow-wrap: anywhere; }
.trace-link { display: inline-flex; align-items: center; gap: var(--space-2); }
.trace-link svg { flex: none; }
.adjustment-fields {
  display: grid;
  grid-template-columns: 76px 128px minmax(120px, 1fr) minmax(150px, 2fr) auto;
  align-items: center;
  gap: var(--space-3);
}
.adjustment-fields :deep(.el-input) { min-width: 0; }
.adjustment-note { width: auto; margin: var(--space-3) var(--space-5) 0; }
.alert-actions { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-3); overflow-wrap: anywhere; }
.alert-actions .btn { flex-shrink: 0; }
@media (width < 840px) {
  .adjustment-fields { grid-template-columns: 76px minmax(0, 1fr); }
  .adjustment-fields > :nth-child(n+3) { grid-column: 1 / -1; }
}
.scenario-guide {
  margin: var(--space-5) var(--space-5) var(--space-2);
  padding: var(--space-4) var(--space-5);
  border-radius: var(--radius-md);
  background: var(--warn-soft);
  border: 1px solid color-mix(in srgb, var(--warn) 24%, transparent);
  color: var(--text);
  font-size: var(--font-size-12);
  line-height: 1.55;
}
.sg-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
}
.sg-title {
  display: flex;
  align-items: center;
  gap: var(--space-3);
}
.sg-cols {
  display: grid;
  grid-template-columns: 1fr 1.15fr;
  gap: var(--space-5);
}
@media (width < 840px) {
  .sg-cols { grid-template-columns: 1fr; }
}
.sg-subhead {
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  color: var(--text);
  margin-bottom: var(--space-2);
}
.sg-list,
.sg-steps {
  margin: 0;
  padding-left: var(--space-5);
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  color: var(--text-secondary);
}

/* 各组账单表格与弹窗共用的样式，作用域限定在本页。 */
:deep(.summary-grid) {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: var(--space-3);
}
:deep(.summary-cell) {
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
:deep(.summary-cell .hint) {
  font-size: var(--font-size-12);
  color: var(--text-muted);
  margin-bottom: var(--space-1);
}
:deep(.sub-box) {
  padding: var(--space-4) var(--space-5);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
:deep(.copy-inline-btn) {
  margin-left: var(--space-2);
  opacity: 0.42;
  transition: opacity var(--dur-fast) ease;
}
:deep(tr:hover .copy-inline-btn),
:deep(.summary-cell:hover .copy-inline-btn),
:deep(.copy-inline-btn:focus-visible) {
  opacity: 1;
}
:deep(.pending-table th), :deep(.pending-table td),
:deep(.requests-table th), :deep(.requests-table td),
:deep(.tasks-table th), :deep(.tasks-table td),
:deep(.native-table th), :deep(.native-table td) {
  padding: var(--space-3);
}
:deep(.id-row) {
  display: inline-flex;
  align-items: center;
  max-width: 100%;
}
:deep(.id-ellipsis) {
  display: block;
  max-width: 240px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: left;
}
:deep(.id-sub) {
  margin-top: var(--space-1);
  font-size: var(--font-size-12);
  color: var(--text-muted);
}
.req-id-ell { max-width: 185px; }
:deep(.endpoint-ell) { max-width: 165px; }
:deep(.team-id-ell) { max-width: 120px; }
.model-ell { max-width: 145px; }
:deep(.row-actions) {
  display: inline-flex;
  align-items: center;
  justify-content: flex-start;
  gap: var(--space-2);
}
:deep(.commerce-table th), :deep(.commerce-table td) {
  padding: var(--space-3);
}
:deep(.commerce-table th) {
  white-space: nowrap;
}
:deep(.order-id-ell) { max-width: 155px; }
:deep(.switch-row-inline) {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-sm);
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  font-size: var(--font-size-12);
  cursor: pointer;
}
@media (width < 600px) {
  :deep(.summary-grid) { grid-template-columns: 1fr; }
}
</style>
