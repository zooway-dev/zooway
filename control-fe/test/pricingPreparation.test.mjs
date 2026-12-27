import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs, ref } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'

const target = { step: 'purchase', endpointId: 'vendor/line', publicModel: 'public/alias', modelId: 'model',
  protocol: 'openai-chat', providerId: 'vendor', upstreamModel: 'upstream', catalogRevision: '42',
  teamId: 'customer', diagnosticTeamId: 'diagnostics' }
const rates = { cacheMiss: '0.200000000000000001', cacheHit: '0', output: '0.200000000000000002' }
const free = { card_id: 'free', version_id: 'active', effective_at: '2001-01-01T00:00:00Z',
  cache_miss: '0', cache_hit: '0', output: '0', multiplier: '1', currency: 'CNY' }
let vite, component, client, api, session, language, pricing, state, returned

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture' }
  globalThis.window = { navigator: { userAgent: '' }, location: { origin: 'https://example.invalid' }, confirm: assert.fail, addEventListener() {}, removeEventListener() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false,
    plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] }, define: { __DEMO_BUILD__: 'true' },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  component = (await vite.ssrLoadModule('/src/components/PricingPreparation.vue')).default
  client = await vite.ssrLoadModule('/src/api/client.js')
  api = client.controlApi
  session = client.adminSession
  language = await vite.ssrLoadModule('/src/i18n/index.js')
})
after(async () => vite?.close())
beforeEach(t => {
  language.setLocale('zh-CN')
  returned = 0
  pricing = { cards: [], endpoints: [], models: [], diagnostics: [], teams: [], groups: [] }
  state = { ...target, providerModel: 'upstream', teamId: 'diagnostics', teamName: 'Ops', currency: 'CNY' }
  const endpoints = [{ id: target.endpointId, enabled: true }]
  const publications = [{ active: true, publicModel: target.publicModel, endpoints: [{ endpointId: target.endpointId }] }]
  Object.assign(session, { signedIn: true, userId: 'operator', mode: 'demo', permissions: ['catalog', 'pricing'],
    demo: { pricing, endpoints, publications, teams: [{ id: 'diagnostics', diagnostic: true }], catalogRevision: 42 } })
  t.mock.method(api, 'probeReadiness', async (...args) => {
    assert.deepEqual(args, [target.endpointId, target.protocol, target.publicModel])
    const matched = !!pricing.diagnostics.length || !!pricing.models.length
    return { purchaseReady: pricing.endpoints.some(row => row.purpose === 'PURCHASE'), saleReady: matched,
      authorized: true, saleRuleMatched: matched, ...state }
  })
  t.mock.method(globalThis, 'fetch', assert.fail)
})

async function open(prepare, step = 'purchase', extra = {}, packages) {
  let page
  const app = createSSRApp({
    ...component,
    async setup(props, context) {
      const bindings = component.setup(props, context)
      page = proxyRefs(bindings)
      await page.refresh()
      await prepare?.(page)
      return bindings
    },
  }, { target: { ...target, step, ...extra }, onComplete() { returned++ } })
  if (packages) {
    const { workspaceKey } = await vite.ssrLoadModule('/src/utils/workspace.js')
    app.provide(workspaceKey, ref(packages))
  }
  const html = await renderToString(app)
  return { page, html }
}

test('a team with terms requires independent card and diagnostic binding confirmations and keeps exact decimals', async t => {
  pricing.teams.push({ team_id: 'diagnostics', tags: ['ops'], effective_at: free.effective_at })
  const post = t.mock.method(api, 'publishPricing')
  const { page, html } = await open()
  assert.ok(html.includes('保存并应用采购价') && !html.includes('<dialog'))
  assert.equal(page.draft.cacheHit, '')
  await page.publishCard()
  assert.equal(post.mock.callCount(), 0)
  Object.assign(page.draft, rates)
  language.setLocale('en')
  await Promise.all([page.publishCard(), page.publishCard()])
  assert.equal(post.mock.callCount(), 1)
  assert.deepEqual(post.mock.calls[0].arguments, ['cards', { id: 'buy-vendor/line', createOnly: true },
    { currency: 'CNY', multiplier: '1', effectiveAt: null, rates: { ...rates, cacheWrite: null, cacheWrite1h: null, native: {} } }])
  assert.equal(page.current.output, rates.output)
  assert.equal(page.current.cacheMiss, rates.cacheMiss)
  assert.equal(pricing.endpoints.length, 0)
  await Promise.all([page.bind(), page.bind()])
  assert.equal(post.mock.callCount(), 2)
  assert.deepEqual(post.mock.calls[1].arguments, ['endpoints', { id: target.endpointId, purpose: 'PURCHASE',
    expectedCatalogRevision: '42', expectedCardVersionId: pricing.cards[0].version_id, createOnly: true },
  { mode: 'CARD', cardId: 'buy-vendor/line' }])
  assert.equal(page.step, 'sale')
  assert.equal(page.draft.output, '')
  assert.equal(returned, 0)
  await page.chooseCard('buy-vendor/line')
  assert.equal(pricing.diagnostics.length, 0)
  await Promise.all([page.bind(), page.bind()])
  assert.equal(post.mock.callCount(), 3)
  assert.deepEqual(post.mock.calls[2].arguments, ['diagnostics', { id: target.publicModel, createOnly: true,
    expectedCatalogRevision: '42', expectedCardVersionId: pricing.cards[0].version_id }, {
    teamId: target.diagnosticTeamId, cardId: 'buy-vendor/line', expectedTermsVersionId: page.terms.versionId,
  }])
  assert.equal(pricing.models.length, 0)
  assert.equal(returned, 1)
})

test('both languages show just currency and three rates until advanced values or errors need attention', async t => {
  const post = t.mock.method(api, 'publishPricing', assert.fail)
  const marker = 'rate-options'
  const expanded = html => {
    const idx = html.indexOf(marker)
    const tagStart = html.lastIndexOf('<', idx)
    const tagEnd = html.indexOf('>', idx)
    return idx >= 0 && html.slice(tagStart, tagEnd).includes('data-open="true"')
  }
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const { html, page } = await open()
    const [basic, more] = html.split(marker)
    // Currency uses a 2-option segmented radio group (CNY/USD) plus 3 text rate inputs.
    assert.equal(basic.split('type="radio"').length - 1, 2)
    assert.equal(basic.split('type="text"').length - 1, 3)
    for (const label of ['币种', '未命中输入', '缓存命中输入', '输出生成']) {
      assert.ok(basic.includes('aria-label="' + language.tr(label) + '"'))
    }
    assert.ok(!expanded(html))
    assert.ok(more.includes('for="preparation-id"') && page.draft.id === 'buy-vendor/line')
    assert.equal(page.draft.multiplier, '1')
    for (const [key, value] of [['id', 'custom'], ['multiplier', '1.25'], ['cacheWrite', '0'], ['cacheWrite1h', '0.01']]) {
      const edited = await open(view => { view.draft[key] = value })
      assert.ok(expanded(edited.html), key)
    }
    const invalid = await open(view => {
      Object.assign(view.draft, rates, { output: '0.1.2' })
      return view.publishCard()
    })
    assert.ok(invalid.page.error && expanded(invalid.html))
  }
  assert.equal(post.mock.callCount(), 0)
})

test('known settlement currency is fixed; an unset postpaid currency starts with the purchase currency and stays editable', async () => {
  pricing.cards.push({ ...free, currency: 'USD' })
  pricing.endpoints.push({ endpoint_id: target.endpointId, purpose: 'PURCHASE', card_id: 'free', effective_at: free.effective_at })
  const existing = await open(null, 'sale')
  assert.ok(existing.html.includes('复用已有价格') && existing.html.includes('保存并应用诊断报价'))
  const pickedExisting = await open(page => page.chooseCard('free'), 'sale')
  assert.ok(pickedExisting.html.includes('新建价格') && !pickedExisting.html.includes('保存并应用诊断报价'))
  const fixed = await open(page => page.chooseCard(''), 'sale')
  assert.equal(fixed.page.draft.currency, 'CNY')
  assert.ok(fixed.html.includes('结算币种 CNY') && !fixed.html.includes('aria-label="币种"'))
  await fixed.page.chooseCard('free')
  assert.ok(!fixed.page.canBind)
  state.currency = null
  const editable = await open(page => page.chooseCard(''), 'sale')
  assert.equal(editable.page.draft.currency, 'USD')
  assert.ok(editable.html.includes('aria-label="币种"'))
  Object.assign(editable.page.draft, rates, { currency: 'EUR' })
  language.setLocale('en')
  await editable.page.refresh()
  assert.equal(editable.page.draft.currency, 'EUR')
  assert.equal(editable.page.draft.output, rates.output)
  state.currency = 'CNY'
  await editable.page.refresh()
  assert.equal(editable.page.draft.currency, 'CNY')
  state.needsHold = true
  state.currency = null
  assert.equal((await open(null, 'sale')).page.status, null)
})

test('the diagnostic price confirmation is limited to its payer and invalidated by new terms', async t => {
  const post = t.mock.method(api, 'publishPricing', assert.fail)
  state.purchaseReady = true
  const version = '00000000-0000-0000-0000-000012345678'
  pricing.cards.push({ ...free, version_id: version })
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const { html, page } = await open(view => view.chooseCard('free'), 'sale')
    assert.ok(page.canBind && !html.includes('preparation-audience'))
    assert.ok(html.includes(language.tr('只为此诊断团队补价，沿用已有折扣。客户、游客报价和授权不变。')))
    assert.ok(html.includes(language.tr('确认绑定诊断报价')))
    assert.ok(html.includes('data-el-tooltip="' + version + '"') && !html.includes('>' + version))
    pricing.teams.push({ team_id: 'diagnostics', tags: ['ops'], effective_at: free.effective_at })
    await page.bind()
    assert.equal(page.status, null)
    await page.refresh()
    assert.deepEqual(page.terms.tags, ['ops'])
    assert.equal(pricing.diagnostics.length, 0)
    pricing.teams.length = 0
  }
  pricing.teams.push({ team_id: 'diagnostics', effective_at: free.effective_at })
  assert.equal((await open(null, 'sale')).page.status, null)
  assert.equal(post.mock.callCount(), 0)
})

test('a real zero rate remains selectable in both languages, but no price is inferred from a future or incomplete card', async () => {
  pricing.cards.push(free, { ...free, version_id: 'future', effective_at: '2099-01-01T00:00:00Z', output: '9' },
    { ...free, card_id: 'pending', effective_at: '2099-01-01T00:00:00Z' }, { ...free, card_id: 'unset', cache_hit: '-1' })
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const { page, html } = await open(view => view.chooseCard('free'))
    assert.equal(page.current.versionId, 'active')
    assert.equal(page.nextVersion.versionId, 'future')
    assert.ok(page.canBind && html.includes('>0</strong>') && html.includes(language.tr('确认绑定采购价')))
    for (const id of ['pending', 'unset']) {
      await page.chooseCard(id)
      await page.bind()
      assert.ok(!page.canBind)
    }
    assert.equal(pricing.endpoints.length, 0)
  }
})

test('basic pricing hides contract metadata and shows the diagnostic payer before writing', async t => {
  state.purchaseReady = true
  const post = t.mock.method(api, 'publishPricing', assert.fail)
  pricing.cards.push({ ...free, version_id: 'reviewed-version' })
  pricing.teams.push({ team_id: 'diagnostics', tags: ['private-tag'], group_id: 'negotiated', effective_at: free.effective_at })
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    for (const select of [null, view => view.chooseCard('free')]) {
      const { html, page } = await open(select, 'sale', {}, { contracts: false, routing: false })
      assert.equal(page.options, undefined)
      for (const value of ['private-tag', 'negotiated', 'reviewed-version', 'audience-hint-row', 'preparation-audience']) {
        assert.ok(!html.includes(value), value)
      }
      const action = language.tr(select ? '确认绑定诊断报价' : '保存并应用诊断报价')
      assert.ok(html.includes(action.replaceAll('&', '&amp;')), action)
      assert.ok(html.includes(language.tr('只为此诊断团队补价，沿用已有折扣。客户、游客报价和授权不变。')))
    }
  }
  assert.equal(post.mock.callCount(), 0)
})

test('changing language preserves the diagnostic payer and terms while hiding other audiences', async () => {
  state.purchaseReady = true
  pricing.cards.push(free)
  pricing.teams.push({ team_id: 'customer', tags: ['customer-only'], effective_at: free.effective_at },
    { team_id: 'diagnostics', tags: ['future'], effective_at: '2099-01-01T00:00:00Z' },
    { team_id: 'diagnostics', tags: ['ops'], group_id: 'test', effective_at: free.effective_at })
  const { page, html } = await open(view => view.chooseCard('free'), 'sale')
  assert.ok(html.includes('系统诊断团队') && html.includes('内置') && html.includes('data-el-tooltip="diagnostics"'))
  assert.ok(!html.includes('tag/ops') && !html.includes('customer-only') && !html.includes('future'))
  assert.ok(html.includes('href="#/pricing?teamId=diagnostics&amp;model=public%2Falias&amp;tab=models"'))
  assert.ok(html.includes('target="_blank" rel="opener"') && !html.includes('重新检查'))
  assert.deepEqual(page.terms.tags, ['ops'])
  language.setLocale('en')
  await page.bind()
  assert.equal(pricing.models.length, 0)
  assert.equal(pricing.diagnostics[0].team_id, target.diagnosticTeamId)
})

test('a lost acknowledgement and an unreadable history lead to a read-only retry and resume the saved card', async t => {
  const publish = api.publishPricing
  const history = t.mock.method(api, 'listPricingHistory')
  const post = t.mock.method(api, 'publishPricing', async (...args) => {
    await publish(...args)
    history.mock.mockImplementationOnce(async () => { throw new Error('read failed') })
    throw new Error('response lost')
  })
  const { page } = await open()
  Object.assign(page.draft, rates)
  await page.publishCard()
  assert.ok(page.error.includes('response lost') && page.error.includes('read failed'))
  await page.publishCard()
  await page.refresh()
  assert.equal(page.current.cardId, 'buy-vendor/line')
  const resumed = await open()
  await resumed.page.publishCard()
  assert.equal(post.mock.callCount(), 1)
  assert.equal(pricing.endpoints.length, 0)
})

test('future purchase bindings, pre-existing rules and revoked pricing access cannot be overwritten', async t => {
  pricing.cards.push(free)
  pricing.endpoints.push({ endpoint_id: target.endpointId, purpose: 'PURCHASE', effective_at: '2099-01-01T00:00:00Z' })
  pricing.models.push({ public_model: target.publicModel, rules: [{ tag: 'legacy' }] })
  state.purchaseReady = false
  state.saleReady = false
  const post = t.mock.method(api, 'publishPricing', assert.fail)
  const { page, html } = await open()
  assert.ok(html.includes('已有采购绑定') && html.includes('已有适用报价'))
  await page.publishCard()
  await page.bind()
  session.mode = 'live'
  session.permissions = ['catalog', 'audit']
  const denied = await open()
  assert.ok(denied.html.includes('请联系') && !denied.html.includes('保存并应用采购价'))
  assert.equal(post.mock.callCount(), 0)
  assert.equal(fetch.mock.callCount(), 0)
})

test('target changes, a new effective version and a concurrent binding all invalidate previous approval', async () => {
  pricing.cards.push(free)
  const { page } = await open(view => view.chooseCard('free'))
  state.publicModel = 'other'
  await page.bind()
  assert.ok(page.error.includes('线路或调用名已变化'))
  state.publicModel = target.publicModel
  await page.refresh()
  pricing.cards.unshift({ ...free, version_id: 'new', output: '8', effective_at: '2002-01-01T00:00:00Z' })
  await page.bind()
  assert.equal(pricing.endpoints.length, 0)
  assert.equal(page.status, null)
  await page.refresh()
  assert.equal(page.current.versionId, 'new')
  state.purchaseReady = false
  pricing.endpoints.push({ endpoint_id: target.endpointId, purpose: 'PURCHASE', card_id: 'another' })
  await page.bind()
  assert.equal(pricing.endpoints.length, 1)
  assert.equal(returned, 0)
})

test('the live client sends only the reviewed current version and catalog revision, never the scheduled card', async () => {
  const writes = []
  session.mode = 'live'
  state.saleReady = true
  const active = { versionId: 'present', cardId: 'id/a', multiplier: '1', currency: 'CNY', rates, started: true }
  const ok = data => Response.json({ code: 200, data, message: '' })
  fetch.mock.mockImplementation(async (path, init) => {
    if (init.method === 'POST') {
      writes.push([path, JSON.parse(init.body)])
      pricing.endpoints.push({ endpointId: target.endpointId, versionId: 'saved', purpose: 'PURCHASE' })
      return ok({ versionId: 'saved' })
    }
    if (path.endsWith('/endpoint-costs?id=vendor%2Fline')) return ok([{ endpointId: target.endpointId, publicModels: [target.publicModel] }])
    assert.equal(init.headers.Accept, 'application/vnd.llmgateway.control.v1+json')
    if (path.endsWith('/endpoints?id=vendor%2Fline')) return ok(pricing.endpoints)
    if (path.endsWith('/diagnostics?id=public%2Falias')) return ok([])
    if (path.endsWith('/cards')) return ok([{ id: 'id/a' }])
    if (path.endsWith('/cards?id=id%2Fa')) return ok([{ ...active, versionId: 'later', started: false }, active])
    assert.fail(path)
  })
  const { page } = await open(view => view.chooseCard('id/a'))
  await page.bind()
  assert.deepEqual(writes, [[
    '/admin/v1/api/pricing/endpoints?id=vendor%2Fline&purpose=PURCHASE&expectedCatalogRevision=42&expectedCardVersionId=present&createOnly=true',
    { mode: 'CARD', cardId: 'id/a' },
  ]])
  assert.equal(returned, 1)
})

test('the real demo readiness follows both independent bindings, including an explicitly free quote without a model call', async () => {
  api.probeReadiness.mock.restore()
  Object.assign(session.demo.endpoints[0], { modelId: target.modelId, providerId: target.providerId,
    upstreamModel: target.upstreamModel, approvedProtocols: [target.protocol] })
  session.demo.publications[0].modelId = target.modelId
  session.demo.models = [{ id: target.modelId }]
  session.demo.teams = [{ id: 'diagnostics', diagnostic: true, name: 'Ops', models: [], deniedModels: [target.publicModel],
    billingMode: 'PREPAID', wallet: { currency: 'CNY', available: '0' } }]
  pricing.cards.push(free)
  const { page } = await open(view => view.chooseCard('free'))
  await page.bind()
  assert.equal(page.step, '')
  assert.equal(page.status.saleReady, false)
  assert.equal(page.status.authorized, false)
  assert.equal(pricing.diagnostics.length, 0)
  assert.deepEqual(session.demo.teams[0].deniedModels, [target.publicModel])
  session.demo.teams[0].deniedModels = []
  await page.refresh()
  assert.equal(page.step, 'sale')
  await page.chooseCard('')
  Object.assign(page.draft, { cacheMiss: '0', cacheHit: '0', output: '0' })
  await page.publishCard()
  assert.equal(page.current.cardId, 'diagnostic-public/alias')
  assert.equal(pricing.models.length, 0)
  await page.bind()
  assert.equal(returned, 1)
  assert.equal(page.status.fundsAvailable, true)
  assert.equal(page.status.authorized, true)
  assert.deepEqual(session.demo.teams[0].deniedModels, [])
  assert.equal(pricing.diagnostics[0].team_id, target.diagnosticTeamId)
  assert.equal(pricing.models.length, 0)
  pricing.models.push({ public_model: target.publicModel, effective_at: free.effective_at,
    rules: [{ mode: 'FIXED_LIST', cardId: 'missing' }] })
  const unmatched = await api.probeReadiness(target.endpointId, target.protocol, target.publicModel)
  assert.equal(unmatched.saleReady, false)
  assert.equal(unmatched.saleRuleMatched, true)
  assert.equal(fetch.mock.callCount(), 0)
})

test('an operator change during preflight, a different payer, or a tiered quote cannot use a stale shortcut', async t => {
  const post = t.mock.method(api, 'publishPricing', assert.fail)
  pricing.cards.push(free)
  state.teamId = 'customer'
  const mismatch = await open()
  assert.equal(mismatch.page.status, null)
  state.teamId = 'diagnostics'
  state.providerId = 'volcengine-ark-beijing'
  const tiered = await open(null, 'sale', { providerId: state.providerId })
  assert.ok(tiered.html.includes('打开完整定价') && !tiered.html.includes('保存并应用诊断报价'))
  state.providerId = target.providerId
  const { page } = await open(view => view.chooseCard('free'))
  const running = page.bind()
  session.userId = 'other-operator'
  await running
  assert.equal(post.mock.callCount(), 0)
  assert.equal(returned, 0)
})

test('an empty read after a dropped request allows a deliberate create-only retry, never an automatic replay', async t => {
  const post = t.mock.method(api, 'publishPricing')
  post.mock.mockImplementationOnce(async () => { throw new Error('not received') })
  const { page } = await open()
  Object.assign(page.draft, rates)
  await page.publishCard()
  assert.equal(post.mock.callCount(), 1)
  assert.ok(page.error.includes('not received'))
  assert.equal(page.draft.output, rates.output)
  await page.publishCard()
  assert.equal(pricing.cards.length, 1)
  assert.deepEqual(post.mock.calls[1].arguments, post.mock.calls[0].arguments)
  assert.equal(post.mock.calls[1].arguments[1].createOnly, true)
})

test('a contract change before binding clears approval and cannot silently widen the selected audience', async () => {
  state.purchaseReady = true
  pricing.cards.push(free)
  pricing.teams.push({ team_id: 'diagnostics', tags: ['ops'], effective_at: free.effective_at })
  const { page } = await open(view => view.chooseCard('free'), 'sale')
  assert.deepEqual(page.terms.tags, ['ops'])
  pricing.teams.push({ team_id: 'diagnostics', tags: ['new'], effective_at: '2002-01-01T00:00:00Z' })
  await page.bind()
  assert.equal(pricing.models.length, 0)
  await page.refresh()
  assert.deepEqual(page.terms.tags, ['new'])
  assert.equal(pricing.diagnostics.length, 0)
  pricing.teams.push({ team_id: 'diagnostics', tags: [], effective_at: '2003-01-01T00:00:00Z' })
  await page.bind()
  assert.equal(page.status, null)
  await page.refresh()
  assert.deepEqual(page.terms.tags, [])
  assert.equal(pricing.models.length, 0)
  assert.equal(pricing.diagnostics.length, 0)
})

test('a terms change during card creation blocks binding even if contract controls become hidden', async t => {
  state.purchaseReady = true
  pricing.teams.push({ team_id: 'diagnostics', tags: ['ops'], effective_at: free.effective_at })
  const { page } = await open(null, 'sale', {}, { contracts: true })
  Object.assign(page.draft, rates)
  const save = api.publishPricing
  const post = t.mock.method(api, 'publishPricing', async (...args) => {
    const result = await save(...args)
    page.packages.contracts = false
    pricing.teams.push({ team_id: 'diagnostics', tags: [], effective_at: '2003-01-01T00:00:00Z' })
    return result
  })
  await page.saveAndBind()
  assert.equal(post.mock.callCount(), 1)
  assert.equal(pricing.cards.length, 1)
  assert.equal(pricing.models.length, 0)
  assert.equal(page.current.cardId, pricing.cards[0].card_id)
  assert.ok(page.error.includes('尚未应用报价'))
})

test('one-click saveAndBind publishes and binds purchase and sale rates for the diagnostic payer only', async t => {
  const post = t.mock.method(api, 'publishPricing')
  const { page } = await open()
  Object.assign(page.draft, rates)
  await page.saveAndBind()
  assert.equal(post.mock.callCount(), 2)
  assert.equal(pricing.cards.length, 1)
  assert.equal(pricing.endpoints.length, 1)
  assert.equal(page.step, 'sale')
  assert.equal(page.creating, true)
  Object.assign(page.draft, rates)
  await Promise.all([page.saveAndBind(), page.saveAndBind()])
  assert.equal(post.mock.callCount(), 4)
  assert.equal(pricing.models.length, 0)
  assert.equal(pricing.diagnostics.length, 1)
  assert.equal(returned, 1)
})

test('a failed second write reopens the saved card and needs a new confirmation instead of a second card', async t => {
  state.purchaseReady = true
  const { page } = await open(null, 'sale')
  Object.assign(page.draft, rates)
  const submit = api.publishPricing
  let refuse = true
  const post = t.mock.method(api, 'publishPricing', async (...args) => {
    if (args[0] === 'diagnostics' && refuse) {
      refuse = false
      throw Object.assign(new Error('changed'), { status: 409 })
    }
    return submit(...args)
  })
  await page.saveAndBind()
  assert.ok(page.error.includes('未能绑定'))
  assert.equal(page.current.versionId, pricing.cards[0].version_id)
  await page.saveAndBind()
  assert.equal(post.mock.callCount(), 2)
  assert.equal(pricing.diagnostics.length, 0)
  await page.bind()
  assert.deepEqual(post.mock.calls.map(c => c.arguments[0]), ['cards', 'diagnostics', 'diagnostics'])
  assert.equal(pricing.diagnostics.length, 1)
  assert.equal(pricing.models.length, 0)
  assert.equal(returned, 1)
})

test('lost diagnostic acknowledgement is read back without retrying either write or claiming confirmation', async t => {
  state.purchaseReady = true
  const { page } = await open(null, 'sale')
  Object.assign(page.draft, rates)
  const submit = api.publishPricing
  const post = t.mock.method(api, 'publishPricing', async (...args) => {
    const result = await submit(...args)
    if (args[0] === 'diagnostics') throw new Error('response lost')
    return result
  })
  await page.saveAndBind()
  assert.ok(page.error.includes('response lost'))
  assert.equal(page.status.saleReady, true)
  await page.saveAndBind()
  await page.bind()
  assert.equal(post.mock.callCount(), 2)
  assert.equal(pricing.diagnostics.length, 1)
  assert.equal(pricing.models.length, 0)
  assert.equal(returned, 0)
})

test('demo preview observes diagnostic-only pricing, legacy grants and matching normal price precedence', async () => {
  const { createControlDemoState, demoPricingPreview } = await vite.ssrLoadModule('/src/api/demoData.js')
  const demo = createControlDemoState()
  const team = demo.teams.find(t => t.diagnostic)
  const publicModel = 'deepseek-v4-pro'
  const pub = demo.publications.find(p => p.publicModel === publicModel)
  const preview = () => demoPricingPreview(demo, { teamId: team.id, publicModel }).models[0]
  const normal = demo.pricing.models
  demo.pricing.models = normal.filter(row => row.public_model !== publicModel)
  demo.pricing.diagnostics = [{ team_id: team.id, public_model: publicModel, card_id: 'ds-pro-list', effective_at: free.effective_at }]
  const fallback = preview()
  assert.equal(fallback.ruleId, 'diagnostic')
  assert.equal(fallback.mode, 'FIXED_LIST')
  assert.ok(fallback.apis.some(api => api.endpoints.some(ep => ep.saleCardId === 'ds-pro-list' && ep.saleReady)))
  team.diagnosticAutoGrant = false
  team.models = []
  assert.equal(preview().authorized, false)
  team.models = [publicModel]
  pub.groupIds = ['another']
  pub.contractTags = []
  assert.equal(preview().authorized, false)
  pub.groupIds = []
  demo.pricing.models = normal
  assert.equal(preview().ruleId, 'vip')
})

test('full pricing opens the requested endpoint directly and keeps cost-plus approval in the editor', async () => {
  const view = (await vite.ssrLoadModule('/src/views/PricingView.vue')).default
  const initialFilter = { tab: 'endpoints', endpointId: target.endpointId, model: target.publicModel, teamId: target.teamId }
  const html = await renderToString(createSSRApp(view, { initialFilter }))
  assert.ok(html.includes('价目与定价策略') && !html.includes('返回发布与交付'))
  let page
  const editor = await renderToString(createSSRApp({
    ...view,
    async setup(props, context) {
      const bindings = view.setup(props, context)
      page = proxyRefs(bindings)
      assert.equal(page.tab, 'endpoints')
      assert.equal(page.appliedId, target.endpointId)
      page.openPublish({ purpose: 'SALE', mode: 'COST_PLUS', endpointId: target.endpointId, currency: 'CNY', multiplier: '1.25' })
      await page.submitPublish()
      return bindings
    },
  }, { initialFilter }))
  assert.ok(editor.includes('仍要发布 CNY 采购加成价') && editor.includes('确认发布'))
  assert.ok(editor.includes('采购加成倍率') && !editor.includes('十进制原文') && !editor.includes('(COST_PLUS'))
  assert.equal(pricing.endpoints.length, 0)
  await page.submitPublish()
  assert.equal(pricing.endpoints.length, 1)
  assert.equal(pricing.endpoints[0].multiplier, '1.25')
})

test('live and demo prefill the same purchase draft without writes, including after manual edits and clears', async t => {
  const post = t.mock.method(api, 'publishPricing', assert.fail)
  t.mock.method(api, 'catalogDetail', assert.fail)
  t.mock.method(api, 'listPricingHistory', async () => [])
  t.mock.method(api, 'getEndpointCosts', async () => [{ endpointId: target.endpointId, publicModels: [target.publicModel] }])
  t.mock.method(globalThis.localStorage, 'setItem', assert.fail)
  const modelId = 'gemini-2.5-pro'
  state.modelId = modelId
  for (const mode of ['live', 'demo']) {
    session.mode = mode
    const { page, html } = await open(null, 'purchase', { modelId })
    assert.equal(page.draft.currency, 'USD')
    assert.equal(page.draft.cacheMiss, '1.25')
    assert.equal(page.draft.cacheHit, '0.125')
    assert.equal(page.draft.output, '10.00')
    assert.equal(page.draft.cacheWrite, '')
    assert.ok(html.includes('已预填输入不超过 20 万 Token'))
    assert.ok(!html.includes('本机参考价') && !html.includes('共用设备'))
    Object.assign(page.draft, { ...rates, output: '', currency: 'CNY' })
    await page.refresh()
    assert.equal(page.draft.currency, 'CNY')
    assert.equal(page.draft.cacheMiss, rates.cacheMiss)
    assert.equal(page.draft.cacheHit, '0')
    assert.equal(page.draft.output, '')
    assert.equal((await open(null, 'purchase', { modelId })).page.draft.output, '10.00')
  }
  assert.equal(post.mock.callCount(), 0)
})

test('shared reference rates prefill only a new purchase draft in live and demo, with no browser migration', async t => {
  const modelId = 'gemini-2.5-pro'
  const price = { currency: 'CNY', ...rates }
  state.modelId = modelId
  const costs = t.mock.method(api, 'getEndpointCosts', async () => [{
    endpointId: target.endpointId, publicModels: [target.publicModel], purchaseReference: price,
  }])
  const post = t.mock.method(api, 'publishPricing', assert.fail)
  t.mock.method(api, 'listPricingHistory', async () => [])
  t.mock.method(globalThis.localStorage, 'getItem', key => {
    assert.ok(!key.includes('modelPurchaseRef'))
    return null
  })
  for (const mode of ['demo', 'live']) {
    session.mode = mode
    language.setLocale('zh-CN')
    const { page, html } = await open(null, 'purchase', { modelId })
    assert.ok(html.includes('已预填型号参考采购价'))
    assert.equal(page.draft.cacheMiss, rates.cacheMiss)
    assert.equal(page.draft.cacheHit, '0')
    assert.equal(page.draft.output, rates.output)
    assert.equal(page.draft.currency, 'CNY')
    page.draft.cacheHit = ''
    page.draft.output = '10'
    language.setLocale('en')
    await page.refresh()
    assert.equal(page.draft.cacheHit, '')
    assert.equal(page.draft.output, '10')
  }
  assert.equal(costs.mock.callCount(), 4)
  assert.equal(post.mock.callCount(), 0)
})

test('references require an exact base model and never populate sales or replace bound purchases', async t => {
  const post = t.mock.method(api, 'publishPricing', assert.fail)
  for (const modelId of ['unknown', 'kimi-k3-custom', 'constructor']) {
    state.modelId = modelId
    const { page, html } = await open(null, 'purchase', { modelId })
    assert.equal(page.draft.cacheMiss, '')
    assert.equal(page.draft.cacheHit, '')
    assert.equal(page.draft.output, '')
    assert.ok(!html.includes('已预填'))
  }
  const modelId = 'kimi-k3.1-pro'
  state.modelId = modelId
  const { page } = await open(null, 'purchase', { modelId })
  assert.equal(page.draft.currency, 'CNY')
  assert.equal(page.draft.cacheWrite, '13.00')
  assert.equal(page.draft.cacheWrite1h, '26.00')
  pricing.endpoints.push({ endpoint_id: target.endpointId, purpose: 'PURCHASE', effective_at: free.effective_at })
  await page.refresh()
  assert.equal(page.step, 'sale')
  assert.equal(page.draft.cacheMiss, '')
  assert.equal(page.draft.cacheWrite, '')
  const sale = await open(null, 'sale', { modelId })
  assert.equal(sale.page.draft.output, '')
  assert.ok(!sale.html.includes('已预填'))
  assert.equal(post.mock.callCount(), 0)
})

test('internal setup completes after purchase except when the diagnostic payer needs a hold', async t => {
  session.sitePreset = 'internal'
  t.after(() => { session.sitePreset = '' })
  const post = t.mock.method(api, 'publishPricing')
  const { page, html } = await open()
  assert.ok(html.includes('无需对客报价'))
  Object.assign(page.draft, rates)
  await page.saveAndBind()
  assert.equal(returned, 1)
  assert.deepEqual(post.mock.calls.map(call => call.arguments[0]), ['cards', 'endpoints'])
  assert.equal(pricing.models.length, 0)
  state.needsHold = true
  assert.equal((await open()).page.step, 'sale')
})
