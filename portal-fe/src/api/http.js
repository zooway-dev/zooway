import { locale, tr } from '../i18n/index.js'
import { reactive } from 'vue'
import { browserTimeZone, parseNativeDownloadError, resolveEffectiveMode, sanitizeSiteSettings } from '../utils/format.js'

const STORAGE_MODE = 'llm_portal_mode'
const STORAGE_TOKEN = 'llm_portal_session_token'

// Vite can drop every simulated response from live builds. Plain Node loads the client's runtime setting.
export const demoBuild = typeof __DEMO_BUILD__ === 'undefined' || __DEMO_BUILD__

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

export function filterByWindow(items, fromIso, toIso, pickTime) {
  if (!fromIso && !toIso) return items
  const fromMs = fromIso ? Date.parse(fromIso) : NaN
  const toMs = toIso ? Date.parse(toIso) : NaN
  return items.filter(item => {
    const t = Date.parse(pickTime(item) || '')
    if (Number.isNaN(t)) return true
    if (!Number.isNaN(fromMs) && t < fromMs) return false
    if (!Number.isNaN(toMs) && t >= toMs) return false
    return true
  })
}

export function createHttp(demo) {
  const demoEnabled = demoBuild && demo !== null
  const storedPortalMode = localStorage.getItem(STORAGE_MODE)
  const initialPortalMode = resolveEffectiveMode(storedPortalMode, demoEnabled)
  if (!demoEnabled && storedPortalMode !== 'live') {
    localStorage.setItem(STORAGE_MODE, 'live')
  }

  const session = reactive({
    mode: initialPortalMode, // 'demo' | 'live'
    authRevision: 0,
    token: sessionStorage.getItem(STORAGE_TOKEN) || '',
    user: null,
    activeTeamId: '',
    timeZone: browserTimeZone(),
    modelApiBase: '/gateway/',
    // Until this site's public policy loads, offer only in-page help.
    siteSettings: sanitizeSiteSettings({ hideTenantGuide: true }),
    publicTurnstile: {
      enabled: false,
      siteKey: '',
      protectSignup: false,
      protectPasswordReset: false,
      protectCheckin: false,
    },
    demo: demoEnabled ? demo.createDemoState() : null,
  })

  function setMode(mode) {
    const nextMode = resolveEffectiveMode(mode, demoEnabled)
    const changed = session.mode !== nextMode
    if (changed) ++session.authRevision
    session.mode = nextMode
    localStorage.setItem(STORAGE_MODE, nextMode)
    if (demoEnabled && nextMode === 'demo') {
      if (!session.demo) session.demo = demo.createDemoState()
      session.user = session.demo.me
      session.timeZone = session.demo.me.timeZone || browserTimeZone()
      session.modelApiBase = session.demo.modelApiBase || '/gateway/'
      if (!session.user.teams.some(t => t.id === session.activeTeamId)) {
        session.activeTeamId = session.user.teams[0]?.id || ''
      }
    } else if (changed || !session.token) {
      session.timeZone = browserTimeZone()
      // Live sign-in reselects the current mode before it has a token. The public base belongs to the site.
      if (changed) session.modelApiBase = '/gateway/'
      session.user = null
      session.activeTeamId = ''
    }
  }

  function setToken(token) {
    ++session.authRevision
    session.token = token || ''
    if (token) sessionStorage.setItem(STORAGE_TOKEN, token)
    else sessionStorage.removeItem(STORAGE_TOKEN)
  }

  async function liveFetch(path, options = {}, token = session.token) {
    const headers = { ...options.headers, 'Accept-Language': locale.value }
    const revision = session.authRevision
    if (token) headers.Authorization = `Bearer ${token}`
    if (options.body && !headers['Content-Type']) headers['Content-Type'] = 'application/json'

    const res = await fetch(`/portal/v1/api${path}`, { ...options, headers, credentials: 'same-origin', cache: 'no-store' })
    const requestId = res.headers.get('X-Request-Id')
    const fail = (status, message) => {
      if (status === 401 && token && token === session.token && revision === session.authRevision) {
        setToken('')
        session.user = null
        session.activeTeamId = ''
      }
      throw Object.assign(new Error(message), { status, httpStatus: res.status, requestId })
    }
    if (res.status !== 200) {
      const problem = await res.json().catch(() => null)
      const fallback = [502, 503, 504].includes(res.status)
        ? (demoEnabled
            ? tr('无法连接后端 Gateway（HTTP {0}）：请确认 Gateway 与 Control 已启动，或切回「演示模式」。', [res.status])
            : tr('无法连接后端 Gateway（HTTP {0}）：请确认后端服务运行正常。', [res.status]))
        : `HTTP ${res.status}`
      fail(res.status, problem?.message || fallback)
    }
    const result = await res.json().catch(() => null)
    if (!Number.isInteger(result?.code) || typeof result.message !== 'string' || !Object.hasOwn(result, 'data'))
      fail(502, tr('服务返回了无效的页面 API 响应。'))
    if (result.code !== 200) fail(result.code, result.message)
    return result.data
  }

  function parseFilenameFromDisposition(disposition) {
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

  async function liveDownload(path, options = {}) {
    const headers = { ...options.headers, 'Accept-Language': locale.value }
    const token = session.token
    const revision = session.authRevision
    if (token) headers.Authorization = `Bearer ${token}`
    const res = await fetch(`/portal/v1/api${path}`, { ...options, headers, credentials: 'same-origin', cache: 'no-store' })
    const requestId = res.headers.get('X-Request-Id')
    const fail = (status, message) => {
      if (status === 401 && token && token === session.token && revision === session.authRevision) {
        setToken('')
        session.user = null
        session.activeTeamId = ''
      }
      throw Object.assign(new Error(message), { status, httpStatus: res.status, requestId })
    }
    const ct = (res.headers.get('Content-Type') || '').toLowerCase()
    if (res.status !== 200) {
      const bodyText = await res.text().catch(() => '')
      fail(res.status, parseNativeDownloadError(res.status, bodyText, ct))
    }
    if (ct.includes('application/json')) {
      const cloned = res.clone()
      const payload = await cloned.json().catch(() => null)
      if (payload && Number.isInteger(payload.code) && typeof payload.message === 'string' && Object.hasOwn(payload, 'data') && payload.code !== 200) {
        fail(payload.code, payload.message)
      }
    }
    const blob = await res.blob()
    const archiveComplete = res.headers.get('X-Archive-Complete')
    return {
      blob,
      ...(archiveComplete == null ? {} : { archiveComplete: archiveComplete === 'true' }),
      contentType: res.headers.get('Content-Type') || 'application/octet-stream',
      filename: parseFilenameFromDisposition(res.headers.get('Content-Disposition')),
      requestId,
    }
  }

  return {
    session, setMode, setToken,
    liveFetch, liveDownload,
  }
}
