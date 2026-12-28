import test from 'node:test'
import assert from 'node:assert/strict'
import { createCatalogApi } from '../src/api/catalog.js'
import { effectiveRewriteCount, rewriteDraft, rewritePatch, ruleDraft } from '../src/components/outbound/rewrite.js'
import { setLocale } from '../src/i18n/index.js'

const chat = 'openai-chat'
const responses = 'openai-responses'
const messages = 'anthropic-messages'
const gemini = 'google-gemini'
const original = { op: 'set', path: 'metadata.trace', template: 'req_${attempt_id}' }
const provider = {
  id: 'upstream',
  rewrite: {
    body: { [chat]: [original], [messages]: [{ op: 'set', path: 'temperature', value: 0.7 }] },
    responseHeaders: [{ name: 'X-Upstream-Request-Id', from: 'X-Request-Id' }],
  },
}
const endpoint = { id: 'lane', providerId: provider.id, protocols: [chat, gemini], protocolConversions: { [messages]: chat } }
const group = (draft, key) => draft.groups.find(item => item.key === key)
function custom(key, ...rules) {
  const draft = rewriteDraft({ id: 'provider' })
  const selected = group(draft, key)
  selected.rows = rules.map(rule => ruleDraft(key, rule))
  return draft
}

test('endpoint drafts bind to native wire groups and distinguish omitted, empty and replacement arrays', () => {
  assert.equal(rewriteDraft({ ...endpoint, protocols: ['openai-batch'] }, provider), null)
  const draft = rewriteDraft(endpoint, provider)
  assert.deepEqual(draft.groups.map(g => g.key), [chat, gemini, 'requestHeaders', 'responseHeaders'])
  assert.deepEqual(rewritePatch(draft), {})
  assert.equal(effectiveRewriteCount(endpoint, provider), 2)
  assert.equal(effectiveRewriteCount(provider), 3)
  const inherited = group(draft, chat)
  assert.deepEqual(inherited.inherited, [original])
  inherited.mode = 'custom'
  inherited.rows[0].template = 'client_${request_id}'
  group(draft, 'responseHeaders').mode = 'off'
  const saved = rewritePatch(draft)
  assert.deepEqual(saved, { rewrite: { body: { [chat]: [{ ...original, template: 'client_${request_id}' }] }, responseHeaders: [] } })
  assert.equal(effectiveRewriteCount({ ...endpoint, ...saved }, provider), 1)
  assert.equal(original.template, 'req_${attempt_id}')
  const reopened = rewriteDraft({ ...endpoint, ...saved }, provider)
  assert.equal(group(reopened, 'responseHeaders').mode, 'off')
  group(reopened, chat).mode = group(reopened, 'responseHeaders').mode = 'inherit'
  assert.deepEqual(rewritePatch(reopened), { rewrite: {} })
  group(reopened, gemini).mode = 'custom'
  assert.equal(rewritePatch(reopened).issue.key, gemini)
})

test('lossless values, scalar types and generated numbers survive both language modes', () => {
  const rules = [
    { op: 'default', path: 'temperature', value: 0 },
    { op: 'set', path: 'store', value: false },
    { op: 'set', path: 'metadata.tag', value: '' },
    { op: 'set', path: 'metadata.raw', value: '0.200000000000000001' },
    { op: 'set', path: 'metadata.sent', generator: 'unix-millis' },
    { op: 'set', path: 'metadata.text', template: '${unix_millis}' },
    { op: 'set', path: 'client_metadata.model', generator: 'public-model' },
    { op: 'set', path: 'enable_thinking', value: false },
    { op: 'delete', path: 'parallel_tool_calls' },
    { op: 'capOutput', path: 'max_completion_tokens', value: 4096 },
  ]
  const draft = custom(chat, ...rules)
  for (const locale of ['zh-CN', 'en']) {
    setLocale(locale)
    assert.deepEqual(rewritePatch(draft), { rewrite: { body: { [chat]: rules } } })
    const row = group(draft, chat).rows[0]
    for (const input of ['9007199254740993', '0.200000000000000001', '', 'NaN', '0xFF']) {
      row.number = input
      const issue = rewritePatch(draft).issue
      assert.equal(issue?.index, 0, input)
      assert.ok(issue.error.includes(locale === 'en' ? 'exactly' : '精确'))
    }
    row.number = '0.00'
  }
})

test('all four protocol caps, protected objects, duplicate fields and boolean guards', () => {
  for (const [key, path] of [[chat, 'max_tokens'], [messages, 'max_tokens'], [responses, 'max_output_tokens'], [gemini, 'generationConfig.maxOutputTokens']]) {
    const cap = { op: 'capOutput', path, value: 128 }
    assert.deepEqual(rewritePatch(custom(key, cap)), { rewrite: { body: { [key]: [cap] } } })
    assert.ok(rewritePatch(custom(key, cap, cap)).issue)
    assert.ok(rewritePatch(custom(key, { ...cap, value: 0 })).issue)
    for (const field of [path, 'messages', 'input', 'contents', 'stream_options', 'model.id', 'serviceTier', 'thinking.budget_tokens',
      'tools', 'response_format', 'generationConfig', 'generationConfig.candidateCount', 'metadata.*', 'invalid.a.b.c.d', '__proto__.item']) {
      assert.ok(rewritePatch(custom(key, { op: 'delete', path: field })).issue, field)
    }
  }
  assert.ok(rewritePatch(custom(chat, original, { op: 'delete', path: 'metadata' })).issue)
  assert.ok(rewritePatch(custom(chat, { op: 'set', path: 'metadata.__proto__', value: 'x' })).issue)
  assert.ok(rewritePatch(custom(chat, { op: 'set', path: 'metadata.vendor.model', value: 'x' })).issue)
  assert.ok(rewritePatch(custom(responses, { op: 'set', path: 'store', value: true })).issue)
  assert.ok(rewritePatch(custom(chat, { op: 'set', path: 'enable_thinking', value: 'true' })).issue)
  assert.ok(rewritePatch(custom(chat, { op: 'set', path: 'temperature', value: '0.7' })).issue)
  assert.ok(rewritePatch(custom(chat, { op: 'set', path: 'top_k', value: 0.7 })).issue)
  assert.ok(rewritePatch(custom(chat, { op: 'set', path: 'metadata.user_id', generator: 'unix-millis' })).issue)
  assert.equal(rewritePatch(custom(chat, { op: 'set', path: 'metadata.user_id', template: '${unix_millis}' })).issue, undefined)
  assert.equal(rewritePatch(custom(gemini, { op: 'set', path: 'generationConfig.topP', value: 0.71 })).issue, undefined)
})

test('header source, destination, protected prefixes and template controls are checked before saving', () => {
  const reply = { name: 'X-Upstream-Request-Id', from: 'X-Request-Id' }
  const trace = { name: 'X-Partner-Trace', from: 'X-Client-Trace' }
  assert.deepEqual(rewritePatch(custom('responseHeaders', reply)), { rewrite: { responseHeaders: [reply] } })
  assert.deepEqual(rewritePatch(custom('requestHeaders', trace)), { rewrite: { requestHeaders: [trace] } })
  assert.ok(rewritePatch(custom('requestHeaders', reply)).issue)
  assert.ok(rewritePatch(custom('requestHeaders', trace), new Set(['x-client-trace'])).issue)
  assert.ok(rewritePatch(custom('requestHeaders', trace, { ...trace, name: 'x-partner-trace' })).issue)
  for (const key of ['requestHeaders', 'responseHeaders']) {
    for (const name of ['X-Gateway-Anything', 'authorization', 'Set-Cookie', 'Connection', 'Content-Length', 'X-Internal-Tenant', 'X-Business-Id', 'X-RateLimit-*']) {
      assert.ok(rewritePatch(custom(key, { name, value: 'x' })).issue, name)
      assert.ok(rewritePatch(custom(key, { name: 'X-Lane', from: name })).issue, name)
    }
    for (const template of ['${unknown}', '${${request_id}}', '${request_id', 'no variable', '${random_hex:65}', '${request_id}'.repeat(17)]) {
      assert.ok(rewritePatch(custom(key, { name: 'X-Trace', template })).issue, template)
    }
    assert.ok(rewritePatch(custom(key, { name: 'X-Trace', value: 'a\r\nb' })).issue)
    assert.equal(rewritePatch(custom(key, { name: 'X-Trace', template: 'id_${request_id}_${random_hex:16}' })).issue, undefined)
  }
  assert.ok(rewritePatch(custom('responseHeaders', { name: 'X-Trace', template: 'id_${attempt_id}' })).issue)
})

test('switching a header from forwarding to writing preserves both drafts and sends only the active one', () => {
  for (const key of ['requestHeaders', 'responseHeaders']) {
    const name = 'X-Partner-Trace'
    const draft = custom(key, { name, from: 'X-Source' })
    const [row] = group(draft, key).rows
    assert.equal(row.op, 'from')
    row.op = 'set'
    row.kind = 'template'
    row.template = 'req_${request_id}_${unix_seconds}'
    const written = { rewrite: { [key]: [{ name, template: row.template }] } }
    assert.deepEqual(rewritePatch(draft), written)
    row.op = 'from'
    assert.deepEqual(rewritePatch(draft), { rewrite: { [key]: [{ name, from: 'X-Source' }] } })
    row.from = ''
    assert.deepEqual(rewritePatch(draft), { rewrite: { [key]: [{ name }] } })
    row.op = 'set'
    assert.deepEqual(rewritePatch(draft), written)
  }
})

test('prefix forwarding preserves names and rejects protected, overlapping and renamed sources', () => {
  const prefix = { name: 'x-stainless-*' }
  const agent = { name: 'User-Agent' }
  const exact = { name: 'X-App' }
  for (const key of ['requestHeaders', 'responseHeaders']) {
    const rules = [prefix, exact, { name: 'x-other-*', from: 'X-Other-*' }, { name: 'x-ratelimit-*' }]
    assert.deepEqual(rewritePatch(custom(key, ...rules)), { rewrite: { [key]: rules } })
    assert.ok(rewritePatch(custom(key, prefix), new Set(['x-stainless-secret'])).issue)
    for (const name of ['*', 'x-*', 'X-t*', 'a-*-*', 'X-Gateway-*', 'x-internal-app-*', 'x-goog-*', 'x-api-*',
      'X-Forwarded-Proxy-*', 'authorization', 'X-API-Token', 'X-HTTP-Method-Override', 'Strict-Transport-Security',
      'x-Partner-secret-*', 'X-Partner-Api-Key-*', 'X-Partner-Token-*', 'x-Partner-Session-*', 'X-Partner-Secret']) {
      assert.ok(rewritePatch(custom(key, { name })).issue, name)
    }
    for (const rule of [{ ...prefix, from: 'x-other-*' }, { ...prefix, value: 'new' }, { ...exact, from: prefix.name },
      { ...agent, value: 'new' }, { ...exact, from: agent.name }, { ...agent, from: exact.name }]) {
      assert.ok(rewritePatch(custom(key, rule)).issue)
    }
    for (const collision of [{ name: 'X-Stainless-Foo' }, { name: 'x-stainless-sdk-*' }, { ...exact, from: 'X-Stainless-OS' }]) {
      assert.ok(rewritePatch(custom(key, prefix, collision)).issue)
      assert.ok(rewritePatch(custom(key, collision, prefix)).issue)
    }
  }
  assert.deepEqual(rewritePatch(custom('requestHeaders', agent)), { rewrite: { requestHeaders: [agent] } })
  assert.ok(rewritePatch(custom('responseHeaders', agent)).issue)
  assert.ok(rewritePatch(custom('requestHeaders', agent), new Set(['user-agent'])).issue)
  assert.ok(rewritePatch(custom('requestHeaders', { name: 'X-Trace', from: 'X-Partner-Secret' })).issue)
  assert.equal(rewritePatch(custom('responseHeaders', { name: 'X-RateLimit-Remaining-Tokens' })).issue, undefined)
  const limit = Array.from({ length: 32 }, (_, i) => ({ name: 'X-Trace-' + i }))
  assert.equal(rewritePatch(custom('requestHeaders', ...limit)).issue, undefined)
  assert.ok(rewritePatch(custom('requestHeaders', ...limit, exact)).issue)
})

test('outbound API uses the loaded revision and preserves older settings across partial writes', async () => {
  const calls = []
  const adminSession = { mode: 'live', demo: { catalogRevision: 8, endpoints: [{ ...endpoint, upstreamHeaders: { 'X-Site': 'abc' } }] } }
  const api = createCatalogApi({ adminSession, liveRequest: async (...args) => calls.push(args) })
  const patch = { rewrite: { body: { [chat]: [original] } } }
  await api.saveOutboundTarget('endpoints', endpoint.id, patch, 8)
  assert.deepEqual(calls, [['/outbound/endpoints/lane?expectedRevision=8', { scope: 'catalog', method: 'PUT', body: patch }]])
  adminSession.mode = 'demo'
  await api.saveOutboundTarget('endpoints', endpoint.id, patch, 8)
  await assert.rejects(api.saveOutboundTarget('endpoints', endpoint.id, { rewrite: {} }, 8), { status: 409 })
  await api.saveOutboundTarget('endpoints', endpoint.id, { proxy: { type: 'inherit' }, rewrite: null }, 9)
  assert.deepEqual(await api.catalogDetail('endpoints', endpoint.id),
    { ...endpoint, ...patch, upstreamHeaders: { 'X-Site': 'abc' }, catalogRevision: 10, proxy: null })
  await api.saveOutboundTarget('endpoints', endpoint.id, { rewrite: {} }, 10)
  assert.deepEqual((await api.catalogDetail('endpoints', endpoint.id)).rewrite, {})
})
