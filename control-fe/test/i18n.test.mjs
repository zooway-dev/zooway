import assert from 'node:assert/strict'
import { readFileSync, readdirSync } from 'node:fs'
import { after, before, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { NodeTypes, parse as parseHtml } from '@vue/compiler-dom'
import vue from '@vitejs/plugin-vue'
import { createServer } from 'vite'
import { proxyRefs } from 'vue'
import { createSSRApp } from './ssrApp.mjs'
import { babelParse, compileTemplate, parse, walk } from 'vue/compiler-sfc'
import { renderToString } from 'vue/server-renderer'
import { createAccountsApi } from '../src/api/accounts.js'
import { createControlDemoState } from '../src/api/demoData.js'
import { createHttp } from '../src/api/http.js'
import { english } from '../src/i18n/en.js'
import { demoEnglish } from '../src/i18n/demo.js'
import { initialLocale, locale, setLocale, tr } from '../src/i18n/index.js'
import { bailianRegions, selectBailianRegion } from '../src/utils/bailian.js'
import { formatChargeMoney, formatExactDecimal, formatSummaryMoney } from '../src/utils/format.js'

const sourceRoot = new URL('../src/', import.meta.url)
const hasHan = text => [...text].some(char => char >= '一' && char <= '鿿')

function hasButton(html, label) {
  const content = node => node.type === NodeTypes.TEXT ? node.content : (node.children ?? []).map(content).join('')
  const matches = node => node.tag === 'button'
    ? node.props.some(prop => prop.name === 'type' && prop.value?.content === 'button') && content(node).trim() === label
    : node.children?.some(matches)
  return matches(parseHtml(html))
}

// Treat numbered slots and examples like {index} as tokens. Ignore JSON braces.
function slots(text) {
  const found = []
  for (const part of text.split('{').slice(1)) {
    const end = part.indexOf('}')
    if (end <= 0) continue
    const key = part.slice(0, end)
    if ([...key].every(c => c === '_' || c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z')) found.push(key)
  }
  return found.sort()
}

function scriptParts(file) {
  const source = readFileSync(new URL(file, sourceRoot), 'utf8')
  if (file.endsWith('.js')) return [source]
  const { descriptor: { script, scriptSetup, template } } = parse(source, { filename: file })
  const code = template && compileTemplate({ source: template.content, id: 'test', filename: file }).code
  return [script?.content, scriptSetup?.content, code].filter(Boolean)
}

function collectKeys(file, code, keys) {
  const calls = ['tr', 'sampleLabel']
  walk(babelParse(code, { sourceType: 'module' }), {
    enter(node, parent) {
      if (node.type === 'CallExpression' && calls.includes(node.callee.name ?? node.callee.property?.name)) {
        const [key, ...args] = node.arguments
        assert.equal(key.type, 'StringLiteral', file)
        const numbers = slots(key.value).filter(value => Number.isInteger(Number(value)))
        assert.deepEqual([...new Set(numbers)], args.map((_, i) => String(i)).sort(), key.value)
        keys.add(key.value)
        return
      }
      const value = node.type === 'TemplateElement' ? node.value.raw : node.type === 'StringLiteral' && node.value
      if (!value || !hasHan(value)) return
      if (parent.callee?.name === '_createCommentVNode') return
      assert.equal(parent?.arguments?.[0], node, file + ' untranslated ' + value)
      assert.ok(calls.includes(parent.callee.name ?? parent.callee.property?.name), file + ' untranslated ' + value)
    },
  })
}

test('业务词典逐键归属唯一，合并后保留所有中英原文，实机不引入演示词条', async t => {
  const domains = new URL('i18n/en/', sourceRoot)
  const entries = new Map()
  const owners = new Map()
  for (const file of readdirSync(domains).filter(name => name.endsWith('.js'))) {
    // Inspect the literal before JavaScript silently overwrites a duplicate in the same file.
    const source = readFileSync(new URL(file, domains), 'utf8')
    const tree = babelParse(source, { sourceType: 'module' })
    const dictionary = tree.program.body.find(node => node.type === 'ExportDefaultDeclaration')?.declaration
    assert.equal(dictionary?.type, 'ObjectExpression', file)
    for (const property of dictionary.properties) {
      assert.equal(property.key?.type, 'StringLiteral', file)
      assert.equal(property.value?.type, 'StringLiteral', file)
      const key = property.key.value
      assert.ok(!entries.has(key), `${key} · ${owners.get(key)} / ${file}`)
      owners.set(key, file)
      entries.set(key, property.value.value)
    }
  }
  assert.deepEqual(Object.fromEntries(entries), english)
  const before = Object.getOwnPropertyDescriptor(globalThis, '__DEMO_BUILD__')
  t.after(() => {
    if (before) Object.defineProperty(globalThis, '__DEMO_BUILD__', before)
    else delete globalThis.__DEMO_BUILD__
  })
  globalThis.__DEMO_BUILD__ = false
  const { english: live } = await import('../src/i18n/en.js?live')
  const liveEntries = [...entries].filter(([key]) => owners.get(key) !== 'demoOnly.js')
  assert.ok(liveEntries.length < entries.size)
  assert.deepEqual(Object.fromEntries(liveEntries), live)
})

test('中英文词典与实机和演示中的中文源文案逐项对应，不漏译、无空值且占位符一致', () => {
  const live = new Set()
  const demo = new Set()
  const fixtures = new Set(['api/demoData.js', 'api/storageDemo.js', 'api/allocationDemo.js'])
  for (const path of readdirSync(sourceRoot, { recursive: true })) {
    const file = path.replaceAll('\\', '/')
    if (file.startsWith('i18n/') && file !== 'i18n/demoHints.js') continue
    if (!file.endsWith('.js') && !file.endsWith('.vue')) continue
    for (const code of scriptParts(file)) collectKeys(file, code, fixtures.has(file) ? demo : live)
  }
  assert.deepEqual(new Set(Object.keys(english)), live)
  assert.deepEqual(new Set(Object.keys(demoEnglish)), new Set([...demo].filter(key => !live.has(key))))
  for (const [source, translation] of Object.entries({ ...english, ...demoEnglish })) {
    assert.ok(source.trim() && translation.trim(), source)
    assert.ok(!hasHan(translation), source)
    assert.deepEqual(slots(translation), slots(source), source)
  }
})

test('手动语言优先于浏览器偏好，默认中文，存储不可用时允许在当前页面切换', () => {
  const browser = { navigator: { languages: ['fr', 'en-GB', 'zh-CN'] } }
  assert.equal(initialLocale(browser), 'en')
  browser.localStorage = { getItem: () => 'zh-CN' }
  assert.equal(initialLocale(browser), 'zh-CN')
  browser.localStorage.getItem = () => { throw new Error('disabled') }
  assert.equal(initialLocale(browser), 'en')
  assert.equal(initialLocale({ navigator: { language: 'zh-HK' } }), 'zh-CN')
  assert.equal(initialLocale(), 'zh-CN')
  setLocale('en')
  assert.equal(localStorage.getItem('zooway.locale'), 'en')
  setLocale('unsupported')
  assert.equal(locale.value, 'en')
  setLocale('zh-CN')
})

test('切换语言保持金额、占位符中的模型别名和环境变量名原文', () => {
  const amounts = () => [formatSummaryMoney('0.004', 'CNY'), formatChargeMoney('0.00006350', 'USD'), formatExactDecimal('0.00006350', 'USD')]
  const before = amounts()
  setLocale('en')
  assert.deepEqual(amounts(), before)
  assert.equal(tr('采购 {0} · 对客 {1}', '0.00006350', 'vendor/模型-{0}'), 'Cost 0.00006350 · Price vendor/模型-{0}')
  assert.equal(tr('Bearer ${{0}} (由 Protocol 注入)', 'MODEL_KEY'), 'Bearer ${MODEL_KEY} (injected by Protocol)')
  setLocale('zh-CN')
})

test('演示会话切换语言只更新预置展示值，保留手改文案及所有 ID', () => {
  const { adminSession } = createHttp({ createControlDemoState })
  const { vendors, models } = adminSession.demo
  const ids = models.map(item => item.id)
  assert.equal(vendors[0].name, '深度求索 DeepSeek')
  vendors[1].name = '阿里巴巴'
  setLocale('en')
  assert.equal(vendors[0].name, 'DeepSeek')
  assert.equal(vendors[1].name, '阿里巴巴')
  assert.deepEqual(models.map(item => item.id), ids)
  assert.ok(adminSession.demo.analytics.filterOptions.keys.every(key => !hasHan(key.name)))
  setLocale('zh-CN')
  assert.equal(vendors[0].name, '深度求索 DeepSeek')
})

test('切换语言后变更百炼地域时，只替换系统建议的供应商名称', () => {
  setLocale('zh-CN')
  const form = { name: '' }
  selectBailianRegion(form, bailianRegions[0])
  const original = form.name
  setLocale('en')
  assert.equal(form.name, original)
  selectBailianRegion(form, bailianRegions[1])
  assert.ok(form.name.includes('Singapore'))
  form.name = '自定义'
  setLocale('zh-CN')
  selectBailianRegion(form, bailianRegions[0])
  assert.equal(form.name, '自定义')
})

test('登录、授权 API、文件下载和匿名站点设置均携带当前语言', async t => {
  const languages = []
  t.mock.method(globalThis, 'fetch', async (_path, init) => {
    languages.push(init.headers['Accept-Language'])
    return Response.json({ code: 200, data: {}, message: '' })
  })
  const http = createHttp(null)
  const api = createAccountsApi(http, null)
  for (const lang of ['en', 'zh-CN']) {
    setLocale(lang)
    await api.loginOperator('user', '')
    await http.liveRequest('/auth/session', { token: 'fixture' })
    await http.liveDownload('/usage.csv')
    await api.getPublicSiteSettings()
  }
  assert.deepEqual(languages, ['en', 'en', 'en', 'en', 'zh-CN', 'zh-CN', 'zh-CN', 'zh-CN'])
})

let vite
before(async () => {
  const values = new Map([['llm_control_mode', 'live']])
  globalThis.localStorage = { getItem: key => values.get(key), setItem: (key, value) => values.set(key, value) }
  globalThis.sessionStorage = { getItem: () => '' }
  globalThis.window = { localStorage, navigator: { userAgent: '' }, location: { origin: 'https://fixture.invalid', hash: '#/catalog' }, addEventListener() {}, removeEventListener() {} }
  globalThis.document = { documentElement: {}, querySelector: () => null, addEventListener() {}, removeEventListener() {} }
  vite = await createServer({
    root: fileURLToPath(new URL('..', import.meta.url)), configFile: false, envDir: false, plugins: [vue()], resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    server: { middlewareMode: true, hmr: false, ws: false, watch: null }, optimizeDeps: { noDiscovery: true },
  })
})
after(async () => vite?.close())

async function render(path, prepare, props = {}) {
  const view = (await vite.ssrLoadModule(path)).default
  let page
  const html = await renderToString(createSSRApp({
    ...view,
    setup(props, context) {
      const bindings = view.setup(props, context)
      page = proxyRefs(bindings)
      prepare?.(page)
      return bindings
    },
  }, props))
  return { page, html }
}

test('未登录的语言切换同步初始化和导航文案，保留登录草稿与业务时区', async () => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { adminSession } = await vite.ssrLoadModule('/src/api/client.js')
  adminSession.timeZone = 'Asia/Singapore'
  language.setLocale('en')
  const { page, html } = await render('/src/App.vue')
  assert.ok(html.includes('language-switch') && html.includes('Initial setup') && html.includes('Admin username'))
  assert.equal(page.scopeLabels.catalog, 'Models & routing')
  page.loginForm.login = '管理员 a'
  page.bootstrapForm.login = 'user-admin'
  language.setLocale('zh-CN')
  assert.equal(page.scopeLabels.catalog, '模型与路由')
  assert.equal(page.loginForm.login, '管理员 a')
  assert.equal(page.bootstrapForm.login, 'user-admin')
  assert.equal(adminSession.timeZone, 'Asia/Singapore')
})

test('后台登录后右侧首项为语言开关，模型管理和企业目录使用独立的中英文菜单名', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { adminSession } = await vite.ssrLoadModule('/src/api/client.js')
  const { signedIn, permissions } = adminSession
  t.after(() => {
    Object.assign(adminSession, { signedIn, permissions })
    language.setLocale('zh-CN')
  })
  Object.assign(adminSession, { signedIn: true, permissions: ['catalog', 'security'] })
  for (const [lang, models, identity] of [
    ['zh-CN', '模型接入管理', '统一登录身份源'],
    ['en', 'Model onboarding', 'Identity providers'],
  ]) {
    language.setLocale(lang)
    const { html } = await render('/src/App.vue')
    const actions = html.split('class="topbar-right"')[1].split('</header>')[0]
    let firstAction = actions.slice(actions.indexOf('>') + 1).trimStart()
    while (firstAction.startsWith('<!--')) firstAction = firstAction.slice(firstAction.indexOf('-->') + 3).trimStart()
    assert.ok(firstAction.startsWith('<button') && firstAction.split('</button>')[0].includes('language-switch'))
    assert.ok(actions.includes('topbar-env') && actions.includes('topbar-user'))
    assert.ok(html.includes(models) && html.includes(identity), lang)
  }
})

test('模型与厂商表单按字段提示自定义内容保留原文', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  t.after(() => language.setLocale('zh-CN'))
  const props = { data: { models: [], vendors: [], publications: [], providers: [], endpoints: [] }, loadAll: async () => {} }
  for (const [lang, modelHint, vendorHint] of [
    ['zh-CN', '自定义的字段在所有语言下都显示你填写的原文。', '自定义名称在所有语言下均按原文显示。'],
    ['en', 'Any field you customize appears as entered in every language.', 'Custom names appear as entered in every language.'],
  ]) {
    language.setLocale(lang)
    const edit = kind => render('/src/components/catalog/CatalogEditor.vue', view => { view.editorKind = kind }, props)
    const model = await edit('models')
    const vendor = await edit('vendors')
    assert.ok(model.html.includes(modelHint) && !model.html.includes(vendorHint))
    assert.equal(model.html.split('aria-describedby="model-language-hint"').length - 1, 2)
    assert.ok(vendor.html.includes(vendorHint) && vendor.html.includes('aria-describedby="vendor-language-hint"'))
  }
})

test('调试台的默认提示跟随语言，手工输入、清空、模型别名和输出上限保留原值', async () => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  language.setLocale('zh-CN')
  const { page } = await render('/src/views/PlaygroundOpsView.vue')
  assert.ok(hasHan(page.form.prompt))
  language.setLocale('en')
  assert.ok(page.form.prompt && !hasHan(page.form.prompt))
  page.form.prompt = '自定义 {0}'
  page.form.publicModel = 'vendor/path-A'
  page.form.maxTokens = '240'
  language.setLocale('zh-CN')
  assert.equal(page.form.prompt, '自定义 {0}')
  assert.equal(page.form.publicModel, 'vendor/path-A')
  assert.equal(page.form.maxTokens, '240')
  page.form.prompt = ''
  language.setLocale('en')
  assert.equal(page.form.prompt, '')
})

test('模型与渠道的新增操作归属当前页签，审计只读用户只能筛选与刷新', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { adminSession } = await vite.ssrLoadModule('/src/api/client.js')
  const previous = adminSession.permissions
  const originalLocale = language.locale.value
  t.after(() => {
    adminSession.permissions = previous
    language.setLocale(originalLocale)
  })
  const toolbar = async () => {
    const { html } = await render('/src/views/CatalogView.vue', view => { view.tab = 'models' })
    const head = html.indexOf('class="page-head"')
    const start = html.indexOf('class="catalog-actions"')
    const table = html.indexOf('class="table-wrap"')
    assert.ok(!html.includes('catalog-tabs'))
    assert.ok(head >= 0 && head < start && start < table)
    return html.slice(start, table)
  }
  for (const [locale, add, refresh] of [['zh-CN', '新增模型', '刷新'], ['en', 'Add Model', 'Refresh']]) {
    language.setLocale(locale)
    adminSession.permissions = ['catalog']
    assert.ok((await toolbar()).includes(add))
    adminSession.permissions = ['audit']
    const readOnly = await toolbar()
    assert.ok(readOnly.includes(refresh) && readOnly.includes('search-input'))
    assert.ok(!readOnly.includes('btn-primary'))
  }
})

test('五类模型与渠道列表按实际权限显示查看或编辑，审计员弹窗不能提交', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { adminSession, controlApi } = await vite.ssrLoadModule('/src/api/client.js')
  const previous = { mode: adminSession.mode, permissions: adminSession.permissions }
  const originalLocale = language.locale.value
  t.after(() => { Object.assign(adminSession, previous); language.setLocale(originalLocale) })
  adminSession.mode = 'live'
  const kinds = ['publications', 'endpoints', 'models', 'providers', 'vendors']
  const data = Object.fromEntries(kinds.map(kind => [kind, []]))
  const row = { id: 'example', name: 'Example', publicModel: 'example', modelId: 'example', protocols: [] }
  const save = t.mock.method(controlApi, 'saveCatalog', async () => {})
  for (const [lang, view, edit, close] of [['zh-CN', '查看', '编辑', '关闭'], ['en', 'View', 'Edit', 'Close']]) {
    language.setLocale(lang)
    for (const kind of kinds) {
      const list = () => render('/src/views/CatalogView.vue', page => {
        page.tab = kind
        page.paged = [row]
      })
      adminSession.permissions = ['audit']
      const { html } = await list()
      assert.ok(html.includes('lucide-eye') && html.includes(`>${view}</span>`), kind)
      assert.ok(!html.includes('lucide-pencil') && !html.includes(`>${edit}</span>`), kind)
      const dialog = await render('/src/components/catalog/CatalogEditor.vue', page => {
        page.editorKind = kind
        page.editorIsNew = false
      }, { data, loadAll: async () => {} })
      assert.ok(dialog.page.editorTitle.startsWith(view))
      assert.ok(dialog.html.includes('<fieldset class="editor-fields" disabled'))
      assert.ok(hasButton(dialog.html, close) && !dialog.html.includes('type="submit"'))
      await dialog.page.saveEditor()
      adminSession.permissions = ['catalog']
      const editor = await list()
      assert.ok(editor.html.includes('lucide-pencil') && editor.html.includes(`>${edit}</span>`), kind)
    }
  }
  assert.equal(save.mock.calls.length, 0)
})

test('英文模型列表展示只读译名，编辑与保存只提交原始值和手改字段', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { adminSession, controlApi } = await vite.ssrLoadModule('/src/api/client.js')
  adminSession.permissions = ['catalog']
  language.setLocale('en')
  const row = { id: 'model-a', displayName: '原始名称', vendorId: 'manufacturer', vendorName: '厂商名称', description: '手工简介',
    localized: { displayName: 'English name', vendorName: 'English vendor' } }
  const { html } = await render('/src/views/CatalogView.vue', view => {
    view.tab = 'models'
    view.paged = [row]
  })
  assert.ok(html.includes('English name') && html.includes('English vendor'))
  t.mock.method(controlApi, 'listCatalog', async () => [])
  const save = t.mock.method(controlApi, 'saveCatalog', async () => {})
  const { page } = await render('/src/components/catalog/CatalogEditor.vue', null, {
    data: { models: [], vendors: [], publications: [], providers: [], endpoints: [] }, loadAll: async () => {},
  })
  await page.openEdit('models', row)
  assert.equal(page.modelForm.displayName, '原始名称')
  page.modelForm.description = '自定义原文'
  language.setLocale('zh-CN')
  await page.saveEditor()
  const [kind, id, payload] = save.mock.calls[0].arguments
  assert.equal(kind, 'models')
  assert.equal(id, 'model-a')
  assert.equal(payload.displayName, row.displayName)
  assert.equal(payload.description, '自定义原文')
  assert.equal('localized' in payload, false)
})

test('切换语言通过规则 ID 导航，不按告警正文或厂商名推测目标页', async () => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { page } = await render('/src/views/AlertsView.vue')
  for (const lang of ['zh-CN', 'en']) {
    language.setLocale(lang)
    const route = ruleId => page.resolveAlertAction({ ruleId, summary: 'Batch reporting deadline · 余额' }).route
    assert.equal(route('rule-batch-timeout'), 'analytics')
    assert.equal(route('rule-media-timeout'), 'analytics')
    assert.equal(route('rule-netty'), 'cluster')
    assert.equal(route('rule-margin'), 'cost')
    assert.equal(route('rule-runway'), 'billing')
    assert.equal(route('rule-provider-credential'), 'catalog')
  }
})

test('切换报价语言沿用同一时点、渠道别名与原生费项精度，不重新选择团队或重置草稿', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { controlApi, adminSession } = await vite.ssrLoadModule('/src/api/client.js')
  const previous = adminSession.permissions
  t.after(() => { adminSession.permissions = previous })
  adminSession.permissions = ['pricing']
  const preview = t.mock.method(controlApi, 'pricingPreview', async ({ teamId }) => ({ teamId, models: [] }))
  language.setLocale('zh-CN')
  const { page } = await render('/src/components/PricingPreview.vue')
  await page.refreshQuoteLanguage()
  assert.equal(preview.mock.callCount(), 0)
  const input = {
    teamA: 'team-a', publicModel: 'vendor/alias', businessId: 'group A', api: 'openai-audio-speech',
    meter: 'native', unit: 'audioInput', quantity: '0.00007620',
  }
  Object.assign(page.form, input)
  assert.ok(hasHan(page.units.audioInput))
  await page.simulate()
  language.setLocale('en')
  const previousQuote = page.results[0]
  const refreshing = page.refreshQuoteLanguage()
  assert.equal(page.pending, true)
  assert.equal(page.results[0], previousQuote)
  await refreshing
  assert.ok(page.units.audioInput && !hasHan(page.units.audioInput))
  assert.equal(preview.mock.callCount(), 2)
  const [first] = preview.mock.calls[0].arguments
  assert.ok(first.at)
  assert.equal(first.quantity, input.quantity)
  assert.equal(first.teamId, input.teamA)
  assert.equal(first.publicModel, input.publicModel)
  assert.deepEqual(preview.mock.calls[1].arguments, [first])
  for (const [key, value] of Object.entries(input)) assert.equal(page.form[key], value)
  assert.equal(page.form.at, '')
})

test('成本分析切换语言重读同一币种和区间，保留已填但未提交的筛选条件和页码', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { controlApi } = await vite.ssrLoadModule('/src/api/client.js')
  const window = { from: '2026-12-11T16:00:00Z', to: '2026-12-18T16:00:00Z', currency: 'USD' }
  const get = t.mock.method(controlApi, 'getCostAnalytics', async () => ({ supported: true, data: window }))
  language.setLocale('zh-CN')
  const { page } = await render('/src/views/CostAnalyticsView.vue')
  page.teamId = 'team-a'
  page.publicModel = 'vendor/alias'
  await page.load()
  page.teamId = 'team-b'
  page.publicModel = 'draft'
  page.subPage = 2
  language.setLocale('en')
  await page.load(true)
  assert.equal(get.mock.callCount(), 2)
  const [filters] = get.mock.calls[1].arguments
  assert.deepEqual(filters, { ...get.mock.calls[0].arguments[0], ...window })
  assert.equal(filters.teamId, 'team-a')
  assert.equal(filters.publicModel, 'vendor/alias')
  assert.equal(page.teamId, 'team-b')
  assert.equal(page.publicModel, 'draft')
  assert.equal(page.subPage, 2)
  assert.equal(page.pendingFilter, true)
})

test('预付 Batch 准入按稳定字段展示双语原因，保留未知字段、诊断原文和请求参数', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { controlApi } = await vite.ssrLoadModule('/src/api/client.js')
  const result = { ready: false, missingFields: ['team.wallet', 'sale.currency', 'future.field'],
    reasons: { 'team.wallet': 'original', 'sale.currency': 'source', 'future.field': 'future reason' } }
  const api = t.mock.method(controlApi, 'getPrepaidBatch', async () => result)
  const path = '/src/components/catalog/ChannelOperations.vue'
  const props = { tab: 'prepaidBatch', data: { publications: [], endpoints: [] } }
  language.setLocale('zh-CN')
  const { page, html } = await render(path, view => { view.pbResult = result }, props)
  assert.ok(html.includes('请配置团队预付钱包。') && html.includes('团队对客价与预付钱包必须使用相同币种。'))
  assert.ok(html.includes('future reason') && html.includes('original'))
  language.setLocale('en')
  const english = await render(path, view => { view.pbResult = result }, props)
  assert.ok(english.html.includes('Configure the prepaid team wallet.'))
  Object.assign(page.pbForm, { teamId: 'team', publicModel: 'path/alias', endpointId: 'endpoint' })
  await page.prepaidBatch('check')
  assert.deepEqual(api.mock.calls[0].arguments, ['team', 'path/alias', 'endpoint'])
  assert.equal(page.pbResult.reasons['sale.currency'], 'source')
})

test('预付 Batch 授权通过查询参数发送发布名和接入点，保存与撤销后只回读一次', async t => {
  const { adminSession } = await vite.ssrLoadModule('/src/api/client.js')
  const { setLocale } = await vite.ssrLoadModule('/src/i18n/index.js')
  const target = { teamId: 'team', publicModel: '模型/alias+A & ?#', endpointId: 'edge/+%&=' }
  adminSession.catalogToken = 'fixture'
  adminSession.permissions = ['catalog']
  setLocale('en')
  const calls = []
  let enabled = false
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    calls.push({ path, init })
    if (init.method !== 'GET') enabled = init.method === 'PUT'
    const data = init.method === 'GET' ? { ...target, enabled, ready: true, reasons: {} } : null
    return Response.json({ code: 200, message: '', data })
  })
  const { page } = await render('/src/components/catalog/ChannelOperations.vue', null,
    { tab: 'prepaidBatch', data: { publications: [], endpoints: [] } })
  Object.assign(page.pbForm, target)
  await page.prepaidBatch('enable')
  assert.equal(page.pbResult.enabled, true)
  await page.prepaidBatch('disable')
  assert.equal(page.pbResult.enabled, false)
  assert.deepEqual(calls.map(({ init }) => init.method), ['PUT', 'GET', 'DELETE', 'GET'])
  for (const { path, init } of calls) {
    const url = new URL(path, 'https://fixture.invalid')
    assert.equal(url.pathname, '/admin/v1/api/catalog/prepaid-batch/team')
    assert.equal(url.hash, '')
    assert.deepEqual([...url.searchParams], [['publicModel', target.publicModel], ['endpointId', target.endpointId]])
    assert.equal(init.body, undefined)
    assert.equal(init.headers['Accept-Language'], 'en')
    assert.equal(init.headers.Authorization, 'Bearer fixture')
  }
})

test('切换语言只更新已请求的体检预估，保留在途选择，迟到旧报价不能覆盖新报价', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { adminSession, controlApi } = await vite.ssrLoadModule('/src/api/client.js')
  adminSession.permissions = ['catalog']
  language.setLocale('zh-CN')
  const { page } = await render('/src/views/CatalogView.vue')
  const pending = []
  const calls = t.mock.method(controlApi, 'estimateEndpointProbe', (endpointId, protocol, publicModel) =>
    new Promise(resolve => {
      const spec = language.locale.value
      pending.push(() => resolve({ estimate: { endpointId, protocol, publicModel, spec } }))
    }))
  const paid = t.mock.method(controlApi, 'runEndpointProbe', async () => {})
  page.openProbeModal({ id: 'channel', protocols: ['dashscope-video'] })
  await page.refreshProbeLanguage()
  assert.equal(calls.mock.callCount(), 0)
  const first = page.previewProbe('alias/video')
  language.setLocale('en')
  // SSR disposes watchers once the HTML has been rendered.
  const translated = page.refreshProbeLanguage()
  pending[1]()
  await translated
  pending[0]()
  await first
  assert.equal(page.probePlan.estimate.spec, 'en')
  language.setLocale('zh-CN')
  const restored = page.refreshProbeLanguage()
  assert.equal(page.probePlan, null)
  pending[2]()
  await restored
  assert.equal(page.probePlan.estimate.spec, 'zh-CN')
  assert.deepEqual(calls.mock.calls.map(call => call.arguments[2]), Array(3).fill('alias/video'))
  assert.equal(paid.mock.callCount(), 0)
})

test('目录同步历史只更新失败摘要，保留分页、确认状态与编辑草稿', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { controlApi, adminSession } = await vite.ssrLoadModule('/src/api/client.js')
  adminSession.mode = 'live'
  language.setLocale('zh-CN')
  const { page } = await render('/src/views/IdentityDirectoryView.vue')
  const zh = '此目录操作未经授权。'
  const en = 'Directory operation was not authorized.'
  page.activeSourceId = 'local-idp'
  page.runs = Array.from({ length: 21 }, (_, i) => ({ runId: String(i), errorSummary: i === 20 ? zh : '' }))
  page.runsHasMore = true
  page.runDetail = { sourceId: 'local-idp', runId: '20', errorSummary: zh }
  page.editor = { open: true }
  page.panel = 'run'
  page.confirmChecked = true
  page.srcForm.id = 'unsaved'
  const list = t.mock.method(controlApi, 'listDirectoryRuns', async () => [{ runId: '20', errorSummary: en }])
  const detail = t.mock.method(controlApi, 'getDirectoryRunDetail', async () => ({ errorSummary: en }))
  language.setLocale('en')
  await page.refreshRunSummaries('en')
  assert.equal(list.mock.callCount(), 1)
  assert.deepEqual(list.mock.calls[0].arguments, ['local-idp', { size: 20, before: '19' }])
  assert.deepEqual(detail.mock.calls[0].arguments, ['local-idp', '20'])
  assert.equal(page.runs[20].errorSummary, en)
  assert.equal(page.runDetail.errorSummary, en)
  assert.equal(page.runs.length, 21)
  assert.equal(page.runsHasMore, true)
  assert.equal(page.confirmChecked, true)
  assert.equal(page.srcForm.id, 'unsaved')
})

test('六大拆分视图按子页签渲染独立标题与精简局部页签，内部自建模式启用默认分摊与后付不限额', async t => {
  const language = await vite.ssrLoadModule('/src/i18n/index.js')
  const { adminSession } = await vite.ssrLoadModule('/src/api/client.js')
  const prev = {
    mode: adminSession.mode,
    permissions: [...adminSession.permissions],
    sitePreset: adminSession.sitePreset,
    locale: language.locale.value,
  }
  t.after(() => {
    adminSession.mode = prev.mode
    adminSession.permissions = prev.permissions
    adminSession.sitePreset = prev.sitePreset
    language.setLocale(prev.locale)
  })
  adminSession.mode = 'live'
  adminSession.permissions = ['catalog', 'accounts', 'pricing', 'finance', 'security', 'audit', 'operations']
  language.setLocale('zh-CN')

  // 1. CatalogView: all 8 tabs resolve cleanly, no top tab bar, discovery showImport jumps to import
  for (const [tabId, title] of [
    ['publications', '模型发布'],
    ['endpoints', '接入模型'],
    ['models', '模型型号'],
    ['providers', '供应商'],
    ['vendors', '模型厂商'],
    ['health', '渠道健康与冷却'],
    ['import', '批量导入'],
    ['prepaidBatch', 'Kimi 预付 Batch'],
  ]) {
    const { page, html } = await render('/src/views/CatalogView.vue', null, { initialFilter: { tab: tabId } })
    assert.equal(page.tab, tabId)
    assert.ok(html.includes(title) && !html.includes('catalog-tabs'), tabId)
  }
  const cat = await render('/src/views/CatalogView.vue', null, { initialFilter: { tab: 'providers' } })
  cat.page.showImport()
  assert.equal(cat.page.tab, 'import')

  // 2. PricingView: all 7 tabs, static CTA labels, no automatic resale for departments.
  adminSession.sitePreset = 'full'
  for (const [tabId, title, cta] of [
    ['cards', '价目卡', '发布价目卡'],
    ['endpoints', '采购与对客定价', '绑定接入点价格'],
    ['models', '模型发布报价策略', '发布模型报价'],
    ['groups', '客户组折扣', '发布客户组折扣'],
    ['teams', '团队合同条款', '发布团队合同'],
    ['prepaidMedia', '媒体预扣上界', '新增预扣上界'],
    ['sync', '上游盯价同步', ''],
  ]) {
    const { page, html } = await render('/src/views/PricingView.vue', null, { initialFilter: { tab: tabId } })
    assert.equal(page.tab, tabId)
    assert.ok(html.includes(title) && !html.includes('pricing-tabs'), tabId)
    if (cta) assert.ok(html.includes(cta), tabId)
  }
  adminSession.sitePreset = 'internal'
  const internalPricing = await render('/src/views/PricingView.vue', null, { initialFilter: { tab: 'endpoints' } })
  assert.ok(internalPricing.html.includes('接入点采购价'))
  internalPricing.page.openPublish()
  assert.equal(internalPricing.page.endpointScheme, 'PURCHASE:CARD')
  assert.ok(internalPricing.html.includes('无需对客报价'))
  internalPricing.page.endpointScheme = 'SALE:COST_PLUS'
  assert.equal(internalPricing.page.endpointForm.mode, 'COST_PLUS')

  // 3. BillingOpsView: pending merges into requests quick filter; zero sub-tabs across all billing views; zero bill lookup on 5 commercial pages
  for (const [tabId, title, hasSubTabs, hasLookup] of [
    ['pending', '全部账单', false, true],
    ['requests', '全部账单', false, true],
    ['holds', '超时冻结', false, true],
    ['reconcile', '供应商对账', false, false],
    ['nativeUsage', '原生用量', false, false],
    ['tasks', '异步任务', false, false],
    ['batches', 'Batch 详情与补查', false, false],
    ['rechargeChannels', '支付设置', false, false],
    ['rechargeOffers', '充值档位', false, false],
    ['rechargeOrders', '充值订单', false, false],
    ['referrals', '邀请返佣', false, false],
    ['checkinPolicy', '签到赠金', false, false],
  ]) {
    const { page, html } = await render('/src/views/BillingOpsView.vue', null, { initialFilter: { tab: tabId } })
    assert.equal(page.tab, tabId === 'holds' ? 'alerts' : tabId === 'pending' ? 'requests' : tabId)
    if (tabId === 'pending') assert.equal(page.reqFilter.pendingOnly, true)
    assert.ok(html.includes(title) && !html.includes('billing-ops-tabs'), tabId)
    assert.equal(html.includes('billing-sub-tabs'), hasSubTabs, tabId)
    assert.equal(html.includes('按 Request ID 单查账单'), hasLookup, tabId)
  }

  // 4. Both roles can create departments. Ordinary commercial credit still requires finance.
  adminSession.sitePreset = 'internal'
  const accInternal = await render('/src/views/AccountsView.vue', null, { initialFilter: { tab: 'teams' } })
  assert.ok(accInternal.html.includes('部门与团队') && !accInternal.html.includes('签约团队与组织 ('))
  accInternal.page.openNewTeam()
  assert.equal(accInternal.page.newTeam.billingMode, 'INTERNAL')
  assert.equal(accInternal.page.newTeamModeOptions.find(row => row.value === 'POSTPAID').disabled, false)
  accInternal.page.onNewTeamModeChange('PREPAID')
  assert.equal(accInternal.page.newTeam.unlimited, false)
  accInternal.page.onNewTeamModeChange('POSTPAID')
  assert.equal(accInternal.page.newTeam.unlimited, false)

  adminSession.permissions = ['accounts']
  const accNoFin = await render('/src/views/AccountsView.vue', null, { initialFilter: { tab: 'teams' } })
  accNoFin.page.openNewTeam()
  assert.equal(accNoFin.page.newTeam.billingMode, 'INTERNAL')
  assert.equal(accNoFin.page.newTeamModeOptions.find(row => row.value === 'POSTPAID').disabled, true)
  assert.equal(accNoFin.page.newTeam.unlimited, false)

  adminSession.sitePreset = 'full'
  adminSession.permissions = ['accounts', 'finance']
  for (const [tabId, title] of [
    ['teams', '签约团队与组织'],
    ['users', '门户用户'],
    ['personalModels', '注册默认模型'],
    ['orgImport', '组织批量导入'],
    ['keyLookup', 'Key 归属与速率排查'],
  ]) {
    const { page, html } = await render('/src/views/AccountsView.vue', null, { initialFilter: { tab: tabId } })
    assert.equal(page.tab, tabId)
    assert.ok(html.includes(title), tabId)
  }

  // 5. IdentityDirectoryView: 2 prop-driven pages, no .tabs bar
  adminSession.permissions = ['security']
  for (const [tabId, title, cta] of [
    ['providers', '统一登录身份源', '登记身份源'],
    ['directory', '目录同步与 SCIM', '新建同步源'],
  ]) {
    const { page, html } = await render('/src/views/IdentityDirectoryView.vue', null, { initialFilter: { tab: tabId } })
    assert.equal(page.activeTab, tabId)
    assert.ok(html.includes(title) && html.includes(cta) && !html.includes('class="tabs"'), tabId)
  }

  // 6. PlatformSettingsView: each sidebar leaf renders its own page without in-page sub-tabs
  adminSession.permissions = ['security', 'audit', 'operations', 'accounts', 'catalog']
  adminSession.sitePreset = 'full'
  for (const [tabId, title] of [
    ['operators', '运维账号与权限'],
    ['audit', '操作审计日志'],
    ['site', '站点白标'],
    ['navigation', '导航与功能'],
    ['mail', '邮件服务'],
    ['turnstile', '人机验证'],
    ['headers', '认证头策略'],
    ['baseUrl', '对外 API 基址'],
    ['prefixes', '系统提示词前缀'],
  ]) {
    const { html } = await render('/src/views/PlatformSettingsView.vue', null, { initialFilter: { tab: tabId } })
    assert.ok(html.includes(title) && !html.includes('settings-tabs') && !html.includes('settings-sub-tabs'), tabId)
  }
  adminSession.sitePreset = 'internal'
  const internalMail = await render('/src/views/PlatformSettingsView.vue', null, { initialFilter: { tab: 'mail' } })
  assert.ok(internalMail.html.includes('邮件服务') && !internalMail.html.includes('settings-sub-tabs'))

  adminSession.permissions = ['catalog']
  const catGateway = await render('/src/views/PlatformSettingsView.vue', null, { initialFilter: { tab: 'headers' } })
  assert.equal(catGateway.page.tab, 'prefixes')
  assert.ok(!catGateway.html.includes('settings-sub-tabs'))
})
