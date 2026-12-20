import { locale, tr } from '../i18n/index.js'
import { maskManagedCredential, sanitizeSiteSettings } from '../utils/format.js'
import { channelDraft } from '../utils/supportChannels.js'
import { ALL_ADMIN_SCOPES, demoBuild, demoListPage, uuid } from './http.js'

// ModelKeyFormat shows a tag of up to 16 characters, four characters before the mask
// and four after it. Never submit a pasted credential, including one inside a header.
function safeKeyQuery(term) {
  const lower = term.toLowerCase()
  const start = lower.indexOf('sk-')
  if (start < 0) return true
  // A name such as "task-runner" contains the same letters inside a word.
  if (start > 0) return term.length - start < 46 && 'abcdefghijklmnopqrstuvwxyz0123456789'.includes(lower[start - 1])
  if (term.length > 32) return false
  const [prefix, tail, extra] = term.slice(3).split('••••')
  if (extra !== undefined || (tail && tail.length > 4)) return false
  // A hyphen inside the four random characters is not another tag separator.
  const separator = prefix.lastIndexOf('-', 16)
  return prefix.length - separator - 1 <= 4
}

function keyChoice({ id, name, prefix }) {
  return { id, name, prefix: prefix?.includes('••••') && safeKeyQuery(prefix) ? prefix : '' }
}

export function createAccountsApi({ adminSession, hasPerm, liveRequest }, demo) {
  let siteRevision = 0

  async function publicationItems(path) {
    const items = []
    for (let page = 1; ; page++) {
      const result = await liveRequest(`${path}?page=${page}&size=200`, { scope: 'operations' })
      items.push(...result.items)
      if (result.items.length === 0 || items.length >= result.total) return items
    }
  }

  async function boundedAccountItems(resource, { maxPages = 5, pageSize = 200 } = {}) {
    const items = []
    let total = 0
    for (let page = 1; page <= maxPages; page++) {
      const result = await liveRequest(`/accounts/${resource}?page=${page}&size=${pageSize}`)
      const batch = Array.isArray(result?.items) ? result.items : (Array.isArray(result) ? result : [])
      total = Number.isFinite(Number(result?.total)) ? Number(result.total) : (items.length + batch.length)
      items.push(...batch)
      if (batch.length === 0 || batch.length < pageSize || items.length >= total) break
    }
    items.total = total
    items.truncated = total > items.length
    return items
  }

  return {
    loginOperator(login, password) {
      return liveRequest('/auth/login', { token: '', method: 'POST', body: { login, password } })
    },
    changeOperatorPassword(login, currentPassword, newPassword) {
      return liveRequest('/auth/change-password', { token: '', method: 'POST', body: { login, currentPassword, newPassword } })
    },
    bootstrapOperator(bootstrapToken, payload) {
      return liveRequest('/auth/bootstrap', { token: bootstrapToken, method: 'POST', body: payload })
    },
    async discoverIdentityProviders() {
      if (demoBuild && adminSession.mode === 'demo') {
        return (adminSession.demo.identityProviders || [])
          .filter(p => p.enabled && p.adminEnabled)
          .map(p => ({ id: p.id, name: p.name, kind: p.kind, preset: p.preset || '' }))
      }
      return liveRequest('/auth/identity/providers', { token: '' })
    },
    async startExternalLogin(kind, providerId, redirectUri) {
      const route = kind === 'oauth2' ? '/auth/identity/oauth2/start' : '/auth/identity/oidc/start'
      if (demoBuild && adminSession.mode === 'demo') {
        return { authorizationUrl: `${redirectUri}?code=demo-admin-code&state=demo-state` }
      }
      return liveRequest(route, { token: '', method: 'POST', body: { providerId, redirectUri } })
    },
    async completeExternalLogin(kind, providerId, state, code) {
      const route = kind === 'oauth2' ? '/auth/identity/oauth2/callback' : '/auth/identity/oidc/callback'
      if (demoBuild && adminSession.mode === 'demo') {
        return { sessionToken: 'lgo_demo_sso_session', login: 'ops.root', permissions: [...ALL_ADMIN_SCOPES] }
      }
      return liveRequest(route, { token: '', method: 'POST', body: { providerId, state, code } })
    },
    async loginLdap(providerId, username, password) {
      if (demoBuild && adminSession.mode === 'demo') {
        return { sessionToken: 'lgo_demo_ldap_session', login: username || 'ops.root', permissions: [...ALL_ADMIN_SCOPES] }
      }
      return liveRequest('/auth/identity/ldap/login', { token: '', method: 'POST', body: { providerId, username, password } })
    },
    async listOperators({ page = 1, size = 200 } = {}) {
      const p = Math.max(1, Number(page) || 1)
      const s = Math.max(1, Math.min(200, Number(size) || 200))
      if (demoBuild && adminSession.mode === 'demo') {
        const all = adminSession.demo.operators || []
        const slice = JSON.parse(JSON.stringify(all.slice((p - 1) * s, p * s)))
        slice.total = all.length
        slice.page = p
        slice.size = s
        slice.truncated = all.length > p * s
        return slice
      }
      const res = await liveRequest(`/accounts/operators?page=${p}&size=${s}`, { scope: 'security' })
      const items = Array.isArray(res?.items) ? [...res.items] : (Array.isArray(res) ? [...res] : [])
      items.total = Number.isFinite(Number(res?.total)) ? Number(res.total) : items.length
      items.page = Number.isFinite(Number(res?.page)) ? Number(res.page) : p
      items.size = Number.isFinite(Number(res?.size)) ? Number(res.size) : s
      items.truncated = items.total > (items.page - 1) * items.size + items.length
      return items
    },
    async createOperator(payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const rec = {
          userId: payload.userId || `op-${Date.now()}`,
          login: payload.login,
          enabled: true,
          passwordChangeRequired: false,
          permissions: [...(payload.permissions || [])],
          createdAt: new Date().toISOString(),
        }
        adminSession.demo.operators.unshift(rec)
        return rec
      }
      return liveRequest('/accounts/operators', { scope: 'security', method: 'POST', body: payload })
    },
    async setOperatorScope(userId, scope, enabled) {
      if (demoBuild && adminSession.mode === 'demo') {
        const target = (adminSession.demo.operators || []).find(o => o.userId === userId)
        if (target) {
          const set = new Set(target.permissions || [])
          if (enabled) set.add(scope)
          else set.delete(scope)
          target.permissions = Array.from(set)
        }
        return
      }
      return liveRequest(`/accounts/operators/${encodeURIComponent(userId)}/${encodeURIComponent(scope)}`,
        { scope: 'security', method: 'PUT', body: { enabled } })
    },
    async setOperatorStatus(userId, enabled) {
      if (demoBuild && adminSession.mode === 'demo') {
        const target = (adminSession.demo.operators || []).find(o => o.userId === userId)
        if (target) target.enabled = !!enabled
        return
      }
      return liveRequest(`/accounts/operators/${encodeURIComponent(userId)}/status`, {
        scope: 'security', method: 'PUT', body: { enabled: !!enabled },
      })
    },
    async listOperatorAudit({ userId, actorType, teamId, action, targetType, targetId, q, before, from, to, limit = 50 } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        let rows = [...(adminSession.demo.operatorAudit || [])]
        if (userId) rows = rows.filter(r => r.userId === userId || r.login === userId)
        if (actorType) rows = rows.filter(r => r.actorType === actorType)
        if (teamId) rows = rows.filter(r => r.teamId === teamId)
        if (action) rows = rows.filter(r => r.action === action)
        if (targetType) rows = rows.filter(r => r.targetType === targetType)
        if (targetId) rows = rows.filter(r => r.targetId === targetId)
        if (q) {
          const needle = q.toLowerCase()
          rows = rows.filter(r => `${r.login || ''} ${r.action || ''} ${r.targetType || ''} ${r.targetId || ''} ${r.requestId || ''} ${JSON.stringify(r.summary || '')}`.toLowerCase().includes(needle))
        }
        if (before != null) rows = rows.filter(r => Number(r.id) < Number(before))
        return rows.slice(0, limit)
      }
      const query = new URLSearchParams({ limit: String(limit) })
      if (userId) query.set('userId', userId)
      if (actorType) query.set('actorType', actorType)
      if (teamId) query.set('teamId', teamId)
      if (action) query.set('action', action)
      if (targetType) query.set('targetType', targetType)
      if (targetId) query.set('targetId', targetId)
      if (q) query.set('q', q)
      if (before != null) query.set('before', String(before))
      if (from) query.set('from', from)
      if (to) query.set('to', to)
      return liveRequest(`/accounts/operator-audit?${query}`, { scope: 'audit' })
    },
    async getUserDetail(userId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const u = (adminSession.demo.users || []).find(x => x.id === userId)
        if (!u) throw Object.assign(new Error(tr('用户不存在')), { status: 404 })
        return JSON.parse(JSON.stringify(u))
      }
      return liveRequest(`/accounts/users/${encodeURIComponent(userId)}`, { scope: 'accounts' })
    },
    async patchUserProfile(userId, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const u = (adminSession.demo.users || []).find(x => x.id === userId)
        if (!u) throw Object.assign(new Error(tr('用户不存在')), { status: 404 })
        for (const k of ['displayName', 'externalId', 'email', 'phone']) {
          if (payload[k] !== undefined && payload[k] !== null) u[k] = payload[k]
        }
        for (const t of adminSession.demo.teams || []) {
          const m = (t.members || []).find(x => x.id === userId)
          if (m && payload.displayName !== undefined && payload.displayName !== null) m.displayName = payload.displayName
        }
        return
      }
      return liveRequest(`/accounts/users/${encodeURIComponent(userId)}`, { scope: 'accounts', method: 'PATCH', body: payload })
    },
    async keyImpact(userId, teamId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const { teams, users, analytics } = adminSession.demo
        const login = users.find(u => u.id === userId)?.login
        const memberships = teams.filter(t => (!teamId || t.id === teamId) && t.members.some(m => m.id === userId))
          .map(t => ({ teamId: t.id, teamName: t.name, sources: ['manual'] }))
        const keys = analytics.byKey.filter(k => k.ownerUser === login && !k.revoked && memberships.some(m => m.teamId === k.teamId))
          .map(k => ({ id: k.id, teamId: k.teamId, name: k.name, keyPrefix: k.prefix, requests24h: k.requests, lastUsedAt: k.lastSeen }))
        return { scope: teamId ? 'team' : 'account', willDisableAccount: !teamId, willLoseTeamAccess: !!teamId,
          removesManualSource: !!teamId && memberships.length > 0, memberships, keys }
      }
      const query = teamId ? `?teamId=${encodeURIComponent(teamId)}` : ''
      return liveRequest(`/accounts/users/${encodeURIComponent(userId)}/key-impact${query}`)
    },
    async setUserStatus(userId, status, reason = '') {
      if (demoBuild && adminSession.mode === 'demo') {
        const u = (adminSession.demo.users || []).find(x => x.id === userId)
        if (!u) throw Object.assign(new Error(tr('用户不存在')), { status: 404 })
        u.status = status
        u.disabledReason = status === 'disabled' ? (reason || tr('管理员停用')) : ''
        u.disabledAt = status === 'disabled' ? new Date().toISOString() : '1970-01-01T00:00:00Z'
        if (status === 'disabled') {
          for (const key of adminSession.demo.analytics.byKey) if (key.ownerUser === u.login) key.revoked = true
        }
        for (const t of adminSession.demo.teams || []) {
          const m = (t.members || []).find(x => x.id === userId)
          if (m) m.status = status
        }
        return
      }
      const body = status === 'disabled' ? { status, reason } : { status }
      return liveRequest(`/accounts/users/${encodeURIComponent(userId)}/status`, { scope: 'accounts', method: 'PUT', body })
    },
    async importOrganization(rawPayload, { dryRun = true, format = 'json' } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        const rows = format === 'csv'
          ? String(rawPayload || '').trim().split('\n').slice(1).filter(Boolean).map((line, index) => ({
              index, type: (line.split(',')[0] || 'team').trim(), id: uuid(), changed: true,
            }))
          : (Array.isArray(rawPayload) ? rawPayload : (rawPayload?.items || [])).map((row, index) => ({
              index, type: row?.type || 'team', id: row?.teamId || row?.userId || uuid(), changed: true,
            }))
        return { dryRun: !!dryRun, rowCount: rows.length, items: rows }
      }
      const headers = { 'Content-Type': format === 'csv' ? 'text/csv; charset=utf-8' : 'application/json' }
      return liveRequest(`/accounts/org/import?dryRun=${dryRun ? 'true' : 'false'}`, {
        scope: 'accounts', method: 'POST', headers, body: rawPayload,
      })
    },
    async importOperators(rawPayload, { dryRun = true, format = 'json' } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        const rows = format === 'csv'
          ? String(rawPayload || '').trim().split('\n').slice(1).filter(Boolean).map((_, index) => ({
              index, type: 'operator', id: uuid(), changed: true,
            }))
          : (Array.isArray(rawPayload) ? rawPayload : (rawPayload?.items || [])).map((row, index) => ({
              index, type: 'operator', id: row?.userId || uuid(), changed: true,
            }))
        return { dryRun: !!dryRun, rowCount: rows.length, items: rows }
      }
      const headers = { 'Content-Type': format === 'csv' ? 'text/csv; charset=utf-8' : 'application/json' }
      return liveRequest(`/accounts/operators/import?dryRun=${dryRun ? 'true' : 'false'}`, {
        scope: 'security', method: 'POST', headers, body: rawPayload,
      })
    },
    async listIdentityProviders(page = 1, size = 50, q = '') {
      const term = q.trim()
      if (demoBuild && adminSession.mode === 'demo') {
        const needle = term.toLowerCase()
        const all = (adminSession.demo.identityProviders || []).filter(p =>
          p.id.toLowerCase().includes(needle) || p.name.toLowerCase().includes(needle)).map(p => ({
          id: p.id, name: p.name, kind: p.kind, preset: p.preset || '',
          enabled: p.enabled, portalEnabled: p.portalEnabled, adminEnabled: p.adminEnabled,
        }))
        return demoListPage(all, page, size)
      }
      const params = new URLSearchParams({ page: String(page), size: String(size) })
      if (term) params.set('q', term)
      return liveRequest('/accounts/identity-providers?' + params, { scope: 'security' })
    },
    async saveIdentityProvider(id, metadata) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo.identityProviders || []
        const existing = list.find(p => p.id === id)
        if (existing) {
          Object.assign(existing, {
            name: metadata.name ?? existing.name,
            enabled: metadata.enabled ?? existing.enabled,
            portalEnabled: metadata.portalEnabled ?? existing.portalEnabled,
            adminEnabled: metadata.adminEnabled ?? existing.adminEnabled,
          })
        } else {
          list.push({
            id, name: metadata.name, kind: metadata.kind, preset: metadata.preset || '',
            enabled: !!metadata.enabled, portalEnabled: !!metadata.portalEnabled, adminEnabled: !!metadata.adminEnabled,
            jitProvision: false, defaultTeamId: '', secretEnv: '', config: {},
          })
        }
        return
      }
      return liveRequest(`/accounts/identity-providers/${encodeURIComponent(id)}`, { scope: 'security', method: 'PUT', body: metadata })
    },
    async getIdentityProvider(id) {
      if (demoBuild && adminSession.mode === 'demo') {
        const p = (adminSession.demo.identityProviders || []).find(x => x.id === id)
        if (!p) throw Object.assign(new Error(tr('身份源不存在')), { status: 404 })
        return JSON.parse(JSON.stringify(p))
      }
      return liveRequest(`/accounts/identity-providers/${encodeURIComponent(id)}`, { scope: 'security' })
    },
    async configureIdentityProvider(id, settings) {
      if (demoBuild && adminSession.mode === 'demo') {
        const p = (adminSession.demo.identityProviders || []).find(x => x.id === id)
        if (!p) throw Object.assign(new Error(tr('身份源不存在')), { status: 404 })
        if (settings.clientSecret != null) {
          p.secretEnv = ''
          p.credentialMode = 'managed'
          p.credentialVersion = 'v1'
          p.clientSecretMask = maskManagedCredential(settings.clientSecret)
        } else if (settings.clearClientSecret === true) {
          p.credentialMode = p.secretEnv ? 'environment' : 'none'
          p.credentialVersion = ''
          p.clientSecretMask = ''
        }
        if (settings.secretEnv !== undefined && settings.secretEnv !== null) {
          p.secretEnv = settings.secretEnv
          if (settings.secretEnv) {
            p.credentialMode = 'environment'
            p.credentialVersion = ''
            p.clientSecretMask = ''
          } else if (p.credentialMode === 'environment') {
            p.credentialMode = 'none'
          }
        }
        if (settings.jitProvision !== undefined && settings.jitProvision !== null) p.jitProvision = !!settings.jitProvision
        if (settings.defaultTeamId !== undefined && settings.defaultTeamId !== null) {
          p.defaultTeamId = settings.defaultTeamId === '00000000-0000-0000-0000-000000000000' ? '' : settings.defaultTeamId
        }
        if (settings.config && typeof settings.config === 'object') p.config = { ...(p.config || {}), ...settings.config }
        return
      }
      return liveRequest(`/accounts/identity-providers/${encodeURIComponent(id)}/configuration`, { scope: 'security', method: 'PUT', body: settings })
    },
    async testIdentityProvider(id) {
      if (demoBuild && adminSession.mode === 'demo') return
      return liveRequest(`/accounts/identity-providers/${encodeURIComponent(id)}/test`, { scope: 'security', method: 'POST', body: {} })
    },
    async listDirectorySources(page = 1, size = 50) {
      if (demoBuild && adminSession.mode === 'demo') {
        const all = (adminSession.demo.directorySources || []).map(s => ({
          id: s.id, name: s.name, kind: s.kind, identityProviderId: s.identityProviderId,
          enabled: s.enabled, authoritativeForDisable: s.authoritativeForDisable, configVersion: s.configVersion,
        }))
        return { page, size, total: all.length, items: all.slice((page - 1) * size, page * size) }
      }
      return liveRequest(`/accounts/directory-sources?page=${page}&size=${size}`, { scope: 'security' })
    },
    async getDirectorySource(id) {
      if (demoBuild && adminSession.mode === 'demo') {
        const s = (adminSession.demo.directorySources || []).find(x => x.id === id)
        if (!s) throw Object.assign(new Error(tr('目录同步源不存在')), { status: 404 })
        return JSON.parse(JSON.stringify(s))
      }
      return liveRequest(`/accounts/directory-sources/${encodeURIComponent(id)}`, { scope: 'security' })
    },
    async saveDirectorySource(id, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo.directorySources || []
        const existing = list.find(x => x.id === id)
        if (existing) {
          Object.assign(existing, {
            name: payload.name ?? existing.name,
            enabled: payload.enabled ?? existing.enabled,
            authoritativeForDisable: payload.authoritativeForDisable ?? existing.authoritativeForDisable,
            scheduleIntervalMinutes: payload.scheduleIntervalMinutes ?? existing.scheduleIntervalMinutes,
            maxDisableRatio: payload.maxDisableRatio ?? existing.maxDisableRatio,
            maxDisableMinCount: payload.maxDisableMinCount ?? existing.maxDisableMinCount,
            secretEnv: payload.secretEnv ?? existing.secretEnv,
            config: payload.config ? { ...(existing.config || {}), ...payload.config } : existing.config,
            configVersion: (existing.configVersion || 1) + 1,
          })
        } else {
          list.push({
            id, name: payload.name || id, kind: payload.kind, identityProviderId: payload.identityProviderId,
            enabled: !!payload.enabled, authoritativeForDisable: !!payload.authoritativeForDisable,
            scheduleIntervalMinutes: payload.scheduleIntervalMinutes || 60,
            maxDisableRatio: payload.maxDisableRatio || '0.2', maxDisableMinCount: payload.maxDisableMinCount || 10,
            secretEnv: payload.secretEnv || '', configVersion: 1, config: payload.config || {},
          })
          adminSession.demo.directoryRuns[id] = []
        }
        return
      }
      return liveRequest(`/accounts/directory-sources/${encodeURIComponent(id)}`, { scope: 'security', method: 'PUT', body: payload })
    },
    async triggerDirectoryRun(id, payload = { dryRun: true }) {
      if (demoBuild && adminSession.mode === 'demo') {
        const src = (adminSession.demo.directorySources || []).find(x => x.id === id)
        const list = adminSession.demo.directoryRuns[id] || (adminSession.demo.directoryRuns[id] = [])
        const confirmed = payload.forceConfirm
        if (confirmed) {
          const prev = list.find(r => r.runId === confirmed.runId)
          if (!prev || prev.mode !== 'dry_run' || prev.details?.confirmedBy
            || prev.configVersion !== confirmed.configVersion || prev.diffDigest !== confirmed.diffDigest) {
            throw Object.assign(new Error(tr('确认目录同步前，请为当前来源和版本重新预检（dry_run）。')), { status: 409 })
          }
        }
        const runId = uuid()
        const latestGuardrail = payload.dryRun ? list.find(r => r.status === 'tripped_guardrail' && !r.details?.confirmedBy) : null
        const rec = {
          runId, sourceId: id, createTime: new Date().toISOString(),
          mode: payload.dryRun ? 'dry_run' : 'manual',
          status: latestGuardrail ? 'tripped_guardrail' : 'succeeded',
          configVersion: src?.configVersion || 1,
          diffDigest: latestGuardrail?.diffDigest || `demo-digest-${runId.slice(0, 12)}`,
          stats: latestGuardrail
            ? JSON.parse(JSON.stringify(latestGuardrail.stats))
            : { previousActive: 12, usersCreated: 0, usersChanged: confirmed ? 2 : 0, explicitDisabled: 0, missingCandidates: 0, unownedDisableCandidates: 0, unactivated: 1, membershipCandidates: 0, groupsCreated: 0, groupsChanged: 0, groupsMissing: 0, missingScopes: 0, removedGrants: 0 },
          errorSummary: '',
          details: latestGuardrail
            ? { ...JSON.parse(JSON.stringify(latestGuardrail.details)), confirmedPreview: null }
            : { missing_candidates: [], unowned_disable_candidates: [], membership_candidates: [], missing_scopes: [], removed_grants: [], confirmedPreview: confirmed?.runId || null },
        }
        if (confirmed?.runId) {
          const prev = list.find(r => r.runId === confirmed.runId)
          if (prev?.details) prev.details.confirmedBy = runId
        }
        list.unshift(rec)
        return JSON.parse(JSON.stringify(rec))
      }
      return liveRequest(`/accounts/directory-sources/${encodeURIComponent(id)}/runs`, { scope: 'security', method: 'POST', body: payload })
    },
    async listDirectoryRuns(id, { size = 50, before } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        return JSON.parse(JSON.stringify((adminSession.demo.directoryRuns?.[id] || []).slice(0, size)))
      }
      const q = new URLSearchParams({ size: String(size) })
      if (before) q.set('before', before)
      return liveRequest(`/accounts/directory-sources/${encodeURIComponent(id)}/runs?${q}`, { scope: 'security' })
    },
    async getDirectoryRunDetail(id, runId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const found = (adminSession.demo.directoryRuns?.[id] || []).find(r => r.runId === runId)
        if (!found) throw Object.assign(new Error(tr('运行记录不存在')), { status: 404 })
        return JSON.parse(JSON.stringify(found))
      }
      return liveRequest(`/accounts/directory-sources/${encodeURIComponent(id)}/runs/${encodeURIComponent(runId)}`, { scope: 'security' })
    },
    async getKeyOwner(keyId) {
      if (demoBuild && adminSession.mode === 'demo') {
        return { keyId, userId: adminSession.demo.users[0]?.id, login: adminSession.demo.users[0]?.login, teamId: adminSession.demo.teams[0]?.id, teamName: adminSession.demo.teams[0]?.name }
      }
      return liveRequest(`/accounts/keys/${encodeURIComponent(keyId)}/owner`, { scope: 'accounts' })
    },

    async testEmailSettings() {
      if (demoBuild && adminSession.mode === 'demo') return { configured: true, missing: [], hourlyLimit: 10 }
      return liveRequest('/settings/test-email', { scope: hasPerm('accounts') ? 'accounts' : 'security' })
    },
    async sendTestEmail(email) {
      if (demoBuild && adminSession.mode === 'demo') return { sent: true, message: tr('演示模式仅模拟发送，未投递邮件。') }
      return liveRequest('/settings/test-email', {
        scope: hasPerm('accounts') ? 'accounts' : 'security', method: 'POST', body: { email },
      })
    },

    // [EXISTING] Accounts: users & teams (always use bounded paginated endpoints)
    async listUsers({ maxPages = 5, pageSize = 200 } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        const items = [...adminSession.demo.users]
        items.total = items.length
        items.truncated = false
        return items
      }
      return boundedAccountItems('users', { maxPages, pageSize })
    },
    // Pickers query one filtered page. The bounded lists above cannot find a match beyond their cap.
    async getAccountPage(resource, page = 1, size = 50, q = '', availableForTeam = '') {
      if (!['users', 'teams'].includes(resource)) throw new Error(tr('未知账号列表'))
      const term = String(q ?? '').trim()
      if (demoBuild && adminSession.mode === 'demo') {
        let rows = adminSession.demo[resource]
        if (resource === 'users' && availableForTeam) {
          const team = adminSession.demo.teams.find(row => row.id === availableForTeam && !row.deleted)
          const members = new Set(team?.members?.map(user => user.id))
          rows = team ? rows.filter(row => !row.deleted && row.status === 'active' && !members.has(row.id)) : []
        }
        if (!term) return demoListPage(rows, page, size)
        const needle = term.toLowerCase()
        const users = resource === 'users'
        const name = users ? 'login' : 'name'
        const matches = rows.filter(row => !row.deleted && (
          row.id.toLowerCase() === needle || row[name].toLowerCase().includes(needle)
          || (users && row.displayName?.toLowerCase().includes(needle))
        ))
        matches.sort((a, b) => a[name].localeCompare(b[name]) || a.id.localeCompare(b.id))
        return demoListPage(matches, page, size)
      }
      const params = new URLSearchParams({ page: String(page), size: String(size) })
      if (term) params.set('q', term)
      if (resource === 'users' && availableForTeam) params.set('availableForTeam', availableForTeam)
      return liveRequest(`/accounts/${resource}?${params}`)
    },
    async createUser(payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const id = uuid()
        adminSession.demo.users.push({
          id,
          login: payload.login.toLowerCase(),
          email: payload.email || null,
          phone: payload.phone || null,
          status: 'active',
          displayName: payload.displayName || '',
          externalId: payload.externalId || '',
          localPasswordEnabled: true,
          operatorLinked: false,
          disabledReason: '',
          disabledAt: '1970-01-01T00:00:00Z',
        })
        return { id }
      }
      return liveRequest('/accounts/users', { method: 'POST', body: payload })
    },
    async listTeams({ maxPages = 5, pageSize = 200 } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        const items = adminSession.demo.teams.map(t => ({
          id: t.id, name: t.name, billingMode: t.billingMode, expiresAt: t.expiresAt,
          parentTeamId: t.parentTeamId || null, orgPath: t.orgPath || '/', orgDepth: t.orgDepth || 0, costCenter: t.costCenter || '',
        }))
        items.total = items.length
        items.truncated = false
        return items
      }
      return boundedAccountItems('teams', { maxPages, pageSize })
    },
    async getTeam(teamId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const { teams, publications, endpoints } = adminSession.demo
        const team = teams.find(t => t.id === teamId)
        if (!team) return
        const effectiveModels = (team.models || []).filter(id => {
          const pub = publications?.find(p => p.publicModel === id)
          if (!pub) return true // Static routes have no publication row.
          const audience = (!pub.groupIds?.length && !pub.contractTags?.length)
            || pub.groupIds?.includes(team.pricingGroup) || pub.contractTags?.some(tag => team.tags?.includes(tag))
          return !pub.deleted && pub.active && audience && pub.endpoints?.some(link => {
            const ep = endpoints?.find(e => e.id === link.endpointId && !e.deleted && e.enabled)
            if (!ep) return false
            const routes = Object.entries(pub.apiEndpoints || {})
            const apis = ep.approvedProtocols ?? ep.protocols ?? []
            return routes.length ? routes.some(([api, ids]) => apis.includes(api) && ids.includes(ep.id)) : apis.length > 0
          })
        })
        return { ...team, effectiveModels }
      }
      return liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}`)
    },
    async getTeamKeyPage(teamId, { page = 1, size = 50, q = '' } = {}) {
      const term = q.trim()
      if (!teamId || !hasPerm('accounts') || !safeKeyQuery(term)) {
        return { items: [], page, size, total: 0 }
      }
      if (demoBuild && adminSession.mode === 'demo') {
        const needle = term.toLowerCase()
        const rows = adminSession.demo.analytics.byKey
          .filter(key => key.teamId === teamId && !key.revoked && !key.playground && !key.diagnostic && !key.deleted)
          .map(keyChoice)
          .filter(row => [row.id, row.name, row.prefix].some(value => value?.toLowerCase().includes(needle)))
        return demoListPage(rows, page, size)
      }
      const result = await liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}/key-options`, {
        method: 'POST', body: { page, size, q: term },
      })
      return { items: result.items.map(keyChoice), total: result.total, page: result.page, size: result.size }
    },
    async listTeamMembers(teamId, { page = 1, size = 50, q = '' } = {}) {
      const p = Math.max(1, Number(page) || 1)
      const s = Math.max(1, Math.min(200, Number(size) || 50))
      if ((p - 1) * s > 10000) {
        throw Object.assign(new Error(tr('成员列表翻页偏移超过 10,000 条上限，请收窄搜索关键字后从第 1 页查询。')), { status: 400 })
      }
      if (demoBuild && adminSession.mode === 'demo') {
        const t = adminSession.demo.teams.find(x => x.id === teamId)
        if (!t) throw Object.assign(new Error(tr('团队不存在')), { status: 404 })
        const kw = String(q || '').trim().toLowerCase()
        let rows = (t.members || []).map(m => {
          const u = (adminSession.demo.users || []).find(x => x.id === m.id)
          return {
            id: m.id,
            login: m.login,
            status: m.status || u?.status || 'active',
            displayName: m.displayName ?? u?.displayName ?? '',
            teamAdmin: Boolean(m.teamAdmin),
          }
        })
        if (kw) {
          rows = rows.filter(m =>
            String(m.id || '').toLowerCase() === kw
            || String(m.login || '').toLowerCase().includes(kw)
            || String(m.displayName || '').toLowerCase().includes(kw))
        }
        rows.sort((a, b) => String(a.login || '').localeCompare(String(b.login || '')) || String(a.id).localeCompare(String(b.id)))
        return { page: p, size: s, total: rows.length, items: rows.slice((p - 1) * s, p * s) }
      }
      const params = new URLSearchParams({ page: String(p), size: String(s) })
      if (String(q || '').trim()) params.set('q', String(q).trim())
      return liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}/members?${params}`)
    },
    async getDefaultPersonalModels() {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoDefaultModels(adminSession.demo)
      return liveRequest('/accounts/teams/default-personal-models')
    },
    async saveDefaultPersonalModels(defaultPersonalModels) {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoDefaultModels(adminSession.demo, defaultPersonalModels)
      return liveRequest('/accounts/teams/default-personal-models', { method: 'PUT', body: { defaultPersonalModels } })
    },
    async createTeam(payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const id = uuid()
        adminSession.demo.teams.push({
          id,
          name: payload.name,
          expiresAt: payload.expiresAt || null,
          billingMode: payload.billingMode || 'PREPAID',
          parentTeamId: payload.parentTeamId || null,
          orgPath: '/',
          orgDepth: 0,
          costCenter: payload.costCenter || '',
          externalSourceId: '',
          externalDeptId: '',
          members: [],
          models: [],
          wallet: payload.billingMode === 'POSTPAID'
            ? { billingMode: 'POSTPAID', currency: null, creditCurrency: payload.currency || null, creditLimit: payload.creditLimit, creditUsed: '0' }
            : { billingMode: 'PREPAID', currency: payload.currency || 'CNY', balance: '0', reserved: '0', available: '0' },
        })
        return { id, billingMode: payload.billingMode || 'PREPAID' }
      }
      return liveRequest('/accounts/teams', { method: 'POST', body: payload })
    },
    async setTeamExpiry(teamId, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const team = adminSession.demo.teams.find(t => t.id === teamId)
        if (team) team.expiresAt = payload.neverExpires ? null : payload.expiresAt ?? team.expiresAt
        return
      }
      return liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}`, { method: 'PUT', body: payload })
    },
    async addTeamMember(teamId, userId, teamAdmin) {
      if (demoBuild && adminSession.mode === 'demo') {
        const t = adminSession.demo.teams.find(x => x.id === teamId)
        const u = adminSession.demo.users.find(x => x.id === userId)
        const member = t?.members.find(m => m.id === userId)
        if (member && teamAdmin !== undefined) member.teamAdmin = teamAdmin
        else if (t && u && !member) t.members.push({ id: u.id, login: u.login, teamAdmin: teamAdmin ?? false })
        return
      }
      await liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}/members/${encodeURIComponent(userId)}`,
        { method: 'PUT', body: teamAdmin === undefined ? undefined : { teamAdmin } })
    },
    async removeTeamMember(teamId, userId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const t = adminSession.demo.teams.find(x => x.id === teamId)
        if (t) {
          const login = t.members.find(m => m.id === userId)?.login
          t.members = t.members.filter(m => m.id !== userId)
          t.memberCount = t.members.length
          for (const key of adminSession.demo.analytics.byKey) if (key.ownerUser === login && key.teamId === teamId) key.revoked = true
        }
        return
      }
      await liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}/members/${encodeURIComponent(userId)}`, { method: 'DELETE' })
    },
    async setTeamModels(teamId, models) {
      if (demoBuild && adminSession.mode === 'demo') {
        const t = adminSession.demo.teams.find(x => x.id === teamId)
        if (t) t.models = [...models]
        return
      }
      await liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}/models`, { method: 'PUT', body: { models } })
    },

    async listAdminAnnouncements() {
      if (demoBuild && adminSession.mode === 'demo') return { supported: true, items: JSON.parse(JSON.stringify(adminSession.demo.announcements || [])) }
      return { supported: true, items: await publicationItems('/announcements') }
    },
    async saveAdminAnnouncement(ann) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo.announcements
        const nowIso = new Date().toISOString()
        const idx = list.findIndex(x => x.id === ann.id)
        if (idx >= 0) list.splice(idx, 1, { ...ann, updatedAt: nowIso })
        else list.unshift({ ...ann, id: `ann-${Date.now()}`, updatedAt: nowIso })
        return { supported: true }
      }
      const { id, title, content, scope, level, active } = ann
      return { supported: true, ...await liveRequest('/announcements', { scope: 'operations', method: 'PUT', body: { id, title, content, scope, level, active } }) }
    },
    async deleteAdminAnnouncement(id) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.announcements = (adminSession.demo.announcements || []).filter(item => item.id !== id)
        return
      }
      await liveRequest(`/announcements/${encodeURIComponent(id)}`, { scope: 'operations', method: 'DELETE' })
    },

    async listInboxTargets(kind, { q = '', page = 1, size = 50 } = {}) {
      if (!hasPerm('operations') || !['group', 'team', 'user'].includes(kind)) return { items: [], total: 0 }
      if (demoBuild && adminSession.mode === 'demo') {
        const { teams, users, pricing } = adminSession.demo
        const term = q.trim().toLowerCase()
        let items
        if (kind === 'team') items = teams.filter(t => !t.deleted).map(t => ({ scope: 'team:' + t.id, label: t.name }))
        else if (kind === 'user') items = users.filter(u => !u.deleted && u.status === 'active').map(u => ({ scope: 'user:' + u.id, label: u.login }))
        else items = [...new Set(pricing.groups.map(g => g.group_id))].map(id => ({ scope: 'group:' + id, label: id }))
        const matches = items.filter(item => item.label.toLowerCase().includes(term)
          || item.scope.slice(kind.length + 1).toLowerCase().includes(term))
        matches.sort((a, b) => a.label.localeCompare(b.label) || a.scope.localeCompare(b.scope))
        return demoListPage(matches, page, size)
      }
      const params = new URLSearchParams({ kind, page: String(page), size: String(size) })
      if (q.trim()) params.set('q', q.trim())
      return liveRequest('/inbox/targets?' + params, { scope: 'operations' })
    },
    async listInboxCampaigns() {
      if (demoBuild && adminSession.mode === 'demo') return { supported: true, items: JSON.parse(JSON.stringify(adminSession.demo.inboxCampaigns || [])) }
      return { supported: true, items: await publicationItems('/inbox') }
    },
    async sendInboxCampaign(payload) {
      const { category, targetScope, title, content } = payload
      if (targetScope !== 'all' && !['group:', 'team:', 'user:'].some(prefix =>
        targetScope?.startsWith(prefix) && targetScope.slice(prefix.length).trim())) throw new Error(tr('请先选择投递目标。'))
      if (demoBuild && adminSession.mode === 'demo') {
        const rec = {
          id: `ibx-${Date.now()}`,
          category: category || 'ops',
          targetScope,
          targetLabel: payload.targetLabel || targetScope,
          title,
          content,
          sentCount: targetScope === 'all' ? 38 : targetScope.startsWith('group:') ? 12 : targetScope.startsWith('user:') ? 1 : 3,
          readCount: 0,
          sentAt: new Date().toISOString(),
        }
        adminSession.demo.inboxCampaigns.unshift(rec)
        return { supported: true, item: rec }
      }
      const item = await liveRequest('/inbox/send', { scope: 'operations', method: 'POST', body: { category, targetScope, title, content } })
      return { supported: true, item }
    },
    async listAdminChangelog() {
      if (demoBuild && adminSession.mode === 'demo') return { supported: true, items: JSON.parse(JSON.stringify(adminSession.demo.changelog || [])) }
      return { supported: true, items: await publicationItems('/changelog') }
    },
    async saveAdminChangelog(entry) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo.changelog
        const nowIso = new Date().toISOString()
        const idx = list.findIndex(x => x.id === entry.id)
        if (idx >= 0) list.splice(idx, 1, { ...entry, updatedAt: nowIso })
        else list.unshift({ ...entry, id: `rel-${Date.now()}`, updatedAt: nowIso })
        return { supported: true }
      }
      const { id, date, version, category, title, summary, models, highlights, published } = entry
      return { supported: true, ...await liveRequest('/changelog', {
        scope: 'operations',
        method: 'PUT', body: { id, date, version, category, title, summary, models, highlights, published },
      }) }
    },
    async deleteAdminChangelog(id) {
      if (demoBuild && adminSession.mode === 'demo') adminSession.demo.changelog = adminSession.demo.changelog.filter(item => item.id !== id)
      else await liveRequest(`/changelog/${encodeURIComponent(id)}`, { scope: 'operations', method: 'DELETE' })
    },

    // Site White-Label Settings (operations write / public anonymous read for header hydration)
    async getPublicSiteSettings() {
      const revision = ++siteRevision
      if (demoBuild && adminSession.mode === 'demo') {
        const sanitized = sanitizeSiteSettings(adminSession.demo?.siteSettings || {})
        adminSession.siteSettings = sanitized
        return JSON.parse(JSON.stringify(sanitized))
      }
      const res = await fetch('/portal/v1/api/settings/site', {
        headers: { 'Accept-Language': locale.value }, credentials: 'same-origin', cache: 'no-store',
      })
      if (res.status !== 200) return adminSession.siteSettings
      const envelope = await res.json().catch(() => null)
      if (envelope?.code !== 200 || !envelope.data) return adminSession.siteSettings
      const sanitized = sanitizeSiteSettings(envelope.data)
      if (revision === siteRevision && adminSession.mode === 'live') adminSession.siteSettings = sanitized
      return sanitized
    },
    async getSiteSettings() {
      const revision = ++siteRevision
      const mode = adminSession.mode
      const data = demoBuild && mode === 'demo' ? adminSession.demo.siteSettings
        : await liveRequest('/settings/site', { scope: 'operations' })
      const sanitized = sanitizeSiteSettings(data || {})
      if (revision === siteRevision && mode === adminSession.mode) adminSession.siteSettings = sanitized
      return { ...sanitized, supportChannels: (data?.supportChannels || []).map(channelDraft) }
    },
    async saveSiteSettings(payload) {
      const revision = ++siteRevision
      const mode = adminSession.mode
      const demo = demoBuild && mode === 'demo'
      const data = demo ? { ...adminSession.demo.siteSettings, ...payload }
        : await liveRequest('/settings/site', { scope: 'operations', method: 'PUT', body: payload })
      const sanitized = sanitizeSiteSettings(data || {})
      if (revision === siteRevision && mode === adminSession.mode) adminSession.siteSettings = sanitized
      const settings = { ...sanitized, supportChannels: (data?.supportChannels || []).map(channelDraft) }
      if (demo) adminSession.demo.siteSettings = settings
      return settings
    },

    // Turnstile Settings (security)
    async getTurnstileSettings() {
      if (demoBuild && adminSession.mode === 'demo') {
        return JSON.parse(JSON.stringify(adminSession.demo.turnstileSettings || {
          enabled: false, siteKey: '', protectSignup: false, protectPasswordReset: false,
          protectCheckin: false, allowedHostnames: [], secretKeyConfigured: false, secretKeyMask: '', secretKeyVersion: '',
        }))
      }
      return liveRequest('/settings/turnstile', { scope: 'security' })
    },
    async saveTurnstileSettings(payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const prev = adminSession.demo.turnstileSettings || {
          enabled: false, siteKey: '', protectSignup: false, protectPasswordReset: false,
          protectCheckin: false, allowedHostnames: [], secretKeyConfigured: false, secretKeyMask: '', secretKeyVersion: '',
        }
        const next = {
          ...prev,
          enabled: payload.enabled ?? prev.enabled,
          siteKey: payload.siteKey ?? prev.siteKey,
          protectSignup: payload.protectSignup ?? prev.protectSignup,
          protectPasswordReset: payload.protectPasswordReset ?? prev.protectPasswordReset,
          protectCheckin: payload.protectCheckin ?? prev.protectCheckin,
          allowedHostnames: payload.allowedHostnames ?? prev.allowedHostnames,
        }
        if (payload.clearSecretKey) {
          next.secretKeyConfigured = false
          next.secretKeyMask = ''
          next.secretKeyVersion = ''
        } else if (payload.secretKey) {
          next.secretKeyConfigured = true
          next.secretKeyMask = maskManagedCredential(payload.secretKey)
          next.secretKeyVersion = 'v1'
        }
        adminSession.demo.turnstileSettings = next
        return JSON.parse(JSON.stringify(next))
      }
      return liveRequest('/settings/turnstile', { scope: 'security', method: 'PUT', body: payload })
    },
  }
}
