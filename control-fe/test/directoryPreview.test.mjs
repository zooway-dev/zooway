import assert from 'node:assert/strict'
import { before, after, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { createSSRApp } from './ssrApp.mjs'

let vite, client, view

before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'session', removeItem() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()],
    resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  client = await vite.ssrLoadModule('/src/api/client.js')
  client.adminSession.mode = 'live'
  client.adminSession.permissions = ['security']
  view = (await vite.ssrLoadModule('/src/views/IdentityDirectoryView.vue')).default
})
after(async () => vite?.close())

async function page() {
  let state
  await renderToString(createSSRApp({
    ...view,
    setup(props, ctx) {
      const bindings = view.setup(props, ctx)
      state = proxyRefs(bindings)
      return bindings
    },
  }))
  state.editor = { open: true, querySelector: () => null }
  return state
}

const proof = { runId: 'preview', configVersion: 4, diffDigest: 'proof' }
const sourceId = 'hr'
const preview = { ...proof, sourceId, mode: 'dry_run', status: 'succeeded',
  details: { changes: [{ kind: 'grant', subject: 'worker', action: 'leave', department: 'north', review: true }] } }

test('manual sync only previews first and never upgrades an ordinary review to a forced departure', async t => {
  const state = await page()
  const calls = []
  t.mock.method(client.controlApi, 'listDirectoryRuns', async () => [])
  t.mock.method(client.controlApi, 'triggerDirectoryRun', async (id, body) => {
    assert.equal(id, sourceId)
    calls.push(body)
    return body.dryRun ? preview : { runId: 'confirmed', sourceId, mode: 'manual' }
  })
  await state.triggerSync({ id: sourceId, kind: 'scim' })
  await state.triggerSync({ id: sourceId, enabled: false })
  assert.equal(calls.length, 0)
  await state.triggerSync({ id: sourceId }, false)
  await state.submitPreview()
  assert.deepEqual(calls, [{ dryRun: true }])
  state.confirmChecked = true
  await state.submitPreview()
  assert.deepEqual(calls[1], { dryRun: false, expectedPreview: proof })
  assert.equal(state.canApply, false)
  assert.equal(state.confirmChecked, false)
})

test('old previews require refreshing and a changed or consumed proof cannot be retried silently', async t => {
  const state = await page()
  state.runDetail = { ...preview, details: {} }
  assert.equal(state.canApply, false)
  assert.equal(state.needsPreviewBeforeConfirm, true)
  t.mock.method(client.controlApi, 'listDirectoryRuns', async () => [])
  const send = t.mock.method(client.controlApi, 'triggerDirectoryRun', async (_, body) => {
    if (body.dryRun) return { ...preview, status: 'tripped_guardrail' }
    throw new Error('Preview differs')
  })
  await state.runPreviewFromDetail()
  state.confirmChecked = true
  await state.submitPreview()
  assert.deepEqual(send.mock.calls[1].arguments[1], { dryRun: false, forceConfirm: proof })
  assert.equal(state.confirmChecked, false)
  assert.equal(state.issue, 'Preview differs')
  await state.submitPreview()
  assert.equal(send.mock.callCount(), 2)
  state.runDetail = { ...preview, details: { ...preview.details, confirmedBy: 'used' } }
  assert.equal(state.canApply, false)
})
