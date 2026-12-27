import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs, ref } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'

let vite, client, costs, routing
const api = '/admin/v1/api'
const response = data => Response.json({ code: 200, message: '', data })

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session', removeItem() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  costs = (await vite.ssrLoadModule('/src/views/CostAnalyticsView.vue')).default
  routing = (await vite.ssrLoadModule('/src/views/RoutingPolicyView.vue')).default
})
beforeEach(() => {
  client.adminSession.mode = 'live'
  client.adminSession.permissions = ['audit', 'catalog']
})
after(async () => vite?.close())

async function render(view, init = () => {}, props = {}, packages) {
  let page
  const app = createSSRApp({
    ...view,
    setup(props, ctx) {
      const bindings = view.setup(props, ctx)
      page = proxyRefs(bindings)
      init(page)
      return bindings
    },
  }, props)
  if (packages) {
    const { workspaceKey } = await vite.ssrLoadModule('/src/utils/workspace.js')
    app.provide(workspaceKey, ref(packages))
  }
  const html = await renderToString(app)
  return { page, html }
}

test('internal costs distinguish missing and zero prices and hide sales, contract and route fields in both languages', async t => {
  const { locale } = await vite.ssrLoadModule('/src/i18n/index.js')
  const initialPreset = client.adminSession.sitePreset
  const initialLocale = locale.value
  t.after(() => {
    client.adminSession.sitePreset = initialPreset
    locale.value = initialLocale
  })
  client.adminSession.sitePreset = 'internal'
  const unpriced = { defaultZeroAttempts: 1, requests: 1, cost: null, profit: null, marginPct: null }
  const team = { ...unpriced, diagnosticTeam: true, teamId: 'system-test', pricingTag: 'private-tag', tier: 'KA' }
  const report = {
    currency: 'CNY', summary: unpriced, dailyTrend: [{ ...unpriced, day: '2026-01-01' }],
    byTeam: [team], byKey: [{ ...team, keyId: 'private-key', keyName: 'private-alias' }],
    byUser: [{ ...team, keyCount: 1, tokens: 112, topModel: 'private-model', topTrialModel: 'sample-chat' }],
    byModelCost: [{ ...unpriced, publicModel: 'private-model', trialModel: 'sample-chat' }],
    byProviderCost: [{ ...unpriced, providerId: 'private-provider', providerName: 'Sample supplier', endpoints: 'private-route', sharePct: null }],
  }
  for (const [language, pending] of [['zh-CN', '成本待补'], ['en', 'Awaiting price']]) {
    locale.value = language
    for (const tab of ['key', 'user', 'model', 'provider']) {
      const { html, page } = await render(costs, p => { p.cost = report; p.subTab = tab }, {}, { contracts: false, routing: false })
      assert.ok(html.split(pending).length >= 4, tab)
      for (const text of ['private-', '¥0.00', 'null%', 'undefined%', '毛利', 'Gross profit', '客户分级', 'Customer tier', '营业收入', 'Revenue']) {
        assert.ok(!html.includes(text), text)
      }
      assert.deepEqual(page.trendSeries.map(s => s.key), ['cost'])
      assert.deepEqual(page.trendSeries[0].values, [null])
      assert.equal(page.purchaseLabel({ cost: '0.000000', defaultZeroAttempts: 0, requests: 1 }), '¥0.00')
      if (tab === 'provider') assert.ok(html.includes('Sample supplier'))
      if (tab === 'model' || tab === 'user') assert.ok(html.includes('sample-chat'))
    }
  }
})

test('cost allocation restores the linked range and exports the exact matching rows across pages', async t => {
  const from = '2026-11-24T12:01:17.032Z'
  const to = '2026-11-25T04:33:01.814Z'
  const initialFilter = { from, to, teamId: 'team-a', model: 'model-a', requestId: 'request-a' }
  const { page } = await render(costs, () => {}, { initialFilter })
  const calls = []
  const report = { from, to, currency: 'USD', byKey: [
    { keyId: 'key-1', teamId: 'team-a', keyName: 'rotation', deleted: true, keyPrefix: 'sk-dev-api-abc1••••xxxx' },
    { keyId: 'key-2', teamId: 'team-a', keyName: 'rotation', deleted: false, keyPrefix: 'sk-dev-api-abc2••••xxxx' },
  ] }
  t.mock.method(globalThis, 'fetch', async url => {
    calls.push(new URL(url, 'http://fixture.local'))
    if (url.includes('/export?')) return new Response('keyId\nkey-1\nkey-2', { headers: { 'Content-Type': 'text/csv' } })
    return response(report)
  })
  page.currencyFilter = 'USD'
  page.orgTeamIdFilter = 'dept'
  page.tag = 'sk-dev-api-'
  page.subPageSize = 1
  await page.loadOrgOptions()
  await page.load()
  assert.equal(page.activeSubRows.length, 2)
  assert.equal(page.pagedSubRows.length, 1)
  assert.deepEqual(page.context({ keyId: 'key-1' }), { ...initialFilter, keyId: 'key-1' })
  await page.exportKeys()
  assert.deepEqual(calls.map(url => url.pathname), [api + '/analytics/cost', api + '/analytics/cost/keys/export'])
  for (const url of calls) {
    assert.deepEqual(Object.fromEntries(url.searchParams), {
      from, to, teamId: 'team-a', orgTeamId: 'dept', publicModel: 'model-a', currency: 'USD', keyTag: 'dev-api',
    })
  }
  page.tag = 'different'
  await page.exportKeys()
  assert.equal(calls.length, 2)
  const { html } = await render(costs, p => {
    p.cost = { ...report, byKey: [...report.byKey,
      { keyId: 'hidden-id', keyName: 'private alias', playground: true, keyPrefix: 'private prefix' },
      { keyId: null, keyName: '未归属 Key' },
    ] }
  })
  for (const label of ['按 API Key 分摊', '已撤销', '在线体验', '未归属 Key', '采购成本 (USD)']) assert.ok(html.includes(label))
  assert.equal(html.includes('private alias') || html.includes('private prefix'), false)
})

const draft = { id: 'pool-1', businessId: 'support', publicModel: 'model-a', teamId: 'team-a', api: 'openai-chat', endpoints: ['a'] }
const allowed = { allowed: true, scope: 'publication', endpoints: ['a', 'b'] }
const denied = { allowed: false, scope: 'none', endpoints: [] }
const impact = {
  legacyCalls: 35, newlyDeniedCalls: 32, unknownCalls: 4, platformDefaultLost: true,
  samples: [
    { kind: 'draft', businessId: 'support', before: denied, after: { ...allowed, poolId: 'pool-1', scope: 'team' } },
    { kind: 'other', businessId: 'other-1', before: denied, after: denied },
    { kind: 'legacy', businessId: null, before: allowed, after: denied },
  ],
}

test('a named pool must preview the latest draft, confirm the risk and send only one identical save', async t => {
  const path = api + '/accounts/business-pools/pool-1'
  const writes = []
  const { page } = await render(routing, p => p.openPoolModal(draft))
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    if (options.method === 'GET') return response([])
    writes.push({ url, method: options.method, body: JSON.parse(options.body) })
    return response(url.endsWith('/preview') ? impact : null)
  })
  await Promise.all([page.savePool(), page.savePool()])
  assert.equal(page.needsConsent, true)
  await page.savePool()
  assert.equal(writes.length, 1)
  page.poolForm.endpointsText = 'b, a'
  assert.equal(page.preview, null)
  await page.savePool()
  assert.equal(writes.length, 2)
  page.riskAccepted = true
  await Promise.all([page.savePool(), page.savePool()])
  assert.deepEqual(writes.map(w => [w.method, w.url]), [['POST', path + '/preview'], ['POST', path + '/preview'], ['PUT', path]])
  assert.deepEqual(writes[2].body, writes[1].body)
  assert.deepEqual(writes[2].body.endpoints, ['b', 'a'])
  const { html } = await render(routing, p => {
    p.openPoolModal(draft)
    p.previewReceipt = { stamp: p.draftStamp, result: impact }
  })
  for (const label of ['未传标识的老客户端', '其他未配置业务', '命中本池', '建议先补默认池', '确认拒绝风险']) assert.ok(html.includes(label))
})

test('a stale or incomplete impact never enables saving', async t => {
  let resolvePreview
  const { page } = await render(routing, p => p.openPoolModal(draft))
  const methods = []
  t.mock.method(globalThis, 'fetch', async (_, options) => {
    methods.push(options.method)
    if (methods.length === 1) return new Promise(resolve => { resolvePreview = resolve })
    return response({ samples: [] })
  })
  const inFlight = page.savePool()
  page.poolForm.businessId = 'changed'
  resolvePreview(response(impact))
  await inFlight
  assert.equal(page.preview, null)
  await page.savePool()
  assert.ok(page.previewError.includes('不完整'))
  assert.deepEqual(methods, ['POST', 'POST'])
})

test('editing a default previews lost coverage separately and does not label unknown calls as zero', async t => {
  const original = { ...draft, businessId: null }
  const result = {
    samples: impact.samples.map(sample => ({ ...sample, before: allowed, after: allowed })),
    legacyCalls: null, newlyDeniedCalls: null, unknownCalls: 3, platformDefaultLost: false,
    previousDefaultLost: { publicModel: draft.publicModel, api: draft.api, teamId: draft.teamId, newlyDeniedCalls: 2 },
  }
  const { page } = await render(routing, p => p.openPoolModal(original))
  page.poolForm.teamId = 'team-b'
  page.poolForm.api = 'openai-embeddings'
  const methods = []
  t.mock.method(globalThis, 'fetch', async (_, options) => {
    methods.push(options.method)
    return response(result)
  })
  await page.savePool()
  assert.equal(page.needsConsent, true)
  await page.savePool()
  assert.deepEqual(methods, ['POST'])
  const { html } = await render(routing, p => {
    p.openPoolModal(original)
    p.previewReceipt = { stamp: p.draftStamp, result }
  })
  for (const label of ['原默认池失效', '团队 team-a', '无法统计未传业务标识', '新增拒绝 2 次']) assert.ok(html.includes(label), label)
  page.previewReceipt = { stamp: page.draftStamp, result: { ...result, previousDefaultLost: null, teamOverrideLost: true } }
  assert.equal(page.needsConsent, true)
})

test('offline samples support tagged allocations, CSV and a non-mutating pool preview', async t => {
  client.adminSession.mode = 'demo'
  const demo = (await vite.ssrLoadModule('/src/api/demoData.js')).createControlDemoState()
  client.adminSession.demo = demo
  t.mock.method(globalThis, 'fetch', () => assert.fail('demo must not reach a network'))
  const { data } = await client.controlApi.getCostAnalytics({ keyTag: 'support-chat' })
  assert.equal(data.byKey.length, 2)
  assert.equal(data.byTeam.length, 1)
  const csv = await client.controlApi.exportCostKeys({ currency: 'CNY' }, data.byKey)
  assert.equal((await csv.blob.text()).trimEnd().split('\n').length, 3)
  const { data: all } = await client.controlApi.getCostAnalytics()
  for (const row of all.byKey.filter(row => row.keyId)) {
    const { data: detail } = await client.controlApi.getAnalytics({ teamId: row.teamId, keyId: row.keyId })
    assert.ok(detail.filterOptions.teams.some(t => t.id === row.teamId))
    assert.deepEqual(detail.byKey.map(k => [k.teamId, k.id, k.name, k.prefix]), [[row.teamId, row.keyId, row.keyName, row.keyPrefix]])
  }
  const before = JSON.stringify(demo.businessPools)
  assert.equal((await client.controlApi.previewBusinessPool(draft.id, draft)).samples.length, 3)
  assert.equal(JSON.stringify(demo.businessPools), before)
})

test('historical costs keep distinct parent versions and expose an ID when the snapshot is missing', async () => {
  const first = { id: 'team-a', orgVersionId: 'v1', parentTeamId: 'root', parentTeamName: '甲原部门',
    orgAttribution: 'historical', costCenter: 'CC-A', name: '甲原名', active: false, billingMode: 'PREPAID', cost: '100' }
  const next = { ...first, parentTeamName: '甲部门新名', cost: '30' }
  const unknown = { id: 'without-version', orgAttribution: 'missing', cost: '20' }
  const { page, html } = await render(costs, state => {
    state.orgTeams = [{ id: unknown.id, name: '现部门', costCenter: 'CC-NOW' }]
    state.cost = { orgAttribution: 'historical', byTeam: [first, next, unknown] }
  })
  for (const label of ['按受理时组织归属', '已停用', '甲原部门', '甲原名', '甲部门新名', 'CC-A', '缺少受理时组织快照', unknown.id]) {
    assert.ok(html.includes(label), label)
  }
  assert.notEqual(page.versionKey(first), page.versionKey(next))
  assert.ok(!page.orgDetail(unknown).includes('CC-NOW'))
  page.teamQuery = 'CC-A'
  assert.equal(page.filteredTeams.length, 2)
})

test('handover is read-only, includes administrators beyond the visible page and never copies purchase or secret fields', async t => {
  const delivery = (await vite.ssrLoadModule('/src/components/TeamHandover.vue')).default
  client.adminSession.permissions = ['accounts', 'catalog', 'operations', 'pricing', 'finance']
  client.adminSession.timeZone = 'Asia/Shanghai'
  const team = { id: 'sample', name: '测试企业', membersTruncated: true, billingMode: 'POSTPAID',
    models: ['model-a', 'not-entitled'], password: '<private>', expiresAt: '2099-01-01T00:00:00Z' }
  const preview = { teamId: 'sample', models: [
    { publicModel: 'not-entitled', authorized: false },
    { publicModel: 'model-a', authorized: true, apis: [{ api: 'openai-chat',
      endpoints: [{ purchaseAmount: '11.0001', apiKey: '<private>' }] }] },
  ] }
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, method: init.method })
    if (url.endsWith('/teams/sample')) return response(team)
    if (url.endsWith('/wallets/sample')) return response({ billingMode: 'POSTPAID', creditCurrency: 'USD', creditLimit: '123.000000000000000001', creditUsed: '4' })
    if (url.endsWith('/customer-rate-limits')) return response({ rpmLimit: 0, tpmLimit: -1 })
    if (url.endsWith('/customer-concurrency-limits')) return response([
      { scope: 'team', teamId: 'sample', limit: 5 }, { scope: 'team', teamId: 'other', limit: 9999 },
      { scope: 'api_key', teamId: 'sample', target: '<private>', limit: 7 },
    ])
    if (url.endsWith('/pricing/preview?teamId=sample')) return response(preview)
    if (url.endsWith('/settings/model-api-base')) return response({ baseUrl: '/gateway/' })
    if (url.endsWith('/members?page=1&size=200')) return response({ items: [{ teamAdmin: false, login: 'staff' }], total: 2 })
    if (url.endsWith('/members?page=2&size=200')) return response({ items: [{ teamAdmin: true, login: 'manager' }], total: 2 })
    throw new Error('unexpected request ' + url)
  })
  const { page } = await render(delivery, () => {}, { teamId: 'sample' })
  assert.equal(calls.length, 0)
  await page.generate()
  assert.equal(page.error, '')
  assert.equal(page.address, '')
  page.origin = 'https://user:password@portal.example.test/'
  assert.equal(page.address, '')
  page.origin = 'https://portal.example.test'
  for (const label of ['测试企业', '后付', '123.000000000000000001', 'USD', '2099-01-01 08:00:00', 'manager',
    'model-a', 'openai-chat', '团队并发　5', 'RPM 0', 'TPM 未设上限', 'https://portal.example.test/gateway/']) {
    assert.ok(page.text.includes(label), label)
  }
  for (const hidden of ['11.0001', '<private>', '9999', 'not-entitled', 'staff']) assert.ok(!page.text.includes(hidden), hidden)
  assert.ok(calls.every(c => c.method === 'GET'))
  assert.equal(calls.length, 8)
  const saved = page.text
  const refresh = page.generate()
  assert.equal(page.loading, true)
  assert.equal(page.text, saved)
  await page.copy()
  assert.equal(page.notice, '')
  await refresh
  assert.equal(page.loading, false)
  client.adminSession.permissions = ['accounts']
  await page.generate()
  assert.ok(page.text.includes('待确认'))
  assert.ok(!page.text.includes('123.000000000000000001'))
  assert.ok(!page.text.includes('https://portal.example.test'))
})
