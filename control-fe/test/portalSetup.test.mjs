import assert from 'node:assert/strict'
import { beforeEach, test } from 'node:test'
import { createAccountsApi } from '../src/api/accounts.js'
import { createHttp } from '../src/api/http.js'

const endpoint = '/admin/v1/api/me/portal-password'
const okay = data => Response.json({ code: 200, message: '', data })
const current = '<current-password>', replacement = '<independent-password>'
const account = { userId: 'owner', accounts: true, portalPasswordConfigured: false, canSetPortalPassword: true }
const supplier = { userId: 'catalog-admin', catalog: true, portalPasswordConfigured: true }
const saved = new Map()
beforeEach(() => {
  saved.clear()
  globalThis.localStorage = globalThis.sessionStorage = {
    getItem: key => saved.get(key) ?? null,
    setItem: (key, value) => saved.set(key, value),
    removeItem: key => saved.delete(key),
  }
})

test('portal enrollment uses only the selected personal token and ignores older session refreshes', async t => {
  const http = createHttp(null)
  const api = createAccountsApi(http)
  const { adminSession: session } = http
  let waiting = false, release, submitted = 0
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    if (path.endsWith('/auth/session')) {
      if (options.headers.Authorization === 'Bearer <catalog>') return okay(supplier)
      return waiting ? new Promise(resolve => { release = resolve }) : okay(account)
    }
    assert.equal(path, endpoint)
    assert.equal(options.method, 'PUT')
    assert.equal(options.headers.Authorization, 'Bearer <accounts>')
    assert.deepEqual(JSON.parse(options.body), { currentPassword: current, newPassword: replacement })
    submitted++
    return okay(null)
  })
  await http.setAdminTokens('<catalog>', '<accounts>')
  assert.equal(session.portalPasswordConfigured, false)
  assert.equal(session.canSetPortalPassword, true)
  waiting = true
  const refresh = http.refreshAdminSession()
  assert.equal(await api.setPortalPassword(current, replacement), true)
  release(okay(account))
  await refresh
  assert.equal(session.portalPasswordConfigured, true)
  assert.equal(session.canSetPortalPassword, false)
  await assert.rejects(api.setPortalPassword(current, replacement))
  assert.equal(submitted, 1)
  assert.ok([...saved.values()].every(value => !value.includes(current) && !value.includes(replacement)))
  http.clearAdminSession()
  assert.equal(session.portalPasswordConfigured, null)
  assert.equal(session.canSetPortalPassword, false)
})

test('a failed recheck keeps the session, while an operator change discards late success and protects SSO', async t => {
  const http = createHttp(null)
  const api = createAccountsApi(http)
  let attempts = 0, release
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    if (path.endsWith('/auth/session')) return okay(options.headers.Authorization === 'Bearer <owner>' ? account :
      { userId: 'sso', permissions: ['security'], portalPasswordConfigured: false, canSetPortalPassword: false })
    if (++attempts === 1) return Response.json({ code: 400, message: 'Check your password', data: null })
    return new Promise(resolve => { release = resolve })
  })
  await http.setAdminTokens('', '<owner>')
  await assert.rejects(api.setPortalPassword(current, replacement), { status: 400 })
  assert.equal(http.adminSession.signedIn, true)
  const write = api.setPortalPassword(current, replacement)
  await http.setAdminTokens('', '<sso>')
  release(okay(null))
  assert.equal(await write, false)
  assert.equal(http.adminSession.portalPasswordConfigured, false)
  await assert.rejects(api.setPortalPassword(current, replacement))
  assert.equal(attempts, 2)
})
