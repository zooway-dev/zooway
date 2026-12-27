<script setup>
import { ElAlert, ElButton, ElDisclosure, ElInput, ElOption, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip, detailRowSpan, withDetailRows } from '../../../common-fe/src/utils/ui.js'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import LanguageSwitch from '../components/LanguageSwitch.vue'
import { tr, useMessage } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowUpRight, ChevronDown, ChevronRight, Copy, CreditCard, Download, Gift, Lock, RefreshCw, Wallet, X } from 'lucide-vue-next'
import BillingOrdersTab from '../components/billing/BillingOrdersTab.vue'
import BillingReferralsTab from '../components/billing/BillingReferralsTab.vue'
import WalletTools from '../components/billing/WalletTools.vue'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import FirstRequestTip from '../components/FirstRequestTip.vue'
import { DEMO_MODE_ENABLED, formatInt, formatMoney, formatTime, portalApi, session } from '../api/client.js'
import { contextRange } from '../utils/routeContext.js'
import { copySupportReport, knownRequestId } from '../utils/supportReport.js'
import { deliveredReceipt, manualLink, reviewableReceipt, sameTarget } from '../utils/firstRequest.js'
import {
  compareDecimalStrings,
  emptyModelReason,
  filterRechargeChannels,
  filterRechargeOffers,
  formatChargeMoney,
  formatCount,
  formatDateTimeLocal,
  formatSummaryMoney,
  formatExactDecimal,
  formatDecimalMoney,
  formatNativeMetric,
  formatNativeUnit,
  isExactZero,
  isEpochDate,
  isUnknownSentinel,
  chargeReviewReason,
  requestChargeLabel,
  requestChargeState,
  resolveTimeRange,
  triggerBlobDownload,
} from '../utils/format.js'

const demoEnabled = DEMO_MODE_ENABLED === true
const demoCodes = session.demo?.redemptionExamples

const props = defineProps({
  team: { type: Object, required: true },
  initialFilter: { type: Object, default: () => ({}) },
  guide: Object,
  rechargeReview: Object,
  showOrders: Boolean,
})
const emit = defineEmits(['toast', 'navigate', 'inspect-inference', 'bind-email', 'reviewed', 'resume'])

// Remount the three long-lived tab components only when account or access changes.
const contextRevision = ref(0)
const orders = ref(null)
const internal = computed(() => props.team.internalUse === true)
const tab = ref(internal.value || props.initialFilter.requestId || props.initialFilter.from ? 'requests' : props.showOrders ? 'orders' : 'wallet')
watch(() => props.showOrders, value => { if (value && !internal.value) tab.value = 'orders' })
const tz = computed(() => session.timeZone || 'Asia/Shanghai')
const timeRange = ref(contextRange(props.initialFilter, '7d', tz.value))
const billingPresets = ['24h', '7d', '30d', '90d', 'month', 'today', 'yesterday']
const resvState = ref('')
const loading = ref(false)
const wallet = ref(null)
const postpaid = ref(null)
const rechargeOptions = ref(null)
const canRecharge = computed(() => {
  const options = rechargeOptions.value
  const currency = wallet.value?.currency
  if (!options || !currency || wallet.value.billingMode !== 'PREPAID' || props.team.billingMode !== 'PREPAID') return false
  return filterRechargeChannels(options.channels, currency).some(channel => {
    if (channel.channel === 'creem' && !session.user?.email?.trim()) return false
    return filterRechargeOffers(options.offers, currency, channel.channel).length > 0
  })
})
const emailRequired = computed(() => {
  const options = rechargeOptions.value
  const currency = wallet.value?.currency
  return !canRecharge.value && options && currency && wallet.value.billingMode === 'PREPAID' &&
    props.team.billingMode === 'PREPAID' && !session.user?.email?.trim() &&
    filterRechargeChannels(options.channels, currency).some(channel => channel.channel === 'creem') &&
    filterRechargeOffers(options.offers, currency, 'creem').length > 0
})
const ordersVisible = computed(() => props.team.billingMode === 'PREPAID' &&
  (props.team.personal || canRecharge.value || emailRequired.value))
const modelWarning = computed(() => props.team.personal ? emptyModelReason(props.team) : '')
const entries = ref({ items: [], total: 0 })
const reservations = ref({ items: [], total: 0 })
const statement = ref(null)
const requests = ref({ items: [], total: 0 })
const expandedId = ref(props.initialFilter.requestId || '')
const linkedReceipt = ref(null)
const receiptError = useMessage()
const lookupId = ref(props.initialFilter.requestId || props.guide?.requestId || '')
const invalidLookup = computed(() => !!lookupId.value.trim() && !knownRequestId(lookupId.value.trim()))
const tokenFields = ['cacheHitTokens', 'cacheMissTokens', 'cacheWriteTokens', 'cacheWrite1hTokens', 'outputTokens']
function knownCount(field) {
  return compareDecimalStrings(linkedReceipt.value?.[field], '0') >= 0
}
const hasTokenUsage = computed(() => tokenFields.some(knownCount))
const nativeUsage = computed(() => Object.entries(linkedReceipt.value?.nativeLines || {}))
const receiptTime = computed(() => {
  const time = linkedReceipt.value?.acceptedAt
  if (isEpochDate(time) || !Number.isFinite(Date.parse(time))) return tr('未知')
  return formatDateTimeLocal(time, tz.value, true).replace('T', ' ') + ' · ' + tz.value
})
const receiptState = computed(() => requestChargeState(linkedReceipt.value))
const receiptHint = computed(() => {
  const receipt = linkedReceipt.value
  if (!receipt && !receiptError.value) return ''
  if (internal.value) {
    if (!receipt?.ready || receiptError.value) return tr('请保留请求号，稍后刷新用量。刷新不会重新发送请求。')
    if (!receipt.delivered) return tr('交付结果待确认，请先核对原请求，避免重复发送。')
    if (!reviewableReceipt(receipt, props.team.id, receipt.requestId, true)) return tr('用量待确认')
    return props.guide?.matches && !props.guide.matches(receipt) ? tr('此请求与当前引导的身份、调用名或协议不符，仅供查阅。') : ''
  }
  if (receiptError.value || ['pending', 'held', 'awaiting_debit'].includes(receiptState.value)) {
    return tr('请保留原请求号，稍后刷新费用。刷新不会重新发送请求。')
  }
  if (receiptState.value === 'review' || (receiptState.value === 'released' && receipt.saleStatus !== 'not_billable')) {
    return tr('费用尚未核实，请复制报障信息联系管理员。')
  }
  if (receipt.delivered !== true && receipt.saleStatus !== 'not_billable') {
    return tr('交付结果待确认，请先核对原请求，避免重复发送。')
  }
  if (deliveredReceipt(receipt, props.team.id, props.initialFilter.requestId) && receipt.saleStatus === 'priced') {
    if (!reviewableReceipt(receipt, props.team.id, receipt.requestId)) return tr('受理时间或用量暂不完整，请保留请求号，稍后刷新费用。')
    if (props.guide?.matches && !props.guide.matches(receipt)) return tr('此请求与当前引导的身份、调用名或协议不符，仅供查阅。')
  }
  if (receipt.billingMode === 'POSTPAID' && receiptState.value === 'receivable') {
    return tr('回款按团队和币种登记，无法确认单笔是否已收。')
  }
  return ''
})
const canConfirm = computed(() => {
  const receipt = linkedReceipt.value
  return reviewableReceipt(receipt, props.team.id, props.initialFilter.requestId, internal.value) &&
    (!props.guide?.matches || props.guide.matches(receipt))
})
const checked = computed(() => canConfirm.value &&
  props.guide?.[linkedReceipt.value.credentialKind]?.checkedId === props.initialFilter.requestId)
const guideCollapsed = computed(() => checked.value &&
  props.guide?.collapsed?.(linkedReceipt.value.credentialKind, linkedReceipt.value))
let receiptRevision = 0

function lookupBill() {
  const requestId = lookupId.value.trim()
  if (!knownRequestId(requestId)) return
  props.guide?.remember(requestId)
  if (requestId === props.initialFilter.requestId) {
    tab.value = 'requests'
    loadLinkedReceipt()
    return
  }
  const { from, to } = windowSpec.value
  emit('navigate', 'billing', { requestId, from, to })
}

function rememberReceipt(receipt, requestId) {
  const guide = props.guide
  if (!guide) return
  if (!deliveredReceipt(receipt, props.team.id, requestId)) return guide.remember(requestId)
  const kind = receipt.credentialKind
  const other = kind === 'playground' ? guide.personal : guide.playground
  const target = guide.selection?.publicModel ? guide.selection : guide[kind]
  const pasted = guide.previous === requestId
  // A pasted ID can restore either path. Only the caller's receipt identifies the credential.
  if (other?.requestId !== requestId && (pasted || !guide[kind]?.requestId) &&
      (sameTarget(target, receipt) || (pasted && !target?.publicModel))) {
    guide.remember(requestId, kind, receipt)
    return
  }
  guide.remember(requestId)
}

async function loadLinkedReceipt() {
  const requestId = props.initialFilter.requestId
  const revision = ++receiptRevision
  linkedReceipt.value = null
  receiptError.value = ''
  if (!requestId) return
  try {
    const receipt = await portalApi.getRequestBilling(props.team.id, requestId)
    if (revision !== receiptRevision) return
    if (receipt?.ready !== true || receipt.requestId !== requestId || receipt.teamId !== props.team.id) {
      linkedReceipt.value = { ready: false }
      props.guide?.remember(requestId)
      return
    }
    linkedReceipt.value = receipt
    rememberReceipt(receipt, requestId)
  } catch {
    if (revision !== receiptRevision) return
    props.guide?.remember(requestId)
    receiptError.value = () => internal.value ? tr('暂时无法读取本次用量') : tr('暂时无法读取本次费用')
  }
}
const redeemDialog = ref(null)
const redeemCodeInput = ref('')
const redeeming = ref(false)
const redeemError = useMessage()
const resvPage = ref(1)
const resvPageSize = ref(10)
const entryPage = ref(1)
const entryPageSize = ref(10)
const reqPage = ref(1)
const reqPageSize = ref(10)

// CSV Export
const exporting = ref({})
const exportError = useMessage()

const walletCurrency = computed(() => wallet.value?.currency || 'CNY')
const creditCurrency = computed(() => wallet.value?.creditCurrency || 'CNY')

async function exportCsv(kind) {
  if (!windowValid.value) {
    emit('toast', tr('导出时间跨度必须在 93 个自然日以内'), 'warn')
    return
  }
  if (exporting.value[kind]) return
  const context = contextRevision.value
  exporting.value[kind] = true
  exportError.value = ''
  try {
    const res = kind === 'wallet'
      ? await portalApi.exportTeamWalletEntries(props.team.id, { from: windowSpec.value.from, to: windowSpec.value.to })
      : await portalApi.exportTeamBillingRequests(props.team.id, { from: windowSpec.value.from, to: windowSpec.value.to })
    if (context !== contextRevision.value) return
    triggerBlobDownload(res.blob, res.filename || (kind === 'wallet' ? 'wallet-entries.csv' : 'team-requests.csv'))
    emit('toast', tr('CSV 已开始下载（{0}）', [res.filename || (kind === 'wallet' ? 'wallet-entries.csv' : 'team-requests.csv')]))
  } catch (e) {
    if (context !== contextRevision.value) return
    exportError.value = e.message || (() => tr('导出 CSV 失败'))
    emit('toast', exportError.value, 'danger')
  } finally {
    if (context === contextRevision.value) exporting.value[kind] = false
  }
}

const windowSpec = computed(() => resolveTimeRange(timeRange.value, { timeZone: tz.value }))
const windowValid = computed(() => windowSpec.value.durationMs > 0 && windowSpec.value.days <= 93.001)

function inspectInference(row) {
  const model = row.publicModel || (row.requestId === props.initialFilter.requestId ? props.initialFilter.model : '')
  emit('inspect-inference', row.requestId, { model, from: windowSpec.value.from, to: windowSpec.value.to })
}

function copyBillReport(row, status) {
  // The HTTP status of a successful receipt lookup says nothing about the model call.
  return copySupportReport(emit, props.team, {
    requestId: row.requestId, publicModel: row.publicModel, httpStatus: row.httpStatus,
    timestamp: row.acceptedAt || row.createdAt || row.createTime,
    code: status || row.status || row.state,
  })
}

function copyLinkedReport() {
  const requestId = props.initialFilter.requestId
  const receipt = linkedReceipt.value
  const status = chargeReviewReason(receipt?.saleStatus) ||
    (['review', 'held', 'awaiting_debit'].includes(receiptState.value) ? receiptState.value : receipt?.saleStatus)
  return copyBillReport({
    requestId, publicModel: receipt?.publicModel || props.initialFilter.model, acceptedAt: receipt?.acceptedAt,
  }, status || 'receipt_unavailable')
}

const requestList = ['billing/requests', requests, reqPage, reqPageSize]
const lists = [
  ['wallet/entries', entries, entryPage, entryPageSize],
  ['wallet/reservations', reservations, resvPage, resvPageSize],
  requestList,
]
const revisions = new Map()
let revision = 0

async function readPage([resource, data, page, size]) {
  const version = (revisions.get(resource) || 0) + 1
  revisions.set(resource, version)
  if (!windowValid.value || (internal.value && resource !== requestList[0])) return
  try {
    const result = await portalApi.getBillingPage(props.team.id, resource, {
      page: page.value,
      size: size.value,
      from: windowSpec.value.from,
      to: windowSpec.value.to,
      state: resource === 'wallet/reservations' ? resvState.value : '',
    })
    if (revisions.get(resource) === version) data.value = result
  } catch (e) {
    if (revisions.get(resource) === version) emit('toast', e.message, 'danger')
  }
}

for (const list of lists) watch([list[2], list[3]], () => readPage(list))
watch(resvState, () => {
  resvPage.value = 1
  readPage(lists[1])
})

function resetAndLoad() {
  for (const [, data, page] of lists) { data.value = { items: [], total: 0 }; page.value = 1 }
  load()
}

async function load() {
  const version = ++revision
  if (!windowValid.value) {
    loading.value = false
    emit('toast', tr('账单查询跨度需在 1 到 93 个自然日内'), 'danger')
    return
  }
  loading.value = true
  try {
    if (internal.value) {
      await readPage(requestList)
      return
    }
    const [w, st, summary] = await Promise.all([
      portalApi.getWallet(props.team.id),
      portalApi.getBillingStatement(props.team.id, windowSpec.value.from, windowSpec.value.to),
      props.team.billingMode === 'POSTPAID' ? portalApi.getPostpaidSummary(props.team.id).catch(() => null) : null,
      ...lists.map(readPage),
    ])
    if (version !== revision) return
    wallet.value = w
    statement.value = st
    postpaid.value = summary
    if (w?.billingMode === 'PREPAID' && w.currency && props.team.billingMode === 'PREPAID') {
      const options = await portalApi.getRechargeOptions().catch(() => null)
      if (version !== revision) return
      rechargeOptions.value = options
      if (props.rechargeReview) {
        const review = props.rechargeReview
        emit('reviewed')
        if (canRecharge.value && w.currency === review.currency && !redeemDialog.value?.open) {
          orders.value?.openRechargeModal(review)
        }
      }
    }
  } catch (e) {
    if (version === revision) emit('toast', e.message, 'danger')
  } finally {
    if (version === revision) loading.value = false
  }
}

const statusLabels = {
  get held() { return tr('临时冻结') },
  get settled() { return tr('已结算') },
  get released() { return tr('已释放') },
  get priced() { return tr('已出账') },
  get awaiting_usage() { return tr('待回报用量') },
  get awaiting_outcome() { return tr('待终态') },
  get unknown_delivery() { return tr('交付待确认') },
  get review() { return tr('待核') },
  get review_undelivered() { return tr('未交付待核') },
  get missing_usage() { return tr('用量缺失待核') },
  get missing_price() { return tr('缺价待核') },
  get missing_team() { return tr('团队待核') },
  get conflicting_records() { return tr('记录冲突') },
  get not_billable() { return tr('不计费') },
}

const entryKindLabels = {
  get funding() { return tr('充值入账') },
  get recharge() { return tr('在线充值') },
  get bonus() { return tr('满赠入账') },
  get referral_bonus() { return tr('邀请返佣') },
  get checkin_bonus() { return tr('签到赠金') },
  get redemption() { return tr('兑换入账') },
  get sale() { return tr('调用实扣') },
  get adjustment() { return tr('人工调账') },
  get refund() { return tr('退款退回') },
  get receipt() { return tr('回款登记') },
}

const priceModeLabels = {
  get FIXED_LIST() { return tr('刊例价') },
  get ENDPOINT_LIST() { return tr('随渠道刊例价') },
  get CONTRACT_NET() { return tr('合同净价') },
  get PURCHASE_MARKUP() { return tr('采购加成') },
}

function statusBadge(status) {
  if (status === 'priced' || status === 'settled' || status === 'released') return 'success'
  if (status === 'held' || status === 'awaiting_usage' || status === 'awaiting_outcome') return 'warning'
  if (status === 'review' || status === 'conflicting_records') return 'danger'
  return 'info'
}

function fmtAmount(val, currency = 'CNY') {
  if (val == null || val === '' || isUnknownSentinel(val)) return tr('未知')
  return formatMoney(val, currency)
}

function fmtNativeQty(line) {
  if (!(compareDecimalStrings(line?.quantity, '0') >= 0)) return tr('未知')
  return formatExactDecimal(line.quantity)
}

async function copyExact(val, label = tr('精确数值')) {
  try {
    await navigator.clipboard.writeText(String(val))
    emit('toast', tr('已复制{0}：{1}', [label, val]))
  } catch {
    emit('toast', tr('复制失败'), 'warn')
  }
}

function clearRedeem() {
  if (redeemDialog.value?.open) return
  redeemCodeInput.value = ''
  redeemError.value = ''
}

function openRedeem() {
  if (redeeming.value || props.team.billingMode === 'POSTPAID') return
  orders.value?.clearOrderDetail()
  redeemCodeInput.value = ''
  redeemError.value = ''
  redeemDialog.value?.showModal()
}

async function submitRedeem() {
  if (redeeming.value || props.team.billingMode === 'POSTPAID') return
  const context = contextRevision.value
  redeeming.value = true
  redeemError.value = ''
  try {
    const res = await portalApi.redeemCode(props.team.id, redeemCodeInput.value)
    if (context !== contextRevision.value) return
    if (!res.supported) {
      redeemError.value = () => tr('实时后端尚未开放兑换码核销接口')
      return
    }
    redeemDialog.value?.close()
    await load()
    if (context !== contextRevision.value) return
    emit('toast', tr('核销成功！已入账 {0}（{1}）', [formatMoney(res.amount, res.currency || 'CNY'), res.label || tr('兑换码')]), 'ok')
  } catch (e) {
    if (context !== contextRevision.value) return
    redeemError.value = e.message || (() => tr('核销失败'))
  } finally {
    if (context === contextRevision.value) redeeming.value = false
  }
}

onMounted(() => {
  load()
  loadLinkedReceipt()
})

function invalidateContext() {
  contextRevision.value++
  revision++
  receiptRevision++
  for (const [resource] of lists) revisions.set(resource, (revisions.get(resource) || 0) + 1)
  redeemDialog.value?.close()
  clearRedeem()
  redeeming.value = false
  exporting.value = {}
}

onBeforeUnmount(invalidateContext)
watch(() => props.initialFilter.requestId, requestId => {
  lookupId.value = requestId || ''
  expandedId.value = requestId || ''
  if (requestId) tab.value = 'requests'
  loadLinkedReceipt()
})
watch([
  () => props.team.id,
  () => props.team.teamAdmin,
  () => props.team.billingMode,
  internal,
  () => session.mode,
  () => session.authRevision,
  () => session.user?.id,
], () => {
  invalidateContext()
  tab.value = internal.value || props.initialFilter.requestId || props.initialFilter.from ? 'requests' : 'wallet'
  resvState.value = ''
  for (const [, data] of lists) data.value = { items: [], total: 0 }
  lookupId.value = props.initialFilter.requestId || props.guide?.requestId || ''
  wallet.value = null
  rechargeOptions.value = null
  statement.value = null
  postpaid.value = null
  exportError.value = ''
  resetAndLoad()
  loadLinkedReceipt()
})

function showToast(...args) {
  emit('toast', ...args)
}


const requestRows = computed(() => withDetailRows(requests.value.items, r => r.requestId, r => r.requestId === expandedId.value))
function requestRowClass({ row }) { return row.detail ? 'usage-detail' : 'usage-toggle' }
function toggleRequest({ item, detail }) {
  if (!detail) expandedId.value = expandedId.value === item.requestId ? '' : item.requestId
}
</script>

<template>
  <div>
    <ElAlert :closable="false" show-icon type="warning" v-if="modelWarning" role="status">{{ modelWarning }}</ElAlert>
    <div class="page-head">
      <div>
        <h1>{{ internal ? tr('用量明细') : tr('钱包与账单') }}</h1>
        <p v-if="internal">{{ tr('核对「{0}」的请求和用量，不向成员收费。统计时区为 {1}。', [team.name, tz]) }}</p>
        <p v-else>{{ tr('查看预付余额或后付授信额度、冻结预扣、账期对账单及每笔请求的精确分项计费（统计时区：{0}）。', [tz]) }}</p>
      </div>
      <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
        <TimeRangePicker
          v-model="timeRange"
          :presets="billingPresets"
          :time-zone="tz"
          :max-days="93"
          @change="resetAndLoad"
        />
        <ElButton v-if="canRecharge" class="btn" :class="{ 'btn-primary': !modelWarning }"
          @click="orders?.openRechargeModal()">
          <CreditCard :size="14" :stroke-width="1.8" />
          <span>{{ tr('在线充值') }}</span>
        </ElButton>
        <ElButton v-else-if="emailRequired" class="btn" @click="emit('bind-email', { currency: walletCurrency })">
          {{ tr('绑定邮箱后使用 Creem 充值') }}<ArrowUpRight :size="14" aria-hidden="true" />
        </ElButton>
        <ElButton class="btn" @click="load" :disabled="loading || !windowValid">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ loading ? tr('加载中…') : tr('刷新') }}</span>
        </ElButton>
      </div>
    </div>

    <FirstRequestTip v-if="!initialFilter.requestId || tab !== 'requests'" :guide="guide" :title="internal ? tr('核对用量') : tr('核对首笔账单')" chapter="first-bill">
      {{ internal ? tr('复制请求号，在用量明细中核对模型、协议和用量。') : tr('复制响应头中的 X-Request-Id，查询当前团队下本人的这笔费用。') }}
      <template #actions>
        <ElButton v-if="tab !== 'requests'" class="btn guide-next" @click="tab = 'requests'">{{ tr('请求计费明细') }}</ElButton>
      </template>
    </FirstRequestTip>

    <!-- Keep polling, filters and drafts alive when only the selected tab changes. -->
    <BillingOrdersTab
      v-if="!internal"
      :key="`BillingOrdersTab-${contextRevision}`"
      ref="orders"
      :active="tab === 'orders'"
      :team="team"
      :tz="tz"
      :wallet-currency="walletCurrency"
      :model-warning="modelWarning"
      :reload-wallet="load"
      @toast="showToast"
      @copy="copyExact"
      @bind-email="emit('bind-email', $event)"
      @orders="tab = 'orders'"
      @resume="emit('resume', $event)"
      @navigate="(...args) => emit('navigate', ...args)"
    >
      <div class="billing-navigation">
        <div class="tabs billing-tabs">
          <ElButton link class="tab-btn" :class="{ active: tab === 'wallet' }" @click="tab = 'wallet'">{{ team.billingMode === 'POSTPAID' ? tr('团队授信与回款') : tr('钱包与流水') }}</ElButton>
          <ElButton link class="tab-btn" :class="{ active: tab === 'orders' }"
            @click="tab = 'orders'">{{ ordersVisible ? tr('充值订单') : tr('历史充值订单') }}</ElButton>
          <ElButton link class="tab-btn" :class="{ active: tab === 'referrals' }" @click="tab = 'referrals'">{{ tr('邀请记录') }}</ElButton>
          <ElButton link class="tab-btn" :class="{ active: tab === 'statement' }" @click="tab = 'statement'">{{ tr('账期汇总') }}</ElButton>
          <ElButton link class="tab-btn" :class="{ active: tab === 'requests' }" @click="tab = 'requests'">{{ tr('请求计费明细') }}</ElButton>
        </div>
        <ElButton v-if="team.billingMode === 'PREPAID'" class="btn btn-sm" :disabled="redeeming" @click="openRedeem">
          <Gift :size="14" :stroke-width="1.8" />{{ tr('兑换码充值') }}
        </ElButton>
      </div>
    </BillingOrdersTab>

    <BillingReferralsTab
      v-if="!internal"
      :key="`BillingReferralsTab-${contextRevision}`"
      :active="tab === 'referrals'"
      @toast="showToast"
      @copy="copyExact"
    />

    <section v-if="team.billingMode === 'POSTPAID' && (tab === 'wallet' || tab === 'statement')" class="card postpaid-summary">
      <div class="card-header">
        <h2>{{ tr('后付对账 · 团队累计') }}</h2>
        <ContextTip :title="tr('团队累计与账期汇总')" :summary="tr('回款按团队和币种登记，无法分摊到单个账期。下表不随日期筛选变化。应收包含已归档净额，调整只列尚未归档的调账。已出账金额加上调整、减去已收款后的正差额为未收欠款。待核笔数另列。')" />
      </div>
      <div v-if="postpaid?.length" class="table-wrap">
        <ElTable class="zw-table" table-layout="auto" :data="postpaid" row-key="currency">
          <ElTableColumn :label="tr('币种')">
            <template #default="{ row }">
              <ElTag v-if="row.currency" size="small" type="primary">{{ row.currency }}</ElTag>
              <span v-else>{{ tr('币种待核') }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('应收')">
            <template #default="{ row }">
              <ElTooltip :content="row.currency ? formatExactDecimal(row.receivable, row.currency) : ''" :disabled="!row.currency">
                <div class="num">
                  {{ row.currency ? formatSummaryMoney(row.receivable, row.currency, { sentinelUnknown: false }) : '—' }}
                  <ElTooltip v-if="row.currency && row.archivedNet != null && !isExactZero(row.archivedNet)" :content="formatExactDecimal(row.archivedNet, row.currency)">
                  <div class="postpaid-note"> {{ tr('含已归档净额 {0}', [formatSummaryMoney(row.archivedNet, row.currency, { sentinelUnknown: false })]) }}
                    </div>
                </ElTooltip>
                </div>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('调整')">
            <template #default="{ row }">
              <ElTooltip :content="row.currency ? formatExactDecimal(row.adjustment, row.currency) : ''" :disabled="!row.currency">
                <div class="num">
                  {{ row.currency ? formatSummaryMoney(row.adjustment, row.currency, { sentinelUnknown: false }) : '—' }}
                </div>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('已收')">
            <template #default="{ row }">
              <ElTooltip :content="row.currency ? formatExactDecimal(row.received, row.currency) : ''" :disabled="!row.currency">
                <div class="num">
                  {{ row.currency ? formatSummaryMoney(row.received, row.currency) : '—' }}
                </div>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('未收欠款')">
            <template #default="{ row }">
              <div class="num">
                <ElTooltip :content="row.currency ? formatExactDecimal(row.outstanding, row.currency) : ''" :disabled="!row.currency"><strong>{{ row.currency ? formatSummaryMoney(row.outstanding, row.currency) : '—' }}</strong></ElTooltip>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('待核（笔）')">
            <template #default="{ row }"><div class="num">{{ formatInt(row.pendingCount) }}</div></template>
          </ElTableColumn>
        </ElTable>
      </div>
      <div v-else class="empty-state" role="status">{{ loading ? tr('读取中…') : postpaid ? tr('暂无后付账款。') : tr('团队累计暂不可用，请刷新重试。') }}</div>
      <p class="postpaid-note">{{ tr('已出账仅表示产生应收。回款按团队和币种登记，以上累计不随账期筛选变化。') }}</p>
    </section>

    <template v-if="tab === 'wallet'">
      <template v-if="team.billingMode === 'POSTPAID'">
        <div class="kpi-grid-3" style="margin-bottom: 16px">
          <div class="kpi-card">
            <div class="kpi-label">
              <span style="display: inline-flex; align-items: center; gap: 5px"><CreditCard :size="14" :stroke-width="1.8" /><span>{{ tr('授信额度上限') }}</span></span>
              <ElTag size="small" type="info" v-if="wallet?.creditCurrency">{{ wallet.creditCurrency }}</ElTag>
            </div>
            <div v-if="wallet?.creditLimit == null || wallet.creditLimit === ''" class="kpi-value">{{ tr('未知') }}</div>
            <ElTooltip v-else :content="isUnknownSentinel(wallet.creditLimit) ? tr('无限制') : formatExactDecimal(wallet.creditLimit, creditCurrency)">
              <div class="kpi-value num">
                {{ isUnknownSentinel(wallet.creditLimit) ? tr('无限制') : formatSummaryMoney(wallet.creditLimit, creditCurrency) }}
              </div>
            </ElTooltip>
            <div class="kpi-sub">{{ tr('授信后付模式调用前不冻结预付钱包') }}</div>
          </div>
          <div class="kpi-card">
            <div class="kpi-label"><span>{{ tr('当前已用授信') }}</span></div>
            <ElTooltip :content="formatExactDecimal(wallet?.creditUsed, creditCurrency)"><div class="kpi-value num">{{ formatSummaryMoney(wallet?.creditUsed, creditCurrency) }}</div></ElTooltip>
            <div class="kpi-sub">{{ tr('已用授信以团队授信规则为准') }}</div>
          </div>
          <div class="kpi-card">
            <div class="kpi-label"><span>{{ tr('结算方式') }}</span></div>
            <div class="kpi-value" style="font-size: 20px">{{ tr('授信后付') }}</div>
            <div class="kpi-sub">{{ tr('按账期对账，由财务按团队登记回款') }}</div>
          </div>
        </div>
      </template>

      <div v-else class="kpi-grid-3">
        <div class="kpi-card">
          <div class="kpi-label">
            <span style="display: inline-flex; align-items: center; gap: 5px"><Wallet :size="14" :stroke-width="1.8" /><span>{{ tr('钱包总余额') }}</span></span>
            <ElTag size="small" type="info">{{ wallet?.currency || 'CNY' }}</ElTag>
          </div>
          <ElTooltip :content="formatExactDecimal(wallet?.balance, walletCurrency)">
            <div class="kpi-value num">
              {{ formatSummaryMoney(wallet?.balance, walletCurrency) }}
            </div>
          </ElTooltip>
          <div class="kpi-sub">{{ tr('含已入账充值与历史结算净额') }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">
            <span style="display: inline-flex; align-items: center; gap: 5px">
              <Lock :size="14" :stroke-width="1.8" />
              <span>{{ tr('请求预扣冻结中') }}</span>
              <ContextTip
                :title="tr('什么是预扣冻结？')"
                :summary="tr('预付钱包每次发起模型调用前，会按输出上限临时冻结一笔可用余额；请求正常完成后自动按实际消耗扣款并退回差额。异步图片/视频或批处理任务会在上游完结后自动结清。')"
              />
            </span>
          </div>
          <ElTooltip :content="formatExactDecimal(wallet?.reserved, walletCurrency)">
            <div class="kpi-value num">
              {{ formatSummaryMoney(wallet?.reserved, walletCurrency) }}
            </div>
          </ElTooltip>
          <div class="kpi-sub">{{ tr('在途调用出站前按上界预扣，终态多退少不补') }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('立即可用余额') }}</span></div>
          <ElTooltip :content="formatExactDecimal(wallet?.available, walletCurrency)">
            <div class="kpi-value num" style="color: var(--accent)">
              {{ formatSummaryMoney(wallet?.available, walletCurrency) }}
            </div>
          </ElTooltip>
          <div class="kpi-sub">{{ tr('总余额扣除当前冻结后的可消费额度') }}</div>
        </div>
      </div>
    </template>

    <WalletTools
      v-if="!internal"
      :key="`WalletTools-${contextRevision}`"
      :active="tab === 'wallet'"
      :team="team"
      :tz="tz"
      :wallet-currency="walletCurrency"
      :reload-wallet="load"
      @toast="showToast"
    />

    <template v-if="tab === 'wallet'">
      <ElAlert :closable="false" show-icon type="error" v-if="exportError" style="margin-bottom: 14px">{{ exportError }}</ElAlert>

      <ElDisclosure v-if="reservations.total || resvState || resvPage > 1 || compareDecimalStrings(wallet?.reserved, '0') > 0"
        class="card reservation-history" :open="compareDecimalStrings(wallet?.reserved, '0') > 0 || !!resvState">
        <template #title>{{ tr('预扣冻结记录') }} · {{ tr('{0} 条', [reservations.total]) }}</template>
        <div class="card-header">
          <ContextTip :title="tr('冻结与实扣')" :summary="tr('原冻结金额是请求准入时的临时预留。结算后，未用部分释放，实扣见下方资金流水。已释放表示该笔冻结已解除。待核时扣款金额尚未确定。')" />
          <ElSelect class="reservation-state" :empty-values="[null, undefined]" v-model="resvState" :aria-label="tr('冻结状态筛选')">
            <ElOption value="" :label="tr('全部状态')" />
            <ElOption value="held" :label="tr('临时冻结')" />
            <ElOption value="review" :label="tr('待核')" />
            <ElOption value="settled" :label="tr('已结算')" />
            <ElOption value="released" :label="tr('已释放')" />
          </ElSelect>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table resv-table" table-layout="auto" :data="reservations.items" row-key="requestId">
            <ElTableColumn label="Request ID">
              <template #default="{ row: r }">
                <div class="mono">
                  <ElTooltip :content="tr('点击查看推理详情：{0}', [r.requestId])">
                    <ElButton link class="link-btn mono id-ellipsis"
                    @click="inspectInference(r)">
                      {{ r.requestId }}
                    </ElButton>
                  </ElTooltip>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('模型 / API')">
              <template #default="{ row: r }">
                <ElTooltip :content="r.publicModel || '—'"><div class="mono model-ellipsis">{{ r.publicModel || '—' }}</div></ElTooltip>
                <div style="font-size: 12px; color: var(--text-muted)">{{ r.api || '' }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('原冻结金额')">
              <template #default="{ row: r }">
                <ElTooltip :content="formatExactDecimal(r.amount, r.currency || walletCurrency)">
                  <div class="num" style="white-space: nowrap">
                    {{ formatChargeMoney(r.amount, r.currency || walletCurrency) }}
                  </div>
                </ElTooltip>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('状态')">
              <template #default="{ row: r }"><ElTag size="small" :type="statusBadge(r.state)">{{ statusLabels[r.state] || r.state }}</ElTag></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('原因')">
              <template #default="{ row: r }">
                {{ r.state === 'review' ? tr('待核，尚未确定扣款金额') : r.state === 'settled' ? tr('实扣见资金流水') : r.reason || '—' }}
                <div v-if="r.reason && (r.state === 'review' || r.state === 'settled')">{{ r.reason }}</div>
                <ElButton v-if="r.state === 'review'" class="btn btn-sm" @click="copyBillReport(r)">
                  <Copy :size="13" /> {{ tr('复制报障信息') }} </ElButton>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('时间')">
              <template #default="{ row: r }"><div class="num" style="white-space: nowrap">{{ formatTime(r.createdAt || r.createTime) }}</div></template>
            </ElTableColumn>
            <template #empty>{{ tr('选定条件下暂无预扣冻结记录。') }}</template>
          </ElTable>
        </div>
        <PaginationBar v-model:page="resvPage" v-model:page-size="resvPageSize" :total="reservations.total" />
      </ElDisclosure>

      <div class="card">
        <div class="card-header">
          <h2>{{ tr('资金流水 · 实扣与入账') }}</h2>
          <div style="display: flex; align-items: center; gap: 8px">
            <ElTag size="small" type="info">{{ tr('{0} 条', [entries.total]) }}</ElTag>
            <ElButton class="btn btn-sm" :disabled="exporting.wallet || !windowValid" @click="exportCsv('wallet')">
              <Download :size="13" />
              <span>{{ exporting.wallet ? tr('导出中…') : tr('导出 CSV') }}</span>
            </ElButton>
          </div>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table entries-table" table-layout="auto" :data="entries.items" :row-key="e => `${e.kind}-${e.reference}-${e.createdAt || ''}`">
            <ElTableColumn :label="tr('类型')">
              <template #default="{ row: e }">
                <div style="white-space: nowrap">
                  <ElTag size="small"
                    :type="(e.kind === 'funding' || e.kind === 'recharge' || e.kind === 'bonus' || e.kind === 'referral_bonus' || e.kind === 'checkin_bonus' || e.kind === 'redemption' || e.kind === 'receipt') ? 'success' : e.kind === 'adjustment' ? 'primary' : 'info'">{{ entryKindLabels[e.kind] || e.kind }}</ElTag>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('凭证 / Request ID')">
              <template #default="{ row: e }">
                <div class="mono">
                  <ElTooltip v-if="e.requestId" :content="tr('查看推理详情：{0}', [e.requestId])">
                    <ElButton
                      link class="link-btn mono id-ellipsis" @click="inspectInference(e)">
                      {{ e.requestId }}
                    </ElButton>
                  </ElTooltip>
                  <ElTooltip v-else :content="e.reference"><span class="id-ellipsis">{{ e.reference }}</span></ElTooltip>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('变动金额')">
              <template #default="{ row: e }">
                <div class="num money-cell" style="white-space: nowrap; font-weight: 600" :style="{ color: !String(e.amount || '').startsWith('-') ? 'var(--ok)' : 'var(--text)' }">
                  <ElTooltip :content="formatExactDecimal(e.amount, e.currency || walletCurrency)">
                    <span>
                      {{ !String(e.amount || '').startsWith('-') && !isExactZero(e.amount) ? '+' : '' }}{{ formatChargeMoney(e.amount, e.currency || walletCurrency, { sentinelUnknown: false }) }}
                    </span>
                  </ElTooltip>
                  <ElTooltip v-if="e.amount != null && e.amount !== ''" :content="tr('复制完整精确值 {0}', [e.amount])">
                    <ElButton class="btn btn-ghost btn-sm btn-icon copy-inline-btn" :aria-label="tr('复制精确金额 {0}', [e.amount])"
                      @click="copyExact(e.amount, tr('流水金额'))">
                      <Copy :size="12" />
                    </ElButton>
                  </ElTooltip>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('说明')">
              <template #default="{ row: e }">{{ e.reason || tr('模型调用结算') }}</template>
            </ElTableColumn>
            <ElTableColumn :label="tr('时间')">
              <template #default="{ row: e }"><div class="num" style="white-space: nowrap">{{ formatTime(e.createdAt || e.createTime) }}</div></template>
            </ElTableColumn>
            <template #empty>{{ tr('选定区间内暂无资金流水。') }}</template>
          </ElTable>
        </div>
        <PaginationBar v-model:page="entryPage" v-model:page-size="entryPageSize" :total="entries.total" />
      </div>
    </template>

    <template v-else-if="tab === 'statement'">
      <div class="card" style="margin-bottom: 16px">
        <div class="card-header">
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <span>{{ tr('账期汇总（{0}）', [windowSpec.label]) }}</span>
            <ContextTip
              :title="tr('精确合计与账单舍入金额区别')"
              :summary="tr('每次调用的微小小数按服务端十进制原文累加得到「精确合计」；「账单舍入金额」为按币种小数位做四舍五入后的对账口径。')"
            />
          </h2>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="statement?.totals || []" row-key="currency">
            <ElTableColumn :label="tr('币种')">
              <template #default="{ row: t }"><ElTag size="small" type="primary">{{ t.currency }}</ElTag></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('基础应收')">
              <template #default="{ row: t }"><ElTooltip :content="formatExactDecimal(t.charges, t.currency)"><div class="num">{{ formatSummaryMoney(t.charges, t.currency) }}</div></ElTooltip></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('人工调账')">
              <template #default="{ row: t }">
                <ElTooltip :content="formatExactDecimal(t.adjustments, t.currency)">
                  <div class="num">
                    {{ formatSummaryMoney(t.adjustments, t.currency, { sentinelUnknown: false }) }}
                  </div>
                </ElTooltip>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('精确合计')">
              <template #default="{ row: t }">
                <div class="mono num">
                  <strong>{{ formatDecimalMoney(t.exact, t.currency) }}</strong>
                  <ElButton class="btn btn-ghost btn-sm btn-icon" style="margin-left: 4px" :aria-label="tr('复制精确合计')"
                    @click="copyExact(t.exact, tr('精确合计'))">
                    <Copy :size="12" />
                  </ElButton>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('账单舍入金额')">
              <template #default="{ row: t }">
                <ElTooltip :content="formatExactDecimal(t.rounded, t.currency)">
                  <div class="num">
                    {{ formatSummaryMoney(t.rounded, t.currency, { sentinelUnknown: false }) }}
                  </div>
                </ElTooltip>
              </template>
            </ElTableColumn>
            <template #empty>{{ tr('选定周期内暂无已出账消费。') }}</template>
          </ElTable>
        </div>
      </div>

      <div class="card">
        <div class="card-header"><h2>{{ tr('请求计费状态分布') }}</h2></div>
        <div class="card-body" style="display: flex; flex-wrap: wrap; gap: 10px">
          <div v-for="s in statement?.statuses || []" :key="s.status" class="status-chip">
            <ElTag size="small" :type="statusBadge(s.status)">{{ statusLabels[s.status] || s.status }}</ElTag>
            <strong class="num">{{ formatInt(s.requests) }}</strong>
          </div>
          <div v-if="!(statement?.statuses || []).length" class="empty-state" style="width: 100%">{{ tr('暂无状态数据') }}</div>
        </div>
      </div>
    </template>

    <template v-else-if="tab === 'requests'">
      <ElAlert :closable="false" show-icon type="error" v-if="exportError" style="margin-bottom: 14px">{{ exportError }}</ElAlert>
      <FirstRequestTip v-if="initialFilter.requestId && !guideCollapsed" :guide="guide" :title="internal ? tr('核对用量') : tr('核对首笔账单')" chapter="first-bill"
        :complete="canConfirm" @confirm="guide.confirm(linkedReceipt)">
        <span v-if="internal">{{ tr('复制请求号，在用量明细中核对模型、协议和用量。') }}</span>
        <span v-else-if="linkedReceipt?.billingMode === 'POSTPAID'">{{ tr('核对请求号、用量和出账金额。后付回款按团队登记。') }}</span>
        <span v-else-if="linkedReceipt?.billingMode === 'PREPAID'">{{ tr('核对请求号、用量、实扣和冻结释放。待核时请保留请求号。') }}</span>
        <span v-else>{{ tr('按请求号核对调用名、协议、用量和费用。') }}</span>
      </FirstRequestTip>
      <div v-if="initialFilter.requestId" class="card card-pad linked-receipt">
        <div class="filter-bar">
          <h3>{{ tr('本次调用') }}</h3>
          <code class="mono">{{ initialFilter.requestId }}</code>
          <ElTag size="small" type="info" v-if="demoEnabled && session.mode === 'demo'">{{ tr('演示数据，不实际扣费') }}</ElTag>
          <ElTag size="small" type="info" v-if="linkedReceipt?.credentialKind === 'personal'">{{ tr('个人 Key') }}</ElTag>
          <ElTag size="small" type="info" v-else-if="linkedReceipt?.credentialKind === 'playground'">{{ tr('在线体验') }}</ElTag>
          <ElTag size="small" type="success" v-if="checked">{{ internal ? tr('已核对用量') : tr('已核对账单') }}</ElTag>
        </div>
        <template v-if="linkedReceipt?.ready">
          <div class="filter-bar">
            <strong class="mono">{{ linkedReceipt.publicModel || tr('未知') }}</strong>
            <span class="mono">{{ linkedReceipt.protocol || tr('协议待确认') }}</span>
            <ElTag size="small" type="success" v-if="linkedReceipt.delivered === true">{{ tr('已交付') }}</ElTag>
            <ElTag size="small" type="warning" v-else>{{ tr('交付待确认') }}</ElTag>
            <span class="sub">{{ tr('受理时间') }} {{ receiptTime }}</span>
          </div>
          <div v-if="nativeUsage.length" class="native-usage filter-bar num">
              <ElTooltip v-for="[metric, line] in nativeUsage" :key="metric" :content="metric">
                <span>
                {{ formatNativeMetric(metric) }} {{ fmtNativeQty(line) }} {{ formatNativeUnit(line?.unit) }}
                  <template v-if="!internal && linkedReceipt.saleCurrency && compareDecimalStrings(line?.amount, '0') >= 0">
                    · {{ formatExactDecimal(line.amount, linkedReceipt.saleCurrency) }}
                  </template>
              </span>
              </ElTooltip>
          </div>
          <div v-if="hasTokenUsage" class="receipt-usage num">
            {{ tr('命中 {0} · 未命中 {1} · 缓存写入 {2} · 输出 {3} Token', [
              formatCount(linkedReceipt.cacheHitTokens), formatCount(linkedReceipt.cacheMissTokens),
              formatCount(linkedReceipt.cacheWriteTokens), formatCount(linkedReceipt.outputTokens),
            ]) }}
            <span v-if="knownCount('cacheWrite1hTokens')"> · {{ tr('缓存写入（1 小时）') }} {{ formatCount(linkedReceipt.cacheWrite1hTokens) }}</span>
          </div>
          <div v-else-if="!internal && !nativeUsage.length && linkedReceipt.saleStatus !== 'missing_usage'" class="sub">{{ tr('暂无可核对的 Token 用量。按原生单位计费的请求请查看团队账单分项。') }}</div>
        </template>
        <div v-if="internal" role="status">{{ receiptError || (linkedReceipt?.saleStatus === 'not_billable' ? tr('不计费') : tr('用量待确认')) }}</div>
        <div v-else class="filter-bar">
          <strong role="status" class="num">{{ receiptError || (linkedReceipt?.ready ? requestChargeLabel(linkedReceipt, walletCurrency, formatExactDecimal) : linkedReceipt ? tr('本人暂无可见账单，可能仍在同步') : tr('正在读取费用…')) }}</strong>
          <ElTag size="small" type="info" v-if="linkedReceipt?.saleCurrency">{{ linkedReceipt.saleCurrency }}</ElTag>
          <ElTag size="small" type="info"
            v-if="linkedReceipt?.ready && linkedReceipt.saleStatus !== 'priced' && statusLabels[linkedReceipt.saleStatus]">{{ statusLabels[linkedReceipt.saleStatus] }}</ElTag>
        </div>
        <div v-if="receiptHint" class="sub">{{ receiptHint }}</div>
        <div class="filter-bar receipt-actions">
          <ElButton v-if="receiptError || linkedReceipt" class="btn btn-sm" @click="loadLinkedReceipt">{{ internal ? tr('刷新用量') : tr('刷新费用') }}</ElButton>
          <ElButton v-if="session.user?.showInferenceLogs" class="btn btn-sm"
            @click="inspectInference(linkedReceipt?.requestId ? linkedReceipt : initialFilter)">{{ tr('查看推理详情') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
          <ElButton v-if="receiptError || linkedReceipt" class="btn btn-sm" @click="copyLinkedReport">
            <Copy :size="13" /> {{ tr('复制报障信息') }} </ElButton>
          <a v-if="!session.siteSettings.hideTenantGuide" :href="manualLink('support', session.siteSettings)" target="_blank" rel="noopener noreferrer">
            {{ session.siteSettings.tenantGuideUrl ? tr('查看租户手册') : tr('脱敏报障模板') }}<ArrowUpRight :size="14" :aria-label="tr('新窗口')" />
          </a>
        </div>
      </div>
      <form class="card card-pad bill-lookup" @submit.prevent="lookupBill">
        <div class="filter-bar">
          <label for="bill-request-id">{{ tr('本人请求号') }}</label>
          <ElInput id="bill-request-id" v-model="lookupId" class="mono" placeholder="X-Request-Id" autocomplete="off"
            spellcheck="false" :aria-invalid="invalidLookup" aria-describedby="bill-lookup-hint" />
          <ElButton native-type="submit" class="btn" :disabled="!lookupId.trim() || invalidLookup">{{ internal ? tr('核对用量') : tr('查询本次费用') }}</ElButton>
        </div>
        <div id="bill-lookup-hint" class="sub" role="status">
          {{ invalidLookup ? tr('请填写完整的请求号，勿粘贴密钥或请求正文。') : internal ? tr('仅查本人在当前部门的请求，不受下方分页和时间范围限制。') : tr('仅查本人在当前团队的请求，不受下方团队账单分页和时间范围限制。') }}
        </div>
      </form>
      <div class="card">
        <div class="card-header">
          <h2>{{ internal ? tr('用量明细（{0}）', [windowSpec.label]) : tr('请求计费明细（{0}）', [windowSpec.label]) }}</h2>
          <div style="display: flex; align-items: center; gap: 8px">
            <ElTag size="small" type="info">{{ tr('{0} 条', [requests.total]) }}</ElTag>
            <ElButton v-if="!internal" class="btn btn-sm" :disabled="exporting.requests || !windowValid"
              @click="exportCsv('requests')">
              <Download :size="13" />
              <span>{{ exporting.requests ? tr('导出中…') : tr('导出 CSV') }}</span>
            </ElButton>
          </div>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table req-table" table-layout="auto" :data="requestRows" row-key="key"
            :span-method="detailRowSpan(internal ? 3 : 5)" :row-class-name="requestRowClass" @row-click="toggleRequest">
            <ElTableColumn :label="tr('Request ID / 模型')">
              <template #default="{ row: { item: r, detail } }">
                <div v-if="detail" :id="'usage-' + r.requestId" class="detail-row">
                  <span v-if="!internal && r.status === 'priced'">{{ tr('精确出账金额') }} <strong class="mono">{{ r.amount != null && !isUnknownSentinel(r.amount) ? formatExactDecimal(r.amount, r.currency || 'CNY') : tr('未知') }}</strong>
                    <ElButton :aria-label="tr('复制{0}', [tr('出账金额')])"
                      v-if="r.amount != null && !isUnknownSentinel(r.amount)" class="btn btn-ghost btn-sm btn-icon"
                      @click.stop="copyExact(r.amount, tr('出账金额'))"><Copy :size="11" /></ElButton>
                  </span>
                  <span v-if="!internal">{{ tr('折前刊例：') }} <strong>{{ fmtAmount(r.amountBeforeDiscount, r.currency || 'CNY') }}</strong></span>
                  <span v-if="!internal">{{ tr('优惠减免：') }} <strong>{{ fmtAmount(r.discountAmount, r.currency || 'CNY') }}</strong></span>
                  <span v-if="!internal && r.mode !== 'CONTRACT_NET'">{{ tr('计价折扣') }} <strong>{{ compareDecimalStrings(r.discount, '0') >= 0 ? r.discount : tr('未知') }}</strong></span>
                  <span>{{ tr('缓存写入：') }} <strong>{{ formatCount(r.cacheWriteTokens, tr('未知')) }}</strong></span>
                  <span v-if="!internal">{{ tr('人工调账：') }} <strong>{{ formatMoney(r.adjustment, r.currency || 'CNY') }}</strong></span>
                  <ElButton v-if="internal || r.status === 'priced'" class="btn btn-sm" @click.stop="copyBillReport(r)">
                    <Copy :size="13" /> {{ tr('复制报障信息') }} </ElButton>
                  <ElButton class="btn btn-sm" style="margin-left: auto" @click.stop="inspectInference(r)">{{ tr('查看推理详情') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                </div>
                <template v-else>
                  <ElButton link class="mono req-id-head" :aria-expanded="expandedId === r.requestId"
                    :aria-controls="'usage-' + r.requestId">
                    <ChevronDown v-if="expandedId === r.requestId" :size="13" :stroke-width="2" style="color: var(--text-muted); flex-shrink: 0" />
                    <ChevronRight v-else :size="13" :stroke-width="2" style="color: var(--text-muted); flex-shrink: 0" />
                    <ElTooltip :content="r.requestId"><span class="id-ellipsis req-id-ell">{{ r.requestId }}</span></ElTooltip>
                  </ElButton>
                  <ElTooltip :content="r.publicModel || '—'"><div class="mono model-ellipsis" style="padding-left: 18px; font-size: 12px; color: var(--text-muted)">{{ r.publicModel || '—' }}</div></ElTooltip>
                </template>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('用量摘要')">
              <template #default="{ row: { item: r } }">
                <div class="num usage-summary-cell">
                  <template v-if="r.nativeLines && Object.keys(r.nativeLines).length">
                    <ElTooltip v-for="(line, key) in r.nativeLines" :key="key" :content="`${key} (${line.unit})`">
                      <ElTag size="small" type="info"
                      style="margin: 0 4px 3px 0">
                        {{ tr('{0}：{1} {2}', [formatNativeMetric(key), fmtNativeQty(line), formatNativeUnit(line.unit)]) }}
                      </ElTag>
                    </ElTooltip>
                  </template>
                  <template v-else-if="r.outputTokens != null || r.cacheMissTokens != null"> {{ tr('命中 {0} · 未命中 {1} · 输出 {2} Token', [formatCount(r.cacheHitTokens, tr('未知')), formatCount(r.cacheMissTokens, tr('未知')), formatCount(r.outputTokens, tr('未知'))]) }}
                  </template>
                  <template v-else>
                    <span style="color: var(--text-muted)">{{ tr('等待用量回报') }}</span>
                    <ElButton link class="link-btn" style="margin-left: 6px; font-size: 12px"
                      @click.stop="emit('navigate', 'tasks', { requestId: r.requestId, model: r.publicModel, from: windowSpec.from, to: windowSpec.to })">{{ tr('查看异步任务') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                  </template>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="!internal" :label="tr('计价 / 状态')">
              <template #default="{ row: { item: r } }">
                <div class="badge-stack">
                  <ElTag size="small" type="info">{{ priceModeLabels[r.mode] || r.mode || '—' }}</ElTag>
                  <ElTag size="small" :type="statusBadge(r.status)">{{ statusLabels[r.status] || r.status }}</ElTag>
                  <ElButton v-if="r.status !== 'priced'" class="btn btn-sm" @click.stop="copyBillReport(r)">
                    <Copy :size="13" /> {{ tr('复制报障信息') }} </ElButton>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="!internal" :label="tr('出账金额')">
              <template #default="{ row: { item: r } }">
                <ElTooltip :content="r.status === 'priced' && !isUnknownSentinel(r.amount) ? formatExactDecimal(r.amount, r.currency || 'CNY') : ''" :disabled="r.status !== 'priced' || isUnknownSentinel(r.amount)">
                  <div class="num" style="white-space: nowrap; font-weight: 600">
                    {{ r.status === 'priced' ? (isUnknownSentinel(r.amount) ? tr('未知') : formatChargeMoney(r.amount, r.currency || 'CNY')) : r.status === 'not_billable' ? tr('不计费') : tr('待核') }}
                  </div>
                </ElTooltip>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('受理时间')">
              <template #default="{ row: { item: r } }"><div class="num" style="white-space: nowrap; color: var(--text-secondary)">{{ formatTime(r.acceptedAt) }}</div></template>
            </ElTableColumn>
            <template #empty>{{ internal ? tr('选定周期内暂无用量记录。') : tr('选定周期内暂无请求计费明细。') }}</template>
          </ElTable>
        </div>
        <PaginationBar v-model:page="reqPage" v-model:page-size="reqPageSize" :total="requests.total" />
      </div>
    </template>

    <!-- Redemption Code Modal -->
    <EditorDialog v-if="!internal" ref="redeemDialog" class="modal" @close="clearRedeem"
      @cancel="!redeeming && redeemDialog?.close()">
      <form class="modal-inner" @submit.prevent="submitRedeem">
        <div class="modal-header">
          <h3><Gift :size="15" style="vertical-align: -2px; margin-right: 6px; color: var(--accent)" />{{ tr('兑换码自助充值') }}</h3>
          <LanguageSwitch />
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" :disabled="redeeming"
            @click="redeemDialog?.close()"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <ElAlert :closable="false" show-icon type="warning" v-if="modelWarning">{{ modelWarning }}</ElAlert>
          <ElAlert :closable="false" show-icon type="info" style="margin: 0"> {{ tr('兑换金额将实时入账至') }} <strong>{{ team.name }}</strong>{{ tr('预付钱包。') }} <template v-if="demoEnabled && demoCodes && session.mode === 'demo'">{{ tr('演示模式可用测试码：') }} <code class="mono">{{ demoCodes.welcome }}</code> {{ tr('（¥100）或') }} <code class="mono">{{ demoCodes.vip }}</code> {{ tr('（¥500）。') }}</template>
          </ElAlert>
          <div class="field">
            <label>{{ tr('兑换码') }}</label>
            <ElInput v-model="redeemCodeInput" :disabled="redeeming" class="mono"
              :placeholder="demoEnabled && demoCodes && session.mode === 'demo' ? tr('如：{0}', [demoCodes.welcome]) : tr('输入兑换码')"
              required />
          </div>
          <ElAlert :closable="false" show-icon type="error" v-if="redeemError" style="margin: 0">{{ redeemError }}</ElAlert>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" :disabled="redeeming" @click="redeemDialog?.close()">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit" :disabled="redeeming">{{ redeeming ? tr('核销中…') : tr('立即核销入账') }}</ElButton>
        </div>
      </form>
    </EditorDialog>
  </div>
</template>

<style scoped>
.bill-lookup, .linked-receipt { margin-bottom: 12px; overflow-wrap: anywhere; }
#bill-request-id { flex: 1 1 310px; max-width: 410px; }
.bill-lookup .sub { margin-top: 6px; }
.linked-receipt { display: grid; grid-template-columns: minmax(0, 1fr); gap: 10px; font-size: 13px; }
.linked-receipt h3 { margin: 0; font-size: 15px; }
.linked-receipt .sub, .receipt-usage { color: var(--text-secondary); }
.linked-receipt [role="status"] { font-size: 15px; }
.receipt-actions { padding-top: 10px; border-top: 1px solid var(--border-subtle); }
@media (max-width: 680px) {
  .linked-receipt .btn, .bill-lookup .btn, #bill-request-id { min-height: 44px; }
  .receipt-actions a { line-height: 44px; }
}
.kpi-card { min-width: 0; overflow-wrap: anywhere; }
.postpaid-summary { margin-bottom: 16px; }
.postpaid-note { color: var(--text-muted); font-size: 12px; }
p.postpaid-note { margin: 10px 16px 14px; }
.filter-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.field-inline { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; color: var(--text-secondary); }
.status-chip {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 8px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
}
.detail-row {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  align-items: center;
  font-size: 12.5px;
  color: var(--text-secondary);
}
.req-table :deep(.usage-toggle) { cursor: pointer; }
.req-table :deep(.usage-detail td) { background: var(--surface-subtle); }
.id-ellipsis {
  display: block;
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: left;
}
.req-id-head {
  cursor: pointer;
  color: inherit;
  font-size: inherit;
  background: none;
  padding: 0;
  border: 0;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-weight: 500;
  max-width: 220px;
}
.req-id-ell { max-width: 202px; }
.model-ellipsis {
  display: block;
  max-width: 175px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.usage-summary-cell {
  max-width: 265px;
  font-size: 12.5px;
  line-height: 1.5;
}
.badge-stack {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
}
.copy-inline-btn {
  margin-left: 4px;
  opacity: 0.42;
  transition: opacity 140ms ease;
}
:deep(tr:hover .copy-inline-btn),
.copy-inline-btn:focus-visible {
  opacity: 1;
}
.billing-navigation { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.billing-navigation, .reservation-history { margin-bottom: 16px; }
.reservation-state { width: min(220px, 100%); }
.reservation-history :deep(.el-collapse-item__header) { padding-inline: 16px; }
.billing-tabs {
  flex-wrap: wrap;
}
</style>
