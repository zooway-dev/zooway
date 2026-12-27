import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'

let vite, client, accounts, pricing, defaults
const api = '/admin/v1/api'
const team = { id: 'team-a', name: '测试团队' }
const walletUrl = `${api}/billing/wallets/${team.id}`
const response = data => Response.json({ code: 200, message: '', data })

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session', removeItem() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  accounts = (await vite.ssrLoadModule('/src/views/AccountsView.vue')).default
  pricing = (await vite.ssrLoadModule('/src/views/PricingView.vue')).default
  defaults = (await vite.ssrLoadModule('/src/components/PersonalModelDefaults.vue')).default
})
beforeEach(() => {
  client.adminSession.permissions = ['accounts', 'finance', 'pricing']
  client.adminSession.pendingWalletEntries = new Map()
  globalThis.window = { navigator: { userAgent: '' }, confirm: assert.fail, prompt: assert.fail, addEventListener() {}, removeEventListener() {} }
})
after(async () => vite?.close())

// Exercise the component handlers and their actual HTTP payloads without a listener or live credentials.
async function render(view, initial = {}, props = {}) {
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(props, ctx) {
      const bindings = view.setup(props, ctx)
      page = proxyRefs(bindings)
      Object.assign(page, initial)
      return bindings
    },
  }, props))
  return { page, html }
}

function dialog() {
  return {
    open: false, shows: 0, closes: 0,
    showModal() { this.open = true; this.shows++ },
    close() { this.open = false; this.closes++ },
  }
}

function walletReads(url, wallet) {
  if (url === walletUrl) return response(wallet)
  if (url.startsWith(walletUrl + '/entries?') || url.startsWith(walletUrl + '/reservations?')) {
    const query = new URLSearchParams(url.split('?')[1])
    return response({ items: [], page: Number(query.get('page')), size: Number(query.get('size')), total: 0 })
  }
  if (url === `${walletUrl}/postpaid`) return response([])
  if (url === `${api}/accounts/teams/${team.id}`) return response(team)
  return response({ items: [], total: 0 })
}

for (const [mode, path, direction, amount] of [
  ['PREPAID', 'entries', '预付扣减', '-0.00050000000000000001'],
  ['POSTPAID', 'receipts', '后付回款', '123.00000000000000000001'],
]) {
  test(`${direction} confirms exact details, suppresses double clicks and reuses a timed-out reference`, async t => {
    const { page } = await render(accounts)
    const wallet = { billingMode: mode, currency: 'CNY', creditCurrency: 'CNY' }
    const writes = []
    let rejectRequest
    const timeout = new Promise((resolve, reject) => { rejectRequest = reject })
    t.mock.method(globalThis, 'fetch', async (url, init) => {
      if (init.method !== 'PUT') return walletReads(url, wallet)
      writes.push({ url, body: JSON.parse(init.body) })
      if (writes.length === 1) return timeout
      return response(null)
    })
    await page.openTeam(team.id)
    assert.equal(page.entryForm.amount, '')
    const reason = '银行转账 abc'
    Object.assign(page.entryForm, { amount, reason })
    await page.bookEntry()
    assert.equal(writes.length, 0)
    for (const detail of [team.name, team.id, direction, 'CNY', amount, reason]) {
      assert.ok(page.walletReview.message.includes(detail))
    }
    page.dismissAccount()
    assert.equal(page.walletReview, null)
    assert.equal(page.entryForm.amount, amount)
    await page.bookEntry()
    const submitted = page.bookEntry(true)
    await page.bookEntry()
    page.resetEntry()
    assert.equal(writes.length, 1)
    assert.equal(page.entryForm.busy, true)
    const ref = page.entryForm.reference
    assert.equal(ref.length, 36)
    assert.equal(ref[14], '7')
    assert.equal(writes[0].url, `${walletUrl}/${path}/${ref}`)
    assert.deepEqual(writes[0].body, { amount, currency: 'CNY', reason })
    rejectRequest(new Error('network timeout'))
    await submitted
    assert.equal(page.entryForm.error, 'network timeout')
    const { page: retry } = await render(accounts)
    await retry.openTeam(team.id)
    assert.equal(retry.entryForm.reference, ref)
    await retry.bookEntry()
    assert.equal(writes.length, 1)
    await retry.bookEntry(true)
    assert.deepEqual(writes[1], writes[0])
    assert.equal(retry.entryForm.amount, '')
    assert.equal(retry.entryForm.reference, '')
    Object.assign(retry.entryForm, { amount, reason })
    await retry.bookEntry()
    await retry.bookEntry(true)
    assert.notEqual(writes[2].url, writes[1].url)
  })
}

async function adjustmentPage(t) {
  const billing = (await vite.ssrLoadModule('/src/views/BillingOpsView.vue')).default
  const stored = new Map()
  const previous = globalThis.sessionStorage
  const user = client.adminSession.userId
  t.after(() => {
    globalThis.sessionStorage = previous
    client.adminSession.userId = user
  })
  globalThis.sessionStorage = { getItem: key => stored.get(key), setItem: (key, value) => stored.set(key, value), removeItem: key => stored.delete(key) }
  client.adminSession.userId = 'officer'
  const { page } = await render(billing)
  page.inspectDialog = {
    open: true, isConnected: true,
    showModal() { this.open = true },
    close() { this.open = false },
  }
  return { page, stored }
}

test('a lost adjustment response cannot double debit on retry, and a confirmed new entry gets its own ID', async t => {
  const { page, stored } = await adjustmentPage(t)
  const writes = []
  const posted = new Set()
  let drop
  const lost = new Promise((resolve, reject) => { drop = reject })
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method === 'GET') return response({ saleCurrency: 'CNY', adjustments: writes.length < 2 ? [] : [...posted].map(id => ({ id })) })
    const id = url.split('/').at(-1)
    posted.add(id)
    writes.push({ url, body: JSON.parse(init.body) })
    if (writes.length === 1) return lost
    return response(null)
  })
  await page.openInspect('bill-a')
  const body = { currency: 'CNY', amount: '-0.00001001000000000001', attemptId: '', reason: 'original reason' }
  Object.assign(page.adjForm, body)
  const first = page.submitAdjustment()
  await page.submitAdjustment()
  assert.equal(writes.length, 1)
  const [id] = posted
  assert.deepEqual([...stored.values()], [id])
  assert.equal(writes[0].url, api + '/billing/requests/bill-a/adjustments/' + id)
  assert.deepEqual(writes[0].body, { ...body, attemptId: null })
  drop(new Error('lost after commit'))
  await first
  assert.equal(page.pendingAdjustment.id, id)
  page.adjForm.amount = '7'
  await page.resetAdjustment()
  assert.equal(page.resetReview.id, id)
  page.dismissInspect()
  assert.equal(page.resetReview, null)
  assert.equal(page.inspectDialog.open, true)
  await page.submitAdjustment()
  assert.deepEqual(writes[1], writes[0])
  assert.equal(posted.size, 1)
  assert.equal(page.pendingAdjustment, null)
  assert.equal(page.adjForm.amount, '')
  assert.equal(stored.size, 0)
  Object.assign(page.adjForm, body)
  await page.submitAdjustment()
  assert.notEqual(writes[2].url, writes[0].url)
  assert.equal(posted.size, 2)
})

test('invalid amounts and currency stay editable, and a first business rejection releases only its own reference', async t => {
  const { page, stored } = await adjustmentPage(t)
  const writes = []
  const rejected = [400, 404, 422]
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method === 'GET') return response({ saleCurrency: 'CNY', adjustments: [] })
    writes.push(url)
    return Response.json({ code: rejected.shift(), data: null, message: 'invalid charge' })
  })
  await page.openInspect('bill-a')
  Object.assign(page.adjForm, { attemptId: 'mistyped', reason: 'correct charge' })
  for (const amount of ['0', '-0.00', '1.2.3', '.', '1'.repeat(31)]) {
    page.adjForm.amount = amount
    await page.submitAdjustment()
  }
  Object.assign(page.adjForm, { amount: '-1.25', currency: 'C1Y' })
  await page.submitAdjustment()
  assert.equal(writes.length, 0)
  assert.equal(stored.size, 0)
  assert.equal(page.pendingAdjustment, null)
  page.adjForm.currency = 'CNY'
  for (let i = 0; i < 3; i++) {
    await page.submitAdjustment()
    assert.equal(page.pendingAdjustment, null)
    assert.equal(stored.size, 0)
    assert.equal(client.adminSession.pendingWalletEntries.size, 0)
    assert.equal(page.adjForm.amount, '-1.25')
    assert.equal(page.adjForm.attemptId, 'mistyped')
    assert.equal(page.adjForm.reason, 'correct charge')
  }
  assert.equal(new Set(writes).size, 3)
})

test('a conflict, gateway error or business rejection after an unknown result cannot unlock an adjustment', async t => {
  const { page, stored } = await adjustmentPage(t)
  const writes = []
  const failures = [[200, 409], [200, 500], [404, 404]]
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method === 'GET') return response({ saleCurrency: 'CNY', adjustments: [] })
    writes.push({ url, body: init.body })
    const [status, code] = failures.shift() || [200, 400]
    return Response.json({ code, data: null, message: 'not confirmed' }, { status })
  })
  for (const bill of ['conflict', 'internal', 'transport']) {
    await page.openInspect(bill)
    Object.assign(page.adjForm, { amount: '-0.00000123', reason: 'check' })
    await page.submitAdjustment()
    const id = page.pendingAdjustment.id
    assert.ok([...stored.values()].includes(id))
    failures.unshift([200, 400])
    await page.submitAdjustment()
    assert.equal(page.pendingAdjustment.id, id)
    assert.deepEqual(writes.at(-1), writes.at(-2))
    assert.ok([...stored.values()].includes(id))
  }
})

test('pending adjustments are scoped by operator and request and reconciled after reload', async t => {
  const { page, stored } = await adjustmentPage(t)
  const writes = []
  const adjustments = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method === 'GET') return response({ saleCurrency: 'USD', adjustments })
    writes.push({ url, body: JSON.parse(init.body) })
    throw new Error('response missing')
  })
  await page.openInspect('bill-a')
  const fields = { amount: '1.20', attemptId: 'provider-2', reason: 'correction' }
  Object.assign(page.adjForm, fields)
  await page.submitAdjustment()
  const [id] = stored.values()
  assert.ok(id)
  await page.openInspect('bill-b')
  assert.equal(page.pendingAdjustment, null)
  await page.openInspect('bill-a')
  assert.equal(page.adjForm.attemptId, fields.attemptId)
  assert.equal(page.pendingAdjustment.id, id)
  client.adminSession.userId = 'another'
  await page.openInspect('bill-a')
  assert.equal(page.pendingAdjustment, null)
  assert.equal(page.adjForm.amount, '')
  client.adminSession.userId = 'officer'
  client.adminSession.pendingWalletEntries = new Map()
  await page.openInspect('bill-a')
  assert.equal(page.pendingAdjustment.id, id)
  assert.equal(page.adjForm.reason, '')
  Object.assign(page.adjForm, fields)
  await page.submitAdjustment()
  assert.deepEqual(writes[1], writes[0])
  client.adminSession.pendingWalletEntries = new Map()
  adjustments.push({ id })
  await page.openInspect('bill-a')
  assert.equal(page.pendingAdjustment, null)
  assert.equal(page.adjForm.amount, '')
  assert.equal(stored.size, 0)
  assert.equal(writes.length, 2)
})

test('the release dialog targets only the oldest individual hold and fails closed on a missing amount', async () => {
  const billing = (await vite.ssrLoadModule('/src/views/BillingOpsView.vue')).default
  const { page } = await render(billing)
  const row = { teamId: 'team', currency: 'CNY', oldestRequestId: 'one', requestCount: 2, overdueAmount: '0.021020' }
  for (const oldestHoldAmount of [undefined, null, '0', '-1', 'invalid']) {
    page.openReleaseModal({ ...row, oldestHoldAmount })
    assert.equal(page.releaseForm, null)
  }
  page.openReleaseModal({ ...row, oldestHoldAmount: '0.000540' })
  assert.equal(page.releaseForm.amount, '0.000540')
  assert.equal(page.releaseForm.requestId, 'one')
  page.openReleaseModal({ ...row, oldestHoldAmount: '0.020480', oldestRequestId: 'two', requestCount: 1, overdueAmount: '0.020480' })
  assert.equal(page.releaseForm.amount, '0.020480')
  assert.equal(page.releaseForm.requestId, 'two')
})

test('postpaid creation and credit edits distinguish zero, blank, keep and confirmed removal', async t => {
  const { page } = await render(accounts)
  const writes = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method === 'GET') return walletReads(url, { billingMode: 'POSTPAID', creditCurrency: 'USD', creditLimit: '9' })
    writes.push({ url, body: JSON.parse(init.body) })
    return response({})
  })
  const postpaid = { name: team.name, billingMode: 'POSTPAID', currency: 'usd' }
  Object.assign(page.newTeam, postpaid)
  await page.createTeam()
  assert.equal(writes.length, 0)
  page.newTeam.creditLimit = '0'
  await page.createTeam()
  assert.deepEqual(writes.pop(), { url: `${api}/accounts/teams`, body: { ...postpaid, currency: 'USD', creditLimit: '0' } })
  Object.assign(page.newTeam, postpaid, { unlimited: true })
  client.adminSession.permissions = ['accounts']
  await page.createTeam()
  assert.equal(writes.length, 0)
  client.adminSession.permissions.push('finance')
  await page.createTeam()
  assert.deepEqual(writes.pop().body, { name: team.name, billingMode: 'POSTPAID', creditLimit: '-1' })
  await page.openTeam(team.id)
  await page.savePostpaidCredit()
  page.creditForm.action = 'set'
  for (const invalid of ['', '  ', '.', '-1']) {
    page.creditForm.creditLimit = invalid
    await page.savePostpaidCredit()
  }
  assert.equal(writes.length, 0)
  page.creditForm.creditLimit = '5.10000000000000000001'
  await page.savePostpaidCredit()
  assert.deepEqual(writes.pop(), { url: walletUrl, body: { billingMode: 'POSTPAID', currency: 'USD', creditLimit: '5.10000000000000000001' } })
  page.creditForm.action = 'remove'
  await page.savePostpaidCredit()
  assert.equal(writes.length, 0)
  page.dismissAccount()
  assert.equal(page.creditForm.action, 'remove')
  await page.savePostpaidCredit()
  await page.savePostpaidCredit(true)
  assert.deepEqual(writes.pop(), { url: walletUrl, body: { billingMode: 'POSTPAID', creditLimit: '-1' } })
})

test('postpaid billing keeps archived net and outstanding distinct from receipts and holds', async t => {
  const { formatBillingStatus } = await vite.ssrLoadModule('/src/utils/format.js')
  assert.equal(formatBillingStatus('priced'), '已出账')
  const summary = [
    { currency: 'CNY', receivable: '84.00', archivedNet: '44.00', adjustment: '-0.001', received: '80.00', outstanding: '3.999', pendingCount: 2 },
    { currency: '', receivable: '0', archivedNet: '0', adjustment: '0', received: '0', outstanding: '0', pendingCount: 1 },
  ]
  const wallet = { billingMode: 'POSTPAID', creditCurrency: 'CNY', creditLimit: '100', creditUsed: '7.99' }
  t.mock.method(globalThis, 'fetch', async url => url === `${walletUrl}/postpaid` ? response(summary) : walletReads(url, wallet))
  const { page } = await render(accounts)
  await page.openTeam(team.id)
  assert.deepEqual(page.postpaidSummary, summary)
  const billing = (await vite.ssrLoadModule('/src/views/BillingOpsView.vue')).default
  client.adminSession.permissions = ['finance']
  const ledger = await render(billing)
  await ledger.page.showPostpaid(team.id)
  assert.deepEqual(ledger.page.postpaidRows, summary)
  const { html } = await render(accounts, {
    selectedTeam: team, selectedWallet: wallet, entryForm: page.entryForm, postpaidSummary: page.postpaidSummary,
  })
  for (const detail of ['团队累计', '币种待核', '含已归档净额 ¥44.00', '调整', 'data-el-tooltip="-¥0.001"', '&gt; -¥0.01', '已收', '¥80.00', '未收欠款', 'data-el-tooltip="¥3.999"', '>¥4.00<', '待核（笔）', '已用授信（含冻结）']) {
    assert.ok(html.includes(detail), detail)
  }
})

test('registration model picker distinguishes availability from pricing and explicitly clears defaults', async t => {
  const route = `${api}/accounts/teams/default-personal-models`
  const candidates = [
    { publicModel: 'allowed', published: true, eligible: true, priced: false },
    { publicModel: 'restricted', published: true, eligible: false, priced: true },
  ]
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    const body = init.body && JSON.parse(init.body)
    calls.push({ url, method: init.method, body })
    return response({ defaultPersonalModels: body?.defaultPersonalModels || ['retired'], candidates })
  })
  const { page } = await render(defaults)
  await page.refresh()
  assert.deepEqual(calls.pop(), { url: route, method: 'GET', body: undefined })
  assert.equal(page.invalid[0].publicModel, 'retired')
  page.selected = ['allowed', 'restricted']
  await page.refresh(true)
  assert.equal(calls.length, 0)
  page.selected = ['allowed']
  await page.refresh(true)
  assert.deepEqual(calls.pop(), { url: route, method: 'PUT', body: { defaultPersonalModels: ['allowed'] } })
  page.selected = []
  await page.refresh(true)
  assert.deepEqual(calls.pop().body, { defaultPersonalModels: [] })
})

test('reload retains only the pending reference for this operator, wallet and direction', async t => {
  const storage = new Map()
  const saved = globalThis.sessionStorage
  const session = client.adminSession
  const previousUser = session.userId
  session.userId = 'operator-one'
  globalThis.sessionStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key),
  }
  t.after(() => {
    globalThis.sessionStorage = saved
    session.userId = previousUser
  })
  const refs = []
  const wallet = { billingMode: 'POSTPAID', creditCurrency: 'CNY' }
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method !== 'PUT') return walletReads(url, wallet)
    refs.push(url)
    if (refs.length !== 2) throw new Error('timeout')
    return response(null)
  })
  async function reload() {
    session.pendingWalletEntries = new Map()
    const { page } = await render(accounts)
    await page.openTeam(team.id)
    return page
  }
  const page = await reload()
  const original = { amount: '123.000000000000000001', reason: '银行流水 56789' }
  Object.assign(page.entryForm, original)
  await page.bookEntry()
  await page.bookEntry(true)
  const ref = page.entryForm.reference
  assert.ok(ref)
  assert.deepEqual([...storage.values()], [ref])
  session.userId = 'operator-two'
  assert.equal((await reload()).entryForm.reference, '')
  session.userId = 'operator-one'
  wallet.billingMode = 'PREPAID'
  assert.equal((await reload()).entryForm.reference, '')
  wallet.billingMode = 'POSTPAID'
  const retry = await reload()
  assert.equal(retry.entryForm.reference, ref)
  assert.equal(retry.entryForm.amount, '')
  assert.equal(retry.entryForm.reason, '')
  assert.ok(retry.entryForm.reenter)
  Object.assign(retry.entryForm, original)
  await retry.bookEntry()
  await retry.bookEntry(true)
  assert.equal(refs[0], refs[1])
  assert.equal(storage.size, 0)
  Object.assign(retry.entryForm, original)
  await retry.bookEntry()
  await retry.bookEntry(true)
  assert.notEqual(refs[1], refs[2])
  const uncertain = await reload()
  await uncertain.resetEntry()
  assert.equal(storage.size, 1)
  await uncertain.resetEntry(true)
  assert.equal(storage.size, 0)
  assert.equal(uncertain.entryForm.reference, '')
})

test('a failed credit can be retried or explicitly reset, never silently replaced', async t => {
  const { page } = await render(accounts)
  const refs = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method !== 'PUT') return walletReads(url, { billingMode: 'PREPAID', currency: 'CNY' })
    refs.push(url)
    return Response.json({ code: 409, data: null, message: 'check ledger' })
  })
  await page.openTeam(team.id)
  const input = { amount: '1.00', reason: '银行转账' }
  Object.assign(page.entryForm, input)
  await page.bookEntry()
  await page.bookEntry(true)
  await page.resetEntry()
  page.dismissAccount()
  assert.equal(page.entryForm.amount, '1.00')
  await page.bookEntry()
  await page.bookEntry(true)
  assert.equal(refs[1], refs[0])
  await page.resetEntry()
  await page.resetEntry(true)
  assert.equal(page.entryForm.amount, '')
  Object.assign(page.entryForm, input)
  await page.bookEntry()
  await page.bookEntry(true)
  assert.notEqual(refs[2], refs[0])
  assert.equal(client.adminSession.pendingWalletEntries.size, 1)
  const { accountsToken, catalogToken } = client.adminSession
  client.clearAdminSession()
  assert.equal(client.adminSession.pendingWalletEntries.size, 0)
  Object.assign(client.adminSession, { accountsToken, catalogToken })
})

test('cost-plus sales recheck scheduling and require confirmation only for a missing or unverifiable purchase card', async t => {
  const route = `${api}/pricing/endpoint-costs`
  const unknown = { endpointId: 'ep-a', saleMode: 'COST_PLUS', publicModels: ['Model A'], priceSource: 'DEFAULT_ZERO', cardId: null, currency: null }
  const free = { ...unknown, priceSource: 'CARD', cardId: 'free-rate', currency: 'CNY' }
  const lookups = []
  const sales = []
  let cost = unknown
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (url.startsWith(route)) {
      lookups.push(new URL(url, 'http://localhost').searchParams)
      if (!cost) throw new Error('unavailable')
      return response([cost])
    }
    if (init.method === 'POST') {
      sales.push({ url, body: JSON.parse(init.body) })
      return response({})
    }
    return response(url.includes('page=') ? { items: [], total: 0 } : [])
  })
  const { page } = await render(pricing, { tab: 'endpoints' })
  await page.loadCurrentCosts()
  const sale = { endpointId: 'ep-a', purpose: 'SALE', mode: 'COST_PLUS', currency: 'CNY', multiplier: '1.2001' }
  page.openPublish(sale)
  const risk = '成本未知，无法按采购加成报价'
  assert.ok(page.rowCostWarning(sale).includes(risk))
  assert.ok(page.formWarning.includes(risk))
  const policy = { publicModel: 'Model A', guestMode: 'FIXED_LIST', rules: [{ mode: 'ENDPOINT_LIST' }] }
  assert.ok(page.rowCostWarning(policy).includes('ep-a'))
  assert.ok(page.rowCostWarning({ publicModel: 'Model A', guestMode: 'ENDPOINT_LIST' }).includes(risk))
  assert.equal(page.rowCostWarning({ ...policy, rules: [] }), '')
  const fixed = { ...unknown, endpointId: 'ep-fixed', saleMode: 'FIXED_LIST' }
  const mixed = page.channelWarning(policy.publicModel, [unknown, fixed, { ...free, endpointId: 'ep-free' }])
  assert.ok(mixed.includes(risk) && mixed.includes('ep-a、ep-fixed') && mixed.includes('其中 ep-a 使用采购加成'))
  assert.ok(!mixed.includes('ep-free'))
  assert.ok(page.channelWarning(policy.publicModel, [fixed]).includes(risk))
  const at = '2031-01-01T12:00'
  page.endpointForm.effectiveAt = at
  await page.submitPublish()
  assert.equal(sales.length, 0)
  assert.ok(page.costApproval.message.includes(risk))
  assert.equal(lookups.at(-1).get('id'), 'ep-a')
  assert.equal(lookups.at(-1).get('at'), new Date(at).toISOString())
  page.invalidatePriceReview()
  await page.submitPublish()
  assert.equal(sales.length, 0)
  await page.submitPublish()
  assert.deepEqual(sales.pop(), {
    url: `${api}/pricing/endpoints?id=ep-a&purpose=SALE`,
    body: { effectiveAt: new Date(at).toISOString(), mode: 'COST_PLUS', cardId: null, currency: 'CNY', multiplier: '1.2001' },
  })
  cost = free
  await page.submitPublish()
  assert.equal(sales.length, 1)
  assert.equal(page.costApproval, null)
  assert.equal(page.rowCostWarning(sale), '')
  assert.equal(page.rowCostWarning(policy), '')
  cost = null
  await page.submitPublish()
  assert.equal(sales.length, 1)
  assert.ok(page.costApproval.message.includes('未能核实采购价卡'))
})

test('demo distinguishes future or zero purchase rates and books a small receipt exactly once', async () => {
  const { createControlDemoState, demoDefaultModels, demoEndpointCosts, demoWalletEntry } = await vite.ssrLoadModule('/src/api/demoData.js')
  const demo = createControlDemoState()
  const endpointId = 'bl-qwen4-max'
  const effective = '2030-01-01T00:00:00Z'
  const originalTeams = demo.teams.map(t => [...t.models])
  const selected = demoDefaultModels(demo, ['qwen4-max'])
  assert.deepEqual(selected.defaultPersonalModels, ['qwen4-max'])
  assert.deepEqual(demo.teams.map(t => t.models), originalTeams)
  demo.pricing.endpoints.push({ endpoint_id: endpointId, purpose: 'PURCHASE', effective_at: effective, card_id: 'zero' })
  demo.pricing.cards.push({ card_id: 'zero', currency: 'CNY', output: '0', cache_miss: '0', effective_at: effective })
  assert.equal(demoEndpointCosts(demo, '2029-12-31T23:59:59Z', endpointId)[0].priceSource, 'DEFAULT_ZERO')
  assert.equal(demoEndpointCosts(demo, effective, endpointId)[0].priceSource, 'CARD')
  const postpaid = demo.teams.find(t => t.wallet.creditUsed === '420.0000')
  const entry = { amount: '0.000000000001', currency: 'CNY', reason: '核对' }
  demoWalletEntry(demo, postpaid.id, 'receipt', 'ref', entry)
  demoWalletEntry(demo, postpaid.id, 'receipt', 'ref', entry)
  assert.equal(postpaid.wallet.postpaid[0].outstanding, '419.999999999999')
  assert.equal(postpaid.wallet.entries.length, 1)
})

test('teams submit the deployment-zone deadline, preserve billing fields, and clear only by explicit choice', async t => {
  client.adminSession.timeZone = 'Asia/Shanghai'
  const writes = []
  const oldTeam = { ...team, expiresAt: '2000-01-01T00:00:00Z', expired: true }
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method === 'GET') return response(url.endsWith('/teams/team-a') ? oldTeam : { items: [], total: 0 })
    writes.push({ url, method: init.method, body: JSON.parse(init.body) })
    return response(null)
  })
  const { page, html } = await render(accounts, { selectedTeam: oldTeam })
  assert.ok(html.includes('已到期 2000-01-01 08:00:00'))
  Object.assign(page.newTeam, { name: '试用部门', neverExpires: false })
  await page.createTeam()
  assert.equal(writes.length, 0)
  page.newTeam.until = '2099-01-02T18:30'
  await page.createTeam()
  assert.deepEqual(writes.pop(), { url: `${api}/accounts/teams`, method: 'POST',
    body: { name: '试用部门', billingMode: 'PREPAID', currency: 'CNY', expiresAt: '2099-01-02T18:30:00+08:00' } })
  await page.openTeam(team.id)
  assert.equal(page.expiryForm.until, '2000-01-01T08:00:00')
  assert.equal(page.expiryForm.neverExpires, false)
  await page.saveExpiry()
  assert.equal(writes.length, 0)
  assert.equal(page.expiryReview.teamId, team.id)
  page.expiryForm.neverExpires = true
  await Promise.all([page.saveExpiry(), page.saveExpiry()])
  assert.deepEqual(writes, [{ url: `${api}/accounts/teams/team-a`, method: 'PUT', body: { neverExpires: true } }])
  assert.equal(page.selectedTeam.expiresAt, null)
  page.selectedTeam.diagnostic = true
  await page.saveExpiry()
  assert.equal(writes.length, 1)
})

test('an offboarding refresh keeps the prior rows visible but never confirms against a stale impact', async t => {
  const view = (await vite.ssrLoadModule('/src/components/KeyImpactDialog.vue')).default
  const current = Promise.withResolvers()
  const user = { id: 'member', login: 'worker' }
  const check = { scope: 'account', willDisableAccount: true, memberships: [{ teamId: team.id, sources: ['manual'] }],
    keys: [{ id: 'sample', teamId: team.id, requests24h: 5 }] }
  const { page, html } = await render(view, { target: { userId: user.id, login: user.login }, impact: check })
  assert.ok(html.includes('class="table-wrap" tabindex="0" role="region"'))
  t.mock.method(client.controlApi, 'keyImpact', () => current.promise)
  const disable = t.mock.method(client.controlApi, 'setUserStatus', assert.fail)
  assert.ok(page.canSubmit)
  const refreshing = page.checkImpact()
  assert.equal(page.activeKeys.length, 1)
  assert.equal(page.canSubmit, false)
  await page.confirm()
  current.reject(new Error('offline'))
  await refreshing
  assert.equal(page.impact, null)
  assert.equal(page.error, 'offline')
  await page.confirm()
  assert.equal(disable.mock.callCount(), 0)
})

test('offboarding previews first, fails closed, and distinguishes manual, directory and whole-account impact', async t => {
  const view = (await vite.ssrLoadModule('/src/components/KeyImpactDialog.vue')).default
  const user = { id: 'member', login: 'worker' }
  const manual = {
    scope: 'team', willDisableAccount: false, willLoseTeamAccess: true, removesManualSource: true,
    memberships: [{ teamId: team.id, teamName: team.name, sources: ['manual'] }],
    keys: [{ id: 'a', keyPrefix: 'sk-sample••••', name: '生产 Key', teamId: team.id, requests24h: 55, lastUsedAt: null }],
  }
  let impact
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, method: init.method, body: init.body && JSON.parse(init.body) })
    if (init.method !== 'GET') return response(null)
    return impact ? response(impact) : Response.json({ code: 403, data: null, message: '权限不足' })
  })
  const { html, page } = await render(view, { impact: manual, target: { teamId: team.id, teamName: team.name, login: user.login } })
  for (const label of ['生产 Key', 'sk-sample••••', 'el-tag--danger', '55', '仅退出', '手工添加']) assert.ok(html.includes(label))
  await page.open(user, team)
  await page.confirm()
  assert.equal(page.error, '权限不足')
  assert.equal(calls[0].url, `${api}/accounts/users/member/key-impact?teamId=team-a`)
  impact = { ...manual, keys: [{ id: 'foreign', teamId: 'other' }] }
  await page.checkImpact()
  await page.confirm()
  assert.equal(page.impact, null)
  assert.equal(page.activeKeys.length, 0)
  assert.ok(page.error)
  impact = { ...manual, removesManualSource: false, keys: [], memberships: [{ teamId: team.id, sources: ['directory'] }] }
  await page.checkImpact()
  await page.confirm()
  assert.equal(page.canSubmit, false)
  impact = { ...manual, willLoseTeamAccess: false, keys: [], memberships: [{ teamId: team.id, sources: ['manual', 'directory'] }] }
  await page.checkImpact()
  assert.ok(calls.every(call => call.method === 'GET'))
  assert.equal(page.action, '仅移除手工资格')
  await Promise.all([page.confirm(), page.confirm()])
  const remove = calls.pop()
  assert.equal(remove.method, 'DELETE')
  assert.equal(remove.url, `${api}/accounts/teams/team-a/members/member`)
  impact = { ...manual, scope: 'account', willDisableAccount: true }
  await page.open(user, null, '  离职  ')
  assert.equal(calls.at(-1).url, `${api}/accounts/users/member/key-impact`)
  assert.equal(page.activeKeys.length, 1)
  assert.ok(calls.every(call => call.method === 'GET'))
  await page.confirm()
  assert.deepEqual(calls.pop(), { url: `${api}/accounts/users/member/status`, method: 'PUT', body: { status: 'disabled', reason: '离职' } })
})

test('a slower team or user lookup cannot replace a newer form or reopen a dismissed dialog', async t => {
  const { page } = await render(accounts)
  page.accountDialog = dialog()
  const oldTeam = Promise.withResolvers()
  const oldUser = Promise.withResolvers()
  t.mock.method(client.controlApi, 'getTeam', () => oldTeam.promise)
  t.mock.method(client.controlApi, 'getUserDetail', () => oldUser.promise)
  t.mock.method(client.controlApi, 'listTeamMembers', async () => ({ items: [] }))
  t.mock.method(client.controlApi, 'getTeamRateLimits', async () => ({}))
  const first = page.openTeam(team.id)
  assert.equal(page.accountLoading, team.id)
  page.openNewTeam()
  page.newTeam.name = 'new draft'
  oldTeam.resolve(team)
  await first
  assert.equal(page.accountTask, 'newTeam')
  assert.equal(page.newTeam.name, 'new draft')
  assert.equal(page.selectedTeam, null)
  const second = page.openUserLifecycle('user-a')
  page.openNewUser()
  page.newUser.login = 'new-account'
  oldUser.resolve({ id: 'user-a', login: 'old-account' })
  await second
  assert.equal(page.userDetail, null)
  assert.equal(page.accountTask, 'newUser')
  assert.equal(page.newUser.login, 'new-account')
  const third = page.openTeam(team.id)
  page.dismissAccount()
  await third
  assert.equal(page.accountDialog.shows, 1)
  assert.equal(page.accountDialog.closes, 1)
  assert.equal(page.accountDialog.open, false)
  assert.equal(page.selectedTeam, null)
})

test('wallet mode refresh preserves unrelated team edits and never reopens after an in-flight save', async t => {
  const { page } = await render(accounts)
  page.accountDialog = dialog()
  const wallet = { billingMode: 'PREPAID', currency: 'CNY', creditCurrency: 'CNY' }
  t.mock.method(globalThis, 'fetch', async url => walletReads(url, wallet))
  const started = Promise.withResolvers()
  const finish = Promise.withResolvers()
  const calls = t.mock.method(client.controlApi, 'configureWallet', async (id, terms) => {
    assert.equal(id, team.id)
    Object.assign(wallet, terms)
    if (terms.prepaidReserveMode) {
      started.resolve()
      await finish.promise
    }
  })
  await page.openTeam(team.id)
  page.memberQuery = 'Alice'
  page.teamRateForm.rpmLimit = '12345'
  page.walletHistOpen = true
  page.entryForm.amount = '12.30000000000000000001'
  await page.switchBillingMode('POSTPAID')
  assert.equal(calls.mock.callCount(), 0)
  await page.switchBillingMode('POSTPAID', true)
  assert.equal(page.entryForm.amount, '')
  assert.equal(page.teamRateForm.rpmLimit, '12345')
  assert.equal(page.memberQuery, 'Alice')
  assert.equal(page.walletHistOpen, true)
  page.entryForm.amount = '7'
  await page.switchBillingMode('PREPAID')
  assert.equal(page.entryForm.amount, '12.30000000000000000001')
  const save = page.savePrepaidReserveMode()
  await started.promise
  page.dismissAccount()
  finish.resolve()
  await save
  assert.equal(calls.mock.callCount(), 3)
  assert.equal(page.accountDialog.shows, 1)
  assert.equal(page.accountDialog.open, false)
  assert.equal(page.selectedWallet, null)
})

test('wallet pages keep the original bounds, selected tab and independent page numbers', async t => {
  const { page } = await render(accounts)
  const wallet = { billingMode: 'PREPAID', currency: 'CNY' }
  t.mock.method(globalThis, 'fetch', async url => walletReads(url, wallet))
  const entries = t.mock.method(client.controlApi, 'listAdminWalletEntries', async (id, options) => {
    assert.equal(id, team.id)
    return { total: 145, items: [{ reference: 'page' + options.page }] }
  })
  t.mock.method(client.controlApi, 'listAdminWalletReservations', async (id, options) => ({
    total: 51, items: [{ requestId: 'held' + options.page }],
  }))
  await page.openTeam(team.id)
  await page.toggleWalletHistory()
  await page.changeWalletPage(6)
  const first = entries.mock.calls[0].arguments[1]
  assert.deepEqual(entries.mock.calls[1].arguments[1], { ...first, page: 6 })
  assert.equal(page.walletEntries[0].reference, 'page6')
  assert.equal(page.walletPage.total, 145)
  page.walletHistTab = 'reservations'
  assert.equal(page.walletPage.page, 1)
  await page.changeWalletPage(2)
  assert.equal(page.walletReservations[0].requestId, 'held2')
  assert.equal(page.walletPage.total, 51)
  page.walletHistTab = 'entries'
  assert.equal(page.walletPage.page, 6)
  await page.loadWalletHistory(true)
  assert.equal(page.walletPage.page, 1)
})

test('edited details need fresh approval and a booked reference is reconciled before any retry', async t => {
  const { page } = await render(accounts)
  const wallet = { billingMode: 'PREPAID', currency: 'CNY' }
  t.mock.method(globalThis, 'fetch', async url => walletReads(url, wallet))
  const write = t.mock.method(client.controlApi, 'fundWallet', async () => { throw new Error('response lost') })
  let matching
  t.mock.method(client.controlApi, 'listAdminWalletEntries', async () => {
    if (!matching) throw new Error('ledger unavailable')
    return [matching]
  })
  await page.openTeam(team.id)
  Object.assign(page.entryForm, { amount: '1.10000000000000000001', reason: 'bank' })
  await page.bookEntry()
  page.entryForm.amount = '1.10000000000000000002'
  await page.bookEntry(true)
  assert.equal(write.mock.callCount(), 0)
  assert.ok(page.walletReview.message.includes(page.entryForm.amount))
  await page.bookEntry(true)
  const { reference, amount, reason, currency } = page.entryForm
  assert.ok(reference)
  await page.resetEntry()
  assert.equal(page.entryForm.reference, reference)
  assert.equal(page.walletReview, null)
  matching = { reference, kind: 'funding', currency, amount: '1.10000000000000000001', reason }
  await page.bookEntry()
  assert.equal(page.entryForm.reference, reference)
  assert.equal(page.walletReview, null)
  matching.amount = amount
  await page.bookEntry()
  assert.equal(page.entryForm.reference, '')
  assert.ok(page.entryNotice.includes(reference))
  assert.equal(write.mock.callCount(), 1)
})

test('a reservation needs a reason, finance rights and the same individual hold down to the last decimal', async t => {
  const { page } = await render(accounts)
  const wallet = { billingMode: 'PREPAID', currency: 'CNY' }
  const row = { requestId: 'req-one', amount: '1.10000000000000000001', currency: 'CNY', state: 'held' }
  const latest = { ...row, amount: '1.10000000000000000002' }
  t.mock.method(globalThis, 'fetch', async url => walletReads(url, wallet))
  t.mock.method(client.controlApi, 'listAdminWalletReservations', async () => [latest])
  const write = t.mock.method(client.controlApi, 'releaseWalletHold', async () => {})
  await page.openTeam(team.id)
  page.reviewHold(row)
  page.holdReview.reason = '  '
  await page.releaseHold()
  page.holdReview.reason = 'trace reviewed'
  await page.releaseHold()
  assert.equal(write.mock.callCount(), 0)
  assert.equal(page.holdReview, null)
  page.reviewHold(latest)
  page.holdReview.reason = 'verified again'
  client.adminSession.permissions = ['accounts']
  await page.releaseHold()
  assert.equal(write.mock.callCount(), 0)
  client.adminSession.permissions = ['accounts', 'finance']
  await page.openTeam(team.id)
  page.reviewHold(latest)
  page.holdReview.reason = 'verified again'
  await page.releaseHold()
  assert.deepEqual(write.mock.calls.map(c => c.arguments), [[team.id, row.requestId, 'verified again']])
})

test('a release keeps its audit reason through a bill inspection and blocks a stale hold after recheck', async t => {
  const { page } = await adjustmentPage(t)
  page.inspectDialog = dialog()
  const stale = Promise.withResolvers()
  const row = { teamId: team.id, oldestRequestId: 'req-one', oldestHoldAmount: '1.00000000000000000001', currency: 'CNY' }
  const current = { requestId: row.oldestRequestId, teamId: team.id, holdState: 'held', saleStatus: 'pending' }
  t.mock.method(client.controlApi, 'getBillingRequest', async id => id === 'old' ? stale.promise : { ...current })
  t.mock.method(client.controlApi, 'getBillingAlerts', async () => ({ frozenTeams: [{ ...row }] }))
  t.mock.method(client.controlApi, 'getBillingOpsPage', async () => ({ items: [], total: 0 }))
  t.mock.method(client.controlApi, 'recheckBilling', async () => { current.holdState = 'settled' })
  const release = t.mock.method(client.controlApi, 'releaseWalletHold', async () => {})
  const pending = page.openInspect('old')
  page.openReleaseModal(row)
  page.releaseForm.reason = 'verified with upstream'
  stale.resolve({ requestId: 'old', teamId: 'other' })
  await pending
  assert.equal(page.inspectData, null)
  await page.viewReleaseBill()
  assert.equal(page.releaseBill, true)
  assert.equal(page.inspectData.requestId, row.oldestRequestId)
  page.dismissInspect()
  assert.equal(page.releaseBill, false)
  assert.equal(page.releaseForm.reason, 'verified with upstream')
  await page.viewReleaseBill()
  await page.runRecheck(row.oldestRequestId)
  page.backToRelease()
  assert.equal(page.releaseBlocked, true)
  await page.confirmReleaseHold()
  assert.equal(release.mock.callCount(), 0)
  assert.equal(page.inspectDialog.shows, 1)
  assert.equal(page.inspectDialog.closes, 0)
})

test('recheck preserves a draft on the same bill and requires a fresh review even if its response was lost', async t => {
  const { page } = await adjustmentPage(t)
  const bill = { requestId: 'req-one', teamId: team.id, saleCurrency: 'CNY', adjustments: [] }
  t.mock.method(client.controlApi, 'getBillingRequest', async () => ({ ...bill }))
  t.mock.method(client.controlApi, 'getBillingAlerts', async () => ({}))
  t.mock.method(client.controlApi, 'getBillingOpsPage', async () => ({ items: [], total: 0 }))
  t.mock.method(client.controlApi, 'recheckBilling', async () => {
    bill.saleStatus = 'priced'
    throw new Error('lost after recheck')
  })
  const adjust = t.mock.method(client.controlApi, 'adjustBilling', async () => {})
  await page.openInspect(bill.requestId)
  const body = { amount: '0.321', reason: 'manual settlement', currency: 'CNY', attemptId: 'attempt-a' }
  Object.assign(page.adjForm, body)
  await page.runRecheck(bill.requestId)
  assert.deepEqual({ ...page.adjForm }, body)
  assert.equal(page.inspectData.saleStatus, 'priced')
  assert.equal(page.needsReview, true)
  await page.submitAdjustment()
  assert.equal(adjust.mock.callCount(), 0)
  page.adjForm.amount = '0.322'
  await page.submitAdjustment(true)
  assert.equal(adjust.mock.callCount(), 0)
  await page.submitAdjustment(true)
  assert.equal(adjust.mock.callCount(), 1)
  assert.deepEqual(adjust.mock.calls[0].arguments[2], { ...body, amount: '0.322' })
  assert.equal(page.adjForm.reason, '')
})

test('manual completion rechecks one order after a lost response and keeps its form in the original window', async t => {
  const orders = (await vite.ssrLoadModule('/src/components/billing/RechargeOrdersTab.vue')).default
  const { page } = await render(orders, {}, { tab: 'rechargeOrders', canManageFinance: true })
  page.rechargeOrderDetailDialog = dialog()
  const old = Promise.withResolvers()
  const order = { orderId: 'ord-b', teamId: team.id, amount: '3.10', currency: 'CNY', channel: 'epay', status: 'pending' }
  const first = { ...order, orderId: 'ord-a' }
  t.mock.method(client.controlApi, 'listRechargeOrders', async () => ({ items: [{ ...order }], total: 1 }))
  t.mock.method(client.controlApi, 'getRechargeOrder', async id => id === first.orderId ? old.promise : { ...order })
  const write = t.mock.method(client.controlApi, 'completeRechargeOrder', async (id, payload) => {
    order.status = 'paid'
    order.providerTradeNo = payload.providerTradeNo
    throw new Error('lost after booking')
  })
  const stale = page.openAdminOrderDetail(first)
  await page.openAdminOrderDetail(order, true)
  old.resolve(first)
  await stale
  assert.equal(page.manualCompleteOrder.orderId, order.orderId)
  const body = { providerTradeNo: 'trade-42', note: 'confirmed by bank' }
  page.manualCompleteForm.providerTradeNo = body.providerTradeNo
  await page.submitManualComplete()
  assert.equal(write.mock.callCount(), 0)
  page.dismissOrder()
  assert.equal(page.manualCompleteOrder, null)
  assert.equal(page.rechargeOrderDetail.orderId, order.orderId)
  page.completeFromDetail()
  assert.equal(page.manualCompleteForm.providerTradeNo, body.providerTradeNo)
  page.manualCompleteForm.note = body.note
  await Promise.all([page.submitManualComplete(), page.submitManualComplete()])
  assert.deepEqual(write.mock.calls.map(c => c.arguments), [[order.orderId, body]])
  assert.equal(page.manualCompleteOrder, null)
  assert.equal(page.rechargeOrderDetail.status, 'paid')
  assert.equal(page.rechargeOrderDetailDialog.shows, 1)
  assert.equal(page.rechargeOrderDetailDialog.closes, 0)
})

test('a task slot release requires the reviewed row, an audit reason and current operations permission', async t => {
  const taskTabs = (await vite.ssrLoadModule('/src/components/billing/TaskTabs.vue')).default
  client.adminSession.permissions = ['operations']
  const reload = t.mock.fn(async () => {})
  const { page } = await render(taskTabs, {}, { tab: 'tasks', reload })
  page.tasks = [
    { submissionRequestId: 'req-a', concurrencyHeld: true, concurrencyReleasable: true },
    { submissionRequestId: 'req-b', concurrencyHeld: true, concurrencyReleasable: true },
    { submissionRequestId: 'running', concurrencyHeld: true, concurrencyReleasable: false },
    { submissionRequestId: 'released', concurrencyHeld: false, concurrencyReleased: true },
  ]
  const [a, b, running, released] = page.tasks
  page.reviewSlot(running)
  page.reviewSlot(released)
  assert.equal(page.releaseReview, null)
  const release = t.mock.method(client.controlApi, 'releaseTaskConcurrency', async () => { throw new Error('lost') })
  page.reviewSlot(a)
  page.releaseReview.reason = '  '
  await page.releaseTaskSlot(a)
  page.releaseReview.reason = 'upstream finished'
  await page.releaseTaskSlot(b)
  client.adminSession.permissions = ['finance']
  await page.releaseTaskSlot(a)
  assert.equal(release.mock.callCount(), 0)
  client.adminSession.permissions = ['operations']
  page.reviewSlot(a)
  page.releaseReview.reason = 'upstream finished'
  await Promise.all([page.releaseTaskSlot(a), page.releaseTaskSlot(a)])
  assert.deepEqual(release.mock.calls.map(c => c.arguments), [['req-a', 'upstream finished']])
  assert.equal(reload.mock.callCount(), 1)
  assert.equal(page.releaseReview, null)
})

test('clearing explicit grants requires review and a conflict preserves the draft without overwriting another edit', async t => {
  const grants = (await vite.ssrLoadModule('/src/components/catalog/TeamModelGrants.vue')).default
  const saved = { ...team, models: ['alpha'], effectiveModels: ['alpha', 'group-alias'] }
  const { page } = await render(grants, {}, { team: saved })
  const write = t.mock.method(client.controlApi, 'setTeamModels', async () => {
    throw Object.assign(new Error('grant conflict'), { status: 409 })
  })
  t.mock.method(client.controlApi, 'getTeam', async () => ({ ...saved, models: ['alpha', 'beta'] }))
  page.removeGrant('alpha')
  await page.saveModels()
  assert.equal(page.clearing, true)
  assert.equal(write.mock.callCount(), 0)
  await page.saveModels(true)
  assert.deepEqual(write.mock.calls[0].arguments, [team.id, [], { expectedModels: ['alpha'] }])
  assert.deepEqual(page.explicit, [])
  assert.deepEqual(page.conflict, ['alpha', 'beta'])
  await page.saveModels(true)
  assert.equal(write.mock.callCount(), 1)
  page.restoreGrants()
  assert.deepEqual(page.explicit, ['alpha', 'beta'])
  assert.equal(page.conflict, null)
})

test('settings mail preview lists variable names only and submits one explicit message with a safe error envelope', async t => {
  const settings = (await vite.ssrLoadModule('/src/views/PlatformSettingsView.vue')).default
  const view = (await vite.ssrLoadModule('/src/components/MailDeliveryTest.vue')).default
  const calls = []
  let ready = false
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(url, `${api}/settings/test-email`)
    calls.push(init.method)
    if (init.method === 'GET') return response({ configured: ready, hourlyLimit: 5,
      missing: ready ? [] : ['CONTROL_SIGNUP_SMTP_FROM', 'CONTROL_SIGNUP_SMTP_PASSWORD=<private>'] })
    assert.deepEqual(JSON.parse(init.body), { email: 'qa@example.invalid' })
    return Response.json({ code: 429, data: null, message: '试发过于频繁' })
  })
  for (const scope of ['security', 'accounts', 'finance']) {
    client.adminSession.permissions = [scope]
    const { page } = await render(settings)
    assert.equal(page.availableTabs.some(tab => tab.id === 'mail'), scope !== 'finance')
  }
  client.adminSession.permissions = ['accounts']
  const { page } = await render(view, { email: 'qa@example.invalid' })
  await page.check()
  assert.ok(page.checklist.includes('CONTROL_SIGNUP_SMTP_FROM'))
  assert.ok(!page.checklist.includes('private'))
  await page.send()
  ready = true
  const refresh = page.check()
  assert.equal(page.busy, true)
  assert.ok(page.checklist.includes('CONTROL_SIGNUP_SMTP_FROM'))
  await refresh
  assert.equal(page.checklist, '')
  assert.deepEqual(calls, ['GET', 'GET'])
  await Promise.all([page.send(), page.send()])
  assert.deepEqual(calls, ['GET', 'GET', 'POST'])
  assert.equal(page.error, '试发过于频繁')
  assert.equal(page.notice, '')
})
