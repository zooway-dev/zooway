import assert from 'node:assert/strict'
import { beforeEach, test } from 'node:test'
import { effectScope, nextTick, reactive } from 'vue'
import { createHttp } from '../src/api/http.js'
import { effectiveNavigation, navigationKey, navigationSnapshot, siteNavigationKey } from '../src/utils/navigation.js'
import { navigationPatch, useNavigation } from '../src/utils/useNavigation.js'
import { enabledPackages } from '../src/utils/workspace.js'

const location = { origin: 'https://fixture.invalid', pathname: '/admin/' }
const endpoint = '/admin/v1/api'
const mine = endpoint + '/me/navigation-preferences'
const site = endpoint + '/settings/site/navigation'
const defaults = { revision: 's1', pins: ['pricing.cards'], hidden: ['pricing.models'], folds: { pricing: true } }

function storage() {
  const values = new Map()
  return { getItem: key => values.get(key) ?? null, setItem: (key, value) => values.set(key, value), removeItem: key => values.delete(key) }
}

beforeEach(() => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  localStorage.setItem('llm_control_mode', 'live')
})

function session(userId = 'pricing-operator', preferences = { revision: 'p1' }) {
  return { mode: 'live', signedIn: true, userId, permissions: ['pricing'],
    navigationDefaults: structuredClone(defaults), navigationPreferences: preferences }
}

function mount(t, actor, api) {
  const scope = effectScope()
  t.after(() => scope.stop())
  return scope.run(() => useNavigation(actor, api, location, () => {}))
}

function page(data, code = 200) {
  return Response.json({ code, data, message: code === 200 ? '' : 'conflict' })
}

test('personal omission inherits, empty arrays clear and resetFields restores without changing local UI state', async t => {
  const actor = reactive(session())
  const key = navigationKey(location, actor)
  const localSite = siteNavigationKey(location, actor)
  localStorage.setItem(localSite, JSON.stringify({ pins: ['accounts.users'] }))
  localStorage.setItem(key, JSON.stringify({ collapsed: true, seen: ['guide'], pins: ['pricing.sync'] }))
  const calls = []
  const ui = mount(t, actor, { async requestNavigation(scope, body) {
    calls.push({ scope, ...body })
    return body.resetFields ? { revision: 'p3' } : { ...body, revision: 'p2' }
  } })
  const layout = () => effectiveNavigation(ui.preferences.value, ui.siteNavDefaults.value)
  assert.deepEqual(layout(), { pins: defaults.pins, hidden: defaults.hidden, folds: defaults.folds })
  assert.deepEqual(ui.legacy.value.pins, ['pricing.sync'])
  assert.deepEqual(calls, [])
  Object.assign(ui.preferences.value, { customPins: true, customHidden: true, folds: { pricing: false } })
  await ui.saveNavigation('personal')
  assert.deepEqual(calls[0], { scope: 'personal', revision: 'p1', pins: [], hidden: [], folds: { pricing: false } })
  assert.deepEqual(layout(), { pins: [], hidden: [], folds: { pricing: false } })
  Object.assign(ui.preferences.value, { customPins: false, customHidden: false, customFolds: false, folds: {} })
  await ui.saveNavigation('personal')
  assert.deepEqual(calls[1], { scope: 'personal', revision: 'p2', resetFields: ['pins', 'hidden', 'folds'] })
  assert.deepEqual(layout(), { pins: defaults.pins, hidden: defaults.hidden, folds: defaults.folds })
  assert.equal(ui.preferences.value.collapsed, true)
  assert.deepEqual(ui.preferences.value.seen, ['guide'])
  await nextTick()
  assert.deepEqual(JSON.parse(localStorage.getItem(key)).pins, ['pricing.sync'])
  assert.deepEqual(JSON.parse(localStorage.getItem(localSite)).pins, ['accounts.users'])
})

test('editing pins after another device saved an empty folds map only resets folds on explicit request', async t => {
  const actor = reactive(session('pricing-operator', { revision: 'p1', folds: {} }))
  const requests = []
  const ui = mount(t, actor, { async requestNavigation(scope, body) {
    requests.push(body)
    return body.resetFields ? { revision: 'p3', pins: [] } : { revision: 'p2', pins: [], folds: {} }
  } })
  ui.preferences.value.customPins = true
  await ui.saveNavigation('personal')
  assert.deepEqual(requests, [{ revision: 'p1', pins: [] }])
  assert.equal(ui.preferences.value.customFolds, true)
  ui.preferences.value.customFolds = false
  await ui.saveNavigation('personal')
  assert.deepEqual(requests[1], { revision: 'p2', resetFields: ['folds'] })
  assert.equal(ui.preferences.value.customFolds, false)
})

test('dual credentials keep both page grants but only the displayed operator can save preferences', async t => {
  const http = createHttp(null)
  const one = { ...session('one', { revision: 'a', pins: ['catalog.models'] }), catalog: true, permissions: ['catalog', 'operations'] }
  const two = { ...session('two', { revision: 'b', hidden: [] }), accounts: true, permissions: ['accounts'] }
  const calls = []
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    const auth = options.headers.Authorization
    if (path === endpoint + '/auth/session') return page(auth === 'Bearer first' ? one : two)
    calls.push([path, options.method, auth])
    return page({ revision: 'b2', pins: ['accounts.teams'] })
  })
  await http.setAdminTokens('first', 'second')
  await http.refreshAdminSession()
  assert.equal(http.adminSession.userId, 'two')
  assert.equal(http.hasPerm('catalog'), true)
  assert.deepEqual(http.adminSession.navigationPreferences, two.navigationPreferences)
  assert.equal(http.adminSession.navigationSiteEditable, false)
  assert.equal(http.canEditSiteNavigation(), false)
  await assert.rejects(http.saveSitePreset('solo'))
  await assert.rejects(http.requestNavigation('site', { revision: 's1', pins: [] }))
  await http.requestNavigation('personal', { revision: 'b', pins: ['accounts.teams'] })
  assert.deepEqual(calls, [[mine, 'PUT', 'Bearer second']])
  assert.deepEqual(http.adminSession.navigationPreferences.pins, ['accounts.teams'])
  Object.assign(one, { catalog: false, permissions: ['audit'] })
  Object.assign(two, { catalog: true, permissions: ['accounts', 'catalog'] })
  await http.refreshAdminSession()
  assert.equal(http.hasPerm('catalog'), false)
  assert.equal(http.hasPerm('accounts'), true)
  assert.equal(http.hasPerm('audit'), false)
  http.clearAdminSession()
  assert.equal(http.adminSession.navigationPreferences, null)
  await assert.rejects(http.requestNavigation('personal'))
})

test('a conflict keeps the draft, reloads the latest version and retries only user edits after explicit review', async t => {
  const http = createHttp(null)
  const actor = session()
  const newer = { revision: 'p2', hidden: ['pricing.sync'], folds: { customers: true } }
  const requests = []
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    if (path === endpoint + '/auth/session') return page(actor)
    assert.equal(path, mine)
    const body = options.body && JSON.parse(options.body)
    requests.push(body || 'GET')
    if (!body) return page(newer)
    if (body.revision === 'p1') return page(null, 409)
    return page({ ...newer, ...body, revision: 'p3' })
  })
  await http.setAdminTokens('', 'operator')
  const ui = mount(t, http.adminSession, http)
  ui.preferences.value.folds.pricing = false
  await ui.saveNavigation('personal')
  assert.deepEqual(requests, [{ revision: 'p1', folds: { pricing: false } }, 'GET'])
  assert.deepEqual(ui.navSync.value.personal.latest, newer)
  assert.deepEqual(ui.preferences.value.folds, { pricing: false })
  actor.navigationPreferences = newer
  await http.refreshAdminSession()
  assert.deepEqual(ui.preferences.value.folds, { pricing: false })
  assert.equal(requests.length, 2)
  await ui.saveNavigation('personal', true)
  assert.deepEqual(requests[2], { revision: 'p2', folds: { customers: true, pricing: false } })
  assert.deepEqual(ui.preferences.value.hidden, ['pricing.sync'])
  assert.deepEqual(ui.preferences.value.folds, { customers: true, pricing: false })
  assert.equal(ui.navSync.value.personal.error, '')
})

test('rapid clicks serialize with the returned revision and a previous identity cannot update the next profile', async t => {
  const actor = reactive(session())
  let release
  const calls = []
  const ui = mount(t, actor, { requestNavigation(scope, body) {
    calls.push(body)
    if (calls.length === 2) return Promise.resolve({ revision: 'p3', pins: [], hidden: [] })
    return new Promise(resolve => { release = resolve })
  } })
  ui.preferences.value.customPins = true
  const first = ui.saveNavigation('personal')
  ui.preferences.value.customHidden = true
  await ui.saveNavigation('personal')
  assert.equal(calls.length, 1)
  release({ revision: 'p2', pins: [] })
  await first
  assert.deepEqual(calls, [{ revision: 'p1', pins: [] }, { revision: 'p2', hidden: [] }])
  ui.preferences.value.folds.monitor = true
  const late = ui.saveNavigation('personal')
  actor.signedIn = false
  Object.assign(actor, session('another', { revision: 'other', pins: ['pricing.models'] }))
  release({ revision: 'p4', pins: ['accounts.teams'] })
  await late
  assert.deepEqual(ui.preferences.value.pins, ['pricing.models'])
  assert.deepEqual(ui.preferences.value.folds, {})
})

test('a stale session read cannot undo a site save and a missing projection never becomes an empty write', async t => {
  const http = createHttp(null)
  let release
  let reads = 0
  const actor = { ...session('operator'), permissions: ['operations'] }
  t.mock.method(globalThis, 'fetch', async (path, options) => {
    if (path === endpoint + '/auth/session') {
      if (++reads === 1) return page(actor)
      if (reads === 2) return new Promise(resolve => { release = resolve })
      return page({ ...actor, navigationDefaults: { revision: 's3', pins: [] } })
    }
    assert.equal(path, site)
    assert.equal(options.method, 'PUT')
    return page({ ...defaults, revision: 's2', pins: [] })
  })
  await http.setAdminTokens('', 'ops')
  const read = http.refreshAdminSession()
  await http.requestNavigation('site', { revision: 's1', pins: [] })
  release(page(actor))
  await read
  await http.refreshAdminSession()
  assert.equal(http.adminSession.navigationDefaults.revision, 's2')
  assert.deepEqual(http.adminSession.navigationDefaults.pins, [])
  assert.equal(navigationSnapshot({ revision: 's1', pins: [] }, 'site'), null)
  assert.equal(navigationSnapshot({ revision: 's1', folds: { pricing: 'false' } }, 'personal'), null)
  const incomplete = reactive({ ...actor, navigationDefaults: null })
  const ui = mount(t, incomplete, { requestNavigation() { assert.fail('invalid projection must remain read-only') } })
  ui.preferences.value.customPins = true
  await ui.saveNavigation('personal')
  assert.equal(ui.navSync.value.personal.confirmed, null)
  assert.deepEqual(navigationPatch(defaults, { ...defaults, folds: {} }), { revision: 's1', folds: {} })
})

test('each extension inherits separately, can be disabled explicitly, and survives a different edit on another device', () => {
  const site = { ...defaults, packages: { routing: true, growth: true } }
  const before = { revision: 'p1', packages: { routing: false } }
  const now = { revision: 'p2', packages: { security: true, routing: true } }
  const draft = { packages: { routing: false, growth: false } }
  assert.deepEqual(enabledPackages('internal', site, before),
    { routing: false, growth: true, contracts: false, security: false, operations: false })
  assert.deepEqual(navigationPatch(before, draft, now),
    { revision: 'p2', packages: { routing: true, security: true, growth: false } })
  assert.deepEqual(navigationPatch(before, {}), { revision: 'p1', resetFields: ['packages'] })
  assert.equal(enabledPackages('solo', site, {}).routing, true)
  for (const packages of [{ unknown: true }, { growth: 0 }, ['operations'], null]) {
    assert.equal(navigationSnapshot({ ...site, packages }, 'site'), null)
    assert.equal(navigationSnapshot({ ...before, packages }, 'personal'), null)
  }
})

test('demo defaults and personal overrides stay local without using an authenticated API', async t => {
  const actor = reactive({ ...session(), mode: 'demo' })
  const ui = mount(t, actor, { requestNavigation() { assert.fail('demo must not call the server') } })
  ui.siteNavDefaults.value.pins = ['pricing.teams']
  ui.preferences.value.customPins = true
  await ui.saveNavigation('site')
  await ui.saveNavigation('personal')
  await nextTick()
  assert.deepEqual(JSON.parse(localStorage.getItem(siteNavigationKey(location, actor))).pins, ['pricing.teams'])
  assert.equal(JSON.parse(localStorage.getItem(navigationKey(location, actor))).customPins, true)
  assert.deepEqual(effectiveNavigation(ui.preferences.value, ui.siteNavDefaults.value).pins, [])
})
