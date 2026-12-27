import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs, ref } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { mediaUsage, mergeProbeReceipt, probePrice } from '../src/utils/probe.js'
import { readinessRows } from '../src/utils/storefront.js'

let vite, client
before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  client.adminSession.permissions = ['catalog', 'audit', 'pricing']
})
after(async () => vite?.close())

async function render(path, props = {}, packages) {
  const view = (await vite.ssrLoadModule('/src/' + path + '.vue')).default
  let page
  const app = createSSRApp({
    ...view,
    setup(attrs, ctx) {
      const bindings = view.setup(attrs, ctx)
      page = proxyRefs(bindings)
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

function confirmDisabled(html) {
  // An enabled ElButton also renders ariaDisabled="false". Check the native attribute on the primary action.
  const buttons = html.split('<button ').slice(1).map(part => part.split('>')[0])
  const confirm = buttons.find(tag => tag.includes('btn-primary'))
  assert.ok(confirm, 'missing confirmation button')
  return confirm.split(' ').includes('disabled')
}

test('confirmation distinguishes real zero, absent prices and incompatible prepaid limits', async () => {
  const plan = { estimate, publicModels: ['clip'] }
  const { html } = await render('components/ProbeConfirmation', { plan })
  for (const text of ['CNY 1.20', '720P ·\u00a02 秒', '确认发起', '北京', '不重试、不换站', '1 次']) assert.ok(html.includes(text))
  assert.equal(estimate.spec, '720P · 2 秒')
  assert.equal(probePrice({ ...estimate, amount: '0' }), 'CNY 0')
  const blocked = { ...estimate, priceSource: 'DEFAULT_ZERO', amount: '0', blocked: '预付限制冲突' }
  const disabled = (await render('components/ProbeConfirmation', { plan: { ...plan, estimate: blocked } })).html
  for (const text of ['费用未知，可能产生费用', '预付限制冲突']) assert.ok(disabled.includes(text))
  assert.ok(confirmDisabled(disabled))
  await assert.rejects(client.controlApi.runEndpointProbe('channel', estimate.protocol, blocked))
})

test('a small quote does not authorize a larger temporary hold and a real zero needs no extra funds', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  t.after(() => language.setLocale('zh-CN'))
  const limited = { ...estimate, protocol: 'openai-chat', media: false, saleAmount: '0.008532',
    saleCurrency: 'CNY', visionHold: '2.097408', insufficientFunds: true }
  const show = async estimate => (await render('components/ProbeConfirmation', { plan: { estimate } })).html
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const html = await show(limited)
    assert.ok(html.includes('2.097408') && html.includes('CNY 0.008532') && confirmDisabled(html))
    assert.ok(html.includes(locale === 'en' ? 'Insufficient funds' : '可用额度不足'))
    const free = await show({ ...limited, insufficientFunds: false, visionHold: '0.000000' })
    assert.ok(!confirmDisabled(free) && !free.includes('0.000000'))
  }
  t.mock.method(globalThis, 'fetch', assert.fail)
  await assert.rejects(client.controlApi.runEndpointProbe(limited.endpointId, limited.protocol, limited))
})

test('a readiness read sends only the exact diagnostic target with no customer or confirmation', async t => {
  const endpointId = 'channel'
  const publicModel = 'vendor/model + v2'
  const session = client.adminSession
  const { catalogToken, accountsToken } = session
  t.after(() => Object.assign(session, { catalogToken, accountsToken }))
  Object.assign(session, { catalogToken: 'catalog-fixture', accountsToken: 'accounts-fixture' })
  const calls = t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.method, 'GET')
    assert.equal(init.body, undefined)
    assert.equal(init.headers.Authorization, 'Bearer catalog-fixture')
    assert.equal(init.cache, 'no-store')
    assert.equal(url, '/admin/v1/api/diagnostics/endpoints/channel/readiness?protocol=openai-chat&publicModel=vendor%2Fmodel+%2B+v2')
    return response({ endpointId, publicModel, teamId: 'payer', keyAvailable: false, authorized: false })
  })
  const facts = await client.controlApi.probeReadiness(endpointId, 'openai-chat', publicModel)
  assert.equal(facts.teamId, 'payer')
  assert.equal(facts.keyAvailable, false)
  assert.equal(calls.mock.callCount(), 1)
})

test('the confirmation keeps the diagnostic payer and net quote distinct from a missing purchase card in both languages', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  t.after(() => language.setLocale('zh-CN'))
  const quote = { ...estimate, amount: '0', priceSource: 'DEFAULT_ZERO', teamName: 'Probe payer', teamId: 'diagnostic-id',
    saleMode: 'CONTRACT_NET', saleAmount: '0.200000000000000001', saleCurrency: 'USD' }
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const { html } = await render('components/ProbeConfirmation', { plan: { estimate: quote } })
    const labels = locale === 'en' ? ['Billed team', 'Diagnostic team quote', 'Contract net rate', 'Missing cost rate card']
      : ['付款团队', '诊断团队报价', '合同净价', '缺采购价卡']
    const payer = locale === 'en' ? ['Operator diagnostics', 'Built-in'] : ['系统诊断团队', '内置']
    for (const label of [...labels, ...payer, 'USD 0.200000000000000001']) assert.ok(html.includes(label), label)
    assert.ok(html.includes('data-el-tooltip="diagnostic-id"') && !html.includes('>diagnostic-id<'))
    const suffixes = locale === 'en' ? ['Upstream model video', 'No retries or failover'] : ['上游型号 video', '不重试、不换站']
    for (const text of [...suffixes, labels[2], labels[3]]) assert.ok(html.includes(' ·\u00a0' + text), text)
    assert.ok(!html.includes('CNY 0'))
  }
  const free = await render('components/ProbeConfirmation', { plan: { estimate: { ...quote, saleAmount: '0' } } })
  assert.ok(free.html.includes('USD 0'))
  const missing = await render('components/ProbeConfirmation', { plan: { estimate: { ...quote, saleAmount: null } } })
  assert.ok(!missing.html.includes('USD 0'))
  assert.equal(probePrice({ currency: 'USD', amount: '-1.000' }), probePrice({ currency: 'USD', amount: null }))
})

test('the demo quotes a disabled diagnostic model, restores default access and rejects a stale confirmation', async () => {
  const demo = await vite.ssrLoadModule('/src/api/demoData.js')
  const { createCatalogApi } = await vite.ssrLoadModule('/src/api/catalog.js')
  const state = demo.createControlDemoState()
  const adminSession = { mode: 'demo', userId: 'op-demo-root', demo: state }
  const api = createCatalogApi({ adminSession, liveRequest: assert.fail }, demo)
  const team = state.teams.find(row => row.diagnostic)
  const target = ['ds-pro', 'openai-chat', 'deepseek-v4-pro']
  const original = state.endpointProbes['ds-pro'].requestId
  assert.deepEqual(team.models, [])
  assert.equal((await api.probeReadiness(...target)).authorized, true)
  team.deniedModels = [target[2]]
  const facts = await api.probeReadiness(...target)
  assert.equal(facts.authorized, false)
  assert.equal(facts.keyAvailable, true)
  adminSession.userId = 'op-demo-fin'
  assert.equal((await api.probeReadiness(...target)).keyAvailable, false)
  adminSession.userId = 'op-demo-root'
  assert.equal(facts.saleReady, true)
  assert.equal(facts.teamId, team.id)
  const { estimate: quote } = await api.estimateEndpointProbe(...target)
  assert.equal(quote.amount, '0.0042')
  assert.equal(quote.saleAmount, '0.00432')
  await assert.rejects(api.runEndpointProbe(target[0], target[1], quote), { message: '未授权此调用名' })
  team.deniedModels = []
  assert.equal((await api.probeReadiness(...target)).authorized, true)
  adminSession.userId = 'op-demo-fin'
  await assert.rejects(api.runEndpointProbe(target[0], target[1], quote), { message: '诊断 Key 不可用，请联系管理员。' })
  adminSession.userId = 'op-demo-root'
  const card = state.pricing.cards.find(row => row.card_id === 'ds-pro-list')
  Object.assign(card, { cache_hit: '0', cache_miss: '0', output: '0' })
  team.wallet.available = '0'
  assert.equal((await api.probeReadiness(...target)).fundsAvailable, true)
  assert.equal((await api.estimateEndpointProbe(...target)).estimate.saleAmount, '0')
  await assert.rejects(api.runEndpointProbe(target[0], target[1], quote))
  assert.equal(state.endpointProbes['ds-pro'].requestId, original)
  const other = await api.probeReadiness('bl-deepseek-v4-pro-0813', target[1], target[2])
  assert.equal(other.purchaseReady, false)
  assert.equal(other.saleReady, true)
  await assert.rejects(api.probeReadiness(target[0], target[1], 'other'))
  const current = await api.estimateEndpointProbe(...target)
  const report = await api.runEndpointProbe(target[0], target[1], current.estimate)
  assert.equal(report.data.estimate.teamId, team.id)
  assert.notEqual(report.data.requestId, original)
})

test('media probes apply diagnostic exclusions, customer tag restrictions stay in force and unpriced receipts remain unknown', async () => {
  const demo = await vite.ssrLoadModule('/src/api/demoData.js')
  const { createCatalogApi } = await vite.ssrLoadModule('/src/api/catalog.js')
  const state = demo.createControlDemoState()
  const adminSession = { mode: 'demo', userId: 'op-demo-root', demo: state }
  const api = createCatalogApi({ adminSession, liveRequest: assert.fail }, demo)
  const endpoint = 'bl-wan3.0-video', protocol = 'dashscope-video'
  const { estimate } = await api.estimateEndpointProbe(endpoint, protocol, 'wan3.0-video')
  const { data } = await api.runEndpointProbe(endpoint, protocol, estimate)
  const receipt = await api.probeReceipt(endpoint, data)
  assert.equal(receipt.purchaseStatus, 'missing_price')
  assert.equal(receipt.amount, null)
  const terms = state.pricing.teams.find(row => row.team_id === estimate.teamId)
  const { demoAccess } = await vite.ssrLoadModule('/src/api/modelAccessDemo.js')
  const publication = state.publications.find(row => row.publicModel === estimate.publicModel)
  const customer = { models: [estimate.publicModel], pricingGroup: terms.group_id, tags: [...terms.tags] }
  assert.equal(demoAccess(customer, publication), true)
  customer.tags = terms.tags = []
  assert.equal(demoAccess(customer, publication), false)
  assert.equal((await api.probeReadiness(endpoint, protocol, estimate.publicModel)).authorized, true)
  state.teams.find(team => team.id === estimate.teamId).deniedModels = [estimate.publicModel]
  await assert.rejects(api.runEndpointProbe(endpoint, protocol, estimate), { message: '未授权此调用名' })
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

test('retail checks the exact public name and distinguishes configuration from historical paid use', async t => {
  const session = client.adminSession
  const original = { permissions: session.permissions, sitePreset: session.sitePreset }
  t.after(() => { Object.assign(session, original) })
  Object.assign(session, { permissions: ['catalog', 'audit', 'finance', 'accounts'], sitePreset: 'b2c' })
  const publicModel = 'vendor/chat+v2'
  const price = { priceSource: 'CARD', purchaseCardId: 'purchase', saleCardId: 'sale',
    currency: 'CNY', saleReady: true, purchaseReady: true, admissionIssues: [] }
  const preview = { targetMode: 'new_personal_user', settlementCurrency: 'CNY',
    models: [{ publicModel, ruleId: 'retail', authorized: true, apis: [{ endpoints: [price] }] }] }
  const defaults = { defaultPersonalModels: [publicModel], candidates: [{ publicModel, eligible: true }] }
  let proof = { confirmed: false }
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.method, 'GET')
    calls.push(url)
    if (url.endsWith('/readiness')) return response({ usableOffers: 1, mailConfigured: true })
    if (url.endsWith('/default-personal-models')) return response(defaults)
    if (url.includes('/pricing/preview?targetMode=personal_product')) return response({ ...preview, targetMode: 'personal_product' })
    if (url.includes('/pricing/preview?targetMode=new_personal_user')) return response(preview)
    if (url.endsWith('/billing/recharge/first-paid-usage?publicModel=vendor%2Fchat%2Bv2')) return response(proof)
    assert.fail(url)
  })
  const { page } = await render('components/StorefrontReadiness', { publicModel })
  await page.check()
  assert.equal(page.ready, 5)
  assert.equal(page.proof, null, 'a configured site and verified prices are not an actual payment')
  assert.equal(calls.length, 5)
  assert.ok(calls.some(url => url.endsWith('/pricing/preview?targetMode=personal_product&publicModel=vendor%2Fchat%2Bv2')))
  assert.ok(calls.some(url => url.endsWith('/pricing/preview?targetMode=new_personal_user&publicModel=vendor%2Fchat%2Bv2')))
  const listed = preview.models
  const missing = { endpointId: 'first', priceSource: 'DEFAULT_ZERO', purchaseReady: false }
  const bare = { publicModel, authorized: true, apis: [{ endpoints: [missing] }, { endpoints: [missing] }] }
  const saved = page.checks.product
  page.checks.product = { ...saved, models: [bare] }
  assert.deepEqual(page.rows[0].links.map(link => link[2]), [
    { tab: 'cards' }, { tab: 'endpoints', endpointId: 'first' }, { tab: 'models', model: publicModel },
  ])
  page.checks.product.models[0].apis[1].endpoints = [{ ...missing, endpointId: 'second' }]
  assert.deepEqual(page.rows[0].target, { tab: 'endpoints' })
  page.checks.product = saved
  assert.deepEqual(page.rows[0].links.map(link => link[2]), [{ tab: 'models', model: publicModel }])
  const beforeSignup = { ...page.checks, defaults: { ...defaults, defaultPersonalModels: [] } }
  page.checks = { ...beforeSignup, preview: { ...preview, models: [{ publicModel, authorized: false }] } }
  assert.deepEqual(page.rows.map(row => row.ok), [true, false, false, true, true], 'checking a product does not grant access')
  page.checks = { ...beforeSignup, preview: page.checks.product }
  assert.equal(page.rows[1].ok, false, 'a projected product is never evidence of actual defaults')
  page.checks = { ...beforeSignup, preview: { ...preview, models: listed } }
  assert.equal(page.ready, 5, 'access already effective for every team does not need a redundant default')
  proof = { confirmed: true, orderId: 'order', requestId: 'request', payerId: 'owner', teamId: 'personal',
    amount: '1.00', saleAmount: '0.000000000000000001', publicModel, currency: 'CNY' }
  price.currency = 'USD'
  await page.check()
  assert.equal(page.rows[0].ok, false)
  assert.equal(page.rows[2].ok, false)
  assert.equal(page.proof.saleAmount, proof.saleAmount, 'an older payment remains valid after rates change')
  proof.publicModel = 'other-model'
  await page.check()
  assert.equal(page.proof, null)
  session.permissions = ['catalog', 'audit', 'accounts']
  calls.length = 0
  await page.check()
  assert.equal(calls.some(url => url.includes('first-paid-usage')), false)
  assert.ok(!page.proof)
})

test('first price only binds a reviewed live card, preserves planned prices and never writes defaults', async t => {
  const session = client.adminSession
  const original = { permissions: session.permissions, sitePreset: session.sitePreset }
  t.after(() => { Object.assign(session, original) })
  Object.assign(session, { permissions: ['pricing'], sitePreset: 'b2c' })
  const publicModel = 'item'
  const endpoint = { endpointId: 'one', priceSource: 'CARD', purchaseCardId: 'cost', purchaseReady: true }
  const preview = { targetMode: 'personal_product', settlementCurrency: 'CNY', catalogRevision: '24',
    models: [{ publicModel, authorized: true, apis: [{ endpoints: [endpoint] }] }] }
  const card = { cardId: 'price', versionId: 'chosen', started: true, currency: 'CNY',
    multiplier: '1', cacheHit: '0', cacheMiss: '1.000000000000000001', output: '3' }
  const api = client.controlApi
  const history = [{ publicModel, started: false }]
  t.mock.method(api, 'listPricingHistory', async (resource, id) => !id ? [] : resource === 'models' ? history : [card])
  t.mock.method(api, 'getEndpointCosts', async () => [])
  t.mock.method(api, 'getPricingPage', async () => ({ total: history.length, items: history }))
  t.mock.method(api, 'pricingPreview', async input => {
    assert.deepEqual(input, { targetMode: 'personal_product', publicModel })
    return preview
  })
  const publish = t.mock.method(api, 'publishPricing', async () => ({}))
  const { page } = await render('views/PricingView', { initialFilter: { tab: 'models', model: publicModel } }, { contracts: false })
  page.openPublish()
  await page.reviewOffer('price')
  assert.ok(page.publishError)
  await page.submitPublish()
  history.length = 0
  endpoint.purchaseReady = false
  await page.reviewOffer('price')
  assert.equal(page.retailReview, null)
  endpoint.purchaseReady = true
  card.currency = 'USD'
  await page.reviewOffer('price')
  assert.equal(page.retailReview, null)
  card.currency = 'CNY'
  await page.reviewOffer('price')
  assert.equal(page.retailReview.card.cacheMiss, '1.000000000000000001')
  await page.reviewOffer('')
  await page.submitPublish()
  assert.equal(publish.mock.callCount(), 0)
  await page.reviewOffer('price')
  await page.submitPublish()
  assert.equal(publish.mock.callCount(), 1)
  assert.deepEqual(publish.mock.calls[0].arguments, ['models',
    { id: publicModel, createOnly: true, expectedCatalogRevision: '24', expectedCardVersionId: 'chosen' },
    { guestMode: 'NONE', undeliveredPolicy: 'WAIVE', rules: [{ id: 'standard', mode: 'FIXED_LIST', cardId: 'price' }] }])
})

test('original paid order is read directly across pages and checked against its team with no manual credit', async t => {
  const orderId = '9f8e7d6c-5b4a-4321-8765-112233445501'
  const { readContext, routeHash } = await vite.ssrLoadModule('/src/utils/routeContext.js')
  const filter = readContext(routeHash('billing', { tab: 'rechargeOrders', teamId: 'paid-team', orderId, token: 'secret' }))
  assert.deepEqual(filter, { teamId: 'paid-team', tab: 'rechargeOrders', orderId })
  const order = { orderId, teamId: 'unrelated', status: 'paid' }
  const get = t.mock.method(client.controlApi, 'getRechargeOrder', async id => {
    assert.equal(id, orderId)
    return order
  })
  t.mock.method(client.controlApi, 'completeRechargeOrder', assert.fail)
  const props = { tab: filter.tab, initialTeamId: filter.teamId, initialOrderId: filter.orderId, canManageFinance: true }
  const { page } = await render('components/billing/RechargeOrdersTab', props)
  await page.openPaidLink()
  assert.equal(page.rechargeOrderDetail, null)
  order.teamId = filter.teamId
  order.orderId = 'another-order'
  await page.openPaidLink()
  assert.equal(page.rechargeOrderDetail, null)
  order.orderId = orderId
  order.status = 'pending'
  await page.openPaidLink()
  assert.equal(page.rechargeOrderDetail, null)
  order.status = 'paid'
  await page.openPaidLink()
  assert.equal(page.rechargeOrderDetail.orderId, orderId)
  assert.equal(page.manualCompleteOrder, null)
  const restricted = await render('components/billing/RechargeOrdersTab', { ...props, canManageFinance: false })
  await restricted.page.openPaidLink()
  assert.equal(get.mock.callCount(), 4)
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
  const accepted = []
  const props = { endpointId: 'endpoint-a', protocol: 'openai-chat', report, onRefresh: (...args) => accepted.push(args) }
  const { page, html } = await render('components/CompatRules', props)
  assert.equal(calls.length, 0)
  for (const name of ['已开启转换待复测', '原生支持', '本地拦截', '不支持', '上游报错']) assert.ok(html.includes(name), name)
  page.reviewRetest(field)
  assert.ok(page.retestWarning.includes('1 次模型调用') && page.retestWarning.includes('可能产生费用'))
  assert.ok(page.retestWarning.includes('128 Token') && page.retestWarning.includes('public') && page.retestWarning.includes(field))
  page.cancelRetest()
  await page.retest()
  assert.equal(calls.length, 0)
  page.reviewRetest(field)
  await Promise.all([page.retest(), page.retest()])
  assert.deepEqual(calls.map(c => c.method), ['GET', 'POST'])
  assert.equal(calls[1].url, '/admin/v1/api/diagnostics/playground/invoke')
  assert.deepEqual(calls[1].body, { protocol: 'openai-chat', endpointId: 'endpoint-a', publicModel: 'public',
    features: [field], applyCompatTransform: true, stream: false, prompt: 'Reply with JSON {"ok":true}.' })
  assert.equal(page.rows[0].state.label, '网关已适配')
  assert.equal(report.cases[0].status, 'fail')
  assert.equal(report.requestId, 'native')
  result.outboundBody.messages = [{ role: 'developer' }]
  page.reviewRetest(field)
  await page.retest()
  assert.equal(page.rows[0].state.label, '已开启转换待复测')
  result.outboundBody.messages = [{ role: 'system' }]
  result.bodyText = '{}'
  page.reviewRetest(field)
  await page.retest()
  assert.equal(page.rows[0].state.label, '已开启转换待复测')
  current = { ...report, appliedCompat: { rewriteRules: [] } }
  const before = calls.length
  page.reviewRetest(field)
  await page.retest()
  assert.equal(calls.length, before + 1)
  assert.ok(page.error.includes('变化'))
  assert.deepEqual(page.latest.appliedCompat.rewriteRules, [])
  assert.deepEqual(page.draft.rewriteRules, [rewrite])
  assert.equal(page.evidence[field], undefined)
  assert.deepEqual(accepted, [])
  page.acceptLatest()
  assert.deepEqual(accepted, [['endpoint-a', page.latest]])
  assert.ok(calls.every(c => c.method !== 'PUT'))
})

test('the probe opens only the selected endpoint and matching protocol in the console, without a model call', async t => {
  const { adminSession } = client
  const permissions = adminSession.permissions
  t.after(() => { adminSession.permissions = permissions })
  const links = []
  t.mock.method(globalThis, 'fetch', assert.fail)
  const { page } = await render('views/CatalogView', { onNavigate: (...args) => links.push(args) })
  const ep = { id: 'line', protocols: ['openai-chat'], providerId: 'source' }
  const target = { endpointId: 'line', providerId: 'source', publicModel: 'public', protocol: 'openai-chat' }
  page.probeTarget = ep
  page.probeReport = { protocol: 'openai-chat', estimate: target }
  page.editingCompat = true
  page.goProbe('playground')
  page.editingCompat = false
  adminSession.permissions = ['audit']
  page.goProbe('outbound')
  assert.deepEqual(links, [])
  adminSession.permissions = permissions
  page.goProbe('playground')
  assert.deepEqual(links[0], ['playground', { endpointId: ep.id, protocol: target.protocol, model: 'public' }])
  page.probeReport = { protocol: 'openai-chat', estimate: { ...target, endpointId: 'other' } }
  page.goProbe('playground')
  assert.deepEqual(links[1], ['playground', { endpointId: ep.id, protocol: target.protocol }])
  page.compatRefresh('other', { requestId: 'foreign' })
  assert.equal(page.probeReport.requestId, undefined)
  page.compatRefresh(ep.id, { requestId: 'latest', protocol: 'openai-chat' })
  assert.equal(page.probeReport.requestId, 'latest')
  assert.equal(page.probeMap.line.requestId, 'latest')
})

test('the full media trace returns only to its original request and model and only rechecks the receipt', async t => {
  const traces = []
  const initialFilter = { tab: 'endpoints', requestId: 'media', model: estimate.publicModel, endpointId: endpoint.id }
  const report = { protocol: estimate.protocol, estimate, requestId: 'media', taskId: 'task', media: true,
    probedAt: new Date().toISOString(), state: 'pass' }
  t.mock.method(client.controlApi, 'runEndpointProbe', assert.fail)
  const receipts = t.mock.method(client.controlApi, 'probeReceipt', async () => null)
  const props = { initialFilter, onInspectTrace: (...args) => traces.push(args) }
  const { page } = await render('views/CatalogView', props)
  page.probeTarget = endpoint
  page.probeProtocol = report.protocol
  page.probeReport = report
  page.inspectMedia()
  assert.deepEqual(traces, [['media', { model: estimate.publicModel, endpointId: endpoint.id }, initialFilter]])
  for (const other of [{ ...report, requestId: 'later' }, { ...report, estimate: { ...estimate, publicModel: 'other' } }]) {
    const { page } = await render('views/CatalogView', props)
    page.probeDialog = { showModal: assert.fail }
    page.resumeMedia(endpoint, other)
    assert.equal(page.probeTarget, null)
  }
  assert.equal(receipts.mock.callCount(), 0)
  const resumed = (await render('views/CatalogView', props)).page
  resumed.probeMap[endpoint.id] = report
  resumed.probeDialog = { showModal() {} }
  resumed.resumeMedia(endpoint, report)
  assert.equal(resumed.probeReport.requestId, 'media')
  assert.equal(receipts.mock.callCount(), 1)
  resumed.closeProbe()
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
