import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'

let vite, client, supplierTabs, taskTabs
const billing = '/admin/v1/api/billing'
const response = data => Response.json({ code: 200, message: '', data })

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  client.adminSession.permissions = ['finance']
  supplierTabs = (await vite.ssrLoadModule('/src/components/billing/SupplierTabs.vue')).default
  taskTabs = (await vite.ssrLoadModule('/src/components/billing/TaskTabs.vue')).default
})
after(async () => vite?.close())

async function render(view, tab, initial = {}) {
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(props, ctx) {
      const bindings = view.setup(props, ctx)
      page = proxyRefs(bindings)
      Object.assign(page, initial)
      return bindings
    },
  }, { tab }))
  return { page, html }
}

test('金额默认保留全部有效位，原生用量、采购和应收不会被舍入到同一值', async () => {
  assert.equal(client.fmtMoney('0.00006350'), '¥0.0000635')
  assert.equal(client.fmtMoney('0.0000762000'), '¥0.0000762')
  assert.equal(client.fmtMoney('999.5850683200'), '¥999.58506832')
  assert.equal(client.fmtMoney('-0.000000000002', 'USD'), '-$0.000000000002')
  assert.equal(client.fmtMoney('123456789123456789.100000000000000001'), '¥123,456,789,123,456,789.100000000000000001')
  assert.equal(client.fmtMoney('0'), '¥0.00')
  assert.equal(client.fmtMoney('-1', 'CNY', { sentinelUnknown: true }), '—')
  assert.equal(client.fmtMoney('2.555', 'CNY', { maxFrac: 2 }), '¥2.56')
  const { html } = await render(supplierTabs, 'nativeUsage', { nativeRows: [{ saleAmount: '0.00000180', saleCurrency: 'CNY' }] })
  assert.ok(html.includes('¥0.0000018'))
  assert.ok(html.includes('复制完整精确值 0.00000180'))
})

function afterAmountHint(html, attribute, amount) {
  const rest = html.split(attribute + '="' + amount + '"')[1]
  assert.ok(rest, '未找到完整金额提示 ' + amount)
  return rest.slice(rest.indexOf('>') + 1).trimStart()
}

test('运营后付汇总舍入到分，负一调账和不足一分的欠款保留精确提示', async () => {
  const view = (await vite.ssrLoadModule('/src/components/PostpaidSummary.vue')).default
  const rows = [{ currency: 'CNY', receivable: '123.0050', adjustment: '-1', received: '122.001', outstanding: '0.0040' }]
  const html = await renderToString(createSSRApp(view, { rows }))
  assert.equal(afterAmountHint(html, 'title', '¥123.0050').split('<')[0].trim(), '¥123.01')
  assert.equal(afterAmountHint(html, 'data-el-tooltip', '-¥1').split('<')[0].trim(), '-¥1.00')
  assert.equal(afterAmountHint(html, 'data-el-tooltip', '¥122.001').split('<')[0].trim(), '¥122.00')
  assert.equal(afterAmountHint(html, 'data-el-tooltip', '¥0.0040').split('</strong>')[0], '&lt; ¥0.01')
})

test('运营原生用量列表分开显示微额，标题和复制按钮仍带原始小数', async () => {
  const nativeRows = ['0.0000762000', '0.00006350', '-1'].map(saleAmount => ({ saleCurrency: 'CNY', saleAmount }))
  const { html } = await render(supplierTabs, 'nativeUsage', { nativeRows })
  for (const [raw, shown] of [['0.0000762000', '0.000076'], ['0.00006350', '0.000064']]) {
    const cell = afterAmountHint(html, 'title', '¥' + raw).split('</td>')[0]
    assert.equal(cell.split('<')[0].trim(), '¥' + shown)
    assert.ok(cell.includes('aria-label="复制完整精确值 ' + raw + '"'))
    assert.ok(!cell.includes('title="复制完整精确值 ' + raw + '"'))
  }
  assert.ok(!html.includes('复制完整精确值 -1'))
  assert.ok(!html.includes('-¥1.00'))
})

test('实机钱包流水和冻结明细协商列名，保留原请求号和精确金额', async t => {
  const paths = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    paths.push(url.split('?')[0])
    assert.equal(init.method, 'GET')
    const row = init.headers.Accept === 'application/vnd.llmgateway.control.v1+json'
      ? { requestId: 'request-a', createTime: '2026-11-30T00:00:00Z' } : { request_id: 'request-a' }
    return response([{ ...row, amount: '0.200000000000000001' }])
  })
  const range = { from: '2026-11-29T00:00:00Z', to: '2026-12-01T00:00:00Z' }
  for (const read of [client.controlApi.listAdminWalletEntries, client.controlApi.listAdminWalletReservations]) {
    const [row] = await read('team-a', range)
    assert.equal(row.requestId, 'request-a')
    assert.equal(row.createTime, '2026-11-30T00:00:00Z')
    assert.equal(row.amount, '0.200000000000000001')
  }
  assert.deepEqual(paths, [billing + '/wallets/team-a/entries', billing + '/wallets/team-a/reservations'])
})

test('按页查账和原单精确匹配不会退回最近 100 条，保留十进制末位和所有权路径', async t => {
  const paths = []
  const amount = '0.200000000000000001'
  const reference = '70010001-0000-4000-8000-000000000001'
  const reply = t.mock.method(globalThis, 'fetch', async (path, options) => {
    assert.equal(options.method, 'GET')
    paths.push(path)
    const q = new URLSearchParams(path.split('?')[1])
    return response({ items: [{ amount }], total: 150, page: Number(q.get('page')), size: Number(q.get('size')) })
  })
  const { listAdminWalletEntries, listAdminWalletReservations } = client.controlApi
  const page = await listAdminWalletEntries('team-a', { from: 'a', to: 'b', page: 7, size: 20 })
  assert.equal(page.items[0].amount, amount)
  assert.equal(page.total, 150)
  await listAdminWalletEntries('team-a', { reference, page: 1, size: 2 })
  await listAdminWalletReservations('team-a', { requestId: 'r-a', state: 'held', page: 1, size: 1 })
  await assert.rejects(listAdminWalletEntries('team-a', { page: 1, limit: 100 }))
  assert.deepEqual(paths, [
    billing + '/wallets/team-a/entries?page=7&size=20&from=a&to=b',
    billing + '/wallets/team-a/entries?page=1&size=2&reference=' + reference,
    billing + '/wallets/team-a/reservations?page=1&size=1&state=held&requestId=r-a',
  ])
  reply.mock.mockImplementationOnce(async () => response([]))
  await assert.rejects(listAdminWalletEntries('team-a', { reference }))
})

test('Key 归属与速率历史不会把粘贴的密钥写进 URL', async t => {
  const calls = t.mock.method(globalThis, 'fetch', async () => response({}))
  const pasted = 'sk-' + '<placeholder>'.repeat(4)
  await assert.rejects(client.controlApi.getKeyOwner(pasted))
  await assert.rejects(client.controlApi.getCustomerRateHistory(pasted, {}))
  assert.equal(calls.mock.callCount(), 0)
})

test('释放任务占位拒绝空原因，实机沿用原始请求号，演示回查仅改变所选任务', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push([init.method, url, JSON.parse(init.body)])
    return response(null)
  })
  const api = client.controlApi
  const id = '01234567-89ab-7def-8123-456789abcdef'
  await assert.rejects(api.releaseTaskConcurrency(id, '  '))
  await api.releaseTaskConcurrency(id, '  trace reviewed  ')
  assert.deepEqual(calls, [['POST', billing + '/tasks/' + id + '/release-concurrency', { reason: 'trace reviewed' }]])
  const { createBillingApi } = await vite.ssrLoadModule('/src/api/billing.js')
  const tasks = [id, 'other'].map(submission_request_id => ({ submission_request_id, concurrency_held: true }))
  const demoApi = createBillingApi({ adminSession: { mode: 'demo', demo: { tasks } } })
  await demoApi.releaseTaskConcurrency(id, 'trace reviewed')
  const { items } = await demoApi.getBillingOpsPage('tasks', 1, 10)
  assert.equal(items[0].concurrencyHeld, false)
  assert.equal(items[0].concurrencyReleased, true)
  assert.equal(items[1].concurrencyHeld, true)
  assert.equal(calls.length, 1)
})

test('实机 Batch 摘要区分计量与任务状态，切换语言不改原始回执', async t => {
  const { locale, setLocale } = await vite.ssrLoadModule('/src/i18n/index.js')
  const initial = locale.value
  t.after(() => setLocale(initial))
  const batchDetail = { id: 'batch_live', endpoint_id: 'meter-lab', meter_status: 'review', imported_items: 0 }
  for (const [lang, label] of [['zh-CN', '计量待核'], ['en', 'Needs review']]) {
    setLocale(lang)
    const { html } = await render(taskTabs, 'batches', { batchDetail })
    const [summary, raw] = html.split('<pre')
    assert.ok(summary.includes(label) && summary.includes('meter-lab'))
    assert.ok(raw.includes(JSON.stringify(batchDetail, null, 2).replaceAll('"', '&quot;')))
  }
  setLocale('zh-CN')
  const { html } = await render(taskTabs, 'batches', { batchDetail: { endpointId: 'other-route', status: 'retry_pending' } })
  assert.ok(html.split('<pre')[0].includes('other-route') && html.includes('等待重试'))
})

test('供应商对账的四种比对结论均显示当前语言', async t => {
  const { locale, setLocale } = await vite.ssrLoadModule('/src/i18n/index.js')
  const initial = locale.value
  t.after(() => setLocale(initial))
  for (const [status, zh, en] of [
    ['pending', '待核对', 'Needs review'], ['no_records', '未找到对账记录', 'No matching records'],
    ['matched', '完全一致', 'Exact match'], ['mismatch', '存在差异', 'Mismatch'],
  ]) {
    for (const [lang, label] of [['zh-CN', zh], ['en', en]]) {
      setLocale(lang)
      const { html } = await render(supplierTabs, 'reconcile', { reconResult: { status } })
      assert.ok(html.includes(label), status + ' ' + lang)
    }
  }
})

test('实机 Batch 查询和补查均无示例值，空白或非法路径不能提交，提交号与公开批次号均可查', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push([init.method, url])
    return response(null)
  })
  const { page, html } = await render(taskTabs, 'batches')
  assert.equal(page.batchIdInput, '')
  assert.ok(!html.includes('batch_demo_001'))
  const buttons = html.split('<button ').slice(1, 3)
  assert.equal(buttons.length, 2)
  assert.ok(buttons.every(button => button.split('>')[0].includes('disabled')))
  for (const id of ['', '  ', 'bad/id', '..', 'a'.repeat(73)]) {
    page.batchIdInput = id
    await page.queryBatch()
    await page.triggerBatchRecheck()
  }
  assert.deepEqual(calls, [])
  const pending = '01234567-89ab-7def-8123-456789abcdef'
  const batch = 'batch_' + '1'.repeat(64)
  page.batchIdInput = pending
  await page.queryBatch()
  page.batchIdInput = '  ' + batch + '  '
  await page.triggerBatchRecheck()
  assert.deepEqual(calls, [
    ['GET', `${billing}/batches/${pending}`],
    ['POST', `${billing}/batches/${batch}/recheck`],
    ['GET', `${billing}/batches/${batch}`],
  ])
})

test('终态无计量和真实的部分计量、待核、无需计量均按回执区分', async () => {
  const tasks = ['rejected', 'failed', 'cancelled', 'canceled'].map(taskStatus => ({ taskStatus, meterStatus: null }))
  for (const meterStatus of ['collected', 'pending', 'review', 'not_billable']) tasks.push({ taskStatus: 'failed', meterStatus })
  const { html } = await render(taskTabs, 'tasks', { tasks })
  assert.equal(html.split('无计量').length - 1, 4)
  for (const label of ['已计量', '待计量', '计量待核', '无需计量']) assert.ok(html.includes(label))
  assert.ok(!html.includes('待受理'))
})

test('供应商对账实机初值留空，未填写和实际零分开，查询与留存绑定同一凭证号', async t => {
  const calls = []
  const reference = 'invoice & 01'
  const endpointId = 'test-endpoint'
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, method: init.method, body: init.body && JSON.parse(init.body) })
    if (init.method === 'GET') return response({ reference, receivedAt: '2026-12-16T01:00:00Z', statement: calls[1].body })
    return response(init.method === 'PUT' ? null : { status: 'matched', tokenDelta: { outputTokens: 0 } })
  })
  const { page, html } = await render(supplierTabs, 'reconcile')
  assert.ok(!html.includes('ds-pro'))
  for (const field of ['endpointId', 'cacheHitTokens', 'cacheMissTokens', 'outputTokens', 'amount']) {
    assert.equal(page.reconForm[field], '')
  }
  await page.loadSupplierStatements()
  await page.runReconcile()
  await page.saveStatement()
  assert.equal(calls.length, 0)
  Object.assign(page.reconForm, { endpointId, cacheHitTokens: ' ', outputTokens: '0' })
  await page.runReconcile()
  await page.saveStatement()
  assert.equal(calls.length, 1)
  assert.equal(calls[0].url, billing + '/reconciliation')
  assert.equal(calls[0].body.cacheHitTokens, null)
  assert.equal(calls[0].body.outputTokens, 0)
  assert.equal(calls[0].body.amount, null)
  assert.equal(calls[0].body.currency, null)
  page.reconForm.amount = '0.000063500000000001'
  page.statementReference = reference
  await page.saveStatement()
  assert.equal(calls.length, 3)
  assert.equal(calls[1].method, 'PUT')
  assert.equal(calls[1].url, billing + '/supplier-statements?reference=invoice+%26+01')
  assert.equal(calls[1].body.amount, '0.000063500000000001')
  assert.equal(calls[1].body.currency, 'CNY')
  assert.equal(calls[1].body.endpointId, endpointId)
  assert.equal(calls[2].method, 'GET')
  assert.equal(calls[2].url, billing + '/supplier-statements?endpointId=test-endpoint&reference=invoice+%26+01')
  assert.equal(page.snapshot.reference, reference)
  assert.equal(page.snapshot.statement.amount, calls[1].body.amount)
})
