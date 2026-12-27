import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { contextRange, orderContext, readContext, routeHash } from '../src/utils/routeContext.js'
import { requestOperation, resolveTimeRange } from '../src/utils/format.js'

const timeZone = 'Asia/Shanghai'
const context = { teamId: 'team-a', requestId: 'req-a', model: '模型/a + test', from: '2026-12-10T16:05:00.030Z', to: '2026-12-10T17:00:21.321Z' }
const team = { id: context.teamId, name: '本人团队', billingMode: 'PREPAID' }
let vite, session

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => '' }
  globalThis.window = { location: { origin: 'https://fixture.invalid', hash: '' }, scrollTo() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  const client = await vite.ssrLoadModule('/src/api/client.js')
  session = client.session
  session.mode = 'demo'
  session.timeZone = timeZone
  session.user = { id: 'owner', teams: [team], showInferenceLogs: true }
  session.demo = { keys: [], inferenceLogs: {}, inferenceLogDetails: {}, billingRequests: {} }
})
after(async () => vite?.close())

async function render(name, props, initial = {}) {
  const view = (await vite.ssrLoadModule(`/src/${name}.vue`)).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(properties, ctx) {
      const bindings = view.setup(properties, ctx)
      page = proxyRefs(bindings)
      Object.assign(page, initial)
      return bindings
    },
  }, props))
  return { page, html }
}

test('跨页筛选保留精确时区边界，绝不在链接中透传密钥、提示词和订单号', () => {
  const hash = routeHash('inference', { ...context, keyId: 'private', apiKey: 'private', prompt: 'private' })
  assert.equal(hash.includes('private'), false)
  assert.deepEqual(readContext(hash), context)
  const range = resolveTimeRange(contextRange(readContext(hash), '7d', timeZone), { timeZone })
  assert.equal(range.from, context.from)
  assert.equal(range.to, context.to)
  assert.deepEqual(readContext('#/inference?requestId=..&from=bad&token=hidden'), {})
  const order = orderContext({ teamId: team.id, createTime: context.from, orderId: 'order', requestId: 'unknown' }, timeZone)
  assert.equal(order.from, '2026-12-11T00:00:00+08:00')
  assert.equal(order.requestId, undefined)
  assert.equal(order.orderId, undefined)
})

test('无公开模型时显示真实操作，历史调用回退到接口名，详情可定位本次账单', async () => {
  const row = { api: 'media-batches', requestId: context.requestId, timestamp: context.from,
    httpMethod: 'GET', requestPath: '/v1/media/batches/{id}', usageTokens: -1, durationMs: 20, httpStatus: 200 }
  session.demo.inferenceLogs[team.id] = [row]
  session.demo.inferenceLogDetails[row.requestId] = { capture: 'full', events: [] }
  let target
  const { html, page } = await render('views/InferenceLogsView', {
    team, initialFilter: context, onNavigate: (to, filter) => { target = routeHash(to, { teamId: team.id, ...filter }) },
  }, { logsItems: [row], detailState: { requestId: row.requestId, operation: row, events: [] } })
  assert.ok(html.includes('GET /v1/media/batches/{id}'))
  assert.ok(html.includes('API / 路径'))
  await page.openDetail(row.requestId)
  assert.equal(page.detailState.operation.requestPath, row.requestPath)
  page.openRelated('billing')
  assert.deepEqual(readContext(target), context)
  assert.equal(requestOperation({ ...row, publicModel: context.model }).title, context.model)
  assert.equal(requestOperation({ api: 'media-batches' }).title, '媒体批处理 · media-batches')
  assert.equal(requestOperation({ api: 'media-task' }).title, '异步任务 · media-task')
  assert.equal(requestOperation({ api: 'files', requestPath: '/v1/files?key=private', httpMethod: 'POST' }).title, '文件接口 · files')
})

test('钱包直达请求明细并单独查询回执，无需遍历账单页', async () => {
  session.demo.billingRequests[team.id] = [{ requestId: context.requestId, status: 'priced', amount: '0.000501', currency: 'CNY' }]
  const { page, html } = await render('views/BillingView', { team, initialFilter: context })
  assert.equal(page.tab, 'requests')
  assert.equal(page.expandedId, context.requestId)
  assert.ok(html.includes(context.requestId))
  await page.loadLinkedReceipt()
  assert.equal(page.linkedReceipt.saleAmount, '0.000501')
  assert.equal(page.windowSpec.from, context.from)
})

test('在线体验演示由同一团队和请求号读取本次摘要和回执，其他团队不能读取', async () => {
  const { portalApi } = await vite.ssrLoadModule('/src/api/client.js')
  const { page } = await render('views/PlaygroundView', { team })
  Object.assign(page.form, { publicModel: context.model, userPrompt: 'do-not-log-this-prompt', stream: false })
  await page.runTest()
  const id = page.lastMeta.requestId
  const detail = await portalApi.getInferenceLog(team.id, id)
  assert.equal(detail.publicModel, context.model)
  assert.equal(JSON.stringify(detail).includes('do-not-log-this-prompt'), false)
  assert.equal((await portalApi.getRequestBilling(team.id, id)).saleAmount, page.lastMeta.charge.saleAmount)
  assert.equal((await portalApi.getRequestBilling('outside', id)).ready, false)
  await assert.rejects(portalApi.getInferenceLog('outside', id), error => error.status === 404)
})

test('门户只还原本人已加入的团队，切换团队清空请求，调试 Key 不进链接', async t => {
  globalThis.document = { querySelector() { return null } }
  const other = { ...team, id: 'team-b' }
  session.user.teams = [team, other]
  session.activeTeamId = other.id
  window.location.hash = routeHash('billing', context)
  const { page } = await render('App', {})
  assert.equal(page.activeTeam.id, team.id)
  assert.deepEqual(page.routeContext, context)
  page.openPlayground({ keyId: 'private', publicModel: context.model })
  assert.equal(page.playgroundPreset.keyId, 'private')
  assert.equal(window.location.hash.includes('private'), false)
  session.activeTeamId = other.id
  page.navigate('playground')
  assert.equal(page.playgroundPreset.keyId, '')
  assert.deepEqual(page.routeContext, { teamId: other.id })
  t.mock.method(globalThis, 'setTimeout', () => undefined)
  window.location.hash = routeHash('inference', { ...context, teamId: 'outside' })
  const denied = await render('App', {})
  assert.equal(denied.page.route, 'overview')
  assert.equal(denied.page.routeContext.requestId, undefined)
  assert.equal(denied.page.activeTeam.id, other.id)
})

test('实时流量下钻保留跨日边界，省略时只使用相对时段', async t => {
  const { session: state, portalApi } = await vite.ssrLoadModule('/src/api/client.js')
  const original = { mode: state.mode, token: state.token }
  t.after(() => Object.assign(state, original))
  state.mode = 'live'
  state.token = 'fixture-session'
  const queries = []
  t.mock.method(globalThis, 'fetch', async path => {
    const url = new URL(path, 'https://fixture.invalid')
    const data = url.pathname.endsWith('/account/keys') ? [{ id: 'mine', teamId: context.teamId }] : {}
    if (url.pathname.endsWith('/analytics/overview')) queries.push(url.searchParams)
    return Response.json({ code: 200, data, message: '' })
  })
  const fetchStats = filter => portalApi.getKeyScopedAnalytics(context.teamId, { keyIds: ['mine'], ...filter })
  const input = { from: '2026-12-10T15:59:59.999Z', to: '2026-12-10T16:00:02.375Z' }
  await fetchStats(resolveTimeRange(contextRange(input, '24h', timeZone), { timeZone }))
  await fetchStats({ range: '15m' })
  assert.equal(queries.length, 2)
  assert.equal(queries[0].get('from'), input.from)
  assert.equal(queries[0].get('to'), input.to)
  assert.equal(queries[0].get('keyIds'), 'mine')
  assert.equal(queries[1].get('range'), '15m')
  assert.equal(queries[1].has('from') || queries[1].has('to'), false)
})
