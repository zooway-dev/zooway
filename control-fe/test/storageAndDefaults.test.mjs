import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { createSSRApp, proxyRefs } from 'vue'
import { renderToString } from 'vue/server-renderer'
import * as demo from '../src/api/demoData.js'
import { createCatalogApi } from '../src/api/catalog.js'
import { createObservabilityApi } from '../src/api/observability.js'
import { closedOnlineWeek, groupPartitionDays, validateStorageInventory } from '../src/utils/storage.js'

const root = '/admin/v1/api/operations/storage'
let vite, client
before(async () => {
  globalThis.localStorage = { getItem: () => null, setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()],
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  Object.assign(client.adminSession, { mode: 'live', permissions: ['operations', 'finance', 'catalog'] })
})
after(async () => vite?.close())

async function render(name, state = {}, props = {}, whileMounted) {
  const view = (await vite.ssrLoadModule('/src/' + name + '.vue')).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(input, ctx) {
      const bindings = view.setup(input, ctx)
      page = proxyRefs(bindings)
      Object.assign(page, state)
      whileMounted?.(page)
      return bindings
    },
  }, props))
  return { page, html }
}

function intercept(t, ...replies) {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push([url, init.method, init.body ? JSON.parse(init.body) : null])
    const data = replies.shift()
    return Response.json({ code: 200, message: '', data })
  })
  return calls
}

function inventoryFixture() {
  const data = demo.createControlDemoState().storageInventory
  data.elasticsearch = { enabled: false, indices: [] }
  Object.assign(data.preflight, { availableDiskBytes: -1, diskProbeStatus: 'unavailable',
    repackSupported: false, reason: '数据库未安装 pg_repack 扩展' })
  return data
}

const storage = 'views/StorageOpsView'

test('盘点按物理分区和日期分别展示，ES 关闭、PG 磁盘未知和重组不可用有独立状态', async t => {
  const inventory = inventoryFixture()
  inventory.postgres[0].estimatedRows = -1
  const calls = intercept(t, inventory, { ...inventory, weeks: null })
  const { page } = await render(storage)
  await page.loadInventory()
  assert.deepEqual(calls, [[root, 'GET', null]])
  assert.equal(page.days.length, 4)
  assert.equal(page.days[0].rows, -1)
  assert.equal(page.days[0].bytes, 420000000)
  assert.equal(page.days[0].protected, 2)
  const { html } = await render(storage, { inventory })
  for (const text of ['8 个分区', '4 个日期', '2 周', '未启用', '未取得磁盘余量']) assert.ok(html.includes(text), text)
  const repack = await render(storage, { inventory, tab: 'repack' })
  assert.ok(repack.html.includes(inventory.preflight.reason))
  assert.equal(groupPartitionDays([]).length, 0)
  await page.loadInventory()
  assert.ok(page.error.includes('weeks'))
  assert.equal(page.inventory, null)
  for (const missing of ['postgres', 'elasticsearch', 'preflight']) {
    assert.throws(() => validateStorageInventory({ ...inventory, [missing]: null }), err => err.message.includes(missing))
  }
  const incomplete = demo.createControlDemoState().storageInventory
  incomplete.elasticsearch.indices[0].canClean = 'false'
  assert.throws(() => validateStorageInventory(incomplete), err => err.message.includes('canClean'))
  incomplete.weeks[0].leaves.pop()
  assert.throws(() => validateStorageInventory(incomplete), err => err.message.includes('leaves'))
  inventory.postgres[1].canClean = null
  assert.throws(() => validateStorageInventory(inventory))
})

test('清理按后端和类型限界，禁止未确认或受保护的范围，day 与 before 二选一', async t => {
  const inventory = demo.createControlDemoState().storageInventory
  const result = { objects: [], releasedBytes: 0 }
  const calls = intercept(t, result, inventory, result, inventory)
  // Vue stops synchronous watchers when SSR finishes. Edit the selection during setup.
  const { page } = await render(storage, { inventory }, {}, current => {
    Object.assign(current.cleanup, { family: 'inference', mode: 'day', date: '2026-12-01', confirm: true })
    current.cleanup.date = '2026-12-02'
    assert.equal(current.cleanup.confirm, false)
  })
  page.cleanup.confirm = true
  await page.runCleanup()
  page.cleanup.confirm = false
  page.cleanup.date = '2026-12-01'
  await page.runCleanup()
  assert.equal(calls.length, 0)
  page.cleanup.confirm = true
  await page.runCleanup()
  assert.equal(page.cleanup.confirm, false)
  Object.assign(page.cleanup, { backend: 'es', family: 'inference', mode: 'before', date: '2026-12-01' })
  assert.deepEqual(page.candidates.map(row => row.day), ['2026-11-30', '2026-11-29'])
  page.cleanup.confirm = true
  await page.runCleanup()
  assert.deepEqual(calls, [
    [root + '/cleanup', 'POST', { backend: 'pg', family: 'inference', day: '2026-12-01', confirm: true }],
    [root, 'GET', null],
    [root + '/cleanup', 'POST', { backend: 'es', family: 'inference', before: '2026-12-01', confirm: true }],
    [root, 'GET', null],
  ])
})

test('账务周预检、归档、删除各有独立确认并要求财务和运维权限', async t => {
  const inventory = inventoryFixture()
  const row = inventory.weeks[0]
  const path = root + '/weeks/' + row.week
  const checkedAt = '2026-12-01T00:00:00Z'
  const blocked = { eligible: false, reasons: [{ code: 'hold', detail: '存在冻结' }], checkedAt }
  const passed = { eligible: true, reasons: [], checkedAt }
  const detached = structuredClone(inventory)
  detached.weeks[0].state = 'detached'
  const calls = intercept(t, { week: row.week, check: blocked }, { week: row.week, check: passed },
    { state: 'detached', releasedBytes: 0 }, detached, { removed: [], releasedBytes: 4096 }, detached)
  const { page } = await render(storage, { inventory })
  const perm = client.adminSession.permissions
  t.after(() => { client.adminSession.permissions = perm })
  client.adminSession.permissions = ['operations']
  await page.runWeek(row, 'precheck')
  assert.equal(calls.length, 0)
  client.adminSession.permissions = perm
  await page.runWeek(row, 'precheck')
  assert.deepEqual(row.lastCheck, blocked)
  const preview = await render(storage, { inventory, tab: 'financial' })
  assert.ok(preview.html.includes('存在冻结'))
  page.confirmedWeek = row.week
  await page.runWeek(row, 'archive')
  await page.runWeek(row, 'precheck')
  await page.runWeek(row, 'archive')
  assert.equal(calls.length, 2)
  page.confirmedWeek = row.week
  await page.runWeek(row, 'archive')
  await page.runWeek(page.inventory.weeks[0], 'drop')
  assert.equal(calls.length, 4)
  page.confirmedWeek = row.week
  await page.runWeek(page.inventory.weeks[0], 'drop')
  assert.deepEqual(calls, [
    [path + '/precheck', 'POST', null], [path + '/precheck', 'POST', null],
    [path + '/archive', 'POST', { confirm: true }], [root, 'GET', null],
    [path + '/drop-detached', 'POST', { backupConfirmed: true }], [root, 'GET', null],
  ])
})

test('按已结束的 UTC 周重组，未知余量需确认，已知不足不能覆盖，中断后单独确认停止', async t => {
  const inventory = inventoryFixture()
  const row = inventory.weeks[0]
  assert.equal(closedOnlineWeek(row, Date.parse('2026-11-08T23:59:59Z')), false)
  assert.equal(closedOnlineWeek(row, Date.parse('2026-11-09T00:00:00Z')), true)
  assert.equal(closedOnlineWeek({ ...row, state: 'detached' }), false)
  const job = { id: 'fixture', week: row.week, status: 'interrupted', tables: [] }
  const path = root + '/repack/jobs/fixture'
  const calls = intercept(t, job, job, { ...job, status: 'failed' })
  const { page } = await render(storage, { inventory, tab: 'repack' })
  page.repack.week = row.week
  await page.runRepack()
  page.inventory.preflight.repackSupported = true
  await page.runRepack()
  page.repack.acknowledge = true
  page.inventory.preflight.availableDiskBytes = row.requiredExtraBytes - 1
  await page.runRepack()
  assert.equal(calls.length, 0)
  page.inventory.preflight.availableDiskBytes = -1
  await page.runRepack()
  assert.equal(page.activeJob.id, job.id)
  await page.pollJob(job.id)
  await page.runRepack(true)
  assert.equal(calls.length, 2)
  page.stopped = true
  await page.runRepack(true)
  assert.deepEqual(calls, [
    [root + '/weeks/' + row.week + '/repack', 'POST', { acknowledgeExtraDisk: true }],
    [path, 'GET', null], [path + '/acknowledge-stop', 'POST', { confirm: true }],
  ])
  assert.equal(page.activeJob.status, 'failed')
})

test('演示与实机共用库存结构和操作结果，归档不释放空间，删除仅计本次释放量', async () => {
  const api = createObservabilityApi({ adminSession: { mode: 'demo', demo: demo.createControlDemoState() } }, demo)
  const inventory = await api.getStorageInventory()
  const { week, totalBytes } = inventory.weeks[0]
  const result = await api.cleanupStorage({ backend: 'es', family: 'inference', before: '2026-12-01', confirm: true })
  assert.equal(result.objects.length, 2)
  const refreshed = await api.getStorageInventory()
  assert.equal(refreshed.postgres.length, inventory.postgres.length)
  assert.equal(refreshed.elasticsearch.indices.length, 2)
  assert.equal((await api.precheckFinancialWeek(week)).eligible, true)
  const job = await api.startStorageRepack(week, false)
  assert.equal((await api.getStorageRepackJob(job.id)).tables.length, 4)
  assert.equal((await api.archiveFinancialWeek(week, true)).releasedBytes, 0)
  assert.equal((await api.dropDetachedFinancialWeek(week, true)).releasedBytes, totalBytes)
  assert.equal((await api.dropDetachedFinancialWeek(week, true)).releasedBytes, 0)
})

test('实机渠道草稿初始和敏感输入清理后均为空，空白时不预检或导入', async t => {
  const calls = intercept(t, { valid: true, dryRun: true, results: [] })
  const { page, html } = await render('components/catalog/ChannelImport', {}, { active: true, data: { providers: [], models: [] } })
  assert.equal(page.importJsonText, '')
  assert.ok(!html.includes('demo-ep-1'))
  assert.equal(page.importDisabled, true)
  page.importJsonText = '  '
  await page.runImport(true)
  await page.runImport(false)
  assert.equal(calls.length, 0)
  page.importJsonText = '[{"kind":"endpoint","id":"test","config":{}}]'
  assert.equal(page.importDisabled, false)
  await page.runImport(true)
  assert.equal(calls.length, 1)
  assert.equal(calls[0][2].dryRun, true)
  page.importJsonText = '[{"config":{"managedApiKey":"<test>"}}]'
  page.clearImportSecrets()
  assert.equal(page.importJsonText, '')
  assert.equal(page.importDisabled, true)
})

test('实机调试台加载前为空，按已返回目录选首项，原链接失效不会自动切去另一接入点', async t => {
  const catalog = { endpoints: [{ id: 'actual-a' }, { id: 'actual-b' }], publications: [{ publicModel: 'real-model' }] }
  t.mock.method(client.controlApi, 'listCatalog', async kind => catalog[kind])
  const calls = intercept(t)
  const { page, html } = await render('views/PlaygroundOpsView')
  assert.equal(page.form.endpointId, '')
  assert.equal(page.form.publicModel, '')
  for (const text of ['pool-ds-pro-a', 'ds-pro', '演示模式默认选中']) assert.ok(!html.includes(text))
  await page.loadCatalog()
  assert.equal(page.form.endpointId, 'actual-a')
  assert.equal(page.form.publicModel, 'real-model')
  const { page: stale } = await render('views/PlaygroundOpsView', {}, { initialFilter: { endpointId: 'retired' } })
  await stale.loadCatalog()
  assert.equal(stale.form.endpointId, '')
  assert.deepEqual(calls, [])
})

const editorPath = 'components/catalog/CatalogEditor'
const model = {
  id: 'tag-check', displayName: '模型甲', vendorId: 'vendor', category: 'chat',
  contextWindow: 32000, maxOutputTokens: 8192, releaseDate: '2026-11-12',
  tags: ['FeatureD', 'Free-Tag', 'HOT'],
}

async function relatedEditor(t) {
  const fixtures = {
    models: [model, { id: 'second', displayName: '模型乙' }],
    providers: [{ id: 'existing', name: '已配渠道' }],
    vendors: [{ id: 'vendor', name: '已有厂商' }],
    endpoints: [
      { id: 'first', modelId: model.id, providerId: 'existing' },
      { id: 'backup', modelId: model.id, providerId: 'existing' },
      { id: 'other', modelId: 'second', providerId: 'existing' },
    ],
  }
  const data = {}
  const writes = []
  t.mock.method(client.controlApi, 'listCatalog', async kind => [...fixtures[kind]])
  t.mock.method(client.controlApi, 'saveCatalog', async (kind, id, payload) => {
    writes.push({ kind, id, payload })
  })
  const { page } = await render(editorPath, {}, { data, loadAll() {} })
  return { data, page, writes }
}

const importPath = 'components/catalog/ChannelImport'
const pickerPath = 'components/catalog/CatalogPicker'
const sampleBatch = ['first', 'second'].map(id => ({
  kind: 'endpoint', id, config: { providerId: 'source', modelId: 'target', protocols: ['openai-chat'], managedApiKey: '<test>' },
}))

test('渠道预检与提交逐行核对实机响应，两种语言与两种输入均正确报告整批失败', async t => {
  const { setLocale } = await vite.ssrLoadModule('/src/i18n/index.js')
  t.after(() => setLocale('zh-CN'))
  let requests = 0
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    requests++
    assert.equal(url, '/admin/v1/api/catalog/channel-import')
    const { dryRun, items } = JSON.parse(init.body)
    const error = init.headers['Accept-Language'] === 'en' ? 'Duplicate ID' : 'ID 重复'
    const rows = items.map(({ id, kind }, index) => ({ index, kind, id, valid: index === 0, error: index === 0 ? null : error }))
    return Response.json({ code: 200, message: '', data: { dryRun, applied: false, items: rows } })
  })
  for (const language of ['zh-CN', 'en']) {
    setLocale(language)
    for (const dryRun of [true, false]) {
      for (const multi of [false, true]) {
        const messages = []
        const { page } = await render(importPath, {}, { active: true, onToast: (...args) => messages.push(args) })
        if (multi) {
          Object.assign(page.multiKeyForm, { providerId: 'source', modelId: 'target', keysText: '<one>\n<two>' })
          await page.runMultiKeyDirectImport(dryRun)
          assert.equal(Boolean(page.multiKeyForm.keysText), dryRun)
        } else {
          page.importJsonText = JSON.stringify({ items: sampleBatch })
          await page.runImport(dryRun)
          assert.equal(Boolean(page.importJsonText), dryRun)
        }
        const { importResult: report } = page
        assert.equal(report.state, 'failed')
        assert.equal(report.dryRun, dryRun)
        assert.deepEqual(report.items.map(row => row.valid), [true, false])
        assert.deepEqual(messages, [[page.importSummary, 'warn']])
        const { html } = await render(importPath, { importResult: report }, { active: true })
        assert.ok(html.includes(language === 'en' ? 'Duplicate ID' : 'ID 重复'))
        assert.ok(html.includes(language === 'en' ? 'No changes were applied' : '整批未生效'))
        assert.ok(!html.includes('channel-import'))
      }
    }
  }
  assert.equal(requests, 8)
})

test('导入状态严格区分预检、已生效和待核实，缺字段、错位及矛盾不报成功', async () => {
  const { page } = await render(importPath, {}, { active: true })
  const [a, b] = sampleBatch.map(({ id, kind }, index) => ({ index, kind, id, valid: true, error: null }))
  const report = { dryRun: false, applied: true, items: [a, b] }
  assert.equal(page.importReport(false, sampleBatch, report).state, 'applied')
  assert.equal(page.importReport(true, sampleBatch, { ...report, dryRun: true, applied: false }).state, 'prechecked')
  const wrongRows = [
    [a], [a, a], [b, a], [a, { ...b, id: 'elsewhere' }], [a, { ...b, kind: 'provider' }],
    [a, { ...b, valid: null }], [a, { ...b, valid: false }], [a, { ...b, error: 'failed' }],
    [a, { ...b, valid: false, error: 'failed' }],
  ]
  for (const result of [
    null, {}, { valid: true, results: [a, b] }, { ...report, applied: false }, { ...report, dryRun: undefined },
    { ...report, applied: undefined }, ...wrongRows.map(items => ({ ...report, items })),
  ]) assert.equal(page.importReport(false, sampleBatch, result).state, 'unconfirmed')
  assert.equal(page.importReport(true, sampleBatch, { ...report, dryRun: true }).state, 'unconfirmed')
})

test('演示也按请求顺序报告结果，预检与失败不写入，整批通过只写脱敏安全字段', async () => {
  const state = { providers: [], models: [{ id: 'target' }], endpoints: [], catalogRevision: 7 }
  const api = createCatalogApi({ adminSession: { mode: 'demo', demo: state } }, demo)
  const source = { kind: 'provider', id: 'source', config: { name: 'Sample', managedApiKey: '<test>' } }
  const items = [sampleBatch[0], source]
  const dry = await api.importChannels({ items, dryRun: true })
  assert.equal(dry.dryRun, true)
  assert.equal(dry.applied, false)
  assert.deepEqual(dry.items.map(row => [row.index, row.kind, row.valid]), [[0, 'endpoint', true], [1, 'provider', true]])
  const failed = await api.importChannels({ items: [...items, { kind: 'endpoint', id: 'bad', config: {} }], dryRun: false })
  assert.deepEqual(failed.items.map(row => row.valid), [true, true, false])
  assert.equal(failed.applied, false)
  assert.ok(failed.items[2].error)
  assert.deepEqual([state.providers.length, state.endpoints.length, state.catalogRevision], [0, 0, 7])
  const saved = await api.importChannels({ items, dryRun: false })
  assert.equal(saved.applied, true)
  assert.deepEqual([state.providers.length, state.endpoints.length, state.catalogRevision], [1, 1, 8])
  assert.ok(!JSON.stringify([dry, failed, saved, state]).includes('<test>'))
  assert.equal((await api.importChannels({ items, dryRun: false })).applied, false)
  assert.equal(state.catalogRevision, 8)
})

test('确认导入后列表刷新失败不改写成功状态，生成密钥草稿明确提示，格式错误不回显内容', async t => {
  const messages = []
  const { page, html } = await render(importPath, {}, {
    active: true, onToast: (...args) => messages.push(args), loadCounts: async () => { throw new Error() },
  })
  assert.ok(html.includes('草稿仍含密钥，请勿分享'))
  assert.equal(page.multiKeyForm.providerId, '')
  assert.equal(page.multiKeyForm.modelId, '')
  Object.assign(page.multiKeyForm, { providerId: 'source', modelId: 'target', keysText: '<placeholder>' })
  page.generateMultiKeyImportJson()
  assert.equal(page.multiKeyForm.keysText, '')
  assert.equal(page.importJsonHasSecrets, true)
  const items = JSON.parse(page.importJsonText).map(({ id, kind }, index) => ({ index, id, kind, valid: true }))
  intercept(t, { dryRun: false, applied: true, items })
  await page.runImport(false)
  assert.equal(page.importJsonText, '')
  assert.equal(page.importResult.state, 'applied')
  assert.deepEqual(messages.map(([, type]) => type), ['warn', 'ok', 'warn'])
  page.importJsonText = '[{"config":{"managedApiKey":<placeholder>}}]'
  await page.runImport(true)
  assert.ok(!JSON.stringify(messages).includes('<placeholder>'))
  page.clearImportSecrets()
  assert.equal(page.importJsonText, '')
})

test('后台按页刷新计数返回 false 时仍保留成功明细，并提示手动刷新', async t => {
  const messages = []
  const { page } = await render(importPath, {}, {
    active: true, onToast: (...args) => messages.push(args), loadCounts: async () => false,
  })
  const items = sampleBatch.map(({ id, kind }, index) => ({ index, id, kind, valid: true }))
  intercept(t, { dryRun: false, applied: true, items })
  page.importJsonText = JSON.stringify(sampleBatch)
  await page.runImport(false)
  assert.equal(page.importResult.state, 'applied')
  assert.equal(page.importResult.items.length, 2)
  assert.deepEqual(messages.map(([, type]) => type), ['ok', 'warn'])
  assert.ok(messages[1][0].includes('刷新'))
})

test('详情仅以业务 404 判断 ID 不存在，传输失败、权限不足或缺失数据不能据此覆盖', async t => {
  const responses = [
    Response.json({ code: 404, message: '', data: null }),
    Response.json({ code: 403, message: '', data: null }),
    Response.json({}, { status: 404 }),
    Response.json({ code: 200, message: '', data: null }),
    Response.json({ code: 200, message: '', data: { id: 'a/b c', displayName: 'Item', extra: '<placeholder>' } }),
  ]
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(url, '/admin/v1/api/catalog/models/a/b%20c')
    assert.equal(init.method, 'GET')
    return responses.shift()
  })
  const read = () => client.controlApi.catalogChoice('models', 'a/b c')
  assert.equal(await read(), null)
  await assert.rejects(read, { status: 403 })
  await assert.rejects(read, { httpStatus: 404 })
  await assert.rejects(read)
  assert.deepEqual(await read(), { id: 'a/b c', displayName: 'Item', name: undefined })
})

test('列表加载后 ID 被抢先创建，409 保留父子草稿，改名重试仍只新增，返回编辑才用 PUT', async t => {
  const writes = []
  t.mock.method(client.controlApi, 'listCatalog', async () => [{ id: model.vendorId }])
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    writes.push([init.method, url])
    return Response.json(writes.length === 1
      ? { code: 409, data: null, message: '此 ID 已存在。' }
      : { code: 200, data: null, message: '' })
  })
  const { page } = await render(editorPath, {}, { data: {}, loadAll() {} })
  await page.openEdit('models', model)
  page.modelForm.displayName = '保留草稿'
  await page.createRelated('vendors')
  Object.assign(page.vendForm, { id: 'taken', name: '新厂商' })
  await page.saveEditor()
  assert.deepEqual(writes, [['POST', '/admin/v1/api/catalog/vendors/taken']])
  assert.ok(page.editorError.includes('已存在'))
  assert.equal(page.editorKind, 'vendors')
  assert.equal(page.vendForm.name, '新厂商')
  assert.equal(page.modelForm.vendorId, model.vendorId)
  page.vendForm.id = 'another'
  await page.saveEditor()
  assert.equal(page.editorKind, 'models')
  assert.equal(page.modelForm.vendorId, 'another')
  assert.equal(page.modelForm.displayName, '保留草稿')
  await page.saveEditor()
  await page.openCreate('publications')
  page.pubForm.publicModel = 'a/b c'
  await page.saveEditor()
  assert.deepEqual(writes.slice(1), [
    ['POST', '/admin/v1/api/catalog/vendors/another'],
    ['PUT', '/admin/v1/api/catalog/models/tag-check'],
    ['POST', '/admin/v1/api/catalog/publications/a/b%20c'],
  ])
})

test('演示新增同 ID 不覆盖或增加版本，原有编辑仍合并字段', async () => {
  const state = demo.createControlDemoState()
  const api = createCatalogApi({ adminSession: { mode: 'demo', demo: state } })
  const add = name => api.saveCatalog('providers', 'duplicate', { name, description: 'first' }, { createOnly: true })
  await add('original')
  const revision = state.catalogRevision
  await assert.rejects(add('replacement'), { status: 409 })
  assert.equal(state.catalogRevision, revision)
  assert.equal((await api.catalogChoice('providers', 'duplicate')).name, 'original')
  await api.saveCatalog('providers', 'duplicate', { name: 'edited' })
  assert.equal((await api.catalogChoice('providers', 'duplicate')).description, 'first')
  assert.equal((await api.catalogChoice('providers', 'duplicate')).name, 'edited')
})

test('导入中的新建供应商和型号独立保存，取消、冲突与失败保留草稿，成功只回填对应 ID', async t => {
  const { page: editor, writes } = await relatedEditor(t)
  let opened
  const { page } = await render(importPath, {}, { active: true, onCreate(kind, accept) { opened = editor.openCreate(kind, false, accept) } })
  t.mock.method(client.controlApi, 'catalogChoice', async (_, id) => {
    if (id === 'offline') throw new Error('offline')
    return id === 'existing' ? { id } : null
  })
  page.importJsonText = JSON.stringify(sampleBatch)
  Object.assign(page.multiKeyForm, { keysText: '<placeholder>', providerId: 'previous', upstreamModel: 'chat', nameTemplate: 'ep-{index}' })
  page.createChoice('providers')
  await opened
  editor.closeEditor()
  assert.equal(page.multiKeyForm.providerId, 'previous')
  page.createChoice('providers')
  await opened
  Object.assign(editor.provForm, { id: 'existing', name: 'Sample', credAction: 'managed', managedApiKey: '<child>' })
  await editor.saveEditor()
  assert.ok(editor.editorError.includes('已存在'))
  editor.provForm.id = 'offline'
  await editor.saveEditor()
  assert.equal(editor.editorError, 'offline')
  assert.equal(page.multiKeyForm.providerId, 'previous')
  assert.equal(writes.length, 0)
  editor.provForm.id = 'new-source'
  await editor.saveEditor()
  assert.equal(page.multiKeyForm.providerId, 'new-source')
  assert.ok(!JSON.stringify(page.selectedProviders).includes('<child>'))
  assert.equal(editor.provForm.managedApiKey, '')
  page.createChoice('models')
  await opened
  Object.assign(editor.modelForm, { id: 'new-model', displayName: 'Model' })
  await editor.saveEditor()
  assert.deepEqual(writes.map(w => w.kind), ['providers', 'models'])
  assert.equal(page.multiKeyForm.modelId, 'new-model')
  assert.equal(page.multiKeyForm.upstreamModel, 'chat')
  assert.equal(page.multiKeyForm.nameTemplate, 'ep-{index}')
  assert.equal(page.multiKeyForm.keysText, '<placeholder>')
  assert.equal(page.importJsonText, JSON.stringify(sampleBatch))
})

test('发现后新建默认型号保留筛选和勾选，生成草稿时优先匹配 ID 和编码，未匹配才用默认', async t => {
  const models = [{ id: 'exact' }, { id: 'by-code' }, { id: 'other' }]
  let pick
  const { page } = await render(importPath, {}, { onCreate(kind, accept) { assert.equal(kind, 'models'); pick = accept } })
  const lists = t.mock.method(client.controlApi, 'listCatalog', async () => [{ id: 'exact' }, { id: 'mapped', modelCode: 'BY-CODE' }])
  t.mock.method(client.controlApi, 'discoverProviderModels', async () => ({ ok: true, models }))
  page.discoverDialog = { open: true, showModal() {}, close() { this.open = false } }
  await page.openDiscoverModels({ id: 'source' })
  assert.equal(lists.mock.callCount(), 0)
  assert.equal(page.discoverFallbackModelId, '')
  page.discoverSearch = 'exact'
  page.selectAllFilteredDiscovered()
  page.discoverSearch = 'o'
  page.selectAllFilteredDiscovered()
  page.createChoice('models', true)
  pick({ id: 'new' })
  assert.equal(page.discoverSearch, 'o')
  assert.deepEqual(page.discoverSelectedIds, ['exact', 'by-code', 'other'])
  assert.equal(page.discoverFallbackModelId, 'new')
  assert.equal(page.multiKeyForm.modelId, '')
  assert.equal(page.importJsonText, '')
  await page.exportDiscoveredToImport()
  assert.equal(lists.mock.callCount(), 1)
  assert.deepEqual(JSON.parse(page.importJsonText).map(item => item.config.modelId), ['exact', 'mapped', 'new'])
})

test('远程分页忽略晚到结果，失败可重试，多选仅追加本页并保留顺序，按回车移除已有项', async () => {
  const events = []
  const calls = []
  const request = filters => new Promise((resolve, reject) => calls.push({ filters, resolve, reject }))
  const { page } = await render(pickerPath, {}, {
    label: 'Select', modelValue: ['other', 'present'], loadPage: request,
    'onUpdate:modelValue': value => events.push(value),
  })
  page.open = true
  page.query = 'old'
  const first = page.fetchPage(1)
  page.query = 'new'
  const second = page.fetchPage(21)
  assert.deepEqual(calls[1].filters, { page: 21, size: 50, q: 'new' })
  calls[1].resolve({ items: [{ id: 'present' }, { id: 'next' }], total: 1002 })
  await second
  calls[0].resolve({ items: [{ id: 'expired' }], total: 1 })
  await first
  assert.deepEqual(page.results.map(row => row.id), ['present', 'next'])
  page.selectPage()
  page.onKey({ key: 'Enter', preventDefault() {}, stopPropagation() {} })
  assert.deepEqual(events, [['other', 'present', 'next'], ['other']])
  const third = page.fetchPage(1)
  calls[2].reject(new Error('offline'))
  await third
  assert.equal(page.failed, true)
  assert.deepEqual(page.results, [])
  const retry = page.fetchPage(1)
  calls[3].resolve({ items: [], total: 0 })
  await retry
  assert.equal(page.failed, false)
  assert.deepEqual(page.results, [])
})

test('公开模型新建型号和厂商逐层回填，切回旧型号恢复该型号的顺序、报价与协议覆盖', async t => {
  const { page, writes } = await relatedEditor(t)
  const endpoints = [{ endpointId: 'first', publicQuote: true }]
  await page.openEdit('publications', {
    publicModel: 'group/chat', modelId: model.id, endpoints, active: true, apiEndpoints: { 'openai-chat': ['first'] },
  })
  page.pubForm.groupIdsText = 'enterprise, draft'
  page.addPubEp('first')
  page.addPubEp('other')
  assert.deepEqual(page.pubForm.endpoints, endpoints)
  page.addPubEp('backup')
  page.movePubEp(1, -1)
  assert.deepEqual(page.endpointOptions('first').map(o => o.id), ['first'])
  assert.equal(page.unusedEndpoints.length, 0)
  await page.createRelated('models')
  Object.assign(page.modelForm, { id: 'fresh/model', displayName: '自建型号' })
  await page.createRelated('vendors')
  Object.assign(page.vendForm, { id: 'fresh', name: '新厂商' })
  await page.saveEditor()
  assert.equal(page.editorKind, 'models')
  assert.equal(page.editorIsNew, true)
  assert.equal(page.modelForm.vendorId, 'fresh')
  assert.equal(page.modelForm.displayName, '自建型号')
  await page.saveEditor()
  assert.equal(page.editorKind, 'publications')
  assert.equal(page.editorIsNew, false)
  assert.equal(page.pubForm.publicModel, 'group/chat')
  assert.equal(page.pubForm.groupIdsText, 'enterprise, draft')
  assert.equal(page.pubForm.modelId, 'fresh/model')
  assert.deepEqual(page.pubForm.endpoints, [])
  assert.deepEqual(page.pubForm.apiEndpointsRows, [])
  assert.deepEqual(writes.map(w => w.kind), ['vendors', 'models'])
  assert.equal(writes[1].payload.vendorId, 'fresh')
  page.selectModel(model.id)
  await page.saveEditor()
  assert.deepEqual(writes[2].payload.endpoints, [{ endpointId: 'backup', publicQuote: false }, ...endpoints])
  assert.deepEqual(writes[2].payload.apiEndpoints, { 'openai-chat': ['first'] })
})

test('接入点继承发布型号，供应商保存或取消不清空上层凭据，也不把凭据带入选项', async t => {
  const { data, page, writes } = await relatedEditor(t)
  await page.openCreate('publications')
  page.selectModel('second')
  page.addPubEp('other')
  await page.createRelated('endpoints')
  assert.equal(page.epForm.modelId, 'second')
  Object.assign(page.epForm, { id: 'secondary', credAction: 'managed', managedApiKey: '<endpoint-placeholder>' })
  await page.createRelated('providers')
  page.provForm.managedApiKey = '<cancelled-placeholder>'
  page.closeEditor()
  assert.equal(page.provForm.managedApiKey, '')
  assert.equal(page.epForm.managedApiKey, '<endpoint-placeholder>')
  assert.deepEqual(writes, [])
  await page.createRelated('providers')
  Object.assign(page.provForm, { id: 'new-source', name: '自建供应商', credAction: 'managed', managedApiKey: '<provider-placeholder>' })
  await page.saveEditor()
  assert.equal(page.epForm.providerId, 'new-source')
  assert.equal(page.epForm.managedApiKey, '<endpoint-placeholder>')
  assert.equal(page.provForm.managedApiKey, '')
  await page.saveEditor()
  assert.equal(page.epForm.managedApiKey, '')
  assert.equal(page.editorKind, 'publications')
  assert.equal(page.editorIsNew, true)
  assert.deepEqual(page.pubForm.endpoints, [
    { endpointId: 'other', publicQuote: false }, { endpointId: 'secondary', publicQuote: false },
  ])
  assert.deepEqual(writes.map(w => w.kind), ['providers', 'endpoints'])
  assert.equal(writes[1].payload.modelId, 'second')
  assert.equal(writes[1].payload.providerId, 'new-source')
  assert.ok(!JSON.stringify(data).includes('-placeholder>'))
})

test('快捷新建禁止覆盖已有 ID，取消返回原表单，保留编辑时显式清空的发布日期', async t => {
  const { page, writes } = await relatedEditor(t)
  await page.openEdit('models', model)
  page.modelForm.releaseDate = ''
  await page.createRelated('vendors')
  Object.assign(page.vendForm, { id: 'vendor', name: '重复' })
  await page.saveEditor()
  assert.equal(page.editorKind, 'vendors')
  assert.ok(page.editorError.includes('已存在'))
  assert.deepEqual(writes, [])
  page.closeEditor()
  assert.equal(page.editorKind, 'models')
  assert.equal(page.modelForm.vendorId, 'vendor')
  assert.equal(page.editorError, '')
  await page.saveEditor()
  assert.equal(writes.length, 1)
  assert.equal(writes[0].payload.clearReleaseDate, true)
})

test('模型库按行显示厂商名，规格都缺失只显示一个占位，保留单项与真实零', async () => {
  const paged = [
    { ...model, vendorName: '智谱 AI', contextWindow: -1, maxOutputTokens: -1 },
    { ...model, id: 'embedding', contextWindow: 8192, maxOutputTokens: -1 },
    { ...model, id: 'output', contextWindow: null, maxOutputTokens: 512 },
    { ...model, id: 'zero', contextWindow: 1024, maxOutputTokens: 0 },
  ]
  const { html } = await render('views/CatalogView', { tab: 'models', paged })
  assert.ok(html.includes('智谱 AI · '))
  assert.ok(html.includes('vendor · '))
  for (const text of ['—', '8K / —', '— / 512', '1K / 0']) assert.ok(html.includes('>' + text + '</td>'), text)
  assert.ok(!html.includes('未知 / 未知'))
})

test('演示目录中千问和万相同属阿里巴巴，分页查询使用当前厂商名称', async () => {
  const state = demo.createControlDemoState()
  const api = createCatalogApi({ adminSession: { mode: 'demo', demo: state } })
  const models = await api.listCatalog('models')
  for (const id of ['qwen4-max', 'wan3.0-video']) {
    const row = models.find(m => m.id === id)
    assert.equal(row.vendorId, 'alibaba')
    assert.equal(row.vendorName, '阿里巴巴')
  }
  const filtered = await api.listCatalog('models', { q: '阿里巴巴' })
  assert.deepEqual(filtered.items.map(m => m.id).sort(), ['qwen4-max', 'wan3.0-video'])
  await api.saveCatalog('vendors', 'alibaba', { name: '自定义厂商名' })
  assert.equal((await api.listCatalog('models', { q: '阿里巴巴' })).total, 0)
  assert.equal((await api.listCatalog('models', { q: '自定义厂商名' })).total, 2)
  const { items } = await api.listCatalog('models', { q: 'wan3.0-video', size: 1 })
  assert.equal(items[0].vendorName, '自定义厂商名')
})

test('新增模型按会话时区预填当天，可清空，编辑时只回填原上架日期', async t => {
  const vendors = [{ id: model.vendorId }]
  const calls = intercept(t, vendors, {}, vendors, vendors)
  const { page } = await render(editorPath, {}, { data: {}, loadAll() {} })
  const previousZone = client.adminSession.timeZone
  t.after(() => { client.adminSession.timeZone = previousZone })
  t.mock.timers.enable({ apis: ['Date'], now: Date.UTC(2026, 11, 31, 12) })
  client.adminSession.timeZone = 'Pacific/Kiritimati'

  await page.openCreate('models')
  const today = page.modelForm.releaseDate
  Object.assign(page.modelForm, { id: 'undated', displayName: '日期未知', releaseDate: '' })
  await page.saveEditor()
  await page.openEdit('models', model)
  const known = page.modelForm.releaseDate
  await page.openEdit('models', { ...model, releaseDate: '1970-01-01' })
  assert.deepEqual(
    { today, cleared: calls[1][2].releaseDate, known, unknown: page.modelForm.releaseDate },
    { today: '2027-01-01', cleared: null, known: model.releaseDate, unknown: '' },
  )
})

test('模型角标与自由标签双向同步，单独勾选只更新标签，取消推荐同时清除别名', async t => {
  const vendors = [{ id: model.vendorId }]
  const calls = intercept(t, vendors, {}, vendors, {})
  const { page } = await render(editorPath, {}, { data: {}, loadAll() {} })
  await page.openEdit('models', model)
  const checked = () => page.selectedBadges.map(badge => badge.tag)
  const toggle = key => page.toggleModelBadge(page.modelBadges.find(badge => badge.tag === key))
  assert.deepEqual(checked(), ['recommended', 'hot'])
  page.modelForm.tagsText = ' FeatureD，Recommended, Free-Tag, free-TAG, NEW, new ,'
  assert.deepEqual(checked(), ['recommended', 'new'])
  toggle('recommended')
  assert.equal(page.modelForm.tagsText, 'free-tag, new')
  toggle('hot')
  assert.equal(page.modelForm.tagsText, 'free-tag, new, hot')
  assert.deepEqual(checked(), ['new', 'hot'])
  await page.saveEditor()
  assert.deepEqual(calls[1], ['/admin/v1/api/catalog/models/tag-check', 'PUT', { tags: ['free-tag', 'new', 'hot'] }])

  await page.openEdit('models', { ...model, tags: ['recommended'] })
  toggle('recommended')
  assert.equal(page.modelForm.tagsText, '')
  await page.saveEditor()
  assert.deepEqual(calls[3][2], { tags: [] })
})

test('勾选角标同时清除日期或规格仍发送清除指令，新建模型沿用完整表单', async t => {
  const vendors = [{ id: model.vendorId }]
  const calls = intercept(t, vendors, {}, vendors, {})
  const { page } = await render(editorPath, {}, { data: {}, loadAll() {} })
  await page.openEdit('models', model)
  page.toggleModelBadge(page.modelBadges.find(badge => badge.tag === 'new'))
  page.modelForm.releaseDate = ''
  page.modelForm.maxOutputTokens = ''
  await page.saveEditor()
  const edit = calls[1][2]
  assert.equal(edit.clearReleaseDate, true)
  assert.equal(edit.maxOutputTokens, -1)
  assert.equal(edit.contextWindow, model.contextWindow)
  assert.deepEqual(edit.tags, ['featured', 'free-tag', 'hot', 'new'])

  await page.openCreate('models')
  assert.deepEqual(page.selectedBadges, [])
  Object.assign(page.modelForm, { id: 'second', displayName: '模型乙', tagsText: ' HOT, Hot, 空间， RECOMMENDED ' })
  await page.saveEditor()
  const created = calls[3][2]
  assert.equal(created.vendorId, model.vendorId)
  assert.equal(created.displayName, '模型乙')
  assert.deepEqual(created.tags, ['hot', '空间', 'recommended'])
  assert.equal(created.clearReleaseDate, undefined)
})

test('模型编辑器和列表呈现全部手动角标，推荐别名不重复，自动上新不回写成运营标签', async () => {
  const tags = ['featured', 'RECOMMENDED', 'hot', 'New']
  const { html: editor } = await render(editorPath, { editorKind: 'models' }, { data: { vendors: [] } },
    page => { page.modelForm.tagsText = tags.join(', ') })
  const options = editor.split('aria-label="模型广场角标"')[1].split('id="model-tags"')[0]
  assert.equal(options.split(' checked').length - 1, 3)
  for (const text of ['推荐', '上新', '热门']) assert.ok(options.includes(text))
  const recent = { ...model, id: 'recent', tags: [], releaseDate: new Date().toISOString().slice(0, 10) }
  const { html: list } = await render('views/CatalogView', { tab: 'models', paged: [{ ...model, tags }, recent] })
  const names = list.split('class="model-heading"').slice(1).map(block => block.split('</div>')[0])
  assert.equal(names.length, 2)
  for (const label of ['推荐', '新', '热门']) {
    assert.equal(names[0].split('>' + label + '</span>').length - 1, 1)
    assert.ok(!names[1].includes('>' + label + '</span>'))
  }
})

test('目录保存与下线保留渠道分隔符，拒绝空段和相对路径', async t => {
  const calls = intercept(t, {}, {})
  const payload = { displayName: 'Kimi K3' }
  await client.controlApi.saveCatalog('models', 'kimi/kimi-k3', payload)
  await client.controlApi.deleteCatalog('models', 'channel/a b?#')
  for (const invalid of ['../model', 'a/./x', 'a//b', '/model', 'a/']) {
    await assert.rejects(client.controlApi.saveCatalog('models', invalid, payload), { message: '此 ID 包含无效路径段' })
    await assert.rejects(client.controlApi.deleteCatalog('models', invalid), { message: '此 ID 包含无效路径段' })
  }
  assert.deepEqual(calls, [
    ['/admin/v1/api/catalog/models/kimi/kimi-k3', 'PUT', payload],
    ['/admin/v1/api/catalog/models/channel/a%20b%3F%23', 'DELETE', null],
  ])
})

test('按协议选候选只接受同底模的可用入站协议，改序独立，移出默认候选后不得静默丢项', async t => {
  const { data, page, writes } = await relatedEditor(t)
  await page.openEdit('publications', {
    publicModel: 'group/chat', modelId: model.id, active: true,
    endpoints: [{ endpointId: 'first', publicQuote: true }, { endpointId: 'backup', publicQuote: false }],
    apiEndpoints: { 'openai-chat': ['first', 'backup'], 'openai-responses': [] },
  })
  Object.assign(data.endpoints[0], { protocols: ['openai-chat'] })
  Object.assign(data.endpoints[1], { protocols: ['openai-responses'], protocolConversions: { 'openai-chat': 'openai-responses' } })
  assert.deepEqual(page.routeChoices('openai-chat').map(e => e.id), ['first', 'backup'])
  assert.deepEqual(page.routeChoices('openai-responses').map(e => e.id), ['backup'])
  const rows = page.pubForm.apiEndpointsRows
  page.movePubEp(1, -1, rows[0].endpointIds)
  assert.deepEqual(page.publicationRoutes(), { 'openai-chat': ['backup', 'first'], 'openai-responses': [] })
  rows[1].api = 'openai-chat'
  assert.throws(() => page.publicationRoutes())
  rows[1].api = 'openai-responses'
  const backup = page.pubForm.endpoints.pop()
  await page.saveEditor()
  assert.ok(page.editorError.includes('backup'))
  assert.deepEqual(writes, [])
  page.pubForm.endpoints.push(backup)
  await page.saveEditor()
  assert.deepEqual(writes[0].payload.apiEndpoints, { 'openai-chat': ['backup', 'first'], 'openai-responses': [] })
  assert.deepEqual(writes[0].payload.endpoints.map(e => e.endpointId), ['first', 'backup'])
})

test('分协议新增接入点继承协议，独立提交后回填该协议和默认候选，不提交公开模型', async t => {
  const { page, writes } = await relatedEditor(t)
  await page.openCreate('publications')
  page.addRoute()
  const route = page.pubForm.apiEndpointsRows[0]
  route.api = 'openai-responses'
  await page.createRelated('endpoints', route)
  assert.deepEqual(page.epForm.protocols, ['openai-responses'])
  page.epForm.id = 'edge-b'
  await page.saveEditor()
  assert.equal(page.editorError, '')
  assert.deepEqual(writes.map(item => item.kind), ['endpoints'])
  assert.deepEqual(route.endpointIds, ['edge-b'])
  assert.deepEqual(page.pubForm.endpoints.at(-1), { endpointId: 'edge-b', publicQuote: false })
})

test('Kimi 按团队再按发布名选渠道，保留停用渠道诊断，上级切换清除旧目标', async t => {
  const { page } = await render('components/catalog/ChannelOperations', {}, { tab: 'prepaidBatch' })
  const requests = t.mock.method(client.controlApi, 'listCatalog', async () => ({ total: 1, items: [{ id: 'draft', enabled: false }] }))
  const filters = { q: 'dra', page: 1, size: 50 }
  assert.deepEqual(await page.batchEndpointPage(filters), { items: [], total: 0 })
  assert.equal(requests.mock.callCount(), 0)
  page.chooseTeam('a')
  page.choosePublication({ id: 'vendor/one', modelId: 'model' })
  assert.equal((await page.batchEndpointPage(filters)).items[0].id, 'draft')
  assert.deepEqual(requests.mock.calls[0].arguments, ['endpoints', { ...filters, kimiBatchModelId: 'model' }])
  page.pbForm.endpointId = 'draft'
  page.pbResult = { ready: false }
  page.choosePublication({ id: 'alias', modelId: 'model' })
  assert.equal(page.pbForm.endpointId, '')
  assert.equal(page.pbResult, null)
  page.chooseTeam('b')
  assert.equal(page.pbForm.publicModel, '')
  assert.equal(page.batchModel, '')
})

test('演示候选在分页前限制厂商与官方 Batch 渠道，不以是否上架代替准入诊断', async () => {
  const base = { modelId: 'm', providerId: 'kimi-official', protocols: ['openai-batch'] }
  const state = {
    models: [{ id: 'm', vendorId: 'vendor' }],
    publications: [{ publicModel: 'other', modelId: 'different' }, { publicModel: 'alias', modelId: 'm' }],
    endpoints: [
      { ...base, id: 'a', providerId: 'reseller' }, { ...base, id: 'b', protocols: ['openai-chat'] },
      { ...base, id: 'c', modelId: 'different' }, { ...base, id: 'd', enabled: false },
    ],
  }
  const api = createCatalogApi({ adminSession: { mode: 'demo', demo: state } })
  const eps = await api.listCatalog('endpoints', { size: 1, kimiBatchModelId: 'm' })
  const pubs = await api.listCatalog('publications', { size: 1, vendorId: 'vendor' })
  assert.deepEqual(eps.items.map(e => e.id), ['d'])
  assert.deepEqual(pubs.items.map(p => p.publicModel), ['alias'])
  assert.equal(eps.total, 1)
  assert.equal(pubs.total, 1)
  state.teams = [{ id: 'team', models: ['alias'] }]
  const blocked = await api.getPrepaidBatch('team', 'alias', 'd')
  assert.equal(blocked.ready, false)
  assert.deepEqual(blocked.missingFields, ['publication.active', 'publication.endpoints', 'endpoint.enabled'])
  await assert.rejects(api.savePrepaidBatch('team', 'alias', 'd'))
  assert.equal(state.prepaidBatches, undefined)
})

function accountScope(t, ...permissions) {
  const previous = client.adminSession.permissions
  t.after(() => { client.adminSession.permissions = previous })
  client.adminSession.permissions = ['accounts', ...permissions]
}

test('批量粘贴保留顺序和旧授权，校验斜杠别名，回读生效项绝不加入显式授权', async t => {
  accountScope(t, 'catalog')
  const team = { id: 't', models: ['static'], effectiveModels: ['not-explicit'] }
  const { page } = await render('components/catalog/TeamModelGrants', {}, { team })
  const lookups = t.mock.method(client.controlApi, 'catalogChoice', async (kind, name) =>
    name === 'unmatched' ? null : { publicModel: name })
  const write = t.mock.method(client.controlApi, 'setTeamModels', async () => {})
  t.mock.method(client.controlApi, 'getTeam', async () => ({ ...team, models: ['static', 'alias/2', 'alias/1'] }))
  page.text = 'static, alias/2， alias/1\r\n alias/2, unmatched,../other'
  await page.checkNames()
  assert.deepEqual(page.explicit, ['static', 'alias/2', 'alias/1'])
  assert.deepEqual(page.unmatched, ['unmatched', '../other'])
  assert.deepEqual(lookups.mock.calls.map(c => c.arguments[1]), ['alias/2', 'alias/1', 'unmatched'])
  await page.saveModels()
  assert.equal(write.mock.callCount(), 0)
  page.text = ''
  await page.saveModels()
  assert.deepEqual(write.mock.calls[0].arguments, ['t', ['static', 'alias/2', 'alias/1']])
  assert.deepEqual(team.models, ['static'])
  assert.deepEqual(page.effective, ['not-explicit'])
})

test('用户搜索和关联开户仅回填已确认的 ID，父表单取消不加人，普通加入不覆盖并发授予的角色', async t => {
  accountScope(t)
  const { page } = await render('views/AccountsView')
  page.selectedTeam = { id: 'choice-team' }
  page.teamDialog = { open: true }
  page.newUserDialog = { showModal() {}, close() {} }
  page.memberQuery = 'keep search'
  const search = t.mock.method(client.controlApi, 'getAccountPage', async () =>
    ({ items: [{ id: 'existing', login: 'test', displayName: '用户', email: 'unused' }], total: 1 }))
  const result = await page.memberPageOptions({ page: 21, size: 50, q: 'keyword' })
  assert.deepEqual(result.items, [{ id: 'existing', name: 'test · 用户' }])
  assert.deepEqual(search.mock.calls[0].arguments, ['users', 21, 50, 'keyword', 'choice-team'])
  const writes = t.mock.method(client.controlApi, 'addTeamMember', async () => {})
  t.mock.method(client.controlApi, 'createUser', async () => ({ id: 'new-id' }))
  t.mock.method(client.controlApi, 'listTeamMembers', async () => ({ items: [], total: 0 }))
  page.addMemberUserId = 'existing'
  page.openNewUser(true)
  page.newUser.password = '<placeholder>'
  page.closeNewUser()
  assert.equal(page.newUser.password, '')
  assert.equal(page.addMemberUserId, 'existing')
  page.openNewUser(true)
  page.newUser.login = 'chosen'
  await page.createUser()
  assert.equal(page.addMemberUserId, 'new-id')
  assert.equal(page.memberQuery, 'keep search')
  assert.equal(writes.mock.callCount(), 0)
  await page.addMember()
  assert.deepEqual(writes.mock.calls[0].arguments, ['choice-team', 'new-id', undefined])
  assert.equal(page.addMemberUserId, '')
})

test('误贴完整密钥不会发起远程搜索或按公开名查询，也不保留在粘贴区', async t => {
  accountScope(t, 'catalog')
  const value = 'sk-' + 'x'.repeat(43)
  const load = t.mock.fn(async () => ({ items: [], total: 0 }))
  const picker = await render(pickerPath, {}, { label: 'model', loadPage: load })
  picker.page.open = true
  picker.page.query = value
  await picker.page.fetchPage(1)
  assert.equal(load.mock.callCount(), 0)
  const check = t.mock.method(client.controlApi, 'catalogChoice', assert.fail)
  const { page } = await render('components/catalog/TeamModelGrants', {}, { team: { id: 't', models: ['legacy'] } })
  page.text = 'alias, ' + value
  await page.checkNames()
  assert.equal(check.mock.callCount(), 0)
  assert.deepEqual(page.explicit, ['legacy'])
  assert.equal(page.text, 'alias')
})
