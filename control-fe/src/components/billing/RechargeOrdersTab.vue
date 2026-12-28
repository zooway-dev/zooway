<script setup>
import { tr } from '../../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ArrowUpRight, CheckCircle2, Copy, Download, Eye, X } from 'lucide-vue-next'
import PaginationBar from '../../../../common-fe/src/components/PaginationBar.vue'
import HistoryFilter from '../catalog/HistoryFilter.vue'
import { reportTeamItems, teamChoices } from '../reports/reportChoices.js'
import TimeRangePicker from '../../../../common-fe/src/components/TimeRangePicker.vue'
import { adminSession, controlApi, fmtTime } from '../../api/client.js'
import { contextRange, orderContext } from '../../utils/routeContext.js'
import {
  createRelativeRange, formatExactDecimal, formatRechargeChannel, formatRechargeStatus,
  formatSummaryMoney, isExactZero, minorToDecimalString, resolveTimeRange,
} from '../../utils/format.js'
import EditorDialog from '../../../../common-fe/src/components/EditorDialog.vue'
import { ElAlert, ElButton, ElInput, ElOption, ElSelect, ElTable, ElTableColumn, ElTag } from '../../utils/ui.js'

const props = defineProps({
  tab: String,
  initialTeamId: String,
  initialOrderId: String,
  initialFilter: { type: Object, default: () => ({}) },
  canManageFinance: Boolean,
  billingPresets: Array,
  csvExportError: String,
  csvExportingKind: String,
})
const emit = defineEmits(['toast', 'copy', 'navigate', 'export'])

// B2C Commerce: Recharge Orders & Manual Complete (finance)
const rechargeOrders = ref({ items: [], total: 0 })
const rechargeOrdersLoading = ref(false)
function initialSelection() {
  const filter = props.canManageFinance && props.initialFilter || {}
  return {
    teamId: props.canManageFinance && props.initialTeamId || '',
    channel: ['epay', 'stripe', 'creem'].includes(filter.orderChannel) ? filter.orderChannel : '',
    status: ['paid', 'pending', 'expired', 'failed'].includes(filter.orderStatus) ? filter.orderStatus : '',
  }
}
const rechargeOrdersFilter = reactive(initialSelection())
const rechargeOrdersExportRange = ref(contextRange(props.initialFilter, '30d', adminSession.timeZone))
const limited = ref(rechargeOrdersExportRange.value.mode === 'absolute')
function setWindow(range) {
  limited.value = !!range
  rechargeOrdersExportRange.value = range || createRelativeRange('30d', adminSession.timeZone)
  if (rechargeOrdersPage.value === 1) loadAdminRechargeOrders()
  else rechargeOrdersPage.value = 1
}
const rechargeOrdersPage = ref(1)
const rechargeOrdersPageSize = ref(20)
const rechargeOrderDetailDialog = ref(null)
const rechargeOrderDetail = ref(null)
const manualTrigger = ref(null)
const tradeInput = ref(null)
const readingOrder = ref(false)
const unverifiedOrder = ref(false)
const manualCompleteOrder = ref(null)
const manualCompleteBusy = ref(false)
const manualCompleteError = ref('')
const manualCompleteForm = reactive({ providerTradeNo: '', note: '' })

let listRevision = 0
let detailRevision = 0
let active = true

async function loadAdminRechargeOrders() {
  if (!active || !props.canManageFinance) return
  const revision = ++listRevision
  rechargeOrdersLoading.value = true
  try {
    const { from, to } = limited.value ? resolveTimeRange(rechargeOrdersExportRange.value, { timeZone: adminSession.timeZone }) : {}
    const orders = await controlApi.listRechargeOrders({
      from, to,
      teamId: rechargeOrdersFilter.teamId.trim(),
      channel: rechargeOrdersFilter.channel,
      status: rechargeOrdersFilter.status,
      page: rechargeOrdersPage.value,
      size: rechargeOrdersPageSize.value,
    })
    if (revision === listRevision) rechargeOrders.value = orders
  } catch (e) {
    if (revision !== listRevision) return
    rechargeOrders.value = { items: [], total: 0 }
    emit('toast', e.message || tr('加载充值订单失败'), 'danger')
  } finally {
    if (revision === listRevision) rechargeOrdersLoading.value = false
  }
}

function sameOrder(a, b) {
  return !!a?.orderId && a.orderId === b?.orderId && a.teamId === b.teamId &&
    a.channel === b.channel && a.currency === b.currency && a.amount === b.amount && a.bonusAmount === b.bonusAmount
}

async function openAdminOrderDetail(row, manual = false, paidLink = false) {
  if (!props.canManageFinance || !row?.orderId || manualCompleteBusy.value) return
  const revision = ++detailRevision
  resetManualComplete()
  rechargeOrderDetail.value = null
  readingOrder.value = true
  if (!rechargeOrderDetailDialog.value?.open) rechargeOrderDetailDialog.value?.showModal()
  try {
    const order = await controlApi.getRechargeOrder(row.orderId)
    if (revision !== detailRevision || !props.canManageFinance) return
    const matches = paidLink ? order?.orderId === row.orderId && order.teamId === row.teamId &&
      (row.uncredited ? order.channel === row.channel : order.status === 'paid')
      : sameOrder(row, order)
    if (!matches) throw new Error(tr('订单信息已变化，请刷新核对。'))
    rechargeOrderDetail.value = order
    if (manual && !paidLink) completeFromDetail()
  } catch (e) {
    if (revision === detailRevision) manualCompleteError.value = e.message || tr('读取订单详情失败')
  } finally {
    if (revision === detailRevision) readingOrder.value = false
  }
}

function completeFromDetail() {
  const order = rechargeOrderDetail.value
  if (!props.canManageFinance || manualCompleteBusy.value || !order || order.status === 'paid') return
  manualCompleteOrder.value = order
  manualCompleteError.value = ''
  nextTick(() => tradeInput.value?.focus())
}

function dismissOrder() {
  if (manualCompleteBusy.value) return
  if (manualCompleteOrder.value) {
    manualCompleteOrder.value = null
    nextTick(() => manualTrigger.value?.ref?.focus({ preventScroll: true }))
    return
  }
  closeOrder()
}

function closeOrder() {
  ++detailRevision
  rechargeOrderDetailDialog.value?.close()
  rechargeOrderDetail.value = null
  readingOrder.value = false
  resetManualComplete()
}

async function rereadOrder() {
  const order = rechargeOrderDetail.value
  if (!order || !props.canManageFinance) return false
  const current = detailRevision
  readingOrder.value = true
  try {
    const updated = await controlApi.getRechargeOrder(order.orderId)
    if (current !== detailRevision) return false
    if (!sameOrder(order, updated)) throw new Error(tr('订单信息已变化，请刷新核对。'))
    rechargeOrderDetail.value = updated
    unverifiedOrder.value = false
    if (updated.status === 'paid') {
      const trade = manualCompleteForm.providerTradeNo.trim()
      resetManualComplete()
      if (trade && trade !== updated.providerTradeNo) manualCompleteError.value = tr('订单已使用另一笔第三方流水入账。')
      await loadAdminRechargeOrders()
      return false
    }
    if (manualCompleteOrder.value) manualCompleteOrder.value = updated
    if (order.status !== updated.status) {
      manualCompleteError.value = tr('订单信息已变化，请刷新核对。')
      return false
    }
    return true
  } catch (e) {
    if (current === detailRevision) {
      unverifiedOrder.value = true
      manualCompleteError.value = tr('暂时无法核实订单状态，请先重查原单。{0}', e.message)
    }
    return false
  } finally {
    if (current === detailRevision) readingOrder.value = false
  }
}

function manualTradeNoHint(channel) {
  if (channel === 'stripe') return tr('填写 Stripe 后台核实后的 Checkout Session ID（如 cs_live_...）')
  if (channel === 'epay') return tr('填写易支付商户后台核实后的订单流水号 trade_no')
  if (channel === 'creem') return tr('填写 Creem 商户订单流水 object.order.id（必须以 ord_ 开头）')
  return tr('填写支付机构核实后的第三方流水号')
}

async function submitManualComplete() {
  if (!props.canManageFinance || manualCompleteBusy.value || !manualCompleteOrder.value || readingOrder.value || unverifiedOrder.value) return
  const current = detailRevision
  const order = manualCompleteOrder.value
  manualCompleteError.value = ''
  const trade = manualCompleteForm.providerTradeNo.trim()
  const note = manualCompleteForm.note.trim()
  if (!trade || !note) {
    manualCompleteError.value = tr('请填写第三方流水号与核实说明（均写入永久操作审计）')
    return
  }
  manualCompleteBusy.value = true
  try {
    if (!await rereadOrder() || current !== detailRevision || !props.canManageFinance ||
        trade !== manualCompleteForm.providerTradeNo.trim() || note !== manualCompleteForm.note.trim()) return
    const updated = await controlApi.completeRechargeOrder(order.orderId, {
      providerTradeNo: trade,
      note,
    })
    if (current !== detailRevision) return
    if (!sameOrder(order, updated) || updated.status !== 'paid' || updated.providerTradeNo !== trade) {
      throw new Error(tr('订单信息已变化，请刷新核对。'))
    }
    rechargeOrderDetail.value = updated
    resetManualComplete()
    emit('toast', tr('订单 {0} 人工补单完成，资金已入账', updated.orderId))
    await loadAdminRechargeOrders()
  } catch (e) {
    if (current !== detailRevision) return
    const message = e.status === 409
      ? tr('业务冲突 (409)：{0}', e.message || tr('流水号已被其他订单使用或订单已用另一笔流水入账，请核对商户账单。'))
      : (e.message || tr('人工补单失败'))
    manualCompleteError.value = message
    await rereadOrder()
    if (current === detailRevision && e.status === 409) manualCompleteError.value = message
  } finally {
    manualCompleteBusy.value = false
  }
}

function resetManualComplete() {
  unverifiedOrder.value = false
  manualCompleteOrder.value = null
  manualCompleteForm.providerTradeNo = ''
  manualCompleteForm.note = ''
  manualCompleteError.value = ''
}

function openPaidLink() {
  const { initialOrderId: orderId, initialTeamId: teamId } = props
  if (props.tab !== 'rechargeOrders' || !props.canManageFinance || !orderId || !teamId) return
  const uncredited = props.initialFilter?.retailIssue === 'uncredited'
  return openAdminOrderDetail({ orderId, teamId, uncredited, channel: rechargeOrdersFilter.channel }, false, true)
}

onMounted(openPaidLink)
watch([() => props.initialOrderId, () => props.initialTeamId, () => props.initialFilter], () => {
  closeOrder()
  if (!props.canManageFinance || props.tab !== 'rechargeOrders') return
  Object.assign(rechargeOrdersFilter, initialSelection())
  rechargeOrdersExportRange.value = contextRange(props.initialFilter, '30d', adminSession.timeZone)
  limited.value = rechargeOrdersExportRange.value.mode === 'absolute'
  if (rechargeOrdersPage.value === 1) loadAdminRechargeOrders()
  else rechargeOrdersPage.value = 1
  openPaidLink()
}, { flush: 'post' })
watch([() => props.tab, () => props.canManageFinance, () => adminSession.mode, () => adminSession.userId], closeOrder, { flush: 'sync' })
onBeforeUnmount(() => {
  active = false
  ++listRevision
  closeOrder()
})

function rechargeStatusTagType(status) {
  if (status === 'paid') return 'success'
  if (status === 'pending') return 'warning'
  if (status === 'failed') return 'danger'
  return 'info'
}

function creemReceipt(order) {
  if (order?.channel !== 'creem') return null
  const paid = minorToDecimalString(order.providerPaidMinor, order.currency)
  const tax = minorToDecimalString(order.providerTaxMinor, order.currency)
  if (paid == null && tax == null) return null
  return { paid, tax: tax ?? '0.00' }
}

const orderRows = computed(() => rechargeOrders.value.items.map(order => ({ order, receipt: creemReceipt(order) })))
const detailReceipt = computed(() => creemReceipt(rechargeOrderDetail.value))

watch([rechargeOrdersPage, rechargeOrdersPageSize], () => { if (props.tab === 'rechargeOrders') loadAdminRechargeOrders() })

defineExpose({ load: loadAdminRechargeOrders, loading: rechargeOrdersLoading })
</script>

<template>
  <!-- 10. B2C Recharge Orders & Manual Complete Tab (finance) -->
  <div v-if="tab === 'rechargeOrders' && canManageFinance" class="card">
    <div class="card-header u-wrap u-gap-3">
      <div>
        <h2>{{ tr('充值订单核对与人工补单') }}</h2>
        <div class="u-caption u-mt-1">{{ tr('分页检索团队充值订单；核实外部商户账单后可对未入账订单执行人工补单并留存永久审计。') }}</div>
      </div>
      <div class="u-actions-group">
        <HistoryFilter kind="team" v-model="rechargeOrdersFilter.teamId" :label="tr('团队 ID')" :load-page="teamChoices()" :items="reportTeamItems(rechargeOrders.items)"
          @submit="rechargeOrdersPage === 1 ? loadAdminRechargeOrders() : rechargeOrdersPage = 1" />
        <ElSelect
          v-model="rechargeOrdersFilter.channel"
          class="u-w-term"
          popper-class="zw-select-popper"
          :empty-values="[null, undefined]"
          :placeholder="tr('全部渠道')"
          :aria-label="tr('支付渠道')"
        >
          <ElOption value="" :label="tr('全部渠道')" />
          <ElOption value="epay" :label="tr('易支付 (EPay)')" />
          <ElOption value="stripe" label="Stripe Checkout" />
          <ElOption value="creem" label="Creem" />
        </ElSelect>
        <ElSelect
          v-model="rechargeOrdersFilter.status"
          class="u-w-short"
          popper-class="zw-select-popper"
          :empty-values="[null, undefined]"
          :placeholder="tr('全部状态')"
          :aria-label="tr('状态')"
        >
          <ElOption value="" :label="tr('全部状态')" />
          <ElOption value="pending" :label="tr('待支付')" />
          <ElOption value="paid" :label="tr('已入账')" />
          <ElOption value="failed" :label="tr('支付失败')" />
          <ElOption value="expired" :label="tr('已过期')" />
        </ElSelect>
        <ElButton class="btn btn-primary btn-sm" :disabled="rechargeOrdersLoading" @click="rechargeOrdersPage === 1 ? loadAdminRechargeOrders() : rechargeOrdersPage = 1">{{ tr('查询') }}</ElButton>
        <TimeRangePicker
          :model-value="rechargeOrdersExportRange"
          @update:model-value="setWindow"
          align="left"
          :presets="billingPresets"
          :time-zone="adminSession.timeZone"
          :max-days="93"
        />
        <ElButton class="btn btn-sm" :disabled="!!csvExportingKind" @click="emit('export', 'orders', rechargeOrdersExportRange, rechargeOrdersFilter)">
          <Download :size="13" />
          <span>{{ csvExportingKind === 'orders' ? tr('导出中…') : tr('导出 CSV') }}</span>
        </ElButton>
      </div>
    </div>
    <div v-if="limited" class="u-inset-header u-actions-group">
      <span class="sub">{{ tr('按下单时间筛选订单与导出结果') }}</span>
      <ElButton link type="primary" @click="setWindow()">{{ tr('查看全部日期') }}</ElButton>
    </div>
    <div v-if="csvExportError" class="u-inset-header">
      <ElAlert type="error" :closable="false" show-icon role="alert">{{ csvExportError }}</ElAlert>
    </div>
    <div class="table-wrap">
      <ElTable class="zw-table commerce-table" table-layout="auto" :data="orderRows" row-key="order.orderId"
        :empty-text="rechargeOrdersLoading ? tr('加载中…') : tr('暂无匹配的充值订单。')">
        <ElTableColumn :label="tr('订单号 / 时间')">
          <template #default="{ row: { order: o } }">
            <div class="id-row">
              <span class="mono id-ellipsis order-id-ell" :title="o.orderId">{{ o.orderId }}</span>
              <ElButton class="btn btn-ghost btn-sm btn-icon copy-inline-btn" :aria-label="tr('复制订单号')" @click="emit('copy', o.orderId, tr('已复制订单号'))">
                <Copy :size="11" />
              </ElButton>
            </div>
            <div class="num id-sub">{{ fmtTime(o.createTime) }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('团队 ID')">
          <template #default="{ row: { order: o } }">
            <span class="mono"><span class="id-ellipsis team-id-ell" :title="o.teamId">{{ o.teamId }}</span></span>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('渠道与商品')">
          <template #default="{ row: { order: o } }">
            <div class="u-actions u-gap-2">
              <ElTag type="info" effect="light" size="small">{{ formatRechargeChannel(o.channel) }}</ElTag>
              <ElTag v-if="o.channel === 'creem' && o.creemTestMode" type="warning" effect="light" size="small">{{ tr('测试') }}</ElTag>
            </div>
            <div v-if="o.creemProductId" class="mono id-ellipsis team-id-ell id-sub" :title="o.creemProductId">{{ o.creemProductId }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('本金 / 赠金')">
          <template #default="{ row: { order: o } }">
            <div class="num u-nowrap">
              <div class="u-semibold" :title="formatExactDecimal(o.amount, o.currency)">{{ formatSummaryMoney(o.amount, o.currency) }}</div>
              <div v-if="o.bonusAmount && !isExactZero(o.bonusAmount)" class="u-size-12 u-ok"
                :title="formatExactDecimal(o.bonusAmount, o.currency)">{{ tr('+ 赠 {0}', formatSummaryMoney(o.bonusAmount, o.currency)) }}</div>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('实付 / 税额')">
          <template #default="{ row: { order: o, receipt } }">
            <div class="num u-size-12 u-nowrap">
              <template v-if="receipt">
                <div :title="formatExactDecimal(receipt.paid, o.currency)">{{ formatSummaryMoney(receipt.paid, o.currency) }}</div>
                <div class="id-sub" :title="formatExactDecimal(receipt.tax, o.currency)">{{ tr('税 {0}', formatSummaryMoney(receipt.tax, o.currency)) }}</div>
              </template>
              <span v-else-if="o.channel === 'creem'" class="u-muted">{{ tr('待签名回执') }}</span>
              <span v-else class="u-muted">—</span>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('状态 / 流水号')">
          <template #default="{ row: { order: o } }">
            <ElTag :type="rechargeStatusTagType(o.status)" effect="light" size="small">{{ formatRechargeStatus(o.status) }}</ElTag>
            <div v-if="o.providerTradeNo" class="mono id-ellipsis team-id-ell id-sub" :title="o.providerTradeNo">{{ o.providerTradeNo }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('操作')">
          <template #default="{ row: { order: o } }">
            <div class="u-nowrap">
              <div class="row-actions">
                <ElButton class="btn btn-sm" @click="openAdminOrderDetail(o)"><Eye :size="12" /><span>{{ tr('详情') }}</span></ElButton>
                <ElButton class="btn btn-sm" @click="canManageFinance && emit('navigate', 'billing', orderContext(o, adminSession.timeZone))">{{ tr('当日账单') }} <ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                <ElButton v-if="o.status !== 'paid'" class="btn btn-sm btn-primary" :disabled="manualCompleteBusy" @click="openAdminOrderDetail(o, true)">
                  <CheckCircle2 :size="12" /><span>{{ tr('人工补单') }}</span>
                </ElButton>
              </div>
            </div>
          </template>
        </ElTableColumn>
      </ElTable>
    </div>
    <PaginationBar v-model:page="rechargeOrdersPage" v-model:page-size="rechargeOrdersPageSize" :total="rechargeOrders.total" />
  </div>

  <!-- Admin Recharge Order Detail Modal -->
  <EditorDialog ref="rechargeOrderDetailDialog" class="modal order-detail" @cancel="dismissOrder"
    @close="!rechargeOrderDetailDialog?.open && resetManualComplete()">
    <div v-if="!rechargeOrderDetail" class="modal-body">
      <p v-if="readingOrder" role="status">{{ tr('加载中…') }}</p>
      <p v-else-if="manualCompleteError" role="alert">{{ manualCompleteError }}</p>
      <ElButton class="btn" @click="dismissOrder">{{ tr('关闭') }}</ElButton>
    </div>
    <div v-else class="modal-inner">
      <div class="modal-header">
        <div>
          <h3>{{ tr('充值订单详情') }}</h3>
          <div class="mono u-caption u-mt-1">{{ rechargeOrderDetail.orderId }}</div>
        </div>
        <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="dismissOrder"><X :size="16" /></ElButton>
      </div>
      <div class="modal-body">
        <div class="summary-grid">
          <div class="summary-cell"><div class="hint">{{ tr('状态') }}</div><div><ElTag :type="rechargeStatusTagType(rechargeOrderDetail.status)" effect="light" size="small">{{ formatRechargeStatus(rechargeOrderDetail.status) }}</ElTag></div></div>
          <div class="summary-cell"><div class="hint">{{ tr('渠道') }}</div><div>{{ formatRechargeChannel(rechargeOrderDetail.channel) }} <ElTag v-if="rechargeOrderDetail.creemTestMode" type="warning" effect="light" size="small">testMode</ElTag></div></div>
          <div class="summary-cell"><div class="hint">{{ tr('锁定本金') }}</div><div class="num u-semibold">{{ formatExactDecimal(rechargeOrderDetail.amount, rechargeOrderDetail.currency) }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('锁定赠金') }}</div><div class="num u-semibold u-ok">{{ formatExactDecimal(rechargeOrderDetail.bonusAmount, rechargeOrderDetail.currency) }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('目标团队') }}</div><div class="mono u-size-12 u-break-all">{{ rechargeOrderDetail.teamId }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('付款人 ID') }}</div><div class="mono u-size-12 u-break-all">{{ rechargeOrderDetail.payerId }}</div></div>
          <div v-if="rechargeOrderDetail.channel === 'creem'" class="summary-cell"><div class="hint">{{ tr('Creem 商品快照') }}</div><div class="mono">{{ rechargeOrderDetail.creemProductId || '—' }}</div></div>
          <div v-if="rechargeOrderDetail.channel === 'creem'" class="summary-cell">
            <div class="hint">{{ tr('回执实付 / 税额') }}</div>
            <div class="num">
              <template v-if="detailReceipt">
                {{ tr('{0}（税 {1}）', formatExactDecimal(detailReceipt.paid, rechargeOrderDetail.currency), formatExactDecimal(detailReceipt.tax, rechargeOrderDetail.currency)) }}
              </template>
              <span v-else class="u-muted">{{ tr('待签名回执') }}</span>
            </div>
          </div>
          <div class="summary-cell form-wide"><div class="hint">{{ tr('第三方流水号') }}</div><div class="mono u-break-all">{{ rechargeOrderDetail.providerTradeNo || tr('尚未回填') }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('创建时间') }}</div><div class="num">{{ fmtTime(rechargeOrderDetail.createTime) }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('支付 / 过期时间') }}</div><div class="num">{{ rechargeOrderDetail.paidAt ? fmtTime(rechargeOrderDetail.paidAt) : tr('过期 {0}', fmtTime(rechargeOrderDetail.expiresAt)) }}</div></div>
        </div>
        <form v-if="manualCompleteOrder" id="manual-complete" class="manual-complete" @submit.prevent="submitManualComplete">
          <h3>{{ tr('财务人工核实补单') }}</h3>
          <strong>{{ tr('入账本金') }} {{ formatExactDecimal(manualCompleteOrder.amount, manualCompleteOrder.currency) }} ·
            {{ tr('入账赠金') }} {{ formatExactDecimal(manualCompleteOrder.bonusAmount, manualCompleteOrder.currency) }}</strong>
        <ElAlert type="info" :closable="false" show-icon>
          <strong>{{ tr('流水号口径：') }}</strong>{{ tr('{0}。同订单重复提交同一流水号保持幂等不重复入账；若返回 409 冲突，请核查该流水号是否已关联其他订单。', manualTradeNoHint(manualCompleteOrder.channel)) }}
        </ElAlert>
        <div class="field">
          <label for="mc-trade-no">{{ tr('第三方商户流水号') }}</label>
          <ElInput
            id="mc-trade-no"
            ref="tradeInput"
            :disabled="manualCompleteBusy || readingOrder || unverifiedOrder"
            v-model="manualCompleteForm.providerTradeNo"
            class="mono"
            :placeholder="tr('如：{0}', manualCompleteOrder.channel === 'creem' ? 'ord_...' : manualCompleteOrder.channel === 'stripe' ? 'cs_live_...' : 'trade_no')"
            required
          />
        </div>
        <div class="field">
          <label for="mc-note">{{ tr('财务核实说明') }}</label>
          <ElInput id="mc-note" v-model="manualCompleteForm.note" type="textarea" :rows="3" :disabled="manualCompleteBusy || readingOrder || unverifiedOrder" :placeholder="tr('例如：已在商户后台核实付款成功与金额一致，因 Webhook 超时执行人工补单')" required />
          <span class="field-focus-tip">{{ tr('写入永久操作审计') }}</span>
        </div>
        </form>
        <ElAlert v-if="manualCompleteError" type="error" :closable="false" show-icon role="alert">{{ manualCompleteError }}</ElAlert>
        <ElButton v-if="unverifiedOrder" class="btn btn-sm" :disabled="readingOrder" @click="rereadOrder">{{ tr('重查原单') }}</ElButton>
      </div>
      <div class="modal-footer">
        <ElButton v-if="!manualCompleteOrder && rechargeOrderDetail.status !== 'paid'" ref="manualTrigger" class="btn btn-primary" :disabled="manualCompleteBusy || unverifiedOrder" @click="completeFromDetail">{{ tr('去人工补单') }}</ElButton>
        <ElButton class="btn" :disabled="manualCompleteBusy" @click="dismissOrder">{{ manualCompleteOrder ? tr('取消') : tr('关闭') }}</ElButton>
        <ElButton v-if="manualCompleteOrder" form="manual-complete" class="btn btn-primary" native-type="submit" :disabled="manualCompleteBusy || readingOrder || unverifiedOrder">{{ manualCompleteBusy ? tr('补单入账中…') : tr('确认核实并补单入账') }}</ElButton>
      </div>
    </div>
  </EditorDialog>
</template>

<style scoped>
.manual-complete { display: grid; gap: var(--space-4); border-top: 1px solid var(--border); padding-top: var(--space-5); }
.order-detail .modal-body > * { flex-shrink: 0; }
.order-detail .modal-footer { flex-wrap: wrap; }
</style>
