import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { createRenderer, proxyRefs, reactive, ssrContextKey } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { clientConfig, clientDestination } from '../src/utils/clientSetup.js'

const origin = 'https://portal.example.test'
const base = 'https://models.example.test/custom/'
const selection = { client: 'opencode', publicModel: 'team/alias', protocol: 'openai-chat' }
const model = { name: selection.publicModel, protocols: [selection.protocol] }
const record = { id: 'new-record', teamId: 'team', userId: 'owner', allowedModels: [model.name] }
const secret = 'sk-' + 'x'.repeat(43)
const settle = () => new Promise(resolve => setImmediate(resolve))
let vite, view, api, session, language

before(async () => {
  globalThis.localStorage = globalThis.sessionStorage = { getItem: () => null, setItem() {} }
  globalThis.window = {
    location: { origin }, addEventListener() {}, removeEventListener() {},
  }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  const client = await vite.ssrLoadModule('/src/api/client.js')
  api = client.portalApi
  session = client.session
  language = await vite.ssrLoadModule('/src/i18n/index.js')
  view = (await vite.ssrLoadModule('/src/components/KeyIssuePanel.vue')).default
})
after(async () => vite?.close())
beforeEach(t => {
  window.isSecureContext = true
  language.setLocale('zh-CN')
  Object.assign(session, { user: { id: record.userId }, mode: 'live', activeTeamId: record.teamId,
    modelApiBase: base, modelBaseStatus: 'ready' })
  const writeText = t.mock.fn(async () => {})
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { clipboard: { writeText } } })
  const network = t.mock.method(globalThis, 'fetch', async () => { throw new Error('Unexpected request') })
  const storage = t.mock.method(localStorage, 'setItem')
  t.after(() => {
    assert.equal(network.mock.callCount(), 0)
    assert.ok(!JSON.stringify(storage.mock.calls.map(call => call.arguments)).includes(secret))
  })
  t.mock.method(api, 'listModels', async () => ({ items: [{ publicModel: model.name, protocols: model.protocols }], total: 1 }))
  t.mock.method(api, 'listKeys', async () => [{ ...record }])
  t.mock.method(api, 'createKey', async () => ({ id: record.id, apiKey: secret }))
})

function team() {
  return reactive({ id: record.teamId, name: 'Team', models: [model.name] })
}

// Run the real watchers, issue and copy handlers with no browser storage or network.
async function mount(t, current = team()) {
  let page
  const close = t.mock.fn()
  const app = createRenderer({ createComment: () => ({}), insert() {}, remove() {} }).createApp({
    ...view,
    setup(props, context) {
      page = proxyRefs(view.setup(props, context))
      return () => null
    },
  }, { team: current, onClose: close })
  app.provide(ssrContextKey, {})
  app.mount({})
  t.after(() => app.unmount())
  page.closeEvents = close.mock
  await settle()
  return page
}

async function issue(page, target = selection) {
  page.openCreate(target)
  page.form.name = 'Example'
  await settle()
  await page.submitCreate()
  await settle()
}

test('仅新建 Key 默认开启渠道亲和，摘要与提交值跟随手动关闭', async t => {
  const page = await mount(t)
  page.openCreate()
  assert.equal(page.form.affinityEnabled, true)
  assert.ok(page.scopeSummary.includes('已开启渠道亲和'))
  page.form.name = 'Example'
  page.form.affinityEnabled = false
  assert.ok(page.scopeSummary.includes('已关闭渠道亲和'))
  await settle()
  await page.submitCreate()
  assert.equal(api.createKey.mock.calls[0].arguments[0].affinityEnabled, false)
})

test('签发后关闭只显示一个确认框，取消保留同一把 Key，确认立即清除', async t => {
  const page = await mount(t)
  await issue(page)
  const issued = page.issuedSecret
  page.closeCreate()
  await settle()
  assert.equal(page.confirmAction, 'close')
  assert.equal(page.closeEvents.callCount(), 0)
  assert.equal(issued.apiKey, secret)
  page.closeCreate()
  assert.equal(page.confirmAction, '')
  assert.equal(page.issuedSecret, issued)
  assert.equal(page.closeEvents.callCount(), 0)
  page.closeCreate()
  page.confirmLeave()
  assert.equal(page.closeEvents.callCount(), 1)
  assert.equal(issued.apiKey, '')
  assert.equal(page.issuedSecret, null)
})

test('只识别明确的地址与 Chat 软件，不把命令、SDK 或可疑地址作为配置目标', () => {
  for (const client of ['curl', 'codex', 'claude', 'agy', 'openai', 'anthropic', 'gemini', 'unknown']) {
    assert.equal(clientDestination({ ...selection, client }, base, origin), null)
  }
  assert.equal(clientDestination({ ...selection, protocol: 'openai-responses' }, base, origin), null)
  for (const invalid of ['', '//another.invalid/', '/\n/another.invalid/', 'relative', 'https://user@another.invalid/', 'https://@another.invalid/',
    'https:///another.invalid/', 'file:///tmp/', '/gateway?query', '/gateway#fragment', '/\\another.invalid/']) {
    assert.equal(clientDestination(selection, invalid, origin), null)
  }
  assert.equal(clientDestination(selection, base, origin).external, true)
  assert.equal(clientDestination(selection, '/gateway/', origin).external, false)
  assert.equal(clientDestination(selection, '/gateway/', 'http://127.0.0.1:12345').secure, true)
  assert.equal(clientDestination(selection, 'http://127.0.0.1:12345/', origin).secure, false)
  assert.equal(clientDestination(selection, 'http://another.invalid/', origin).secure, false)
})

function renderResult() {
  return renderToString(createSSRApp({
    ...view,
    setup(props, context) {
      const bindings = view.setup(props, context)
      Object.assign(proxyRefs(bindings), {
        issueTarget: selection, checkedModel: model, targetLoading: false, issuedSecret: { id: record.id, apiKey: secret }, keys: [record],
      })
      return bindings
    },
  }, { team: team() }))
}

test('中英文签发结果只显示一次完整 Key、实际地址和风险，不预渲染含 Key 配置', async () => {
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const html = await renderResult()
    assert.equal(html.split(secret).length, 2)
    assert.ok(!html.includes('team_gateway/'))
    assert.ok(html.includes(base + 'v1') && html.includes(model.name) && html.includes('opencode.jsonc'))
    const setup = html.slice(html.indexOf('class="issued-setup"'))
    const client = setup.indexOf('class="el-select')
    const actionButton = setup.indexOf('<button', client)
    const title = setup.indexOf('opencode.jsonc')
    assert.ok(client >= 0 && actionButton > client && title > actionButton && title < setup.indexOf('id="issued-address"'))
    assert.ok(html.includes(locale === 'en' ? 'clipboard may save or sync' : '剪贴板可能保存或同步'))
    assert.ok(html.includes(locale === 'en' ? 'different origins' : '不同源'))
    const action = html.indexOf(locale === 'en' ? 'Copy configuration with new key' : '复制含新 Key 的配置')
    assert.ok(action > 0 && html.slice(html.lastIndexOf('<button', action), action).includes('disabled'))
  }
  assert.equal(navigator.clipboard.writeText.mock.callCount(), 0)
})

test('无法访问安全剪贴板时仅保留模板入口，不显示敏感复制选项', async () => {
  Object.defineProperty(navigator, 'clipboard', { get() { throw new Error('denied') } })
  const html = await renderResult()
  assert.ok(html.includes('请使用占位符模板') && html.includes('接入我的软件'))
  assert.ok(!html.includes('confirm-config') && !html.includes('复制含新 Key 的配置</button>'))
  assert.equal(html.split(secret).length, 2)
})

test('签发当次确认后仅写一次 OpenCode JSON，切语言保留目标，抽屉配置仍使用环境变量', async t => {
  const page = await mount(t)
  await issue(page)
  const writes = navigator.clipboard.writeText.mock
  await page.copySetting('config')
  assert.equal(writes.callCount(), 0)
  page.approvedConfig = page.destination
  language.setLocale('en')
  await Promise.all([page.copySetting('config'), page.copySetting('config'), page.copyIssued(false)])
  assert.equal(writes.callCount(), 1)
  const text = writes.calls[0].arguments[0]
  const config = JSON.parse(text)
  assert.equal(config.model, 'team_gateway/team/alias')
  assert.deepEqual(config.provider.team_gateway.options, { baseURL: base + 'v1', apiKey: secret })
  assert.equal(text.split(secret).length, 2)
  assert.ok(!text.includes('export ') && !text.includes('curl '))
  const template = clientConfig('opencode', model, base, origin)
  assert.equal(JSON.parse(template[1].text).provider.team_gateway.options.apiKey, '{env:ZOOWAY_API_KEY}')
  assert.equal(page.approvedConfig, null)
  assert.equal(page.configCopied, 'config')
  await page.copySetting('config')
  assert.equal(writes.callCount(), 1)
  const issued = page.issuedSecret
  page.closeCreate()
  page.confirmLeave()
  assert.equal(issued.apiKey, '')
  assert.equal(page.issuedSecret, null)
  assert.equal(page.destination, null)
  assert.equal(page.approvedConfig, null)
  assert.equal(page.configCopied, '')
  await page.copySetting('config')
  assert.equal(writes.callCount(), 1)
})

test('从手工签发进入向导后，四种图形客户端只复制对应字段的原始值', async t => {
  const page = await mount(t)
  await issue(page, null)
  assert.equal(page.destination, null)
  const root = base.slice(0, -1)
  for (const [client, values] of [
    ['workbuddy', [base + 'v1', model.name]], ['cherry', [root, model.name]],
    ['chatbox', [root, '/v1/chat/completions', model.name]], ['cursor', [base + 'v1', model.name]],
  ]) {
    page.chooseClient({ ...selection, client })
    await settle()
    const start = navigator.clipboard.writeText.mock.callCount()
    for (const field of page.setupFields) await page.copySetting(field.id)
    page.approvedConfig = page.destination
    await page.copySetting('config')
    assert.deepEqual(navigator.clipboard.writeText.mock.calls.slice(start).map(call => call.arguments[0]), values)
  }
})

test('切回同一地址、客户端或授权也要重新确认，旧签发和不属于本人的记录不能带入', async t => {
  const current = team()
  const page = await mount(t, current)
  await issue(page)
  for (const change of [
    () => { session.modelApiBase = '/other/'; session.modelApiBase = base },
    () => { session.modelBaseStatus = 'loading'; session.modelBaseStatus = 'ready' },
    () => { page.chooseClient({ ...selection, client: 'curl' }); page.chooseClient(selection) },
    () => { page.issuedRecord.revoked = true; page.issuedRecord.revoked = false },
  ]) {
    assert.ok(page.destination)
    page.approvedConfig = page.destination
    change()
    assert.equal(page.approvedConfig, null)
    await page.copySetting('config')
  }
  for (const unexpected of [{ id: 'old-record' }, { userId: 'other' }, { teamId: 'elsewhere' },
    { allowedModels: ['elsewhere'] }, { enabled: false }, { expiresAt: '2000-01-01T00:00:00Z' }]) {
    page.keys = [{ ...record, ...unexpected }]
    assert.equal(page.destination, null)
  }
  page.keys = [{ ...record }]
  page.approvedConfig = page.destination
  current.models = []
  await page.copySetting('config')
  assert.equal(page.destination, null)
  assert.equal(navigator.clipboard.writeText.mock.callCount(), 0)
})

test('缺少安全剪贴板、拒绝权限或目标使用异域 HTTP 时不能转为明文预览或自动重试', async t => {
  const page = await mount(t)
  await issue(page)
  const writes = navigator.clipboard.writeText.mock
  session.modelApiBase = 'http://models.example.test/'
  page.approvedConfig = page.destination
  await page.copySetting('config')
  session.modelApiBase = base
  window.isSecureContext = false
  page.approvedConfig = page.destination
  await page.copySetting('config')
  assert.equal(writes.callCount(), 0)
  window.isSecureContext = true
  page.closeCreate()
  page.confirmLeave()
  await issue(page)
  writes.mockImplementationOnce(async () => { throw new Error('denied') })
  page.approvedConfig = page.destination
  await page.copySetting('config')
  assert.equal(page.clipboardDenied, true)
  assert.equal(page.configCopied, '')
  assert.equal(page.issuedSecret.apiKey, secret)
  page.approvedConfig = page.destination
  await page.copySetting('config')
  assert.equal(writes.callCount(), 1)
})

test('关闭、换身份或换地址后，迟到的剪贴板结果不能改变新目标的状态', async t => {
  const current = team()
  const page = await mount(t, current)
  for (const change of [
    () => { session.modelApiBase = '/new/' }, () => { page.closeCreate(); page.confirmLeave() }, () => { session.mode = 'demo' },
    () => { session.authRevision++ }, () => { current.id = 'other' }, () => { session.user.id = 'other' },
  ]) {
    await issue(page)
    const old = page.destination
    assert.ok(old)
    page.approvedConfig = old
    let reject
    navigator.clipboard.writeText.mock.mockImplementationOnce(() => new Promise((_, fail) => { reject = fail }))
    const pending = page.copySetting('config')
    assert.equal(page.copyBusy, true)
    change()
    if (session.modelApiBase === base) assert.equal(page.issuedSecret, null)
    session.modelApiBase = base
    session.mode = 'live'
    current.id = record.teamId
    session.user.id = record.userId
    await settle()
    await issue(page)
    page.approvedConfig = page.destination
    reject(new Error('denied'))
    await pending
    assert.equal(page.clipboardDenied, false)
    assert.equal(page.approvedConfig, page.destination)
    assert.equal(page.copyBusy, false)
    page.closeCreate()
    page.confirmLeave()
  }
})

test('同账号重新登录后丢弃旧签发响应，离开页面时同步释放当前明文', async t => {
  const events = t.mock.method(window, 'addEventListener')
  const page = await mount(t)
  let finish
  api.createKey.mock.mockImplementationOnce(() => new Promise(resolve => { finish = resolve }))
  page.openCreate(selection)
  await settle()
  const pending = page.submitCreate()
  session.authRevision++
  await issue(page)
  const current = page.issuedSecret
  finish({ id: 'old-record', apiKey: 'discarded-placeholder' })
  await pending
  assert.equal(page.issuedSecret, current)
  assert.equal(current.apiKey, secret)
  events.mock.calls.find(call => call.arguments[0] === 'pagehide').arguments[1]()
  assert.equal(page.issuedSecret, null)
  assert.equal(current.apiKey, '')
  assert.ok(page.closeEvents.callCount() > 0)
})

test('核对目标失败、授权的别名缺少 Chat 或团队和 Key 未同时开启转换时均不能复制', async t => {
  const current = team()
  const page = await mount(t, current)
  await issue(page, null)
  api.listModels.mock.mockImplementationOnce(async () => { throw new Error('offline') })
  page.chooseClient(selection)
  await settle()
  assert.equal(page.targetError, true)
  assert.equal(page.destination, null)
  const alias = { publicModel: model.name, protocols: ['openai-responses'] }
  api.listModels.mock.mockImplementationOnce(async () => ({ items: [alias], total: 1 }))
  await page.checkTarget()
  assert.equal(page.destination, null)
  const converted = { ...alias, protocols: model.protocols, protocolSupport: [{ protocol: selection.protocol, mode: 'converted' }] }
  api.listModels.mock.mockImplementation(async () => ({ items: [converted], total: 1 }))
  await page.checkTarget()
  page.issuedRecord.protocolConversionEffective = true
  assert.equal(page.destination, null)
  page.issuedRecord.protocolConversionEffective = false
  current.allowProtocolConversion = true
  await settle()
  assert.equal(page.destination, null)
  page.issuedRecord.protocolConversionEffective = true
  assert.ok(page.destination)
  assert.equal(page.approvedConfig, null)
})

test('从抽屉签发只能提交含目标的白名单，取消回原按钮，再进同一目标保留精确预算', async t => {
  const page = await mount(t)
  const focusCreate = t.mock.fn()
  page.setup = { open() {}, focusCreate }
  await page.open()
  assert.equal(page.openCreate(selection), true)
  await settle()
  Object.assign(page.form, { name: 'Draft', budgetLimit: '123456.100000000001' })
  page.closeCreate()
  await settle()
  assert.equal(page.inSetup, true)
  assert.equal(focusCreate.mock.callCount(), 1)
  assert.equal(page.closeEvents.callCount(), 0)
  assert.equal(page.openCreate(selection), true)
  assert.equal(page.form.name, 'Draft')
  assert.equal(page.form.budgetLimit, '123456.100000000001')
  assert.deepEqual(page.form.allowedModels, [model.name])
  page.form.allowedModels = []
  await page.submitCreate()
  page.form.restrictModels = false
  await page.submitCreate()
  assert.equal(api.createKey.mock.callCount(), 0)
  page.form.restrictModels = true
  page.form.allowedModels = [model.name]
  await page.submitCreate()
  const payload = api.createKey.mock.calls[0].arguments[0]
  assert.deepEqual(payload.allowedModels, [model.name])
  assert.equal(payload.budgetLimit, '123456.100000000001')
})

test('中英文目标签发表单均含可操作的已选模型白名单，拒绝失效入口', async t => {
  const page = await mount(t)
  assert.equal(page.openCreate({ ...selection, publicModel: 'outside' }), false)
  for (const locale of ['zh-CN', 'en']) {
    language.setLocale(locale)
    const html = await renderToString(createSSRApp({
      ...view,
      setup(props, context) {
        const bindings = view.setup(props, context)
        proxyRefs(bindings).openCreate(selection)
        return bindings
      },
    }, { team: team() }))
    assert.ok(html.includes('class="model-allowlist"') && html.includes('class="allowlist-models"'))
    assert.ok(html.includes('el-checkbox is-checked') && html.includes(model.name))
    assert.ok(!html.includes('<dialog') && !html.includes(secret))
  }
})

test('签发结果不明时只重读同名个人记录，禁止把查询当作成功或重复签发', async t => {
  const page = await mount(t)
  api.createKey.mock.mockImplementationOnce(async () => { throw new Error('offline') })
  api.listKeys.mock.mockImplementation(async () => [{ ...record, name: 'Example' }, { ...record, name: 'Elsewhere' }])
  await issue(page)
  assert.equal(page.unconfirmed, true)
  assert.equal(page.unconfirmedKeys.length, 1)
  await page.load()
  await page.submitCreate()
  assert.equal(page.issuedSecret, null)
  assert.equal(api.createKey.mock.callCount(), 1)
  assert.equal(api.listKeys.mock.callCount(), 2)
})

test('同一团队刷新保留签发，撤销转换授权立即清除结果，未完成的签发不得重新显示', async t => {
  const current = team()
  current.allowProtocolConversion = true
  const page = await mount(t, current)
  api.listModels.mock.mockImplementation(async () => ({ items: [{ publicModel: model.name, protocols: model.protocols,
    protocolSupport: [{ protocol: selection.protocol, mode: 'converted' }] }], total: 1 }))
  api.listKeys.mock.mockImplementation(async () => [{ ...record, protocolConversionEffective: true }])
  page.openCreate(selection)
  await settle()
  page.form.allowProtocolConversion = true
  await page.submitCreate()
  const first = page.issuedSecret
  current.models = [model.name]
  await settle()
  assert.equal(page.issuedSecret, first)
  assert.ok(page.destination)
  current.allowProtocolConversion = false
  assert.equal(first.apiKey, '')
  assert.equal(page.issuedSecret, null)
  current.allowProtocolConversion = true
  page.openCreate(selection)
  await settle()
  page.form.allowProtocolConversion = true
  let resolve
  api.createKey.mock.mockImplementationOnce(() => new Promise(done => { resolve = done }))
  const pending = page.submitCreate()
  page.closeCreate()
  assert.equal(page.issuing, true)
  current.allowProtocolConversion = false
  resolve({ id: record.id, apiKey: secret })
  await pending
  assert.equal(page.issuedSecret, null)
  assert.equal(page.destination, null)
})

test('手动签发可更换核对目标，切换时清除旧同意，明确吊销后清除完整 Key', async t => {
  const current = team()
  current.models.push('alternate')
  const page = await mount(t, current)
  api.listKeys.mock.mockImplementation(async () => [{ ...record, allowedModels: [] }])
  await issue(page, null)
  page.chooseResultModel(model.name)
  page.chooseDestination('opencode')
  await settle()
  assert.ok(page.destination)
  page.approvedConfig = page.destination
  page.chooseResultModel('alternate')
  assert.equal(page.approvedConfig, null)
  assert.equal(page.destination, null)
  assert.equal(page.resultModel, 'alternate')
  const issued = page.issuedSecret
  page.issuedRecord.revoked = true
  await settle()
  assert.equal(page.issuedSecret, null)
  assert.equal(issued.apiKey, '')
  assert.equal(navigator.clipboard.writeText.mock.callCount(), 0)
})

test('监控只传模型名时按发布协议识别非对话模型，可以签发和手动复制，不引导试调', async t => {
  const page = await mount(t)
  const detail = t.mock.method(api, 'getModelDetail', async () => ({ publicModel: model.name, protocols: ['openai-images'] }))
  await issue(page, { publicModel: model.name })
  assert.deepEqual(detail.mock.calls[0].arguments, [model.name, record.teamId])
  assert.equal(page.issuedSecret.apiKey, secret)
  assert.equal(page.canConfigure, false)
  assert.equal(page.canTry, false)
  await page.copyIssued(true)
  assert.equal(navigator.clipboard.writeText.mock.callCount(), 0)
  await page.copyIssued(false)
  assert.equal(navigator.clipboard.writeText.mock.callCount(), 1)
  assert.equal(page.closeEvents.callCount(), 0)
})

test('原位复核可取消，确认查看常规配置时只交接 ID 与目标，清空一次性结果和复制授权', async t => {
  const page = await mount(t)
  const open = t.mock.fn()
  page.setup = { open }
  await issue(page)
  const issued = page.issuedSecret
  page.approvedConfig = page.destination
  page.review('setup')
  assert.equal(page.approvedConfig, null)
  page.returnToResult()
  assert.equal(page.issuedSecret, issued)
  assert.equal(open.mock.callCount(), 0)
  page.review('setup')
  const done = page.confirmLeave()
  assert.equal(issued.apiKey, '')
  assert.equal(page.issuedSecret, null)
  assert.equal(page.approvedConfig, null)
  assert.equal(page.destination, null)
  assert.equal(page.inSetup, true)
  await done
  assert.deepEqual(open.mock.calls[0].arguments, [[model.name], model.name, selection.protocol, selection.client, record.id])
  assert.equal(page.closeEvents.callCount(), 0)
  assert.equal(navigator.clipboard.writeText.mock.callCount(), 0)
})
