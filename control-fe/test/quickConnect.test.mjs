import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { createControlDemoState } from '../src/api/demoData.js'
import { chatProtocols, matchesImport, searchCatalog, suggestedProtocols } from '../src/components/catalog/quickConnect.js'

let vite, view, api, session, language
const writes = []
const providerId = 'deepseek-official'
const modelId = 'deepseek-flash'
const protocol = 'openai-chat'
const target = { providerId, modelId, publicModel: modelId, endpointId: 'ds-flash', protocol, teamId: 'team-a', upstreamModel: modelId }
const delivery = { ...target, modelName: modelId, providerName: 'DeepSeek', protocols: [protocol], reused: true }
const key = '<sample-key>'
const credential = { credentialMode: 'managed', credentialMask: '****', credentialKeyVersion: 'v1' }
const route = { id: 'ds-flash', providerId, modelId, upstreamModel: modelId, credentialMode: 'inherit', enabled: true, protocols: [protocol] }
const publication = { modelId, publicModel: modelId, active: true, endpoints: [{ endpointId: route.id }] }
function fixture() {
  return {
    catalogRevision: 8,
    providers: [{ id: providerId, name: 'DeepSeek', credentialMode: 'none' }],
    endpoints: [{ ...route }],
    models: [{ id: modelId, category: 'chat', modelCode: modelId, vendorId: 'vendor' }],
    vendors: [{ id: 'vendor' }],
    publications: [{ ...publication }],
  }
}

before(async () => {
  globalThis.localStorage = { getItem: () => null, setItem: (...args) => writes.push(args) }
  globalThis.sessionStorage = { getItem: () => '<session>', setItem: (...args) => writes.push(args) }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    define: { __DEMO_BUILD__: true },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  const client = await vite.ssrLoadModule('/src/api/client.js')
  api = client.controlApi
  session = client.adminSession
  language = await vite.ssrLoadModule('/src/i18n/index.js')
  view = (await vite.ssrLoadModule('/src/components/catalog/QuickConnect.vue')).default
})
after(async () => vite?.close())
beforeEach(t => {
  Object.assign(session, { mode: 'demo', demo: fixture(), signedIn: true, permissions: ['catalog'], userId: 'operator' })
  language.setLocale('zh-CN')
  writes.length = 0
  t.mock.method(globalThis, 'fetch', async () => { throw new Error('unexpected request') })
})

async function wizard(initialTarget = {}, state = {}) {
  const ready = []
  const busy = []
  const busyAtHandoff = []
  let page
  const app = createSSRApp({
    ...view,
    setup(input, ctx) {
      const bindings = view.setup(input, ctx)
      page = proxyRefs(bindings)
      Object.assign(page, state)
      return bindings
    },
  }, {
    initialTarget,
    onReady(next) {
      busyAtHandoff.push(busy.at(-1))
      ready.push(next)
    },
    onBusy: value => busy.push(value),
  })
  const html = await renderToString(app)
  return { page, html, ready, busy, busyAtHandoff }
}

function inputKey(page) {
  const input = { value: key }
  page.keyInput = input
  page.keyFilled = true
  return input
}

function liveProvider(log) {
  session.mode = 'live'
  const data = fixture()
  globalThis.fetch.mock.mockImplementation(async (url, init) => {
    const path = new URL(url, 'https://example.invalid')
    const [, , , , , kind, id] = path.pathname.split('/')
    log.push([url, init.method, init.body])
    const response = value => Response.json({ code: 200, message: '', data: value })
    if (init.method === 'PUT') {
      data.catalogRevision++
      Object.assign(data.providers[0], credential)
      return response(null)
    }
    const list = data[kind]
    if (!id) return response({ total: list.length, items: list })
    return response({ ...list.find(row => row.id === id), catalogRevision: data.catalogRevision })
  })
}

test('实机出厂线路首设只提交版本和托管 Key，复用现有发布和团队，不发现、不导入、不调用', async () => {
  const calls = []
  liveProvider(calls)
  const { page, ready, busy, busyAtHandoff } = await wizard({ teamId: target.teamId, endpointId: target.endpointId })
  await page.initialize()
  assert.equal(page.selected.id, target.endpointId)
  assert.equal(page.publicModel, modelId)
  const input = inputKey(page)
  const write = page.saveKey()
  assert.equal(input.value, '')
  await write
  assert.deepEqual(busy, [true, false])
  assert.deepEqual(busyAtHandoff, [false])
  assert.deepEqual(ready, [delivery])
  assert.deepEqual(calls.filter(([, method]) => method !== 'GET'), [[
    '/admin/v1/api/catalog/providers/deepseek-official?onlyIfUnconfigured=true&expectedRevision=8', 'PUT', JSON.stringify({ managedApiKey: key }),
  ]])
  assert.ok(!JSON.stringify([ready, writes, calls.map(([url]) => url)]).includes(key))
})

test('演示已有凭据和独立凭据均只复用，手选渠道使用真实推理接入点 ID', async () => {
  session.demo = createControlDemoState()
  const { page, ready } = await wizard()
  await page.selectProvider(providerId)
  assert.equal(page.needsKey, false)
  const revision = session.demo.catalogRevision
  const ep = page.chatOptions[0]
  await page.matchModel(ep.upstreamModel, ep.modelId, ep)
  page.proceed()
  assert.equal(ready.at(-1).publicModel, 'deepseek-v4-pro')
  await page.selectProvider('volcengine-ark-beijing')
  const ark = page.chatOptions[0]
  await page.matchModel(ark.providerEndpointId)
  assert.equal(page.override, true)
  page.proceed()
  assert.equal(ready.at(-1).endpointId, ark.id)
  assert.equal(ready.at(-1).upstreamModel, ark.providerEndpointId)
  assert.equal(session.demo.catalogRevision, revision)
  assert.equal(globalThis.fetch.mock.callCount(), 0)
})

test('首次保存遇到并发写入、旧服务缺版本、现有环境变量时绝不轮换', async () => {
  const { page, ready } = await wizard(target)
  await page.initialize()
  const input = inputKey(page)
  await api.saveCatalog('providers', providerId, { apiKeyEnv: 'UPSTREAM_KEY' })
  await page.saveKey()
  assert.equal(input.value, '')
  assert.equal(page.failure, 'changed')
  assert.equal(page.needsKey, false)
  assert.deepEqual(ready, [])
  assert.equal(session.demo.providers[0].apiKeyEnv, 'UPSTREAM_KEY')
  await assert.rejects(api.saveCatalog('providers', providerId, { managedApiKey: key }, { onlyIfUnconfigured: true }), { status: 409 })
  session.demo = fixture()
  delete session.demo.catalogRevision
  await page.selectProvider(providerId)
  inputKey(page)
  await page.saveKey()
  assert.equal(page.maySave, false)
  assert.equal(session.demo.providers[0].credentialMode, 'none')
  page.changeProvider()
  assert.equal(page.keyFilled, false)
})

test('型号 ID、编码与上游标识冲突时手选，多个接入点和别名也不能自动选，协议路由按真实顺序', async () => {
  const other = 'different'
  const demo = session.demo
  Object.assign(demo.providers[0], credential)
  demo.models.push({ id: other, modelCode: modelId, category: 'chat' })
  demo.endpoints.push({ ...route, id: 'second' }, { ...route, id: 'third', providerId: 'another' })
  demo.publications.push({
    ...publication, publicModel: 'group/alias', endpoints: [{ endpointId: route.id }, { endpointId: 'third' }, { endpointId: 'second' }],
    apiEndpoints: { [protocol]: ['third', route.id] },
  })
  const { page, ready } = await wizard()
  await page.selectProvider(providerId)
  await page.matchModel(modelId)
  assert.deepEqual(page.candidates, [modelId, other])
  assert.equal(page.model, null)
  await page.matchModel(modelId, modelId)
  assert.equal(page.selected, undefined)
  assert.equal(page.mayImport, false)
  page.chooseRoute(route.id)
  assert.equal(page.publicModel, '')
  assert.deepEqual(page.routes[1].order, ['third', route.id])
  page.proceed()
  assert.equal(ready.length, 0)
  page.publicName = 'group/alias'
  page.proceed()
  assert.equal(ready[0].publicModel, 'group/alias')
  page.newEndpoint()
  page.toggleProtocol('openai-responses')
  page.toggleProtocol(protocol)
  assert.deepEqual(page.protocols, ['openai-responses'])
  assert.equal(page.selected, undefined)
  assert.equal(page.publicModel, '')
  assert.equal(page.mayImport, true)
})

async function newLine() {
  const state = session.demo
  Object.assign(state.providers[0], credential)
  state.endpoints = []
  state.publications = []
  const result = await wizard({ teamId: target.teamId })
  await result.page.selectProvider(providerId)
  await result.page.matchModel(modelId)
  return result
}

test('新线路独立预检、提交，预检后并发变化拒绝写入，保持原有调用名与顺序', async () => {
  const { page, ready, busyAtHandoff } = await newLine()
  await page.submit(false)
  assert.equal(session.demo.catalogRevision, 8)
  await page.submit(true)
  assert.ok(page.preview)
  assert.equal(session.demo.endpoints.length, 0)
  session.demo.catalogRevision++
  await page.submit(false)
  assert.equal(page.failure, 'changed')
  assert.equal(ready.length, 0)
  assert.equal(session.demo.endpoints.length, 0)
  await page.refresh()
  await page.submit(true)
  await page.submit(false)
  assert.equal(session.demo.endpoints.length, 1)
  assert.deepEqual(session.demo.endpoints[0].protocols, [protocol])
  assert.equal(session.demo.endpoints[0].credentialMode, 'inherit')
  assert.equal(session.demo.endpoints[0].protocolConversions, undefined)
  assert.deepEqual(session.demo.publications, [])
  assert.deepEqual(ready, [{ ...delivery, reused: false, endpointId: providerId + '-' + modelId, publicModel: '' }])
  assert.deepEqual(busyAtHandoff, [false])
})

test('点击下一步在校验通过后直接创建线路并进入交付步骤，校验失败时原地报错不推进', async t => {
  const { page: okPage, ready: okReady } = await newLine()
  await okPage.createAndContinue()
  assert.equal(session.demo.endpoints.length, 1)
  assert.equal(okReady.length, 1)
  assert.equal(okReady[0].endpointId, providerId + '-' + modelId)

  const { page: failPage, ready: failReady } = await newLine()
  t.mock.method(api, 'importChannels', async () => ({
    dryRun: true, applied: false, items: [{ index: 0, kind: 'endpoint', id: providerId + '-' + modelId, valid: false, error: 'protocol mismatch' }],
  }))
  await failPage.createAndContinue()
  assert.equal(failPage.failure, 'rejected')
  assert.equal(failPage.detail, 'protocol mismatch')
  assert.equal(failReady.length, 0)
  assert.equal(session.demo.endpoints.length, 0)
})

test('输入新供应商密钥后可直接点击发现模型，自动保存凭据并拉取模型清单', async t => {
  const { page, ready } = await wizard()
  await page.selectProvider(providerId)
  assert.equal(page.needsKey, true)
  t.mock.method(api, 'discoverProviderModels', async id => ({
    providerId: id, ok: true, httpStatus: 200, models: [{ id: 'deepseek-chat' }, { id: 'deepseek-reasoner' }],
  }))
  inputKey(page)
  await page.discoverWithKey()
  assert.equal(page.needsKey, false)
  assert.equal(session.demo.providers[0].credentialMode, 'managed')
  assert.deepEqual(page.discovered, ['deepseek-chat', 'deepseek-reasoner'])
  assert.equal(ready.length, 0)
})

test('预检缺条目或正式导入响应丢失时不报成功，查原 ID 并由用户明确继续', async t => {
  const { page, ready } = await newLine()
  const apply = api.importChannels
  const requests = []
  let malformed = true
  t.mock.method(api, 'importChannels', async body => {
    requests.push(body)
    if (malformed) return { dryRun: true, applied: false, items: [] }
    const result = await apply(body)
    if (!body.dryRun) throw new Error('response lost')
    return result
  })
  await page.submit(true)
  assert.equal(page.preview, null)
  assert.equal(page.failure, 'precheck')
  malformed = false
  await page.submit(true)
  await page.submit(false)
  assert.deepEqual(requests.map(row => row.dryRun), [true, true, false])
  assert.equal(page.notice, 'found')
  assert.equal(ready.length, 0)
  page.proceed()
  assert.equal(ready[0].endpointId, requests.at(-1).items[0].id)
  assert.equal(session.demo.endpoints.length, 1)
})

test('发现失败后保留草稿并可改为手填、关联新建，切语言及晚到的上游响应不清空选择', async t => {
  const { page } = await newLine()
  let resolve
  t.mock.method(api, 'discoverProviderModels', async id => {
    if (resolve === null) return new Promise(done => { resolve = done })
    return { providerId: id, ok: false, httpStatus: 502, message: key }
  })
  await page.discover()
  assert.equal(page.failure, 'discovery')
  assert.ok(page.errorText.includes('手填'))
  language.setLocale('en')
  assert.ok(page.errorText.includes('manually'))
  assert.ok(!page.detail.includes(key))
  assert.equal(page.upstream, modelId)
  await page.matchModel('new-upstream')
  assert.equal(page.model, null)
  let created
  page.editor = { openCreate(kind, nested, accept) { created = accept } }
  page.createChoice('models')
  assert.equal(page.upstream, 'new-upstream')
  const custom = { id: 'my-model', modelCode: 'my-code', category: 'chat' }
  await api.saveCatalog('models', custom.id, custom, { createOnly: true })
  await created(custom)
  assert.equal(page.model.id, custom.id)
  assert.equal(page.upstream, 'new-upstream')
  assert.equal(page.provider.catalogRevision, 9)
  resolve = null
  const previous = page.discover()
  await page.changeProvider()
  resolve({ providerId, ok: true, models: [{ id: 'late' }] })
  await previous
  assert.equal(page.discovered, null)
  assert.equal(page.provider, null)
  assert.equal(page.errorText, undefined)
})

test('两种语言均显示新建、预置复用及继承范围，审计员不能保存或发现', async () => {
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const { html } = await wizard()
    assert.ok(html.includes(locale === 'en' ? 'Add provider' : '新增供应商'))
    const data = fixture()
    const view = await wizard(target, {
      provider: { ...data.providers[0], catalogRevision: 8 }, endpoints: data.endpoints, model: data.models[0],
      modelEndpoints: data.endpoints, publications: data.publications, endpointId: target.endpointId, upstream: modelId,
    })
    assert.ok(view.html.includes(locale === 'en' ? 'Reuse endpoint ds-flash' : '复用接入点 ds-flash'))
    assert.ok(view.html.includes(locale === 'en' ? 'Save credentials and continue' : '保存凭据并继续'))
    assert.ok(view.html.includes(locale === 'en' ? 'inherit provider credentials' : '继承凭据的接入点'))
  }
  session.mode = 'live'
  session.permissions = ['audit']
  const { html, page } = await wizard(target)
  assert.ok(!html.includes('Add provider'))
  await page.initialize()
  await page.discover()
  await page.saveKey()
  assert.equal(globalThis.fetch.mock.callCount(), 0)
})

test('分页完整读取候选，残缺页不当成没有匹配，过期查询不继续取页', async () => {
  const first = Array.from({ length: 200 }, (_, index) => ({ id: String(index) }))
  const last = { id: 'last' }
  const data = { listCatalog: async (_, { page }) => ({ items: page === 1 ? first : [last], total: 201 }) }
  assert.deepEqual((await searchCatalog(data, 'endpoints', providerId, () => true)).at(-1), last)
  await assert.rejects(searchCatalog({ listCatalog: async () => ({ items: [], total: 2 }) }, 'endpoints', providerId, () => true))
  let current = true
  const stale = { listCatalog: async () => { current = false; return { items: first, total: 201 } } }
  assert.deepEqual(await searchCatalog(stale, 'endpoints', providerId, () => current), [])
})

test('仅主动发现才读取供应商模型，旧查询不能覆盖后选的供应商，已占用 ID 不发起导入', async t => {
  Object.assign(session.demo.providers[0], credential)
  session.demo.providers.push({ id: 'another', ...credential })
  session.demo.discoveredModels = { [providerId]: [{ id: modelId }] }
  const discover = t.mock.method(api, 'discoverProviderModels')
  const submit = t.mock.method(api, 'importChannels')
  const detail = api.catalogDetail
  let release
  t.mock.method(api, 'catalogDetail', async (kind, id) => {
    if (id === 'another') await new Promise(done => { release = done })
    return detail(kind, id)
  })
  const { page } = await wizard()
  const old = page.selectProvider('another')
  await page.selectProvider(providerId)
  release()
  await old
  assert.equal(page.provider.id, providerId)
  assert.equal(discover.mock.callCount(), 0)
  await page.selectProvider(providerId, {}, true)
  assert.deepEqual(page.discovered, [modelId])
  assert.equal(discover.mock.callCount(), 1)
  await page.matchModel(modelId)
  page.newEndpoint()
  page.toggleProtocol('anthropic-messages')
  page.toggleProtocol(protocol)
  assert.deepEqual(page.protocols, ['anthropic-messages'])
  page.newId = route.id
  assert.equal(page.idInUse, true)
  await page.submit(true)
  assert.equal(submit.mock.callCount(), 0)
})

test('实机渠道导入只传本次已预检的字段与版本，旧入口和发布 API 各自保持请求格式', async () => {
  session.mode = 'live'
  const calls = []
  globalThis.fetch.mock.mockImplementation(async (url, init) => {
    calls.push([url, init.method, JSON.parse(init.body)])
    return Response.json({ code: 200, message: '', data: {} })
  })
  const items = [{ kind: 'endpoint', id: route.id, config: { providerId, modelId, upstreamModel: modelId, protocols: [protocol] } }]
  await api.importChannels({ dryRun: true, items })
  await api.importChannels({ dryRun: false, items, expectedRevision: 42 })
  await api.saveCatalog('publications', 'group/alias', publication, { expectedRevision: 43 })
  assert.deepEqual(calls, [
    ['/admin/v1/api/catalog/channel-import', 'POST', { dryRun: true, items }],
    ['/admin/v1/api/catalog/channel-import', 'POST', { dryRun: false, items, expectedRevision: 42 }],
    ['/admin/v1/api/catalog/publications/group/alias?expectedRevision=43', 'PUT', publication],
  ])
})

test('凭据保存断连且首次回查失败时锁住重提，查询原 ID 后继续核对，不推断成功', async t => {
  const { page, ready } = await wizard(target)
  await page.initialize()
  const input = inputKey(page)
  const save = t.mock.method(api, 'saveCatalog', async () => {
    Object.assign(session.demo.providers[0], credential)
    throw new Error(key)
  })
  const read = t.mock.method(api, 'catalogDetail', async () => { throw new Error('offline') })
  await page.saveKey()
  assert.equal(input.value, '')
  assert.equal(page.failure, 'unknown')
  assert.deepEqual(page.pending, { providerId, expectedRevision: 8 })
  assert.ok(!JSON.stringify([page.pending, page.detail, page.errorText, writes]).includes(key))
  await page.saveKey()
  assert.equal(save.mock.callCount(), 1)
  read.mock.restore()
  await page.run('verify', page.reconcile, true)
  assert.equal(page.failure, 'keyUnknown')
  assert.equal(page.pending, null)
  assert.equal(ready.length, 0)
  page.proceed()
  assert.deepEqual(ready, [delivery])
})

test('同上游 ID 只显示一次，多线路需显式选择，发现失败不抹去上次清单', async t => {
  const state = session.demo
  Object.assign(state.providers[0], credential)
  state.models[0].modelCode = 'actual-model'
  state.endpoints[0].upstreamModel = ''
  state.endpoints.push({ ...route, id: 'backup', upstreamModel: 'actual-model' })
  const { page } = await wizard()
  const discovery = t.mock.method(api, 'discoverProviderModels', async () => ({
    providerId, ok: true, models: ['actual-model', 'extra', 'extra', '', 'sk-' + 'x'.repeat(48)].map(id => ({ id })),
  }))
  await page.selectProvider(providerId)
  await page.discover()
  assert.deepEqual(page.choices.map(row => [row.id, row.lines.map(line => line.id)]), [
    ['actual-model', [route.id, 'backup']], ['extra', []],
  ])
  assert.equal(state.endpoints[0].upstreamModel, '')
  await page.pickUpstream(page.choices[0])
  assert.equal(page.selected, undefined)
  assert.equal(page.mayImport, false)
  page.selectRoute('backup')
  assert.equal(page.selected.id, 'backup')
  discovery.mock.mockImplementation(async () => ({ providerId, ok: false }))
  const check = page.discover()
  assert.equal(page.choices.length, 2)
  await check
  assert.equal(page.failure, 'discovery')
  assert.equal(page.choices.length, 2)
  assert.equal(page.selected.id, 'backup')
  page.typeUpstream('deployment-alias')
  assert.equal(page.model.id, modelId)
  assert.equal(page.selected, undefined)
  assert.equal(page.mayImport, true)
})

test('改选非对话型号不能继续提交旧关联，供应商地址变更不沿用输入中的 Key', async () => {
  const { page, ready } = await wizard(target)
  session.demo.models.push({ id: 'not-chat', category: 'video' })
  await page.initialize()
  await page.matchModel(modelId, 'not-chat')
  assert.equal(page.failure, 'chat')
  assert.equal(page.selected, undefined)
  assert.equal(page.model, null)
  assert.equal(page.mayImport, false)
  await page.matchModel(modelId, modelId)
  const input = inputKey(page)
  session.demo.providers[0].baseUrl = 'https://changed.example.invalid/v1'
  await page.refresh()
  assert.equal(page.provider.baseUrl, session.demo.providers[0].baseUrl)
  assert.equal(page.maySave, false)
  assert.equal(input.value, '')
  await page.saveKey()
  assert.equal(session.demo.providers[0].credentialMode, 'none')
  assert.equal(ready.length, 0)
})

test('手选底层型号后手填推理接入点只解除复用，清除型号后恢复自动匹配，草稿离开须确认', async () => {
  Object.assign(session.demo.providers[0], credential)
  const { page } = await wizard()
  await page.selectProvider(providerId)
  await page.pickUpstream(page.choices[0])
  assert.equal(page.selected.id, route.id)
  page.typeUpstream('')
  assert.equal(page.mayImport, false)
  page.typeUpstream('ep-deployment')
  assert.equal(page.selected, undefined)
  assert.equal(page.model.id, modelId)
  assert.equal(page.newId, 'deepseek-official-ep-deployment')
  assert.equal(page.mayImport, true)
  page.toggleProtocol('openai-responses')
  page.newId = 'my-route'
  const refresh = page.refresh()
  assert.equal(page.model.id, modelId)
  await refresh
  assert.deepEqual(page.protocols, [protocol, 'openai-responses'])
  assert.equal(page.newId, 'my-route')
  page.leave('providers')
  assert.equal(page.leaving, 'providers')
  assert.equal(page.provider.id, providerId)
  page.cancel()
  assert.equal(page.newId, 'my-route')
  page.clearModel()
  assert.equal(page.model, null)
  await page.matchModel(modelId)
  assert.equal(page.pinned, false)
  await page.matchModel('not-a-model')
  assert.equal(page.model, null)
  page.leave('providers')
  page.discard()
  assert.equal(page.provider, null)
  assert.equal(page.newId, '')
})

test('已接入的全部原生协议只回显，按真实别名和分协议顺序交给交付页，不改任何配置', async () => {
  const state = session.demo
  Object.assign(state.providers[0], credential)
  const apis = [protocol, 'openai-responses', 'anthropic-messages']
  state.endpoints[0].protocols = [...apis].reverse()
  state.endpoints.push({ ...route, id: 'other', providerId: 'another', protocols: apis })
  state.publications[0].endpoints.push({ endpointId: 'other' })
  state.publications[0].apiEndpoints = {
    [protocol]: ['other'], 'openai-responses': ['other', route.id], 'anthropic-messages': [route.id, 'other'],
  }
  const { page, ready } = await wizard(target)
  await page.initialize()
  assert.equal(page.publicModel, modelId)
  assert.deepEqual(page.aliases, [modelId])
  assert.deepEqual(page.routes.map(row => row.order), [['other'], ['other', route.id], [route.id, 'other']])
  page.toggleProtocol(protocol)
  assert.deepEqual(page.protocols, apis)
  page.proceed()
  assert.deepEqual(ready, [{ ...delivery, protocols: apis, protocol: 'openai-responses' }])
  assert.deepEqual(state.endpoints[0].protocols, [...apis].reverse())
  assert.equal(state.catalogRevision, 8)
})

test('新建线路允许范围内多选，空选不提交，预检后锁定协议，断连回查逐项比对不依赖顺序', async () => {
  const { page, ready } = await newLine()
  page.toggleProtocol(protocol)
  assert.deepEqual(page.protocols, [])
  await page.submit(true)
  assert.equal(page.preview, null)
  page.toggleProtocol('google-gemini')
  assert.deepEqual(page.protocols, [])
  page.toggleProtocol('anthropic-messages')
  page.toggleProtocol(protocol)
  await page.submit(true)
  const { item } = page.preview
  assert.deepEqual(item.config.protocols, [protocol, 'anthropic-messages'])
  page.toggleProtocol('openai-responses')
  await page.submit(false)
  const [created] = session.demo.endpoints
  assert.deepEqual(created.protocols, [protocol, 'anthropic-messages'])
  assert.deepEqual(ready[0].protocols, created.protocols)
  assert.equal(ready[0].protocol, protocol)
  assert.equal(matchesImport({ ...created, protocols: ['anthropic-messages', protocol] }, item), true)
  for (const protocols of [[protocol], [protocol, protocol], ['openai-responses', protocol]]) {
    assert.equal(matchesImport({ ...created, protocols }, item), false)
  }
})

test('原生协议建议遵循内置供应商适配和同型号已验证线路，不把无关供应商的声明套用给新线路', () => {
  const model = { id: modelId, vendorId: 'deepseek' }
  const defaults = [protocol, 'openai-responses', 'anthropic-messages']
  assert.deepEqual(suggestedProtocols(providerId, model, []), defaults)
  assert.deepEqual(suggestedProtocols(providerId, model, [{ ...route, validationStatus: 'passed' }]), [protocol])
  assert.deepEqual(suggestedProtocols('custom', model, [{ ...route, protocols: defaults, validationStatus: 'passed' }]), [protocol])
  assert.deepEqual(chatProtocols('amazon-bedrock'), [protocol])
  assert.deepEqual(chatProtocols('bailian.cn-beijing'), defaults)
  assert.deepEqual(chatProtocols('google-vertex'), ['google-gemini', 'anthropic-messages'])
  assert.deepEqual(suggestedProtocols('google-vertex', { id: 'gemini-example' }, []), ['google-gemini'])
  assert.deepEqual(suggestedProtocols('google-vertex', { id: 'claude-example' }, []), ['anthropic-messages'])
})

test('中英界面不常驻重新检查，管理入口新标签保留草稿，复用详情和新发现徽标均可读', async () => {
  const state = session.demo
  Object.assign(state.providers[0], credential)
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const { html } = await wizard(target, {
      provider: { ...state.providers[0], catalogRevision: 8 }, endpoints: state.endpoints,
      model: state.models[0], modelEndpoints: state.endpoints, publications: state.publications,
      endpointId: route.id, upstream: modelId, discovered: [modelId, 'extra', 'extra'],
    })
    const clean = html.replaceAll('<!--[-->', '').replaceAll('<!--]-->', '')
    assert.equal(clean.split('>NEW</span>').length - 1, 1)
    assert.equal(html.split('target="_blank" rel="opener"').length - 1, 2)
    assert.ok(html.includes('#/catalog?model=deepseek-official&amp;tab=providers'))
    assert.ok(html.includes('#/catalog?endpointId=ds-flash&amp;tab=endpoints'))
    assert.ok(!html.includes(locale === 'en' ? 'Check again' : '重新检查'))
    assert.ok(html.includes(locale === 'en' ? 'Endpoint details' : '接入点详情'))
    assert.ok(html.includes(locale === 'en' ? '(current)' : '(当前)'))
    assert.ok(!html.includes('credentialMask') && !html.includes('****'))
  }
})

test('新建通用供应商默认托管，编辑只保留原凭据，地址示例不写入实际表单', async () => {
  const editor = (await vite.ssrLoadModule('/src/components/catalog/CatalogEditor.vue')).default
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    let page
    const app = createSSRApp({
      ...editor,
      async setup(input, ctx) {
        const bindings = editor.setup(input, ctx)
        page = proxyRefs(bindings)
        await page.openCreate('providers')
        assert.equal(page.dirty, false)
        page.provForm.managedApiKey = key
        page.closeEditor()
        assert.equal(page.departure, 'discard')
        page.closeEditor()
        assert.equal(page.departure, '')
        assert.equal(page.provForm.managedApiKey, key)
        page.closeEditor(true)
        assert.equal(page.provForm.managedApiKey, '')
        await page.openCreate('providers')
        return bindings
      },
    }, { data: {}, loadAll: () => true, returnLabel: 'Connect' })
    const html = await renderToString(app)
    const example = locale === 'en' ? 'e.g. ' : '如：'
    assert.ok(html.includes(`placeholder="${example}https://api.deepseek.com/v1"`))
    assert.ok(html.includes('/chat/completions') && html.includes('/models'))
    assert.ok(html.includes('for="provider-managed-key"'))
    assert.ok(html.includes(locale === 'en' ? 'Provider description' : '供应商简介'))
    assert.equal(page.provForm.credAction, 'managed')
    assert.equal(page.provForm.baseUrl, '')
    await page.openEdit('providers', { id: providerId, ...credential })
    assert.equal(page.provForm.credAction, 'keep')
    assert.equal(page.provForm.managedApiKey, '')
  }
})

test('接入点管理出站策略只打开固定站内地址，不携带草稿或凭据，只读角色没有入口', async t => {
  const editor = (await vite.ssrLoadModule('/src/components/catalog/CatalogEditor.vue')).default
  session.mode = 'live'
  t.mock.method(api, 'listCatalog', async kind => fixture()[kind])
  for (const role of ['catalog', 'audit']) {
    session.permissions = [role]
    let page
    const app = createSSRApp({
      ...editor,
      async setup(input, ctx) {
        const bindings = editor.setup(input, ctx)
        page = proxyRefs(bindings)
        await bindings.openEdit('endpoints', route)
        return bindings
      },
    }, { data: {}, loadAll: () => true })
    const html = await renderToString(app)
    assert.equal(page.epForm.id, 'ds-flash')
    assert.equal(html.includes('href="#/outbound" target="_blank" rel="opener"'), role === 'catalog')
  }
})
