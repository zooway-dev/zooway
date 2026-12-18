import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { createSSRApp, proxyRefs } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createControlDemoState } from '../src/api/demoData.js'

let vite
before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => '' }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()],
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
})
after(async () => vite?.close())

async function render(name, state) {
  const view = (await vite.ssrLoadModule('/src/views/' + name + 'View.vue')).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(input, ctx) {
      const bindings = view.setup(input, ctx)
      page = proxyRefs(bindings)
      Object.assign(page, state)
      return bindings
    },
  }))
  return { page, html }
}

test('运营弹窗底栏将不同高度的按钮和说明垂直居中', async () => {
  const { default: css } = await vite.ssrLoadModule('/src/styles/base.css?inline')
  const footer = css.split('.modal-footer {')[1].split('}')[0]
  assert.ok(footer.includes('display: flex') && footer.includes('align-items: center'))
})

test('运营账单列表按单笔显示，详情应收和采购仍保留有效位及完整复制值', async () => {
  const record = { requestId: 'money-one', saleCurrency: 'CNY', saleStatus: 'priced', saleAmount: '0.0000762000' }
  const attempts = [{ attemptId: 'first', purchaseStatus: 'priced', purchaseCurrency: 'CNY', purchaseAmount: '0.00006350' }]
  const { html } = await render('BillingOps', {
    tab: 'requests', reqRows: [record], inspectId: record.requestId, inspectData: { ...record, attempts },
  })
  assert.ok(html.includes('>¥0.000076<'))
  assert.ok(html.includes('>¥0.0000762<'))
  assert.ok(html.includes('>¥0.0000635<'))
  for (const raw of [record.saleAmount, attempts[0].purchaseAmount]) {
    assert.ok(html.includes('title="¥' + raw + '"'))
    assert.ok(html.includes('title="复制完整精确值 ' + raw + '"'))
  }
})

test('在线实例与历史 JVM 分开统计，历史状态可以查看且不会触发在线告警', async () => {
  const sample = createControlDemoState().clusterTopologies.embedded.nodes[0]
  const now = { ...sample, bootId: 'new', instance: 'online-jvm' }
  const prior = { ...sample, bootId: 'old', instance: 'retired-jvm', status: 'offline' }
  const { page, html } = await render('ClusterMonitor', { nodes: [prior, now] })
  assert.equal(page.clusterTotals.totalPods, 1)
  assert.equal(page.clusterTotals.warnCount, 0)
  assert.equal(page.clusterTotals.totalInFlight, now.hostMetrics.inFlight)
  assert.equal(page.activeNode.bootId, 'new')
  assert.ok(html.includes('在线实例全部健康'))
  assert.ok(html.includes('历史离线 (1)'))
  assert.ok(!html.includes('retired-jvm'))
  page.nodeFilter = 'offline'
  assert.equal(page.activeNode.bootId, 'old')
  assert.equal(page.clusterTotals.warnCount, 0)
  page.nodes[1].status = 'warn'
  assert.equal(page.clusterTotals.warnCount, 1)
  const history = await render('ClusterMonitor', { nodes: [prior] })
  assert.ok(history.html.includes('当前没有在线实例'))
  assert.ok(!history.html.includes('在线实例全部健康'))
})

test('价卡只在原生计费且全部文本价未配置时隐藏文本胶囊，缓存写入免费也算已配置', async () => {
  const text = { cardId: 'text', currency: 'CNY', cacheHit: -1, cacheMiss: '-1', cacheWrite: '-1.0', cacheWrite1h: '-1.00', output: -1 }
  const native = { ...text, cardId: 'media', rates: { native: { outputImage: '0.144' } } }
  const media = await render('Pricing', { rows: [native] })
  assert.ok(media.html.includes('¥0.144'))
  assert.ok(!media.html.includes('class="rate-chip'))
  const mixed = await render('Pricing', { rows: [{ ...native, cacheWrite1h: '0' }] })
  assert.ok(mixed.html.includes('1h写入 免费'))
  assert.ok(mixed.html.includes('输出 未配置'))
  assert.ok(mixed.html.includes('¥0.144'))
  assert.equal(mixed.html.split('class="rate-chip').length - 1, 5)
  const plain = await render('Pricing', { rows: [text] })
  assert.ok(plain.html.includes('未命中 未配置'))
  assert.equal(plain.html.split('class="rate-chip').length - 1, 5)
})

test('空窗口保留零请求数，其余指标无样本，真实缺失仍提示未知', async () => {
  const summary = { totalRequests: 0, successRate: -1, p95Ms: -1, totalTokens: -1, cacheHitRate: -1 }
  const empty = await render('Analytics', { analytics: { summary } })
  const top = empty.html.split('总调用量波动趋势')[0]
  assert.ok(top.includes('当前时段无请求'))
  assert.equal(top.split('暂无样本').length - 1, 3)
  assert.ok(!top.includes('未知'))
  assert.ok(!empty.html.includes('<strong>未知</strong>'))
  const active = await render('Analytics', { analytics: { summary: { ...summary, totalRequests: 1 } } })
  assert.ok(active.html.includes('未知'))
  assert.ok(!active.html.includes('当前时段无请求'))
})

test('出站观测按尝试匹配选路，本次缺失时不借用故障换站后的接入点', async t => {
  const requestId = 'request-1'
  const base = { requestId, timestamp: '2026-12-16T01:00:00Z' }
  const outbound = { ...base, event: 'send_to_provider', attemptId: 'a', complete: true }
  const events = [
    outbound,
    { ...base, event: 'gateway_route_selected', attemptId: 'a', endpointId: 'first' },
    { ...outbound, attemptId: 'b' },
    { ...outbound, attemptId: 'c', endpointId: 'direct' },
    { ...base, event: 'gateway_route_selected', attemptId: 'c', endpointId: 'last', poolSource: 'failover_next_candidate' },
  ]
  const { page, html } = await render('Observability', {
    rawEvents: events, selectedRequestId: requestId, selectedEvents: events, selectedMeta: { endpointId: 'last' },
  })
  assert.deepEqual(page.outboundInspection.map(e => e.endpointId), ['first', '—', 'direct'])
  assert.ok(html.includes('a (first)'))
  assert.ok(!html.includes('b (last)'))
  const { controlApi } = await vite.ssrLoadModule('/src/api/client.js')
  t.mock.method(controlApi, 'listRequestArchives', async () => ({ items: [] }))
  await page.selectRequest(requestId, { requestId, events: [outbound], endpointId: 'metadata' })
  assert.equal(page.outboundInspection[0].endpointId, 'metadata')
  await page.selectRequest(requestId, { requestId, events: [outbound], endpointId: 'wrong', attemptId: 'b' })
  assert.equal(page.outboundInspection[0].endpointId, '—')
  const unnumbered = { ...outbound, attemptId: '' }
  await page.selectRequest(requestId, { requestId, events: [unnumbered, unnumbered], endpointId: 'last' })
  assert.deepEqual(page.outboundInspection.map(e => e.endpointId), ['—', '—'])
  await page.selectRequest(requestId, { requestId, events: [outbound], endpointId: 'last', truncated: true })
  assert.equal(page.outboundInspection[0].endpointId, '—')
})
