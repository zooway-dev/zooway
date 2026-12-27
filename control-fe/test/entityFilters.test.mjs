import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs, reactive } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'

let vite, specs, session

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  specs = await vite.ssrLoadModule('/src/components/catalog/entityFieldSpecs.js')
  session = (await vite.ssrLoadModule('/src/api/client.js')).adminSession
})

after(async () => vite?.close())

async function render(file, props) {
  const comp = (await vite.ssrLoadModule('/src/' + file + '.vue')).default
  let bindings
  const app = createSSRApp({
    ...comp,
    setup(input, ctx) {
      const setupResult = comp.setup(input, ctx)
      bindings = proxyRefs(setupResult)
      return setupResult
    },
  }, props)
  const html = await renderToString(app)
  return { bindings, html }
}

test('entityFieldSpecs computes deterministic bounded widths from planned length plus chrome', () => {
  assert.equal(specs.FIELD_BOX_CHROME_PX, 52)
  assert.deepEqual(specs.DEFAULT_ENTITY_FILTERS, ['team', 'user', 'key', 'model', 'endpoint', 'business'])
  for (const [kind, spec] of Object.entries(specs.ENTITY_FIELD_SPECS)) {
    const expected = specs.computeEntityFieldWidth(spec.plannedChars, spec.charPx)
    assert.equal(spec.widthPx, expected, kind)
    assert.equal(specs.entityFieldWidth(kind), expected, kind)
    assert.ok(spec.widthPx >= 152 && spec.widthPx <= 200, `${kind} width out of bounds: ${spec.widthPx}`)
    assert.ok(spec.label && spec.placeholder, `${kind} missing label/placeholder`)
  }
  assert.equal(specs.entityFieldWidth('unknown'), null)
})

test('resolveEntityFilterKinds supports default combo, subset ordering, hiding by kind or fieldKey, and deduplication', () => {
  assert.deepEqual(specs.resolveEntityFilterKinds(), ['team', 'user', 'key', 'model', 'endpoint', 'business'])
  assert.deepEqual(specs.resolveEntityFilterKinds(undefined, ['user', 'business']), ['team', 'key', 'model', 'endpoint'])
  assert.deepEqual(specs.resolveEntityFilterKinds(undefined, ['userId', 'endpointId', 'keyId']), ['team', 'model', 'business'])
  assert.deepEqual(specs.resolveEntityFilterKinds(['request', 'team', 'team', 'invalid', 'key'], ['key']), ['request', 'team'])
})

test('HistoryFilter applies formula --hf-w and default labels from kind, and omits width when block is set', async () => {
  const { html } = await render('components/catalog/HistoryFilter', { kind: 'endpoint', modelValue: '' })
  assert.ok(html.includes('data-entity-kind="endpoint"'))
  assert.ok(html.includes(`--hf-w:${specs.entityFieldWidth('endpoint')}px`) || html.includes(`--hf-w: ${specs.entityFieldWidth('endpoint')}px`))
  assert.ok(html.includes('aria-label="接入点"'))

  const blocked = await render('components/catalog/HistoryFilter', { kind: 'team', block: true, modelValue: '' })
  assert.ok(!blocked.html.includes('--hf-w'))
})

test('EntityFilterGroup hides selected fields, cascades dependent values, and enforces RBAC on auto-loaded lookups', async () => {
  session.permissions = ['audit']
  const model = reactive({ teamId: 't-1', userId: 'u-1', keyId: 'k-1', publicModel: 'm-1', endpointId: 'ep-1', businessId: 'b-1' })
  const events = []
  const { bindings, html } = await render('components/reports/EntityFilterGroup', {
    model,
    hide: ['user', 'endpoint'],
    idPrefix: 'demo',
    onChange: payload => events.push(payload),
  })
  assert.deepEqual(bindings.entries.map(e => e.kind), ['team', 'key', 'model', 'business'])
  // Element Plus sets the input ID on mount. SSR exposes the label target and the bound ID.
  assert.ok(html.includes('for="demo-teamId"'))
  assert.equal(bindings.entries.find(entry => entry.kind === 'team').inputId, 'demo-teamId')
  assert.ok(html.includes('for="demo-keyId"'))
  assert.equal(bindings.entries.find(entry => entry.kind === 'key').inputId, 'demo-keyId')
  assert.ok(!html.includes('demo-userId'))
  assert.ok(!html.includes('demo-endpointId'))
  // Audit can request a limited team label. Key and business pool directories remain restricted.
  const byKind = Object.fromEntries(bindings.entries.map(e => [e.kind, e]))
  assert.equal(typeof byKind.team.loadPage, 'function')
  assert.equal(byKind.key.loadPage, undefined)
  assert.equal(typeof byKind.model.loadPage, 'function')
  assert.equal(byKind.business.loadPage, undefined)

  // Cascading team change clears dependent user/key/business fields while keeping model/endpoint.
  bindings.onUpdate(byKind.team, 't-2')
  assert.equal(model.teamId, 't-2')
  assert.equal(model.userId, '')
  assert.equal(model.keyId, '')
  assert.equal(model.businessId, '')
  assert.equal(model.publicModel, 'm-1')
  assert.deepEqual(events, [{ kind: 'team', fieldKey: 'teamId', value: 't-2', previous: 't-1' }])

  // With accounts permission, key lookup activates only when userId is empty and teamId is set.
  session.permissions = ['accounts', 'catalog']
  const full = reactive({ teamId: 't-2', userId: '', authKey: '', publicModel: '' })
  const scoped = await render('components/reports/EntityFilterGroup', {
    model: full,
    fields: ['team', 'user', 'key'],
    fieldKeys: { key: 'authKey' },
    cascade: false,
  })
  const scopedByKind = Object.fromEntries(scoped.bindings.entries.map(e => [e.kind, e]))
  assert.equal(typeof scopedByKind.team.loadPage, 'function')
  assert.equal(typeof scopedByKind.user.loadPage, 'function')
  assert.equal(typeof scopedByKind.key.loadPage, 'function')
  full.userId = 'u-9'
  assert.equal(scoped.bindings.entries.find(e => e.kind === 'key').loadPage, undefined)

  // autoLoad=false disables all default remote lookups (used by demo mode).
  const offline = await render('components/reports/EntityFilterGroup', { model: full, autoLoad: false })
  assert.ok(offline.bindings.entries.every(e => e.loadPage === undefined))
})
