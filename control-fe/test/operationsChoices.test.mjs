import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'

let vite, session, api, language, createDemo
const response = data => Response.json({ code: 200, data, message: '' })
const base = '/admin/v1/api'
const urlFor = path => new URL(path, 'https://fixture.invalid')
const filters = { q: 'model & +', page: 21, size: 50 }

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session', removeItem() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  const client = await vite.ssrLoadModule('/src/api/client.js')
  api = client.controlApi
  session = client.adminSession
  language = await vite.ssrLoadModule('/src/i18n/index.js')
  createDemo = (await vite.ssrLoadModule('/src/api/demoData.js')).createControlDemoState
})
beforeEach(() => {
  session.mode = 'live'
  session.permissions = ['operations', 'accounts', 'pricing', 'security', 'catalog']
  language.setLocale('zh-CN')
  globalThis.window = { navigator: { userAgent: '' }, confirm: () => false, addEventListener() {}, removeEventListener() {} }
})
after(async () => vite?.close())

async function render(name, init = () => {}) {
  const file = name === 'PricingPreview' ? 'components/PricingPreview' : 'views/' + name + 'View'
  const view = (await vite.ssrLoadModule('/src/' + file + '.vue')).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(props, ctx) {
      const bindings = view.setup(props, ctx)
      page = proxyRefs(bindings)
      init(page)
      return bindings
    },
  }))
  return { page, html }
}

function editorStub() {
  return {
    open: false, shows: 0, closes: 0,
    showModal() { assert.equal(this.open, false); this.open = true; this.shows++ },
    close() { this.open = false; this.closes++ },
    querySelector() { return null },
  }
}

test('identity, source and run responses cannot reopen an editor or replace a later create draft', async t => {
  const { page } = await render('IdentityDirectory')
  page.editor = editorStub()
  for (const [apiMethod, open, replace, expected] of [
    ['getIdentityProvider', () => page.openConfigureProvider({ id: 'old' }), page.openCreateProvider, 'metadata'],
    ['getDirectorySource', () => page.openEditSource({ id: 'old' }), page.openCreateSource, 'source'],
    ['triggerDirectoryRun', () => page.triggerSync({ id: 'old' }, true), page.openCreateSource, 'source'],
    ['getDirectoryRunDetail', () => page.openRunDetail('old', 'r'), page.closeEditor, ''],
  ]) {
    const waiting = Promise.withResolvers()
    t.mock.method(api, apiMethod, () => waiting.promise)
    const old = open()
    replace()
    page.srcForm.name = 'my draft'
    waiting.resolve({ id: 'old', sourceId: 'old', runId: 'r', name: 'late' })
    await old
    assert.equal(page.panel, expected)
    assert.equal(page.runDetail, null)
    assert.equal(page.cfgProvider, null)
    assert.equal(page.srcEdit, false)
    assert.equal(page.srcForm.name, 'my draft')
  }
  assert.equal(page.editor.shows, 1)
  assert.equal(page.editor.closes, 1)
})

test('registering a provider on a source keeps one dialog and requires an explicit ID choice and save', async t => {
  const { page } = await render('IdentityDirectory')
  page.editor = editorStub()
  page.openCreateSource()
  Object.assign(page.srcForm, { name: 'draft', kind: 'ldap' })
  page.enterProvider()
  assert.equal(page.metaForm.kind, 'ldap')
  Object.assign(page.metaForm, { id: 'provider-one', name: 'New' })
  const check = t.mock.method(api, 'getIdentityProvider', async id => ({ id }))
  const save = t.mock.method(api, 'saveIdentityProvider', async () => {})
  t.mock.method(api, 'listIdentityProviders', async () => ({ items: [], total: 0 }))
  await page.submitProviderMeta()
  assert.equal(save.mock.callCount(), 0)
  assert.equal(page.panel, 'metadata')
  check.mock.mockImplementation(async () => { throw Object.assign(new Error('missing'), { status: 404 }) })
  await page.submitProviderMeta()
  assert.equal(save.mock.callCount(), 1)
  assert.equal(save.mock.calls[0].arguments[1].enabled, false)
  assert.equal(page.panel, 'registered')
  page.leaveStep()
  assert.equal(page.panel, 'source')
  assert.equal(page.srcForm.identityProviderId, 'provider-one')
  assert.equal(page.srcForm.enabled, false)
  assert.equal(page.srcForm.name, 'draft')
  assert.equal(page.editor.shows, 1)
  assert.equal(page.editor.closes, 0)
})

test('operator import and dashboards protect drafts from presets, obsolete file reads and stale previews', async t => {
  const { page } = await render('PlatformSettings')
  page.opImportText = '[{}]'
  const waiting = Promise.withResolvers()
  const run = t.mock.method(api, 'importOperators', () => waiting.promise)
  const preview = page.runOperatorImport(true)
  page.loadOpSample('csv')
  assert.equal(page.opImportText, '[{}]')
  assert.equal(page.opImportFormat, 'json')
  page.closeImport()
  assert.equal(page.proposedImport, null)
  const read = Promise.withResolvers()
  const file = page.onOpFileSelected({ target: { files: [{ name: 'old.csv', text: () => read.promise }] } })
  page.loadOpSample('json')
  page.replaceImport(page.proposedImport)
  read.resolve('old')
  waiting.resolve({ dryRun: true, rowCount: 1 })
  await Promise.all([preview, file])
  assert.equal(page.proposedImport, null)
  assert.ok(page.opImportText.includes('ops.sso.finance'))
  assert.equal(page.opImportResult, null)
  await page.runOperatorImport(false)
  assert.equal(run.mock.callCount(), 1)
  const { page: dashboard } = await render('Analytics')
  dashboard.applyPreset('traffic')
  const draft = { ...dashboard.extForm }
  dashboard.applyPreset('kibana')
  assert.deepEqual(dashboard.extForm, draft)
  dashboard.closeExternal()
  assert.equal(dashboard.pendingPreset, null)
  dashboard.applyPreset('kibana')
  dashboard.replaceDraft()
  assert.equal(dashboard.extForm.kind, 'kibana')
  assert.equal(dashboard.extForm.embed, false)
})

const rule = { id: 'rule-netty', channelIds: ['old'], enabled: false, severity: 'warn', limit: '10.25' }
function draftChannel(view) {
  view.openRuleModal(rule)
  view.ruleModal.limit = '12.050'
  view.selectChannels(['old', 'second'])
  view.openChannelModal(null, true)
  assert.equal(view.channelModal.enabled, false)
  Object.assign(view.channelModal, { name: 'Ops', target: 'https://example.invalid/test' })
}

test('related channel creation keeps the rule on cancel, failure and retry, never enables or sends', async t => {
  const writes = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    if (init.method === 'GET') return response({ channels: [{ id: 'returned', name: 'Ops', target: 'redacted', enabled: false }] })
    writes.push([init.method, path, JSON.parse(init.body)])
    if (writes.length === 1) throw new Error('unavailable')
    return response({ id: 'returned' })
  })
  const { page } = await render('Alerts')
  draftChannel(page)
  page.closeChannel()
  assert.equal(page.channelModal.target, '')
  assert.deepEqual(page.ruleModal.channelIds, ['old', 'second'])
  assert.equal(page.ruleModal.limit, '12.050')
  assert.equal(writes.length, 0)
  draftChannel(page)
  await page.saveChannel()
  assert.equal(page.addingToRule, true)
  assert.equal(page.channelModal.name, 'Ops')
  assert.deepEqual(page.ruleModal.channelIds, ['old', 'second'])
  await Promise.all([page.saveChannel(), page.saveChannel()])
  assert.deepEqual(writes.map(([method, path, body]) => [method, path, body.enabled]), [
    ['PUT', base + '/alerts/channels', false], ['PUT', base + '/alerts/channels', false],
  ])
  assert.equal(page.channelModal.target, '')
  assert.deepEqual(page.ruleModal.channelIds, ['old', 'second', 'returned'])
  assert.equal(page.ruleModal.enabled, false)
  assert.equal(page.ruleModal.limit, '12.050')
  assert.deepEqual(page.channelOptions, [{ id: 'returned', name: 'Ops · 已停用' }])
  page.selectChannels(Array.from({ length: 33 }, (_, i) => String(i)))
  assert.deepEqual(page.ruleModal.channelIds, ['old', 'second', 'returned'])
})

test('demo returns a distinct disabled channel and leaves the saved rule and delivery history alone', async t => {
  const network = t.mock.method(globalThis, 'fetch', () => assert.fail('Unexpected network request'))
  session.mode = 'demo'
  session.demo = createDemo()
  const saved = JSON.stringify([session.demo.alertRules, session.demo.alertHistory])
  const { page } = await render('Alerts')
  draftChannel(page)
  await page.saveChannel()
  const added = session.demo.alertChannels[0]
  assert.ok(added.id)
  assert.deepEqual(page.ruleModal.channelIds, ['old', 'second', added.id])
  assert.equal(added.enabled, false)
  assert.equal(added.target, 'https://example.invalid/••••')
  assert.equal(JSON.stringify([session.demo.alertRules, session.demo.alertHistory]), saved)
  assert.equal(network.mock.callCount(), 0)
})

test('an audit-only operator can view alerts and prices without create, test or publish actions', async () => {
  session.permissions = ['audit']
  const { page, html } = await render('Alerts')
  page.openChannelModal(null, true)
  assert.equal(page.addingToRule, false)
  assert.equal(page.canManage, false)
  assert.ok(!html.includes('<span>新增通知渠道</span>'))
  const pricing = await render('Pricing')
  assert.equal(pricing.page.canPricing, false)
  assert.equal(pricing.page.canReadCatalog, true)
  assert.equal(pricing.page.canReadTeams, false)
})

test('operations and finance load independently, without listing inbox recipients on mount', async t => {
  const routes = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    routes.push([init.method, urlFor(path).pathname.slice(base.length)])
    return response({ total: 0, items: [] })
  })
  session.permissions = ['operations']
  const ops = await render('OperationsGrowth')
  await ops.page.load()
  assert.equal(ops.page.activeTab, 'inbox')
  assert.deepEqual(routes, [['GET', '/announcements'], ['GET', '/inbox'], ['GET', '/changelog']])
  routes.length = 0
  session.permissions = ['finance']
  const finance = await render('OperationsGrowth')
  await finance.page.load()
  await finance.page.recipientPage(filters)
  assert.equal(finance.page.activeTab, 'redemptions')
  assert.deepEqual(routes, [['GET', '/redemptions']])
})

test('inbox searches only its selected audience and never treats an empty or stale selection as everyone', async t => {
  const queries = []
  const deliveries = []
  session.permissions = ['operations']
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    const url = urlFor(path)
    if (init.method !== 'GET') {
      deliveries.push([url.pathname, JSON.parse(init.body)])
      return response({})
    }
    if (!url.pathname.endsWith('/targets')) return response({ total: 0, items: [] })
    queries.push(Object.fromEntries(url.searchParams))
    return response({ total: 1001, items: [
      { scope: 'all', label: 'everyone' }, { scope: 'user:one', label: 'one' },
      { scope: 'team:last', label: 'Last team', private: true },
    ] })
  })
  const { page } = await render('OperationsGrowth')
  Object.assign(page.inboxModal, { title: 'Hello', content: 'Welcome' })
  await page.sendInbox()
  page.changeAudience('team')
  const result = await page.recipientPage(filters)
  assert.deepEqual(queries, [{ kind: 'team', q: filters.q, page: '21', size: '50' }])
  assert.deepEqual(result.items, [{ id: 'team:last', name: 'Last team' }])
  page.inboxModal.target = result.items[0]
  page.changeAudience('group')
  assert.equal(page.inboxModal.target, null)
  assert.deepEqual((await page.recipientPage(filters)).items, [])
  page.inboxModal.target = result.items[0]
  assert.equal(page.recipient, null)
  await page.sendInbox()
  await assert.rejects(api.sendInboxCampaign({ targetScope: '' }))
  assert.equal(deliveries.length, 0)
  page.changeAudience('team')
  page.inboxModal.target = result.items[0]
  await page.sendInbox()
  assert.ok(page.reviewing && page.audience.includes('Last team (team:last)'))
  page.cancelInbox()
  assert.equal(page.reviewing, false)
  await page.sendInbox(true)
  assert.equal(deliveries.length, 0)
  await page.sendInbox()
  page.inboxModal.title = 'Updated'
  await page.sendInbox(true)
  assert.equal(deliveries.length, 0)
  page.inboxModal.title = 'Hello'
  await page.sendInbox()
  await Promise.all([page.sendInbox(true), page.sendInbox(true)])
  assert.deepEqual(deliveries, [[base + '/inbox/send', { category: 'release', targetScope: 'team:last', title: 'Hello', content: 'Welcome' }]])
  assert.equal(page.recipient, null)
  page.changeAudience('all')
  assert.equal(page.recipient.id, 'all')
  assert.equal(queries.length, 2)
})

test('demo audiences include active users only and model choices preserve typed historical aliases', async t => {
  const network = t.mock.method(globalThis, 'fetch', () => assert.fail('Unexpected network request'))
  session.mode = 'demo'
  session.demo = createDemo()
  const { page } = await render('OperationsGrowth')
  for (const kind of ['group', 'team', 'user']) {
    page.changeAudience(kind)
    const result = await page.recipientPage({ page: 1, size: 1, q: '' })
    assert.equal(result.items.length, 1)
    assert.ok(result.items[0].id.startsWith(kind + ':'))
  }
  const disabled = session.demo.users.find(user => user.status === 'disabled')
  assert.deepEqual((await page.recipientPage({ q: disabled.login })).items, [])
  assert.deepEqual((await page.recipientPage({ q: 'user:' })).items, [])
  page.clModal.modelsText = ' archived/model, public/alias, archived/model '
  page.releaseModels = [...page.releaseModels, 'new/model']
  assert.equal(page.clModal.modelsText, 'archived/model, public/alias, new/model')
  assert.equal(network.mock.callCount(), 0)
})

test('provider lookup pages by ID or name without touching the existing binding, testing or syncing', async t => {
  const calls = []
  session.permissions = ['security']
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    const url = urlFor(path)
    calls.push([init.method, url.pathname, Object.fromEntries(url.searchParams)])
    return response({ total: 1001, items: [{ id: 'idp-last', name: 'Last provider', kind: 'oidc', private: true }] })
  })
  const { page } = await render('IdentityDirectory')
  page.srcForm.identityProviderId = 'existing'
  page.cfgForm.defaultTeamId = 'old-team'
  const result = await page.identityPage(filters)
  assert.equal(result.items[0].id, 'idp-last')
  assert.ok(result.items[0].name.includes('Last provider'))
  assert.equal(Object.hasOwn(result.items[0], 'private'), false)
  assert.equal(page.srcForm.identityProviderId, 'existing')
  assert.equal(page.cfgForm.defaultTeamId, 'old-team')
  assert.deepEqual(calls, [['GET', base + '/accounts/identity-providers', { page: '21', size: '50', q: filters.q }]])
  session.permissions = ['accounts']
  assert.deepEqual((await page.identityPage(filters)).items, [])
  assert.equal(calls.length, 1)
})

test('pricing searches distinct IDs and limited pages without publishing, fetching entire lists or resetting drafts', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    const url = urlFor(path)
    const route = url.pathname.slice(base.length)
    calls.push([init.method, route, url.searchParams.get('page')])
    if (route === '/pricing/cards') return response([{ id: 'card' }, { id: 'card' }])
    if (route === '/pricing/groups') return response([{ id: 'account' }])
    if (route === '/accounts/teams') return response({ items: [{ id: 'one', name: 'One' }], total: 1001 })
    if (route === '/accounts/choices/teams') return response({ items: [{ id: 'two', name: 'Two' }], total: 1001 })
    if (route === '/catalog/publications') return response({ items: [{ publicModel: 'alias/model', modelId: 'm' }], total: 1001 })
    return response({ items: [{ id: 'endpoint' }], total: 1001 })
  })
  const { page } = await render('Pricing')
  await page.loadLookups()
  assert.deepEqual(page.knownCards, [{ id: 'card' }])
  assert.deepEqual(page.knownGroups, [{ id: 'account' }])
  assert.equal(calls.length, 3)
  page.tab = 'models'
  page.openPublish()
  assert.equal(page.modelForm.id, '')
  assert.equal(page.modelForm.guestCardId, '')
  const at = '2030-01-01T12:34'
  page.modelForm.effectiveAt = at
  const models = await page.filterChoices.loadPage(filters)
  page.modelForm.id = models.items[0].id
  assert.equal(page.modelForm.id, 'alias/model')
  assert.equal(page.modelForm.effectiveAt, at)
  page.tab = 'endpoints'
  await page.filterChoices.loadPage(filters)
  page.tab = 'teams'
  await page.filterChoices.loadPage(filters)
  assert.deepEqual(calls.slice(3), [
    ['GET', '/catalog/publications', '21'], ['GET', '/catalog/endpoints', '21'], ['GET', '/accounts/teams', '21'],
  ])
  session.permissions = ['pricing']
  assert.deepEqual((await page.filterChoices.loadPage(filters)).items, [{ id: 'two', name: 'Two' }])
  assert.deepEqual(calls.at(-1), ['GET', '/accounts/choices/teams', '21'])
  assert.equal(page.modelForm.effectiveAt, at)
  page.tab = 'models'
  assert.equal(page.filterChoices.loadPage, undefined)
  assert.ok(calls.every(([verb]) => verb === 'GET'))
})

test('preview retains scheduled time, billing mode, paired teams and exact quantity on model lookup', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    calls.push([init.method, urlFor(path).pathname])
    return response({ items: [{ publicModel: 'new/alias', modelId: 'm' }], total: 1 })
  })
  const { page } = await render('PricingPreview')
  const draft = { mode: 'compare', teamA: 'a', teamB: 'b', meter: 'native', quantity: '0.00200001', at: '2027-01-01T03:04' }
  Object.assign(page.form, draft)
  page.rememberTeam({ id: 'team-last', name: 'Chosen team' })
  const options = await page.modelChoices.loadPage(filters)
  page.form.publicModel = options.items[0].id
  assert.equal(page.teams.get('team-last'), 'Chosen team')
  assert.equal(page.form.publicModel, 'new/alias')
  for (const [key, value] of Object.entries(draft)) assert.equal(page.form[key], value)
  assert.deepEqual(calls, [['GET', base + '/catalog/publications']])
})
