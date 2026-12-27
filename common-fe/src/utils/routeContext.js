import { buildDayWindow, createRelativeRange, formatDateInput, formatDateTimeLocal, zonedMidnightIso } from './format.js'

// Only navigation filters belong in the hash. Never serialize a whole row, Key or request body.
export function createRouteContext({ fields, protocols = [], hasSecret = () => false }) {
  function filters(source) {
    const selected = {}
    if (protocols.length && protocols.includes(source.protocol)) selected.protocol = source.protocol
    for (const key of fields) {
      const raw = source[key] || (key === 'model' ? source.publicModel : '')
      if (typeof raw !== 'string') continue
      const value = raw.trim()
      if (!value || value === '—' || value.length > 256 || value.startsWith('sk-') || hasSecret(value)) continue
      if (key === 'from' || key === 'to') {
        if (value[4] !== '-' || value[7] !== '-' || !Number.isFinite(Date.parse(value))) continue
      } else if (key === 'endpointId') {
        if (value.split('/').some(part => !part || part === '.' || part === '..' || part.startsWith('sk-')) ||
            [...value].some(c => '\\?#&='.includes(c))) continue
      } else if (key !== 'model' && (value === '.' || value === '..' || [...value].some(c => '/\\?#&='.includes(c)))) continue
      selected[key] = value
    }
    if (!(Date.parse(selected.from) < Date.parse(selected.to))) {
      delete selected.from
      delete selected.to
    }
    return selected
  }

  return {
    routeHash(page, context = {}) {
      const query = new URLSearchParams(filters(context)).toString()
      return `#/${page}${query ? '?' + query : ''}`
    },
    readContext(hash) {
      const start = hash.indexOf('?')
      return start < 0 ? {} : filters(Object.fromEntries(new URLSearchParams(hash.slice(start + 1))))
    },
  }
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
