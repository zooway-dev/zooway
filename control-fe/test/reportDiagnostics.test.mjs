import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { diagnoseRequest } from '../src/components/reports/requestDiagnosis.js'

const requestId = 'report-request'
const event = (service, name, facts = {}) => ({ requestId, attemptId: 'one', service, event: name, ...facts })
const end = (httpStatus, fields) => event('gateway', 'gateway_request_finished', { httpStatus, ...fields })
const summary = (...events) => ({ requestId, events })

test('diagnosis distinguishes local admission failures, rejects guesses from status codes and ignores user text', () => {
  for (const [failureStage, failureCode, status, expected] of [
    ['customer_rate', 'rpm_exhausted', 429, 'rate'],
    ['customer_rate', 'tpm_exhausted', 429, 'rate'],
    ['customer_concurrency', 'capacity_exhausted', 429, 'concurrency'],
    ['provider_concurrency', 'capacity_exhausted', 503, 'concurrency'],
    ['account_snapshot', 'invalid_control_response', 503, 'access'],
    ['wallet_reserve', 'control_timeout', 503, 'budget'],
    ['wallet_lease', 'control_http_error', 503, 'budget'],
  ]) {
    const trace = summary(event('gateway', 'gateway_request_error', { failureStage, failureCode }), end(status))
    const result = diagnoseRequest(trace)
    assert.equal(result.problem, expected)
    assert.equal(result.attempts[0].evidence, failureStage + ' · ' + failureCode)
    assert.equal(result.attempts[0].rejected, true)
    assert.equal(diagnoseRequest(trace, null, true).problem, '')
  }
  for (const status of [402, 429, 503]) {
    const prompt = event('gateway', 'chat_requesting', {
      failureStage: 'customer_rate', payload: { error: { type: 'permission_error' } },
    })
    assert.equal(diagnoseRequest(summary(prompt, end(status))).problem, '')
  }
  const rejection = type => event('gateway', 'gateway_error_response', { payload: { error: { type } } })
  assert.equal(diagnoseRequest(summary(rejection('rate_limit_error'), end(429))).problem, '')
  assert.equal(diagnoseRequest(summary(rejection('invalid_request_error'), end(402))).problem, '')
  assert.equal(diagnoseRequest(summary(rejection('authentication_error'), end(401))).problem, 'access')
  assert.equal(diagnoseRequest(summary(rejection('permission_error'), end(403))).problem, 'access')
  assert.equal(diagnoseRequest(summary(rejection('invalid_request_error'), end(400))).problem, 'protocol')
  assert.equal(diagnoseRequest(summary({ ...rejection('invalid_request_error'), complete: false }, end(400))).problem, '')
  assert.equal(diagnoseRequest(summary()).problem, '')
})

test('a route proves neither dispatch nor receipt, and missing or conflicting evidence never implies free usage', () => {
  const route = event('gateway', 'gateway_route_selected', { endpointId: 'primary' })
  const send = event('protocol', 'send_to_provider')
  const unconfirmed = diagnoseRequest(summary(route, end(502)))
  assert.equal(unconfirmed.attempts[0].routed, true)
  assert.equal(unconfirmed.attempts[0].started, false)
  assert.equal(unconfirmed.notSent, false)
  const dispatched = diagnoseRequest(summary(route, send, end(502)))
  assert.equal(dispatched.attempts[0].started, true)
  assert.equal(dispatched.attempts[0].replied, false)
  assert.equal(dispatched.attempts[0].usage, false)
  const local = summary(end(429, { dispatched: false, delivery: 'undelivered' }))
  assert.equal(diagnoseRequest(local).notSent, true)
  assert.equal(diagnoseRequest(local).delivered, 'undelivered')
  assert.equal(diagnoseRequest(local, null, true).notSent, false)
  const bill = { requestId, evidence: [{ event: 'request_outcome', dispatched: true, delivery: 'delivered' }] }
  assert.equal(diagnoseRequest(local, bill).notSent, false)
  assert.equal(diagnoseRequest(local, bill).delivered, '')
  assert.equal(diagnoseRequest(local, bill).conflict, true)
  assert.equal(diagnoseRequest(local, bill).problem, '')
  assert.equal(diagnoseRequest(summary(send, ...local.events)).notSent, false)
  assert.equal(diagnoseRequest(local, { ...bill, requestId: 'other' }).bill, null)
  assert.equal(diagnoseRequest(summary(end(200, { signal: 'cancel' }))).problem, '')
})

test('each attempt keeps its own upstream response and cost after a successful retry', () => {
  const first = event('protocol', 'upstream_attempt_finished', { httpStatus: 429, endpointId: 'one-route', reason: 'http_error' })
  const second = event('protocol', 'upstream_attempt_finished', {
    attemptId: 'two', httpStatus: 200, endpointId: 'two-route', usageFinal: true, reconciliation: { status: 'consistent' },
  })
  const trace = summary(first, second, { ...first, requestId: 'other' }, end(200, { attemptId: 'two' }))
  const bill = {
    requestId, deliveredAttemptId: 'two', saleStatus: 'priced', saleAmount: '0.00007620',
    attempts: [
      { attemptId: 'two', usageStatus: 'consistent', purchaseAmount: '0.00006350' },
      { attemptId: 'one', usageStatus: 'unknown', purchaseStatus: 'awaiting_usage' },
      { attemptId: 'other', requestId: 'other', purchaseAmount: '10' },
    ],
  }
  const result = diagnoseRequest(trace, bill)
  assert.equal(result.problem, 'ok')
  assert.equal(result.delivered, 'delivered')
  assert.equal(result.bill.saleAmount, '0.00007620')
  assert.deepEqual(result.attempts.map(a => [a.endpointId, a.status, a.usage, a.problem, a.entry.purchaseAmount]), [
    ['one-route', 429, false, 'provider', undefined], ['two-route', 200, true, '', '0.00006350'],
  ])
  bill.attempts[0].usageStatus = 'conflicting_records'
  bill.outcomeConflict = { conflict: true }
  assert.equal(diagnoseRequest(trace, bill).attempts[1].usage, false)
  assert.equal(diagnoseRequest(trace, bill).delivered, '')
  for (const name of ['media_upstream_result', 'inference_upstream_result']) {
    const result = diagnoseRequest(summary(event('protocol', name, { httpStatus: 503 }), end(503)))
    assert.equal(result.problem, 'provider')
    assert.equal(result.attempts[0].replied, true)
  }
})

let vite, api, session, choices
const response = data => Response.json({ code: 200, message: '', data })
const asUrl = path => new URL(path, 'https://fixture.invalid')
before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  const client = await vite.ssrLoadModule('/src/api/client.js')
  api = client.controlApi
  session = client.adminSession
  choices = await vite.ssrLoadModule('/src/components/reports/reportChoices.js')
})
after(async () => vite?.close())

async function render(file, props, duringSetup) {
  const view = (await vite.ssrLoadModule('/src/' + file + '.vue')).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(input, ctx) {
      const bindings = view.setup(input, ctx)
      page = proxyRefs(bindings)
      duringSetup?.(page)
      return bindings
    },
  }, props))
  return { page, html }
}

test('trace labels localize known dispatch events and preserve unrecognized event identifiers', async t => {
  const { locale, setLocale } = await vite.ssrLoadModule('/src/i18n/index.js')
  const original = locale.value
  t.after(() => setLocale(original))
  const { page } = await render('views/ObservabilityView', {})
  for (const [lang, started, finished] of [
    ['zh-CN', '开始调用上游', '协议处理结束'],
    ['en', 'Upstream call started', 'Protocol handling ended'],
  ]) {
    setLocale(lang)
    assert.equal(page.zhStageInfo({ event: 'upstream_attempt_started' }).label, started)
    assert.equal(page.zhStageInfo({ event: 'protocol_request_finished' }).short, finished)
    assert.equal(page.zhStageInfo({ event: 'custom_event' }).label, 'custom_event')
  }
})

test('diagnosis keeps the charge and only counts recorded adjustments in either language', async t => {
  const { locale, setLocale } = await vite.ssrLoadModule('/src/i18n/index.js')
  const original = locale.value
  t.after(() => setLocale(original))
  const props = { summary: summary(end(200)), exact: true }
  const bill = { requestId, saleStatus: 'priced', saleAmount: '0.00007620', saleCurrency: 'CNY' }
  for (const language of ['zh-CN', 'en']) {
    setLocale(language)
    const label = language === 'en' ? 'Adjustments:' : '调整记录'
    for (const fields of [{}, { adjustments: [] }, { adjustments: [{}, {}] }]) {
      const { html } = await render('components/reports/RequestDiagnosis', props, page => {
        page.ledger = { ...bill, ...fields }
      })
      assert.ok(html.includes('0.00007620'))
      if (fields.adjustments?.length) assert.ok(html.includes(language === 'en' ? 'Adjustments: 2' : '调整记录 2 条'))
      else assert.ok(!html.includes(label))
    }
  }
})

test('billing and diagnosis distinguish a missing purchase price from an actual zero or a confirmed refusal', async t => {
  const { locale, setLocale } = await vite.ssrLoadModule('/src/i18n/index.js')
  const original = locale.value
  const permissions = session.permissions
  t.after(() => { setLocale(original); session.permissions = permissions })
  session.permissions = ['finance']
  const placeholder = { priceSource: 'DEFAULT_ZERO' }
  const attempt = { requestId, attemptId: 'one', usageStatus: 'consistent', purchaseStatus: 'priced',
    purchaseCurrency: 'CNY', purchaseAmount: '0.00000', purchaseQuote: placeholder }
  const bill = { requestId, saleStatus: 'not_billable', saleQuote: { reason: 'site_trial' }, holdState: 'none', saleAmount: '-1' }
  for (const [lang, missing, unsettled] of [
    ['zh-CN', '成本待补', '当前账单尚未最终结清'], ['en', 'Awaiting price', 'Unsettled bill'],
  ]) {
    setLocale(lang)
    for (const [fields, pending, known] of [
      [{}, true, false],
      [{ purchaseQuote: { cardId: 'real-zero' } }, false, true],
      [{ usageStatus: 'not_billable', purchaseQuote: { ...placeholder, reason: 'rejected_before_execution' } }, false, true],
      [{ purchaseQuote: { ...placeholder, reason: 'rejected_before_execution' } }, true, false],
      [{ purchaseStatus: 'missing_usage', purchaseAmount: '-1', purchaseQuote: {} }, false, false],
    ]) {
      const data = { ...bill, attempts: [{ ...attempt, ...fields }] }
      const details = await render('views/BillingOpsView', { initialFilter: { tab: 'requests' } }, page => {
        page.inspectData = data
      })
      const diagnosis = await render('components/reports/RequestDiagnosis', { exact: true, summary: summary(end(200)) },
        page => { page.ledger = data })
      assert.equal(details.html.includes(unsettled), false)
      assert.equal(details.html.includes(missing), pending)
      assert.equal(details.html.includes('copy-inline-btn'), known)
      assert.equal(diagnosis.html.includes(missing), pending)
      assert.equal(diagnosis.html.includes('ev-amount'), known)
    }
  }
})

test('history fields commit typed IDs without submitting an enclosing write form and block full key pastes', async () => {
  const ids = []
  const { page } = await render('components/catalog/HistoryFilter', {
    label: 'Key ID', modelValue: 'retired', lazy: true, 'onUpdate:modelValue': value => ids.push(value),
  })
  let blocked = 0
  const preventDefault = () => { blocked++ }
  const keystroke = { target: { value: ' previous/id ' }, preventDefault }
  page.input(keystroke, false)
  assert.deepEqual(ids, [])
  page.enter({ ...keystroke, isComposing: true })
  assert.deepEqual(ids, [])
  page.enter(keystroke)
  page.choose({ id: 'catalog/id' })
  page.paste({ clipboardData: { getData: () => 'sk-' + 'x'.repeat(64) }, preventDefault })
  assert.equal(blocked, 2)
  assert.deepEqual(ids, ['previous/id', 'catalog/id'])
  assert.equal(page.rejected, true)
})

test('filter options respect permissions, paginate scoped lookups and keep only safe labels', async t => {
  session.permissions = ['audit']
  assert.equal(choices.userChoices(''), undefined)
  assert.equal(typeof choices.userChoices('team-b'), 'function')
  assert.equal(typeof choices.teamChoices(), 'function')
  assert.equal(choices.keyChoices('team-b'), undefined)
  assert.equal(choices.poolChoices('team-b'), undefined)
  assert.equal(typeof choices.modelChoices(), 'function')
  assert.equal(typeof choices.endpointChoices(), 'function')
  session.permissions = ['accounts', 'catalog']
  const calls = []
  const filters = { page: 2, size: 50, q: 'member' }
  t.mock.method(api, 'listTeamMembers', async (team, query) => {
    calls.push([team, query])
    return { total: 51, items: [{ id: 'u', login: 'member', displayName: 'A', email: 'omitted' }] }
  })
  t.mock.method(api, 'getTeamKeyPage', async (team, query) => {
    calls.push([team, query])
    return { total: 51, items: [{ id: 'k', name: 'search', prefix: 'sk-ab••••123', credential: 'omitted' }] }
  })
  assert.deepEqual((await choices.userChoices('team-b')(filters)).items, [{ id: 'u', name: 'member · A' }])
  assert.deepEqual((await choices.keyChoices('team-b')(filters)).items, [{ id: 'k', name: 'search · sk-ab••••123' }])
  assert.deepEqual(calls, [['team-b', filters], ['team-b', filters]])
  assert.equal(choices.keyChoices(''), undefined)
  assert.deepEqual(choices.keyItems([{ id: 'x', diagnostic: true }, { id: 'p', playground: true }, { id: 'k', prefix: 'unmasked' }]), [{ id: 'k', name: '' }])
  t.mock.method(api, 'listBusinessPools', async () => [
    { id: 'same', teamId: 'team-b', publicModel: 'm', businessId: 'business' },
    { id: 'global', publicModel: 'm', businessId: 'business' },
    { id: 'other', teamId: 'team-a', publicModel: 'm', businessId: 'other-business' },
    { id: 'wrong-model', publicModel: 'n', businessId: 'unrelated' },
  ])
  assert.deepEqual(await choices.poolChoices('team-b', 'm')({ q: 'global' }), { total: 1, items: [{ id: 'business', name: 'same · global' }] })
  const active = { teamId: 'team-a', userId: 'user-a', keyId: 'old', businessId: 'other-business', publicModel: 'm', endpointId: 'retired' }
  choices.updateFilter(active, 'teamId', 'team-b')
  assert.deepEqual(active, { teamId: 'team-b', userId: '', keyId: '', businessId: '', publicModel: 'm', endpointId: 'retired' })
})

test('restricted roles search named teams without directory access and audit users require a team', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.method, 'GET')
    calls.push(asUrl(url))
    return response({ total: 79, items: [{ id: 'id-one', name: 'Lab A', email: 'omitted', balance: 'omitted', members: ['omitted'] }] })
  })
  const filters = { q: 'Lab', page: 2, size: 50 }
  for (const role of ['catalog', 'pricing', 'finance', 'audit']) {
    session.permissions = [role]
    const search = choices.teamChoices()
    const before = calls.length
    for (const q of ['', 'a', 'lab@example.invalid', 'sk-' + 'x'.repeat(64)]) {
      const empty = await search({ ...filters, q })
      assert.deepEqual(empty.items, [])
      assert.ok(empty.hint)
    }
    assert.equal(calls.length, before)
    const result = await search(filters)
    assert.deepEqual(result, { total: 79, items: [{ id: 'id-one', name: 'Lab A' }] })
    assert.equal(calls.at(-1).pathname, '/admin/v1/api/accounts/choices/teams')
    assert.deepEqual(Object.fromEntries(calls.at(-1).searchParams), { q: 'Lab', page: '2', size: '50' })
    assert.equal(choices.keyChoices('team-a'), undefined)
    assert.equal(choices.userChoices(), undefined)
    if (role !== 'audit') assert.equal(choices.userChoices('team-a'), undefined)
  }
  const users = choices.userChoices('team-a')
  assert.deepEqual((await users(filters)).items, [{ id: 'id-one', name: 'Lab A' }])
  assert.equal(calls.at(-1).pathname, '/admin/v1/api/accounts/choices/users')
  assert.equal(calls.at(-1).searchParams.get('teamId'), 'team-a')
  for (const role of ['operations', 'security']) {
    session.permissions = [role]
    assert.equal(choices.teamChoices(), undefined)
    await assert.rejects(users(filters), { status: 403 })
  }
  assert.equal(calls.length, 5)
})

test('remote choices distinguish denied, unavailable, empty and stale results while retaining the historical ID', async t => {
  session.permissions = ['audit']
  const { locale, setLocale } = await vite.ssrLoadModule('/src/i18n/index.js')
  const original = locale.value
  t.after(() => setLocale(original))
  let finish
  const loadPage = async ({ q }) => {
    if (q === 'stale') return new Promise(resolve => { finish = resolve })
    if (q === 'deny') throw Object.assign(new Error(), { status: 403 })
    if (q === 'offline') throw new Error()
    return { items: [], total: 0 }
  }
  for (const [lang, denied, failed, empty] of [
    ['zh-CN', '当前账号无权搜索这些选项。', '无法加载选项', '没有匹配项'],
    ['en', 'Your account cannot search these options.', 'Could not load options.', 'No matches'],
  ]) {
    setLocale(lang)
    const { page } = await render('components/catalog/HistoryFilter', { kind: 'team', modelValue: 'history', loadPage })
    await page.fetchRemote('deny')
    assert.equal(page.lookupHint, denied)
    await page.fetchRemote('offline')
    assert.equal(page.lookupHint, failed)
    const stale = page.fetchRemote('stale')
    await page.fetchRemote('valid')
    finish({ items: [{ id: 'other' }], total: 1 })
    await stale
    assert.equal(page.lookupHint, empty)
    assert.equal(page.lookupFailed, false)
    assert.deepEqual(page.remoteItems, [])
    assert.equal(page.draft, 'history')
  }
})

test('operations direct links and manual reloads read only tasks, never billing or batch details', async t => {
  session.permissions = ['operations']
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push([init.method, asUrl(url).pathname])
    return response({ items: [], total: 0 })
  })
  for (const tab of ['tasks', 'batches', 'rechargeChannels', 'holds', 'requests']) {
    const { page, html } = await render('views/BillingOpsView', { initialFilter: { tab, requestId: 'other' } })
    assert.equal(page.tab, 'tasks')
    assert.ok(!html.includes('Batch 详情与补查'))
    assert.ok(!html.includes('待核账单队列'))
    assert.ok(!html.includes('上游说明'))
    assert.ok(!html.includes('计量 / 并发状态'))
    page.taskTabs = { load: () => api.getBillingOpsPage('tasks', 1, 10) }
    await page.load()
    await page.openInspect('other')
  }
  const { page } = await render('components/billing/TaskTabs', { tab: 'tasks' })
  page.batchIdInput = 'known-id'
  await page.queryBatch()
  await page.openTaskAttempts({ submissionRequestId: 'requested' })
  assert.deepEqual(calls, [...Array(5).fill(['GET', '/admin/v1/api/billing/tasks']),
    ['GET', '/admin/v1/api/billing/tasks/requested/attempts']])
})

test('billing and analytics retain the same request context but never forward IDs between teams', async () => {
  const initial = { requestId, teamId: 'team', keyId: 'key', model: 'model', businessId: 'historical', endpointId: 'gone' }
  assert.deepEqual(choices.requestContext(requestId, { endpointId: '—' }, initial), initial)
  assert.equal(choices.requestContext('second', {}, initial).endpointId, undefined)
  assert.equal(choices.requestContext(requestId, { teamId: 'other' }, initial).keyId, undefined)
  const context = { ...initial, from: '2026-12-10T10:00:00.001Z', to: '2026-12-10T11:00:00.002Z' }
  session.permissions = ['finance']
  const traceLinks = []
  const { page } = await render('views/BillingOpsView', { initialFilter: context, onInspectTrace: (...args) => traceLinks.push(args) })
  page.goTrace(requestId, { teamId: 'team' })
  assert.equal(traceLinks.length, 0)
  session.permissions = ['audit']
  page.goTrace(requestId, { teamId: 'team' })
  assert.deepEqual(traceLinks, [[requestId, context]])
  const analytics = await render('views/AnalyticsView', { initialFilter: context })
  const current = analytics.page.analysisContext({ requestId, keyId: 'this-key', endpointId: 'this-endpoint', businessId: 'this-business' })
  assert.equal(current.keyId, 'this-key')
  assert.equal(current.endpointId, 'this-endpoint')
  assert.equal(current.businessId, 'this-business')
  assert.equal(current.from, context.from)
  assert.equal(current.to, context.to)
})

test('exact request diagnosis preserves the previous filters, shows missing evidence and never triggers replay', async t => {
  session.permissions = ['audit']
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    const url = asUrl(path)
    assert.equal(init.method, 'GET')
    calls.push(url)
    if (url.pathname.endsWith('/archives')) return response({ items: [] })
    if (url.pathname.endsWith('/inference')) return response({ events: [], nextCursor: null })
    if (url.pathname.endsWith('/' + requestId)) return Response.json({ code: 404, message: 'missing', data: null })
    return response({ events: [], items: [], total: 0 })
  })
  const context = { teamId: 'retired-team', keyId: 'old-key', endpointId: 'retired-endpoint', model: 'vendor/id', businessId: 'batch',
    from: '2026-12-10T10:00:00.001Z', to: '2026-12-10T10:01:00.002Z' }
  const { page } = await render('views/ObservabilityView', { initialFilter: context })
  const saved = { ...page.filter }
  page.filter.requestId = requestId
  await page.searchTraces()
  assert.equal(page.activeSummary.requestId, requestId)
  assert.equal(page.activeSummary.httpStatus, null)
  assert.equal(calls.length, 3)
  page.filter.requestId = ''
  await page.searchTraces()
  assert.deepEqual({ ...page.filter }, saved)
  const params = calls.at(-1).searchParams
  for (const name of ['teamId', 'endpointId', 'businessId', 'from', 'to']) assert.equal(params.get(name), context[name])
  assert.equal(params.get('publicModel'), context.model)
  assert.equal(params.get('authKey'), context.keyId)
})

test('native usage page two sends offset and one lookahead row, retaining period and endpoint filters', async t => {
  session.permissions = ['finance']
  const params = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    assert.equal(init.method, 'GET')
    const query = asUrl(path).searchParams
    params.push(query)
    const start = Number(query.get('offset'))
    return response(Array.from({ length: start ? 10 : 11 }, (_, index) => ({ request_id: String(start + index), sale_amount: '0.00000180' })))
  })
  const filter = { requestId: 'q1', endpointId: 'retired', from: '2026-11-01', to: '2026-11-06' }
  const first = await api.listNativeUsage({ ...filter, size: 10 })
  const second = await api.listNativeUsage({ ...filter, size: 10, page: 2 })
  assert.equal(first.hasMore, true)
  assert.equal(first.items.length, 10)
  assert.equal(second.hasMore, false)
  assert.equal(second.items[0].requestId, '10')
  assert.equal(second.items[0].saleAmount, '0.00000180')
  assert.deepEqual(params.map(q => Object.fromEntries(q)), [
    { limit: '11', offset: '0', ...filter }, { limit: '11', offset: '10', ...filter },
  ])
})

test('supplier checks preserve amounts, units and period across endpoint changes without publishing stale results', async t => {
  session.permissions = ['finance']
  const pending = Promise.withResolvers()
  let comparison
  const requests = []
  t.mock.method(api, 'reconcileSupplier', payload => { requests.push(payload); return pending.promise })
  const saved = t.mock.method(api, 'saveSupplierStatement', async () => {})
  const { page } = await render('components/billing/SupplierTabs', { tab: 'reconcile', billingPresets: ['24h'] }, form => {
    form.nativeRows = [{ endpointId: 'old' }, { endpointId: 'old' }, { endpointId: 'new' }]
    assert.equal(choices.endpointChoices(), undefined)
    assert.deepEqual(form.nativeEndpoints, [{ id: 'old' }, { id: 'new' }])
    Object.assign(form.reconForm, { endpointId: 'old', currency: 'USD', amount: '0.00007620', nativeRows: [{ key: 'images', value: '1.500' }] })
    form.statementReference = 'reference'
    assert.equal(requests.length, 0)
    comparison = form.runReconcile()
    form.reconForm.endpointId = 'new'
  })
  pending.resolve({ status: 'matched', endpointId: 'old' })
  await comparison
  assert.equal(page.reconResult, null)
  assert.equal(requests.length, 1)
  assert.equal(requests[0].endpointId, 'old')
  assert.equal(page.reconForm.endpointId, 'new')
  assert.equal(page.reconForm.amount, '0.00007620')
  assert.equal(page.reconForm.currency, 'USD')
  assert.equal(page.reconForm.nativeRows[0].value, '1.500')
  assert.equal(page.reconRange.preset, '24h')
  assert.equal(page.statementReference, 'reference')
  assert.equal(saved.mock.callCount(), 0)
})

test('finance staff opening recharge orders from onboarding keep their team, queries do not trigger a payment', async t => {
  const calls = []
  t.mock.method(api, 'listRechargeOrders', async params => { calls.push(params); return { items: [], total: 0 } })
  const initialFilter = { tab: 'rechargeOrders', teamId: 'from-guide' }
  for (const allowed of [false, true]) {
    session.permissions = allowed ? ['finance'] : ['audit']
    const { page } = await render('views/BillingOpsView', { initialFilter })
    assert.deepEqual(page.orderFilter, allowed ? initialFilter : {})
    const orders = await render('components/billing/RechargeOrdersTab', {
      tab: initialFilter.tab, initialTeamId: initialFilter.teamId, canManageFinance: allowed,
    })
    assert.equal(orders.page.rechargeOrdersFilter.teamId, allowed ? 'from-guide' : '')
    await orders.page.loadAdminRechargeOrders()
  }
  assert.deepEqual(calls.map(row => row.teamId), ['from-guide'])
})
