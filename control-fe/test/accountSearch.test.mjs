import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createAccountsApi } from '../src/api/accounts.js'

test('account selectors request one filtered page and propagate a denied search', async () => {
  const paths = []
  const result = { page: 2, size: 3, total: 1001, items: [{ id: 'selected' }] }
  const denied = Object.assign(new Error('Access denied'), { status: 403 })
  const api = createAccountsApi({
    adminSession: { mode: 'live' },
    liveRequest: async path => {
      paths.push(path)
      if (path.includes('/users?')) throw denied
      return result
    },
  })
  assert.deepEqual(await api.getAccountPage('teams', 2, 3, ' 上海 +/%_&page=7 '), result)
  await api.getAccountPage('teams', 1, 50, '  ')
  await assert.rejects(api.getAccountPage('users', 1, 50, 'Alice'), denied)
  await assert.rejects(api.getAccountPage('operators', 1, 50, 'Alice'))
  assert.deepEqual(paths, [
    '/accounts/teams?page=2&size=3&q=%E4%B8%8A%E6%B5%B7+%2B%2F%25_%26page%3D7',
    '/accounts/teams?page=1&size=50',
    '/accounts/users?page=1&size=50&q=Alice',
  ])
})

test('demo selectors filter visible fields before paging and keep newly created IDs searchable', async () => {
  const demo = {
    teams: Array.from({ length: 1000 }, (_, i) => ({ id: `team-${i}`, name: `Group ${i}` })),
    users: [
      { id: 'u-1', login: 'echo', displayName: '上海', status: 'disabled' },
      { id: 'u-2', login: 'gone', displayName: '上海', deleted: true },
    ],
  }
  const api = createAccountsApi({ adminSession: { mode: 'demo', demo }, liveRequest: assert.fail })
  const team = await api.createTeam({ name: 'Zeta %_ 1' })
  const user = await api.createUser({ login: 'Alpha', displayName: '上海', email: 'hidden@example.org' })
  const teams = await api.getAccountPage('teams', 1, 10, ' zETa %_ ')
  assert.equal(teams.total, 1)
  assert.equal(teams.items[0].id, team.id)
  const users = await api.getAccountPage('users', 2, 1, '上海')
  assert.equal(users.total, 2)
  assert.deepEqual(users.items, [demo.users[0]])
  assert.equal((await api.getAccountPage('users', 1, 5, 'LpH')).items[0].id, user.id)
  assert.equal((await api.getAccountPage('users', 1, 5, 'hidden')).total, 0)
  for (const [resource, id] of [['users', user.id], ['teams', team.id]]) {
    const match = await api.getAccountPage(resource, 1, 5, id.toUpperCase())
    assert.equal(match.total, 1)
    assert.equal(match.items[0].id, id)
    assert.equal((await api.getAccountPage(resource, 1, 5, id.slice(0, 12))).total, 0)
  }
})

test('team member candidates use the current team on every page without changing the general user directory', async () => {
  const api = createAccountsApi({ adminSession: { mode: 'live' }, liveRequest: path => path })
  assert.equal(await api.getAccountPage('users', 2, 50, 'name', 't-1'), '/accounts/users?page=2&size=50&q=name&availableForTeam=t-1')
  const state = {
    teams: [{ id: 't-1', members: [{ id: 'admin' }] }, { id: 't-2', members: [] }],
    users: [
      { id: 'admin', login: 'admin', status: 'active' },
      { id: 'inactive', login: 'other', status: 'disabled' },
      { id: 'candidate', login: 'name', status: 'active' },
    ],
  }
  const demo = createAccountsApi({ adminSession: { mode: 'demo', demo: state }, liveRequest: assert.fail })
  assert.deepEqual((await demo.getAccountPage('users', 1, 1, '', 't-1')).items.map(u => u.id), ['candidate'])
  assert.equal((await demo.getAccountPage('users', 1, 1, '', 't-2')).total, 2)
  assert.equal((await demo.getAccountPage('users', 1, 1)).total, 3)
  assert.equal((await demo.getAccountPage('users', 1, 1, 'admin', 'missing')).total, 0)
})

test('the saved team summary shows the intersection of explicit grants, audience and active endpoints', async () => {
  const granted = ['static', 'blocked', 'off', 'ok']
  const base = { groupIds: ['growth'], active: true, endpoints: [{ endpointId: 'e' }] }
  const state = {
    teams: [{ id: 'team', pricingGroup: 'growth', models: granted }],
    publications: [
      { ...base, publicModel: 'blocked', groupIds: ['other'] }, { ...base, publicModel: 'off', active: false },
      { ...base, publicModel: 'ok' }, { ...base, publicModel: 'not-granted' },
    ],
    endpoints: [{ id: 'e', enabled: true, protocols: ['openai-chat'] }],
  }
  const api = createAccountsApi({ adminSession: { mode: 'demo', demo: state }, liveRequest: assert.fail })
  const team = await api.getTeam('team')
  assert.deepEqual(team.effectiveModels, ['static', 'ok'])
  assert.deepEqual(team.models, granted)
  state.endpoints[0].enabled = false
  assert.deepEqual((await api.getTeam('team')).effectiveModels, ['static'])
})
