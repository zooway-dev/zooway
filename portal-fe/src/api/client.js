import { formatDecimalMoney, isUnknownSentinel, resolveDemoModeEnabled } from '../utils/format.js'
import { createHttp } from './http.js'
import { locale } from '../i18n/index.js'
import { createAccountsApi } from './accounts.js'
import { createCatalogApi } from './catalog.js'
import { createObservabilityApi } from './observability.js'
import { createBillingApi } from './billing.js'

export { uuid } from './http.js'

// Keep session initialization per entry module, including separate Node imports with different environments.
export const DEMO_MODE_ENABLED = typeof __DEMO_BUILD__ === 'undefined'
  ? resolveDemoModeEnabled(import.meta.env ?? (typeof process === 'undefined' ? undefined : process.env))
  : __DEMO_BUILD__
const demo = DEMO_MODE_ENABLED ? await import('./demoData.js') : null
const http = createHttp(demo)
export const { session, setMode, setToken } = http

/**
 * Portal API client.
 * Endpoints tagged [EXISTING] match Control's current HTTP API 1:1.
 * Endpoints tagged [PROPOSED] represent ideal portal contracts not yet exposed by Control;
 * in Live mode they gracefully fall back or display a clear notice.
 */
export const portalApi = {
  ...createAccountsApi(http),
  ...createCatalogApi(http),
  ...createObservabilityApi(http),
  ...createBillingApi(http),
}

export function formatMoney(val, currency = 'CNY', opts = {}) {
  return formatDecimalMoney(val, currency, opts)
}

export function formatInt(val, unknown = '—') {
  if (val == null || val === '') return unknown
  const n = Number(val)
  if (!Number.isFinite(n)) return String(val)
  if (isUnknownSentinel(val) && unknown !== '—') return unknown
  return n.toLocaleString(locale.value)
}

export function formatTime(iso, timeZone = session.timeZone) {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return String(iso)
  try {
    return new Intl.DateTimeFormat(locale.value, {
      timeZone: timeZone || undefined,
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hourCycle: 'h23',
    }).format(d)
  } catch {
    return new Intl.DateTimeFormat(locale.value, {
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hourCycle: 'h23',
    }).format(d)
  }
}
