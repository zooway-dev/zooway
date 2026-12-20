import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  PORTAL_AUDIT_ACTIONS,
  formatIdentityPreset,
  formatPortalAuditAction,
  parseExternalAuthCallback,
  resolveDemoModeEnabled,
  resolveEffectiveMode,
} from '../src/utils/format.js'

function storage() {
  const values = new Map()
  return { getItem: k => values.get(k) ?? null, setItem: (k, v) => values.set(k, v), removeItem: k => values.delete(k) }
}

function page(data, code = 200, message = '') {
  return Response.json({ code, data, message }, { headers: { 'X-Request-Id': 'req-portal-ent' } })
}

test('portal external callback helper parses OIDC code, DingTalk authCode, and error responses', () => {
  assert.equal(parseExternalAuthCallback(''), null)
  assert.deepEqual(parseExternalAuthCallback('?code=c1&state=s1'), { ok: true, code: 'c1', state: 's1' })
  assert.deepEqual(parseExternalAuthCallback('?authCode=dt9&state=s2'), { ok: true, code: 'dt9', state: 's2' })
  assert.deepEqual(parseExternalAuthCallback('?error=denied&error_description=user_canceled'), {
    ok: false,
    error: 'denied',
    errorDescription: 'user_canceled',
    state: '',
  })
  assert.equal(formatIdentityPreset('oauth2', 'dingtalk'), '钉钉扫码')
  assert.equal(PORTAL_AUDIT_ACTIONS.length, 11)
  assert.equal(formatPortalAuditAction('api_key.created'), '创建 API Key')
})

test('portalApi supports demo & live enterprise login, same-origin credentials, and team audit 10k offset guard', async t => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  localStorage.setItem('llm_portal_mode', 'demo')
  const { portalApi, session, setMode } = await import('../src/api/client.js')
  setMode('demo')

  // Demo mode: teamAdmin can read team audit logs matching exact backend TeamAuditHistory fields
  const teamId = session.user.teams[0].id
  const allDemo = await portalApi.listTeamAuditLogs(teamId, { page: 1, size: 20 })
  const opRow = allDemo.items.find(r => r.actorType === 'operator')
  assert.ok(opRow)
  assert.equal(opRow.userId, null)
  assert.equal('login' in opRow, false)
  assert.equal('sourceIp' in opRow, false)
  assert.equal('requestId' in opRow, false)

  const demoRes = await portalApi.listTeamAuditLogs(teamId, {
    action: 'api_key.created',
    userId: session.user.id,
    page: 1,
    size: 20,
  })
  assert.equal(demoRes.items.length, 1)
  assert.equal(demoRes.items[0].action, 'api_key.created')
  assert.equal(demoRes.items[0].userId, session.user.id)
  assert.equal(demoRes.items[0].status, 201)

  await assert.rejects(
    portalApi.listTeamAuditLogs(teamId, { page: 502, size: 20 }),
    { status: 400 },
  )

  // Live mode: OAuth2 start/callback send same-origin credentials & hydrate /account/me
  setMode('live')
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, method: init?.method || 'GET', credentials: init?.credentials, body: init?.body })
    if (url === '/portal/v1/api/account/identity/providers') {
      return page([{ id: 'dingtalk-corp', name: '钉钉扫码', kind: 'oauth2', preset: 'dingtalk' }])
    }
    if (url === '/portal/v1/api/account/identity/oauth2/start') {
      return page({ authorizationUrl: 'https://login.dingtalk.com/oauth2/auth?state=s1' })
    }
    if (url === '/portal/v1/api/account/identity/oauth2/callback') {
      return page({ sessionToken: 'lgp_dingtalk_token' })
    }
    if (url === '/portal/v1/api/account/me') {
      return page({ id: 'u-1', login: 'alice', teams: [{ id: 't-1', name: '研发组', teamAdmin: true }] })
    }
    if (url.startsWith('/portal/v1/api/account/teams/t-1/audit-logs?')) {
      return page({
        items: [
          {
            id: 101,
            teamId: 't-1',
            actorType: 'portal_user',
            userId: 'u-1',
            action: 'api_key.revoked',
            targetType: 'api_key',
            targetId: 'key-1',
            createdAt: '2026-12-09T10:00:00Z',
            status: 200,
            summary: { reason: 'rotated' },
          },
        ],
        total: 1,
        page: 1,
        size: 20,
      })
    }
    throw new Error(`Unexpected fetch: ${url}`)
  })

  const provs = await portalApi.discoverIdentityProviders()
  assert.equal(provs[0].preset, 'dingtalk')

  const started = await portalApi.startExternalLogin('oauth2', 'dingtalk-corp', 'https://portal.example.com/')
  assert.equal(started.authorizationUrl.startsWith('https://login.dingtalk.com/'), true)
  assert.equal(calls.at(-1).credentials, 'same-origin')

  const me = await portalApi.completeExternalLogin('oauth2', 'dingtalk-corp', 's1', 'dt-authcode')
  assert.equal(me.login, 'alice')
  assert.equal(session.token, 'lgp_dingtalk_token')

  const audit = await portalApi.listTeamAuditLogs('t-1', { from: '2026-12-01T00:00:00Z', to: '2026-12-10T00:00:00Z', page: 1, size: 20 })
  assert.equal(audit.total, 1)
  assert.equal(audit.items[0].action, 'api_key.revoked')
  assert.equal(audit.items[0].userId, 'u-1')
  assert.equal(audit.items[0].status, 200)
})

test('guest model API base survives live sign-in, sign-out and another login without a settings reload', async t => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  localStorage.setItem('llm_portal_mode', 'live')
  const { portalApi, session, setMode } = await import('../src/api/client.js?model_base=login')
  const baseUrl = 'https://inference.example.test/custom/'
  let reads = 0
  t.mock.method(globalThis, 'fetch', async path => {
    if (path === '/portal/v1/api/settings/model-api-base') {
      ++reads
      return page({ baseUrl })
    }
    if (path.endsWith('/account/login') || path.endsWith('/account/identity/ldap/login')) return page({ sessionToken: 'fixture-session' })
    if (path.endsWith('/account/me')) return page({ id: 'member', teams: [{ id: 'team' }] })
    if (path.endsWith('/account/session')) return page(null)
    assert.fail(path)
  })

  await portalApi.getModelApiBase()
  assert.equal(session.modelApiBase, baseUrl)
  setMode('live') // AuthModal selects live before it requests a token.
  await portalApi.login('member', '<password>')
  assert.equal(session.activeTeamId, 'team')
  assert.equal(session.modelApiBase, baseUrl)
  await portalApi.logout()
  assert.equal(session.user, null)
  assert.equal(session.modelApiBase, baseUrl)
  setMode('live')
  await portalApi.loginLdap('directory', 'member', '<password>')
  assert.equal(session.modelApiBase, baseUrl)
  assert.equal(reads, 1)
})

test('switching environments clears the previous model API base and ignores a late live response', async t => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  localStorage.setItem('llm_portal_mode', 'live')
  const { portalApi, session, setMode } = await import('../src/api/client.js?model_base=switch')
  session.demo.modelApiBase = '/sample/'
  const baseUrl = 'https://inference.example.test/custom/'
  let finish
  const late = new Promise(resolve => { finish = resolve })
  const fetch = t.mock.method(globalThis, 'fetch', async () => page({ baseUrl }))
  await portalApi.getModelApiBase()
  fetch.mock.mockImplementationOnce(() => late)
  const pending = portalApi.getModelApiBase()
  setMode('demo')
  assert.equal(session.modelApiBase, '/sample/')
  await portalApi.getModelApiBase()
  setMode('live')
  assert.equal(session.modelApiBase, '/gateway/')
  await portalApi.getModelApiBase()
  finish(page({ baseUrl: '/stale/' }))
  await pending
  assert.equal(session.modelApiBase, baseUrl)
})

test('resolveDemoModeEnabled & resolveEffectiveMode handle explicit flags and dev/prod defaults', () => {
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: 'true', DEV: false, PROD: true }), true)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: '1', DEV: false, PROD: true }), true)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: ' TRUE ', DEV: false, PROD: true }), true)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: 'false', DEV: true, PROD: false }), false)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: '0', DEV: true, PROD: false }), false)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: ' FALSE ', DEV: true, PROD: false }), false)
  assert.equal(resolveDemoModeEnabled({ DEV: true, PROD: false }), true)
  assert.equal(resolveDemoModeEnabled({ DEV: false, PROD: true }), false)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: '', DEV: false, PROD: true }), false)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: '   ', DEV: true, PROD: false }), true)

  assert.equal(resolveEffectiveMode('demo', false), 'live')
  assert.equal(resolveEffectiveMode(null, false), 'live')
  assert.equal(resolveEffectiveMode('live', false), 'live')
  assert.equal(resolveEffectiveMode('demo', true), 'demo')
  assert.equal(resolveEffectiveMode(null, true), 'demo')
  assert.equal(resolveEffectiveMode('live', true), 'live')
})

test('portal client locks live mode without initializing demo state when VITE_ENABLE_DEMO_MODE=false and toggles when true', async () => {
  const prevEnv = process.env.VITE_ENABLE_DEMO_MODE
  try {
    // 1. Disabled: stale localStorage='demo' is ignored & overwritten, demo state stays null, setMode('demo') stays 'live'
    globalThis.localStorage = storage()
    globalThis.sessionStorage = storage()
    localStorage.setItem('llm_portal_mode', 'demo')
    process.env.VITE_ENABLE_DEMO_MODE = 'false'
    const locked = await import('../src/api/client.js?demo_switch=off')
    assert.equal(locked.DEMO_MODE_ENABLED, false)
    assert.equal(locked.session.mode, 'live')
    assert.equal(localStorage.getItem('llm_portal_mode'), 'live')
    assert.equal(locked.session.demo, null)
    assert.equal(locked.session.user, null)

    locked.setMode('demo')
    assert.equal(locked.session.mode, 'live')
    assert.equal(localStorage.getItem('llm_portal_mode'), 'live')
    assert.equal(locked.session.demo, null)
    assert.equal(locked.session.user, null)

    // 2. Enabled: allows switching freely between live and demo
    globalThis.localStorage = storage()
    globalThis.sessionStorage = storage()
    localStorage.setItem('llm_portal_mode', 'live')
    process.env.VITE_ENABLE_DEMO_MODE = 'true'
    const enabled = await import('../src/api/client.js?demo_switch=on')
    assert.equal(enabled.DEMO_MODE_ENABLED, true)
    assert.equal(enabled.session.mode, 'live')
    assert.ok(enabled.session.demo)

    enabled.setMode('demo')
    assert.equal(enabled.session.mode, 'demo')
    assert.equal(localStorage.getItem('llm_portal_mode'), 'demo')
    assert.ok(enabled.session.user)

    enabled.setMode('live')
    assert.equal(enabled.session.mode, 'live')
    assert.equal(localStorage.getItem('llm_portal_mode'), 'live')
  } finally {
    if (prevEnv === undefined) delete process.env.VITE_ENABLE_DEMO_MODE
    else process.env.VITE_ENABLE_DEMO_MODE = prevEnv
  }
})
