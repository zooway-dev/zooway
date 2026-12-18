import assert from 'node:assert/strict'
import test from 'node:test'


function page(data, code = 200, message = '') {
  return Response.json({ code, data, message }, { headers: { 'X-Request-Id': 'fixture-id' } })
}

test('portal calls preserve the team, key scope, visibility and exact inference cursor', async t => {
  globalThis.localStorage = { getItem: () => 'live' }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  const { portalApi, session } = await import('../src/api/client.js')
  session.user = { id: 'member', showInferenceLogs: false }
  const calls = []
  const cursor = '9007199254740993'
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    calls.push(path)
    assert.equal(options.headers.Authorization, 'Bearer fixture-session')
    const url = new URL(path, 'http://localhost')
    if (url.pathname === '/portal/v1/api/account/me/inference-visibility') {
      assert.equal(options.method, 'PUT')
      return page(null)
    }
    if (url.pathname === '/portal/v1/api/account/keys') return page([{ id: 'mine', teamId: 'team' }])
    if (url.pathname.endsWith('/analytics/overview')) return page({
      byKey: [{ id: 'mine' }], modelTtftSeries: [{ key: 'model', label: 'model', values: [null, 0, 23] }],
    })
    if (!session.user.showInferenceLogs) return page(null, 404, '记录不存在。')
    if (url.pathname.endsWith('/inference-logs')) return page({ page: 2, size: 1, total: 2, items: [] })
    return page({ requestId: 'r/1', events: [], nextCursor: url.searchParams.get('after') === cursor ? null : cursor })
  })

  await portalApi.listKeys()
  await portalApi.listKeys({ teamId: 'team', scope: 'team' })
  const stats = await portalApi.getKeyScopedAnalytics('team', { keyIds: ['mine', 'peer'] })
  assert.deepEqual(stats.data.byKey, [{ id: 'mine' }])
  assert.deepEqual(stats.data.modelTtftSeries[0].values, [null, 0, 23])
  assert.deepEqual(calls.splice(0), ['/portal/v1/api/account/keys', '/portal/v1/api/account/keys?teamId=team&scope=team', '/portal/v1/api/account/keys?teamId=team',
    '/portal/v1/api/account/teams/team/analytics/overview?range=24h&keyIds=mine'])
  await portalApi.setInferenceVisibility(true)
  assert.equal(session.user.showInferenceLogs, true)
  assert.equal((await portalApi.listInferenceLogs('team', { page: 2, size: 1 })).total, 2)
  const first = await portalApi.getInferenceLog('team', 'r/1', { limit: 1 })
  const last = await portalApi.getInferenceLog('team', 'r/1', { after: first.nextCursor, limit: 1 })
  assert.equal(last.nextCursor, null)
  assert.deepEqual(calls.slice(-3), ['/portal/v1/api/account/teams/team/inference-logs?page=2&size=1',
    '/portal/v1/api/account/teams/team/inference-logs/r%2F1?after=0&limit=1',
    '/portal/v1/api/account/teams/team/inference-logs/r%2F1?after=' + cursor + '&limit=1'])
  await portalApi.setInferenceVisibility(false)
  await assert.rejects(portalApi.getInferenceLog('team', 'r/1', { after: cursor }), { status: 404, httpStatus: 200, requestId: 'fixture-id' })
})

test('a portal business 401 clears the current session and retains the request ID', async t => {
  globalThis.sessionStorage = { removeItem() {} }
  const { portalApi, session } = await import('../src/api/client.js')
  session.token = 'expired'
  session.activeTeamId = 'team'
  session.user = { id: 'member' }
  t.mock.method(globalThis, 'fetch', async () => page(null, 401, '请重新登录。'))
  await assert.rejects(portalApi.fetchMe(), { status: 401, httpStatus: 200, requestId: 'fixture-id', message: '请重新登录。' })
  assert.equal(session.token, '')
  assert.equal(session.user, null)
  assert.equal(session.activeTeamId, '')
})
