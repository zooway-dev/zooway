import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { createSSRApp, proxyRefs } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createHttp } from '../src/api/http.js'
import { firstSteps, readFirstSteps, tenantEvidence } from '../src/utils/firstSteps.js'
import { defaultLayout, navigationKey, operatorGuide, orderNavigation, pinnedItems, readNavigation } from '../src/utils/navigation.js'

const storage = new Map()
const location = { origin: 'https://example.invalid', pathname: '/control/', hash: '' }
const endpoint = '/admin/v1/api'
const response = data => Response.json({ code: 200, data, message: '' })
const scopes = ['operations', 'accounts', 'audit', 'finance', 'catalog', 'pricing', 'security']
const team = { id: 't', name: 'Tenant', diagnostic: false, effectiveModels: ['vendor/model'], billingMode: 'PREPAID' }
const bill = { requestId: 'req', teamId: 't', saleStatus: 'priced', saleCurrency: 'CNY', saleAmount: '0.00000001', purchases: [{ attempts: 2, pendingAttempts: 0 }] }
let vite, client, session, language

before(async () => {
  globalThis.localStorage = { getItem: key => storage.get(key) ?? null, setItem: (key, value) => storage.set(key, value) }
  globalThis.sessionStorage = { getItem: () => 'fixture', setItem() {}, removeItem() {} }
  globalThis.window = { location, scrollTo() {} }
  globalThis.document = { querySelector() { return null } }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()],
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  session = client.adminSession
  language = await vite.ssrLoadModule('/src/i18n/index.js')
})
after(async () => vite?.close())
beforeEach(() => {
  storage.clear()
  location.hash = '#/dashboard'
  Object.assign(session, { mode: 'live', userId: 'operator-one', permissions: [...scopes], signedIn: true, sitePreset: '' })
  language.setLocale('zh-CN')
})

async function render(path, props = {}, configure = () => {}) {
  const view = (await vite.ssrLoadModule('/src/' + path + '.vue')).default
  let page
  const app = createSSRApp({
    ...view,
    setup(input, ctx) {
      const bindings = view.setup(input, ctx)
      page = proxyRefs(bindings)
      configure(page)
      return bindings
    },
  }, props)
  const html = await renderToString(app)
  return { page, html }
}

test('every operator inherits the server preset and a late session read cannot undo an explicit save', async t => {
  const http = createHttp(null)
  const api = { userId: 'operator', permissions: ['audit'], sitePreset: 'internal' }
  let delay, release
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    calls.push([path, init.method, init.body])
    if (path.endsWith('/session')) {
      if (delay) return new Promise(done => { release = done })
      return response(api)
    }
    return response({ sitePreset: 'b2b' })
  })
  await http.setAdminTokens('', 'fixture')
  assert.equal(http.adminSession.sitePreset, 'internal')
  await assert.rejects(http.saveSitePreset('b2b'))
  assert.equal(calls.length, 1)
  api.permissions = ['operations']
  api.sitePreset = 'unsupported'
  await http.refreshAdminSession()
  assert.equal(http.adminSession.sitePreset, '')
  await assert.rejects(http.saveSitePreset('unsupported'))
  delay = true
  const oldRead = http.refreshAdminSession()
  assert.equal(await http.saveSitePreset('b2b'), true)
  assert.deepEqual(calls.at(-1), [endpoint + '/settings/site/preset', 'PUT', '{"sitePreset":"b2b"}'])
  release(response({ ...api, sitePreset: 'internal' }))
  await oldRead
  assert.equal(http.adminSession.sitePreset, 'b2b')
  http.clearAdminSession()
  assert.equal(http.adminSession.sitePreset, '')
})

test('demo site choice never writes to a real host or crosses into live sessions', async t => {
  t.mock.method(globalThis, 'fetch', async () => { throw new Error('unexpected network request') })
  globalThis.sessionStorage.getItem = () => null
  t.after(() => { globalThis.sessionStorage.getItem = () => 'fixture' })
  const http = createHttp({ createControlDemoState: () => ({}) })
  await http.setAdminMode('demo')
  await http.saveSitePreset('b2c')
  assert.equal(http.adminSession.sitePreset, 'b2c')
  await http.setAdminMode('live')
  assert.equal(http.adminSession.sitePreset, '')
  await http.setAdminMode('demo')
  assert.equal(http.adminSession.sitePreset, 'b2c')
})

test('all presets keep the complete permitted set once, including new routes, and preserve route filters when folded', async () => {
  location.hash = '#/billing?tab=rechargeOrders&teamId=owner'
  session.sitePreset = 'b2b'
  const { page } = await render('App')
  const groups = page.allowedGroups
  const expected = [...page.permittedRouteIds].sort()
  for (const [preset, first] of [['internal', 'organization'], ['b2b', 'customers'], ['b2c', 'retail']]) {
    const layout = orderNavigation(groups, preset)
    assert.deepEqual(layout.slice(0, 2).map(group => group.id), ['home', first])
    assert.deepEqual(layout.flatMap(group => group.items.map(item => item.id)).sort(), expected)
    assert.ok(layout.some(group => group.folded))
  }
  assert.equal(orderNavigation(groups, ''), groups)
  assert.equal(orderNavigation(groups, 'full'), groups)
  const future = [...groups, { id: 'future', title: 'Future', items: [{ id: 'new-page' }] }]
  assert.ok(orderNavigation(future, 'internal').at(-1).items.some(item => item.id === 'new-page'))
  const settlement = page.layoutGroups.find(group => group.id === 'settlement')
  page.toggleGroup(settlement)
  assert.equal(page.folded(settlement), true)
  assert.equal(page.route, 'billing')
  assert.deepEqual(page.routeContext, { tab: 'rechargeOrders', teamId: 'owner' })
  page.togglePin('billing')
  assert.deepEqual(page.navGroups[0].items.map(item => item.id), ['dashboard', 'billing'])
  assert.equal(page.navGroups.flatMap(g => g.items).filter(item => item.id === 'billing').length, 1)
})

test('single-scope operators only see destinations that permit their page reads', async () => {
  const cases = {
    finance: ['billing', 'growth'],
    operations: ['alerts', 'growth', 'settings', 'storage'],
    audit: ['analytics', 'cost', 'cluster', 'observability', 'alerts', 'catalog', 'pricing', 'billing', 'settings'],
    accounts: ['accounts', 'settings'],
    catalog: ['catalog', 'routing', 'concurrency', 'outbound', 'playground', 'settings'],
    pricing: ['pricing'],
    security: ['identity', 'settings'],
  }
  assert.deepEqual(Object.keys(cases).sort(), [...client.ALL_ADMIN_SCOPES].sort())
  const { page: full } = await render('App')
  const destinations = new Set(['dashboard', ...Object.values(cases).flat()])
  assert.deepEqual(new Set(full.rawNavGroups.flatMap(group => group.items.map(item => item.id))), destinations)
  for (const [scope, routes] of Object.entries(cases)) {
    session.permissions = [scope]
    const allowed = ['dashboard', ...routes].sort()
    const { page } = await render('App')
    assert.deepEqual([...page.permittedRouteIds].sort(), allowed, scope)
    for (const preset of ['full', 'b2b', 'b2c', 'internal']) {
      session.sitePreset = preset
      assert.deepEqual(page.navGroups.flatMap(group => group.items.map(item => item.id)).sort(), allowed)
    }
  }
})

test('finance and operations cannot enter an unreadable page through a saved link', async () => {
  for (const [scope, denied] of [['finance', ['accounts', 'cost', 'storage']], ['operations', ['billing', 'analytics', 'cluster']]]) {
    session.permissions = [scope]
    for (const id of denied) {
      location.hash = '#/' + id
      const { page } = await render('App')
      assert.equal(page.route, 'dashboard', scope + '/' + id)
    }
  }
  session.permissions = ['finance', 'operations', 'audit', 'accounts']
  location.hash = '#/billing'
  const { page } = await render('App')
  assert.equal(page.route, 'billing')
  for (const id of ['analytics', 'cluster', 'cost', 'storage', 'accounts']) assert.ok(page.permittedRouteIds.has(id))
})

test('a revoked page cannot be reopened from a stored pin or direct hash, even in full mode', async () => {
  session.permissions = ['accounts']
  session.sitePreset = 'full'
  location.hash = '#/billing?tab=rechargeOrders'
  storage.set(navigationKey(location, session), JSON.stringify({ pins: ['billing', 'billing', 'accounts', 'stale'], folds: { commerce: true } }))
  const { page } = await render('App')
  assert.equal(page.route, 'dashboard')
  assert.equal(page.permittedRouteIds.has('billing'), false)
  assert.deepEqual(pinnedItems(page.allowedGroups, page.preferences.pins).map(item => item.id), ['accounts'])
  assert.deepEqual(page.navGroups[0].items.map(item => item.id), ['dashboard', 'accounts'])
})

test('browser preferences are scoped to site, operator and real/demo mode, and reset does not change the site preset', () => {
  const key = navigationKey(location, session)
  storage.set(key, JSON.stringify({ collapsed: true, pins: ['billing'], folds: { security: true }, later: true }))
  assert.equal(readNavigation(key).collapsed, true)
  for (const other of [
    navigationKey(location, { ...session, mode: 'demo' }),
    navigationKey(location, { ...session, userId: 'different-operator' }),
    navigationKey({ ...location, pathname: '/another/' }, session),
    navigationKey({ ...location, origin: 'https://different.invalid' }, session),
  ]) assert.deepEqual(readNavigation(other).pins, [])
  assert.equal(navigationKey(location, { ...session, userId: '' }), '')
  assert.deepEqual(Object.assign(readNavigation(key), defaultLayout()), { ...defaultLayout(), later: true, paused: false, seen: [] })
  storage.set(key, 'broken')
  assert.deepEqual(readNavigation(key).folds, {})
})

test('dashboard scopes requests and retail counters by current grants, preserving important alerts', async t => {
  session.sitePreset = 'b2c'
  session.permissions = ['accounts']
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    if (init.method !== 'GET') throw new Error('read-only')
    const url = new URL(path, location.origin)
    calls.push(url.pathname + url.search)
    if (path.includes('/alerts/overview')) return response({ history: [{ severity: 'danger' }] })
    return response({ total: 2, items: [] })
  })
  const { page } = await render('views/DashboardView')
  await page.load()
  assert.deepEqual(calls, [endpoint + '/accounts/users?page=1&size=1'])
  assert.equal(page.users, 2)
  calls.length = 0
  session.permissions = ['operations']
  await page.load()
  assert.deepEqual(calls, [endpoint + '/alerts/overview'])
  assert.equal(page.users, null)
  assert.equal(page.severe, 1)
  calls.length = 0
  session.permissions = ['finance']
  await page.load()
  assert.ok(calls.some(url => url.includes('/billing/recharge/orders?') && url.includes('status=paid')))
  assert.ok(!calls.some(url => url.includes('/dashboard/summary')))
  calls.length = 0
  session.permissions = ['catalog']
  await page.load()
  assert.equal(page.hasMetrics, false)
  assert.deepEqual(calls, [])
})

test('a shared token without a user ID does not retain the previous session’s team or navigation', async () => {
  session.userId = ''
  await render('App', {}, page => {
    page.guideTeam = 'previous'
    page.togglePin('accounts')
    assert.deepEqual(page.preferences.pins, ['accounts'])
    session.signedIn = false
    session.signedIn = true
    assert.equal(page.guideTeam, '')
    assert.deepEqual(page.preferences.pins, [])
  })
  assert.equal(storage.has(''), false)
})

test('no diagnostic, unknown or stale team can prove a tenant call, and checks only read allowed sources', async () => {
  const checks = { ...session, sitePreset: 'b2b', permissions: ['accounts'] }
  const api = { async getTeam() { return { ...team, diagnostic: true } } }
  const result = await readFirstSteps(api, checks, 't', () => true)
  assert.equal(result.team.diagnostic, true)
  assert.deepEqual(tenantEvidence({ ...result, bills: { items: [bill] } }), {})
  api.getTeam = async () => ({ ...team, diagnostic: undefined })
  assert.equal((await readFirstSteps(api, checks, 't', () => true)).incomplete, true)
  api.getTeam = async () => team
  await readFirstSteps(api, checks, 't', () => false)
  api.getTeamKeyPage = async () => ({ total: 2 })
  const entitled = await readFirstSteps(api, checks, 't', () => true)
  assert.equal(entitled.keys.total, 2)
  assert.equal(entitled.wallet, undefined)
  assert.equal(entitled.bills, undefined)
  assert.equal(entitled.quote, undefined)
})

test('retail confirms wallet credits and debits by ID, and distinguishes test payments and unrelated charges', () => {
  const order = { orderId: 'order-one', status: 'paid', teamId: team.id, amount: '1.00', currency: 'CNY' }
  const data = { team, orders: { items: [order] }, bills: { items: [bill] }, entries: [] }
  assert.equal(tenantEvidence(data).paid, undefined)
  assert.equal(tenantEvidence(data).charged, undefined)
  data.entries = [{ kind: 'recharge', currency: 'CNY', amount: '1', reference: order.orderId }, { kind: 'sale', currency: 'CNY', amount: '-0.00000001', requestId: 'other' }]
  order.creemTestMode = true
  assert.equal(tenantEvidence(data).paid, undefined)
  order.creemTestMode = false
  assert.equal(tenantEvidence(data).paid, order)
  assert.equal(tenantEvidence(data).charged, undefined)
  data.entries[1].requestId = bill.requestId
  const steps = firstSteps('b2c', data, scopes)
  assert.ok(steps[2].ok && steps[3].ok)
  assert.equal(steps[3].link[1].requestId, bill.requestId)
  data.entries = [{ ...data.entries[0], amount: '1.00000001' }, { kind: 'sale', request_id: bill.requestId, amount: '-0.000000010', currency: 'CNY' }]
  assert.equal(tenantEvidence(data).paid, undefined)
  assert.equal(tenantEvidence(data).charged, bill)
  data.entries[1].currency = 'USD'
  assert.equal(tenantEvidence(data).charged, undefined)
  data.entries[1].currency = 'CNY'
  data.entries[1].amount = '-0.00000002'
  assert.equal(tenantEvidence(data).charged, undefined)
  data.entries[1].amount = '0'
  assert.equal(tenantEvidence(data).charged, undefined)
  data.bills.items = [{ ...bill, teamId: 'other' }]
  assert.equal(tenantEvidence(data).usage, undefined)
})

test('contract, team key and settlement evidence are independent, including pending upstream attempts', () => {
  const data = { team, keys: { total: 1 }, bills: { items: [bill] }, wallet: { billingMode: 'PREPAID', available: '0.00000001' } }
  assert.equal(firstSteps('internal', data, scopes)[2].ok, true)
  assert.equal(firstSteps('internal', data, scopes)[3].ok, true)
  assert.deepEqual(firstSteps('b2b', data, scopes).map(s => s.ok), [false, true, true, true])
  data.bills.items = [{ ...bill, purchases: [{ attempts: 2, pendingAttempts: 1 }] }]
  data.wallet.available = '0'
  assert.deepEqual(firstSteps('b2b', data, scopes).map(s => s.ok), [false, false, true, false])
  data.team = { ...team, billingMode: 'POSTPAID' }
  data.wallet = { billingMode: 'POSTPAID', creditLimit: '100.00000001', creditUsed: '100' }
  assert.equal(firstSteps('b2b', data, scopes)[1].ok, true)
  data.wallet.creditLimit = '100'
  assert.equal(firstSteps('b2b', data, scopes)[1].ok, false)
  assert.equal(firstSteps('internal', data, ['catalog'])[3].link, false)
})

test('the site chooser and help links switch language without changing the choice or adding private query fields', async () => {
  const { page } = await render('components/navigation/SitePresetChooser')
  page.selected = 'b2b'
  language.setLocale('en')
  assert.equal(page.options[1].label, 'Business customers (B2B)')
  assert.equal(page.selected, 'b2b')
  assert.ok(operatorGuide('en', 'b2b').endsWith('deployment.md#operator-b2b'))
  assert.ok(operatorGuide('zh-CN', 'b2c').endsWith('deployment.zh-CN.md#operator-b2c'))
  assert.ok(operatorGuide('en', 'full').endsWith('#operator-guide'))
  assert.ok(!operatorGuide('en', 'arbitrary&teamId=private').includes('private'))
})

test('settings uses paginated account lookup only when allowed and preserves manual historical IDs', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.method, 'GET')
    calls.push(new URL(url, location.origin))
    return response({ items: [{ id: 'last-user', login: 'last', displayName: 'Last', email: 'hidden' }], total: 1001 })
  })
  session.permissions = ['audit']
  const { page } = await render('views/PlatformSettingsView', { initialFilter: { tab: 'audit' } })
  assert.equal(page.tab, 'audit')
  assert.equal(page.portalUsers, undefined)
  page.changeTargetType('user')
  assert.equal(page.targetPage, undefined)
  page.changeTargetType('endpoint')
  assert.equal(typeof page.targetPage, 'function')
  page.auditFilter.targetId = 'retired-endpoint'
  await page.loadAudit()
  assert.equal(calls[0].searchParams.get('targetId'), 'retired-endpoint')
  session.permissions.push('accounts')
  assert.deepEqual((await page.portalUsers({ page: 21, size: 50, q: 'last' })).items, [{ id: 'last-user', name: 'last · Last' }])
  assert.equal(calls.at(-1).searchParams.get('page'), '21')
  page.changeTargetType('api_key')
  assert.equal(page.auditFilter.targetId, '')
  page.changeAuditTeam('team-a')
  assert.equal(typeof page.targetPage, 'function')
  page.auditFilter.targetId = 'revoked'
  page.changeAuditTeam('team-b')
  assert.equal(page.auditFilter.targetId, '')
  assert.equal((await render('views/PlatformSettingsView', { initialFilter: { tab: 'navigation' } })).page.tab, 'navigation')
})

test('audit ignores a late prior search and does not append a cursor to a different scope', async t => {
  const { page } = await render('views/PlatformSettingsView', { initialFilter: { tab: 'audit' } })
  let finish
  const pending = new Promise(done => { finish = done })
  let calls = 0
  t.mock.method(client.controlApi, 'listOperatorAudit', async filters => {
    ++calls
    if (filters.teamId === 'prior') return pending
    return [{ id: 2 }]
  })
  page.changeAuditTeam('prior')
  const previous = page.loadAudit()
  page.changeAuditTeam('current')
  await page.loadAudit()
  finish(Array.from({ length: 50 }, (_, index) => ({ id: 51 + index })))
  await previous
  assert.equal(page.auditHasMore, false)
  assert.deepEqual(page.auditRows, [{ id: 2 }])
  await page.loadAudit(false)
  assert.equal(calls, 2)
})
