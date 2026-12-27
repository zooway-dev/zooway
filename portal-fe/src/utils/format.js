import { locale, tr } from '../i18n/index.js'
import {
  addDecimalStrings,
  compareDecimalStrings,
  currencyMinorScale,
  formatChargeMoney,
  formatDecimalMoney,
  isExactZero,
  parseDecimalString,
  parseDownloadErrorMessage,
  stripTrailingZeros,
} from '../../../common-fe/src/utils/format.js'

export * from '../../../common-fe/src/utils/format.js'

// Portal-specific formatting, charge state, recharge, invite, and alert payload helpers.
// Zero regular expressions by design: all parsing uses single-pass string scans.

export function emptyModelReason(team) {
  if (!team || team.models?.length) return ''
  return team.personal
    ? tr('个人团队尚无可用模型。充值不会开通模型，请联系站点管理员确认模型授权和上架状态。')
    : tr('当前团队尚无可用模型，请切换团队或联系管理员确认授权。')
}

// A reservation can remain held even after settlement has identified a problem.
export function chargeReviewReason(status) {
  return ['missing_usage', 'missing_price', 'missing_team', 'review_undelivered',
    'conflicting_records', 'unknown_delivery'].includes(status) ? status : ''
}

// Use the receipt's historical mode. A team's current wallet can have changed since this call.
export function requestChargeState(charge) {
  if (charge?.ready !== true) return 'pending'
  const { saleStatus, saleAmount, saleCurrency, holdState, billingMode, debitedAmount, debitedCurrency } = charge
  if (holdState === 'held' && chargeReviewReason(saleStatus)) return 'review'
  if (['review', 'held', 'released'].includes(holdState)) return holdState
  if (saleStatus === 'awaiting_outcome' || saleStatus === 'awaiting_usage') return 'pending'
  if (saleStatus === 'not_billable') return 'not_billable'
  if (saleStatus !== 'priced' || !saleCurrency || !(compareDecimalStrings(saleAmount, '0') >= 0) ||
      !['none', 'settled'].includes(holdState)) return 'review'
  // Receipts from older servers have no debit fields. Preserve their existing settlement labels.
  if (billingMode === undefined && debitedAmount === undefined) {
    return holdState === 'settled' && charge.holdWalletBacked === true ? 'debited' : 'priced'
  }
  const hasDebit = compareDecimalStrings(debitedAmount, '0') >= 0
  if (!hasDebit && (compareDecimalStrings(debitedAmount, '-1') !== 0 || debitedCurrency)) return 'review'
  if (billingMode === 'POSTPAID') return hasDebit ? 'review' : 'receivable'
  if (billingMode !== 'PREPAID') return 'review'
  if (holdState === 'settled' && charge.holdCurrency && charge.holdCurrency !== saleCurrency) return 'review'
  if (!hasDebit) return isExactZero(saleAmount) ? 'free' : 'awaiting_debit'
  if (saleCurrency !== debitedCurrency || compareDecimalStrings(saleAmount, debitedAmount) !== 0) return 'review'
  return 'debited'
}

export function requestChargeLabel(charge, fallbackCurrency = 'CNY', format = formatChargeMoney) {
  if (charge?.ready !== true) return tr('费用待同步')
  const { saleStatus, saleAmount, holdAmount, holdState, holdWalletBacked, billingMode } = charge
  const state = requestChargeState(charge)
  const currency = charge.saleCurrency || fallbackCurrency
  const holdCurrency = charge.holdCurrency || (billingMode === undefined ? currency : '')
  const hasHold = holdState !== 'none' && (billingMode === 'PREPAID' || holdWalletBacked === true) &&
    holdCurrency && compareDecimalStrings(holdAmount, '0') >= 0
  const hold = hasHold ? format(holdAmount, holdCurrency) : ''
  if (state === 'review' && (holdState === 'review' || holdState === 'held')) {
    return hold ? tr('待核 · 临时冻结 {0}', [hold]) : tr('费用待核')
  }
  if (state === 'held') return hold ? tr('临时冻结 {0} · 待结算', [hold]) : tr('费用待结算')
  if (state === 'released') {
    const released = hold ? tr('已释放 {0}', [hold]) : tr('已释放')
    return saleStatus === 'not_billable' ? tr('{0} · 不计费', [released]) : tr('{0} · 费用待核', [released])
  }
  if (state === 'pending') return tr('费用待同步')
  if (state === 'not_billable') return tr('不计费')
  if (state === 'review') return tr('费用待核')
  const amount = format(saleAmount, currency)
  if (state === 'awaiting_debit') return tr('已出账 {0} · 实扣待确认', [amount])
  if (state === 'receivable') return tr('应收 {0}', [amount])
  if (state === 'priced') return tr('已出账 {0}', [amount])
  const paid = state === 'free' ? tr('零价 {0} · 无需扣款', [amount]) : tr('实扣 {0}', [format(charge.debitedAmount ?? saleAmount, currency)])
  if (!hold || holdCurrency !== currency) return paid
  if (compareDecimalStrings(holdAmount, saleAmount) <= 0) return tr('{0} · 原冻结 {1}', [paid, hold])
  const released = addDecimalStrings(holdAmount, `-${saleAmount}`)
  return tr('{0} · 原冻结 {1} · 已释放 {2}', [paid, hold, format(released, currency)])
}

export function formatDiscountLabel(discount) {
  if (discount === null || discount === undefined || discount === '') return ''
  const parsed = parseDecimalString(discount)
  if (!parsed || parsed.negative) return String(discount)
  const n = Number(discount)
  if (!Number.isFinite(n) || n >= 1) return ''
  const scaled = (n * 10).toFixed(2)
  let trimmed = scaled
  while (trimmed.includes('.') && (trimmed.endsWith('0') || trimmed.endsWith('.'))) {
    trimmed = trimmed.slice(0, -1)
  }
  // Translate the same displayed discount, without rounding a second time (8.5 折 → 85% of list).
  if (locale.value === 'en') {
    const [whole, fraction = ''] = trimmed.split('.')
    return (whole === '0' ? '' : whole) + (fraction[0] || '0') + (fraction.length > 1 ? '.' + fraction.slice(1) : '') + '%'
  }
  return trimmed
}

export function resolveModelApiUrls(baseUrl = '/gateway/', origin = (typeof window !== 'undefined' ? window.location.origin : 'http://localhost:8080')) {
  const raw = String(baseUrl || '/gateway/').trim() || '/gateway/'
  const normalized = raw.endsWith('/') ? raw : `${raw}/`
  const resolved = new URL(normalized, origin).toString()
  const root = resolved.endsWith('/') ? resolved : `${resolved}/`
  const rootNoSlash = root.slice(0, -1)
  const wsRoot = root.startsWith('https://')
    ? `wss://${root.slice('https://'.length)}`
    : root.startsWith('http://')
      ? `ws://${root.slice('http://'.length)}`
      : root
  return {
    root,
    rootNoSlash,
    v1: `${root}v1`,
    chatCompletions: `${root}v1/chat/completions`,
    responses: `${root}v1/responses`,
    messages: `${root}v1/messages`,
    geminiModels: `${root}v1beta/models`,
    images: `${root}v1/images/generations`,
    dashscopeVideo: `${root}api/v1/services/aigc/video-generation/video-synthesis`,
    arkVideo: `${root}api/v3/contents/generations/tasks`,
    realtimeWs: `${wsRoot}v1/realtime`,
  }
}

const ARCHIVE_KIND_LABELS = {
  get image_output() { return tr('生成图片') },
  get image_input() { return tr('输入图片') },
  get video_output() { return tr('生成视频') },
  get audio_output() { return tr('生成音频') },
  get audio_input() { return tr('输入音频') },
  get request_attachment() { return tr('请求附件') },
  get batch_input() { return tr('批处理输入文件') },
  get batch_output() { return tr('批处理结果文件') },
  get batch_error() { return tr('批处理错误文件') },
}

export function formatArchiveKind(kind) {
  if (!kind) return tr('原件')
  return ARCHIVE_KIND_LABELS[kind] || kind
}

const NATIVE_UNIT_LABELS = {
  PER_MILLION_TOKENS: '1M Token',
  get PER_SEARCH_UNIT() { return tr('搜索单元') },
  PER_1M_TOKENS: '1M Token',
  PER_1K_TOKENS: '1K Token',
  get PER_MINUTE() { return tr('分钟') },
  get PER_REQUEST() { return tr('次') },
  get PER_CALL() { return tr('次') },
  get PER_CHARACTER() { return tr('字符') },
  get image() { return tr('张') },
  get IMAGE() { return tr('张') },
  get PER_IMAGE() { return tr('张') },
  get PER_SECOND() { return tr('秒') },
  get second() { return tr('秒') },
  get SECOND() { return tr('秒') },
  token: 'Tokens',
  TOKEN: 'Tokens',
  get char() { return tr('字符') },
}

export function formatNativeUnit(unit) {
  if (!unit) return ''
  return NATIVE_UNIT_LABELS[unit] || unit
}

export function isSocialIdentityProvider(provider) {
  return provider?.kind === 'oauth2' && (provider?.preset === 'github' || provider?.preset === 'linuxdo')
}

export function parseInviteCodeFromUrl(search = '', hash = '') {
  const candidates = []
  const rawSearch = String(search || '')
  if (rawSearch && rawSearch !== '?') {
    candidates.push(rawSearch.startsWith('?') ? rawSearch.slice(1) : rawSearch)
  }
  const rawHash = String(hash || '')
  const qIdx = rawHash.indexOf('?')
  if (qIdx >= 0 && qIdx + 1 < rawHash.length) {
    candidates.push(rawHash.slice(qIdx + 1))
  }
  for (const qs of candidates) {
    const params = new URLSearchParams(qs)
    const code = (params.get('ref') || '').trim()
    if (isValidInviteCode(code)) return code
  }
  return ''
}

export function isValidInviteCode(raw) {
  const s = String(raw || '').trim()
  if (s.length < 1 || s.length > 64) return false
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i)
    if (c <= 32 || c === 127) return false
  }
  return true
}

export function validateRechargeDecimal(raw, { min = null, max = null, currency = 'CNY', maxIntDigits = 12 } = {}) {
  const text = String(raw ?? '').trim()
  if (!text) return { ok: false, error: tr('请输入充值金额') }
  const parsed = parseDecimalString(text)
  if (!parsed || parsed.negative || isExactZero(text)) {
    return { ok: false, error: tr('请输入大于 0 的有效十进制金额') }
  }
  const maxScale = currencyMinorScale(currency)
  const trimmedFrac = stripTrailingZeros(parsed.fracPart)
  if (trimmedFrac.length > maxScale) {
    return { ok: false, error: maxScale === 0 ? tr('{0} 仅支持整数金额', [currency]) : tr('{0} 最多支持 {1} 位小数', [currency, maxScale]) }
  }
  if (parsed.intPart.length > maxIntDigits) {
    return { ok: false, error: tr('充值金额超出支持范围') }
  }
  if (min != null && compareDecimalStrings(text, min) < 0) {
    return { ok: false, error: tr('充值金额不能低于 {0}', [formatDecimalMoney(min, currency)]) }
  }
  if (max != null && compareDecimalStrings(text, max) > 0) {
    return { ok: false, error: tr('充值金额不能高于 {0}', [formatDecimalMoney(max, currency)]) }
  }
  return { ok: true, value: text }
}

export function filterRechargeChannels(channels = [], currency = 'CNY') {
  const cur = String(currency || '').toUpperCase()
  return (Array.isArray(channels) ? channels : []).filter(c =>
    c && Array.isArray(c.currencies) && c.currencies.some(code => String(code || '').toUpperCase() === cur),
  )
}

export function filterRechargeOffers(offers = [], currency = 'CNY', channel = '') {
  const cur = String(currency || '').toUpperCase()
  return (Array.isArray(offers) ? offers : []).filter(o => {
    if (!o || o.enabled === false) return false
    if (String(o.currency || '').toUpperCase() !== cur) return false
    if (channel === 'creem') {
      return o.mode === 'fixed' && Boolean(String(o.creemProductId || '').trim())
    }
    return true
  })
}

export function computeOfferBonusPreview(offer, inputAmount) {
  if (!offer) return '0'
  const bonus = String(offer.bonusAmount ?? '0').trim()
  if (!bonus || isExactZero(bonus)) return '0'
  if (offer.mode === 'fixed') return bonus
  const paid = String(inputAmount ?? '').trim()
  const threshold = String(offer.bonusThreshold ?? offer.amount ?? '0').trim()
  const cmp = compareDecimalStrings(paid, threshold)
  return Number.isFinite(cmp) && cmp >= 0 ? bonus : '0'
}

export function buildRechargeReturnUrls(locationLike, channel = '') {
  if (!locationLike || locationLike.protocol !== 'https:' || !locationLike.origin) {
    return { successUrl: undefined, cancelUrl: undefined }
  }
  const basePath = `${locationLike.origin}${locationLike.pathname || '/'}`
  const successUrl = `${basePath}?rechargeReturn=1#/billing`
  if (channel === 'creem') {
    return { successUrl, cancelUrl: undefined }
  }
  const cancelUrl = `${basePath}?rechargeReturn=cancel#/billing`
  return { successUrl, cancelUrl }
}

export function buildRechargeOrderPayload({ teamId, offer, channel, customAmount = '', payType = '', successUrl, cancelUrl } = {}) {
  if (!teamId) throw new Error(tr('请选择预付团队'))
  if (!offer?.id) throw new Error(tr('请选择充值档位'))
  if (!channel) throw new Error(tr('请选择支付渠道'))
  if (channel === 'creem' && (offer.mode !== 'fixed' || !String(offer.creemProductId || '').trim())) {
    throw new Error(tr('Creem 仅支持已绑定商品的固定充值档位'))
  }
  const payload = { teamId, offerId: offer.id, channel }
  if (offer.mode === 'custom') {
    const check = validateRechargeDecimal(customAmount, {
      min: offer.amount,
      max: offer.maxAmount,
      currency: offer.currency || 'CNY',
    })
    if (!check.ok) throw new Error(check.error)
    payload.amount = check.value
  }
  if (channel === 'epay') {
    const pt = String(payType || '').trim()
    if (pt) payload.payType = pt
  }
  if (successUrl) {
    if (channel === 'epay' && String(successUrl).includes('&')) {
      throw new Error(tr('易支付返回地址不可包含 & 分隔符'))
    }
    payload.successUrl = successUrl
  }
  if (channel !== 'creem' && cancelUrl) {
    payload.cancelUrl = cancelUrl
  }
  return payload
}

export const PORTAL_AUDIT_ACTIONS = [
  { value: 'api_key.created', get label() { return tr('创建 API Key') } },
  { value: 'api_key.guardrails_updated', get label() { return tr('更新 Key 安全护栏') } },
  { value: 'api_key.revoked', get label() { return tr('吊销 API Key') } },
  { value: 'api_key.policy_updated', get label() { return tr('更新 Key 重试/亲和策略') } },
  { value: 'api_key.conversion_updated', get label() { return tr('更新 Key 协议转换开关') } },
  { value: 'team.conversion_updated', get label() { return tr('更新团队协议转换开关') } },
  { value: 'team.pool_preferences_updated', get label() { return tr('更新业务池渠道偏好') } },
  { value: 'team.member_added', get label() { return tr('添加团队成员') } },
  { value: 'team.member_removed', get label() { return tr('移出团队成员') } },
  { value: 'team.member_role_updated', get label() { return tr('变更团队成员角色') } },
  { value: 'redemption.redeemed', get label() { return tr('兑换码充值核销') } },
]

const PORTAL_AUDIT_ACTION_MAP = Object.fromEntries(PORTAL_AUDIT_ACTIONS.map(a => [a.value, a]))

export function formatPortalAuditAction(action) {
  if (!action) return '—'
  return PORTAL_AUDIT_ACTION_MAP[action]?.label || action
}

export function isTurnstileSceneActive(config, scene) {
  if (!config || config.enabled !== true) return false
  if (!String(config.siteKey || '').trim()) return false
  if (scene === 'signup') return Boolean(config.protectSignup)
  if (scene === 'password_reset') return Boolean(config.protectPasswordReset)
  if (scene === 'checkin') return Boolean(config.protectCheckin)
  return false
}

export function parseNativeDownloadError(status, bodyText = '', contentType = '') {
  return parseDownloadErrorMessage(status, bodyText, contentType, {
    unauthorized: () => tr('登录会话已失效，请重新登录。'),
    forbidden: () => tr('当前账号无权导出该报表。'),
    fallback: code => tr('导出失败 (HTTP {0})', [code]),
  })
}

function splitEmailList(raw) {
  return String(raw || '')
    .split('\n')
    .flatMap(line => line.split(','))
    .map(item => item.trim())
    .filter(Boolean)
}

export function isValidEmailAddress(raw) {
  const s = String(raw || '').trim().toLowerCase()
  if (!s || s.length > 254) return false
  const at = s.indexOf('@')
  if (at <= 0 || at >= s.length - 1 || at !== s.lastIndexOf('@')) return false
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i)
    if (c <= 32 || c === 127) return false
  }
  return true
}

export function buildLowBalanceAlertPayload(form = {}, { webhookConfigured = false } = {}) {
  const threshold = String(form.threshold ?? '').trim()
  if (!threshold) throw new Error(tr('请填写低余额提醒阈值'))
  const parsed = parseDecimalString(threshold)
  if (!parsed || parsed.negative) throw new Error(tr('低余额阈值必须为非负十进制金额字符串'))
  if (parsed.intPart.length > 30 || parsed.fracPart.length > 36) {
    throw new Error(tr('阈值整数部分最多 30 位，小数部分最多 36 位'))
  }
  const cooldownText = String(form.cooldownMinutes ?? '').trim()
  const cooldown = Number(cooldownText)
  if (!cooldownText || !Number.isInteger(cooldown) || cooldown < 60 || cooldown > 43200) {
    throw new Error(tr('冷却时间须为 60 至 43,200 之间的整数（分钟）'))
  }
  const recipients = Array.isArray(form.emailRecipients)
    ? form.emailRecipients.map(s => String(s || '').trim()).filter(Boolean)
    : splitEmailList(form.emailRecipientsText)
  if (recipients.length > 16) throw new Error(tr('最多可配置 16 个预警收件邮箱'))
  for (const addr of recipients) {
    if (!isValidEmailAddress(addr)) throw new Error(tr('邮箱格式无效：{0}', [addr]))
  }
  const webhookUrl = String(form.webhookUrl || '').trim()
  const clearWebhook = Boolean(form.clearWebhook)
  if (clearWebhook && webhookUrl) {
    throw new Error(tr('清除 Webhook 与填写新 Webhook URL 不能同时提交'))
  }
  if (webhookUrl) {
    try {
      const parsedUrl = new URL(webhookUrl)
      if (parsedUrl.protocol !== 'https:' && parsedUrl.protocol !== 'http:') {
        throw new Error(tr('Webhook URL 必须以 https:// 开头'))
      }
    } catch {
      throw new Error(tr('请输入有效的 Webhook 地址（生产环境须为公网 HTTPS 地址）'))
    }
  }
  const enabled = Boolean(form.enabled)
  const notifyEmail = Boolean(form.notifyEmail)
  const willHaveWebhook = clearWebhook ? false : (Boolean(webhookUrl) || Boolean(webhookConfigured))
  if (enabled && !notifyEmail && !willHaveWebhook) {
    throw new Error(tr('启用低余额预警前，请至少开启邮件通知或配置 Webhook'))
  }
  const payload = {
    enabled,
    threshold,
    cooldownMinutes: cooldown,
    notifyEmail,
    emailRecipients: Array.from(new Set(recipients.map(r => r.toLowerCase()))),
    clearWebhook,
  }
  if (webhookUrl) payload.webhookUrl = webhookUrl
  return payload
}
