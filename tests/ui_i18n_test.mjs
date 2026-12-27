// Run from either frontend. Resolve the compiler from that app's own locked Vue install.
import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import test from 'node:test'
import { pathToFileURL } from 'node:url'

const require = createRequire(resolve('package.json'))
const { parse, walk, babelParse } = require('vue/compiler-sfc')
const { NodeTypes } = require('@vue/compiler-dom')
const visibleAttributes = new Set(['title', 'placeholder', 'alt', 'label', 'aria-label', 'aria-description', 'aria-valuetext'])
const fields = new Set(['title', 'subtitle', 'label', 'message', 'description', 'placeholder', 'hint', 'tooltip', 'buttonText', 'errorMessage'])
const notices = new Set(['alert', 'confirm', 'prompt', 'Error', 'TypeError', 'RangeError', 'showToast', 'toast', 'notify'])

// Product and protocol names, measured units, wire fields and JVM metrics deliberately
// keep the same spelling in both locales. Never exempt general UI verbs or entire views.
const terms = new Set([
  'API Key|API Keys|ID|Request ID|RequestID|Attempt ID|Batch ID|Key ID|Team UUID|User ID|Client ID|Batch Endpoint ID|Endpoint|Webhook URL|AuthKey',
  'Chat|Messages|Responses|Batch|OpenAI Chat|OpenAI SDK|Bedrock Converse|Gemini|Gemini Native|Images|Video|Realtime|Realtime WS|Realtime WebSocket|Embeddings|Rerank',
  'openai-chat · Chat|openai-responses · Responses|anthropic-messages · Messages|google-gemini · Gemini Native|google-gemini · Gemini|models_dev · models.dev /api.json|openrouter · OpenRouter /api/v1/models',
  'Zooway|Control|Creem|Stripe Checkout|Elasticsearch|Grafana|Kibana|PostgreSQL|CSV|JSON|HTTP|HTTP 404|X-Request-Id|finish:|epoch|eventId|· eventId|owned_by|testMode|providerConcurrencyKey',
  'G1 Eden|G1 Survivor|G1 Old Gen|Heap Used (MiB)|Direct Buffer (MiB)|Arenas|Committed Heap|Direct / Mapped|Direct ByteBuffer|Mapped ByteBuffer|EventLoop|EventLoop Pending Tasks|Netty Heap Pool / Arenas|Heap Arenas|PooledByteBufAllocator ·',
  'BLOCKED|WAITING|TIMED_WAITING|RUNNABLE|ENDPOINT_LIST|FIXED_LIST|CONTRACT_NET|CPU|CPU %|FD|vCPU · Load|RPM|TPM|TTFT|Token|K Token|K Token (× 1024)|Tokens|· Tokens|· Chunk|Top|· P99|KA|MiB|MiB (|Mbps|B|M|L|h|ms|v|· v|/ 1M|CNY|CNY (¥)|USD|USD ($)',
  'admin|SSE|UTC|EN|v1|latest-30m|/actuator/prometheus|GitHub OAuth App Client ID|Linux.do Connect Client ID|DONE|sys|binary|X-Gateway-Endpoint-Id|OK|application/octet-stream|POST /v1/batches',
  '2xx|4xx|4xx / 5xx|5xx|> 1,000 ms|> 2,000 ms|> 5,000 ms|> 10,000 ms',
  'Creem API Key (apiKey)|Stripe Secret Key (secretKey)|Webhook Signing Secret (webhookSecret)|response_format (json_schema)|role: developer|tools / tool_choice|reasoning_effort|max_completion_tokens|stream_options.include_usage',
].flatMap(row => row.split('|')))

function example(text) {
  // Copyable configuration examples in placeholders, not prose.
  return text.startsWith('https://') || text.startsWith('ldaps://') || text.startsWith('{"') || text.startsWith('[{') ||
    text.startsWith('ZOOWAY_') || ['<YOUR_API_KEY>', 'Ov23li...', 'ord_...', 'cs_live_...', 'name@company.com', 'cli_...', 'ding...', 'dingcorp...', 'lgo_...', 'ww...', '0x4AAAAAA...', 'you@company.com',
      'login,permissions,localPasswordEnabled,providerId,externalSubject,adminLoginApproved', 'SCIM_BEARER_TOKEN',
      'FEISHU_APP_SECRET', 'linuxdo-client-id', 'trade_no', 'portal.example.com\nai.example.com',
      'sk-xxxx-key-1\nsk-xxxx-key-2\nsk-xxxx-key-3', 'x-api-key\nx-goog-api-key\nX-Custom-Gateway-Key'].includes(text) ||
    ['admin', '/gateway/', 'uid / sAMAccountName / UPN', 'Enterprise Token Hub', 'LGW', 'MIT / Apache-2.0 / Commercial',
      'PROXY_PASS', 'X-Gateway-Endpoint-Id', 'X-Internal-Tenant, X-Employee-Id, X-Forwarded-For', 'ai-gateway-enterprise/1.0',
      'alipay, wxpay', 'cn=svc-llmgw,dc=corp,dc=local', 'contractTag', 'deepseek-v4-pro, qwen4-max', 'egress-proxy.corp.internal',
      'enterprise-vip', 'feishu-corp / corp-oidc / ad-ldaps', 'feishu-hr / wecom-sync / ad-scim', 'finance@company.com, ops@company.com',
      'gemini-2.5-pro, gemini-2.5-flash', 'groupId', 'growth-tier, enterprise-vip', 'llmgw-portal', 'ou=people,dc=corp,dc=local',
      'primary-chat, backup-chat', 'reasoning, flagship', 'standard-sla', 'standard-sla, batch-enabled', 'v2026.11.5',
      'xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx'].includes(text)
}

function checkSource(source, file) {
  const issues = []
  function check(raw, line, field) {
    const text = raw.trim()
    if (![...text].some(c => c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z')) return
    if (terms.has(text) || field === 'placeholder' && example(text)) return
    issues.push(file + ':' + line + ' ' + field + ' → ' + text.slice(0, 80))
  }

  // Inspect only the value rendered to the user. Conditions, property names,
  // model IDs used for lookups and arguments to tr() are not UI copy.
  function render(expr, field, start) {
    if (!expr) return
    const line = start + expr.loc.start.line - 1
    switch (expr.type) {
      case 'StringLiteral':
        check(expr.value, line, field)
        break
      case 'TemplateLiteral':
        for (const part of expr.quasis) check(part.value.cooked, line, field)
        for (const part of expr.expressions) render(part, field, start)
        break
      case 'CallExpression':
        if (expr.callee.name === 'ref' || expr.callee.name === 'computed') render(expr.arguments[0], field, start)
        break
      case 'ArrowFunctionExpression':
        render(expr.body, field, start)
        break
      case 'ConditionalExpression':
        render(expr.consequent, field, start)
        render(expr.alternate, field, start)
        break
      case 'LogicalExpression':
      case 'BinaryExpression':
        if (['+', '||', '??'].includes(expr.operator)) render(expr.left, field, start)
        if (['+', '||', '??', '&&'].includes(expr.operator)) render(expr.right, field, start)
        break
    }
  }

  function binding(expr, field) {
    const ast = babelParse('(' + expr.content + ')')
    render(ast.program.body[0].expression, field, expr.loc.start.line)
  }

  function template(node, tag) {
    if (node.type === NodeTypes.TEXT && !['code', 'pre', 'kbd'].includes(tag)) check(node.content, node.loc.start.line, 'text')
    if (node.type === NodeTypes.INTERPOLATION) binding(node.content, 'interpolation')
    for (const prop of node.props ?? []) {
      if (prop.type === NodeTypes.ATTRIBUTE && visibleAttributes.has(prop.name) && prop.value)
        check(prop.value.content, prop.loc.start.line, prop.name)
      if (prop.name === 'bind' && visibleAttributes.has(prop.arg?.content) && prop.exp) binding(prop.exp, prop.arg.content)
      if ((prop.name === 'text' || prop.name === 'html') && prop.exp) binding(prop.exp, 'v-' + prop.name)
      if (prop.name === 'on' && prop.exp && prop.exp.content.includes('('))
        script(prop.exp.content, prop.exp.loc.start.line)
    }
    for (const child of node.children ?? []) template(child, node.tag)
  }

  function script(code, start) {
    walk(babelParse(code, { sourceType: 'module' }), {
      enter(node, parent) {
        const name = node.callee?.name ?? node.callee?.property?.name
        if (notices.has(name)) render(node.arguments[0], name, start)
        if (name === 'emit' && node.arguments[0]?.value === 'toast') render(node.arguments[1], 'toast', start)
        if (node.type === 'ObjectProperty') {
          const key = node.key.name ?? node.key.value
          // Keep raw provider errors and the protocol ID shown as its own option label.
          if (key === 'rawError') return this.skip()
          if (key === 'label' && node.value.type === 'StringLiteral') {
            if (parent.properties.some(p => p.key?.name === 'value' && p.value.value === node.value.value)) return
            const model = node.value.value.split(' · ')[0]
            if (file === 'api/demoData.js' && model.includes('-') && !model.includes(' ')) return
          }
          if (fields.has(key)) render(node.value, key, start)
        }
        if (node.type === 'VariableDeclarator' && fields.has(node.id.name)) render(node.init, node.id.name, start)
        if (node.type === 'AssignmentExpression') {
          const target = node.left.property?.name === 'value' ? node.left.object : node.left
          const key = target.name ?? target.property?.name ?? ''
          if (fields.has(key) || key === 'error' || key.endsWith('Error')) render(node.right, key, start)
        }
      },
    })
  }

  if (file.endsWith('.vue')) {
    const { descriptor, errors } = parse(source, { filename: file })
    assert.deepEqual(errors, [], file)
    if (descriptor.template) template(descriptor.template.ast)
    for (const block of [descriptor.script, descriptor.scriptSetup]) if (block) script(block.content, block.loc.start.line)
  } else script(source, 1)
  return issues
}

test('reject standalone English copy and preserve protocol examples and translated expressions', () => {
  const fixture = `<template>
    <button title="Save" @click="showToast('Changed')">Apply</button>
    <span v-text="'Waiting'" />
    <input placeholder="Type a model ID..." />
    <input :placeholder="ok ? 'Enter name' : tr('姓名')" />
    <span>{{ error || 'Failed' }}</span>
    <button aria-label="Copy">{{ tr('复制') }}</button>
    <input placeholder="&lt;YOUR_API_KEY&gt;" />
    <code>POST /v1/batches</code>
  </template><script setup>
    const item = { label: 'Always', id: 'online' }
    const title = computed(() => 'Details')
    const message = ref('Pending')
    showToast('Ready')
    if (bad) throw new Error('Invalid')
  </script>`
  const intercepted = checkSource(fixture, 'Probe.vue').map(x => x.split(' → ')[1])
  assert.deepEqual(intercepted.sort(), ['Apply', 'Always', 'Changed', 'Details', 'Pending', 'Waiting', 'Type a model ID...', 'Copy', 'Enter name', 'Failed', 'Invalid', 'Ready', 'Save'].sort())
  assert.deepEqual(checkSource(`<template><p>{{ status === 'active' ? tr('正常') : remote.message }}</p></template>`, 'Pass.vue'), [])
})

test('customer-facing English literals go through the bilingual dictionary', () => {
  const issues = []
  for (const rootDir of ['src', '../common-fe/src']) {
    for (const path of readdirSync(rootDir, { recursive: true })) {
      const file = path.replaceAll('\\', '/')
      if (rootDir === 'src' && file.startsWith('i18n/') && !file.endsWith('.vue')) continue
      if (rootDir !== 'src' && file === 'i18n.js') continue
      if (!(file.endsWith('.js') || file.endsWith('.vue'))) continue
      const label = rootDir === 'src' ? file : 'common-fe/' + file
      issues.push(...checkSource(readFileSync(join(rootDir, file), 'utf8'), label))
    }
  }
  assert.equal(issues.length, 0, issues.join('\n'))
})

test('common-fe dictionary matches every tr() key used in common-fe/src', async () => {
  const { commonEnglish } = await import(pathToFileURL(resolve('../common-fe/src/i18n.js')).href)
  const hasHan = text => [...text].some(c => c >= '一' && c <= '鿿')
  const slots = text => {
    const found = []
    for (const part of text.split('{').slice(1)) {
      const end = part.indexOf('}')
      if (end > 0) found.push(part.slice(0, end))
    }
    return found.sort()
  }
  const keys = new Set()
  const { compileTemplate } = require('vue/compiler-sfc')
  for (const path of readdirSync('../common-fe/src', { recursive: true })) {
    const file = path.replaceAll('\\', '/')
    if (file === 'i18n.js' || !(file.endsWith('.js') || file.endsWith('.vue'))) continue
    const source = readFileSync(join('../common-fe/src', file), 'utf8')
    let parts
    if (file.endsWith('.js')) parts = [source]
    else {
      const { descriptor: { script, scriptSetup, template } } = parse(source, { filename: file })
      const code = template && compileTemplate({ source: template.content, id: 'common', filename: file }).code
      parts = [script?.content, scriptSetup?.content, code].filter(Boolean)
    }
    for (const code of parts) {
      walk(babelParse(code, { sourceType: 'module' }), {
        enter(node, parent) {
          if (node.type === 'CallExpression' && (node.callee.name ?? node.callee.property?.name) === 'tr') {
            const [key, ...args] = node.arguments
            assert.equal(key.type, 'StringLiteral', file)
            const numbers = slots(key.value).filter(v => Number.isInteger(Number(v)))
            assert.deepEqual([...new Set(numbers)], args.map((_, i) => String(i)).sort(), key.value)
            keys.add(key.value)
            return
          }
          const val = node.type === 'TemplateElement' ? node.value.raw : node.type === 'StringLiteral' && node.value
          if (!val || !hasHan(val) || parent.callee?.name === '_createCommentVNode') return
          assert.equal(parent?.arguments?.[0], node, 'common-fe/' + file + ' untranslated ' + val)
          assert.equal(parent.callee?.name ?? parent.callee?.property?.name, 'tr', 'common-fe/' + file + ' untranslated ' + val)
        },
      })
    }
  }
  assert.deepEqual(new Set(Object.keys(commonEnglish)), keys)
  for (const [source, translated] of Object.entries(commonEnglish)) {
    assert.ok(source.trim() && translated.trim(), source)
    assert.ok(!hasHan(translated), source)
    assert.deepEqual(slots(translated), slots(source), source)
  }
})

test('live bundles reject demo keys and translations, including lazy chunks', t => {
  const assets = mkdtempSync(join(tmpdir(), 'zooway-i18n-'))
  t.after(() => rmSync(assets, { recursive: true, force: true }))
  mkdirSync(join(assets, 'views'))
  writeFileSync(join(assets, 'main.js'), 'export const vendor = id => id === `阿里巴巴`')
  function scan(code) {
    writeFileSync(join(assets, 'views', 'lazy.js'), code)
    return spawnSync(process.execPath, ['test/checkLiveDictionary.mjs', assets], { encoding: 'utf8' })
  }
  const clean = scan('show("Scan with DingTalk")') // A translation shared with live sign-in.
  assert.equal(clean.status, 0, clean.stderr)
  const leaks = [['tr(`演示模式`)', '演示模式'], ['show("Demo mode")', 'Demo mode']]
  if (require('./package.json').name === 'portal-fe') leaks.push(['export default { 阿里巴巴: "label" }', '阿里巴巴'])
  for (const [code, text] of leaks) {
    const result = scan(code)
    assert.equal(result.status, 1, result.stderr)
    assert.ok(result.stderr.includes('lazy.js includes demo copy: ' + text), result.stderr)
  }
})
