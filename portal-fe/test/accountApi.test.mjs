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

test('归档清单与原件下载沿用本人和团队范围，关闭个人记录只禁止下载', async t => {
  globalThis.localStorage = { getItem: () => 'live' }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  const { createObservabilityApi } = await import('../src/api/observability.js')
  const { createHttp } = await import('../src/api/http.js')
  const me = { id: 'member', teams: [{ id: 'team' }], showInferenceLogs: false }
  const owned = { id: 'entry', teamId: 'team', userId: 'member', keyId: '018b160e-05d1-7ac0-bb95-a11123456780', demoContent: 'fixture' }
  const demo = { me, archives: { team: [owned, { ...owned, id: 'peer', userId: 'other' }], other: [owned] } }
  const client = createObservabilityApi({ session: { mode: 'demo', user: me, demo } })
  assert.deepEqual((await client.listArchives('team', { keyId: owned.keyId })).items, [owned])
  await assert.rejects(client.downloadArchive('team', owned.id), { status: 404 })
  await client.setInferenceVisibility(true)
  await assert.rejects(client.listArchives('other'), { status: 404 })
  await assert.rejects(client.downloadArchive('other', owned.id), { status: 404 })
  await assert.rejects(client.downloadArchive('team', 'peer'), { status: 404 })
  assert.equal(await (await client.downloadArchive('team', owned.id)).blob.text(), 'fixture')

  const http = createHttp(null)
  const live = createObservabilityApi(http)
  const fetch = t.mock.method(globalThis, 'fetch', async () => page(null, 404, 'fixture-hidden'))
  await assert.rejects(live.downloadArchive('team', owned.id), { status: 404, httpStatus: 200, requestId: 'fixture-id' })
  assert.equal(fetch.mock.calls[0].arguments[0], '/portal/v1/api/account/teams/team/archives/entry/content')
  fetch.mock.mockImplementationOnce(async () => new Response('', { headers: { 'X-Archive-Complete': 'false' } }))
  const partial = await live.downloadArchive('team', owned.id)
  assert.equal(partial.archiveComplete, false)
  assert.equal(partial.blob.size, 0)
})

test('推理筛选只传公开参数与合法 Key ID，演示同样先按归属和筛选条件计算总数再分页', async t => {
  globalThis.localStorage = { getItem: () => 'live' }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  const { createObservabilityApi } = await import('../src/api/observability.js')
  const { createHttp } = await import('../src/api/http.js')
  const live = createObservabilityApi(createHttp(null))
  const keyId = '018b160e-05d1-7ac0-bb95-a11123456780'
  const request = { page: 2, size: 1, keyId: keyId.toUpperCase(), outcome: 'error', publicModel: 'vendor/chat + test',
    from: '2026-12-16T00:00:00Z', to: '2026-12-17T00:00:00Z' }
  const fetch = t.mock.method(globalThis, 'fetch', async () => page({ items: [], total: 0 }))
  await live.listInferenceLogs('team', { ...request, teamId: 'other', userId: 'peer', keyword: 'private', endpointId: 'internal' })
  const url = new URL(fetch.mock.calls[0].arguments[0], 'https://fixture.invalid')
  assert.equal(url.pathname, '/portal/v1/api/account/teams/team/inference-logs')
  assert.deepEqual(Object.fromEntries(url.searchParams), { ...request, keyId, page: '2', size: '1' })
  const secret = 'sk-' + 'x'.repeat(43)
  for (const input of [{ keyId: secret }, { publicModel: secret }, { publicModel: 'KEY="' + secret + '"' },
    { outcome: 'hidden' }, { keyId: '1-1-1-1-1' }]) {
    await assert.rejects(live.listInferenceLogs('team', input))
  }
  await assert.rejects(live.listArchives('team', { keyId: secret }))
  await assert.rejects(live.getInferenceLog('team', secret))
  assert.equal(fetch.mock.callCount(), 1)

  const user = { id: 'me', teams: [{ id: 'team' }], showInferenceLogs: true }
  const row = { teamId: 'team', userId: user.id, keyId, timestamp: '2026-12-16T01:00:00Z', publicModel: request.publicModel, httpStatus: 400 }
  const items = [
    { ...row, userId: 'peer' }, { ...row, teamId: 'other' }, { ...row, keyId: 'other' }, { ...row, publicModel: 'other' },
    { ...row, requestId: 'first' }, { ...row, requestId: 'ok', httpStatus: 302 },
    { ...row, requestId: 'unknown', httpStatus: -1 }, { ...row, requestId: 'last', httpStatus: 503 },
  ]
  const session = { mode: 'demo', user, demo: { inferenceLogs: { team: items } } }
  const client = createObservabilityApi({ session })
  const filtered = await client.listInferenceLogs('team', request)
  assert.equal(filtered.total, 2)
  assert.deepEqual(filtered.items.map(item => item.requestId), ['last'])
  for (const outcome of ['ok', 'unknown']) {
    const result = await client.listInferenceLogs('team', { ...request, page: 1, outcome })
    assert.equal(result.total, 1)
    assert.equal(result.items[0].requestId, outcome)
  }
  await assert.rejects(client.listInferenceLogs('other', request), { status: 404 })
  session.user.showInferenceLogs = false
  await assert.rejects(client.listInferenceLogs('team', request), { status: 404 })
})
