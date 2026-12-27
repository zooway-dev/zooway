import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { createRenderer, nextTick, proxyRefs, reactive, ssrContextKey } from 'vue'

const main = { publicModel: 'model', displayName: 'Main', protocols: ['openai-chat'] }
const alias = { publicModel: 'vendor/alt', displayName: 'Alternate', protocols: ['openai-responses'] }
const team = { id: 'team-a', name: 'Alpha', billingMode: 'PREPAID', models: ['model', 'vendor/alt'] }
const other = { id: 'team-b', name: 'Beta', billingMode: 'POSTPAID', models: ['model'] }
const settle = () => new Promise(resolve => setImmediate(resolve))
let vite, api, session, language

before(async () => {
  globalThis.localStorage = globalThis.sessionStorage = { getItem: () => null, setItem() {} }
  globalThis.window = {
    location: { origin: 'https://fixture.invalid', hash: '' }, scrollTo() {},
    addEventListener() {}, removeEventListener() {},
  }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  const client = await vite.ssrLoadModule('/src/api/client.js')
  api = client.portalApi
  session = client.session
  language = await vite.ssrLoadModule('/src/i18n/index.js')
})
after(async () => vite?.close())
beforeEach(t => {
  language.setLocale('zh-CN')
  Object.assign(session, { mode: 'live', demo: null, token: 'fixture', user: { id: 'owner', teams: [team, other] }, activeTeamId: team.id })
  const network = t.mock.method(globalThis, 'fetch', async () => { throw new Error('Unexpected network request') })
  t.after(() => assert.equal(network.mock.callCount(), 0))
  for (const method of ['getWallet', 'getBillingStatement', 'getModelApiBase', 'listKeys']) {
    t.mock.method(api, method, async () => null)
  }
})

// Mount the real watchers without a DOM. All application I/O is local to each case.
async function mount(t, name, props, refs = {}) {
  const view = (await vite.ssrLoadModule('/src/' + name + '.vue')).default
  let page
  const app = createRenderer({ createComment: () => ({}), insert() {}, remove() {} }).createApp({
    ...view,
    setup(properties, ctx) {
      page = proxyRefs(view.setup(properties, ctx))
      Object.assign(page, refs)
      return () => null
    },
  }, props)
  app.provide(ssrContextKey, {})
  app.mount({})
  t.after(() => app.unmount())
  await settle()
  return page
}

// Arrow/Enter/Escape are delegated to ElSelect and exercised in the real browser layout check.
test('工作区选择器仅接受仍在可选结果中的条目，禁用后不接受选择', async t => {
  const changed = t.mock.fn()
  const items = reactive([{ id: 'team-a', label: 'Alpha' }, { id: 'team-b', label: 'Beta' }])
  const picker = await mount(t, 'components/PortalEntitySelect', {
    items, label: 'Team', hint: 'Search', 'onUpdate:modelValue': changed,
  })
  picker.query = 'Beta'
  picker.choose('team-a')
  picker.choose('team-b')
  items.pop()
  picker.choose('team-b')
  const disabled = await mount(t, 'components/PortalEntitySelect', {
    items, disabled: true, label: 'Team', hint: 'Search', 'onUpdate:modelValue': changed,
  })
  disabled.choose('team-a')
  assert.deepEqual(changed.mock.calls.map(call => call.arguments), [['team-b']])
})

test('后台前往门户仅触发未登录用户的登录窗，清除一次性意图并保留其他查询与锚点', async t => {
  for (const method of ['fetchMe', 'getSiteSettings', 'getPublicSettings', 'listAnnouncements', 'unreadInboxCount']) {
    t.mock.method(api, method, async () => undefined)
  }
  const location = window.location
  const history = window.history
  t.after(() => { window.location = location; window.history = history })
  const replaceState = t.mock.fn()
  window.location = { ...location, pathname: '/portal/', search: '?login=1&ref=guide', hash: '#/models' }
  window.history = { state: { id: 3 }, replaceState }
  const openLogin = t.mock.fn()
  const authModal = { openLogin, syncInviteFromUrl() {}, handlePortalExternalCallbackIfPresent() {} }
  await mount(t, 'App', {}, { authModal })
  assert.equal(openLogin.mock.callCount(), 0)
  assert.deepEqual(replaceState.mock.calls[0].arguments, [window.history.state, '', '/portal/?ref=guide#/models'])
  Object.assign(session, { user: null, token: '' })
  await mount(t, 'App', {}, { authModal })
  assert.deepEqual(openLogin.mock.calls[0].arguments, ['login'])
  window.location.search = '?login=0'
  await mount(t, 'App', {}, { authModal })
  assert.equal(openLogin.mock.callCount(), 1)
  assert.equal(replaceState.mock.callCount(), 2)
})

test('团队选择器按名称和 ID 搜索且标记付费方式，拒绝其他团队并清空旧团队的调试上下文', async t => {
  for (const method of ['fetchMe', 'getSiteSettings', 'getPublicSettings', 'listAnnouncements', 'unreadInboxCount']) {
    t.mock.method(api, method, async () => undefined)
  }
  const app = await mount(t, 'App')
  app.openPlayground({ publicModel: alias.publicModel, keyId: 'fixture-key' })
  const picker = await mount(t, 'components/PortalEntitySelect', {
    items: app.teamOptions, label: 'Team', hint: 'Search', 'onUpdate:modelValue': app.selectTeam,
  })
  picker.query = '  alpHA '
  assert.deepEqual(picker.results.map(m => m.badge), ['预付钱包'])
  picker.query = 'TEAM-B'
  assert.deepEqual(picker.results.map(m => m.badge), ['授信后付'])
  app.selectTeam('unknown')
  assert.equal(app.activeTeam.id, team.id)
  assert.equal(app.playgroundPreset.keyId, 'fixture-key')
  picker.query = 'absent'
  picker.choose(other.id)
  assert.equal(app.activeTeam.id, team.id)
  picker.query = ''
  picker.choose(other.id)
  assert.equal(app.activeTeam.id, other.id)
  assert.equal(app.playgroundPreset.keyId, '')
  assert.deepEqual(app.routeContext, { teamId: other.id })
  language.setLocale('en')
  assert.deepEqual(app.teamOptions.map(m => m.badge), ['Prepaid', 'Postpaid'])
})

test('体验页只取有权限的发布名和协议，搜索、切语言保留提示词，迟到响应不跨团队', async t => {
  const current = reactive({ ...team })
  const items = [main, alias, { ...main, publicModel: 'outside' }]
  const models = t.mock.method(api, 'listModels', async ({ byPublication }) => {
    assert.equal(byPublication, true)
    return { items, total: items.length }
  })
  const page = await mount(t, 'views/PlaygroundView', { team: current })
  page.form.userPrompt = 'my draft'
  const picker = await mount(t, 'components/PortalEntitySelect', {
    items: page.modelOptions, label: 'Model', hint: 'Search',
  })
  for (const q of [' alternate ', 'vendor/', 'ALT']) {
    picker.query = q
    assert.deepEqual(picker.results.map(m => m.id), ['vendor/alt'])
  }
  assert.deepEqual(page.availableModels, ['model', 'vendor/alt'])
  page.form.publicModel = alias.publicModel
  await nextTick()
  assert.equal(page.form.protocol, 'openai-responses')
  language.setLocale('en')
  await settle()
  assert.equal(page.form.userPrompt, 'my draft')
  assert.equal(page.form.publicModel, alias.publicModel)
  assert.deepEqual([...page.supported], ['openai-responses'])
  let release
  models.mock.mockImplementationOnce(() => new Promise(resolve => { release = resolve }))
  const old = page.loadModels()
  Object.assign(current, other)
  await settle()
  release({ items: [alias], total: 1 })
  await old
  assert.deepEqual(page.availableModels, ['model'])
  assert.equal(page.form.protocol, 'openai-chat')
  models.mock.mockImplementationOnce(async () => { throw new Error('offline') })
  await page.loadModels()
  assert.ok(page.modelError)
  assert.equal(page.ready, false)
  await page.loadModels()
  assert.equal(page.ready, true)
  // A fractional Token after a K-unit conversion is invalid, unlike an omitted limit.
  page.form.maxTokens = null
  assert.equal(page.ready, false)
  await page.runTest()
  assert.equal(page.messages.length, 0)
  page.form.maxTokens = ''
  assert.equal(page.ready, true)
})

test('示例 Key 只检索可见信息，白名单只包含别名时不会选中主名', async t => {
  session.mode = 'demo'
  session.demo = { keys: [
    { teamId: team.id, id: 'key-id', name: 'App', keyTag: 'blue', keyPrefix: 'masked', apiKey: 'not-indexed', allowedModels: ['vendor/alt'] },
    { teamId: other.id, id: 'outside' },
  ] }
  t.mock.method(api, 'listModels', async () => ({ items: [main, alias], total: 2 }))
  const page = await mount(t, 'views/PlaygroundView', { team })
  page.toggleDebugKey()
  await nextTick()
  assert.deepEqual(page.availableModels, [alias.publicModel])
  const picker = await mount(t, 'components/PortalEntitySelect', { items: page.keyOptions, label: 'Key', hint: 'Search' })
  for (const q of ['app', 'key-id', 'blue', 'masked']) {
    picker.query = q
    assert.deepEqual(picker.results.map(m => m.id), ['key-id'])
  }
  for (const q of ['not-indexed', 'outside']) {
    picker.query = q
    assert.equal(picker.results.length, 0)
  }
})

test('示例代码和接入向导按当前发布名显示可用协议，切换示例不再查询或调用模型', async t => {
  const calls = t.mock.method(api, 'listModels', async () => ({ items: [main, alias], total: 2 }))
  const overview = await mount(t, 'components/FirstRequestPanel', { team })
  assert.deepEqual(overview.availableTabs.map(m => m.id), ['curl', 'openai'])
  overview.selectExample(alias.publicModel)
  assert.deepEqual(overview.availableTabs.map(m => m.id), ['responses'])
  assert.ok(overview.snippetText.includes('/responses') && overview.snippetText.includes('"model": "vendor/alt"'))
  assert.equal(calls.mock.callCount(), 1)
  const drawer = await mount(t, 'components/ClientSetupPanel', { team })
  await drawer.open([alias.publicModel])
  drawer.choose('codex')
  assert.deepEqual(drawer.options.map(m => m.id), [alias.publicModel])
  assert.ok(drawer.config.blocks[1].text.includes('model = "vendor/alt"'))
  drawer.choose('workbuddy')
  assert.deepEqual(drawer.options, [])
  assert.deepEqual(drawer.config.blocks, [])
})

test('限制到某个发布名的向导查到该项即停止翻页，没有交集时不请求列表', async t => {
  const calls = t.mock.method(api, 'listModels', async ({ page }) => ({ items: page ? [main] : [alias], total: 2 }))
  const drawer = await mount(t, 'components/ClientSetupPanel', { team })
  await drawer.open(['outside'])
  assert.deepEqual(drawer.options, [])
  assert.equal(calls.mock.callCount(), 0)
  await drawer.open([alias.publicModel])
  assert.deepEqual(drawer.options.map(m => m.id), [alias.publicModel])
  assert.equal(calls.mock.callCount(), 1)
})

test('超过 200 个授权模型跨搜索追加、去重、只看已选和清空，保留失效旧项直至明确移除', async t => {
  const models = Array.from({ length: 240 }, (_, i) => 'channel/' + String(i).padStart(3, '0'))
  const selected = reactive(['retired'])
  const page = await mount(t, 'components/ModelAllowlist', {
    models, modelValue: selected, 'onUpdate:modelValue': next => selected.splice(0, selected.length, ...next),
  })
  page.query = ' CHANNEL/23 '
  const preventDefault = t.mock.fn()
  page.searchKey({ key: 'Enter', isComposing: true, preventDefault })
  assert.equal(preventDefault.mock.callCount(), 0)
  page.searchKey({ key: 'Enter', preventDefault, stopPropagation() {} })
  assert.equal(preventDefault.mock.callCount(), 1)
  page.selectResults()
  assert.deepEqual([...selected], ['retired', ...models.slice(230)])
  page.query = '/0'
  page.selectResults()
  page.query = '/09'
  page.selectResults()
  page.query = ''
  page.onlySelected = true
  assert.equal(page.results.length, 111)
  page.toggle('retired', 0)
  assert.deepEqual([...selected], [...models.slice(230), ...models.slice(0, 100)])
  page.onlySelected = false
  page.selectResults()
  assert.equal(selected.length, 240)
  page.clearSelection()
  assert.deepEqual([...selected], [])
  assert.equal(page.selectable.length, 240)
})

test('签发与编辑开启模型限制后，空白名单禁止提交，恢复选择后只发送精确发布名', async t => {
  const create = t.mock.method(api, 'createKey', async () => ({ id: 'new-id' }))
  const edit = t.mock.method(api, 'updateKeyGuardrails', async () => undefined)
  const page = await mount(t, 'views/KeysView', { team })
  const panel = await mount(t, 'components/KeyIssuePanel', { team })
  panel.openCreate()
  Object.assign(panel.form, { name: 'test', restrictModels: true })
  assert.deepEqual(panel.form.allowedModels, [])
  await panel.submitCreate()
  assert.equal(create.mock.callCount(), 0)
  panel.form.allowedModels = [alias.publicModel]
  await panel.submitCreate()
  assert.deepEqual(create.mock.calls[0].arguments[0].allowedModels, [alias.publicModel])
  page.openGuardrails({ teamId: team.id, userId: 'owner', id: 'edit-id', allowedModels: [alias.publicModel] })
  page.guardForm.allowedModels = []
  await page.saveGuardrails()
  assert.equal(edit.mock.callCount(), 0)
  page.guardForm.allowedModels = ['model']
  await page.saveGuardrails()
  assert.deepEqual(edit.mock.calls[0].arguments[1].allowedModels, ['model'])
})

test('白名单超过服务端上限或含失效授权时禁止提交，不能丢弃部分选择后静默保存', async t => {
  const models = Array.from({ length: 1025 }, (_, index) => 'group/model-' + index)
  const create = t.mock.method(api, 'createKey', async () => ({ id: 'new-id' }))
  const edit = t.mock.method(api, 'updateKeyGuardrails', async () => undefined)
  const page = await mount(t, 'views/KeysView', { team: { ...team, models } })
  const panel = await mount(t, 'components/KeyIssuePanel', { team: { ...team, models } })
  panel.openCreate()
  Object.assign(panel.form, { name: 'test', restrictModels: true, allowedModels: [...models] })
  await panel.submitCreate()
  assert.equal(create.mock.callCount(), 0)
  assert.ok(panel.createModelError.includes('1,024'))
  assert.equal(panel.form.allowedModels.length, 1025)
  panel.form.allowedModels.pop()
  await panel.submitCreate()
  assert.deepEqual(create.mock.calls[0].arguments[0].allowedModels, models.slice(0, 1024))
  page.openGuardrails({ teamId: team.id, userId: 'owner', id: 'edit-id', allowedModels: ['retired'] })
  await page.saveGuardrails()
  assert.equal(edit.mock.callCount(), 0)
  assert.deepEqual(page.guardForm.allowedModels, ['retired'])
  assert.ok(page.editModelError.includes('团队授权'))
})

const recordId = '018b160e-05d1-7ac0-bb95-a11123456789'
const retiredId = '018b160e-05d1-7ac0-bb95-a11123456780'
const myKey = { id: recordId, userId: 'owner', teamId: team.id, name: 'Studio', keyPrefix: 'masked-0123' }

test('新建与编辑使用同一时区和相对时长，未修改保留毫秒，显式切换永不过期才清除', async t => {
  const create = t.mock.method(api, 'createKey', async () => ({ id: recordId, apiKey: 'placeholder' }))
  const save = t.mock.method(api, 'updateKeyGuardrails', async () => undefined)
  const page = await mount(t, 'views/KeysView', { team })
  const panel = await mount(t, 'components/KeyIssuePanel', { team })
  const originalZone = session.timeZone
  t.after(() => { session.timeZone = originalZone })
  session.timeZone = 'America/New_York'
  let at = Date.parse('2030-03-10T06:30:00.125Z')
  t.mock.method(Date, 'now', () => at)
  panel.openCreate()
  panel.form.name = 'temporary'
  assert.equal(panel.form.expirePreset, 'never')
  await panel.submitCreate()
  assert.ok(!Object.hasOwn(create.mock.calls[0].arguments[0], 'expiresAt'))
  panel.closeCreate()
  panel.confirmLeave()
  panel.openCreate()
  Object.assign(panel.form, { name: 'temporary', expirePreset: '1h', budgetLimit: '0.200000000000000001' })
  language.setLocale('en')
  at += 45_000
  await panel.submitCreate()
  const payload = create.mock.calls[1].arguments[0]
  assert.equal(payload.expiresAt, '2030-03-10T07:30:45.125Z')
  assert.equal(payload.budgetLimit, '0.200000000000000001')
  page.openGuardrails({ ...myKey, ...payload })
  assert.equal(page.guardForm.expirePreset, 'keep')
  assert.equal(page.guardForm.expireLocal, '2030-03-10T03:30:45')
  await page.saveGuardrails()
  const kept = save.mock.calls[0].arguments[1]
  assert.ok(!Object.hasOwn(kept, 'expiresAt') && !Object.hasOwn(kept, 'neverExpires'))
  assert.equal(kept.budgetLimit, payload.budgetLimit)
  page.guardForm.expirePreset = '1d'
  await page.saveGuardrails()
  assert.equal(save.mock.calls[1].arguments[1].expiresAt, '2030-03-11T06:30:45.125Z')
  page.guardForm.expirePreset = 'custom'
  for (const instant of ['', '2030-03-10T01:00', '2030-03-10T02:15:20']) {
    page.guardForm.expireLocal = instant
    await page.saveGuardrails()
  }
  assert.equal(save.mock.callCount(), 2)
  page.guardForm.expireLocal = '2030-03-10T03:32:19'
  language.setLocale('zh-CN')
  await page.saveGuardrails()
  assert.equal(save.mock.calls[2].arguments[1].expiresAt, '2030-03-10T07:32:19.000Z')
  page.guardForm.expirePreset = 'never'
  await page.saveGuardrails()
  const cleared = save.mock.calls[3].arguments[1]
  assert.equal(cleared.neverExpires, true)
  assert.ok(!Object.hasOwn(cleared, 'expiresAt'))
})

test('短期 Key 在页面打开期间到期，分钟内自动移出工作台和 Key 页候选且无需轮询', async t => {
  const { keyLifetime } = await vite.ssrLoadModule('/src/utils/keyExpiry.js')
  t.mock.method(api, 'listModels', async () => ({ items: [main], total: 1 }))
  api.listKeys.mock.mockImplementation(async () => [])
  const panel = await mount(t, 'components/FirstRequestPanel', { team })
  const keys = await mount(t, 'views/KeysView', { team, initialFilter: { model: main.publicModel } })
  const at = Date.parse('2031-04-01T01:00:00Z')
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'], now: at })
  const temporary = { ...myKey, expiresAt: '2031-04-01T01:01:15Z' }
  panel.keys = [temporary]
  keys.keys = [temporary]
  await nextTick()
  assert.equal(keyLifetime('2031-04-02T01:00:00Z'), '24 小时后过期')
  assert.equal(keyLifetime('2031-04-01T02:09:00Z'), '1 小时 9 分钟后过期')
  assert.equal(keyLifetime(temporary.expiresAt, keys.now), '2 分钟后过期')
  assert.equal(panel.matchingKeys.length, 1)
  assert.equal(keys.guidedKeys.length, 1)
  t.mock.timers.tick(60_000)
  assert.equal(keyLifetime(temporary.expiresAt, keys.now), '不足 1 分钟后过期')
  language.setLocale('en')
  t.mock.timers.tick(15_000)
  assert.equal(keyLifetime(temporary.expiresAt, keys.now), 'Expired')
  assert.deepEqual(panel.matchingKeys, [])
  assert.deepEqual(keys.guidedKeys, [])
  assert.equal(api.listKeys.mock.callCount(), 2)
})

test('团队到期会停止推荐个人 Key，保留该 Key 自己的到期时间与护栏编辑', async t => {
  const current = reactive({ ...team, expiresAt: null })
  const key = reactive({ ...myKey, expiresAt: null })
  const save = t.mock.method(api, 'updateKeyGuardrails', async () => undefined)
  api.listKeys.mock.mockImplementation(async () => [key])
  t.mock.method(api, 'listModels', async () => ({ items: [main], total: 1 }))
  const onOpenPlayground = t.mock.fn()
  const panel = await mount(t, 'components/FirstRequestPanel', { team: current, onOpenPlayground })
  const keys = await mount(t, 'views/KeysView', { team: current, initialFilter: { model: main.publicModel } })
  const drawer = await mount(t, 'components/ClientSetupPanel', { team: current, keys: [key] })
  await drawer.open([], main.publicModel, 'openai-chat', 'curl', key.id)
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'], now: Date.parse('2031-04-01T07:00:00Z') })
  key.expiresAt = '2031-04-03T07:00:00.250Z'
  keys.openGuardrails(key)
  assert.equal(keys.editDeadline, '')
  current.expiresAt = '2031-04-01T07:00:25Z'
  await nextTick()
  assert.ok(keys.editDeadline.includes('团队授权截至'))
  assert.equal(panel.matchingKeys.length, 1)
  assert.equal(drawer.config.blocks.length, 1)
  t.mock.timers.tick(25_000)
  assert.ok(keys.deadline.includes('续期'))
  assert.equal(keys.guidedKeys.length, 0)
  assert.equal(panel.matchingKeys.length, 0)
  panel.openOnline()
  panel.useModel()
  assert.equal(onOpenPlayground.mock.callCount(), 0)
  assert.equal(keys.editingKey.expiresAt, key.expiresAt)
  await keys.saveGuardrails()
  assert.ok(!Object.hasOwn(save.mock.calls[0].arguments[1], 'expiresAt'))
  const expired = await mount(t, 'components/ClientSetupPanel', { team: current, keys: [key], now: keys.now })
  await expired.open([], main.publicModel, 'openai-chat', 'curl', key.id)
  assert.equal(expired.config.blocks.length, 0)
  language.setLocale('en')
  assert.ok(expired.deadline.includes('Team access expired'))
})

test('接入软件按本人、精确别名和协议转换筛选，过期或撤销后不能把其他 Key 当作原 Key', async t => {
  const current = reactive({ ...team, allowProtocolConversion: true, teamAdmin: true })
  const item = { ...alias, protocols: ['openai-responses', 'anthropic-messages'], protocolSupport: [
    { protocol: 'openai-responses', mode: 'mixed' }, { protocol: 'anthropic-messages', mode: 'converted' },
  ] }
  t.mock.method(api, 'listModels', async () => ({ items: [main, item], total: 2 }))
  const rows = reactive([
    { ...myKey, id: 'native', protocolConversionEffective: false },
    { ...myKey, id: 'peer', userId: 'peer', protocolConversionEffective: true },
    { ...myKey, id: 'limited', allowedModels: ['model'], protocolConversionEffective: true },
    { ...myKey, id: 'spent', budgetLimit: '1.000000000000000001', budgetUsed: '1.000000000000000001' },
    { ...myKey, id: 'converted', protocolConversionEffective: true, allowedModels: [alias.publicModel] },
  ])
  const drawer = await mount(t, 'components/ClientSetupPanel', { team: current, keys: rows })
  await drawer.open([], alias.publicModel, 'openai-responses', 'codex')
  assert.deepEqual(drawer.keyOptions.map(k => k.id), ['native', 'converted'])
  drawer.choose('claude')
  assert.deepEqual(drawer.keyOptions.map(k => k.id), ['converted'])
  assert.ok(drawer.config.blocks[0].text.includes(alias.publicModel))
  await drawer.open([], alias.publicModel, 'anthropic-messages', 'claude', 'native')
  assert.equal(drawer.config.blocks.length, 0)
  await drawer.open([], alias.publicModel, 'openai-responses', 'codex', 'native')
  assert.equal(drawer.selectedKey.id, 'native')
  rows[0].revoked = true
  assert.equal(drawer.config.blocks.length, 0)
  assert.ok(drawer.pinnedProblem.includes('吊销'))
  rows[0].revoked = false
  rows[0].expiresAt = '2001-01-01T00:00:00Z'
  assert.equal(drawer.config.blocks.length, 0)
  assert.ok(drawer.pinnedProblem.includes('过期'))
  await drawer.open([], alias.publicModel, 'openai-responses', 'codex', 'peer')
  assert.equal(drawer.config.blocks.length, 0)
  current.allowProtocolConversion = false
  await nextTick()
  await drawer.open([], alias.publicModel, 'anthropic-messages', 'claude')
  assert.equal(drawer.config.blocks.length, 0)
  await drawer.open([], alias.publicModel, 'openai-responses', 'codex')
  assert.equal(drawer.selectedKey.id, 'converted')
})

test('agy 按当前协议筛选本人 Key，复制不泄露凭据，切换语言或协议后不再复制旧模板', async t => {
  const current = { ...team, allowProtocolConversion: true }
  const item = { ...main, protocols: ['openai-chat', 'google-gemini'], protocolSupport: [
    { protocol: 'google-gemini', mode: 'converted' },
  ] }
  const keys = [
    { ...myKey, id: 'native', protocolConversionEffective: false },
    { ...myKey, id: 'converted', protocolConversionEffective: true, apiKey: 'not-for-the-clipboard' },
  ]
  t.mock.method(api, 'listModels', async () => ({ items: [item], total: 1 }))
  const original = Object.getOwnPropertyDescriptor(globalThis, 'navigator')
  const writeText = t.mock.fn(async () => {})
  Object.defineProperty(globalThis, 'navigator', { configurable: true, value: { clipboard: { writeText } } })
  t.after(() => {
    if (original) Object.defineProperty(globalThis, 'navigator', original)
    else delete globalThis.navigator
  })
  const onChoice = t.mock.fn()
  const drawer = await mount(t, 'components/ClientSetupPanel', { team: current, keys, onChoice })
  await drawer.open([], main.publicModel, 'google-gemini')
  drawer.choose('agy')
  assert.deepEqual(drawer.agyProtocols, item.protocols)
  assert.equal(drawer.protocol, 'google-gemini')
  assert.deepEqual(drawer.keyOptions.map(k => k.id), ['converted'])
  const old = drawer.config.blocks[0]
  await drawer.copy(old)
  const text = writeText.mock.calls[0].arguments[0]
  assert.ok(text.includes("AGY_LLM_GATEWAY_API_KEY='<YOUR_API_KEY>'") && !text.includes(keys[1].apiKey))
  assert.equal(drawer.copied, old.label)
  drawer.chooseProtocol('openai-chat')
  await nextTick()
  assert.equal(drawer.copied, '')
  assert.deepEqual(drawer.keyOptions.map(k => k.id), ['native', 'converted'])
  assert.deepEqual(onChoice.mock.calls.at(-1).arguments[0], { publicModel: main.publicModel, client: 'agy', protocol: 'openai-chat' })
  const chat = drawer.config.blocks[0]
  language.setLocale('en')
  await drawer.copy(old)
  await drawer.copy(chat)
  assert.equal(writeText.mock.callCount(), 1)
  await drawer.copy(drawer.config.blocks[0])
  assert.ok(writeText.mock.calls[1].arguments[0].includes("AGY_LLM_GATEWAY_WIRE_PROTOCOL='openai'"))
  await drawer.open([], main.publicModel, 'google-gemini', 'agy', 'native')
  assert.equal(drawer.config.blocks.length, 0)
  assert.deepEqual(drawer.agyProtocols, ['openai-chat'])
  drawer.chooseProtocol('google-gemini')
  assert.equal(drawer.config.blocks.length, 0)
  drawer.chooseProtocol('openai-chat')
  assert.equal(drawer.config.blocks.length, 1)
})

test('agy 斜杠别名提示切换协议并阻止误签发，双语手册遵循站点白标与隐藏选项', async t => {
  const previous = session.siteSettings
  t.after(() => { session.siteSettings = previous })
  session.siteSettings = { hideTenantGuide: false }
  const item = { ...alias, protocols: ['openai-chat', 'google-gemini'] }
  t.mock.method(api, 'listModels', async () => ({ items: [item], total: 1 }))
  const onCreate = t.mock.fn()
  const drawer = await mount(t, 'components/ClientSetupPanel', { team, onCreate })
  await drawer.open([], alias.publicModel, 'google-gemini')
  assert.ok(drawer.clientGuide.endsWith('quickstart-api.zh-CN.md#client-setup'))
  drawer.choose('agy')
  assert.ok(drawer.clientGuide.endsWith('quickstart-api.zh-CN.md#antigravity-cli'))
  assert.ok(drawer.config.message.includes('单段调用名'))
  assert.equal(drawer.config.blocks.length, 0)
  drawer.createForModel()
  assert.equal(onCreate.mock.callCount(), 0)
  language.setLocale('en')
  assert.ok(drawer.clientGuide.endsWith('quickstart-api.md#antigravity-cli'))
  assert.ok(drawer.config.message.includes('single GenAI path segment'))
  drawer.chooseProtocol('openai-chat')
  assert.ok(drawer.config.blocks[0].text.includes("agy --model 'vendor/alt'"))
  session.siteSettings.tenantGuideUrl = 'https://example.test/help#team'
  assert.equal(drawer.clientGuide, session.siteSettings.tenantGuideUrl)
  session.siteSettings.hideTenantGuide = true
  assert.equal(drawer.clientGuide, '')
  drawer.createForModel()
  assert.deepEqual(onCreate.mock.calls[0].arguments[0], { publicModel: alias.publicModel, client: 'agy', protocol: 'openai-chat' })
})

test('首调示例使用已授权的模型和默认路由，不替团队指定业务池', async t => {
  const item = { ...alias, protocols: ['openai-chat', 'openai-responses'] }
  t.mock.method(api, 'listModels', async () => ({ items: [item], total: 1 }))
  const panel = await mount(t, 'components/FirstRequestPanel', { team })
  for (const [tab, target] of [['curl', '/chat/completions'], ['responses', '/responses'], ['openai', 'client.chat.completions.create']]) {
    panel.chooseTab(tab)
    const text = panel.snippetText
    assert.ok(text.includes(target) && text.includes(alias.publicModel) && text.includes('ZOOWAY_API_KEY'), tab)
    assert.equal(text.toLowerCase().includes('x-business-id'), false, tab)
  }
})

test('OpenAI SDK 入口保持 SDK 选择，Anthropic 和 Gemini 不重复追加版本前缀', async t => {
  const { firstRequestGuide } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const guide = firstRequestGuide('live', 'owner', team.id)
  const item = { ...alias, protocols: ['openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini'] }
  t.mock.method(api, 'listModels', async () => ({ items: [item], total: 1 }))
  const previous = session.modelApiBase
  t.after(() => { session.modelApiBase = previous })
  session.modelApiBase = 'https://inference.example.test/custom/'
  const panel = await mount(t, 'components/FirstRequestPanel', { team, guide })
  const drawer = await mount(t, 'components/ClientSetupPanel', { team, onChoice: panel.chooseClient })
  panel.clientSetup = drawer
  panel.chooseTab('openai')
  panel.openSoftware()
  await settle()
  assert.equal(drawer.client, 'openai')
  assert.equal(panel.exampleBase, 'https://inference.example.test/custom/v1')
  assert.ok(drawer.config.blocks[0].text.includes('chat.completions.create'))
  drawer.choose('anthropic')
  assert.equal(panel.exampleBase, 'https://inference.example.test/custom')
  assert.ok(panel.snippetText.includes('/custom/v1/messages'))
  assert.ok(drawer.config.blocks[0].text.includes('base_url="https://inference.example.test/custom"'))
  drawer.choose('gemini')
  assert.equal(panel.exampleBase, 'https://inference.example.test/custom')
  assert.ok(drawer.config.blocks[0].text.includes('baseUrl: "https://inference.example.test/custom"'))
  assert.ok(panel.snippetText.includes('/custom/v1beta/models/vendor%2Falt:streamGenerateContent'))
})

test('从客户端进入签发时带回原目标，明确开启转换，回读签发记录后只向抽屉传非敏感信息', async t => {
  const { firstRequestGuide } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const current = { ...team, models: [alias.publicModel], allowProtocolConversion: true }
  const item = { ...alias, protocols: ['anthropic-messages'], protocolSupport: [{ protocol: 'anthropic-messages', mode: 'converted' }] }
  const guide = firstRequestGuide('live', 'owner', team.id)
  const create = t.mock.method(api, 'createKey', async () => ({ id: recordId, apiKey: 'placeholder-secret' }))
  t.mock.method(api, 'listModels', async () => ({ items: [main, item], total: 2 }))
  api.listKeys.mock.mockImplementation(async () => [])
  const onNavigate = t.mock.fn()
  const panel = await mount(t, 'components/FirstRequestPanel', { team: current, guide, onNavigate })
  const rows = reactive([])
  const keys = await mount(t, 'components/KeyIssuePanel', { team: current, onChoice: panel.chooseClient })
  const drawer = await mount(t, 'components/ClientSetupPanel', {
    team: current, keys: rows, onChoice: panel.chooseClient, onCreate: keys.openCreate,
  })
  keys.setup = drawer
  panel.clientSetup = keys
  panel.openSoftware()
  await settle()
  drawer.choose('claude')
  drawer.createForModel()
  await settle()
  assert.equal(onNavigate.mock.callCount(), 0)
  assert.equal(keys.inSetup, false)
  assert.deepEqual(keys.issueTarget, { publicModel: alias.publicModel, protocol: 'anthropic-messages', client: 'claude' })
  assert.equal(keys.form.expirePreset, 'never')
  assert.deepEqual(keys.form.allowedModels, [alias.publicModel])
  assert.equal(keys.form.allowProtocolConversion, true)
  keys.form.allowProtocolConversion = false
  await keys.submitCreate()
  assert.equal(create.mock.callCount(), 0)
  keys.form.allowProtocolConversion = true
  const readback = { ...myKey, allowedModels: [alias.publicModel], protocolConversionEffective: true }
  api.listKeys.mock.mockImplementation(async () => [readback])
  await keys.submitCreate()
  assert.equal(create.mock.callCount(), 1)
  assert.equal(create.mock.calls[0].arguments[0].allowProtocolConversion, true)
  rows.push(keys.issuedRecord)
  const open = t.mock.method(drawer, 'open')
  const secret = keys.issuedSecret
  keys.review('setup')
  assert.equal(keys.issuedSecret.apiKey, 'placeholder-secret')
  assert.equal(open.mock.callCount(), 0)
  await keys.confirmLeave()
  assert.equal(keys.inSetup, true)
  assert.equal(secret.apiKey, '')
  assert.equal(keys.issuedSecret, null)
  assert.deepEqual(open.mock.calls[0].arguments, [[alias.publicModel], alias.publicModel, 'anthropic-messages', 'claude', recordId])
  assert.ok(!JSON.stringify(guide).includes('placeholder-secret'))
  assert.ok(!JSON.stringify(drawer.config).includes('placeholder-secret'))
  assert.ok(drawer.config.check.text.includes('/v1/models'))
  assert.ok(drawer.config.check.text.includes('-H @-'))
  assert.ok(drawer.config.check.text.startsWith('(\n  set +x\n  unset ZOOWAY_API_KEY\n'))
  assert.ok(drawer.config.check.text.includes('read -r -s'))
  assert.ok(drawer.config.check.text.endsWith('\n)'))
})

test('引导按账号、团队和实机或演示隔离，恢复仅使用本标签页的有效请求号', async t => {
  const { firstRequestGuide, manualLink } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  for (const kind of ['localStorage', 'sessionStorage']) {
    const storage = globalThis[kind]
    const data = new Map()
    globalThis[kind] = { getItem: k => data.get(k), setItem: (k, v) => data.set(k, v), removeItem: k => data.delete(k) }
    t.after(() => { globalThis[kind] = storage })
  }
  const current = () => firstRequestGuide('live', 'owner', team.id)
  assert.equal(firstRequestGuide('live', '', team.id), null)
  const guide = current()
  guide.remember('sk-' + 'x'.repeat(43))
  assert.equal(current().requestId, '')
  guide.remember(recordId)
  guide.skip()
  assert.equal(current().hidden, true)
  for (const separate of [firstRequestGuide('live', 'owner', other.id), firstRequestGuide('live', 'peer', team.id),
    firstRequestGuide('demo', 'owner', team.id)]) {
    assert.equal(separate.hidden, false)
    assert.equal(separate.requestId, '')
  }
  assert.ok(manualLink('first-bill').endsWith('/quickstart-api.zh-CN.md#first-bill'))
  language.setLocale('en')
  assert.ok(manualLink('support').endsWith('/quickstart-api.md#support'))
  current().resume()
  assert.equal(current().requestId, recordId)
  assert.equal(current().hidden, false)
  current().resume(true)
  assert.equal(current().requestId, '')
})

test('租户手册仅使用站点允许的链接，语言切换保留站点原文和独立支持入口', async () => {
  const { manualLink } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const { sanitizeSiteSettings } = await vite.ssrLoadModule('/src/utils/format.js')
  const url = '/tenant/guide?edition=2#start'
  const site = sanitizeSiteSettings({ tenantGuideUrl: url, supportUrl: '/help' })
  for (const lang of ['zh-CN', 'en']) {
    language.setLocale(lang)
    for (const chapter of ['first-request', 'first-bill', 'support']) {
      assert.equal(manualLink(chapter, site), url)
      assert.equal(manualLink(chapter, { ...site, hideTenantGuide: true }), '')
      assert.equal(manualLink(chapter, sanitizeSiteSettings({ tenantGuideUrl: '//example.invalid' })), '')
      assert.equal(manualLink(chapter, sanitizeSiteSettings({ tenantGuideUrl: '' })),
        'https://github.com/zooway-dev/zooway/blob/main/docs/quickstart-api' + (lang === 'en' ? '' : '.zh-CN') + '.md#' + chapter)
    }
    assert.equal(site.supportUrl, '/help')
  }
})

test('排障建议按明确的状态提供下一步，不能把 429、402 或外部原文当成确定原因', async () => {
  const { requestAdvice } = await vite.ssrLoadModule('/src/utils/supportReport.js')
  for (const [httpStatus, terms] of [[402, ['预算', '授信', '待查']], [429, ['并发', '频率', '待查']],
    [403, ['权限']], [504, ['结果和费用']], [503, ['无法确认']], [422, ['参数']]]) {
    const advice = requestAdvice({ httpStatus, code: 'not-for-tenants', endpointId: 'private-id' })
    for (const term of terms) assert.ok(advice.includes(term))
    assert.ok(!advice.includes('not-for-tenants') && !advice.includes('private-id'))
  }
  assert.ok(requestAdvice({ httpStatus: 200, code: 403 }).includes('权限'))
  assert.ok(requestAdvice({ httpStatus: 200, code: 'interrupted' }).includes('中断'))
  language.setLocale('en')
  assert.ok(requestAdvice({ httpStatus: 429 }).includes('unconfirmed'))
  assert.ok(requestAdvice({ code: 'unknown-vendor-message' }).includes('outcome is unconfirmed'))
})

test('首次使用按真实授权和本人有效 Key 选择下一步，指定别名建 Key 不自动签发', async t => {
  t.mock.method(api, 'listModels', async () => ({ items: [main, alias], total: 2 }))
  const keys = [
    { ...myKey, allowedModels: [main.publicModel], budgetUsed: '0.000000000000000001', budgetLimit: '0.000000000000000002' },
    { ...myKey, enabled: false }, { ...myKey, budgetUsed: '0.000000000000000002', budgetLimit: '0.000000000000000002' },
    { ...myKey, userId: 'peer' }, { ...myKey, teamId: other.id }, { ...myKey, expiresAt: '2001-01-01T00:00:00Z' },
  ]
  api.listKeys.mock.mockImplementation(async () => keys)
  const onNavigate = t.mock.fn()
  const onOpenPlayground = t.mock.fn()
  const create = t.mock.method(api, 'createKey', async () => ({}))
  const overview = await mount(t, 'components/FirstRequestPanel', { team, onNavigate, onOpenPlayground })
  assert.equal(onOpenPlayground.mock.callCount(), 0)
  overview.useModel()
  assert.deepEqual(onOpenPlayground.mock.calls[0].arguments, [{ publicModel: main.publicModel, keyId: recordId, protocol: 'openai-chat' }])
  const page = await mount(t, 'components/KeyIssuePanel', { team })
  overview.clientSetup = page
  overview.selectExample(alias.publicModel)
  overview.useModel()
  assert.equal(onNavigate.mock.callCount(), 0)
  assert.equal(page.issueTarget.publicModel, alias.publicModel)
  const listing = await mount(t, 'views/KeysView', { team, initialFilter: { model: alias.publicModel } })
  assert.equal(listing.guidedKeys.length, 0)
  const openCreate = t.mock.fn()
  listing.clientSetup = { openCreate }
  listing.createForModel()
  assert.deepEqual(openCreate.mock.calls[0].arguments, [{ publicModel: alias.publicModel }])
  page.form.name = 'draft'
  language.setLocale('en')
  assert.equal(page.form.name, 'draft')
  assert.equal(page.form.restrictModels, true)
  assert.deepEqual(page.form.allowedModels, [alias.publicModel])
  assert.equal(create.mock.callCount(), 0)
  api.listKeys.mock.mockImplementation(async () => { throw new Error('offline') })
  await overview.load()
  overview.useModel()
  assert.equal(overview.keyError, true)
  assert.equal(onNavigate.mock.callCount(), 0)
  assert.equal(page.form.name, 'draft')
})

test('首屏仅授权别名时按所选协议进入两条路径，无 Key、读取失败均可用团队身份，直到手动发送前不推理', async t => {
  const { firstRequestGuide } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const guide = firstRequestGuide('live', 'owner', team.id)
  const onlyAlias = { ...team, models: [alias.publicModel] }
  const item = { ...alias, protocols: ['openai-chat', 'openai-responses'] }
  const catalog = t.mock.method(api, 'listModels', async (query, id) => {
    assert.equal(query.byPublication, true)
    assert.equal(id, team.id)
    return { items: [main, item], total: 2 }
  })
  api.listKeys.mock.mockImplementation(async () => [])
  const create = t.mock.method(api, 'createKey', async () => ({}))
  const base = session.modelApiBase
  t.after(() => { session.modelApiBase = base })
  session.modelApiBase = 'https://inference.example.test/custom/'
  const onNavigate = t.mock.fn()
  const onOpenPlayground = t.mock.fn()
  const panel = await mount(t, 'components/FirstRequestPanel', { team: onlyAlias, guide, onNavigate, onOpenPlayground })
  assert.deepEqual(panel.snippetOptions.map(option => option.id), [alias.publicModel])
  panel.chooseTab('responses')
  language.setLocale('en')
  assert.ok(panel.snippetText.includes('https://inference.example.test/custom/v1/responses'))
  assert.ok(panel.snippetText.includes('"model": "vendor/alt"') && panel.snippetText.includes('$ZOOWAY_API_KEY'))
  panel.openOnline()
  const target = { publicModel: alias.publicModel, protocol: 'openai-responses' }
  assert.deepEqual(onOpenPlayground.mock.calls[0].arguments, [target])
  const playground = await mount(t, 'views/PlaygroundView', { team: onlyAlias, preset: onOpenPlayground.mock.calls[0].arguments[0], guide })
  assert.equal(playground.debugKey, false)
  assert.equal(playground.form.publicModel, alias.publicModel)
  assert.equal(playground.form.protocol, target.protocol)
  assert.ok(playground.form.userPrompt)
  assert.equal(playground.messages.length, 0)
  assert.equal(playground.ready, true)
  const drawer = await mount(t, 'components/ClientSetupPanel', { team: onlyAlias, onChoice: panel.chooseClient })
  panel.clientSetup = drawer
  panel.openSoftware()
  await settle()
  assert.ok(drawer.config.blocks[0].text.includes('/v1/responses'))
  assert.ok(drawer.config.blocks[0].text.includes('<YOUR_API_KEY>'))
  drawer.choose('claude')
  assert.equal(drawer.config.blocks.length, 0)
  drawer.choose('codex')
  assert.equal(guide.personal.client, 'codex')
  const issue = await mount(t, 'components/KeyIssuePanel', { team: onlyAlias })
  panel.clientSetup = issue
  panel.useModel()
  assert.equal(onNavigate.mock.callCount(), 0)
  assert.deepEqual(issue.issueTarget, { ...target, client: 'codex' })
  assert.equal(create.mock.callCount(), 0)
  assert.equal(guide.requestId, '')
  api.listKeys.mock.mockImplementationOnce(async () => { throw new Error('offline') })
  await panel.load()
  assert.equal(panel.keyError, true)
  panel.openOnline()
  assert.deepEqual(onOpenPlayground.mock.calls[1].arguments, [target])
  catalog.mock.mockImplementation(async () => ({ items: [{ ...item, protocols: ['openai-chat'] }], total: 1 }))
  await panel.load()
  assert.equal(panel.activeModel, '')
  assert.equal(panel.snippetText, '')
  panel.openOnline()
  assert.equal(onOpenPlayground.mock.callCount(), 2)
  const withdrawn = await mount(t, 'views/PlaygroundView', { team: onlyAlias, preset: target })
  assert.equal(withdrawn.form.protocol, '')
  assert.equal(withdrawn.ready, false)
})

test('首屏选择、跳过、调用与核账各自恢复，不把其他身份、模型、协议或过期回执当作本次交付', async t => {
  const { firstRequestGuide } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const local = new Map()
  const tab = new Map()
  for (const [name, data] of [['localStorage', local], ['sessionStorage', tab]]) {
    const old = globalThis[name]
    globalThis[name] = { getItem: key => data.get(key), setItem: (key, value) => data.set(key, value), removeItem: key => data.delete(key) }
    t.after(() => { globalThis[name] = old })
  }
  const restore = () => firstRequestGuide('live', 'owner', team.id)
  const guide = restore()
  const online = { publicModel: main.publicModel, protocol: 'openai-chat' }
  const software = { publicModel: alias.publicModel, protocol: 'openai-responses', client: 'codex' }
  const secret = 'sk-' + 'x'.repeat(43)
  guide.remember(recordId, 'playground', { ...online, userPrompt: 'private text', password: secret })
  guide.select(software)
  assert.equal(restore().playground.publicModel, main.publicModel)
  assert.equal(restore().selection.protocol, software.protocol)
  guide.remember(retiredId, 'personal', { ...software, apiKey: secret, keyId: myKey.id })
  guide.skip()
  assert.deepEqual([...local.values()], ['hidden'])
  const restored = restore()
  assert.equal(restored.hidden, true)
  assert.equal(restored.personal.client, 'codex')
  assert.equal(restored.playground.requestId, recordId)
  assert.equal(restored.personal.requestId, retiredId)
  assert.equal(restored.personal.checkedId, '')
  restored.resume()
  const receipt = {
    ...software, teamId: team.id, credentialKind: 'personal', keyId: '83888e66-1234-48e1-a809-234567890123',
    ready: true, delivered: true, requestId: retiredId, cacheHitTokens: 0, cacheMissTokens: 11, outputTokens: 9,
    saleAmount: '0.000000000000000001', saleCurrency: 'CNY', saleStatus: 'priced', holdState: 'settled',
  }
  const proof = t.mock.method(api, 'getRequestBilling', async (_, id) => id === retiredId ? receipt :
    { ...receipt, ...online, requestId: recordId, credentialKind: 'playground', keyId: undefined })
  t.mock.method(api, 'listModels', async () => ({ items: [main, alias], total: 2 }))
  const panel = await mount(t, 'components/FirstRequestPanel', { team, guide: restored })
  assert.equal(panel.activeModel, alias.publicModel)
  assert.deepEqual(panel.pathLinks.map(link => link.delivered), [false, true])
  assert.deepEqual(panel.pathLinks.map(link => link.checked), [false, false])
  for (const change of [{ delivered: false }, { credentialKind: 'playground' }, { keyId: '' }, { teamId: other.id },
    { requestId: recordId }, { protocol: null }, { protocol: 'openai-chat' }, { publicModel: main.publicModel },
    { saleStatus: 'awaiting_usage' }, { holdState: 'held' }, { ready: false }]) {
    restored.confirm({ ...receipt, ...change })
    assert.equal(restored.personal.checkedId, '')
  }
  restored.confirm(receipt)
  assert.equal(restored.hidden, false)
  assert.deepEqual(panel.pathLinks.map(link => link.checked), [false, true])
  assert.equal(restore().personal.checkedId, retiredId)
  assert.equal(restore().playground.checkedId, '')
  panel.chooseModel(main.publicModel)
  assert.deepEqual(panel.pathLinks.map(link => link.delivered), [true, false])
  panel.chooseModel(alias.publicModel)
  proof.mock.mockImplementation(async () => ({ ready: false }))
  await panel.load()
  assert.deepEqual(panel.pathLinks.map(link => link.checked), [false, false])
  const persisted = JSON.stringify([...tab])
  for (const value of [secret, 'private text', receipt.keyId, receipt.saleAmount, 'delivered', 'credentialKind']) {
    assert.ok(!persisted.includes(value))
  }
  const demo = firstRequestGuide('demo', 'owner', team.id)
  assert.equal(demo.requestId, '')
  demo.remember(recordId, 'personal', online)
  assert.equal(JSON.stringify([...tab]), persisted)
  assert.equal(firstRequestGuide('live', 'another', team.id).requestId, '')
  assert.equal(firstRequestGuide('live', 'owner', other.id).requestId, '')
  restored.resume(true)
  await nextTick()
  assert.equal(panel.activeModel, main.publicModel)
  assert.equal(panel.pathLinks.length, 0)
  assert.equal(restore().playground.requestId, '')
  assert.equal(restore().personal.requestId, '')
})

test('软件接入切换调用名或协议后能核对新请求，重选原目标和在线体验记录不受影响', async t => {
  const { firstRequestGuide } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const guide = firstRequestGuide('live', 'owner', team.id)
  const original = { publicModel: alias.publicModel, protocol: 'openai-chat' }
  const receipt = {
    ...original, requestId: recordId, teamId: team.id, credentialKind: 'personal', keyId: myKey.id,
    delivered: true, ready: true, saleStatus: 'priced', saleAmount: '0.000168', saleCurrency: 'CNY',
    holdState: 'settled', cacheHitTokens: 0, cacheMissTokens: 100, outputTokens: 12,
  }
  const onlineId = '018b160e-05d1-7ac0-bb95-a11123456787'
  guide.remember(onlineId, 'playground', original)
  t.mock.method(api, 'getBillingPage', async () => ({ items: [], total: 0 }))
  const read = t.mock.method(api, 'getRequestBilling', async () => receipt)
  for (const change of [{ publicModel: main.publicModel }, { protocol: 'openai-responses' }]) {
    guide.remember(recordId, 'personal', original)
    guide.confirm(receipt)
    guide.choose('personal', original)
    assert.equal(guide.personal.checkedId, recordId)
    guide.choose('personal', { ...original, ...change })
    const previous = await mount(t, 'views/BillingView', { team, guide, initialFilter: { requestId: recordId } })
    assert.equal(previous.canConfirm, false)
    assert.equal(guide.personal.checkedId, '')
    read.mock.mockImplementationOnce(async () => ({ ...receipt, ...change, requestId: retiredId }))
    const next = await mount(t, 'views/BillingView', { team, guide, initialFilter: { requestId: retiredId } })
    assert.equal(next.canConfirm, true)
    guide.confirm(next.linkedReceipt)
    assert.equal(guide.personal.checkedId, retiredId)
    assert.equal(guide.playground.requestId, onlineId)
  }
})

test('切换账号和团队后忽略迟到的授权、Key 与签发响应，清空旧密钥', async t => {
  const current = reactive({ ...team })
  const catalog = t.mock.method(api, 'listModels', async () => ({ items: [main], total: 1 }))
  api.listKeys.mock.mockImplementation(async () => [myKey])
  const panel = await mount(t, 'components/FirstRequestPanel', { team: current })
  const keys = await mount(t, 'components/KeyIssuePanel', { team: current })
  const playground = await mount(t, 'views/PlaygroundView', { team: current, preset: { keyId: myKey.id } })
  const secret = 'sk-' + 'x'.repeat(43)
  playground.modelKey = secret
  keys.openCreate()
  keys.form.name = 'temporary'
  let releaseModels, releaseKeys, releaseCreate
  t.mock.method(api, 'createKey', () => new Promise(resolve => { releaseCreate = resolve }))
  const pending = keys.submitCreate()
  catalog.mock.mockImplementationOnce(() => new Promise(resolve => { releaseModels = resolve }))
  api.listKeys.mock.mockImplementationOnce(() => new Promise(resolve => { releaseKeys = resolve }))
  const old = panel.load()
  Object.assign(current, other)
  session.user = { id: 'peer', teams: [other] }
  await settle()
  releaseModels({ items: [alias], total: 1 })
  releaseKeys([myKey])
  releaseCreate({ id: recordId, apiKey: secret })
  await Promise.all([pending, old])
  assert.equal(keys.issuedSecret, null)
  assert.equal(playground.modelKey, '')
  assert.equal(playground.debugKey, false)
  assert.equal(panel.activeModel, main.publicModel)
  assert.deepEqual(panel.keys, [])
  assert.equal(panel.snippetError, false)
  assert.equal(panel.keyError, false)
})

test('演示预置账单按真实示例状态核对，预付结清、后付无冻结，待核或缺失状态不通过', async t => {
  const { createDemoState } = await vite.ssrLoadModule('/src/api/demoData.js')
  session.mode = 'demo'
  session.demo = createDemoState()
  session.user = session.demo.me
  t.mock.method(api, 'getBillingPage', async () => ({ items: [], total: 0 }))
  for (const [id, rows] of Object.entries(session.demo.billingRequests)) {
    const prepaid = session.demo.wallets[id].billingMode === 'PREPAID'
    const current = { ...team, id, billingMode: session.demo.wallets[id].billingMode }
    let confirmed = 0
    for (const row of rows) {
      const page = await mount(t, 'views/BillingView', { team: current, initialFilter: { requestId: row.requestId } })
      const expected = prepaid ? (row.status === 'priced' ? 'settled' : 'held') : 'none'
      assert.equal(page.linkedReceipt.holdState, expected)
      assert.equal(page.linkedReceipt.saleAmount, row.amount)
      assert.equal(page.canConfirm, row.status === 'priced' && row.outputTokens != null)
      if (page.canConfirm) confirmed++
    }
    assert.equal(confirmed, prepaid ? 2 : 1)
    const item = rows.find(row => row.outputTokens != null)
    delete item.holdState
    const page = await mount(t, 'views/BillingView', { team: current, initialFilter: { requestId: item.requestId } })
    assert.equal(page.linkedReceipt.holdState, undefined)
    assert.equal(page.canConfirm, false)
  }
  const [teamId, rows] = Object.entries(session.demo.billingRequests)[0]
  session.user = { ...session.demo.me, id: 'peer' }
  assert.deepEqual(await api.getRequestBilling(teamId, rows[0].requestId), { ready: false })
})

test('演示预置扣款逐笔匹配同团队账单，冻结中的示例不算实扣', async () => {
  const { createDemoState } = await vite.ssrLoadModule('/src/api/demoData.js')
  const { wallets, billingRequests } = createDemoState()
  const checked = new Set()
  for (const [teamId, wallet] of Object.entries(wallets)) {
    const times = wallet.entries.map(entry => Date.parse(entry.createdAt))
    assert.deepEqual(times, [...times].sort((a, b) => b - a))
    for (const debit of wallet.entries.filter(entry => entry.kind === 'sale')) {
      const bill = billingRequests[teamId].find(row => row.requestId === debit.requestId)
      assert.equal(bill.holdState, 'settled')
      assert.equal(bill.currency, wallet.currency)
      assert.equal(debit.amount, '-' + bill.amount)
      assert.equal(checked.has(bill.requestId), false)
      checked.add(bill.requestId)
    }
    for (const bill of billingRequests[teamId]) {
      assert.equal(checked.has(bill.requestId), wallet.billingMode === 'PREPAID' && bill.status === 'priced')
    }
  }
  assert.equal(checked.size, 4)
})

test('预付演示仅以原请求号关联实扣与冻结，缺少流水时保留原号并禁止确认', async () => {
  const { createDemoState } = await vite.ssrLoadModule('/src/api/demoData.js')
  const { requestChargeState } = await vite.ssrLoadModule('/src/utils/format.js')
  const { reviewableReceipt } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  session.mode = 'demo'
  session.demo = createDemoState()
  session.user = session.demo.me
  const member = session.user.teams.find(item => item.billingMode === 'PREPAID')
  const wallet = session.demo.wallets[member.id]
  const index = wallet.entries.findIndex(entry => entry.kind === 'sale')
  const requestId = wallet.entries[index].requestId
  const charged = await api.getRequestBilling(member.id, requestId)
  assert.equal(requestChargeState(charged), 'debited')
  assert.equal(reviewableReceipt(charged, member.id, requestId), true)
  assert.equal(charged.holdAmount, '-1')
  wallet.entries.splice(index, 1)
  const pending = await api.getRequestBilling(member.id, requestId)
  assert.equal(pending.requestId, requestId)
  assert.equal(pending.debitedAmount, '-1')
  assert.equal(requestChargeState(pending), 'awaiting_debit')
  assert.equal(reviewableReceipt(pending, member.id, requestId), false)
})

test('手动演示预付试调只记一笔同请求扣款，已结清冻结不占用余额，重查不再次扣款', async t => {
  const { createDemoState } = await vite.ssrLoadModule('/src/api/demoData.js')
  const { addDecimalStrings } = await vite.ssrLoadModule('/src/utils/format.js')
  session.mode = 'demo'
  session.demo = createDemoState()
  session.user = session.demo.me
  const member = session.user.teams.find(item => item.billingMode === 'PREPAID')
  const wallet = session.demo.wallets[member.id]
  const { balance, available, reserved } = wallet
  const model = { ...main, publicModel: member.models[0] }
  t.mock.method(api, 'listModels', async () => ({ items: [model], total: 1 }))
  const page = await mount(t, 'views/PlaygroundView', { team: member })
  page.form.stream = false
  await page.runTest()
  const { requestId, charge } = page.lastMeta
  assert.equal(charge.debitedAmount, '0.0005')
  assert.equal(charge.holdAmount, '0.01')
  assert.equal(charge.holdState, 'settled')
  assert.deepEqual(await api.getRequestBilling(member.id, requestId), charge)
  const debits = wallet.entries.filter(entry => entry.requestId === requestId)
  assert.equal(debits.length, 1)
  assert.equal(debits[0].amount, '-0.0005')
  assert.equal(wallet.balance, addDecimalStrings(balance, '-0.0005'))
  assert.equal(wallet.available, addDecimalStrings(available, '-0.0005'))
  assert.equal(wallet.reserved, reserved)
})

test('本人回执独立于团队分页，待核、冻结、未见回执和未知用量不标记完成', async t => {
  const onNavigate = t.mock.fn()
  const remember = t.mock.fn()
  const charge = {
    teamId: team.id, credentialKind: 'personal', keyId: recordId, publicModel: main.publicModel,
    delivered: true, protocol: 'openai-chat', saleCurrency: 'CNY',
    ready: true, requestId: recordId, saleAmount: '0.0000000001', saleStatus: 'priced', holdState: 'settled',
    cacheHitTokens: 0, cacheMissTokens: 4, cacheWriteTokens: 0, outputTokens: 7,
  }
  t.mock.method(api, 'getBillingPage', async () => ({ items: [], total: 0 }))
  const read = t.mock.method(api, 'getRequestBilling', async () => charge)
  const page = await mount(t, 'views/BillingView', { team, onNavigate, guide: { remember }, initialFilter: { requestId: recordId } })
  assert.deepEqual(read.mock.calls[0].arguments, [team.id, recordId])
  assert.deepEqual(remember.mock.calls[0].arguments, [recordId])
  assert.equal(page.canConfirm, true)
  for (const changes of [{ holdState: 'review' }, { holdState: 'held' }, { saleStatus: 'awaiting_usage' }, { saleAmount: '-1' },
    { outputTokens: -1 }, { ready: false }, { requestId: retiredId }]) {
    read.mock.mockImplementationOnce(async () => ({ ...charge, ...changes }))
    await page.loadLinkedReceipt()
    assert.equal(page.canConfirm, false)
  }
  assert.deepEqual(page.linkedReceipt, { ready: false })
  page.lookupId = 'sk-' + 'x'.repeat(43)
  page.lookupBill()
  assert.equal(onNavigate.mock.callCount(), 0)
  page.lookupId = ' ' + retiredId + ' '
  page.lookupBill()
  const [view, query] = onNavigate.mock.calls[0].arguments
  assert.equal(view, 'billing')
  assert.equal(query.requestId, retiredId)
  assert.equal(query.from, page.windowSpec.from)
})

test('首屏粘贴请求号直达本人核账，成员两条路径分别确认、收起和重开，迟到账单不能替换原请求', async t => {
  const { firstRequestGuide } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const guide = firstRequestGuide('live', 'owner', team.id)
  const target = { publicModel: alias.publicModel, protocol: alias.protocols[0] }
  const amount = '0.000000000000000001'
  const paid = {
    ...target, teamId: team.id, credentialKind: 'personal', keyId: recordId, requestId: retiredId,
    delivered: true, ready: true, acceptedAt: '2026-06-02T23:59:59Z', billingMode: 'PREPAID',
    saleStatus: 'priced', saleAmount: amount, saleCurrency: 'USD', debitedAmount: amount, debitedCurrency: 'USD',
    holdState: 'none', cacheHitTokens: 0, cacheMissTokens: 7, outputTokens: 3,
  }
  const online = { ...paid, credentialKind: 'playground', requestId: recordId }
  guide.choose('playground', target, recordId)
  guide.confirm(online)
  t.mock.method(api, 'listModels', async () => ({ items: [alias], total: 1 }))
  t.mock.method(api, 'getBillingPage', async () => ({ items: [], total: 0 }))
  const read = t.mock.method(api, 'getRequestBilling', async (_, id) => id === recordId ? online : paid)
  const onNavigate = t.mock.fn()
  const panel = await mount(t, 'components/FirstRequestPanel', { team, guide, onNavigate })
  assert.equal(panel.onlineGuide, false)
  assert.equal(panel.personalGuide, true)
  panel.lookupId = 'sk-' + 'x'.repeat(43)
  panel.lookupBill()
  assert.equal(onNavigate.mock.callCount(), 0)
  panel.lookupId = ' ' + retiredId + ' '
  panel.lookupBill()
  assert.deepEqual(onNavigate.mock.calls[0].arguments, ['billing', { requestId: retiredId }])
  const initialFilter = reactive({ requestId: retiredId })
  const bill = await mount(t, 'views/BillingView', { team, guide, initialFilter })
  assert.equal(bill.canConfirm, true)
  assert.equal(bill.guideCollapsed, false)
  guide.confirm(bill.linkedReceipt)
  assert.equal(bill.guideCollapsed, true)
  assert.equal(guide.collapsed('playground', target), true)
  assert.equal(guide.collapsed('personal', { ...target, protocol: 'openai-chat' }), false)
  guide.resume()
  assert.equal(bill.guideCollapsed, false)
  assert.equal(guide.collapsed('playground', target), false)
  let release
  read.mock.mockImplementationOnce(() => new Promise(resolve => { release = resolve }))
  const stale = bill.loadLinkedReceipt()
  initialFilter.requestId = recordId
  await settle()
  release(paid)
  await stale
  assert.equal(bill.linkedReceipt.requestId, recordId)
  assert.equal(guide.personal.checkedId, retiredId)
  assert.equal(guide.playground.checkedId, recordId)
})

test('新会话粘贴在线体验请求号只恢复该路径，模型授权撤回不丢原账单，冲突回执不覆盖个人 Key', async t => {
  const { firstRequestGuide } = await vite.ssrLoadModule('/src/utils/firstRequest.js')
  const guide = firstRequestGuide('live', 'owner', team.id)
  const target = { publicModel: alias.publicModel, protocol: alias.protocols[0] }
  const receipt = {
    ...target, teamId: team.id, requestId: recordId, credentialKind: 'playground', delivered: true, ready: true,
    billingMode: 'POSTPAID', acceptedAt: '2026-06-02T23:59:59Z', holdState: 'none', saleStatus: 'priced',
    saleCurrency: 'USD', saleAmount: '0.0002', debitedAmount: '-1', debitedCurrency: '',
    cacheHitTokens: 0, cacheMissTokens: 1, outputTokens: 2,
  }
  guide.select(target)
  guide.remember(recordId)
  t.mock.method(api, 'getBillingPage', async () => ({ items: [], total: 0 }))
  const read = t.mock.method(api, 'getRequestBilling', async () => receipt)
  const initialFilter = reactive({ requestId: recordId })
  const bill = await mount(t, 'views/BillingView', { team: { ...team, models: [] }, guide, initialFilter })
  assert.equal(bill.canConfirm, true)
  guide.confirm(bill.linkedReceipt)
  assert.equal(guide.playground.checkedId, recordId)
  assert.equal(guide.personal.requestId, '')
  guide.select({ publicModel: main.publicModel, protocol: main.protocols[0] })
  guide.remember(retiredId)
  initialFilter.requestId = retiredId
  read.mock.mockImplementation(async () => ({ ...receipt, requestId: retiredId }))
  await settle()
  assert.equal(bill.canConfirm, false)
  assert.ok(bill.receiptHint.includes('仅供查阅'))
  assert.equal(guide.playground.checkedId, recordId)
  guide.choose('personal', target, retiredId)
  await bill.loadLinkedReceipt()
  assert.equal(bill.canConfirm, false)
  assert.equal(guide.personal.requestId, retiredId)
  assert.equal(guide.personal.checkedId, '')
  assert.equal(guide.playground.requestId, recordId)
})

test('指定 Key 试调只采用本人记录中的限制，禁用、过期、超预算和授权不符时不执行模型请求', async t => {
  const currentKey = reactive({ ...myKey, enabled: false })
  api.listKeys.mock.mockImplementation(async () => [{ ...myKey, userId: 'peer' }, currentKey])
  t.mock.method(api, 'listModels', async () => ({ items: [alias], total: 1 }))
  const page = await mount(t, 'views/PlaygroundView', { team, preset: { keyId: recordId, publicModel: alias.publicModel } })
  assert.deepEqual(api.listKeys.mock.calls[0].arguments, [{ teamId: team.id, scope: 'own' }])
  page.modelKey = 'sk-' + 'a'.repeat(43)
  for (const [change, reason] of [
    [{}, '停用'],
    [{ enabled: true, expiresAt: '2020-01-01T00:00:00Z' }, '过期'],
    [{ expiresAt: null, budgetLimit: '1.00000000001', budgetUsed: '1.00000000001' }, '预算'],
    [{ budgetUsed: '1.00000000000', allowedModels: [main.publicModel] }, '未授权'],
  ]) {
    Object.assign(currentKey, change)
    assert.ok(page.keyNotice.includes(reason))
    assert.equal(page.ready, false)
    await page.runTest()
  }
  currentKey.allowedModels = [alias.publicModel]
  assert.equal(page.ready, true)
  assert.equal(page.messages.length, 0)
})

test('指定 Key 清空或更换模型、团队、登录会话均取消验权，迟到的成功结果不跨目标', async t => {
  t.mock.method(api, 'listModels', async () => ({ items: [main, alias], total: 2 }))
  const current = reactive({ ...team })
  const page = await mount(t, 'views/PlaygroundView', { team: current })
  let finish
  const calls = t.mock.method(globalThis, 'fetch', () => new Promise(resolve => { finish = resolve }))
  const changes = [
    () => { page.modelKey = '' },
    () => { page.form.publicModel = alias.publicModel },
    () => { Object.assign(current, other) },
    () => { session.authRevision++ },
  ]
  for (const change of changes) {
    if (!page.debugKey) page.toggleDebugKey()
    page.modelKey = 'sk-' + 'a'.repeat(43)
    const pending = page.checkAccess()
    const [url, { signal }] = calls.mock.calls.at(-1).arguments
    assert.equal(url, '/gateway/v1/models')
    assert.equal(signal.aborted, false)
    change()
    finish(Response.json({ data: [{ id: main.publicModel }, { id: alias.publicModel }] }))
    await pending
    await settle()
    assert.equal(signal.aborted, true)
    assert.equal(page.accessResult, '')
    assert.equal(page.checkingAccess, false)
    if (!page.debugKey) assert.equal(page.modelKey, '')
  }
  assert.equal(calls.mock.callCount(), changes.length)
})

test('未加入团队和无模型可用时，手动刷新重新读取授权，不自动签发或发起推理', async t => {
  session.user.teams = []
  session.activeTeamId = ''
  for (const method of ['getSiteSettings', 'getPublicSettings', 'listAnnouncements', 'unreadInboxCount']) {
    t.mock.method(api, method, async () => undefined)
  }
  const fetchMe = t.mock.method(api, 'fetchMe', async () => session.user)
  const app = await mount(t, 'App')
  assert.equal(app.teamOptions.length, 0)
  const empty = reactive({ ...team, models: [] })
  fetchMe.mock.mockImplementationOnce(async () => {
    session.user.teams = [empty]
    session.activeTeamId = team.id
    return session.user
  })
  await app.refreshTeams()
  assert.equal(app.activeTeam.id, team.id)
  const overview = await mount(t, 'views/OverviewView', { team: empty })
  const models = t.mock.method(api, 'listModels', async () => ({ items: [alias], total: 1 }))
  const panel = await mount(t, 'components/FirstRequestPanel', { team: empty })
  assert.equal(panel.activeModel, '')
  assert.equal(models.mock.callCount(), 0)
  fetchMe.mock.mockImplementationOnce(async () => {
    empty.models = [alias.publicModel]
    return session.user
  })
  await overview.refresh()
  await settle()
  assert.equal(panel.activeModel, alias.publicModel)
  assert.equal(models.mock.callCount(), 1)
})

test('仅在预付钱包币种、可用档位和渠道要求匹配时提供在线充值', async t => {
  t.mock.method(api, 'getBillingPage', async () => ({ items: [], total: 0 }))
  api.getWallet.mock.mockImplementation(async () => ({ billingMode: 'PREPAID', currency: 'USD' }))
  const offer = { currency: 'USD', mode: 'fixed', creemProductId: 'fixture' }
  const options = { channels: [{ channel: 'creem', currencies: ['USD'] }], offers: [offer] }
  const read = t.mock.method(api, 'getRechargeOptions', async () => options)
  const page = await mount(t, 'views/BillingView', { team })
  assert.equal(page.canRecharge, false)
  session.user.email = 'member@example.invalid'
  assert.equal(page.canRecharge, true)
  for (const change of [{ currency: 'CNY' }, { enabled: false }, { creemProductId: '' }]) {
    read.mock.mockImplementationOnce(async () => ({ ...options, offers: [{ ...offer, ...change }] }))
    await page.load()
    assert.equal(page.canRecharge, false)
  }
  read.mock.mockImplementationOnce(async () => { throw new Error('offline') })
  await page.load()
  assert.equal(page.canRecharge, false)
})

test('监控搜索仅匹配名称和脱敏前缀，保留已选 Key 和时间，切团队清空', async t => {
  const current = reactive({ ...team })
  const ownedKeys = [
    myKey, { ...myKey, id: retiredId, name: 'Media', keyPrefix: 'masked-7890', apiKey: 'not-indexed' },
    { ...myKey, teamId: other.id }, { ...myKey, userId: 'peer' },
  ]
  const read = t.mock.method(api, 'getKeyScopedAnalytics', async () => ({ supported: true, ownedKeys, data: {} }))
  const page = await mount(t, 'views/MonitoringView', { team: current })
  const initialRange = { ...page.timeRange }
  assert.equal(page.ownedKeys.length, 2)
  page.keyQuery = 'not-indexed'
  assert.equal(page.filteredKeys.length, 0)
  page.keyQuery = ' stuDIO '
  page.searchKey({ key: 'Enter', isComposing: true })
  assert.equal(read.mock.callCount(), 1)
  page.searchKey({ key: 'Enter' })
  page.keyQuery = '7890'
  assert.deepEqual(page.filteredKeys.map(k => k.id), [retiredId])
  page.searchKey({ key: 'Enter' })
  language.setLocale('en')
  await settle()
  assert.deepEqual(read.mock.calls.at(-1).arguments[1].keyIds, [recordId, retiredId])
  page.searchKey({ key: 'Escape' })
  assert.equal(page.keyQuery, '')
  assert.deepEqual(page.timeRange, initialRange)
  Object.assign(current, other)
  await settle()
  assert.deepEqual(page.selectedKeyIds, [])
})

test('推理筛选只建议本人 Key，按历史 ID 搜索时重置页码，换条件和团队后拒收旧回包', async t => {
  session.user.showInferenceLogs = true
  api.listKeys.mock.mockImplementation(async () => [myKey, { ...myKey, userId: 'peer' }, { ...myKey, teamId: other.id }])
  const list = t.mock.method(api, 'listInferenceLogs', async () => ({ items: [{ requestId: 'old' }], total: 63 }))
  const current = reactive({ ...team })
  const page = await mount(t, 'views/InferenceLogsView', { team: current })
  await settle()
  assert.deepEqual(page.logKeyOptions.map(item => item.id), ['', recordId, 'history'])
  assert.equal(page.logsTotal, 63)
  page.logsPage = 2
  let release
  list.mock.mockImplementationOnce(() => new Promise(done => { release = done }))
  const pending = page.loadLogs()
  page.selectLogKey('history')
  assert.equal(page.logsPage, 1)
  assert.equal(page.logsTotal, 0)
  assert.deepEqual(page.logsItems, [])
  page.filters.logKeyId = 'sk-' + 'x'.repeat(43)
  await page.loadLogs()
  assert.equal(list.mock.callCount(), 2)
  Object.assign(page.filters, { publicModel: ' old-model ', logKeyId: retiredId.toUpperCase(), outcome: 'error' })
  list.mock.mockImplementationOnce(async () => ({ items: [{ requestId: 'filtered' }], total: 1 }))
  await page.loadLogs()
  const [scope, params] = list.mock.calls.at(-1).arguments
  assert.deepEqual([scope, params.page, params.publicModel, params.keyId, params.outcome], [team.id, 1, 'old-model', retiredId, 'error'])
  release({ items: [{ requestId: 'late' }], total: 63 })
  await pending
  assert.deepEqual(page.logsItems, [{ requestId: 'filtered' }])
  assert.equal(page.logsTotal, 1)
  Object.assign(current, other)
  await settle()
  const [newScope, reset] = list.mock.calls.at(-1).arguments
  assert.deepEqual([newScope, reset.page, reset.publicModel, reset.keyId, reset.outcome], [other.id, 1, '', '', ''])
  assert.equal(page.historicalKey, false)
})

test('归档仅建议本人有权 Key，手填已撤销 ID 时作废旧游标和迟到响应', async t => {
  api.listKeys.mock.mockImplementation(async () => [myKey, { ...myKey, teamId: other.id }, { ...myKey, userId: 'peer' }])
  const read = t.mock.method(api, 'listArchives', async () => ({ items: [], nextCursor: 'next' }))
  const page = await mount(t, 'views/InferenceLogsView', { team })
  page.tab = 'archives'
  await settle()
  assert.deepEqual(page.archiveKeyOptions.map(k => k.id), ['', recordId])
  assert.equal(page.archivesNextCursor, 'next')
  let release
  read.mock.mockImplementationOnce(() => new Promise(resolve => { release = resolve }))
  const pending = page.loadArchives(false)
  page.filters.archiveKeyId = retiredId.toUpperCase()
  assert.equal(page.archivesNextCursor, null)
  await page.loadArchives()
  assert.equal(read.mock.calls.at(-1).arguments[1].keyId, retiredId)
  assert.equal(read.mock.calls.at(-1).arguments[1].after, '0')
  release({ items: [{ id: 'stale' }] })
  await pending
  assert.deepEqual(page.archivesItems, [])
  page.filters.archiveKeyId = 'sk-' + 'x'.repeat(43)
  await page.loadArchives()
  assert.equal(read.mock.callCount(), 3)
})

test('团队审计仅建议本页已读门户操作人，允许历史用户 ID，撤销权限后丢弃迟到结果', async t => {
  const current = reactive({ ...team, teamAdmin: true })
  const actor = { teamId: team.id, actorType: 'portal_user', userId: recordId }
  const items = [actor, actor, { ...actor, teamId: other.id, userId: retiredId }, { ...actor, actorType: 'operator', userId: retiredId }]
  const read = t.mock.method(api, 'listTeamAuditLogs', async () => ({ items }))
  const page = await mount(t, 'views/TeamAuditView', { team: current })
  assert.deepEqual(page.actorOptions, [{ id: recordId }])
  assert.equal(page.targetLabel('user'), '用户')
  assert.equal(page.targetLabel('team_member'), '团队成员')
  assert.equal(page.targetLabel('api_key'), 'API Key')
  assert.equal(page.targetLabel('business_pool'), '路由池')
  assert.equal(page.targetLabel('redemption'), '兑换码')
  assert.equal(page.targetLabel('future_kind'), 'future_kind')
  page.filter.userId = 'invalid'
  page.submitSearch()
  assert.equal(read.mock.callCount(), 1)
  page.filter.userId = retiredId
  let release
  read.mock.mockImplementationOnce(() => new Promise(resolve => { release = resolve }))
  const pending = page.load()
  assert.equal(read.mock.calls.at(-1).arguments[1].userId, retiredId)
  current.teamAdmin = false
  await nextTick()
  release({ items })
  await pending
  assert.deepEqual(page.items, [])
  assert.deepEqual(page.actorOptions, [])
  assert.equal(page.filter.userId, '')
  assert.equal(read.mock.callCount(), 2)
})

function modalFixture() {
  return {
    open: false, opens: 0,
    showModal() { this.open = true; this.opens++ },
    close() { this.open = false },
  }
}

test('模型详情直接签发沿用原窗、渠道和协议，取消后焦点回原操作，未授权时不打开签发', async t => {
  const current = reactive({ ...team, models: [...team.models] })
  const card = { ...alias, category: 'chat' }
  t.mock.method(api, 'listModels', async () => ({ items: [card], total: 1 }))
  const navigate = t.mock.fn()
  const page = await mount(t, 'views/ModelsView', { team: current, onNavigate: navigate })
  const focus = t.mock.fn()
  const create = t.mock.fn()
  page.detailDialog = { ...modalFixture(), body: { ownerDocument: { activeElement: { focus } } } }
  page.issuePanel = { openCreate: create, reset() {} }
  page.openDetail(card)
  page.issueSelectedModel()
  await nextTick()
  assert.equal(page.detailDialog.opens, 1)
  assert.equal(page.issuingKey, true)
  assert.equal(create.mock.calls[0].arguments[0].publicModel, alias.publicModel)
  assert.equal(create.mock.calls[0].arguments[0].protocol, 'openai-responses')
  page.backToDetail()
  await nextTick()
  assert.equal(page.detailDialog.open, true)
  assert.equal(page.detailCodeTab, 'responses')
  assert.equal(focus.mock.callCount(), 1)
  current.models = [main.publicModel]
  page.issueSelectedModel()
  await nextTick()
  assert.equal(create.mock.callCount(), 1)
  assert.equal(navigate.mock.callCount(), 0)
})

test('游客取消登录仍在原详情，登录后先读当前团队发布名，复核通过才打开表单', async t => {
  session.user = null
  const card = { ...main, category: 'chat' }
  t.mock.method(api, 'listModels', async () => ({ items: [card], total: 1 }))
  const read = t.mock.method(api, 'getModelDetail', async () => card)
  const page = await mount(t, 'views/ModelsView', { team })
  const login = t.mock.fn()
  const create = t.mock.fn()
  page.detailDialog = modalFixture()
  page.loginPanel = { openLogin: login }
  page.issuePanel = { openCreate: create, reset() {} }
  page.openDetail(card)
  page.issueSelectedModel()
  await nextTick()
  assert.equal(login.mock.callCount(), 1)
  await page.finishLogin(false)
  assert.equal(page.detailDialog.open, true)
  assert.equal(page.selected.publicModel, main.publicModel)
  assert.equal(read.mock.callCount(), 0)
  page.issueSelectedModel()
  await nextTick()
  session.user = { id: 'owner', teams: [team] }
  await page.finishLogin(true)
  await settle()
  assert.deepEqual(read.mock.calls[0].arguments, [main.publicModel, team.id])
  assert.equal(create.mock.callCount(), 1)
  assert.equal(page.detailDialog.opens, 1)
})

test('推理详情内查归档和单笔费用不改筛选，切区或换请求时丢弃旧回包，收起后焦点返回', async t => {
  session.user.showInferenceLogs = true
  const focus = t.mock.fn()
  t.mock.method(api, 'listInferenceLogs', async () => ({ items: [] }))
  t.mock.method(api, 'getInferenceLog', async (teamId, requestId) => ({ requestId, publicModel: main.publicModel, events: [{}] }))
  const archives = t.mock.method(api, 'listArchives', async () => ({
    items: [{ requestId: recordId, teamId: team.id }, { requestId: recordId, teamId: other.id }, { requestId: retiredId }],
    nextCursor: 'cursor',
  }))
  const bill = { requestId: recordId, teamId: team.id, ready: true }
  const billing = t.mock.method(api, 'getRequestBilling', async () => bill)
  const page = await mount(t, 'views/InferenceLogsView', { team })
  page.detailDialog = { ...modalFixture(), body: { ownerDocument: { activeElement: { focus } } } }
  page.filters.archiveRequestId = retiredId
  page.filters.archiveKeyId = recordId
  await page.openDetail(recordId)
  await page.toggleRelated('archives')
  assert.equal(page.relatedItems.length, 1)
  assert.equal(page.relatedCursor, 'cursor')
  assert.equal(page.filters.archiveRequestId, retiredId)
  assert.equal(page.filters.archiveKeyId, recordId)
  assert.equal(page.tab, 'logs')
  let release
  archives.mock.mockImplementationOnce(() => new Promise(done => { release = done }))
  const more = page.readRelated(true)
  assert.equal(archives.mock.calls.at(-1).arguments[1].after, 'cursor')
  await page.toggleRelated('billing')
  release({ items: [{ requestId: recordId, teamId: team.id }] })
  await more
  assert.deepEqual(page.relatedItems, [])
  assert.deepEqual(page.receipt, bill)
  for (const changed of [{ teamId: other.id }, { requestId: retiredId }, { ready: false }]) {
    billing.mock.mockImplementationOnce(async () => ({ ...bill, ...changed }))
    await page.readRelated()
    assert.equal(page.receipt, null)
  }
  page.cancelRelated()
  await nextTick()
  assert.equal(page.related, '')
  assert.equal(focus.mock.callCount(), 1)
  assert.equal(page.detailDialog.open, true)
  billing.mock.mockImplementationOnce(() => new Promise(done => { release = done }))
  const pending = page.toggleRelated('billing')
  await page.openDetail(retiredId)
  release(bill)
  await pending
  assert.equal(page.detailDialog.opens, 1)
  assert.equal(page.detailState.requestId, retiredId)
  assert.equal(page.receipt, null)
  session.user.showInferenceLogs = false
  assert.equal(page.detailDialog.open, false)
  assert.deepEqual(page.detailState.events, [])
  assert.equal(page.detailState.requestId, '')
})

test('关闭个人记录保留本人的归档清单，中止下载并阻止迟到内容生成链接', async t => {
  session.user.showInferenceLogs = true
  const item = { id: 'archive', teamId: team.id, userId: session.user.id, requestId: recordId }
  t.mock.method(api, 'listInferenceLogs', async () => ({ items: [] }))
  t.mock.method(api, 'listArchives', async () => ({ items: [item] }))
  api.listKeys.mock.mockImplementation(async () => [])
  let reply
  const download = t.mock.method(api, 'downloadArchive', () => new Promise(resolve => { reply = resolve }))
  const save = t.mock.method(URL, 'createObjectURL', () => '')
  const page = await mount(t, 'views/InferenceLogsView', { team })
  page.tab = 'archives'
  await settle()
  const pending = page.downloadItem(page.archivesItems[0])
  const [teamId, id, { signal }] = download.mock.calls[0].arguments
  assert.deepEqual([teamId, id, signal.aborted], [team.id, item.id, false])
  session.user.showInferenceLogs = false
  assert.equal(signal.aborted, true)
  assert.equal(page.downloadingId, '')
  await page.loadArchives()
  assert.deepEqual(page.archivesItems, [item])
  await page.downloadItem(item)
  assert.equal(download.mock.callCount(), 1)
  session.user.showInferenceLogs = true
  reply({ blob: new Blob(['fixture']), archiveComplete: true })
  await pending
  assert.equal(save.mock.callCount(), 0)
})

const fixedOffer = { id: 'offer-a', currency: 'CNY', amount: '10.00', bonusAmount: '1.00', mode: 'fixed', creemProductId: 'product-a' }
const options = { channels: [{ channel: 'creem', currencies: ['CNY'] }], offers: [fixedOffer] }
const pendingOrder = {
  orderId: recordId, teamId: team.id, payerId: 'owner', channel: 'creem',
  amount: fixedOffer.amount, currency: 'CNY', status: 'pending', checkoutUrl: 'https://checkout.example.test/pay',
}

async function mountOrders(t, props) {
  const original = globalThis.document
  globalThis.document = { addEventListener() {}, removeEventListener() {} }
  t.mock.method(api, 'listRechargeOrders', async () => ({ items: [], total: 0 }))
  t.mock.method(api, 'getRechargeOptions', async () => options)
  t.mock.method(api, 'getRechargeOrder', async () => pendingOrder)
  t.mock.method(api, 'createRechargeOrder', async () => pendingOrder)
  const page = await mount(t, 'components/billing/BillingOrdersTab', {
    team, active: true, walletCurrency: 'CNY', reloadWallet: async () => {}, ...props,
  })
  t.after(() => { globalThis.document = original })
  page.rechargeDialog = modalFixture()
  page.orderDetailDialog = modalFixture()
  return page
}

test('充值、兑换和详情共享展示顺序，旧详情、迟到的关闭事件和旧查询都不能覆盖新选择', async t => {
  const page = await mountOrders(t)
  let release
  const delay = () => new Promise(done => { release = done })
  api.getRechargeOrder.mock.mockImplementationOnce(delay)
  const late = page.openOrderDetail(pendingOrder)
  await page.openRechargeModal()
  release({ ...pendingOrder, amount: '200', currency: 'USD' })
  await late
  assert.equal(page.orderDetailDialog.opens, 0)
  assert.equal(page.orderDetail, null)
  assert.equal(page.rechargeDialog.open, true)
  assert.equal(page.rechargeForm.offerId, fixedOffer.id)
  assert.equal(page.selectedOfferObj.currency, fixedOffer.currency)
  page.rechargeDialog.close()
  api.getRechargeOrder.mock.mockImplementationOnce(delay)
  const beforeRedeem = page.openOrderDetail(pendingOrder)
  page.clearOrderDetail()
  release(pendingOrder)
  await beforeRedeem
  assert.equal(page.orderDetailDialog.opens, 0)
  const newest = page.openOrderDetail(pendingOrder)
  page.clearRechargeForm()
  await newest
  assert.equal(page.orderDetailDialog.opens, 1)
  assert.equal(page.orderDetail.orderId, recordId)
  assert.equal(api.createRechargeOrder.mock.callCount(), 0)
})

test('Creem 绑定邮箱后重读档位，失败在原窗重试，价格末位变化要重新选择，全程不下单', async t => {
  const bind = t.mock.fn()
  const page = await mountOrders(t, { onBindEmail: bind })
  await page.openRechargeModal()
  assert.equal(page.needsEmail, true)
  await page.submitRechargeOrder()
  page.bindEmail()
  assert.equal(page.rechargeDialog.open, false)
  const review = bind.mock.calls[0].arguments[0]
  assert.deepEqual(review, { currency: fixedOffer.currency, offerId: fixedOffer.id, product: fixedOffer.creemProductId,
    amount: fixedOffer.amount, bonus: fixedOffer.bonusAmount })
  session.user.email = 'customer@example.test'
  api.getRechargeOptions.mock.mockImplementationOnce(async () => { throw new Error('offline') })
  await page.openRechargeModal(review)
  assert.equal(page.rechargeError, 'offline')
  await page.readRechargeOptions()
  assert.equal(page.rechargeDialog.opens, 2)
  assert.equal(page.rechargeForm.offerId, fixedOffer.id)
  assert.equal(page.needsEmail, false)
  page.rechargeDialog.close()
  api.getRechargeOptions.mock.mockImplementationOnce(async () => ({ ...options, offers: [{ ...fixedOffer, amount: '10.01' }] }))
  await page.openRechargeModal(review)
  assert.equal(page.rechargeForm.offerId, '')
  assert.ok(page.rechargeError)
  await page.submitRechargeOrder()
  assert.equal(api.createRechargeOrder.mock.callCount(), 0)
})

test('浏览器未打开收银台时保留同一订单，查到账只刷新钱包和列表，不覆盖新打开的充值窗', async t => {
  session.user.email = 'customer@example.test'
  const reload = t.mock.fn(async () => {})
  const page = await mountOrders(t, { reloadWallet: reload })
  window.open = t.mock.fn(() => null)
  t.after(() => { delete window.open })
  await page.openRechargeModal()
  await Promise.all([page.submitRechargeOrder(), page.submitRechargeOrder()])
  assert.equal(api.createRechargeOrder.mock.callCount(), 1)
  assert.deepEqual(window.open.mock.calls[0].arguments, [pendingOrder.checkoutUrl, '_blank', 'noopener,noreferrer'])
  assert.equal(page.verifiedOrder, recordId)
  assert.equal(page.activeCheckout.orderId, recordId)
  assert.equal(page.activeCheckout.checkoutUrl, pendingOrder.checkoutUrl)
  assert.equal(page.pollingOrder, true)
  let release
  api.getRechargeOrder.mock.mockImplementationOnce(() => new Promise(done => { release = done }))
  const paid = page.pollSingleOrder(recordId)
  assert.equal(page.pollSingleOrder(recordId), paid)
  await page.openRechargeModal()
  release({ ...pendingOrder, status: 'paid' })
  await paid
  assert.equal(page.pollingOrder, false)
  assert.equal(page.activeCheckout, null)
  assert.equal(page.rechargeDialog.open, true)
  assert.equal(page.orderDetailDialog.open, false)
  assert.equal(page.rechargeForm.offerId, fixedOffer.id)
  assert.equal(reload.mock.callCount(), 1)
  assert.equal(window.open.mock.callCount(), 1)
})

test('门户按当前身份披露入口，历史记录保留，切换团队丢弃未完成的支付意图', async t => {
  for (const method of ['fetchMe', 'getSiteSettings', 'getPublicSettings', 'listAnnouncements', 'unreadInboxCount']) {
    t.mock.method(api, method, async () => undefined)
  }
  const originalHash = window.location.hash
  t.after(() => { window.location.hash = originalHash })
  const app = await mount(t, 'App')
  const menus = () => app.consoleNavItems.map(item => item.id)
  assert.deepEqual(menus(), ['overview', 'playground', 'keys', 'billing', 'settings'])
  session.user.teams = [{ ...team, teamAdmin: true, personal: true }, { ...other, teamAdmin: true }]
  assert.ok(!menus().includes('audit'))
  session.user.showInferenceLogs = true
  assert.deepEqual(app.historyItems.map(item => item.id), ['monitoring', 'tasks', 'inference'])
  app.navigate('tasks')
  await nextTick()
  assert.equal(app.historyOpen, true)
  app.openModelCheckout({ currency: 'CNY', intent: { publicModel: main.publicModel, protocol: 'openai-chat', action: 'personal' } })
  assert.equal(app.checkout.currency, 'CNY')
  session.activeTeamId = other.id
  assert.equal(app.checkout, null)
  assert.ok(menus().includes('audit'))
  session.user.teams = [{ ...other, teamAdmin: false, internalUse: true }]
  assert.ok(!menus().includes('audit'))
  assert.equal(app.consoleNavItems.find(item => item.id === 'billing').label, '用量明细')
})

const rechargeTarget = { publicModel: alias.publicModel, protocol: 'openai-responses', action: 'playground' }
const prepaid = { billingMode: 'PREPAID', currency: 'CNY', available: '0' }
const rates = { cacheMiss: '0.0000000001', output: '0.123456789012' }
const quoted = { ...alias, price: { mode: 'FIXED_LIST', prices: [{ currency: 'CNY', payableRates: rates }] } }

test('模型充值只接受实际团队报价与有效授权，区分免费、未知、币种不匹配和必须转换', async () => {
  const { paymentCheck, recentCheckout, rechargeIntent } = await vite.ssrLoadModule('/src/utils/rechargeIntent.js')
  const check = (model, group = team, wallet = prepaid) => paymentCheck(group, model, wallet, rechargeTarget)
  assert.equal(check(quoted).paid, true)
  assert.ok(check(quoted, { ...team, models: [main.publicModel] }).error)
  assert.ok(check(quoted, { ...team, internalUse: true }).error)
  assert.ok(check(quoted, { ...team, expiresAt: '2020-01-01T00:00:00Z' }).error)
  assert.ok(check(quoted, team, { ...prepaid, currency: 'USD' }).error)
  assert.ok(check({ ...alias, guestPrice: quoted.price }).error)
  assert.ok(check({ ...quoted, protocols: main.protocols }).error)
  assert.ok(check({ ...quoted, protocolSupport: [{ protocol: rechargeTarget.protocol, mode: 'converted' }] }).error)
  const free = { ...alias, price: { currency: 'CNY', payableRates: { cacheMiss: '0', output: '0' } } }
  assert.equal(check(free).paid, false)
  free.price.payableRates.output = '-1'
  assert.ok(check(free).error)
  assert.equal(rechargeIntent({ ...rechargeTarget, action: 'issue' }), null)
  assert.equal(rechargeIntent({ ...rechargeTarget, publicModel: 'sk-placeholder' }), null)
  const saved = { ...pendingOrder, userId: 'owner', mode: 'live', createdAt: 100 }
  assert.ok(recentCheckout(saved, 'owner', team.id, 'live', 101))
  for (const change of [{ userId: 'guest' }, { teamId: other.id }, { mode: 'demo' }, { createdAt: 102 }, { createdAt: 101 - 7200000 }]) {
    assert.ok(!recentCheckout({ ...saved, ...change }, 'owner', team.id, 'live', 101))
  }
})

test('仅本人的原单到账可继续，价格末位变化重新确认，不保存提示或 Key，不自动执行', async t => {
  session.user.email = 'payer@example.test'
  const captured = new Map()
  const previous = globalThis.sessionStorage
  globalThis.sessionStorage = { getItem: k => captured.get(k), setItem: (k, v) => captured.set(k, v), removeItem: k => captured.delete(k) }
  t.after(() => { globalThis.sessionStorage = previous })
  const resume = t.mock.fn()
  const reload = t.mock.fn(async () => {})
  const page = await mountOrders(t, { reloadWallet: reload, onResume: resume })
  const model = structuredClone(quoted)
  const wallet = { ...prepaid }
  t.mock.method(api, 'fetchMe', async () => session.user)
  t.mock.method(api, 'getModelDetail', async () => model)
  api.getWallet.mock.mockImplementation(async () => wallet)
  await page.openRechargeModal({ ...fixedOffer, offerId: fixedOffer.id, product: fixedOffer.creemProductId, bonus: fixedOffer.bonusAmount,
    intent: { ...rechargeTarget, userPrompt: 'private', modelKey: 'sk-placeholder' } })
  model.price.prices[0].payableRates.output = '0.123456789013'
  await page.submitRechargeOrder()
  assert.equal(api.createRechargeOrder.mock.callCount(), 0)
  assert.ok(page.rechargeError)
  await page.submitRechargeOrder()
  assert.equal(api.createRechargeOrder.mock.callCount(), 1)
  const [raw] = captured.values()
  assert.ok(!raw.includes('private') && !raw.includes('sk-placeholder'))
  assert.deepEqual(JSON.parse(raw).intent, rechargeTarget)
  assert.deepEqual(page.loadPendingCheckoutForTeam(team.id).intent, rechargeTarget)
  for (const change of [{ payerId: 'guest' }, { teamId: other.id }, { amount: '10.000000000001' }, { currency: 'USD' }, { orderId: 'other' }]) {
    api.getRechargeOrder.mock.mockImplementationOnce(async () => ({ ...pendingOrder, status: 'paid', ...change }))
    await page.pollSingleOrder(recordId, { silent: true })
    assert.ok(page.activeCheckout)
    assert.equal(reload.mock.callCount(), 0)
  }
  wallet.available = '0.01'
  api.getRechargeOrder.mock.mockImplementationOnce(async () => ({ ...pendingOrder, status: 'paid' }))
  await page.pollSingleOrder(recordId)
  assert.equal(reload.mock.callCount(), 1)
  assert.equal(resume.mock.callCount(), 0)
  assert.equal(captured.size, 0)
  model.price.prices[0].payableRates.output = '0.123456789014'
  await page.continueModel(true)
  assert.equal(resume.mock.callCount(), 0)
  assert.ok(page.returnError)
  await page.continueModel(true)
  assert.deepEqual(resume.mock.calls.map(call => call.arguments[0]), [rechargeTarget])
  assert.equal(api.createRechargeOrder.mock.callCount(), 1)
})

test('在线体验返回只恢复非敏感选项，私密提示和明文不外传，换身份后原记录 ID 不恢复', async t => {
  for (const method of ['fetchMe', 'getSiteSettings', 'getPublicSettings', 'listAnnouncements', 'unreadInboxCount']) {
    t.mock.method(api, method, async () => undefined)
  }
  t.mock.method(api, 'listModels', async () => ({ items: [main, alias], total: 2 }))
  api.listKeys.mock.mockImplementation(async () => [myKey])
  const originalHash = window.location.hash
  t.after(() => { window.location.hash = originalHash })
  const app = await mount(t, 'App')
  app.openPlayground({ publicModel: alias.publicModel, keyId: recordId, protocol: 'openai-responses' })
  const previous = window.location.hash
  const page = await mount(t, 'views/PlaygroundView', {
    team, preset: app.playgroundPreset, onRemember: app.rememberPlayground, onNavigate: app.navigate,
  })
  page.modelKey = 'sk-' + 'x'.repeat(43)
  Object.assign(page.form, { userPrompt: 'private draft', systemPrompt: 'private instructions', maxTokens: '150', stream: false })
  page.running = true
  page.goTo('settings')
  assert.equal(window.location.hash, previous)
  page.running = false
  page.goTo('settings')
  assert.ok(window.location.hash.startsWith('#/settings'))
  window.location.hash = previous
  app.onHashChange()
  assert.deepEqual(app.playgroundPreset.draft, {
    publicModel: alias.publicModel, protocol: 'openai-responses', debugKey: true, keyId: recordId, stream: false, maxTokens: '150',
  })
  assert.ok(!window.location.hash.includes(recordId))
  page.goTo('billing')
  session.authRevision++
  window.location.hash = previous
  app.onHashChange()
  assert.equal(app.playgroundPreset.keyId, '')
  assert.equal(app.playgroundPreset.draft, undefined)
})
