import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { alertContext, contextRange, orderContext, readContext, routeHash } from '../src/utils/routeContext.js'
import { requestOperation, resolveTimeRange } from '../src/utils/format.js'

test('a diagnostic handoff keeps only supported chat protocols and the selected route', () => {
  const input = { model: 'vendor/v1', endpointId: 'trial-1', protocol: 'anthropic-messages' }
  const target = routeHash('playground', { ...input, managedApiKey: 'private' })
  assert.deepEqual(readContext(target), input)
  assert.ok(!target.includes('private'))
  assert.deepEqual(readContext('#/playground?protocol=not-a-chat-api'), {})
  const scoped = { ...input, endpointId: 'vendor/line' }
  assert.deepEqual(readContext(routeHash('pricing', scoped)), scoped)
  for (const endpointId of ['../other', 'vendor//line', 'vendor/sk-hidden', 'line?bad', 'vendor/..']) {
    assert.deepEqual(readContext(routeHash('pricing', { endpointId })), {})
  }
})

let vite
const timeZone = 'Asia/Shanghai'
const context = { teamId: 'team-a', requestId: 'req-a', model: '模型 A/b+01', from: '2026-12-10T16:05:00.030Z', to: '2026-12-10T17:00:21.321Z' }

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => '' }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
})
after(async () => vite?.close())

test('成本下钻与返回只透传筛选字段，保留模型名、Key ID 与精确时间边界', () => {
  const hash = routeHash('analytics', { ...context, keyId: 'id-a', apiKey: 'private', authorization: 'private' })
  assert.equal(hash.includes('private'), false)
  const filters = readContext(hash)
  assert.deepEqual(filters, { ...context, keyId: 'id-a' })
  const range = resolveTimeRange(contextRange(filters, '24h', timeZone), { timeZone })
  assert.equal(range.from, context.from)
  assert.equal(range.to, context.to)
  assert.deepEqual(readContext('#/analytics?requestId=..&from=bad&keyId=sk-test&token=hidden'), {})
  assert.deepEqual(readContext('#/analytics'), {})
})

test('充值只定位付款自然日，投递 ID 不会被当作请求，已记录超时可关联原请求', () => {
  const order = orderContext({ teamId: 'one', paidAt: context.from, requestId: 'not-a-call' }, timeZone)
  assert.equal(order.from, '2026-12-11T00:00:00+08:00')
  assert.equal(order.to, '2026-12-12T00:00:00+08:00')
  assert.equal(order.requestId, undefined)
  const alert = { id: 'notification', time: context.from, ruleId: 'rule-media-timeout' }
  const route = readContext(routeHash('analytics', alertContext(alert)))
  assert.equal(route.requestId, undefined)
  assert.equal(Date.parse(context.from) - Date.parse(route.from), 3600_000)
  assert.equal(alertContext({ ...alert, id: context.requestId, delivery: 'recorded' }).requestId, context.requestId)
  assert.equal(alertContext({ ...alert, delivery: 'delivered', summary: '失败 requestId=first requestId=last' }).requestId, 'last')
  assert.equal(alertContext({ ...alert, ruleId: 'test', summary: '测试 requestId=unused' }).requestId, '')
})

test('运营台直接加载、内部切页和浏览器后退共用同一哈希上下文', async () => {
  const previous = routeHash('billing', { tab: 'rechargeOffers' })
  globalThis.window = { navigator: { userAgent: '' }, location: { origin: 'https://fixture.invalid', hash: previous }, scrollTo() {}, addEventListener() {}, removeEventListener() {} }
  globalThis.document = { querySelector() { return null }, addEventListener() {}, removeEventListener() {} }
  const view = (await vite.ssrLoadModule('/src/App.vue')).default
  let page
  await renderToString(createSSRApp({
    ...view,
    setup(properties, ctx) {
      const bindings = view.setup(properties, ctx)
      page = proxyRefs(bindings)
      return bindings
    },
  }))
  assert.equal(page.route, 'billing')
  assert.equal(page.routeContext.tab, 'rechargeOffers')
  page.inspectTrace(context.requestId, context)
  assert.equal(page.route, 'observability')
  assert.deepEqual(page.routeContext, context)
  window.location.hash = previous
  page.onHashChange()
  assert.equal(page.route, 'billing')
  assert.deepEqual(page.routeContext, { tab: 'rechargeOffers' })
})

test('诊断列表与详情从网关事件恢复 HTTP 操作，跨页保留请求和模型上下文', async () => {
  const view = (await vite.ssrLoadModule('/src/views/ObservabilityView.vue')).default
  const event = { service: 'gateway', event: 'gateway_request_finished', requestId: context.requestId, api: 'files',
    httpMethod: 'GET', requestPath: '/v1/files/{id}', timestamp: context.from, httpStatus: 404 }
  let page, navigation
  const html = await renderToString(createSSRApp({
    ...view,
    setup(properties, ctx) {
      const bindings = view.setup(properties, ctx)
      page = proxyRefs(bindings)
      page.rawEvents = [event]
      page.selectedRequestId = event.requestId
      return bindings
    },
  }, { initialFilter: context, onNavigate: (to, filter) => { navigation = routeHash(to, filter) } }))
  assert.ok(html.includes('GET /v1/files/{id}'))
  assert.ok(html.includes('API / 路径'))
  assert.equal(page.filter.teamId, context.teamId)
  page.openRelated('billing')
  assert.deepEqual(readContext(navigation), context)
  assert.equal(requestOperation({ ...event, publicModel: context.model }).title, context.model)
  assert.equal(requestOperation({ api: 'batches' }).title, '批处理 · batches')
  assert.equal(requestOperation({ api: 'files' }).title, '文件接口 · files')
  assert.equal(requestOperation({ api: 'media-task' }).title, '异步任务 · media-task')
  assert.equal(requestOperation({ api: 'media-batches' }).title, '媒体批处理 · media-batches')
})

test('运营模拟调用可打开同一请求的诊断摘要，不复用其他样例编号或保留提示词', async () => {
  const { adminSession, controlApi } = await vite.ssrLoadModule('/src/api/client.js')
  adminSession.mode = 'demo'
  adminSession.demo = { traces: [] }
  const view = (await vite.ssrLoadModule('/src/views/PlaygroundOpsView.vue')).default
  let page
  await renderToString(createSSRApp({
    ...view,
    setup(properties, ctx) {
      const bindings = view.setup(properties, ctx)
      page = proxyRefs(bindings)
      return bindings
    },
  }))
  page.form.targetMode = 'publication'
  page.form.publicModel = context.model
  page.form.prompt = 'do-not-log-this-prompt'
  await page.runSmokeTest()
  assert.equal(page.result.traceId, page.result.requestId)
  const trace = await controlApi.getTraceRequest(page.result.requestId)
  assert.equal(trace.events.length, 1)
  assert.equal(trace.events[0].publicModel, context.model)
  assert.equal(JSON.stringify(trace.events).includes(page.form.prompt), false)
})

test('实时流量下钻保留跨日边界，省略时只使用相对时段', async t => {
  const { adminSession: state, controlApi } = await vite.ssrLoadModule('/src/api/client.js')
  const original = { mode: state.mode, accountsToken: state.accountsToken }
  t.after(() => Object.assign(state, original))
  state.mode = 'live'
  state.accountsToken = 'fixture-session'
  const queries = []
  t.mock.method(globalThis, 'fetch', async path => {
    const url = new URL(path, 'https://fixture.invalid')
    const data = url.pathname.endsWith('/account/keys') ? [{ id: 'mine', teamId: context.teamId }] : {}
    if (url.pathname.endsWith('/analytics/overview')) queries.push(url.searchParams)
    return Response.json({ code: 200, data, message: '' })
  })
  const fetchStats = filter => controlApi.getAnalytics({ teamId: context.teamId, publicModel: context.model, ...filter })
  const input = { from: '2026-12-10T15:59:59.999Z', to: '2026-12-10T16:00:02.375Z' }
  await fetchStats(resolveTimeRange(contextRange(input, '24h', timeZone), { timeZone }))
  await fetchStats({ range: '15m' })
  assert.equal(queries.length, 2)
  assert.equal(queries[0].get('from'), input.from)
  assert.equal(queries[0].get('to'), input.to)
  assert.equal(queries[0].get('publicModel'), context.model)
  assert.equal(queries[1].get('range'), '15m')
  assert.equal(queries[1].has('from') || queries[1].has('to'), false)
})
