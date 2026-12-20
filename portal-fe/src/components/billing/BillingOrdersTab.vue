<script setup>
import LanguageSwitch from '../LanguageSwitch.vue'
import { tr, useMessage } from '../../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { CheckCircle2, Copy, CreditCard, ExternalLink, Eye, RefreshCw, X } from 'lucide-vue-next'
import PaginationBar from '../PaginationBar.vue'
import { DEMO_MODE_ENABLED, formatMoney, formatTime, portalApi, session } from '../../api/client.js'
import { orderContext } from '../../utils/routeContext.js'
import {
  buildRechargeOrderPayload,
  buildRechargeReturnUrls,
  computeOfferBonusPreview,
  filterRechargeChannels,
  filterRechargeOffers,
  formatExactDecimal,
  formatMinorCurrency,
  formatRechargeChannel,
  formatRechargeStatus,
  formatSummaryMoney,
  isExactZero,
  minorToDecimalString,
  validateRechargeDecimal,
} from '../../utils/format.js'

const demoEnabled = DEMO_MODE_ENABLED === true

const props = defineProps({
  team: { type: Object, required: true },
  active: Boolean,
  tz: String,
  walletCurrency: String,
  modelWarning: String,
  reloadWallet: { type: Function, required: true },
})
const emit = defineEmits(['toast', 'navigate', 'copy'])

const STORAGE_PENDING_RECHARGE = 'llm_portal_pending_recharge_order'

// Online Recharge Modal & Polling state
const rechargeDialog = ref(null)
const rechargeOptions = ref({ channels: [], offers: [] })
const rechargeOptsLoading = ref(false)
const rechargeSubmitting = ref(false)
const rechargeError = useMessage()
const rechargeForm = reactive({
  channel: '',
  offerId: '',
  customAmount: '',
  payType: '',
})
const activeCheckout = ref(null) // { orderId, teamId, channel, currency, amount, bonusAmount, checkoutUrl, status, createdAt }
const pollingOrder = ref(false)
let pollTimer = null
let disposed = false
let optionsRevision = 0
let ordersRevision = 0
let detailRevision = 0
const demoPaying = ref(false)
const statusReads = new Map()

// Recharge Orders tab
const ordersData = ref({ items: [], total: 0 })
const ordersLoading = ref(false)
const ordersFilter = reactive({ channel: '', status: '' })
const ordersPage = ref(1)
const ordersPageSize = ref(20)
const orderDetailDialog = ref(null)
const orderDetail = ref(null)

const availableChannels = computed(() => filterRechargeChannels(rechargeOptions.value.channels, props.walletCurrency))
const selectedChannelObj = computed(() => availableChannels.value.find(c => c.channel === rechargeForm.channel) || null)
const availableOffers = computed(() => filterRechargeOffers(rechargeOptions.value.offers, props.walletCurrency, rechargeForm.channel))
const selectedOfferObj = computed(() => availableOffers.value.find(o => o.id === rechargeForm.offerId) || null)

const customAmountCheck = computed(() => {
  const offer = selectedOfferObj.value
  if (!offer || offer.mode !== 'custom') return { ok: true, error: '' }
  return validateRechargeDecimal(rechargeForm.customAmount, {
    min: offer.amount,
    max: offer.maxAmount,
    currency: offer.currency || props.walletCurrency,
  })
})

const previewAmount = computed(() => {
  if (selectedOfferObj.value?.mode === 'fixed') return selectedOfferObj.value.amount
  return customAmountCheck.value.ok ? rechargeForm.customAmount : null
})

const previewBonusAmount = computed(() => {
  const offer = selectedOfferObj.value
  if (!offer) return '0'
  if (offer.mode === 'fixed') return computeOfferBonusPreview(offer, offer.amount)
  if (!customAmountCheck.value.ok) return '0'
  return computeOfferBonusPreview(offer, rechargeForm.customAmount)
})

const payTypeLabels = {
  get alipay() { return tr('支付宝') },
  get wxpay() { return tr('微信支付') },
  get qqpay() { return tr('QQ 钱包') },
  get bank() { return tr('网银') },
}

function fmtPayType(pt) {
  return payTypeLabels[pt] || pt
}

function savePendingCheckout(rec) {
  activeCheckout.value = rec
  try {
    if (rec) sessionStorage.setItem(STORAGE_PENDING_RECHARGE, JSON.stringify(rec))
    else sessionStorage.removeItem(STORAGE_PENDING_RECHARGE)
  } catch {}
}

function loadPendingCheckoutForTeam(teamId) {
  try {
    const raw = sessionStorage.getItem(STORAGE_PENDING_RECHARGE)
    if (!raw) return null
    const parsed = JSON.parse(raw)
    if (!parsed?.orderId || parsed.teamId !== teamId) return null
    if (parsed.mode && parsed.mode !== session.mode) return null
    if (parsed.userId && parsed.userId !== session.user?.id) return null
    const ageMs = Date.now() - Number(parsed.createdAt || 0)
    if (ageMs > 2 * 3600_000) {
      sessionStorage.removeItem(STORAGE_PENDING_RECHARGE)
      return null
    }
    return parsed
  } catch {
    return null
  }
}

function stopOrderPolling() {
  clearTimeout(pollTimer)
  pollTimer = null
  pollingOrder.value = false
}

// Timer, visibilitychange and manual refresh may all see the same pending order.
function pollSingleOrder(orderId, { silent = false } = {}) {
  if (!orderId || disposed) return null
  if (statusReads.has(orderId)) return statusReads.get(orderId)
  const read = readOrderStatus(orderId, silent).finally(() => statusReads.delete(orderId))
  statusReads.set(orderId, read)
  return read
}

async function readOrderStatus(orderId, silent) {
  try {
    const detail = await portalApi.getRechargeOrder(orderId)
    if (disposed) return null
    if (activeCheckout.value?.orderId === orderId) {
      if (detail.status === 'paid' || detail.status === 'failed' || detail.status === 'expired') {
        stopOrderPolling()
        savePendingCheckout(null)
      } else {
        activeCheckout.value = { ...activeCheckout.value, ...detail }
      }
    }
    if (detail.status === 'paid') {
      const bonusPart = detail.bonusAmount && !isExactZero(detail.bonusAmount)
        ? tr('（含赠金 {0}）', [formatMoney(detail.bonusAmount, detail.currency)])
        : ''
      emit('toast', tr('充值订单已到账：本金 {0}{1}', [formatMoney(detail.amount, detail.currency), bonusPart]), 'ok')
      await Promise.all([props.reloadWallet(), loadRechargeOrders()])
    } else if (detail.status === 'failed' || detail.status === 'expired') {
      if (!silent) emit('toast', tr('订单状态已更新：{0}', [formatRechargeStatus(detail.status)]), 'warn')
      await loadRechargeOrders()
    } else if (!silent) {
      emit('toast', tr('订单尚未完成支付，将继续监听到账通知'), 'info')
    }
    return detail
  } catch (e) {
    if (!disposed && !silent) emit('toast', e.message || tr('查询订单状态失败'), 'danger')
    return null
  }
}

function startOrderPolling(orderId) {
  stopOrderPolling()
  if (!orderId) return
  pollingOrder.value = true
  let pollAttempts = 0
  const tick = async () => {
    if (!pollingOrder.value || activeCheckout.value?.orderId !== orderId) return
    pollAttempts += 1
    const detail = await pollSingleOrder(orderId, { silent: true })
    if (!pollingOrder.value || activeCheckout.value?.orderId !== orderId) return
    if (!detail || detail.status === 'pending') {
      if (pollAttempts < 40 && pollingOrder.value) {
        pollTimer = setTimeout(tick, 3000)
      } else {
        pollingOrder.value = false
      }
    }
  }
  pollTimer = setTimeout(tick, 2500)
}

function onVisibilityChange() {
  if (document.visibilityState === 'visible' && activeCheckout.value?.orderId && activeCheckout.value.status === 'pending') {
    pollSingleOrder(activeCheckout.value.orderId, { silent: true })
  }
}

async function loadRechargeOrders() {
  if (disposed || !props.team?.id) return
  const version = ++ordersRevision
  ordersLoading.value = true
  try {
    const data = await portalApi.listRechargeOrders(props.team.id, {
      channel: ordersFilter.channel,
      status: ordersFilter.status,
      page: ordersPage.value,
      size: ordersPageSize.value,
    })
    if (version === ordersRevision) ordersData.value = data
  } catch (e) {
    if (version !== ordersRevision) return
    ordersData.value = { items: [], total: 0 }
    if (e.status !== 404) emit('toast', e.message || tr('加载充值订单失败'), 'danger')
  } finally {
    if (version === ordersRevision) ordersLoading.value = false
  }
}

function clearRechargeForm() {
  if (rechargeDialog.value?.open) return
  optionsRevision++
  rechargeOptions.value = { channels: [], offers: [] }
  Object.assign(rechargeForm, { channel: '', offerId: '', customAmount: '', payType: '' })
  rechargeError.value = ''
  rechargeOptsLoading.value = false
}

async function openRechargeModal() {
  if (disposed || rechargeSubmitting.value || props.team.billingMode === 'POSTPAID') return
  clearRechargeForm()
  const version = ++optionsRevision
  rechargeError.value = ''
  rechargeOptsLoading.value = true
  rechargeDialog.value?.showModal()
  try {
    const opts = await portalApi.getRechargeOptions()
    if (version !== optionsRevision || !rechargeDialog.value?.open) return
    rechargeOptions.value = {
      channels: Array.isArray(opts?.channels) ? opts.channels : [],
      offers: Array.isArray(opts?.offers) ? opts.offers : [],
    }
    const chList = filterRechargeChannels(rechargeOptions.value.channels, props.walletCurrency)
    const nextChannel = chList.some(c => c.channel === rechargeForm.channel)
      ? rechargeForm.channel
      : (chList[0]?.channel || '')
    selectRechargeChannel(nextChannel)
  } catch (e) {
    if (version !== optionsRevision) return
    rechargeError.value = e.message || (() => tr('加载在线充值选项失败'))
  } finally {
    if (version === optionsRevision) rechargeOptsLoading.value = false
  }
}

function selectRechargeChannel(channel) {
  rechargeForm.channel = channel
  const chObj = availableChannels.value.find(c => c.channel === channel)
  rechargeForm.payType = channel === 'epay' ? (chObj?.payTypes?.[0] || '') : ''
  const offers = filterRechargeOffers(rechargeOptions.value.offers, props.walletCurrency, channel)
  if (!offers.some(o => o.id === rechargeForm.offerId)) {
    const first = offers[0]
    rechargeForm.offerId = first?.id || ''
    rechargeForm.customAmount = first?.mode === 'custom' ? String(first.amount || '') : ''
  }
}

function selectRechargeOffer(offer) {
  rechargeForm.offerId = offer.id
  if (offer.mode === 'custom') {
    rechargeForm.customAmount = String(offer.amount || '')
  } else {
    rechargeForm.customAmount = ''
  }
}

async function submitRechargeOrder() {
  if (disposed || rechargeSubmitting.value || rechargeOptsLoading.value || props.team.billingMode === 'POSTPAID') return
  rechargeError.value = ''
  const offer = selectedOfferObj.value
  const ch = rechargeForm.channel
  if (!ch || !offer) {
    rechargeError.value = () => tr('请先选择可用的支付渠道与充值档位')
    return
  }
  if (ch === 'creem' && !String(session.user?.email || '').trim()) {
    rechargeError.value = () => tr('使用 Creem 收银台前，请先在「个人与团队设置」中绑定有效邮箱。')
    return
  }
  let payload
  try {
    const urls = buildRechargeReturnUrls(typeof window !== 'undefined' ? window.location : null, ch)
    payload = buildRechargeOrderPayload({
      teamId: props.team.id,
      offer,
      channel: ch,
      customAmount: rechargeForm.customAmount,
      payType: rechargeForm.payType,
      successUrl: urls.successUrl,
      cancelUrl: urls.cancelUrl,
    })
  } catch (e) {
    rechargeError.value = e.message
    return
  }
  rechargeSubmitting.value = true
  try {
    const res = await portalApi.createRechargeOrder(payload)
    if (disposed) return
    const pending = {
      orderId: res.orderId,
      teamId: payload.teamId,
      userId: session.user?.id,
      mode: session.mode,
      channel: ch,
      currency: res.currency || offer.currency,
      amount: res.amount,
      bonusAmount: res.bonusAmount,
      status: res.status || 'pending',
      checkoutUrl: res.checkoutUrl,
      createdAt: Date.now(),
    }
    savePendingCheckout(pending)
    const openCheckout = rechargeDialog.value?.open && session.mode !== 'demo' && res.checkoutUrl
    rechargeDialog.value?.close()
    if (openCheckout) {
      window.open(res.checkoutUrl, '_blank', 'noopener')
    }
    startOrderPolling(res.orderId)
    let message = tr('充值订单已创建，正在自动监听到账状态')
    if (DEMO_MODE_ENABLED && session.mode === 'demo') message = tr('演示模式已创建待支付订单，可点击「模拟完成付款」体验到账')
    else if (openCheckout) message = tr('充值订单已创建，已打开收银台并自动监听到账状态')
    else if (res.checkoutUrl) message = tr('充值订单已创建，可从待支付订单打开收银台')
    emit('toast', message, 'info')
    if (props.active) await loadRechargeOrders()
  } catch (e) {
    if (disposed) return
    const message = e.message || tr('创建充值订单失败')
    if (rechargeDialog.value?.open) rechargeError.value = message
    else emit('toast', message, 'danger')
  } finally {
    rechargeSubmitting.value = false
  }
}

async function demoCompleteActiveOrder() {
  const orderId = activeCheckout.value?.orderId
  if (!orderId || session.mode !== 'demo' || demoPaying.value) return
  demoPaying.value = true
  try {
    await portalApi.simulateDemoRechargePaid(orderId)
    if (!disposed) await pollSingleOrder(orderId)
  } catch (e) {
    if (!disposed) emit('toast', e.message || tr('模拟付款失败'), 'danger')
  } finally {
    demoPaying.value = false
  }
}

function clearOrderDetail() {
  detailRevision++
  orderDetail.value = null
}

async function openOrderDetail(row) {
  const version = ++detailRevision
  try {
    const detail = await portalApi.getRechargeOrder(row.orderId)
    if (version !== detailRevision || !props.active) return
    orderDetail.value = detail
    orderDetailDialog.value?.showModal()
  } catch (e) {
    if (version === detailRevision) emit('toast', e.message || tr('读取订单详情失败'), 'danger')
  }
}

async function refreshOrderDetail() {
  const version = ++detailRevision
  const detail = await pollSingleOrder(orderDetail.value?.orderId)
  if (detail && version === detailRevision && orderDetailDialog.value?.open) orderDetail.value = detail
}

function rechargeStatusBadge(status) {
  if (status === 'paid') return 'badge-ok'
  if (status === 'pending') return 'badge-warn'
  if (status === 'failed') return 'badge-danger'
  return ''
}

function formatCreemReceiptSummary(order) {
  if (order.channel !== 'creem') return null
  const paid = formatMinorCurrency(order.providerPaidMinor, order.currency)
  const tax = formatMinorCurrency(order.providerTaxMinor, order.currency)
  if (!paid && !tax) return { pending: true, paid: null, tax: null }
  return { pending: false, paid: paid || '—', tax: tax || formatMoney('0', order.currency) }
}

onMounted(() => {
  const saved = loadPendingCheckoutForTeam(props.team.id)
  if (saved) {
    activeCheckout.value = saved
    pollSingleOrder(saved.orderId, { silent: true })
    startOrderPolling(saved.orderId)
  }
  if (props.active) loadRechargeOrders()
  document.addEventListener('visibilitychange', onVisibilityChange)
})
onBeforeUnmount(() => {
  disposed = true
  ordersRevision++
  optionsRevision++
  clearOrderDetail()
  stopOrderPolling()
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
watch(() => props.active, active => {
  if (active) {
    loadRechargeOrders()
    return
  }
  ordersRevision++
  ordersLoading.value = false
  clearOrderDetail()
  orderDetailDialog.value?.close()
})
watch([ordersPage, ordersPageSize], () => { if (props.active) loadRechargeOrders() })
watch(() => [ordersFilter.channel, ordersFilter.status], () => {
  if (!props.active) return
  if (ordersPage.value === 1) loadRechargeOrders()
  else ordersPage.value = 1
})

defineExpose({ openRechargeModal })
</script>

<template>
  <div v-if="activeCheckout && activeCheckout.status === 'pending'" class="recharge-banner" role="status">
    <div class="recharge-banner-main">
      <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
        <span class="badge badge-warn">{{ tr('待支付订单') }}</span>
        <strong class="num" :title="formatExactDecimal(activeCheckout.amount, activeCheckout.currency)">{{ formatSummaryMoney(activeCheckout.amount, activeCheckout.currency) }}</strong>
        <span v-if="activeCheckout.bonusAmount && !isExactZero(activeCheckout.bonusAmount)" class="badge badge-ok"
          :title="formatExactDecimal(activeCheckout.bonusAmount, activeCheckout.currency)"> {{ tr('赠 {0}', [formatSummaryMoney(activeCheckout.bonusAmount, activeCheckout.currency)]) }}
        </span>
        <span class="badge">{{ formatRechargeChannel(activeCheckout.channel) }}</span>
        <span class="mono" style="font-size: 12px; color: var(--text-muted)">{{ activeCheckout.orderId }}</span>
      </div>
      <div style="font-size: 12px; color: var(--text-secondary); margin-top: 4px">
        {{ pollingOrder ? tr('正在自动轮询支付结果，完成付款后将自动刷新余额与流水…') : tr('已完成付款？点击右侧立即查询到账状态。') }}
      </div>
    </div>
    <div class="recharge-banner-actions">
      <a
        v-if="activeCheckout.checkoutUrl && session.mode !== 'demo'"
        :href="activeCheckout.checkoutUrl"
        target="_blank"
        rel="noopener noreferrer"
        class="btn btn-sm"
      >
        <ExternalLink :size="13" />
        <span>{{ tr('打开收银台') }}</span>
      </a>
      <button v-if="demoEnabled && session.mode === 'demo'" class="btn btn-sm btn-primary" type="button" :disabled="demoPaying" @click="demoCompleteActiveOrder">
        <CheckCircle2 :size="13" />
        <span>{{ tr('模拟完成付款') }}</span>
      </button>
      <button class="btn btn-sm" type="button" @click="pollSingleOrder(activeCheckout.orderId)">
        <RefreshCw :size="13" />
        <span>{{ tr('查询状态') }}</span>
      </button>
      <button class="btn btn-ghost btn-sm btn-icon" type="button" :title="tr('隐藏提醒')" :aria-label="tr('隐藏提醒')" @click="stopOrderPolling(); savePendingCheckout(null)">
        <X :size="14" />
      </button>
    </div>
  </div>

  <slot />

  <template v-if="active">
    <div class="card">
      <div class="card-header" style="flex-wrap: wrap; gap: 10px">
        <div>
          <h2>{{ tr('在线充值订单') }}</h2>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ tr('记录本团队全部在线充值订单；收到支付机构签名回调并入账后状态更新为「已入账」。') }}</div>
        </div>
        <div class="filter-bar">
          <select v-model="ordersFilter.channel" class="select" style="width: auto" :aria-label="tr('支付渠道筛选')">
            <option value="">{{ tr('全部渠道') }}</option>
            <option value="epay">{{ tr('易支付 (EPay)') }}</option>
            <option value="stripe">Stripe Checkout</option>
            <option value="creem">Creem</option>
          </select>
          <select v-model="ordersFilter.status" class="select" style="width: auto" :aria-label="tr('订单状态筛选')">
            <option value="">{{ tr('全部状态') }}</option>
            <option value="pending">{{ tr('待支付') }}</option>
            <option value="paid">{{ tr('已入账') }}</option>
            <option value="failed">{{ tr('支付失败') }}</option>
            <option value="expired">{{ tr('已过期') }}</option>
          </select>
          <button class="btn btn-sm" type="button" :disabled="ordersLoading" @click="loadRechargeOrders">
            <RefreshCw :size="13" :class="{ spin: ordersLoading }" />
            <span>{{ tr('刷新') }}</span>
          </button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="data-table orders-table">
          <thead>
            <tr>
              <th>{{ tr('订单号 / 时间') }}</th>
              <th>{{ tr('渠道与商品') }}</th>
              <th>{{ tr('本金 / 赠金') }}</th>
              <th>{{ tr('实付 / 税额（回执）') }}</th>
              <th>{{ tr('状态 / 第三方流水') }}</th>
              <th style="text-align: right">{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="o in ordersData.items" :key="o.orderId">
              <td>
                <div class="id-inline">
                  <span class="mono id-ellipsis order-id-ell" :title="o.orderId">{{ o.orderId }}</span>
                  <button type="button" class="btn btn-ghost btn-sm btn-icon copy-inline-btn" :title="tr('复制订单号')" @click="emit('copy', o.orderId, tr('订单号'))">
                    <Copy :size="11" />
                  </button>
                </div>
                <div class="num" style="font-size: 11.5px; color: var(--text-muted)">{{ formatTime(o.createTime) }}</div>
              </td>
              <td>
                <div style="display: flex; align-items: center; gap: 4px; flex-wrap: wrap">
                  <span class="badge">{{ formatRechargeChannel(o.channel) }}</span>
                  <span v-if="o.channel === 'creem' && o.creemTestMode" class="badge badge-warn">{{ tr('测试环境') }}</span>
                </div>
                <div v-if="o.creemProductId" class="mono id-ellipsis prod-id-ell" style="font-size: 11px; color: var(--text-muted); margin-top: 2px" :title="o.creemProductId">
                  {{ o.creemProductId }}
                </div>
              </td>
              <td class="num" style="white-space: nowrap">
                <div style="font-weight: 600" :title="formatExactDecimal(o.amount, o.currency)">{{ formatSummaryMoney(o.amount, o.currency) }}</div>
                <div v-if="o.bonusAmount && !isExactZero(o.bonusAmount)" style="font-size: 11.5px; color: var(--ok)" :title="formatExactDecimal(o.bonusAmount, o.currency)"> {{ tr('+ 赠 {0}', [formatSummaryMoney(o.bonusAmount, o.currency)]) }}
                </div>
              </td>
              <td class="num" style="font-size: 12px">
                <template v-if="formatCreemReceiptSummary(o)">
                  <span v-if="formatCreemReceiptSummary(o).pending" style="color: var(--text-muted)">{{ tr('待签名回执') }}</span>
                  <div v-else>
                    <div>{{ tr('实付') }} <strong :title="formatCreemReceiptSummary(o).paid">{{ formatSummaryMoney(minorToDecimalString(o.providerPaidMinor, o.currency), o.currency) }}</strong></div>
                    <div style="font-size: 11.5px; color: var(--text-muted)" :title="formatCreemReceiptSummary(o).tax"> {{ tr('含税 {0}', [formatSummaryMoney(minorToDecimalString(o.providerTaxMinor, o.currency) ?? '0', o.currency)]) }}
                    </div>
                  </div>
                </template>
                <span v-else style="color: var(--text-muted)">—</span>
              </td>
              <td>
                <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap">
                  <span class="badge" :class="rechargeStatusBadge(o.status)">{{ formatRechargeStatus(o.status) }}</span>
                </div>
                <div v-if="o.providerTradeNo" class="id-inline" style="margin-top: 2px">
                  <span class="mono id-ellipsis trade-id-ell" style="font-size: 11px; color: var(--text-muted)" :title="o.providerTradeNo">{{ o.providerTradeNo }}</span>
                  <button type="button" class="btn btn-ghost btn-sm btn-icon copy-inline-btn" :title="tr('复制第三方流水号')" @click="emit('copy', o.providerTradeNo, tr('第三方流水号'))">
                    <Copy :size="11" />
                  </button>
                </div>
              </td>
              <td style="text-align: right; white-space: nowrap">
                <div style="display: inline-flex; gap: 4px">
                  <button v-if="o.status === 'pending'" class="btn btn-sm btn-soft" type="button" @click="pollSingleOrder(o.orderId)">
                    <RefreshCw :size="12" />
                    <span>{{ tr('查状态') }}</span>
                  </button>
                  <button class="btn btn-sm" type="button" @click="openOrderDetail(o)">
                    <Eye :size="12" />
                    <span>{{ tr('详情') }}</span>
                  </button>
                  <button class="btn btn-sm" type="button" @click="emit('navigate', 'billing', orderContext(o, tz))">{{ tr('当日账单') }}</button>
                </div>
              </td>
            </tr>
            <tr v-if="!ordersData.items.length && !ordersLoading">
              <td colspan="6" class="empty-state">{{ tr('当前条件下暂无在线充值订单。') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="ordersPage" v-model:page-size="ordersPageSize" :total="ordersData.total" />
    </div>
  </template>

  <!-- Online Recharge Modal -->
  <dialog ref="rechargeDialog" class="modal modal-lg" @close="clearRechargeForm" @click.self="rechargeDialog?.close()">
    <form class="modal-inner" @submit.prevent="submitRechargeOrder">
      <div class="modal-header">
        <div>
          <h3><CreditCard :size="15" style="vertical-align: -2px; margin-right: 6px; color: var(--accent)" />{{ tr('在线自助充值') }}</h3>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px"> {{ tr('目标团队：') }} <strong>{{ team.name }}</strong> {{ tr('· 预付钱包币种') }} <span class="badge badge-brand">{{ walletCurrency }}</span>
          </div>
        </div>
        <LanguageSwitch />
        <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="rechargeDialog?.close()"><X :size="16" /></button>
      </div>
      <div class="modal-body">
        <div v-if="modelWarning" class="alert alert-warn">{{ modelWarning }}</div>
        <div v-if="rechargeOptsLoading" class="empty-state">{{ tr('正在加载可用支付渠道与满赠档位…') }}</div>
        <template v-else>
          <div v-if="!availableChannels.length" class="alert alert-warn" style="margin: 0"> {{ tr('当前暂无支持') }} <strong>{{ walletCurrency }}</strong> {{ tr('预付钱包的已启用在线支付渠道，可使用「兑换码充值」或联系平台财务配置渠道。') }} </div>
          <template v-else>
            <div class="field">
              <label>{{ tr('1. 选择支付渠道') }}</label>
              <div class="channel-grid">
                <button
                  v-for="ch in availableChannels"
                  :key="ch.channel"
                  type="button"
                  class="choice-card"
                  :class="{ active: rechargeForm.channel === ch.channel }"
                  @click="selectRechargeChannel(ch.channel)"
                >
                  <div class="choice-title">
                    <span>{{ formatRechargeChannel(ch.channel) }}</span>
                    <span v-if="ch.channel === 'creem' && ch.testMode" class="badge badge-warn">{{ tr('测试环境') }}</span>
                  </div>
                  <div class="choice-sub">{{ tr('支持币种：{0}', [(ch.currencies || []).join(' / ')]) }}</div>
                </button>
              </div>
            </div>

            <div v-if="rechargeForm.channel === 'creem'" class="alert" :class="selectedChannelObj?.testMode ? 'alert-warn' : 'alert-info'" style="margin: 0">
              <div>
                <strong>{{ tr('Creem 收银台说明：') }}</strong> {{ tr('仅展示与钱包同币种且已绑定 Creem 商品的固定档位，下单将使用当前账号邮箱') }} <code class="mono">{{ session.user?.email || tr('未绑定（请先在设置页补充）') }}</code>{{ tr('。') }} <template v-if="selectedChannelObj?.testMode"> {{ tr('当前为') }} <strong>{{ tr('Creem 测试模式（testMode）') }}</strong>{{ tr('，仅限隔离测试环境使用。') }}</template>
              </div>
            </div>

            <div v-if="rechargeForm.channel === 'epay' && (selectedChannelObj?.payTypes || []).length" class="field">
              <label>{{ tr('支付方式') }}</label>
              <div style="display: flex; gap: 8px; flex-wrap: wrap">
                <button
                  v-for="pt in selectedChannelObj.payTypes"
                  :key="pt"
                  type="button"
                  class="btn btn-sm"
                  :class="rechargeForm.payType === pt ? 'btn-primary' : ''"
                  @click="rechargeForm.payType = pt"
                >
                  {{ fmtPayType(pt) }} ({{ pt }})
                </button>
              </div>
            </div>

            <div class="field">
              <label>{{ tr('2. 选择充值档位') }}</label>
              <div v-if="!availableOffers.length" class="alert alert-warn" style="margin: 0">
                {{ rechargeForm.channel === 'creem'
                  ? tr('当前暂无币种为 {0} 且已绑定 Creem 商品 ID 的固定档位。', [walletCurrency])
                  : tr('当前暂无币种为 {0} 的可用充值档位。', [walletCurrency]) }}
              </div>
              <div v-else class="offer-grid">
                <button
                  v-for="o in availableOffers"
                  :key="o.id"
                  type="button"
                  class="choice-card offer-card"
                  :class="{ active: rechargeForm.offerId === o.id }"
                  @click="selectRechargeOffer(o)"
                >
                  <div class="choice-title">
                    <span>{{ o.name }}</span>
                    <span class="badge" :class="o.mode === 'custom' ? 'badge-info' : ''">{{ o.mode === 'fixed' ? tr('固定档') : tr('自定义') }}</span>
                  </div>
                  <div class="offer-amount num">
                    <span :title="formatExactDecimal(o.amount, o.currency)">{{ formatSummaryMoney(o.amount, o.currency) }}</span>
                    <template v-if="o.mode !== 'fixed'"> ～ <span :title="formatExactDecimal(o.maxAmount, o.currency)">{{ formatSummaryMoney(o.maxAmount, o.currency) }}</span></template>
                  </div>
                  <div class="choice-sub">
                    <template v-if="o.bonusAmount && !isExactZero(o.bonusAmount)">
                      <span v-if="o.mode !== 'fixed'" style="color: var(--ok)" :title="formatExactDecimal(o.bonusThreshold, o.currency)">{{ tr('满 {0}', [formatSummaryMoney(o.bonusThreshold, o.currency)]) }} </span>
                      <span style="color: var(--ok)" :style="{ fontWeight: o.mode === 'fixed' ? 600 : undefined }" :title="formatExactDecimal(o.bonusAmount, o.currency)">{{ tr('赠 {0}', [formatSummaryMoney(o.bonusAmount, o.currency)]) }}</span>
                    </template>
                    <span v-else>{{ tr('标准充值无额外赠金') }}</span>
                  </div>
                  <div v-if="rechargeForm.channel === 'creem' && o.creemProductId" class="mono" style="font-size: 11px; color: var(--text-muted); margin-top: 2px">
                    {{ o.creemProductId }}
                  </div>
                </button>
              </div>
            </div>

            <div v-if="selectedOfferObj?.mode === 'custom'" class="field">
              <label for="recharge-custom-amount"> {{ tr('输入自定义充值金额（{0}，范围 {1} ～ {2}）', [walletCurrency, selectedOfferObj.amount, selectedOfferObj.maxAmount]) }} </label>
              <input
                id="recharge-custom-amount"
                v-model="rechargeForm.customAmount"
                class="input mono num"
                inputmode="decimal"
                :placeholder="tr('输入 {0} 到 {1} 之间的金额', [selectedOfferObj.amount, selectedOfferObj.maxAmount])"
                required
              />
              <div v-if="!customAmountCheck.ok" style="font-size: 12px; color: var(--danger); margin-top: 3px">{{ customAmountCheck.error }}</div>
              <div v-else-if="selectedOfferObj.bonusAmount && !isExactZero(selectedOfferObj.bonusAmount)" style="font-size: 12px; color: var(--text-secondary); margin-top: 3px">
                <template v-if="!isExactZero(previewBonusAmount)"> {{ tr('已达到满赠门槛，本次预计获赠') }} <strong style="color: var(--ok)" :title="formatExactDecimal(previewBonusAmount, walletCurrency)">{{ formatSummaryMoney(previewBonusAmount, walletCurrency) }}</strong>
                </template>
                <template v-else> {{ tr('实付达到') }} <strong :title="formatExactDecimal(selectedOfferObj.bonusThreshold, walletCurrency)">{{ formatSummaryMoney(selectedOfferObj.bonusThreshold, walletCurrency) }}</strong> {{ tr('即可获赠') }} <strong :title="formatExactDecimal(selectedOfferObj.bonusAmount, walletCurrency)">{{ formatSummaryMoney(selectedOfferObj.bonusAmount, walletCurrency) }}</strong>
                </template>
              </div>
            </div>

            <div v-if="selectedOfferObj" class="recharge-summary">
              <div>
                <span style="color: var(--text-secondary)">{{ tr('本金：') }}</span>
                <strong class="num" :title="formatExactDecimal(previewAmount, walletCurrency)">{{ formatSummaryMoney(previewAmount, walletCurrency) }}</strong>
              </div>
              <div>
                <span style="color: var(--text-secondary)">{{ tr('预计赠金：') }}</span>
                <strong class="num" style="color: var(--ok)" :title="formatExactDecimal(previewBonusAmount, walletCurrency)">{{ formatSummaryMoney(previewBonusAmount, walletCurrency) }}</strong>
              </div>
              <div style="font-size: 12px; color: var(--text-muted)">{{ tr('金额与赠金由服务端下单时锁定') }}</div>
            </div>
          </template>

          <p v-if="rechargeError" class="alert alert-danger" role="alert" style="margin: 0">{{ rechargeError }}</p>
        </template>
      </div>
      <div class="modal-footer">
        <button class="btn" type="button" @click="rechargeDialog?.close()">{{ tr('取消') }}</button>
        <button
          class="btn btn-primary"
          type="submit"
          :disabled="rechargeSubmitting || rechargeOptsLoading || !selectedOfferObj || !rechargeForm.channel || !customAmountCheck.ok"
        >
          {{ rechargeSubmitting ? tr('创建收银台…') : tr('前往收银台支付') }}
        </button>
      </div>
    </form>
  </dialog>

  <!-- Recharge Order Detail Modal -->
  <dialog ref="orderDetailDialog" class="modal" @close="!orderDetailDialog?.open && clearOrderDetail()" @click.self="orderDetailDialog?.close()">
    <div v-if="orderDetail" class="modal-inner">
      <div class="modal-header">
        <div>
          <h3>{{ tr('充值订单详情') }}</h3>
          <div class="mono" style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ orderDetail.orderId }}</div>
        </div>
        <LanguageSwitch />
        <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="orderDetailDialog?.close()"><X :size="16" /></button>
      </div>
      <div class="modal-body">
        <div class="order-detail-grid">
          <div class="od-cell"><div class="od-label">{{ tr('状态') }}</div><div><span class="badge" :class="rechargeStatusBadge(orderDetail.status)">{{ formatRechargeStatus(orderDetail.status) }}</span></div></div>
          <div class="od-cell">
            <div class="od-label">{{ tr('支付渠道') }}</div>
            <div style="display: flex; gap: 5px; align-items: center; flex-wrap: wrap">
              <span>{{ formatRechargeChannel(orderDetail.channel) }}</span>
              <span v-if="orderDetail.channel === 'creem' && orderDetail.creemTestMode" class="badge badge-warn">{{ tr('测试环境') }}</span>
            </div>
          </div>
          <div class="od-cell"><div class="od-label">{{ tr('锁定本金') }}</div><div class="num" style="font-weight: 600">{{ formatExactDecimal(orderDetail.amount, orderDetail.currency) }}</div></div>
          <div class="od-cell"><div class="od-label">{{ tr('锁定赠金') }}</div><div class="num" style="color: var(--ok); font-weight: 600">{{ formatExactDecimal(orderDetail.bonusAmount, orderDetail.currency) }}</div></div>
          <div v-if="orderDetail.channel === 'creem'" class="od-cell"><div class="od-label">{{ tr('Creem 商品快照') }}</div><div class="mono">{{ orderDetail.creemProductId || '—' }}</div></div>
          <div v-if="orderDetail.channel === 'creem'" class="od-cell">
            <div class="od-label">{{ tr('签名回执实付 / 税额') }}</div>
            <div class="num">
              <template v-if="formatCreemReceiptSummary(orderDetail) && !formatCreemReceiptSummary(orderDetail).pending"> {{ tr('实付 {0}（税 {1}）', [formatCreemReceiptSummary(orderDetail).paid, formatCreemReceiptSummary(orderDetail).tax]) }} </template>
              <span v-else style="color: var(--text-muted)">{{ tr('待签名回执') }}</span>
            </div>
          </div>
          <div class="od-cell" style="grid-column: 1 / -1">
            <div class="od-label">{{ tr('第三方流水号 (providerTradeNo)') }}</div>
            <div class="mono" style="word-break: break-all">{{ orderDetail.providerTradeNo || tr('尚未回填') }}</div>
          </div>
          <div class="od-cell"><div class="od-label">{{ tr('创建时间') }}</div><div class="num">{{ formatTime(orderDetail.createTime) }}</div></div>
          <div class="od-cell"><div class="od-label">{{ tr('支付时间') }}</div><div class="num">{{ orderDetail.paidAt ? formatTime(orderDetail.paidAt) : '—' }}</div></div>
          <div class="od-cell"><div class="od-label">{{ tr('过期时间') }}</div><div class="num">{{ orderDetail.expiresAt ? formatTime(orderDetail.expiresAt) : '—' }}</div></div>
          <div class="od-cell"><div class="od-label">{{ tr('档位 ID') }}</div><div class="mono" style="font-size: 11.5px; word-break: break-all">{{ orderDetail.offerId || '—' }}</div></div>
        </div>
      </div>
      <div class="modal-footer">
        <button v-if="orderDetail.status === 'pending'" class="btn btn-soft" type="button" @click="refreshOrderDetail">{{ tr('刷新状态') }}</button>
        <button class="btn" type="button" @click="orderDetailDialog?.close()">{{ tr('关闭') }}</button>
      </div>
    </div>
  </dialog>
</template>

<style scoped>
.filter-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.id-ellipsis {
  display: block;
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: left;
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
.recharge-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 16px;
  margin-bottom: 16px;
  border-radius: var(--radius);
  background: var(--warn-soft);
  border: 1px solid rgba(255, 149, 0, 0.25);
}
.recharge-banner-main {
  min-width: 0;
  flex: 1;
}
.recharge-banner-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.channel-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}
.offer-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.choice-card {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface);
  text-align: left;
  cursor: pointer;
  transition: border-color 140ms ease, background-color 140ms ease, box-shadow 140ms ease;
}
.choice-card:hover {
  border-color: var(--accent);
}
.choice-card.active {
  border-color: var(--accent);
  background: var(--accent-soft);
  box-shadow: 0 0 0 1px var(--accent);
}
.choice-title {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text);
}
.choice-sub {
  font-size: 12px;
  color: var(--text-secondary);
}
.offer-amount {
  font-size: 18px;
  font-weight: 700;
  color: var(--text);
  margin: 2px 0;
}
.recharge-summary {
  display: flex;
  align-items: center;
  gap: 18px;
  flex-wrap: wrap;
  padding: 10px 14px;
  border-radius: 10px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: 13px;
}
.id-inline {
  display: inline-flex;
  align-items: center;
  max-width: 100%;
}
.orders-table th,
.orders-table td {
  padding: 9px 8px;
}
.orders-table th {
  white-space: nowrap;
}
.order-id-ell { max-width: 150px; }
.prod-id-ell { max-width: 145px; }
.trade-id-ell { max-width: 145px; }
.order-detail-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.od-cell {
  padding: 10px 12px;
  border-radius: 9px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: 13px;
}
.od-label {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-bottom: 3px;
}
@media (max-width: 720px) {
  .channel-grid,
  .offer-grid,
  .order-detail-grid {
    grid-template-columns: 1fr;
  }
}
</style>
