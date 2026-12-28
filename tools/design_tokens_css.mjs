// Rules shared by PostCSS declarations, SVG attributes and literal Vue/JS style values.
import { createRequire } from 'node:module'

export const admin = createRequire(new URL('../control-fe/package.json', import.meta.url))
const postcss = admin('postcss')
const base = 'common-fe/src/styles/base.css'
const spacing = { hairline: 1, 1: 2, 2: 4, 3: 8, 4: 12, 5: 16, 6: 24, 7: 32, 8: 48, 9: 64 }
const radii = { xs: 4, sm: 8, md: 12, lg: 16, full: 999 }
const weights = { regular: 400, medium: 500, semibold: 600, bold: 700 }
const fonts = [12, 13, 14, 16, 18, 20, 24, 28, 32]
const layers = { base: 1, sticky: 10, header: 100, overlay: 500 }
const dialogs = { sm: 520, md: 680, lg: 860 }
const drawers = { md: 640, lg: 760 }
const controls = { '--form-control-height': '32px', '--compact-control-height': '28px', '--touch-control-height': '44px' }
const scales = new Map()

function addScale(name, values, unit, category) {
  for (const [suffix, value] of Object.entries(values)) {
    scales.set('--' + name + '-' + suffix, { value: value + unit, category })
  }
}

addScale('space', spacing, 'px', 'non_scale_px')
addScale('radius', radii, 'px', 'non_scale_radius')
addScale('weight', weights, '', 'non_scale_typography')
addScale('font-size', Object.fromEntries(fonts.map(n => [n, n])), 'px', 'non_scale_typography')
addScale('z', layers, '', 'non_standard_z_index')
addScale('dialog', dialogs, 'px', 'non_standard_dialog_width')
addScale('drawer', drawers, 'px', 'non_standard_dialog_width')
for (const [key, value] of Object.entries(controls)) scales.set(key, { value, category: 'non_scale_px' })

const shadows = new Set([
  '--shadow-card', '--shadow-segment', '--shadow-popover', '--shadow-modal',
  '--ring-border', '--ring-control', '--ring-hover', '--ring-focus', '--ring-selected', '--ring-highlight',
])
const colors = new Set([
  '--bg', '--surface', '--surface-subtle', '--surface-hover', '--rail-glass', '--surface-glass', '--topbar-glass',
  '--segment-bg', '--scrim', '--border', '--border-subtle', '--border-strong', '--control-border', '--text', '--text-secondary', '--text-muted',
  '--accent', '--accent-hover', '--accent-active', '--accent-soft', '--accent-soft-text',
  '--ok', '--ok-soft', '--warn', '--warn-soft', '--danger', '--danger-soft', '--info', '--info-soft',
])
const paintProperties = new Set(['color', 'background', 'background-image', 'stroke', 'fill', 'outline', 'text-decoration', 'border'])
const reset = new Set(['inherit', 'initial', 'unset', 'revert', 'revert-layer'])
const colorFunctions = new Set(['rgb', 'rgba', 'hsl', 'hsla', 'hwb', 'lab', 'lch', 'oklab', 'oklch', 'color', 'device-cmyk'])
const colorNames = new Set(('aliceblue antiquewhite aqua aquamarine azure beige bisque black blanchedalmond blue blueviolet brown ' +
  'burlywood cadetblue chartreuse chocolate coral cornflowerblue cornsilk crimson cyan darkblue darkcyan darkgoldenrod ' +
  'darkgray darkgreen darkgrey darkkhaki darkmagenta darkolivegreen darkorange darkorchid darkred darksalmon darkseagreen ' +
  'darkslateblue darkslategray darkslategrey darkturquoise darkviolet deeppink deepskyblue dimgray dimgrey dodgerblue ' +
  'firebrick floralwhite forestgreen fuchsia gainsboro ghostwhite gold goldenrod gray green greenyellow grey honeydew ' +
  'hotpink indianred indigo ivory khaki lavender lavenderblush lawngreen lemonchiffon lightblue lightcoral lightcyan ' +
  'lightgoldenrodyellow lightgray lightgreen lightgrey lightpink lightsalmon lightseagreen lightskyblue lightslategray ' +
  'lightslategrey lightsteelblue lightyellow lime limegreen linen magenta maroon mediumaquamarine mediumblue mediumorchid ' +
  'mediumpurple mediumseagreen mediumslateblue mediumspringgreen mediumturquoise mediumvioletred midnightblue mintcream ' +
  'mistyrose moccasin navajowhite navy oldlace olive olivedrab orange orangered orchid palegoldenrod palegreen paleturquoise ' +
  'palevioletred papayawhip peachpuff peru pink plum powderblue purple rebeccapurple red rosybrown royalblue saddlebrown ' +
  'salmon sandybrown seagreen seashell sienna silver skyblue slateblue slategray slategrey snow springgreen steelblue ' +
  'tan teal thistle tomato turquoise violet wheat white whitesmoke yellow yellowgreen').split(' '))

export function hexColor(word) {
  return word.startsWith('#') && [4, 5, 7, 9].includes(word.length) &&
    Array.from(word.slice(1)).every(c => '0123456789abcdefABCDEF'.includes(c))
}

// Skip quoted content and external URL fragments. A literal colour in embedded SVG is still a colour.
function quotedEnd(text, i) {
  const quote = text[i]
  for (let j = i + 1; j < text.length; j++) {
    if (text[j] === '\\') j++
    else if (text[j] === quote) return j
  }
  return text.length
}

export function rawColor(value, named = true) {
  const text = value.toLowerCase()
  let i = 0
  while (i < text.length) {
    if (text[i] === '"' || text[i] === "'") {
      i = quotedEnd(text, i) + 1
      continue
    }
    const start = i
    while (i < text.length && 'abcdefghijklmnopqrstuvwxyz0123456789-#_'.includes(text[i])) i++
    const word = text.slice(start, i)
    if (hexColor(word) || (named && colorNames.has(word))) return word
    if (text[i] === '(' && colorFunctions.has(word)) return word
    if (word === 'url' && text[i] === '(') {
      const end = text.indexOf(')', i)
      const url = text.slice(i, end < 0 ? text.length : end)
      if (url.includes('data:image/svg+xml') && (url.includes('%23') || url.includes('#'))) return 'svg'
      i = end < 0 ? text.length : end + 1
    } else if (i === start) i++
  }
  return ''
}

function invalidColor(key, value) {
  // Only colour-bearing declarations interpret names. E.g. animation: green 1s is a keyframe reference.
  const paint = paintProperties.has(key) || key.endsWith('-color') || key.startsWith('border-')
  if (rawColor(value, paint || key.startsWith('--') || key.includes('shadow') || key.includes('filter'))) return true
  if (!paint || !value.includes('var(') || key.includes('radius') || key.endsWith('-width')) return false
  for (const expression of value.split('var(').slice(1)) {
    const token = expression.split(')', 1)[0].split(',', 1)[0].trim()
    if (!colors.has(token) && !token.startsWith('--el-') && !scales.has(token)) return true
  }
  return false
}

function compact(text) {
  return text.split(' ').join('').split('\t').join('').split('\n').join('').split('\r').join('')
}

export function add(ctx, category, detail) {
  const { path, line, scope, property, value } = ctx
  ctx.hits.push({ path, line, scope, property, value, category, detail })
}

function validBand(text, n) {
  const px = n + 'px'
  return ['min-width:' + px, 'width>=' + px, px + '<=width', 'width<' + px, px + '>width'].includes(text)
}

function validQuery(query, limits) {
  if (limits.some(n => validBand(query, n))) return true
  const [a, b] = query.split('width')
  if (!a || !b || query.indexOf('width') !== query.lastIndexOf('width')) return false
  return limits.some(lower => limits.some(upper => lower < upper &&
    ((a === lower + 'px<=' && b === '<' + upper + 'px') || (a === upper + 'px>' && b === '>=' + lower + 'px'))))
}

export function checkMedia(ctx) {
  const limits = ctx.path.startsWith('control-fe/') ? [600, 840, 901, 1200, 1280, 1440] : [600, 840, 1200]
  const text = compact(ctx.value.toLowerCase())
  for (const part of text.split('(').slice(1)) {
    const query = part.split(')', 1)[0]
    if (!query.includes('width')) continue
    if (!validQuery(query, limits)) add(ctx, 'non_standard_breakpoint', query)
  }
}

export function checkWidth(ctx, kind) {
  const value = compact(ctx.value)
  if (kind === 'editor' || kind === 'editor-drawer') {
    if (Object.hasOwn(kind === 'editor' ? dialogs : drawers, value)) return
    return add(ctx, 'non_standard_dialog_width', 'Use EditorDialog size sm/md/lg')
  }
  const widths = kind === 'dialog' ? dialogs : drawers
  for (const size of Object.keys(widths)) {
    const token = 'var(--' + kind + '-' + size + ')'
    if (value === token || value === 'min(' + token + ',calc(100vw-32px))' ||
        value === 'min(' + token + ',calc(100vw-var(--space-7)))') return
  }
  add(ctx, 'non_standard_dialog_width', 'Use a shared ' + kind + ' width token')
}

function reference(text, values) {
  return text.startsWith('var(') && text.endsWith(')') && values.has(text.slice(4, -1).trim())
}

const spaces = new Set([...scales.keys()].filter(x => x.startsWith('--space-')))
const corners = new Set([...scales.keys()].filter(x => x.startsWith('--radius-')))
const sizes = new Set([...scales.keys()].filter(x => x.startsWith('--font-size-')))
const bold = new Set([...scales.keys()].filter(x => x.startsWith('--weight-')))
const indices = new Set([...scales.keys()].filter(x => x.startsWith('--z-')))
const heights = new Set(Object.keys(controls))
const elementHeights = new Set(['--el-button-size', '--el-input-height', '--el-component-size'])
const zero = x => ['0', '-0', '0px', '-0px'].includes(x)

function validSpace(part) {
  if (zero(part) || ['auto', 'normal'].includes(part) || reference(part, spaces)) return true
  const text = compact(part)
  return [...spaces].some(t => text === 'calc(-1*var(' + t + '))' || text === 'calc(var(' + t + ')*-1)' ||
    text === 'calc(var(--depth)*var(' + t + '))')
}

function checkFont(ctx, key) {
  const parts = postcss.list.space(ctx.value.split('/', 1)[0])
  if (key.includes('font-weight') && reference(ctx.value, bold)) return
  if (key.includes('font-size') && reference(ctx.value, sizes)) return
  if (key === 'font') {
    const sizeIndex = parts.findIndex(p => reference(p, sizes))
    if (sizeIndex >= 0 && parts.slice(0, sizeIndex).every(p => ['italic', 'normal', 'oblique'].includes(p) || reference(p, bold))) return
  }
  add(ctx, 'non_scale_typography', 'Use shared font size and weight tokens')
}

function lastCompound(selector) {
  const unwrapped = selector.replaceAll(':deep(', ' ').replaceAll(':global(', ' ').replaceAll(')', '').replaceAll('>', ' ')
  return postcss.list.space(unwrapped).at(-1) || ''
}

function controlHeight(key, selector) {
  if (elementHeights.has(key)) return true
  if (!['height', 'min-height'].includes(key)) return false
  const controls = ['el-input', 'el-input__wrapper', 'el-select', 'el-select__wrapper', 'el-button', 'el-date-editor']
  return postcss.list.comma(selector).some(part =>
    lastCompound(part).split(':')[0].split('.').some(name => controls.includes(name)))
}

function container(key, selector, ctx) {
  if (key === '--el-dialog-width') return 'dialog'
  if (key === '--el-drawer-size') return 'drawer'
  if (!['width', 'inline-size', 'max-width', 'min-width', 'min-inline-size', 'max-inline-size'].includes(key)) return ''
  if (ctx.inlineKind) return ctx.inlineKind.endsWith('drawer') ? 'drawer' : 'dialog'
  for (const part of postcss.list.comma(selector)) {
    const cls = lastCompound(part).split('.').map(x => x.split(':')[0])
    if (cls.includes('el-drawer')) return 'drawer'
    if (cls.includes('zw-editor') || cls.includes('el-dialog') || cls[0] === 'dialog') return 'dialog'
    const named = cls.find(name => ctx.dialogsByClass.has(name))
    if (named) return ctx.dialogsByClass.get(named)
  }
  return ''
}

function custom(ctx, key) {
  const text = ctx.value
  const lengths = postcss.list.space(text).filter(x => zero(x) ||
    ['px', 'rem', 'em', 'pt'].some(unit => x.endsWith(unit) && Number.isFinite(Number(x.slice(0, -unit.length)))))
  const geometry = ['-width', '-height', '-size', '-w', '-h', '-max'].some(suffix => key.endsWith(suffix))
  if (text.includes('shadow(') || key.includes('shadow') || key.startsWith('--ring-')) {
    if (text !== 'none' && !reference(text, shadows)) add(ctx, 'raw_shadow', 'Shadow must use a shared token')
  } else if (key.includes('z-index') || key.startsWith('--z-')) {
    if (!zero(text) && !reference(text, indices)) add(ctx, 'non_standard_z_index', 'Use shared layer tokens')
  } else if (key.startsWith('--dialog-') || key.startsWith('--drawer-')) {
    add(ctx, 'non_standard_dialog_width', 'Unknown width tier')
  } else if (key.startsWith('--radius-')) {
    add(ctx, 'non_scale_radius', 'Unknown radius tier')
  } else if (key.startsWith('--weight-')) {
    add(ctx, 'non_scale_typography', 'Unknown weight tier')
  } else if (lengths.length >= 2) {
    add(ctx, 'raw_shadow', 'Custom property stores raw lengths')
  } else if (key.startsWith('--space-') || key.includes('gutter') || key.includes('padding') || key.includes('gap') ||
      (!geometry && lengths.length && !zero(text))) {
    if (!key.startsWith('--el-') || !validSpace(text)) add(ctx, 'non_scale_px', 'Do not redefine spacing')
  }
}

export function declaration(ctx, selector = '') {
  const { property: key, value } = ctx
  const central = ctx.path === base && selector === ':root' && ctx.scope === 'css'
  const token = scales.get(key)
  if (token) {
    if (central && token.value === value) return
    if (key === '--form-control-height' && reference(value, heights)) return
    return add(ctx, token.category, 'Expected central definition ' + token.value)
  }
  if (central && colors.has(key)) return
  if (shadows.has(key)) {
    if (!central && invalidColor(key, value)) add(ctx, 'raw_color', 'Use a shared semantic colour')
    if (!central || value === 'none' || reset.has(value)) add(ctx, 'raw_shadow', 'Keep the shared shadow or focus ring definition')
    return
  }
  if (invalidColor(key, value) || colors.has(key)) add(ctx, 'raw_color', 'Use a shared semantic colour')
  if (reset.has(value)) return
  const kind = container(key, selector, ctx)
  if (kind && key.startsWith('max-') && ['100%', '100vw', 'calc(100vw-32px)', 'calc(100vw-var(--space-7))'].includes(compact(value))) return
  if (kind && key.startsWith('min-') && zero(value)) return
  if (kind) return checkWidth(ctx, kind)
  if (key === 'box-shadow' || key === 'text-shadow' || value.includes('drop-shadow(')) {
    if (value !== 'none' && !postcss.list.comma(value).every(part => reference(part, shadows))) {
      add(ctx, 'raw_shadow', 'Use a shared shadow or ring')
    }
  } else if (key === 'z-index') {
    if (!['0', 'auto'].includes(value) && !reference(value, indices)) add(ctx, 'non_standard_z_index', 'Use a shared layer')
  } else if (key.includes('font-size') || key.includes('font-weight') || key === 'font') {
    checkFont(ctx, key)
  } else if (key.endsWith('-radius') || key.includes('border-radius-')) {
    for (const part of postcss.list.space(value.replaceAll('/', ' '))) {
      if (!zero(part) && part !== '50%' && !reference(part, corners)) add(ctx, 'non_scale_radius', part)
    }
  } else if (['margin', 'padding', 'scroll-margin', 'scroll-padding'].some(p => key === p || key.startsWith(p + '-')) ||
    key === 'gap' || key.endsWith('-gap') || key === 'border-spacing') {
    for (const part of postcss.list.space(value)) {
      if (!validSpace(part)) add(ctx, 'non_scale_px', part)
    }
  } else if (controlHeight(key, selector)) {
    if (!key.startsWith('--') && reference(value, elementHeights)) return
    if (value !== 'auto' && !reference(value, heights)) add(ctx, 'non_scale_px', 'Use a shared control height')
  } else if (key.startsWith('--')) custom(ctx, key)
}

export function css(ctx, text) {
  const root = postcss.parse(text, { from: ctx.path })
  root.walkDecls(decl => {
    const selector = decl.parent.selector || ''
    const line = ctx.line + decl.source.start.line - 1
    let property = decl.prop.startsWith('--') ? decl.prop : decl.prop.toLowerCase()
    if (decl.parent.name === 'property' && property === 'initial-value') property = decl.parent.params.trim()
    declaration({ ...ctx, line, property, value: decl.value.trim() }, selector)
  })
  root.walkAtRules(rule => {
    if (!['media', 'import'].includes(rule.name.toLowerCase())) return
    checkMedia({ ...ctx, property: '@' + rule.name, line: ctx.line + rule.source.start.line - 1, value: rule.params })
  })
}
