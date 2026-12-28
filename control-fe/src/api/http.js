import { locale, tr } from '../i18n/index.js'
import { reactive } from 'vue'
import { navigationSnapshot, normalizePreset } from '../utils/navigation.js'
import { browserTimeZone, parseNativeDownloadError, resolveEffectiveMode, sanitizeSiteSettings } from '../utils/format.js'

const STORAGE_MODE = 'llm_control_mode'
const STORAGE_CATALOG_TOKEN = 'llm_control_catalog_token'
const STORAGE_ACCOUNTS_TOKEN = 'llm_control_accounts_token'

export const ALL_ADMIN_SCOPES = ['catalog', 'accounts', 'security', 'pricing', 'finance', 'audit', 'operations']

// Vite can drop every simulated response from live builds. Plain Node loads the client's runtime setting.
export const demoBuild = typeof __DEMO_BUILD__ === 'undefined' || __DEMO_BUILD__

export const columnHeaders = { Accept: 'application/vnd.llmgateway.control.v1+json' }

// Reject pasted credentials before constructing a URL, including exact ledger lookups.
export function checkedUuid(id, message) {
  if (typeof id !== 'string' || id.length !== 36) throw new Error(message)
  for (let i = 0; i < id.length; i++) {
    const separator = i === 8 || i === 13 || i === 18 || i === 23
    if (separator ? id[i] !== '-' : !'0123456789abcdefABCDEF'.includes(id[i])) throw new Error(message)
  }
  return id.toLowerCase()
}

export function checkedKeyId(id) {
  return checkedUuid(id, tr('请只填写 Key 的内部 UUID，勿粘贴密钥。'))
}

// Demo rows mirror SQL column names. Nested evidence keeps the supplier's original keys.
export function demoColumns(row) {
  return Object.fromEntries(Object.entries(row).map(([key, value]) => {
    const [first, ...tail] = key.split('_')
    return [first + tail.map(s => s.charAt(0).toUpperCase() + s.slice(1)).join(''), value]
  }))
}

export function demoListPage(rows, page, size) {
  return { total: rows.length, page, size, items: rows.slice((page - 1) * size, page * size).map(demoColumns) }
}

export function uuid() {
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  // UUIDv7 stores Unix milliseconds in the first six bytes, most significant first.
  const now = Date.now()
  const view = new DataView(bytes.buffer)
  view.setUint16(0, Math.floor(now / 0x100000000))
  view.setUint32(2, now)
  bytes[6] = (bytes[6] & 0x0f) | 0x70
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = Array.from(bytes, b => b.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

export function createHttp(demo) {
  const demoEnabled = demoBuild && demo !== null
  const storedControlMode = localStorage.getItem(STORAGE_MODE)
  const initialControlMode = resolveEffectiveMode(storedControlMode, demoEnabled)
  if (!demoEnabled && storedControlMode !== 'live') {
    localStorage.setItem(STORAGE_MODE, 'live')
  }

  const demoSignedIn = demoEnabled && initialControlMode === 'demo'
  const adminSession = reactive({
    mode: initialControlMode, // 'demo' | 'live'
    catalogToken: sessionStorage.getItem(STORAGE_CATALOG_TOKEN) || '',
    accountsToken: sessionStorage.getItem(STORAGE_ACCOUNTS_TOKEN) || '',
    signedIn: demoSignedIn,
    userId: demoSignedIn ? 'op-demo-root' : '',
    login: demoSignedIn ? 'ops.root' : '',
    permissions: demoSignedIn ? [...ALL_ADMIN_SCOPES] : [],
    portalPasswordConfigured: null,
    canSetPortalPassword: false,
    sitePreset: '',
    navigationDefaults: null,
    navigationPreferences: null,
    navigationSiteEditable: false,
    timeZone: browserTimeZone(),
    mqStatus: null,
    // Unconfirmed form details stay in memory. Only a pending reference can survive a reload in this tab.
    pendingWalletEntries: new Map(),
    siteSettings: sanitizeSiteSettings({}),
    demo: demoEnabled ? demo.createControlDemoState() : null,
  })

  function hasPerm(scope) {
    if (demoEnabled && adminSession.mode === 'demo') return true
    if (!scope) return true
    return Array.isArray(adminSession.permissions) && adminSession.permissions.includes(scope)
  }

  function hasAnyPerm(scopes) {
    if (demoEnabled && adminSession.mode === 'demo') return true
    if (!Array.isArray(scopes) || !scopes.length) return true
    return scopes.some(s => hasPerm(s))
  }

  function canEditSiteNavigation() {
    return hasPerm('operations') && (adminSession.mode === 'demo' || adminSession.navigationSiteEditable)
  }

  function derivePermissions(sessionObj) {
    if (!sessionObj || typeof sessionObj !== 'object') return []
    const set = new Set()
    if (Array.isArray(sessionObj.permissions)) {
      for (const p of sessionObj.permissions) if (p) set.add(String(p))
    }
    if (sessionObj.catalog === true) set.add('catalog')
    if (sessionObj.accounts === true) set.add('accounts')
    for (const s of ALL_ADMIN_SCOPES) {
      if (sessionObj[s] === true) set.add(s)
    }
    return Array.from(set)
  }

  let authRevision = 0
  let refreshRevision = 0
  let operatorSessions = []
  let personalToken = ''

  function resetPersonalSession() {
    personalToken = ''
    adminSession.portalPasswordConfigured = null
    adminSession.canSetPortalPassword = false
    adminSession.navigationDefaults = null
    adminSession.navigationPreferences = null
    adminSession.navigationSiteEditable = false
  }

  function syncPersonalSession(info, token) {
    if (!info?.userId || info.userId !== adminSession.userId) return
    personalToken = token
    adminSession.portalPasswordConfigured = typeof info.portalPasswordConfigured === 'boolean' ? info.portalPasswordConfigured : null
    adminSession.canSetPortalPassword = info.portalPasswordConfigured === false && info.canSetPortalPassword === true
    // A second operator's catalog grants may authorize pages, never an edit on this identity's behalf.
    adminSession.navigationSiteEditable = derivePermissions(info).includes('operations')
    const site = navigationSnapshot(info.navigationDefaults, 'site')
    const mine = navigationSnapshot(info.navigationPreferences, 'personal')
    if (site) adminSession.navigationDefaults = site
    if (mine) adminSession.navigationPreferences = mine
  }

  async function setAdminMode(mode) {
    if (!demoEnabled && mode !== 'live') {
      adminSession.mode = 'live'
      localStorage.setItem(STORAGE_MODE, 'live')
      return
    }
    const nextMode = resolveEffectiveMode(mode, demoEnabled)
    ++authRevision
    resetPersonalSession()
    if (nextMode !== adminSession.mode) adminSession.pendingWalletEntries = new Map()
    adminSession.mode = nextMode
    adminSession.sitePreset = nextMode === 'demo' ? normalizePreset(adminSession.demo?.sitePreset) : ''
    localStorage.setItem(STORAGE_MODE, nextMode)
    adminSession.signedIn = nextMode === 'demo'
    if (demoEnabled && nextMode === 'demo') {
      if (!adminSession.demo) adminSession.demo = demo.createControlDemoState()
      adminSession.userId = 'op-demo-root'
      adminSession.login = 'ops.root'
      adminSession.permissions = [...ALL_ADMIN_SCOPES]
      adminSession.timeZone = 'Asia/Shanghai'
      adminSession.mqStatus = adminSession.demo.mqStatus || null
    } else {
      adminSession.userId = ''
      adminSession.login = ''
      adminSession.permissions = []
      adminSession.mqStatus = null
      if (adminSession.catalogToken || adminSession.accountsToken) {
        await setAdminTokens(adminSession.catalogToken, adminSession.accountsToken)
      }
    }
  }

  function rememberTokens(catalogToken, accountsToken) {
    if ((accountsToken || catalogToken) !== tokenFor('accounts')) adminSession.pendingWalletEntries = new Map()
    adminSession.catalogToken = catalogToken
    adminSession.accountsToken = accountsToken
    if (adminSession.catalogToken) sessionStorage.setItem(STORAGE_CATALOG_TOKEN, adminSession.catalogToken)
    else sessionStorage.removeItem(STORAGE_CATALOG_TOKEN)
    if (adminSession.accountsToken) sessionStorage.setItem(STORAGE_ACCOUNTS_TOKEN, adminSession.accountsToken)
    else sessionStorage.removeItem(STORAGE_ACCOUNTS_TOKEN)
  }

  async function readAdminSessions(catalog, accounts) {
    const personal = []
    const check = async token => {
      const result = await liveRequest('/auth/session', { token })
      if (result?.userId) personal.push(token)
      return result
    }
    if (catalog && accounts && catalog !== accounts) {
      const [one, two] = await Promise.all([check(catalog), check(accounts)])
      // Match tokenFor even after revocation. Never borrow a grant from a token this request cannot use.
      const permissions = derivePermissions(two).filter(scope => scope !== 'catalog')
      if (one?.catalog === true) permissions.push('catalog')
      return { valid: one?.catalog === true && two?.accounts === true, personal, permissions,
        info: two?.userId ? two : one, token: two?.userId ? accounts : catalog }
    }
    const token = catalog || accounts
    const info = await check(token)
    const permissions = derivePermissions(info)
    return { valid: permissions.length > 0, info, permissions, personal, token }
  }

  async function setAdminTokens(catalogToken, accountsToken) {
    const revision = ++authRevision
    const catalog = String(catalogToken || '').trim()
    const accounts = String(accountsToken || '').trim()
    let result
    try {
      result = await readAdminSessions(catalog, accounts)
      if (!result.valid) throw Object.assign(new Error(tr('管理员令牌无效或无此模块权限。')), { status: 401 })
    } catch (error) {
      if (revision === authRevision) {
        adminSession.signedIn = false
        resetPersonalSession()
        adminSession.sitePreset = ''
        adminSession.permissions = []
        adminSession.userId = ''
        adminSession.login = ''
        if ([401, 403].includes(error.status)) {
          rememberTokens('', '')
          operatorSessions = []
        }
      }
      throw error
    }
    if (revision !== authRevision) return false
    const { info, permissions, personal, token } = result
    resetPersonalSession()
    rememberTokens(catalog, accounts)
    operatorSessions = personal
    adminSession.userId = info?.userId || ''
    adminSession.login = info?.login || ''
    adminSession.permissions = permissions
    syncPersonalSession(info, token)
    adminSession.sitePreset = normalizePreset(info?.sitePreset)
    if (info?.timeZone) adminSession.timeZone = info.timeZone
    adminSession.mqStatus = info?.mqStatus ?? null
    adminSession.signedIn = true
    return true
  }

  async function refreshAdminSession() {
    if (adminSession.mode !== 'live' || !adminSession.signedIn) {
      if (demoEnabled && adminSession.mode === 'demo' && adminSession.demo) adminSession.mqStatus = adminSession.demo.mqStatus || null
      return adminSession.mqStatus
    }
    if (!tokenFor('accounts')) return null
    const revision = authRevision
    const refresh = ++refreshRevision
    const { info, token, permissions } = await readAdminSessions(adminSession.catalogToken, adminSession.accountsToken)
    if (revision !== authRevision || refresh !== refreshRevision) return adminSession.mqStatus
    if (info) {
      if ((info.userId || '') !== adminSession.userId) {
        clearAdminSession()
        return null
      }
      adminSession.permissions = permissions
      syncPersonalSession(info, token)
      adminSession.sitePreset = normalizePreset(info.sitePreset)
      if (info.timeZone) adminSession.timeZone = info.timeZone
      adminSession.mqStatus = info.mqStatus ?? null
    }
    return adminSession.mqStatus
  }

  async function setPortalPassword(currentPassword, newPassword) {
    if (!adminSession.signedIn || !adminSession.userId || !personalToken || !adminSession.canSetPortalPassword)
      throw new Error(tr('当前账号无法设置门户密码，请刷新后核对。'))
    const revision = authRevision
    await liveRequest('/me/portal-password', { token: personalToken, method: 'PUT', body: { currentPassword, newPassword } })
    if (revision !== authRevision) return false
    ++refreshRevision
    adminSession.portalPasswordConfigured = true
    adminSession.canSetPortalPassword = false
    return true
  }

  async function requestNavigation(scope, body) {
    const site = scope === 'site'
    if (!adminSession.signedIn || !adminSession.userId || !personalToken || (!site && scope !== 'personal'))
      throw new Error(tr('请使用本人管理员账号登录后再保存导航。'))
    if (site && !canEditSiteNavigation())
      throw new Error(tr('需要当前账号的运维权限才能修改全局导航。'))
    const revision = authRevision
    const path = site ? '/settings/site/navigation' : '/me/navigation-preferences'
    const data = await liveRequest(path, { token: personalToken, method: body ? 'PUT' : 'GET', body })
    if (revision !== authRevision) return null
    const saved = navigationSnapshot(data, scope)
    if (!saved) throw new Error(tr('未能确认导航设置，请重新读取。'))
    ++refreshRevision
    if (site) adminSession.navigationDefaults = saved
    else adminSession.navigationPreferences = saved
    return saved
  }

  async function saveSitePreset(sitePreset) {
    if (!adminSession.signedIn || !canEditSiteNavigation()) throw new Error(tr('需要运维权限才能更改站点场景。'))
    if (sitePreset === 'solo' || sitePreset !== normalizePreset(sitePreset)) throw new Error(tr('请选择有效的站点场景。'))
    if (demoEnabled && adminSession.mode === 'demo') {
      adminSession.demo.sitePreset = adminSession.sitePreset = sitePreset
      return true
    }
    const revision = authRevision
    const saved = await liveRequest('/settings/site/preset', { token: personalToken, method: 'PUT', body: { sitePreset } })
    if (revision !== authRevision) return false
    if (saved?.sitePreset !== sitePreset) throw new Error(tr('未能确认站点场景，请刷新后核对。'))
    ++refreshRevision // Discard session reads started before this write completed.
    adminSession.sitePreset = sitePreset
    return true
  }

  function clearAdminSession() {
    ++authRevision
    resetPersonalSession()
    operatorSessions = []
    rememberTokens('', '')
    adminSession.signedIn = false
    adminSession.sitePreset = ''
    adminSession.userId = ''
    adminSession.login = ''
    adminSession.permissions = []
    adminSession.mqStatus = null
  }

  async function logoutAdmin() {
    const sessions = operatorSessions
    clearAdminSession()
    await Promise.all(sessions.map(async token => {
      try {
        await liveRequest('/auth/session', { token, method: 'DELETE' })
      } catch (error) {
        if (error.status !== 401) throw error
      }
    }))
  }

  function tokenFor(scope) {
    if (scope === 'catalog') return adminSession.catalogToken || adminSession.accountsToken
    return adminSession.accountsToken || adminSession.catalogToken
  }

  const PUBLIC_ADMIN_AUTH_PATHS = new Set([
    '/auth/login',
    '/auth/change-password',
    '/auth/identity/providers',
    '/auth/identity/oidc/start',
    '/auth/identity/oidc/callback',
    '/auth/identity/oauth2/start',
    '/auth/identity/oauth2/callback',
    '/auth/identity/ldap/login',
  ])

  async function liveRequest(path, { scope = 'accounts', token = tokenFor(scope), method = 'GET', body, headers = {}, returnMeta = false } = {}) {
    if (adminSession.mode !== 'live') throw new Error(tr('请切换至实时模式后再调用运营接口。'))
    const revision = authRevision
    const authExempt = PUBLIC_ADMIN_AUTH_PATHS.has(path)
    if (!token && !authExempt) {
      const err = new Error(tr('请先登录运营控制台或提供有效会话令牌。'))
      err.status = 401
      throw err
    }
    const reqHeaders = { ...headers, 'Accept-Language': locale.value }
    if (token) reqHeaders.Authorization = `Bearer ${token}`
    if (body !== undefined && !reqHeaders['Content-Type']) reqHeaders['Content-Type'] = 'application/json'
    const res = await fetch(`/admin/v1/api${path}`, {
      method,
      headers: reqHeaders,
      body: body === undefined ? undefined : (typeof body === 'string' ? body : JSON.stringify(body)),
      credentials: 'same-origin',
      cache: 'no-store',
    })
    const requestId = res.headers.get('X-Request-Id')
    const fail = (status, message) => {
      if (revision === authRevision && status === 401 && token && (token === adminSession.accountsToken || token === adminSession.catalogToken)) clearAdminSession()
      throw Object.assign(new Error(message), { status, httpStatus: res.status, requestId })
    }
    if (res.status !== 200) {
      const problem = await res.json().catch(() => null)
      const fallback = [502, 503, 504].includes(res.status)
        ? (demoEnabled
            ? tr('无法连接后端 Gateway（HTTP {0}）：请确认 Gateway 与 Control 已启动，或切回「本地演示模式」。', res.status)
            : tr('无法连接后端 Gateway（HTTP {0}）：请确认后端服务运行正常。', res.status))
        : tr('请求失败 (HTTP {0})', res.status)
      fail(res.status, problem?.message || fallback)
    }
    const result = await res.json().catch(() => null)
    if (!Number.isInteger(result?.code) || typeof result.message !== 'string' || !Object.hasOwn(result, 'data'))
      fail(502, tr('服务返回了无效的页面 API 响应。'))
    if (result.code !== 200) fail(result.code, result.message)
    return returnMeta ? { data: result.data, etag: res.headers.get('ETag') } : result.data
  }

  function parseDispositionFilename(disposition) {
    if (!disposition) return ''
    const marker = 'filename='
    const idx = disposition.toLowerCase().indexOf(marker)
    if (idx < 0) return ''
    let raw = disposition.slice(idx + marker.length).trim()
    const semi = raw.indexOf(';')
    if (semi >= 0) raw = raw.slice(0, semi).trim()
    if ((raw.startsWith('"') && raw.endsWith('"')) || (raw.startsWith("'") && raw.endsWith("'"))) {
      raw = raw.slice(1, -1)
    }
    return raw
  }

  async function liveDownload(path, { scope = 'audit', token = tokenFor(scope) } = {}) {
    if (adminSession.mode !== 'live') throw new Error(tr('请切换至实时模式后再调用运营接口。'))
    const reqHeaders = { 'Accept-Language': locale.value }
    if (token) reqHeaders.Authorization = `Bearer ${token}`
    const res = await fetch(`/admin/v1/api${path}`, { headers: reqHeaders, credentials: 'same-origin', cache: 'no-store' })
    const requestId = res.headers.get('X-Request-Id')
    const ct = (res.headers.get('Content-Type') || '').toLowerCase()
    if (res.status !== 200) {
      const bodyText = await res.text().catch(() => '')
      throw Object.assign(new Error(parseNativeDownloadError(res.status, bodyText, ct)), { status: res.status, httpStatus: res.status, requestId })
    }
    if (ct.includes('application/json')) {
      const cloned = res.clone()
      const payload = await cloned.json().catch(() => null)
      if (payload && Number.isInteger(payload.code) && typeof payload.message === 'string' && Object.hasOwn(payload, 'data') && payload.code !== 200) {
        throw Object.assign(new Error(payload.message), { status: payload.code, httpStatus: 200, requestId })
      }
    }
    const blob = await res.blob()
    const archiveComplete = res.headers.get('X-Archive-Complete')
    return {
      blob,
      ...(archiveComplete == null ? {} : { archiveComplete: archiveComplete === 'true' }),
      contentType: res.headers.get('Content-Type') || 'application/octet-stream',
      filename: parseDispositionFilename(res.headers.get('Content-Disposition')),
      requestId,
    }
  }

  return {
    adminSession, hasPerm, hasAnyPerm, setAdminMode, setAdminTokens, refreshAdminSession, clearAdminSession, logoutAdmin,
    liveRequest, liveDownload, canEditSiteNavigation, saveSitePreset, requestNavigation, setPortalPassword,
  }
}
