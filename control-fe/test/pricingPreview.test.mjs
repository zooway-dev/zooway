import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'

let vite, client, preview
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
  client.adminSession.permissions = ['pricing']
  preview = (await vite.ssrLoadModule('/src/components/PricingPreview.vue')).default
})
after(async () => vite?.close())

const teams = [{ id: 'a', name: '销售一部' }, { id: 'b', name: '销售二部' }]
const reply = data => Response.json({ code: 200, data, message: '' })

async function render(view = preview, props = {}, form = {}, results = []) {
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(input, ctx) {
      const bindings = view.setup(input, ctx)
      page = proxyRefs(bindings)
      if (view === preview) {
        Object.assign(page.form, form)
        page.results = results
      }
      return bindings
    },
  }, props))
  return { page, html }
}

test('team detail starts with one saved model in the same document and rejects a quote for a different team', async t => {
  const props = { embedded: true, initialTeamId: 'a', teams, models: ['saved'] }
  const { page, html } = await render(preview, props)
  assert.ok(!html.includes('<dialog'))
  assert.ok(html.includes('详细试算与对比'))
  assert.ok(!html.includes('双团队对比'))
  const quote = t.mock.method(client.controlApi, 'pricingPreview', async () => ({ teamId: 'b', models: [] }))
  page.open()
  await Promise.resolve()
  assert.equal(quote.mock.calls[0].arguments[0].teamId, 'a')
  assert.equal(quote.mock.calls[0].arguments[0].publicModel, 'saved')
  assert.deepEqual(page.results, [])
  await page.simulate()
  assert.ok(page.error.includes('团队不符'))
  const previous = client.adminSession.permissions
  t.after(() => { client.adminSession.permissions = previous })
  client.adminSession.permissions = ['accounts']
  const restricted = await render(preview, props)
  const before = quote.mock.callCount()
  restricted.page.open()
  await restricted.page.simulate()
  assert.equal(quote.mock.callCount(), before)
})

test('team comparison sends two read-only requests with identical usage, schedule and pool criteria', async t => {
  const requests = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    const { pathname, searchParams } = new URL(url, 'https://example.invalid')
    assert.equal(pathname, '/admin/v1/api/pricing/preview')
    assert.equal(init.method, 'GET')
    assert.equal(init.body, undefined)
    requests.push(Object.fromEntries(searchParams))
    return reply({ teamId: searchParams.get('teamId'), models: [] })
  })
  const { page } = await render(preview, { teams }, { mode: 'compare', teamA: 'a', teamB: 'b',
    publicModel: 'vendor/model', api: 'openai-chat', businessId: 'checkout', at: '2027-01-02T03:04', cacheHitTokens: '37' })
  await page.simulate()
  assert.equal(page.error, '')
  assert.deepEqual(requests, ['a','b'].map(teamId => ({
    teamId, publicModel: 'vendor/model', api: 'openai-chat', businessId: 'checkout',
    at: new Date('2027-01-02T03:04').toISOString(), inputTokens: '1000', cacheHitTokens: '37', outputTokens: '500',
  })))
  assert.deepEqual(page.results.map(result => result.teamId), ['a', 'b'])
  page.form.teamB = 'a'
  await page.simulate()
  assert.ok(page.error.includes('不同的团队'))
  assert.equal(requests.length, 2)
  page.form.mode = 'team'
  page.form.cacheHitTokens = '1001'
  await page.simulate()
  assert.ok(page.error.includes('缓存命中'))
  assert.equal(requests.length, 2)
})

test('new user native preview drops hidden team and text fields and preserves fractional seconds', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async url => {
    calls.push(Object.fromEntries(new URL(url, 'https://example.invalid').searchParams))
    return reply({ targetMode: 'new_personal_user', models: [] })
  })
  const { page } = await render(preview, {}, { mode: 'new_personal_user', teamA: 'a', teamB: 'b',
    meter: 'native', unit: 'videoSecond.720p', quantity: '2.000000000000000001' })
  await page.simulate()
  assert.equal(calls.length, 1)
  const { at, ...payload } = calls[0]
  assert.ok(at)
  assert.deepEqual(payload, { targetMode: 'new_personal_user', unit: 'videoSecond.720p', quantity: '2.000000000000000001' })
})

test('switching audiences invalidates an in-flight quote before a second result can appear under the wrong team', async t => {
  let finish
  const stale = new Promise(resolve => { finish = resolve })
  t.mock.method(globalThis, 'fetch', async url => {
    const query = new URL(url, 'https://example.invalid').searchParams
    if (query.has('teamId')) return stale
    assert.equal(query.get('targetMode'), 'new_personal_user')
    return reply({ targetMode: 'new_personal_user', models: [] })
  })
  const { page } = await render(preview, { teams }, { teamA: 'a' })
  const first = page.simulate()
  await page.switchMode('new_personal_user')
  finish(reply({ teamId: 'a', models: [] }))
  await first
  assert.equal(page.results[0].targetMode, 'new_personal_user')
  assert.equal(page.pending, false)
})

test('comparison names both teams and separates unpriced costs from exact zero, missing grants and contract pricing', async () => {
  const result = {
    teamId: 'a', at: '2027-01-02T03:04:00Z', groupId: 'wholesale', tags: ['priority'], models: [{
      publicModel: 'qwen', authorized: true, ruleId: 'r-1', mode: 'CONTRACT_NET', matchedTag: 'priority', reasons: [],
      apis: [{ api: 'openai-chat', reasons: [], endpoints: [
        { endpointId: 'free', purchaseCardId: 'free-card', priceSource: 'CARD', purchaseCurrency: 'CNY', purchaseAmount: '0',
          currency: 'CNY', saleAmount: '1.000000000000000001', grossProfit: '1.000000000000000001',
          admissionIssues: ['未填写模型上下文窗口'], reasons: [] },
        { endpointId: 'unpriced', priceSource: 'DEFAULT_ZERO', purchaseAmount: '0', purchaseCurrency: 'CNY', reasons: ['缺少采购价卡'] },
      ] }],
    }],
  }
  const { html } = await render(preview, { teams }, { mode: 'compare' }, [result, { teamId: 'b', models: [] }])
  for (const label of ['销售一部','销售二部','未授权','合同净价','标签 priority','free-card','0 CNY','1.000000000000000001 CNY',
    'DEFAULT_ZERO','成本未知','缺少采购价卡','备选 1','无法预授权','未填写模型上下文窗口']) assert.ok(html.includes(label), label)
  assert.ok(!html.slice(html.indexOf('unpriced')).includes('>0 CNY<'))
  const pricing = (await vite.ssrLoadModule('/src/views/PricingView.vue')).default
  const restored = await render(pricing, { initialFilter: { model: 'qwen', teamId: 'a' } })
  assert.equal(restored.page.tab, 'models')
  assert.equal(restored.page.appliedId, 'qwen')
  assert.ok(restored.html.includes('生效权限与报价试算'))
})

test('demo quotes use local fixture data and reflect the saved default selection without modifying it', async () => {
  const { demoPricingPreview, createControlDemoState } = await vite.ssrLoadModule('/src/api/demoData.js')
  const demo = createControlDemoState()
  const input = { targetMode: 'new_personal_user', at: '2027-01-02T03:04:00Z' }
  assert.deepEqual(demoPricingPreview(demo, input).models, [])
  demo.defaultPersonalModels = ['qwen4-max']
  const result = demoPricingPreview(demo, input)
  assert.equal(result.models[0].apis[0].endpoints[0].priceSource, 'DEFAULT_ZERO')
  assert.equal(result.models[0].apis[0].endpoints[0].saleReady, false)
  assert.equal(result.models[0].apis[0].endpoints[0].grossProfit, null)
  assert.deepEqual(demo.defaultPersonalModels, ['qwen4-max'])
  const team = demo.teams.find(row => row.pricingGroup === 'enterprise-vip')
  const usage = { teamId: team.id, publicModel: 'deepseek-v4-pro', api: 'chat/completions', at: input.at,
    inputTokens: '1000', outputTokens: '500', cacheHitTokens: '0' }
  const denied = demoPricingPreview(demo, usage).models[0].apis[0]
  assert.equal(denied.api, 'openai-chat')
  assert.ok(denied.reasons[0].includes('默认业务池'))
  const offer = () => demoPricingPreview(demo, { ...usage, businessId: 'offline-eval' }).models[0].apis[0].endpoints
  assert.deepEqual(offer().map(row => row.endpointId), ['ark-deepseek-v4-pro-ga-260813', 'ds-pro'])
  assert.equal(offer()[0].grossProfit, null)
  assert.equal(offer()[1].grossProfit, '0.00012')
  team.wallet.creditCurrency = 'USD'
  assert.equal(offer()[1].saleReady, false)
  assert.equal(offer()[1].grossProfit, null)
})
