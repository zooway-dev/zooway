import { tr } from '../i18n/index.js'
import { resolveModelApiUrls } from './format.js'

const placeholder = '<YOUR_API_KEY>'
const chat = 'openai-chat'
const responses = 'openai-responses'
const messages = 'anthropic-messages'
const gemini = 'google-gemini'
const protocolOrder = [chat, responses, messages, gemini]

export const clientOptions = [
  { id: 'claude', name: 'Claude Code', protocols: [messages] },
  { id: 'codex', name: 'Codex', protocols: [responses] },
  { id: 'opencode', name: 'OpenCode', protocols: [chat] },
  { id: 'workbuddy', name: 'WorkBuddy', protocols: [chat] },
  { id: 'cherry', name: 'Cherry Studio', protocols: [chat] },
  { id: 'chatbox', name: 'ChatBox', protocols: [chat] },
  { id: 'curl', name: 'curl', protocols: protocolOrder },
  { id: 'cursor', name: 'Cursor / Cline', protocols: [chat] },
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
    for (const { publicModel, displayName, protocols } of items) {
      if (!pending.delete(publicModel)) continue
      const supported = protocolOrder.filter(p => protocols?.includes(p))
      if (supported.length) result.push({ publicModel, displayName, protocols: supported })
    }
    fetched += items.length
    if (!items.length || fetched >= total) break
  }
  return result
}

export async function authorizedModels(api, team, allowed, current) {
  const items = await chatPublications(api, team, current, allowed)
  return items.map(({ publicModel, protocols }) => ({ name: publicModel, protocols }))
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
const keyEnv = `export ZOOWAY_API_KEY=${quote(placeholder)}`
const block = (label, text) => ({ label, text })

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

export function clientConfig(client, model, base, origin) {
  const protocol = protocolFor(client, model)
  if (!protocol || !model.name) return []
  const urls = resolveModelApiUrls(base, origin)
  const url = new URL(urls.root)
  if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password || url.search || url.hash) {
    throw new Error(tr('请联系管理员确认模型 API 地址。'))
  }
  const id = model.name
  const name = JSON.stringify(id)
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
  if (client === 'opencode') return [
    block(tr('终端 · Bash / zsh'), keyEnv),
    block(tr('OpenCode 1.x · 合并到 opencode.jsonc'), JSON.stringify({
      $schema: 'https://opencode.ai/config.json',
      provider: { team_gateway: {
        name: 'Team Gateway', npm: '@ai-sdk/openai-compatible',
        options: { baseURL: urls.v1, apiKey: '{env:ZOOWAY_API_KEY}' },
        models: { [id]: { name: id } },
      } },
      model: `team_gateway/${id}`,
    }, null, 2)),
  ]
  if (client === 'workbuddy') return [block(tr('WorkBuddy · OpenAI 兼容接口'), tr('Base URL: {0}\nAPI Key: {1}\n推荐模型 ID: {2}', [urls.v1, keyPlaceholder(client), id]))]
  if (client === 'cherry') return [block(tr('设置 → 模型服务 → 添加 OpenAI 兼容服务'), tr('API 地址：{0}\nAPI 密钥：{1}\n模型 ID：{2}', [urls.rootNoSlash, placeholder, id]))]
  if (client === 'chatbox') return [block(tr('设置 → 模型提供方 → 自定义 OpenAI 兼容'), `API Host: ${urls.rootNoSlash}
API Path: /v1/chat/completions
API Key: ${placeholder}
Model: ${id}`)]
  if (client === 'cursor') return [block(tr('设置 → Models → OpenAI'), `Override OpenAI Base URL: ${urls.v1}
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
