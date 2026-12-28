import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createSSRApp } from './ssrApp.mjs'

let vite, client, account, lookup, locale, readEntryReference, creditChange
const team = { id: 'customer', name: 'Customer' }
const reference = '01930afc-41cb-7000-8ef1-bf605fa27f02'
const receipt = { reference, kind: 'receipt', currency: 'USD', amount: '3.00000000000000000001', reason: 'bank' }
const storage = new Map()

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = {
    getItem: key => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: key => storage.delete(key),
  }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  account = (await vite.ssrLoadModule('/src/views/AccountsView.vue')).default
  lookup = (await vite.ssrLoadModule('/src/components/WalletEntryLookup.vue')).default
  locale = (await vite.ssrLoadModule('/src/i18n/index.js')).locale
  readEntryReference = (await vite.ssrLoadModule('/src/utils/walletEntry.js')).readEntryReference
  creditChange = (await vite.ssrLoadModule('/src/utils/teamOps.js')).creditChange
  globalThis.window = { navigator: { userAgent: '' }, addEventListener() {}, removeEventListener() {} }
})
after(() => vite?.close())
beforeEach(() => {
  locale.value = 'zh-CN'
  storage.clear()
  Object.assign(client.adminSession, { mode: 'live', userId: 'operator', permissions: ['finance', 'accounts'], pendingWalletEntries: new Map() })
})

async function render(view, props = {}) {
  let page
  await renderToString(createSSRApp({
    ...view,
    setup(props, ctx) {
      const state = view.setup(props, ctx)
      page = proxyRefs(state)
      return state
    },
  }, props))
  return page
}

test('credit review distinguishes no historical evidence from zero, removal and the final fractional digit', async () => {
  const previous = '3.00000000000000000002'
  const page = await render(account)
  page.selectedWallet = { billingMode: 'POSTPAID', creditCurrency: 'USD', creditLimit: receipt.amount, previousCreditLimit: previous }
  assert.ok(page.creditPreview.includes('USD ' + previous + ' → USD ' + receipt.amount))
  Object.assign(page.creditForm, { action: 'set', creditLimit: '', creditCurrency: 'USD' })
  assert.equal(page.creditPreview, '')
  page.creditForm.creditLimit = '-1'
  assert.equal(page.creditPreview, '')
  page.creditForm.creditLimit = '0'
  assert.ok(page.creditPreview.endsWith(' → USD 0'))
  page.creditForm.action = 'remove'
  assert.ok(page.creditPreview.endsWith(' → 未设上限'))
  locale.value = 'en'
  assert.equal(creditChange(null, '0', 'USD'), 'Not recorded → USD 0')
  assert.ok(page.creditPreview.includes(receipt.amount))
})

test('demo saves matching credit history and distinguishes two equal postpaid payments by reference', async () => {
  const wallet = { billingMode: 'POSTPAID', creditLimit: '0', creditCurrency: 'USD', postpaid: [] }
  Object.assign(client.adminSession, { mode: 'demo', demo: { teams: [{ ...team, wallet }] } })
  const api = client.controlApi
  await api.configureWallet(team.id, { billingMode: 'POSTPAID', creditLimit: receipt.amount })
  const summary = client.adminSession.demo.operatorAudit[0].summary
  assert.equal(summary.previousCreditLimit, '0')
  assert.equal(summary.creditLimit, receipt.amount)
  assert.equal((await api.getTeamWallet(team.id)).previousCreditLimit, '0')
  const refs = [reference, '01930afc-41cb-7000-8ef1-bf605fa27f03']
  for (const ref of refs) {
    await api.recordPostpaidReceipt(team.id, ref, receipt)
    await api.recordPostpaidReceipt(team.id, ref, { ...receipt, amount: receipt.amount + '0' })
    const rows = await readEntryReference(team.id, ref.toUpperCase())
    assert.equal(rows.length, 1)
    assert.equal(rows[0].reference, ref)
  }
  assert.equal(wallet.entries.length, 2)
  assert.equal((await api.listAdminWalletEntries(team.id, { page: 1, size: 10 })).total, 0)
})

test('receipt timeout and reload verify the stored reference without assuming the fresh form currency or issuing a retry', async t => {
  const api = client.controlApi
  t.mock.method(api, 'getTeam', async () => ({ ...team }))
  t.mock.method(api, 'getTeamWallet', async () => ({ billingMode: 'POSTPAID', creditLimit: '-1' }))
  t.mock.method(api, 'getPostpaidSummary', async () => [])
  t.mock.method(api, 'listTeamMembers', async () => ({ items: [], total: 0 }))
  t.mock.method(api, 'getTeamRateLimits', async () => ({}))
  const written = t.mock.method(api, 'recordPostpaidReceipt', async () => { throw new Error('response lost') })
  const page = await render(account)
  await page.openTeam(team.id)
  Object.assign(page.entryForm, { currency: receipt.currency, amount: receipt.amount, reason: receipt.reason })
  await page.bookEntry()
  await page.bookEntry(true)
  const ref = page.entryForm.reference
  assert.ok(ref)
  assert.deepEqual([...storage.values()], [ref])
  client.adminSession.pendingWalletEntries = new Map()
  const resumed = await render(account)
  await resumed.openTeam(team.id)
  assert.equal(resumed.entryForm.currency, 'CNY')
  t.mock.method(api, 'listAdminWalletEntries', async (teamId, args) => {
    assert.equal(teamId, team.id)
    assert.deepEqual(args, { reference: ref, page: 1, size: 2 })
    return { total: 2, items: [{ ...receipt, reference: ref, kind: 'funding', amount: '7' }, { ...receipt, reference: ref }] }
  })
  await resumed.bookEntry()
  assert.equal(written.mock.callCount(), 1)
  assert.equal(resumed.entryForm.reference, '')
  assert.ok(resumed.entryNotice.includes(receipt.amount))
  assert.equal(storage.size, 0)
})

test('manual lookup rejects malformed and cross-team results and stale responses cannot replace a new reference', async t => {
  let finish
  const query = t.mock.method(client.controlApi, 'listAdminWalletEntries', () => new Promise(resolve => { finish = resolve }))
  await assert.rejects(readEntryReference(team.id, 'not a reference'))
  assert.equal(query.mock.callCount(), 0)
  const form = await render(lookup, { teamId: team.id })
  form.changeReference(reference)
  const first = form.lookup()
  form.changeReference('')
  finish({ total: 1, items: [receipt] })
  await first
  assert.equal(form.entries, null)
  form.changeReference(reference)
  const second = form.lookup()
  finish({ total: 1, items: [{ ...receipt, teamId: 'another' }] })
  await second
  assert.ok(form.error)
  assert.equal(form.entries, null)
})
