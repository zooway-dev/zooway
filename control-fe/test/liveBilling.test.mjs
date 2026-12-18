import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { createSSRApp, proxyRefs } from 'vue'
import { renderToString } from 'vue/server-renderer'

let vite, client, supplierTabs, taskTabs
const billing = '/admin/v1/api/billing'
const response = data => Response.json({ code: 200, message: '', data })

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()],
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

function afterTitle(html, title) {
  const rest = html.split('title="' + title + '"')[1]
  assert.ok(rest, '未找到完整金额标题 ' + title)
  return rest.slice(rest.indexOf('>') + 1).trimStart()
}

test('运营后付汇总舍入到分，负一调账和不足一分的欠款保留精确标题', async () => {
  const view = (await vite.ssrLoadModule('/src/components/PostpaidSummary.vue')).default
  const rows = [{ currency: 'CNY', receivable: '123.0050', adjustment: '-1', received: '122.001', outstanding: '0.0040' }]
  const html = await renderToString(createSSRApp(view, { rows }))
  assert.equal(afterTitle(html, '¥123.0050').split('<')[0].trim(), '¥123.01')
  assert.equal(afterTitle(html, '-¥1').split('<')[0].trim(), '-¥1.00')
  assert.equal(afterTitle(html, '¥122.001').split('<')[0].trim(), '¥122.00')
  assert.ok(afterTitle(html, '¥0.0040').split('</strong>')[0].endsWith('>&lt; ¥0.01'))
})

test('运营原生用量列表分开显示微额，标题和复制按钮仍带原始小数', async () => {
  const nativeRows = ['0.0000762000', '0.00006350', '-1'].map(saleAmount => ({ saleCurrency: 'CNY', saleAmount }))
  const { html } = await render(supplierTabs, 'nativeUsage', { nativeRows })
  for (const [raw, shown] of [['0.0000762000', '0.000076'], ['0.00006350', '0.000064']]) {
    const cell = afterTitle(html, '¥' + raw).split('</td>')[0]
    assert.equal(cell.split('<')[0].trim(), '¥' + shown)
    assert.ok(cell.includes('title="复制完整精确值 ' + raw + '"'))
  }
  assert.ok(!html.includes('复制完整精确值 -1'))
  assert.ok(!html.includes('-¥1.00'))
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
