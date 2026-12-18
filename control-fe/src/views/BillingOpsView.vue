<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Activity, AlertTriangle, Code2, Copy, Download, Eye, RefreshCw, RotateCw, Search, Unlock, X } from 'lucide-vue-next'
import PostpaidSummary from '../components/PostpaidSummary.vue'
import PaginationBar from '../components/PaginationBar.vue'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import ContextTip from '../components/ContextTip.vue'
import { adminSession, controlApi, fmtMoney, fmtTime, hasPerm, uuid } from '../api/client.js'
import { useControlPage } from '../api/useControlPage.js'
import { contextRange } from '../utils/routeContext.js'
import {
  dismissTip, formatBillingStatus, formatChargeMoney, formatExactDecimal, formatSummaryMoney,
  isTipDismissed, isUnknownSentinel, resolveTimeRange, triggerBlobDownload,
} from '../utils/format.js'
import SupplierTabs from '../components/billing/SupplierTabs.vue'
import TaskTabs from '../components/billing/TaskTabs.vue'
import PaymentSettingsTabs from '../components/billing/PaymentSettingsTabs.vue'
import RechargeOrdersTab from '../components/billing/RechargeOrdersTab.vue'
import RewardPolicyTabs from '../components/billing/RewardPolicyTabs.vue'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['toast', 'inspect-trace', 'navigate'])

const overdueTipDismissed = ref(isTipDismissed('billing-overdue-holds'))
function hideOverdueTip() {
  dismissTip('billing-overdue-holds')
  overdueTipDismissed.value = true
  emit('toast', '处置说明已收起，随时可悬停标题旁 (i) 图标查看', 'info')
}

const overdueHoldTipSections = [
  {
    heading: '为什么会出现超时冻结？（常见原因）',
    items: [
      '网关或协议节点在请求在途时意外重启/失联，未能及时补报终态账务。',
      '长耗时流式输出（SSE）在下游断连后上游连接异常中断，未收到最终 usage 尾帧。',
      '异步图片/视频或 Batch 批处理任务上游受理不明（acceptance_unknown）或长时间未终态。',
      '实际用量缺失、凭证冲突或应收金额超过本次冻结金额，系统会保留冻结供核查。',
    ],
  },
  {
    heading: '推荐 3 步处置顺序（避免误释放）',
    ordered: true,
    items: [
      '先点「1. 查看账单」：核对上游尝试与采购成本；若迟到凭证已入库，优先点「重新核算」自动扣款并退回差额。',
      '无法判断时点「2. 全链路」：检查该请求是否未发往上游，或上游已明确 4xx / 5xx 失败未扣费。',
      '最后再决定是否点「3. 人工释放冻结」：释放后额度立即退回可用余额；若上游后续补报实际用量，该笔账单会自动转入「待核」清单，不会静默漏账。',
    ],
  },
]

const canManageFinance = computed(() => hasPerm('finance'))
const initialTab = props.initialFilter.tab
const tab = ref(canManageFinance.value && ['rechargeChannels', 'rechargeOffers', 'rechargeOrders'].includes(initialTab)
  ? initialTab : props.initialFilter.teamId || props.initialFilter.requestId || props.initialFilter.from ? 'requests' : 'pending')
const alerts = ref(null)
const billingPresets = ['24h', '7d', '30d', '90d', 'month', 'today', 'yesterday']

const pendingPage = ref(1)
const pendingPageSize = ref(10)

const onLoadError = error => emit('toast', error.message, 'danger')
const pendingList = useControlPage(() => controlApi.getBillingOpsPage('pending', pendingPage.value, pendingPageSize.value), onLoadError)
const { items: pending, total: pendingTotal } = pendingList

// All Billing Requests tab
const reqRange = ref(contextRange(props.initialFilter, '7d', adminSession.timeZone))
const reqFilter = reactive({ teamId: props.initialFilter.teamId || '', status: '' })
const reqPage = ref(1)
const reqPageSize = ref(10)
const { items: reqRows, total: reqTotal, loading: reqLoading, load: fetchRequests } = useControlPage(async () => {
  const { from, to } = resolveTimeRange(reqRange.value, { timeZone: adminSession.timeZone })
  const data = await controlApi.listBillingRequests({
    teamId: reqFilter.teamId.trim() || undefined, status: reqFilter.status || undefined,
    from, to, page: reqPage.value, size: reqPageSize.value,
  })
  return { items: data?.items || [], total: data?.total ?? data?.items?.length ?? 0 }
}, onLoadError)
const postpaidDialog = ref(null)
const postpaidTeam = ref('')
const postpaidRows = ref(null)
const postpaidLoading = ref(false)

async function showPostpaid(teamId) {
  if (!teamId || postpaidLoading.value) return
  ++inspectRevision
  postpaidTeam.value = teamId
  postpaidLoading.value = true
  postpaidDialog.value?.showModal()
  try {
    postpaidRows.value = await controlApi.getPostpaidSummary(teamId)
  } catch (e) {
    postpaidRows.value = null
    emit('toast', e.message, 'danger')
  } finally {
    postpaidLoading.value = false
  }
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
const inspectDialog = ref(null)
const showRawEvidence = ref(false)
const adjForm = reactive({ currency: 'CNY', amount: '', reason: '', attemptId: '' })

async function copyExact(val, label = '已复制完整十进制数值') {
  try {
    await navigator.clipboard.writeText(String(val))
    emit('toast', label)
  } catch {
    emit('toast', String(val), 'info')
  }
}

function loadBillingRequests() {
  const win = resolveTimeRange(reqRange.value, { timeZone: adminSession.timeZone })
  if (win.durationMs <= 0 || win.days > 93) {
    emit('toast', '全部账单查询范围必须在 93 天以内', 'warn')
    return
  }
  return fetchRequests()
}

async function exportFinanceCsv(kind, rangeSource = reqRange.value, filter = reqFilter) {
  if (!canManageFinance.value || csvExportingKind.value) return
  csvExportError.value = ''
  const win = resolveTimeRange(rangeSource, { timeZone: adminSession.timeZone })
  if (win.durationMs <= 0 || win.days > 93.001) {
    csvExportError.value = 'CSV 导出时间跨度必须在 93 个自然日以内'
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
    emit('toast', `CSV 已开始下载（${res.filename || (kind === 'orders' ? 'recharge-orders.csv' : 'billing-requests.csv')}）`)
  } catch (e) {
    const message = e.message || 'CSV 导出失败'
    if (tab.value === (kind === 'orders' ? 'rechargeOrders' : 'requests')) csvExportError.value = message
    emit('toast', message, 'danger')
  } finally {
    csvExportingKind.value = ''
  }
}

function loadActiveTab() {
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
async function load() {
  if (!active) return
  const revision = ++loadRevision
  await Promise.all([
    pendingList.load(), taskTabs.value?.load(),
    controlApi.getBillingAlerts().then(data => { if (revision === loadRevision) alerts.value = data }).catch(onLoadError),
    loadActiveTab(),
  ])
}

let inspectRevision = 0
const rechecking = ref(false)
const adjusting = ref(false)
async function openInspect(requestId, refresh = false) {
  if (!requestId) return
  const revision = ++inspectRevision
  inspectId.value = requestId
  try {
    const data = await controlApi.getBillingRequest(requestId)
    if (revision !== inspectRevision || inspectId.value !== requestId || (refresh && !inspectDialog.value?.open)) return
    inspectData.value = data
    showRawEvidence.value = false
    Object.assign(adjForm, { currency: data?.saleCurrency || 'CNY', amount: '', reason: '', attemptId: '' })
    if (!refresh) inspectDialog.value?.showModal()
  } catch (e) {
    if (revision === inspectRevision) onLoadError(e)
  }
}

async function runRecheck(requestId) {
  if (!canManageFinance.value || rechecking.value || adjusting.value) return
  const revision = inspectRevision
  rechecking.value = true
  try {
    await controlApi.recheckBilling(requestId)
    emit('toast', `已触发 ${requestId} 重新核算`)
    await load()
    if (revision === inspectRevision && inspectDialog.value?.open && inspectId.value === requestId) await openInspect(requestId, true)
  } catch (e) {
    onLoadError(e)
  } finally {
    rechecking.value = false
  }
}

async function submitAdjustment() {
  const amt = String(adjForm.amount ?? '').trim()
  if (!amt || !canManageFinance.value || rechecking.value || adjusting.value) return
  const revision = inspectRevision
  adjusting.value = true
  try {
    await controlApi.adjustBilling(inspectId.value, uuid(), {
      currency: adjForm.currency.trim().toUpperCase(),
      amount: amt,
      reason: adjForm.reason.trim(),
      attemptId: adjForm.attemptId.trim() || null,
    })
    emit('toast', '人工调账已入账')
    if (revision !== inspectRevision || !inspectDialog.value?.open) return
    adjForm.amount = ''
    await openInspect(inspectId.value, true)
  } catch (e) {
    onLoadError(e)
  } finally {
    adjusting.value = false
  }
}

// Manual release hold confirmation modal
const releaseDialog = ref(null)
const releaseBusy = ref(false)
const releaseForm = ref(null)

function openReleaseModal(teamRow) {
  if (!canManageFinance.value || releaseBusy.value) return
  ++inspectRevision
  releaseForm.value = {
    teamId: teamRow.teamId, teamName: teamRow.teamName || teamRow.teamId,
    requestId: teamRow.oldestRequestId,
    amount: teamRow.overdueAmount,
    currency: teamRow.currency || 'CNY',
    saleStatus: teamRow.oldestSaleStatus || 'unknown',
    gatewayInstance: teamRow.oldestGatewayInstance || '—',
    reason: '已核对账单与全链路日志，确认上游未实际扣费，人工释放超时冻结',
  }
  releaseDialog.value?.showModal()
}

async function confirmReleaseHold() {
  if (!canManageFinance.value || releaseBusy.value || !releaseForm.value) return
  const { teamId, requestId } = releaseForm.value
  const reason = releaseForm.value.reason.trim()
  if (!reason) {
    emit('toast', '请填写核查结论与操作原因（将写入审计日志）', 'warn')
    return
  }
  releaseBusy.value = true
  try {
    await controlApi.releaseWalletHold(teamId, requestId, reason)
    releaseDialog.value?.close()
    emit('toast', `已释放 ${requestId} 的超时冻结额度`)
    await load()
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    releaseBusy.value = false
  }
}

function clearInspect() {
  if (inspectDialog.value?.open) return
  inspectData.value = null
  Object.assign(adjForm, { currency: 'CNY', amount: '', reason: '', attemptId: '' })
}

function goTrace(requestId, row = {}) {
  if (!requestId) return
  inspectDialog.value?.close()
  releaseDialog.value?.close()
  const range = tab.value === 'tasks' && taskTabs.value ? taskTabs.value.taskRange : reqRange.value
  const { from, to } = resolveTimeRange(range, { timeZone: adminSession.timeZone })
  emit('inspect-trace', requestId, {
    teamId: row.teamId || reqFilter.teamId,
    model: row.publicModel || (props.initialFilter.requestId === requestId ? props.initialFilter.model : ''),
    from, to,
  })
}

onMounted(() => {
  load()
  if (props.initialFilter.requestId) openInspect(props.initialFilter.requestId)
})
onBeforeUnmount(() => { active = false; ++inspectRevision })
watch(canManageFinance, allowed => {
  if (allowed) return
  releaseDialog.value?.close()
  if (['rechargeChannels', 'rechargeOffers', 'rechargeOrders', 'referrals', 'checkinPolicy'].includes(tab.value)) tab.value = 'pending'
})
watch([pendingPage, pendingPageSize], pendingList.load)
watch([reqPage, reqPageSize], () => { if (tab.value === 'requests') loadBillingRequests() })
watch(tab, () => {
  ++inspectRevision
  loadActiveTab()
  csvExportError.value = ''
})
</script>

<template>
  <div>
    <div class="page-head">
      <div style="flex: 1; min-width: 260px">
        <h1>账务、对账与任务运维</h1>
        <p>处理待核账单重算、全部账单总表检索、人工调账、预付超时冻结释放、供应商对账与留存、原生用量与异步/Batch 任务运维。</p>
      </div>
      <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap; flex-shrink: 0">
        <div class="search-field">
          <Search :size="14" :stroke-width="1.8" class="search-icon" />
          <input v-model="inspectId" class="input mono search-input" style="width: 240px" placeholder="按 Request ID 单查账单…" @keydown.enter="openInspect(inspectId)" />
        </div>
        <button class="btn" type="button" @click="openInspect(inspectId)">
          <Search :size="14" :stroke-width="1.8" />
          <span>查询账单</span>
        </button>
        <button class="btn" type="button" @click="load" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>刷新</span>
        </button>
      </div>
    </div>

    <div class="tabs billing-ops-tabs">
      <button class="tab-btn" :class="{ active: tab === 'pending' }" type="button" @click="tab = 'pending'">待核账单 ({{ pendingTotal }})</button>
      <button class="tab-btn" :class="{ active: tab === 'requests' }" type="button" @click="tab = 'requests'">全部账单总表</button>
      <button class="tab-btn" :class="{ active: tab === 'alerts' }" type="button" @click="tab = 'alerts'">超时冻结 ({{ alerts?.frozenTeams?.length || 0 }})</button>
      <button class="tab-btn" :class="{ active: tab === 'reconcile' }" type="button" @click="tab = 'reconcile'">供应商对账</button>
      <button class="tab-btn" :class="{ active: tab === 'nativeUsage' }" type="button" @click="tab = 'nativeUsage'">原生用量</button>
      <button class="tab-btn" :class="{ active: tab === 'tasks' }" type="button" @click="tab = 'tasks'">异步任务 ({{ taskTabs?.taskTotal || 0 }})</button>
      <button class="tab-btn" :class="{ active: tab === 'batches' }" type="button" @click="tab = 'batches'">Batch 详情与补查</button>
      <template v-if="canManageFinance">
        <button class="tab-btn" :class="{ active: tab === 'rechargeChannels' }" type="button" @click="tab = 'rechargeChannels'">支付渠道</button>
        <button class="tab-btn" :class="{ active: tab === 'rechargeOffers' }" type="button" @click="tab = 'rechargeOffers'">充值档位</button>
        <button class="tab-btn" :class="{ active: tab === 'rechargeOrders' }" type="button" @click="tab = 'rechargeOrders'">充值订单</button>
        <button class="tab-btn" :class="{ active: tab === 'referrals' }" type="button" @click="tab = 'referrals'">邀请返佣</button>
        <button class="tab-btn" :class="{ active: tab === 'checkinPolicy' }" type="button" @click="tab = 'checkinPolicy'">签到赠金</button>
      </template>
    </div>

    <!-- 1. Pending Billing -->
    <div v-if="tab === 'pending'" class="card">
      <div class="card-header">
        <h2 style="display: inline-flex; align-items: center; gap: 6px">
          <span>待核账单队列</span>
          <ContextTip
            title="哪些账单会进入「待核」队列？"
            summary="系统宁可留待人工核查也不静默漏账或乱扣款。"
            :width="420"
            :sections="[
              {
                heading: '常见原因与建议动作',
                items: [
                  '等待用量回传 / 用量缺失待核：上游流式断连或异步任务尚未补报终态；先点「重算」或跳「全链路」核实上游返回。',
                  '应收金额超过本次冻结金额时，系统保留冻结。请在「详情与调账」核对用量和单价。',
                  '缺少价目待核 / 凭证冲突待核：补齐对应 Endpoint 价卡或核对上游原始凭证后点「重算」。',
                  '普通文本请求即使输入或输出 Token 超限，只要计量完整、凭证一致且应收不超过冻结金额，就会按实结算并释放差额。历史上仅因 Token 超限待核的账单可以点「重算」。',
                  '实时语音等按分项计价的请求若缺少必要的计量分项，需先核对上游回执。',
                ],
              },
            ]"
          />
        </h2>
      </div>
      <div class="table-wrap">
        <table class="data-table pending-table">
          <thead>
            <tr>
              <th>Request ID / Attempt</th>
              <th>侧别</th>
              <th>异常 / 待核状态</th>
              <th>事件时间</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(p, i) in pending" :key="i">
              <td class="mono">
                <button
                  class="link-btn mono id-ellipsis"
                  style="font-weight: 600"
                  type="button"
                  :title="`点击跳转到全链路诊断：${p.requestId}`"
                  @click="goTrace(p.requestId, p)"
                >
                  {{ p.requestId }}
                </button>
                <div class="id-ellipsis id-sub" :title="p.attemptId || '—'">{{ p.attemptId || '—' }}</div>
              </td>
              <td style="white-space: nowrap"><span class="badge">{{ p.side === 'sale' ? '对客' : p.side === 'purchase' ? '采购' : p.side }}</span></td>
              <td style="white-space: nowrap"><span class="badge badge-warn" :title="p.status">{{ formatBillingStatus(p.status) }}</span></td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(p.eventTime) }}</td>
              <td style="text-align: right; white-space: nowrap">
                <div class="row-actions">
                  <button class="btn btn-sm" type="button" title="详情与调账" @click="openInspect(p.requestId)">
                    <Eye :size="13" :stroke-width="1.8" />
                    <span>详情</span>
                  </button>
                  <button class="btn btn-sm" type="button" @click="goTrace(p.requestId, p)">
                    <Activity :size="13" :stroke-width="1.8" />
                    <span>全链路</span>
                  </button>
                  <button class="btn btn-sm btn-soft" type="button" v-if="canManageFinance" :disabled="rechecking || adjusting" @click="runRecheck(p.requestId)">
                    <RotateCw :size="13" :stroke-width="1.8" />
                    <span>重算</span>
                  </button>
                </div>
              </td>
            </tr>
            <tr v-if="!pending.length">
              <td colspan="5" class="empty-state">当前无待核账单。</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="pendingPage" v-model:page-size="pendingPageSize" :total="pendingTotal" />
    </div>

    <!-- 2. All Billing Requests -->
    <div v-else-if="tab === 'requests'" class="card">
      <div class="card-header" style="flex-wrap: wrap; gap: 8px">
        <h2>全部账单总表（最长 93 天窗口）</h2>
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
          <TimeRangePicker
            v-model="reqRange"
            align="left"
            :presets="billingPresets"
            :time-zone="adminSession.timeZone"
            :max-days="93"
          />
          <input v-model="reqFilter.teamId" class="input mono" style="width: 190px" placeholder="Team UUID（可选）" @keydown.enter="reqPage === 1 ? loadBillingRequests() : reqPage = 1" />
          <select v-model="reqFilter.status" class="select" style="width: auto">
            <option value="">全部对客状态</option>
            <option value="priced">已出账 (priced)</option>
            <option value="awaiting_usage">等待用量回传 (awaiting_usage)</option>
            <option value="missing_usage">用量缺失待核 (missing_usage)</option>
            <option value="missing_price">缺少价目待核 (missing_price)</option>
            <option value="conflicting_records">凭证冲突 (conflicting_records)</option>
            <option value="wallet_above_reservation">实耗超预扣 (wallet_above_reservation)</option>
            <option value="not_billable">不计费 (not_billable)</option>
            <option value="waived">已豁免 (waived)</option>
          </select>
          <button class="btn btn-primary btn-sm" type="button" :disabled="reqLoading" @click="reqPage === 1 ? loadBillingRequests() : reqPage = 1">查询</button>
          <button v-if="canManageFinance" class="btn btn-sm" type="button" :disabled="!!csvExportingKind" @click="exportFinanceCsv('requests')">
            <Download :size="13" />
            <span>{{ csvExportingKind === 'requests' ? '导出中…' : '导出 CSV' }}</span>
          </button>
        </div>
      </div>
      <div v-if="csvExportError" style="padding: 10px 16px 0">
        <div class="alert alert-danger" style="margin: 0">{{ csvExportError }}</div>
      </div>
      <div class="table-wrap">
        <table class="data-table requests-table">
          <thead>
            <tr>
              <th>Request ID</th>
              <th>团队 ID / 后付账款</th>
              <th>公开模型</th>
              <th>对客状态</th>
              <th style="text-align: right">应收金额</th>
              <th>受理时间</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in reqRows" :key="r.requestId">
              <td class="mono" style="font-weight: 600">
                <button class="link-btn mono id-ellipsis req-id-ell" type="button" :title="`点击跳转到全链路诊断：${r.requestId}`" @click="goTrace(r.requestId, r)">{{ r.requestId }}</button>
              </td>
              <td class="mono" style="font-size: 11.5px; color: var(--text-muted)">
                <button v-if="r.teamId && (canManageFinance || hasPerm('audit'))" type="button" class="link-btn mono id-ellipsis team-id-ell"
                  :title="`查看 ${r.teamId} 的团队累计后付账款`" :disabled="postpaidLoading" @click="showPostpaid(r.teamId)">{{ r.teamId }}</button>
                <span v-else class="id-ellipsis team-id-ell" :title="r.teamId || '—'">{{ r.teamId || '—' }}</span>
              </td>
              <td class="mono">
                <span class="id-ellipsis model-ell" :title="r.publicModel || '—'">{{ r.publicModel || '—' }}</span>
              </td>
              <td><span class="badge" :class="r.saleStatus === 'priced' ? 'badge-ok' : 'badge-warn'" :title="r.saleStatus">{{ formatBillingStatus(r.saleStatus) }}</span></td>
              <td class="num" style="text-align: right; white-space: nowrap" :title="isUnknownSentinel(r.saleAmount) ? '未知 / 不计费' : formatExactDecimal(r.saleAmount, r.saleCurrency || 'CNY')">
                <span>{{ formatChargeMoney(r.saleAmount, r.saleCurrency || 'CNY') }}</span>
                <button
                  v-if="r.saleAmount != null && !isUnknownSentinel(r.saleAmount)"
                  class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                  type="button"
                  :title="`复制完整精确值 ${r.saleAmount}`"
                  @click="copyExact(r.saleAmount)"
                >
                  <Copy :size="11" />
                </button>
              </td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(r.acceptedAt) }}</td>
              <td style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" @click="openInspect(r.requestId)"><Eye :size="13" /><span>详情</span></button>
                <button class="btn btn-sm" style="margin-left: 4px" type="button" title="查全链路日志" @click="goTrace(r.requestId, r)"><Activity :size="13" /></button>
              </td>
            </tr>
            <tr v-if="!reqRows.length && !reqLoading"><td colspan="7" class="empty-state">该筛选条件下无账单记录。</td></tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="reqPage" v-model:page-size="reqPageSize" :total="reqTotal" />
    </div>

    <!-- 3. Overdue Holds -->
    <div v-else-if="tab === 'alerts'" class="card">
      <div class="card-header">
        <div>
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <span>超时未结清预扣冻结</span>
            <ContextTip
              tone="warn"
              title="超时预扣冻结：可能原因与 3 步处置指南"
              summary="预付请求超过告警时限仍有冻结金额时会出现在这里。请先查看账单，核对用量和应收金额。"
              :sections="overdueHoldTipSections"
              :width="440"
            />
          </h2>
          <div class="sub">预付团队调用前按上限临时冻结余额（reserved）；鼠标悬停标题旁 <code class="mono">(i)</code> 可随时查看可能原因与处置步骤。</div>
        </div>
      </div>
      <div v-if="!overdueTipDismissed" class="scenario-guide">
        <div class="sg-head">
          <div class="sg-title">
            <AlertTriangle :size="14" style="color: var(--warn); flex-shrink: 0" />
            <strong>为什么会出现超时冻结？该如何 3 步处置？</strong>
          </div>
          <button
            type="button"
            class="btn btn-ghost btn-sm"
            style="height: 24px; padding: 0 7px; font-size: 11.5px; color: var(--text-secondary)"
            title="关闭后记住选择，随时可悬停标题旁 (i) 图标重新查看"
            @click="hideOverdueTip"
          >
            <span>不再自动展开</span>
            <X :size="12" />
          </button>
        </div>
        <div class="sg-cols">
          <div>
            <div class="sg-subhead">常见触发原因</div>
            <ul class="sg-list">
              <li>网关/协议节点在请求在途时重启或失联，未能补报终态。</li>
              <li>长流式输出（SSE）下游断连后上游异常中断，缺失 usage 尾帧。</li>
              <li>异步媒体或 Batch 上游受理不明 / 长时间未回传终态。</li>
              <li>实际用量缺失、凭证冲突或应收金额超过本次冻结金额。</li>
            </ul>
          </div>
          <div>
            <div class="sg-subhead">建议 3 步处置顺序（避免误释放）</div>
            <ol class="sg-steps">
              <li><strong>查看账单</strong>：确认上游尝试与采购成本；已有迟到凭证优先点<strong>「重新核算」</strong>结清。</li>
              <li><strong>查全链路</strong>：确认是否未发往上游或上游明确 4xx/5xx 失败未扣费。</li>
              <li><strong>人工释放冻结</strong>：退回可用余额；若上游后续补报实际用量，账单自动转入「待核」，不会漏账。</li>
            </ol>
          </div>
        </div>
      </div>
      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>团队</th>
              <th>最早冻结请求</th>
              <th>超时金额</th>
              <th>网关节点 / 账单态</th>
              <th style="text-align: right">核查与处置</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="t in alerts?.frozenTeams || []" :key="t.teamId">
              <td>{{ t.teamName }}</td>
              <td class="mono">{{ t.oldestRequestId }}</td>
              <td class="num" :title="formatExactDecimal(t.overdueAmount, t.currency)">{{ formatSummaryMoney(t.overdueAmount, t.currency) }}</td>
              <td><span class="mono">{{ t.oldestGatewayInstance || '—' }}</span> · <span class="badge badge-warn" :title="t.oldestSaleStatus">{{ formatBillingStatus(t.oldestSaleStatus) }}</span></td>
              <td style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" @click="openInspect(t.oldestRequestId)">
                  <Eye :size="13" :stroke-width="1.8" />
                  <span>1. 查看账单</span>
                </button>
                <button class="btn btn-sm" style="margin-left: 6px" type="button" title="跳至全链路诊断查看该请求的网关与上游日志" @click="goTrace(t.oldestRequestId, t)">
                  <Activity :size="13" :stroke-width="1.8" />
                  <span>2. 全链路</span>
                </button>
                <button class="btn btn-sm btn-danger" style="margin-left: 6px" type="button" v-if="canManageFinance" :disabled="releaseBusy" @click="openReleaseModal(t)">
                  <Unlock :size="13" :stroke-width="1.8" />
                  <span>3. 人工释放冻结</span>
                </button>
              </td>
            </tr>
            <tr v-if="!(alerts?.frozenTeams || []).length">
              <td colspan="5" class="empty-state">无超时冻结告警。</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 各组只渲染当前页签，切换时保留筛选、分页与在途操作状态。 -->
    <SupplierTabs ref="supplierTabs" :tab="tab" :billing-presets="billingPresets" @toast="toast" @copy="copyExact" />
    <TaskTabs
      ref="taskTabs"
      :tab="tab" :billing-presets="billingPresets"
      :reload="load"
      @toast="toast"
      @trace="goTrace"
      @copy="copyExact"
    />
    <PaymentSettingsTabs ref="paymentSettings" :tab="tab" :can-manage-finance="canManageFinance" @toast="toast" />
    <RechargeOrdersTab
      ref="rechargeOrders" :tab="tab" :can-manage-finance="canManageFinance"
      :billing-presets="billingPresets"
      :csv-export-error="csvExportError"
      :csv-exporting-kind="csvExportingKind"
      @toast="toast" @copy="copyExact"
      @navigate="(...args) => emit('navigate', ...args)"
      @export="exportFinanceCsv"
    />
    <RewardPolicyTabs ref="rewardPolicies" :tab="tab" :can-manage-finance="canManageFinance" @toast="toast" />

    <dialog ref="postpaidDialog" aria-labelledby="postpaid-header" class="modal modal-lg" @click.self="postpaidDialog?.close()">
      <div class="modal-inner">
        <div class="modal-header">
          <div>
            <h3 id="postpaid-header">后付账款 · 团队累计</h3>
            <span class="mono">{{ postpaidTeam }}</span>
          </div>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="postpaidDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div v-if="postpaidLoading" role="status">正在查询团队累计账款…</div>
          <PostpaidSummary v-else :rows="postpaidRows" />
        </div>
      </div>
    </dialog>

    <!-- Structured Billing Dossier Modal -->
    <dialog ref="inspectDialog" @close="clearInspect" class="modal modal-lg" @click.self="inspectDialog?.close()">
      <div v-if="inspectData" class="modal-inner">
        <div class="modal-header">
          <div>
            <h3>账单全景与调账</h3>
            <div class="mono" style="color: var(--text-muted); margin-top: 2px">{{ inspectId }}</div>
          </div>
          <div style="display: flex; align-items: center; gap: 8px">
            <button class="btn btn-sm" type="button" @click="goTrace(inspectId, inspectData || {})">
              <Activity :size="13" :stroke-width="1.8" />
              <span>查全链路日志</span>
            </button>
            <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="inspectDialog?.close()">
              <X :size="16" :stroke-width="1.8" />
            </button>
          </div>
        </div>
        <div class="modal-body">
          <!-- Scenario-driven Decision Hint -->
          <div
            v-if="inspectData.saleStatus !== 'priced'"
            class="alert alert-warn"
            style="margin: 0"
          >
            <strong>当前账单尚未最终结清（{{ inspectData.saleStatus || 'pending' }}）· 建议处置顺序：</strong>
            ① 先核对下方「上游尝试与采购成本」是否已收到用量；若有迟到凭证，点击<strong>「重新核算」</strong>自动扣款并释出冻结差额。
            ② 若上游无记录或用量持续缺失，点右上角<strong>「查全链路日志」</strong>确认请求是否未出站或已明确失败，再决定是否返回列表执行「人工释放冻结」或按实际凭证追加调账。
          </div>
          <div v-else class="alert alert-info" style="margin: 0">
            <strong>已出账（priced）</strong>
            本笔应收已确定。预付扣款以钱包流水为准，后付请在「全部账单」点击团队 ID 核对累计回款和未收欠款。发生退费、计费纠错或减免时，可使用下方「追加人工调账」。
          </div>

          <div class="summary-grid">
            <div class="summary-cell"><div class="hint">公开模型</div><div class="mono">{{ inspectData.publicModel || '—' }}</div></div>
            <div class="summary-cell"><div class="hint">应收状态</div><div><span class="badge badge-brand">{{ formatBillingStatus(inspectData.saleStatus) }}</span></div></div>
            <div class="summary-cell">
              <div class="hint">应收金额</div>
              <div class="num" style="font-weight: 650" :title="isUnknownSentinel(inspectData.saleAmount) ? '未知 / 不计费' : formatExactDecimal(inspectData.saleAmount, inspectData.saleCurrency || 'CNY')">
                <span>{{ fmtMoney(inspectData.saleAmount, inspectData.saleCurrency || 'CNY', { sentinelUnknown: true }) }}</span>
                <button
                  v-if="inspectData.saleAmount != null && !isUnknownSentinel(inspectData.saleAmount)"
                  class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                  type="button"
                  :title="`复制完整精确值 ${inspectData.saleAmount}`"
                  @click="copyExact(inspectData.saleAmount)"
                >
                  <Copy :size="11" />
                </button>
              </div>
            </div>
            <div class="summary-cell"><div class="hint">交付尝试 / 受理时间</div><div class="mono">{{ inspectData.deliveredAttemptId || '—' }} · {{ fmtTime(inspectData.acceptedAt) }}</div></div>
          </div>

          <section class="card">
            <div class="card-header">
              <h3>上游尝试与采购成本 ({{ (inspectData.attempts || []).length }})</h3>
              <button class="btn btn-sm btn-primary" type="button" v-if="canManageFinance" :disabled="rechecking || adjusting" @click="runRecheck(inspectId)">
                <RotateCw :size="13" :stroke-width="1.8" />
                <span>重新核算</span>
              </button>
            </div>
            <div class="table-wrap">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>Attempt ID</th>
                    <th>供应商 / Endpoint</th>
                    <th>用量状态</th>
                    <th>采购状态 / 成本</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="att in inspectData.attempts || []" :key="att.attemptId">
                    <td class="mono">{{ att.attemptId }}</td>
                    <td class="mono">{{ att.providerId }} / {{ att.endpointId }}</td>
                    <td><span class="badge">{{ att.usageStatus }}</span></td>
                    <td class="num">
                      <span class="badge" :class="att.purchaseStatus === 'priced' ? 'badge-ok' : 'badge-warn'">{{ att.purchaseStatus }}</span>
                      <span v-if="att.purchaseAmount != null" style="margin-left: 6px" :title="isUnknownSentinel(att.purchaseAmount) ? '未知' : formatExactDecimal(att.purchaseAmount, att.purchaseCurrency || 'CNY')">{{ fmtMoney(att.purchaseAmount, att.purchaseCurrency || 'CNY', { sentinelUnknown: true }) }}</span>
                      <button v-if="att.purchaseAmount != null && !isUnknownSentinel(att.purchaseAmount)"
                        class="btn btn-ghost btn-sm btn-icon copy-inline-btn" type="button"
                        :title="'复制完整精确值 ' + att.purchaseAmount" @click="copyExact(att.purchaseAmount)">
                        <Copy :size="11" />
                      </button>
                    </td>
                  </tr>
                  <tr v-if="!(inspectData.attempts || []).length"><td colspan="4" class="empty-state">暂无上游尝试记录（可能未发往上游或尚未补报凭证）。</td></tr>
                </tbody>
              </table>
            </div>
          </section>

          <form v-if="canManageFinance" class="card" @submit.prevent="submitAdjustment">
            <div class="card-header">
              <div>
                <h3>追加人工调账（带符号十进制差额）</h3>
                <div class="sub">填负数（如 <code class="mono">-0.50</code>）表示向客户减免/退回，填正数（如 <code class="mono">1.20</code>）表示补收差额；所有调账均写入不可篡改流水。</div>
              </div>
            </div>
            <div class="card-body" style="display: grid; grid-template-columns: 72px 128px 185px 1fr auto; gap: 8px; align-items: center">
              <input v-model="adjForm.currency" class="input mono" required maxlength="3" />
              <input v-model="adjForm.amount" class="input num" type="text" inputmode="decimal" required placeholder="-0.50 或 1.20" />
              <input v-model="adjForm.attemptId" class="input mono" placeholder="Attempt ID (可选)" />
              <input v-model="adjForm.reason" class="input" required placeholder="调账原因（留存审计）" />
              <button class="btn btn-primary" type="submit" :disabled="adjusting || rechecking">记账</button>
            </div>
          </form>

          <section v-if="(inspectData.adjustments || []).length" class="card">
            <div class="card-header"><h3>历史调账记录</h3></div>
            <div class="table-wrap">
              <table class="data-table">
                <thead><tr><th>时间</th><th>金额</th><th>Attempt</th><th>原因</th></tr></thead>
                <tbody>
                  <tr v-for="a in inspectData.adjustments" :key="a.id">
                    <td class="num">{{ fmtTime(a.recordedAt) }}</td>
                    <td class="num" :title="formatExactDecimal(a.amount, a.currency)">
                      {{ formatChargeMoney(a.amount, a.currency, { sentinelUnknown: false }) }}
                      <button v-if="a.amount != null" class="btn btn-ghost btn-sm btn-icon copy-inline-btn" type="button"
                        :title="'复制完整精确值 ' + a.amount" @click="copyExact(a.amount)">
                        <Copy :size="11" />
                      </button>
                    </td>
                    <td class="mono" style="font-size: 11.5px">{{ a.attemptId || '—' }}</td>
                    <td>{{ a.reason }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>

          <div style="display: flex; justify-content: flex-end">
            <button class="btn btn-sm btn-ghost" type="button" @click="showRawEvidence = !showRawEvidence">
              <Code2 :size="13" :stroke-width="1.8" />
              <span>{{ showRawEvidence ? '收起原始取证快照' : `展开原始取证快照 (${(inspectData.evidence || []).length} 条)` }}</span>
            </button>
          </div>
          <pre v-if="showRawEvidence" class="code-block"><code>{{ JSON.stringify(inspectData.evidence || [], null, 2) }}</code></pre>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="inspectDialog?.close()">关闭</button>
        </div>
      </div>
    </dialog>

    <!-- Structured Manual Release Hold Modal -->
    <dialog ref="releaseDialog" @close="!releaseDialog?.open && (releaseForm = null)" class="modal" @click.self="releaseDialog?.close()">
      <form v-if="releaseForm && canManageFinance" class="modal-inner" @submit.prevent="confirmReleaseHold">
        <div class="modal-header">
          <div>
            <h3>确认人工释放超时预扣冻结</h3>
            <div class="mono" style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ releaseForm.requestId }}</div>
          </div>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="releaseDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="summary-grid">
            <div class="summary-cell"><div class="hint">受影响团队</div><div>{{ releaseForm.teamName }}</div></div>
            <div class="summary-cell"><div class="hint">待释放冻结金额</div><div class="num" style="font-weight: 700; color: var(--danger)">{{ fmtMoney(releaseForm.amount, releaseForm.currency) }}</div></div>
            <div class="summary-cell"><div class="hint">账单当前状态</div><div><span class="badge badge-warn">{{ formatBillingStatus(releaseForm.saleStatus) }}</span></div></div>
            <div class="summary-cell"><div class="hint">关联网关节点</div><div class="mono">{{ releaseForm.gatewayInstance }}</div></div>
          </div>

          <div class="alert alert-warn" style="margin: 0">
            <strong>释放前核查与后果说明：</strong>
            <ul style="margin: 6px 0 0; padding-left: 18px; line-height: 1.6">
              <li>确认已先排查账单详情或全链路日志，且未能在账单内通过「重新核算」正常结清。</li>
              <li>释放后，这笔冻结额度会<strong>立即退回团队可用余额</strong>；如确认客户未实际消费（如请求未发往上游或上游报错），属于正常恢复。</li>
              <li>若上游后续迟到回传了有效用量，该笔账单会自动转入<strong>「待核」</strong>清单并提醒人工复核，不会静默漏账。</li>
            </ul>
          </div>

          <div style="display: flex; gap: 8px; flex-wrap: wrap">
            <button class="btn btn-sm" type="button" @click="releaseDialog?.close(); openInspect(releaseForm.requestId)">
              <Eye :size="13" /><span>先去查看账单</span>
            </button>
            <button class="btn btn-sm" type="button" @click="goTrace(releaseForm.requestId, releaseForm)">
              <Activity :size="13" /><span>先去查全链路日志</span>
            </button>
          </div>

          <div class="field">
            <label for="rel-reason">核查结论与操作原因（必填，留存运维审计）</label>
            <textarea id="rel-reason" v-model="releaseForm.reason" class="textarea" rows="3" required placeholder="例如：已查全链路日志，网关发往上游前超时取消且无采购凭证，人工释放冻结…" />
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="releaseDialog?.close()">取消</button>
          <button class="btn btn-danger" type="submit" :disabled="releaseBusy">
            <Unlock :size="13" />
            <span>{{ releaseBusy ? '释放中…' : '确认释放冻结额度' }}</span>
          </button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.scenario-guide {
  margin: 14px 16px 6px;
  padding: 12px 14px;
  border-radius: 10px;
  background: var(--warn-soft);
  border: 1px solid rgba(255, 149, 0, 0.22);
  color: var(--text);
  font-size: 12.5px;
  line-height: 1.55;
}
.sg-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 8px;
}
.sg-title {
  display: flex;
  align-items: center;
  gap: 7px;
}
.sg-cols {
  display: grid;
  grid-template-columns: 1fr 1.15fr;
  gap: 14px;
}
@media (max-width: 820px) {
  .sg-cols { grid-template-columns: 1fr; }
}
.sg-subhead {
  font-size: 12px;
  font-weight: 600;
  color: var(--text);
  margin-bottom: 4px;
}
.sg-list,
.sg-steps {
  margin: 0;
  padding-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  color: var(--text-secondary);
}
.billing-ops-tabs {
  flex-wrap: wrap;
  row-gap: 4px;
}

/* 各组账单表格与弹窗共用的样式，作用域限定在本页。 */
:deep(.summary-grid) {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 10px;
}
:deep(.summary-cell) {
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
:deep(.summary-cell .hint) {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-bottom: 3px;
}
:deep(.sub-box) {
  padding: 12px 14px;
  border-radius: 10px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
:deep(.copy-inline-btn) {
  margin-left: 4px;
  opacity: 0.42;
  transition: opacity 140ms ease;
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
  padding: 9px 10px;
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
  margin-top: 2px;
  font-size: 11.5px;
  color: var(--text-muted);
}
.req-id-ell { max-width: 185px; }
:deep(.endpoint-ell) { max-width: 165px; }
:deep(.team-id-ell) { max-width: 120px; }
.model-ell { max-width: 145px; }
:deep(.row-actions) {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 5px;
}
:deep(.commerce-table th), :deep(.commerce-table td) {
  padding: 9px 8px;
}
:deep(.commerce-table th) {
  white-space: nowrap;
}
:deep(.order-id-ell) { max-width: 155px; }
:deep(.switch-row-inline) {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border-radius: 9px;
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  font-size: 12.5px;
  cursor: pointer;
}
@media (max-width: 680px) {
  :deep(.summary-grid) { grid-template-columns: 1fr; }
}
</style>
