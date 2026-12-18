<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ChevronDown, ChevronRight, Copy, CreditCard, Download, Gift, Lock, RefreshCw, Wallet, X } from 'lucide-vue-next'
import BillingOrdersTab from '../components/billing/BillingOrdersTab.vue'
import BillingReferralsTab from '../components/billing/BillingReferralsTab.vue'
import WalletTools from '../components/billing/WalletTools.vue'
import PaginationBar from '../components/PaginationBar.vue'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import ContextTip from '../components/ContextTip.vue'
import { DEMO_MODE_ENABLED, formatInt, formatMoney, formatTime, portalApi, session } from '../api/client.js'
import { contextRange } from '../utils/routeContext.js'
import { copySupportReport } from '../utils/supportReport.js'
import {
  emptyModelReason,
  formatChargeMoney,
  formatCount,
  formatSummaryMoney,
  formatExactDecimal,
  formatNativeMetric,
  formatNativeUnit,
  isExactZero,
  isUnknownSentinel,
  requestChargeLabel,
  resolveTimeRange,
  triggerBlobDownload,
} from '../utils/format.js'

const demoEnabled = DEMO_MODE_ENABLED === true
const demoCodes = session.demo?.redemptionExamples

const props = defineProps({
  team: { type: Object, required: true },
  initialFilter: { type: Object, default: () => ({}) },
})
const emit = defineEmits(['toast', 'navigate', 'inspect-inference'])

// Remount the three long-lived tab components only when account or access changes.
const contextRevision = ref(0)
const orders = ref(null)
const tab = ref(props.initialFilter.requestId || props.initialFilter.from ? 'requests' : 'wallet')
const tz = computed(() => session.timeZone || 'Asia/Shanghai')
const timeRange = ref(contextRange(props.initialFilter, '7d', tz.value))
const billingPresets = ['24h', '7d', '30d', '90d', 'month', 'today', 'yesterday']
const resvState = ref('')
const loading = ref(false)
const wallet = ref(null)
const postpaid = ref(null)
const modelWarning = computed(() => props.team.personal ? emptyModelReason(props.team) : '')
const entries = ref({ items: [], total: 0 })
const reservations = ref({ items: [], total: 0 })
const statement = ref(null)
const requests = ref({ items: [], total: 0 })
const expandedId = ref(props.initialFilter.requestId || '')
const linkedReceipt = ref(null)
const receiptError = ref('')
let receiptRevision = 0

async function loadLinkedReceipt() {
  const requestId = props.initialFilter.requestId
  const revision = ++receiptRevision
  linkedReceipt.value = null
  receiptError.value = ''
  if (!requestId) return
  try {
    const receipt = await portalApi.getRequestBilling(props.team.id, requestId)
    if (revision === receiptRevision) linkedReceipt.value = receipt
  } catch (error) {
    if (revision === receiptRevision) receiptError.value = error.message || '暂时无法读取本次费用'
  }
}
const redeemDialog = ref(null)
const redeemCodeInput = ref('')
const redeeming = ref(false)
const redeemError = ref('')
const resvPage = ref(1)
const resvPageSize = ref(10)
const entryPage = ref(1)
const entryPageSize = ref(10)
const reqPage = ref(1)
const reqPageSize = ref(10)

// CSV Export
const exporting = ref({})
const exportError = ref('')

const walletCurrency = computed(() => wallet.value?.currency || 'CNY')
const creditCurrency = computed(() => wallet.value?.creditCurrency || 'CNY')

async function exportCsv(kind) {
  if (!windowValid.value) {
    emit('toast', '导出时间跨度必须在 93 个自然日以内', 'warn')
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
    emit('toast', `CSV 已开始下载（${res.filename || (kind === 'wallet' ? 'wallet-entries.csv' : 'team-requests.csv')}）`)
  } catch (e) {
    if (context !== contextRevision.value) return
    exportError.value = e.message || '导出 CSV 失败'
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
  const row = requests.value.items.find(item => item.requestId === requestId)
  const receipt = linkedReceipt.value
  const status = receipt?.holdState === 'review' ? 'review' : receipt?.saleStatus
  return copyBillReport(row || { requestId, publicModel: props.initialFilter.model }, status || row?.status || 'receipt_unavailable')
}

const lists = [
  ['wallet/entries', entries, entryPage, entryPageSize],
  ['wallet/reservations', reservations, resvPage, resvPageSize],
  ['billing/requests', requests, reqPage, reqPageSize],
]
const revisions = new Map()
let revision = 0

async function readPage([resource, data, page, size]) {
  const version = (revisions.get(resource) || 0) + 1
  revisions.set(resource, version)
  if (!windowValid.value) return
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
    emit('toast', '账单查询跨度需在 1 到 93 个自然日内', 'danger')
    return
  }
  loading.value = true
  try {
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
  } catch (e) {
    if (version === revision) emit('toast', e.message, 'danger')
  } finally {
    if (version === revision) loading.value = false
  }
}

const statusLabels = {
  held: '临时冻结',
  settled: '已结算',
  released: '已释放',
  priced: '已出账',
  awaiting_usage: '待回报用量',
  awaiting_outcome: '待终态',
  review: '待核',
  review_undelivered: '未交付待核',
  missing_price: '缺价待核',
  missing_team: '团队待核',
  conflicting_records: '记录冲突',
  not_billable: '不计费',
}

const entryKindLabels = {
  funding: '充值入账',
  recharge: '在线充值',
  bonus: '满赠入账',
  referral_bonus: '邀请返佣',
  checkin_bonus: '签到赠金',
  redemption: '兑换入账',
  sale: '调用实扣',
  adjustment: '人工调账',
  refund: '退款退回',
  receipt: '回款登记',
}

const priceModeLabels = {
  FIXED_LIST: '刊例价',
  ENDPOINT_LIST: '随渠道刊例价',
  CONTRACT_NET: '合同净价',
  PURCHASE_MARKUP: '采购加成',
}

function statusBadge(status) {
  if (status === 'priced' || status === 'settled' || status === 'released') return 'badge-ok'
  if (status === 'held' || status === 'awaiting_usage' || status === 'awaiting_outcome') return 'badge-warn'
  if (status === 'review' || status === 'conflicting_records') return 'badge-danger'
  return ''
}

function fmtAmount(val, currency = 'CNY') {
  if (val == null || val === '' || isUnknownSentinel(val)) return '未知'
  return formatMoney(val, currency)
}

function fmtNativeQty(line) {
  if (!line || line.quantity == null) return '未知'
  const raw = String(line.quantity)
  if (raw.includes('.') || line.unit === 'PER_SECOND' || line.unit === 'second') return raw
  return formatInt(line.quantity)
}

async function copyExact(val, label = '精确数值') {
  try {
    await navigator.clipboard.writeText(String(val))
    emit('toast', `已复制${label}：${val}`)
  } catch {
    emit('toast', '复制失败', 'warn')
  }
}

function clearRedeem() {
  if (redeemDialog.value?.open) return
  redeemCodeInput.value = ''
  redeemError.value = ''
}

function openRedeem() {
  if (redeeming.value || props.team.billingMode === 'POSTPAID') return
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
      redeemError.value = '实时后端尚未开放兑换码核销接口'
      return
    }
    redeemDialog.value?.close()
    await load()
    if (context !== contextRevision.value) return
    emit('toast', `核销成功！已入账 ${formatMoney(res.amount, res.currency || 'CNY')}（${res.label || '兑换码'}）`, 'ok')
  } catch (e) {
    if (context !== contextRevision.value) return
    redeemError.value = e.message || '核销失败'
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
watch([
  () => props.team.id,
  () => props.team.teamAdmin,
  () => props.team.billingMode,
  () => session.mode,
  () => session.user?.id,
], () => {
  invalidateContext()
  wallet.value = null
  statement.value = null
  postpaid.value = null
  exportError.value = ''
  resetAndLoad()
  loadLinkedReceipt()
})

function showToast(...args) {
  emit('toast', ...args)
}

</script>

<template>
  <div>
    <div v-if="modelWarning" class="alert alert-warn" role="status">{{ modelWarning }}</div>
    <div class="page-head">
      <div>
        <h1>钱包与账单</h1>
        <p>查看预付余额或后付授信额度、冻结预扣、账期对账单及每笔请求的精确分项计费（统计时区：{{ tz }}）。</p>
      </div>
      <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
        <TimeRangePicker
          v-model="timeRange"
          :presets="billingPresets"
          :time-zone="tz"
          :max-days="93"
          @change="resetAndLoad"
        />
        <button v-if="team.billingMode !== 'POSTPAID'" class="btn" :class="{ 'btn-primary': !modelWarning }" type="button" @click="orders?.openRechargeModal()">
          <CreditCard :size="14" :stroke-width="1.8" />
          <span>在线充值</span>
        </button>
        <button v-if="team.billingMode !== 'POSTPAID'" class="btn" type="button" :disabled="redeeming" @click="openRedeem">
          <Gift :size="14" :stroke-width="1.8" />
          <span>兑换码充值</span>
        </button>
        <button class="btn" type="button" @click="load" :disabled="loading || !windowValid">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ loading ? '加载中…' : '刷新' }}</span>
        </button>
      </div>
    </div>

    <!-- Keep polling, filters and drafts alive when only the selected tab changes. -->
    <BillingOrdersTab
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
      @navigate="(...args) => emit('navigate', ...args)"
    >
      <div class="tabs billing-tabs" style="margin-bottom: 16px">
        <button class="tab-btn" :class="{ active: tab === 'wallet' }" type="button" @click="tab = 'wallet'">{{ team.billingMode === 'POSTPAID' ? '团队授信与回款' : '钱包与预扣冻结' }}</button>
        <button class="tab-btn" :class="{ active: tab === 'orders' }" type="button" @click="tab = 'orders'">充值订单</button>
        <button class="tab-btn" :class="{ active: tab === 'referrals' }" type="button" @click="tab = 'referrals'">邀请返佣</button>
        <button class="tab-btn" :class="{ active: tab === 'statement' }" type="button" @click="tab = 'statement'">账期汇总</button>
        <button class="tab-btn" :class="{ active: tab === 'requests' }" type="button" @click="tab = 'requests'">请求计费明细</button>
      </div>
    </BillingOrdersTab>

    <BillingReferralsTab
      :key="`BillingReferralsTab-${contextRevision}`"
      :active="tab === 'referrals'"
      @toast="showToast"
      @copy="copyExact"
    />

    <section v-if="team.billingMode === 'POSTPAID' && (tab === 'wallet' || tab === 'statement')" class="card postpaid-summary">
      <div class="card-header">
        <h2>后付对账 · 团队累计</h2>
        <ContextTip title="团队累计与账期汇总" summary="回款按团队和币种登记，无法分摊到单个账期。下表不随日期筛选变化。应收包含已归档净额，调整只列尚未归档的调账。已出账金额加上调整、减去已收款后的正差额为未收欠款。待核笔数另列。" />
      </div>
      <div v-if="postpaid?.length" class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>币种</th>
              <th>应收</th>
              <th>调整</th>
              <th>已收</th>
              <th>未收欠款</th>
              <th>待核（笔）</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in postpaid" :key="row.currency">
              <td>{{ row.currency || '币种待核' }}</td>
              <td class="num" :title="row.currency ? formatExactDecimal(row.receivable, row.currency) : ''">
                {{ row.currency ? formatSummaryMoney(row.receivable, row.currency, { sentinelUnknown: false }) : '—' }}
                <div v-if="row.currency && row.archivedNet != null && !isExactZero(row.archivedNet)" class="postpaid-note"
                  :title="formatExactDecimal(row.archivedNet, row.currency)">
                  含已归档净额 {{ formatSummaryMoney(row.archivedNet, row.currency, { sentinelUnknown: false }) }}
                </div>
              </td>
              <td class="num" :title="row.currency ? formatExactDecimal(row.adjustment, row.currency) : ''">{{ row.currency ? formatSummaryMoney(row.adjustment, row.currency, { sentinelUnknown: false }) : '—' }}</td>
              <td class="num" :title="row.currency ? formatExactDecimal(row.received, row.currency) : ''">{{ row.currency ? formatSummaryMoney(row.received, row.currency) : '—' }}</td>
              <td class="num"><strong :title="row.currency ? formatExactDecimal(row.outstanding, row.currency) : ''">{{ row.currency ? formatSummaryMoney(row.outstanding, row.currency) : '—' }}</strong></td>
              <td class="num">{{ formatInt(row.pendingCount) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else class="empty-state" role="status">{{ loading ? '读取中…' : postpaid ? '暂无后付账款。' : '团队累计暂不可用，请刷新重试。' }}</div>
      <p class="postpaid-note">已出账仅表示产生应收。回款按团队和币种登记，以上累计不随账期筛选变化。</p>
    </section>

    <template v-if="tab === 'wallet'">
      <template v-if="team.billingMode === 'POSTPAID'">
        <div class="kpi-grid-3" style="margin-bottom: 16px">
          <div class="kpi-card">
            <div class="kpi-label">
              <span style="display: inline-flex; align-items: center; gap: 5px"><CreditCard :size="14" :stroke-width="1.8" /><span>授信额度上限</span></span>
              <span class="badge badge-info">{{ wallet?.creditCurrency || wallet?.currency || 'CNY' }}</span>
            </div>
            <div class="kpi-value num" :title="isUnknownSentinel(wallet?.creditLimit) ? '无限制' : formatExactDecimal(wallet.creditLimit, creditCurrency)">
              {{ isUnknownSentinel(wallet?.creditLimit) ? '无限制' : formatSummaryMoney(wallet.creditLimit, creditCurrency) }}
            </div>
            <div class="kpi-sub">授信后付模式调用前不冻结预付钱包</div>
          </div>
          <div class="kpi-card">
            <div class="kpi-label"><span>当前已用授信</span></div>
            <div class="kpi-value num" :title="formatExactDecimal(wallet?.creditUsed, creditCurrency)">{{ formatSummaryMoney(wallet?.creditUsed, creditCurrency) }}</div>
            <div class="kpi-sub">已用授信以团队授信规则为准</div>
          </div>
          <div class="kpi-card">
            <div class="kpi-label"><span>结算方式</span></div>
            <div class="kpi-value" style="font-size: 20px">授信后付</div>
            <div class="kpi-sub">按账期对账，由财务按团队登记回款</div>
          </div>
        </div>
      </template>

      <div v-else class="kpi-grid-3">
        <div class="kpi-card">
          <div class="kpi-label">
            <span style="display: inline-flex; align-items: center; gap: 5px"><Wallet :size="14" :stroke-width="1.8" /><span>钱包总余额</span></span>
            <span class="badge">{{ wallet?.currency || 'CNY' }}</span>
          </div>
          <div class="kpi-value num" :title="formatExactDecimal(wallet?.balance, walletCurrency)">
            {{ formatSummaryMoney(wallet?.balance, walletCurrency) }}
          </div>
          <div class="kpi-sub">含已入账充值与历史结算净额</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">
            <span style="display: inline-flex; align-items: center; gap: 5px">
              <Lock :size="14" :stroke-width="1.8" />
              <span>请求预扣冻结中</span>
              <ContextTip
                title="什么是预扣冻结？"
                summary="预付钱包每次发起模型调用前，会按输出上限临时冻结一笔可用余额；请求正常完成后自动按实际消耗扣款并退回差额。异步图片/视频或批处理任务会在上游完结后自动结清。"
              />
            </span>
          </div>
          <div class="kpi-value num" :title="formatExactDecimal(wallet?.reserved, walletCurrency)">
            {{ formatSummaryMoney(wallet?.reserved, walletCurrency) }}
          </div>
          <div class="kpi-sub">在途调用出站前按上界预扣，终态多退少不补</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>立即可用余额</span></div>
          <div class="kpi-value num" style="color: var(--accent)" :title="formatExactDecimal(wallet?.available, walletCurrency)">
            {{ formatSummaryMoney(wallet?.available, walletCurrency) }}
          </div>
          <div class="kpi-sub">总余额扣除当前冻结后的可消费额度</div>
        </div>
      </div>
    </template>

    <WalletTools
      :key="`WalletTools-${contextRevision}`"
      :active="tab === 'wallet'"
      :team="team"
      :tz="tz"
      :wallet-currency="walletCurrency"
      :reload-wallet="load"
      @toast="showToast"
    />

    <template v-if="tab === 'wallet'">
      <div v-if="exportError" class="alert alert-danger" style="margin-bottom: 14px">{{ exportError }}</div>

      <div class="card" style="margin-bottom: 16px">
        <div class="card-header">
          <h2>预扣冻结记录</h2>
          <ContextTip title="冻结与实扣" summary="原冻结金额是请求准入时的临时预留。结算后，未用部分释放，实扣见下方资金流水。已释放表示该笔冻结已解除。待核时扣款金额尚未确定。" />
          <div style="display: flex; align-items: center; gap: 8px">
            <select v-model="resvState" class="select" style="width: auto; height: 30px; font-size: 12px" aria-label="冻结状态筛选">
              <option value="">全部状态</option>
              <option value="held">临时冻结</option>
              <option value="review">待核</option>
              <option value="settled">已结算</option>
              <option value="released">已释放</option>
            </select>
            <span class="badge">{{ reservations.total }} 条</span>
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table resv-table">
            <thead>
              <tr>
                <th>Request ID</th>
                <th>模型 / API</th>
                <th>原冻结金额</th>
                <th>状态</th>
                <th>原因</th>
                <th>时间</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r in reservations.items" :key="r.requestId">
                <td class="mono">
                  <button
                    class="link-btn mono id-ellipsis"
                    type="button"
                    :title="`点击查看推理详情：${r.requestId}`"
                    @click="inspectInference(r)"
                  >
                    {{ r.requestId }}
                  </button>
                </td>
                <td>
                  <div class="mono model-ellipsis" :title="r.publicModel || '—'">{{ r.publicModel || '—' }}</div>
                  <div style="font-size: 12px; color: var(--text-muted)">{{ r.api || '' }}</div>
                </td>
                <td class="num" style="white-space: nowrap" :title="formatExactDecimal(r.amount, r.currency || walletCurrency)">
                  {{ formatChargeMoney(r.amount, r.currency || walletCurrency) }}
                </td>
                <td><span class="badge" :class="statusBadge(r.state)">{{ statusLabels[r.state] || r.state }}</span></td>
                <td>{{ r.state === 'review' ? '待核，尚未确定扣款金额' : r.state === 'settled' ? '实扣见资金流水' : r.reason || '—' }}
                  <div v-if="r.reason && (r.state === 'review' || r.state === 'settled')">{{ r.reason }}</div>
                  <button v-if="r.state === 'review'" type="button" class="btn btn-sm" @click="copyBillReport(r)">
                    <Copy :size="13" /> 复制报障信息
                  </button>
                </td>
                <td class="num" style="white-space: nowrap">{{ formatTime(r.createdAt || r.createTime) }}</td>
              </tr>
              <tr v-if="!reservations.items.length">
                <td colspan="6" class="empty-state">选定条件下暂无预扣冻结记录。</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="resvPage" v-model:page-size="resvPageSize" :total="reservations.total" />
      </div>

      <div class="card">
        <div class="card-header">
          <h2>资金流水 · 实扣与入账</h2>
          <div style="display: flex; align-items: center; gap: 8px">
            <span class="badge">{{ entries.total }} 条</span>
            <button class="btn btn-sm" type="button" :disabled="exporting.wallet || !windowValid" @click="exportCsv('wallet')">
              <Download :size="13" />
              <span>{{ exporting.wallet ? '导出中…' : '导出 CSV' }}</span>
            </button>
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table entries-table">
            <thead>
              <tr>
                <th>类型</th>
                <th>凭证 / Request ID</th>
                <th>变动金额</th>
                <th>说明</th>
                <th>时间</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="e in entries.items" :key="`${e.kind}-${e.reference}-${e.createdAt || ''}`">
                <td style="white-space: nowrap"><span class="badge" :class="(e.kind === 'funding' || e.kind === 'recharge' || e.kind === 'bonus' || e.kind === 'referral_bonus' || e.kind === 'checkin_bonus' || e.kind === 'redemption' || e.kind === 'receipt') ? 'badge-ok' : e.kind === 'adjustment' ? 'badge-info' : ''">{{ entryKindLabels[e.kind] || e.kind }}</span></td>
                <td class="mono">
                  <button
                    v-if="e.requestId"
                    class="link-btn mono id-ellipsis"
                    type="button"
                    :title="`查看推理详情：${e.requestId}`"
                    @click="inspectInference(e)"
                  >
                    {{ e.requestId }}
                  </button>
                  <span v-else class="id-ellipsis" :title="e.reference">{{ e.reference }}</span>
                </td>
                <td class="num money-cell" style="white-space: nowrap; font-weight: 600" :style="{ color: !String(e.amount || '').startsWith('-') ? 'var(--ok)' : 'var(--text)' }">
                  <span :title="formatExactDecimal(e.amount, e.currency || walletCurrency)">
                    {{ !String(e.amount || '').startsWith('-') && !isExactZero(e.amount) ? '+' : '' }}{{ formatChargeMoney(e.amount, e.currency || walletCurrency, { sentinelUnknown: false }) }}
                  </span>
                  <button
                    v-if="e.amount != null && e.amount !== ''"
                    type="button"
                    class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                    :title="`复制完整精确值 ${e.amount}`"
                    :aria-label="`复制精确金额 ${e.amount}`"
                    @click="copyExact(e.amount, '流水金额')"
                  >
                    <Copy :size="12" />
                  </button>
                </td>
                <td>{{ e.reason || '模型调用结算' }}</td>
                <td class="num" style="white-space: nowrap">{{ formatTime(e.createdAt || e.createTime) }}</td>
              </tr>
              <tr v-if="!entries.items.length">
                <td colspan="5" class="empty-state">选定区间内暂无资金流水。</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="entryPage" v-model:page-size="entryPageSize" :total="entries.total" />
      </div>
    </template>

    <template v-else-if="tab === 'statement'">
      <div class="card" style="margin-bottom: 16px">
        <div class="card-header">
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <span>账期汇总（{{ windowSpec.label }}）</span>
            <ContextTip
              title="精确合计与账单舍入金额区别"
              summary="每次调用的微小小数按服务端十进制原文累加得到「精确合计」；「账单舍入金额」为按币种小数位做四舍五入后的对账口径。"
            />
          </h2>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>币种</th>
                <th>基础应收</th>
                <th>人工调账</th>
                <th>精确合计</th>
                <th>账单舍入金额</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="t in statement?.totals || []" :key="t.currency">
                <td><span class="badge badge-brand">{{ t.currency }}</span></td>
                <td class="num" :title="formatExactDecimal(t.charges, t.currency)">{{ formatSummaryMoney(t.charges, t.currency) }}</td>
                <td class="num" :title="formatExactDecimal(t.adjustments, t.currency)">{{ formatSummaryMoney(t.adjustments, t.currency, { sentinelUnknown: false }) }}</td>
                <td class="mono num">
                  <strong>{{ formatExactDecimal(t.exact, t.currency) }}</strong>
                  <button type="button" class="btn btn-ghost btn-sm btn-icon" style="margin-left: 4px" title="复制精确合计" @click="copyExact(t.exact, '精确合计')">
                    <Copy :size="12" />
                  </button>
                </td>
                <td class="num" :title="formatExactDecimal(t.rounded, t.currency)">{{ formatSummaryMoney(t.rounded, t.currency, { sentinelUnknown: false }) }}</td>
              </tr>
              <tr v-if="!(statement?.totals || []).length">
                <td colspan="5" class="empty-state">选定周期内暂无已出账消费。</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <div class="card">
        <div class="card-header"><h2>请求计费状态分布</h2></div>
        <div class="card-body" style="display: flex; flex-wrap: wrap; gap: 10px">
          <div v-for="s in statement?.statuses || []" :key="s.status" class="status-chip">
            <span class="badge" :class="statusBadge(s.status)">{{ statusLabels[s.status] || s.status }}</span>
            <strong class="num">{{ formatInt(s.requests) }}</strong>
          </div>
          <div v-if="!(statement?.statuses || []).length" class="empty-state" style="width: 100%">暂无状态数据</div>
        </div>
      </div>
    </template>

    <template v-else-if="tab === 'requests'">
      <div v-if="exportError" class="alert alert-danger" style="margin-bottom: 14px">{{ exportError }}</div>
      <div v-if="initialFilter.requestId" class="card card-pad" style="margin-bottom: 12px">
        <h3>本次调用 <span v-if="initialFilter.model" class="mono">{{ initialFilter.model }}</span></h3>
        <div class="filter-bar" style="margin-top: 8px">
          <span class="mono" style="overflow-wrap: anywhere">{{ initialFilter.requestId }}</span>
          <strong role="status" :title="!receiptError && linkedReceipt?.ready ? requestChargeLabel(linkedReceipt, walletCurrency, formatExactDecimal) : ''">{{ receiptError || (linkedReceipt?.ready ? requestChargeLabel(linkedReceipt, walletCurrency) : linkedReceipt ? '本人暂无可见账单，可能仍在同步' : '正在读取费用…') }}</strong>
          <button v-if="receiptError || linkedReceipt" type="button" class="btn btn-sm" @click="loadLinkedReceipt">刷新费用</button>
          <button type="button" class="btn btn-sm" @click="inspectInference(initialFilter)">查看推理详情</button>
          <button v-if="receiptError || linkedReceipt" type="button" class="btn btn-sm" @click="copyLinkedReport">
            <Copy :size="13" /> 复制报障信息
          </button>
        </div>
      </div>
      <div class="card">
        <div class="card-header">
          <h2>请求计费明细（{{ windowSpec.label }}）</h2>
          <div style="display: flex; align-items: center; gap: 8px">
            <span class="badge">{{ requests.total }} 条</span>
            <button class="btn btn-sm" type="button" :disabled="exporting.requests || !windowValid" @click="exportCsv('requests')">
              <Download :size="13" />
              <span>{{ exporting.requests ? '导出中…' : '导出 CSV' }}</span>
            </button>
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table req-table">
            <thead>
              <tr>
                <th>Request ID / 模型</th>
                <th>用量摘要</th>
                <th>计价 / 状态</th>
                <th style="text-align: right">出账金额</th>
                <th style="text-align: right">受理时间</th>
              </tr>
            </thead>
            <tbody>
              <template v-for="r in requests.items" :key="r.requestId">
                <tr style="cursor: pointer" @click="expandedId = expandedId === r.requestId ? '' : r.requestId">
                  <td>
                    <div class="mono req-id-head">
                      <ChevronDown v-if="expandedId === r.requestId" :size="13" :stroke-width="2" style="color: var(--text-muted); flex-shrink: 0" />
                      <ChevronRight v-else :size="13" :stroke-width="2" style="color: var(--text-muted); flex-shrink: 0" />
                      <span class="id-ellipsis req-id-ell" :title="r.requestId">{{ r.requestId }}</span>
                    </div>
                    <div class="mono model-ellipsis" style="padding-left: 18px; font-size: 12px; color: var(--text-muted)" :title="r.publicModel || '—'">{{ r.publicModel || '—' }}</div>
                  </td>
                  <td class="num usage-summary-cell">
                    <template v-if="r.nativeLines && Object.keys(r.nativeLines).length">
                      <span v-for="(line, key) in r.nativeLines" :key="key" class="badge" style="margin: 0 4px 3px 0" :title="`${key} (${line.unit})`">
                        {{ formatNativeMetric(key) }}：{{ fmtNativeQty(line) }} {{ formatNativeUnit(line.unit) }}
                      </span>
                    </template>
                    <template v-else-if="r.outputTokens != null || r.cacheMissTokens != null">
                      命中 {{ formatCount(r.cacheHitTokens, '未知') }} · 未命中 {{ formatCount(r.cacheMissTokens, '未知') }} · 输出 {{ formatCount(r.outputTokens, '未知') }}
                    </template>
                    <template v-else>
                      <span style="color: var(--text-muted)">等待用量回报</span>
                      <button class="link-btn" style="margin-left: 6px; font-size: 12px" type="button" @click.stop="emit('navigate', 'tasks', { requestId: r.requestId, model: r.publicModel, from: windowSpec.from, to: windowSpec.to })">查看异步任务 →</button>
                    </template>
                  </td>
                  <td>
                    <div class="badge-stack">
                      <span class="badge">{{ priceModeLabels[r.mode] || r.mode || '—' }}</span>
                      <span class="badge" :class="statusBadge(r.status)">{{ statusLabels[r.status] || r.status }}</span>
                      <button v-if="r.status !== 'priced'" type="button" class="btn btn-sm" @click.stop="copyBillReport(r)">
                        <Copy :size="13" /> 复制报障信息
                      </button>
                    </div>
                  </td>
                  <td class="num" style="text-align: right; white-space: nowrap; font-weight: 600" :title="r.status === 'priced' && !isUnknownSentinel(r.amount) ? formatExactDecimal(r.amount, r.currency || 'CNY') : ''">
                    {{ r.status === 'priced' ? (isUnknownSentinel(r.amount) ? '未知' : formatChargeMoney(r.amount, r.currency || 'CNY')) : r.status === 'not_billable' ? '不计费' : '待核' }}
                  </td>
                  <td class="num" style="text-align: right; white-space: nowrap; color: var(--text-secondary)">{{ formatTime(r.acceptedAt) }}</td>
                </tr>
                <tr v-if="expandedId === r.requestId">
                  <td colspan="5" style="background: var(--surface-subtle)">
                    <div class="detail-row">
                      <span v-if="r.status === 'priced'">精确出账金额 <strong class="mono">{{ r.amount != null && !isUnknownSentinel(r.amount) ? formatExactDecimal(r.amount, r.currency || 'CNY') : '未知' }}</strong>
                        <button v-if="r.amount != null && !isUnknownSentinel(r.amount)" type="button" class="btn btn-ghost btn-sm btn-icon" @click.stop="copyExact(r.amount, '出账金额')"><Copy :size="11" /></button>
                      </span>
                      <span>折前刊例：<strong>{{ fmtAmount(r.amountBeforeDiscount, r.currency || 'CNY') }}</strong></span>
                      <span>优惠减免：<strong>{{ fmtAmount(r.discountAmount, r.currency || 'CNY') }}</strong></span>
                      <span>计价折扣 <strong>{{ r.discount ?? '净价/原价' }}</strong></span>
                      <span>缓存写入：<strong>{{ formatCount(r.cacheWriteTokens, '未知') }}</strong></span>
                      <span>人工调账：<strong>{{ formatMoney(r.adjustment, r.currency || 'CNY') }}</strong></span>
                      <button v-if="r.status === 'priced'" type="button" class="btn btn-sm" @click.stop="copyBillReport(r)">
                        <Copy :size="13" /> 复制报障信息
                      </button>
                      <button type="button" class="btn btn-sm" style="margin-left: auto" @click.stop="inspectInference(r)">查看推理详情</button>
                    </div>
                  </td>
                </tr>
              </template>
              <tr v-if="!requests.items.length">
                <td colspan="5" class="empty-state">选定周期内暂无请求计费明细。</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="reqPage" v-model:page-size="reqPageSize" :total="requests.total" />
      </div>
    </template>

    <!-- Redemption Code Modal -->
    <dialog ref="redeemDialog" class="modal" @close="clearRedeem" @click.self="redeemDialog?.close()">
      <form class="modal-inner" @submit.prevent="submitRedeem">
        <div class="modal-header">
          <h3><Gift :size="15" style="vertical-align: -2px; margin-right: 6px; color: var(--accent)" />兑换码自助充值</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" @click="redeemDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div v-if="modelWarning" class="alert alert-warn">{{ modelWarning }}</div>
          <div class="alert alert-info" style="margin: 0">
            兑换金额将实时入账至 <strong>{{ team.name }}</strong> 预付钱包。<template v-if="demoEnabled && demoCodes && session.mode === 'demo'">演示模式可用测试码：<code class="mono">{{ demoCodes.welcome }}</code>（¥100）或 <code class="mono">{{ demoCodes.vip }}</code>（¥500）。</template>
          </div>
          <div class="field">
            <label>兑换码</label>
            <input v-model="redeemCodeInput" class="input mono" :placeholder="demoEnabled && demoCodes && session.mode === 'demo' ? `如 ${demoCodes.welcome}` : '输入兑换码'" required />
          </div>
          <p v-if="redeemError" class="alert alert-danger" style="margin: 0">{{ redeemError }}</p>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="redeemDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit" :disabled="redeeming">{{ redeeming ? '核销中…' : '立即核销入账' }}</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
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
.req-table th,
.req-table td,
.resv-table th,
.resv-table td,
.entries-table th,
.entries-table td {
  padding: 9px 8px;
}
.req-table th,
.resv-table th,
.entries-table th {
  white-space: nowrap;
}
.id-ellipsis {
  display: block;
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: left;
}
.req-id-head {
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
tr:hover .copy-inline-btn,
.copy-inline-btn:focus-visible {
  opacity: 1;
}
.billing-tabs {
  flex-wrap: wrap;
}
</style>
