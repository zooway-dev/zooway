import { tr } from '../i18n/index.js'
import { resolveModelApiUrls } from './format.js'
import { validModelKey } from './modelKey.js'

const placeholder = '<YOUR_API_KEY>'
const chat = 'openai-chat'
const responses = 'openai-responses'
const messages = 'anthropic-messages'
const gemini = 'google-gemini'
export const protocolOrder = [chat, responses, messages, gemini]
export const agyWires = { [chat]: 'openai', [gemini]: 'genai' }

export const clientOptions = [
  { id: 'claude', name: 'Claude Code', protocols: [messages] },
  { id: 'codex', name: 'Codex', protocols: [responses] },
  { id: 'agy', name: 'Antigravity CLI (agy)', protocols: Object.keys(agyWires) },
  { id: 'opencode', name: 'OpenCode', protocols: [chat], address: 'v1',
    setup: () => tr('OpenCode 1.x · 合并到 opencode.jsonc') },
  { id: 'workbuddy', name: 'WorkBuddy', protocols: [chat], address: 'v1', field: () => 'Base URL',
    setup: () => tr('WorkBuddy · OpenAI 兼容接口') },
  { id: 'cherry', name: 'Cherry Studio', protocols: [chat], address: 'rootNoSlash', field: () => tr('API 地址'),
    setup: () => tr('设置 → 模型服务 → 添加 OpenAI 兼容服务') },
  { id: 'chatbox', name: 'ChatBox', protocols: [chat], address: 'rootNoSlash', field: () => 'API Host',
    path: '/v1/chat/completions', setup: () => tr('设置 → 模型提供方 → 自定义 OpenAI 兼容') },
  { id: 'curl', name: 'curl', protocols: protocolOrder },
  { id: 'cursor', name: 'Cursor / Cline', protocols: [chat], address: 'v1', field: () => 'Override OpenAI Base URL',
    setup: () => tr('设置 → Models → OpenAI') },
  { id: 'openai', name: 'OpenAI SDK', protocols: [responses, chat] },
  { id: 'anthropic', name: 'Anthropic SDK', protocols: [messages] },
  { id: 'gemini', name: 'Gemini SDK', protocols: [gemini] },
]

// Each published alias has its own protocols. The folded model cards cannot supply these choices.
export async function chatPublications(api, team, current, allowed = []) {
  const limited = new Set(allowed)
  const pending = new Set((team.models || []).filter(name => !limited.size || limited.has(name)))
  const result = []
  let fetched = 0
  for (let page = 0; pending.size; page++) {
    const { items, total } = await api.listModels({ page, size: 100, category: 'chat', byPublication: true }, team.id)
    if (!current()) return []
    for (const { publicModel, displayName, protocols, protocolSupport, price } of items) {
      if (!pending.delete(publicModel)) continue
      // Mixed routes still have a native candidate when protocol conversion is off.
      const converted = (protocolSupport || []).filter(item => item.mode === 'converted').map(item => item.protocol)
      const supported = protocolOrder.filter(p => protocols?.includes(p))
      if (supported.length) result.push({ publicModel, displayName, protocols: supported, converted, ...(price && { price }) })
    }
    fetched += items.length
    if (!items.length || fetched >= total) break
  }
  return result
}

export async function authorizedModels(api, team, allowed, current) {
  const items = await chatPublications(api, team, current, allowed)
  return items.map(({ publicModel, protocols, converted, price }) => ({
    name: publicModel, protocols, ...(converted.length ? { converted } : {}), ...(price && { price }),
  }))
}

export function protocolFor(client, model) {
  const option = clientOptions.find(c => c.id === client)
  return option?.protocols.find(p => model?.protocols?.includes(p))
}

export function keyPlaceholder(client) {
  return client === 'workbuddy' ? 'sk-...' : placeholder
}

// Shell literals also cover quotes and dollar signs in externally configured model names.
const quote = value => "'" + value.replaceAll("'", "'\\''") + "'"
export { quote as shellQuote }
const keyEnv = `export ZOOWAY_API_KEY=${quote(placeholder)}`
const block = (label, text) => ({ label, text })

// Only local, translated guidance may reach the drawer. A URL parser error can contain the input.
export class ClientSetupError extends Error {}

function agyConfig(root, model, protocol) {
  // The URL constructor normalizes IPv4 addresses before we check the loopback range.
  const url = new URL(root)
  const host = url.hostname
  const loopback = host === 'localhost' || host === '[::1]' ||
    (host.startsWith('127.') && host.split('.').length === 4 && [...host].every(c => '.0123456789'.includes(c)))
  if (url.protocol !== 'https:' && !loopback) {
    throw new ClientSetupError(tr('agy 仅允许本机回环地址使用 HTTP。请联系管理员配置 HTTPS 模型 API 地址。'))
  }
  // agy splits its model list on commas and inserts the GenAI name verbatim into one path segment.
  if (model.includes(',') || model.trim() !== model || [...model].some(c => c < ' ' || c === '\x7f')) {
    throw new ClientSetupError(tr('agy 用逗号分隔模型名。请选用不含逗号、控制符或首尾空格的调用名。'))
  }
  if (protocol === gemini && [...model].some(c => !'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-._~'.includes(c))) {
    throw new ClientSetupError(tr('agy 的 GenAI 路径需要单段调用名。请选择仅含英文字母、数字和 -._~ 的别名，或在已授权时改用 OpenAI Chat。'))
  }
  return [block(tr('终端 · Bash / zsh'), `export AGY_LLM_GATEWAY_URL=${quote(root)}
export AGY_LLM_GATEWAY_API_KEY=${quote(placeholder)}
export AGY_LLM_GATEWAY_WIRE_PROTOCOL=${quote(agyWires[protocol])}
export AGY_LLM_GATEWAY_MODELS=${quote(model)}
agy --model ${quote(model)}`)]
}

function curlBlock(urls, model, protocol) {
  const request = {
    [chat]: [urls.chatCompletions, { model, messages: [{ role: 'user', content: tr('你好') }] }],
    [responses]: [urls.responses, { model, input: tr('你好') }],
    [messages]: [urls.messages, { model, max_tokens: 256, messages: [{ role: 'user', content: tr('你好') }] }],
    [gemini]: [`${urls.geminiModels}/${encodeURIComponent(model)}:generateContent`, { contents: [{ role: 'user', parts: [{ text: tr('你好') }] }] }],
  }[protocol]
  const headers = ['Content-Type: application/json', `Authorization: Bearer ${placeholder}`]
  if (protocol === messages) headers.push('anthropic-version: 2023-06-01')
  return [block(tr('终端 · 执行后会发起一次真实调用'),
    [`curl ${quote(request[0])}`, ...headers.map(h => `-H ${quote(h)}`), `-d ${quote(JSON.stringify(request[1]))}`].join(' \\\n  '))]
}

export function clientUrls(base, origin) {
  const urls = resolveModelApiUrls(base, origin)
  const url = new URL(urls.root)
  if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password || url.search || url.hash) {
    throw new Error(tr('请联系管理员确认模型 API 地址。'))
  }
  return urls
}

export function accessCheck(base, origin) {
  const urls = clientUrls(base, origin)
  // Use a subshell so checking another key cannot replace the caller's exported key.
  return [
    '(',
    '  set +x',
    '  unset ZOOWAY_API_KEY',
    "  read -r -s -p 'API Key: ' ZOOWAY_API_KEY || exit 1",
    "  printf '\\n'",
    '  printf \'Authorization: Bearer %s\\n\' "$ZOOWAY_API_KEY" |',
    '    curl -sSi -H @- ' + quote(urls.v1 + '/models'),
    ')',
  ].join('\n')
}

// The issue dialog displays only the destination. Keep the ordinary drawer template-only.
export function clientDestination(selection, base, origin = window.location.origin) {
  const { client, protocol, publicModel } = selection || {}
  const option = clientOptions.find(item => item.id === client)
  if (!option?.address || !option.protocols.includes(protocol) || !publicModel) return null
  // The site setting is either a root-relative path or an absolute HTTP(S) URL.
  // Do not accept a network-path reference or let the URL parser silently discard user info.
  if (typeof base !== 'string' || !base || base.startsWith('//') || base.includes('\\') || base.includes('?') || base.includes('#')) return null
  for (const char of base) if (char <= ' ' || char === '\u007f') return null
  if (!base.startsWith('/')) {
    const scheme = base.toLowerCase()
    if (!scheme.startsWith('https://') && !scheme.startsWith('http://')) return null
    const authority = base.slice(base.indexOf('://') + 3).split('/', 1)[0]
    if (!authority || authority.includes('@')) return null
  }
  let urls
  try { urls = clientUrls(base, origin) } catch { return null }
  const address = urls[option.address]
  const target = new URL(address)
  const external = target.origin !== origin
  const local = !external && ['localhost', '127.0.0.1', '[::1]'].includes(target.hostname)
  return { option, address, publicModel, external, secure: target.protocol === 'https:' || local }
}

function openCodeJson(baseURL, id, apiKey) {
  return JSON.stringify({
    $schema: 'https://opencode.ai/config.json',
    provider: { team_gateway: {
      name: 'Team Gateway', npm: '@ai-sdk/openai-compatible',
      options: { baseURL, apiKey },
      models: { [id]: { name: id } },
    } },
    model: `team_gateway/${id}`,
  }, null, 2)
}

// This is the sole secret-bearing format. Never replace text in a shell block or a model ID.
export function writeOpenCodeConfig(destination, apiKey) {
  if (destination.option.id !== 'opencode' || !destination.secure || !window.isSecureContext || !validModelKey(apiKey)) {
    throw new Error(tr('无法复制含新 Key 的配置，请使用占位符模板。'))
  }
  return navigator.clipboard.writeText(openCodeJson(destination.address, destination.publicModel, apiKey))
}

export function clientConfig(client, model, base, origin) {
  const protocol = protocolFor(client, model)
  if (!protocol || !model.name) return []
  const urls = clientUrls(base, origin)
  const id = model.name
  const name = JSON.stringify(id)
  if (client === 'agy') return agyConfig(urls.rootNoSlash, id, protocol)
  if (client === 'claude') return [block(tr('终端 · Bash / zsh'), `export ANTHROPIC_BASE_URL=${quote(urls.rootNoSlash)}
export ANTHROPIC_AUTH_TOKEN=${quote(placeholder)}
export ANTHROPIC_MODEL=${quote(id)}
claude`)]
  if (client === 'codex') return [
    block(tr('终端 · Bash / zsh'), keyEnv),
    block(tr('合并到 ~/.codex/config.toml'), `model = ${name}
model_provider = "team_gateway"

[model_providers.team_gateway]
name = "Team Gateway"
base_url = ${JSON.stringify(urls.v1)}
env_key = "ZOOWAY_API_KEY"
wire_api = "responses"`),
  ]
  const option = clientOptions.find(item => item.id === client)
  const address = urls[option.address]
  if (client === 'opencode') return [
    block(tr('终端 · Bash / zsh'), keyEnv),
    block(option.setup(), openCodeJson(address, id, '{env:ZOOWAY_API_KEY}')),
  ]
  if (client === 'workbuddy') return [block(option.setup(), tr('Base URL: {0}\nAPI Key: {1}\n推荐模型 ID: {2}', [address, keyPlaceholder(client), id]))]
  if (client === 'cherry') return [block(option.setup(), tr('API 地址：{0}\nAPI 密钥：{1}\n模型 ID：{2}', [address, placeholder, id]))]
  if (client === 'chatbox') return [block(option.setup(), `API Host: ${address}
API Path: ${option.path}
API Key: ${placeholder}
Model: ${id}`)]
  if (client === 'cursor') return [block(option.setup(), `Override OpenAI Base URL: ${address}
OpenAI API Key: ${placeholder}
Model ID: ${id}`)]
  if (client === 'openai') {
    const request = protocol === responses
      ? `client.responses.create(model=${name}, input="${tr('你好')}").output_text`
      : `client.chat.completions.create(model=${name}, messages=[{"role":"user","content":"${tr('你好')}"}]).choices[0].message.content`
    return [block('Python', `from openai import OpenAI
client = OpenAI(base_url=${JSON.stringify(urls.v1)}, api_key="${placeholder}")
print(${request})`)]
  }
  if (client === 'anthropic') return [block('Python', `import anthropic
client = anthropic.Anthropic(base_url=${JSON.stringify(urls.rootNoSlash)}, api_key="${placeholder}")
result = client.messages.create(model=${name}, max_tokens=256, messages=[{"role":"user","content":"${tr('你好')}"}])
print(result.content)`)]
  if (client === 'gemini') return [block('JavaScript', `import { GoogleGenAI } from "@google/genai"
const client = new GoogleGenAI({ apiKey: "${placeholder}", httpOptions: { baseUrl: ${JSON.stringify(urls.rootNoSlash)} } })
const result = await client.models.generateContent({ model: ${name}, contents: "${tr('你好')}" })
console.log(result.text)`)]
  return curlBlock(urls, id, protocol)
}
