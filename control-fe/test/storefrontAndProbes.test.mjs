import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { createSSRApp, proxyRefs } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { mediaUsage, mergeProbeReceipt, probePrice } from '../src/utils/probe.js'
import { readinessRows } from '../src/utils/storefront.js'

let vite, client
before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()],
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  client.adminSession.permissions = ['catalog', 'audit', 'pricing']
})
after(async () => vite?.close())

async function render(path, props = {}) {
  const view = (await vite.ssrLoadModule('/src/' + path + '.vue')).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(attrs, ctx) {
      const bindings = view.setup(attrs, ctx)
      page = proxyRefs(bindings)
      return bindings
    },
  }, props))
  return { page, html }
}

const endpoint = { id: 'channel', protocols: ['dashscope-video', 'openai-images'] }
const estimate = { endpointId: 'channel', protocol: 'dashscope-video', publicModel: 'clip', providerModel: 'video',
  providerId: 'bailian-beijing', region: 'cn-beijing', spec: '720P · 2 秒', media: true, calls: 1, currency: 'CNY', amount: '1.20' }
const response = data => Response.json({ code: 200, data, message: '' })

test('opening history, quoting, cancellation and double clicks cannot issue an unconfirmed probe', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    const body = JSON.parse(init.body)
    calls.push({ url, body })
    return response(url.endsWith('/estimate') ? { estimate, publicModels: ['clip'] }
      : { media: true, state: 'processing', probedAt: new Date().toISOString(), requestId: 'original', taskId: 'task' })
  })
  const { page } = await render('views/CatalogView')
  page.probeDialog = { showModal() {} }
  page.openProbeModal(endpoint)
  await page.executeProbe()
  assert.equal(calls.length, 0)
  await Promise.all([page.previewProbe(), page.previewProbe()])
  assert.equal(calls.length, 1)
  assert.ok(calls[0].url.endsWith('/channel/estimate'))
  assert.equal(calls[0].body.confirmation, undefined)
  page.resetQuote()
  await page.executeProbe()
  assert.equal(calls.length, 1)
  await page.previewProbe()
  page.probeProtocol = 'openai-images'
  await page.executeProbe()
  assert.equal(calls.length, 2)
  page.probeProtocol = 'dashscope-video'
  await Promise.all([page.executeProbe(), page.executeProbe()])
  assert.equal(calls.length, 3)
  assert.ok(calls[2].url.endsWith('/channel/probe'))
  assert.deepEqual(calls[2].body.confirmation, estimate)
  await page.previewProbe()
  assert.equal(calls.length, 3)
})

test('confirmation distinguishes real zero, absent prices and incompatible prepaid limits', async () => {
  const plan = { estimate, publicModels: ['clip'] }
  const { html } = await render('components/ProbeConfirmation', { plan })
  for (const text of ['CNY 1.20', '720P · 2 秒', '确认发起', '北京', '不重试、不换站', '1 次']) assert.ok(html.includes(text))
  assert.equal(probePrice({ ...estimate, amount: '0' }), 'CNY 0')
  const blocked = { ...estimate, priceSource: 'DEFAULT_ZERO', amount: '0', blocked: '预付限制冲突' }
  const disabled = (await render('components/ProbeConfirmation', { plan: { ...plan, estimate: blocked } })).html
  for (const text of ['费用未知，可能产生费用', '预付限制冲突', 'disabled']) assert.ok(disabled.includes(text))
  await assert.rejects(client.controlApi.runEndpointProbe('channel', estimate.protocol, blocked))
})

test('poll just the original receipt and keep a late result separate from a new task', async t => {
  const report = { requestId: 'orig', taskId: 'fixed', media: true, state: 'processing', estimate,
    latencyMs: 33, probedAt: new Date(Date.now() - 310000).toISOString() }
  const receipt = { requestId: 'orig', taskId: 'fixed', taskStatus: 'succeeded', amount: '1.10', currency: 'CNY',
    purchaseStatus: 'priced', usage: { duration: 2 } }
  const lost = { ...report, state: 'unknown', taskId: undefined }
  assert.equal(mergeProbeReceipt(lost, receipt).taskId, 'fixed')
  assert.equal(mergeProbeReceipt(lost, { ...receipt, taskStatus: 'accepted' }).state, 'processing')
  assert.equal(mergeProbeReceipt(lost, { ...receipt, requestId: 'another' }), lost)
  assert.equal(mergeProbeReceipt(report, { ...receipt, taskId: 'new' }), report)
  assert.equal(mergeProbeReceipt(report, { ...receipt, requestId: 'another' }), report)
  assert.equal(mediaUsage({ generated_images: 1 }), '1 张')
  let reads = 0
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.method, 'GET')
    assert.ok(url.endsWith('/channel/probe/receipt?requestId=orig&taskId=fixed'))
    return response({ receipt: ++reads === 1 ? null : receipt })
  })
  const { page } = await render('views/CatalogView')
  page.probeTarget = endpoint
  page.probeReport = report
  await page.refreshReceipt(false)
  assert.equal(page.probeReport.state, 'unknown')
  await page.refreshReceipt()
  assert.equal(page.probeReport.state, 'pass')
  assert.equal(reads, 2)
  const { html } = await render('components/MediaProbeReport', { report: page.probeReport })
  for (const text of ['1.10', '1.20', '2 秒', 'orig', 'fixed']) assert.ok(html.includes(text))
})

test('readiness loads on demand, never sends money, email or model requests and never marks saved as verified', async t => {
  const site = { mailConfigured: true, socialSignIns: 0, published: 1, verified: 1, days: 7,
    currency: 'CNY', channels: 1, compatibleChannels: 0, offers: 1, usableOffers: 0 }
  const endpoint = { priceSource: 'DEFAULT_ZERO', saleReady: true, purchaseReady: false }
  const preview = { models: [{ publicModel: 'public', authorized: true, apis: [{ endpoints: [endpoint] }] }] }
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.method, 'GET')
    calls.push(url)
    return response(url.endsWith('readiness') ? site : preview)
  })
  const { page } = await render('components/StorefrontReadiness')
  assert.deepEqual(calls, [])
  await page.check()
  assert.equal(calls.length, 2)
  assert.ok(calls.some(url => url.endsWith('/pricing/preview?targetMode=new_personal_user')))
  assert.deepEqual(page.rows.map(r => r.ok), [true, true, false, false])
  assert.ok(page.rows[0].status.includes('待验证'))
  assert.equal(page.rows[1].status, '已验证')
  assert.equal(page.rows[2].links[1][2].model, 'public')
  assert.equal(page.rows[3].links[1][2].tab, 'rechargeOffers')
  endpoint.priceSource = 'CARD'
  endpoint.purchaseReady = true
  assert.equal(readinessRows(site, preview)[2].ok, true)
  endpoint.admissionIssues = ['缺少预付规格']
  assert.equal(readinessRows(site, preview)[2].ok, false)
  assert.equal(readinessRows(null, preview)[1].status, '未查到')
})

test('compatibility recheck uses a confirmed single field, exact saved rules, real wire evidence and a valid reply', async t => {
  const rewrite = 'role: developer -> system'
  const field = 'role: developer'
  const report = { protocol: 'openai-chat', probedAt: '2026-12-12T00:00:00Z', requestId: 'native',
    appliedCompat: { rewriteRules: [rewrite], stripFields: [] }, estimate: { publicModel: 'public' },
    cases: [{ field, status: 'fail', httpStatus: 400, suggestion: { type: 'rewrite', field: rewrite } },
      { field: 'tools', status: 'pass' }, { field: 'image_url', status: 'blocked' },
      { field: 'max_completion_tokens', status: 'fail', httpStatus: 422, suggestion: { type: 'rewrite', field: 'max_completion_tokens -> max_tokens' } },
      { field: 'tools2', status: 'fail', httpStatus: 503 }],
  }
  const calls = []
  let current = report
  const result = { requestId: 'repeat', endpointId: 'endpoint-a', ok: true, httpStatus: 200,
    outboundBody: { messages: [{ role: 'system' }] }, bodyText: JSON.stringify({ choices: [{ message: { content: 'ok' } }] }) }
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, method: init.method, body: init.body && JSON.parse(init.body) })
    return response(init.method === 'GET' ? current : result)
  })
  const props = { endpointId: 'endpoint-a', protocol: 'openai-chat', report }
  const { page, html } = await render('components/CompatRules', props)
  assert.equal(calls.length, 0)
  for (const name of ['已开启转换待复测', '原生支持', '本地拦截', '不支持', '上游报错']) assert.ok(html.includes(name), name)
  globalThis.window = { confirm: () => false }
  await page.retest(field)
  assert.equal(calls.length, 0)
  window.confirm = question => question.includes('1 次模型调用') && question.includes('可能产生费用')
  await Promise.all([page.retest(field), page.retest(field)])
  assert.deepEqual(calls.map(c => c.method), ['GET', 'POST'])
  assert.equal(calls[1].url, '/admin/v1/api/diagnostics/playground/invoke')
  assert.deepEqual(calls[1].body, { protocol: 'openai-chat', endpointId: 'endpoint-a', publicModel: 'public',
    features: [field], applyCompatTransform: true, stream: false, prompt: 'Reply with JSON {"ok":true}.' })
  assert.equal(page.rows[0].state.label, '网关已适配')
  assert.equal(report.cases[0].status, 'fail')
  assert.equal(report.requestId, 'native')
  result.outboundBody.messages = [{ role: 'developer' }]
  await page.retest(field)
  assert.equal(page.rows[0].state.label, '已开启转换待复测')
  result.outboundBody.messages = [{ role: 'system' }]
  result.bodyText = '{}'
  await page.retest(field)
  assert.equal(page.rows[0].state.label, '已开启转换待复测')
  current = { ...report, appliedCompat: { rewriteRules: [] } }
  const before = calls.length
  await page.retest(field)
  assert.equal(calls.length, before + 1)
  assert.ok(page.error.includes('变化'))
  assert.ok(calls.every(c => c.method !== 'PUT'))
})

test('a factory rule can be switched off before the first probe and later recommendations never re-enable it', async t => {
  const role = 'role: developer -> system'
  const writes = []
  const preset = { rewriteRules: [role], stripFields: ['stream_options'], hideUnrequestedUsageFrame: true }
  let current = { appliedCompat: preset }
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method === 'GET') return response(current)
    assert.equal(init.method, 'PUT')
    assert.equal(url, '/admin/v1/api/catalog/endpoints/endpoint-a/compat-transform')
    current = { appliedCompat: JSON.parse(init.body) }
    writes.push(current.appliedCompat)
    return response(null)
  })
  const props = { endpointId: 'endpoint-a', protocol: 'openai-chat' }
  const first = await client.controlApi.getEndpointProbe(props.endpointId)
  assert.deepEqual(first.data, current)
  const { page } = await render('components/CompatRules', { ...props, report: first.data })
  assert.equal(page.draft.rewriteRules[0], role)
  page.draft.rewriteRules = []
  await Promise.all([page.save(), page.save()])
  assert.deepEqual(writes, [{ rewriteRules: [], stripFields: ['stream_options'], hideUnrequestedUsageFrame: true }])
  current = { ...current, protocol: props.protocol, probedAt: '2026-12-12T00:00:00Z', cases: [
    { field: 'role: developer', status: 'fail', suggestion: { type: 'rewrite', field: role } },
  ] }
  const refresh = await render('components/CompatRules', { ...props, report: (await client.controlApi.getEndpointProbe(props.endpointId)).data })
  assert.equal(refresh.page.rows[0].state.label, '不支持')
  assert.deepEqual(refresh.page.draft.rewriteRules, [])
  refresh.page.draft.hideUnrequestedUsageFrame = false
  await refresh.page.save()
  assert.deepEqual(writes[1].rewriteRules, [])
})

test('compatibility evidence requires completed, nonempty, format-appropriate Chat output', async () => {
  const { compatRequest, verifiedCompat } = await vite.ssrLoadModule('/src/utils/probe.js')
  const complete = { requestId: 'repeat', endpointId: 'a', ok: true, httpStatus: 200 }
  const checkStream = (bodyText, outboundBody = { stream: true }) => verifiedCompat(compatRequest('a', 'stream_options.include_usage'),
    { ...complete, outboundBody, bodyText })
  const frame = content => 'data: ' + JSON.stringify({ choices: [{ delta: { content } }] }) + '\n\n'
  const done = 'data: [DONE]\n\n'
  assert.ok(checkStream(frame('ok') + done))
  assert.equal(checkStream(frame('ok')), false)
  assert.equal(checkStream(frame({}) + done), false)
  assert.equal(checkStream(frame('ok') + 'data: {"error":{}}\n\n' + done), false)
  assert.equal(checkStream(frame('ok') + done, { stream: true, stream_options: {} }), false)

  const reply = content => JSON.stringify({ choices: [{ message: { content } }] })
  const checkSchema = content => verifiedCompat(compatRequest('a', 'response_format.json_schema'),
    { ...complete, outboundBody: { response_format: { type: 'json_object' } }, bodyText: reply(content) })
  assert.ok(checkSchema('{"ok":true}'))
  assert.equal(checkSchema('ok'), false)
  assert.equal(checkSchema('[]'), false)
  const checkMax = outboundBody => verifiedCompat(compatRequest('a', 'max_completion_tokens'),
    { ...complete, outboundBody, bodyText: reply('ok') })
  assert.ok(checkMax({ max_tokens: 12 }))
  assert.equal(checkMax({ max_tokens: 12, max_completion_tokens: 12 }), false)
})
