import { reactive, watch } from 'vue'
import { tr } from '../i18n/index.js'
import { loadSupportImage, supportLink } from '../../../common-fe/src/utils/supportMedia.js'
import { browserTimeZone, sanitizeSiteSettings } from '../utils/format.js'
import { keyPrefix, validKeyTag } from '../utils/modelKey.js'
import { demoBuild, filterByWindow, uuid } from './http.js'

export function createAccountsApi({ session, setToken, liveFetch }) {
  let siteRevision = 0
  let publicSettingsRevision = 0
  let modelBaseRevision = 0
  let supportRequest = null

  // Clear the in-memory cards synchronously, including pending private images, on every identity change.
  watch([() => session.mode, () => session.token, () => session.mode === 'demo' && session.user?.id], ([mode], [previous]) => {
    supportRequest?.controller.abort()
    supportRequest = null
    ++siteRevision
    session.siteSettings = sanitizeSiteSettings(mode === previous
      ? { ...session.siteSettings, hasSupportChannels: false } : { hideTenantGuide: true })
  }, { flush: 'sync' })

  async function loadCards(signal) {
    const rows = demoBuild && session.mode === 'demo'
      ? session.demo.supportChannels.filter(item => session.user || item.guestVisible)
      : await liveFetch('/settings/site/support-channels', { signal })
    if (signal.aborted) return []
    if (!rows.length) session.siteSettings.hasSupportChannels = false
    return rows.map(info => {
      const card = reactive({ info, link: supportLink(info.linkUrl), image: '', failed: false })
      if (info.imageUrl) {
        loadSupportImage(info.imageUrl, signal).then(src => {
          if (!signal.aborted) card.image = src
        }).catch(() => { card.failed = true })
      }
      return card
    })
  }

  function acceptUser(user) {
    session.user = user
    if (user?.timeZone) session.timeZone = user.timeZone
    if (!session.activeTeamId || !user.teams?.some(t => t.id === session.activeTeamId)) {
      session.activeTeamId = user.teams?.[0]?.id || ''
    }
    return user
  }

  // Publish the token and its owner together. A closed dialog or mode switch invalidates both requests.
  async function signIn(path, body) {
    const revision = ++session.authRevision
    const res = await liveFetch(path, { method: 'POST', body: JSON.stringify(body) })
    if (revision !== session.authRevision) return null
    if (!res?.sessionToken) throw new Error(tr('登录未返回会话令牌'))
    const user = await liveFetch('/account/me', {}, res.sessionToken)
    if (revision !== session.authRevision) return null
    setToken(res.sessionToken)
    return acceptUser(user)
  }

  function syncDemoProtocolConversionEffective(teamId) {
    const team = session.demo.me.teams.find(t => t.id === teamId)
    const teamAllowed = !!team?.allowProtocolConversion
    for (const key of session.demo.keys) {
      if (key.teamId === teamId) {
        key.protocolConversionEffective = teamAllowed && !!key.allowProtocolConversion
      }
    }
  }

  async function publishedItems(path) {
    const items = []
    for (let page = 1; ; page++) {
      const result = await liveFetch(`${path}?page=${page}&size=200`)
      items.push(...result.items)
      if (result.items.length === 0 || items.length >= result.total) return items
    }
  }

  return {
    // [EXISTING] POST /account/login
    async login(login, password) {
      if (demoBuild && session.mode === 'demo') {
        session.user = session.demo.me
        session.timeZone = session.demo.me.timeZone || browserTimeZone()
        session.activeTeamId = session.user.teams[0]?.id || ''
        return session.user
      }
      return signIn('/account/login', { login, password })
    },

    // [EXISTING] Enterprise Unified Login (OIDC / OAuth2 QR / LDAPS)
    async discoverIdentityProviders() {
      if (demoBuild && session.mode === 'demo') {
        // Keep the localized fields live while the sign-in dialog is open.
        return (session.demo.identityProviders || []).slice()
      }
      return liveFetch('/account/identity/providers')
    },
    async startExternalLogin(kind, providerId, redirectUri, inviteCode = '') {
      const route = kind === 'oauth2' ? '/account/identity/oauth2/start' : '/account/identity/oidc/start'
      const code = String(inviteCode || '').trim()
      const payload = { providerId, redirectUri }
      if (kind === 'oauth2' && code) payload.inviteCode = code
      if (demoBuild && session.mode === 'demo') {
        return { authorizationUrl: `${redirectUri}?code=demo-portal-code&state=demo-portal-state` }
      }
      return liveFetch(route, {
        method: 'POST',
        body: JSON.stringify(payload),
      })
    },
    async completeExternalLogin(kind, providerId, state, code) {
      const route = kind === 'oauth2' ? '/account/identity/oauth2/callback' : '/account/identity/oidc/callback'
      if (demoBuild && session.mode === 'demo') {
        session.user = session.demo.me
        session.timeZone = session.demo.me.timeZone || browserTimeZone()
        session.activeTeamId = session.user.teams[0]?.id || ''
        return session.user
      }
      return signIn(route, { providerId, state, code })
    },
    async loginLdap(providerId, username, password) {
      if (demoBuild && session.mode === 'demo') {
        session.user = session.demo.me
        session.timeZone = session.demo.me.timeZone || browserTimeZone()
        session.activeTeamId = session.user.teams[0]?.id || ''
        return session.user
      }
      return signIn('/account/identity/ldap/login', { providerId, username, password })
    },

    // [EXISTING] GET /account/teams/{teamId}/audit-logs (teamAdmin, max offset 10000)
    async listTeamAuditLogs(teamId, { from, to, userId, action, page = 1, size = 50 } = {}) {
      const offset = (Number(page) - 1) * Number(size)
      if (offset > 10000) {
        throw Object.assign(new Error(tr('翻页偏移超过 10,000 条上限，请缩小时间范围或增加筛选条件后查询。')), { status: 400 })
      }
      if (demoBuild && session.mode === 'demo') {
        const team = session.demo.me.teams.find(t => t.id === teamId)
        if (!team?.teamAdmin) {
          throw Object.assign(new Error(tr('仅团队管理员可查阅本团队的操作审计日志。')), { status: 403 })
        }
        let rows = [...(session.demo.teamAuditLogs?.[teamId] || [])]
        rows = filterByWindow(rows, from, to, r => r.createdAt)
        if (userId) rows = rows.filter(r => r.actorType === 'portal_user' && r.userId === userId)
        if (action) rows = rows.filter(r => r.action === action)
        const p = Math.max(1, Number(page) || 1)
        const s = Math.max(1, Math.min(200, Number(size) || 50))
        return {
          items: rows.slice((p - 1) * s, p * s),
          total: rows.length,
          page: p,
          size: s,
        }
      }
      const q = new URLSearchParams({ page: String(page), size: String(size) })
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      if (userId) q.set('userId', userId)
      if (action) q.set('action', action)
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/audit-logs?${q}`)
    },

    // Branding and visibility only. Channel details stay out of initial navigation and browser storage.
    async getSiteSettings() {
      const revision = ++siteRevision
      if (demoBuild && session.mode === 'demo') {
        const sanitized = sanitizeSiteSettings(session.demo?.siteSettings || {})
        sanitized.hasSupportChannels = session.demo.supportChannels.some(item => session.user || item.guestVisible)
        session.siteSettings = sanitized
        return JSON.parse(JSON.stringify(sanitized))
      }
      const data = await liveFetch('/settings/site')
      const sanitized = sanitizeSiteSettings(data || {})
      if (revision === siteRevision && session.mode === 'live') session.siteSettings = sanitized
      return sanitized
    },

    getSupportChannels() {
      if (!session.siteSettings?.hasSupportChannels) return Promise.resolve([])
      if (!supportRequest) {
        const controller = new AbortController()
        const pending = loadCards(controller.signal).catch(error => {
          if (controller.signal.aborted) return []
          supportRequest = null
          throw error
        })
        supportRequest = { controller, pending }
      }
      return supportRequest.pending
    },

    // [EXISTING] GET /settings/public (anonymous Turnstile public settings)
    async getPublicSettings() {
      const revision = ++publicSettingsRevision
      if (demoBuild && session.mode === 'demo') {
        const cfg = session.demo?.publicTurnstile || { enabled: false, siteKey: '', protectSignup: false, protectPasswordReset: false, protectCheckin: false }
        session.publicTurnstile = { ...cfg }
        return { ...cfg }
      }
      const data = await liveFetch('/settings/public')
      const cfg = {
        enabled: Boolean(data?.enabled),
        siteKey: String(data?.siteKey || ''),
        protectSignup: Boolean(data?.protectSignup),
        protectPasswordReset: Boolean(data?.protectPasswordReset),
        protectCheckin: Boolean(data?.protectCheckin),
      }
      if (revision === publicSettingsRevision && session.mode === 'live') session.publicTurnstile = cfg
      return cfg
    },

    // [EXISTING] POST /account/registration/email
    async requestRegistrationEmail(email, turnstileToken = '') {
      if (demoBuild && session.mode === 'demo') {
        session.demo._regCode = '123456'
        session.demo._regEmail = String(email || '').trim().toLowerCase()
        return { demoCode: '123456' }
      }
      const body = { email }
      if (String(turnstileToken || '').trim()) body.turnstileToken = String(turnstileToken).trim()
      return liveFetch('/account/registration/email', {
        method: 'POST',
        body: JSON.stringify(body),
      })
    },

    // [EXISTING] POST /account/password-reset/email
    async requestPasswordResetEmail(email, turnstileToken = '') {
      if (demoBuild && session.mode === 'demo') {
        session.demo._resetCode = '654321'
        session.demo._resetEmail = String(email || '').trim().toLowerCase()
        return { demoCode: '654321' }
      }
      const body = { email }
      if (String(turnstileToken || '').trim()) body.turnstileToken = String(turnstileToken).trim()
      return liveFetch('/account/password-reset/email', {
        method: 'POST',
        body: JSON.stringify(body),
      })
    },

    // [EXISTING] POST /account/password-reset/confirm
    async confirmPasswordReset({ email, code, newPassword }) {
      if (demoBuild && session.mode === 'demo') {
        if (String(code || '').trim() !== (session.demo._resetCode || '654321')) {
          throw Object.assign(new Error(tr('验证码无效（演示模式请输入 654321）')), { status: 400 })
        }
        return null
      }
      return liveFetch('/account/password-reset/confirm', {
        method: 'POST',
        body: JSON.stringify({ email, code, newPassword }),
      })
    },

    // [EXISTING] POST /account/me/contacts/email-verification
    async requestContactEmailVerification(email) {
      if (demoBuild && session.mode === 'demo') {
        session.demo._contactCode = '888888'
        session.demo._contactEmail = String(email || '').trim().toLowerCase()
        return { demoCode: '888888' }
      }
      return liveFetch('/account/me/contacts/email-verification', {
        method: 'POST',
        body: JSON.stringify({ email }),
      })
    },

    // [EXISTING] POST /account/registration/confirm
    async confirmRegistration({ email, code, password, inviteCode = '' }) {
      const trimmedInvite = String(inviteCode || '').trim()
      if (demoBuild && session.mode === 'demo') {
        if (String(code || '').trim() !== (session.demo._regCode || '123456')) {
          throw Object.assign(new Error(tr('验证码无效（演示模式请输入 123456）')), { status: 400 })
        }
        return { userId: session.demo.me.id, teamId: session.demo.me.teams[0]?.id || '', inviteCode: trimmedInvite || null }
      }
      const body = { email, code, password }
      if (trimmedInvite) body.inviteCode = trimmedInvite
      return liveFetch('/account/registration/confirm', {
        method: 'POST',
        body: JSON.stringify(body),
      })
    },

    // [EXISTING] GET /settings/model-api-base
    async getModelApiBase() {
      const revision = ++modelBaseRevision
      if (demoBuild && session.mode === 'demo') {
        session.modelApiBase = session.demo.modelApiBase || '/gateway/'
        session.modelBaseStatus = 'ready'
        return { baseUrl: session.modelApiBase }
      }
      session.modelBaseStatus = 'loading'
      try {
        const data = await liveFetch('/settings/model-api-base')
        if (revision === modelBaseRevision && session.mode === 'live') {
          if (data?.baseUrl) session.modelApiBase = data.baseUrl
          session.modelBaseStatus = data?.baseUrl ? 'ready' : 'error'
        }
        return data
      } catch (error) {
        if (revision === modelBaseRevision && session.mode === 'live') session.modelBaseStatus = 'error'
        throw error
      }
    },

    // [EXISTING] DELETE /account/session
    async logout({ revoked = false } = {}) {
      const revision = ++session.authRevision
      if (!revoked && session.mode === 'live' && session.token) {
        await liveFetch('/account/session', { method: 'DELETE' }).catch(() => {})
      }
      if (revision !== session.authRevision) return
      setToken('')
      session.user = null
      session.activeTeamId = ''
    },

    async changePassword(currentPassword, newPassword) {
      const revision = session.authRevision
      if (demoBuild && session.mode === 'demo') return true
      await liveFetch('/account/me/password', {
        method: 'PUT', body: JSON.stringify({ currentPassword, newPassword }),
      })
      return revision === session.authRevision
    },

    // [EXISTING] GET /account/me
    async fetchMe() {
      if (demoBuild && session.mode === 'demo') {
        session.user = session.demo.me
        session.timeZone = session.demo.me.timeZone || browserTimeZone()
        if (!session.user.teams.some(t => t.id === session.activeTeamId)) {
          session.activeTeamId = session.user.teams[0]?.id || ''
        }
        return session.user
      }
      if (!session.token) return null
      const revision = session.authRevision
      const user = await liveFetch('/account/me')
      if (revision !== session.authRevision) return null
      return acceptUser(user)
    },

    // [EXISTING] PUT /account/me/contacts (null/omitted preserves, "" clears, non-empty new email requires code)
    async updateContacts(email, phone, code = '') {
      const payload = {}
      if (email !== undefined) payload.email = email === null ? null : String(email).trim()
      if (phone !== undefined) payload.phone = phone === null ? null : String(phone).trim()
      if (String(code || '').trim()) payload.code = String(code).trim()
      if (demoBuild && session.mode === 'demo') {
        if (payload.email && payload.email !== (session.demo.me.email || '')) {
          if (payload.code !== (session.demo._contactCode || '888888')) {
            throw Object.assign(new Error(tr('新邮箱验证码无效（演示模式请输入 888888）')), { status: 400 })
          }
        }
        if (payload.email !== undefined && payload.email !== null) session.demo.me.email = payload.email || null
        if (payload.phone !== undefined && payload.phone !== null) session.demo.me.phone = payload.phone || null
        return
      }
      await liveFetch('/account/me/contacts', { method: 'PUT', body: JSON.stringify(payload) })
      await this.fetchMe()
    },

    // [EXISTING] PUT /account/teams/{team}/protocol-conversion
    async setTeamProtocolConversion(teamId, allowProtocolConversion) {
      if (demoBuild && session.mode === 'demo') {
        const team = session.demo.me.teams.find(t => t.id === teamId)
        if (team) team.allowProtocolConversion = !!allowProtocolConversion
        syncDemoProtocolConversionEffective(teamId)
        return
      }
      await liveFetch(`/account/teams/${encodeURIComponent(teamId)}/protocol-conversion`, {
        method: 'PUT',
        body: JSON.stringify({ allowProtocolConversion: !!allowProtocolConversion }),
      })
      await this.fetchMe()
    },

    // [EXISTING] PUT /account/keys/{key}/protocol-conversion
    async setKeyProtocolConversion(keyId, allowProtocolConversion) {
      if (demoBuild && session.mode === 'demo') {
        const key = session.demo.keys.find(k => k.id === keyId)
        if (key) {
          key.allowProtocolConversion = !!allowProtocolConversion
          syncDemoProtocolConversionEffective(key.teamId)
        }
        return
      }
      await liveFetch(`/account/keys/${encodeURIComponent(keyId)}/protocol-conversion`, {
        method: 'PUT',
        body: JSON.stringify({ allowProtocolConversion: !!allowProtocolConversion }),
      })
    },

    // [EXISTING] GET /account/teams/{team}/business-pools (teamAdmin)
    async listTeamBusinessPools(teamId) {
      if (demoBuild && session.mode === 'demo') {
        const team = session.demo.me.teams.find(t => t.id === teamId)
        if (!team?.teamAdmin) throw Object.assign(new Error(tr('仅团队管理员可查看业务池选路配置。')), { status: 403 })
        return (session.demo.businessPools?.[teamId] || []).map(p => ({
          ...p,
          members: JSON.parse(JSON.stringify(p.members || {})),
        }))
      }
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/business-pools`)
    },

    // [EXISTING] PUT /account/teams/{team}/business-pools/{id}/members (teamAdmin)
    async updateTeamBusinessPoolMembers(teamId, poolId, members) {
      if (demoBuild && session.mode === 'demo') {
        const list = session.demo.businessPools?.[teamId] || []
        const target = list.find(p => p.id === poolId)
        if (target) target.members = JSON.parse(JSON.stringify(members || {}))
        return
      }
      await liveFetch(`/account/teams/${encodeURIComponent(teamId)}/business-pools/${encodeURIComponent(poolId)}/members`, {
        method: 'PUT',
        body: JSON.stringify({ members: members || {} }),
      })
    },

    // [EXISTING] GET /account/keys
    async listKeys({ teamId, scope } = {}) {
      if (demoBuild && session.mode === 'demo') return session.demo.keys.filter(k => !teamId || k.teamId === teamId)
      const query = new URLSearchParams()
      if (teamId) query.set('teamId', teamId)
      if (scope) query.set('scope', scope)
      return liveFetch(query.size ? `/account/keys?${query}` : '/account/keys')
    },

    // [EXISTING + P0 Guardrails] POST /account/keys
    async createKey(input) {
      if (demoBuild && session.mode === 'demo') {
        const id = uuid()
        if (input.keyTag && !validKeyTag(input.keyTag)) throw new Error(tr('请检查业务标签格式'))
        const prefix = keyPrefix(input.keyTag)
        const random = btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(32))))
          .slice(0, 43).replaceAll('+', '-').replaceAll('/', '_')
        const secret = prefix + random
        const team = session.demo.me.teams.find(t => t.id === input.teamId)
        const allowConv = input.allowProtocolConversion ?? true
        session.demo.keys.unshift({
          id,
          ownerUserId: session.user?.id || '11a0bc23-5d12-4e78-8b20-001122334455',
          name: input.name,
          keyPrefix: `${prefix}${random.slice(0, 4)}••••${random.slice(-4)}`,
          teamId: input.teamId,
          retryEnabled: !!input.retryEnabled,
          affinityEnabled: !!input.affinityEnabled,
          allowProtocolConversion: allowConv,
          protocolConversionEffective: !!team?.allowProtocolConversion && allowConv,
          expiresAt: input.expiresAt || null,
          budgetPeriod: input.budgetPeriod || 'monthly',
          budgetLimit: input.budgetLimit != null && String(input.budgetLimit).trim() !== '' ? String(input.budgetLimit).trim() : '-1',
          budgetCurrency: input.budgetCurrency || 'CNY',
          budgetUsed: '0',
          allowedModels: Array.isArray(input.allowedModels) ? [...input.allowedModels] : [],
          allowedIps: Array.isArray(input.allowedIps) ? [...input.allowedIps] : [],
          rpmLimit: input.rpmLimit != null ? Number(input.rpmLimit) : -1,
          tpmLimit: input.tpmLimit != null ? Number(input.tpmLimit) : -1,
          createdAt: new Date().toISOString(),
          lastUsedAt: null,
          requests24h: 0,
        })
        return { id, apiKey: secret }
      }
      return liveFetch('/account/keys', { method: 'POST', body: JSON.stringify(input) })
    },

    // [EXISTING] PUT /account/keys/{key}/guardrails
    async updateKeyGuardrails(keyId, guardrails) {
      if (demoBuild && session.mode === 'demo') {
        const target = session.demo.keys.find(k => k.id === keyId)
        if (target) {
          if (guardrails.neverExpires) target.expiresAt = null
          else if (guardrails.expiresAt !== undefined && guardrails.expiresAt !== null) target.expiresAt = guardrails.expiresAt
          if (guardrails.budgetPeriod != null) target.budgetPeriod = guardrails.budgetPeriod
          if (guardrails.budgetCurrency != null) target.budgetCurrency = guardrails.budgetCurrency
          if (guardrails.budgetLimit !== undefined && guardrails.budgetLimit !== null) {
            target.budgetLimit = String(guardrails.budgetLimit).trim()
          }
          if (Array.isArray(guardrails.allowedModels)) target.allowedModels = [...guardrails.allowedModels]
          if (Array.isArray(guardrails.allowedIps)) target.allowedIps = [...guardrails.allowedIps]
          if (guardrails.rpmLimit !== undefined && guardrails.rpmLimit !== null) target.rpmLimit = Number(guardrails.rpmLimit)
          if (guardrails.tpmLimit !== undefined && guardrails.tpmLimit !== null) target.tpmLimit = Number(guardrails.tpmLimit)
        }
        return { supported: true }
      }
      await liveFetch(`/account/keys/${encodeURIComponent(keyId)}/guardrails`, {
        method: 'PUT', body: JSON.stringify(guardrails),
      })
      return { supported: true }
    },

    // [EXISTING] PUT /account/keys/{key}/policy
    async updateKeyPolicy(keyId, policy) {
      if (demoBuild && session.mode === 'demo') {
        const target = session.demo.keys.find(k => k.id === keyId)
        if (target) {
          target.retryEnabled = !!policy.retryEnabled
          target.affinityEnabled = !!policy.affinityEnabled
        }
        return
      }
      await liveFetch(`/account/keys/${encodeURIComponent(keyId)}/policy`, {
        method: 'PUT',
        body: JSON.stringify(policy),
      })
    },

    // [EXISTING] DELETE /account/keys/{key}
    async revokeKey(keyId) {
      if (demoBuild && session.mode === 'demo') {
        const idx = session.demo.keys.findIndex(k => k.id === keyId)
        if (idx >= 0) session.demo.keys.splice(idx, 1)
        return
      }
      await liveFetch(`/account/keys/${encodeURIComponent(keyId)}`, { method: 'DELETE' })
    },

    async listAnnouncements() {
      if (demoBuild && session.mode === 'demo') {
        return (session.demo.announcements || []).filter(a => a.active)
      }
      return (await liveFetch('/announcements/active?page=1&size=1')).items
    },

    async listInbox() {
      if (demoBuild && session.mode === 'demo') {
        return (session.demo.inboxMessages || []).slice()
      }
      return publishedItems('/account/inbox')
    },
    async unreadInboxCount() {
      if (demoBuild && session.mode === 'demo') return (session.demo.inboxMessages || []).filter(m => !m.read).length
      if (!session.token) return 0
      return (await liveFetch('/account/inbox/unread-count')).unread
    },
    async markInboxRead(id) {
      if (demoBuild && session.mode === 'demo') {
        const target = (session.demo.inboxMessages || []).find(m => m.id === id)
        if (target) target.read = true
        return { supported: true }
      }
      await liveFetch(`/account/inbox/${encodeURIComponent(id)}/read`, { method: 'POST' })
      return { supported: true }
    },
    async markAllInboxRead() {
      if (demoBuild && session.mode === 'demo') {
        for (const m of session.demo.inboxMessages || []) m.read = true
        return { supported: true }
      }
      await liveFetch('/account/inbox/read-all', { method: 'POST' })
      return { supported: true }
    },

    async listChangelog() {
      if (demoBuild && session.mode === 'demo') {
        return (session.demo.changelog || []).slice()
      }
      return publishedItems('/catalog/changelog')
    },
  }
}
