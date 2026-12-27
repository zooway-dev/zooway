import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { copySupportReport, supportReport } from '../src/utils/supportReport.js'

const team = { id: '3f6a82d1-9c44-4c9a-9f11-2a0e18a00101', name: 'private-company', models: ['qwen4-max'], billingMode: 'PREPAID' }
const requestId = '019b1234-1234-7abc-8812-12345678abcd'
const publicModel = team.models[0]
const timestamp = new Date().toISOString()
const key = 'sk-foo-' + 'A'.repeat(43)
const secret = 'private-prompt'
const amount = '7.123456789'
let vite, session, copied

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'lgs_' + 'x'.repeat(43) }
  globalThis.window = { location: { origin: 'https://fixture.invalid' } }
  if (!globalThis.navigator) globalThis.navigator = {}
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { async writeText(text) { copied = text } } })
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  session = (await vite.ssrLoadModule('/src/api/client.js')).session
  session.user = { id: 'owner', teams: [team], showInferenceLogs: true }
})
after(async () => vite?.close())

async function render(name, initial = {}, props = {}) {
  const view = (await vite.ssrLoadModule(`/src/views/${name}.vue`)).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(properties, ctx) {
      const bindings = view.setup(properties, ctx)
      page = proxyRefs(bindings)
      Object.assign(page, initial)
      return bindings
    },
  }, { team, ...props }))
  return { page, html }
}

function verify(text, ...expected) {
  for (const field of [team.id, ...expected]) assert.ok(text.includes(field), field)
  for (const field of [team.name, key, secret, amount, 'lgs_', 'Authorization']) assert.ok(!text.includes(field))
  assert.equal(text.split('\n').length, 8)
}

test('报障文本只复制可信元数据，拒绝注入的标识符、模型和错误原文', async t => {
  for (const id of [requestId, 'native-' + requestId, 'rt-' + requestId + '-2', 'batch-' + 'f'.repeat(64), 'req_01jdf991109']) {
    const text = supportReport(team, {
      requestId: id, publicModel, timestamp, httpStatus: 503, code: 'WALLET_ADMISSION_BUSY',
      get rawEvents() { throw new Error('不得读取事件原文') },
    })
    verify(text, id, timestamp, publicModel, '503', 'WALLET_ADMISSION_BUSY', '钱包准入繁忙')
  }
  for (const model of [secret, key, 'prefix/' + key, 'lgs_' + 'abc'.repeat(14), 'model\nAuthorization']) {
    const maliciousTeam = model === secret ? team : { ...team, models: [model] }
    verify(supportReport(maliciousTeam, {
      requestId: requestId + '\n' + key, publicModel: model, timestamp: key, httpStatus: key, code: secret,
      prompt: secret, authorization: key, purchaseAmount: amount,
    }), '模型　已隐藏', 'HTTP 状态　未记录')
  }
  const notices = []
  t.mock.method(navigator.clipboard, 'writeText', async () => { throw new Error(key) })
  await copySupportReport((...args) => notices.push(args), team, { requestId })
  assert.equal(notices[0][2], 'warn')
  assert.ok(!JSON.stringify(notices).includes(key))
})

test('Playground 区分 HTTP 200 拒绝、SSE 错误和网络中断，重试后仍能复制原轮次', async t => {
  session.mode = 'live'
  const { page } = await render('PlaygroundView')
  const responses = [
    Response.json({ code: 403, data: null, message: secret }, { headers: { 'X-Request-Id': requestId } }),
    new Response('data: ' + JSON.stringify({ type: 'error', error: { type: 'rate_limit_error', message: key } }) + '\n\n'),
  ]
  t.mock.method(globalThis, 'fetch', async () => {
    if (responses.length) return responses.shift()
    throw new Error('offline')
  })
  for (let i = 0; i < 3; i++) {
    Object.assign(page.form, { publicModel, userPrompt: secret, systemPrompt: secret })
    await page.runTest()
  }
  const issues = page.messages.filter(m => m.issue).map(m => m.issue)
  assert.equal(issues.length, 3)
  page.form.publicModel = 'other'
  const { html } = await render('PlaygroundView', { messages: page.messages })
  assert.equal(html.split('复制报障信息').length - 1, 3)
  await copySupportReport(() => {}, team, issues[0])
  verify(copied, requestId, publicModel, issues[0].timestamp, 'HTTP 状态　200', '403', '请求未获授权')
  verify(supportReport(team, issues[1]), '未返回', 'rate_limit_error', '请求受限')
  verify(supportReport(team, issues[2]), '未返回', '请求中断')
})

test('推理详情只取本人请求摘要，原始事件与服务端错误不进入剪贴板', async () => {
  session.mode = 'demo'
  const row = { requestId, publicModel, timestamp, httpStatus: 504, requestPath: '/v1/?token=' + key }
  session.demo = { keys: [], inferenceLogs: { [team.id]: [row] },
    inferenceLogDetails: { [requestId]: { detail: key, events: [{ timestamp, payload: { content: secret } }] } } }
  const { page, html } = await render('InferenceLogsView', { logsItems: [row] })
  assert.ok(html.includes('复制报障信息'))
  await page.openDetail(requestId)
  await page.copyDetailReport()
  verify(copied, requestId, timestamp, publicModel, '504', '等待上游响应超时')
})

test('账单报障只复制受理时间和待核状态，查询成功不等于模型 HTTP 200', async () => {
  session.mode = 'demo'
  const bill = { requestId, publicModel, acceptedAt: timestamp, status: 'review', reason: secret, purchaseAmount: amount, amount }
  const { page, html } = await render('BillingView', { tab: 'requests', requests: { total: 1, items: [bill] } },
    { initialFilter: { requestId, model: secret } })
  assert.ok(html.includes('复制报障信息'))
  await page.copyBillReport(bill)
  verify(copied, requestId, timestamp, publicModel, '费用待核', 'HTTP 状态　未记录')
  page.requests = { total: 0, items: [] }
  page.linkedReceipt = { ready: false }
  await page.copyLinkedReport()
  verify(copied, requestId, '暂时无法查询', '时间　未记录', '模型　已隐藏')
})
