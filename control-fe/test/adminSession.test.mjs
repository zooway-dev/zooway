import assert from 'node:assert/strict'
import { test } from 'node:test'


function page(data, code = 200, message = '') {
  return Response.json({ code, data, message }, { headers: { 'X-Request-Id': 'fixture-id' } })
}

function storage() {
  const values = new Map()
  return { getItem: key => values.get(key) ?? null, setItem: (key, value) => values.set(key, value), removeItem: key => values.delete(key) }
}

test('live admission checks stored and submitted tokens against Control', async () => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  localStorage.setItem('llm_control_mode', 'live')
  sessionStorage.setItem('llm_control_accounts_token', 'stale')
  const { adminSession, setAdminMode, setAdminTokens, clearAdminSession } = await import('../src/api/client.js')
  const scopes = { accounting: { accounts: true, catalog: false }, catalog: { accounts: false, catalog: true } }
  globalThis.fetch = async (path, init) => {
    assert.equal(path, '/admin/v1/api/auth/session')
    const value = scopes[init.headers.Authorization.slice(7)]
    return value ? page(value) : page(null, 401, '请重新登录。')
  }
  assert.equal(adminSession.signedIn, false)
  await assert.rejects(setAdminMode('live'), { status: 401, httpStatus: 200, requestId: 'fixture-id' })
  assert.equal(sessionStorage.getItem('llm_control_accounts_token'), null)
  await assert.rejects(setAdminTokens('accounting', 'catalog'), { status: 401 })
  assert.equal(adminSession.signedIn, false)
  assert.equal(await setAdminTokens('catalog', 'accounting'), true)
  assert.equal(adminSession.signedIn, true)
  clearAdminSession()
  await setAdminTokens('catalog', '')
  assert.equal(adminSession.signedIn, true)
  clearAdminSession()
  globalThis.fetch = async () => new Response('<html></html>')
  await assert.rejects(setAdminTokens('', 'wrong-destination'), { status: 502, httpStatus: 200 })
  assert.equal(adminSession.signedIn, false)
})

test('an operator logs in without a bearer, uses their session, and signs it out', async t => {
  const { controlApi, adminSession, setAdminTokens, logoutAdmin } = await import('../src/api/client.js')
  const calls = []
  const scopes = { userId: 'member', login: 'alex', catalog: false, accounts: true }
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    calls.push([options.method, path])
    if (path === '/admin/v1/api/auth/login') {
      assert.equal(options.headers.Authorization, undefined)
      assert.deepEqual(JSON.parse(options.body), { login: 'alex', password: 'test-password' })
      return page({ ...scopes, sessionToken: 'personal' })
    }
    assert.equal(options.headers.Authorization, 'Bearer personal')
    if (options.method === 'DELETE') return page(null)
    return page(path === '/admin/v1/api/auth/session' ? scopes : [])
  })
  const login = await controlApi.loginOperator('alex', 'test-password')
  await setAdminTokens('', login.sessionToken)
  await controlApi.listOperatorAudit({ userId: 'member', before: 23 })
  await logoutAdmin()
  assert.equal(adminSession.signedIn, false)
  assert.equal(sessionStorage.getItem('llm_control_accounts_token'), null)
  assert.deepEqual(calls, [['POST', '/admin/v1/api/auth/login'], ['GET', '/admin/v1/api/auth/session'],
    ['GET', '/admin/v1/api/accounts/operator-audit?limit=50&userId=member&before=23'], ['DELETE', '/admin/v1/api/auth/session']])
})

test('the admin client distinguishes delivery failure from a broken Control connection', async t => {
  const { controlApi } = await import('../src/api/client.js')
  const replies = [
    page(null, 502, '投递失败'),
    Response.json({ code: 502, data: null, message: 'Control 离线' }, { status: 502, headers: { 'X-Request-Id': 'offline-id' } }),
  ]
  t.mock.method(globalThis, 'fetch', async () => replies.shift())
  await assert.rejects(controlApi.loginOperator('test', 'test'), { status: 502, httpStatus: 200, requestId: 'fixture-id', message: '投递失败' })
  await assert.rejects(controlApi.loginOperator('test', 'test'), { status: 502, httpStatus: 502, requestId: 'offline-id', message: 'Control 离线' })
})
