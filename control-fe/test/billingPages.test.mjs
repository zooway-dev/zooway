import assert from 'node:assert/strict'
import { test } from 'node:test'
import { useControlPage } from '../src/api/useControlPage.js'

function storage(entries = []) {
  const values = new Map(entries)
  return { getItem: key => values.get(key) ?? null, setItem: (key, value) => values.set(key, value), removeItem: key => values.delete(key) }
}

test('admin list requests send the selected page and details negotiate columns without changing evidence', async t => {
  globalThis.localStorage = storage([['llm_control_mode', 'live']])
  globalThis.sessionStorage = storage([['llm_control_accounts_token', 'test-session']])
  const { controlApi } = await import('../src/api/client.js')
  const paths = []
  const raw = { provider_custom_field: 'original' }
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    paths.push(path)
    if (path.endsWith('/bill-1')) {
      assert.equal(options.headers.Accept, 'application/vnd.llmgateway.control.v1+json')
      return Response.json({ code: 200, data: { requestId: 'bill-1', evidence: [raw] }, message: '' })
    }
    assert.equal(options.headers.Authorization, 'Bearer test-session')
    return Response.json({ code: 200, data: { page: 3, size: 5, total: 16, items: [{ requestId: 'bill-1' }] }, message: '' })
  })
  assert.equal((await controlApi.getBillingOpsPage('tasks', 3, 5, 'retry_pending')).total, 16)
  await controlApi.getPricingPage('cards', 'price/A', 3, 5)
  await controlApi.getAccountPage('teams', 3, 5)
  assert.deepEqual((await controlApi.getBillingRequest('bill-1')).evidence, [raw])
  const pending = await controlApi.listBillingRequests({ pendingOnly: true, teamId: 'team-a', status: 'missing_usage', page: 3, size: 5 })
  assert.equal(pending.total, 16)
  assert.deepEqual(paths, [
    '/admin/v1/api/billing/tasks?page=3&size=5&status=retry_pending', '/admin/v1/api/pricing/cards?page=3&size=5&id=price%2FA',
    '/admin/v1/api/accounts/teams?page=3&size=5', '/admin/v1/api/billing/requests/bill-1',
    '/admin/v1/api/billing/requests?page=3&size=5&pendingOnly=true&teamId=team-a&status=missing_usage',
  ])
})

test('a slow response to an older page cannot replace the visible list', async () => {
  const resolves = []
  const page = useControlPage(() => new Promise(resolve => resolves.push(resolve)), assert.fail)
  const first = page.load()
  const second = page.load()
  resolves[1]({ items: ['second page'], total: 21 })
  await second
  resolves[0]({ items: ['first page'], total: 20 })
  await first
  assert.deepEqual(page.items.value, ['second page'])
  assert.equal(page.total.value, 21)
})
