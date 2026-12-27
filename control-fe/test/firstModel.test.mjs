import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { createCatalogApi } from '../src/api/catalog.js'
import { createControlDemoState } from '../src/api/demoData.js'
import { credentialState, prepareTrial, validProviderAddress } from '../src/components/catalog/firstModel.js'

let vite, component, api, session, language
const key = '<sample-key>'
const provider = { id: 'kimi-official', name: 'Kimi', credentialMode: 'none' }
const line = { id: 'native', providerId: provider.id, modelId: 'chat', upstreamModel: 'chat', enabled: true,
  credentialMode: 'inherit', protocols: ['openai-chat'], approvedProtocols: ['openai-chat'], validationStatus: 'passed' }

before(async () => {
  globalThis.localStorage = globalThis.sessionStorage = { getItem: () => null, setItem: () => {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()],
    resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] }, define: { __DEMO_BUILD__: true },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  const client = await vite.ssrLoadModule('/src/api/client.js')
  api = client.controlApi
  session = client.adminSession
  language = await vite.ssrLoadModule('/src/i18n/index.js')
  component = (await vite.ssrLoadModule('/src/components/FirstModel.vue')).default
})
after(async () => vite?.close())
beforeEach(t => {
  const demo = { providers: [{ ...provider }], endpoints: [{ ...line }], vendors: [], pricing: { endpoints: [] },
    models: [{ id: 'chat', category: 'chat', modelCode: 'chat' }], publications: [], catalogRevision: 4 }
  Object.assign(session, { mode: 'demo', signedIn: true, userId: 'operator', demo })
  language.setLocale('zh-CN')
  t.mock.method(globalThis, 'fetch', async () => { throw new Error('unexpected request') })
})

async function view(state = {}) {
  const events = []
  const busy = []
  let page
  const app = createSSRApp({
    ...component,
    setup(input, ctx) {
      const bindings = component.setup(input, ctx)
      page = proxyRefs(bindings)
      // Synchronous input watchers are disposed when server rendering ends.
      if (typeof state === 'function') state(page)
      else Object.assign(page, state)
      return bindings
    },
  }, { onSuccess: result => events.push(result), onBusy: value => busy.push(value) })
  const html = await renderToString(app)
  return { page, events, busy, html }
}

test('实机探测不传选择器，试用只传已核对的线路和版本', async () => {
  const calls = []
  const live = createCatalogApi({ adminSession: { mode: 'live' }, liveRequest: (...args) => calls.push(args) })
  await live.presetCredentials()
  await live.discoverProviderModels('custom')
  await live.discoverProviderModels('custom', '9007199254740993')
  await live.syncTrialEndpoint('route', '9007199254740992')
  await live.trialEndpoint('route', '9007199254740993')
  assert.deepEqual(calls, [
    ['/diagnostics/providers/preset-credentials', { scope: 'catalog' }],
    ['/diagnostics/providers/custom/discover-models', { scope: 'catalog', method: 'POST' }],
    ['/diagnostics/providers/custom/discover-models?expectedRevision=9007199254740993', { scope: 'catalog', method: 'POST' }],
    ['/diagnostics/endpoints/route/trial-sync', { scope: 'catalog', method: 'POST', body: { expectedRevision: '9007199254740992' } }],
    ['/diagnostics/endpoints/route/trial', { scope: 'catalog', method: 'POST', body: { expectedRevision: '9007199254740993' } }],
  ])
  assert.equal(credentialState(provider, null), 'unknown')
  assert.equal(credentialState({ ...provider, credentialMode: 'managed' }, null), 'configured')
  assert.equal(validProviderAddress('https://example.invalid/v1'), true)
  assert.equal(validProviderAddress('https://example.invalid/v1?key=redacted'), false)
  assert.equal(validProviderAddress('https://name@example.invalid/v1'), false)
})

test('跳过试用只带入安全选择，已校验的唯一线路可复用，权限失效后不继续', async t => {
  const trial = t.mock.method(api, 'trialEndpoint', assert.fail)
  const { page, events } = await view()
  await page.refresh()
  page.upstream = 'chat'
  assert.deepEqual(page.selectedTarget(), { providerId: provider.id, upstreamModel: 'chat', modelId: 'chat',
    endpointId: line.id, protocol: 'openai-chat' })
  page.upstream = ' vendor/chat '
  assert.deepEqual(page.selectedTarget(), { providerId: provider.id, upstreamModel: 'vendor/chat' })
  for (const unsafe of ['sk-placeholder', 'https://example.invalid', 'chat?key=value', 'Bearer placeholder']) {
    page.upstream = unsafe
    assert.equal(page.selectedTarget(), null)
  }
  page.upstream = 'chat'
  session.signedIn = false
  assert.equal(page.selectedTarget(), null)
  assert.equal(trial.mock.callCount(), 0)
  assert.equal(session.demo.catalogRevision, 4)
  assert.deepEqual(events, [])
})

test('已配预置密钥时只读首屏，不拉清单、不创建、不推理，显式试用仅一次', async t => {
  const discovery = t.mock.method(api, 'discoverProviderModels')
  const trial = t.mock.method(api, 'trialEndpoint')
  const { page, events } = await view()
  await page.refresh()
  assert.equal(page.selected, provider.id)
  assert.equal(page.needsKey, false)
  assert.deepEqual(page.candidates.map(row => row.id), ['chat'])
  assert.equal(discovery.mock.callCount(), 0)
  assert.equal(trial.mock.callCount(), 0)
  assert.equal(session.demo.catalogRevision, 4)
  page.upstream = 'chat'
  await page.submit(false)
  assert.equal(page.failure, '')
  assert.equal(events[0].endpointId, 'native')
  assert.ok(events[0].reply)
  assert.equal(page.cost, '成本待补')
  assert.deepEqual(trial.mock.calls.map(call => call.arguments), [['native', 4]])
  assert.equal(session.demo.catalogRevision, 4)
  page.choose(0)
  assert.equal(page.result, null)
  assert.equal(events.at(-1), null)
})

test('自定义供应商拉清单失败可手填，保存一次密钥和未发布线路，不创建报价和授权', async t => {
  t.mock.method(api, 'discoverProviderModels', async providerId => ({ providerId, ok: false }))
  const trial = t.mock.method(api, 'trialEndpoint')
  const imports = t.mock.method(api, 'importChannels')
  const { page, events } = await view()
  page.choose(0)
  const input = { value: key }
  Object.assign(page, { name: 'Loopback', address: 'https://example.invalid/v1', keyEntered: true, secret: input })
  await page.submit(true)
  assert.equal(page.failure, '')
  assert.equal(input.value, '')
  assert.deepEqual(page.discovered, [])
  assert.equal(page.provider.credentialMode, 'managed')
  assert.equal(trial.mock.callCount(), 0)
  assert.equal(imports.mock.callCount(), 0)
  page.upstream = 'chat/example'
  language.setLocale('en')
  await page.submit(false)
  assert.equal(page.failure, '')
  assert.equal(events[0].upstreamModel, 'chat/example')
  assert.equal(events[0].providerId, page.provider.id)
  assert.equal(trial.mock.callCount(), 1)
  assert.equal(session.demo.endpoints.length, 2)
  assert.ok(!JSON.stringify(session.demo).includes(key))
  assert.deepEqual(imports.mock.calls.map(call => call.arguments[0].dryRun), [true, false])
  assert.equal(imports.mock.calls[0].arguments[0].expectedRevision, imports.mock.calls[1].arguments[0].expectedRevision)
  assert.deepEqual(session.demo.publications, [])
  assert.deepEqual(session.demo.pricing, { endpoints: [] })
})

test('更改自定义地址立即清空原密钥，重新输入前不能检查或试用', async t => {
  const save = t.mock.method(api, 'saveCatalog')
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const input = { value: key }
    const { page, html } = await view(form => {
      form.choose(0)
      Object.assign(form, { name: 'Custom', address: 'https://example.invalid/v1', upstream: 'chat', secret: input, keyEntered: true })
      form.address = 'https://another.invalid/v1'
    })
    assert.equal(input.value, '')
    assert.equal(page.ready, false)
    assert.ok(html.includes(locale === 'en' ? 'previous key was cleared' : '原密钥已清空'))
    await page.submit(true)
    await page.submit(false)
  }
  assert.equal(save.mock.callCount(), 0)
})

test('名称、地址路径或型号夹带同一完整密钥，不能作为普通配置或查询发送', async t => {
  const save = t.mock.method(api, 'saveCatalog')
  const list = t.mock.method(api, 'listCatalog')
  for (const field of ['name', 'address', 'upstream']) {
    const { page } = await view({ selected: 0, name: 'Custom', address: 'https://example.invalid/v1', upstream: 'chat' })
    page[field] += '/' + key + '/suffix'
    Object.assign(page, { secret: { value: key }, keyEntered: true })
    await page.submit(false)
    assert.ok(page.failure.includes('API Key'))
  }
  assert.equal(save.mock.callCount(), 0)
  assert.equal(list.mock.callCount(), 0)
})

test('新增供应商断连后先刷新、原事务迟到，手工重试仍按同一编号仅创建一次', async t => {
  const create = api.saveCatalog
  const writes = t.mock.method(api, 'saveCatalog')
  writes.mock.mockImplementationOnce(async () => { throw new Error('interrupted') })
  const { page } = await view({ selected: 0, name: 'Custom', address: 'https://example.invalid/v1' })
  Object.assign(page, { secret: { value: key }, keyEntered: true })
  await page.submit(true)
  const first = writes.mock.calls[0].arguments
  assert.equal(page.pendingProvider, first[1])
  await page.refresh()
  assert.equal(page.custom, true)
  await create(...first)
  Object.assign(page, { secret: { value: key }, keyEntered: true })
  await page.submit(true)
  assert.equal(writes.mock.callCount(), 2)
  assert.deepEqual(writes.mock.calls[1].arguments, first)
  assert.equal(first[3].createOnly, true)
  await page.refresh()
  assert.equal(page.provider.id, first[1])
  assert.equal(session.demo.providers.filter(p => p.name === 'Custom').length, 1)
})

test('归一化同名的型号与线路分配不同编号，原型号和线路保持不变', async t => {
  const writes = t.mock.method(api, 'saveCatalog')
  const { page, events } = await view()
  await page.refresh()
  for (const upstream of ['vendor/foo', 'vendor-foo']) {
    page.upstream = upstream
    await page.submit(false)
    assert.equal(page.failure, '')
    assert.equal(events.at(-1).upstreamModel, upstream)
  }
  const rows = session.demo.endpoints.filter(ep => ep.upstreamModel.startsWith('vendor'))
  assert.equal(rows.length, 2)
  assert.notEqual(rows[0].id, rows[1].id)
  assert.notEqual(rows[0].modelId, rows[1].modelId)
  for (const row of rows) assert.equal(session.demo.models.find(m => m.id === row.modelId).modelCode, row.upstreamModel)
  assert.ok(writes.mock.calls.every(call => call.arguments[3].createOnly))
})

test('线路已提交但响应丢失，不按后缀重复导入同一型号，刷新后可试用', async t => {
  const apply = api.importChannels
  const imports = t.mock.method(api, 'importChannels', async input => {
    const result = await apply(input)
    if (!input.dryRun) throw new Error('interrupted')
    return result
  })
  const trial = t.mock.method(api, 'trialEndpoint')
  const { page } = await view()
  await page.refresh()
  page.upstream = 'vendor/foo'
  await page.submit(false)
  await page.submit(false)
  assert.ok(page.failure.includes('刷新'))
  assert.equal(imports.mock.callCount(), 2)
  assert.equal(trial.mock.callCount(), 0)
  await page.refresh()
  await page.submit(false)
  assert.equal(trial.mock.callCount(), 1)
  assert.equal(session.demo.endpoints.filter(ep => ep.upstreamModel === 'vendor/foo').length, 1)
})

test('演示首页优先使用已配 Kimi，空预置 OpenRouter 支持只填写密钥', async () => {
  session.demo = createControlDemoState()
  const { page, events } = await view()
  await page.refresh()
  assert.equal(page.selected, 'kimi-official')
  page.upstream = page.candidates[0].id
  await page.submit(false)
  assert.equal(page.failure, '')
  assert.equal(events[0].providerId, 'kimi-official')
  await page.choose('openrouter')
  assert.equal(page.needsKey, true)
  Object.assign(page, { secret: { value: key }, keyEntered: true })
  await page.submit(true)
  assert.equal(page.failure, '')
  assert.ok(page.candidates.length)
  page.upstream = page.candidates[0].id
  await page.submit(false)
  assert.equal(page.failure, '')
  assert.equal(events.at(-1).providerId, 'openrouter')
  assert.equal(page.cost, '成本待补')
})

test('演示百炼的已配置提示、可重复使用的线路与可选短对话一致', async () => {
  session.demo = createControlDemoState()
  const { page, events } = await view()
  await page.refresh()
  await page.selectCard('bailian-beijing')
  assert.equal(page.needsKey, false)
  assert.equal(session.demo.trials?.length || 0, 0)
  page.upstream = 'qwen4-max'
  await page.submit(false)
  assert.equal(page.failure, '')
  assert.equal(events.at(-1).endpointId, 'bl-qwen4-max')
  assert.equal(session.demo.trials.length, 1)
})

test('预置密钥未配置时只为本供应商首设密钥，切换目标清空敏感输入', async t => {
  const other = { id: 'volcengine-ark-beijing', name: 'Ark', credentialMode: 'none' }
  session.demo.providers.push(other)
  const save = t.mock.method(api, 'saveCatalog')
  const { page } = await view()
  await page.refresh()
  await page.choose(other.id)
  assert.equal(page.needsKey, true)
  const input = { value: key }
  Object.assign(page, { secret: input, keyEntered: true, upstream: 'chat' })
  await page.choose(provider.id)
  assert.equal(input.value, '')
  assert.equal(page.upstream, '')
  assert.equal(save.mock.callCount(), 0)
  await page.choose(other.id)
  input.value = key
  page.keyEntered = true
  await page.submit(true)
  assert.equal(page.failure, '')
  assert.deepEqual(save.mock.calls.map(call => call.arguments), [
    ['providers', other.id, { managedApiKey: key }, { onlyIfUnconfigured: true, expectedRevision: 4 }],
  ])
  assert.equal(page.provider.credentialMode, 'managed')
  assert.equal(input.value, '')
  assert.equal(session.demo.providers[0].credentialMode, 'none')
})

test('探测不可达或保存冲突时不误覆盖，刷新后按实际配置继续', async t => {
  const flags = t.mock.method(api, 'presetCredentials', async () => { throw new Error('unavailable') })
  const save = t.mock.method(api, 'saveCatalog')
  const trial = t.mock.method(api, 'trialEndpoint')
  const { page } = await view()
  await page.refresh()
  assert.equal(page.selected, '')
  await page.choose(provider.id)
  page.upstream = 'chat'
  await page.submit(false)
  assert.equal(page.credential, 'unknown')
  assert.equal(save.mock.callCount(), 0)
  flags.mock.mockImplementation(async () => ({ [provider.id]: { configured: false } }))
  await page.refresh()
  Object.assign(page, { secret: { value: key }, keyEntered: true })
  Object.assign(session.demo.providers[0], { credentialMode: 'managed', credentialMask: '****' })
  session.demo.catalogRevision++
  await page.submit(false)
  assert.equal(save.mock.callCount(), 1)
  assert.equal(trial.mock.callCount(), 0)
  assert.ok(page.failure.includes('刷新'))
  await page.refresh()
  assert.equal(page.upstream, 'chat')
  assert.equal(page.needsKey, false)
  assert.equal(page.ready, true)
  assert.equal(session.demo.providers[0].credentialMask, '****')
})

test('出厂地址已改不自动选择且禁止隐式密钥，管理员明确指定的凭据不冒充预置值', async t => {
  const discovery = t.mock.method(api, 'discoverProviderModels')
  const trial = t.mock.method(api, 'trialEndpoint')
  const supplier = session.demo.providers[0]
  supplier.baseUrl = 'https://example.invalid/alternate'
  const { page, busy } = await view()
  await page.refresh()
  assert.equal(page.selected, '')
  await page.choose(provider.id)
  assert.equal(page.credential, 'address')
  page.upstream = 'chat'
  await page.submit(true)
  await page.submit(false)
  assert.equal(discovery.mock.callCount(), 0)
  assert.equal(trial.mock.callCount(), 0)
  assert.deepEqual(busy, [])
  supplier.credentialMode = 'env'
  supplier.apiKeyEnv = 'EXPLICIT_KEY'
  await page.refresh()
  assert.equal(page.credential, 'reference')
  assert.equal(page.ready, true)
  supplier.credentialMode = 'managed'
  supplier.apiKeyEnv = ''
  await page.refresh()
  await page.submit(false)
  assert.equal(trial.mock.callCount(), 1)
  assert.deepEqual(busy, [true, false])
})

test('检查时目录已改变显示冲突，检查和推理只允许一次操作在途', async t => {
  const { page, busy } = await view()
  await page.refresh()
  assert.deepEqual(busy, [])
  session.demo.catalogRevision++
  await page.submit(true)
  assert.ok(page.failure.includes('刷新'))
  assert.equal(page.discovered, null)
  assert.deepEqual(busy, [true, false])
  await page.refresh()
  let resolve
  const checking = t.mock.method(api, 'discoverProviderModels', () => new Promise(done => { resolve = done }))
  const trial = t.mock.method(api, 'trialEndpoint')
  page.upstream = 'chat'
  const inFlight = page.submit(true)
  assert.equal(page.ready, false)
  await page.submit(true)
  await page.submit(false)
  page.choose(0)
  assert.equal(page.selected, provider.id)
  assert.equal(trial.mock.callCount(), 0)
  assert.equal(checking.mock.callCount(), 1)
  resolve({ ok: true, providerId: provider.id, models: [{ id: 'chat' }] })
  await inFlight
  const sending = page.submit(false)
  await page.submit(false)
  await sending
  assert.equal(trial.mock.callCount(), 1)
  assert.deepEqual(busy, [true, false, true, false, true, false])
})

test('首次点击同步待校验线路，重读批准版本后只试用一次，仍未批准则停止', async t => {
  const pending = session.demo.endpoints[0]
  pending.validationStatus = 'pending'
  pending.approvedProtocols = []
  const { page } = await view()
  await page.refresh()
  page.upstream = 'chat'
  const trial = t.mock.method(api, 'trialEndpoint')
  const sync = t.mock.method(api, 'syncTrialEndpoint', async () => true)
  await page.submit(false)
  assert.deepEqual(sync.mock.calls.map(call => call.arguments), [['native', 4]])
  assert.equal(trial.mock.callCount(), 0)
  assert.ok(page.failure.includes('校验'))
  sync.mock.mockImplementation(async () => {
    Object.assign(pending, { approvedProtocols: ['openai-chat'], validationStatus: 'passed' })
    session.demo.catalogRevision++
    return true
  })
  await page.submit(false)
  assert.equal(sync.mock.callCount(), 2)
  assert.deepEqual(trial.mock.calls.map(call => call.arguments), [['native', 5]])
  assert.equal(page.result.ok, true)
})

test('缺少批准、密钥覆盖或线路歧义时拒绝试用，空回复不能进入用途选择', async t => {
  const current = () => true
  const input = { provider, endpoints: [line, { ...line, id: 'another' }] }
  await assert.rejects(prepareTrial(api, input, 'chat', current))
  input.endpoints = [line]
  session.demo.endpoints[0].credentialMode = 'managed'
  await assert.rejects(prepareTrial(api, input, 'chat', current))
  session.demo.endpoints[0].credentialMode = 'inherit'
  session.demo.endpoints[0].approvedProtocols = []
  await assert.rejects(prepareTrial(api, input, 'chat', current))
  session.demo.endpoints[0].approvedProtocols = ['openai-chat']
  const { page, events } = await view()
  await page.refresh()
  page.upstream = 'chat'
  const trial = t.mock.method(api, 'trialEndpoint', async () => ({ ok: true, reply: '  ' }))
  await page.submit(false)
  assert.equal(trial.mock.callCount(), 1)
  assert.equal(events.length, 0)
  assert.ok(page.failure.includes('未收到有效回复'))
})

test('导入成功后读回中断，原位重试复用同一条线路，不重复创建或自动发送', async t => {
  const detail = api.catalogDetail
  const reads = t.mock.method(api, 'catalogDetail', async (kind, id) => {
    if (kind === 'endpoints') throw new Error('interrupted')
    return detail(kind, id)
  })
  const imports = t.mock.method(api, 'importChannels')
  const trial = t.mock.method(api, 'trialEndpoint')
  const { page, events } = await view()
  await page.refresh()
  page.upstream = 'another-model'
  await page.submit(false)
  assert.equal(events.length, 0)
  assert.equal(trial.mock.callCount(), 0)
  assert.equal(session.demo.endpoints.length, 2)
  reads.mock.restore()
  await page.submit(false)
  assert.equal(page.failure, '')
  assert.equal(events[0].endpointId, session.demo.endpoints.find(row => row.upstreamModel === 'another-model').id)
  assert.equal(imports.mock.callCount(), 2)
  assert.equal(trial.mock.callCount(), 1)
})

test('试用说明双语在气泡中展示输出与频率上限，未知用量不显示负 Token，且不显示吓人的成本待补警告', async () => {
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const { html } = await view({ activeStep: 2, selected: provider.id, providers: [provider],
      connection: { provider, endpoints: [line] }, presets: { [provider.id]: { configured: true } },
      result: { reply: '<sample>', usage: { promptTokens: -1, completionTokens: 0 }, costStatus: 'missing_price' } })
    assert.ok(html.includes(locale === 'en' ? 'Send another test message' : '再次发送测试消息'))
    assert.ok(html.includes(locale === 'en' ? '128 output tokens' : '最多输出 128 Token'))
    assert.ok(html.includes(locale === 'en' ? '3 per minute' : '每分钟最多 3 次'))
    assert.ok(html.includes('&lt;sample&gt;'))
    assert.ok(!html.includes(locale === 'en' ? '-1 input tokens' : '输入 -1'))
    assert.ok(!html.includes(locale === 'en' ? 'Awaiting price' : '成本待补'))
  }
})

test('配置页测试连接成功后展示遮罩密钥与已读取型号列表，并支持重新修改 API Key', async t => {
  session.demo = createControlDemoState()
  const save = t.mock.method(api, 'saveCatalog')
  const { page } = await view()
  await page.refresh()
  await page.selectCard('openrouter')
  assert.equal(page.activeStage, 'configure')
  const input = { value: 'sk-or-v1-firstkey12345678abcd' }
  Object.assign(page, { secret: input, keyEntered: true })
  await page.testConfigureConnection()
  assert.equal(page.failure, '')
  assert.equal(page.configureVerified, true)
  assert.ok(page.provider.credentialMask.endsWith('abcd'))
  assert.ok(page.credentialLine(page.provider).includes(page.provider.credentialMask))
  assert.ok(page.previewModels.length > 0)
  assert.equal(save.mock.calls[0].arguments[3].onlyIfUnconfigured, true)

  page.startEditKey()
  assert.equal(page.editingKey, true)
  assert.equal(page.needsKey, true)
  page.cancelEditKey()
  assert.equal(page.editingKey, false)
  assert.equal(page.configureVerified, true)

  page.startEditKey()
  input.value = 'sk-or-v1-secondkey98765432wxyz'
  page.keyEntered = true
  await page.testConfigureConnection()
  assert.equal(page.failure, '')
  assert.equal(page.editingKey, false)
  assert.equal(page.configureVerified, true)
  assert.ok(page.provider.credentialMask.endsWith('wxyz'))
  assert.equal(save.mock.calls[1].arguments[3].onlyIfUnconfigured, undefined)
})
