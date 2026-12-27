import { tr } from '../i18n/index.js'
import {
  compareDecimalStrings,
  currencyMinorScale,
  hasControlChars,
  isExactZero,
  isSafeSiteUrl,
  parseDecimalString,
  parseDownloadErrorMessage,
  stripTrailingZeros,
} from '../../../common-fe/src/utils/format.js'

export * from '../../../common-fe/src/utils/format.js'

// Control-console-specific formatting, 10s rate window, credential, pool, and payload builders.
// Zero regular expressions by design: all parsing uses single-pass string scans.

export function alignToTenSecondsIso(dateMs) {
  const aligned = Math.floor(dateMs / 10000) * 10000
  return new Date(aligned).toISOString()
}

export function buildTenSecondWindow(minutesBack = 30) {
  const nowAligned = Math.floor(Date.now() / 10000) * 10000
  const fromMs = nowAligned - Math.max(1, minutesBack) * 60_000
  return {
    from: new Date(fromMs).toISOString(),
    to: new Date(nowAligned).toISOString(),
  }
}

const TIP_STORAGE_PREFIX = 'lgw.control.tip.dismissed.'

export function isTipDismissed(key) {
  if (!key || typeof localStorage === 'undefined') return false
  try {
    return localStorage.getItem(TIP_STORAGE_PREFIX + key) === '1'
  } catch {
    return false
  }
}

export function dismissTip(key) {
  if (!key || typeof localStorage === 'undefined') return
  try {
    localStorage.setItem(TIP_STORAGE_PREFIX + key, '1')
  } catch {}
}

export const BILLING_STATUS_LABELS = {
  get priced() { return tr('已出账') },
  get not_billable() { return tr('不计费') },
  get awaiting_usage() { return tr('等待用量回传') },
  get missing_usage() { return tr('用量缺失待核') },
  get usage_unknown() { return tr('用量未知待核') },
  get missing_price() { return tr('缺少价目待核') },
  get conflicting_records() { return tr('凭证冲突待核') },
  get wallet_above_reservation() { return tr('实耗超预扣上限') },
  get wallet_awaiting_confirmation() { return tr('等待预付确认') },
  get wallet_lease_late_insufficient() { return tr('迟到扣款余额不足') },
  get wallet_multiple_native_items() { return tr('多条原生计费待核') },
  get review_undelivered() { return tr('未交付待核') },
  get unknown_delivery() { return tr('交付态不明') },
  get missing_team() { return tr('缺失团队归属') },
  get missing_request_data() { return tr('请求元数据缺失') },
  get missing_endpoint_or_time() { return tr('缺节点或时间') },
  get provider_mismatch() { return tr('供应商不一致') },
  get waived() { return tr('已豁免') },
  get review() { return tr('待人工复核') },
}

export function formatBillingStatus(code) {
  if (!code) return tr('未知')
  return BILLING_STATUS_LABELS[code] || code
}

export function formatDurationSeconds(seconds) {
  const s = Number(seconds)
  if (!Number.isFinite(s) || s <= 0) return ''
  if (s < 60) return tr('{0} 秒', Math.floor(s))
  const m = Math.floor(s / 60)
  const rem = Math.floor(s % 60)
  if (m < 60) return rem ? tr('{0} 分 {1} 秒', m, rem) : tr('{0} 分钟', m)
  const h = Math.floor(m / 60)
  const remM = m % 60
  return remM ? tr('{0} 小时 {1} 分', h, remM) : tr('{0} 小时', h)
}

export function formatMqBanner(mqStatus) {
  if (!mqStatus || typeof mqStatus !== 'object' || !mqStatus.state || mqStatus.state === 'healthy') {
    return null
  }
  const state = mqStatus.state
  const pending = Number(mqStatus.pendingCount)
  const dailyPending = Number(mqStatus.dailyPendingCount)
  const dailyMax = Number(mqStatus.dailyMaxPending)
  const dur = formatDurationSeconds(mqStatus.degradedSeconds)
  const parts = []
  if (state === 'recovering') {
    if (pending === -1 || !Number.isFinite(pending)) {
      parts.push(tr('正在等待 PostgreSQL outbox 首次水位取样'))
    } else {
      parts.push(tr('待补投 {0} 条', pending.toLocaleString('en-US')))
    }
    if (dur) parts.push(tr('积压历时 {0}', dur))
    return {
      state,
      tone: 'info',
      role: 'status',
      title: tr('账务 MQ 补投追赶中'),
      detail: parts.join(' · '),
    }
  }
  if (state === 'degraded_outbox') {
    if (dailyPending === -1 || !Number.isFinite(dailyPending)) {
      parts.push(tr('当日待投首次取样中'))
    } else if (dailyMax > 0) {
      parts.push(tr('当日待投 {0} / {1}', dailyPending.toLocaleString('en-US'), dailyMax.toLocaleString('en-US')))
    } else {
      parts.push(tr('当日待投 {0} 条', dailyPending.toLocaleString('en-US')))
    }
    if (pending >= 0 && pending !== dailyPending) {
      parts.push(tr('总待投 {0} 条', pending.toLocaleString('en-US')))
    }
    if (dur) parts.push(tr('已降级 {0}', dur))
    return {
      state,
      tone: 'warn',
      role: 'status',
      title: tr('账务暂存 PostgreSQL'),
      detail: parts.join(' · '),
    }
  }
  if (state === 'unavailable') {
    if (mqStatus.acceptingOutbox === false && dailyMax > 0 && dailyPending >= dailyMax) {
      parts.push(tr('当日待投已触及水位 ({0} / {1})', dailyPending.toLocaleString('en-US'), dailyMax.toLocaleString('en-US')))
    } else {
      parts.push(tr('Kafka 与 PostgreSQL 暂存通道不可用，已外发请求终态继续尽力落账'))
    }
    if (dur) parts.push(tr('持续 {0}', dur))
    return {
      state,
      tone: 'danger',
      role: 'alert',
      title: tr('账务通道不可用 · 暂停接收新请求'),
      detail: parts.join(' · '),
    }
  }
  return {
    state,
    tone: 'warn',
    role: 'status',
    title: tr('账务 MQ 状态：{0}', state),
    detail: dur ? tr('持续 {0}', dur) : '',
  }
}

export function isSocialOAuthPreset(kind, preset = '') {
  return kind === 'oauth2' && (preset === 'github' || preset === 'linuxdo')
}

function isValidSecretValue(raw, maxLen = 4096) {
  const s = String(raw || '')
  if (s.length < 1 || s.length > maxLen) return false
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i)
    if (c <= 32 || c === 127) return false
  }
  return true
}

export function buildIdentityCredentialPatch({
  kind = 'oauth2',
  credAction = 'keep',
  clientSecret = '',
  secretEnv = '',
  currentMode = 'none',
} = {}) {
  if (kind === 'ldap') {
    const env = String(secretEnv || '').trim()
    return env ? { secretEnv: env } : {}
  }
  if (credAction === 'keep') return {}
  if (credAction === 'managed') {
    const secret = String(clientSecret || '')
    if (!isValidSecretValue(secret, 4096)) {
      throw new Error(tr('托管密钥不能为空、不可超过 4096 字符且不能含空白或控制字符'))
    }
    return { clientSecret: secret }
  }
  if (credAction === 'env') {
    const env = String(secretEnv || '').trim()
    if (!env) throw new Error(tr('请输入以 ZOOWAY_IDP_SECRET_ 开头的环境变量名'))
    return { secretEnv: env }
  }
  if (credAction === 'clear') {
    if (kind === 'oidc' && currentMode === 'environment') {
      return { secretEnv: '' }
    }
    return { clearClientSecret: true }
  }
  throw new Error(tr('未知的身份源凭据操作：{0}', credAction))
}

export function buildOrgTreeRows(teams = []) {
  const list = Array.isArray(teams) ? teams : []
  const byId = new Map(list.map(t => [t.id, t]))
  const children = new Map()
  const roots = []
  for (const t of list) {
    const pid = t.parentTeamId && byId.has(t.parentTeamId) ? t.parentTeamId : null
    if (!pid) {
      roots.push(t)
    } else {
      if (!children.has(pid)) children.set(pid, [])
      children.get(pid).push(t)
    }
  }
  const sortByName = (a, b) => String(a.name || '').localeCompare(String(b.name || ''), 'zh-CN')
  roots.sort(sortByName)
  for (const arr of children.values()) arr.sort(sortByName)

  const rows = []
  const visited = new Set()
  function walk(node, depth) {
    if (visited.has(node.id)) return
    visited.add(node.id)
    const kids = children.get(node.id) || []
    rows.push({ team: node, depth, childCount: kids.length })
    for (const child of kids) walk(child, depth + 1)
  }
  for (const r of roots) walk(r, 0)
  for (const t of list) if (!visited.has(t.id)) walk(t, 0)
  return rows
}

export function evaluateRunForceConfirm(run) {
  if (!run || !run.diffDigest) return { canConfirm: false, needsPreviewFirst: false }
  if (run.details?.confirmedBy) return { canConfirm: false, needsPreviewFirst: false }
  if (run.status !== 'succeeded' && run.status !== 'tripped_guardrail') {
    return { canConfirm: false, needsPreviewFirst: false }
  }
  if (run.mode === 'dry_run') {
    return { canConfirm: true, needsPreviewFirst: false }
  }
  const d = run.details || {}
  const hasReviewItems = run.status === 'tripped_guardrail'
    || Boolean(d.missing_candidates?.length)
    || Boolean(d.unowned_disable_candidates?.length)
    || Boolean(d.membership_candidates?.length)
    || Boolean(d.missing_scopes?.length)
    || Boolean(d.removed_grants?.length)
  return { canConfirm: false, needsPreviewFirst: hasReviewItems }
}

// A Zooway secret has 43 random characters after sk- (and an optional tag).
// Never use a pasted credential as a selector, search term or catalog path.
export function containsModelSecret(text) {
  const start = text.toLowerCase().indexOf('sk-')
  return start >= 0 && text.length - start >= 46
}

export function maskManagedCredential(raw) {
  const s = String(raw || '')
  if (!s) return ''
  if (s.length <= 8) return '****'
  return `${s.slice(0, 4)}****${s.slice(-4)}`
}

export function isValidManagedApiKey(raw) {
  const s = String(raw || '')
  if (s.length < 1 || s.length > 8192) return false
  for (let i = 0; i < s.length; i++) {
    const code = s.charCodeAt(i)
    if (code < 33 || code > 126) return false
  }
  return true
}

export function formatCredentialSummary(entity, isEndpoint = false) {
  const mode = entity?.credentialMode
    || (entity?.credentialMask ? 'managed' : (entity?.apiKeyEnv ? 'env' : (isEndpoint ? 'inherit' : 'none')))
  if (mode === 'anonymous') {
    return { mode, badgeLabel: tr('免密'), badgeClass: 'badge-ok', detail: tr('此供应商使用免密连接。') }
  }
  if (mode === 'identity') {
    return { mode, badgeLabel: tr('Azure 身份'), badgeClass: 'badge-brand', detail: entity?.providerAuth?.azure?.identity || '' }
  }
  if (mode === 'managed') {
    const mask = entity?.credentialMask || '****'
    const ver = entity?.credentialKeyVersion ? ` (${entity.credentialKeyVersion})` : ''
    return { mode, badgeLabel: tr('托管 Key'), badgeClass: 'badge-ok', detail: `${mask}${ver}` }
  }
  if (mode === 'env') {
    return { mode, badgeLabel: tr('环境变量'), badgeClass: 'badge-brand', detail: entity?.apiKeyEnv || '—' }
  }
  if (mode === 'inherit') {
    return { mode, badgeLabel: tr('沿用供应商'), badgeClass: '', detail: tr('沿用供应商凭据') }
  }
  return { mode: 'none', badgeLabel: tr('待配置凭据'), badgeClass: '', detail: tr('尚未设置密钥（或沿用环境变量）') }
}

export function buildCredentialPatch({ action = 'keep', managedApiKey = '', apiKeyEnv = '', currentMode = 'none' } = {}) {
  if (action === 'keep') return {}
  if (action === 'managed') {
    const key = String(managedApiKey || '')
    if (!isValidManagedApiKey(key)) {
      throw new Error(tr('托管 API Key 必须为 1～8192 个可见 ASCII 字符且不含空格'))
    }
    return { managedApiKey: key }
  }
  if (action === 'env') {
    const envName = String(apiKeyEnv || '').trim()
    if (!envName) throw new Error(tr('切回环境变量时请填写非空环境变量名'))
    return { apiKeyEnv: envName }
  }
  if (action === 'clear') {
    if (currentMode === 'managed') return { clearManagedApiKey: true }
    return { apiKeyEnv: '' }
  }
  throw new Error(tr('未知的凭据操作模式：{0}', action))
}

function normalizedText(val) {
  return String(val ?? '').trim()
}

export function isPlatformDefaultPool(pool) {
  if (!pool) return false
  return !normalizedText(pool.teamId) && !normalizedText(pool.groupId) && !normalizedText(pool.businessId)
}

export function hasPlatformDefaultPool(pools, publicModel, api, excludeId = '') {
  const model = normalizedText(publicModel)
  const proto = normalizedText(api)
  if (!model || !proto) return false
  for (const p of pools || []) {
    if (excludeId && p.id === excludeId) continue
    if (normalizedText(p.publicModel) !== model || normalizedText(p.api) !== proto) continue
    if (isPlatformDefaultPool(p)) return true
  }
  return false
}

export function findMissingDefaultPoolGroups(pools) {
  const groups = new Map()
  for (const p of pools || []) {
    const model = normalizedText(p.publicModel)
    const proto = normalizedText(p.api)
    if (!model || !proto) continue
    const key = `${model}\u0000${proto}`
    if (!groups.has(key)) {
      groups.set(key, { publicModel: model, api: proto, hasPlatformDefault: false, namedCount: 0, sampleEndpoints: [] })
    }
    const g = groups.get(key)
    if (isPlatformDefaultPool(p)) {
      g.hasPlatformDefault = true
    } else if (normalizedText(p.businessId)) {
      g.namedCount += 1
      if (!g.sampleEndpoints.length && Array.isArray(p.endpoints)) {
        g.sampleEndpoints = p.endpoints.slice()
      }
    }
  }
  const missing = []
  for (const g of groups.values()) {
    if (g.namedCount > 0 && !g.hasPlatformDefault) {
      missing.push({ publicModel: g.publicModel, api: g.api, namedCount: g.namedCount, sampleEndpoints: g.sampleEndpoints })
    }
  }
  return missing
}

export function isNamedPoolMissingPlatformDefault(pools, draft) {
  if (!draft) return false
  const model = normalizedText(draft.publicModel)
  const proto = normalizedText(draft.api)
  const biz = normalizedText(draft.businessId)
  if (!model || !proto || !biz) return false
  const excludeId = draft.isExisting ? normalizedText(draft.id) : ''
  return !hasPlatformDefaultPool(pools, model, proto, excludeId)
}

export function parseOptionalPositiveInt(raw) {
  if (raw === null || raw === undefined) return null
  const text = String(raw).trim()
  if (!text) return null
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i)
    if (code < 48 || code > 57) return null
  }
  const value = Number(text)
  if (!Number.isSafeInteger(value) || value < 1) return null
  return value
}

function formatNativeUsageValue(val, depth = 0) {
  if (val === null) return 'null'
  if (val === undefined) return ''
  if (typeof val !== 'object') return String(val)
  if (depth >= 4) return JSON.stringify(val)
  if (Array.isArray(val)) {
    return `[${val.map(item => formatNativeUsageValue(item, depth + 1)).join(', ')}]`
  }
  const parts = []
  for (const [k, v] of Object.entries(val)) {
    if (v === undefined) continue
    parts.push(`${k}: ${formatNativeUsageValue(v, depth + 1)}`)
  }
  return `{${parts.join(', ')}}`
}

export function formatNativeUsageSummary(usage) {
  if (!usage || typeof usage !== 'object' || Array.isArray(usage)) return ''
  const parts = []
  for (const [k, v] of Object.entries(usage)) {
    if (v === undefined) continue
    parts.push(`${k}=${formatNativeUsageValue(v, 1)}`)
  }
  return parts.join(', ')
}

export function checkedCurrency(raw) {
  const code = raw.trim().toUpperCase()
  if (code.length !== 3 || [...code].some(c => c < 'A' || c > 'Z')) throw new Error(tr('币种请填写三个英文字母。'))
  return code
}

export function checkedAmount(value, kind) {
  const text = String(value ?? '').trim()
  const parsed = parseDecimalString(text)
  // The adjustment endpoint checks scale after stripping trailing zeros. Send the original text.
  const fraction = parsed?.fracPart ?? ''
  const scale = (kind === 'adjustment' ? stripTrailingZeros(fraction) : fraction).length
  if (!parsed || text === '.' || text === '+.' || text === '-.' || parsed.intPart.length > 30 || scale > 36) {
    throw new Error(tr('请填写有效金额，最多 30 位整数和 36 位小数。'))
  }
  if (kind === 'credit' && parsed.negative) throw new Error(tr('授信上限不能为负数。'))
  if (kind === 'receipt' && (parsed.negative || isExactZero(text))) throw new Error(tr('回款金额须大于 0。'))
  if (kind === 'funding' && isExactZero(text)) throw new Error(tr('充值或扣减金额不能为 0。'))
  if (kind === 'adjustment' && isExactZero(text)) throw new Error(tr('调账金额不能为 0。'))
  return text
}

export const SUPPORTED_PAYMENT_CURRENCIES = ['CNY', 'USD', 'EUR', 'GBP', 'HKD', 'SGD', 'AUD', 'CAD', 'TWD', 'IDR', 'JPY', 'KRW', 'VND']

export function isValidCreemProductId(raw) {
  const s = String(raw || '')
  if (!s.startsWith('prod_') || s.length < 6 || s.length > 160) return false
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i)
    const ok = (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || (c >= 48 && c <= 57) || c === 95 || c === 45
    if (!ok) return false
  }
  return true
}

function splitListTokens(text) {
  return String(text || '')
    .split('\n')
    .flatMap(line => line.split(','))
    .map(s => s.trim())
    .filter(Boolean)
}

export function buildPaymentChannelPayload(channel, form = {}) {
  const ch = String(channel || '').trim()
  if (ch !== 'epay' && ch !== 'stripe' && ch !== 'creem') {
    throw new Error(tr('支付渠道仅支持 epay、stripe、creem'))
  }
  const allowedRedirectOrigins = Array.isArray(form.allowedRedirectOrigins)
    ? form.allowedRedirectOrigins.map(s => String(s || '').trim()).filter(Boolean)
    : splitListTokens(form.allowedRedirectOriginsText)
  const currencies = Array.isArray(form.currencies)
    ? Array.from(new Set(form.currencies.map(s => String(s || '').trim().toUpperCase()).filter(Boolean)))
    : Array.from(new Set(splitListTokens(form.currenciesText).map(s => s.toUpperCase())))

  const payload = {
    enabled: Boolean(form.enabled),
    allowedRedirectOrigins,
    currencies,
  }
  const baseUrl = String(form.publicBaseUrl || '').trim()
  if (baseUrl) payload.publicBaseUrl = baseUrl

  const clearSet = new Set(Array.isArray(form.clearCredentials) ? form.clearCredentials.filter(Boolean) : [])
  const secretFields = ch === 'epay'
    ? ['merchantKey']
    : ch === 'creem'
      ? ['apiKey', 'webhookSecret']
      : ['secretKey', 'webhookSecret']

  for (const field of secretFields) {
    const val = String(form[field] || '')
    if (val) {
      if (clearSet.has(field)) throw new Error(tr('凭据 {0} 不能同时填写新值与勾选清除', field))
      if (!isValidSecretValue(val, 4096)) throw new Error(tr('凭据 {0} 不能包含空白或控制字符', field))
      payload[field] = val
    }
  }
  const clearCredentials = secretFields.filter(f => clearSet.has(f))
  if (clearCredentials.length) payload.clearCredentials = clearCredentials

  if (ch === 'epay') {
    payload.gatewayUrl = String(form.gatewayUrl || '').trim()
    payload.pid = String(form.pid || '').trim()
    payload.payTypes = Array.isArray(form.payTypes)
      ? Array.from(new Set(form.payTypes.map(s => String(s || '').trim()).filter(Boolean)))
      : Array.from(new Set(splitListTokens(form.payTypesText)))
  } else if (ch === 'creem') {
    payload.testMode = Boolean(form.testMode)
  }

  return payload
}

function assertOfferDecimal(raw, label, { allowZero = true, currency = 'CNY' } = {}) {
  const text = String(raw ?? '').trim()
  if (!text) throw new Error(tr('请填写{0}', label))
  const parsed = parseDecimalString(text)
  if (!parsed || parsed.negative) throw new Error(tr('{0}必须为非负十进制字符串', label))
  if (!allowZero && isExactZero(text)) throw new Error(tr('{0}必须大于 0', label))
  const maxScale = currencyMinorScale(currency)
  if (stripTrailingZeros(parsed.fracPart).length > maxScale) {
    throw new Error(maxScale === 0 ? tr('{0}在 {1} 币种下仅支持整数金额', label, currency) : tr('{0}最多支持 {1} 位小数', label, maxScale))
  }
  if (parsed.intPart.length > 12) throw new Error(tr('{0}整数位超出上限', label))
  return text
}

export function buildRechargeOfferPayload(form = {}, { isEdit = false, previousCreemProductId = '' } = {}) {
  const name = String(form.name || '').trim()
  if (!name) throw new Error(tr('请填写档位名称'))
  const currency = String(form.currency || 'CNY').trim().toUpperCase()
  if (currency.length !== 3) throw new Error(tr('币种必须为 3 位大写代码（如 CNY / USD）'))
  const mode = form.mode === 'custom' ? 'custom' : 'fixed'
  const amount = assertOfferDecimal(form.amount, mode === 'fixed' ? tr('充值本金') : tr('最低充值金额'), { allowZero: false, currency })
  const maxAmount = mode === 'fixed' ? amount : assertOfferDecimal(form.maxAmount, tr('最高充值金额'), { allowZero: false, currency })
  const bonusThreshold = mode === 'fixed'
    ? amount
    : assertOfferDecimal(form.bonusThreshold === '' || form.bonusThreshold == null ? amount : form.bonusThreshold, tr('满赠门槛'), { allowZero: false, currency })
  const bonusAmount = assertOfferDecimal(form.bonusAmount === '' || form.bonusAmount == null ? '0' : form.bonusAmount, tr('满赠金额'), { allowZero: true, currency })

  if (compareDecimalStrings(maxAmount, amount) < 0) {
    throw new Error(tr('最高金额不能低于最低金额'))
  }
  if (compareDecimalStrings(bonusThreshold, amount) < 0 || compareDecimalStrings(bonusThreshold, maxAmount) > 0) {
    throw new Error(tr('满赠门槛必须落在最低与最高金额之间'))
  }
  const sortOrder = Number.isFinite(Number(form.sortOrder)) ? Math.trunc(Number(form.sortOrder)) : 0
  const payload = {
    name,
    currency,
    mode,
    amount,
    maxAmount,
    bonusThreshold,
    bonusAmount,
    sortOrder,
    enabled: Boolean(form.enabled),
  }
  const prod = String(form.creemProductId ?? '').trim()
  if (mode === 'fixed') {
    if (prod) {
      if (!isValidCreemProductId(prod)) {
        throw new Error(tr('Creem 商品 ID 须以 prod_ 开头，长度 6–160 且仅含字母、数字、下划线或连字符'))
      }
      payload.creemProductId = prod
    } else if (isEdit && previousCreemProductId) {
      payload.creemProductId = ''
    }
  } else if (isEdit && previousCreemProductId) {
    payload.creemProductId = ''
  }
  return payload
}

export function buildReferralPolicyPayload(form = {}) {
  const mode = form.mode === 'every_recharge' ? 'every_recharge' : 'first_recharge'
  const rate = String(form.rate ?? '').trim()
  const parsedRate = parseDecimalString(rate)
  if (!parsedRate || parsedRate.negative || compareDecimalStrings(rate, '1') > 0 || stripTrailingZeros(parsedRate.fracPart).length > 12) {
    throw new Error(tr('返佣比例必须为 0 到 1 之间的十进制小数（最多 12 位小数）'))
  }
  const validateCap = (raw, unlimited, label) => {
    if (unlimited) return '-1'
    const text = String(raw ?? '').trim()
    if (text === '-1') return '-1'
    const parsed = parseDecimalString(text)
    if (!parsed || parsed.negative || stripTrailingZeros(parsed.fracPart).length > 18 || parsed.intPart.length > 24) {
      throw new Error(tr('{0}必须为非负十进制金额或勾选不限（-1）', label))
    }
    return text
  }
  return {
    enabled: Boolean(form.enabled),
    mode,
    rate,
    perOrderCap: validateCap(form.perOrderCap, Boolean(form.perOrderUnlimited), tr('单笔返佣上限')),
    lifetimeCap: validateCap(form.lifetimeCap, Boolean(form.lifetimeUnlimited), tr('累计返佣上限')),
  }
}

export function sanitizeCatalogIdSegment(raw) {
  const s = String(raw || '').trim()
  let out = ''
  let prevDash = false
  for (let i = 0; i < s.length; i++) {
    const ch = s[i]
    const c = s.charCodeAt(i)
    const allowed = (c >= 65 && c <= 90) || (c >= 97 && c <= 122) || (c >= 48 && c <= 57) || ch === '.' || ch === '_' || ch === '-'
    if (allowed) {
      out += ch
      prevDash = false
    } else if (!prevDash && out.length > 0) {
      out += '-'
      prevDash = true
    }
  }
  while (out.startsWith('-') || out.startsWith('/')) out = out.slice(1)
  while (out.endsWith('-')) out = out.slice(0, -1)
  return out.slice(0, 120) || 'model'
}

export function buildDiscoveredModelsImportDraft({
  providerId,
  selectedModels = [],
  existingModels = [],
  fallbackModelId = '',
  protocols = ['openai-chat'],
} = {}) {
  const pid = String(providerId || '').trim()
  if (!pid) throw new Error(tr('缺少目标供应商 ID'))
  if (!Array.isArray(selectedModels) || !selectedModels.length) {
    throw new Error(tr('请至少勾选一个发现的模型'))
  }
  const protoList = Array.isArray(protocols) && protocols.length ? protocols.filter(Boolean) : ['openai-chat']
  const byId = new Map()
  const byCode = new Map()
  for (const m of existingModels || []) {
    if (m?.id) byId.set(String(m.id).toLowerCase(), m.id)
    if (m?.modelCode) byCode.set(String(m.modelCode).toLowerCase(), m.id)
  }
  const usedIds = new Set()
  const pidSeg = sanitizeCatalogIdSegment(pid)
  return selectedModels.map(raw => {
    const upstreamId = String(typeof raw === 'string' ? raw : raw?.id || '').trim()
    const lower = upstreamId.toLowerCase()
    const matchedModelId = byId.get(lower) || byCode.get(lower) || String(fallbackModelId || upstreamId).trim()
    const baseEpId = `${pidSeg}-${sanitizeCatalogIdSegment(upstreamId)}`.slice(0, 240)
    let epId = baseEpId
    let seq = 2
    while (usedIds.has(epId)) {
      epId = `${baseEpId}-${seq++}`
    }
    usedIds.add(epId)
    return {
      kind: 'endpoint',
      id: epId,
      config: {
        providerId: pid,
        modelId: matchedModelId,
        upstreamModel: upstreamId,
        protocols: [...protoList],
        enabled: true,
      },
    }
  })
}

export function buildMultiKeyChannelImportItems({
  providerId,
  modelId,
  upstreamModel = '',
  protocols = ['openai-chat'],
  nameTemplate = '',
  startIndex = 1,
  keysText = '',
  enabled = true,
  profile = '',
} = {}) {
  const pid = String(providerId || '').trim()
  const mid = String(modelId || '').trim()
  if (!pid) throw new Error(tr('请选择目标供应商 (providerId)'))
  if (!mid) throw new Error(tr('请选择底层型号 (modelId)'))
  const protoList = Array.isArray(protocols) ? protocols.map(p => String(p || '').trim()).filter(Boolean) : []
  if (!protoList.length) throw new Error(tr('请至少选择一个开放协议'))

  const rawLines = String(keysText || '').split('\n')
  const keys = []
  for (let i = 0; i < rawLines.length; i++) {
    const cleaned = rawLines[i].replaceAll('\r', '').trim()
    if (!cleaned) continue
    if (!isValidManagedApiKey(cleaned)) {
      throw new Error(tr('第 {0} 行 API Key 格式无效（须为 1～8192 个可见 ASCII 字符且不含空格）', i + 1))
    }
    keys.push(cleaned)
  }
  if (!keys.length) throw new Error(tr('请至少粘贴 1 把上游 API Key（每行一把）'))

  const tpl = String(nameTemplate || '').trim() || `${sanitizeCatalogIdSegment(pid)}-${sanitizeCatalogIdSegment(mid)}-key-{index}`
  const baseIdx = Number.isInteger(Number(startIndex)) && Number(startIndex) >= 1 ? Number(startIndex) : 1
  const upstream = String(upstreamModel || '').trim() || mid
  const prof = String(profile || '').trim()
  const usedIds = new Set()

  return keys.map((key, offset) => {
    const num = baseIdx + offset
    const rawId = tpl.includes('{index}') ? tpl.replaceAll('{index}', String(num)) : `${tpl}-${num}`
    let id = rawId.trim()
    while (id.startsWith('/')) id = id.slice(1)
    if (!id) throw new Error(tr('第 {0} 条生成的接入点 ID 为空', offset + 1))
    if (usedIds.has(id)) throw new Error(tr('生成的接入点 ID 重复：{0}，请在命名模板中加入 {index}', id))
    usedIds.add(id)
    const config = {
      providerId: pid,
      modelId: mid,
      upstreamModel: upstream,
      protocols: [...protoList],
      enabled: Boolean(enabled),
      managedApiKey: key,
    }
    if (prof) config.profile = prof
    return { kind: 'endpoint', id, config }
  })
}

export function buildSiteSettingsPayload(form = {}, previous) {
  const siteName = String(form.siteName ?? '').trim()
  if (!siteName) throw new Error(tr('站点名称不能为空'))
  if (siteName.length > 120 || hasControlChars(siteName)) throw new Error(tr('站点名称长度不能超过 120 字符且不能含控制字符'))
  const siteSubtitle = String(form.siteSubtitle ?? '').trim()
  if (siteSubtitle.length > 240 || hasControlChars(siteSubtitle)) throw new Error(tr('站点副标题长度不能超过 240 字符且不能含控制字符'))
  const footerText = String(form.footerText ?? '').trim()
  if (footerText.length > 1000 || hasControlChars(footerText)) throw new Error(tr('页脚文案长度不能超过 1000 字符且不能含控制字符'))

  const urlFields = [
    ['logoUrl', tr('Logo 地址')],
    ['faviconUrl', tr('Favicon 地址')],
    ['termsUrl', tr('服务条款链接')],
    ['privacyUrl', tr('隐私政策链接')],
    ['supportUrl', tr('帮助支持链接')],
  ]
  const payload = { siteName, siteSubtitle, footerText }
  for (const [key, label] of urlFields) {
    const val = String(form[key] ?? '').trim()
    if (val && !isSafeSiteUrl(val)) {
      throw new Error(tr('{0}须使用 http://、https:// 或单斜杠 / 开头的站内路径', label))
    }
    payload[key] = val
  }
  if (form.guideMode) {
    const custom = form.guideMode === 'custom'
    const guide = custom ? String(form.tenantGuideUrl ?? '').trim() : ''
    if (custom && (!guide || !isSafeSiteUrl(guide))) throw new Error(tr('请填写有效的租户手册链接'))
    payload.tenantGuideUrl = guide
    payload.hideTenantGuide = form.guideMode === 'hidden'
  }
  // A help-only edit must not pin the deployment's site name or overwrite other branding.
  if (!previous) return payload
  return Object.fromEntries(Object.entries(payload).filter(([key, value]) => value !== previous[key]))
}

function isValidTurnstileHostname(raw) {
  const host = String(raw || '').trim().toLowerCase()
  if (!host || host.length > 253) return false
  const parts = host.split('.')
  for (const part of parts) {
    if (!part || part.length > 63 || part.startsWith('-') || part.endsWith('-')) return false
    for (let i = 0; i < part.length; i++) {
      const c = part.charCodeAt(i)
      const ok = (c >= 97 && c <= 122) || (c >= 48 && c <= 57) || c === 45
      if (!ok) return false
    }
  }
  return true
}

export function buildTurnstilePayload(form = {}, { secretKeyConfigured = false } = {}) {
  const enabled = Boolean(form.enabled)
  const siteKey = String(form.siteKey ?? '').trim()
  if (siteKey.length > 256) throw new Error(tr('Turnstile Site Key 长度不能超过 256 字符'))
  if (siteKey && !isValidSecretValue(siteKey, 256)) {
    throw new Error(tr('Turnstile Site Key 须为可见 ASCII 字符且不含空格'))
  }
  const secretKey = String(form.secretKey || '')
  const clearSecretKey = Boolean(form.clearSecretKey)
  if (clearSecretKey && secretKey) {
    throw new Error(tr('清除验证密钥与填写新密钥不能同时提交'))
  }
  if (secretKey && !isValidSecretValue(secretKey, 4096)) {
    throw new Error(tr('Turnstile 验证密钥不能包含空白或控制字符'))
  }
  const rawHosts = Array.isArray(form.allowedHostnames)
    ? form.allowedHostnames.map(s => String(s || '').trim()).filter(Boolean)
    : splitListTokens(form.allowedHostnamesText)
  if (rawHosts.length > 64) throw new Error(tr('Turnstile 允许主机名最多配置 64 个'))
  const allowedHostnames = []
  const seen = new Set()
  for (const h of rawHosts) {
    const low = h.toLowerCase()
    if (!isValidTurnstileHostname(low)) {
      throw new Error(tr('无效主机名「{0}」：请填写完整 ASCII 域名，勿包含协议、端口或路径', h))
    }
    if (!seen.has(low)) {
      seen.add(low)
      allowedHostnames.push(low)
    }
  }
  const willHaveSecret = clearSecretKey ? false : (Boolean(secretKey) || Boolean(secretKeyConfigured))
  if (enabled && (!siteKey || !willHaveSecret)) {
    throw new Error(tr('启用 Turnstile 前请先填写 Site Key 与验证密钥 (Secret Key)'))
  }
  const payload = {
    enabled,
    siteKey,
    protectSignup: Boolean(form.protectSignup),
    protectPasswordReset: Boolean(form.protectPasswordReset),
    protectCheckin: Boolean(form.protectCheckin),
    allowedHostnames,
  }
  if (clearSecretKey) payload.clearSecretKey = true
  else if (secretKey) payload.secretKey = secretKey
  return payload
}

export function buildCheckinPolicyPayload(form = {}) {
  const currency = String(form.currency || 'CNY').trim().toUpperCase()
  if (currency.length !== 3) throw new Error(tr('签到币种须为 3 位大写 ISO 币种代码（如 CNY / USD）'))
  for (let i = 0; i < 3; i++) {
    const c = currency.charCodeAt(i)
    if (c < 65 || c > 90) throw new Error(tr('签到币种须为 3 位大写字母'))
  }
  const minAmount = assertOfferDecimal(form.minAmount, tr('单日签到下限'), { allowZero: false, currency })
  const maxAmount = assertOfferDecimal(form.maxAmount, tr('单日签到上限'), { allowZero: false, currency })
  if (compareDecimalStrings(maxAmount, minAmount) < 0) {
    throw new Error(tr('签到赠金上限不能低于下限'))
  }
  return {
    enabled: Boolean(form.enabled),
    currency,
    minAmount,
    maxAmount,
  }
}

export function parseNativeDownloadError(status, bodyText = '', contentType = '') {
  return parseDownloadErrorMessage(status, bodyText, contentType, {
    unauthorized: () => tr('管理员会话已失效，请重新登录。'),
    forbidden: () => tr('当前账号缺少 finance 财务权限，无法导出。'),
    fallback: code => tr('下载失败 (HTTP {0})', code),
  })
}

export const PRICE_SYNC_CHANGE_META = {
  added: { get label() { return tr('新增项') }, cls: 'badge-brand' },
  increased: { get label() { return tr('涨价 ↑') }, cls: 'badge-warn' },
  decreased: { get label() { return tr('降价 ↓') }, cls: 'badge-ok' },
  mixed: { get label() { return tr('有升有降 ⇅') }, cls: 'badge-info' },
  unchanged: { get label() { return tr('无变化') }, cls: '' },
  manual_review: { get label() { return tr('需人工核查') }, cls: 'badge-danger' },
}

export function formatPriceChangeType(type) {
  return PRICE_SYNC_CHANGE_META[type] || { label: type || tr('未知'), cls: '' }
}

function assertPositiveSyncDecimal(raw, label) {
  const text = String(raw ?? '').trim()
  if (!text) return null
  const parsed = parseDecimalString(text)
  if (!parsed || parsed.negative || isExactZero(text)) {
    throw new Error(tr('{0}须为精确正数', label))
  }
  if (parsed.intPart.length > 24 || stripTrailingZeros(parsed.fracPart).length > 18) {
    throw new Error(tr('{0}最多支持 24 位整数和 18 位小数', label))
  }
  return text
}

export function buildPriceSyncPreviewPayload(form = {}) {
  const source = String(form.source || '').trim()
  if (source !== 'openrouter' && source !== 'models_dev' && source !== 'oneapi') {
    throw new Error(tr('请选择上游数据源（openrouter / models_dev / oneapi）'))
  }
  const sourceUrl = String(form.sourceUrl || '').trim()
  if (source === 'oneapi' && !sourceUrl) {
    throw new Error(tr('One-API / New API 来源必须填写完整 /api/pricing HTTPS 地址'))
  }
  const currency = String(form.currency || '').trim().toUpperCase()
  if (currency && (currency.length !== 3 || currency.split('').some(ch => ch < 'A' || ch > 'Z'))) {
    throw new Error(tr('目标币种须为 3 位大写字母（如 USD / CNY）'))
  }
  const fxRate = assertPositiveSyncDecimal(form.fxRate, tr('USD 换算汇率 (fxRate)'))
  if (currency === 'USD' && fxRate && compareDecimalStrings(fxRate, '1') !== 0) {
    throw new Error(tr('USD 到 USD 的汇率须为 1（或留空）'))
  }
  if (currency && currency !== 'USD' && !fxRate) {
    throw new Error(tr('跨币种预览 ({0}) 须明确提供每 1 USD 对应的 fxRate', currency))
  }
  const multiplier = assertPositiveSyncDecimal(form.multiplier, tr('覆盖倍率 (multiplier)'))
  const purpose = String(form.purpose || '').trim()
  if (purpose && purpose !== 'PURCHASE' && purpose !== 'SALE') {
    throw new Error(tr('用途筛选仅支持 PURCHASE 或 SALE'))
  }
  const rawTargets = Array.isArray(form.targets) ? form.targets : []
  const targets = []
  const seenCards = new Set()
  for (const t of rawTargets) {
    const modelId = String(t?.modelId || '').trim()
    const cardId = String(t?.cardId || '').trim()
    const provider = String(t?.provider || '').trim()
    if (!modelId || !cardId) throw new Error(tr('每条目标映射均须填写上游 modelId 与目标 cardId'))
    if (seenCards.has(cardId)) throw new Error(tr('目标价卡重复：{0}', cardId))
    seenCards.add(cardId)
    const entry = { modelId, cardId }
    if (provider) entry.provider = provider
    targets.push(entry)
  }
  if (targets.length > 200) throw new Error(tr('单次预览目标价卡最多 200 张'))
  const page = targets.length > 0 ? 1 : Math.max(1, Math.min(301, Math.trunc(Number(form.page) || 1)))
  const size = Math.max(1, Math.min(500, Math.trunc(Number(form.size) || 50)))

  const payload = { source, page, size }
  if (sourceUrl) payload.sourceUrl = sourceUrl
  if (currency) payload.currency = currency
  if (fxRate) payload.fxRate = fxRate
  if (multiplier) payload.multiplier = multiplier
  if (purpose) payload.purpose = purpose
  if (targets.length) payload.targets = targets
  return payload
}

export function priceSyncRowKey(row) {
  return `${row?.provider || ''}::${row?.modelId || ''}::${row?.cardId || ''}`
}

export function buildPriceSyncApplyItems(rows = [], selectedKeys = [], effectiveAtIso = null) {
  const selected = selectedKeys instanceof Set ? selectedKeys : new Set(selectedKeys || [])
  const items = []
  const seenCards = new Set()
  for (const row of rows || []) {
    if (!row?.applyItem) continue
    const key = priceSyncRowKey(row)
    if (!selected.has(key)) continue
    const base = row.applyItem
    const cardId = String(base.cardId || '').trim()
    if (!cardId) continue
    if (seenCards.has(cardId)) {
      throw new Error(tr('选中的发布项包含重复价卡：{0}', cardId))
    }
    seenCards.add(cardId)
    const item = {
      cardId,
      currency: String(base.currency || 'USD').trim().toUpperCase(),
    }
    for (const field of ['cacheHit', 'cacheMiss', 'output', 'cacheWrite', 'cacheWrite1h', 'multiplier']) {
      if (base[field] !== undefined && base[field] !== null && String(base[field]).trim() !== '') {
        item[field] = String(base[field])
      }
    }
    if (base.expectedVersionId) item.expectedVersionId = String(base.expectedVersionId)
    if (effectiveAtIso) item.effectiveAt = effectiveAtIso
    items.push(item)
  }
  if (!items.length) throw new Error(tr('请至少勾选 1 条含可发布 applyItem 的目标价卡'))
  if (items.length > 200) throw new Error(tr('单批最多发布 200 张价卡'))
  return items
}
