// Run in either frontend with its own locked Vue compiler. Never load this probe in the app.
import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { readFileSync, readdirSync } from 'node:fs'
import { createRequire } from 'node:module'
import { join, resolve } from 'node:path'
import test from 'node:test'

const require = createRequire(resolve('package.json'))
const { babelParse, parse, walk, extractIdentifiers } = require('vue/compiler-sfc')
const { NodeTypes, ElementTypes } = require('@vue/compiler-dom')
const globals = new Set(['alert', 'prompt', 'confirm'])
const field = (key, computed) => computed ? key?.value : key?.name ?? key?.value
const member = n => n?.type === 'MemberExpression' || n?.type === 'OptionalMemberExpression'
const call = n => n?.type === 'CallExpression' || n?.type === 'OptionalCallExpression'

function child(base, key) {
  if (base === 'window' || base === 'globalThis' || base === 'self') return key
  if (base === 'history' && key) return 'history.' + key
  if (base === 'history.state') return key === 'delivery' ? 'history.state.delivery' : 'stateInput'
  if (base === 'stateInput') return base
}

// Unknown objects stay local. In particular guide.confirm(), a ref named history,
// component events, and a locally declared function confirm() are ordinary app code.
function resolveName(n, scope) {
  if (n?.type === 'Identifier') return scope.has(n.name) ? scope.get(n.name).value : n.name
  if (member(n)) return child(resolveName(n.object, scope), field(n.property, n.computed))
}

function bind(scope, target, value) {
  // Copying a scope retains the outer bindings. A parameter shadows a binding,
  // while an assignment inside a callback still updates the outer ref.
  if (target?.type === 'Identifier') scope.set(target.name, { value })
  else if (target?.type === 'ObjectPattern') {
    for (const part of target.properties) bind(scope, part.value ?? part.argument, child(value, field(part.key, part.computed)))
  } else if (target) {
    for (const id of extractIdentifiers(target)) scope.set(id.name, {})
  }
}

function declare(scope, list) {
  for (const entry of list) {
    const n = entry.declaration || entry
    if (n.type === 'VariableDeclaration') {
      for (const d of n.declarations) bind(scope, d.id)
    } else if (n.type === 'ImportDeclaration') {
      for (const item of n.specifiers) bind(scope, item.local)
    } else if (n.type === 'FunctionDeclaration' || n.type === 'ClassDeclaration') bind(scope, n.id)
  }
}

function attr(node, key) {
  const prop = node.props.find(p => p.name === key || p.name === 'bind' && p.arg?.content === key)
  if (prop?.exp?.ast?.type === 'StringLiteral') return prop.exp.ast.value
  return prop?.exp?.content.trim() ?? prop?.value?.content ?? (prop && '')
}

function dialogElement(node) {
  return ['dialog', 'ElDialog', 'EditorDialog', 'ElDrawer'].includes(node.tag) ||
    node.tag === 'component' && attr(node, 'is')?.includes('EditorDialog')
}

function reference(n) {
  if (n?.type === 'Identifier') return n.name
  if (!member(n)) return
  const base = reference(n.object)
  const key = field(n.property, n.computed)
  if (base && key) return base + '.' + key
}

// A toggle may be inline or in a named setup function. Limit inference to
// assignments that invert the very same boolean, or open/close the same row.
function toggles(action, setup = false) {
  const flags = new Set()
  if (!action) return flags
  walk(action, { enter(n) {
    if (n.type !== 'AssignmentExpression' || n.operator !== '=') return
    const left = reference(n.left)
    if (!left) return
    const flag = setup && left.endsWith('.value') ? left.slice(0, -6) : left
    const value = n.right
    if (value.operator === '!' && reference(value.argument) === left) flags.add(flag)
    if (value.type === 'ConditionalExpression' && value.test.operator === '===' &&
        reference(value.test.left) === left && reference(value.alternate) &&
        reference(value.test.right) === reference(value.alternate) &&
        (value.consequent.type === 'NullLiteral' || value.consequent.value === '')) {
      flags.add(flag + ' === ' + reference(value.alternate))
    }
  } })
  return flags
}

function shownBy(node, flag) {
  function contains(expr) {
    if (expr?.type === 'LogicalExpression') return contains(expr.left) || contains(expr.right)
    return reference(expr) === flag || expr?.operator === '===' &&
      reference(expr.left) + ' === ' + reference(expr.right) === flag
  }
  if (node.props.some(p => (p.name === 'if' || p.name === 'show') &&
      (p.exp?.content.trim() === flag || contains(p.exp?.ast)))) return true
  const classes = node.props.find(p => p.name === 'bind' && p.arg?.content === 'class')?.exp?.ast
  return classes?.type === 'ObjectExpression' && classes.properties.some(p =>
    ['open', 'expanded'].includes(field(p.key, p.computed)) && contains(p.value))
}

// Order is checked on the Vue source, including panels hidden in all of the
// browser fixtures. The browser verifies the rendered order after CSS layout.
function inspectDisclosures(nodes, file, errors, forwarded, handlers, detailLists) {
  const report = (node, message) => errors.add(file + ':' + node.loc.start.line + ' ' + message)
  const panels = nodes.filter(n => attr(n, 'id'))
  const contains = (a, b) => a.loc.start.offset <= b.loc.start.offset && b.loc.end.offset <= a.loc.end.offset
  // ElTable declares columns in source order but renders every column of a row
  // before the next row. Only the paired rows built by withDetailRows have this order.
  const pairs = nodes.filter(n => n.tag === 'ElTable' && detailLists.has(attr(n, 'data')) && attr(n, 'span-method'))
  function detailCell(table, node) {
    const column = directTemplateElements(table.children).find(n => n.tag === 'ElTableColumn')
    if (!column || !contains(column, node)) return false
    return column.children.some(slot => {
      const scope = slot.props && attr(slot, 'slot') || ''
      const flag = scope.includes('detail: expanded') ? 'expanded' : 'detail'
      return scope.includes('detail') && slot.children.some(n => n.props && attr(n, 'if') === flag && contains(n, node))
    })
  }
  function earlier(a, b) {
    const table = pairs.find(t => contains(t, a) && contains(t, b))
    if (table && detailCell(table, a) !== detailCell(table, b)) return detailCell(table, b)
    return a.loc.start.offset < b.loc.start.offset
  }
  const overlay = n => attr(n, 'popover') != null || dialogElement(n) || n.tag === 'aside' && attr(n, 'inert') != null
  for (const node of nodes) {
    if (node.tag === 'details' || node.children.some(c => c.tag === 'summary')) {
      const content = node.children.filter(c => c.type !== NodeTypes.COMMENT && (c.type !== NodeTypes.TEXT || c.content.trim()))
      if (content[0]?.tag !== 'summary') report(node, 'put summary before the details content')
    }
    // A child can trigger a panel rendered in the parent after its closing tag.
    if (node.tagType === ElementTypes.COMPONENT && attr(node, 'panel-id')) {
      const id = attr(node, 'panel-id')
      const target = panels.find(p => attr(p, 'id') === id)
      if (!target || earlier(target, node)) report(node, 'place the shared panel after its trigger: ' + id)
      else forwarded?.provided.add(node.tag)
    }
    const expanded = attr(node, 'aria-expanded')
    const click = node.props.find(p => p.name === 'on' && p.arg?.content === 'click')?.exp
    if (expanded == null && !click) continue
    const popup = attr(node, 'aria-haspopup')
    if (popup && popup !== 'false' || attr(node, 'popovertarget')) continue
    const target = attr(node, 'aria-controls')
    const panel = target && panels.find(p => attr(p, 'id') === target)
    if (panel && overlay(panel)) continue
    if (click) {
      const name = call(click.ast) ? reference(click.ast.callee) : click.content.trim()
      const flags = handlers.get(name) || toggles(click.ast)
      for (const flag of flags) {
        // A second close button inside the panel, and a label or icon inside
        // the trigger itself, don't open an additional row.
        const targets = nodes.filter(p => !contains(node, p) && !contains(p, node) && !overlay(p) && shownBy(p, flag))
        if (!targets.length) continue
        if (expanded == null) report(node, 'inline toggle needs aria-expanded')
        if (targets.some(p => earlier(p, node))) report(node, 'inline content precedes its trigger')
      }
    }
    if (expanded == null) continue
    if (!target) {
      report(node, 'disclosure needs aria-controls')
      continue
    }
    if (!panel && target === 'panelId' && forwarded) {
      forwarded.used.add(file.split('/').at(-1).slice(0, -4))
      continue
    }
    if (!panel) {
      report(node, 'missing disclosure target ' + target)
      continue
    }
    if (earlier(panel, node)) report(node, 'disclosure target precedes its trigger: ' + target)
  }
}

function inspect(code, file, forwarded) {
  const errors = new Set()
  const icons = new Set(['svg'])
  const route = file === 'App.vue' || file === 'utils/routeContext.js'
  const module = new Map()
  const elements = []
  const handlers = new Map()
  const detailLists = new Set()

  function scan(ast, scope, line, view = false, handler = false) {
    if (!ast) return
    const locals = new Map()
    const dependent = new Set()
    const report = (n, issue) => errors.add(file + ':' + (line + (n.loc?.start.line || 1) - 1) + ' ' + issue)
    walk(ast, {
      enter(n) {
        if (n.type === 'ImportDeclaration' && n.source.value === 'lucide-vue-next') {
          for (const item of n.specifiers) icons.add(item.local.name)
        }
        if (n.type === 'Program') declare(scope, n.body)
        if (n.params || n.type === 'BlockStatement' || n.type === 'CatchClause' || n.type.startsWith('For')) {
          locals.set(n, scope)
          scope = new Map(scope)
          if (n.type === 'FunctionExpression') bind(scope, n.id)
          if (n.params) for (const param of n.params) bind(scope, param)
          if (n.type === 'CatchClause') bind(scope, n.param)
          if (n.type === 'BlockStatement') declare(scope, n.body)
        }
        if (n.type === 'VariableDeclarator') bind(scope, n.id, resolveName(n.init, scope))
        if (n.type === 'AssignmentExpression' && n.left.type === 'Identifier' && scope.has(n.left.name)) {
          scope.get(n.left.name).value = resolveName(n.right, scope)
        }
        if (call(n)) {
          const name = resolveName(n.callee, scope)
          if (globals.has(name)) report(n, 'native ' + name)
          if (route && ['history.pushState', 'history.replaceState'].includes(name)) {
            if (n.arguments[0]?.properties?.some(p => field(p.key, p.computed) === 'delivery')) report(n, 'delivery in history')
          }
        }
      },
      leave(n, parent, key) {
        if (locals.has(n)) scope = locals.get(n)
        const name = resolveName(n, scope)
        if (handler && n === ast && globals.has(name)) report(n, 'native ' + name)
        if (!route) return
        if (name === 'history.state.delivery') report(n, 'delivery in history')
        if (key === 'key' || (key === 'property' && !parent.computed)) return
        if (!dependent.has(n) && !['history.state', 'history.state.delivery', 'stateInput'].includes(name)) return
        const returns = n.type === 'ReturnStatement' || (parent?.type === 'ArrowFunctionExpression' && key === 'body')
        if (view || (file === 'utils/routeContext.js' && returns)) report(n, 'history.state selects page content')
        if (n.type === 'VariableDeclarator' && !resolveName(n.init, scope)) bind(scope, n.id, 'stateInput')
        if (n.type === 'FunctionDeclaration' && n.id) bind(scope, n.id, 'stateInput')
        if (n.type === 'AssignmentExpression') {
          const target = member(n.left) ? n.left.object : n.left
          if (target.type === 'Identifier' && scope.has(target.name)) scope.get(target.name).value = 'stateInput'
        }
        if (parent && n.type !== 'ExpressionStatement') dependent.add(parent)
      },
    })
  }

  function expression(exp, scope, view, handler = false) {
    if (!exp?.content) return
    const ast = exp.ast || babelParse('(' + exp.content + ')').program.body[0].expression
    scan(ast, scope, exp.loc.start.line, view, handler)
  }
  function template(node, scope) {
    if (node.type === NodeTypes.ELEMENT) elements.push(node)
    if (node.tag === 'button' || node.tag === 'ElButton' || node.tag === 'a') {
      const content = node.children.filter(child => child.type !== NodeTypes.COMMENT)
      if (content.length && content.every(child => icons.has(child.tag))) {
        const attrs = node.props.map(p => p.name === 'bind' ? p.arg?.content : p.name)
        const where = file + ':' + node.loc.start.line
        if (!attrs.includes('aria-label') && !attrs.includes('aria-labelledby')) errors.add(where + ' unnamed icon')
        if (attrs.includes('title')) errors.add(where + ' native icon title')
      }
    }
    const directives = node.props?.filter(p => p.type === NodeTypes.DIRECTIVE) || []
    for (const { forParseResult: loop, name, exp } of directives) {
      if (loop) {
        expression(loop.source, scope, true)
        scope = new Map(scope)
        for (const exp of [loop.value, loop.key, loop.index]) {
          if (exp) bind(scope, babelParse('(' + exp.content + ')=>{}').program.body[0].expression.params[0])
        }
      }
      if (name === 'slot') {
        scope = new Map(scope)
        for (const param of exp?.ast?.params || []) bind(scope, param)
      }
    }
    for (const { name, exp, arg } of directives) {
      if (name === 'for' || name === 'slot') continue
      const selectsView = ['if', 'else-if', 'show'].includes(name) ||
        name === 'bind' && (node.tagType === ElementTypes.COMPONENT || ['key', 'is'].includes(arg?.content))
      expression(exp, scope, selectsView, name === 'on')
    }
    if (node.type === NodeTypes.INTERPOLATION) expression(node.content, scope, false)
    for (const item of node.children || []) template(item, scope)
  }
  if (file.endsWith('.vue')) {
    const { descriptor: d, errors: parseErrors } = parse(code, { filename: file })
    assert.deepEqual(parseErrors, [], file)
    for (const part of [d.script, d.scriptSetup]) {
      if (!part) continue
      const ast = babelParse(part.content, { sourceType: 'module' })
      for (const item of ast.program.body) {
        if (item.type === 'FunctionDeclaration') handlers.set(item.id.name, toggles(item.body, true))
        for (const decl of item.declarations || []) {
          if (decl.init?.params) handlers.set(decl.id.name, toggles(decl.init.body, true))
          if (decl.init?.callee?.name === 'computed' && decl.init.arguments[0]?.body?.callee?.name === 'withDetailRows') {
            detailLists.add(decl.id.name)
          }
        }
      }
      scan(ast, module, part.loc.start.line)
    }
    if (d.template) template(d.template.ast, module)
    inspectDisclosures(elements, file, errors, forwarded, handlers, detailLists)
  } else scan(babelParse(code, { sourceType: 'module' }), module, 1)
  return [...errors]
}

test('browser dialogs are detected in scripts and template actions, without matching local names', () => {
  const check = (script, action = 'submit()') => inspect(
    '<script setup>' + script + '</script><template><button @click="' + action + '"/></template>', 'Panel.vue')
  for (const script of [
    "confirm('x')", "const w = window; w['prompt']?.('x')", 'const {alert: say} = globalThis; say()',
    "function other(confirm) { confirm() } window?.confirm('x')",
  ]) assert.ok(check(script).length, script)
  assert.ok(check('const ask = window.confirm', 'save(); ask()').length)
  assert.ok(check('const ask = window.alert', 'ask').length)
  assert.deepEqual(check("const tip = 'window.alert()'; /* confirm() */ function confirm() {}", 'confirm(); guide.confirm()'), [])
  assert.deepEqual(check('function save(prompt) { prompt() }', "save({ confirm: true })"), [])
  assert.deepEqual(check('const retry = function confirm(){ confirm() }; const window = { alert: retry }', 'window.alert()'), [])
  assert.deepEqual(inspect('<template><div v-for="alert in notices"><button @click="alert()"/></div></template>', 'A.vue'), [])
})

test('route state cannot supply temporary views, but URL cleanup and unrelated metadata are valid', () => {
  const check = (code, test = 'open') => inspect(
    '<script setup>' + code + '</script><template><main v-if="' + test + '"/></template>', 'App.vue')
  assert.ok(check('const step = window.history?.state?.delivery').length)
  assert.ok(check("const h = globalThis.history; h.replaceState({delivery}, '', hash)").length)
  assert.ok(check("const h = history; const step = ref(h['state']?.form); const open = computed(() => step.value)").length)
  assert.ok(check('const { state: saved } = window.history', 'saved.wizard').length)
  assert.ok(check('const saved = history.state; const {delivery} = saved').length)
  assert.ok(check('const current = ref(null); function load(){current.value = history.state?.page}', 'current.value').length)
  assert.ok(check('let open; function load(){open = history.state?.draft}').length)
  assert.deepEqual(check('const open = ref(false); function note(open){open.value = history.state?.scroll}'), [])
  assert.ok(inspect('<template><component :is="history.state?.step" /></template>', 'App.vue').length)
  assert.ok(inspect('<template><section :key="history.state?.step" /></template>', 'App.vue').length)
  assert.ok(check('const x=1', 'history.state?.temporary').length)
  assert.ok(inspect('export function readContext(){return history.state?.form}', 'utils/routeContext.js').length)
  assert.ok(inspect('export const readContext=()=>history.state?.draft', 'utils/routeContext.js').length)
  assert.deepEqual(inspect('export function readContext(){log(history.state?.scroll); return {}}', 'utils/routeContext.js'), [])
  assert.deepEqual(inspect('<template><div :title="history.state?.label" /></template>', 'App.vue'), [])
  assert.deepEqual(check('function open(){ log(history.state?.scroll); return true }', 'open()'), [])
  assert.deepEqual(check("window.history.replaceState({}, '', url); history.pushState({scroll: 1}, '', url); log(history.state?.scroll)"), [])
  assert.deepEqual(check("const history = { state: {} }; const open = history.state.delivery"), [])
})

test('application sources keep navigation and confirmation inside the active task', () => {
  const files = readdirSync('src', { recursive: true }).filter(f => f.endsWith('.vue') || f.endsWith('.js'))
  assert.ok(files.includes('App.vue'))
  const forwarded = { provided: new Set(), used: new Set() }
  const errors = files.flatMap(file => inspect(readFileSync(join('src', file), 'utf8'), file.split('\\').join('/'), forwarded))
  const commonFiles = readdirSync('../common-fe/src', { recursive: true }).filter(f => f.endsWith('.vue') || f.endsWith('.js'))
  errors.push(...commonFiles.flatMap(file => inspect(readFileSync(join('../common-fe/src', file), 'utf8'), 'common-fe/' + file.split('\\').join('/'), forwarded)))
  assert.deepEqual(errors, [])
  for (const tag of forwarded.used) assert.ok(forwarded.provided.has(tag), tag + ' needs a shared panel')
})

test('inline controls precede their disclosed content in both Vite builds', () => {
  const check = markup => inspect('<template>' + markup + '</template>', 'Form.vue')
  const more = '<button :aria-expanded="form.expanded" aria-controls="extra" @click="form.expanded = !form.expanded">More</button>'
  const extra = '<div v-if="form.expanded && !form.chosen" id="extra"><input/></div>'
  assert.deepEqual(check(more + extra), [])
  assert.ok(check(extra + more).some(e => e.includes('precedes')))
  assert.ok(check(extra + '<button @click="form.expanded = !form.expanded">More</button>').some(e => e.includes('aria-expanded')))
  assert.ok(check('<button :aria-expanded="open" aria-controls="lost"/>').length)
  assert.ok(check('<details><input/><summary>More</summary></details>').length)
  assert.deepEqual(check('<details><!-- note --><summary>More</summary><input/></details>'), [])
  assert.deepEqual(check('<div popover id="menu"/><button aria-controls="menu" :aria-expanded="open"/>'), [])
  assert.deepEqual(check('<button :aria-expanded="open" aria-haspopup="listbox"/>'), [])
  assert.deepEqual(check('<button @click="dense = !dense"/><section :class="{dense}"/>'), [])
  const row = '<button :aria-expanded="active === i" :aria-controls="prefix + i"/>'
  const body = '<section v-show="active === i" :id="prefix + i"/>'
  assert.ok(check(body + row).length)
  assert.deepEqual(check(row + body), [])
  const paired = (first, second) => inspect('<script setup>const rows = computed(() => withDetailRows(items, key, show))</script>' +
    '<template><ElTable :data="rows" :span-method="span"><ElTableColumn><template #default="{ row: { item, detail } }">' +
    '<template v-if="detail">' + first + '</template></template></ElTableColumn><ElTableColumn>' +
    second + '</ElTableColumn></ElTable></template>', 'Form.vue')
  assert.deepEqual(paired(body, row), [])
  assert.ok(paired(row, body).length)
  assert.ok(check('<div id="rates"/><Prices panel-id="rates"/>').length)
  assert.ok(check('<section v-if="allowed && form.expanded"/><button @click="form.expanded = !form.expanded"/>').length)
  assert.ok(check('<section v-if="!form.chosen" v-show="form.expanded"/><button @click="form.expanded = !form.expanded"/>').length)
  assert.ok(check('<section :class="{open: more}"/><button @click="more = !more"/>').length)
  assert.ok(check('<tr v-if="open === item.id"/><tr @click="open = open === item.id ? null : item.id"/>').length)
  assert.ok(check('<section id="info"/><button aria-haspopup="false" aria-controls="info" :aria-expanded="more"/>').length)
  const fn = script => inspect('<script setup>' + script + '</script><template><section v-show="more"/>' +
    '<button @click="toggle()"/></template>', 'Form.vue')
  assert.ok(fn('function toggle(){ more.value = !more.value }').length)
  assert.ok(fn('const toggle = () => { more.value = !more.value }').length)
  assert.deepEqual(fn('function toggle(){ other.value = !other.value }'), [])
  assert.deepEqual(check('<aside id="rail" :inert="mobile"><span v-if="dense && count"/></aside>' +
    '<button :aria-expanded="!dense" aria-controls="rail" @click="dense = !dense"/>'), [])
  assert.deepEqual(check('<section v-if="open"><button @click="open = !open">Close</button></section>'), [])
  assert.deepEqual(check('<button @click="dense = !dense"><span v-if="dense">Compact</span></button>'), [])
})

test('icon actions have an accessible name and no competing native tooltip', () => {
  const inspectAction = markup => inspect(
    '<script setup>import { Compass as Discover } from "lucide-vue-next"</script><template>' + markup + '</template>', 'Icons.vue')
  assert.deepEqual(inspectAction('<button title="Discover"><Discover/></button>'),
    ['Icons.vue:1 unnamed icon', 'Icons.vue:1 native icon title'])
  assert.deepEqual(inspectAction('<a :title="name" :aria-label="name"><svg/></a>'), ['Icons.vue:1 native icon title'])
  assert.deepEqual(inspectAction('<button :aria-label="name"><Discover/></button>'), [])
  assert.deepEqual(inspectAction('<button :title="id"><Discover/>{{ name }}</button>'), [])
})

// Static desktop UI guardrails for control-fe: zero free-text currency inputs, zero 13-currency lists,
// zero bare native <select> / date / datetime-local / .switch controls,
// no new filter inputs stuffed inside .page-head, and no regression to [input]+[magnifying glass] in HistoryFilter.
const pageHeadFilterRatchet = new Set([
  'views/BillingOpsView.vue',
])

function isCurrencyBinding(expr) {
  if (!expr) return false
  const lower = expr.toLowerCase()
  const idx = lower.lastIndexOf('currency')
  if (idx < 0) return false
  // Exclude unrelated identifiers like concurrency.
  return idx === 0 || lower.slice(Math.max(0, idx - 3), idx) !== 'con'
}

function directTemplateElements(nodes) {
  const out = []
  for (const n of nodes || []) {
    if (n.type === NodeTypes.ELEMENT) {
      if (n.tag === 'template') out.push(...directTemplateElements(n.children))
      else out.push(n)
    } else if (n.type === NodeTypes.IF) {
      for (const b of n.branches || []) out.push(...directTemplateElements(b.children))
    } else if (n.type === NodeTypes.IF_BRANCH || n.type === NodeTypes.FOR) {
      out.push(...directTemplateElements(n.children))
    }
  }
  return out
}

function classListOf(node) {
  const cls = node.props?.find(p => p.name === 'class')?.value?.content || ''
  return cls.replaceAll('\t', ' ').replaceAll('\n', ' ').split(' ').filter(Boolean)
}

function stripMediaBlocks(styleText) {
  let out = ''
  let i = 0
  while (i < styleText.length) {
    if (styleText.startsWith('@media', i)) {
      const open = styleText.indexOf('{', i)
      if (open < 0) break
      let depth = 1
      let j = open + 1
      while (j < styleText.length && depth > 0) {
        if (styleText[j] === '{') depth++
        else if (styleText[j] === '}') depth--
        j++
      }
      i = j
      continue
    }
    out += styleText[i++]
  }
  return out
}

function isColumnFlexClass(clsTokens, styleText) {
  const desktopStyle = stripMediaBlocks(styleText)
  for (const token of clsTokens) {
    const marker = '.' + token
    let idx = desktopStyle.indexOf(marker)
    while (idx >= 0) {
      const open = desktopStyle.indexOf('{', idx)
      const close = open >= 0 ? desktopStyle.indexOf('}', open) : -1
      if (open >= 0 && close > open) {
        const selector = desktopStyle.slice(idx, open).trim()
        const body = desktopStyle.slice(open + 1, close)
        const directSelector = !selector.includes(' ') && !selector.includes('>')
        if (directSelector && body.includes('flex-direction') && body.includes('column')) {
          return true
        }
      }
      idx = desktopStyle.indexOf(marker, idx + marker.length)
    }
  }
  return false
}

const DROPDOWN_TAGS = new Set(['ElSelect', 'CatalogPicker', 'HistoryFilter', 'ElDatePicker'])

function isHorizontalFlexClass(clsTokens, styleText) {
  for (const token of clsTokens) {
    const marker = '.' + token
    let idx = styleText.indexOf(marker)
    while (idx >= 0) {
      const open = styleText.indexOf('{', idx)
      const close = open >= 0 ? styleText.indexOf('}', open) : -1
      if (open >= 0 && close > open) {
        const selector = styleText.slice(idx, open).trim()
        const body = styleText.slice(open + 1, close)
        const directSelector = !selector.includes(' ') && !selector.includes('>')
        if (directSelector && body.includes('display:') && body.includes('flex') && !body.includes('flex-direction: column')) {
          return true
        }
      }
      idx = styleText.indexOf(marker, idx + marker.length)
    }
  }
  return false
}

function hasInlineWidth(styleText) {
  if (!styleText) return false
  for (const decl of styleText.split(';')) {
    const colon = decl.indexOf(':')
    if (colon > 0 && decl.slice(0, colon).trim().toLowerCase() === 'width') return true
  }
  return false
}

function expressionStringLiterals(expr) {
  if (!expr) return ''
  try {
    const ast = babelParse('(' + expr + ')')
    const parts = []
    walk(ast, {
      enter(n) {
        if (n.type === 'StringLiteral') parts.push(n.value)
        else if (n.type === 'TemplateLiteral') {
          for (const q of n.quasis || []) parts.push(q.value.cooked ?? q.value.raw ?? '')
        }
      },
    })
    return parts.join(' ')
  } catch {
    return ''
  }
}

function fieldLabelLiteralText(node) {
  const parts = []
  for (const ch of node.children || []) {
    if (ch.type === NodeTypes.TEXT) {
      parts.push(ch.content)
    } else if (ch.type === NodeTypes.INTERPOLATION) {
      parts.push(expressionStringLiterals(ch.content?.content))
    } else if (ch.type === NodeTypes.ELEMENT) {
      const cls = classListOf(ch)
      if (cls.includes('field-focus-tip') || cls.includes('hint') || cls.includes('sub')) continue
      if (ch.tag === 'span' || ch.tag === 'code' || ch.tag === 'strong' || ch.tag === 'em') {
        parts.push(fieldLabelLiteralText(ch))
      }
    }
  }
  return parts.join('').trim()
}

function hasBooleanControl(node) {
  for (const ch of directTemplateElements(node.children)) {
    if (ch.tag === 'ElSwitch') return true
    if (ch.tag === 'input' && attr(ch, 'type') === 'checkbox') return true
  }
  return false
}

function inspectControlGuards(code, file) {
  const issues = []
  if (!file.endsWith('.vue')) return issues
  const { descriptor } = parse(code, { filename: file })
  const styleText = (descriptor.styles || []).map(s => s.content).join('\n')
  for (const style of descriptor.styles || []) {
    if (style.scoped && style.content.includes(':global(html:lang(')) {
      issues.push(file + ': :global(html:lang(...)) inside <style scoped> compiles to root html:lang(...); put html:lang(...) rules in styles/base.css')
    }
  }
  if (file === 'components/catalog/HistoryFilter.vue') {
    if (code.includes('CatalogPicker')) issues.push(file + ': HistoryFilter must not re-import CatalogPicker')
  }
  if (!descriptor.template) return issues
  function checkLabel(node) {
    const text = fieldLabelLiteralText(node)
    if (text.includes('(') || text.includes('（')) {
      issues.push(file + ':' + node.loc.start.line + ' parenthetical text in field label is forbidden; move guidance into .field-focus-tip: ' + text)
    }
  }
  function walkEl(node, inPageHead, inDialog, inTableCell, inNormalTd, inGrid) {
    if (node.type === NodeTypes.ELEMENT) {
      const cls = node.props.find(p => p.name === 'class')?.value?.content || ''
      const classTokens = classListOf(node)
      const nextHead = inPageHead || classTokens.includes('page-head')
      const nextDialog = inDialog || dialogElement(node)
      const nextGrid = inGrid || classTokens.includes('form-grid') || classTokens.includes('form-grid-3')
      const nextTableCell = inTableCell || ['td', 'th', 'ElTableColumn'].includes(node.tag)
      const hasColspan = (node.props || []).some(p =>
        (p.type === NodeTypes.ATTRIBUTE && p.name === 'colspan') ||
        (p.type === NodeTypes.DIRECTIVE && p.name === 'bind' && p.arg?.content === 'colspan'))
      const nextNormalTd = node.tag === 'td' ? !hasColspan : node.tag === 'ElTableColumn' || inNormalTd
      const where = file + ':' + node.loc.start.line
      if (inNormalTd && classTokens.includes('alert')) {
        issues.push(where + ' .alert block inside a normal <td> cell bloats row height; use a single-line .badge with :data-tip')
      }
      const inlineStyle = attr(node, 'style') || ''
      const isRowFlex = (inlineStyle.includes('display: flex') && !inlineStyle.includes('flex-direction: column')) ||
        isHorizontalFlexClass(classTokens, styleText)
      if (isRowFlex) {
        const kids = directTemplateElements(node.children)
        const hasStackedField = kids.some(k => classListOf(k).includes('field') &&
          directTemplateElements(k.children).some(g => g.tag === 'label'))
        const hasBareInlineLabel = kids.some(k => (k.tag === 'label' && !classListOf(k).includes('field')) ||
          classListOf(k).includes('inline-check'))
        if (hasStackedField && hasBareInlineLabel) {
          issues.push(where + ' horizontal flex row mixes single-line checkbox/label with multi-line .field')
        }
      }
      if (nextDialog && classTokens.includes('form-grid')) {
        const halfWidthFields = directTemplateElements(node.children).filter(k => {
          const classes = classListOf(k)
          if (!classes.includes('field') || classes.includes('form-wide')) return false
          const st = (attr(k, 'style') || '').replaceAll(' ', '')
          return !st.includes('grid-column:1/-1')
        })
        if (halfWidthFields.length === 3) {
          issues.push(where + ' 3-field .form-grid inside <dialog> creates a lopsided 2+1 row; use .form-stack or .form-grid-3')
        }
      }
      if (!nextTableCell) {
        const kids = directTemplateElements(node.children)
        const swIdx = kids.findIndex(k => k.tag === 'ElSwitch')
        const lblIdx = kids.findIndex(k => k.tag === 'label')
        if (swIdx >= 0 && lblIdx > swIdx) {
          issues.push(where + ' <ElSwitch> must follow its <label> in reading order')
        }
      }
      if (classTokens.includes('field')) {
        if (node.tag === 'label' && !hasBooleanControl(node)) {
          checkLabel(node)
        } else {
          const directKids = directTemplateElements(node.children)
          if (directKids[0]?.tag === 'span' && directKids.some(k => DROPDOWN_TAGS.has(k.tag))) {
            issues.push(where + ' .field with dropdown/picker must use <label> for both top and horizontal layouts')
          }
          for (const kid of directKids) {
            if (kid.tag !== 'label' || hasBooleanControl(kid)) continue
            const kCls = classListOf(kid)
            if (kCls.includes('inline-check') || kCls.includes('switch-label') || kCls.includes('perm-chip') || kCls.includes('chk')) continue
            checkLabel(kid)
          }
        }
      } else if (node.tag !== 'label') {
        const directKids = directTemplateElements(node.children)
        const hasDropdown = directKids.some(k => DROPDOWN_TAGS.has(k.tag))
        const firstKid = directKids[0]
        const firstCls = firstKid ? classListOf(firstKid) : []
        const hasLeadingLabel = firstKid && (firstKid.tag === 'label' || (firstKid.tag === 'span' && !firstCls.includes('badge') && !firstCls.includes('sub') && !firstCls.includes('hint')))
        if (hasDropdown && hasLeadingLabel && (inlineStyle.includes('flex-direction: column') || isColumnFlexClass(classTokens, styleText))) {
          if (!nextDialog && !nextGrid) issues.push(where + ' desktop filter labels must remain on the left')
          else if (firstKid.tag !== 'label') issues.push(where + ' a top label must use a real <label>')
        }
      }
      if (inPageHead && file.startsWith('views/') && !pageHeadFilterRatchet.has(file) &&
          ['input', 'HistoryFilter', 'EntityFilterGroup', 'CatalogPicker', 'ElSelect'].includes(node.tag)) {
        issues.push(where + ' filter control inside .page-head: <' + node.tag + '>')
      }
      if (node.tag === 'HistoryFilter' && hasInlineWidth(inlineStyle)) {
        issues.push(where + ' inline width on <HistoryFilter> is forbidden; set semantic kind from entityFieldSpecs.js')
      }
      if (node.tag === 'select') {
        issues.push(where + ' bare <select> is forbidden in control-fe; use ElSelect')
      }
      if (node.tag === 'ElSelect' && classTokens.includes('select')) {
        issues.push(where + ' <ElSelect> must not carry legacy .select class (causes double border and double chevron)')
      }
      if (node.tag === 'input') {
        const model = node.props.find(p => p.name === 'model')?.exp?.content || ''
        const max3 = node.props.some(p => p.name === 'maxlength' && p.value?.content === '3')
        const inputType = attr(node, 'type')
        const role = attr(node, 'role')
        if (isCurrencyBinding(model) || max3) {
          issues.push(where + ' free-text currency input is forbidden; use CURRENCY_OPTIONS with ElSegmented')
        }
        if (inputType === 'date' || inputType === 'datetime-local') {
          issues.push(where + ' bare <input type="' + inputType + '"> is forbidden in control-fe; use ElDatePicker')
        }
        if (classTokens.includes('switch') || role === 'switch') {
          issues.push(where + ' bare <input class="switch"> is forbidden in control-fe; use ElSwitch')
        }
      }
      for (const prop of node.props || []) {
        const expr = prop.exp?.content || prop.value?.content || ''
        if (expr.includes('SUPPORTED_PAYMENT_CURRENCIES')) {
          issues.push(where + ' template must use CURRENCY_CODES/CURRENCY_OPTIONS instead of SUPPORTED_PAYMENT_CURRENCIES')
        }
        if (expr.includes('操作人 userId') || expr.includes('团队 UUID（可选）') || expr.includes('关键字搜索 q')) {
          issues.push(where + ' raw developer parameter jargon in filter label/placeholder')
        }
      }
      for (const child of node.children || []) walkEl(child, nextHead, nextDialog, nextTableCell, nextNormalTd, nextGrid)
      return
    }
    for (const child of node.children || []) walkEl(child, inPageHead, inDialog, inTableCell, inNormalTd, inGrid)
  }
  walkEl(descriptor.template.ast, false, false, false, false, false)
  return issues
}

test('control-fe static UI guardrails reject bare select, date/datetime-local, switch, currency, page-head filters and legacy pickers', () => {
  assert.ok(inspectControlGuards('<template><input v-model="form.currency" /></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><input v-model="code" maxlength="3" /></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><select v-model="a"><option value="1">1</option></select></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><input type="date" v-model="d" /></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><input type="datetime-local" v-model="dt" /></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><input type="checkbox" class="switch" v-model="on" /></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><input type="checkbox" class="inline switch" v-model="on" /></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><input type="checkbox" role="switch" v-model="on" /></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><ElSelect class="select" v-model="a" /></template>', 'views/Demo.vue').length)
  assert.deepEqual(inspectControlGuards('<template><ElSelect v-model="a"><ElOption value="1" label="1" /></ElSelect></template>', 'views/Demo.vue'), [])
  assert.deepEqual(inspectControlGuards('<template><ElDatePicker type="datetime" v-model="dt" /><ElSwitch v-model="on" /><input type="checkbox" v-model="ok" /></template>', 'views/Demo.vue'), [])
  assert.ok(inspectControlGuards('<template><input :placeholder="tr(\'操作人 userId（可选）\')" /></template>', 'views/Demo.vue').length)
  assert.deepEqual(inspectControlGuards('<template><input v-model="epForm.batchTimeoutReleaseConcurrency" /></template>', 'views/Demo.vue'), [])
  assert.ok(inspectControlGuards('<template><option v-for="c in SUPPORTED_PAYMENT_CURRENCIES" :key="c">{{ c }}</option></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><div class="page-head"><HistoryFilter /></div></template>', 'views/PricingView.vue').length)
  assert.ok(inspectControlGuards('<template><div class="page-head"><EntityFilterGroup :model="f" /></div></template>', 'views/PricingView.vue').length)
  assert.ok(inspectControlGuards('<template><HistoryFilter style="width: 218px" /></template>', 'views/BillingOpsView.vue').length)
  assert.deepEqual(inspectControlGuards('<template><HistoryFilter kind="team" /></template>', 'views/BillingOpsView.vue'), [])
  assert.deepEqual(inspectControlGuards('<template><div class="page-head"><button>Add</button></div><HistoryFilter /></template>', 'views/PricingView.vue'), [])
  assert.ok(inspectControlGuards('<script setup>import CatalogPicker from "./CatalogPicker.vue"</script><template><div/></template>', 'components/catalog/HistoryFilter.vue').length)
  assert.ok(inspectControlGuards('<template><div/></template><style scoped>:global(html:lang(en)) .box { width: 184px; }</style>', 'App.vue').length)
  assert.deepEqual(inspectControlGuards('<template><div/></template><style>:global(html:lang(en)) .box { width: 184px; }</style>', 'App.vue'), [])
  assert.ok(inspectControlGuards('<template><div class="expiry-fields"><label><input type="checkbox"/>Never</label><div class="field"><label>Until</label><input/></div></div></template><style scoped>.expiry-fields { display: flex; align-items: center; gap: 10px; }</style>', 'views/Demo.vue').length)
  assert.deepEqual(inspectControlGuards('<template><div class="expiry-fields"><label><input type="checkbox"/>Never</label><div class="field"><label>Until</label><input/></div></div></template><style scoped>.expiry-fields { display: flex; flex-direction: column; gap: 10px; }</style>', 'views/Demo.vue'), [])
  assert.ok(inspectControlGuards('<template><div class="field"><label>{{ tr("实付折扣系数（0–1）") }}</label><input/></div></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><label class="field">{{ tr("代理主机 (host)") }}<input/></label></template>', 'views/Demo.vue').length)
  assert.deepEqual(inspectControlGuards('<template><div class="field"><label>{{ tr("实付折扣系数") }}</label><input/><span class="field-focus-tip">{{ tr("0–1，2 折填 0.20") }}</span></div></template>', 'views/Demo.vue'), [])
  assert.ok(inspectControlGuards('<template><dialog><div class="form-grid"><div class="field"/><div class="field"/><div class="field"/></div></dialog></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><EditorDialog><div class="form-grid"><div class="field"/><div class="field"/><div class="field"/></div></EditorDialog></template>', 'views/Demo.vue').length)
  assert.deepEqual(inspectControlGuards('<template><dialog><div class="form-grid"><div class="field"/><div class="field"/><div class="field" style="grid-column: 1 / -1"/></div></dialog></template>', 'views/Demo.vue'), [])
  assert.ok(inspectControlGuards('<template><ElDrawer><div class="form-grid"><div class="field"/><div class="field"/><div class="field"/></div></ElDrawer></template>', 'views/Demo.vue').length)
  assert.deepEqual(inspectControlGuards('<template><ElDrawer><div class="form-grid"><div class="field"/><div class="field"/><div class="field form-wide"/></div></ElDrawer></template>', 'views/Demo.vue'), [])
  assert.deepEqual(inspectControlGuards('<template><dialog><div class="form-stack"><div class="field"/><div class="field"/><div class="field"/></div></dialog></template>', 'views/Demo.vue'), [])
  assert.ok(inspectControlGuards('<template><div class="inline-check"><ElSwitch id="a" v-model="on" /><label for="a">Active</label></div></template>', 'views/Demo.vue').length)
  assert.deepEqual(inspectControlGuards('<template><div class="field"><label for="a">Active</label><ElSwitch id="a" v-model="on" /></div></template>', 'views/Demo.vue'), [])
  assert.ok(inspectControlGuards('<template><div class="field"><span>Model</span><ElSelect v-model="m" /></div></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><div class="target"><span>Model</span><CatalogPicker v-model="m" /></div></template><style scoped>.target { display: flex; flex-direction: column; }</style>', 'views/Demo.vue').length)
  for (const container of ['<EditorDialog>', '<ElDrawer>', '<div class="form-grid">']) {
    const end = '</' + container.slice(1, -1).split(' ')[0] + '>'
    const column = tag => '<template>' + container + '<div class="target"><' + tag + '>Model</' + tag +
      '><ElSelect /></div>' + end + '</template><style scoped>.target { display: flex; flex-direction: column; }</style>'
    assert.deepEqual(inspectControlGuards(column('label'), 'views/Demo.vue'), [])
    assert.ok(inspectControlGuards(column('span'), 'views/Demo.vue').length)
  }
  assert.deepEqual(inspectControlGuards('<template><div class="field target"><label>Model</label><CatalogPicker v-model="m" /></div></template><style scoped>@media (max-width: 720px) { .target { flex-direction: column; } }</style>', 'views/Demo.vue'), [])
  assert.ok(inspectControlGuards('<template><table><tbody><tr><td><div class="alert alert-warn">Long warning</div></td></tr></tbody></table></template>', 'views/Demo.vue').length)
  assert.ok(inspectControlGuards('<template><ElTableColumn><template #default><div class="alert alert-warn">Warning</div></template></ElTableColumn></template>', 'views/Demo.vue').length)
  assert.deepEqual(inspectControlGuards('<template><table><tbody><tr><td colspan="5"><div class="alert alert-warn">Confirm delete</div></td></tr></tbody></table></template>', 'views/Demo.vue'), [])
  assert.deepEqual(inspectControlGuards('<template><table><tbody><tr><td><span class="badge badge-warn" :data-tip="msg">Short</span></td></tr></tbody></table></template>', 'views/Demo.vue'), [])
  if (!resolve('.').endsWith('control-fe')) return
  const files = readdirSync('src', { recursive: true }).filter(f => f.endsWith('.vue'))
  const issues = files.flatMap(file => inspectControlGuards(readFileSync(join('src', file), 'utf8'), file.split('\\').join('/')))
  assert.deepEqual(issues, [])
})

test('both apps and shared poppers use the common top-layer wrappers', () => {
  const uiSrc = readFileSync('../common-fe/src/utils/ui.js', 'utf8')
  assert.ok(uiSrc.includes("closest?.('dialog, .el-dialog, .el-drawer')") && uiSrc.includes('appendTo: dialog'),
    'common-fe/src/utils/ui.js must teleport poppers into the enclosing dialog or drawer')
  const directEpImports = []
  for (const root of ['src', '../common-fe/src']) {
    for (const file of readdirSync(root, { recursive: true })) {
      if (!file.endsWith('.vue') && !file.endsWith('.js')) continue
      if (root === '../common-fe/src' && file.split('\\').join('/') === 'utils/ui.js') continue
      const text = readFileSync(join(root, file), 'utf8')
      if (!text.includes('element-plus')) continue
      if (['ElSelect', 'ElDatePicker', 'ElTooltip', 'ElPopconfirm'].some(name => text.includes(name))) {
        directEpImports.push(join(root, file))
      }
    }
  }
  assert.deepEqual(directEpImports, [], 'Import dialog poppers via common-fe/src/utils/ui.js')
})

const INTERACTIVE_NATIVE_TITLE_TAGS = new Set(['label', 'input', 'button', 'select', 'textarea', 'a'])

function inspectNativeTooltips(code, file) {
  const issues = []
  if (!file.endsWith('.vue')) return issues
  const { descriptor } = parse(code, { filename: file })
  if (!descriptor.template) return issues
  function walkTip(node) {
    if (node.type === NodeTypes.ELEMENT && node.tagType === ElementTypes.ELEMENT && node.tag !== 'iframe') {
      for (const prop of node.props || []) {
        const isStatic = prop.type === NodeTypes.ATTRIBUTE && prop.name === 'title'
        const isDynamic = prop.type === NodeTypes.DIRECTIVE && prop.name === 'bind' && prop.arg?.content === 'title'
        if (!isStatic && !isDynamic) continue
        const where = file + ':' + node.loc.start.line
        if (INTERACTIVE_NATIVE_TITLE_TAGS.has(node.tag)) {
          issues.push(where + ' native title on <' + node.tag + '> is forbidden; use data-tip, ContextTip, or .field-focus-tip')
        } else if (isStatic) {
          issues.push(where + ' static native title on <' + node.tag + '> is forbidden; use data-tip or ContextTip')
        } else {
          const expr = prop.exp?.content || ''
          const explanatory = (expr.includes('tr(') || expr.includes('demoHints.')) && !expr.includes('formatExactDecimal(')
          if (explanatory) {
            issues.push(where + ' explanatory native :title on <' + node.tag + '> is forbidden; use data-tip or ContextTip')
          }
        }
      }
    }
    for (const child of node.children || []) walkTip(child)
  }
  walkTip(descriptor.template.ast)
  return issues
}

test('interactive and explanatory elements avoid slow native title tooltips across frontends', () => {
  assert.ok(inspectNativeTooltips('<template><label :title="tr(\'说明\')">Foo</label></template>', 'Demo.vue').length)
  assert.ok(inspectNativeTooltips('<template><button :title="tr(\'复制\')">Copy</button></template>', 'Demo.vue').length)
  assert.ok(inspectNativeTooltips('<template><input :title="tr(\'检索规则\')" /></template>', 'Demo.vue').length)
  assert.ok(inspectNativeTooltips('<template><span :title="tr(\'缺少默认池\')">Warn</span></template>', 'Demo.vue').length)
  assert.ok(inspectNativeTooltips('<template><div title="hardcoded">Box</div></template>', 'Demo.vue').length)
  assert.deepEqual(inspectNativeTooltips('<template><button :data-tip="tr(\'复制\')">Copy</button><ContextTip :title="tr(\'说明\')" /></template>', 'Demo.vue'), [])
  assert.deepEqual(inspectNativeTooltips('<template><iframe :title="tr(\'外部看板\')" /></template>', 'Demo.vue'), [])
  assert.deepEqual(inspectNativeTooltips('<template><span :title="row.id">{{ row.id }}</span><span :title="isUnknown(v) ? tr(\'未知\') : formatExactDecimal(v, c)">{{ v }}</span></template>', 'Demo.vue'), [])
  const files = readdirSync('src', { recursive: true }).filter(f => f.endsWith('.vue'))
  const issues = files.flatMap(file => inspectNativeTooltips(readFileSync(join('src', file), 'utf8'), file.split('\\').join('/')))
  const commonFiles = readdirSync('../common-fe/src', { recursive: true }).filter(f => f.endsWith('.vue'))
  issues.push(...commonFiles.flatMap(file => inspectNativeTooltips(readFileSync(join('../common-fe/src', file), 'utf8'), 'common-fe/' + file.split('\\').join('/'))))
  assert.deepEqual(issues, [])
})

function normalizeTextAlign(raw) {
  const v = String(raw || '').trim().toLowerCase()
  if (v === 'start' || v === 'left') return 'left'
  if (v === 'end' || v === 'right') return 'right'
  if (v === 'center') return 'center'
  return ''
}

function inlineTextAlign(styleText) {
  if (!styleText) return ''
  for (const decl of styleText.split(';')) {
    const colon = decl.indexOf(':')
    if (colon > 0 && decl.slice(0, colon).trim().toLowerCase() === 'text-align') {
      return normalizeTextAlign(decl.slice(colon + 1))
    }
  }
  return ''
}

function cssRuleAlignments(styleText) {
  const classAlign = new Map()
  const partialThIssues = []
  let pos = 0
  while (pos < styleText.length) {
    const open = styleText.indexOf('{', pos)
    if (open < 0) break
    const close = styleText.indexOf('}', open)
    if (close < 0) break
    const header = styleText.slice(pos, open).trim()
    const body = styleText.slice(open + 1, close)
    pos = close + 1
    if (header.startsWith('@')) continue
    const align = inlineTextAlign(body)
    if (!align || align === 'left') continue
    for (const rawSel of header.split(',')) {
      const sel = rawSel.trim()
      if (sel.includes('th:') && !sel.includes('tr:')) {
        partialThIssues.push(sel + ' sets text-align:' + align)
      }
      const lastDot = sel.lastIndexOf('.')
      if (lastDot >= 0) {
        let end = lastDot + 1
        while (end < sel.length && (sel[end] === '-' || sel[end] === '_' || (sel[end] >= 'a' && sel[end] <= 'z') || (sel[end] >= 'A' && sel[end] <= 'Z') || (sel[end] >= '0' && sel[end] <= '9'))) end++
        const cls = sel.slice(lastDot + 1, end)
        if (cls && end === sel.length) classAlign.set(cls, align)
      }
    }
  }
  return { classAlign, partialThIssues }
}

function inspectTableHeaderAlignment(code, file) {
  const issues = []
  if (!file.endsWith('.vue')) return issues
  const { descriptor } = parse(code, { filename: file })
  if (!descriptor.template) return issues
  const styleText = (descriptor.styles || []).map(s => s.content).join('\n')
  const { classAlign, partialThIssues } = cssRuleAlignments(styleText)
  for (const hit of partialThIssues) issues.push(file + ': partial header alignment selector ' + hit + ' mixes table header alignment')
  function collectThs(node, out) {
    if (!node) return
    if (node.type === NodeTypes.ELEMENT) {
      if (node.tag === 'th') out.push(node)
      else if (node.tag !== 'tbody' && node.tag !== 'table') {
        for (const ch of node.children || []) collectThs(ch, out)
      }
      return
    }
    if (node.type === NodeTypes.IF) {
      for (const b of node.branches || []) collectThs(b, out)
      return
    }
    for (const ch of node.children || []) collectThs(ch, out)
  }
  function walkTbl(node) {
    if (node.type === NodeTypes.ELEMENT && node.tag === 'ElTable') {
      const columns = directTemplateElements(node.children).filter(n => n.tag === 'ElTableColumn')
      const aligns = new Set()
      for (const column of columns) {
        const heading = attr(column, 'label') || ''
        const slot = column.children.find(n => n.props?.some(p => p.name === 'slot' && p.arg?.content === 'header'))
        if (heading === '下钻' || expressionStringLiterals(heading) === '下钻' || slot && fieldLabelLiteralText(slot) === '下钻') {
          issues.push(file + ':' + column.loc.start.line + ' table header "下钻" is forbidden; use "操作"')
        }
        aligns.add(attr(column, 'header-align') || attr(column, 'align') || 'left')
      }
      if (aligns.size > 1) issues.push(file + ':' + node.loc.start.line + ' mixed ElTable header alignments')
    }
    if (node.type === NodeTypes.ELEMENT && node.tag === 'thead') {
      const rows = directTemplateElements(node.children).filter(r => r.tag === 'tr')
      for (const trNode of rows) {
        const ths = []
        collectThs(trNode, ths)
        if (!ths.length) continue
        const aligns = new Set()
        for (const th of ths) {
          const text = fieldLabelLiteralText(th)
          if (text === '下钻') {
            issues.push(file + ':' + th.loc.start.line + ' table header "下钻" is forbidden; use "操作"')
          }
          const align = inlineTextAlign(attr(th, 'style')) || classAlign.get(classListOf(th).find(cls => classAlign.has(cls)))
          aligns.add(align || 'left')
        }
        if (aligns.size > 1) {
          issues.push(file + ':' + trNode.loc.start.line + ' mixed <th> alignments in one table header (' + [...aligns].join(', ') + ')')
        }
      }
    }
    for (const ch of node.children || []) walkTbl(ch)
  }
  walkTbl(descriptor.template.ast)
  return issues
}

test('table headers keep uniform alignment within every table and use 操作 instead of 下钻', () => {
  assert.ok(inspectTableHeaderAlignment('<template><ElTable><ElTableColumn label="Name"/><ElTableColumn align="right" label="Action"/></ElTable></template>', 'Demo.vue').length)
  assert.ok(inspectTableHeaderAlignment('<template><ElTable><ElTableColumn label="下钻"/></ElTable></template>', 'Demo.vue').length)
  assert.ok(inspectTableHeaderAlignment('<template><table><thead><tr><th>Name</th><th style="text-align: right">Action</th></tr></thead></table></template>', 'Demo.vue').length)
  assert.ok(inspectTableHeaderAlignment('<template><table><thead><tr><th>Name</th><th class="col-center">Flag</th></tr></thead></table></template><style scoped>.col-center { text-align: center; }</style>', 'Demo.vue').length)
  assert.ok(inspectTableHeaderAlignment('<template><table><thead><tr><th>A</th><th>B</th></tr></thead></table></template><style scoped>th:not(:first-child) { text-align: right; }</style>', 'Demo.vue').length)
  assert.ok(inspectTableHeaderAlignment('<template><table><thead><tr><th>{{ tr("下钻") }}</th></tr></thead></table></template>', 'Demo.vue').length)
  assert.deepEqual(inspectTableHeaderAlignment('<template><table><thead><tr><th>Name</th><th>{{ tr("操作") }}</th></tr></thead></table></template>', 'Demo.vue'), [])
  assert.deepEqual(inspectTableHeaderAlignment('<template><table><thead><tr><th style="text-align: right">A</th><th style="text-align: right">B</th></tr></thead></table></template>', 'Demo.vue'), [])
  const files = readdirSync('src', { recursive: true }).filter(f => f.endsWith('.vue'))
  const issues = files.flatMap(file => inspectTableHeaderAlignment(readFileSync(join('src', file), 'utf8'), file.split('\\').join('/')))
  const commonFiles = readdirSync('../common-fe/src', { recursive: true }).filter(f => f.endsWith('.vue'))
  issues.push(...commonFiles.flatMap(file => inspectTableHeaderAlignment(readFileSync(join('../common-fe/src', file), 'utf8'), 'common-fe/' + file.split('\\').join('/'))))
  assert.deepEqual(issues, [])
})

test('both apps enforce all three Element Plus tiers across app and shared code', () => {
  execFileSync(process.platform === 'win32' ? 'python' : 'python3', ['-B', '../tools/check_element_plus_guardrails.py'], { stdio: 'pipe' })
})
