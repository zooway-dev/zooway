import assert from 'node:assert/strict'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { createRenderer, nextTick, proxyRefs, reactive, ssrContextKey } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { babelParse, compileTemplate, parse, walk } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'
import { createAccountsApi } from '../src/api/accounts.js'
import { createBillingApi } from '../src/api/billing.js'
import { createCatalogApi } from '../src/api/catalog.js'
import { createDemoState } from '../src/api/demoData.js'
import { createHttp } from '../src/api/http.js'
import { readModelPreview, readPlaygroundPreview } from '../src/api/modelPreview.js'
import { locale, resolveLocale, setLocale, tr } from '../src/i18n/index.js'
import { demoEnglish, english } from '../src/i18n/messages.js'
import { clientConfig } from '../src/utils/clientSetup.js'
import { formatChargeMoney, formatDiscountLabel, formatExactDecimal, formatSummaryMoney } from '../src/utils/format.js'

const root = fileURLToPath(new URL('..', import.meta.url))
const containsChinese = text => Array.from(text).some(c => c >= '一' && c <= '鿿')

function scriptParts(file) {
  const source = readFileSync(join(root, 'src', file), 'utf8')
  if (file.endsWith('.js')) return [source]
  const { descriptor: { script, scriptSetup, template } } = parse(source, { filename: file })
  const code = template && compileTemplate({ source: template.content, id: 'test', filename: file }).code
  return [script?.content, scriptSetup?.content, code].filter(Boolean)
}

// Match provider identities and Unicode ranges in either locale. The language
// switch deliberately shows the other language's name in its own script.
function invariantLiteral(file, value, parent) {
  if (file === 'components/LanguageSwitch.vue') return value === '中文'
  if (file === 'utils/supportReport.js') return value === '一' || value === '鿿'
  if (file !== 'components/VendorLogo.vue') return false
  return ['includes', 'startsWith'].includes(parent.callee?.property?.name) ||
    (parent.operator === '===' && value === '阿里巴巴')
}

function collectKeys(file, code, keys) {
  walk(babelParse(code, { sourceType: 'module' }), {
    enter(node, parent) {
      const callee = node.callee?.name ?? node.callee?.property?.name
      if (node.type === 'CallExpression' && callee === 'tr') {
        const [key, args] = node.arguments
        assert.equal(key.type, 'StringLiteral', file)
        if (args) assert.equal(args.type, 'ArrayExpression', key.value)
        const numbers = placeholders(key.value).filter(value => Number.isInteger(Number(value)))
        assert.deepEqual([...new Set(numbers)], args?.elements.map((_, i) => String(i)).sort() ?? [], key.value)
        keys.add(key.value)
        return
      }
      const value = node.type === 'TemplateElement' ? node.value.raw : node.type === 'StringLiteral' && node.value
      if (!value || !containsChinese(value) || invariantLiteral(file, value, parent)) return
      if (parent.callee?.name === '_createCommentVNode') return
      assert.equal(parent.arguments?.[0], node, file + ' untranslated ' + value)
      assert.equal(parent.callee.name ?? parent.callee.property?.name, 'tr', file + ' untranslated ' + value)
    },
  })
}

function chineseKeys() {
  const keys = new Set()
  for (const path of readdirSync(join(root, 'src'), { recursive: true })) {
    const file = path.replaceAll('\\', '/')
    if (file.startsWith('i18n/') || !(file.endsWith('.vue') || file.endsWith('.js'))) continue
    for (const code of scriptParts(file)) collectKeys(file, code, keys)
  }
  return keys
}

function placeholders(message) {
  const result = []
  for (let i = message.indexOf('{'); i >= 0; i = message.indexOf('{', i + 1)) {
    const end = message.indexOf('}', i + 1)
    assert.ok(end > i + 1, message)
    result.push(message.slice(i + 1, end))
    i = end
  }
  return result.sort()
}

test('中英文词典与实际页面的键一致，无空值、未翻译文案或错位占位符', () => {
  const messages = { ...english, ...demoEnglish }
  assert.deepEqual(new Set(Object.keys(messages)), chineseKeys())
  for (const [source, translated] of Object.entries(messages)) {
    assert.ok(source.trim() && translated.trim(), source)
    assert.ok(!containsChinese(translated), source)
    assert.deepEqual(placeholders(translated), placeholders(source), source)
  }
})

test('首次访问选择浏览器支持的首选语言，手动选择优先，插值不解释用户文本', t => {
  assert.equal(resolveLocale(null, ['fr', 'en-GB', 'zh-CN']), 'en')
  assert.equal(resolveLocale('unsupported', ['zh-Hant', 'en']), 'zh-CN')
  assert.equal(resolveLocale(null, []), 'zh-CN')
  const storage = new Map()
  globalThis.window = { localStorage: { setItem: (key, val) => storage.set(key, val) } }
  t.after(() => { delete globalThis.window; setLocale('zh-CN') })
  setLocale('en')
  assert.equal(resolveLocale(storage.get('zooway.locale'), ['zh-CN']), 'en')
  assert.equal(locale.value, 'en')
  assert.equal(tr('已复制{0}：{1}', ['name {1}', '自定义/{0}']), 'Copied name {1}: 自定义/{0}')
})

test('JSON、下载和两个流式入口均按当次语言发送，模型别名和用户输入不变', async t => {
  globalThis.localStorage = globalThis.sessionStorage = { getItem: () => 'live' }
  t.after(() => { delete globalThis.localStorage; delete globalThis.sessionStorage; setLocale('zh-CN') })
  const { liveFetch, liveDownload } = createHttp(null)
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push(init.headers['Accept-Language'])
    if (init.body) {
      const body = JSON.parse(init.body)
      assert.equal(body.model, 'custom/alias')
      assert.equal(body.messages[0].content, '我的草稿')
      return new Response('data: [DONE]\n\n')
    }
    if (url.endsWith('/download')) return new Response('file')
    return Response.json({ code: 200, data: {}, message: '' })
  })
  const form = { protocol: 'openai-chat', publicModel: 'custom/alias', userPrompt: '我的草稿', stream: true }
  const callbacks = [undefined, () => {}, () => {}]
  for (const language of ['en', 'zh-CN']) {
    setLocale(language)
    await liveFetch('/me', { headers: { 'Accept-Language': 'stale' } })
    await liveDownload('/download')
    await readModelPreview(form, '<model-key>', ...callbacks)
    await readPlaygroundPreview(form, 'team', 'lgs_fixture', ...callbacks)
    assert.deepEqual(calls.splice(0), Array(4).fill(language))
  }
})

test('演示目录按当前语言搜索厂商和简介，筛选、卡片和详情一致', async t => {
  t.after(() => setLocale('zh-CN'))
  const demo = createDemoState()
  const catalog = createCatalogApi({ session: { mode: 'demo', demo, user: demo.me } })
  const zh = await catalog.listModels({ q: '阿里巴巴', size: 100 })
  assert.ok(zh.total > 0)
  const vendor = zh.items[0].vendor.id
  setLocale('en')
  const en = await catalog.listModels({ q: 'alibaba', vendorIds: [vendor], size: 100 })
  assert.deepEqual(en.items.map(m => m.publicModel), zh.items.map(m => m.publicModel))
  assert.equal(en.facets.vendors.find(v => v.id === vendor).name, 'Alibaba')
  const research = await catalog.listModels({ q: 'financial research' })
  assert.ok(research.total > 0)
  const first = research.items[0]
  const detail = await catalog.getModelDetail(first.publicModel)
  assert.ok(detail.description.includes('financial research'))
  assert.equal(detail.description, first.description)
  assert.equal(detail.displayName, first.displayName)
})

test('演示账号的已加载消息、更新日志、审计、登录方式和充值档位随语言切换', async t => {
  t.after(() => setLocale('zh-CN'))
  const demo = createDemoState()
  const session = { mode: 'demo', demo, user: demo.me }
  const accounts = createAccountsApi({ session })
  const billing = createBillingApi({ session })
  const inbox = await accounts.listInbox()
  const changes = await accounts.listChangelog()
  const providers = await accounts.discoverIdentityProviders()
  const audit = await accounts.listTeamAuditLogs(demo.me.teams[0].id)
  const offers = await billing.getRechargeOptions()
  const views = () => [inbox, changes, providers, audit.items, offers.offers].map(rows => JSON.stringify(rows))
  assert.ok(views().every(containsChinese))
  setLocale('en')
  assert.ok(views().every(text => !containsChinese(text)))
})

test('英文客户端配置保留渠道别名，金额精度、币种和折扣含义保持一致', t => {
  t.after(() => setLocale('zh-CN'))
  const value = '0.00006350'
  const amounts = () => [formatChargeMoney(value, 'USD'), formatExactDecimal(value, 'USD'), formatSummaryMoney('999.58506832')]
  const zh = amounts()
  assert.equal(formatDiscountLabel('0.85'), '8.5')
  setLocale('en')
  assert.deepEqual(amounts(), zh)
  assert.deepEqual(amounts(), ['$0.000064', '$0.00006350', '¥999.59'])
  assert.equal(formatDiscountLabel('0.85'), '85%')
  const model = { name: 'channel/model', protocols: ['openai-chat'] }
  const [block] = clientConfig('workbuddy', model, '/gateway/', 'https://fixture.invalid')
  assert.ok(block.text.includes(model.name))
  assert.ok(!containsChinese(block.label + block.text))
})

async function portalServer(t) {
  globalThis.localStorage = globalThis.sessionStorage = { getItem: () => '', setItem() {} }
  globalThis.window = { location: { origin: 'https://fixture.invalid', search: '', hash: '' } }
  const vite = await createServer({
    root, configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  })
  t.after(async () => {
    await vite.close()
    delete globalThis.localStorage
    delete globalThis.sessionStorage
    delete globalThis.window
  })
  return vite
}

test('登录后立刻切换语言会收起原语言的提示，下一条提示仍正常显示', async t => {
  const vite = await portalServer(t)
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { portalApi } = await vite.ssrLoadModule('/src/api/client.js')
  for (const method of ['getModelApiBase', 'getSiteSettings', 'getPublicSettings', 'listAnnouncements', 'unreadInboxCount']) {
    t.mock.method(portalApi, method, async () => undefined)
  }
  Object.assign(window, { addEventListener() {}, removeEventListener() {} })
  const view = (await vite.ssrLoadModule('/src/App.vue')).default
  let shell
  const app = createRenderer({ createComment: () => ({}), insert() {}, remove() {} }).createApp({
    ...view,
    setup(props, context) {
      shell = proxyRefs(view.setup(props, context))
      return () => null
    },
  })
  app.provide(ssrContextKey, {})
  app.mount({})
  try {
    shell.showToast('欢迎回来')
    assert.equal(shell.toast.text, '欢迎回来')
    language.setLocale('en')
    await nextTick()
    assert.equal(shell.toast, null)
    shell.showToast('Copied')
    assert.equal(shell.toast.text, 'Copied')
  } finally {
    app.unmount()
  }
})

test('演示团队名称随语言切换时保留联系方式草稿，仅用户或绑定信息变化时重置', async t => {
  const vite = await portalServer(t)
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { createDemoState } = await vite.ssrLoadModule('/src/api/demoData.js')
  const user = reactive(createDemoState().me)
  const view = (await vite.ssrLoadModule('/src/views/SettingsView.vue')).default
  // SSR alone skips non-immediate watchers. Mount the real setup with an empty render target.
  let form
  const app = createRenderer({ createComment: () => ({}), insert() {}, remove() {} }).createApp({
    ...view,
    setup(props, context) {
      form = view.setup(props, context).form
      return () => null
    },
  }, { user })
  app.provide(ssrContextKey, {})
  app.mount({})
  t.after(() => app.unmount())
  const name = user.teams[0].name
  const draft = { email: 'draft@example.invalid', phone: '+12345', emailCode: '123' }
  Object.assign(form, draft)
  language.setLocale('en')
  await nextTick()
  assert.notEqual(user.teams[0].name, name)
  assert.deepEqual(form, draft)
  user.email = 'saved@example.invalid'
  await nextTick()
  assert.equal(form.email, user.email)
  assert.equal(form.emailCode, '')
})

test('英文门户各视图可直接渲染，切换语言保留注册与 Playground 草稿及业务时区', async t => {
  const vite = await portalServer(t)
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  language.setLocale('en')
  const { session } = await vite.ssrLoadModule('/src/api/client.js')
  session.user = { login: 'user', teams: [] }
  session.timeZone = 'Asia/Shanghai'
  const team = { id: 'a', name: 'Team', models: ['channel/model'], billingMode: 'PREPAID' }
  async function render(path, props) {
    const view = (await vite.ssrLoadModule('/src/' + path)).default
    let page
    const html = await renderToString(createSSRApp({
      ...view,
      setup(properties, context) {
        const bindings = view.setup(properties, context)
        page = proxyRefs(bindings)
        return bindings
      },
    }, props))
    // The language button always names its target language in that language.
    const chineseAt = Array.from(html.replaceAll('>中文</span>', '></span>')).findIndex(containsChinese)
    assert.equal(chineseAt, -1, path + ' ' + html.slice(Math.max(0, chineseAt - 30), chineseAt + 30))
    return page
  }
  let playground
  for (const file of readdirSync(join(root, 'src/views'))) {
    if (!file.endsWith('.vue')) continue
    const props = file === 'SettingsView.vue' ? { team, user: session.user } : { team }
    const page = await render('views/' + file, props)
    if (file === 'PlaygroundView.vue') playground = page
  }
  const auth = await render('components/AuthModal.vue', { siteName: 'Zooway' })
  auth.authTab = 'register'
  auth.regForm.email = 'unfinished'
  await auth.submitRegister()
  assert.equal(auth.regError, 'Enter a valid email address.')
  Object.assign(playground.form, { publicModel: 'channel/model', userPrompt: '草稿', systemPrompt: '' })
  language.setLocale('zh-CN')
  assert.equal(auth.regError, '请输入有效邮箱')
  assert.equal(auth.authTab, 'register')
  assert.equal(auth.regForm.email, 'unfinished')
  assert.equal(playground.form.publicModel, 'channel/model')
  assert.equal(playground.form.userPrompt, '草稿')
  assert.equal(playground.form.systemPrompt, '')
  assert.equal(session.timeZone, 'Asia/Shanghai')
})
