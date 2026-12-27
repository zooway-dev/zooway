import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { publicationChange } from '../src/components/catalog/publicationDraft.js'

const target = { modelId: 'm', endpointId: 'line', protocol: 'openai-chat', publicModel: 'tenant/alias', teamId: '' }
const initialTarget = { ...target, providerId: 'p', upstreamModel: 'up' }
const publication = { modelId: 'm', publicModel: target.publicModel, active: true, endpoints: [{ endpointId: 'line' }],
  apiEndpoints: { 'openai-chat': ['line'] }, catalogRevision: '4', openToAllTeams: false, authorizedTeamCount: 0 }
const endpoint = { id: 'line', modelId: 'm', providerId: 'p', upstreamModel: 'up', protocols: [target.protocol],
  validationStatus: 'passed', approvedProtocols: [target.protocol], enabled: true, credentialMode: 'inherit', catalogRevision: '4' }
const estimate = { endpointId: 'line', providerId: 'p', providerModel: 'up', publicModel: target.publicModel,
  protocol: target.protocol, catalogRevision: '4', calls: 2, priceSource: 'DEFAULT_ZERO', currency: 'USD', amount: '0' }
const team = { id: 'a', name: 'Customer', diagnostic: false, expired: false, models: ['legacy'], effectiveModels: ['other'] }
const ok = data => Response.json({ code: 200, data, message: '' })
const scopes = ['catalog', 'accounts', 'pricing']
let vite, client, language, session, api

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture' }
  globalThis.window = { navigator: { userAgent: '' }, location: { origin: 'https://example.invalid' }, setTimeout, addEventListener() {}, removeEventListener() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false,
    plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] }, define: { __DEMO_BUILD__: 'true' },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  session = client.adminSession
  api = client.controlApi
  language = await vite.ssrLoadModule('/src/i18n/index.js')
})
after(async () => vite?.close())
beforeEach(() => {
  language.setLocale('zh-CN')
  Object.assign(session, { mode: 'live', signedIn: true, userId: 'operator', permissions: [...scopes], sitePreset: '' })
})

async function render(component, props, prepare) {
  const path = component === 'PrepareDiagnosticTeam' ? component : 'catalog/' + component
  const view = (await vite.ssrLoadModule('/src/components/' + path + '.vue')).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    async setup(attrs, context) {
      const bindings = view.setup(attrs, context)
      page = proxyRefs(bindings)
      await prepare?.(page)
      return bindings
    },
  }, props))
  return { page, html }
}

async function open(input = initialTarget, prepare) {
  const targets = [], links = [], busy = []
  const view = await render('QuickDelivery', {
    initialTarget: input, onTarget: value => targets.push(value),
    onNavigate: (...args) => links.push(args), onBusy: value => busy.push(value),
  }, async page => {
    await page.start()
    await prepare?.(page)
  })
  return { ...view, targets, links, busy }
}

function catalog(t, state = {}) {
  t.mock.method(api, 'listCatalog', async (kind, filters) => {
    assert.equal(kind, 'publications')
    assert.equal(filters.q, target.modelId)
    const items = state.aliases || (state.publication ? [state.publication] : [])
    return { items, total: items.length }
  })
  return t.mock.method(api, 'catalogDetail', async (kind, id) => {
    if (kind === 'models') return { id, modelCode: 'up', ...state.limits }
    if (kind === 'providers') return { id, credentialMode: 'env', apiKeyEnv: 'FIXTURE_KEY' }
    if (kind === 'endpoints') return state.endpoint || endpoint
    if (kind === 'publications') return Object.hasOwn(state, 'publication') ? state.publication : publication
    assert.fail(kind)
  })
}

test('delivery distinguishes diagnostic access and missing prepaid model limits before a member calls', async t => {
  const state = {}
  catalog(t, state)
  const view = async (billingMode, contextWindow, maxOutputTokens) => {
    state.limits = { contextWindow, maxOutputTokens }
    return (await open(initialTarget, page => page.selectTeam(team.id, { ...team, billingMode }))).html
  }
  const zh = await view('PREPAID', -1, 128)
  assert.ok(zh.includes('由系统诊断团队结算') && zh.includes('内置') && zh.includes('预付调用缺少模型上限'))
  assert.ok(!zh.includes('给诊断团队授权此调用名') && !zh.includes('更换调用名') && !zh.includes('重新检查'))
  language.setLocale('en')
  const en = await view('PREPAID', 4096, -1)
  assert.ok(en.includes('Billed to Operator diagnostics') && en.includes('Built-in') && en.includes('Prepaid calls need model limits'))
  assert.ok(!(await view('PREPAID', 4096, 128)).includes('Prepaid calls need model limits'))
  assert.ok(!(await view('POSTPAID', -1, -1)).includes('Prepaid calls need model limits'))
})

test('live check pins an existing alias, shows unknown cost, and cannot send without confirmation', async t => {
  const actions = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    const url = path.slice('/admin/v1/api'.length)
    if (url === '/catalog/models/m') return ok({ id: 'm', modelCode: 'up' })
    if (url === '/catalog/endpoints/line') return ok(endpoint)
    if (url === '/catalog/providers/p') return ok({ id: 'p', credentialMode: 'env', apiKeyEnv: 'FIXTURE_KEY' })
    if (url === '/catalog/publications/tenant/alias') return ok(publication)
    const body = JSON.parse(init.body)
    actions.push([url, init.method, body])
    if (url.endsWith('/estimate')) return ok({ estimate, publicModels: ['another', target.publicModel] })
    return ok({ ...estimate, estimate, requestId: 'original', probedAt: new Date().toISOString(),
      httpStatus: 200, cases: [{ field: 'base_liveness', status: 'pass' }, { status: 'ignored' }] })
  })
  const result = await open(initialTarget, async page => {
    await page.runProbe()
    assert.deepEqual(actions, [])
    await Promise.all([page.previewProbe(), page.previewProbe()])
  })
  const { page, html, targets, links, busy } = result
  assert.ok(html.includes('费用未知，可能产生费用') && html.includes('确认发起') && !html.includes('another'))
  assert.deepEqual(targets, [target])
  assert.deepEqual(actions, [['/diagnostics/endpoints/line/estimate', 'POST', { protocol: target.protocol, publicModel: target.publicModel }]])
  page.resetQuote()
  await page.runProbe()
  assert.equal(actions.length, 1)
  await page.previewProbe()
  await Promise.all([page.runProbe(), page.runProbe()])
  assert.deepEqual(actions.at(-1), ['/diagnostics/endpoints/line/probe', 'POST',
    { protocol: target.protocol, publicModel: target.publicModel, confirmation: estimate }])
  assert.deepEqual(busy, [true, false])
  assert.equal(page.probeResult.status, 'done')
  assert.ok(page.probeResult.text.includes('部分能力'))
  assert.equal(page.effective, false)
  page.tryModel()
  assert.deepEqual(links, [['playground', { model: 'tenant/alias', endpointId: 'line', protocol: 'openai-chat' }]])
  assert.equal(actions.length, 3)
})

test('new private publication is previewed before POST, with one protocol and no implicit price or grant', async t => {
  language.setLocale('en')
  const state = { publication: null }
  catalog(t, state)
  const writes = t.mock.method(api, 'saveCatalog', async (kind, name, payload) => {
    state.publication = { ...payload, publicModel: name }
    throw new Error('acknowledgement lost')
  })
  const { html, page, targets } = await open({ ...initialTarget, publicModel: '' }, async page => {
    page.name = 'new/alias'
    await page.publish()
    await page.previewPublication()
  })
  assert.ok(html.includes('Confirm publication') && html.includes('Guests cannot see'))
  assert.equal(writes.mock.callCount(), 0)
  assert.equal(targets.at(-1).publicModel, '')
  await Promise.all([page.publish(), page.publish()])
  assert.deepEqual(writes.mock.calls.map(call => call.arguments), [[
    'publications', 'new/alias', { modelId: 'm', active: true, guestVisible: false, guestPriceMode: 'NONE',
      endpoints: [{ endpointId: 'line', publicQuote: false }], apiEndpoints: { 'openai-chat': ['line'] } },
    { createOnly: true, expectedRevision: '4' },
  ]])
  assert.equal(page.listed, true)
  assert.equal(targets.at(-1).publicModel, 'new/alias')
  assert.ok(page.error.includes('acknowledgement lost'))
})

test('an empty overview alias resolves a single verified binding and never picks an arbitrary binding or creates a third', async t => {
  const state = { aliases: [publication], publication }
  catalog(t, state)
  t.mock.method(api, 'saveCatalog', assert.fail)
  const input = { ...initialTarget, publicModel: '', reused: true }
  const bound = await open(input)
  assert.equal(bound.page.publicModel, target.publicModel)
  assert.ok(bound.html.includes('已复用') && !bound.html.includes('预览发布') && !bound.html.includes('更换调用名'))
  state.aliases.push({ ...publication, publicModel: 'another-alias' })
  const multiple = await open(input)
  assert.equal(multiple.page.listed, false)
  assert.ok(multiple.html.includes('请返回上一步选择') && !multiple.html.includes('预览发布'))
  await multiple.page.previewPublication()
  await multiple.page.publish()
  assert.equal(multiple.page.change, null)
  assert.equal((await open()).page.publicModel, target.publicModel)
})

test('publication shows every reviewed native protocol and refuses to write a protocol that failed validation', async t => {
  const protocols = ['openai-chat', 'openai-responses']
  const state = { endpoint: { ...endpoint, protocols, approvedProtocols: protocols }, publication: null }
  catalog(t, state)
  const save = t.mock.method(api, 'saveCatalog', async (_, name, payload) => {
    state.publication = { ...publication, ...payload, publicModel: name }
  })
  const input = { ...initialTarget, protocols, publicModel: '' }
  const { page, html } = await open(input, view => view.previewPublication())
  assert.ok(html.includes('发布协议') && protocols.every(api => html.includes(api)))
  assert.equal(save.mock.callCount(), 0)
  await page.publish()
  const payload = save.mock.calls[0].arguments[2]
  assert.deepEqual(payload.apiEndpoints, { 'openai-chat': ['line'], 'openai-responses': ['line'] })
  assert.equal(payload.guestVisible, false)
  assert.equal(payload.openToAllTeams, undefined)
  state.publication = null
  state.endpoint.approvedProtocols = ['openai-chat']
  const unverified = await open(input, view => view.previewPublication())
  assert.equal(unverified.page.change.issue, 'scope')
  await unverified.page.publish()
  assert.equal(save.mock.callCount(), 1)
})

test('the probe protocol follows this name and invalidates pending estimates without touching access or other routes', async t => {
  const protocols = ['openai-chat', 'openai-responses', 'anthropic-messages']
  const state = { endpoint: { ...endpoint, protocols, approvedProtocols: protocols },
    publication: { ...publication, apiEndpoints: { 'openai-chat': ['line'], 'openai-responses': ['line'], 'anthropic-messages': ['other'] } } }
  catalog(t, state)
  t.mock.method(api, 'runEndpointProbe', assert.fail)
  t.mock.method(api, 'saveCatalog', assert.fail)
  let release
  const read = t.mock.method(api, 'estimateEndpointProbe', () => new Promise(resolve => { release = resolve }))
  const { page, html, targets } = await open()
  assert.ok(html.includes('本次体检协议') && !html.includes('anthropic-messages'))
  assert.deepEqual(page.protocols, ['openai-chat', 'openai-responses'])
  const pending = page.previewProbe()
  page.changeProtocol('anthropic-messages')
  assert.equal(page.editing, 'probe')
  page.changeProtocol('openai-responses')
  release({ estimate })
  await pending
  assert.equal(page.probePlan, null)
  await page.runProbe()
  assert.equal(targets.at(-1).protocol, 'openai-responses')
  read.mock.mockImplementation(async () => ({ estimate: { ...estimate, protocol: 'openai-responses' } }))
  await page.previewProbe()
  assert.equal(page.probePlan.estimate.protocol, 'openai-responses')
  assert.deepEqual(read.mock.calls[1].arguments, ['line', 'openai-responses', target.publicModel])
  page.changeProtocol('openai-chat')
  await page.runProbe()
  assert.equal(page.probePlan, null)
})

test('team access switches in one click with inline warning, revision check, both directions, restrictions and lost replies', async t => {
  const state = { endpoint, publication: { ...publication, groupIds: ['g1'], contractTags: ['tag1'] } }
  catalog(t, state)
  const save = t.mock.method(api, 'saveCatalog', async (kind, name, payload) => {
    state.publication = { ...state.publication, ...payload, authorizedTeamCount: payload.openToAllTeams ? 7 : 2 }
    throw new Error('response lost')
  })
  const { page, html } = await open(initialTarget)
  assert.equal(page.openToAll, false)
  assert.ok(html.includes('现有授权限制仍然生效'))
  await page.setScope(true)
  assert.equal(save.mock.callCount(), 0)
  page.cancel()
  assert.equal(page.scopeReview, null)
  await page.setScope(true)
  await Promise.all([page.setScope(true, true), page.setScope(true, true)])
  assert.deepEqual(save.mock.calls.map(call => call.arguments), [
    ['publications', target.publicModel, { openToAllTeams: true }, { expectedRevision: '4' }],
  ])
  assert.equal(page.openToAll, true)
  assert.equal(page.count, 7)
  assert.ok(page.error.includes('response lost'))
  await page.setScope(true)
  assert.equal(save.mock.callCount(), 1)
  const bounded = await open()
  assert.ok(bounded.html.includes('已对 7 个团队开放') && !bounded.html.includes('已对全部团队开放'))
  assert.ok(!bounded.html.includes('已对所有现有和后续普通团队开放'))
  assert.ok(bounded.html.includes('仅对满足下方条件的现有及后续团队开放') && bounded.html.includes('g1') && bounded.html.includes('tag1'))
  await bounded.page.selectTeam(team.id, team)
  assert.equal(bounded.page.canGrant, false)
  state.publication = { ...state.publication, groupIds: [], contractTags: [] }
  const all = await open(initialTarget)
  assert.ok(all.html.includes('已对全部团队开放') && all.html.includes('已对所有现有和后续普通团队开放'))
  await all.page.setScope(false)
  assert.deepEqual(save.mock.calls[1].arguments, [
    'publications', target.publicModel, { openToAllTeams: false }, { expectedRevision: '4' },
  ])
  assert.equal(all.page.count, 2)
  assert.equal(all.page.openToAll, false)
})

test('a stale scope, catalog-only session, or changed role cannot change access', async t => {
  const state = { publication }
  catalog(t, state)
  t.mock.method(api, 'saveCatalog', assert.fail)
  const { page } = await open()
  session.permissions = ['catalog']
  await page.setScope(true)
  const restricted = await open()
  assert.ok(!restricted.html.includes('scope-options'))
  await restricted.page.setScope(true)
  session.permissions = scopes
  state.publication = { ...publication, catalogRevision: '5' }
  await page.check()
  await page.setScope(true)
  assert.ok(!page.canEditScope)
})

test('the customer selector excludes diagnostics server-side and drops it defensively before rendering', async t => {
  catalog(t)
  const read = t.mock.method(api, 'getAccountPage', async () => ({ items: [dx, team], total: 1 }))
  const { page } = await open()
  const result = await page.teamPage({ page: 1, size: 20, q: 'team' })
  assert.deepEqual(read.mock.calls[0].arguments, ['teams', 1, 20, 'team', '', { excludeDiagnostic: true }])
  assert.deepEqual(result.items, [{ id: team.id, name: team.name }])
  const stale = await open(initialTarget, view => view.selectTeam(dx.id, dx))
  assert.equal(stale.page.teamId, '')
  assert.equal(stale.page.team, null)
  assert.ok(!stale.html.includes(dx.name))
  session.permissions = ['catalog']
  assert.equal((await page.teamPage({})).items.length, 0)
  assert.equal(read.mock.callCount(), 1)
})

test('a protocol-specific append preserves order, other routes and public quotes, and requires the reviewed revision', async t => {
  const existing = [{ endpointId: 'b', publicQuote: true }, { endpointId: 'a', publicQuote: false }]
  const routes = { 'openai-responses': ['a'], 'openai-chat': ['a', 'b'] }
  const state = { publication: { ...publication, endpoints: existing, apiEndpoints: routes, contractTags: ['restricted'] } }
  catalog(t, state)
  const writes = t.mock.method(api, 'saveCatalog', async () => { throw new Error('conflict') })
  const { page, html } = await open(initialTarget, view => view.previewPublication())
  assert.equal(page.listed, false)
  assert.ok(html.includes('故障切换顺序（主 → 备）') && html.includes('(当前)'))
  assert.equal(writes.mock.callCount(), 0)
  assert.deepEqual(page.change.order, ['a', 'b', 'line'])
  await page.publish()
  assert.deepEqual(writes.mock.calls[0].arguments, ['publications', target.publicModel, {
    endpoints: [...existing, { endpointId: 'line', publicQuote: false }],
    apiEndpoints: { 'openai-responses': ['a'], 'openai-chat': ['a', 'b', 'line'] },
  }, { createOnly: false, expectedRevision: '4' }])
  assert.equal(page.listed, false)
  assert.equal(page.change, null)
  assert.ok(page.error.includes('conflict'))
  state.publication.catalogRevision = '5'
  await page.previewPublication()
  assert.equal(page.change.issue, 'revision')
  await page.publish()
  assert.equal(writes.mock.callCount(), 1)
})

test('mixed route preview hides unknown token limits independently in both languages', async () => {
  const routes = [
    { api: 'chat', specs: { contextWindow: -1, maxOutputTokens: 1024 }, candidates: [] },
    { api: 'messages', specs: { contextWindow: 8192, maxOutputTokens: '-2' }, candidates: [] },
  ]
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const { html } = await render('MixedRoutesPreview', { preview: { routes }, publicModel: 'shared' })
    const noSvg = html.split('<svg').map((part, i) => i === 0 ? part : part.slice(part.indexOf('</svg>') + 6)).join('')
    assert.ok(noSvg.includes(locale === 'en' ? 'Shared context Unknown, maximum output 1K tokens' : '共同上下文 未知，最多输出 1K Token'))
    assert.ok(noSvg.includes(locale === 'en' ? 'Shared context 8K tokens, maximum output Unknown' : '共同上下文 8K Token，最多输出 未知'))
    assert.ok(!noSvg.includes('-1') && !noSvg.includes('-2'))
  }
})

test('mixed delivery previews real candidate models, preserves the primary and commits the reviewed revision only', async t => {
  const prior = { ...publication, modelId: 'primary', endpoints: [{ endpointId: 'old', publicQuote: true, modelId: 'primary' }],
    apiEndpoints: { 'openai-chat': ['old'], 'openai-responses': ['old'] } }
  const state = { publication: prior }
  catalog(t, state)
  const post = t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(url, '/admin/v1/api/catalog/publication-preview/tenant/alias')
    assert.equal(init.method, 'POST')
    const value = JSON.parse(init.body)
    assert.equal(value.allowMixedModels, true)
    assert.equal(value.modelId, 'primary')
    return ok({ ...value, catalogRevision: '4',
      endpoints: value.endpoints.map(link => ({ ...link, providerId: link.endpointId === 'line' ? 'p' : 'old-vendor' })),
      mixedRoutes: { 'openai-chat': { contextWindow: 16384, maxOutputTokens: 1024,
        inputModalities: ['text'], outputModalities: ['text'], capabilities: ['streaming'] } } })
  })
  const writes = t.mock.method(api, 'saveCatalog', async (kind, name, payload) => {
    state.publication = { ...prior, ...payload }
  })
  const { page, html } = await open(initialTarget, p => p.previewPublication())
  assert.ok(html.includes('跨型号主备预览') && html.includes('old-vendor') && html.includes('共同上下文 16K Token，最多输出 1K Token'), page.error)
  assert.ok(html.includes('确认追加跨型号备选'))
  assert.equal(post.mock.callCount(), 1)
  assert.equal(writes.mock.callCount(), 0)
  await page.publish()
  assert.equal(page.listed, true)
  assert.equal(page.route.target.modelId, 'm')
  assert.equal(writes.mock.callCount(), 1)
  assert.deepEqual(writes.mock.calls[0].arguments, ['publications', target.publicModel, {
    modelId: 'primary', allowMixedModels: true,
    endpoints: [...prior.endpoints, { endpointId: 'line', modelId: 'm', publicQuote: false }],
    apiEndpoints: { 'openai-chat': ['old', 'line'], 'openai-responses': ['old'] },
  }, { createOnly: false, expectedRevision: '4' }])
  state.publication = prior
  post.mock.mockImplementationOnce(async () => ok({ catalogRevision: '5', allowMixedModels: true, modelId: 'primary' }))
  const stale = await open(initialTarget, p => p.previewPublication())
  assert.ok(stale.page.error.includes('重新检查'))
  await stale.page.publish()
  assert.equal(writes.mock.callCount(), 1)
})

test('an implicit primary becomes explicit without silently granting another API to a foreign backup', async () => {
  const prior = { ...publication, modelId: 'primary', apiEndpoints: {}, endpoints: [{ endpointId: 'old', publicQuote: true }] }
  const read = async id => ({ ...endpoint, id, modelId: 'primary', protocols: ['openai-chat', 'openai-responses'],
    protocolConversions: { 'anthropic-messages': 'openai-chat' } })
  const plan = await publicationChange({ target, publication: prior, endpoint }, read)
  assert.deepEqual(plan.payload.apiEndpoints, { 'openai-chat': ['old', 'line'], 'openai-responses': ['old'], 'anthropic-messages': ['old'] })
  assert.deepEqual(prior.apiEndpoints, {})
})

test('a default route cannot implicitly introduce conversions or new protocols', async () => {
  const prior = { ...publication, apiEndpoints: {}, endpoints: [{ endpointId: 'old', publicQuote: true }] }
  const preview = ep => publicationChange({ target, publication: prior, endpoint: ep }, async id => ({ ...endpoint, id }))
  const safe = await preview(endpoint)
  assert.deepEqual(safe.order, ['old', 'line'])
  assert.deepEqual(Object.keys(safe.payload), ['endpoints'])
  assert.equal((await preview({ ...endpoint, protocols: ['openai-chat', 'openai-responses'] })).issue, 'scope')
  assert.equal((await preview({ ...endpoint, protocolConversions: { 'anthropic-messages': 'openai-chat' } })).issue, 'scope')
  assert.equal((await preview({ ...endpoint, catalogRevision: undefined })).issue, 'revision')
})

test('a failed publication readback retains the original alias and never retries a write', async t => {
  const state = { publication: null }
  const read = catalog(t, state)
  const { page } = await open({ ...initialTarget, publicModel: '' })
  for (const invalid of ['../another', 'sk-' + 'x'.repeat(43)]) {
    const before = read.mock.callCount()
    page.name = invalid
    await page.previewPublication()
    assert.equal(read.mock.callCount(), before)
    assert.equal(page.change, null)
  }
  page.name = 'new/name'
  await page.previewPublication()
  const write = t.mock.method(api, 'saveCatalog', async () => {
    read.mock.mockImplementationOnce(async () => { throw new Error('Read failed') })
    throw new Error('Write timed out')
  })
  await page.publish()
  assert.ok(page.error.includes('Write timed out') && page.error.includes('Read failed'))
  state.publication = { ...publication, publicModel: 'new/name' }
  await page.check()
  assert.equal(page.publicModel, 'new/name')
  assert.equal(write.mock.callCount(), 1)
})

test('the wizard follows pending protocol validation, stops after five reads and ignores a closed target', async t => {
  const state = { endpoint: { ...endpoint, validationStatus: 'pending' } }
  const reads = catalog(t, state)
  const delays = []
  const wait = t.mock.method(window, 'setTimeout', (resolve, ms) => {
    delays.push(ms)
    if (delays.length === 1) state.endpoint.validationStatus = 'rechecking'
    if (delays.length === 2) state.endpoint = endpoint
    resolve()
  })
  const { page, targets } = await open()
  assert.deepEqual(delays, [1000, 1000])
  assert.deepEqual(targets, [target])
  assert.deepEqual(reads.mock.calls.slice(0, 3).map(c => c.arguments), Array(3).fill(['endpoints', 'line']))
  state.endpoint = { ...endpoint, validationStatus: 'pending' }
  await page.check()
  assert.equal(page.connected, false)
  assert.equal(delays.length, 7)
  const before = reads.mock.callCount()
  wait.mock.mockImplementationOnce(resolve => { page.reset(); resolve() })
  await page.check()
  assert.equal(reads.mock.callCount(), before + 1)
  assert.deepEqual(targets, [target])
})

test('unvalidated, mismatched or unauthorized endpoints never reach cost estimation, publication or trial', async t => {
  t.mock.method(window, 'setTimeout', resolve => resolve())
  const state = {}
  const reads = catalog(t, state)
  const estimates = t.mock.method(api, 'estimateEndpointProbe', assert.fail)
  const save = t.mock.method(api, 'saveCatalog', assert.fail)
  for (const invalid of [{ approvedProtocols: [] }, { enabled: false }, { providerId: 'other' },
    { upstreamModel: 'renamed' }, { validationStatus: 'pending' }, { credentialMode: 'none' }]) {
    state.endpoint = { ...endpoint, ...invalid }
    const { page, links, targets } = await open()
    await page.previewPublication()
    await page.publish()
    await page.previewProbe()
    page.tryModel()
    assert.deepEqual([links, targets], [[], []])
  }
  session.permissions = ['audit']
  const count = reads.mock.callCount()
  await open()
  assert.equal(reads.mock.callCount(), count)
  assert.equal(save.mock.callCount() + estimates.mock.callCount(), 0)
})

test('stale, mismatched or blocked quotes cannot trigger a paid call, including after a language change', async t => {
  catalog(t)
  const { page } = await open()
  let release, result = estimate
  const preview = t.mock.method(api, 'estimateEndpointProbe', async () => ({ estimate: result }))
  preview.mock.mockImplementationOnce(() => new Promise(resolve => { release = resolve }))
  const paid = t.mock.method(api, 'runEndpointProbe', assert.fail)
  const slow = page.previewProbe()
  language.setLocale('en')
  await page.refreshLanguage()
  release({ estimate: { ...estimate, spec: 'stale' } })
  await slow
  assert.equal(page.probePlan.estimate.spec, undefined)
  for (const invalid of [{ publicModel: 'alias' }, { endpointId: 'other' }, { protocol: 'openai-responses' },
    { providerModel: 'other' }, { catalogRevision: '3' }, { blocked: 'blocked' }, { calls: 0 }]) {
    result = { ...estimate, ...invalid }
    await page.previewProbe()
    await page.runProbe()
  }
  assert.equal(paid.mock.callCount(), 0)
})

test('one reviewed grant preserves explicit entries and relies on the real effective list on readback', async t => {
  catalog(t)
  const { page } = await open()
  const granted = { ...team, models: ['legacy', target.publicModel], effectiveModels: [] }
  const save = t.mock.method(api, 'setTeamModels', async () => {})
  t.mock.method(api, 'getTeam', async () => granted)
  const reads = t.mock.method(api, 'pricingPreview', async () => ({}))
  await page.selectTeam('a', team)
  assert.equal(page.canGrant, true)
  const editor = await render('TeamModelGrants', { team, addModel: target.publicModel,
    onVerified: page.verified, onBusy: value => page.setWrite(value ? 'grant' : '') })
  assert.ok(editor.html.includes('保留原有 1 项') && editor.html.includes('tenant/alias'))
  await Promise.all([editor.page.saveModels(), editor.page.saveModels()])
  assert.deepEqual(save.mock.calls.map(call => call.arguments),
    [['a', ['legacy', 'tenant/alias'], { expectedModels: ['legacy'] }]])
  assert.equal(page.canGrant, false)
  assert.equal(page.effective, false)
  assert.equal(reads.mock.callCount(), 0)
  await page.selectTeam('a', { ...granted, effectiveModels: [target.publicModel] })
  assert.equal(page.effective, true)
  const [body] = reads.mock.calls[0].arguments
  assert.deepEqual([body.teamId, body.publicModel, body.api], ['a', 'tenant/alias', 'openai-chat'])
  assert.equal(page.quoteResult.status, 'unknown')
  assert.ok(page.instructions.includes('https://example.invalid/portal/') && page.instructions.includes('tenant/alias'))
  assert.ok(!page.instructions.includes('legacy') && !page.instructions.includes('line'))
})

test('a late team response, an expired team, and revoked account access cannot grant the new target', async t => {
  catalog(t)
  const { page, targets } = await open()
  let release
  const read = t.mock.method(api, 'getTeam', () => new Promise(resolve => { release = resolve }))
  const slow = page.selectTeam('a')
  await page.selectTeam('b', { ...team, id: 'b' })
  release({ ...team, effectiveModels: [target.publicModel] })
  await slow
  assert.equal(page.team.id, 'b')
  assert.equal(targets.at(-1).teamId, 'b')
  for (const invalid of [{ expired: true }, { diagnostic: true }, { expired: undefined }, { expiresAt: '2000-01-01' }]) {
    await page.selectTeam('a', { ...team, ...invalid })
    assert.equal(page.canGrant, false)
    assert.equal(targets.at(-1).teamId, '')
  }
  session.permissions = ['catalog']
  await page.selectTeam('a')
  const denied = await open({ ...initialTarget, teamId: 'a' })
  assert.equal(read.mock.callCount(), 1)
  assert.equal(denied.targets.at(-1).teamId, '')
  assert.ok(denied.html.includes('请联系租户与团队管理员'))
})

test('a successful write with unreadable effective access cannot unlock the member instructions', async t => {
  catalog(t)
  const { page, targets } = await open()
  await page.selectTeam(team.id, team)
  const writes = t.mock.method(api, 'setTeamModels', async () => {})
  t.mock.method(api, 'getTeam', async () => ({ ...team, id: 'different', effectiveModels: [target.publicModel] }))
  const editor = await render('TeamModelGrants', { team, addModel: target.publicModel, onVerified: page.verified })
  await editor.page.saveModels()
  assert.equal(page.effective, false)
  assert.equal(page.canGrant, false)
  assert.equal(targets.at(-1).teamId, '')
  assert.ok(page.teamError.includes('回读失败'))
  session.permissions = ['catalog']
  await editor.page.saveModels()
  assert.equal(writes.mock.callCount(), 1)
})

test('a late price cannot follow a team switch, and a timed-out probe requires another confirmation', async t => {
  catalog(t)
  const { page } = await open()
  let finish
  t.mock.method(api, 'pricingPreview', () => new Promise(resolve => { finish = resolve }))
  const slow = page.selectTeam('a', { ...team, effectiveModels: [target.publicModel] })
  await page.selectTeam('b', { ...team, id: 'b' })
  finish({ teamId: 'a' })
  await slow
  assert.equal(page.quoteResult, null)
  t.mock.method(api, 'estimateEndpointProbe', async () => ({ estimate }))
  const probe = t.mock.method(api, 'runEndpointProbe', async () => { throw new Error('timeout') })
  await page.previewProbe()
  await page.runProbe()
  await page.runProbe()
  assert.equal(page.probeResult, null)
  assert.ok(page.issue.includes('可能已产生费用'))
  await page.setScope(true)
  assert.equal(page.openToAll, false)
  assert.ok(page.unresolvedProbe)
  assert.equal(probe.mock.callCount(), 1)
})

test('creating a prepaid team verifies and selects the returned ID in delivery without granting or navigating', async t => {
  catalog(t)
  const { page, targets, links } = await open()
  const create = t.mock.method(api, 'createTeam', async () => ({ id: 'new-team' }))
  const read = t.mock.method(api, 'getTeam', async id => ({ ...team, id, name: 'Finance', models: [], effectiveModels: [] }))
  const grant = t.mock.method(api, 'setTeamModels', assert.fail)
  page.teamName = 'Finance'
  page.currency = 'usd'
  await Promise.all([page.createTeam(), page.createTeam()])
  assert.deepEqual(create.mock.calls.map(c => c.arguments), [[{ name: 'Finance', billingMode: 'PREPAID', currency: 'USD' }]])
  assert.deepEqual(targets.at(-1), { ...target, teamId: 'new-team' })
  assert.deepEqual(read.mock.calls.map(c => c.arguments), [['new-team']])
  assert.equal(page.team.id, 'new-team')
  assert.equal(page.editing, '')
  assert.deepEqual(links, [])
  assert.equal(grant.mock.callCount(), 0)
})

test('an unknown team creation survives collapse and a known ID can only trigger a readback', async t => {
  catalog(t)
  const create = t.mock.method(api, 'createTeam', async () => { throw new Error('response lost') })
  const { page, links } = await open()
  page.teamName = 'Finance'
  page.openPanel('team')
  await page.createTeam()
  page.collapse()
  page.openPanel('team')
  assert.equal(page.creatingUnknown, true)
  assert.equal(page.teamName, 'Finance')
  await page.createTeam()
  assert.equal(create.mock.callCount(), 1)
  create.mock.mockImplementation(async () => ({ id: 'known' }))
  const read = t.mock.method(api, 'getTeam', async () => { throw new Error('read failed') })
  const retry = (await open()).page
  retry.teamName = 'Known team'
  await retry.createTeam()
  assert.equal(retry.teamId, 'known')
  assert.ok(retry.teamError.includes('read failed'))
  assert.equal(retry.awaitingTeamId, 'known')
  retry.teamName = 'Known team'
  await retry.createTeam()
  read.mock.mockImplementation(async id => ({ ...team, id }))
  await retry.selectTeam(retry.teamId)
  assert.equal(retry.awaitingTeamId, '')
  assert.equal(retry.team.id, 'known')
  assert.equal(create.mock.callCount(), 2)
  assert.deepEqual(links, [])
})

test('internal delivery creates an employee first, then explicitly adds them to the confirmed department only', async t => {
  session.sitePreset = 'internal'
  catalog(t, { publication: { ...publication, openToAllTeams: true } })
  const internal = { ...team, internalUse: true, effectiveModels: [target.publicModel] }
  const lookup = t.mock.method(api, 'getAccountPage', async () => ({ total: 1, items: [internal] }))
  const create = t.mock.method(api, 'createUser', async () => ({ id: 'employee' }))
  const add = t.mock.method(api, 'addTeamMember', async () => {})
  const prices = t.mock.method(api, 'pricingPreview', assert.fail)
  const funds = t.mock.method(api, 'getTeamWallet', assert.fail)
  const read = t.mock.method(api, 'listTeamMembers', async () => ({ items: [{ id: 'employee', teamAdmin: true }] }))
  const { page, html } = await open()
  assert.ok(html.includes('创建内部部门') && !html.includes('probe-setup'))
  await page.teamPage({ page: 2, size: 20, q: 'dept' })
  assert.deepEqual(lookup.mock.calls[0].arguments, ['teams', 2, 20, 'dept', '', { excludeDiagnostic: true, internalOnly: true }])
  await page.selectTeam(team.id, team)
  assert.equal(page.teamId, '')
  await page.selectTeam(team.id, internal)
  assert.ok(page.instructions.includes('部门') && !page.instructions.includes('费用'))
  page.openPanel('member')
  page.openEmployee()
  const draft = page.employee
  Object.assign(draft, { login: ' new-employee ', password: '<initial password>' })
  await Promise.all([page.createEmployee(), page.createEmployee()])
  assert.equal(draft.password, '')
  assert.equal(create.mock.callCount(), 1)
  assert.equal(create.mock.calls[0].arguments[0].login, 'new-employee')
  assert.equal(page.selectedMember.id, 'employee')
  assert.equal(add.mock.callCount(), 0)
  await page.addMember()
  assert.deepEqual(add.mock.calls[0].arguments, [team.id, 'employee'])
  assert.equal(read.mock.callCount(), 1)
  assert.equal(page.members[0].teamAdmin, true)
  assert.equal(prices.mock.callCount() + funds.mock.callCount(), 0)
})

test('contract delivery keeps the team selector on public models and never converts an unauthorized credit request to prepayment', async t => {
  session.sitePreset = 'b2b'
  catalog(t, { publication: { ...publication, openToAllTeams: true } })
  const customer = { ...team, personal: false, billingMode: 'POSTPAID' }
  const lookup = t.mock.method(api, 'getAccountPage', async () => ({ total: 1, items: [customer, team,
    { id: 'dept', personal: false, internalUse: true }, { id: 'owner', personal: true }] }))
  const create = t.mock.method(api, 'createTeam', async () => ({ id: customer.id }))
  t.mock.method(api, 'getTeam', async () => customer)
  t.mock.method(api, 'getTeamWallet', async () => ({ billingMode: 'POSTPAID' }))
  const { page, html } = await open()
  assert.ok(html.includes('交付团队') && html.includes('新建团队') && !html.includes('probe-setup'))
  const choices = await page.teamPage({ page: 1, size: 12, q: 'cus' })
  assert.deepEqual(choices.items, [{ id: team.id, name: team.name }])
  assert.deepEqual(lookup.mock.calls[0].arguments.at(-1), { excludeDiagnostic: true, commercialOnly: true })
  await page.selectTeam(team.id, { ...team, personal: true })
  assert.equal(page.teamId, '')
  Object.assign(page.terms, { name: 'Buyer', billingMode: 'POSTPAID', creditLimit: '100.0000000001', currency: 'USD' })
  await page.createTeam()
  assert.equal(create.mock.callCount(), 0)
  assert.ok(page.teamError.includes('财务权限'))
  session.permissions = [...scopes, 'finance']
  const { page: authorized } = await open()
  Object.assign(authorized.terms, { name: 'Buyer', billingMode: 'POSTPAID', creditLimit: '100.0000000001', currency: 'USD' })
  await authorized.createTeam()
  assert.deepEqual(create.mock.calls[0].arguments[0], { name: 'Buyer', billingMode: 'POSTPAID', currency: 'USD', creditLimit: '100.0000000001' })
  Object.assign(authorized.terms, { name: 'Buyer 2', billingMode: 'POSTPAID', unlimited: true, creditLimit: '100', currency: 'USD' })
  await authorized.createTeam()
  assert.deepEqual(create.mock.calls[1].arguments[0], { name: 'Buyer 2', billingMode: 'POSTPAID', creditLimit: '-1' })
})

test('a commercial grant requires a read-only price review and fresh confirmation on change', async t => {
  session.sitePreset = 'b2b'
  const customer = { ...team, personal: false }
  const preview = { targetMode: 'proposed_team_grant', teamId: team.id, publicModel: target.publicModel, api: target.protocol }
  const cost = { endpointId: 'line', priceSource: 'CARD', purchaseReady: true, purchaseCardId: 'buy', purchaseCurrency: 'CNY',
    currency: 'CNY', saleCardId: 'sale', saleReady: true, admissionIssues: [], saleAmount: '0.12345678901', purchaseAmount: '0',
    saleUnitRates: { cacheMiss: '12.0000000001', output: '-1' } }
  const model = { authorized: true, publicModel: target.publicModel, ruleId: 'contract', apis: [{ api: target.protocol, endpoints: [cost] }] }
  let revision = 'review-1'
  const price = t.mock.method(api, 'pricingPreview', async input => {
    assert.deepEqual(input, preview)
    return { targetMode: input.targetMode, teamId: input.teamId, models: [model], grantRevision: revision, settlementCurrency: 'CNY' }
  })
  const save = t.mock.method(api, 'setTeamModels', async () => {})
  const read = t.mock.method(api, 'getTeam', async () => customer)
  const props = { team: customer, addModel: target.publicModel, previewProtocol: target.protocol }
  const { page, html } = await render('TeamModelGrants', props, async vm => { await vm.reviewPrice() })
  assert.ok(html.includes('尚未授权') && html.includes('12.0000000001') && html.includes('输出 未确认'))
  assert.equal(save.mock.callCount(), 0)
  revision = 'review-2'
  await page.saveModels()
  assert.ok(page.error.includes('重新') || page.error.includes('新预览'))
  assert.equal(save.mock.callCount(), 0)
  await page.saveModels()
  assert.deepEqual(save.mock.calls[0].arguments, [team.id, [...team.models, target.publicModel], {
    expectedModels: team.models, grantPreview: { publicModel: target.publicModel, api: target.protocol, revision },
  }])
  assert.equal(read.mock.callCount(), 1)
  assert.ok(price.mock.callCount() >= 3)
  session.permissions = ['catalog', 'accounts']
  const denied = await render('TeamModelGrants', props)
  await denied.page.saveModels()
  assert.equal(save.mock.callCount(), 1)
})

test('adding an existing user checks membership on the same team after a lost reply and never changes their role', async t => {
  catalog(t)
  const lookup = t.mock.method(api, 'getAccountPage', async () => ({ total: 1, items: [{ id: 'u', login: 'limited' }] }))
  const add = t.mock.method(api, 'addTeamMember', async () => { throw new Error('lost reply') })
  const read = t.mock.method(api, 'listTeamMembers', async () => ({ items: [] }))
  const { page, links } = await open(initialTarget, view => view.selectTeam(team.id, team))
  page.openPanel('member')
  const users = await page.memberPage({ q: 'lim', page: 1, size: 20 })
  assert.deepEqual(lookup.mock.calls[0].arguments, ['users', 1, 20, 'lim', team.id])
  page.selectedMember = users.items[0]
  await Promise.all([page.addMember(), page.addMember()])
  assert.equal(page.pendingMember.id, 'u')
  assert.deepEqual(page.members, [])
  await page.collapse()
  page.openPanel('member')
  read.mock.mockImplementation(async () => ({ items: [{ id: 'u', login: 'limited', teamAdmin: true }] }))
  await page.addMember()
  assert.deepEqual(add.mock.calls.map(call => call.arguments), [[team.id, 'u']])
  assert.deepEqual(read.mock.calls.map(call => call.arguments), [[team.id, { q: 'u' }], [team.id, { q: 'u' }]])
  assert.equal(page.pendingMember, null)
  assert.equal(page.members[0].teamAdmin, true)
  assert.deepEqual(links, [])
  session.permissions = ['catalog']
  assert.deepEqual(await page.memberPage({ q: '', page: 1, size: 20 }), { items: [], total: 0 })
  assert.equal(lookup.mock.callCount(), 1)
  page.selectedMember = { id: 'other' }
  await page.addMember()
  assert.equal(add.mock.callCount(), 1)
})

test('live and demo preserve the explicit grant set reviewed by the operator, including an empty set', async t => {
  const requests = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    requests.push([path, init.method, JSON.parse(init.body)])
    return ok(null)
  })
  const models = ['suite/workshop']
  await api.setTeamModels('customer', models, { expectedModels: [] })
  await api.setTeamModels('customer', models)
  assert.deepEqual(requests, [
    ['/admin/v1/api/accounts/teams/customer/models', 'PUT', { models, expectedModels: [] }],
    ['/admin/v1/api/accounts/teams/customer/models', 'PUT', { models }],
  ])
  session.mode = 'demo'
  session.demo = { teams: [{ id: 'customer', models: ['existing', 'added-later'] }] }
  await assert.rejects(api.setTeamModels('customer', models, { expectedModels: ['existing'] }), { status: 409 })
  assert.deepEqual(session.demo.teams[0].models, ['existing', 'added-later'])
  await api.setTeamModels('customer', models, { expectedModels: ['added-later', 'existing'] })
  assert.deepEqual(session.demo.teams[0].models, models)
  assert.equal(requests.length, 2)
})

test('demo uses local data in both languages, with no upstream calls or automatic probing', async t => {
  const network = t.mock.method(globalThis, 'fetch', assert.fail)
  const { createControlDemoState } = await vite.ssrLoadModule('/src/api/demoData.js')
  for (const locale of ['en', 'zh-CN']) {
    language.setLocale(locale)
    session.mode = 'demo'
    session.demo = createControlDemoState()
    session.userId = 'op-demo-root'
    const saved = session.demo.endpointProbes['ds-pro'].requestId
    const input = { providerId: 'deepseek-official', modelId: 'deepseek-v4-pro', endpointId: 'ds-pro',
      publicModel: 'deepseek-v4-pro', protocol: 'openai-chat', teamId: session.demo.teams[1].id }
    const { page, html } = await open(input, view => view.previewProbe())
    assert.equal(page.listed, true)
    assert.equal(page.effective, true)
    assert.ok(html.includes(language.tr('确认发起模拟检测')))
    assert.ok(html.includes(language.tr('成员接入说明')))
    assert.equal(session.demo.endpointProbes['ds-pro'].requestId, saved)
    await page.runProbe()
    assert.notEqual(session.demo.endpointProbes['ds-pro'].requestId, saved)
    assert.equal(page.probeResult.status, 'done')
  }
  assert.equal(network.mock.callCount(), 0)
})

test('one-click member instructions copy only the active public handoff, in the current language', async t => {
  catalog(t)
  const previous = window.location
  window.location = { origin: previous.origin, href: previous.origin + '/control/?token=<session>#/private',
    search: '?token=<session>', hash: '#/private' }
  t.after(() => { window.location = previous })
  const copied = []
  const clipboard = { async writeText(value) { copied.push(value) } }
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: clipboard })
  t.after(() => { delete navigator.clipboard })
  t.mock.method(globalThis, 'fetch', assert.fail)
  const granted = { ...team, effectiveModels: [target.publicModel], members: [{ id: 'member', login: '<login>' }],
    wallet: { balance: '<balance>' }, email: '<email>', secret: '<secret>', internalUrl: '<private>' }
  t.mock.method(api, 'pricingPreview', async () => ({ purchaseAmount: '<amount>' }))
  const { page, html } = await open(initialTarget, view => view.selectTeam(team.id, granted))
  assert.ok(html.includes('复制说明'))
  assert.deepEqual(copied, [])
  await page.copyInstructions()
  assert.equal(page.copyState, 'copied')
  assert.deepEqual(copied, ['登录 https://example.invalid/portal/，选择团队「Customer」，打开在线体验，选择「tenant/alias」和 openai-chat。核对费用后手动发送，保留请求号查账。'])
  language.setLocale('en')
  await page.copyInstructions()
  assert.equal(copied[1], 'Sign in at https://example.invalid/portal/ and select the team “Customer”. In Playground, select “tenant/alias” and openai-chat. Review the cost before sending and keep the request ID to check your bill.')
  for (const name of ['sk-' + 'x'.repeat(43), 'other\nAuthorization', 'https://example.invalid/?token=<secret>']) {
    await page.selectTeam(team.id, { ...granted, name })
    await page.copyInstructions()
    assert.equal(page.instructions, '')
  }
  await page.selectTeam(team.id, team)
  await page.copyInstructions()
  assert.equal(copied.length, 2)
})

test('clipboard failure opens the selectable instructions and a late write cannot confirm another team', async t => {
  catalog(t)
  session.permissions = ['accounts', 'catalog']
  const granted = { ...team, effectiveModels: [target.publicModel] }
  const { page } = await open(initialTarget, view => view.selectTeam(team.id, granted))
  const clipboard = { async writeText() { throw new Error('blocked') } }
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: clipboard })
  t.after(() => { delete navigator.clipboard })
  await page.copyInstructions()
  assert.equal(page.editing, 'instructions')
  assert.equal(page.copyState, 'manual')
  let complete
  const write = t.mock.method(clipboard, 'writeText', () => new Promise(done => { complete = done }))
  const pending = page.copyInstructions()
  await page.copyInstructions()
  assert.equal(write.mock.callCount(), 1)
  await page.selectTeam('new', { ...granted, id: 'new', name: 'Next' })
  complete()
  await pending
  assert.equal(page.copyState, '')
  assert.ok(page.instructions.includes('Next') && !page.instructions.includes('Customer'))
  session.permissions = ['catalog']
  await page.copyInstructions()
  assert.equal(write.mock.callCount(), 1)
})

const diagnostic = { ...initialTarget, catalogRevision: '4', teamId: team.id, diagnosticTeamId: 'diag' }
const ready = { ...estimate, modelId: 'm', teamId: 'diag', teamName: 'Diagnostics', keyAvailable: true, authorized: true,
  specsReady: true, purchaseReady: true, saleReady: true, billingMode: 'PREPAID', needsHold: true, fundsAvailable: false }
const dx = { ...team, id: 'diag', name: 'Diagnostics', diagnostic: true }
const route = { target, endpoint, model: { id: 'm' } }

function isPrimary(html, label) {
  const end = html.indexOf(label)
  const start = html.lastIndexOf('<button ', end)
  assert.ok(start >= 0 && end > start && !html.slice(start, end).includes('</button>'), label)
  const tag = html.slice(start, html.indexOf('>', start))
  return tag.includes('btn-primary') || tag.includes('el-button--primary')
}

test('delivery expands one task at a time, restores focus in place and invalidates pending actions on identity changes', async t => {
  catalog(t)
  const facts = { ...ready, specsReady: false, purchaseReady: false }
  const { page, links } = await open()
  let focused = 0
  const trigger = { isConnected: true, focus() { focused++ }, closest() { return { close: assert.fail } } }
  page.prepare('specs', facts, trigger)
  assert.equal(page.editing, 'specs')
  page.prepare('purchase', facts, trigger)
  assert.equal(page.editing, 'purchase')
  await page.collapse()
  assert.equal(page.editing, '')
  assert.equal(focused, 1)
  page.prepare('specs', { ...facts, endpointId: 'other' }, trigger)
  assert.equal(page.editing, '')
  page.prepare('purchase', facts, trigger)
  session.userId = 'another'
  page.reset()
  await page.collapse()
  assert.equal(page.editing, '')
  assert.equal(focused, 1)
  assert.deepEqual(links, [])
})

test('inline preparation keeps distinct team IDs, never credentials, rates or completion flags', async () => {
  const { preparationTarget, samePreparation } = await vite.ssrLoadModule('/src/utils/deliveryPreparation.js')
  const data = { ...route, endpoint: { ...endpoint, config: { managedApiKey: 'placeholder' } } }
  const next = preparationTarget('diagnostic', data, ready, team.id)
  assert.deepEqual(next, { ...diagnostic, step: 'diagnostic' })
  assert.equal(samePreparation(ready, next), true)
  assert.equal(samePreparation({ ...ready, teamId: team.id }, next), false)
  assert.equal(samePreparation({ ...ready, catalogRevision: '5' }, next), false)
  for (const different of [{ providerModel: 'wrong' }, { modelId: 'other' }, { endpointId: 'other' },
    { catalogRevision: 4 }, { publicModel: 'different' }, { protocol: 'openai-responses' }]) {
    assert.equal(preparationTarget('sale', data, { ...ready, ...different }, team.id), null)
  }
  assert.equal(preparationTarget('unknown', data, ready, team.id), null)
})

test('an inline retry keeps an unsaved form visible until its catalog check finishes', async t => {
  const state = { endpoint }
  const reads = catalog(t, state)
  const { page } = await open()
  page.prepare('specs', { ...ready, specsReady: false })
  const form = page.preparations.specs
  const key = form.key
  form.inputs.context = '23456'
  let resume
  reads.mock.mockImplementationOnce(() => new Promise(resolve => { resume = resolve }))
  const reading = page.reloadPreparation()
  assert.equal(page.checking, true)
  assert.equal(page.editing, 'specs')
  resume(endpoint)
  await reading
  assert.equal(page.editing, 'specs')
  assert.notEqual(form.key, key)
  assert.equal(form.inputs.context, '23456')
  state.endpoint = { ...endpoint, catalogRevision: '5' }
  await page.reloadPreparation()
  assert.equal(page.editing, '')
  assert.equal(form.inputs.context, '23456')
})

test('a specification save refreshes the pricing version and keeps unsent rates only for the same route and diagnostic payer', async t => {
  const state = { endpoint }
  catalog(t, state)
  const { page } = await open()
  const facts = { ...ready, specsReady: false, purchaseReady: false }
  page.prepare('purchase', facts)
  const before = page.preparations.pricing
  const rates = { cacheMiss: '0.200000000000000001', output: '0.200000000000000002' }
  before.inputs.draft = rates
  page.prepare('specs', facts)
  state.endpoint = { ...endpoint, catalogRevision: '5' }
  await page.prepared('specs')
  const latest = { ...facts, specsReady: true, catalogRevision: '5' }
  page.prepare('purchase', latest)
  assert.notEqual(page.preparations.pricing.key, before.key)
  assert.equal(page.preparations.pricing.target.catalogRevision, '5')
  assert.deepEqual(page.preparations.pricing.inputs.draft, rates)
  assert.ok(!JSON.stringify(page.preparations.pricing.target).includes(rates.output))
  await page.collapse()
  page.prepare('purchase', { ...latest, teamId: 'another' })
  assert.equal(page.preparations.pricing.inputs.draft, undefined)
})

test('preparation links reflect missing facts and permissions, not the selected customer', async t => {
  const facts = { ...ready, specsReady: false, purchaseReady: false, saleReady: false, authorized: false }
  t.mock.method(api, 'probeReadiness', async () => ({ ...facts }))
  const inspect = () => render('ProbePreparation', { route }, p => p.load())
  const closed = await inspect()
  assert.deepEqual(closed.page.pending.map(row => row.step), ['specs', 'purchase'])
  assert.ok(closed.html.includes('href="#/accounts?teamId=diag"') && closed.html.includes('管理诊断团队'))
  assert.ok(!closed.html.includes('data-prepare="diagnostic"'))
  facts.authorized = true
  assert.deepEqual((await inspect()).page.pending.map(row => row.step), ['specs', 'purchase', 'diagnostic'])
  session.permissions = ['catalog']
  const restricted = await inspect()
  for (const reason of ['缺少模型规格', '缺少采购价', '缺少诊断报价']) assert.ok(restricted.html.includes(reason))
  assert.ok(restricted.html.includes('data-prepare="specs"'))
  assert.ok(!restricted.html.includes('data-prepare="purchase"') && !restricted.html.includes('data-prepare="diagnostic"'))
  Object.assign(facts, ready, { needsHold: false, specsReady: false, fundsAvailable: true, saleReady: false })
  assert.deepEqual((await inspect()).page.pending.map(row => row.step), ['sale'])
  Object.assign(facts, { saleReady: true, keyAvailable: false })
  assert.equal((await inspect()).page.pending.length, 0)
  facts.catalogRevision = '6'
  const stale = await inspect()
  assert.equal(stale.page.facts, null)
  assert.ok(stale.page.error)
})

test('the full checkup follows diagnostic access and shows its open state without a solid selected style', async t => {
  catalog(t)
  const facts = { ...ready, authorized: false, specsReady: false, purchaseReady: false, saleReady: false,
    billingMode: 'POSTPAID', needsHold: false, fundsAvailable: true }
  t.mock.method(api, 'probeReadiness', async () => ({ ...facts }))
  // SSR doesn't mount the nested preparation view. Run its normal readiness request before rendering its slot.
  const view = (await vite.ssrLoadModule('/src/components/catalog/ProbePreparation.vue')).default
  const setup = view.setup
  t.mock.method(view, 'setup', async (props, context) => {
    const bindings = setup(props, context)
    await bindings.load()
    return bindings
  })
  const missing = (await open()).html
  for (const label of ['模型', '供应商', '协议']) assert.ok(missing.includes('>' + label + '</dt>'))
  assert.ok(!missing.includes('>接入点</dt>'))
  assert.ok(missing.includes('未对团队开放') && !missing.includes('已上架') && !missing.includes('更换调用名'))
  assert.ok(!missing.includes('缺少模型规格') && missing.includes('自己体检或试调无需新建'))
  assert.ok(isPrimary(missing, '配置采购价与诊断报价'))
  assert.ok(!isPrimary(missing, '完整体检 · 查看费用'))
  Object.assign(facts, { purchaseReady: true, saleReady: true })
  const denied = (await open()).html
  assert.ok(denied.includes('管理诊断团队') && !denied.includes('准备诊断团队') && !isPrimary(denied, '完整体检 · 查看费用'))
  facts.authorized = true
  const available = (await open()).html
  assert.ok(available.includes('disclosure') && available.includes('probe-ready') && !isPrimary(available, '完整体检 · 查看费用'))
  facts.keyAvailable = false
  const missingKey = (await open()).html
  assert.ok(!isPrimary(missingKey, '完整体检 · 查看费用') && !missingKey.includes('probe-ready'))
})

test('limits update only the missing field under the reviewed revision, never save a guessed cap', async t => {
  const view = { ...ready, specsReady: false }
  t.mock.method(api, 'probeReadiness', async () => view)
  catalog(t, { limits: { contextWindow: 8192, maxOutputTokens: -1 } })
  const save = t.mock.method(api, 'saveCatalog', async () => {})
  let returned = 0
  const openLimits = () => render('PrepareModelLimits', { target: diagnostic, onComplete: () => returned++ }, p => p.load())
  const { page, html } = await openLimits()
  assert.ok(!html.includes('<dialog'))
  assert.ok(!html.includes('page-head') && !html.includes('<h1') && html.includes('最大输出 Token'))
  const inputs = html.split('<input').slice(1).map(part => part.split('>')[0])
  assert.equal(inputs.length, 2)
  assert.equal(inputs.filter(tag => tag.includes('inputmode="numeric"') && tag.includes('required')).length, 1)
  assert.equal(inputs.filter(tag => tag.includes('role="combobox"')).length, 1)
  assert.ok(!html.includes('返回发布与交付') && html.includes('保存规格'))
  assert.equal(page.output, '')
  page.context = '10'
  for (const n of ['', '-1', '0', '1.25']) {
    page.output = n
    await page.save()
    assert.ok(page.error)
  }
  assert.equal(save.mock.callCount(), 0)
  page.output = '2048'
  await page.save()
  assert.deepEqual(save.mock.calls[0].arguments, ['models', 'm', { maxOutputTokens: 2048 }, { expectedRevision: 4 }])
  assert.equal(returned, 1)
  view.catalogRevision = '5'
  const stale = await openLimits()
  assert.ok(stale.page.error && !stale.page.model)
  await stale.page.save()
  assert.equal(save.mock.callCount(), 1)
})

test('diagnostic access disabled by an administrator cannot be restored through the customer grant form', async t => {
  catalog(t)
  const grant = t.mock.method(api, 'setTeamModels', async () => {})
  const { page } = await open()
  await page.selectTeam(dx.id, dx)
  assert.equal(page.canGrant, false)
  session.permissions.push('finance')
  page.prepare('diagnostic', { ...ready, authorized: false })
  assert.equal(page.editing, '')
  const editor = await render('TeamModelGrants', { team: dx, addModel: target.publicModel })
  await editor.page.saveModels()
  assert.equal(grant.mock.callCount(), 0)
})

function diagnosticPage(t) {
  const state = { ...ready }
  const ledger = [], cache = new Map()
  session.permissions.push('finance')
  session.pendingWalletEntries = new Map()
  const storage = globalThis.sessionStorage
  globalThis.sessionStorage = { getItem: k => cache.get(k), setItem: (k, v) => cache.set(k, v), removeItem: k => cache.delete(k) }
  t.after(() => { globalThis.sessionStorage = storage })
  t.mock.method(api, 'probeReadiness', async () => ({ ...state }))
  t.mock.method(api, 'getTeam', async id => {
    assert.equal(id, dx.id)
    return dx
  })
  const wallet = t.mock.method(api, 'getTeamWallet', async () => ({ billingMode: state.billingMode, currency: 'USD', reserved: '0', available: '0' }))
  t.mock.method(api, 'listAdminWalletEntries', async (id, { reference, page, size }) => {
    assert.equal(id, dx.id)
    assert.ok(reference)
    assert.equal(page, 1)
    assert.equal(size, 2)
    const items = ledger.filter(row => row.reference === reference)
    return { items, page, size, total: items.length }
  })
  const open = () => render('PrepareDiagnosticTeam', { target: diagnostic }, p => p.load())
  return { state, wallet, ledger, cache, open }
}

test('the diagnostic team page distinguishes unlimited postpaid, limited credit and prepaid funding before a grant', async t => {
  const { state, open } = diagnosticPage(t)
  const send = t.mock.method(api, 'fundWallet', assert.fail)
  state.authorized = false
  const before = (await open()).html
  assert.ok(!before.includes('page-head') && !before.includes('<h1') && before.includes('tenant/alias'))
  assert.ok(before.includes('管理员共用此团队做体检和试调'))
  assert.ok(before.includes('诊断团队当前无权使用此调用名，请核对模型授权与访问范围。'))
  assert.ok(!before.includes('核对入账') && !before.includes('保存授权'))
  assert.ok(!before.includes('返回发布与交付'))
  state.saleReady = false
  const unpriced = (await open()).html
  assert.ok(unpriced.includes('先核对诊断团队适用的报价') && !unpriced.includes('请先保存上方授权'))
  Object.assign(state, { saleReady: true, authorized: true, billingMode: 'POSTPAID', needsHold: false, fundsAvailable: true })
  const postpaid = await open()
  assert.ok(postpaid.page.ready)
  assert.ok(postpaid.html.includes('data-el-tooltip="diag"') && !postpaid.html.includes('>diag<'))
  assert.ok(postpaid.html.includes('无需充值') && !postpaid.html.includes('预付钱包'))
  await postpaid.page.fund(true)
  language.setLocale('en')
  Object.assign(state, { needsHold: true, fundsAvailable: false })
  const limited = await open()
  assert.ok(limited.html.includes('Administrators share this team'))
  assert.ok(limited.html.includes('check the balance or credit limit') && !limited.html.includes('No top-up needed'))
  assert.ok(!limited.page.ready && !limited.page.canFund)
  await limited.page.fund(true)
  assert.equal(send.mock.callCount(), 0)
})

test('diagnostic setup never deposits for a free target or without finance access and checks again before writing', async t => {
  const { state, open, wallet } = diagnosticPage(t)
  const send = t.mock.method(api, 'fundWallet', assert.fail)
  state.fundsAvailable = true
  const free = await open()
  assert.equal(free.page.canFund, false)
  assert.ok(!free.html.includes('<dialog') && !free.html.includes('核对入账'))
  state.fundsAvailable = false
  const { page } = await open()
  assert.ok(page.canFund)
  for (const amount of ['', '-1', '0', '1.2.3']) {
    Object.assign(page.entry, { amount, reason: 'received' })
    await page.fund()
    assert.equal(page.review, '')
  }
  page.entry.amount = '1.25'
  await page.fund()
  assert.ok(page.review.includes('USD 1.25'))
  state.authorized = false
  await page.fund(true)
  assert.ok(!page.canFund && !page.review)
  const seen = wallet.mock.callCount()
  session.permissions = ['catalog', 'accounts']
  assert.ok(!(await open()).page.canFund)
  assert.equal(wallet.mock.callCount(), seen)
  assert.equal(send.mock.callCount(), 0)
})

test('an unconfirmed deposit is checked by reference after reload and never posted twice', async t => {
  const { open, ledger, cache } = diagnosticPage(t)
  const send = t.mock.method(api, 'fundWallet', async (id, reference, payload) => {
    ledger.push({ kind: 'funding', reference, ...payload })
    throw new Error('response lost')
  })
  const { page } = await open()
  assert.equal(page.entry.amount, '')
  Object.assign(page.entry, { amount: '4.123456', reason: 'received' })
  await page.fund()
  assert.equal(send.mock.callCount(), 0)
  await Promise.all([page.fund(true), page.fund(true)])
  assert.equal(send.mock.callCount(), 1)
  assert.equal(send.mock.calls[0].arguments[0], dx.id)
  assert.equal(page.canFund, false)
  assert.deepEqual([...cache.values()], [ledger[0].reference])
  session.pendingWalletEntries = new Map()
  const loaded = await open()
  assert.ok(loaded.page.notice.includes(ledger[0].reference))
  assert.equal(cache.size, 0)
  await loaded.page.fund(true)
  assert.equal(send.mock.callCount(), 1)
})

test('manual reconciliation after a 504 clears the outer diagnostic funds prompt and retains the original receipt', async t => {
  catalog(t)
  const { state, ledger, cache, wallet } = diagnosticPage(t)
  const send = t.mock.method(api, 'fundWallet', async (id, reference, payload) => {
    ledger.push({ kind: 'funding', reference, ...payload })
    state.fundsAvailable = true
    wallet.mock.mockImplementation(async () => ({ billingMode: 'PREPAID', currency: 'USD', available: '10', reserved: '0' }))
    throw Object.assign(new Error('timeout'), { httpStatus: 504 })
  })
  const { page: delivery } = await open()
  const { page: progress } = await render('ProbePreparation', { route }, p => p.load())
  delivery.readiness = progress
  assert.deepEqual(progress.pending.map(row => row.step), ['diagnostic'])
  delivery.prepare('diagnostic', progress.facts)
  delivery.dirty.add('diagnostic')
  const { page } = await render('PrepareDiagnosticTeam', {
    target: delivery.preparations.diagnostic.target, onUpdated: delivery.diagnosticUpdated,
  }, p => p.load())
  Object.assign(page.entry, { amount: '10', reason: 'verified receipt' })
  await page.fund()
  await page.fund(true)
  assert.equal(page.canFund, false)
  assert.equal(progress.pending.length, 1)
  await page.recheck()
  assert.equal(page.wallet.available, '10')
  assert.ok(page.notice.includes(ledger[0].reference))
  assert.equal(delivery.dirty.size, 0)
  assert.equal(delivery.editing, 'diagnostic')
  await delivery.collapse()
  assert.deepEqual(progress.pending, [])
  assert.equal(cache.size, 0)
  assert.equal(send.mock.callCount(), 1)
})

test('an unresolved deposit requires a fresh review and reuses its original reference and payload', async t => {
  const { open } = diagnosticPage(t)
  const send = t.mock.method(api, 'fundWallet', async () => { throw new Error('timeout') })
  const { page } = await open()
  Object.assign(page.entry, { amount: '2', reason: 'verified' })
  await page.fund()
  await page.fund(true)
  await page.fund(true)
  assert.equal(send.mock.callCount(), 1)
  const retry = (await open()).page
  assert.ok(retry.entry.reference)
  await retry.fund(true)
  assert.equal(send.mock.callCount(), 1)
  await retry.fund(true)
  assert.equal(send.mock.callCount(), 2)
  assert.deepEqual(send.mock.calls[0].arguments, send.mock.calls[1].arguments)
})
