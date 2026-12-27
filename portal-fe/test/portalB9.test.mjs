import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import { reactive } from 'vue'
import { createAccountsApi } from '../src/api/accounts.js'
import { createObservabilityApi } from '../src/api/observability.js'
import { createBillingApi } from '../src/api/billing.js'
import { createDemoState } from '../src/api/demoData.js'

test('联系方式和密码共享提交行，移动端说明换行时提交按钮不被压断', () => {
  const settings = readFileSync(new URL('../src/views/SettingsView.vue', import.meta.url), 'utf8')
  assert.ok(settings.split('class="settings-contact-foot"').length >= 3)
  const rule = settings.split('.settings-contact-foot > .btn')[1]?.split('}')[0]
  assert.ok(rule?.includes('flex: none'))
})

test('联系字段清空发送空串，未改字段省略，null 保留，换邮箱带验证码', async () => {
  const payloads = []
  const api = createAccountsApi({
    session: reactive({ mode: 'live', token: 'fixture', authRevision: 1 }),
    liveFetch: async (path, request) => {
      if (path === '/account/me') return { teams: [] }
      assert.equal(path, '/account/me/contacts')
      assert.equal(request.method, 'PUT')
      payloads.push(JSON.parse(request.body))
    },
  })
  await api.updateContacts('', undefined)
  await api.updateContacts(undefined, '  ')
  await api.updateContacts(null, null)
  await api.updateContacts(' example@example.test ', undefined, ' proof ')
  assert.deepEqual(payloads, [{ email: '' }, { phone: '' }, { email: null, phone: null }, { email: 'example@example.test', code: 'proof' }])
})

test('改密不提交账号或裁剪密码，旧响应不清除新登录，已撤销的会话只清本机', async () => {
  const session = reactive({ mode: 'live', token: 'fixture', user: { id: 'me' }, authRevision: 1 })
  const changes = []
  const api = createAccountsApi({
    session,
    setToken: token => { session.token = token },
    liveFetch: async (path, request) => {
      assert.equal(path, '/account/me/password')
      assert.equal(request.method, 'PUT')
      changes.push(JSON.parse(request.body))
    },
  })
  const current = crypto.randomUUID()
  const next = ' ' + crypto.randomUUID() + ' '
  const stale = api.changePassword(current, next)
  session.authRevision++
  assert.equal(await stale, false)
  assert.equal(session.token, 'fixture')
  assert.equal(await api.changePassword(current, next), true)
  assert.deepEqual(changes.at(-1), { currentPassword: current, newPassword: next })
  await api.logout({ revoked: true })
  assert.equal(session.token, '')
  assert.equal(session.user, null)
})

test('任务只在本人范围请求汇总，旧后端忽略 scope 时不将全组明细归给本人', async () => {
  const paths = []
  const teamResult = { total: 1, items: [{ id: 'other' }] }
  const api = createObservabilityApi({
    session: { mode: 'live' },
    liveFetch: async path => { paths.push(path); return teamResult },
  })
  const own = await api.listTeamTasks('a', { scope: 'own', kind: 'batch', page: 2, size: 3, from: 'left', to: 'right' })
  assert.deepEqual(own, { supported: false, items: [] })
  assert.deepEqual(await api.listTeamTasks('a'), { supported: true, ...teamResult })
  assert.deepEqual(paths, [
    '/account/teams/a/tasks?page=2&size=3&scope=own&kind=batch&from=left&to=right',
    '/account/teams/a/tasks?page=1&size=10',
  ])
})

test('演示任务按本人、团队、类型和时间窗筛选，汇总不随分页截断', async () => {
  const demo = createDemoState()
  const api = createObservabilityApi({ session: { mode: 'demo', demo, user: demo.me } })
  const [team, second] = demo.me.teams
  const own = await api.listTeamTasks(team.id, { scope: 'own', size: 1 })
  assert.equal(own.items.length, 1)
  assert.equal(own.summary.reduce((sum, row) => sum + row.tasks, 0), 2)
  const filter = { scope: 'own', kind: 'media', to: own.items[0].createdAt }
  assert.equal((await api.listTeamTasks(team.id, filter)).total, 0)
  assert.equal((await api.listTeamTasks(second.id, { scope: 'own' })).total, 1)
  assert.equal((await api.listTeamTasks(second.id)).total, 2)
  await assert.rejects(api.listTeamTasks('foreign', { scope: 'own' }), { status: 404 })
})

test('门户费用汇总保持分币种的十进制字符串和待核空值', async () => {
  const settlements = [
    { currency: 'CNY', kind: 'debited', requests: 1, amount: '0.00000000000000000001' },
    { currency: 'USD', kind: 'receivable', requests: 1, amount: '0.00000000000000000002' },
    { currency: '', kind: 'pending', requests: 2, amount: null },
  ]
  const api = createBillingApi({
    session: { mode: 'live' },
    liveFetch: async path => {
      assert.equal(path, '/account/teams/a/billing/statement?from=start&to=end')
      return { settlements }
    },
  })
  assert.deepEqual((await api.getBillingStatement('a', 'start', 'end')).settlements, settlements)
})
