import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'

let vite, session, api, choices, language
const response = data => Response.json({ code: 200, data, message: '' })
const root = '/admin/v1/api'
const pool = {
  id: 'pool', teamId: 'team-a', publicModel: 'vendor/model-alias', api: 'openai-chat', endpoints: ['b', 'a'],
  routing: { members: { b: { priority: 13, weight: 8.125 }, a: { priority: 0, weight: 0.001 } } },
}

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session', removeItem() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  const client = await vite.ssrLoadModule('/src/api/client.js')
  api = client.controlApi
  session = client.adminSession
  choices = await vite.ssrLoadModule('/src/components/catalog/routingChoices.js')
  language = await vite.ssrLoadModule('/src/i18n/index.js')
})
beforeEach(() => {
  session.mode = 'live'
  session.permissions = ['catalog', 'accounts', 'pricing']
  language.setLocale('zh-CN')
})
after(async () => vite?.close())

async function render(name, init = () => {}, props = {}) {
  const view = (await vite.ssrLoadModule('/src/views/' + name + 'View.vue')).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(input, ctx) {
      const bindings = view.setup(input, ctx)
      page = proxyRefs(bindings)
      init(page)
      return bindings
    },
  }, props))
  return { page, html }
}

test('分页搜索保留完整发布别名和第 1,001 个团队，选择器不返回账务或凭据字段', async t => {
  const pages = [
    [{ id: 'team-1001', name: '最后一个团队', balance: 'private' }],
    [{ publicModel: 'm', modelId: 'm' }, { publicModel: 'vendor/m', modelId: 'm' }],
    [{ id: 'upstream', providerId: 'p', upstreamModel: 'm', credentialMask: 'private', outbound: { token: 'private' } }],
    [{ id: 'p', name: 'provider', credentialMask: 'private' }],
  ]
  const paths = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    assert.equal(init.method, 'GET')
    const url = new URL(path, 'https://fixture.invalid')
    paths.push(url.pathname)
    assert.equal(url.searchParams.get('q'), 'm & +')
    assert.equal(url.searchParams.get('page'), '21')
    assert.equal(url.searchParams.get('size'), '50')
    return response({ items: pages.shift(), total: 1002 })
  })
  const { page } = await render('RoutingPolicy')
  const filters = { q: 'm & +', page: 21, size: 50 }
  const team = await choices.teamPage(filters)
  assert.deepEqual(team.items, [{ id: 'team-1001', name: '最后一个团队' }])
  page.rememberTeam(team.items[0])
  assert.ok(page.teamLabel('team-1001').includes('最后一个团队'))
  const publications = await choices.publicationPage(filters)
  assert.deepEqual(publications.items.map(row => row.id), ['m', 'vendor/m'])
  assert.equal(publications.items[1].modelId, 'm')
  const endpoints = await choices.endpointPage(filters)
  const providers = await page.providerPage(filters)
  assert.deepEqual(providers.items, [{ id: 'p', name: 'provider' }])
  assert.equal(endpoints.items[0].providerId, 'p')
  assert.ok(!JSON.stringify(endpoints).includes('private'))
  assert.deepEqual(paths, ['/accounts/teams', '/catalog/publications', '/catalog/endpoints', '/catalog/providers'].map(p => root + p))
})

test('运营权限不读调度配置，仅有目录权限不拉账号、客户组、Key 或完整目录', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async path => {
    calls.push(path.slice(root.length))
    return response([])
  })
  session.permissions = ['operations']
  const routing = (await render('RoutingPolicy')).page
  const concurrency = (await render('Concurrency')).page
  const playground = (await render('PlaygroundOps')).page
  await Promise.all([routing.loadAll(), concurrency.load(), playground.loadCatalog()])
  assert.deepEqual(calls, [])
  session.permissions = ['catalog']
  await routing.loadAll()
  await concurrency.load()
  const filters = { q: '', page: 1, size: 50 }
  assert.deepEqual((await choices.teamPage(filters)).items, [])
  assert.deepEqual((await routing.groupPage(filters)).items, [])
  assert.deepEqual((await api.getTeamKeyPage('team-a', filters)).items, [])
  assert.deepEqual(calls, [
    '/accounts/business-pools', '/catalog/chat-failover', '/catalog/task-retry-rules',
    '/provider-concurrency', '/accounts/customer-concurrency-limits',
  ])
  const { html } = await render('RoutingPolicy', p => p.changeScope('group'))
  assert.ok(html.includes('搜索客户组需要定价或审计权限'))
})

test('路由池按协议读取发布成员，忽略迟到结果，粘贴、追加、重排与删减均按 ID 保留成员参数', async t => {
  const { page } = await render('RoutingPolicy', p => p.openPoolModal(pool))
  const calls = []
  let finish
  t.mock.method(globalThis, 'fetch', async path => {
    const url = new URL(path, 'https://fixture.invalid')
    calls.push([url.pathname, url.searchParams.get('publicModel'), url.searchParams.get('api')])
    if (calls.length === 1) return new Promise(resolve => { finish = resolve })
    return response(['a', 'b', 'c'])
  })
  const first = page.loadPoolOptions()
  page.poolForm.api = 'openai-responses'
  await page.loadPoolOptions()
  finish(response(['foreign']))
  await first
  assert.deepEqual(calls, ['openai-chat', 'openai-responses'].map(protocol =>
    [root + '/accounts/business-pools/endpoints', pool.publicModel, protocol]))
  assert.deepEqual(page.poolOptions.map(row => row.id), ['a', 'b', 'c'])
  page.poolForm.endpointsText = 'b, a，b\nunknown'
  assert.deepEqual(page.memberIds, ['b', 'a', 'unknown'])
  assert.deepEqual(page.invalidIds, ['unknown'])
  await page.savePool()
  assert.equal(calls.length, 2)
  page.setMembers(['b', 'a', 'c'])
  page.moveMember(2, -1)
  assert.deepEqual(page.memberIds, ['b', 'c', 'a'])
  assert.deepEqual(page.poolPayload().routing.members.c, { priority: 100, weight: 100 })
  page.setMembers(['b', 'a'])
  assert.deepEqual(page.poolPayload().routing.members, pool.routing.members)
  page.changeScope('group')
  assert.equal(page.poolForm.teamId, '')
  page.poolForm.groupId = 'business'
  page.changeScope('platform')
  assert.equal(page.poolPayload().groupId, null)
  assert.equal(page.poolPayload().teamId, null)
  assert.deepEqual(page.poolPayload().endpoints, ['b', 'a'])
  page.poolForm.enableRouting = false
  page.setMembers(Array.from({ length: 513 }, (_, i) => 'member-' + i))
  assert.equal(page.tooManyMembers, true)
  page.setMembers(page.memberIds.slice(0, 512))
  assert.equal(page.tooManyMembers, false)
})

test('客户组选择按 ID 去重并复用已读的组名，候选加载失败可重试且不能试算', async t => {
  session.permissions = ['catalog', 'audit']
  const { page } = await render('RoutingPolicy', p => p.openPoolModal(pool))
  const paths = []
  t.mock.method(globalThis, 'fetch', async path => {
    paths.push(path)
    if (path.endsWith('/pricing/groups')) return response([{ id: 'VIP' }, { id: 'VIP' }, { id: 'retail' }])
    if (paths.length === 2) throw new Error('offline')
    return response(['b', 'a'])
  })
  page.changeScope('group')
  page.poolForm.groupId = 'VIP'
  assert.deepEqual(await page.groupPage({ q: 'vi', page: 1, size: 50 }), { items: [{ id: 'VIP' }], total: 1 })
  assert.deepEqual(await page.groupPage({ q: '', page: 2, size: 1 }), { items: [{ id: 'retail' }], total: 2 })
  assert.equal(paths.length, 1)
  await page.loadPoolOptions()
  assert.equal(page.optionsFailed, true)
  await page.savePool()
  assert.equal(paths.length, 2)
  await page.loadPoolOptions()
  assert.equal(page.invalidPool, false)
  assert.deepEqual(page.poolPayload().routing.members, pool.routing.members)
})

test('换站不允许空白或重复接入点，重试按原顺序保存，全部供应商仍用 null', async t => {
  const { page } = await render('RoutingPolicy')
  const saves = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    if (init.method === 'GET') return response([])
    saves.push({ path: path.slice(root.length), data: JSON.parse(init.body), etag: init.headers['If-Match'] })
    return response(null)
  })
  page.failoverEtag = 'catalog-v1'
  page.failover.overrides = [{ endpointId: 'a', statusesText: '429, 502' }, { endpointId: '', statusesText: '500' }]
  await page.saveFailover()
  page.failover.overrides[1].endpointId = 'a'
  await page.saveFailover()
  assert.equal(saves.length, 0)
  page.failover.overrides[1].endpointId = 'b'
  await page.saveFailover()
  page.retryEtag = 'catalog-v2'
  const any = { providerId: null, status: 503, maxRetries: 0, messageContains: null }
  const one = { providerId: 'p', status: 429, maxRetries: 2, messageContains: 'Limit' }
  page.retryRules = [any, one]
  page.moveRetry(1, -1)
  await page.saveRetryRules()
  assert.deepEqual(saves, [
    { path: '/catalog/chat-failover', data: { defaultStatuses: [], endpointStatuses: { a: [429, 502], b: [500] } }, etag: 'catalog-v1' },
    { path: '/catalog/task-retry-rules', data: [one, any], etag: 'catalog-v2' },
  ])
})

test('并发池绑定与现有归属冲突时不提交，编辑已有池允许保留本池接入点', async t => {
  const { page } = await render('Concurrency')
  page.providerMap = { main: { endpoints: ['a'] }, other: { endpoints: ['b'] } }
  const writes = []
  t.mock.method(api, 'saveProviderConcurrency', async (...args) => writes.push(args))
  t.mock.method(api, 'listProviderConcurrency', async () => ({}))
  t.mock.method(api, 'listCustomerConcurrency', async () => [])
  page.openProv()
  page.provForm.key = 'main'
  page.provForm.endpoints = ['c']
  await page.saveProv()
  assert.equal(page.duplicatePool, true)
  page.openProv('main', page.providerMap.main)
  page.provForm.endpoints.push('b')
  assert.deepEqual(page.ownerConflicts, ['b'])
  await page.saveProv()
  assert.equal(writes.length, 0)
  assert.deepEqual(page.providerMap.main.endpoints, ['a'])
  page.provForm.endpoints = ['a', 'c']
  await page.saveProv()
  assert.deepEqual(writes, [['main', { total: 100, basePercent: 80, grantPercent: 20, endpoints: ['a', 'c'] }]])
})

test('团队 Key 查询只用本团队的脱敏字段，拒绝粘贴明文，切换团队或维度清空目标且保留限额', async t => {
  const { page } = await render('Concurrency')
  page.openCust()
  page.custForm.limit = 37
  page.changeScope('api_key', 'team-a')
  const requests = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    requests.push({ path, method: init.method, body: JSON.parse(init.body) })
    return response({ items: [{ id: 'key-id', name: 'Ops', prefix: JSON.parse(init.body).q, secret: '<private>' }], total: 1 })
  })
  const secret = 'sk-' + '<placeholder>'.repeat(4)
  for (const q of [secret, 'Bearer ' + secret, 'sk-example-secret']) {
    assert.deepEqual((await page.targetPage({ q })).items, [])
  }
  assert.equal(requests.length, 0)
  const filters = { q: 'sk-demo-ABCD••••1234', page: 3, size: 50 }
  const result = await page.targetPage(filters)
  assert.deepEqual(result.items, [{ id: 'key-id', name: 'Ops · sk-demo-ABCD••••1234' }])
  assert.deepEqual(requests, [{ path: root + '/accounts/teams/team-a/key-options', method: 'POST', body: filters }])
  page.custForm.target = 'key-id'
  page.changeScope('api_key', 'team-b')
  assert.equal(page.custForm.target, '')
  await page.saveCust()
  assert.equal(requests.length, 1)
  const tagged = 'sk-' + 'a'.repeat(16) + '-A-BC••••1234'
  assert.deepEqual((await api.getTeamKeyPage('team-b', { q: tagged })).items,
    [{ id: 'key-id', name: 'Ops', prefix: tagged }])
  assert.deepEqual((await api.getTeamKeyPage('team-b', { q: 'task-runner' })).items,
    [{ id: 'key-id', name: 'Ops', prefix: '' }])
  for (const scope of ['public_model', 'endpoint', 'team']) {
    page.custForm.target = 'previous'
    page.changeScope(scope, 'team-b')
    assert.equal(page.custForm.target, '')
    assert.equal(page.custForm.limit, 37)
  }
  const writes = []
  t.mock.method(api, 'saveCustomerConcurrency', async (_, body) => writes.push(body))
  t.mock.method(api, 'listProviderConcurrency', async () => ({}))
  t.mock.method(api, 'listCustomerConcurrency', async () => [])
  await page.saveCust()
  assert.deepEqual(writes, [{ teamId: 'team-b', scope: 'team', target: null, limit: 37, preallocatePercent: 0, batchSize: 5 }])
  page.openCust({ ruleId: 'saved', scope: 'endpoint', teamId: 'team-a', target: 'a' })
  page.changeScope('api_key', 'team-b')
  assert.deepEqual([page.custForm.scope, page.custForm.teamId, page.custForm.target], ['endpoint', 'team-a', 'a'])
})

test('演示候选沿用发布协议、核准状态和团队边界，目录别名不合并', async t => {
  session.mode = 'demo'
  session.demo = {
    businessPools: [pool],
    publications: [
      { publicModel: 'base', modelId: 'base', active: true, endpoints: [{ endpointId: 'a' }] },
      { publicModel: 'alias', modelId: 'base', active: true, apiEndpoints: { chat: ['b', 'c', 'd'] },
        endpoints: ['a', 'b', 'c', 'd'].map(endpointId => ({ endpointId })) },
    ],
    endpoints: [
      { id: 'a', enabled: true, protocols: ['chat'] }, { id: 'b', enabled: true, approvedProtocols: ['chat'] },
      { id: 'c', enabled: true, approvedProtocols: [], protocols: ['chat'] }, { id: 'd', enabled: false, protocols: ['chat'] },
    ],
    analytics: { byKey: [
      { teamId: 't1', id: 'a', name: 'visible', prefix: 'sk-abcd••••1234', apiKey: '<private>' },
      { teamId: 't2', id: 'b' }, { teamId: 't1', id: 'c', playground: true }, { teamId: 't1', id: 'd', revoked: true },
    ] },
  }
  t.mock.method(globalThis, 'fetch', () => assert.fail('demo called the live API'))
  const publications = await choices.publicationPage({ page: 1, size: 50, q: 'base' })
  assert.deepEqual(publications.items.map(row => row.id), ['base', 'alias'])
  assert.deepEqual(await api.listPoolEndpoints('alias', 'chat'), ['b'])
  assert.deepEqual(await api.listPoolEndpoints('alias', 'other'), [])
  assert.deepEqual((await api.getTeamKeyPage('t1')).items, [{ id: 'a', name: 'visible', prefix: 'sk-abcd••••1234' }])
  await api.saveBusinessPool(pool.id, { endpoints: ['a', 'c'] })
  assert.deepEqual(session.demo.businessPools[0].routing.members, { a: pool.routing.members.a })
  await api.deleteBusinessPoolRouting(pool.id)
  assert.equal(session.demo.businessPools[0].routing, undefined)
})

test('调试目标切换不发请求，保留草稿并按接入点区分覆盖发布名，显式上限不把上游型号当作发布名', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async path => { calls.push(path); return response({}) })
  const { page } = await render('PlaygroundOps', p => {
    p.form.maxTokens = '37'
    p.form.prompt = 'draft'
    p.chooseEndpoint({ id: 'first', providerId: 'p', upstreamModel: 'external' })
    p.form.endpointPublicModel = 'vendor/model-alias'
    p.result = { ok: false }
    p.retryRequest = p.diagnosticRequest
    p.chooseEndpoint({ id: 'second', upstreamModel: 'external' })
    assert.equal(p.canRetry, false)
    assert.equal(p.result, null)
    assert.equal(p.form.endpointPublicModel, '')
    assert.equal(p.diagnosticRequest.body.model, undefined)
    p.chooseEndpoint({ id: 'first', upstreamModel: 'external' })
    assert.equal(p.diagnosticRequest.body.model, 'vendor/model-alias')
    p.form.targetMode = 'publication'
    p.form.publicModel = 'vendor/other-alias'
  })
  assert.equal(page.diagnosticRequest.publicModel, 'vendor/other-alias')
  assert.equal(page.diagnosticRequest.endpointId, undefined)
  assert.equal(page.diagnosticRequest.body.max_tokens, 37)
  assert.equal(page.form.prompt, 'draft')
  assert.deepEqual(calls, [])
})

test('诊断复现分别核实原接入点和发布名，不回填已下架的名称、不换站、不发起调试', async t => {
  const model = 'vendor/alias'
  const endpointId = 'site-a'
  const pub = { publicModel: model, active: true }
  const ep = { id: endpointId, enabled: true }
  const calls = t.mock.method(globalThis, 'fetch', async () => response({}))
  const list = t.mock.method(api, 'listCatalog')
  const scenarios = [
    [ep, pub, endpointId, model, 0],
    [ep, { ...pub, active: false }, endpointId, '', 1],
    [ep, null, endpointId, '', 1],
    [null, pub, '', '', 1],
    [{ ...ep, enabled: false }, pub, '', '', 1],
    [null, null, '', '', 2],
  ]
  for (const [endpoint, publication, expectedId, override, warnings] of scenarios) {
    list.mock.mockImplementation(async kind => {
      const item = kind === 'endpoints' ? endpoint : publication
      return { items: item ? [item] : [], total: item ? 1 : 0 }
    })
    const onToast = t.mock.fn()
    const { page } = await render('PlaygroundOps', undefined, { initialFilter: { model, endpointId }, onToast })
    await page.loadCatalog()
    page.form.maxTokens = '16'
    assert.equal(page.form.targetMode, 'endpoint')
    assert.equal(page.form.endpointId, expectedId)
    assert.equal(page.form.endpointPublicModel, override)
    assert.equal(page.diagnosticRequest.body.model, override || undefined)
    assert.equal(page.form.publicModel, publication?.active ? model : '')
    assert.equal(onToast.mock.callCount(), warnings)
    assert.ok(onToast.mock.calls.every(call => call.arguments[1] === 'warn'))
  }
  assert.equal(calls.mock.callCount(), 0)
})

test('快速接入转试调保留指定协议、调用名与接入点，只读取配置', async t => {
  const model = 'suite/workshop'
  const endpointId = 'workshop-v2'
  const calls = t.mock.method(globalThis, 'fetch', assert.fail)
  t.mock.method(api, 'listCatalog', async kind => ({
    items: [kind === 'endpoints' ? { id: endpointId, enabled: true } : { publicModel: model, active: true }], total: 1,
  }))
  for (const protocol of ['openai-responses', 'anthropic-messages', 'google-gemini', 'openai-chat']) {
    const { page } = await render('PlaygroundOps', undefined, { initialFilter: { model, endpointId, protocol } })
    await page.loadCatalog()
    const request = page.diagnosticRequest
    assert.deepEqual([request.protocol, request.publicModel, request.endpointId], [protocol, model, endpointId])
  }
  assert.equal(calls.mock.callCount(), 0)
})

test('仅带已下架或消失的模型书签时保持空选，不选搜索到的其他发布名或默认接入点', async t => {
  const model = 'vendor/old'
  const other = { publicModel: 'vendor/old-v2', active: true }
  const calls = t.mock.method(globalThis, 'fetch', async () => response({}))
  const list = t.mock.method(api, 'listCatalog')
  for (const result of [{ publicModel: model, active: false }, other]) {
    list.mock.mockImplementation(async (kind, { q }) => ({
      items: [kind === 'endpoints' ? { id: 'default' } : q ? result : other], total: 1,
    }))
    const onToast = t.mock.fn()
    const { page } = await render('PlaygroundOps', undefined, { initialFilter: { model }, onToast })
    await page.loadCatalog()
    assert.equal(page.form.targetMode, 'publication')
    assert.equal(page.form.publicModel, '')
    assert.equal(page.form.endpointId, '')
    assert.equal(page.target, '')
    assert.equal(onToast.mock.calls[0].arguments[1], 'warn')
  }
  assert.equal(calls.mock.callCount(), 0)
})

test('调试书签分页精确回查时仍拒绝已停用的接入点，不改用同名前缀的有效项', async t => {
  const endpointId = 'retired'
  const paths = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    assert.equal(init.method, 'GET')
    paths.push(path)
    if (path.endsWith('/endpoints/retired')) return response({ id: endpointId, enabled: false })
    if (path.includes('/endpoints?')) return response({ items: [{ id: 'retired-new', enabled: true }], total: 2 })
    return response({ items: [], total: 0 })
  })
  const onToast = t.mock.fn()
  const { page } = await render('PlaygroundOps', undefined, { initialFilter: { endpointId }, onToast })
  await page.loadCatalog()
  assert.ok(paths.some(path => path.endsWith('/endpoints/retired')))
  assert.equal(page.form.endpointId, '')
  assert.equal(page.target, '')
  assert.equal(onToast.mock.calls[0].arguments[1], 'warn')
})

test('切换目标后，旧的调试响应不能恢复结果或兼容重试', async t => {
  let finish, started
  t.mock.method(api, 'invokePlayground', () => new Promise(resolve => { finish = resolve }))
  const { page } = await render('PlaygroundOps', p => {
    p.chooseEndpoint({ id: 'first' })
    started = p.runSmokeTest()
    p.chooseEndpoint({ id: 'second' })
  })
  finish({ ok: false, endpointId: 'first' })
  await started
  assert.equal(page.result, null)
  assert.equal(page.retryRequest, null)
  assert.equal(page.form.endpointId, 'second')
  assert.equal(page.running, false)
})

test('调试书签按完整发布名核实，默认项只取一条，双语标题保留目标和费用说明', async t => {
  const paths = []
  t.mock.method(globalThis, 'fetch', async path => {
    paths.push(path)
    if (path.endsWith('/catalog/publications/vendor/m')) return response({ publicModel: 'vendor/m', active: true })
    if (path.includes('/endpoints?')) return response({ items: [{ id: 'first' }], total: 2 })
    return response({ items: [{ publicModel: 'a-vendor/m' }], total: 2 })
  })
  const { page, html } = await render('PlaygroundOps', undefined, { initialFilter: { model: 'vendor/m' } })
  await page.loadCatalog()
  assert.equal(page.form.targetMode, 'publication')
  assert.equal(page.form.publicModel, 'vendor/m')
  assert.equal(paths.length, 3)
  assert.ok(paths.slice(0, 2).every(path => path.includes('page=1&size=1')))
  assert.ok(html.includes('指定接入点') && html.includes('出站请求头') && html.includes('计入管理员诊断，不扣客户费用'))
  language.setLocale('en')
  const playground = await render('PlaygroundOps')
  assert.ok(playground.html.includes('Specific endpoint') && playground.html.includes('Outbound headers'))
  assert.ok((await render('RoutingPolicy')).html.includes('Routing pools'))
  assert.ok((await render('Concurrency')).html.includes('Provider resource pools'))
  assert.ok((await render('Concurrency', p => { p.tab = 'customer' })).html.includes('Customer concurrency limits'))
})
