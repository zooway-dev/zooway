import { locale, tr } from '../i18n/index.js'
// Shared formatting, timezone window, decimal-string, 10s rate window, and sse_answer helpers.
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

export function isSocialOAuthPreset(kind, preset = '') {
  return kind === 'oauth2' && (preset === 'github' || preset === 'linuxdo')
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
  if (mode === 'managed') {
    const mask = entity?.credentialMask || '****'
    const ver = entity?.credentialKeyVersion ? ` (${entity.credentialKeyVersion})` : ''
    return { mode, badgeLabel: tr('托管 Key'), badgeClass: 'badge-ok', detail: `${mask}${ver}` }
  }
  if (mode === 'env') {
    return { mode, badgeLabel: tr('环境变量'), badgeClass: 'badge-brand', detail: entity?.apiKeyEnv || '—' }
  }
  if (mode === 'inherit') {
    return { mode, badgeLabel: tr('继承 Provider'), badgeClass: '', detail: tr('沿用供应商凭据') }
  }
  return { mode: 'none', badgeLabel: tr('未配置'), badgeClass: '', detail: tr('沿用默认部署配置') }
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

function isValidSecretValue(raw, maxLen = 4096) {
  const s = String(raw || '')
  if (s.length < 1 || s.length > maxLen) return false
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

export const SUPPORTED_PAYMENT_CURRENCIES = ['CNY', 'USD', 'EUR', 'GBP', 'HKD', 'SGD', 'AUD', 'CAD', 'TWD', 'IDR', 'JPY', 'KRW', 'VND']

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
  const parsed = splitDecimalString(text)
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
  const parsedRate = splitDecimalString(rate)
  if (!parsedRate || parsedRate.negative || compareDecimalStrings(rate, '1') > 0 || stripTrailingZeros(parsedRate.fracPart).length > 12) {
    throw new Error(tr('返佣比例必须为 0 到 1 之间的十进制小数（最多 12 位小数）'))
  }
  const validateCap = (raw, unlimited, label) => {
    if (unlimited) return '-1'
    const text = String(raw ?? '').trim()
    if (text === '-1') return '-1'
    const parsed = splitDecimalString(text)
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
    if (!id) throw new Error(tr('第 {0} 条生成的 Endpoint ID 为空', offset + 1))
    if (usedIds.has(id)) throw new Error(tr('生成的 Endpoint ID 重复：{0}，请在命名模板中加入 {index}', id))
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
    tenantGuideUrl: safeUrl(src.tenantGuideUrl),
    hideTenantGuide: src.hideTenantGuide === true,
  }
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
  if (status === 401) return tr('管理员会话已失效，请重新登录。')
  if (status === 403) return tr('当前账号缺少 finance 财务权限，无法导出。')
  return text || tr('下载失败 (HTTP {0})', status)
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
  const parsed = splitDecimalString(text)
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
