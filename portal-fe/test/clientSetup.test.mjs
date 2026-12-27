import test from 'node:test'
import assert from 'node:assert/strict'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { renderToString } from 'vue/server-renderer'
import { authorizedModels, clientConfig, clientOptions, ClientSetupError } from '../src/utils/clientSetup.js'

const team = { id: 'team-a', name: '测试团队', models: ['chat/a', 'code', 'messages'] }
const models = [
  { publicModel: 'chat/a', protocols: ['openai-chat'] },
  { publicModel: 'code', protocols: ['openai-responses'] },
  { publicModel: 'messages', protocols: ['anthropic-messages'] },
  { publicModel: 'private', protocols: ['openai-chat'] },
]
const origin = 'https://portal.example.test'

test('团队目录逐页和 Key 白名单取交集，目录过期时丢弃迟到结果', async () => {
  const pages = []
  const api = { async listModels({ page, category }, id) {
    assert.equal(id, team.id)
    assert.equal(category, 'chat')
    pages.push(page)
    return { items: models.slice(page * 2, page * 2 + 2), total: models.length }
  } }
  const result = await authorizedModels(api, team, ['private','messages'], () => true)
  assert.deepEqual(pages, [0, 1])
  assert.deepEqual(result, [{ name: 'messages', protocols: ['anthropic-messages'] }])
  assert.deepEqual(await authorizedModels(api, team, [], () => false), [])
  assert.deepEqual(await authorizedModels(api, { ...team, models: [] }, [], () => true), [])
})

test('向导按发布名核对 Key 授权，别名不继承主卡协议', async () => {
  const main = { publicModel: 'chat/a', protocols: ['openai-chat'], aliases: [{ publicModel: 'code', guestVisible: false }] }
  const api = { async listModels({ byPublication }, teamId) {
    assert.equal(teamId, team.id)
    const items = byPublication ? [main, models[1]] : [main]
    return { items, total: items.length }
  } }
  assert.deepEqual(await authorizedModels(api, team, ['code'], () => true),
    [{ name: 'code', protocols: ['openai-responses'] }])
})

test('六种接入配置使用各自的接口地址与占位符，JSON、Shell 和 TOML 按各自的语法处理', () => {
  const model = { name: 'team/model-1', protocols: ['openai-chat','openai-responses','anthropic-messages'] }
  const configs = {}
  for (const id of ['claude','codex','opencode','cherry','chatbox','curl']) {
    const blocks = clientConfig(id, model, '/my/gateway', origin)
    const text = blocks.map(block => block.text).join('\n')
    assert.ok(text.includes('<YOUR_API_KEY>') && text.includes(model.name) && text.includes(origin + '/my/gateway'),id)
    assert.ok(!text.includes('/v1/v1'))
    configs[id] = blocks
  }
  assert.ok(configs.claude[0].text.includes("ANTHROPIC_BASE_URL='https://portal.example.test/my/gateway'"))
  assert.ok(configs.codex[1].text.includes('wire_api = "responses"'))
  assert.ok(configs.codex[1].text.includes('base_url = "https://portal.example.test/my/gateway/v1"'))
  const open = JSON.parse(configs.opencode[1].text)
  assert.equal(configs.opencode[0].text, "export ZOOWAY_API_KEY='<YOUR_API_KEY>'")
  assert.deepEqual(open, {
    $schema: 'https://opencode.ai/config.json',
    provider: { team_gateway: {
      name: 'Team Gateway', npm: '@ai-sdk/openai-compatible',
      options: { baseURL: origin + '/my/gateway/v1', apiKey: '{env:ZOOWAY_API_KEY}' },
      models: { [model.name]: { name: model.name } },
    } },
    model: 'team_gateway/' + model.name,
  })
  assert.ok(configs.chatbox[0].text.includes('API Path: /v1/chat/completions'))
  assert.ok(configs.curl[0].text.includes('/my/gateway/v1/chat/completions'))
  const tricky = { ...model, name: "a'b" }
  assert.ok(clientConfig('curl',tricky,'/gateway/',origin)[0].text.includes("a'\\''b"))
  assert.throws(() => clientConfig('codex',model,'https://example.test/gateway/?secret=forbidden',origin))
  const restricted = { ...model, protocols: ['openai-responses'] }
  assert.deepEqual(clientConfig('claude',restricted,'/gateway/',origin),[])
  assert.ok(clientConfig('curl',restricted,'/gateway/',origin)[0].text.includes('/v1/responses'))
  assert.ok(clientOptions.some(c => c.id === 'gemini'))
})

test('agy 使用网关根地址、单个调用名和占位符，兼容 1.5.21 和 1.6.1', () => {
  assert.equal(clientOptions.find(c => c.id === 'agy').name, 'Antigravity CLI (agy)')
  const model = { name: 'suite/workshop', protocols: ['google-gemini', 'openai-chat'] }
  const [config] = clientConfig('agy', model, '/my/gateway/', origin)
  assert.deepEqual(config.text.split('\n'), [
    "export AGY_LLM_GATEWAY_URL='https://portal.example.test/my/gateway'",
    "export AGY_LLM_GATEWAY_API_KEY='<YOUR_API_KEY>'",
    "export AGY_LLM_GATEWAY_WIRE_PROTOCOL='openai'",
    "export AGY_LLM_GATEWAY_MODELS='suite/workshop'",
    "agy --model 'suite/workshop'",
  ])
  const special = clientConfig('agy', { ...model, name: "suite/$name's" }, '/gateway', origin)[0].text
  assert.ok(special.endsWith("AGY_LLM_GATEWAY_MODELS='suite/$name'\\''s'\nagy --model 'suite/$name'\\''s'"))
  const native = { name: 'workshop-v2.0', protocols: ['google-gemini'] }
  const text = clientConfig('agy', native, '/gateway', origin)[0].text
  assert.ok(text.includes("AGY_LLM_GATEWAY_WIRE_PROTOCOL='genai'"))
  assert.ok(text.endsWith("agy --model 'workshop-v2.0'"))
  assert.deepEqual(clientConfig('agy', { ...model, protocols: ['openai-responses', 'anthropic-messages'] }, '/gateway', origin), [])
})

test('agy 只接受 HTTPS 或 HTTP 回环地址，拒绝有歧义的列表和 GenAI 路径', () => {
  const config = (name, protocol, base = '/gateway') => clientConfig('agy', { name, protocols: [protocol] }, base, origin)
  for (const host of ['localhost', '127.42.3.4', '[::1]']) {
    const base = 'http://' + host + ':12808/gateway'
    assert.ok(config('m', 'openai-chat', base)[0].text.includes("'" + base + "'"))
  }
  const guidance = keyword => error => error instanceof ClientSetupError && error.message.includes(keyword)
  for (const host of ['example.test', '127.one.example.test', 'localhost.example.test', '192.168.0.1', '[::]']) {
    assert.throws(() => config('m', 'openai-chat', 'http://' + host + '/gateway'), guidance('HTTPS'))
  }
  for (const name of ['a,b', 'x\ny', 'x\u007fy', 'model ']) {
    assert.throws(() => config(name, 'openai-chat'), guidance('逗号'))
  }
  for (const name of ['suite/workshop', 'a%2Fb', 'model:call', 'x#y', 'model?x']) {
    assert.throws(() => config(name, 'google-gemini'), guidance('GenAI'))
  }
})

test('WorkBuddy 只使用已授权 Chat 模型、团队 v1 地址和示例密钥', () => {
  const model = { name: 'team/model-1', protocols: ['openai-chat'] }
  assert.equal(clientOptions.find(c => c.id === 'workbuddy').name, 'WorkBuddy')
  const [config] = clientConfig('workbuddy', model, '/my/gateway/', origin)
  assert.ok(config.label.includes('OpenAI 兼容'))
  assert.deepEqual(config.text.split('\n'), [
    'Base URL: https://portal.example.test/my/gateway/v1',
    'API Key: sk-...',
    '推荐模型 ID: team/model-1',
  ])
  assert.deepEqual(clientConfig('workbuddy', { ...model, protocols: ['openai-responses'] }, '/gateway', origin), [])
})

test('总览和 Key 页可直达同一抽屉，切换协议后仅复制当前配置，不读取明文凭证', async () => {
  globalThis.window = { location: { origin } }
  globalThis.localStorage = { getItem: () => null }
  globalThis.sessionStorage = { getItem: () => null }
  const vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
  try {
    const { portalApi, session } = await vite.ssrLoadModule('/src/api/client.js')
    session.mode = 'live'
    for (const view of ['OverviewView', 'KeysView']) {
      const component = (await vite.ssrLoadModule('/src/views/' + view + '.vue')).default
      const html = await renderToString(createSSRApp(component,{team}))
      assert.ok(html.includes('接入我的软件') && html.includes('client-drawer'))
    }
    const drawer = (await vite.ssrLoadModule('/src/components/ClientSetupPanel.vue')).default
    let page
    await renderToString(createSSRApp({ ...drawer, setup(props, context) {
      const bindings = drawer.setup(props,context)
      page = proxyRefs(bindings)
      return bindings
    } }, { team }))
    portalApi.getModelApiBase = async () => { session.modelApiBase = 'https://inference.example.test/custom/' }
    portalApi.listModels = async () => ({ items: models, total: models.length })
    portalApi.listKeys = () => { throw new Error('不应读取 Key 列表') }
    globalThis.localStorage.getItem = globalThis.sessionStorage.getItem = () => { throw new Error('不应读取凭证') }
    let copied
    Object.defineProperty(globalThis,'navigator',{ configurable: true, value: { clipboard: { writeText: async text => { copied = text } } } })
    await page.open(['code','messages'])
    page.choose('codex')
    assert.equal(page.selected,'code')
    const blocks = page.config.blocks
    await page.copy(blocks[1])
    assert.ok(copied.includes('https://inference.example.test/custom/v1'))
    assert.ok(copied.includes('model = "code"'))
    page.choose('opencode')
    assert.equal(page.config.blocks.length,0)
    page.choose('claude')
    assert.equal(page.selected,'messages')
    await page.copy(page.config.blocks[0])
    assert.ok(copied.includes('<YOUR_API_KEY>'))
    assert.ok(!copied.includes('model_provider'))
    page.choose('workbuddy')
    assert.equal(page.config.blocks.length, 0)
    await page.open(['chat/a'])
    page.choose('workbuddy')
    await page.copy(page.config.blocks[0])
    assert.ok(copied.includes('https://inference.example.test/custom/v1'))
    assert.ok(copied.includes('sk-...') && copied.includes('chat/a'))
    page.reset()
    assert.equal(page.config.blocks.length,0)
  } finally {
    await vite.close()
  }
})
