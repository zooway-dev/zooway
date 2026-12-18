import { buildDayWindow, createRelativeRange, formatDateInput, formatDateTimeLocal, zonedMidnightIso } from './format.js'

// Only navigation filters belong in the hash. Never serialize a whole row, Key or request body.
const fields = ['teamId', 'requestId', 'model', 'from', 'to', 'userId', 'keyId', 'endpointId', 'businessId', 'tab']

function filters(source) {
  const selected = {}
  for (const key of fields) {
    const raw = source[key] || (key === 'model' ? source.publicModel : '')
    if (typeof raw !== 'string') continue
    const value = raw.trim()
    if (!value || value === '—' || value.length > 256 || value.startsWith('sk-')) continue
    if (key === 'from' || key === 'to') {
      if (value[4] !== '-' || value[7] !== '-' || !Number.isFinite(Date.parse(value))) continue
    } else if (key !== 'model' && (value === '.' || value === '..' || [...value].some(c => '/\\?#&='.includes(c)))) continue
    selected[key] = value
  }
  if (!(Date.parse(selected.from) < Date.parse(selected.to))) {
    delete selected.from
    delete selected.to
  }
  return selected
}

export function routeHash(page, context = {}) {
  const query = new URLSearchParams(filters(context)).toString()
  return `#/${page}${query ? '?' + query : ''}`
}

export function readContext(hash) {
  const start = hash.indexOf('?')
  return start < 0 ? {} : filters(Object.fromEntries(new URLSearchParams(hash.slice(start + 1))))
}

export function contextRange(context, preset, timeZone) {
  const iso = date => date?.length === 10 ? zonedMidnightIso(date, timeZone) : date
  const from = iso(context?.from)
  const to = iso(context?.to)
  if (!(Date.parse(from) < Date.parse(to))) return createRelativeRange(preset, timeZone)
  return {
    mode: 'absolute', preset: '', exactFrom: from, exactTo: to,
    startLocal: formatDateTimeLocal(from, timeZone, true), endLocal: formatDateTimeLocal(to, timeZone, true),
  }
}

// An order is evidence of a payment, never of any one inference. Link to its local calendar day.
export function orderContext(order, timeZone) {
  const at = order.paidAt || order.createTime || order.createdAt
  if (!Number.isFinite(Date.parse(at))) return { teamId: order.teamId }
  const day = formatDateInput(new Date(at), timeZone)
  return { teamId: order.teamId, ...buildDayWindow(day, day, timeZone) }
}

export function alertContext(row) {
  // Recorded timeouts use their submission request ID. Ordinary delivery IDs identify notifications only.
  const timeout = row.ruleId === 'rule-batch-timeout' || row.ruleId === 'rule-media-timeout'
  const marker = ' requestId='
  const suffix = timeout ? (row.summary || '').lastIndexOf(marker) : -1
  const requestId = row.requestId || (timeout && row.delivery === 'recorded' ? row.id : '') ||
    (suffix >= 0 ? row.summary.slice(suffix + marker.length).trim() : '')
  const context = { teamId: row.teamId, model: row.publicModel || row.model, requestId, from: row.from, to: row.to }
  const at = Date.parse(row.time)
  if (Number.isFinite(at) && !(context.from && context.to)) {
    context.from = new Date(at - 3600_000).toISOString()
    context.to = new Date(at + 1000).toISOString()
  }
  return context
}
