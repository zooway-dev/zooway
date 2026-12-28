// Parse Vue templates, CSS, script bindings and standalone assets without running application code.
import { createHash } from 'node:crypto'
import { posix } from 'node:path'
import { add, admin, checkMedia, checkWidth, css, declaration, hexColor, rawColor } from './design_tokens_css.mjs'

const { parse: sfc } = admin('vue/compiler-sfc')
const { parse: template, NodeTypes } = admin('@vue/compiler-dom')
const babel = admin('@babel/parser')
const { VISITOR_KEYS, getBindingIdentifiers, isFunction } = admin('@babel/types')
const parserOptions = { sourceType: 'module', plugins: ['typescript', 'jsx'] }

// Third-party images have their own brand colours. New/modified assets get the full SVG checks.
const originalLogos = {
  'antdigital.svg': 'a197104cd6d1fd1a48e631c87fed6dabdd2c3c03a8ac809578234b1dfcde7cb8',
  'anthropic.svg': '70b971e49af0e158432a23266fbe2d7f533aceb079dd1598c896c6c312993adf',
  'deepseek.svg': '3d25e87053ca4050f62c69889e1c5dfdb25dc93323096353e5b7444865bcb0c5',
  'doubao.svg': 'b1f1ac0e78a3e5a5a9312fd377948394ac48ba02b1a4bf5258c5cbaaf6df42fe',
  'gemini.svg': '5ed07617cd1bde0ab3205482d1bb4a11c15e20254efe9b6f95d24ddb1aaff0df',
  'kimi.svg': 'd92d07da22a12963a2149d8f4a29b68018346a0581f7e840ae0666acd3963e70',
  'kling.svg': 'e2fe41a2fb4ee2c38eb224f21d3c6aa4f5efff6f0093fffbe15774d6396b0c9c',
  'minimax.svg': '174434d4d0e7507367b5e5f1d054e573e38ea27a558356a913356bef4d55bedf',
  'openai.svg': '89fddcd92e1e78c138ba117902c3df1aa0381c5e10e9b16ac6d4c6567ed989e6',
  'qwen.svg': '827e4f48431243da49bbc0ff072ec819d92eef25046991159b9c2d020c7a7fe8',
  'stepfun.svg': '9a5a58b0ef3c7852b14ba1128b86c2eaac54761577ea69556130d8542f75871b',
  'unisound.svg': '4688518f8b8323e53e4acf4ff24e9ca1c198ad955462ea756fcdb098bbaef6fb',
  'wan.svg': '1dd65f2f39fa99efaba26b057bab5aafeafb5e83e00e4d009eed44c2b2ba0021',
  'xiaomi.svg': 'a73d3fa8a3ea35a5b6a3a786abddd58dace30ede01242879ac734454eb52a8a6',
  'zai.svg': '8be64254a309016c039c682374a3d4122f1f62af29197da30366175a89450062',
}

function originalBrand(path, text) {
  const [app, source, assets, dir, name, ...extra] = path.split('/')
  if (!['control-fe', 'portal-fe'].includes(app) || source !== 'src' || assets !== 'assets' || dir !== 'vendors' || extra.length) return false
  return originalLogos[name] === createHash('sha256').update(text).digest('hex')
}

const paint = new Set(['color', 'fill', 'stroke', 'stop-color', 'flood-color', 'lighting-color', 'font-size', 'font-weight'])
// Element Plus forwards these attributes to DOM style just like Vue's own style binding.
const styleProps = new Set(['style', 'popper-style', 'overlay-style', 'body-style', 'input-style', 'label-style',
  'row-style', 'header-row-style', 'cell-style', 'header-cell-style'])
const hues = new Set(['red', 'volcano', 'orange', 'gold', 'yellow', 'lime', 'green', 'cyan', 'blue', 'geekblue', 'purple', 'magenta'])
const scriptOptions = new Set(['font', 'font-size', 'font-weight', 'box-shadow', 'text-shadow', 'z-index', 'gap', 'row-gap', 'column-gap', 'border-radius'])
for (const property of ['margin', 'padding', 'scroll-margin', 'scroll-padding']) {
  for (const side of ['', '-top', '-right', '-bottom', '-left', '-inline', '-block', '-inline-end', '-inline-start', '-block-end', '-block-start']) {
    scriptOptions.add(property + side)
  }
}

function kebab(key) {
  if (key.startsWith('--')) return key
  return Array.from(key, char => char >= 'A' && char <= 'Z' ? '-' + char.toLowerCase() : char).join('')
}

function literal(node) {
  if (!node) return
  if (['StringLiteral', 'NumericLiteral'].includes(node.type)) return String(node.value)
  if (node.type === 'TemplateLiteral' && !node.expressions.length) return node.quasis[0].value.cooked
  if (node.type === 'UnaryExpression' && node.operator === '-' && node.argument.type === 'NumericLiteral') return '-' + node.argument.value
  if (node.type === 'BinaryExpression' && node.operator === '+') {
    const left = literal(node.left), right = literal(node.right)
    if (left != null && right != null) return left + right
  }
}

// Preserve fixed fragments around runtime values. Never evaluate the expression.
function fragments(node) {
  if (node.type === 'TemplateLiteral') {
    return node.quasis.map((part, i) => part.value.cooked +
      (part.tail ? '' : literal(node.expressions[i]) ?? '?')).join('')
  }
  if (node.type === 'BinaryExpression' && node.operator === '+') return fragments(node.left) + fragments(node.right)
  return literal(node) ?? '?'
}

function paintKey(key) {
  const property = String(key).toLowerCase()
  return ['color', 'colors', 'fill', 'stroke', 'palette', 'background', 'fillstyle', 'strokestyle'].some(s => property.endsWith(s))
}

function colorLiteral(value, named) {
  if (hexColor(value) || (named && value.startsWith('#') && value.includes('?'))) return true
  return (value.includes('(') || named) && rawColor(value, named)
}

function frozenValue(node) {
  if (node?.type === 'CallExpression' && node.callee.object?.name === 'Object' &&
      member(node.callee) === 'freeze' && node.arguments.length === 1) return node.arguments[0]
  return node
}

function paletteDefinition(ctx, node, key) {
  // Only the twelve literal scales and the two neutral marks define colours.
  // CHART_PALETTE and the other CHART_COLORS fields must derive them.
  const fields = frozenValue(node.init)?.properties
  if (!fields) return
  for (const prop of fields) {
    const name = literal(prop.key) ?? prop.key?.name
    if (key === 'CHART_COLORS' && ['neutral', 'paper'].includes(name) && hexColor(literal(prop.value) || '')) {
      ctx.visited.add(prop.value)
    }
    if (key !== 'COLOR_SCALES' || !hues.has(name)) continue
    const colors = frozenValue(prop.value)?.elements
    if (colors?.length !== 10 || !colors.every(item => hexColor(literal(item) || ''))) continue
    for (const color of colors) ctx.visited.add(color)
  }
}

function alternatives(node, visit, conditional = false) {
  if (!node) return
  if (node.type === 'ConditionalExpression') {
    alternatives(node.consequent, visit, true)
    alternatives(node.alternate, visit, true)
  } else if (node.type === 'LogicalExpression') {
    if (node.operator !== '&&') alternatives(node.left, visit, true)
    alternatives(node.right, visit, true)
  } else if (node.type === 'ArrayExpression') {
    for (const item of node.elements) alternatives(item, visit, conditional)
  } else visit(node, conditional)
}

function located(ctx, node) {
  return { ...ctx, line: ctx.line + node.loc.start.line - 1 }
}

function styleValue(ctx, property, node) {
  alternatives(node, branch => {
    if (branch.type === 'NullLiteral' || (branch.type === 'Identifier' && branch.name === 'undefined')) return
    if (ctx.scope === 'script') ctx.visited.add(branch)
    const value = literal(branch)
    if (value != null && value.trim()) declaration({ ...located(ctx, branch), property, value: value.trim() })
    else if (value == null) {
      const text = fragments(branch).trim()
      const item = { ...located(ctx, branch), property, value: text === '?' ? '(dynamic)' : text }
      if (scriptOptions.has(property) || property.endsWith('-radius') || ctx.inlineKind) declaration(item)
      else if (colorLiteral(text, paintKey(property))) add(item, 'raw_color', 'Use the shared colour palette')
    }
  })
}

function inline(ctx, value) {
  add({ ...ctx, property: 'style', value }, 'inline_layout_style', 'Move static styles to a class')
  css(ctx, value)
}

function style(ctx, node) {
  alternatives(node, (part, conditional) => {
    if (ctx.scope === 'template' && part.type === 'Identifier') ctx.styleNames.set(part.name, ctx.inlineKind)
    const value = literal(part)
    if (value != null && value.trim()) return inline(located(ctx, part), value)
    if (part.type === 'TemplateLiteral' || (part.type === 'BinaryExpression' && part.operator === '+')) {
      return css(located(ctx, part), fragments(part))
    }
    if (part.type !== 'ObjectExpression') return
    for (const prop of part.properties) {
      if (prop.type === 'SpreadElement') {
        style(ctx, prop.argument)
        continue
      }
      const property = kebab(literal(prop.key) ?? prop.key.name ?? '')
      const fixed = literal(prop.value)
      if (fixed != null && !conditional) add({ ...located(ctx, prop), property, value: fixed }, 'inline_layout_style', 'Static style binding')
      styleValue(ctx, property, prop.value)
    }
  })
}

function member(node) {
  return node?.property?.name ?? literal(node?.property) ?? node?.name
}

const viewportWidth = Symbol('viewport width')

function viewport(ctx, node) {
  if (node?.type === 'Identifier' && ctx.bindings.has(node.name)) return ctx.bindings.get(node.name) === viewportWidth
  if (member(node) === 'innerWidth') return node.type === 'Identifier' || node.object?.name === 'window'
  return member(node) === 'clientWidth' && member(node.object) === 'documentElement'
}

// Follow local width aliases without confusing the measured size of a card,
// or an argument shadowing a viewport variable, with a responsive breakpoint.
function bind(ctx, id, source) {
  for (const name of Object.keys(getBindingIdentifiers(id))) ctx.bindings.set(name, undefined)
  if (id.type === 'Identifier') {
    const value = viewport(ctx, source) ? viewportWidth : literal(source)
    ctx.bindings.set(id.name, value)
  } else if (id.type === 'ObjectPattern' && source?.name === 'window') {
    for (const prop of id.properties) {
      if (prop.key?.name === 'innerWidth') ctx.bindings.set(prop.value.name, viewportWidth)
    }
  }
}

function comparison(ctx, node) {
  const { left, operator, right } = node
  if (!['>=', '<=', '>', '<'].includes(operator)) return
  const normal = viewport(ctx, left)
  const limit = normal ? right : viewport(ctx, right) ? left : null
  if (!limit) return
  const value = limit.type === 'Identifier' ? ctx.bindings.get(limit.name) : literal(limit)
  if (typeof value !== 'string' || !Number.isFinite(Number(value))) return
  const query = normal ? 'width' + operator + value + 'px' : value + 'px' + operator + 'width'
  checkMedia({ ...located(ctx, node), property: 'innerWidth', value: '(' + query + ')' })
}

function checkCall(ctx, node) {
  const [first, second] = node.arguments
  const name = member(node.callee)
  if (name === 'matchMedia') {
    const value = literal(first)
    if (value == null) add({ ...located(ctx, node), property: name, value: '(dynamic)' }, 'non_standard_breakpoint', 'Use a literal media query')
    else checkMedia({ ...located(ctx, first), property: name, value })
  }
  if (name === 'setProperty' && member(node.callee.object) === 'style') styleValue(ctx, literal(first) || '', second)
  if (name === 'setAttribute') {
    if (literal(first) === 'style') style(ctx, second)
    else if (paint.has(literal(first))) styleValue(ctx, literal(first), second)
  }
  if (name === 'addColorStop') styleValue(ctx, 'color', second)
}

function scriptNode(ctx, node, key) {
  if (node.type === 'CallExpression' || node.type === 'OptionalCallExpression') checkCall(ctx, node)
  if (node.type === 'BinaryExpression') comparison(ctx, node)
  if (node.type === 'ObjectProperty') {
    const prop = kebab(literal(node.key) ?? node.key.name ?? '')
    // Numeric Popper options and financial fields such as marginPct aren't CSS.
    if (scriptOptions.has(prop) && (prop !== 'padding' || node.value.type !== 'NumericLiteral')) styleValue(ctx, prop, node.value)
  }
  if (node.type === 'AssignmentExpression' && member(node.left.object) === 'style') {
    const prop = member(node.left)
    if (prop === 'cssText') style(ctx, node.right)
    else if (prop) styleValue(ctx, kebab(prop), node.right)
  }
  if (node.type !== 'StringLiteral' && node.type !== 'TemplateLiteral' &&
      !(node.type === 'BinaryExpression' && node.operator === '+' && paintKey(key))) return
  const value = fragments(node).trim()
  if (!value) return
  if (!colorLiteral(value, paintKey(key))) return
  add({ ...located(ctx, node), property: key || 'colour', value }, 'raw_color', 'Use the shared colour palette')
  return true
}

function styleInitializer(node) {
  if (node?.type !== 'CallExpression') return node
  if (['ref', 'reactive', 'shallowRef'].includes(node.callee.name)) return node.arguments[0]
  if (node.callee.name === 'computed') return node.arguments[0]?.body
}

function walkScript(ctx, node, key = '') {
  if (!node?.type || ctx.visited.has(node)) return
  if (node.type === 'BlockStatement' || isFunction(node)) {
    ctx = { ...ctx, bindings: new Map(ctx.bindings) }
    for (const param of node.params || []) bind(ctx, param)
  }
  if (node.type === 'VariableDeclarator') {
    bind(ctx, node.id, node.init)
    key = node.id.name
    if (ctx.path === 'common-fe/src/utils/palette.js') paletteDefinition(ctx, node, key)
    if (ctx.styleNames.has(key)) {
      const start = styleInitializer(node.init)
      if (start && start.type !== 'BlockStatement') return style({ ...ctx, inlineKind: ctx.styleNames.get(key) }, start)
    }
  }
  if (node.type === 'ObjectProperty') {
    key = literal(node.key) ?? node.key.name
    if (typeof key === 'string' && styleProps.has(kebab(key))) return style(ctx, node.value)
  }
  if (node.type === 'AssignmentExpression') key = member(node.left) ?? key
  if (scriptNode(ctx, node, key)) return
  for (const field of VISITOR_KEYS[node.type] || []) {
    const child = node[field]
    if (Array.isArray(child)) {
      for (const item of child) walkScript(ctx, item, key)
    } else walkScript(ctx, child, key)
  }
}

function script(ctx, text) {
  walkScript({ ...ctx, scope: 'script', bindings: new Map() }, babel.parse(text, parserOptions))
}

function tagKind(element) {
  let tag = element.tag.toLowerCase().replaceAll('-', '')
  if (tag === 'component') {
    const is = element.props.find(p => p.name === 'is' || p.arg?.content === 'is')
    tag = (is?.exp || is?.value)?.content.toLowerCase().replaceAll('-', '') || ''
  }
  if (tag.includes('eldialog') && tag.includes('eldrawer')) return 'mixed'
  if (tag.includes('editordialog')) {
    const drawer = element.props.some(p => p.name === 'drawer' || (p.arg?.content === 'drawer' && p.exp?.content === 'true'))
    return drawer ? 'editor-drawer' : 'editor'
  }
  if (tag.includes('eldialog')) return 'dialog'
  if (tag.includes('eldrawer')) return 'drawer'
}

function attribute(ctx, kind, key, node, bound) {
  if (!node) return
  if (styleProps.has(key)) {
    const at = { ...ctx, inlineKind: kind }
    return bound ? style(at, node) : inline(at, node.value)
  }
  if (paint.has(key)) return styleValue(ctx, key, node)
  if (key === 'media') return checkMedia({ ...ctx, property: key, value: literal(node) || '' })
  if (!kind || (key !== 'size' && key !== 'width')) return
  alternatives(node, n => {
    if (kind === 'mixed' && ctx.path === 'common-fe/src/components/EditorDialog.vue' &&
        n.type === 'Identifier' && n.name === 'undefined') return
    const width = literal(n)
    const at = { ...located(ctx, n), property: key, value: width ?? '(dynamic)' }
    const mode = kind === 'mixed' ? key === 'size' ? 'drawer' : 'dialog' : kind
    if ((mode === 'dialog') !== (key === 'width')) return add(at, 'non_standard_dialog_width', 'Use the correct width prop')
    checkWidth(at, mode)
  })
}

function attributes(ctx, element) {
  const kind = tagKind(element)
  const classes = element.props.find(prop => prop.name === 'class')?.value?.content.split(' ') || []
  if (kind) {
    for (const cls of classes) {
      if (cls) ctx.dialogsByClass.set(cls, kind.endsWith('drawer') ? 'drawer' : 'dialog')
    }
  }
  let hasTier = false
  for (const prop of element.props) {
    const bound = prop.type === NodeTypes.DIRECTIVE
    if (bound && prop.name !== 'bind') continue
    const name = bound ? prop.arg?.content : prop.name
    const key = name && kebab(name)
    const expr = bound ? prop.exp : prop.value
    if (!expr) continue
    if (key && !paint.has(key) && !styleProps.has(key) && !['media', 'width', 'size'].includes(key)) continue
    if (!kind && (key === 'width' || key === 'size')) continue
    if (key === 'size' || key === 'width') hasTier = true
    const at = located(ctx, expr)
    const node = bound ? babel.parseExpression(expr.content, parserOptions) :
      { type: 'StringLiteral', value: expr.content, loc: { start: { line: 1 } } }
    if (!key && node.type === 'ObjectExpression') {
      for (const p of node.properties) {
        const nested = kebab(literal(p.key) ?? p.key?.name ?? '')
        if (nested === 'size' || nested === 'width') hasTier = true
        attribute(at, kind, nested, p.value, true)
      }
    } else attribute(at, kind, key, node, bound)
  }
  const wrapper = ctx.path === 'common-fe/src/components/EditorDialog.vue' && classes.includes('zw-editor')
  if (kind && !kind.startsWith('editor') && !hasTier && !wrapper) {
    add({ ...located(ctx, element), property: element.tag, value: '(missing)' }, 'non_standard_dialog_width', 'Specify the shared container tier')
  }
}

function markup(ctx, text) {
  const stack = [...template(text).children]
  while (stack.length) {
    const element = stack.pop()
    if (element.type !== NodeTypes.ELEMENT) continue
    attributes(ctx, element)
    if (element.tag === 'style' || element.tag === 'script') {
      for (const child of element.children) {
        const parse = element.tag === 'style' ? css : script
        parse(located(ctx, child), child.content)
      }
    } else stack.push(...element.children)
  }
}

function vue(ctx, text) {
  const { descriptor: file, errors } = sfc(text, { filename: ctx.path })
  if (errors.length) throw errors[0]
  for (const block of [file.template, file.script, file.scriptSetup, ...file.styles]) {
    if (!block) continue
    const allowed = { template: ['html'], style: ['css', 'postcss', 'pcss'], script: ['js', 'jsx', 'ts', 'tsx'] }
    if (block.lang && !allowed[block.type].includes(block.lang)) throw new Error('Unscanned SFC language: ' + block.lang)
    if (block.src) {
      const linked = posix.join(posix.dirname(ctx.path), block.src)
      if (block.type === 'style' && linked.endsWith('.css') && Object.hasOwn(sources, linked)) continue
      throw new Error('External SFC block outside scanned CSS sources: ' + linked)
    }
    const at = located(ctx, block)
    if (block.type === 'template') markup({ ...at, scope: 'template' }, block.content)
    else if (block.type === 'style') css(at, block.content)
    else script(at, block.content)
  }
}

// Wait for the next pipe chunk on Linux and decode UTF-8 only after all bytes arrive.
const chunks = []
for await (const chunk of process.stdin) chunks.push(chunk)
const sources = JSON.parse(Buffer.concat(chunks).toString('utf8'))
const hits = []
for (const [path, text] of Object.entries(sources)) {
  const ctx = { path, hits, line: 1, scope: 'css', dialogsByClass: new Map(), styleNames: new Map(), visited: new WeakSet() }
  const extension = path.split('.').at(-1).toLowerCase()
  try {
    if (extension === 'vue') vue(ctx, text)
    else if (['css', 'pcss', 'postcss'].includes(extension)) css(ctx, text)
    else if (extension === 'svg') {
      if (!originalBrand(path, text)) markup({ ...ctx, scope: 'svg' }, text)
    } else script(ctx, text)
  } catch (error) {
    throw new Error(path + ': ' + error.message, { cause: error })
  }
}
process.stdout.write(JSON.stringify(hits))
