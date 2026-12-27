import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { effectScope, nextTick, proxyRefs, reactive, ssrContextKey } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { parse } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'
import { validKeyTag, validModelKey } from '../src/utils/modelKey.js'
import { modelQuote } from '../src/utils/modelQuote.js'
import { createDemoState } from '../src/api/demoData.js'
import { modelBadge } from '../src/utils/modelPromotion.js'
import { formatDecimalMoney, requestChargeLabel } from '../src/utils/format.js'
import { readModelPreview, readPlaygroundPreview } from '../src/api/modelPreview.js'

const team = { id: 'team-a', name: '个人团队', billingMode: 'PREPAID', personal: true, models: ['fixture-chat'] }
const department = { id: 'department', name: '研发部', billingMode: 'POSTPAID', internalUse: true, models: ['fixture-chat'] }
const model = { publicModel: team.models[0], category: 'chat', protocols: ['openai-chat'] }
const api = '/portal/v1/api'
const account = `${api}/account/teams/${team.id}`
const login = 'lgs_' + 'x'.repeat(43)
const key = 'sk-userapi-dev-' + 'A_9-'.repeat(10) + 'Xy0'
const charge = {
  teamId: team.id, publicModel: model.publicModel, credentialKind: 'playground', protocol: 'openai-chat', delivered: true,
  ready: true, requestId: 'request-one', saleStatus: 'priced', saleAmount: '0.000500',
  saleCurrency: 'CNY', holdState: 'settled', holdAmount: '0.010000', holdWalletBacked: true,
}
const pageData = data => Response.json({ code: 200, message: '', data })
const stored = []
let vite, session, portalApi

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem(...args) { stored.push(args) } }
  globalThis.sessionStorage = { getItem: () => login, setItem(...args) { stored.push(args) } }
  if (!globalThis.navigator) globalThis.navigator = {}
  globalThis.window = { location: { origin: 'https://fixture.invalid' } }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  })
  const client = await vite.ssrLoadModule('/src/api/client.js')
  session = client.session
  portalApi = client.portalApi
})
beforeEach(() => {
  session.mode = 'live'
  session.token = login
  stored.length = 0
})
after(async () => vite?.close())

// 直接执行 Vue 组件的 setup、页面处理函数和模板。Vite 不监听端口，所有请求都使用本地模拟。
async function render(name, initial = {}, props = {}) {
  const view = (await vite.ssrLoadModule(`/src/${name === 'KeyIssuePanel' ? 'components' : 'views'}/${name}.vue`)).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(properties, context) {
      const bindings = view.setup(properties, context)
      page = proxyRefs(bindings)
      Object.assign(page, initial)
      return bindings
    },
  }, { team, ...props }))
  // Element Plus wraps slot text in Vue fragment boundaries. Keep actual elements and all attributes.
  return { page, html: html.replaceAll('<!--[-->', '').replaceAll('<!--]-->', '') }
}

test('内部部门的新签和编辑均只提交限速，不会把旧金额草稿带到后端', async t => {
  const original = session.user
  t.after(() => { session.user = original })
  session.user = { id: 'owner', teams: [team, department] }
  const record = { id: 'key-id', userId: 'owner', teamId: department.id, name: 'dev', budgetLimit: '1', budgetUsed: '1' }
  const writes = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (!init.body) return pageData([record])
    writes.push({ url, body: JSON.parse(init.body) })
    return pageData({ id: record.id, apiKey: key })
  })
  const issue = await render('KeyIssuePanel', {}, { team: department })
  const edit = await render('KeysView', { keys: [record] }, { team: department })
  for (const { html } of [issue, edit]) {
    assert.ok(!html.includes('预算') && !html.includes('余额查询'))
    assert.ok(html.includes('RPM') && html.includes('TPM'))
  }
  const draft = { budgetPeriod: 'daily', budgetCurrency: 'USD', budgetLimit: '0.0000000001', rpmLimit: '123', tpmLimit: '4567' }
  issue.page.openCreate()
  Object.assign(issue.page.form, draft, { name: 'dev' })
  await issue.page.submitCreate()
  edit.page.openGuardrails(record)
  Object.assign(edit.page.guardForm, draft)
  await edit.page.saveGuardrails()
  assert.deepEqual(writes.map(w => w.url), [`${api}/account/keys`, `${api}/account/keys/key-id/guardrails`])
  for (const { body } of writes) {
    assert.deepEqual(Object.keys(body).filter(field => field.startsWith('budget')), [])
    assert.equal(body.rpmLimit, 123)
    assert.equal(body.tpmLimit, 4567)
  }
  const { budgetFields } = await vite.ssrLoadModule('/src/utils/keyGuardrails.js')
  assert.equal(budgetFields(team, draft).budgetLimit, '0.0000000001')
  assert.equal(budgetFields(team, { ...draft, budgetLimit: '' }, true).budgetLimit, '-1')
})

test('内部部门展示授权和调用用量，空报价不重试，不显示另一个团队的金额', async t => {
  const amount = '8123.4567890123'
  const item = { ...model, teamQuote: { mode: 'INTERNAL', prices: [] }, price: { rates: { output: amount } } }
  const props = { team: department }
  assert.deepEqual(modelQuote(item, department), { mode: 'INTERNAL', discount: null, tables: [] })
  const catalog = await render('ModelsView', { items: [item], selected: item }, props)
  assert.ok(catalog.html.includes('用量计入部门') && !catalog.html.includes('重试报价'))
  assert.ok(!catalog.html.includes('暂未获取到') && !catalog.html.includes(amount))
  const reads = []
  t.mock.method(globalThis, 'fetch', async url => {
    reads.push(url.split('?')[0])
    return pageData({ statuses: [{ requests: 17 }] })
  })
  const overview = await render('OverviewView', { statement: { statuses: [{ requests: 17 }] } }, props)
  const playground = await render('PlaygroundView', { chatModels: [model] }, props)
  for (const { html } of [overview, playground]) {
    assert.ok(html.includes('内部部门'))
    assert.ok(!html.includes('授信') && !html.includes('充值') && !html.includes('查看签约报价'))
  }
  await overview.page.load()
  await playground.page.loadWallet()
  assert.deepEqual(reads, [`${api}/account/teams/${department.id}/billing/statement`])
  const commercial = await render('OverviewView', { wallet: { creditLimit: '-1' } }, {
    team: { ...team, billingMode: 'POSTPAID', personal: false },
  })
  assert.ok(commercial.html.includes('授信额度') && !commercial.html.includes('内部部门'))
  const { requestAdvice, supportReport } = await vite.ssrLoadModule('/src/utils/supportReport.js')
  const declined = { httpStatus: 402 }
  const report = supportReport(department, declined)
  assert.ok(report.includes('所属部门') && !report.includes('授信'))
  assert.ok(requestAdvice(declined, true).includes('所属部门'))
  assert.ok(supportReport(team, declined).includes('请核对余额或授信'))
})

test('内部部门按本人已交付记录确认用量，缺失用量或其他部门仍不可确认', async t => {
  const { firstRequestGuide, reviewableReceipt } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const requestId = '018b160e-05d1-7ac0-bb95-a11123456789'
  const receipt = {
    ...charge, teamId: department.id, requestId, billingMode: 'POSTPAID', acceptedAt: '2026-04-01T13:03:23Z',
    saleStatus: 'not_billable', saleAmount: '-1', saleCurrency: '', holdState: 'none', holdWalletBacked: false,
    cacheHitTokens: 0, cacheMissTokens: 123, outputTokens: 27, cacheWriteTokens: 0,
  }
  const guide = firstRequestGuide('live', 'owner', department.id, true)
  guide.remember(requestId, receipt.credentialKind, receipt)
  const props = { initialFilter: { requestId }, guide, team: department }
  const row = { ...receipt, status: 'not_billable', amount: '4343.2187654321', amountBeforeDiscount: '4343.2187654321' }
  const { page, html } = await render('BillingView', { linkedReceipt: receipt, requests: { items: [row], total: 1 } }, props)
  assert.ok(html.includes('命中 0 · 未命中 123') && html.includes('确认已核对'))
  for (const hidden of ['授信', '充值', '邀请返佣', '折前刊例', '出账金额', row.amount]) assert.ok(!html.includes(hidden), hidden)
  const reads = []
  t.mock.method(globalThis, 'fetch', async url => {
    reads.push(url.split('?')[0])
    return pageData({ items: [row], total: 1 })
  })
  await page.load()
  assert.deepEqual(reads, [`${api}/account/teams/${department.id}/billing/requests`])
  assert.equal(page.canConfirm, true)
  assert.equal(reviewableReceipt(receipt, department.id, requestId), false)
  for (const change of [{ cacheMissTokens: -1 }, { teamId: team.id }, { delivered: false }, { saleStatus: 'missing_price' }]) {
    guide.confirm({ ...receipt, ...change })
    assert.equal(guide.playground.checkedId, '')
  }
  guide.confirm(receipt)
  assert.equal(guide.playground.checkedId, requestId)
})

test('Key 标签按字符校验，演示密钥的随机段、脱敏前后缀和正式格式一致', async () => {
  for (const bad of ['', '-a', 'a-', 'x_1', 'DEV', 'a b', '甲', 'a'.repeat(17)]) assert.equal(validKeyTag(bad), false)
  for (const good of ['0', 'a--b', 'a'.repeat(16)]) assert.equal(validKeyTag(good), true)
  assert.ok(validModelKey(key))
  for (const bad of [login, 'sk-' + 'a'.repeat(42), key + '=', 'sk--' + 'b'.repeat(43), 'sk-A-' + 'b'.repeat(43)]) {
    assert.equal(validModelKey(bad), false)
  }
  session.mode = 'demo'
  session.demo = { keys: [], me: { teams: [team] } }
  for (const tag of ['', 'userapi-dev', 'x'.repeat(16)]) {
    const { apiKey } = await portalApi.createKey({ teamId: team.id, keyTag: tag })
    const prefix = tag ? `sk-${tag}-` : 'sk-'
    assert.ok(validModelKey(apiKey))
    assert.ok(apiKey.startsWith(prefix))
    assert.equal(apiKey.length, prefix.length + 43)
    assert.equal(session.demo.keys[0].keyPrefix, `${apiKey.slice(0, -39)}••••${apiKey.slice(-4)}`)
    assert.ok(!JSON.stringify(session.demo.keys).includes(apiKey))
  }
})

test('签发时校验且留空不传标签，取消关闭和复制失败均保留一次性密钥，跳转只传记录 ID', async t => {
  const writes = []
  const opens = []
  const dialog = { showModal() {}, close: t.mock.fn() }
  const original = session.user
  t.after(() => { session.user = original })
  session.user = { id: 'owner', teams: [team] }
  const { page, html } = await render('KeyIssuePanel', {}, { onClose: dialog.close, onOpenPlayground: value => opens.push(value) })
  assert.ok(html.includes('业务标签'))
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method !== 'POST') return pageData([{ id: 'key-id', teamId: team.id, userId: 'owner' }])
    assert.equal(url, `${api}/account/keys`)
    writes.push(JSON.parse(init.body))
    return pageData({ id: 'key-id', apiKey: key })
  })
  page.openCreate()
  Object.assign(page.form, { name: 'service', keyTag: 'bad-' })
  await page.submitCreate()
  assert.equal(writes.length, 0)
  page.form.keyTag = 'userapi-dev'
  await Promise.all([page.submitCreate(), page.submitCreate()])
  assert.equal(writes.length, 1)
  assert.equal(writes[0].keyTag, 'userapi-dev')
  page.closeCreate()
  assert.equal(page.confirmAction, 'close')
  assert.equal(dialog.close.mock.callCount(), 0)
  page.returnToResult()
  assert.equal(page.confirmAction, '')
  const clipboard = { writeText: t.mock.fn(async () => { throw new Error('blocked') }) }
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: clipboard })
  await page.copyIssued(true)
  assert.equal(page.copyFailed, true)
  assert.equal(page.issuedSecret.apiKey, key)
  assert.equal(dialog.close.mock.callCount(), 0)
  assert.equal(opens.length, 0)
  clipboard.writeText.mock.mockImplementation(async text => { assert.equal(text, key) })
  await page.copyIssued(true)
  assert.equal(dialog.close.mock.callCount(), 1)
  assert.deepEqual(opens, [{ keyId: 'key-id' }])
  assert.equal(page.issuedSecret, null)
  assert.equal(stored.length, 0)
  page.openCreate()
  page.form.name = 'default'
  await page.submitCreate()
  assert.ok(!Object.hasOwn(writes[1], 'keyTag'))
})

test('四种在线体验协议均通过门户身份发送，模型入口拒绝误贴网页会话', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, init })
    return Response.json({ ok: true }, { headers: { 'X-Request-Id': 'request-one' } })
  })
  for (const [protocol, path] of [
    ['openai-chat', 'v1/chat/completions'],
    ['openai-responses', 'v1/responses'],
    ['anthropic-messages', 'v1/messages'],
    ['google-gemini', 'v1beta/models/fixture-chat:generateContent'],
  ]) {
    const form = { protocol, publicModel: model.publicModel, userPrompt: 'hi', stream: false, maxTokens: '' }
    const onHeaders = t.mock.fn()
    const onText = t.mock.fn()
    await readPlaygroundPreview(form, team.id, login, undefined, onHeaders, onText)
    const { url, init } = calls.at(-1)
    assert.equal(url, `${account}/playground/${path}`)
    assert.equal(init.headers.Authorization, `Bearer ${login}`)
    assert.equal(init.redirect, 'error')
    assert.equal(init.credentials, 'omit')
    assert.ok(!init.body.includes(login))
    assert.deepEqual(onHeaders.mock.calls[0].arguments, [200, 'request-one'])
    assert.equal(onText.mock.calls[0].arguments[0], '{"ok":true}')
    await assert.rejects(readModelPreview(form, login))
    await assert.rejects(readPlaygroundPreview(form, team.id, key))
  }
  assert.equal(calls.length, 4)
})

test('从模型详情进入在线体验时选中原模型，失去授权后等待用户重新选择', async t => {
  const original = session.user
  t.after(() => { session.user = original })
  session.user = { id: 'owner', teams: [team] }
  let preset
  const detail = await render('ModelsView', { items: [model], selected: model }, {
    onOpenPlayground(value) { preset = value },
  })
  detail.page.trySelectedModel()
  assert.deepEqual(preset, { publicModel: model.publicModel, protocol: 'openai-chat' })
  const items = [{ ...model, publicModel: 'another-chat' }, model]
  t.mock.method(globalThis, 'fetch', async () => pageData({ items, total: items.length }))
  const { page } = await render('PlaygroundView', {}, { preset })
  await page.loadModels()
  assert.equal(page.form.publicModel, model.publicModel)
  items.pop()
  await page.loadModels()
  assert.equal(page.form.publicModel, '')
  assert.equal(page.ready, false)
})

test('Playground 默认不查 Key，按登录团队流式直聊并查本人费用，展开高级区才使用指定 Key', async t => {
  const calls = []
  let available = '1.0000'
  const wallet = () => ({ billingMode: 'PREPAID', available, currency: 'CNY' })
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push([url, init.headers.Authorization])
    if (url.startsWith(`${api}/catalog/models?`)) return pageData({ items: [model], total: 1 })
    if (url === `${account}/wallet`) return pageData(wallet())
    if (url === `${account}/billing/requests/request-one`) return pageData(charge)
    if (url === `${account}/analytics/requests/request-one/timing`) return pageData({ ready: true, ttftMs: 8 })
    if (url === `${account}/playground/v1/chat/completions`) {
      available = '0.9995'
      const stream = ['a', 'b'].map(content => `data: ${JSON.stringify({ choices: [{ delta: { content } }] })}\n\n`).join('')
      return new Response(stream + 'data: [DONE]\n\n', { headers: { 'X-Request-Id': 'request-one' } })
    }
    if (url === '/gateway/v1/chat/completions') return Response.json({ choices: [{ message: { content: 'advanced' } }] })
    throw new Error('unexpected URL')
  })
  const { page } = await render('PlaygroundView')
  await page.loadModels()
  assert.deepEqual([...page.availableModels], team.models)
  assert.equal(page.form.publicModel, model.publicModel)
  assert.equal(page.debugKey, false)
  assert.equal(page.ready, true)
  await page.runTest()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(page.messages.at(-1).content, 'ab')
  assert.equal(page.lastMeta.requestId, 'request-one')
  assert.equal(page.lastMeta.ttftMs, 8)
  assert.equal(page.lastMeta.charge.saleAmount, charge.saleAmount)
  assert.equal(page.walletLabel, '可用余额 ¥1.00')
  assert.equal(page.walletTitle, '可用余额 ¥0.9995')
  assert.ok(!calls.some(([path]) => path.includes('/keys') || path.startsWith('/gateway/')))
  assert.ok(calls.every(([, auth]) => auth === `Bearer ${login}`))
  page.toggleDebugKey()
  Object.assign(page.form, { userPrompt: 'next', stream: false })
  page.modelKey = login
  assert.equal(page.ready, false)
  page.modelKey = key
  await page.runTest()
  assert.deepEqual(calls.at(-1), ['/gateway/v1/chat/completions', `Bearer ${key}`])
  assert.equal(page.messages.at(-1).content, 'advanced')
  page.toggleDebugKey()
  assert.equal(page.modelKey, '')
  assert.equal(stored.length, 0)
})

test('Playground localizes a declined balance check while keeping the exact raw reply and other turns', async t => {
  const { locale, setLocale } = await vite.ssrLoadModule('/src/i18n/index.js')
  const original = locale.value
  t.after(() => setLocale(original))
  const { page } = await render('PlaygroundView', { chatModels: [model] })
  const raw = 'Insufficient available spending amount'
  t.mock.method(globalThis, 'fetch', async () => Response.json({ error: { message: raw } }, { status: 402 }))
  Object.assign(page.form, { publicModel: model.publicModel, userPrompt: 'Reply OK', maxTokens: '16' })
  await page.runTest()
  const answer = page.messages.at(-1)
  assert.equal(answer.issue.httpStatus, 402)
  assert.equal(JSON.parse(answer.rawEvents).error.message, raw)
  for (const [lang, title] of [['zh-CN', '可用额度不足'], ['en', 'Insufficient credit']]) {
    setLocale(lang)
    const other = { ...answer, rawEvents: '', issue: { httpStatus: 502 }, content: 'Upstream detail' }
    const { html } = await render('PlaygroundView', { chatModels: [model], messages: [answer, other] })
    const bodies = html.split('class="msg-body"').slice(1).map(part => part.slice(part.indexOf('>') + 1, part.indexOf('</div>')))
    assert.deepEqual(bodies, [title, 'Upstream detail'])
    assert.ok(html.split('class="raw-sse-pre mono"')[1].split('</pre>')[0].includes(raw))
  }
})

test('指定 Key 免费验权只按主动操作读取同源模型列表，不带门户会话、不重发和缓存', async t => {
  const { page } = await render('PlaygroundView', { chatModels: [model] })
  const calls = t.mock.method(globalThis, 'fetch', async () => Response.json({ data: [{ id: model.publicModel }] }))
  Object.assign(page.form, { publicModel: model.publicModel })
  page.toggleDebugKey()
  page.modelKey = login
  await page.checkAccess()
  page.modelKey = key
  assert.equal(calls.mock.callCount(), 0)
  await page.checkAccess()
  assert.equal(calls.mock.callCount(), 1)
  const [url, request] = calls.mock.calls[0].arguments
  assert.equal(url, '/gateway/v1/models')
  assert.equal(request.method, 'GET')
  assert.equal(request.mode, 'same-origin')
  assert.equal(request.redirect, 'error')
  assert.equal(request.credentials, 'omit')
  assert.equal(request.cache, 'no-store')
  assert.equal(request.headers.Authorization, 'Bearer ' + key)
  assert.ok(page.accessResult.includes('模型授权已确认'))
  assert.equal(page.messages.length, 0)
  calls.mock.mockImplementationOnce(async () => new Response(null, { status: 401 }))
  await page.checkAccess()
  assert.ok(page.accessResult.includes('可能还在同步'))
  assert.equal(calls.mock.callCount(), 2)
  calls.mock.mockImplementationOnce(async () => Response.json({ data: [{ id: 'different' }] }))
  await page.checkAccess()
  assert.ok(page.accessResult.includes('未授权'))
  assert.ok(!JSON.stringify(stored).includes(key))
})

test('402 按当前团队余额或授信给出下一步，保留草稿且仅按对应币种读取累计应收', async t => {
  const send = t.mock.method(globalThis, 'fetch', async () => new Response(null, { status: 402 }))
  const read = t.mock.method(portalApi, 'getWallet', async () => ({
    billingMode: 'PREPAID', currency: 'USD', available: '0.0000000001', reserved: '0.2300000001',
  }))
  const summary = t.mock.method(portalApi, 'getPostpaidSummary', async () => [
    { currency: 'CNY', receivable: '100' }, { currency: 'USD', receivable: '1.0000000001' },
  ])
  const draft = 'Try once'
  const { page } = await render('PlaygroundView', { chatModels: [model] })
  Object.assign(page.form, { publicModel: model.publicModel, userPrompt: draft })
  await page.runTest()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(page.form.userPrompt, draft)
  assert.ok(page.fundingDetail.includes('0.0000000001') && page.fundingDetail.includes('冻结 $0.2300000001'))
  assert.equal(summary.mock.callCount(), 0)
  read.mock.mockImplementationOnce(async () => ({
    billingMode: 'POSTPAID', creditCurrency: 'USD', creditLimit: '20', creditUsed: '19.9999999999',
  }))
  await page.runTest()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(send.mock.callCount(), 2)
  assert.equal(summary.mock.callCount(), 1)
  assert.ok(page.fundingDetail.includes('19.9999999999') && page.fundingDetail.includes('累计应收 $1.0000000001'))
  assert.ok(!page.fundingDetail.includes('充值'))
})

test('有文本但未收到结束事件时保留请求号和部分回复，查询原账单且不重发', async t => {
  const requestId = '018b160e-05d1-7ac0-bb95-a11123456780'
  const { firstRequestGuide } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const guide = firstRequestGuide('live', 'owner', team.id)
  const { page } = await render('PlaygroundView', { chatModels: [model] }, { guide })
  const send = t.mock.method(globalThis, 'fetch', async () => new Response('data: {"choices":[{"delta":{"content":"partial"}}]}\n\n', {
    headers: { 'X-Request-Id': requestId },
  }))
  const read = t.mock.method(portalApi, 'getRequestBilling', async () => ({ ...charge, requestId, holdState: 'review' }))
  t.mock.method(portalApi, 'getWallet', async () => null)
  page.form.publicModel = model.publicModel
  await page.runTest()
  await new Promise(resolve => setImmediate(resolve))
  assert.equal(page.messages.at(-1).content, 'partial')
  assert.equal(page.lastIssue.code, 'interrupted')
  assert.equal(guide.playground.requestId, requestId)
  assert.equal(guide.playground.checkedId, '')
  assert.equal(read.mock.calls[0].arguments[1], requestId)
  assert.equal(send.mock.callCount(), 1)
})

test('收到请求号前断开时只按业务时区查账，跨午夜包含两天，既不重发也不猜测请求号', async t => {
  const zone = session.timeZone
  t.after(() => { session.timeZone = zone })
  session.timeZone = 'Asia/Shanghai'
  const navigate = t.mock.fn()
  const { page } = await render('PlaygroundView', { chatModels: [model] }, { onNavigate: navigate })
  const send = t.mock.method(globalThis, 'fetch', async () => { throw new TypeError('connection reset') })
  const read = t.mock.method(portalApi, 'getRequestBilling', assert.fail)
  page.form.publicModel = model.publicModel
  await page.runTest()
  const issue = page.lastIssue
  assert.equal(issue.requestId, null)
  assert.equal(issue.code, 'interrupted')
  assert.equal(page.needsTimeLookup(issue), true)
  assert.equal(page.needsTimeLookup({ ...issue, requestId: '018b160e-05d1-7ac0-bb95-a11123456780' }), false)
  assert.equal(page.needsTimeLookup({ httpStatus: 402, requestId: null }), false)
  t.mock.method(Date, 'now', () => Date.parse('2026-12-21T16:00:01Z'))
  page.findByTime({ ...issue, timestamp: '2026-12-21T15:59:59Z' })
  assert.deepEqual(navigate.mock.calls[0].arguments, ['billing', { from: '2026-12-21T00:00:00+08:00', to: '2026-12-23T00:00:00+08:00' }])
  assert.equal(read.mock.callCount(), 0)
  assert.equal(send.mock.callCount(), 1)
})

test('Playground 仅在该轮因长度用尽且无可见正文时提示提高上限，保留思考、用量与下一轮输出', async t => {
  const { page } = await render('PlaygroundView', { chatModels: [model] })
  const responses = [
    new Response([
      'data: {"choices":[{"delta":{"reasoning_content":"先想"}}]}',
      'data: {"choices":[{"delta":{},"finish_reason":"length"}]}',
      'data: {"choices":[],"usage":{"prompt_tokens":63,"completion_tokens":16}}',
      'data: [DONE]',
    ].join('\n\n')),
    Response.json({ choices: [{ message: { content: 'OK' }, finish_reason: 'length' }] }),
    Response.json({ choices: [{ message: { content: '', reasoning_content: '未完成' }, finish_reason: 'stop' }] }),
    Response.json({ choices: [{ message: { content: '   ' }, finish_reason: 'length' }] }),
  ]
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, body: JSON.parse(init.body) })
    return responses.shift()
  })
  const showHint = async () => {
    const { html } = await render('PlaygroundView', { chatModels: [model], messages: [page.messages.at(-1)] })
    return html.includes('请调高最大输出 Token（Max Tokens）后重试')
  }
  Object.assign(page.form, { publicModel: model.publicModel, userPrompt: 'Reply OK', maxTokens: '16' })
  await page.runTest()
  assert.ok(await showHint())
  assert.equal(page.messages.at(-1).reasoning, '先想')
  assert.equal(page.messages.at(-1).content, '')
  assert.equal(page.lastMeta.output, 16)
  assert.equal(page.lastMeta.httpStatus, 200)
  assert.equal(calls.length, 1)
  assert.equal(calls[0].url, account + '/playground/v1/chat/completions')
  assert.equal(calls[0].body.max_tokens, 16)
  for (const expected of [false, false, true]) {
    Object.assign(page.form, { userPrompt: '下一条', stream: false })
    await page.runTest()
    assert.equal(await showHint(), expected)
  }
  assert.equal(calls.length, 4)
  assert.equal(page.messages[3].content, 'OK')
  assert.ok(!JSON.stringify(calls).includes('请调高'))
})

test('网页校验返回 HTTP 200 信封时展示失败原因，不把校验拒绝当作模型调用或发起查账', async t => {
  const { page } = await render('PlaygroundView')
  const calls = []
  t.mock.method(globalThis, 'fetch', async url => {
    calls.push(url)
    return Response.json({ code: 403, data: null, message: '无权使用该团队' }, { headers: { 'X-Request-Id': 'denied' } })
  })
  page.form.publicModel = model.publicModel
  await page.runTest()
  assert.equal(page.lastMeta.denied, true)
  assert.equal(page.messages.at(-1).content, '无权使用该团队')
  assert.deepEqual(calls, [`${account}/playground/v1/chat/completions`])
})

test('模型主角标优先推荐和上新，自动上新只接受含今天和 30 天前的真实发布日', () => {
  const badge = (tags, releaseDate, releaseMonth) => modelBadge({ tags, releaseDate, releaseMonth }, '2024-03-30')?.label
  for (const tag of ['Recommended', 'FEATURED']) assert.equal(badge(['new', 'hot', tag], '2024-03-30'), '推荐')
  assert.equal(badge(['Hot', 'NEW']), '新')
  assert.equal(badge(['Hot'], '2024-03-30'), '新')
  assert.equal(badge([], '2024-02-29'), '新')
  assert.equal(badge(['hot'], '2024-02-28'), '热门')
  for (const day of ['2024-03-31', '2024-02-30', '2024-03', '1970-01-01', 'invalid', null]) {
    assert.equal(badge(['newer', 'hotspot'], day, '2024-03'), undefined, day)
  }
})

test('卡片单字与详情全文共用推荐、上新、热门的优先级和色调', () => {
  const today = '2024-03-30'
  for (const [fields, label, shortLabel, tone] of [
    [{ tags: ['featured', 'hot', 'new'] }, '推荐', '荐', 'primary'],
    [{ tags: ['Hot'] }, '热门', '热', 'warning'],
    [{ tags: ['hot', 'new'] }, '新', '新', 'success'],
    [{ releaseDate: '2024-02-29' }, '新', '新', 'success'],
  ]) {
    assert.deepEqual(modelBadge(fields, today), { label, shortLabel, tone })
  }
})

test('发布覆盖后取消自动上新，列表、详情、标签和生命周期搜索只使用最终值', async t => {
  const previous = session.demo
  t.after(() => { session.demo = previous })
  session.mode = 'demo'
  const row = { ...model, publicModel: 'sample', lifecycle: 'deprecated', autoNew: false, releaseDate: '2026-12-15',
    guestVisible: true, tags: ['ordinary'], purchaseReference: { output: '9.100000000000000001' }, metadata: { private: true } }
  session.demo = { me: { teams: [] }, models: [row] }
  const page = await portalApi.listModels({ q: 'Deprecated', tag: 'ordinary', lifecycle: 'deprecated' })
  assert.equal(page.total, 1)
  assert.equal((await portalApi.listModels({ tag: 'hot' })).total, 0)
  assert.equal((await portalApi.listModels({ lifecycle: 'preview' })).total, 0)
  const result = await portalApi.getModelDetail(row.publicModel)
  assert.deepEqual(page.items[0], result)
  assert.equal(Object.hasOwn(result, 'purchaseReference'), false)
  assert.equal(Object.hasOwn(result, 'metadata'), false)
  assert.equal(modelBadge(result, '2026-12-26'), null)
  assert.equal(modelBadge({ ...result, tags: ['hot'] }, '2026-12-26').label, '热门')
  assert.equal(modelBadge({ ...result, autoNew: true }, '2026-12-26').label, '新')
  const { html } = await render('ModelsView', { items: page.items, selected: result })
  const [cards, detail] = html.split('role="dialog"')
  assert.ok(cards.includes('已弃用') && detail.includes('已弃用'))
})

test('演示目录先分档排序再分页，最新发布混排日和月，同一时间按公开名兜底', async t => {
  const previous = session.demo
  t.after(() => { session.demo = previous })
  session.mode = 'demo'
  const entry = (publicModel, tags, releaseDate, releaseMonth) => ({ ...model, publicModel, tags, releaseDate, releaseMonth, guestVisible: true })
  const rows = [
    entry('unknown-z', [], '1970-01-01'),
    entry('fresh', ['NEW'], '2026-11-28'),
    entry('hot', ['new', 'HOT'], '2026-08-01'),
    entry('month', [], '1970-01-01', '2026-11'),
    entry('recent', [], '2026-12-01'),
    entry('unknown-a', []),
    entry('top-b', ['Recommended'], '2026-11-01', '2027-01'),
    entry('top-a', ['FEATURED', 'hot'], '2026-11-01'),
    entry('top-month', ['recommended'], null, '2026-12'),
    entry('older', [], '2026-10-31'),
  ]
  session.demo = { me: { teams: [] }, models: rows }
  const ids = async filter => (await portalApi.listModels({ size: 20, ...filter })).items.map(item => item.publicModel)
  const top = ['top-month', 'top-a', 'top-b', 'hot', 'fresh', 'recent', 'month', 'older', 'unknown-a', 'unknown-z']
  assert.deepEqual(await ids({}), top)
  assert.deepEqual(await ids({ sort: 'recommended', page: 1, size: 3 }), top.slice(3, 6))
  assert.deepEqual(await ids({ sort: 'newest' }), [
    'recent', 'top-month', 'fresh', 'top-a', 'top-b', 'month', 'older', 'hot', 'unknown-a', 'unknown-z',
  ])
  assert.equal(rows[0].publicModel, 'unknown-z')
})

test('卡片和详情都只显示一个主角标，离线卡继承主角标且保留报价与转换徽章', async () => {
  const quote = { mode: 'CONTRACT_NET', rates: { output: '1.25' } }
  const promoted = {
    ...model, tags: ['featured', 'new', 'hot'], protocols: ['openai-chat', 'openai-batch'],
    protocolSupport: [{ protocol: 'openai-chat', mode: 'mixed' }],
    price: quote, batchPrice: { ...quote, mode: 'ENDPOINT_LIST', discount: '0.8' },
  }
  const { html, page } = await render('ModelsView', { items: [promoted], selected: promoted })
  const [cards, dialog] = html.split('role="dialog"')
  assert.equal(cards.split('model-badge').length - 1, 2)
  assert.equal(cards.split('>荐</span>').length - 1, 2)
  assert.equal(cards.split('aria-label="推荐"').length - 1, 2)
  assert.ok(!cards.includes('title="推荐"'))
  assert.equal(dialog.split('model-badge').length - 1, 1)
  assert.ok(dialog.includes('>推荐</span>'))
  assert.ok(cards.includes('aria-label="协议转换"'))
  assert.ok(cards.includes('合同净价'))
  assert.ok(cards.includes('8 折'))
  // ElSelect options mount in a browser popper. Verify the same choices passed to it in SSR.
  assert.deepEqual(page.sortOptions.map(item => item.value), ['recommended', 'newest', 'price_asc', 'context_desc'])
  const internal = await render('ModelsView', {}, { team: department })
  assert.deepEqual(internal.page.sortOptions.map(item => item.value), ['recommended', 'newest', 'context_desc'])
})

test('模型广场卡片只显示渠道起价，详情保留精确上限、免费、混合单位与游客参考价', async () => {
  const min = { cacheHit: '0', cacheMiss: '1.0', output: '0.5000000000000000001', native: { searchCall: '0.0048' } }
  const max = { cacheHit: '0', cacheMiss: '1.00', output: '0.5000000000000000002', native: { searchCall: '0.00480' } }
  const priced = {
    ...model,
    price: { mode: 'ENDPOINT_LIST', unit: 'MIXED', nativeUnits: { searchCall: 'PER_CALL' },
      prices: [{ currency: 'CNY', payableRates: { min, max }, listRates: { min, max } }] },
    guestPrice: { aggregation: 'MIN', prices: [{ currency: 'CNY', rates: { cacheMiss: '1.8' } }] },
  }
  const table = modelQuote(priced, team).tables[0]
  assert.equal(table.items.find(i => i.label === '输入').val, '¥1.00')
  assert.equal(table.items.find(i => i.label === '缓存命中').val, '免费')
  const minimum = '¥0.5000000000000000001 起'
  const range = `${minimum}（最高 ¥0.5000000000000000002）`
  assert.equal(table.items.find(i => i.label === '输出').val, minimum)
  assert.equal(table.text.find(i => i.key === 'output').payable, range)
  assert.equal(table.text.find(i => i.key === 'output').list, range)
  assert.equal(table.search, '¥0.0048 / 次')
  assert.equal(table.unit, '每百万 Token')
  const { html } = await render('ModelsView', { items: [priced], selected: priced })
  const [overview, detail] = html.split('role="dialog"')
  assert.ok(overview.includes(minimum))
  assert.ok(!overview.includes('¥0.5000000000000000002'))
  assert.ok(detail.split(range).length >= 3)
  assert.ok(html.includes('联网搜索'))
  assert.ok(!html.includes('MIXED'))
  const guest = await render('ModelsView', { items: [priced], selected: priced }, { team: null })
  assert.ok(guest.html.split('¥1.80 起').length >= 3)
  assert.ok(!guest.html.includes(range))
  assert.ok(!guest.html.includes('签约实付价'))
  assert.equal(modelQuote({ price: { prices: [] } }, team), null)
  const mediaOnly = modelQuote({ price: { nativeUnits: { imageOutput: 'PER_IMAGE' },
    prices: [{ currency: 'CNY', payableRates: { cacheMiss: '-1', output: '-1', native: { imageOutput: '0.20' } } }] } }, team)
  assert.equal(mediaOnly.tables[0].items[0].val, '¥0.20 / 张')
})

test('模型广场仅裁掉两位之后的尾零，单价、区间和小额费项不丢精度', () => {
  const min = { cacheMiss: '2.4000', cacheHit: '0.1920', output: '0.0005', cacheWrite: '0' }
  const max = { ...min, cacheMiss: '4.8000', output: '0.000500' }
  const quote = modelQuote({ price: { payableRates: { min, max }, listRates: min } }, team).tables[0]
  assert.deepEqual(quote.items.map(i => i.val), ['¥2.40 起', '¥0.192', '¥0.0005'])
  assert.equal(quote.text.find(row => row.key === 'cacheMiss').payable, '¥2.40 起（最高 ¥4.80）')
  assert.equal(quote.text.find(row => row.key === 'cacheMiss').list, '¥2.40')
  assert.equal(quote.text.find(row => row.key === 'cacheWrite').payable, '免费')
  const precise = modelQuote({ price: { rates: { output: '0.000000000000000000100' } } }, team)
  assert.equal(precise.tables[0].items[0].val, '¥0.0000000000000000001')
})

test('媒体原生价优先于补零的文本费项，混合模型和免费文本仍保留对应计价方式', () => {
  const free = { cacheHit: '0', cacheMiss: '0.00', output: 0, cacheWrite: '0.000', cacheWrite1h: '0' }
  const rates = { ...free, native: { imageInput: '0', imageOutput: '0.14400' } }
  const nativeUnits = { imageInput: 'PER_IMAGE', imageOutput: 'PER_IMAGE', videoSecond: 'PER_SECOND', searchCall: 'PER_CALL' }
  const table = payableRates => modelQuote({ price: { nativeUnits, payableRates } }, team).tables[0]
  const image = table({ min: rates, max: rates })
  assert.equal(image.unit, '按量计费')
  assert.deepEqual(image.items, [{ label: '输出图片', val: '¥0.144 / 张' }])
  assert.equal(image.text.length, 5)
  assert.equal(image.native.length, 2)
  const video = table({ min: { ...free, native: { videoSecond: '0' } }, max: { ...free, native: { videoSecond: '1.2000' } } })
  assert.equal(video.items[0].val, '免费起')
  assert.equal(video.native[0].payable, '免费起（最高 ¥1.20 / 秒）')
  const guest = modelQuote({ guestPrice: { aggregation: 'MIN', nativeUnits, rates } }, null).tables[0]
  assert.equal(guest.unit, '按量计费')
  assert.equal(guest.items[0].val, '¥0.144 / 张 起')
  const mixed = table({ min: rates, max: { ...rates, output: '0.0005' } })
  assert.equal(mixed.unit, '每百万 Token')
  assert.equal(mixed.items.at(-1).val, '免费起')
  assert.equal(mixed.text.find(r => r.key === 'output').payable, '免费起（最高 ¥0.0005）')
  assert.equal(table(free).items[0].val, '免费')
  const search = table({ ...free, native: { searchCall: '0.004800' } })
  assert.deepEqual(search.items, [{ label: '联网搜索', val: '¥0.0048 / 次' }])
  assert.equal(search.search, null)
})

test('离线 Batch 与实时卡共用公开模型名，分开展示报价、协议、接入方式，未获授权时隐藏离线卡', async () => {
  const rate = cacheMiss => ({ mode: 'ENDPOINT_LIST', prices: [{ payableRates: { cacheMiss } }] })
  const mixed = {
    ...model, displayName: 'Kimi K3', protocols: ['openai-chat', 'openai-batch'],
    capabilities: ['batch', 'streaming'], protocolSupport: [{ protocol: 'openai-chat' }, { protocol: 'openai-batch' }],
    price: rate('4.8000'), batchPrice: rate('2.4000'),
  }
  const pure = { ...mixed, protocols: ['openai-batch'], price: mixed.batchPrice }
  const { page, html } = await render('ModelsView', { items: [mixed], total: 1 })
  assert.equal(page.hasMore, false)
  assert.equal(page.visibleCount, 1)
  assert.ok(html.includes('已展示 2 张卡片'))
  assert.ok(html.includes('Kimi K3 · 离线 Batch'))
  assert.ok(html.includes('/v1/batches'))
  assert.equal(page.pricedItems.length, 2)
  const [online, offline] = page.pricedItems
  assert.equal(online.item.publicModel, model.publicModel)
  assert.equal(offline.item.publicModel, model.publicModel)
  assert.deepEqual(online.item.protocols, ['openai-chat'])
  assert.deepEqual(offline.item.protocols, ['openai-batch'])
  assert.deepEqual(online.item.protocolSupport, [{ protocol: 'openai-chat' }])
  assert.deepEqual(offline.item.protocolSupport, [{ protocol: 'openai-batch' }])
  assert.ok(!online.item.capabilities.includes('batch'))
  assert.equal(online.quote.tables[0].items[0].val, '¥4.80')
  assert.equal(offline.quote.tables[0].items[0].val, '¥2.40')
  page.openDetail(offline.item)
  assert.equal(page.detailCodeTab, 'batch')
  assert.ok(page.detailSnippet.includes('/v1/batches'))
  assert.ok(page.detailSnippet.includes(`"model": "${model.publicModel}"`))
  assert.equal(page.selectedPriceTables[0].items[0].val, '¥2.40')
  const dialog = (await render('ModelsView', { selected: offline.item, detailCodeTab: 'batch' })).html.split('role="dialog"')[1]
  assert.ok(dialog.includes('POST /v1/batches'))
  assert.ok(dialog.includes('离线 Batch 计价明细'))
  assert.ok(dialog.includes('¥2.40') && !dialog.includes('¥4.80'))
  assert.ok(!dialog.includes('在线体验'))
  page.openDetail(online.item)
  assert.ok(!page.detailCodeTabs.some(tab => tab.id === 'batch'))
  assert.equal(page.selectedPriceTables[0].items[0].val, '¥4.80')
  page.filter.category = 'chat'
  assert.deepEqual(page.pricedItems.map(row => row.item.category), ['chat'])
  page.filter.category = 'batch'
  assert.deepEqual(page.pricedItems.map(row => row.item.category), ['batch'])
  page.filter.category = ''
  page.filter.protocols = ['openai-batch']
  assert.deepEqual(page.pricedItems.map(row => row.item.category), ['batch'])
  page.filter.protocols = ['openai-chat']
  assert.deepEqual(page.pricedItems.map(row => row.item.category), ['chat'])
  page.filter.protocols = []
  page.items = [{ ...mixed, batchPrice: null }]
  assert.deepEqual(page.pricedItems.map(row => row.item.category), ['chat'])
  page.items = [pure]
  assert.deepEqual(page.pricedItems.map(row => row.item.category), ['batch'])
  page.items = [{ ...pure, batchPrice: null, price: null }]
  assert.equal(page.pricedItems.length, 0)
  const guestPrice = { aggregation: 'MIN', rates: { cacheMiss: '6.00' } }
  const guest = await render('ModelsView', { items: [{ ...mixed, guestPrice, batchPrice: { ...guestPrice, rates: { cacheMiss: '3.00' } } }] }, { team: null })
  assert.deepEqual(guest.page.pricedItems.map(row => row.quote.tables[0].items[0].val), ['¥6.00 起', '¥3.00 起'])
})

test('模型广场仅保留可打开详情和复制 ID 的卡片，厂商、发布日期和接入路径仍可在详情查看', async () => {
  const item = {
    ...model, vendor: { id: 'moonshot', name: '月之暗面 Kimi' }, releaseDate: '2026-08-19',
    protocols: ['openai-chat', 'openai-batch'], batchPrice: { mode: 'ENDPOINT_LIST', prices: [] },
  }
  const { page, html } = await render('ModelsView', { items: [item], total: 1 })
  const grid = html.split('role="dialog"')[0]
  for (const removed of ['视图切换', '列表对比视图', '卡片视图', '<table', 'mc-foot', '详情与接入']) {
    assert.ok(!grid.includes(removed), removed)
  }
  const cards = grid.split('<article').slice(1).map(s => s.split('</article>')[0])
  assert.equal(cards.length, 2)
  for (const card of cards) {
    assert.ok(card.includes('aria-haspopup="dialog"'))
    assert.ok(card.includes(`aria-label="复制模型 ID ${item.publicModel}"`))
    assert.ok(!card.includes(item.releaseDate))
  }
  const { html: detail } = await render('ModelsView', { selected: page.pricedItems[1].item, detailCodeTab: 'batch' })
  const dialog = detail.split('role="dialog"')[1]
  assert.ok(dialog.includes(item.vendor.name))
  assert.ok(dialog.includes(item.releaseDate) && dialog.includes('POST /v1/batches'))
})

// Vite 在 SSR 中会内联小图标，核对实际 src，兼容独立文件和内联 SVG。
async function assertLogo(html, icon) {
  const src = icon.startsWith('https://') ? icon : (await vite.ssrLoadModule(`/src/assets/vendors/${icon}`)).default
  const rendered = html.split('<img src="')[1]?.split('"')[0].replaceAll('&#39;', "'")
  assert.equal(rendered, src, icon)
}

test('千问、万相归入同一阿里巴巴筛选项，卡片与详情各自显示模型系列图标', async () => {
  session.mode = 'demo'
  session.demo = createDemoState()
  const { items, facets } = await portalApi.listModels({ vendorIds: ['alibaba'] })
  const qwen = items.find(m => m.publicModel.startsWith('qwen'))
  const wan = items.find(m => m.publicModel.startsWith('wan'))
  assert.ok(qwen && wan)
  assert.deepEqual(facets.vendors.filter(v => v.id === 'alibaba'), [{ id: 'alibaba', name: '阿里巴巴', count: items.length }])
  const { html } = await render('ModelsView', { items: [qwen, wan], selected: wan }, { team: null })
  const [filters, cards] = html.split('class="model-grid"')
  assert.ok(filters.includes('阿里巴巴'))
  await assertLogo(filters, 'qwen.svg')
  const [, first, second] = cards.split('<article')
  await assertLogo(first, 'qwen.svg')
  const [video, detail] = second.split('role="dialog"')
  await assertLogo(video, 'wan.svg')
  await assertLogo(detail, 'wan.svg')
})

test('厂商图标支持模型编号、公开名和中文名匹配，智谱别名与自定义图标的优先级保持一致', async () => {
  for (const [fields, icon] of [
    [{ modelCode: 'wan2.7-t2v' }, 'wan.svg'],
    [{ modelId: 'Wan3' }, 'wan.svg'],
    [{ publicModel: 'team/wan3' }, 'wan.svg'],
    [{ displayName: '通义万相 3.0' }, 'wan.svg'],
    [{ vendor: { id: 'zhipu' } }, 'zai.svg'],
    [{ vendor: { id: 'zai' } }, 'zai.svg'],
    [{ vendor: { name: '智谱 AI' } }, 'zai.svg'],
    [{ vendor: { name: 'Z.AI' } }, 'zai.svg'],
    [{ vendor: { id: 'zhipu', logoUrl: 'https://fixture.invalid/brand.svg' } }, 'https://fixture.invalid/brand.svg'],
  ]) {
    const selected = { ...model, vendor: { id: 'alibaba' }, ...fields }
    const { html } = await render('ModelsView', { selected })
    await assertLogo(html.split('role="dialog"')[1], icon)
  }
})

test('新增厂商按 ID 或中文名匹配矢量图标，未知厂商与空厂商显示 OpenAI 图标', async () => {
  const brands = [
    ['minimax', '稀宇科技'], ['kling', '快手可灵'], ['stepfun', '阶跃星辰'],
    ['xiaomi', '小米'], ['antdigital', '蚂蚁数科'], ['unisound', '云知声'],
  ]
  const cases = brands.flatMap(([id, name]) => [[{ id }, id], [{ name }, id]])
  cases.push([{ name: 'MiniMax' }, 'minimax'], [{ name: 'MiMo' }, 'xiaomi'], [{ name: '蚂蚁百灵' }, 'antdigital'],
    [{ id: 'custom-market', name: '自建厂商' }, 'openai'], [{}, 'openai'])
  for (const [vendor, icon] of cases) {
    const item = { ...model, vendor }
    const { html } = await render('ModelsView', { items: [item], selected: item })
    const [cards, dialog] = html.split('role="dialog"')
    await assertLogo(cards.split('<article')[1], icon + '.svg')
    await assertLogo(dialog, icon + '.svg')
    assert.ok(!html.includes('vendor-fallback') && !html.includes('vendor-mono'))
  }
})

test('已知厂商的自定义图标优先，加载失败使用 OpenAI 图标，更换地址后恢复自定义图标', async t => {
  const vendor = { id: 'kling', name: '可灵', logoUrl: 'https://fixture.invalid/kling.svg' }
  const { html } = await render('ModelsView', { items: [{ ...model, vendor }] })
  const [filters, cards] = html.split('class="model-grid"')
  await assertLogo(filters, vendor.logoUrl)
  await assertLogo(cards, vendor.logoUrl)

  // SSR 不触发图片下载，直接驱动组件的加载失败状态，并等待 Vue 处理地址变更。
  const component = (await vite.ssrLoadModule('/src/components/VendorLogo.vue')).default
  const props = reactive({ vendorId: vendor.id, logoUrl: vendor.logoUrl })
  const scope = effectScope()
  t.after(() => scope.stop())
  const app = createSSRApp({}).provide(ssrContextKey, {})
  const setup = () => proxyRefs(component.setup(props, { expose() {} }))
  const logo = scope.run(() => app.runWithContext(setup))
  assert.equal(logo.logoSrc, vendor.logoUrl)
  logo.externalFailed = true
  assert.equal(logo.logoSrc, (await vite.ssrLoadModule('/src/assets/vendors/openai.svg')).default)
  props.logoUrl = 'https://fixture.invalid/replacement.svg'
  await nextTick()
  assert.equal(logo.logoSrc, props.logoUrl)
})

test('模型卡片不标注常态生命周期，仍展示预览、弃用和退役提醒', async () => {
  const { page } = await render('ModelsView')
  for (const lifecycle of ['active', 'ACTIVE', ' Active ', '']) assert.deepEqual(page.cardFeatureTags({ lifecycle }), [])
  for (const [lifecycle, label] of [['preview', '预览中'], ['deprecated', '已弃用'], ['retired', '已退役']]) {
    assert.deepEqual(page.cardFeatureTags({ lifecycle }), [label])
  }
})

test('模型详情的上下文与输出规格双缺合并，单缺保留位置，已知零值与非整 K 上限准确展示', async () => {
  for (const [contextWindow, maxOutputTokens, expected] of [
    [-1, -1, '—'], [null, null, '—'], [8192, -1, '8K / —'], [-1, 1024, '— / 1K'], [8193, 0, '8193 / 0'],
  ]) {
    const { html } = await render('ModelsView', { selected: { ...model, contextWindow, maxOutputTokens } })
    const limits = html.split('上下文 / 最大输出')[1].split('</div>')[1]
    assert.equal(limits.split('>').at(-1).trim(), expected)
  }
})

test('卡片和详情共用十进制与二进制上下文单位，模态按中文顺序显示', async () => {
  for (const [value, label] of [[1_000_000, '1000K'], [1_048_576, '1024K'], [2_000_000, '2000K'], [2_097_152, '2048K'], [8192, '8K']]) {
    const selected = { ...model, contextWindow: value, maxOutputTokens: 8192,
      inputModalities: ['image', 'text'], outputModalities: ['text'] }
    const { html } = await render('ModelsView', { selected, items: [selected] })
    const [grid, detail] = html.split('role="dialog"')
    assert.ok(grid.includes(`${label} 上下文`))
    assert.ok(grid.includes(`data-el-tooltip="${value} Token"`))
    assert.ok(detail.includes(`${label} / 8K`))
    assert.ok(detail.includes(`data-el-tooltip="${value} Token / 8192 Token"`))
    assert.ok(detail.includes('文本、图像 → 文本'))
    assert.ok(!html.includes('977K 上下文') && !detail.includes('image, text'))
  }
})

test('模型卡仅占四槽，私有嵌角、标题尾标与价格条款各自归位，标签区域只展示能力', async () => {
  const items = [
    { ...model, description: '模型简介', price: { mode: 'CONTRACT_NET', payableRates: { output: '1.25' } } },
    { ...model, publicModel: 'discount', guestVisible: false, tags: ['new'], price: { mode: 'ENDPOINT_LIST', discount: '0.8', rates: { output: '1' } },
      protocolSupport: [{ protocol: 'openai-chat', mode: 'mixed' }] },
    { ...model, publicModel: 'private', guestVisible: false, tags: ['recommended'] },
    { ...model, publicModel: 'unpriced', guestVisible: true },
    { ...model, publicModel: 'public-new', guestVisible: true, tags: ['new'] },
    { ...model, publicModel: 'conversion', protocolSupport: [{ mode: 'converted' }] },
    { ...model, publicModel: 'regular', price: { mode: 'ENDPOINT_LIST', discount: '1', rates: { output: '1' } } },
    { ...model, publicModel: 'public-hot', displayName: '需要悬停才能完整阅读的长标题模型', tags: ['hot'] },
  ]
  const { html } = await render('ModelsView', { items })
  const cards = html.split('<article').slice(1).map(part => {
    const article = '<article' + part.split('</article>')[0] + '</article>'
    const { descriptor, errors } = parse(`<template>${article}</template>`)
    assert.deepEqual(errors, [])
    const slots = descriptor.template.ast.children[0].children.filter(node => node.tag)
    assert.deepEqual(slots.map(node => node.props.find(p => p.name === 'class').value.content.split(' ')[0]),
      ['mc-head', 'mc-desc', 'mc-tags', 'mc-price-box'])
    return slots.map(slot => slot.loc.source)
  })
  assert.equal(cards.length, items.length)
  const heads = cards.map(([head]) => head)
  const titles = heads.map(head => head.split('class="mc-title-row"')[1].split('</div>')[0])
  assert.ok(cards[0][1].includes('模型简介') && cards[0][3].includes('合同净价'))
  assert.ok(cards[1][3].includes('8 折') && heads[1].includes('私有'))
  assert.ok(heads[2].includes('私有') && titles[2].includes('>荐</span>'))
  assert.ok(cards[2][3].includes('未公开报价') && cards[3][3].includes('重试报价'))
  for (const [index, label, short] of [[1, '新', '新'], [2, '推荐', '荐'], [4, '新', '新'], [7, '热门', '热']]) {
    assert.equal(titles[index].split('>' + short + '</span>').length - 1, 1)
    assert.ok(titles[index].includes('aria-label="' + label + '"') && !titles[index].includes('title="' + label + '"'))
  }
  assert.ok(titles[7].includes('data-el-tooltip="' + items[7].displayName + '"'))
  assert.ok(!heads[4].includes('私有'))
  assert.ok(!cards[6][3].includes('mc-pill'))
  for (const head of [heads[3], heads[6]]) assert.ok(!head.includes('class="el-tag'))
  for (const title of [titles[1], titles[5]]) {
    assert.ok(title.includes('lucide-arrow-left-right') && !title.includes('>含协议转换<'))
    assert.ok(title.includes('aria-label="协议转换"') && title.includes('aria-expanded="false"'))
    assert.ok(!title.includes('title="协议转换') && !title.includes('title="含协议转换'))
  }
  for (const [head, desc, tags, price] of cards) {
    assert.ok(head.includes('mc-title') && tags.includes('mc-tag-cat'))
    assert.ok(!head.includes('mc-pill') && !price.includes('model-badge'))
    assert.ok(!desc.includes('class="badge') && !tags.includes('class="badge'))
  }
  assert.ok(titles.every(title => !title.includes('private-badge')))
  assert.ok(!html.includes('mc-badges'))
})

test('卡片气泡在两种语言下保留转换条件、完整角标和折叠能力，原始文案不变', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  t.after(() => language.setLocale('zh-CN'))
  const tip = (await vite.ssrLoadModule(fileURLToPath(new URL('../../common-fe/src/components/ContextTip.vue', import.meta.url)))).default
  // Render the open state in SSR so the assertions cover the actual slot and description.
  const setup = tip.setup
  t.mock.method(tip, 'setup', (props, context) => {
    const bindings = setup(props, context)
    bindings.open.value = true
    return bindings
  })
  const item = { ...model, tags: ['recommended'], displayName: '自定义 A', description: '说明 B',
    capabilities: ['reasoning', 'vision', 'tool-calling'], protocolSupport: [{ mode: 'converted' }] }
  for (const [lang, words] of [
    ['zh-CN', ['协议转换', '可将客户端请求转换为上游支持的原生协议。', '请在团队设置和 API Key 上同时开启协议转换。', '推荐', '更多特性', '工具调用']],
    ['en', ['Protocol conversion', 'The gateway can convert client requests to the provider’s native protocol.',
      'Enable protocol conversion for both your team and your API key.', 'Recommended', 'More features', 'Tools']],
  ]) {
    language.setLocale(lang)
    const { html } = await render('ModelsView', { items: [item] })
    const card = html.split('<article')[1].split('</article>')[0]
    assert.equal(card.split('role="tooltip"').length - 1, 3)
    assert.ok(card.includes('lucide-arrow-left-right') && card.includes('aria-describedby='))
    for (const text of [...words, '自定义 A', '说明 B']) assert.ok(card.includes(text), text)
  }
})

test('模型详情副标题将模型 ID 与分类和许可放在同一行，底栏保留管理员只读提示', async t => {
  const original = session.user
  t.after(() => { session.user = original })
  session.user = { catalogOperator: true }
  const selected = { ...model, license: 'Apache-2.0', tags: ['new'] }
  const { html } = await render('ModelsView', { selected }, { team: null })
  const dialog = html.split('role="dialog"')[1]
  const subtitle = dialog.split('class="model-subtitle"')[1].split('</div>')[0]
  assert.ok(subtitle.includes('class="mono"') && subtitle.includes(selected.publicModel))
  assert.ok(subtitle.includes('对话与推理') && subtitle.includes('Apache-2.0'))
  const footer = dialog.split('class="modal-footer"')[1].split('</div>')[0]
  assert.ok(footer.includes('复制模型名') && footer.includes('全站模型仅供查看，调用权限以团队授权为准。'))
  const { default: css } = await vite.ssrLoadModule('/src/styles/base.css?inline')
  assert.ok(css.split('.modal-footer {')[1].split('}')[0].includes('align-items: center'))
})

test('空简介留空槽，详情仍可打开官方文档和离线说明，只对可用别名展示复制入口及其自身私有状态', async t => {
  const blank = { ...model, description: '  ', aliases: [] }
  const empty = (await render('ModelsView', { items: [blank], selected: blank })).html
  assert.equal(empty.split('class="mc-desc"')[1].split('</p>')[0].split('>').at(-1), '')
  for (const value of ['model-description', '无描述', '支持多协议接入与统一计量核算', '可用渠道别名']) {
    assert.ok(!empty.includes(value), value)
  }
  assert.ok(empty.includes('— → —'))
  const selected = { ...blank, category: 'batch', protocols: ['openai-batch'], documentationUrl: 'https://example.org/spec',
    aliases: [{ publicModel: 'channel/a', guestVisible: false }, { publicModel: 'channel/b', guestVisible: true }] }
  const { page, html } = await render('ModelsView', { selected, detailCodeTab: 'batch' })
  const detail = html.split('role="dialog"')[1]
  assert.ok(detail.includes('POST /v1/batches') && detail.includes('href="https://example.org/spec"'))
  const aliases = detail.split('可用渠道别名')[1].split('</section>')[0]
  assert.ok(aliases.includes('复制渠道别名 channel/a（私有）') && aliases.includes('复制渠道别名 channel/b"'))
  assert.equal(aliases.split('>私有</span>').length - 1, 1)
  const old = Object.getOwnPropertyDescriptor(navigator, 'clipboard')
  const clipboard = { writeText: t.mock.fn(async () => {}) }
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: clipboard })
  t.after(() => { if (old) Object.defineProperty(navigator, 'clipboard', old); else delete navigator.clipboard })
  await page.copyModelId(selected.aliases[0].publicModel)
  assert.deepEqual(clipboard.writeText.mock.calls.map(call => call.arguments), [['channel/a']])
  assert.equal(page.copiedModel, 'channel/a')
  const footer = async () => (await render('ModelsView', { selected, copiedModel: page.copiedModel }))
    .html.split('class="modal-footer"')[1]
  assert.ok((await footer()).includes('复制模型名'))
  await page.copyModelId(selected.publicModel)
  assert.deepEqual(clipboard.writeText.mock.calls.at(-1).arguments, [selected.publicModel])
  assert.ok((await footer()).includes('已复制'))
  clipboard.writeText.mock.mockImplementation(async () => { throw new Error('Clipboard unavailable') })
  await page.copyModelId(selected.publicModel)
  assert.ok((await footer()).includes('复制模型名'))
})

test('只有原生费项收费时隐藏详情中的补零文本表，混合计价仍显示两张表', async () => {
  for (const output of ['0', '0.0005']) {
    const rates = { cacheHit: '0', cacheMiss: '0', output, cacheWrite: '0', cacheWrite1h: '0',
      native: { imageOutput: '0.24' } }
    const price = { nativeUnits: { imageOutput: 'PER_IMAGE' }, payableRates: { min: rates, max: rates } }
    const selected = { ...model, category: 'image', protocols: ['openai-images'], price }
    const { html } = await render('ModelsView', { selected })
    const detail = html.split('role="dialog"')[1]
    assert.ok(detail.includes('输出图片') && detail.includes('¥0.24 / 张'))
    assert.equal(detail.includes('每百万 Token'), output !== '0')
    assert.equal(detail.includes('¥0.0005'), output !== '0')
    assert.equal(detail.split('<table').length - 1, output === '0' ? 1 : 2)
  }
})

test('在线体验按团队取发布名，保留同底模的可选别名', async t => {
  const alias = { publicModel: 'channel/alt', category: 'chat', protocols: ['openai-responses'] }
  const items = [{ ...model, aliases: [alias] }, alias]
  const fetch = t.mock.method(globalThis, 'fetch', async () => pageData({ items, total: 2 }))
  const { page } = await render('PlaygroundView', {}, { team: { ...team, models: items.map(m => m.publicModel) },
    preset: { publicModel: alias.publicModel } })
  await page.loadModels()
  const url = new URL(fetch.mock.calls[0].arguments[0], 'https://portal.example.test')
  assert.equal(url.searchParams.get('teamId'), team.id)
  assert.equal(url.searchParams.get('byPublication'), 'true')
  assert.deepEqual([...page.availableModels], [model.publicModel, alias.publicModel])
  assert.equal(page.form.publicModel, alias.publicModel)
})

test('消费趋势的日桶按会话时区换日，柱下日期和悬浮徽章使用同一短日期', async t => {
  const zone = session.timeZone
  t.after(() => { session.timeZone = zone })
  const row = { day: '2026-12-09T16:00:00.000Z', currency: 'CNY', amount: '1.25', requests: 1 }
  for (const [timeZone, expected] of [['Asia/Shanghai', '12-10'], ['America/Los_Angeles', '12-09']]) {
    session.timeZone = timeZone
    const { page, html } = await render('OverviewView', { statement: { dailyTrend: [row] }, hoveredDay: row })
    const dayCell = html.split('class="cb-day num"')[1].split('</div>')[0]
    assert.equal(dayCell.split('>').at(-1), expected)
    assert.ok(html.includes(expected + ' · ¥1.25'))
    assert.ok(!html.includes(row.day))
    assert.equal(page.trendDay('2026-12-10'), '12-10')
    assert.equal(page.trendDay('11-20'), '11-20')
    assert.equal(page.trendDay(null), '—')
  }
})

test('失败或取消的任务仅在计量为空时显示无计量，已有采集结果与复核状态优先', async t => {
  t.mock.method(portalApi, 'listTeamTasks', async () => ({ supported: true, items: [] }))
  const tasks = ['rejected', 'failed', 'cancelled', 'canceled'].map(taskStatus => ({ id: taskStatus, taskStatus, meterStatus: null }))
  const { page, html } = await render('TasksView', { tasks, total: tasks.length })
  assert.equal(html.split('无计量').length - 1, 4)
  assert.ok(!html.includes('待受理'))
  assert.equal(page.meterLabel({ taskStatus: 'acceptance_unknown' }), '待受理')
  assert.equal(page.meterLabel({ taskStatus: 'failed', meterStatus: 'collected' }), '已计量')
  assert.equal(page.meterLabel({ taskStatus: 'failed', meterStatus: 'review' }), '计量待核')
  assert.equal(page.meterLabel({ taskStatus: 'rejected', meterStatus: 'not_billable' }), '无需计量')
})

test('离线分类按协议取下一页，未授权的首批候选不占展示名额', async t => {
  const { page } = await render('ModelsView')
  const requests = []
  t.mock.method(globalThis, 'fetch', async url => {
    const params = new URL(url, 'https://fixture.invalid').searchParams
    const index = Number(params.get('page'))
    requests.push([params.get('category'), params.getAll('protocols'), params.get('teamId'), index])
    const row = { ...model, publicModel: 'model-' + index, protocols: ['openai-chat', 'openai-batch'],
      batchPrice: index ? { payableRates: { output: '1.20' } } : null }
    return pageData({ total: 2, items: [row] })
  })
  page.filter.category = 'batch'
  await page.fetchBatch(0, false)
  assert.equal(page.hasMore, true)
  assert.equal(page.pricedItems.length, 0)
  await page.fetchBatch(1, true)
  assert.equal(page.hasMore, false)
  assert.equal(page.visibleCount, 1)
  assert.deepEqual(page.pricedItems.map(row => row.item.publicModel), ['model-1'])
  assert.deepEqual(requests, [[null, ['openai-batch'], team.id, 0], [null, ['openai-batch'], team.id, 1]])
})

test('主动隐藏的公开价在卡片和详情均无重试，团队仍按合同报价', async t => {
  const { demo, mode } = session
  t.after(() => { session.demo = demo; session.mode = mode })
  const price = { mode: 'CONTRACT_NET', rates: { output: '1.25' } }
  const hidden = { ...model, guestVisible: true, price, guestPrice: { mode: 'NONE' } }
  session.mode = 'demo'
  session.demo = { me: { teams: [team] }, models: [hidden] }
  const { items } = await portalApi.listModels()
  const selected = await portalApi.getModelDetail(model.publicModel)
  assert.deepEqual(items[0], selected)
  assert.equal(selected.priceHidden, true)
  assert.equal(selected.price, null)
  const { html } = await render('ModelsView', { items, selected }, { team: null })
  const [card, dialog] = html.split('role="dialog"')
  for (const area of [card, dialog]) {
    assert.ok(area.includes('价格未公开'))
    assert.ok(!area.includes('重试报价') && !area.includes('¥1.25'))
  }
  const signed = await portalApi.getModelDetail(model.publicModel, team.id)
  assert.equal(signed.priceHidden, false)
  assert.deepEqual(signed.price, price)
})

test('私有签约卡片和详情同时保留主角标，未公开报价不提示重试，有团队价仍展示原价', async () => {
  const contract = { ...model, guestVisible: false, tags: ['recommended'] }
  const hint = '私有签约模型 · 未公开报价'
  const { html } = await render('ModelsView', { items: [contract], selected: contract })
  const [card, dialog] = html.split('role="dialog"')
  assert.ok(card.includes('>荐</span>') && card.includes('aria-label="推荐"'))
  assert.ok(!card.includes('title="推荐"'))
  assert.ok(dialog.includes('>推荐</span>'))
  for (const part of [card, dialog]) {
    assert.ok(part.includes('private-badge') && part.includes('私有</span>'))
    assert.ok(part.includes(hint))
    assert.ok(!part.includes('重试报价'))
  }
  const priced = { ...contract, price: { mode: 'CONTRACT_NET', payableRates: { output: '1.25' } } }
  const member = await render('ModelsView', { items: [priced], selected: priced })
  assert.ok(member.html.includes('合同净价') && member.html.includes('¥1.25'))
  assert.ok(member.html.includes('private-badge') && !member.html.includes(hint))
  assert.ok(member.html.includes('在线体验') && !member.html.includes('全站全部模型'))
  const open = await render('ModelsView', { items: [{ ...model, guestVisible: true }, model] }, { team: null })
  assert.ok(!open.html.includes('private-badge'))
  assert.ok(open.html.includes('重试报价'))
})

test('无团队的模型管理员默认只读全站，含没有公开价的纯离线模型，同名普通用户不可切换', async t => {
  const old = session.user
  t.after(() => { session.user = old })
  const offline = { ...model, guestVisible: false, protocols: ['openai-batch'], price: null }
  session.user = { id: 'reader', catalogOperator: true }
  const { page, html } = await render('ModelsView', { items: [offline], selected: model }, { team: null })
  assert.ok(html.includes('你拥有模型管理权限，可查看全站已上架模型，包括私有签约模型。'))
  for (const text of ['全站全部模型', '签发 API Key', '在线体验']) assert.ok(!html.includes(text))
  assert.equal(page.siteView, true)
  assert.equal(page.pricedItems[0].item.category, 'batch')
  assert.equal(page.pricedItems[0].quote, null)
  session.user = { id: 'reader', login: 'admin', catalogOperator: false }
  const regular = await render('ModelsView')
  assert.ok(!regular.html.includes('全站全部模型'))
  regular.page.switchScope(true)
  assert.equal(regular.page.siteView, false)
  assert.equal(regular.page.directoryTeam.id, team.id)
})

test('模型可见范围切换只改变模型查询，清理详情和筛选，过期列表与重试响应均不能跨视角回填', async t => {
  const old = session.user
  t.after(() => { session.user = old })
  session.user = { id: 'reader', catalogOperator: true, teams: [team] }
  const { page, html } = await render('ModelsView', { selected: model, items: [model] })
  assert.ok(html.includes('当前团队') && html.includes('全站全部模型'))
  assert.ok(html.includes('aria-label="模型可见范围"'))
  assert.equal(page.siteView, false)
  const calls = []
  const incoming = []
  t.mock.method(globalThis, 'fetch', (url, init) => {
    const req = new URL(url, 'https://fixture.invalid')
    assert.ok(init.headers.Authorization)
    calls.push([req.pathname.slice(api.length), req.searchParams.get('teamId')])
    return new Promise(resolve => incoming.push(data => resolve(pageData(data))))
  })
  const contract = { ...model, guestVisible: false, price: { mode: 'CONTRACT_NET', payableRates: { output: '2.25' } } }
  const staleList = page.fetchBatch(0, false)
  const stalePrice = page.retryPrice(model)
  page.filter.vendorIds.push('old')
  const site = page.switchScope(true)
  assert.equal(page.selected, null)
  assert.deepEqual(page.filter.vendorIds, [])
  assert.equal(page.items.length, 0)
  incoming[2]({ items: [{ ...model, guestVisible: true }], total: 1, facets: { totalVisible: 1 } })
  await site
  assert.equal(page.directoryTeam, null)
  const sitePrice = page.retryPrice(model)
  const back = page.switchScope(false)
  assert.equal(page.facets, null)
  incoming[4]({ items: [contract], total: 1 })
  await back
  incoming[0]({ items: [], total: 0 })
  incoming[1](model)
  incoming[3](model)
  await Promise.all([staleList, stalePrice, sitePrice])
  assert.equal(page.pricedItems[0].quote.tables[0].items[0].val, '¥2.25')
  assert.deepEqual(calls, [
    ['/catalog/models', team.id], ['/catalog/models/fixture-chat', team.id],
    ['/catalog/models', null], ['/catalog/models/fixture-chat', null], ['/catalog/models', team.id],
  ])
})

test('演示门户在团队和全站两种视角下保持私有模型和报价隔离', async t => {
  const old = { user: session.user, demo: session.demo }
  t.after(() => { Object.assign(session, old) })
  session.mode = 'demo'
  session.demo = createDemoState()
  session.user = session.demo.me
  const [first, second] = session.user.teams
  const all = await portalApi.listModels({ size: 100 })
  assert.ok(all.items.every(m => typeof m.guestVisible === 'boolean'))
  assert.ok(all.items.some(m => m.guestVisible))
  const hidden = all.items.find(m => !m.guestVisible && !first.models.includes(m.publicModel))
  assert.equal(hidden.price, null)
  assert.equal((await portalApi.getModelDetail(hidden.publicModel)).guestVisible, false)
  assert.ok(!(await portalApi.listModels({ size: 100 }, first.id)).items.some(m => m.publicModel === hidden.publicModel))
  await assert.rejects(portalApi.getModelDetail(hidden.publicModel, first.id), { status: 404 })
  const signed = await portalApi.getModelDetail(hidden.publicModel, second.id)
  assert.equal(signed.guestVisible, false)
  assert.ok(signed.price)
  session.user = null
  assert.ok((await portalApi.listModels({ size: 100 })).items.every(m => m.guestVisible))
  await assert.rejects(portalApi.getModelDetail(hidden.publicModel), { status: 404 })
})

test('团队报价缺失时按当前团队重试，卡片与已打开的详情同时更新', async t => {
  const { page, html } = await render('ModelsView', { items: [model], selected: model })
  assert.ok(html.includes('重试报价'))
  const calls = []
  t.mock.method(globalThis, 'fetch', async url => {
    calls.push(url)
    return pageData({ ...model, price: { mode: 'CONTRACT_NET', prices: [{ currency: 'CNY', payableRates: { output: '2.25' } }] } })
  })
  await Promise.all([page.retryPrice(model), page.retryPrice(model)])
  assert.deepEqual(calls, [`${api}/catalog/models/fixture-chat?teamId=team-a`])
  assert.equal(page.selectedPriceTables[0].text[0].payable, '¥2.25')
  assert.equal(page.pricedItems[0].quote.tables[0].items[0].val, '¥2.25')
})

function afterTooltip(html, title) {
  const rest = html.split('data-el-tooltip="' + title + '"')[1]
  assert.ok(rest, '未找到完整金额即时提示 ' + title)
  return rest.slice(rest.indexOf('>') + 1).trimStart()
}

test('精确合计只消除尾随零，保留至少两位小数和复制原文', async t => {
  const previous = Object.getOwnPropertyDescriptor(navigator, 'clipboard')
  const writeText = t.mock.fn(async () => {})
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } })
  t.after(() => {
    if (previous) Object.defineProperty(navigator, 'clipboard', previous)
    else delete navigator.clipboard
  })
  for (const [exact, shown] of [['0.0000936000', '0.0000936'], ['1', '1.00'], ['0.1000', '0.10'],
    ['9007199254740993.1234567890', '9,007,199,254,740,993.123456789']]) {
    const statement = { totals: [{ currency: 'CNY', exact }] }
    const { page, html } = await render('BillingView', { statement, tab: 'statement' })
    assert.ok(html.includes('>¥' + shown + '</strong>'))
    await page.copyExact(statement.totals[0].exact)
    assert.equal(writeText.mock.calls.at(-1).arguments[0], exact)
  }
})

test('工作台、回复和账单保留微额，待核和未回款均不展示实扣', async () => {
  const statement = { totals: [{ currency: 'CNY', exact: '0.000500', rounded: '0.00', charges: '0.0005', adjustments: '0' }] }
  const wallet = { currency: 'CNY', billingMode: 'PREPAID', available: '2.99' }
  const { html } = await render('OverviewView', { wallet, statement })
  assert.equal(afterTooltip(html, '¥0.000500').split('<')[0].trim(), '&lt; ¥0.01')
  const answer = await render('PlaygroundView', { wallet, lastMeta: { requestId: 'request-one', charge } })
  assert.ok(answer.html.includes('实扣 ¥0.0005 · 原冻结 ¥0.01 · 已释放 ¥0.0095'))
  const billing = await render('BillingView', { wallet, statement, tab: 'statement' })
  assert.equal(afterTooltip(billing.html, '¥0.0005').split('<')[0].trim(), '&lt; ¥0.01')
  assert.ok(billing.html.includes('>¥0.0005</strong>'))
  const reservations = ['held', 'released', 'review', 'settled'].map(state => ({
    requestId: state, state, amount: '0.01', currency: 'CNY',
  }))
  const ledger = await render('BillingView', {
    wallet, tab: 'wallet', reservations: { items: reservations, total: 4 },
    entries: { items: [{ kind: 'sale', amount: '-0.0005', reference: 'settled' }], total: 1 },
  })
  for (const label of ['原冻结金额', '待核，尚未确定扣款金额', '已释放', '调用实扣', '-¥0.0005']) {
    assert.ok(ledger.html.includes(label))
  }
  const pending = await render('BillingView', {
    wallet, tab: 'requests', expandedId: 'review',
    requests: { items: [{ requestId: 'review', status: 'review', amount: '12.34' }], total: 1 },
  })
  assert.ok(pending.html.includes('待核'))
  assert.ok(!pending.html.includes('12.34'))
  assert.equal(formatDecimalMoney('0.000000000000000001'), '¥0.000000000000000001')
  assert.equal(requestChargeLabel({ ready: false }), '费用待同步')
  assert.equal(requestChargeLabel({ ...charge, holdState: 'none', saleStatus: 'not_billable' }), '不计费')
  assert.equal(requestChargeLabel({ ...charge, holdState: 'review', holdCurrency: 'USD' }), '待核 · 临时冻结 $0.01')
  assert.equal(requestChargeLabel({ ...charge, holdState: 'review' }), '待核 · 临时冻结 ¥0.01')
  assert.equal(requestChargeLabel({ ...charge, holdState: 'held' }), '临时冻结 ¥0.01 · 待结算')
  assert.equal(requestChargeLabel({ ...charge, holdState: 'released', saleStatus: 'not_billable' }), '已释放 ¥0.01 · 不计费')
  assert.equal(requestChargeLabel({ ...charge, saleAmount: '-1' }), '费用待核')
  assert.equal(requestChargeLabel({ ...charge, holdState: 'none', holdWalletBacked: false }), '已出账 ¥0.0005')
})

test('请求行展示单笔精度，展开和回执悬停仍可核对完整出账与释放金额', async () => {
  const wallet = { currency: 'CNY', billingMode: 'PREPAID', available: '999.58506832' }
  const request = { requestId: 'paid', status: 'priced', amount: '0.0000762000', currency: 'CNY' }
  const { html } = await render('BillingView', {
    wallet, tab: 'requests', expandedId: request.requestId,
    requests: { items: [request], total: 1 },
  })
  assert.equal(afterTooltip(html, '¥0.0000762000').split('<')[0].trim(), '¥0.000076')
  assert.ok(html.includes('精确出账金额'))
  assert.ok(html.includes('>¥0.0000762000</strong>'))
  const paid = { ...charge, holdAmount: '0.0100000000', saleAmount: request.amount }
  const answer = await render('PlaygroundView', { wallet, lastMeta: { requestId: paid.requestId, charge: paid } })
  const exact = '实扣 ¥0.0000762000 · 原冻结 ¥0.0100000000 · 已释放 ¥0.0099238000'
  assert.equal(afterTooltip(answer.html, exact).split('<')[0].trim(), '实扣 ¥0.000076 · 原冻结 ¥0.01 · 已释放 ¥0.0099')
})

test('按请求号展开时区分未知折扣、合同净价和真实零折扣', async () => {
  for (const [mode, discount, expected] of [
    ['', '-1', '未知'], ['CONTRACT_NET', '-1', ''], ['ENDPOINT_LIST', '0', '0'],
    ['FIXED_LIST', '0.800000000000000001', '0.800000000000000001'],
  ]) {
    const row = { requestId: 'report', mode, discount, status: mode ? 'priced' : 'missing_usage' }
    const { html } = await render('BillingView', {
      tab: 'requests', expandedId: row.requestId, requests: { items: [row], total: 1 },
    })
    assert.ok(!html.includes('>-1</strong>'))
    if (expected) assert.equal(html.split('计价折扣')[1].split('</strong>')[0].split('>').at(-1), expected)
    else assert.ok(html.includes('合同净价') && !html.includes('计价折扣'))
  }
})

test('首笔核账直接显示精确费用和已知用量，原生计费不换算 Token，报障只复制可核对信息', async t => {
  const originalSite = session.siteSettings
  t.after(() => { session.siteSettings = originalSite })
  const { sanitizeSiteSettings } = await vite.ssrLoadModule('/src/utils/format.js')
  session.siteSettings = sanitizeSiteSettings({})
  const requestId = '018b160e-05d1-7ac0-bb95-a11123456789'
  const props = { initialFilter: { requestId }, guide: { hidden: false } }
  const paid = {
    ...charge, requestId, publicModel: model.publicModel, acceptedAt: '2026-03-01T13:01:39Z',
    holdAmount: '0.0100000000', saleAmount: '0.0000000001',
    cacheHitTokens: 0, cacheMissTokens: 19, cacheWriteTokens: -1, outputTokens: 7,
    raw: key, message: login,
  }
  const { page, html } = await render('BillingView', { linkedReceipt: paid }, props)
  assert.ok(html.includes('实扣 ¥0.0000000001 · 原冻结 ¥0.0100000000 · 已释放 ¥0.0099999999'))
  assert.ok(html.includes('命中 0 · 未命中 19 · 缓存写入 未知 · 输出 7 Token'))
  assert.ok(html.includes('确认已核对') && html.includes('quickstart-api.zh-CN.md#support'))
  const previous = Object.getOwnPropertyDescriptor(navigator, 'clipboard')
  t.after(() => {
    if (previous) Object.defineProperty(navigator, 'clipboard', previous)
    else delete navigator.clipboard
  })
  const clipboard = { writeText: async text => { clipboard.text = text } }
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: clipboard })
  await page.copyLinkedReport()
  assert.ok(clipboard.text.includes(requestId) && clipboard.text.includes(model.publicModel))
  assert.ok(clipboard.text.includes('2026-03-01T13:01:39.000Z'))
  for (const value of [login, key, paid.saleAmount]) assert.ok(!clipboard.text.includes(value))
  const native = await render('BillingView', { linkedReceipt: { ...charge, requestId } }, props)
  assert.ok(native.html.includes('暂无可核对的 Token 用量'))
  assert.ok(!native.html.includes('确认已核对'))
})

test('本人按历史币种和实扣流水核对末位，缺款、币种异常及未知状态不得确认，原生分项不换算', async () => {
  const { requestChargeState } = await vite.ssrLoadModule('/src/utils/format.js')
  const { reviewableReceipt } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const requestId = '018b160e-05d1-7ac0-bb95-a11123456780'
  const props = { initialFilter: { requestId }, guide: { hidden: false } }
  const amount = '0.200000000000000001'
  const paid = {
    ...charge, requestId, publicModel: 'alias/alt', acceptedAt: '2026-03-01T13:01:39Z',
    billingMode: 'PREPAID', holdAmount: '1.000000000000000000', holdCurrency: 'USD', holdWalletBacked: false,
    saleAmount: amount, debitedAmount: amount, saleCurrency: 'USD', debitedCurrency: 'USD',
    cacheHitTokens: 0, cacheMissTokens: 10, cacheWriteTokens: 1, cacheWrite1hTokens: 2, outputTokens: 7,
    nativeLines: { searchCall: { quantity: '2', unit: 'PER_CALL', amount: '0.010000001' } },
  }
  const { page, html } = await render('BillingView', { linkedReceipt: paid }, props)
  assert.equal(page.canConfirm, true)
  for (const part of ['原冻结 $1.000000000000000000', '实扣 $' + amount, '已释放 $0.799999999999999999',
    'alias/alt', 'openai-chat', '2026-03-01', '联网搜索 2 次', '缓存写入（1 小时）', '输出 7 Token']) {
    assert.ok(html.includes(part), part)
  }
  for (const change of [
    { debitedAmount: '0.200000000000000002' }, { debitedCurrency: 'CNY' }, { debitedAmount: '-1' },
    { billingMode: '' }, { delivered: false }, { acceptedAt: '' }, { outputTokens: -1 }, { holdState: 'held' },
    { holdCurrency: 'CNY' }, { nativeLines: { searchCall: { quantity: '-1' } } },
  ]) assert.equal(reviewableReceipt({ ...paid, ...change }, team.id, requestId), false)
  const missing = { ...paid, debitedAmount: '-1', debitedCurrency: '' }
  assert.equal(requestChargeState(missing), 'awaiting_debit')
  assert.ok(requestChargeLabel(missing).includes('实扣待确认'))
  assert.equal(reviewableReceipt({ ...missing, saleAmount: '0.00' }, team.id, requestId), true)
  assert.equal(reviewableReceipt({ ...missing, saleAmount: '0.00', debitedAmount: '' }, team.id, requestId), false)
  const unmetered = {
    ...missing, saleStatus: 'missing_usage', holdState: 'held', saleAmount: '-1', nativeLines: {},
    cacheHitTokens: -1, cacheMissTokens: -1, cacheWrite1hTokens: -1, cacheWriteTokens: -1, outputTokens: -1,
  }
  assert.equal(requestChargeState({ ...unmetered, saleStatus: 'awaiting_usage' }), 'held')
  assert.equal(requestChargeState(unmetered), 'review')
  assert.ok(requestChargeLabel(unmetered).includes('待核 · 临时冻结 $1.00'))
  const review = await render('BillingView', { linkedReceipt: unmetered }, props)
  assert.equal(review.page.canConfirm, false)
  assert.ok(review.html.includes('用量缺失待核'))
  assert.ok(review.html.includes('复制报障信息联系管理员'))
  assert.ok(!review.html.includes('暂无可核对的 Token 用量'))
  const due = { ...missing, billingMode: 'POSTPAID', holdState: 'none' }
  assert.equal(reviewableReceipt(due, team.id, requestId), true)
  assert.ok(requestChargeLabel(due).includes('应收'))
  const media = { ...charge, requestId, publicModel: 'video/alt', nativeLines: {
    videoSecond: { quantity: '2.000000000000000001', unit: 'PER_SECOND', amount: '0.2' },
  } }
  const { html: summary } = await render('BillingView', { linkedReceipt: media }, props)
  assert.ok(summary.includes('生成视频 2.000000000000000001 秒'))
  assert.ok(!summary.includes('暂无可核对的 Token 用量'))
})

test('个人团队无模型时提示授权原因，隐藏示例，后付按团队与币种区分已出账和已收', async t => {
  for (const name of ['OverviewView', 'PlaygroundView', 'ModelsView', 'BillingView']) {
    const { html } = await render(name, {}, { team: { ...team, models: [] } })
    assert.ok(html.includes('充值不会开通模型'))
    assert.ok(!html.includes('deepseek-v4-pro'))
  }
  const postpaid = [{ currency: 'CNY', receivable: '12.0005', adjustment: '-1', received: '1.00', outstanding: '10.0005', pendingCount: 3, archivedNet: '2' }]
  t.mock.method(globalThis, 'fetch', async url => {
    assert.equal(url, `${account}/wallet/postpaid`)
    return pageData(postpaid)
  })
  const data = await portalApi.getPostpaidSummary(team.id)
  for (const tab of ['statement', 'wallet']) {
    const { html } = await render('BillingView', { tab, postpaid: data }, { team: { ...team, billingMode: 'POSTPAID' } })
    assert.ok(html.includes('data-el-tooltip="¥10.0005"'))
    assert.ok(html.includes('>¥10.00<'))
    for (const word of ['团队累计', '应收', '调整', '已收', '未收欠款', '待核', '币种', '¥10.0005', '含已归档净额', '-¥1.00']) assert.ok(html.includes(word))
  }
})

test('别名详情按段编码，团队查询独立于模型路径，拒绝空段和相对路径', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async url => {
    calls.push(url)
    return pageData(model)
  })
  await portalApi.getModelDetail('bailian/kimi-k3')
  await portalApi.getModelDetail('channel/a b?#', team.id)
  for (const invalid of ['../model', 'a/./x', 'a//b', '/model', 'a/']) {
    await assert.rejects(portalApi.getModelDetail(invalid), { message: '模型 ID 包含无效路径段' })
  }
  assert.deepEqual(calls, [
    `${api}/catalog/models/bailian/kimi-k3`,
    `${api}/catalog/models/channel/a%20b%3F%23?teamId=${team.id}`,
  ])
})
