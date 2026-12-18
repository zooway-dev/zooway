import assert from 'node:assert/strict'
import test from 'node:test'
import {
  createSseStreamParser,
  parseNonStreamPreview,
  parseOptionalMaxTokens,
  readModelPreview,
} from '../src/api/modelPreview.js'

const form = { publicModel: 'public', stream: false, systemPrompt: 'system', userPrompt: 'hello' }
const cases = [
  ['openai-chat', '/gateway/v1/chat/completions', { messages: [{ role: 'system', content: 'system' }, { role: 'user', content: 'hello' }], max_tokens: 512 }],
  ['openai-responses', '/gateway/v1/responses', { input: [{ role: 'user', content: 'hello' }], instructions: 'system', max_output_tokens: 512 }],
  ['anthropic-messages', '/gateway/v1/messages', { messages: [{ role: 'user', content: 'hello' }], system: 'system', max_tokens: 512 }],
]

for (const [protocol, path, expected] of cases) {
  test(protocol + ' sends the model key and renders the received status, request ID and body', async t => {
    const raw = '{"error":{"message":"model unavailable"}}'
    t.mock.method(globalThis, 'fetch', async (url, options) => {
      assert.equal(url, path)
      assert.deepEqual(JSON.parse(options.body), { model: 'public', stream: false, ...expected })
      assert.equal(options.headers.Authorization, 'Bearer fixture-key')
      assert.equal(options.headers['anthropic-version'], protocol === 'anthropic-messages' ? '2023-06-01' : undefined)
      assert.equal(options.credentials, 'omit')
      assert.equal(options.redirect, 'error')
      return new Response(raw, { status: 503, headers: { 'X-Request-Id': 'fixture-id' } })
    })
    let display = ''
    const truncated = await readModelPreview({ ...form, protocol }, 'fixture-key', new AbortController().signal,
      (status, id) => assert.deepEqual([status, id], [503, 'fixture-id']), text => { display += text })
    assert.equal(display, raw)
    assert.equal(truncated, false)
  })
}

test('Gemini selects the action in the URL and sends native content and generationConfig', async t => {
  t.mock.method(globalThis, 'fetch', async (url, opts) => {
    assert.equal(url, '/gateway/v1beta/models/public:streamGenerateContent?alt=sse')
    assert.deepEqual(JSON.parse(opts.body), {
      contents: [{ role: 'user', parts: [{ text: 'hello' }] }], generationConfig: { maxOutputTokens: 512 },
      systemInstruction: { parts: [{ text: 'system' }] },
    })
    assert.equal(opts.headers.Authorization, 'Bearer fixture-key')
    return new Response('data: {}\n\n')
  })
  await readModelPreview({ ...form, protocol: 'google-gemini', stream: true }, 'fixture-key',
    new AbortController().signal, () => {}, () => {})
})

test('SSE preview decodes split UTF-8, caps visible bytes and drains the stream', async t => {
  const prefix = 'data: {"delta":"甲"}\n\n'
  const bytes = new TextEncoder().encode(prefix + 'x'.repeat(65536) + '\n\ndata: [DONE]\n\n')
  const parts = [bytes.slice(0, 17), bytes.slice(17, 20), bytes.slice(20, 40000), bytes.slice(40000, 66000), bytes.slice(66000)]
  let finished = false
  t.mock.method(globalThis, 'fetch', async (_, options) => {
    assert.equal(options.headers.Accept, 'text/event-stream')
    return new Response(new ReadableStream({
      pull(controller) {
        if (parts.length) controller.enqueue(parts.shift())
        else { finished = true; controller.close() }
      },
    }))
  })
  let display = ''
  const truncated = await readModelPreview({ ...form, protocol: 'openai-chat', stream: true }, 'fixture-key',
    new AbortController().signal, () => {}, text => { display += text })
  assert.equal(finished, true)
  assert.equal(truncated, true)
  assert.equal(display, new TextDecoder().decode(bytes.subarray(0, 65536)))
})

test('parseOptionalMaxTokens and readModelPreview omit max_tokens when blank and include when set', async t => {
  assert.equal(parseOptionalMaxTokens(''), null)
  assert.equal(parseOptionalMaxTokens('   '), null)
  assert.equal(parseOptionalMaxTokens('0'), null)
  assert.equal(parseOptionalMaxTokens('-8'), null)
  assert.equal(parseOptionalMaxTokens('12.5'), null)
  assert.equal(parseOptionalMaxTokens('32px'), null)
  assert.equal(parseOptionalMaxTokens('64'), 64)
  assert.equal(parseOptionalMaxTokens(128), 128)

  const sentBodies = []
  t.mock.method(globalThis, 'fetch', async (_url, opts) => {
    sentBodies.push(JSON.parse(opts.body))
    return new Response('{"choices":[{"message":{"content":"ok"}}]}')
  })

  // Blank maxTokens omits max_tokens / max_output_tokens / generationConfig across all 4 protocols
  await readModelPreview({ ...form, protocol: 'openai-chat', maxTokens: '' }, 'k', new AbortController().signal, () => {}, () => {})
  await readModelPreview({ ...form, protocol: 'openai-responses', maxTokens: '' }, 'k', new AbortController().signal, () => {}, () => {})
  await readModelPreview({ ...form, protocol: 'anthropic-messages', maxTokens: '' }, 'k', new AbortController().signal, () => {}, () => {})
  await readModelPreview({ ...form, protocol: 'google-gemini', maxTokens: '' }, 'k', new AbortController().signal, () => {}, () => {})

  assert.equal('max_tokens' in sentBodies[0], false)
  assert.equal('max_output_tokens' in sentBodies[1], false)
  assert.equal('max_tokens' in sentBodies[2], false)
  assert.equal('generationConfig' in sentBodies[3], false)

  // Explicit positive maxTokens sends exact numeric cap for each protocol
  await readModelPreview({ ...form, protocol: 'openai-chat', maxTokens: '64' }, 'k', new AbortController().signal, () => {}, () => {})
  await readModelPreview({ ...form, protocol: 'openai-responses', maxTokens: '96' }, 'k', new AbortController().signal, () => {}, () => {})
  await readModelPreview({ ...form, protocol: 'anthropic-messages', maxTokens: '128' }, 'k', new AbortController().signal, () => {}, () => {})
  await readModelPreview({ ...form, protocol: 'google-gemini', maxTokens: '48' }, 'k', new AbortController().signal, () => {}, () => {})

  assert.equal(sentBodies[4].max_tokens, 64)
  assert.equal(sentBodies[5].max_output_tokens, 96)
  assert.equal(sentBodies[6].max_tokens, 128)
  assert.deepEqual(sentBodies[7].generationConfig, { maxOutputTokens: 48 })
})

test('createSseStreamParser incrementally parses OpenAI Chat across split chunks and fires TTFT only on first non-empty delta', () => {
  const parser = createSseStreamParser('openai-chat')
  // 1) Initial role-only frame has no output delta -> must NOT count as first output delta
  const frames1 = parser.push('data: {"choices":[{"delta":{"role":"assistant"}}]}\r\n\r\n')
  assert.equal(frames1.length, 1)
  assert.equal(frames1.some(f => f.text || f.reasoning), false)

  // 2) Split chunk mid-JSON with reasoning_content then content -> first output triggers once frame completes
  const partA = 'data: {"choices":[{"delta":{"reasoning_content":"先算"'
  const partB = '}}]}\n\ndata: {"choices":[{"delta":{"content":"你好，"}}]}\n\n'
  const frames2a = parser.push(partA)
  assert.equal(frames2a.length, 0)
  const frames2b = parser.push(partB)
  assert.equal(frames2b.length, 2)
  assert.equal(frames2b.some(f => f.text || f.reasoning), true)
  assert.equal(parser.snapshot().reasoning, '先算')
  assert.equal(parser.snapshot().content, '你好，')

  // 3) Final content + usage + [DONE]
  parser.push(
    'data: {"choices":[{"delta":{"content":"世界"}}]}\n\n' +
    'data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":5,"prompt_tokens_details":{"cached_tokens":4}}}\n\n' +
    'data: [DONE]\n\n',
  )
  parser.finish()
  const snap = parser.snapshot()
  assert.equal(snap.content, '你好，世界')
  assert.equal(snap.reasoning, '先算')
  assert.deepEqual(snap.usage, { promptTokens: 12, completionTokens: 5, cachedTokens: 4 })
  assert.equal(snap.done, true)
  assert.equal(snap.frameCount, 6)
})

test('createSseStreamParser supports OpenAI Responses, Anthropic Messages, and Gemini SSE streams', () => {
  // OpenAI Responses
  const respParser = createSseStreamParser('openai-responses')
  respParser.push(
    'event: response.output_text.delta\ndata: {"type":"response.output_text.delta","delta":"Hello "}\n\n' +
    'event: response.output_text.delta\ndata: {"type":"response.output_text.delta","delta":"Responses"}\n\n' +
    'event: response.completed\ndata: {"type":"response.completed","response":{"usage":{"input_tokens":20,"output_tokens":7}}}\n\n',
  )
  respParser.finish()
  const respState = respParser.snapshot()
  assert.equal(respState.content, 'Hello Responses')
  assert.deepEqual(respState.usage, { promptTokens: 20, completionTokens: 7, cachedTokens: 0 })

  // Anthropic Messages (merges input_tokens & cache_read_input_tokens from message_start with output_tokens from message_delta)
  const anthParser = createSseStreamParser('anthropic-messages')
  anthParser.push(
    'event: message_start\ndata: {"type":"message_start","message":{"usage":{"input_tokens":30,"cache_read_input_tokens":10}}}\n\n' +
    'event: content_block_delta\ndata: {"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"step1"}}\n\n' +
    'event: content_block_delta\ndata: {"type":"content_block_delta","delta":{"type":"text_delta","text":"Answer"}}\n\n' +
    'event: message_delta\ndata: {"type":"message_delta","usage":{"output_tokens":9}}\n\n' +
    'event: message_stop\ndata: {"type":"message_stop"}\n\n',
  )
  anthParser.finish()
  const anthState = anthParser.snapshot()
  assert.equal(anthState.reasoning, 'step1')
  assert.equal(anthState.content, 'Answer')
  assert.deepEqual(anthState.usage, { promptTokens: 30, completionTokens: 9, cachedTokens: 10 })

  // Google Gemini
  const gemParser = createSseStreamParser('google-gemini')
  gemParser.push(
    'data: {"candidates":[{"content":{"parts":[{"text":"Hi "}]}}]}\n\n' +
    'data: {"candidates":[{"content":{"parts":[{"text":"Gemini"}]}}],"usageMetadata":{"promptTokenCount":15,"candidatesTokenCount":4,"cachedContentTokenCount":2}}\n\n',
  )
  gemParser.finish()
  const gemState = gemParser.snapshot()
  assert.equal(gemState.content, 'Hi Gemini')
  assert.deepEqual(gemState.usage, { promptTokens: 15, completionTokens: 4, cachedTokens: 2 })
})

test('四种协议的输出上限在 JSON 与分片 SSE 中一致，后续用量与结束帧不覆盖截断状态', () => {
  const responses = { status: 'incomplete', incomplete_details: { reason: 'max_output_tokens' }, output: [] }
  const gemini = { candidates: [{ finishReason: 'MAX_TOKENS', content: { parts: [{ thought: true, text: '思考' }] } }] }
  for (const [protocol, body, terminal] of [
    ['openai-chat', { choices: [{ message: { content: null }, finish_reason: 'length' }] }, { choices: [{ delta: {}, finish_reason: 'length' }] }],
    ['openai-responses', responses, { type: 'response.incomplete', response: responses }],
    ['anthropic-messages', { stop_reason: 'max_tokens', content: [] }, { type: 'message_delta', delta: { stop_reason: 'max_tokens' } }],
    ['google-gemini', gemini, gemini],
  ]) {
    const parser = createSseStreamParser(protocol)
    assert.equal(parser.snapshot().outputLimitReached, false)
    const event = 'data: ' + JSON.stringify(terminal)
    parser.push(event.slice(0, -4))
    parser.push(event.slice(-4) + '\n\ndata: {"usage":{}}\n\ndata: [DONE]\n\n')
    parser.finish()
    const parsed = parseNonStreamPreview(JSON.stringify(body), protocol)
    for (const result of [parser.snapshot(), parsed]) {
      assert.equal(result.outputLimitReached, true, protocol)
      assert.equal(result.content, '', protocol)
      if (protocol === 'google-gemini') assert.equal(result.reasoning, '思考')
    }
  }
})

test('parseNonStreamPreview extracts content, reasoning, and usage across protocols and falls back cleanly', () => {
  const chat = parseNonStreamPreview(
    JSON.stringify({
      choices: [{ message: { reasoning_content: 'r1', content: 'pong' } }],
      usage: { prompt_tokens: 8, completion_tokens: 2 },
    }),
    'openai-chat',
  )
  assert.equal(chat.content, 'pong')
  assert.equal(chat.reasoning, 'r1')
  assert.deepEqual(chat.usage, { promptTokens: 8, completionTokens: 2, cachedTokens: 0 })

  const anth = parseNonStreamPreview(
    JSON.stringify({
      content: [{ type: 'thinking', thinking: 't1' }, { type: 'text', text: 'ok' }],
      usage: { input_tokens: 10, output_tokens: 3, cache_read_input_tokens: 5 },
    }),
    'anthropic-messages',
  )
  assert.equal(anth.reasoning, 't1')
  assert.equal(anth.content, 'ok')
  assert.deepEqual(anth.usage, { promptTokens: 10, completionTokens: 3, cachedTokens: 5 })

  const plain = parseNonStreamPreview('not-json', 'openai-chat')
  assert.equal(plain.content, 'not-json')
  assert.equal(plain.usage, null)
})
