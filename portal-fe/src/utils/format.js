// Shared formatting, timezone window, decimal-string, API base URL, and sse_answer helpers.
// Zero regular expressions by design: all parsing uses single-pass string scans and Intl APIs.

const operationLabels = {
  files: '文件接口', batches: '批处理', 'media-task': '异步任务', 'media-batches': '媒体批处理',
  'chat/completions': '对话', messages: '消息', responses: '响应', realtime: '实时语音',
}

export function requestOperation(row) {
  const api = row.api || row.apiPath
  const label = api && api !== '—' ? `${operationLabels[api] || '模型接口'} · ${api}` : '接口未记录'
  const path = row.requestPath
  const method = row.httpMethod
  const operation = method && path?.startsWith('/') && !path.includes('?') ? `${method} ${path}` : ''
  const model = row.publicModel?.trim()
  return {
    title: model && model !== '—' ? model : operation || label,
    detail: operation && api ? `${api} · ${operation}` : operation || label,
  }
}

export function browserTimeZone() {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || 'Asia/Shanghai'
  } catch {
    return 'Asia/Shanghai'
  }
}

function pad2(n) {
  return String(n).padStart(2, '0')
}

function zonedParts(date, timeZone) {
  const fmt = new Intl.DateTimeFormat('en-CA', {
    timeZone,
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hourCycle: 'h23',
  })
  const map = {}
  for (const part of fmt.formatToParts(date)) {
    if (part.type !== 'literal') map[part.type] = Number(part.value)
  }
  return {
    year: map.year,
    month: map.month,
    day: map.day,
    hour: map.hour === 24 ? 0 : map.hour,
    minute: map.minute,
    second: map.second,
  }
}

export function formatDateInput(date, timeZone = browserTimeZone()) {
  const p = zonedParts(date instanceof Date ? date : new Date(date), timeZone)
  return `${p.year}-${pad2(p.month)}-${pad2(p.day)}`
}

export function shiftDateString(ymd, deltaDays) {
  const parts = String(ymd || '').split('-').map(Number)
  if (parts.length !== 3 || parts.some(n => !Number.isFinite(n))) return ymd
  const ms = Date.UTC(parts[0], parts[1] - 1, parts[2] + deltaDays)
  const d = new Date(ms)
  return `${d.getUTCFullYear()}-${pad2(d.getUTCMonth() + 1)}-${pad2(d.getUTCDate())}`
}

export function daysBetweenDates(startYmd, endYmd) {
  const a = String(startYmd || '').split('-').map(Number)
  const b = String(endYmd || '').split('-').map(Number)
  if (a.length !== 3 || b.length !== 3) return 0
  const msA = Date.UTC(a[0], a[1] - 1, a[2])
  const msB = Date.UTC(b[0], b[1] - 1, b[2])
  return Math.round((msB - msA) / 86400_000) + 1
}

function formatOffset(offsetMinutes) {
  const sign = offsetMinutes >= 0 ? '+' : '-'
  const abs = Math.abs(offsetMinutes)
  return `${sign}${pad2(Math.floor(abs / 60))}:${pad2(abs % 60)}`
}

export function zonedMidnightIso(ymd, timeZone = browserTimeZone()) {
  const parts = String(ymd || '').split('-').map(Number)
  if (parts.length !== 3 || parts.some(n => !Number.isFinite(n))) return ''
  const targetUtc = Date.UTC(parts[0], parts[1] - 1, parts[2], 0, 0, 0)
  let guess = targetUtc
  for (let i = 0; i < 3; i++) {
    const zp = zonedParts(new Date(guess), timeZone)
    const observedUtc = Date.UTC(zp.year, zp.month - 1, zp.day, zp.hour, zp.minute, zp.second)
    const diff = observedUtc - targetUtc
    if (diff === 0) break
    guess -= diff
  }
  const finalParts = zonedParts(new Date(guess), timeZone)
  const actualUtc = Date.UTC(finalParts.year, finalParts.month - 1, finalParts.day, finalParts.hour, finalParts.minute, finalParts.second)
  const offsetMinutes = Math.round((actualUtc - guess) / 60000)
  return `${finalParts.year}-${pad2(finalParts.month)}-${pad2(finalParts.day)}T${pad2(finalParts.hour)}:${pad2(finalParts.minute)}:${pad2(finalParts.second)}${formatOffset(offsetMinutes)}`
}

export function buildDayWindow(startYmd, endYmdInclusive, timeZone = browserTimeZone()) {
  const from = zonedMidnightIso(startYmd, timeZone)
  const to = zonedMidnightIso(shiftDateString(endYmdInclusive, 1), timeZone)
  return { from, to, days: daysBetweenDates(startYmd, endYmdInclusive) }
}

export function defaultDayRange(days = 7, timeZone = browserTimeZone()) {
  const endDate = formatDateInput(new Date(), timeZone)
  const startDate = shiftDateString(endDate, -(Math.max(1, days) - 1))
  return { startDate, endDate }
}

export function formatDateTimeLocal(date, timeZone = browserTimeZone(), withSeconds = false) {
  const p = zonedParts(date instanceof Date ? date : new Date(date), timeZone)
  const base = `${p.year}-${pad2(p.month)}-${pad2(p.day)}T${pad2(p.hour)}:${pad2(p.minute)}`
  return withSeconds ? `${base}:${pad2(p.second)}` : base
}

export function zonedDateTimeToIso(localDateTime, timeZone = browserTimeZone()) {
  const raw = String(localDateTime || '').trim()
  if (!raw) return ''
  const sepIdx = raw.indexOf('T') >= 0 ? raw.indexOf('T') : raw.indexOf(' ')
  const datePart = sepIdx >= 0 ? raw.slice(0, sepIdx) : raw
  const timePart = sepIdx >= 0 ? raw.slice(sepIdx + 1) : '00:00:00'
  const dParts = datePart.split('-').map(Number)
  if (dParts.length !== 3 || dParts.some(n => !Number.isFinite(n))) return ''
  const tParts = timePart.split(':').map(Number)
  const hh = Number.isFinite(tParts[0]) ? tParts[0] : 0
  const mm = Number.isFinite(tParts[1]) ? tParts[1] : 0
  const ss = Number.isFinite(tParts[2]) ? tParts[2] : 0
  const targetUtc = Date.UTC(dParts[0], dParts[1] - 1, dParts[2], hh, mm, ss)
  let guess = targetUtc
  for (let i = 0; i < 3; i++) {
    const zp = zonedParts(new Date(guess), timeZone)
    const observedUtc = Date.UTC(zp.year, zp.month - 1, zp.day, zp.hour, zp.minute, zp.second)
    const diff = observedUtc - targetUtc
    if (diff === 0) break
    guess -= diff
  }
  const finalParts = zonedParts(new Date(guess), timeZone)
  const actualUtc = Date.UTC(finalParts.year, finalParts.month - 1, finalParts.day, finalParts.hour, finalParts.minute, finalParts.second)
  const offsetMinutes = Math.round((actualUtc - guess) / 60000)
  return `${finalParts.year}-${pad2(finalParts.month)}-${pad2(finalParts.day)}T${pad2(finalParts.hour)}:${pad2(finalParts.minute)}:${pad2(finalParts.second)}${formatOffset(offsetMinutes)}`
}

export function calendarPresetRange(kind, timeZone = browserTimeZone(), now = new Date()) {
  const today = formatDateInput(now, timeZone)
  if (kind === 'today') {
    const next = shiftDateString(today, 1)
    return { mode: 'absolute', preset: 'today', startLocal: `${today}T00:00`, endLocal: `${next}T00:00`, label: '今天' }
  }
  if (kind === 'yesterday') {
    const yest = shiftDateString(today, -1)
    return { mode: 'absolute', preset: 'yesterday', startLocal: `${yest}T00:00`, endLocal: `${today}T00:00`, label: '昨天' }
  }
  if (kind === 'day_before_to_yesterday') {
    const dayBefore = shiftDateString(today, -2)
    return { mode: 'absolute', preset: 'day_before_to_yesterday', startLocal: `${dayBefore}T00:00`, endLocal: `${today}T00:00`, label: '前天至昨天' }
  }
  if (kind === 'month') {
    const parts = today.split('-')
    const first = `${parts[0]}-${parts[1]}-01`
    return { mode: 'relative', preset: 'month', startLocal: `${first}T00:00`, endLocal: formatDateTimeLocal(now, timeZone), label: '本月' }
  }
  return null
}

const RELATIVE_MS = {
  '15m': 15 * 60_000,
  '30m': 30 * 60_000,
  '1h': 3600_000,
  '6h': 6 * 3600_000,
  '24h': 24 * 3600_000,
  '3d': 3 * 86400_000,
  '7d': 7 * 86400_000,
  '30d': 30 * 86400_000,
  '72h': 72 * 3600_000,
  '90d': 90 * 86400_000,
}

export const PRESET_LABELS = {
  '15m': '近 15 分钟',
  '30m': '近 30 分钟',
  '1h': '近 1 小时',
  '6h': '近 6 小时',
  '24h': '近 24 小时',
  '72h': '近 72 小时',
  '3d': '近 3 天',
  '7d': '近 7 天',
  '30d': '近 30 天',
  '90d': '近 90 天',
  month: '本月',
  today: '今天',
  yesterday: '昨天',
  day_before_to_yesterday: '前天至昨天',
}

export function createRelativeRange(preset = '24h', timeZone = browserTimeZone(), now = new Date()) {
  if (preset === 'today' || preset === 'yesterday' || preset === 'day_before_to_yesterday') {
    return calendarPresetRange(preset, timeZone, now)
  }
  const endMs = now.getTime()
  let startMs = endMs - (RELATIVE_MS[preset] || 86400_000)
  if (preset === 'month') {
    const today = formatDateInput(now, timeZone)
    const parts = today.split('-')
    const monthStartIso = zonedMidnightIso(`${parts[0]}-${parts[1]}-01`, timeZone)
    const parsed = Date.parse(monthStartIso)
    if (Number.isFinite(parsed)) startMs = parsed
  }
  return {
    mode: 'relative',
    preset,
    startLocal: formatDateTimeLocal(new Date(startMs), timeZone),
    endLocal: formatDateTimeLocal(new Date(endMs), timeZone),
    label: PRESET_LABELS[preset] || preset,
  }
}

export function resolveTimeRange(selection, { timeZone = browserTimeZone(), alignSeconds = 0, now = new Date() } = {}) {
  const sel = selection || createRelativeRange('24h', timeZone, now)
  let fromIso = ''
  let toIso = ''
  let fromMs = 0
  let toMs = 0

  if (sel.mode === 'absolute' && sel.startLocal && sel.endLocal) {
    // A linked range may carry milliseconds or an explicit UTC offset. Editing the picker creates a fresh selection.
    fromIso = sel.exactFrom || zonedDateTimeToIso(sel.startLocal, timeZone)
    toIso = sel.exactTo || zonedDateTimeToIso(sel.endLocal, timeZone)
    fromMs = Date.parse(fromIso)
    toMs = Date.parse(toIso)
  } else {
    const preset = sel.preset || '24h'
    toMs = now.getTime()
    if (preset === 'month') {
      const today = formatDateInput(now, timeZone)
      const parts = today.split('-')
      fromIso = zonedMidnightIso(`${parts[0]}-${parts[1]}-01`, timeZone)
      fromMs = Date.parse(fromIso)
    } else {
      fromMs = toMs - (RELATIVE_MS[preset] || 86400_000)
      fromIso = new Date(fromMs).toISOString()
    }
    toIso = new Date(toMs).toISOString()
  }

  if (alignSeconds > 0 && Number.isFinite(fromMs) && Number.isFinite(toMs)) {
    const step = alignSeconds * 1000
    fromMs = Math.floor(fromMs / step) * step
    toMs = Math.floor(toMs / step) * step
    if (toMs <= fromMs) toMs = fromMs + step
    fromIso = new Date(fromMs).toISOString()
    toIso = new Date(toMs).toISOString()
  }

  const durationMs = Math.max(0, (toMs || 0) - (fromMs || 0))
  const shortFmt = (s) => String(s || '').replace('T', ' ')
  const label = sel.mode === 'absolute'
    ? (sel.preset && PRESET_LABELS[sel.preset]
      ? `${PRESET_LABELS[sel.preset]} (${shortFmt(sel.startLocal).slice(5)} ~ ${shortFmt(sel.endLocal).slice(5)})`
      : `${shortFmt(sel.startLocal)} ~ ${shortFmt(sel.endLocal)}`)
    : (PRESET_LABELS[sel.preset] || sel.label || sel.preset || '近 24 小时')

  return {
    mode: sel.mode || 'relative',
    preset: sel.preset || '',
    from: fromIso,
    to: toIso,
    fromMs,
    toMs,
    durationMs,
    days: durationMs / 86400_000,
    hours: durationMs / 3600_000,
    label,
  }
}

export function shiftTimeRange(selection, direction = -1, { timeZone = browserTimeZone(), now = new Date() } = {}) {
  const cur = resolveTimeRange(selection, { timeZone, now })
  const span = Math.max(60_000, cur.durationMs || 86400_000)
  let nextFrom = cur.fromMs + direction * span
  let nextTo = cur.toMs + direction * span
  const nowMs = now.getTime()
  if (direction > 0 && nextTo > nowMs) {
    nextTo = nowMs
    nextFrom = Math.max(0, nextTo - span)
  }
  return {
    mode: 'absolute',
    preset: '',
    startLocal: formatDateTimeLocal(new Date(nextFrom), timeZone),
    endLocal: formatDateTimeLocal(new Date(nextTo), timeZone),
    label: '',
  }
}

export function currencySymbol(currency = 'CNY') {
  if (currency === 'CNY') return '¥'
  if (currency === 'USD') return '$'
  return currency ? `${currency} ` : ''
}

export function isUnknownSentinel(val) {
  if (val === null || val === undefined || val === '') return true
  const s = String(val).trim()
  return s === '-1' || s === '-1.0' || s === '-1.00'
}

export function isExactZero(val) {
  if (val === null || val === undefined || val === '') return false
  const s = String(val).trim()
  if (!s) return false
  let i = s[0] === '-' || s[0] === '+' ? 1 : 0
  let sawDigit = false
  let sawDot = false
  for (; i < s.length; i++) {
    const ch = s[i]
    if (ch === '0') { sawDigit = true; continue }
    if (ch === '.' && !sawDot) { sawDot = true; continue }
    return false
  }
  return sawDigit
}

export function isEpochDate(val) {
  if (!val) return true
  const s = String(val).trim()
  return s === '1970-01-01' || s.startsWith('1970-01-01T00:00:00')
}

function addGroupCommas(intDigits) {
  if (intDigits.length <= 3) return intDigits
  const out = []
  let count = 0
  for (let i = intDigits.length - 1; i >= 0; i--) {
    if (count > 0 && count % 3 === 0) out.push(',')
    out.push(intDigits[i])
    count++
  }
  return out.reverse().join('')
}

function splitDecimalString(raw) {
  const s = String(raw).trim()
  if (!s) return null
  const negative = s.startsWith('-')
  const body = (negative || s.startsWith('+')) ? s.slice(1) : s
  if (!body) return null
  const dotIdx = body.indexOf('.')
  const intPart = dotIdx >= 0 ? (body.slice(0, dotIdx) || '0') : body
  const fracPart = dotIdx >= 0 ? body.slice(dotIdx + 1) : ''
  for (let i = 0; i < intPart.length; i++) {
    const c = intPart.charCodeAt(i)
    if (c < 48 || c > 57) return null
  }
  for (let i = 0; i < fracPart.length; i++) {
    const c = fracPart.charCodeAt(i)
    if (c < 48 || c > 57) return null
  }
  let cleanInt = intPart
  while (cleanInt.length > 1 && cleanInt[0] === '0') cleanInt = cleanInt.slice(1)
  return { negative, intPart: cleanInt, fracPart }
}

function roundFracString(intPart, fracPart, maxFrac) {
  if (fracPart.length <= maxFrac) return { intPart, fracPart }
  const roundUp = fracPart.charCodeAt(maxFrac) >= 53
  const kept = fracPart.slice(0, maxFrac).split('')
  let carry = roundUp ? 1 : 0
  for (let i = kept.length - 1; i >= 0 && carry; i--) {
    const next = (kept[i].charCodeAt(0) - 48) + carry
    if (next >= 10) { kept[i] = '0'; carry = 1 } else { kept[i] = String(next); carry = 0 }
  }
  let finalInt = intPart
  if (carry) {
    const digits = intPart.split('')
    for (let i = digits.length - 1; i >= 0 && carry; i--) {
      const next = (digits[i].charCodeAt(0) - 48) + carry
      if (next >= 10) { digits[i] = '0'; carry = 1 } else { digits[i] = String(next); carry = 0 }
    }
    if (carry) digits.unshift('1')
    finalInt = digits.join('')
  }
  return { intPart: finalInt, fracPart: kept.join('') }
}

export function emptyModelReason(team) {
  if (!team || team.models?.length) return ''
  return team.personal
    ? '个人团队尚无可用模型。充值不会开通模型，请联系站点管理员确认模型授权和上架状态。'
    : '当前团队尚无可用模型，请切换团队或联系管理员确认授权。'
}

export function formatExactDecimal(val, currency = '') {
  if (val === null || val === undefined || val === '') return '—'
  const parsed = splitDecimalString(val)
  const sym = currency ? currencySymbol(currency) : ''
  if (!parsed) return `${sym}${val}`
  const sign = parsed.negative && !isExactZero(val) ? '-' : ''
  const frac = parsed.fracPart ? `.${parsed.fracPart}` : ''
  return `${sign}${sym}${addGroupCommas(parsed.intPart)}${frac}`
}

export function formatDecimalMoney(val, currency = 'CNY', { minFrac = 2, maxFrac = Infinity, unknown = '—', sentinelUnknown = false } = {}) {
  if (val === null || val === undefined || val === '') return unknown
  if (sentinelUnknown && isUnknownSentinel(val)) return unknown
  const parsed = splitDecimalString(val)
  const sym = currencySymbol(currency)
  if (!parsed) return `${sym}${val}`
  const rounded = roundFracString(parsed.intPart, parsed.fracPart, maxFrac)
  let frac = rounded.fracPart
  while (frac.length > minFrac && frac.endsWith('0')) frac = frac.slice(0, -1)
  while (frac.length < minFrac) frac += '0'
  const zeroAfterRound = rounded.intPart === '0' && isExactZero(`0.${frac || '0'}`)
  const sign = parsed.negative && !zeroAfterRound ? '-' : ''
  return `${sign}${sym}${addGroupCommas(rounded.intPart)}${frac ? `.${frac}` : ''}`
}

// 只根据十进制原文决定显示位数。调账、盈亏等允许真实负值的字段要保留 -1。
function displayMoney(val, currency, summary, sentinelUnknown) {
  const parts = parseDecimalString(val)
  if (!parts) return '—'
  const { negative, intPart, fracPart } = parts
  if (sentinelUnknown && negative && intPart === '1' && !stripTrailingZeros(fracPart)) return '—'

  let maxFrac = summary ? 2 : 4
  if (intPart === '0') {
    let first = 0
    while (first < fracPart.length && fracPart[first] === '0') first++
    if (first === fracPart.length) return formatDecimalMoney('0', currency)
    if (summary && first >= 2) {
      const cent = currencySymbol(currency) + '0.01'
      return negative ? '> -' + cent : '< ' + cent
    }
    // 小于万分之一的单笔金额从首个非零位起保留两位有效数字，进位交给同一套字符串舍入。
    if (!summary && first >= 4) maxFrac = first + 2
  }
  return formatDecimalMoney(val, currency, { maxFrac })
}

export function formatSummaryMoney(val, currency = 'CNY', { sentinelUnknown = true } = {}) {
  return displayMoney(val, currency, true, sentinelUnknown)
}

export function formatChargeMoney(val, currency = 'CNY', { sentinelUnknown = true } = {}) {
  return displayMoney(val, currency, false, sentinelUnknown)
}

// 仅将已完成钱包结算的本次原始扣款称为实扣。后付应收与待核报价都不是收款凭证。
export function requestChargeLabel(charge, fallbackCurrency = 'CNY', format = formatChargeMoney) {
  if (charge?.ready !== true) return '费用待同步'
  const { saleStatus, saleAmount, holdAmount, holdState, holdWalletBacked } = charge
  const currency = charge.saleCurrency || fallbackCurrency
  const holdCurrency = charge.holdCurrency || currency
  const hasHold = holdWalletBacked === true && compareDecimalStrings(holdAmount, '0') >= 0
  const hold = hasHold ? format(holdAmount, holdCurrency) : ''
  const pending = saleStatus === 'awaiting_outcome' || saleStatus === 'awaiting_usage'
  if (holdState === 'review') return hold ? `待核 · 临时冻结 ${hold}` : '费用待核'
  if (holdState === 'held') return hold ? `临时冻结 ${hold} · 待结算` : '费用待结算'
  if (holdState === 'released') {
    const released = hold ? `已释放 ${hold}` : '已释放'
    return saleStatus === 'not_billable' ? `${released} · 不计费` : `${released} · 费用待核`
  }
  if (pending) return '费用待同步'
  if (saleStatus === 'not_billable') return '不计费'
  if (saleStatus !== 'priced' || !(compareDecimalStrings(saleAmount, '0') >= 0)) return '费用待核'
  const amount = format(saleAmount, currency)
  if (holdState !== 'settled' || holdWalletBacked !== true) return `已出账 ${amount}`
  if (!hold || holdCurrency !== currency || compareDecimalStrings(holdAmount, saleAmount) <= 0) return `实扣 ${amount}`
  const released = addDecimalStrings(holdAmount, `-${saleAmount}`)
  return `实扣 ${amount} · 原冻结 ${hold} · 已释放 ${format(released, currency)}`
}

export function formatPriceRate(val, currency = 'CNY') {
  if (val === null || val === undefined || val === '' || isUnknownSentinel(val)) return '未配置'
  if (isExactZero(val)) return '免费'
  return formatExactDecimal(val, currency)
}

export function isHigherPrecision(val, displayMaxFrac = 4) {
  const parsed = splitDecimalString(val)
  if (!parsed) return false
  let trimmed = parsed.fracPart
  while (trimmed.endsWith('0')) trimmed = trimmed.slice(0, -1)
  return trimmed.length > displayMaxFrac
}

export function formatDiscountLabel(discount) {
  if (discount === null || discount === undefined || discount === '') return ''
  const parsed = splitDecimalString(discount)
  if (!parsed || parsed.negative) return String(discount)
  const n = Number(discount)
  if (!Number.isFinite(n) || n >= 1) return ''
  const scaled = (n * 10).toFixed(2)
  let trimmed = scaled
  while (trimmed.includes('.') && (trimmed.endsWith('0') || trimmed.endsWith('.'))) {
    trimmed = trimmed.slice(0, -1)
  }
  return trimmed
}

export function formatCount(val, unknown = '未知') {
  if (val === null || val === undefined || val === '') return unknown
  const n = Number(val)
  if (!Number.isFinite(n) || n < 0) return unknown
  return n.toLocaleString('zh-CN')
}

export function formatDurationMs(val, unknown = '未知') {
  if (val === null || val === undefined || val === '') return unknown
  const n = Number(val)
  if (!Number.isFinite(n) || n < 0) return unknown
  return `${Math.round(n).toLocaleString('zh-CN')} ms`
}

export function formatPctRatio(val, unknown = '未知', digits = 2) {
  if (val === null || val === undefined || val === '') return unknown
  const n = Number(val)
  if (!Number.isFinite(n) || n < 0) return unknown
  return `${(n * 100).toFixed(digits)}%`
}

export function formatTokensCompact(val, unknown = '未知') {
  if (val === null || val === undefined || val === '') return unknown
  const n = Number(val)
  if (!Number.isFinite(n) || n < 0) return unknown
  if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(1)}M`
  if (n >= 1_000) return `${(n / 1_000).toFixed(1)}K`
  return String(Math.round(n))
}

export function formatBytes(bytes) {
  if (bytes === null || bytes === undefined || Number(bytes) < 0) return '未知'
  const n = Number(bytes)
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  if (n < 1024 ** 3) return `${(n / (1024 * 1024)).toFixed(2)} MB`
  return `${(n / (1024 ** 3)).toFixed(2)} GB`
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

function parseCandidateIndex(at) {
  const s = String(at || '')
  if (!s) return 0
  const segs = s.split('/')
  for (let i = 0; i < segs.length - 1; i++) {
    if (segs[i] === 'choices' || segs[i] === 'candidates' || segs[i] === 'output') {
      const idx = Number(segs[i + 1])
      if (Number.isInteger(idx) && idx >= 0) return idx
    }
  }
  return 0
}

export function assembleInferenceAttempts(events = []) {
  const groups = new Map()
  for (const ev of events || []) {
    const aid = ev.attemptId || 'default'
    if (!groups.has(aid)) groups.set(aid, [])
    groups.get(aid).push(ev)
  }

  const results = []
  for (const [attemptId, list] of groups.entries()) {
    const answerEvents = list
      .filter(e => e.event === 'sse_answer')
      .sort((a, b) => Number(a.payload?.partIndex ?? 0) - Number(b.payload?.partIndex ?? 0))
    const chunkEvents = list.filter(e => e.event === 'sse_chunk')

    const partMap = new Map()
    const finishReasons = {}
    let reason = null
    let interrupted = false
    let downstreamDetached = false
    let projectionIncomplete = false
    let lastIssue = null
    let unfinishedEvent = null
    let unfinishedBytes = null
    let invalidEvents = 0
    let ttftMs = null
    let usage = null
    let nativeExtra = null
    let finalSeen = false

    for (const ev of answerEvents) {
      const p = ev.payload || {}
      if (p.final) finalSeen = true
      if (p.reason) reason = p.reason
      if (p.interrupted) interrupted = true
      if (p.downstreamDetached) downstreamDetached = true
      if (p.projectionIncomplete) projectionIncomplete = true
      if (p.lastIssue) lastIssue = p.lastIssue
      if (p.unfinishedEvent) unfinishedEvent = p.unfinishedEvent
      if (p.unfinishedBytes != null) unfinishedBytes = p.unfinishedBytes
      if (p.invalidEvents) invalidEvents += Number(p.invalidEvents)
      if (p.ttftMs != null && p.ttftMs >= 0) ttftMs = p.ttftMs
      if (p.usage) usage = p.usage
      if (p.native) nativeExtra = p.native
      if (p.finishReasons && typeof p.finishReasons === 'object') {
        Object.assign(finishReasons, p.finishReasons)
      }
      for (const part of p.parts || []) {
        const type = part.type || 'text'
        const at = part.at || ''
        const key = `${type}::${at}`
        const val = part.value == null ? '' : String(part.value)
        if (!partMap.has(key)) {
          partMap.set(key, { type, at, candidate: parseCandidateIndex(at), value: val })
        } else {
          const entry = partMap.get(key)
          entry.value = part.op === 'replace' ? val : (entry.value + val)
        }
      }
    }

    const candidatesMap = new Map()
    for (const item of partMap.values()) {
      if (!candidatesMap.has(item.candidate)) candidatesMap.set(item.candidate, [])
      candidatesMap.get(item.candidate).push(item)
    }
    const candidates = Array.from(candidatesMap.entries())
      .sort((a, b) => a[0] - b[0])
      .map(([index, parts]) => ({ index, parts }))

    const chunkText = chunkEvents.map(e => e.sseDelta || '').join('')
    results.push({
      attemptId,
      mode: answerEvents.length ? 'sse_answer' : chunkEvents.length ? 'sse_chunk' : 'events',
      answerSegments: answerEvents.length,
      chunkCount: chunkEvents.length,
      candidates,
      chunkText,
      finishReasons,
      reason,
      interrupted,
      downstreamDetached,
      projectionIncomplete,
      lastIssue,
      unfinishedEvent,
      unfinishedBytes,
      invalidEvents,
      ttftMs,
      usage,
      native: nativeExtra,
      finalSeen,
      events: list,
    })
  }
  return results
}

const ARCHIVE_KIND_LABELS = {
  image_output: '生成图片',
  image_input: '输入图片',
  video_output: '生成视频',
  audio_output: '生成音频',
  audio_input: '输入音频',
  request_attachment: '请求附件',
  batch_input: '批处理输入文件',
  batch_output: '批处理结果文件',
  batch_error: '批处理错误文件',
}

export function formatArchiveKind(kind) {
  if (!kind) return '原件'
  return ARCHIVE_KIND_LABELS[kind] || kind
}

const NATIVE_METRIC_LABELS = {
  textInput: '文本输入',
  audioInput: '音频输入',
  textOutput: '文本输出',
  audioOutput: '音频输出',
  cachedTextInput: '文本缓存命中',
  cachedAudioInput: '音频缓存命中',
  videoInputImage: '视频输入图片',
  'videoOutputTokens.withVideo': '视频输出 Token（含视频输入）',
  'videoOutputTokens.withoutVideo': '视频输出 Token（无视频输入）',
  'imageInput.qima_input_1k': '千问 1K 输入图片',
  'imageInput.qima_input_2k': '千问 2K 输入图片',
  'imageOutput.qima_output_1k': '千问 1K 输出图片',
  'imageOutput.qima_output_2k': '千问 2K 输出图片',
  searchCall: '联网搜索',
  imageInput: '输入图片',
  imageOutput: '输出图片',
  videoSecond: '生成视频',
  inferenceCall: '推理调用',
  rerankSearchUnit: '重排检索',
  speechCharacter: '语音合成',
  transcriptionSecond: '音频转写',
  ark_image_2k: '2K 分辨率',
  ark_image_4k: '4K 分辨率',
  ark_video_token: '文/图生视频',
  ark_video_with_video_input: '含视频输入',
  audio_input: '音频输入',
  audio_output: '音频输出',
  image_output: '图片生成',
  image_edit: '图片编辑',
  video_second_720p: '720p 视频',
  video_second_1080p: '1080p 视频',
  video_second: '视频时长',
  audio_input_second: '语音输入',
  audio_output_second: '语音输出',
  tts_char: '语音合成字符',
}

const NATIVE_UNIT_LABELS = {
  PER_MILLION_TOKENS: '1M Token',
  PER_SEARCH_UNIT: '搜索单元',
  PER_1M_TOKENS: '1M Token',
  PER_1K_TOKENS: '1K Token',
  PER_MINUTE: '分钟',
  PER_REQUEST: '次',
  PER_CALL: '次',
  PER_CHARACTER: '字符',
  image: '张',
  IMAGE: '张',
  PER_IMAGE: '张',
  PER_SECOND: '秒',
  second: '秒',
  SECOND: '秒',
  token: 'Tokens',
  TOKEN: 'Tokens',
  char: '字符',
}

// 方舟的非默认服务档位复用同一组计费维度，未知渠道的自定义键仍按原样展示。
const serviceTiers = { flex: '弹性档', fast: '快速档', scale: '保障包' }
const tokenMetrics = { cacheHit: '缓存命中', cacheMiss: '未命中输入', output: '输出', cacheWrite: '缓存写入（5 分钟）', cacheWrite1h: '缓存写入（1 小时）' }

export function formatNativeMetric(key) {
  if (!key) return ''
  if (typeof key !== 'string') return String(key)
  if (Object.hasOwn(NATIVE_METRIC_LABELS, key)) return NATIVE_METRIC_LABELS[key]
  const dot = key.indexOf('.')
  if (dot < 1 || dot === key.length - 1) return key
  const prefix = key.slice(0, dot)
  const part = key.slice(dot + 1)
  if (prefix === 'videoSecond' || prefix === 'imageInput' || prefix === 'imageOutput') {
    return `${NATIVE_METRIC_LABELS[prefix]} ${part}`
  }
  if (Object.hasOwn(serviceTiers, prefix) && Object.hasOwn(tokenMetrics, part)) {
    return `${serviceTiers[prefix]} · ${tokenMetrics[part]}`
  }
  return key
}

export function formatNativeUnit(unit) {
  if (!unit) return ''
  return NATIVE_UNIT_LABELS[unit] || unit
}

export function formatIdentityPreset(kind, preset = '') {
  if (kind === 'ldap') return 'LDAP 域账号'
  if (kind === 'oidc') return 'OIDC 单点登录'
  if (preset === 'github') return 'GitHub 登录'
  if (preset === 'linuxdo') return 'Linux.do 登录'
  if (preset === 'feishu') return '飞书扫码'
  if (preset === 'dingtalk') return '钉钉扫码'
  if (preset === 'wecom') return '企业微信扫码'
  return kind === 'oauth2' ? 'OAuth2 登录' : (kind || '外部登录')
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

export function stripTrailingZeros(frac) {
  let end = frac.length
  while (end > 0 && frac.charCodeAt(end - 1) === 48) end--
  return frac.slice(0, end)
}

export function parseDecimalString(raw) {
  if (raw === null || raw === undefined) return null
  return splitDecimalString(raw)
}

export function compareDecimalStrings(a, b) {
  const pa = splitDecimalString(a)
  const pb = splitDecimalString(b)
  if (!pa || !pb) return NaN
  const negA = pa.negative && !isExactZero(a)
  const negB = pb.negative && !isExactZero(b)
  if (negA !== negB) return negA ? -1 : 1
  let mag = 0
  if (pa.intPart.length !== pb.intPart.length) {
    mag = pa.intPart.length < pb.intPart.length ? -1 : 1
  } else if (pa.intPart !== pb.intPart) {
    mag = pa.intPart < pb.intPart ? -1 : 1
  } else {
    const fa = stripTrailingZeros(pa.fracPart)
    const fb = stripTrailingZeros(pb.fracPart)
    const len = Math.max(fa.length, fb.length)
    for (let i = 0; i < len; i++) {
      const ca = i < fa.length ? fa.charCodeAt(i) : 48
      const cb = i < fb.length ? fb.charCodeAt(i) : 48
      if (ca !== cb) { mag = ca < cb ? -1 : 1; break }
    }
  }
  return negA ? -mag : mag
}

export function addDecimalStrings(a, b) {
  const pa = splitDecimalString(a ?? '0')
  const pb = splitDecimalString(b ?? '0')
  if (!pa || !pb) return '0'
  const scale = Math.max(pa.fracPart.length, pb.fracPart.length)
  const va = BigInt(pa.intPart + pa.fracPart.padEnd(scale, '0')) * (pa.negative ? -1n : 1n)
  const vb = BigInt(pb.intPart + pb.fracPart.padEnd(scale, '0')) * (pb.negative ? -1n : 1n)
  const sum = va + vb
  const neg = sum < 0n
  const digits = (neg ? -sum : sum).toString()
  if (scale === 0) return (neg ? '-' : '') + digits
  const padded = digits.padStart(scale + 1, '0')
  const intPart = padded.slice(0, padded.length - scale)
  const fracPart = padded.slice(padded.length - scale)
  return `${neg ? '-' : ''}${intPart}.${fracPart}`
}

const ZERO_DECIMAL_CURRENCIES = new Set(['JPY', 'KRW', 'VND'])

export function currencyMinorScale(currency = 'CNY') {
  return ZERO_DECIMAL_CURRENCIES.has(String(currency || '').toUpperCase()) ? 0 : 2
}

export function minorToDecimalString(minorRaw, currency = 'CNY') {
  if (minorRaw === null || minorRaw === undefined || minorRaw === '') return null
  if (isUnknownSentinel(minorRaw)) return null
  const s = String(minorRaw).trim()
  if (!s) return null
  const neg = s.startsWith('-')
  const body = (neg || s.startsWith('+')) ? s.slice(1) : s
  if (!body) return null
  for (let i = 0; i < body.length; i++) {
    const c = body.charCodeAt(i)
    if (c < 48 || c > 57) return null
  }
  const scale = currencyMinorScale(currency)
  let clean = body
  while (clean.length > 1 && clean[0] === '0') clean = clean.slice(1)
  if (scale === 0) return `${neg && clean !== '0' ? '-' : ''}${clean}`
  const padded = clean.padStart(scale + 1, '0')
  const intPart = padded.slice(0, padded.length - scale)
  const fracPart = padded.slice(padded.length - scale)
  const sign = neg && !isExactZero(`${intPart}.${fracPart}`) ? '-' : ''
  return `${sign}${intPart}.${fracPart}`
}

export function formatMinorCurrency(minorRaw, currency = 'CNY') {
  const dec = minorToDecimalString(minorRaw, currency)
  if (dec === null) return null
  const scale = currencyMinorScale(currency)
  return formatDecimalMoney(dec, currency, { minFrac: scale, maxFrac: scale })
}

export function validateRechargeDecimal(raw, { min = null, max = null, currency = 'CNY', maxIntDigits = 12 } = {}) {
  const text = String(raw ?? '').trim()
  if (!text) return { ok: false, error: '请输入充值金额' }
  const parsed = splitDecimalString(text)
  if (!parsed || parsed.negative || isExactZero(text)) {
    return { ok: false, error: '请输入大于 0 的有效十进制金额' }
  }
  const maxScale = currencyMinorScale(currency)
  const trimmedFrac = stripTrailingZeros(parsed.fracPart)
  if (trimmedFrac.length > maxScale) {
    return { ok: false, error: maxScale === 0 ? `${currency} 仅支持整数金额` : `${currency} 最多支持 ${maxScale} 位小数` }
  }
  if (parsed.intPart.length > maxIntDigits) {
    return { ok: false, error: '充值金额超出支持范围' }
  }
  if (min != null && compareDecimalStrings(text, min) < 0) {
    return { ok: false, error: `充值金额不能低于 ${formatDecimalMoney(min, currency)}` }
  }
  if (max != null && compareDecimalStrings(text, max) > 0) {
    return { ok: false, error: `充值金额不能高于 ${formatDecimalMoney(max, currency)}` }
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
  if (!teamId) throw new Error('请选择预付团队')
  if (!offer?.id) throw new Error('请选择充值档位')
  if (!channel) throw new Error('请选择支付渠道')
  if (channel === 'creem' && (offer.mode !== 'fixed' || !String(offer.creemProductId || '').trim())) {
    throw new Error('Creem 仅支持已绑定商品的固定充值档位')
  }
  const payload = {
    teamId,
    offerId: offer.id,
    channel,
  }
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
      throw new Error('易支付返回地址不可包含 & 分隔符')
    }
    payload.successUrl = successUrl
  }
  if (channel !== 'creem' && cancelUrl) {
    payload.cancelUrl = cancelUrl
  }
  return payload
}

const RECHARGE_CHANNEL_LABELS = {
  epay: '易支付 (EPay)',
  stripe: 'Stripe Checkout',
  creem: 'Creem',
}

export function formatRechargeChannel(channel) {
  return RECHARGE_CHANNEL_LABELS[channel] || channel || '—'
}

const RECHARGE_STATUS_LABELS = {
  pending: '待支付',
  paid: '已入账',
  failed: '支付失败',
  expired: '已过期',
}

export function formatRechargeStatus(status) {
  return RECHARGE_STATUS_LABELS[status] || status || '未知'
}

const REFERRAL_SKIP_REASON_LABELS = {
  no_matching_personal_wallet: '尚未登记同币种个人预付钱包',
  reward_cap_or_zero_rate: '已达返佣上限或比例为 0',
}

export function formatReferralSkipReason(reason) {
  const key = String(reason || '').trim()
  if (!key) return '—'
  return REFERRAL_SKIP_REASON_LABELS[key] || key
}

export function parseExternalAuthCallback(search) {
  const raw = String(search || '')
  if (!raw || raw === '?') return null
  const params = new URLSearchParams(raw.startsWith('?') ? raw.slice(1) : raw)
  const code = (params.get('code') || params.get('authCode') || '').trim()
  const state = (params.get('state') || '').trim()
  const error = (params.get('error') || '').trim()
  const errorDescription = (params.get('error_description') || params.get('errorDescription') || '').trim()
  if (error) return { ok: false, error, errorDescription, state }
  if (code && state) return { ok: true, code, state }
  return null
}

export const PORTAL_AUDIT_ACTIONS = [
  { value: 'api_key.created', label: '创建 API Key' },
  { value: 'api_key.guardrails_updated', label: '更新 Key 安全护栏' },
  { value: 'api_key.revoked', label: '吊销 API Key' },
  { value: 'api_key.policy_updated', label: '更新 Key 重试/亲和策略' },
  { value: 'api_key.conversion_updated', label: '更新 Key 协议转换开关' },
  { value: 'team.conversion_updated', label: '更新团队协议转换开关' },
  { value: 'team.pool_preferences_updated', label: '更新业务池渠道偏好' },
  { value: 'team.member_added', label: '添加团队成员' },
  { value: 'team.member_removed', label: '移出团队成员' },
  { value: 'team.member_role_updated', label: '变更团队成员角色' },
  { value: 'redemption.redeemed', label: '兑换码充值核销' },
]

const PORTAL_AUDIT_ACTION_MAP = Object.fromEntries(PORTAL_AUDIT_ACTIONS.map(a => [a.value, a.label]))

export function formatPortalAuditAction(action) {
  if (!action) return '—'
  return PORTAL_AUDIT_ACTION_MAP[action] || action
}

export function resolveDemoModeEnabled(env) {
  const raw = env?.VITE_ENABLE_DEMO_MODE
  if (raw !== undefined && raw !== null) {
    const normalized = String(raw).trim().toLowerCase()
    if (normalized === 'true' || normalized === '1') return true
    if (normalized === 'false' || normalized === '0') return false
  }
  if (env?.PROD === true) return false
  if (env?.DEV === true) return true
  if (env && env.DEV === false) return false
  return true
}

export function resolveEffectiveMode(storedMode, demoEnabled) {
  if (!demoEnabled) return 'live'
  return storedMode === 'live' ? 'live' : 'demo'
}

function hasControlChars(text) {
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i)
    if (code <= 31 || (code >= 127 && code <= 159)) return true
  }
  return false
}

export function isSafeSiteUrl(raw) {
  const value = String(raw ?? '').trim()
  if (!value) return false
  if (value.length > 2048 || value.includes('\\') || hasControlChars(value)) return false
  if (value.startsWith('/')) {
    if (value.startsWith('//')) return false
    const lower = value.toLowerCase()
    if (lower.startsWith('/%2f') || lower.startsWith('/%5c')) return false
    try {
      const parsed = new URL(value, 'https://site.local')
      if (parsed.origin !== 'https://site.local') return false
      if (parsed.pathname.startsWith('//')) return false
      return true
    } catch {
      return false
    }
  }
  try {
    const parsed = new URL(value)
    if (parsed.protocol !== 'https:' && parsed.protocol !== 'http:') return false
    if (!parsed.hostname || parsed.username || parsed.password) return false
    return true
  } catch {
    return false
  }
}

export function sanitizeSiteSettings(raw = {}) {
  const src = raw && typeof raw === 'object' ? raw : {}
  const name = String(src.siteName || '').trim()
  const safeUrl = val => {
    const s = String(val || '').trim()
    return s && isSafeSiteUrl(s) ? s : ''
  }
  return {
    siteName: name || 'Zooway',
    siteSubtitle: String(src.siteSubtitle || '').trim(),
    logoUrl: safeUrl(src.logoUrl),
    faviconUrl: safeUrl(src.faviconUrl),
    footerText: String(src.footerText || '').trim(),
    termsUrl: safeUrl(src.termsUrl),
    privacyUrl: safeUrl(src.privacyUrl),
    supportUrl: safeUrl(src.supportUrl),
  }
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
  const text = String(bodyText || '').trim()
  let parsed = null
  if (text && (String(contentType || '').toLowerCase().includes('json') || text.startsWith('{'))) {
    try { parsed = JSON.parse(text) } catch {}
  }
  if (parsed && typeof parsed.message === 'string' && parsed.message.trim()) {
    return parsed.message.trim()
  }
  if (status === 429) return '当前并发导出已满，请稍后重试。'
  if (status === 400) return text || '导出参数无效或导出行数超过 50,000 行，请缩小时间范围后重试。'
  if (status === 401) return '登录会话已失效，请重新登录。'
  if (status === 403) return '当前账号无权导出该报表。'
  return text || `导出失败 (HTTP ${status})`
}

export function triggerBlobDownload(blob, filename = 'export.csv') {
  if (typeof document === 'undefined' || typeof URL === 'undefined' || !blob) return
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename || 'export.csv'
  link.style.display = 'none'
  document.body.appendChild(link)
  link.click()
  link.remove()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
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
  if (!threshold) throw new Error('请填写低余额提醒阈值')
  const parsed = splitDecimalString(threshold)
  if (!parsed || parsed.negative) throw new Error('低余额阈值必须为非负十进制金额字符串')
  if (parsed.intPart.length > 30 || parsed.fracPart.length > 36) {
    throw new Error('阈值整数部分最多 30 位，小数部分最多 36 位')
  }
  const cooldownText = String(form.cooldownMinutes ?? '').trim()
  const cooldown = Number(cooldownText)
  if (!cooldownText || !Number.isInteger(cooldown) || cooldown < 60 || cooldown > 43200) {
    throw new Error('冷却时间须为 60 至 43,200 之间的整数（分钟）')
  }
  const recipients = Array.isArray(form.emailRecipients)
    ? form.emailRecipients.map(s => String(s || '').trim()).filter(Boolean)
    : splitEmailList(form.emailRecipientsText)
  if (recipients.length > 16) throw new Error('最多可配置 16 个预警收件邮箱')
  for (const addr of recipients) {
    if (!isValidEmailAddress(addr)) throw new Error(`邮箱格式无效：${addr}`)
  }
  const webhookUrl = String(form.webhookUrl || '').trim()
  const clearWebhook = Boolean(form.clearWebhook)
  if (clearWebhook && webhookUrl) {
    throw new Error('清除 Webhook 与填写新 Webhook URL 不能同时提交')
  }
  if (webhookUrl) {
    try {
      const parsedUrl = new URL(webhookUrl)
      if (parsedUrl.protocol !== 'https:' && parsedUrl.protocol !== 'http:') {
        throw new Error('Webhook URL 必须以 https:// 开头')
      }
    } catch {
      throw new Error('请输入有效的 Webhook 地址（生产环境须为公网 HTTPS 地址）')
    }
  }
  const enabled = Boolean(form.enabled)
  const notifyEmail = Boolean(form.notifyEmail)
  const willHaveWebhook = clearWebhook ? false : (Boolean(webhookUrl) || Boolean(webhookConfigured))
  if (enabled && !notifyEmail && !willHaveWebhook) {
    throw new Error('启用低余额预警前，请至少开启邮件通知或配置 Webhook')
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
