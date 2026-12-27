import assert from 'node:assert/strict'
import { after, before, beforeEach, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs, ref } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { createHttp } from '../src/api/http.js'
import { chooseTarget, firstSteps, memberReceipt, nextGuideExpiry, readFirstSteps, readGuideTarget, saveGuideTarget, tenantEvidence } from '../src/utils/firstSteps.js'
import { chargeText, guideReceipt, usageText } from '../src/utils/guideReceipt.js'
import { defaultLayout, navigationKey, operatorGuide, orderNavigation, pinnedItems, readNavigation } from '../src/utils/navigation.js'
import { enabledPackages, workspaceLayout } from '../src/utils/workspace.js'

const storage = new Map()
const location = { origin: 'https://example.invalid', pathname: '/control/', hash: '' }
const endpoint = '/admin/v1/api'
const response = data => Response.json({ code: 200, data, message: '' })
const scopes = ['operations', 'accounts', 'audit', 'finance', 'catalog', 'pricing', 'security']
const target = { teamId: 't', modelId: 'm', publicModel: 'vendor/model', endpointId: 'primary', protocol: 'openai-chat' }
const team = { id: 't', name: 'Tenant', diagnostic: false, personal: false, expired: false, effectiveModels: ['vendor/model'], billingMode: 'PREPAID',
  members: [{ id: 'member', status: 'active' }] }
const acceptedAt = new Date(Date.now() - 60_000).toISOString()
const purchase = { attempts: 2, pendingAttempts: 0, defaultZeroAttempts: 0, amount: '0.000000001', currency: 'CNY' }
const bill = { requestId: 'req', teamId: 't', saleStatus: 'priced', saleCurrency: 'CNY', saleAmount: '0.00000001',
  purchases: [purchase], delivered: true, deliveredAttemptId: 'second', deliveredEndpointId: 'primary',
  publicModel: 'vendor/model', protocol: 'openai-chat', credentialKind: 'personal', acceptedAt }

function evidence() {
  return {
    target, team, model: { id: 'm', modelCode: 'code' }, bills: { items: [bill] },
    window: { from: new Date(Date.now() - 7 * 86400000).toISOString(), to: new Date().toISOString() },
    provider: { id: 'p', credentialMode: 'env', apiKeyEnv: 'TEST_API_KEY' },
    endpoint: { id: 'primary', modelId: 'm', providerId: 'p', credentialMode: 'inherit', enabled: true,
      protocols: ['openai-chat'], approvedProtocols: ['openai-chat'], validationStatus: 'passed' },
    publication: { publicModel: 'vendor/model', modelId: 'm', active: true,
      endpoints: [{ endpointId: 'primary' }, { endpointId: 'other' }], apiEndpoints: { 'openai-chat': ['primary'] } },
  }
}
function stepsById(preset, data, permissions = scopes) {
  return Object.fromEntries(firstSteps(preset, data, permissions).map(step => [step.id, step]))
}
let vite, client, session, language

before(async () => {
  globalThis.localStorage = { getItem: key => storage.get(key) ?? null, setItem: (key, value) => storage.set(key, value) }
  globalThis.sessionStorage = { getItem: () => 'fixture', setItem() {}, removeItem() {} }
  globalThis.window = { location, navigator: { userAgent: '' }, scrollTo() {}, addEventListener() {}, removeEventListener() {} }
  globalThis.document = { querySelector() { return null }, addEventListener() {}, removeEventListener() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  session = client.adminSession
  language = await vite.ssrLoadModule('/src/i18n/index.js')
})
after(async () => vite?.close())
beforeEach(() => {
  storage.clear()
  location.hash = '#/dashboard'
  Object.assign(session, { mode: 'live', userId: 'operator-one', permissions: [...scopes], signedIn: true, sitePreset: '',
    navigationPreferences: null, navigationDefaults: null, navigationSiteEditable: true })
  language.setLocale('zh-CN')
})

async function render(path, props = {}, configure = () => {}, packages) {
  const view = (await vite.ssrLoadModule('/src/' + path + '.vue')).default
  let page
  const app = createSSRApp({
    ...view,
    setup(input, ctx) {
      const bindings = view.setup(input, ctx)
      page = proxyRefs(bindings)
      configure(page)
      return bindings
    },
  }, props)
  if (packages) {
    const { workspaceKey } = await vite.ssrLoadModule('/src/utils/workspace.js')
    app.provide(workspaceKey, ref(packages))
  }
  const html = await renderToString(app)
  return { page, html }
}

test('every operator inherits the server preset and a late session read cannot undo an explicit save', async t => {
  const http = createHttp(null)
  const api = { userId: 'operator', permissions: ['audit'], sitePreset: 'internal' }
  let delay, release
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    calls.push([path, init.method, init.body])
    if (path.endsWith('/session')) {
      if (delay) return new Promise(done => { release = done })
      return response(api)
    }
    return response({ sitePreset: 'b2b' })
  })
  await http.setAdminTokens('', 'fixture')
  assert.equal(http.adminSession.sitePreset, 'internal')
  await assert.rejects(http.saveSitePreset('b2b'))
  assert.equal(calls.length, 1)
  api.permissions = ['operations']
  api.sitePreset = 'solo'
  await http.refreshAdminSession()
  assert.equal(http.adminSession.sitePreset, 'solo')
  await assert.rejects(http.saveSitePreset('solo'))
  assert.equal(http.adminSession.sitePreset, 'solo')
  api.sitePreset = 'unsupported'
  await http.refreshAdminSession()
  assert.equal(http.adminSession.sitePreset, '')
  await assert.rejects(http.saveSitePreset('unsupported'))
  delay = true
  const oldRead = http.refreshAdminSession()
  assert.equal(await http.saveSitePreset('b2b'), true)
  assert.deepEqual(calls.at(-1), [endpoint + '/settings/site/preset', 'PUT', '{"sitePreset":"b2b"}'])
  release(response({ ...api, sitePreset: 'internal' }))
  await oldRead
  assert.equal(http.adminSession.sitePreset, 'b2b')
  http.clearAdminSession()
  assert.equal(http.adminSession.sitePreset, '')
})

test('demo site choice never writes to a real host or crosses into live sessions', async t => {
  t.mock.method(globalThis, 'fetch', async () => { throw new Error('unexpected network request') })
  globalThis.sessionStorage.getItem = () => null
  t.after(() => { globalThis.sessionStorage.getItem = () => 'fixture' })
  const http = createHttp({ createControlDemoState: () => ({}) })
  await http.setAdminMode('demo')
  await http.saveSitePreset('b2c')
  assert.equal(http.adminSession.sitePreset, 'b2c')
  await http.setAdminMode('live')
  assert.equal(http.adminSession.sitePreset, '')
  await http.setAdminMode('demo')
  assert.equal(http.adminSession.sitePreset, 'b2c')
})

test('all presets keep the complete permitted set once, including new routes, and preserve route filters when folded', async () => {
  location.hash = '#/billing?tab=rechargeOrders&teamId=owner'
  session.sitePreset = 'b2b'
  const { page } = await render('App')
  const groups = page.allowedGroups
  const expected = [...page.permittedItemIds].sort()
  for (const [preset, second] of [['internal', 'cost_center'], ['b2b', 'cost_center'], ['b2c', 'billing_commerce']]) {
    const layout = orderNavigation(groups, preset)
    assert.deepEqual(layout.slice(0, 3).map(group => group.id), ['home', 'monitor', second])
    assert.deepEqual(layout.flatMap(group => group.items.map(item => item.id)).sort(), expected)
    assert.ok(layout.some(group => group.folded))
  }
  assert.equal(orderNavigation(groups, ''), groups)
  assert.equal(orderNavigation(groups, 'full'), groups)
  const future = [...groups, { id: 'future', title: 'Future', items: [{ id: 'new-page' }] }]
  assert.equal(orderNavigation(future, 'internal').at(-1).folded, true)
  assert.ok(orderNavigation(future, 'internal').at(-1).items.some(item => item.id === 'new-page'))

  // Internal preset puts monitoring & cost ahead of organization, splits model access vs governance, folds commercial items.
  session.sitePreset = 'internal'
  const internalLayout = page.layoutGroups
  const internalIds = internalLayout.map(group => group.id)
  assert.ok(internalIds.indexOf('monitor') < internalIds.indexOf('cost_center'))
  assert.ok(internalIds.indexOf('cost_center') < internalIds.indexOf('model_access'))
  assert.ok(internalIds.indexOf('model_access') < internalIds.indexOf('model_governance'))
  assert.ok(internalIds.indexOf('model_governance') < internalIds.indexOf('accounts'))
  const commercialExtra = internalLayout.find(group => group.id === 'commercial_extra')
  assert.equal(commercialExtra?.folded, true)
  const foldedCommercialIds = new Set(commercialExtra.items.map(item => item.id))
  for (const id of ['billing.rechargeOrders', 'growth', 'pricing.groups', 'accounts.personalModels', 'catalog.prepaidBatch']) {
    assert.ok(foldedCommercialIds.has(id), id)
  }
  const byId = layout => new Map(layout.flatMap(group => group.items).map(item => [item.id, item]))
  const zhInternal = byId(page.layoutGroups)
  assert.equal(zhInternal.get('cost').label, '部门成本分摊')
  assert.equal(zhInternal.get('accounts.teams').label, '部门与团队')
  assert.equal(zhInternal.get('pricing.endpoints').label, '接入点采购价')
  assert.equal(zhInternal.get('settings.mail').label, '邮件服务')
  // Locale switch reactively updates internal labels without leaving stale Chinese text.
  language.setLocale('en')
  const enInternal = byId(page.layoutGroups)
  assert.equal(enInternal.get('cost').label, 'Department cost allocation')
  assert.equal(enInternal.get('accounts.teams').label, 'Departments & teams')
  assert.equal(enInternal.get('pricing.endpoints').label, 'Endpoint purchase price')
  assert.equal(enInternal.get('settings.mail').label, 'Mail service')
  language.setLocale('zh-CN')
  session.sitePreset = 'full'
  assert.equal(byId(page.layoutGroups).get('cost').label, '成本与大客户分析')
  assert.equal(byId(page.layoutGroups).get('accounts.teams').label, '团队与组织')
  assert.equal(byId(page.layoutGroups).get('pricing.endpoints').label, '采购与对客定价')

  session.sitePreset = 'b2b'
  const costCenter = page.layoutGroups.find(group => group.id === 'cost_center')
  page.toggleGroup(costCenter)
  assert.equal(page.folded(costCenter), true)
  assert.equal(page.route, 'billing')
  assert.deepEqual(page.routeContext, { tab: 'rechargeOrders', teamId: 'owner' })
  assert.equal(page.isNavActive(byId(page.layoutGroups).get('billing.rechargeOrders')), true)
  assert.equal(page.isNavActive(byId(page.layoutGroups).get('billing.requests')), false)
  page.togglePin('billing.requests')
  assert.deepEqual(page.navGroups[0].items.slice(0, 2).map(item => item.id), ['dashboard', 'billing.requests'])
  assert.equal(page.navGroups.flatMap(g => g.items).filter(item => item.id === 'billing.requests').length, 1)
  // Pinning a renamed item in internal mode keeps the internal label without duplication.
  session.sitePreset = 'internal'
  page.togglePin('cost')
  assert.equal(page.navGroups[0].items.find(item => item.id === 'cost')?.label, '部门成本分摊')
  assert.equal(page.navGroups.flatMap(g => g.items).filter(item => item.id === 'cost').length, 1)
})

test('2-level active matching resolves default tabs and topbar preset switcher obeys operations permission', async t => {
  const { page } = await render('App')
  const item = id => page.layoutGroups.flatMap(g => g.items).find(entry => entry.id === id)
  for (const [hash, activeId, inactiveId] of [
    ['#/alerts', 'alerts', 'alerts.rules'],
    ['#/alerts?tab=rules', 'alerts.rules', 'alerts'],
    ['#/alerts?tab=channels', 'alerts.channels', 'alerts'],
    ['#/catalog', 'catalog.publications', 'catalog.endpoints'],
    ['#/catalog?endpointId=ep-1', 'catalog.endpoints', 'catalog.publications'],
    ['#/catalog?tab=providers', 'catalog.providers', 'catalog.vendors'],
    ['#/catalog?tab=vendors', 'catalog.vendors', 'catalog.providers'],
    ['#/accounts', 'accounts.teams', 'accounts.users'],
    ['#/pricing', 'pricing.cards', 'pricing.models'],
    ['#/pricing?model=deepseek-v4', 'pricing.models', 'pricing.cards'],
    ['#/pricing?teamId=team-1', 'pricing.teams', 'pricing.cards'],
    ['#/pricing?endpointId=ep-1', 'pricing.endpoints', 'pricing.cards'],
    ['#/billing?tab=holds', 'billing.holds', 'billing.requests'],
    ['#/billing?teamId=team-1', 'billing.requests', 'billing.holds'],
    ['#/billing?tab=pending', 'billing.requests', 'billing.holds'],
    ['#/billing?tab=reconcile', 'billing.supplier', 'billing.nativeUsage'],
    ['#/billing?tab=nativeUsage', 'billing.nativeUsage', 'billing.supplier'],
    ['#/billing?tab=tasks', 'billing.tasks', 'billing.batches'],
    ['#/billing?tab=batches', 'billing.batches', 'billing.tasks'],
    ['#/routing', 'routing', 'routing.failover'],
    ['#/routing?tab=failover', 'routing.failover', 'routing'],
    ['#/routing?tab=retry', 'routing.retry', 'routing'],
    ['#/concurrency', 'concurrency', 'concurrency.customer'],
    ['#/concurrency?tab=customer', 'concurrency.customer', 'concurrency'],
    ['#/outbound', 'outbound', 'outbound.providers'],
    ['#/outbound?tab=isolation', 'outbound.isolation', 'outbound'],
    ['#/growth?tab=changelog', 'growth.changelog', 'growth'],
    ['#/growth?tab=redemptions', 'growth.redemptions', 'growth'],
    ['#/identity', 'identity.providers', 'identity.directory'],
    ['#/identity?tab=directory', 'identity.directory', 'identity.providers'],
    ['#/settings?tab=site', 'settings.site', 'settings.navigation'],
    ['#/settings?tab=navigation', 'settings.navigation', 'settings.site'],
    ['#/settings?tab=turnstile', 'settings.turnstile', 'settings.mail'],
    ['#/settings?tab=prefixes', 'settings.prefixes', 'settings.gateway'],
    ['#/storage', 'storage', 'storage.repack'],
    ['#/storage?tab=repack', 'storage.repack', 'storage'],
  ]) {
    location.hash = hash
    page.currentHash = hash
    assert.equal(page.isNavActive(item(activeId)), true, hash + ' -> ' + activeId)
    assert.equal(page.isNavActive(item(inactiveId)), false, hash + ' !-> ' + inactiveId)
  }

  // Operations-only topbar preset switcher calls saveSitePreset and shows localized toast.
  const calls = []
  t.mock.method(client.controlApi, 'saveSitePreset', async next => {
    calls.push(next)
    session.sitePreset = next
    return true
  })
  await page.switchSitePreset('internal')
  assert.deepEqual(calls, [])
  assert.equal(page.proposedPreset, 'internal')
  page.clearPresetChange()
  await page.applySitePreset()
  assert.deepEqual(calls, [])
  await page.switchSitePreset('internal')
  await page.applySitePreset()
  assert.deepEqual(calls, ['internal'])
  assert.equal(page.toast?.text, '已切换至企业内部自建。新建内部部门只统计用量和采购成本，既有团队结算方式不变。')
  language.setLocale('en')
  await page.switchSitePreset('b2b')
  assert.deepEqual(calls, ['internal'])
  await page.applySitePreset()
  assert.deepEqual(calls, ['internal', 'b2b'])
  assert.equal(page.toast?.text, 'Switched to Business customers (B2B)')
  language.setLocale('zh-CN')
  session.permissions = ['audit']
  const { page: auditPage, html: noOpsHtml } = await render('App')
  assert.ok(!noOpsHtml.includes('rail-preset-select'))
  await page.switchSitePreset('b2c')
  await page.applySitePreset()
  assert.deepEqual(calls, ['internal', 'b2b'])
  // Single-scope settings leaf tabs expose only permitted items.
  const auditNav = auditPage.allowedGroups.flatMap(g => g.items).find(entry => entry.id === 'settings.navigation')
  assert.equal(auditNav?.tab, 'navigation')
  assert.equal(auditPage.allowedGroups.flatMap(g => g.items).find(entry => entry.id === 'settings.site'), undefined)
  session.permissions = ['operations']
  const { page: opsPage } = await render('App')
  assert.equal(opsPage.allowedGroups.flatMap(g => g.items).find(entry => entry.id === 'settings.baseUrl')?.tab, 'baseUrl')
  assert.equal(opsPage.allowedGroups.flatMap(g => g.items).find(entry => entry.id === 'settings.gateway'), undefined)
  session.permissions = ['catalog']
  const { page: catPage } = await render('App')
  assert.equal(catPage.allowedGroups.flatMap(g => g.items).find(entry => entry.id === 'settings.prefixes')?.tab, 'prefixes')
  assert.equal(catPage.allowedGroups.flatMap(g => g.items).find(entry => entry.id === 'settings.gateway'), undefined)

  // AllFeatures preserves data-pin & data-hide on leaf IDs, locks dashboard & settings.site visible, and navigates cleanly.
  session.permissions = [...scopes]
  session.sitePreset = 'full'
  const navigated = []
  const { html: featuresHtml, page: featuresPage } = await render('components/navigation/AllFeatures', {
    inline: true,
    groups: page.layoutGroups,
    preferences: page.preferences,
    siteDefaults: page.siteNavDefaults,
    canConfigureSite: true,
    onNavigate: (next, filter) => navigated.push([next, filter]),
  })
  assert.ok(featuresHtml.includes('data-pin="catalog.endpoints"'))
  assert.ok(featuresHtml.includes('data-pin="billing.requests"'))
  assert.ok(featuresHtml.includes('data-hide="pricing.teams"'))
  assert.ok(!featuresHtml.includes('data-hide="dashboard"'))
  assert.ok(!featuresHtml.includes('data-hide="settings.site"'))
  const ep = item('catalog.endpoints')
  featuresPage.open(ep.route || ep.id, ep.tab ? { tab: ep.tab } : undefined)
  assert.deepEqual(navigated, [['catalog', { tab: 'endpoints' }]])

  // Bottom-left permanent All-features button is removed; site defaults inherit and personal overrides/restore work.
  const { html: shellHtml, page: navPage } = await render('App')
  assert.ok(!shellHtml.includes('id="all-pages"'))
  navPage.handleNavAction({ scope: 'site', type: 'hide', id: 'pricing.teams' })
  assert.ok(navPage.siteNavDefaults.hidden.includes('pricing.teams'))
  assert.ok(!navPage.navGroups.flatMap(g => g.items.map(i => i.id)).includes('pricing.teams'))
  assert.ok(navPage.permittedRouteIds.has('pricing'))
  // Locked entries cannot be hidden even by operations admins.
  navPage.handleNavAction({ scope: 'site', type: 'hide', id: 'dashboard' })
  navPage.handleNavAction({ scope: 'site', type: 'hide', id: 'settings.site' })
  assert.deepEqual(navPage.siteNavDefaults.hidden, ['pricing.teams'])
  // Personal override unhides pricing.teams for this operator without mutating site defaults.
  navPage.handleNavAction({ scope: 'personal', type: 'hide', id: 'pricing.teams' })
  assert.ok(navPage.navGroups.flatMap(g => g.items.map(i => i.id)).includes('pricing.teams'))
  assert.deepEqual(navPage.siteNavDefaults.hidden, ['pricing.teams'])
  // Restoring personal defaults re-inherits site defaults.
  navPage.handleNavAction({ scope: 'personal', type: 'restore' })
  assert.ok(!navPage.navGroups.flatMap(g => g.items.map(i => i.id)).includes('pricing.teams'))
  // Non-operations admin cannot alter sitewide defaults.
  session.permissions = ['audit']
  navPage.handleNavAction({ scope: 'site', type: 'restore' })
  assert.deepEqual(navPage.siteNavDefaults.hidden, ['pricing.teams'])
  session.permissions = [...scopes]
  navPage.handleNavAction({ scope: 'site', type: 'restore' })
  assert.deepEqual(navPage.siteNavDefaults.hidden, [])
})

test('single-scope operators only see destinations that permit their page reads', async () => {
  const cases = {
    finance: ['billing', 'growth', 'settings'],
    operations: ['alerts', 'billing', 'growth', 'settings', 'storage'],
    audit: ['analytics', 'cost', 'cluster', 'observability', 'alerts', 'catalog', 'pricing', 'billing', 'settings'],
    accounts: ['accounts', 'settings'],
    catalog: ['catalog', 'routing', 'concurrency', 'outbound', 'playground', 'settings'],
    pricing: ['pricing', 'settings'],
    security: ['identity', 'settings'],
  }
  assert.deepEqual(Object.keys(cases).sort(), [...client.ALL_ADMIN_SCOPES].sort())
  const { page: full } = await render('App')
  const destinations = new Set(['dashboard', ...Object.values(cases).flat()])
  assert.deepEqual(new Set(full.rawNavGroups.flatMap(group => group.items.map(item => item.route || item.id))), destinations)
  for (const [scope, routes] of Object.entries(cases)) {
    session.permissions = [scope]
    const allowed = ['dashboard', ...routes].sort()
    const { page } = await render('App')
    assert.deepEqual([...page.permittedRouteIds].sort(), allowed, scope)
    const allowedItems = [...page.permittedItemIds].sort()
    for (const preset of ['full', 'b2b', 'b2c', 'internal', 'solo']) {
      session.sitePreset = preset
      const exposed = page.navGroups.flatMap(group => group.items.map(item => item.id))
      assert.equal(new Set(exposed).size, exposed.length)
      assert.ok(exposed.every(id => allowedItems.includes(id)))
      const all = workspaceLayout(page.layoutGroups, preset, enabledPackages('full')).flatMap(group => group.items)
      assert.deepEqual([...new Set(all.map(item => item.route || item.id))].sort(), allowed)
      assert.deepEqual(all.map(item => item.id).sort(), allowedItems)
      if (preset === 'full') assert.deepEqual(exposed.sort(), allowedItems)
    }
  }
})

test('focused workspaces keep core tasks discoverable and all other permitted pages behind five switches', async () => {
  const { page } = await render('App')
  const flags = enabledPackages('full')
  assert.equal(Object.keys(flags).length, 5)
  const all = [...page.permittedItemIds].sort()
  for (const preset of ['internal', 'b2b', 'b2c', 'solo']) {
    session.sitePreset = preset
    const sidebar = page.navGroups.flatMap(group => group.items.map(item => item.id))
    assert.equal(sidebar[0], 'dashboard')
    assert.equal(sidebar.at(-1), 'settings.navigation')
    assert.equal(sidebar.length, { internal: 11, b2b: 16, b2c: 17, solo: 15 }[preset])
    assert.equal(new Set(sidebar).size, sidebar.length)
    assert.ok(sidebar.includes('catalog.endpoints'))
    assert.ok(sidebar.includes('catalog.providers'))
    assert.ok(sidebar.includes('catalog.models'))
    assert.ok(sidebar.includes('catalog.publications'))
    assert.equal(sidebar.includes('alerts'), preset !== 'b2c')
    assert.equal(sidebar.includes('alerts.rules'), preset === 'solo')
    assert.equal(sidebar.includes('alerts.channels'), preset === 'solo')
    assert.ok(!sidebar.includes('billing.bills'))
    assert.ok(sidebar.includes('billing.requests'))
    assert.equal(sidebar.includes('billing.holds'), preset === 'solo')
    assert.equal(sidebar.includes('pricing.teams'), preset === 'b2b')
    assert.equal(sidebar.includes('pricing.groups'), preset === 'b2b')
    assert.equal(sidebar.includes('settings.mail'), preset === 'b2c')
    assert.equal(sidebar.includes('identity.providers'), preset === 'b2c')
    assert.equal(sidebar.includes('accounts.teams'), ['internal', 'b2b'].includes(preset))
    assert.equal(sidebar.includes('billing.rechargeChannels'), preset === 'b2c')
    const revealed = workspaceLayout(page.layoutGroups, preset, flags).flatMap(group => group.items)
    assert.deepEqual(revealed.map(item => item.id).sort(), all)
    assert.ok(!page.visibleLayout.flatMap(group => group.items).some(item => item.id === 'cluster'))
    assert.ok(page.permittedRouteIds.has('cluster'))
  }
})

test('a first custom route uses business names while duplicate choices and routing retain identifiers', async () => {
  const supplier = { id: 'provider-generated-id', name: 'Sample Co' }
  const ep = { id: 'route-generated-id', providerId: supplier.id, modelId: 'custom-provider-generated-id-chat',
    upstreamModel: 'sample/chat', credentialMode: 'inherit', enabled: true, protocols: ['openai-chat'] }
  const table = preset => render('views/CatalogView', { initialFilter: { tab: 'endpoints' } }, view => {
    view.data.providers = [supplier]
    view.paged = [ep]
  }, enabledPackages(preset))
  const basic = (await table('internal')).html
  assert.ok(basic.includes(supplier.name) && basic.includes(ep.upstreamModel))
  assert.ok(!basic.includes(supplier.id) && !basic.includes(ep.id))
  const advanced = (await table('full')).html
  assert.ok(advanced.includes(ep.id) && advanced.includes(ep.modelId))
  const pick = items => render('components/catalog/CatalogPicker', {
    label: 'Provider', modelValue: supplier.id, items, namesOnly: true,
  })
  assert.ok(!(await pick([supplier])).html.includes(supplier.id))
  assert.ok((await pick([supplier, { ...supplier, id: 'another-provider' }])).html.includes(supplier.id))
})

test('basic pricing never binds an ambiguous route or replaces a hidden contract', async t => {
  const flags = enabledPackages('b2c')
  const route = { providerName: 'Supplier', upstreamModel: 'chat' }
  const { page } = await render('views/PricingView', { initialFilter: { tab: 'endpoints' } }, ui => {
    ui.currentCosts = [
      { ...route, endpointId: 'line-1' }, { ...route, endpointId: 'line-2' },
      { ...route, endpointId: 'line-batch', batchOnly: true },
    ]
  }, flags)
  assert.deepEqual(page.routeChoices.map(item => item.disabled), [true, true, false])
  assert.deepEqual(page.routeChoices.map(item => item.name),
    ['Supplier · chat', 'Supplier · chat', 'Supplier · chat · 批处理'])
  const write = t.mock.method(client.controlApi, 'publishPricing', () => assert.fail('hidden rules must survive'))
  Object.assign(page.endpointForm, { id: 'line-1', cardId: 'demo' })
  await page.submitPublish()
  assert.ok(page.publishError)
  const model = await render('views/PricingView', { initialFilter: { tab: 'models' } }, ui => {
    ui.modelForm.id = 'test-model'
  }, flags)
  assert.equal(model.page.pricingPageMeta.actionLabel, '')
  await model.page.submitPublish()
  assert.equal(write.mock.callCount(), 0)
})

test('finance and operations cannot enter an unreadable page through a saved link', async () => {
  for (const [scope, denied] of [['finance', ['accounts', 'cost', 'storage']], ['operations', ['analytics', 'cluster']]]) {
    session.permissions = [scope]
    for (const id of denied) {
      location.hash = '#/' + id
      const { page } = await render('App')
      assert.equal(page.route, 'dashboard', scope + '/' + id)
    }
  }
  session.permissions = ['operations']
  for (const suffix of ['', '?tab=tasks', '?tab=batches', '?tab=requests&requestId=other']) {
    location.hash = '#/billing' + suffix
    const { page } = await render('App')
    assert.equal(page.route, 'billing')
    assert.equal(page.effectiveTabForRoute('billing', page.routeContext), 'tasks')
    assert.deepEqual([...page.permittedItemIds].filter(id => id.startsWith('billing.')), ['billing.tasks'])
  }
  session.permissions = ['finance', 'operations', 'audit', 'accounts']
  location.hash = '#/billing'
  const { page } = await render('App')
  assert.equal(page.route, 'billing')
  for (const id of ['analytics', 'cluster', 'cost', 'storage', 'accounts']) assert.ok(page.permittedRouteIds.has(id))
})

test('a revoked page cannot be reopened from a stored pin or direct hash, even in full mode', async () => {
  session.permissions = ['accounts']
  session.sitePreset = 'full'
  location.hash = '#/billing?tab=rechargeOrders'
  storage.set(navigationKey(location, session), JSON.stringify({ pins: ['accounts.users'], folds: { accounts: true } }))
  session.navigationDefaults = { revision: '0', pins: [], hidden: [], folds: {} }
  session.navigationPreferences = { revision: '1', pins: ['billing.requests', 'accounts.teams'], folds: { commerce: true } }
  const { page } = await render('App')
  assert.equal(page.route, 'dashboard')
  assert.equal(page.permittedRouteIds.has('billing'), false)
  assert.deepEqual(page.legacy.pins, ['accounts.users'])
  assert.equal(page.preferences.folds.accounts, undefined)
  assert.deepEqual(pinnedItems(page.allowedGroups, page.preferences.pins).map(item => item.id), ['accounts.teams'])
  assert.deepEqual(page.navGroups[0].items.map(item => item.id), ['dashboard', 'accounts.teams'])
})

test('browser preferences are scoped to site, operator and real/demo mode, and reset does not change the site preset', () => {
  const key = navigationKey(location, session)
  storage.set(key, JSON.stringify({ collapsed: true, pins: ['billing'], folds: { security: true }, later: true }))
  assert.equal(readNavigation(key).collapsed, true)
  for (const other of [
    navigationKey(location, { ...session, mode: 'demo' }),
    navigationKey(location, { ...session, userId: 'different-operator' }),
    navigationKey({ ...location, pathname: '/another/' }, session),
    navigationKey({ ...location, origin: 'https://different.invalid' }, session),
  ]) assert.deepEqual(readNavigation(other).pins, [])
  assert.equal(navigationKey(location, { ...session, userId: '' }), '')
  assert.deepEqual(Object.assign(readNavigation(key), defaultLayout()), { ...defaultLayout(), later: true, paused: false, seen: [] })
  storage.set(key, 'broken')
  assert.deepEqual(readNavigation(key).folds, {})
})

test('dashboard retains counters during refresh only for the current identity, ignoring late responses', async t => {
  session.sitePreset = 'b2c'
  session.permissions = ['accounts']
  const old = Promise.withResolvers()
  const latest = Promise.withResolvers()
  const pages = [{ total: 3 }, old.promise, latest.promise]
  t.mock.method(client.controlApi, 'getAccountPage', async () => pages.shift())
  const { page } = await render('views/DashboardView')
  await page.load()
  const previous = page.load()
  assert.equal(page.users, 3)
  assert.equal(page.loading, true)
  session.userId = 'other-operator'
  const next = page.load()
  assert.equal(page.users, null)
  old.resolve({ total: 12 })
  await previous
  assert.equal(page.users, null)
  assert.equal(page.loading, true)
  latest.resolve({ total: 2 })
  await next
  assert.equal(page.users, 2)
})

test('dashboard scopes requests and retail counters by current grants, preserving important alerts', async t => {
  session.sitePreset = 'b2c'
  session.permissions = ['accounts']
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    if (init.method !== 'GET') throw new Error('read-only')
    const url = new URL(path, location.origin)
    calls.push(url.pathname + url.search)
    if (path.includes('/alerts/overview')) return response({ history: [{ severity: 'danger' }] })
    return response({ total: 2, items: [] })
  })
  const { page } = await render('views/DashboardView')
  await page.load()
  assert.deepEqual(calls, [endpoint + '/accounts/users?page=1&size=1'])
  assert.equal(page.users, 2)
  calls.length = 0
  session.permissions = ['operations']
  await page.load()
  assert.deepEqual(calls, [endpoint + '/alerts/overview'])
  assert.equal(page.users, null)
  assert.equal(page.severe, 1)
  calls.length = 0
  session.permissions = ['finance']
  await page.load()
  assert.ok(calls.some(url => url.includes('/billing/recharge/orders?') && url.includes('status=paid')))
  assert.ok(!calls.some(url => url.includes('/dashboard/summary')))
  calls.length = 0
  session.permissions = ['catalog']
  await page.load()
  assert.equal(page.hasMetrics, false)
  assert.deepEqual(calls, [])
})

test('a shared token without a user ID does not retain the previous session’s team or navigation', async () => {
  session.userId = ''
  await render('App', {}, page => {
    page.selectGuideTarget({ ...target, teamId: 'previous' })
    assert.equal(page.guideTarget.teamId, 'previous')
    page.rememberGuideTeam({ ...team, id: 'previous' })
    assert.deepEqual(page.guideTeam, { id: 'previous', name: 'Tenant' })
    page.togglePin('accounts.teams')
    assert.deepEqual(page.preferences.pins, ['accounts.teams'])
    session.signedIn = false
    session.signedIn = true
    assert.equal(page.guideTarget.teamId, '')
    assert.equal(page.guideTarget.publicModel, '')
    assert.equal(page.guideTeam, null)
    assert.deepEqual(page.preferences.pins, [])
  })
  assert.equal(storage.has(''), false)
})

test('no diagnostic, unknown or stale team can prove a tenant call, and checks only read allowed sources', async () => {
  const checks = { ...session, sitePreset: 'b2b', permissions: ['accounts'] }
  const api = { async getTeam() { return { ...team, diagnostic: true } } }
  const result = await readFirstSteps(api, checks, target, () => true)
  assert.equal(result.team.diagnostic, true)
  assert.deepEqual(tenantEvidence({ ...result, bills: { items: [bill] } }), {})
  api.getTeam = async () => ({ ...team, diagnostic: undefined })
  assert.equal((await readFirstSteps(api, checks, target, () => true)).incomplete, true)
  api.getTeam = async () => team
  await readFirstSteps(api, checks, target, () => false)
  api.getTeamKeyPage = assert.fail
  const entitled = await readFirstSteps(api, checks, target, () => true)
  assert.deepEqual(entitled.team, team)
  assert.equal(entitled.keys, undefined)
  assert.equal(stepsById('b2b', { ...entitled, keys: { total: 2 } }, checks.permissions).usage.ok, false)
  assert.equal(entitled.wallet, undefined)
  assert.equal(entitled.bills, undefined)
  assert.equal(entitled.quote, undefined)
})

test('retail links personal wallet credits and debits by original IDs across all history', async () => {
  const { demoFirstPaidUsage } = await import('../src/api/demoData.js')
  const paidAt = new Date(Date.now() - 30 * 86400000).toISOString()
  const user = { id: 'payer', personalTeamId: team.id }
  const order = { orderId: 'order-one', payerId: user.id, status: 'paid', teamId: team.id, amount: '1.00', currency: 'CNY', paidAt }
  const credit = { kind: 'recharge', currency: 'CNY', amount: '1', reference: order.orderId, createdAt: paidAt }
  const debit = { kind: 'sale', currency: 'CNY', amount: '-0.00000001', reference: bill.requestId, requestId: 'other', createdAt: acceptedAt }
  const detail = { team_id: team.id, user_id: user.id, public_model: target.publicModel, request_id: bill.requestId,
    accepted_at: acceptedAt, credential_kind: 'personal', sale_status: 'priced', sale_currency: 'CNY', sale_amount: bill.saleAmount,
    hold_state: 'settled', delivered_attempt_id: 'success', attempts: [{ attempt_id: 'success', endpoint_id: target.endpointId }],
    evidence: [{ event: 'request_outcome', delivery: 'delivered' }] }
  const wallet = { currency: 'CNY', entries: [] }
  const demo = { users: [user], teams: [{ ...team, wallet }], billingDetails: { [bill.requestId]: detail },
    rechargeOrders: [...Array.from({ length: 80 }, () => ({ status: 'paid' })), order] }
  const check = () => demoFirstPaidUsage(demo, target.publicModel)
  assert.equal(check().confirmed, false)
  wallet.entries = [credit, debit]
  order.creemTestMode = true
  assert.equal(check().confirmed, false)
  order.creemTestMode = false
  assert.equal(check().confirmed, false)
  debit.requestId = bill.requestId
  const data = { ...evidence(), firstPaid: check(), target: { ...target, teamId: '' } }
  const steps = stepsById('b2c', data)
  assert.ok(steps.payment.ok && steps.debit.ok)
  assert.deepEqual(steps.payment.link, ['billing', { tab: 'rechargeOrders', teamId: team.id, orderId: order.orderId }])
  assert.equal(steps.debit.link[1].requestId, bill.requestId)
  assert.equal(stepsById('b2c', data, ['accounts', 'catalog', 'audit']).debit.ok, false)
  assert.equal(stepsById('b2c', { ...data, firstPaid: { ...check(), publicModel: 'other' } }).debit.ok, false)
  debit.amount = '-0.000000010'
  assert.equal(check().confirmed, true)
  for (const [row, key, value] of [
    [order, 'creemTestMode', true], [order, 'manuallyCompleted', true], [order, 'payerId', 'other'],
    [credit, 'amount', '1.00000001'], [credit, 'kind', 'bonus'], [credit, 'createdAt', acceptedAt],
    [debit, 'teamId', 'other'], [debit, 'currency', 'USD'], [debit, 'amount', '-0.00000002'], [debit, 'amount', '0'],
    [detail, 'credential_kind', 'trial'], [detail, 'hold_state', 'held'], [detail, 'user_id', 'other'],
    [detail, 'adjustments', [{}]], [user, 'personalTeamId', null], [wallet, 'entries', [credit, debit, debit]],
  ]) {
    const original = row[key]
    row[key] = value
    assert.equal(check().confirmed, false, key)
    row[key] = original
  }
  assert.equal(tenantEvidence({ ...evidence(), bills: { items: [{ ...bill, teamId: 'other' }] } }).usage, undefined)
})

test('contract, team key and settlement evidence are independent, including pending upstream attempts', () => {
  const data = { ...evidence(), keys: { total: 1 }, wallet: { billingMode: 'PREPAID', available: '0.00000001' } }
  const business = () => {
    const { quote, funds, usage, settlement } = stepsById('b2b', data)
    return [quote.ok, funds.ok, usage.ok, settlement.ok]
  }
  assert.equal(stepsById('b2b', data).grants.ok, true)
  assert.equal(stepsById('b2b', data).usage.ok, true)
  assert.deepEqual(business(), [false, true, true, true])
  const exempt = { attempts: 1, statuses: ['not_billable'], amount: null, currency: '', pendingAttempts: 0, defaultZeroAttempts: 0 }
  data.bills.items = [{ ...bill, purchases: [purchase, exempt] }]
  assert.deepEqual(business(), [false, true, true, true])
  data.bills.items = [{ ...bill, purchases: [purchase, { ...exempt, statuses: ['priced'] }] }]
  assert.deepEqual(business(), [false, true, true, false])
  data.bills.items = [{ ...bill, purchases: [{ ...purchase, pendingAttempts: 1 }] }]
  data.wallet.available = '0'
  assert.deepEqual(business(), [false, false, true, false])
  data.team = { ...team, billingMode: 'POSTPAID' }
  data.wallet = { billingMode: 'POSTPAID', creditLimit: '100.00000001', creditUsed: '100' }
  assert.equal(stepsById('b2b', data).funds.ok, true)
  data.wallet.creditLimit = '100'
  assert.equal(stepsById('b2b', data).funds.ok, false)
  assert.equal(stepsById('internal', data, ['catalog']).usage.link, false)
  data.bills.items = [{ ...bill, purchases: [{ ...purchase, defaultZeroAttempts: 1 }] }]
  assert.deepEqual(business(), [false, false, true, false])
  data.bills.items = []
  assert.deepEqual(business(), [false, false, false, false])
})

const supplierGroup = { ...purchase, currency: 'USD', amount: '0.000000000000000001' }
const memberBill = { ...bill, purchases: [supplierGroup] }

function receiptDetails() {
  const measured = { requestId: 'req', publicModel: 'vendor/model', usageStatus: 'consistent', purchaseStatus: 'priced',
    purchaseQuote: { cardId: 'supplier' }, purchaseAmount: '0.000000000000000001', purchaseCurrency: 'USD' }
  return {
    requestId: 'req', teamId: 't', publicModel: 'vendor/model', acceptedAt, deliveredAttemptId: 'second',
    saleQuote: { cardId: 'customer' }, saleAmount: '0.00000001', saleCurrency: 'CNY', saleStatus: 'priced', holdState: 'settled',
    attempts: [
      { ...measured, attemptId: 'first', endpointId: 'other', purchaseAmount: '0', usageStatus: 'not_billable',
        purchaseQuote: { reason: 'rejected_before_execution' } },
      { ...measured, attemptId: 'second', endpointId: 'primary', cacheHit: 0, cacheMiss: 23, cacheWrite: -1, outputTokens: 4 },
    ],
    evidence: [{ event: 'request_outcome', requestId: 'req', attemptId: 'second', deliveredAttemptId: 'second',
      attemptCount: 2, delivery: 'delivered', privateField: '<private>' }],
  }
}

test('the guide follows the original request on failover and only credits the endpoint that delivered', async t => {
  const data = evidence()
  const alias = { ...target, endpointId: 'other' }
  const reads = []
  const details = receiptDetails()
  const api = {
    async catalogDetail(kind, id) {
      if (kind === 'endpoints') return { ...data.endpoint, id }
      if (kind === 'publications') return { ...data.publication, apiEndpoints: { 'openai-chat': ['other', 'primary'] } }
      return kind === 'models' ? data.model : data.provider
    },
    async getTeam() { return team },
    async getTeamWallet() { return {} },
    async getEndpointProbe() { return {} },
    async listBillingRequests(filters) {
      reads.push(filters)
      return { items: filters.endpointId === 'other' ? [] : [memberBill] }
    },
    async getBillingRequest(id) { reads.push(id); return details },
  }
  const operator = { permissions: ['accounts', 'finance', 'catalog'], sitePreset: 'b2b', timeZone: 'UTC' }
  const fallback = await readFirstSteps(api, operator, alias, () => true)
  assert.deepEqual(reads[1], { teamId: 't', publicModel: 'vendor/model', protocol: 'openai-chat', ...fallback.window, size: 1 })
  assert.equal(reads[2], 'req')
  const failed = stepsById('b2b', fallback)
  assert.equal(failed.usage.ok || failed.settlement.ok, false)
  assert.ok(failed.usage.evidence.includes('换站后由 primary 交付'))
  assert.deepEqual(failed.usage.link, ['billing', { teamId: 't', requestId: 'req', ...fallback.window }])
  assert.deepEqual(failed.usage.link, failed.settlement.link)
  assert.deepEqual(fallback.receipt.attempts.map(row => [row.id, row.delivered, row.state]),
    [['first', false, 'rejected'], ['second', true, 'priced']])
  assert.ok(!JSON.stringify(fallback.receipt).includes('<private>'))
  reads.length = 0
  const success = await readFirstSteps(api, operator, target, () => true)
  assert.equal(reads.length, 2)
  assert.equal(reads[0].endpointId, 'primary')
  assert.equal(reads[1], 'req')
  const delivered = stepsById('b2b', success)
  assert.ok(delivered.usage.ok && delivered.settlement.ok)
  assert.deepEqual(delivered.usage.link, delivered.settlement.link)
  details.attempts[0].endpointId = 'outside'
  const unrelated = await readFirstSteps(api, operator, alias, () => true)
  assert.ok(stepsById('b2b', unrelated).usage.evidence.includes('未验证所选线路'))
  reads.length = 0
  const stale = await readFirstSteps(api, operator, alias, () => reads.length < 2)
  assert.equal(stale.receipt, undefined)
  assert.equal(reads.length, 2)
  operator.permissions = ['accounts', 'catalog']
  assert.equal((await readFirstSteps(api, operator, target, () => true)).receipt, undefined)
  assert.equal(reads.length, 2)
  const denied = t.mock.method(api, 'getBillingRequest', async () => { throw new Error('unavailable') })
  operator.permissions.push('finance')
  const offline = await readFirstSteps(api, operator, target, () => true)
  assert.equal(denied.mock.callCount(), 1)
  assert.ok(offline.incomplete && offline.receipt.unavailable)
  assert.equal(stepsById('b2b', offline).settlement.ok, false)
})

test('a different or contradictory detail cannot certify a request or reveal another attempt', () => {
  const detail = receiptDetails()
  for (const change of [
    { requestId: 'wrong' }, { teamId: 'other' }, { publicModel: 'm' }, { protocol: 'openai-responses' },
    { credentialKind: 'playground' }, { deliveredAttemptId: 'first' }, { acceptedAt: '2000-01-01' },
    { saleAmount: '0.00000002' }, { saleCurrency: 'USD' }, { outcomeConflict: {} },
    { saleQuote: { teamId: 'other' } }, { saleQuote: { publicModel: 'other' } }, { saleQuote: { endpointId: 'other' } },
    { attempts: [{ ...detail.attempts[0], requestId: 'wrong' }, detail.attempts[1]] },
    { attempts: [detail.attempts[0], { ...detail.attempts[1], endpointId: 'wrong' }] },
    { attempts: [detail.attempts[1], detail.attempts[1]] },
  ]) {
    const receipt = guideReceipt(memberBill, { ...detail, ...change })
    assert.deepEqual(receipt.attempts, [])
    const steps = stepsById('b2b', { ...evidence(), receipt })
    assert.equal(steps.usage.ok || steps.settlement.ok, false)
  }
  const data = { ...evidence(), receipt: guideReceipt(memberBill, detail) }
  assert.equal(memberReceipt(data, ['audit', 'accounts']), data.receipt)
  for (const permissions of [['finance'], ['accounts', 'catalog'], ['accounts', 'finance'], ['audit']]) {
    assert.equal(memberReceipt(data, permissions), undefined)
  }
  assert.equal(memberReceipt(data, scopes, Date.parse(acceptedAt) + 7 * 86400000), undefined)
  assert.equal(memberReceipt({ ...data, provider: null }, scopes), undefined)
})

test('an uncertain delivery, a waived sale and delayed usage keep their original bill links without reporting zero', () => {
  const detail = receiptDetails()
  const failure = { ...memberBill, delivered: false, deliveredAttemptId: null, deliveredEndpointId: null,
    saleStatus: 'unknown_delivery', saleCurrency: '', saleAmount: '-1' }
  const pending = { ...detail, deliveredAttemptId: '', saleStatus: failure.saleStatus, saleQuote: {},
    holdState: 'review', evidence: [{ ...detail.evidence[0], delivery: 'unknown', deliveredAttemptId: null }] }
  const data = { ...evidence(), receipt: guideReceipt(failure, pending) }
  const unknown = stepsById('b2b', data)
  assert.ok(unknown.usage.evidence.includes('避免重复发送'))
  assert.equal(unknown.usage.ok || unknown.settlement.ok, false)
  assert.equal(unknown.usage.link[1].requestId, 'req')
  assert.equal(chargeText(failure.saleStatus, failure.saleAmount, ''), '交付态不明')
  const waived = { ...failure, saleStatus: 'not_billable' }
  data.receipt = guideReceipt(waived, { ...pending, saleStatus: waived.saleStatus, holdState: 'released',
    evidence: [{ ...pending.evidence[0], delivery: 'undelivered' }] })
  const confirmed = stepsById('b2c', data)
  assert.ok(confirmed.usage.evidence.includes('本次请求未交付'))
  assert.equal(confirmed.debit.ok, false)
  assert.equal(confirmed.debit.link[1].requestId, 'req')
  const awaiting = { ...memberBill, saleStatus: 'missing_usage', saleAmount: '-1' }
  const [first, second] = detail.attempts
  data.receipt = guideReceipt(awaiting, { ...detail, saleStatus: awaiting.saleStatus, saleQuote: {},
    attempts: [first, { ...second, usageStatus: 'unknown', purchaseStatus: 'missing_usage', purchaseAmount: '-1' }] })
  assert.equal(data.receipt.attempts[1].state, 'missing_usage')
  assert.equal(stepsById('b2b', data).usage.ok, false)
  assert.equal(stepsById('b2b', data).usage.link[1].requestId, 'req')
  data.receipt = guideReceipt(memberBill, detail)
  assert.equal(stepsById('b2b', data).usage.ok, true)
})

test('only proven costs settle once, including explicit zero and excluding missing cards, late receipts and open holds', () => {
  const detail = receiptDetails()
  const [first, last] = detail.attempts
  const state = change => guideReceipt(memberBill, { ...detail, ...change })
  const supplier = change => state({ attempts: [{ ...first, ...change }, last] })
  const withDefaultZero = { ...bill, purchases: [{ ...supplierGroup, defaultZeroAttempts: 1 }] }
  const refused = { ...first, purchaseQuote: { reason: 'rejected_before_execution', priceSource: 'DEFAULT_ZERO' } }
  assert.ok(guideReceipt(withDefaultZero, { ...detail, attempts: [refused, last] }).verifiedCosts)
  assert.ok(state({ saleQuote: { purchaseBasis: { cardId: 'cost-plus' } } }).verifiedCosts)
  assert.equal(supplier({ usageStatus: 'consistent', purchaseQuote: { cardId: 'free' } }).verifiedCosts, true)
  assert.equal(supplier({ usageStatus: 'consistent', purchaseQuote: { priceSource: 'DEFAULT_ZERO' } }).attempts[0].state, 'missing_card')
  for (const receipt of [
    supplier({ purchaseQuote: {} }), supplier({ purchaseStatus: 'missing_usage' }),
    supplier({ usageStatus: 'consistent', purchaseQuote: { priceSource: 'DEFAULT_ZERO' } }),
    supplier({ purchaseAmount: '-1' }), supplier({ usageStatus: 'conflicting_records' }),
    state({ evidence: [] }), state({ evidenceExpired: true }), state({ saleQuote: {} }),
    state({ evidence: [{ ...detail.evidence[0], attemptCount: 3 }] }), state({ holdState: 'review' }),
    state({ adjustments: [{ amount: '0.01' }] }),
    guideReceipt(bill, detail), guideReceipt(withDefaultZero, detail),
    guideReceipt({ ...bill, purchases: [{ ...supplierGroup, pendingAttempts: 1 }] }, detail),
  ]) assert.equal(stepsById('b2b', { ...evidence(), receipt }).settlement.ok, false)
  const entry = { kind: 'sale', request_id: 'req', currency: 'CNY', amount: '-0.00000001', create_time: acceptedAt }
  const data = { ...evidence(), entries: [entry], receipt: state({}) }
  // A debit alone has no matching personal order and cannot prove a paid customer.
  assert.equal(stepsById('b2c', data).debit.ok, false)
  assert.equal(stepsById('b2c', { ...data, entries: [entry, entry] }).debit.ok, false)
  assert.equal(stepsById('b2c', { ...data, entries: [{ ...entry, team_id: 'other' }] }).debit.ok, false)
  assert.equal(stepsById('b2c', { ...data, receipt: state({ holdState: 'held' }) }).debit.ok, false)
  assert.equal(chargeText('priced', '0', 'CNY'), '0 CNY')
  assert.equal(chargeText('priced', '-1', 'CNY'), '待核对')
  assert.ok(!chargeText('missing_card', '0', 'CNY').includes('0'))
  assert.ok(!chargeText('missing_usage', '0', 'CNY').includes('0'))
  assert.ok(!usageText(data.receipt.usage).includes('-1'))
})

test('failover matches the exact sum of all priced attempts separately in each currency', () => {
  const detail = receiptDetails()
  const [first, last] = detail.attempts
  Object.assign(first, { usageStatus: 'consistent', purchaseAmount: '0.000000000000000002', purchaseQuote: { cardId: 'A' } })
  const matches = (...purchases) => guideReceipt({ ...memberBill, purchases }, detail).verifiedCosts
  assert.equal(matches({ ...supplierGroup, amount: '0.000000000000000003' }), true)
  assert.equal(matches({ ...supplierGroup, amount: '0.000000000000000002' }), false)
  first.purchaseCurrency = 'CNY'
  const cny = { ...supplierGroup, attempts: 1, amount: first.purchaseAmount, currency: 'CNY' }
  const usd = { ...supplierGroup, attempts: 1, amount: last.purchaseAmount }
  assert.equal(matches(usd, cny), true)
  assert.equal(matches(usd, usd), false)
  assert.equal(matches({ ...usd, amount: cny.amount }, { ...cny, amount: usd.amount }), false)
})

test('initial setup and first change check the same character, byte, null and equality rules before sending', async t => {
  session.signedIn = false
  const calls = t.mock.method(globalThis, 'fetch', assert.fail)
  const { page } = await render('App')
  page.selectGateTab('bootstrap')
  const form = page.bootstrapForm
  Object.assign(form, { bootstrapToken: '<bootstrap>', password: '密'.repeat(24) })
  assert.equal(page.adminIssue, '')
  assert.equal('portalPassword' in form, false)
  form.password = 'b'.repeat(11)
  assert.ok(page.adminIssue.includes('12'))
  await page.submitBootstrap()
  form.password = 'b'.repeat(12) + '\0'
  assert.ok(page.adminIssue.includes('空字符'))
  language.setLocale('en')
  assert.ok(page.adminIssue.includes('null character'))
  form.password = '密'.repeat(24) + 'a'
  assert.ok(page.adminIssue.includes('72'))
  assert.ok(page.adminIssue.includes('UTF-8'))
  assert.equal(form.password, '密'.repeat(24) + 'a')
  await page.submitBootstrap()
  page.selectGateTab('login')
  assert.equal(form.bootstrapToken + form.password, '')
  page.loginForm.password = 'b'.repeat(12)
  page.changePwdForm.newPassword = page.loginForm.password
  assert.ok(page.newIssue.includes('initial password'))
  page.changePwdForm.newPassword = '密'.repeat(25)
  assert.ok(page.newIssue.includes('72'))
  page.changePwdForm.newPassword = 'c'.repeat(12)
  assert.ok(page.confirmationIssue)
  await page.submitChangePassword()
  assert.equal(calls.mock.callCount(), 0)
})

async function bootstrapPage() {
  session.signedIn = false
  const { page } = await render('App')
  page.selectGateTab('bootstrap')
  Object.assign(page.bootstrapForm, { bootstrapToken: '<bootstrap>', login: 'site-admin',
    password: '<operator-password>' })
  return page
}

test('a rejected write remains editable, while lost setup and interrupted sign-in return to the named account', async t => {
  const calls = []
  const sessionKeys = []
  t.mock.method(globalThis.sessionStorage, 'setItem', key => sessionKeys.push(key))
  const replies = [
    Response.json({ code: 401, data: null, message: 'Check bootstrap token' }),
    Response.json({ code: 409, data: null, message: 'Already initialized' }),
    new Response(null, { status: 504 }),
    response({ userId: 'op' }), null,
  ]
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push([url, init.method])
    if (url.endsWith('/bootstrap')) assert.deepEqual(JSON.parse(init.body), { login: 'site-admin', password: '<operator-password>' })
    const next = replies.shift()
    if (!next) throw new TypeError('interrupted')
    return next
  })
  const rejected = await bootstrapPage()
  await rejected.submitBootstrap()
  assert.equal(rejected.gateTab, 'bootstrap')
  assert.equal(rejected.authError, 'Check bootstrap token')
  for (const reason of ['existing', 'unknown', 'created']) {
    const page = await bootstrapPage()
    await page.submitBootstrap()
    assert.equal(page.gateTab, 'login')
    assert.equal(page.recovery, reason)
    assert.equal(page.loginForm.login, 'site-admin')
    const { password, bootstrapToken } = page.bootstrapForm
    assert.equal(password + bootstrapToken + page.loginForm.password, '')
    assert.ok(page.recoveryMessage.includes('登录'))
    language.setLocale('en')
    assert.ok(page.recoveryMessage.toLowerCase().includes('sign'))
    language.setLocale('zh-CN')
  }
  assert.deepEqual(calls, ['bootstrap', 'bootstrap', 'bootstrap', 'bootstrap', 'login'].map(action => [endpoint + '/auth/' + action, 'POST']))
  assert.deepEqual(sessionKeys, [])
})

test('forced first change is followed by a real session check, with a new-password recovery path if login fails', async t => {
  const calls = []
  let fail = true
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    const action = url.split('/').at(-1)
    calls.push(action)
    if (action === 'bootstrap') return response({ userId: 'op' })
    if (action === 'change-password') return response(null)
    if (action === 'session') return response({ userId: 'op', login: 'site-admin', permissions: ['operations'] })
    if (JSON.parse(init.body).password === '<operator-password>') return response({ passwordChangeRequired: true })
    if (fail) throw new TypeError('interrupted')
    return response({ sessionToken: '<session>' })
  })
  for (const interrupted of [true, false]) {
    fail = interrupted
    const page = await bootstrapPage()
    await Promise.all([page.submitBootstrap(), page.submitBootstrap()])
    assert.equal(page.forcePasswordChange, true)
    assert.equal(session.signedIn, false)
    assert.equal(page.bootstrapForm.bootstrapToken + page.bootstrapForm.password, '')
    page.changePwdForm.newPassword = page.changePwdForm.confirmPassword = '<new-password>'
    await page.submitChangePassword()
    assert.equal(page.loginForm.password + page.changePwdForm.newPassword + page.changePwdForm.confirmPassword, '')
    assert.equal(page.forcePasswordChange, false)
    assert.equal(page.recovery, interrupted ? 'changed' : '')
    assert.equal(session.signedIn, !interrupted)
  }
  const sequence = ['bootstrap', 'login', 'change-password', 'login']
  assert.deepEqual(calls, [...sequence, ...sequence, 'session'])
})

test('guide stores only target identifiers and a safe supplier-model pair per operator and tab', t => {
  const values = new Map()
  t.mock.method(globalThis.sessionStorage, 'getItem', key => values.get(key))
  t.mock.method(globalThis.sessionStorage, 'setItem', (key, value) => values.set(key, value))
  const key = navigationKey(location, session)
  saveGuideTarget(key, { ...target, managedApiKey: '<secret>', body: '<request>', password: '<password>', ok: true })
  assert.deepEqual(readGuideTarget(key), target)
  assert.deepEqual(JSON.parse([...values.values()][0]), target)
  const upstream = { providerId: 'custom', upstreamModel: 'vendor/example' }
  saveGuideTarget(key, { ...target, ...upstream, reply: 'test', costStatus: 'pending', ok: true, providerName: 'unsafe' })
  assert.deepEqual(readGuideTarget(key), { ...target, ...upstream })
  assert.deepEqual(JSON.parse([...values.values()][0]), { ...target, ...upstream })
  saveGuideTarget(key, { ...target, ...upstream, upstreamModel: 'https://example.invalid?token=value' })
  assert.deepEqual(readGuideTarget(key), target)
  assert.equal(storage.size, 0)
  for (const other of [
    navigationKey(location, { ...session, mode: 'demo' }),
    navigationKey(location, { ...session, userId: 'new' }),
    navigationKey({ ...location, pathname: '/other' }, session), '',
  ]) assert.equal(readGuideTarget(other).teamId, '')
  assert.equal(saveGuideTarget(key, { publicModel: 'sk-' + 'a'.repeat(43) }).publicModel, '')
  const changed = chooseTarget(target, 'modelId', { id: 'new' })
  assert.deepEqual(changed, { teamId: 't', modelId: 'new', publicModel: '', endpointId: '', protocol: '' })
  const alias = chooseTarget(changed, 'publicModel', { id: 'vendor/model', modelId: 'm', endpoints: [{ endpointId: 'primary' }] })
  assert.equal(alias.modelId, 'm')
  assert.equal(alias.endpointId, 'primary')
  assert.deepEqual(chooseTarget(alias, 'endpointId', evidence().endpoint), target)
})

test('target progress cannot be inferred from global counters, old grants, wrong endpoints, or diagnostic history', () => {
  const data = { ...evidence(), site: { published: 10, verified: 10 }, keys: { total: 42 } }
  assert.equal(stepsById('internal', data).probe.ok, false)
  assert.equal(stepsById('b2b', data).member.ok, true)
  assert.equal(stepsById('b2b', data).grants.ok, true)
  for (const change of [
    { teamId: 'other' }, { publicModel: 'm' }, { protocol: 'openai-responses' }, { deliveredEndpointId: 'other' },
    { delivered: false }, { deliveredAttemptId: '' }, { requestId: '' }, { credentialKind: 'diagnostic' },
    { credentialKind: '' }, { acceptedAt: data.window.to }, { acceptedAt: '2000-01-01T00:00:00Z' },
    { saleAmount: '-1' }, { saleStatus: 'awaiting_usage' },
  ]) {
    data.bills.items = [{ ...bill, ...change }]
    assert.equal(stepsById('b2b', data).usage.ok, false, JSON.stringify(change))
  }
  data.bills.items = [{ ...bill, saleAmount: '0', credentialKind: 'playground' }]
  assert.equal(stepsById('b2b', data).usage.ok, true)
  assert.equal(stepsById('b2b', data).settlement.ok, false)
  for (const change of [{ id: 'x' }, { expired: true }, { expiresAt: acceptedAt }, { diagnostic: true }, { diagnostic: undefined }]) {
    data.team = { ...team, ...change }
    const rows = stepsById('b2b', data)
    assert.equal(rows.grants.ok || rows.member.ok || rows.usage.ok, false)
  }
  data.team = { ...team, members: [{ id: 'a', status: 'disabled' }], effectiveModels: ['m'] }
  assert.equal(stepsById('b2b', data).grants.ok, false)
  assert.equal(stepsById('b2b', data).member.ok, false)
  data.target = { ...target, teamId: '' }
  assert.equal(stepsById('internal', data).publication.ok, true)
  assert.equal(stepsById('b2b', data).usage.ok, false)
  data.target = {}
  assert.ok(firstSteps('internal', data, scopes).every(row => !row.ok))
})

test('department evidence is scoped to the selected employee before pagination and allows genuine backup delivery', async () => {
  const department = { ...team, internalUse: true, billingMode: 'POSTPAID' }
  const usage = { ...bill, memberId: 'member', saleStatus: 'not_billable', saleAmount: '-1', deliveredEndpointId: 'backup' }
  const data = { ...evidence(), team: department, target: { ...target, memberId: 'member' }, bills: { items: [usage] } }
  assert.equal(stepsById('internal', data).usage.ok, true)
  assert.equal(stepsById('internal', { ...data, team: { ...department, members: [{ id: 'member', status: 'disabled' }] } }).usage.ok, false)
  assert.equal(stepsById('internal', { ...data, team: { ...department, effectiveModels: [] } }).usage.ok, false)
  assert.equal(stepsById('b2b', data).grants.ok, false)
  assert.equal(stepsById('b2b', { ...evidence(), team: { ...team, personal: true } }).grants.ok, false)
  assert.equal(stepsById('internal', evidence()).usage.ok, false)
  assert.equal(stepsById('internal', { ...data, target }).usage.ok, false)
  assert.equal(chooseTarget(data.target, 'teamId', { id: 'other' }).memberId, undefined)
  for (const change of [{ memberId: 'colleague' }, { memberId: undefined }, { delivered: false }, { saleStatus: 'priced' }]) {
    assert.equal(stepsById('internal', { ...data, bills: { items: [{ ...usage, ...change }] } }).usage.ok, false)
  }
  const calls = []
  const api = {
    catalogDetail: async name => ({ publications: data.publication, models: data.model, providers: data.provider, endpoints: data.endpoint })[name],
    getTeam: async () => department, getEndpointProbe: async () => null,
    listBillingRequests: async query => { calls.push(query); return { items: [usage] } },
    getBillingRequest: async () => null, getTeamWallet: assert.fail, pricingPreview: assert.fail,
  }
  const checked = await readFirstSteps(api, { sitePreset: 'internal', permissions: scopes, timeZone: 'UTC' }, data.target, () => true)
  assert.deepEqual(calls, [{ ...checked.window, teamId: team.id, memberId: 'member', publicModel: target.publicModel, protocol: target.protocol,
    status: 'not_billable', size: 50 }])
  assert.equal(stepsById('internal', checked).usage.ok, true)
})

test('open publication without a named customer never skips B2B terms or requires an optional probe', async () => {
  session.sitePreset = 'b2b'
  const data = evidence()
  data.target = { ...target, teamId: '' }
  data.team = null
  data.publication.openToAllTeams = true
  const { page } = await render('components/navigation/OperatorGuide', { target: data.target }, vm => { vm.data = data })
  assert.equal(page.journeySteps[1].done, true)
  assert.equal(page.journeySteps[2].active, true)
  assert.equal(page.journeySteps[2].done, false)
  assert.equal(page.journeySteps[3].active, false)
})

test('endpoint credentials, validation, publication order and current probe cases all refer to this route', () => {
  const data = evidence()
  const report = {
    requestId: 'probe', protocol: 'openai-chat', probedAt: acceptedAt, endpointId: 'primary', catalogRevision: 12,
    httpStatus: 200, cases: [{ field: 'base_liveness', status: 'pass' }, { field: 'tools', status: 'pass' }],
    estimate: { publicModel: 'vendor/model', protocol: 'openai-chat', endpointId: 'primary', providerId: 'p',
      providerModel: 'code', calls: 2, catalogRevision: '12' },
  }
  data.probe = { supported: true, data: report }
  const rows = () => stepsById('internal', data)
  assert.equal(rows().connection.ok && rows().publication.ok && rows().probe.ok, true)
  for (const change of [
    { ...report, endpointId: 'other' }, { ...report, protocol: 'openai-responses' }, { ...report, probedAt: '2000-01-01T00:00:00Z' },
    { ...report, estimate: { ...report.estimate, catalogRevision: '11' } },
    { ...report, estimate: { ...report.estimate, providerModel: 'previous' } },
    { ...report, estimate: { ...report.estimate, publicModel: 'm' } },
    { ...report, cases: [{ field: 'base_liveness', status: 'pass', localProfile: 'blocked' }] },
    { ...report, cases: [{ field: 'base_liveness', status: 'ignored' }] },
    { ...report, cases: [{ field: 'tools', status: 'pass' }] },
  ]) {
    data.probe.data = change
    assert.equal(rows().probe.ok, false)
  }
  data.probe.data = { ...report, cases: [report.cases[0], { field: 'tools', status: 'blocked' }] }
  assert.equal(rows().probe.ok, true)
  assert.ok(rows().probe.evidence.includes('部分能力'))
  data.provider.credentialMode = 'none'
  assert.equal(rows().connection.ok || rows().probe.ok, false)
  data.endpoint.credentialMode = 'managed'
  data.endpoint.credentialKeyVersion = 'v1'
  assert.equal(rows().connection.ok, true)
  data.provider.credentialMode = 'env'
  data.endpoint.credentialMode = 'env'
  assert.equal(rows().connection.ok, false)
  data.endpoint.credentialMode = 'inherit'
  for (const change of [{ enabled: false }, { approvedProtocols: [] }, { validationStatus: 'rechecking' }, { modelId: 'other' }]) {
    assert.equal(stepsById('internal', { ...data, endpoint: { ...data.endpoint, ...change } }).connection.ok, false)
  }
  for (const change of [{ active: false }, { modelId: 'other' }, { apiEndpoints: { 'openai-chat': ['other'] } }, { endpoints: [] }]) {
    const steps = stepsById('internal', { ...data, publication: { ...data.publication, ...change } })
    assert.equal(steps.publication.ok || steps.probe.ok || steps.usage.ok, false)
  }
})

test('a new-user quote cannot prove existing team pricing, and configured zero differs from unknown cost', () => {
  const data = evidence()
  const cost = { endpointId: 'primary', priceSource: 'CARD', purchaseCardId: 'buy', purchaseReady: true, saleReady: true,
    saleCardId: 'free', saleAmount: '0', currency: 'CNY', admissionIssues: [] }
  const route = { api: 'openai-chat', endpoints: [cost], reasons: [] }
  const model = { publicModel: 'vendor/model', apis: [route], authorized: true, ruleId: 'contract' }
  const quote = { teamId: 't', targetMode: 'team', at: data.window.to, models: [model] }
  data.defaultQuote = { ...quote, targetMode: 'new_personal_user', teamId: null, settlementCurrency: 'CNY' }
  data.productQuote = { ...quote, targetMode: 'personal_product', teamId: null, settlementCurrency: 'CNY' }
  const retail = () => stepsById('b2c', data)
  assert.deepEqual(Object.keys(retail()).slice(3, 8), ['product', 'registration', 'defaults', 'checkout', 'signup'])
  assert.equal(retail().product.ok, true)
  const hypotheticalOnly = stepsById('b2c', { ...data, defaultQuote: data.productQuote })
  assert.equal(hypotheticalOnly.registration.ok || hypotheticalOnly.defaults.ok, false)
  assert.equal(retail().registration.ok, true)
  assert.equal(retail().defaults.ok, true)
  route.endpoints = [cost, { ...cost, endpointId: 'backup', priceSource: 'DEFAULT_ZERO' }]
  assert.equal(retail().defaults.ok, false)
  route.endpoints = [cost]
  assert.equal(retail().quote.ok, false)
  data.quote = quote
  assert.equal(retail().quote.ok, true)
  assert.ok(stepsById('b2b', data).quote.evidence.includes('零价'))
  for (const change of [{ teamId: 'other' }, { at: acceptedAt }, { targetMode: 'new_personal_user' },
    { models: [{ ...model, publicModel: 'other' }] }, { models: [{ ...model, authorized: false }] }]) {
    data.quote = { ...quote, ...change }
    assert.equal(retail().quote.ok, false)
  }
  data.quote = quote
  for (const change of [{ endpointId: 'other' }, { priceSource: 'DEFAULT_ZERO' }, { purchaseCardId: '' },
    { saleCardId: '' }, { saleReady: false }, { admissionIssues: ['blocked'] }]) {
    route.endpoints = [{ ...cost, ...change }]
    assert.equal(retail().quote.ok, false)
  }
  route.endpoints = [cost]
  route.api = 'openai-responses'
  assert.equal(retail().quote.ok, false)
  assert.equal(retail().defaults.ok, false)
})

test('live checks filter before pagination, use read-only calls and stop an invalidated selection before dependent reads', async t => {
  const data = evidence()
  const requests = []
  const byPath = new Map([
    ['/catalog/models/m', data.model], ['/catalog/publications/vendor/model', data.publication],
    ['/catalog/endpoints/primary', data.endpoint], ['/catalog/providers/p', data.provider],
    ['/catalog/endpoints/primary/probe', {}], ['/accounts/teams/t', team],
    ['/billing/wallets/t', { billingMode: 'PREPAID', available: '1' }], ['/billing/requests', { items: [bill] }],
  ])
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    const { pathname, searchParams } = new URL(url, location.origin)
    const path = pathname.slice(endpoint.length)
    requests.push({ path, params: Object.fromEntries(searchParams), method: init.method })
    if (path === '/pricing/preview') return new Response(null, { status: 503 })
    return response(byPath.get(path))
  })
  const api = client.controlApi
  await readFirstSteps(api, session, target, () => false)
  assert.deepEqual(requests.map(r => r.path).sort(), [...byPath.keys()].slice(0, 3).concat('/accounts/teams/t').sort())
  requests.length = 0
  const checked = await readFirstSteps(api, session, target, () => true)
  assert.equal(checked.incomplete, true)
  assert.ok(requests.every(row => row.method === 'GET'))
  assert.deepEqual(requests.find(row => row.path === '/billing/requests').params, {
    teamId: 't', publicModel: 'vendor/model', endpointId: 'primary', protocol: 'openai-chat', status: 'priced',
    ...checked.window, page: '1', size: '50',
  })
  assert.deepEqual(requests.find(row => row.path === '/pricing/preview').params, {
    teamId: 't', publicModel: 'vendor/model', api: 'openai-chat', at: checked.window.to,
    inputTokens: '1000', cacheHitTokens: '0', outputTokens: '500',
  })
  assert.equal(stepsById('b2b', checked).quote.ok, false)
  assert.equal(stepsById('b2b', checked).usage.ok, true)
  await api.listBillingRequests({ credentialKind: 'playground' })
  assert.equal(requests.at(-1).params.credentialKind, 'playground')
})

test('a folded target has no visible selectors, and only catalog managers see the first provider action', async () => {
  const guide = 'components/navigation/OperatorGuide'
  const blank = readGuideTarget('')
  session.sitePreset = 'internal'
  for (const lang of ['zh-CN', 'en']) {
    language.setLocale(lang)
    session.permissions = ['catalog']
    const empty = await render(guide, { target: blank })
    assert.ok(empty.html.includes('data-guide="connect"'))
    assert.ok(empty.html.includes(lang === 'en' ? 'Connect your first upstream' : '快速接入第一个上游'))
    assert.ok(!empty.html.includes('picker-trigger'))
    const modalEmpty = await render(guide, { modal: true, target: blank })
    assert.equal(modalEmpty.page.expanded, true)
    assert.ok(modalEmpty.html.includes('class="modal-body"'))
    assert.ok(modalEmpty.html.includes('data-guide="journey"'))
    assert.ok(modalEmpty.html.includes('data-guide="connect"'))
    assert.ok(!modalEmpty.html.includes('data-guide="audit-toggle"'))
    assert.ok(!modalEmpty.html.includes('picker-trigger'))
    assert.ok(!modalEmpty.html.includes('data-guide="target"'))
    const modalSelected = await render(guide, { modal: true, target })
    assert.equal(modalSelected.page.expanded, true)
    assert.ok(modalSelected.html.includes('data-guide="journey"'))
    assert.ok(modalSelected.html.includes('data-guide="summary"'))
    assert.ok(!modalSelected.html.includes('data-guide="audit-toggle"'))
    assert.ok(!modalSelected.html.includes('picker-trigger'))
    const openAll = await render(guide, { modal: true, target: { ...target, teamId: '' } }, page => {
      const ev = evidence()
      const probedAt = new Date(Date.now() - 60_000).toISOString()
      page.data = {
        ...ev,
        target: { ...target, teamId: '' },
        publication: { ...ev.publication, openToAllTeams: true },
        probe: {
          supported: true,
          data: {
            probedAt,
            requestId: 'req-probe-1',
            endpointId: 'primary',
            protocol: 'openai-chat',
            catalogRevision: 9,
            httpStatus: 200,
            estimate: {
              catalogRevision: '9',
              endpointId: 'primary',
              publicModel: 'vendor/model',
              protocol: 'openai-chat',
              providerId: 'p',
              providerModel: 'code',
              calls: 1,
            },
            cases: [{ field: 'base_liveness', status: 'pass' }],
          },
        },
      }
    })
    assert.equal(openAll.page.journeySteps[1].done, true)
    assert.equal(openAll.page.journeySteps[2].done, false)
    assert.equal(openAll.page.journeySteps[2].active, true)
    assert.equal(openAll.page.journeySteps[3].active, false)
    assert.ok(openAll.html.includes(language.tr('授权部门并确认成员')))
    session.permissions = [...scopes]
    const selected = await render(guide, { target })
    assert.ok(selected.html.includes('data-guide="summary"'))
    assert.ok(selected.html.includes(lang === 'en' ? 'View progress' : '查看进度'))
    assert.ok(!selected.html.includes('picker-trigger'))
    for (const value of Object.values(target)) assert.ok(selected.html.includes(value))
    session.permissions = ['audit']
    assert.ok(!(await render(guide, { target: blank })).html.includes('data-guide="connect"'))
    session.permissions = ['finance']
    assert.ok(!(await render(guide, { target })).html.includes('vendor/model'))
    const provider = await render('views/CatalogView', { initialFilter: { tab: 'providers' } })
    assert.equal(provider.page.tab, 'providers')
  }
})

test('the expanded bilingual guide shows one exact customer amount, supplier attempts and a link only for authorized readers', async t => {
  const data = { ...evidence(), receipt: guideReceipt(memberBill, receiptDetails()) }
  const show = async () => render('components/navigation/OperatorGuide', { target }, page => {
    page.expanded = true
    page.data = data
  })
  t.mock.method(client.controlApi, 'catalogDetail', async () => null)
  t.mock.method(client.controlApi, 'getTeam', async () => null)
  for (const lang of ['zh-CN', 'en']) {
    language.setLocale(lang)
    const { html } = await show()
    assert.ok(html.includes('data-guide="receipt"'))
    assert.equal(html.split('0.00000001 CNY').length, 2)
    assert.ok(html.includes('0.000000000000000001 USD'))
    assert.ok(html.includes(language.tr('执行前被拒绝，不计费')))
    assert.ok(html.includes(language.tr('缓存命中 {0}', '0')))
    assert.ok(html.includes(language.tr('未命中输入 {0}', '23')))
    assert.ok(!html.includes('<private>'))
  }
  session.permissions = ['catalog', 'accounts']
  const { html } = await show()
  assert.ok(!html.includes('data-guide="receipt"') && !html.includes('0.00000001 CNY'))
})

test('demo evidence stays local and distinguishes an unsuccessful attempt from the endpoint that delivered', async t => {
  t.mock.method(globalThis, 'fetch', assert.fail)
  const demo = await import('../src/api/demoData.js')
  const http = createHttp(demo)
  await http.setAdminMode('demo')
  const { createCatalogApi } = await import('../src/api/catalog.js')
  const { createAccountsApi } = await import('../src/api/accounts.js')
  const { createBillingApi } = await import('../src/api/billing.js')
  const { createObservabilityApi } = await import('../src/api/observability.js')
  const api = { ...createCatalogApi(http, demo), ...createAccountsApi(http, demo),
    ...createBillingApi(http, demo), ...createObservabilityApi(http, demo) }
  const demoTarget = { modelId: 'deepseek-v4-pro', publicModel: 'deepseek-v4-pro', endpointId: 'ds-pro',
    protocol: 'openai-chat', teamId: http.adminSession.demo.teams[1].id }
  const check = async preset => {
    const data = await readFirstSteps(api, { ...http.adminSession, sitePreset: preset }, demoTarget, () => true)
    return stepsById(preset, data)
  }
  const retail = await check('b2c')
  assert.ok(retail.probe.ok && retail.usage.ok)
  assert.equal(retail.debit.ok || retail.payment.ok, false, 'Acme is a company team, even with a paid order and a billed request')
  assert.equal((await check('b2b')).settlement.ok, false)
  demoTarget.teamId = http.adminSession.demo.teams[0].id
  const restricted = (await check('b2b')).quote
  assert.equal(restricted.status, 'action')
  assert.ok(restricted.evidence.includes('默认业务池'))
  demoTarget.teamId = http.adminSession.demo.teams[1].id
  demoTarget.endpointId = 'bl-deepseek-v4-pro-0813'
  const unsuccessful = await check('b2c')
  assert.equal(unsuccessful.usage.ok || unsuccessful.debit.ok || unsuccessful.probe.ok, false)
  Object.assign(demoTarget, { protocol: 'openai-responses', endpointId: 'ds-pro', teamId: http.adminSession.demo.teams[2].id })
  const business = await check('b2b')
  assert.ok(business.usage.ok && business.settlement.ok && business.quote.ok)
  assert.equal(business.probe.ok, false)
})

test('the compact summary reuses only the current team caption and needs no first-paint API call', async t => {
  const calls = t.mock.method(globalThis, 'fetch', assert.fail)
  const guide = 'components/navigation/OperatorGuide'
  const named = await render(guide, { target, team })
  assert.ok(named.html.includes('title="团队 · Tenant · t"'))
  assert.ok(named.html.includes('aria-label="团队 · Tenant · t"'))
  assert.equal(named.page.summary.at(-1).caption, 'Tenant')
  const changed = await render(guide, { target: { ...target, teamId: 'new' }, team })
  assert.ok(!changed.html.includes('Tenant'))
  assert.equal(changed.page.summary.at(-1).caption, 'new')
  await render('App', {}, page => {
    page.selectGuideTarget(target)
    page.rememberGuideTeam(team)
    assert.deepEqual(page.guideTeam, { id: 't', name: 'Tenant' })
    page.selectGuideTarget({ ...target, teamId: 'new' })
    page.rememberGuideTeam(team)
    assert.equal(page.guideTeam, null)
    page.rememberGuideTeam({ ...team, id: 'new' })
    session.permissions = ['catalog']
    assert.equal(page.guideTeam, null)
  })
  const hidden = await render(guide, { target, team })
  assert.ok(!hidden.html.includes('Tenant'))
  assert.equal(hidden.page.visibleTarget.teamId, undefined)
  assert.equal(calls.mock.callCount(), 0)
})

test('after a new check, a delayed team response cannot restore the previous caption or status', async t => {
  session.permissions = ['accounts']
  const events = []
  const { page } = await render('components/navigation/OperatorGuide', { target, onTeam: row => events.push(row) })
  let resolveFirst
  const delayed = new Promise(resolve => { resolveFirst = resolve })
  const getTeam = t.mock.method(client.controlApi, 'getTeam', async () => ({ ...team, name: 'Current' }))
  getTeam.mock.mockImplementationOnce(() => delayed)
  page.expanded = true
  const first = page.check()
  await Promise.resolve()
  await page.check()
  resolveFirst({ ...team, name: 'Previous', expired: true })
  await first
  assert.deepEqual(events, [{ id: 't', name: 'Current' }])
  assert.equal(page.data.team.expired, false)
  assert.equal(page.loading, false)
})

test('an open guide expires team access and the last week of evidence without polling', () => {
  const now = Date.now()
  const week = 7 * 86400000
  const data = evidence()
  data.team = { ...team, expiresAt: new Date(now + 2500).toISOString() }
  data.bills.items = [{ ...bill, acceptedAt: new Date(now - week + 1500).toISOString() }]
  data.probe = { data: { probedAt: new Date(now - week + 500).toISOString() } }
  assert.equal(nextGuideExpiry(data, now), now + 500)
  assert.equal(nextGuideExpiry(data, now + 500), now + 1500)
  assert.ok(tenantEvidence(data, now + 1499).usage)
  assert.equal(tenantEvidence(data, now + 1500).usage, undefined)
  assert.equal(nextGuideExpiry(data, now + 1500), now + 2500)
  assert.equal(nextGuideExpiry(data, now + 2500), Infinity)
})

test('the site chooser and help links switch language without changing the choice or adding private query fields', async () => {
  const { page } = await render('components/navigation/SitePresetChooser')
  page.selected = 'b2b'
  language.setLocale('en')
  assert.equal(page.options[1].label, 'Business customers (B2B)')
  assert.equal(page.selected, 'b2b')
  assert.ok(operatorGuide('en', 'b2b').endsWith('deployment.md#operator-b2b'))
  assert.ok(operatorGuide('zh-CN', 'b2c').endsWith('deployment.zh-CN.md#operator-b2c'))
  assert.ok(operatorGuide('en', 'full').endsWith('#operator-guide'))
  assert.ok(!operatorGuide('en', 'arbitrary&teamId=private').includes('private'))
})

test('each quick connection step opens its localized handbook section without including target data', async () => {
  for (const [lang, guide, label] of [['zh-CN', 'deployment.zh-CN.md', '使用手册'], ['en', 'deployment.md', 'User guide']]) {
    language.setLocale(lang)
    for (const [step, topic] of [[null, 'quick-upstream'], [target, 'publish-and-deliver']]) {
      const { html } = await render('components/catalog/QuickConnectDialog', { initialTarget: target }, page => {
        page.delivery = step
      })
      assert.ok(html.includes(`href="https://github.com/zooway-dev/zooway/blob/main/docs/${guide}#${topic}"`))
      assert.ok(html.includes(`aria-label="${label}"`))
      assert.ok(html.includes('rel="noopener noreferrer"'))
    }
  }
})

test('settings uses paginated account lookup only when allowed and preserves manual historical IDs', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    assert.equal(init.method, 'GET')
    calls.push(new URL(url, location.origin))
    return response({ items: [{ id: 'last-user', login: 'last', displayName: 'Last', email: 'hidden' }], total: 1001 })
  })
  session.permissions = ['audit']
  const { page } = await render('views/PlatformSettingsView', { initialFilter: { tab: 'audit' } })
  assert.equal(page.tab, 'audit')
  assert.equal(page.portalUsers, undefined)
  page.changeTargetType('user')
  assert.equal(page.targetPage, undefined)
  page.changeTargetType('endpoint')
  assert.equal(typeof page.targetPage, 'function')
  page.auditFilter.targetId = 'retired-endpoint'
  await page.loadAudit()
  assert.equal(calls[0].searchParams.get('targetId'), 'retired-endpoint')
  session.permissions.push('accounts')
  assert.deepEqual((await page.portalUsers({ page: 21, size: 50, q: 'last' })).items, [{ id: 'last-user', name: 'last · Last' }])
  assert.equal(calls.at(-1).searchParams.get('page'), '21')
  page.changeTargetType('api_key')
  assert.equal(page.auditFilter.targetId, '')
  page.changeAuditTeam('team-a')
  assert.equal(typeof page.targetPage, 'function')
  page.auditFilter.targetId = 'revoked'
  page.changeAuditTeam('team-b')
  assert.equal(page.auditFilter.targetId, '')
  assert.equal((await render('views/PlatformSettingsView', { initialFilter: { tab: 'navigation' } })).page.tab, 'navigation')
})

test('audit ignores a late prior search and does not append a cursor to a different scope', async t => {
  const { page } = await render('views/PlatformSettingsView', { initialFilter: { tab: 'audit' } })
  let finish
  const pending = new Promise(done => { finish = done })
  let calls = 0
  t.mock.method(client.controlApi, 'listOperatorAudit', async filters => {
    ++calls
    if (filters.teamId === 'prior') return pending
    return [{ id: 2 }]
  })
  page.changeAuditTeam('prior')
  const previous = page.loadAudit()
  page.changeAuditTeam('current')
  await page.loadAudit()
  finish(Array.from({ length: 50 }, (_, index) => ({ id: 51 + index })))
  await previous
  assert.equal(page.auditHasMore, false)
  assert.deepEqual(page.auditRows, [{ id: 2 }])
  await page.loadAudit(false)
  assert.equal(calls, 2)
})
