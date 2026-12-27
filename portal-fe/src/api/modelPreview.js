import { locale, tr } from '../i18n/index.js'
import { validModelKey } from '../utils/modelKey.js'

// Use the same origin and credential as the manual Playground call. Only return a status.
export async function checkModelAccess(key, model, signal) {
  if (!validModelKey(key) || !model) return 'invalid'
  const response = await fetch('/gateway/v1/models', {
    method: 'GET', signal, mode: 'same-origin', redirect: 'error', credentials: 'omit', cache: 'no-store',
    headers: { Authorization: `Bearer ${key}`, Accept: 'application/json', 'Accept-Language': locale.value },
  })
  if (response.status === 401) return 'unauthorized'
  if (response.status !== 200) return 'unavailable'
  const list = await response.json()
  if (!Array.isArray(list?.data)) return 'unavailable'
  return list.data.some(item => item?.id === model) ? 'authorized' : 'missing'
}

const paths = {
  'openai-chat': '/v1/chat/completions',
  'openai-responses': '/v1/responses',
  'anthropic-messages': '/v1/messages',
}

export function parseOptionalMaxTokens(raw) {
  if (raw === null || raw === undefined) return null
  const text = String(raw).trim()
  if (!text) return null
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i)
    if (code < 48 || code > 57) return null
  }
  const value = Number(text)
  if (!Number.isSafeInteger(value) || value < 1) return null
  return value
}

function normalizeUsage(obj, protocol) {
  if (!obj || typeof obj !== 'object') return null
  if (protocol === 'anthropic-messages') {
    const u = obj.usage || obj.message?.usage
    if (!u || typeof u !== 'object') return null
    const input = u.input_tokens != null ? Number(u.input_tokens) : NaN
    const cached = u.cache_read_input_tokens != null ? Number(u.cache_read_input_tokens) : NaN
    const output = u.output_tokens != null ? Number(u.output_tokens) : NaN
    return {
      promptTokens: Number.isFinite(input) ? input : null,
      cachedTokens: Number.isFinite(cached) ? cached : null,
      completionTokens: Number.isFinite(output) ? output : null,
    }
  }
  if (protocol === 'openai-responses') {
    const u = obj.response?.usage || obj.usage
    if (!u || typeof u !== 'object') return null
    return {
      promptTokens: Number.isFinite(Number(u.input_tokens)) ? Number(u.input_tokens) : null,
      cachedTokens: Number.isFinite(Number(u.input_tokens_details?.cached_tokens)) ? Number(u.input_tokens_details.cached_tokens) : 0,
      completionTokens: Number.isFinite(Number(u.output_tokens)) ? Number(u.output_tokens) : null,
    }
  }
  if (protocol === 'google-gemini') {
    const u = obj.usageMetadata
    if (!u || typeof u !== 'object') return null
    return {
      promptTokens: Number.isFinite(Number(u.promptTokenCount)) ? Number(u.promptTokenCount) : null,
      cachedTokens: Number.isFinite(Number(u.cachedContentTokenCount)) ? Number(u.cachedContentTokenCount) : 0,
      completionTokens: Number.isFinite(Number(u.candidatesTokenCount)) ? Number(u.candidatesTokenCount) : null,
    }
  }
  const u = obj.usage
  if (!u || typeof u !== 'object') return null
  const cached = u.prompt_tokens_details?.cached_tokens ?? u.prompt_cache_hit_tokens ?? 0
  return {
    promptTokens: Number.isFinite(Number(u.prompt_tokens)) ? Number(u.prompt_tokens) : null,
    cachedTokens: Number.isFinite(Number(cached)) ? Number(cached) : 0,
    completionTokens: Number.isFinite(Number(u.completion_tokens)) ? Number(u.completion_tokens) : null,
  }
}

// 同一输出上限在四种入口上的终止标识不同，不能用思考片段或 Token 数推断。
function reachedOutputLimit(payload, protocol) {
  if (protocol === 'openai-responses') return (payload?.response ?? payload)?.incomplete_details?.reason === 'max_output_tokens'
  if (protocol === 'anthropic-messages') return (payload?.delta?.stop_reason ?? payload?.stop_reason) === 'max_tokens'
  if (protocol === 'google-gemini') return payload?.candidates?.[0]?.finishReason === 'MAX_TOKENS'
  return payload?.choices?.[0]?.finish_reason === 'length'
}

function geminiText(payload) {
  let text = ''
  let reasoning = ''
  const parts = payload.candidates?.[0]?.content?.parts
  if (Array.isArray(parts)) {
    for (const part of parts) {
      if (typeof part?.text !== 'string') continue
      if (part.thought === true) reasoning += part.text
      else text += part.text
    }
  }
  return { text, reasoning }
}

export function extractSseDelta(payload, protocol = 'openai-chat') {
  if (!payload || typeof payload !== 'object') return { text: '', reasoning: '', usage: null }
  const usage = normalizeUsage(payload, protocol)
  if (protocol === 'openai-responses') {
    if (payload.type === 'response.output_text.delta' && typeof payload.delta === 'string') {
      return { text: payload.delta, reasoning: '', usage }
    }
    if (payload.type === 'response.reasoning_summary_text.delta' && typeof payload.delta === 'string') {
      return { text: '', reasoning: payload.delta, usage }
    }
    return { text: '', reasoning: '', usage }
  }
  if (protocol === 'anthropic-messages') {
    if (payload.type === 'content_block_delta' && payload.delta && typeof payload.delta === 'object') {
      if (payload.delta.type === 'text_delta' && typeof payload.delta.text === 'string') {
        return { text: payload.delta.text, reasoning: '', usage }
      }
      if (payload.delta.type === 'thinking_delta' && typeof payload.delta.thinking === 'string') {
        return { text: '', reasoning: payload.delta.thinking, usage }
      }
    }
    return { text: '', reasoning: '', usage }
  }
  if (protocol === 'google-gemini') return { ...geminiText(payload), usage }
  const choice = Array.isArray(payload.choices) ? payload.choices[0] : null
  const delta = choice?.delta || choice?.message || null
  const text = typeof delta?.content === 'string' ? delta.content : ''
  const reasoning = typeof delta?.reasoning_content === 'string' ? delta.reasoning_content : ''
  return { text, reasoning, usage }
}

function mergeUsage(prev, next) {
  if (!next) return prev
  if (!prev) return { ...next }
  return {
    promptTokens: next.promptTokens != null ? next.promptTokens : prev.promptTokens,
    cachedTokens: next.cachedTokens != null ? next.cachedTokens : prev.cachedTokens,
    completionTokens: next.completionTokens != null ? next.completionTokens : prev.completionTokens,
  }
}

function extractEventData(block) {
  const lines = block.split('\n')
  const dataLines = []
  for (const line of lines) {
    if (!line.startsWith('data:')) continue
    const raw = line.slice(5)
    dataLines.push(raw.startsWith(' ') ? raw.slice(1) : raw)
  }
  return dataLines.length ? dataLines.join('\n') : null
}

export function createSseStreamParser(protocol = 'openai-chat') {
  let buffer = ''
  let content = ''
  let reasoning = ''
  let usage = null
  let frameCount = 0
  let done = false
  let outputLimitReached = false

  function processBlock(block, out) {
    const dataText = extractEventData(block)
    if (dataText === null) return
    frameCount += 1
    const trimmed = dataText.trim()
    if (trimmed === '[DONE]') {
      done = true
      out.push({ text: '', reasoning: '', usage: null, done: true, raw: dataText })
      return
    }
    let parsed = null
    try {
      parsed = JSON.parse(trimmed)
    } catch {
      return
    }
    const delta = extractSseDelta(parsed, protocol)
    if (protocol === 'openai-responses') done ||= ['response.completed', 'response.incomplete'].includes(parsed?.type)
    if (protocol === 'anthropic-messages') done ||= parsed?.type === 'message_stop'
    if (protocol === 'google-gemini') done ||= !!parsed?.candidates?.[0]?.finishReason
    if (protocol === 'openai-chat') done ||= !!parsed?.choices?.[0]?.finish_reason
    outputLimitReached ||= reachedOutputLimit(parsed, protocol)
    if (delta.text) content += delta.text
    if (delta.reasoning) reasoning += delta.reasoning
    if (delta.usage) usage = mergeUsage(usage, delta.usage)
    out.push({ ...delta, done: false, raw: dataText })
  }

  return {
    push(chunk) {
      const out = []
      if (!chunk) return out
      buffer += String(chunk).replaceAll('\r\n', '\n')
      let sep = buffer.indexOf('\n\n')
      while (sep >= 0) {
        const block = buffer.slice(0, sep)
        buffer = buffer.slice(sep + 2)
        if (block.trim()) processBlock(block, out)
        sep = buffer.indexOf('\n\n')
      }
      return out
    },
    finish() {
      const out = []
      if (buffer.trim()) {
        processBlock(buffer, out)
        buffer = ''
      }
      return out
    },
    snapshot() {
      return { content, reasoning, usage, frameCount, done, outputLimitReached }
    },
  }
}

export function parseNonStreamPreview(rawText, protocol = 'openai-chat') {
  const trimmed = String(rawText || '').trim()
  if (!trimmed || !trimmed.startsWith('{')) return { content: rawText || '', reasoning: '', usage: null }
  let obj
  try {
    obj = JSON.parse(trimmed)
  } catch {
    return { content: rawText, reasoning: '', usage: null }
  }
  if (obj.error) return { content: rawText, reasoning: '', usage: null }
  const usage = normalizeUsage(obj, protocol)
  const outputLimitReached = reachedOutputLimit(obj, protocol)
  function result(text, reasoning = '') {
    return { content: text || (reasoning || outputLimitReached ? '' : rawText), reasoning, usage, outputLimitReached }
  }
  if (protocol === 'openai-responses') {
    const texts = []
    for (const item of obj.output || []) {
      if (item.type === 'reasoning') continue
      for (const part of item.content || []) {
        if (typeof part?.text === 'string') texts.push(part.text)
      }
    }
    return result(texts.join(''))
  }
  if (protocol === 'anthropic-messages') {
    const texts = []
    const thoughts = []
    for (const block of obj.content || []) {
      if (block?.type === 'text' && typeof block.text === 'string') texts.push(block.text)
      else if (block?.type === 'thinking' && typeof block.thinking === 'string') thoughts.push(block.thinking)
    }
    return result(texts.join(''), thoughts.join(''))
  }
  if (protocol === 'google-gemini') {
    const { text, reasoning } = geminiText(obj)
    return result(text, reasoning)
  }
  const msg = obj.choices?.[0]?.message
  if (msg && typeof msg === 'object') {
    const text = typeof msg.content === 'string' ? msg.content : ''
    const reasoning = typeof msg.reasoning_content === 'string' ? msg.reasoning_content : ''
    return result(text, reasoning)
  }
  return result('')
}

// Display the native wire response, including SSE event boundaries and reported usage.
// The preview is bounded independently of how much the model produces.
export async function readModelPreview(form, modelKey, signal, onHeaders, onText) {
  const token = modelKey.trim()
  if (!token || token.startsWith('lgs_') || token.startsWith('lgo_')) throw new Error(tr('请使用 sk- 开头的 API Key'))
  return readPreview('/gateway', form, token, signal, onHeaders, onText)
}

export async function readPlaygroundPreview(form, teamId, sessionToken, signal, onHeaders, onText) {
  if (!teamId || !sessionToken?.startsWith('lgs_')) throw new Error(tr('请重新登录后选择团队'))
  const base = `/portal/v1/api/account/teams/${encodeURIComponent(teamId)}/playground`
  return readPreview(base, form, sessionToken, signal, onHeaders, onText)
}

async function readPreview(base, form, credential, signal, onHeaders, onText) {
  if (!Object.hasOwn(paths, form.protocol) && form.protocol !== 'google-gemini') throw new RangeError(form.protocol)
  const { protocol, publicModel: model, stream, temperature, userPrompt, systemPrompt } = form
  const hasTemp = temperature != null && temperature !== '' && Number.isFinite(Number(temperature))
  const tokenLimit = Object.hasOwn(form, 'maxTokens') ? parseOptionalMaxTokens(form.maxTokens) : 512
  const message = { role: 'user', content: userPrompt }
  let path = paths[protocol]
  let body = hasTemp ? { model, stream, temperature: Number(temperature) } : { model, stream }
  const headers = { Authorization: `Bearer ${credential}`, 'Content-Type': 'application/json', Accept: stream ? 'text/event-stream' : 'application/json' }
  headers['Accept-Language'] = locale.value
  if (protocol === 'google-gemini') {
    path = `/v1beta/models/${encodeURIComponent(model)}:${stream ? 'streamGenerateContent?alt=sse' : 'generateContent'}`
    const generationConfig = {}
    if (hasTemp) generationConfig.temperature = Number(temperature)
    if (tokenLimit != null) generationConfig.maxOutputTokens = tokenLimit
    body = { contents: [{ role: 'user', parts: [{ text: userPrompt }] }] }
    if (Object.keys(generationConfig).length) body.generationConfig = generationConfig
    if (systemPrompt) body.systemInstruction = { parts: [{ text: systemPrompt }] }
  } else if (protocol === 'openai-responses') {
    Object.assign(body, { input: [message], instructions: systemPrompt || undefined })
    if (tokenLimit != null) body.max_output_tokens = tokenLimit
  } else if (protocol === 'anthropic-messages') {
    headers['anthropic-version'] = '2023-06-01'
    Object.assign(body, { messages: [message], system: systemPrompt || undefined })
    if (tokenLimit != null) body.max_tokens = tokenLimit
  } else {
    body.messages = systemPrompt ? [{ role: 'system', content: systemPrompt }, message] : [message]
    if (tokenLimit != null) body.max_tokens = tokenLimit
  }
  const response = await fetch(base + path, {
    method: 'POST', headers, body: JSON.stringify(body), signal, mode: 'same-origin', redirect: 'error', credentials: 'omit', cache: 'no-store',
  })
  onHeaders(response.status, response.headers.get('X-Request-Id'))
  if (!response.body) return false
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let remaining = 64 * 1024
  let truncated = false
  try {
    for (;;) {
      const { done, value } = await reader.read()
      if (done) break
      if (value.length > remaining) truncated = true
      const length = Math.min(remaining, value.length)
      if (!length) continue
      onText(decoder.decode(value.subarray(0, length), { stream: true }))
      remaining -= length
    }
    const tail = decoder.decode()
    if (tail && !truncated) onText(tail)
    return truncated
  } finally {
    reader.releaseLock()
  }
}
