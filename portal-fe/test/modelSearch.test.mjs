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
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()],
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
async function mount(t, name, props) {
  const view = (await vite.ssrLoadModule('/src/' + name + '.vue')).default
  let page
  const app = createRenderer({ createComment: () => ({}), insert() {}, remove() {} }).createApp({
    ...view,
    setup(properties, ctx) {
      page = proxyRefs(view.setup(properties, ctx))
      return () => null
    },
  }, props)
  app.provide(ssrContextKey, {})
  app.mount({})
  t.after(() => app.unmount())
  await settle()
  return page
}

test('团队选择器按名称和 ID 搜索且标记付费方式，拒绝其他团队并清空旧团队的调试上下文', async t => {
  for (const method of ['fetchMe', 'getSiteSettings', 'getPublicSettings', 'listAnnouncements', 'unreadInboxCount']) {
    t.mock.method(api, method, async () => undefined)
  }
  const app = await mount(t, 'App')
  app.openPlayground({ publicModel: alias.publicModel, keyId: 'fixture-key' })
  const picker = await mount(t, 'components/SearchPicker', {
    items: app.teamOptions, label: 'Team', hint: 'Search', 'onUpdate:modelValue': app.selectTeam,
  })
  picker.query = '  alpHA '
  assert.deepEqual(picker.results.map(m => m.badge), ['预付钱包'])
  picker.query = 'TEAM-B'
  assert.deepEqual(picker.results.map(m => m.badge), ['授信后付'])
  app.selectTeam('unknown')
  assert.equal(app.activeTeam.id, team.id)
  assert.equal(app.playgroundPreset.keyId, 'fixture-key')
  const focus = t.mock.fn()
  const pressed = key => picker.onKey({ key, preventDefault() {}, stopPropagation() {} })
  picker.panel = { hidePopover() {}, querySelector() {} }
  picker.trigger = { focus }
  picker.query = 'absent'
  pressed('Enter')
  assert.equal(app.activeTeam.id, team.id)
  pressed('Escape')
  assert.equal(focus.mock.callCount(), 1)
  picker.query = ''
  pressed('ArrowDown')
  pressed('Enter')
  assert.equal(focus.mock.callCount(), 2)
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
  const picker = await mount(t, 'components/SearchPicker', {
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
  const picker = await mount(t, 'components/SearchPicker', { items: page.keyOptions, label: 'Key', hint: 'Search' })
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
  const overview = await mount(t, 'views/OverviewView', { team })
  assert.deepEqual(overview.availableTabs.map(m => m.id), ['curl', 'openai'])
  overview.selectExample(alias.publicModel)
  assert.deepEqual(overview.availableTabs.map(m => m.id), ['responses'])
  assert.ok(overview.snippetText.includes('/responses') && overview.snippetText.includes('"model": "vendor/alt"'))
  assert.equal(calls.mock.callCount(), 1)
  const drawer = await mount(t, 'components/ClientSetupDrawer', { team })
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
  const drawer = await mount(t, 'components/ClientSetupDrawer', { team })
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
  page.openCreate()
  Object.assign(page.form, { name: 'test', restrictModels: true })
  assert.deepEqual(page.form.allowedModels, [])
  await page.submitCreate()
  assert.equal(create.mock.callCount(), 0)
  page.form.allowedModels = [alias.publicModel]
  await page.submitCreate()
  assert.deepEqual(create.mock.calls[0].arguments[0].allowedModels, [alias.publicModel])
  page.openGuardrails({ id: 'edit-id', allowedModels: [alias.publicModel] })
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
  page.openCreate()
  Object.assign(page.form, { name: 'test', restrictModels: true, allowedModels: [...models] })
  await page.submitCreate()
  assert.equal(create.mock.callCount(), 0)
  assert.ok(page.createModelError.includes('1,024'))
  assert.equal(page.form.allowedModels.length, 1025)
  page.form.allowedModels.pop()
  await page.submitCreate()
  assert.deepEqual(create.mock.calls[0].arguments[0].allowedModels, models.slice(0, 1024))
  page.openGuardrails({ id: 'edit-id', allowedModels: ['retired'] })
  await page.saveGuardrails()
  assert.equal(edit.mock.callCount(), 0)
  assert.deepEqual(page.guardForm.allowedModels, ['retired'])
  assert.ok(page.editModelError.includes('团队授权'))
})

const recordId = '018b160e-05d1-7ac0-bb95-a11123456789'
const retiredId = '018b160e-05d1-7ac0-bb95-a11123456780'
const myKey = { id: recordId, userId: 'owner', teamId: team.id, name: 'Studio', keyPrefix: 'masked-0123' }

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
    { ...myKey, allowedModels: [main.publicModel] },
    { ...myKey, userId: 'peer' }, { ...myKey, teamId: other.id }, { ...myKey, expiresAt: '2001-01-01T00:00:00Z' },
  ]
  api.listKeys.mock.mockImplementation(async () => keys)
  const onNavigate = t.mock.fn()
  const onOpenPlayground = t.mock.fn()
  const create = t.mock.method(api, 'createKey', async () => ({}))
  const overview = await mount(t, 'views/OverviewView', { team, onNavigate, onOpenPlayground })
  assert.equal(onOpenPlayground.mock.callCount(), 0)
  overview.useModel()
  assert.deepEqual(onOpenPlayground.mock.calls[0].arguments, [{ publicModel: main.publicModel, keyId: recordId }])
  overview.selectExample(alias.publicModel)
  overview.useModel()
  assert.deepEqual(onNavigate.mock.calls[0].arguments, ['keys', { model: alias.publicModel }])
  const page = await mount(t, 'views/KeysView', { team, initialFilter: { model: alias.publicModel } })
  assert.equal(page.guidedKeys.length, 0)
  page.createForModel()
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
  assert.equal(onNavigate.mock.callCount(), 1)
})

test('演示预置账单按真实示例状态核对，预付结清、后付无冻结，待核或缺失状态不通过', async t => {
  const { createDemoState } = await vite.ssrLoadModule('/src/api/demoData.js')
  session.mode = 'demo'
  session.demo = createDemoState()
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
})

test('演示预置扣款逐笔匹配同团队账单，冻结中的示例不算实扣', async () => {
  const { createDemoState } = await vite.ssrLoadModule('/src/api/demoData.js')
  const { wallets, billingRequests } = createDemoState()
  const checked = new Set()
  for (const [teamId, wallet] of Object.entries(wallets)) {
    for (const debit of wallet.entries.filter(entry => entry.kind === 'sale')) {
      const bill = billingRequests[teamId].find(row => row.requestId === debit.requestId)
      assert.equal(bill.holdState, 'settled')
      assert.equal(bill.currency, wallet.currency)
      assert.equal(debit.amount, '-' + bill.amount)
      assert.equal(checked.has(bill.requestId), false)
      checked.add(bill.requestId)
    }
  }
  assert.equal(checked.size, 2)
})

test('本人回执独立于团队分页，待核、冻结、未见回执和未知用量不标记完成', async t => {
  const onNavigate = t.mock.fn()
  const remember = t.mock.fn()
  const charge = {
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
