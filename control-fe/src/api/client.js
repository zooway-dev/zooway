import { locale } from '../i18n/index.js'
import { formatDecimalMoney, resolveDemoModeEnabled } from '../utils/format.js'
import { createHttp } from './http.js'
import { createAccountsApi } from './accounts.js'
import { createCatalogApi } from './catalog.js'
import { createBillingApi } from './billing.js'
import { createObservabilityApi } from './observability.js'

export { ALL_ADMIN_SCOPES, uuid } from './http.js'

// Keep session initialization per entry module, including separate Node imports with different environments.
export const DEMO_MODE_ENABLED = typeof __DEMO_BUILD__ === 'undefined'
  ? resolveDemoModeEnabled(import.meta.env ?? (typeof process === 'undefined' ? undefined : process.env))
  : __DEMO_BUILD__
const demo = DEMO_MODE_ENABLED ? await import('./demoData.js') : null
const http = createHttp(demo)
export const { adminSession, hasPerm, hasAnyPerm, setAdminMode, setAdminTokens, refreshAdminSession, clearAdminSession, logoutAdmin } = http

/**
 * Control Admin API client.
 * Endpoints tagged [EXISTING] match Control's current HTTP API 1:1.
 * Endpoints tagged [PROPOSED] denote ideal aggregated views not yet provided by Control.
 */
export const controlApi = {
  canEditSiteNavigation: http.canEditSiteNavigation,
  saveSitePreset: http.saveSitePreset,
  requestNavigation: http.requestNavigation,
  ...createAccountsApi(http, demo),
  ...createCatalogApi(http, demo),
  ...createBillingApi(http, demo),
  ...createObservabilityApi(http, demo),
}

export function fmtTime(val, timeZone = adminSession.timeZone) {
  if (!val) return '—'
  const d = typeof val === 'number' ? new Date(val) : new Date(val)
  if (Number.isNaN(d.getTime())) return String(val)
  try {
    return new Intl.DateTimeFormat(locale.value, {
      timeZone: timeZone || undefined,
      month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
    }).format(d)
  } catch {
    return new Intl.DateTimeFormat(locale.value, {
      month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
    }).format(d)
  }
}

export function fmtMoney(val, cur = 'CNY', opts = {}) {
  return formatDecimalMoney(val, cur, opts)
}
