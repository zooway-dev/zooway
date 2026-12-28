<script setup>
import { ElAlert, ElButton, ElInput, ElOption, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../../../common-fe/src/utils/ui.js'
import EditorDialog from '../../../../common-fe/src/components/EditorDialog.vue'
import ModelCost from '../ModelCost.vue'
import { matchesCheckout, recentCheckout, rechargeIntent, reviewPayment } from '../../utils/rechargeIntent.js'
import LanguageSwitch from '../LanguageSwitch.vue'
import { tr, useMessage } from '../../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ArrowUpRight, CheckCircle2, Copy, CreditCard, ExternalLink, Eye, RefreshCw, X } from 'lucide-vue-next'
import PaginationBar from '../../../../common-fe/src/components/PaginationBar.vue'
import { DEMO_MODE_ENABLED, formatMoney, formatTime, portalApi, session } from '../../api/client.js'
import { orderContext } from '../../utils/routeContext.js'
import {
  buildRechargeOrderPayload,
  compareDecimalStrings,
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
  initialIntent: Object,
  reloadWallet: { type: Function, required: true },
})
const emit = defineEmits(['toast', 'navigate', 'copy', 'bind-email', 'orders', 'resume', 'dismiss'])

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
// The form, history detail and redemption entry compete for a single visible task.
// A committed order and its status polling are independent of that task.
let displayRevision = 0
let rechargeReview = null
let ordersRevision = 0
const verifiedOrder = ref('')
const needsEmail = computed(() => rechargeForm.channel === 'creem' && !session.user?.email?.trim())
const orderUnconfirmed = ref(false)
const revisionAtMount = session.authRevision
const userAtMount = session.user?.id
const teamAtMount = props.team.id
const modeAtMount = session.mode
const intent = ref(null)
const modelReview = ref(null)
const paidCheckout = ref(null)
const resumeReview = ref(null)
const resuming = ref(false)
const returnError = useMessage()

function currentAccount() {
  return !disposed && modeAtMount === session.mode && revisionAtMount === session.authRevision && userAtMount === session.user?.id && teamAtMount === props.team.id
}

function validCheckout(url) {
  if (!url) return false
  try {
    const parsed = new URL(url)
    return (parsed.protocol === 'https:' || parsed.protocol === 'http:') && !parsed.username && !parsed.password
  } catch { return false }
}
const demoPaying = ref(false)
const statusReads = reactive(new Map())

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
  verifiedOrder.value = rec?.orderId || ''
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
    if (!recentCheckout(parsed, userAtMount, teamId, modeAtMount)) return null
    return { ...parsed, intent: rechargeIntent(parsed.intent) }
  } catch {
    return null
  }
}

function stopOrderPolling() {
  clearTimeout(pollTimer)
  pollTimer = null
  pollingOrder.value = false
}

// The server credits a paid order in one transaction. Returning from a checkout URL
// only triggers polling. A second, explicit click is required after reviewing the rates.
async function continueModel(confirmed) {
  const saved = paidCheckout.value
  if (!saved || resuming.value || !currentAccount()) return
  returnError.value = ''
  resuming.value = true
  try {
    const review = await reviewPayment(portalApi, userAtMount, teamAtMount, saved.intent)
    if (!currentAccount() || saved !== paidCheckout.value) return
    if (!recentCheckout(saved, userAtMount, teamAtMount, modeAtMount)) {
      returnError.value = () => tr('继续使用的链接已过期，请重新选择模型。')
      resumeReview.value = null
      return
    }
    const previous = resumeReview.value
    resumeReview.value = review
    if (review.error) {
      returnError.value = review.error
      return
    }
    if (review.currency !== saved.currency || (review.paid && !(compareDecimalStrings(review.balance, '0') > 0))) {
      returnError.value = () => tr('请先核对钱包币种和可用余额。')
      return
    }
    if (!confirmed || !previous) return
    if (JSON.stringify(previous.price) !== JSON.stringify(review.price)) {
      returnError.value = () => tr('团队价格已变化，请重新确认。')
      return
    }
    paidCheckout.value = null
    emit('resume', saved.intent)
  } catch {
    if (currentAccount()) returnError.value = () => tr('暂时无法核对模型、价格或余额，请重试。')
  } finally {
    resuming.value = false
  }
}

function closedRecharge() {
  clearRechargeForm()
  if (props.initialIntent && !activeCheckout.value && !rechargeDialog.value?.open) emit('dismiss')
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
    if (!currentAccount() || detail?.orderId !== orderId || detail.teamId !== props.team.id) return null
    const saved = activeCheckout.value?.orderId === orderId ? activeCheckout.value : null
    if (saved) {
      if (!matchesCheckout(saved, detail)) {
        verifiedOrder.value = ''
        if (!silent) emit('toast', tr('无法核对原订单，请从充值订单中确认付款人和金额。'), 'warn')
        return null
      }
      if (detail.status === 'paid' || detail.status === 'failed' || detail.status === 'expired') {
        stopOrderPolling()
        savePendingCheckout(null)
      } else {
        if (detail.status !== 'pending') return null
        activeCheckout.value = { ...saved, status: detail.status }
        verifiedOrder.value = orderId
      }
    }
    if (detail.status === 'paid') {
      const bonusPart = detail.bonusAmount && !isExactZero(detail.bonusAmount)
        ? tr('（含赠金 {0}）', [formatMoney(detail.bonusAmount, detail.currency)])
        : ''
      emit('toast', tr('充值订单已到账：本金 {0}{1}', [formatMoney(detail.amount, detail.currency), bonusPart]), 'ok')
      await Promise.all([props.reloadWallet(), loadRechargeOrders()])
      if (saved?.intent && currentAccount() && !activeCheckout.value &&
          recentCheckout(saved, userAtMount, teamAtMount, modeAtMount)) {
        paidCheckout.value = saved
        await continueModel(false)
      } else if (saved && props.initialIntent) emit('dismiss')
    } else if (detail.status === 'failed' || detail.status === 'expired') {
      if (!silent) emit('toast', tr('订单状态已更新：{0}', [formatRechargeStatus(detail.status)]), 'warn')
      await loadRechargeOrders()
      if (saved && props.initialIntent) emit('dismiss')
    } else if (!silent) {
      emit('toast', tr('订单尚未完成支付，将继续监听到账通知'), 'info')
    }
    return detail
  } catch (e) {
    if (currentAccount() && !silent) emit('toast', e.message || tr('查询订单状态失败'), 'danger')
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
  // The close event can arrive after a new history request. Do not invalidate that newer request.
  rechargeReview = null
  modelReview.value = intent.value = null
  rechargeOptions.value = { channels: [], offers: [] }
  Object.assign(rechargeForm, { channel: '', offerId: '', customAmount: '', payType: '' })
  rechargeError.value = ''
  rechargeOptsLoading.value = false
}

async function openRechargeModal(review = null) {
  if (!currentAccount() || rechargeSubmitting.value || props.team.billingMode !== 'PREPAID' ||
      orderDetailDialog.value?.open || rechargeDialog.value?.open) return
  clearRechargeForm()
  orderDetail.value = null
  rechargeReview = review
  intent.value = rechargeIntent(review?.intent || props.initialIntent)
  rechargeDialog.value?.showModal()
  return readRechargeOptions()
}

async function readRechargeOptions() {
  if (!currentAccount() || !rechargeDialog.value?.open || rechargeOptsLoading.value || rechargeSubmitting.value) return
  const version = ++displayRevision
  const review = rechargeReview
  rechargeError.value = ''
  rechargeOptsLoading.value = true
  try {
    const [opts, checked] = await Promise.all([
      portalApi.getRechargeOptions(),
      intent.value ? reviewPayment(portalApi, userAtMount, teamAtMount, intent.value) : null,
    ])
    if (version !== displayRevision || !currentAccount() || !rechargeDialog.value?.open) return
    if (checked) {
      if (paymentProblem(checked)) return
      modelReview.value = checked
    }
    rechargeOptions.value = {
      channels: Array.isArray(opts?.channels) ? opts.channels : [],
      offers: Array.isArray(opts?.offers) ? opts.offers : [],
    }
    const chList = filterRechargeChannels(rechargeOptions.value.channels, props.walletCurrency)
    const nextChannel = chList.some(c => c.channel === rechargeForm.channel)
      ? rechargeForm.channel
      : (chList[0]?.channel || '')
    selectRechargeChannel(review && chList.some(c => c.channel === 'creem') ? 'creem' : nextChannel)
    if (!review) return
    const same = availableOffers.value.find(offer => offer.id === review.offerId &&
      offer.creemProductId === review.product && offer.amount === review.amount && offer.bonusAmount === review.bonus)
    if (same && review.currency === props.walletCurrency && rechargeForm.channel === 'creem') selectRechargeOffer(same)
    else {
      rechargeForm.offerId = rechargeForm.customAmount = ''
      rechargeError.value = () => tr('请重新选择并核对当前充值档位。')
    }
  } catch (e) {
    if (version !== displayRevision || !currentAccount() || !rechargeDialog.value?.open) return
    rechargeError.value = e.message || (() => tr('加载在线充值选项失败'))
  } finally {
    if (version === displayRevision) rechargeOptsLoading.value = false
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
  rechargeError.value = ''
  rechargeForm.offerId = offer.id
  if (offer.mode === 'custom') {
    rechargeForm.customAmount = String(offer.amount || '')
  } else {
    rechargeForm.customAmount = ''
  }
}

function bindEmail() {
  if (!needsEmail.value || rechargeSubmitting.value || orderUnconfirmed.value) return
  const offer = selectedOfferObj.value
  rechargeDialog.value?.close()
  emit('bind-email', {
    currency: props.walletCurrency, offerId: offer?.id, product: offer?.creemProductId,
    amount: offer?.amount, bonus: offer?.bonusAmount,
    ...(intent.value && { intent: intent.value }),
  })
}

function inspectOrders() {
  rechargeDialog.value?.close()
  orderUnconfirmed.value = false
  if (props.active) loadRechargeOrders()
  else emit('orders')
}

function paymentProblem(checked) {
  if (checked.error) rechargeError.value = checked.error
  else if (!checked.paid) rechargeError.value = () => tr('该模型当前无需付费，请返回使用。')
  else if (checked.currency !== props.walletCurrency) rechargeError.value = () => tr('请先核对钱包币种和可用余额。')
  return !!rechargeError.value
}

async function confirmModelPrice() {
  try {
    const review = await reviewPayment(portalApi, userAtMount, teamAtMount, intent.value)
    if (!currentAccount() || !rechargeDialog.value?.open || paymentProblem(review)) return false
    const previous = modelReview.value
    modelReview.value = review
    if (previous && JSON.stringify(previous.price) === JSON.stringify(review.price)) return true
    rechargeError.value = () => tr('团队价格已变化，请重新确认。')
  } catch {
    rechargeError.value = () => tr('暂时无法核对模型、价格或余额，请重试。')
  }
  return false
}

async function submitRechargeOrder() {
  if (!currentAccount() || rechargeSubmitting.value || rechargeOptsLoading.value || orderUnconfirmed.value ||
      !rechargeDialog.value?.open || props.team.billingMode !== 'PREPAID') return
  rechargeError.value = ''
  const offer = selectedOfferObj.value
  const ch = rechargeForm.channel
  if (!ch || !offer) {
    rechargeError.value = () => tr('请先选择可用的支付渠道与充值档位')
    return
  }
  if (needsEmail.value) {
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
  if (intent.value && !await confirmModelPrice()) {
    rechargeSubmitting.value = false
    return
  }
  try {
    const res = await portalApi.createRechargeOrder(payload)
    if (!currentAccount()) return
    if (!res?.orderId) throw new Error()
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
      ...(intent.value && { intent: intent.value }),
    }
    paidCheckout.value = null
    savePendingCheckout(pending)
    const openCheckout = rechargeDialog.value?.open && pending.status === 'pending' && session.mode !== 'demo' && validCheckout(res.checkoutUrl)
    rechargeDialog.value?.close()
    startOrderPolling(res.orderId)
    if (openCheckout) {
      // noopener may return null even when the provider opens. Keep the original order available.
      try { window.open(res.checkoutUrl, '_blank', 'noopener,noreferrer') } catch { /* Use the pending order link. */ }
    }
    let message = tr('充值订单已创建，正在自动监听到账状态')
    if (DEMO_MODE_ENABLED && session.mode === 'demo') message = tr('演示模式已创建待支付订单，可点击「模拟完成付款」体验到账')
    else if (openCheckout) message = tr('充值订单已创建，可从待支付订单打开收银台')
    emit('toast', message, 'info')
    if (props.active) await loadRechargeOrders()
  } catch (e) {
    if (!currentAccount()) return
    orderUnconfirmed.value = !(e.status >= 400 && e.status < 500 && e.status !== 408)
    const message = orderUnconfirmed.value ? tr('下单结果未知，请先核对充值订单，避免重复支付。') : e.message || tr('创建充值订单失败')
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
  displayRevision++
  orderDetail.value = null
}

async function openOrderDetail(row) {
  if (!currentAccount() || !props.active || rechargeDialog.value?.open || rechargeSubmitting.value) return
  const version = ++displayRevision
  try {
    const detail = await portalApi.getRechargeOrder(row.orderId)
    if (version !== displayRevision || !currentAccount() || !props.active) return
    if (detail?.orderId !== row.orderId || detail.teamId !== props.team.id) throw new Error(tr('读取订单详情失败'))
    orderDetail.value = detail
    if (!orderDetailDialog.value?.open) orderDetailDialog.value?.showModal()
  } catch (e) {
    if (version === displayRevision && currentAccount()) emit('toast', e.message || tr('读取订单详情失败'), 'danger')
  }
}

async function refreshOrderDetail() {
  const version = ++displayRevision
  const detail = await pollSingleOrder(orderDetail.value?.orderId)
  if (detail && version === displayRevision && orderDetailDialog.value?.open) orderDetail.value = detail
}

function rechargeStatusBadge(status) {
  if (status === 'paid') return 'success'
  if (status === 'pending') return 'warning'
  if (status === 'failed') return 'danger'
  return 'info'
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
  if (props.initialIntent && !saved) openRechargeModal()
  if (props.active) loadRechargeOrders()
  document.addEventListener('visibilitychange', onVisibilityChange)
})
onBeforeUnmount(() => {
  disposed = true
  ordersRevision++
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
  if (!rechargeDialog.value?.open) clearOrderDetail()
  orderDetailDialog.value?.close()
})
watch([ordersPage, ordersPageSize], () => { if (props.active) loadRechargeOrders() })
watch(() => [ordersFilter.channel, ordersFilter.status], () => {
  if (!props.active) return
  if (ordersPage.value === 1) loadRechargeOrders()
  else ordersPage.value = 1
})

defineExpose({ openRechargeModal, clearOrderDetail })
</script>

<template>
  <div v-if="activeCheckout && activeCheckout.status === 'pending'" class="recharge-banner" role="status">
    <div class="recharge-banner-main">
      <div class="u-actions-group">
        <ElTag size="small" type="warning">{{ tr('待支付订单') }}</ElTag>
        <ElTooltip :content="formatExactDecimal(activeCheckout.amount, activeCheckout.currency)"><strong class="num">{{ formatSummaryMoney(activeCheckout.amount, activeCheckout.currency) }}</strong></ElTooltip>
        <ElTooltip v-if="activeCheckout.bonusAmount && !isExactZero(activeCheckout.bonusAmount)" :content="formatExactDecimal(activeCheckout.bonusAmount, activeCheckout.currency)">
          <ElTag size="small" type="success"> {{ tr('赠 {0}', [formatSummaryMoney(activeCheckout.bonusAmount, activeCheckout.currency)]) }}
          </ElTag>
        </ElTooltip>
        <ElTag size="small" type="info">{{ formatRechargeChannel(activeCheckout.channel) }}</ElTag>
        <span class="mono u-caption">{{ activeCheckout.orderId }}</span>
      </div>
      <div class="u-size-12 u-secondary u-mt-2">
        {{ pollingOrder ? tr('正在自动轮询支付结果，完成付款后将自动刷新余额与流水…') : tr('已完成付款？点击右侧立即查询到账状态。') }}
      </div>
    </div>
    <div class="recharge-banner-actions">
      <a
        v-if="verifiedOrder === activeCheckout.orderId && validCheckout(activeCheckout.checkoutUrl) && session.mode !== 'demo'"
        :href="activeCheckout.checkoutUrl"
        target="_blank"
        rel="noopener noreferrer"
        class="btn btn-sm"
      >
        <ExternalLink :size="13" :aria-label="tr('新窗口')" />
        <span>{{ tr('继续支付') }}</span>
      </a>
      <ElButton v-if="demoEnabled && session.mode === 'demo'" class="btn btn-sm btn-primary" :disabled="demoPaying"
        @click="demoCompleteActiveOrder">
        <CheckCircle2 :size="13" />
        <span>{{ tr('模拟完成付款') }}</span>
      </ElButton>
      <ElButton class="btn btn-sm" :aria-busy="statusReads.has(activeCheckout.orderId)"
        @click="pollSingleOrder(activeCheckout.orderId)">
        <RefreshCw :size="13" />
        <span>{{ tr('查询状态') }}</span>
      </ElButton>
      <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('隐藏提醒')"
        @click="stopOrderPolling(); savePendingCheckout(null); emit('dismiss')">
        <X :size="14" />
      </ElButton>
    </div>
  </div>

  <div v-if="paidCheckout" class="recharge-banner" role="status">
    <div class="recharge-banner-main">
      <strong>{{ tr('充值已到账') }} · {{ team.name }} · {{ paidCheckout.intent.publicModel }} · {{ paidCheckout.intent.protocol }}</strong>
      <div class="mono">{{ paidCheckout.orderId }}</div>
      <template v-if="resumeReview?.price">
        <ModelCost detailed :team="team" :model="resumeReview" />
        <span class="num">{{ tr('可用余额 {0}', [formatExactDecimal(resumeReview.balance, resumeReview.currency)]) }}</span>
      </template>
      <div v-if="returnError" role="alert">{{ returnError }}</div>
    </div>
    <div class="recharge-banner-actions">
      <ElButton class="btn btn-sm" :disabled="resuming" @click="paidCheckout = null; emit('dismiss')">{{ tr('关闭') }}</ElButton>
      <ElButton class="btn btn-sm btn-primary" :disabled="resuming" @click="continueModel(!!resumeReview?.price)">
        {{ resuming ? tr('正在核对…') : !resumeReview?.price ? tr('重新核对') : paidCheckout.intent.action === 'personal' ? tr('确认并继续接入软件') : tr('确认并继续在线体验') }}
      </ElButton>
    </div>
  </div>

  <slot />

  <template v-if="active">
    <div class="card">
      <div class="card-header order-heading">
        <div>
          <h2>{{ tr('在线充值订单') }}</h2>
          <div class="u-caption u-mt-1">{{ tr('记录本团队全部在线充值订单；收到支付机构签名回调并入账后状态更新为「已入账」。') }}</div>
        </div>
        <div class="filter-bar">
          <ElSelect :empty-values="[null, undefined]" v-model="ordersFilter.channel" :aria-label="tr('支付渠道筛选')">
            <ElOption value="" :label="tr('全部渠道')" />
            <ElOption value="epay" :label="tr('易支付 (EPay)')" />
            <ElOption value="stripe" label="Stripe Checkout" />
            <ElOption value="creem" label="Creem" />
          </ElSelect>
          <ElSelect :empty-values="[null, undefined]" v-model="ordersFilter.status" :aria-label="tr('订单状态筛选')">
            <ElOption value="" :label="tr('全部状态')" />
            <ElOption value="pending" :label="tr('待支付')" />
            <ElOption value="paid" :label="tr('已入账')" />
            <ElOption value="failed" :label="tr('支付失败')" />
            <ElOption value="expired" :label="tr('已过期')" />
          </ElSelect>
          <ElButton class="btn btn-sm" :disabled="ordersLoading" @click="loadRechargeOrders">
            <RefreshCw :size="13" :class="{ spin: ordersLoading }" />
            <span>{{ tr('刷新') }}</span>
          </ElButton>
        </div>
      </div>
      <div class="table-wrap">
        <ElTable class="zw-table orders-table" table-layout="auto" :data="ordersData.items" row-key="orderId">
          <ElTableColumn :label="tr('订单号 / 时间')">
            <template #default="{ row: o }">
              <div class="id-inline">
                <ElTooltip :content="o.orderId"><span class="mono id-ellipsis order-id-ell">{{ o.orderId }}</span></ElTooltip>
                <ElButton class="btn btn-ghost btn-sm btn-icon copy-inline-btn" :aria-label="tr('复制订单号')"
                  @click="emit('copy', o.orderId, tr('订单号'))">
                  <Copy :size="11" />
                </ElButton>
              </div>
              <div class="num u-caption">{{ formatTime(o.createTime) }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('渠道与商品')">
            <template #default="{ row: o }">
              <div class="u-actions u-gap-2">
                <ElTag size="small" type="info">{{ formatRechargeChannel(o.channel) }}</ElTag>
                <ElTag size="small" type="warning" v-if="o.channel === 'creem' && o.creemTestMode">{{ tr('测试环境') }}</ElTag>
              </div>
              <ElTooltip v-if="o.creemProductId" :content="o.creemProductId">
                <div class="mono id-ellipsis prod-id-ell u-caption u-mt-1">
                  {{ o.creemProductId }}
                </div>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('本金 / 赠金')">
            <template #default="{ row: o }">
              <div class="num u-nowrap">
                <ElTooltip :content="formatExactDecimal(o.amount, o.currency)"><div class="u-semibold">{{ formatSummaryMoney(o.amount, o.currency) }}</div></ElTooltip>
                <ElTooltip v-if="o.bonusAmount && !isExactZero(o.bonusAmount)" :content="formatExactDecimal(o.bonusAmount, o.currency)">
                  <div class="u-size-12 u-ok"> {{ tr('+ 赠 {0}', [formatSummaryMoney(o.bonusAmount, o.currency)]) }}
                  </div>
                </ElTooltip>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('实付 / 税额（回执）')">
            <template #default="{ row: o }">
              <div class="num u-size-12">
                <template v-if="formatCreemReceiptSummary(o)">
                  <span v-if="formatCreemReceiptSummary(o).pending" class="u-muted">{{ tr('待签名回执') }}</span>
                  <div v-else>
                    <div>{{ tr('实付') }} <ElTooltip :content="formatCreemReceiptSummary(o).paid"><strong>{{ formatSummaryMoney(minorToDecimalString(o.providerPaidMinor, o.currency), o.currency) }}</strong></ElTooltip></div>
                    <ElTooltip :content="formatCreemReceiptSummary(o).tax">
                      <div class="u-caption"> {{ tr('含税 {0}', [formatSummaryMoney(minorToDecimalString(o.providerTaxMinor, o.currency) ?? '0', o.currency)]) }}
                      </div>
                    </ElTooltip>
                  </div>
                </template>
                <span v-else class="u-muted">—</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('状态 / 第三方流水')">
            <template #default="{ row: o }">
              <div class="u-actions u-gap-2">
                <ElTag size="small" :type="rechargeStatusBadge(o.status)">{{ formatRechargeStatus(o.status) }}</ElTag>
              </div>
              <div v-if="o.providerTradeNo" class="id-inline u-mt-1">
                <ElTooltip :content="o.providerTradeNo"><span class="mono id-ellipsis trade-id-ell u-caption">{{ o.providerTradeNo }}</span></ElTooltip>
                <ElButton class="btn btn-ghost btn-sm btn-icon copy-inline-btn" :aria-label="tr('复制第三方流水号')"
                  @click="emit('copy', o.providerTradeNo, tr('第三方流水号'))">
                  <Copy :size="11" />
                </ElButton>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')">
            <template #default="{ row: o }">
              <div class="u-nowrap">
                <div class="u-inline-flex u-gap-2">
                  <ElButton v-if="o.status === 'pending'" class="btn btn-sm btn-soft"
                    :aria-busy="statusReads.has(o.orderId)" @click="pollSingleOrder(o.orderId)">
                    <RefreshCw :size="12" />
                    <span>{{ tr('查状态') }}</span>
                  </ElButton>
                  <ElButton class="btn btn-sm" @click="openOrderDetail(o)">
                    <Eye :size="12" />
                    <span>{{ tr('详情') }}</span>
                  </ElButton>
                  <ElButton class="btn btn-sm" @click="emit('navigate', 'billing', orderContext(o, tz))">{{ tr('当日账单') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                </div>
              </div>
            </template>
          </ElTableColumn>
          <template #empty><span v-if="!ordersLoading">{{ tr('当前条件下暂无在线充值订单。') }}</span></template>
        </ElTable>
      </div>
      <PaginationBar v-model:page="ordersPage" v-model:page-size="ordersPageSize" :total="ordersData.total" />
    </div>
  </template>

  <!-- Online Recharge Modal -->
  <EditorDialog ref="rechargeDialog" class="modal modal-lg" @close="closedRecharge"
    @cancel="!rechargeSubmitting && rechargeDialog?.close()">
    <form class="modal-inner" @submit.prevent="submitRechargeOrder">
      <div class="modal-header">
        <div>
          <h3><CreditCard :size="15" class="u-align-icon u-mr-2 u-accent" />{{ tr('在线自助充值') }}</h3>
          <div class="u-caption u-mt-1">
            {{ tr('目标团队：') }} <strong>{{ team.name }}</strong> {{ tr('· 预付钱包币种') }}
            <ElTag size="small" type="primary">{{ walletCurrency }}</ElTag>
          </div>
        </div>
        <LanguageSwitch />
        <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" :disabled="rechargeSubmitting"
          @click="rechargeDialog?.close()"><X :size="16" /></ElButton>
      </div>
      <div class="modal-body" :inert="rechargeSubmitting">
        <div v-if="intent" class="linked-model">
          <strong>{{ intent.publicModel }} · {{ intent.protocol }}</strong>
          <ModelCost v-if="modelReview" detailed :team="team" :model="modelReview" />
        </div>
        <ElAlert :closable="false" show-icon type="warning" v-if="modelWarning">{{ modelWarning }}</ElAlert>
        <div v-if="rechargeOptsLoading" class="empty-state">{{ tr('正在加载可用支付渠道与满赠档位…') }}</div>
        <ElAlert :closable="false" show-icon type="error" v-else-if="rechargeError && !availableChannels.length"
          role="alert">
          {{ rechargeError }} <ElButton class="btn btn-sm" @click="readRechargeOptions">{{ tr('重试') }}</ElButton>
        </ElAlert>
        <template v-else>
          <ElAlert :closable="false" show-icon type="warning" v-if="!availableChannels.length" class="u-m-0"> {{ tr('当前暂无支持') }} <strong>{{ walletCurrency }}</strong> {{ tr('预付钱包的已启用在线支付渠道，可使用「兑换码充值」或联系平台财务配置渠道。') }} </ElAlert>
          <template v-else>
            <div class="field">
              <label>{{ tr('1. 选择支付渠道') }}</label>
              <div class="channel-grid">
                <ElButton
                  link v-for="ch in availableChannels" :key="ch.channel" class="choice-card"
                  :class="{ active: rechargeForm.channel === ch.channel }" @click="selectRechargeChannel(ch.channel)">
                  <div class="choice-title">
                    <span>{{ formatRechargeChannel(ch.channel) }}</span>
                    <ElTag size="small" type="warning" v-if="ch.channel === 'creem' && ch.testMode">{{ tr('测试环境') }}</ElTag>
                  </div>
                  <div class="choice-sub">{{ tr('支持币种：{0}', [(ch.currencies || []).join(' / ')]) }}</div>
                </ElButton>
              </div>
            </div>

            <ElAlert :closable="false" show-icon v-if="rechargeForm.channel === 'creem'"
              :type="selectedChannelObj?.testMode ? 'warning' : 'info'" class="u-m-0">
              <div>
                <strong>{{ tr('Creem 收银台说明：') }}</strong> {{ tr('仅展示与钱包同币种且已绑定 Creem 商品的固定档位，下单将使用当前账号邮箱') }} <code class="mono">{{ session.user?.email || tr('未绑定（请先在设置页补充）') }}</code>{{ tr('。') }} <template v-if="selectedChannelObj?.testMode"> {{ tr('当前为') }} <strong>{{ tr('Creem 测试模式（testMode）') }}</strong>{{ tr('，仅限隔离测试环境使用。') }}</template>
              </div>
            </ElAlert>

            <div v-if="rechargeForm.channel === 'epay' && (selectedChannelObj?.payTypes || []).length" class="field">
              <label>{{ tr('支付方式') }}</label>
              <div class="u-flex u-gap-3 u-wrap">
                <ElButton
                  v-for="pt in selectedChannelObj.payTypes" :key="pt" class="btn btn-sm"
                  :class="rechargeForm.payType === pt ? 'btn-primary' : ''" @click="rechargeForm.payType = pt">
                  {{ fmtPayType(pt) }} ({{ pt }})
                </ElButton>
              </div>
            </div>

            <div class="field">
              <label>{{ tr('2. 选择充值档位') }}</label>
              <ElAlert :closable="false" show-icon type="warning" v-if="!availableOffers.length" class="u-m-0">
                {{ rechargeForm.channel === 'creem'
                  ? tr('当前暂无币种为 {0} 且已绑定 Creem 商品 ID 的固定档位。', [walletCurrency])
                  : tr('当前暂无币种为 {0} 的可用充值档位。', [walletCurrency]) }}
              </ElAlert>
              <div v-else class="offer-grid">
                <ElButton
                  link v-for="o in availableOffers" :key="o.id" class="choice-card offer-card"
                  :class="{ active: rechargeForm.offerId === o.id }" @click="selectRechargeOffer(o)">
                  <div class="choice-title">
                    <span>{{ o.name }}</span>
                    <ElTag size="small" :type="o.mode === 'custom' ? 'primary' : 'info'">{{ o.mode === 'fixed' ? tr('固定档') : tr('自定义') }}</ElTag>
                  </div>
                  <div class="offer-amount num">
                    <ElTooltip :content="formatExactDecimal(o.amount, o.currency)"><span>{{ formatSummaryMoney(o.amount, o.currency) }}</span></ElTooltip>
                    <template v-if="o.mode !== 'fixed'"> ～ <ElTooltip :content="formatExactDecimal(o.maxAmount, o.currency)"><span>{{ formatSummaryMoney(o.maxAmount, o.currency) }}</span></ElTooltip></template>
                  </div>
                  <div class="choice-sub">
                    <template v-if="o.bonusAmount && !isExactZero(o.bonusAmount)">
                      <ElTooltip v-if="o.mode !== 'fixed'" :content="formatExactDecimal(o.bonusThreshold, o.currency)"><span class="u-ok">{{ tr('满 {0}', [formatSummaryMoney(o.bonusThreshold, o.currency)]) }} </span></ElTooltip>
                      <ElTooltip :content="formatExactDecimal(o.bonusAmount, o.currency)"><span class="u-ok" :class="{ 'u-semibold': o.mode === 'fixed' }">{{ tr('赠 {0}', [formatSummaryMoney(o.bonusAmount, o.currency)]) }}</span></ElTooltip>
                    </template>
                    <span v-else>{{ tr('标准充值无额外赠金') }}</span>
                  </div>
                  <div v-if="rechargeForm.channel === 'creem' && o.creemProductId" class="mono u-caption u-mt-1">
                    {{ o.creemProductId }}
                  </div>
                </ElButton>
              </div>
            </div>

            <div v-if="selectedOfferObj?.mode === 'custom'" class="field">
              <label for="recharge-custom-amount"> {{ tr('输入自定义充值金额（{0}，范围 {1} ～ {2}）', [walletCurrency, selectedOfferObj.amount, selectedOfferObj.maxAmount]) }} </label>
              <ElInput
                id="recharge-custom-amount" v-model="rechargeForm.customAmount" type="text" class="mono num"
                inputmode="decimal"
                :placeholder="tr('输入 {0} 到 {1} 之间的金额', [selectedOfferObj.amount, selectedOfferObj.maxAmount])" required />
              <div v-if="!customAmountCheck.ok" class="u-size-12 u-danger u-mt-1">{{ customAmountCheck.error }}</div>
              <div v-else-if="selectedOfferObj.bonusAmount && !isExactZero(selectedOfferObj.bonusAmount)" class="u-size-12 u-secondary u-mt-1">
                <template v-if="!isExactZero(previewBonusAmount)"> {{ tr('已达到满赠门槛，本次预计获赠') }} <ElTooltip :content="formatExactDecimal(previewBonusAmount, walletCurrency)"><strong class="u-ok">{{ formatSummaryMoney(previewBonusAmount, walletCurrency) }}</strong></ElTooltip>
                </template>
                <template v-else> {{ tr('实付达到') }} <ElTooltip :content="formatExactDecimal(selectedOfferObj.bonusThreshold, walletCurrency)"><strong>{{ formatSummaryMoney(selectedOfferObj.bonusThreshold, walletCurrency) }}</strong></ElTooltip> {{ tr('即可获赠') }} <ElTooltip :content="formatExactDecimal(selectedOfferObj.bonusAmount, walletCurrency)"><strong>{{ formatSummaryMoney(selectedOfferObj.bonusAmount, walletCurrency) }}</strong></ElTooltip>
                </template>
              </div>
            </div>

            <div v-if="selectedOfferObj" class="recharge-summary">
              <div>
                <span class="u-secondary">{{ tr('本金：') }}</span>
                <ElTooltip :content="formatExactDecimal(previewAmount, walletCurrency)"><strong class="num">{{ formatSummaryMoney(previewAmount, walletCurrency) }}</strong></ElTooltip>
              </div>
              <div>
                <span class="u-secondary">{{ tr('预计赠金：') }}</span>
                <ElTooltip :content="formatExactDecimal(previewBonusAmount, walletCurrency)"><strong class="num u-ok">{{ formatSummaryMoney(previewBonusAmount, walletCurrency) }}</strong></ElTooltip>
              </div>
              <div class="u-caption">{{ tr('金额与赠金由服务端下单时锁定') }}</div>
            </div>
          </template>

          <ElAlert :closable="false" show-icon type="warning" v-if="orderUnconfirmed" role="alert">
            {{ tr('下单结果未知，请先核对充值订单，避免重复支付。') }}
            <ElButton class="btn btn-sm" @click="inspectOrders">
              {{ tr('查看充值订单') }}<ArrowUpRight :size="14" aria-hidden="true" />
            </ElButton>
          </ElAlert>
          <ElAlert :closable="false" show-icon type="warning" v-else-if="needsEmail" role="alert">
            {{ tr('使用 Creem 收银台前，请先在「个人与团队设置」中绑定有效邮箱。') }}
            <ElButton class="btn btn-sm" @click="bindEmail">
              {{ tr('去绑定邮箱') }}<ArrowUpRight :size="14" aria-hidden="true" />
            </ElButton>
          </ElAlert>
          <ElAlert :closable="false" show-icon type="error" v-else-if="rechargeError" role="alert" class="u-m-0">{{ rechargeError }}</ElAlert>
        </template>
      </div>
      <div class="modal-footer">
        <ElButton class="btn" :disabled="rechargeSubmitting" @click="rechargeDialog?.close()">{{ tr('取消') }}</ElButton>
        <ElButton class="btn btn-primary" native-type="submit"
          :disabled="needsEmail || orderUnconfirmed || rechargeSubmitting || rechargeOptsLoading || !selectedOfferObj || !rechargeForm.channel || !customAmountCheck.ok">
          {{ rechargeSubmitting ? tr('创建收银台…') : demoEnabled && session.mode === 'demo' ? tr('创建模拟订单') : tr('前往收银台支付') }}
          <ExternalLink v-if="session.mode !== 'demo'" :size="14" :aria-label="tr('新窗口')" />
        </ElButton>
      </div>
    </form>
  </EditorDialog>

  <!-- Recharge Order Detail Modal -->
  <EditorDialog ref="orderDetailDialog" class="modal"
    @close="!orderDetailDialog?.open && orderDetail && clearOrderDetail()">
    <div v-if="orderDetail" class="modal-inner">
      <div class="modal-header">
        <div>
          <h3>{{ tr('充值订单详情') }}</h3>
          <div class="mono u-caption u-mt-1">{{ orderDetail.orderId }}</div>
        </div>
        <LanguageSwitch />
        <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="orderDetailDialog?.close()"><X :size="16" /></ElButton>
      </div>
      <div class="modal-body">
        <div class="order-detail-grid">
          <div class="od-cell">
            <div class="od-label">{{ tr('状态') }}</div>
            <div><ElTag size="small" :type="rechargeStatusBadge(orderDetail.status)">{{ formatRechargeStatus(orderDetail.status) }}</ElTag></div>
          </div>
          <div class="od-cell">
            <div class="od-label">{{ tr('支付渠道') }}</div>
            <div class="u-actions u-gap-2">
              <span>{{ formatRechargeChannel(orderDetail.channel) }}</span>
              <ElTag size="small" type="warning" v-if="orderDetail.channel === 'creem' && orderDetail.creemTestMode">{{ tr('测试环境') }}</ElTag>
            </div>
          </div>
          <div class="od-cell"><div class="od-label">{{ tr('锁定本金') }}</div><div class="num u-semibold">{{ formatExactDecimal(orderDetail.amount, orderDetail.currency) }}</div></div>
          <div class="od-cell"><div class="od-label">{{ tr('锁定赠金') }}</div><div class="num u-ok u-semibold">{{ formatExactDecimal(orderDetail.bonusAmount, orderDetail.currency) }}</div></div>
          <div v-if="orderDetail.channel === 'creem'" class="od-cell"><div class="od-label">{{ tr('Creem 商品快照') }}</div><div class="mono">{{ orderDetail.creemProductId || '—' }}</div></div>
          <div v-if="orderDetail.channel === 'creem'" class="od-cell">
            <div class="od-label">{{ tr('签名回执实付 / 税额') }}</div>
            <div class="num">
              <template v-if="formatCreemReceiptSummary(orderDetail) && !formatCreemReceiptSummary(orderDetail).pending"> {{ tr('实付 {0}（税 {1}）', [formatCreemReceiptSummary(orderDetail).paid, formatCreemReceiptSummary(orderDetail).tax]) }} </template>
              <span v-else class="u-muted">{{ tr('待签名回执') }}</span>
            </div>
          </div>
          <div class="od-cell form-wide">
            <div class="od-label">{{ tr('第三方流水号 (providerTradeNo)') }}</div>
            <div class="mono u-break-all">{{ orderDetail.providerTradeNo || tr('尚未回填') }}</div>
          </div>
          <div class="od-cell"><div class="od-label">{{ tr('创建时间') }}</div><div class="num">{{ formatTime(orderDetail.createTime) }}</div></div>
          <div class="od-cell"><div class="od-label">{{ tr('支付时间') }}</div><div class="num">{{ orderDetail.paidAt ? formatTime(orderDetail.paidAt) : '—' }}</div></div>
          <div class="od-cell"><div class="od-label">{{ tr('过期时间') }}</div><div class="num">{{ orderDetail.expiresAt ? formatTime(orderDetail.expiresAt) : '—' }}</div></div>
          <div class="od-cell"><div class="od-label">{{ tr('档位 ID') }}</div><div class="mono u-size-12 u-break-all">{{ orderDetail.offerId || '—' }}</div></div>
        </div>
      </div>
      <div class="modal-footer">
        <ElButton v-if="orderDetail.status === 'pending'" class="btn btn-soft" @click="refreshOrderDetail">{{ tr('刷新状态') }}</ElButton>
        <ElButton class="btn" @click="orderDetailDialog?.close()">{{ tr('关闭') }}</ElButton>
      </div>
    </div>
  </EditorDialog>
</template>

<style scoped>
.order-heading { flex-wrap: wrap; gap: var(--space-3); }
.order-heading > :first-child { flex: 1 1 300px; }
.filter-bar { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; }
.filter-bar .el-select { flex: 0 1 158px; width: 158px; }
.filter-bar .btn { height: var(--form-control-height); }
@media (width < 600px) {
  .filter-bar { width: 100%; }
  .filter-bar .el-select { flex: 1 1 115px; }
}
.id-ellipsis {
  display: block;
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: left;
}
.copy-inline-btn {
  margin-left: var(--space-2);
  opacity: 0.42;
  transition: opacity var(--dur-fast) ease;
}
tr:hover .copy-inline-btn,
.copy-inline-btn:focus-visible {
  opacity: 1;
}
.recharge-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  flex-wrap: wrap;
  padding: var(--space-4) var(--space-5);
  margin-bottom: var(--space-5);
  border-radius: var(--radius-sm);
  background: var(--warn-soft);
  border: 1px solid color-mix(in srgb, var(--warn) 24%, transparent);
}
.linked-model, .recharge-banner-main { overflow-wrap: anywhere; }
.recharge-banner-main {
  min-width: 0;
  flex: 1;
}
.recharge-banner-actions {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  flex-wrap: wrap;
}
.channel-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-3);
}
.offer-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-3);
}
.choice-card {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--space-2);
  padding: var(--space-4) var(--space-5);
  border-radius: var(--radius-md);
  border: 1px solid var(--border);
  background: var(--surface);
  text-align: left;
  cursor: pointer;
  transition: border-color var(--dur-fast) ease, background-color var(--dur-fast) ease, box-shadow var(--dur-fast) ease;
}
.choice-card:hover {
  border-color: var(--accent);
}
.choice-card.active {
  border-color: var(--accent);
  background: var(--accent-soft);
  box-shadow: var(--ring-selected);
}
.choice-title {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  font-size: var(--font-size-13);
  font-weight: var(--weight-semibold);
  color: var(--text);
}
.choice-sub {
  font-size: var(--font-size-12);
  color: var(--text-secondary);
}
.offer-amount {
  font-size: var(--font-size-18);
  font-weight: var(--weight-bold);
  color: var(--text);
  margin: var(--space-1) 0;
}
.recharge-summary {
  display: flex;
  align-items: center;
  gap: var(--space-5);
  flex-wrap: wrap;
  padding: var(--space-3) var(--space-5);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: var(--font-size-13);
}
.id-inline {
  display: inline-flex;
  align-items: center;
  max-width: 100%;
}
.order-id-ell { max-width: 150px; }
.prod-id-ell { max-width: 145px; }
.trade-id-ell { max-width: 145px; }
.order-detail-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-3);
}
.od-cell {
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: var(--font-size-13);
}
.od-label {
  font-size: var(--font-size-12);
  color: var(--text-muted);
  margin-bottom: var(--space-1);
}
@media (width < 840px) {
  .channel-grid,
  .offer-grid,
  .order-detail-grid {
    grid-template-columns: 1fr;
  }
}
</style>
