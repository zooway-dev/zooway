import { locale, tr } from '../i18n.js'
// Shared formatting, timezone window, decimal-string, site-settings, and sse_answer helpers.
// Zero regular expressions by design: all parsing uses single-pass string scans and Intl APIs.

const operationLabels = {
  get files() { return tr('文件接口') },
  get batches() { return tr('批处理') },
  get 'media-task'() { return tr('异步任务') },
  get 'media-batches'() { return tr('媒体批处理') },
  get 'chat/completions'() { return tr('对话') },
  get messages() { return tr('消息') },
  get responses() { return tr('响应') },
  get realtime() { return tr('实时语音') },
}

export function requestOperation(row) {
  const api = row.api || row.apiPath
  const label = api && api !== '—' ? `${operationLabels[api] || tr('模型接口')} · ${api}` : tr('接口未记录')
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
    return { mode: 'absolute', preset: 'today', startLocal: `${today}T00:00`, endLocal: `${next}T00:00`, label: tr('今天') }
  }
  if (kind === 'yesterday') {
    const yest = shiftDateString(today, -1)
    return { mode: 'absolute', preset: 'yesterday', startLocal: `${yest}T00:00`, endLocal: `${today}T00:00`, label: tr('昨天') }
  }
  if (kind === 'day_before_to_yesterday') {
    const dayBefore = shiftDateString(today, -2)
    return { mode: 'absolute', preset: 'day_before_to_yesterday', startLocal: `${dayBefore}T00:00`, endLocal: `${today}T00:00`, label: tr('前天至昨天') }
  }
  if (kind === 'month') {
    const parts = today.split('-')
    const first = `${parts[0]}-${parts[1]}-01`
    return { mode: 'relative', preset: 'month', startLocal: `${first}T00:00`, endLocal: formatDateTimeLocal(now, timeZone), label: tr('本月') }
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
  get '15m'() { return tr('近 15 分钟') },
  get '30m'() { return tr('近 30 分钟') },
  get '1h'() { return tr('近 1 小时') },
  get '6h'() { return tr('近 6 小时') },
  get '24h'() { return tr('近 24 小时') },
  get '72h'() { return tr('近 72 小时') },
  get '3d'() { return tr('近 3 天') },
  get '7d'() { return tr('近 7 天') },
  get '30d'() { return tr('近 30 天') },
  get '90d'() { return tr('近 90 天') },
  get month() { return tr('本月') },
  get today() { return tr('今天') },
  get yesterday() { return tr('昨天') },
  get day_before_to_yesterday() { return tr('前天至昨天') },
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
    : (PRESET_LABELS[sel.preset] || sel.label || sel.preset || tr('近 24 小时'))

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

export function stripTrailingZeros(frac) {
  let end = frac.length
  while (end > 0 && frac.charCodeAt(end - 1) === 48) end--
  return frac.slice(0, end)
}

export function parseDecimalString(raw) {
  if (raw === null || raw === undefined) return null
  return splitDecimalString(raw)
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

export function formatPriceRate(val, currency = 'CNY') {
  if (val === null || val === undefined || val === '' || isUnknownSentinel(val)) return tr('未配置')
  if (isExactZero(val)) return tr('免费')
  return formatExactDecimal(val, currency)
}

export function isHigherPrecision(val, displayMaxFrac = 4) {
  const parsed = splitDecimalString(val)
  if (!parsed) return false
  let trimmed = parsed.fracPart
  while (trimmed.endsWith('0')) trimmed = trimmed.slice(0, -1)
  return trimmed.length > displayMaxFrac
}

export function formatCount(val, unknown = tr('未知')) {
  if (val === null || val === undefined || val === '') return unknown
  const n = Number(val)
  if (!Number.isFinite(n) || n < 0) return unknown
  return n.toLocaleString(locale.value)
}

export function formatDurationMs(val, unknown = tr('未知')) {
  if (val === null || val === undefined || val === '') return unknown
  const n = Number(val)
  if (!Number.isFinite(n) || n < 0) return unknown
  return `${Math.round(n).toLocaleString(locale.value)} ms`
}

export function formatPctRatio(val, unknown = tr('未知'), digits = 2) {
  if (val === null || val === undefined || val === '') return unknown
  const n = Number(val)
  if (!Number.isFinite(n) || n < 0) return unknown
  return `${(n * 100).toFixed(digits)}%`
}

// Spec sheets use both binary and decimal multiples. Only abbreviate exact
// multiples here. Editable quantities always use the binary unit below.
export function formatTokenLimit(value, unknown = '—') {
  if (value == null || String(value).trim() === '') return unknown
  const tokens = Number(value)
  if (!Number.isSafeInteger(tokens) || tokens < 0) return unknown
  // 128000 is divisible by both. Its spec label is 128K, not 125K.
  if (tokens > 0 && tokens % 1000 === 0) return tokens / 1000 + 'K'
  if (tokens > 0 && tokens % 1024 === 0) return tokens / 1024 + 'K'
  return String(tokens)
}

// A non-integral Token must never be rounded or treated as an empty limit.
export function parseTokenLimit(draft, kilo = false) {
  const text = String(draft ?? '').trim()
  if (!text) return ''
  if (text.length > 32 || text.startsWith('+')) return null
  const parts = parseDecimalString(text)
  if (!parts || parts.negative) return null
  const fraction = stripTrailingZeros(parts.fracPart)
  if (fraction.length > (kilo ? 10 : 0)) return null
  const scaled = BigInt(parts.intPart + fraction) * (kilo ? 1024n : 1n)
  const divisor = 10n ** BigInt(fraction.length)
  if (scaled % divisor || scaled <= 0n || scaled / divisor > Number.MAX_SAFE_INTEGER) return null
  return String(scaled / divisor)
}

export function tokenLimitDraft(tokens, kilo) {
  if (!kilo || !tokens) return String(tokens ?? '')
  // 1 / 1024 = 9765625 / 10^10. Preserve every digit even for large limits.
  const value = BigInt(tokens)
  const fraction = stripTrailingZeros(String((value % 1024n) * 9765625n).padStart(10, '0'))
  return String(value / 1024n) + (fraction ? '.' + fraction : '')
}

export function formatTokensCompact(val, unknown = tr('未知')) {
  if (val === null || val === undefined || val === '') return unknown
  const n = Number(val)
  if (!Number.isFinite(n) || n < 0) return unknown
  if (n >= 1_000_000) return `${(n / 1_000_000).toFixed(1)}M`
  if (n >= 1_000) return `${(n / 1_000).toFixed(1)}K`
  return String(Math.round(n))
}

export function formatBytes(bytes) {
  if (bytes === null || bytes === undefined || Number(bytes) < 0) return tr('未知')
  const n = Number(bytes)
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  if (n < 1024 ** 3) return `${(n / (1024 * 1024)).toFixed(2)} MB`
  return `${(n / (1024 ** 3)).toFixed(2)} GB`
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
    const outboundEvents = list.filter(e => e.event === 'send_to_provider')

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
      outboundEvents,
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

export function formatIdentityPreset(kind, preset = '') {
  if (kind === 'ldap') return tr('LDAP 域账号')
  if (kind === 'oidc') return tr('OIDC 单点登录')
  if (preset === 'github') return tr('GitHub 登录')
  if (preset === 'linuxdo') return tr('Linux.do 登录')
  if (preset === 'feishu') return tr('飞书扫码')
  if (preset === 'dingtalk') return tr('钉钉扫码')
  if (preset === 'wecom') return tr('企业微信扫码')
  return kind === 'oauth2' ? tr('OAuth2 登录') : (kind || tr('外部登录'))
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

// Static hosting has no live API. Disregard a previous data-source choice on the same origin.
export const STATIC_DEMO = typeof __STATIC_DEMO__ !== 'undefined' && __STATIC_DEMO__

export function resolveEffectiveMode(storedMode, demoEnabled) {
  if (!demoEnabled) return 'live'
  if (STATIC_DEMO) return 'demo'
  return storedMode === 'live' ? 'live' : 'demo'
}

const NATIVE_METRIC_LABELS = {
  get textInput() { return tr('文本输入') },
  get audioInput() { return tr('音频输入') },
  get textOutput() { return tr('文本输出') },
  get audioOutput() { return tr('音频输出') },
  get cachedTextInput() { return tr('文本缓存命中') },
  get cachedAudioInput() { return tr('音频缓存命中') },
  get videoInputImage() { return tr('视频输入图片') },
  get 'videoOutputTokens.withVideo'() { return tr('视频输出 Token（含视频输入）') },
  get 'videoOutputTokens.withoutVideo'() { return tr('视频输出 Token（无视频输入）') },
  get 'imageInput.qima_input_1k'() { return tr('千问 1K 输入图片') },
  get 'imageInput.qima_input_2k'() { return tr('千问 2K 输入图片') },
  get 'imageOutput.qima_output_1k'() { return tr('千问 1K 输出图片') },
  get 'imageOutput.qima_output_2k'() { return tr('千问 2K 输出图片') },
  get searchCall() { return tr('联网搜索') },
  get imageInput() { return tr('输入图片') },
  get imageOutput() { return tr('输出图片') },
  get videoSecond() { return tr('生成视频') },
  get inferenceCall() { return tr('推理调用') },
  get rerankSearchUnit() { return tr('重排检索') },
  get speechCharacter() { return tr('语音合成') },
  get transcriptionSecond() { return tr('音频转写') },
  get ark_image_2k() { return tr('2K 分辨率') },
  get ark_image_4k() { return tr('4K 分辨率') },
  get ark_video_token() { return tr('文/图生视频') },
  get ark_video_with_video_input() { return tr('含视频输入') },
  get audio_input() { return tr('音频输入') },
  get audio_output() { return tr('音频输出') },
  get image_output() { return tr('图片生成') },
  get image_edit() { return tr('图片编辑') },
  get video_second_720p() { return tr('720p 视频') },
  get video_second_1080p() { return tr('1080p 视频') },
  get video_second() { return tr('视频时长') },
  get audio_input_second() { return tr('语音输入') },
  get audio_output_second() { return tr('语音输出') },
  get tts_char() { return tr('语音合成字符') },
}

// 方舟的非默认服务档位复用同一组计费维度，未知渠道的自定义键仍按原样展示。
const serviceTiers = { get flex() { return tr('弹性档') }, get fast() { return tr('快速档') }, get scale() { return tr('保障包') } }
const tokenMetrics = {
  get cacheHit() { return tr('缓存命中') },
  get cacheMiss() { return tr('未命中输入') },
  get output() { return tr('输出') },
  get cacheWrite() { return tr('缓存写入（5 分钟）') },
  get cacheWrite1h() { return tr('缓存写入（1 小时）') },
}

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

const RECHARGE_CHANNEL_LABELS = {
  get epay() { return tr('易支付 (EPay)') },
  stripe: 'Stripe Checkout',
  creem: 'Creem',
}

export function formatRechargeChannel(channel) {
  return RECHARGE_CHANNEL_LABELS[channel] || channel || '—'
}

const RECHARGE_STATUS_LABELS = {
  get pending() { return tr('待支付') },
  get paid() { return tr('已入账') },
  get failed() { return tr('支付失败') },
  get expired() { return tr('已过期') },
}

export function formatRechargeStatus(status) {
  return RECHARGE_STATUS_LABELS[status] || status || tr('未知')
}

const REFERRAL_SKIP_REASON_LABELS = {
  get no_matching_personal_wallet() { return tr('尚未登记同币种个人预付钱包') },
  get reward_cap_or_zero_rate() { return tr('已达返佣上限或比例为 0') },
}

export function formatReferralSkipReason(reason) {
  const key = String(reason || '').trim()
  if (!key) return '—'
  return REFERRAL_SKIP_REASON_LABELS[key] || key
}

export function hasControlChars(text) {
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
  const tenantGuideUrl = safeUrl(src.tenantGuideUrl)
  return {
    siteName: name || 'Zooway',
    siteSubtitle: String(src.siteSubtitle || '').trim(),
    logoUrl: safeUrl(src.logoUrl),
    faviconUrl: safeUrl(src.faviconUrl),
    footerText: String(src.footerText || '').trim(),
    termsUrl: safeUrl(src.termsUrl),
    privacyUrl: safeUrl(src.privacyUrl),
    supportUrl: safeUrl(src.supportUrl),
    hasSupportChannels: src.hasSupportChannels === true,
    tenantGuideUrl,
    hideTenantGuide: src.hideTenantGuide === true || Boolean(src.tenantGuideUrl && !tenantGuideUrl),
  }
}

export function parseDownloadErrorMessage(status, bodyText = '', contentType = '', messages = {}) {
  const text = String(bodyText || '').trim()
  let parsed = null
  if (text && (String(contentType || '').toLowerCase().includes('json') || text.startsWith('{'))) {
    try { parsed = JSON.parse(text) } catch {}
  }
  if (parsed && typeof parsed.message === 'string' && parsed.message.trim()) {
    return parsed.message.trim()
  }
  if (status === 429) return tr('当前并发导出已满，请稍后重试。')
  if (status === 400) return text || tr('导出参数无效或导出行数超过 50,000 行，请缩小时间范围后重试。')
  if (status === 401 && messages.unauthorized) return messages.unauthorized()
  if (status === 403 && messages.forbidden) return messages.forbidden()
  return text || (messages.fallback ? messages.fallback(status) : `HTTP ${status}`)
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
