<script setup>
import { tr } from '../../i18n/index.js'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { CheckCircle2, Copy, Download, Eye, X } from 'lucide-vue-next'
import PaginationBar from '../PaginationBar.vue'
import HistoryFilter from '../catalog/HistoryFilter.vue'
import { reportTeamItems, teamChoices } from '../reports/reportChoices.js'
import TimeRangePicker from '../TimeRangePicker.vue'
import { adminSession, controlApi, fmtTime } from '../../api/client.js'
import { orderContext } from '../../utils/routeContext.js'
import {
  createRelativeRange, formatExactDecimal, formatRechargeChannel, formatRechargeStatus,
  formatSummaryMoney, isExactZero, minorToDecimalString,
} from '../../utils/format.js'

const props = defineProps({
  tab: String,
  initialTeamId: String,
  canManageFinance: Boolean,
  billingPresets: Array,
  csvExportError: String,
  csvExportingKind: String,
})
const emit = defineEmits(['toast', 'copy', 'navigate', 'export'])

// B2C Commerce: Recharge Orders & Manual Complete (finance)
const rechargeOrders = ref({ items: [], total: 0 })
const rechargeOrdersLoading = ref(false)
const rechargeOrdersFilter = reactive({ teamId: props.canManageFinance && props.initialTeamId || '', channel: '', status: '' })
const rechargeOrdersExportRange = ref(createRelativeRange('30d', adminSession.timeZone))
const rechargeOrdersPage = ref(1)
const rechargeOrdersPageSize = ref(20)
const rechargeOrderDetailDialog = ref(null)
const rechargeOrderDetail = ref(null)
const manualCompleteDialog = ref(null)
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
    const orders = await controlApi.listRechargeOrders({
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

async function openAdminOrderDetail(row) {
  if (!props.canManageFinance) return
  const revision = ++detailRevision
  try {
    const order = await controlApi.getRechargeOrder(row.orderId)
    if (revision !== detailRevision || !props.canManageFinance) return
    rechargeOrderDetail.value = order
    rechargeOrderDetailDialog.value?.showModal()
  } catch (e) {
    if (revision === detailRevision) emit('toast', e.message || tr('读取订单详情失败'), 'danger')
  }
}

function openManualComplete(order) {
  if (!props.canManageFinance || manualCompleteBusy.value || !order || order.status === 'paid') return
  ++detailRevision
  manualCompleteOrder.value = order
  manualCompleteError.value = ''
  manualCompleteForm.providerTradeNo = ''
  manualCompleteForm.note = ''
  manualCompleteDialog.value?.showModal()
}

function completeFromDetail() {
  const order = rechargeOrderDetail.value
  rechargeOrderDetailDialog.value?.close()
  openManualComplete(order)
}

function manualTradeNoHint(channel) {
  if (channel === 'stripe') return tr('填写 Stripe 后台核实后的 Checkout Session ID（如 cs_live_...）')
  if (channel === 'epay') return tr('填写易支付商户后台核实后的订单流水号 trade_no')
  if (channel === 'creem') return tr('填写 Creem 商户订单流水 object.order.id（必须以 ord_ 开头）')
  return tr('填写支付机构核实后的第三方流水号')
}

async function submitManualComplete() {
  if (!props.canManageFinance || manualCompleteBusy.value || !manualCompleteOrder.value) return
  manualCompleteError.value = ''
  const trade = manualCompleteForm.providerTradeNo.trim()
  const note = manualCompleteForm.note.trim()
  if (!trade || !note) {
    manualCompleteError.value = tr('请填写第三方流水号与核实说明（均写入永久操作审计）')
    return
  }
  manualCompleteBusy.value = true
  try {
    const updated = await controlApi.completeRechargeOrder(manualCompleteOrder.value.orderId, {
      providerTradeNo: trade,
      note,
    })
    manualCompleteDialog.value?.close()
    emit('toast', tr('订单 {0} 人工补单完成，资金已入账', updated.orderId))
    await loadAdminRechargeOrders()
  } catch (e) {
    const message = e.status === 409
      ? tr('业务冲突 (409)：{0}', e.message || tr('流水号已被其他订单使用或订单已用另一笔流水入账，请核对商户账单。'))
      : (e.message || tr('人工补单失败'))
    if (manualCompleteDialog.value?.open) manualCompleteError.value = message
    else emit('toast', message, 'danger')
  } finally {
    manualCompleteBusy.value = false
  }
}

function resetManualComplete() {
  if (active && manualCompleteDialog.value?.open) return
  manualCompleteOrder.value = null
  manualCompleteForm.providerTradeNo = ''
  manualCompleteForm.note = ''
  manualCompleteError.value = ''
}

watch([() => props.tab, () => props.canManageFinance], () => {
  ++detailRevision
  rechargeOrderDetailDialog.value?.close()
  manualCompleteDialog.value?.close()
})
onBeforeUnmount(() => {
  active = false
  ++detailRevision
  resetManualComplete()
})

function rechargeStatusBadge(status) {
  if (status === 'paid') return 'badge-ok'
  if (status === 'pending') return 'badge-warn'
  if (status === 'failed') return 'badge-danger'
  return ''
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
    <div class="card-header" style="flex-wrap: wrap; gap: 8px">
      <div>
        <h2>{{ tr('充值订单核对与人工补单') }}</h2>
        <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ tr('分页检索团队充值订单；核实外部商户账单后可对未入账订单执行人工补单并留存永久审计。') }}</div>
      </div>
      <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
        <HistoryFilter v-model="rechargeOrdersFilter.teamId" :label="tr('团队 ID')" :load-page="teamChoices()" :items="reportTeamItems(rechargeOrders.items)"
          style="width: 218px" :placeholder="tr('全部团队')" @submit="rechargeOrdersPage === 1 ? loadAdminRechargeOrders() : rechargeOrdersPage = 1" />
        <select v-model="rechargeOrdersFilter.channel" class="select" style="width: auto">
          <option value="">{{ tr('全部渠道') }}</option>
          <option value="epay">{{ tr('易支付 (EPay)') }}</option>
          <option value="stripe">Stripe Checkout</option>
          <option value="creem">Creem</option>
        </select>
        <select v-model="rechargeOrdersFilter.status" class="select" style="width: auto">
          <option value="">{{ tr('全部状态') }}</option>
          <option value="pending">{{ tr('待支付') }}</option>
          <option value="paid">{{ tr('已入账') }}</option>
          <option value="failed">{{ tr('支付失败') }}</option>
          <option value="expired">{{ tr('已过期') }}</option>
        </select>
        <button class="btn btn-primary btn-sm" type="button" :disabled="rechargeOrdersLoading" @click="rechargeOrdersPage === 1 ? loadAdminRechargeOrders() : rechargeOrdersPage = 1">{{ tr('查询') }}</button>
        <TimeRangePicker
          v-model="rechargeOrdersExportRange"
          align="left"
          :presets="billingPresets"
          :time-zone="adminSession.timeZone"
          :max-days="93"
        />
        <button class="btn btn-sm" type="button" :disabled="!!csvExportingKind" @click="emit('export', 'orders', rechargeOrdersExportRange, rechargeOrdersFilter)">
          <Download :size="13" />
          <span>{{ csvExportingKind === 'orders' ? tr('导出中…') : tr('导出 CSV') }}</span>
        </button>
      </div>
    </div>
    <div v-if="csvExportError" style="padding: 10px 16px 0">
      <div class="alert alert-danger" style="margin: 0">{{ csvExportError }}</div>
    </div>
    <div class="table-wrap">
      <table class="data-table commerce-table">
        <thead>
          <tr>
            <th>{{ tr('订单号 / 时间') }}</th>
            <th>{{ tr('团队 ID') }}</th>
            <th>{{ tr('渠道与商品') }}</th>
            <th>{{ tr('本金 / 赠金') }}</th>
            <th>{{ tr('实付 / 税额') }}</th>
            <th>{{ tr('状态 / 流水号') }}</th>
            <th style="text-align: right">{{ tr('操作') }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="{ order: o, receipt } in orderRows" :key="o.orderId">
            <td>
              <div class="id-row">
                <span class="mono id-ellipsis order-id-ell" :title="o.orderId">{{ o.orderId }}</span>
                <button type="button" class="btn btn-ghost btn-sm btn-icon copy-inline-btn" :title="tr('复制订单号')" @click="emit('copy', o.orderId, tr('已复制订单号'))">
                  <Copy :size="11" />
                </button>
              </div>
              <div class="num id-sub">{{ fmtTime(o.createTime) }}</div>
            </td>
            <td class="mono"><span class="id-ellipsis team-id-ell" :title="o.teamId">{{ o.teamId }}</span></td>
            <td>
              <div style="display: flex; gap: 4px; align-items: center; flex-wrap: wrap">
                <span class="badge">{{ formatRechargeChannel(o.channel) }}</span>
                <span v-if="o.channel === 'creem' && o.creemTestMode" class="badge badge-warn">{{ tr('测试') }}</span>
              </div>
              <div v-if="o.creemProductId" class="mono id-ellipsis team-id-ell id-sub" :title="o.creemProductId">{{ o.creemProductId }}</div>
            </td>
            <td class="num" style="white-space: nowrap">
              <div style="font-weight: 600" :title="formatExactDecimal(o.amount, o.currency)">{{ formatSummaryMoney(o.amount, o.currency) }}</div>
              <div v-if="o.bonusAmount && !isExactZero(o.bonusAmount)" style="font-size: 11.5px; color: var(--ok)"
                :title="formatExactDecimal(o.bonusAmount, o.currency)">{{ tr('+ 赠 {0}', formatSummaryMoney(o.bonusAmount, o.currency)) }}</div>
            </td>
            <td class="num" style="font-size: 12px; white-space: nowrap">
              <template v-if="receipt">
                <div :title="formatExactDecimal(receipt.paid, o.currency)">{{ formatSummaryMoney(receipt.paid, o.currency) }}</div>
                <div class="id-sub" :title="formatExactDecimal(receipt.tax, o.currency)">{{ tr('税 {0}', formatSummaryMoney(receipt.tax, o.currency)) }}</div>
              </template>
              <span v-else-if="o.channel === 'creem'" style="color: var(--text-muted)">{{ tr('待签名回执') }}</span>
              <span v-else style="color: var(--text-muted)">—</span>
            </td>
            <td>
              <span class="badge" :class="rechargeStatusBadge(o.status)">{{ formatRechargeStatus(o.status) }}</span>
              <div v-if="o.providerTradeNo" class="mono id-ellipsis team-id-ell id-sub" :title="o.providerTradeNo">{{ o.providerTradeNo }}</div>
            </td>
            <td style="text-align: right; white-space: nowrap">
              <div class="row-actions">
                <button class="btn btn-sm" type="button" @click="openAdminOrderDetail(o)"><Eye :size="12" /><span>{{ tr('详情') }}</span></button>
                <button class="btn btn-sm" type="button" @click="emit('navigate', 'billing', orderContext(o, adminSession.timeZone))">{{ tr('当日账单') }}</button>
                <button v-if="o.status !== 'paid'" class="btn btn-sm btn-primary" type="button" :disabled="manualCompleteBusy" @click="openManualComplete(o)">
                  <CheckCircle2 :size="12" /><span>{{ tr('人工补单') }}</span>
                </button>
              </div>
            </td>
          </tr>
          <tr v-if="!rechargeOrders.items.length && !rechargeOrdersLoading">
            <td colspan="7" class="empty-state">{{ tr('暂无匹配的充值订单。') }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <PaginationBar v-model:page="rechargeOrdersPage" v-model:page-size="rechargeOrdersPageSize" :total="rechargeOrders.total" />
  </div>

  <!-- Admin Recharge Order Detail Modal -->
  <dialog ref="rechargeOrderDetailDialog" class="modal" @click.self="rechargeOrderDetailDialog?.close()">
    <div v-if="rechargeOrderDetail" class="modal-inner">
      <div class="modal-header">
        <div>
          <h3>{{ tr('充值订单详情') }}</h3>
          <div class="mono" style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ rechargeOrderDetail.orderId }}</div>
        </div>
        <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="rechargeOrderDetailDialog?.close()"><X :size="16" /></button>
      </div>
      <div class="modal-body">
        <div class="summary-grid">
          <div class="summary-cell"><div class="hint">{{ tr('状态') }}</div><div><span class="badge" :class="rechargeStatusBadge(rechargeOrderDetail.status)">{{ formatRechargeStatus(rechargeOrderDetail.status) }}</span></div></div>
          <div class="summary-cell"><div class="hint">{{ tr('渠道') }}</div><div>{{ formatRechargeChannel(rechargeOrderDetail.channel) }} <span v-if="rechargeOrderDetail.creemTestMode" class="badge badge-warn">testMode</span></div></div>
          <div class="summary-cell"><div class="hint">{{ tr('锁定本金') }}</div><div class="num" style="font-weight: 650">{{ formatExactDecimal(rechargeOrderDetail.amount, rechargeOrderDetail.currency) }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('锁定赠金') }}</div><div class="num" style="font-weight: 650; color: var(--ok)">{{ formatExactDecimal(rechargeOrderDetail.bonusAmount, rechargeOrderDetail.currency) }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('目标团队') }}</div><div class="mono" style="font-size: 12px; word-break: break-all">{{ rechargeOrderDetail.teamId }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('付款人 ID') }}</div><div class="mono" style="font-size: 12px; word-break: break-all">{{ rechargeOrderDetail.payerId }}</div></div>
          <div v-if="rechargeOrderDetail.channel === 'creem'" class="summary-cell"><div class="hint">{{ tr('Creem 商品快照') }}</div><div class="mono">{{ rechargeOrderDetail.creemProductId || '—' }}</div></div>
          <div v-if="rechargeOrderDetail.channel === 'creem'" class="summary-cell">
            <div class="hint">{{ tr('回执实付 / 税额') }}</div>
            <div class="num">
              <template v-if="detailReceipt">
                {{ tr('{0}（税 {1}）', formatExactDecimal(detailReceipt.paid, rechargeOrderDetail.currency), formatExactDecimal(detailReceipt.tax, rechargeOrderDetail.currency)) }}
              </template>
              <span v-else style="color: var(--text-muted)">{{ tr('待签名回执') }}</span>
            </div>
          </div>
          <div class="summary-cell" style="grid-column: 1 / -1"><div class="hint">{{ tr('第三方流水号') }}</div><div class="mono" style="word-break: break-all">{{ rechargeOrderDetail.providerTradeNo || tr('尚未回填') }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('创建时间') }}</div><div class="num">{{ fmtTime(rechargeOrderDetail.createTime) }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('支付 / 过期时间') }}</div><div class="num">{{ rechargeOrderDetail.paidAt ? fmtTime(rechargeOrderDetail.paidAt) : tr('过期 {0}', fmtTime(rechargeOrderDetail.expiresAt)) }}</div></div>
        </div>
      </div>
      <div class="modal-footer">
        <button v-if="rechargeOrderDetail.status !== 'paid'" class="btn btn-primary" type="button" :disabled="manualCompleteBusy" @click="completeFromDetail">{{ tr('去人工补单') }}</button>
        <button class="btn" type="button" @click="rechargeOrderDetailDialog?.close()">{{ tr('关闭') }}</button>
      </div>
    </div>
  </dialog>

  <!-- Manual Complete Recharge Order Modal -->
  <dialog ref="manualCompleteDialog" @close="resetManualComplete" class="modal" @click.self="manualCompleteDialog?.close()">
    <form v-if="manualCompleteOrder" class="modal-inner" @submit.prevent="submitManualComplete">
      <div class="modal-header">
        <div>
          <h3>{{ tr('财务人工核实补单') }}</h3>
          <div class="mono" style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ manualCompleteOrder.orderId }}</div>
        </div>
        <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="manualCompleteDialog?.close()"><X :size="16" /></button>
      </div>
      <div class="modal-body">
        <div class="summary-grid">
          <div class="summary-cell"><div class="hint">{{ tr('支付渠道') }}</div><div>{{ formatRechargeChannel(manualCompleteOrder.channel) }} <span v-if="manualCompleteOrder.creemTestMode" class="badge badge-warn">testMode</span></div></div>
          <div class="summary-cell"><div class="hint">{{ tr('当前状态') }}</div><div><span class="badge" :class="rechargeStatusBadge(manualCompleteOrder.status)">{{ formatRechargeStatus(manualCompleteOrder.status) }}</span></div></div>
          <div class="summary-cell"><div class="hint">{{ tr('入账本金') }}</div><div class="num" style="font-weight: 700">{{ formatExactDecimal(manualCompleteOrder.amount, manualCompleteOrder.currency) }}</div></div>
          <div class="summary-cell"><div class="hint">{{ tr('入账赠金') }}</div><div class="num" style="font-weight: 700; color: var(--ok)">{{ formatExactDecimal(manualCompleteOrder.bonusAmount, manualCompleteOrder.currency) }}</div></div>
        </div>
        <div class="alert alert-info" style="margin: 0">
          <strong>{{ tr('流水号口径：') }}</strong>{{ tr('{0}。同订单重复提交同一流水号保持幂等不重复入账；若返回 409 冲突，请核查该流水号是否已关联其他订单。', manualTradeNoHint(manualCompleteOrder.channel)) }}
        </div>
        <div class="field">
          <label for="mc-trade-no">{{ tr('第三方商户流水号 (providerTradeNo)') }}</label>
          <input
            id="mc-trade-no"
            v-model="manualCompleteForm.providerTradeNo"
            class="input mono"
            :placeholder="manualCompleteOrder.channel === 'creem' ? 'ord_...' : manualCompleteOrder.channel === 'stripe' ? 'cs_live_...' : 'trade_no'"
            required
          />
        </div>
        <div class="field">
          <label for="mc-note">{{ tr('财务核实说明 (note，写入永久审计)') }}</label>
          <textarea id="mc-note" v-model="manualCompleteForm.note" class="textarea" rows="3" :placeholder="tr('例如：已在商户后台核实付款成功与金额一致，因 Webhook 超时执行人工补单')" required />
        </div>
        <p v-if="manualCompleteError" class="alert alert-danger" role="alert" style="margin: 0">{{ manualCompleteError }}</p>
      </div>
      <div class="modal-footer">
        <button class="btn" type="button" @click="manualCompleteDialog?.close()">{{ tr('取消') }}</button>
        <button class="btn btn-primary" type="submit" :disabled="manualCompleteBusy">{{ manualCompleteBusy ? tr('补单入账中…') : tr('确认核实并补单入账') }}</button>
      </div>
    </form>
  </dialog>
</template>
