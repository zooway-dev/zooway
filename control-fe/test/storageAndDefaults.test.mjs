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
    await assert.rejects(client.controlApi.saveCatalog('models', invalid, payload), { message: '目录标识包含无效路径段' })
    await assert.rejects(client.controlApi.deleteCatalog('models', invalid), { message: '目录标识包含无效路径段' })
  }
  assert.deepEqual(calls, [
    ['/admin/v1/api/catalog/models/kimi/kimi-k3', 'PUT', payload],
    ['/admin/v1/api/catalog/models/channel/a%20b%3F%23', 'DELETE', null],
  ])
})
