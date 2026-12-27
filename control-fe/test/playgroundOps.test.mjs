import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'

let vite, view
before(async () => {
  globalThis.localStorage = { getItem: () => 'live', setItem() {} }
  globalThis.sessionStorage = { getItem: () => 'fixture-session' }
  // Load the real component without a listener, browser, or onMounted catalog requests.
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)),
    configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  })
  view = (await vite.ssrLoadModule('/src/views/PlaygroundOpsView.vue')).default
})
after(async () => vite?.close())

const saved = {
  stripFields: ['stream_options'],
  rewriteRules: ['role: developer -> system', 'response_format', 'max_completion_tokens -> max_tokens'],
  hideUnrequestedUsageFrame: true,
}
const route = '/admin/v1/api/diagnostics/playground/invoke'

async function playground(t) {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init = {}) => {
    calls.push({ url, method: init.method, body: init.body && JSON.parse(init.body) })
    return Response.json({ code: 200, data: { ok: false, httpStatus: 400, bodyText: 'fixture' }, message: '' })
  })
  let page
  await renderToString(createSSRApp({
    ...view,
    setup(props, ctx) {
      const bindings = view.setup(props, ctx)
      page = proxyRefs(bindings)
      return bindings
    },
  }))
  Object.assign(page.form.quirkyFields, { role_developer: true, json_schema: true, max_completion_tokens: true })
  return { page, calls }
}

test('diagnostics send original fields with and without an explicit output limit', async t => {
  const { page, calls } = await playground(t)
  page.probeReport = { appliedCompat: saved, cases: [] }
  for (const limit of ['', '64']) {
    page.form.maxTokens = limit
    page.form.applyCompatTransform = false
    await page.runSmokeTest()
    page.form.applyCompatTransform = true
    await page.runSmokeTest()
    assert.equal(calls.length, 2)
    const [raw, compat] = calls.splice(0)
    assert.equal(raw.url, route)
    assert.equal(raw.method, 'POST')
    assert.equal(raw.body.applyCompatTransform, false)
    assert.deepEqual(compat, { ...raw, body: { ...raw.body, applyCompatTransform: true } })
    assert.deepEqual(raw.body.features, ['stream_options.include_usage', 'response_format.json_schema', 'max_completion_tokens', 'role: developer'])
    if (!limit) {
      assert.ok(!Object.hasOwn(raw.body, 'body'))
      continue
    }
    const body = compat.body.body
    assert.deepEqual(body.messages.map(m => m.role), ['developer', 'user'])
    assert.deepEqual(body.stream_options, { include_usage: true })
    assert.equal(body.max_completion_tokens, 64)
    assert.ok(!Object.hasOwn(body, 'max_tokens'))
    assert.deepEqual(body.response_format, {
      type: 'json_schema',
      json_schema: { name: 'smoke_check', schema: { type: 'object', properties: { ok: { type: 'boolean' } }, required: ['ok'] } },
    })
  }
})

test('retry uses the saved rules once without persisting or clearing probe suggestions', async t => {
  const { page, calls } = await playground(t)
  page.form.maxTokens = '64'
  const old = { status: 'fail', suggestion: { type: 'strip', field: 'reasoning_effort' } }
  for (const report of [{ appliedCompat: saved, cases: [old] }, { appliedCompat: saved, cases: [] }, null]) {
    page.probeReport = report
    await page.runSmokeTest()
    assert.equal(page.canRetry, true)
    const original = calls.shift()
    assert.equal(original.body.applyCompatTransform, false)
    await Promise.all([page.retryWithSavedRules(), page.retryWithSavedRules()])
    assert.deepEqual(calls.splice(0), [
      { url: route, method: 'POST', body: { ...original.body, applyCompatTransform: true } },
    ])
    assert.equal(page.canRetry, false)
    assert.equal(page.form.applyCompatTransform, false)
  }
})
