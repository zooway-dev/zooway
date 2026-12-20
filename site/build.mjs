import { execFileSync } from 'node:child_process'
import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { build } from 'vitepress'
import { base, chapters, repo } from './paths.mjs'

// Stage only the public guides. Never let VitePress index the private docs tree.
const guides = existsSync('../public-docs') ? '../public-docs' : '../docs'
const source = './.guides'
if (existsSync('../tools/export_public.sh') && guides !== '../public-docs') throw new Error('Missing public-docs')
const pages = new Map()
for (const [slug] of chapters) {
  const name = slug || 'README'
  const route = (slug || 'index') + '.md'
  pages.set(name + '.md', route)
  pages.set(name + '.zh-CN.md', 'zh/' + route)
}
for (const file of readdirSync(guides)) {
  if (file.endsWith('.md') && !pages.has(file)) throw new Error('Unexpected guide outside the sidebar: ' + file)
}

const CALLOUT_LABELS = {
  NOTE: ['Note', '说明'],
  TIP: ['Tip', '提示'],
  IMPORTANT: ['Important', '重要'],
  WARNING: ['Warning', '注意'],
  CAUTION: ['Caution', '风险警示'],
}

function escapeAttr(text) {
  return text.replaceAll('&', '&amp;').replaceAll('"', '&quot;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
}

function isGithubNavBar(line) {
  const text = line.trim()
  return text.startsWith('English · [') || text.startsWith('[English](')
}

function isGithubFooterBar(line) {
  const text = line.trim()
  return text.startsWith('[') && text.endsWith(')') && text.includes(' · [')
}

function parseAlertKind(line) {
  const text = line.trim()
  if (!text.startsWith('> [!')) return null
  const end = text.indexOf(']')
  if (end < 4) return null
  const key = text.slice(4, end)
  return CALLOUT_LABELS[key] ? key : null
}

// Convert pure GitHub GFM alerts into bespoke localized ZoowayCallout components (zero regexes).
function convertAlerts(lines, zh) {
  const out = []
  for (let i = 0; i < lines.length; i++) {
    const kind = parseAlertKind(lines[i])
    if (!kind) {
      out.push(lines[i])
      continue
    }
    const title = CALLOUT_LABELS[kind][zh ? 1 : 0]
    const body = []
    i++
    while (i < lines.length) {
      const trimmed = lines[i].trimStart()
      if (!trimmed.startsWith('>')) {
        i--
        break
      }
      const rest = trimmed.slice(1)
      body.push(rest.startsWith(' ') ? rest.slice(1) : rest)
      i++
    }
    out.push('<ZoowayCallout kind="' + kind.toLowerCase() + '" title="' + title + '">', '', ...body, '', '</ZoowayCallout>')
  }
  return out
}

function toSiteRoute(href) {
  if (href.startsWith('https://') || href.startsWith('http://') || href.startsWith('mailto:')) return href
  const [pathPart, hashPart] = href.split('#')
  const htmlPath = pathPart.endsWith('.md') ? pathPart.slice(0, -3) + '.html' : pathPart
  return hashPart ? htmlPath + '#' + hashPart : htmlPath
}

// Convert homepage 2-column Markdown tables into tactile Zooway HomeCard grids while keeping GitHub Markdown clean.
function convertHomeTables(lines) {
  const out = []
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]
    const next = lines[i + 1] ?? ''
    if (!line.trim().startsWith('|') || !next.trim().startsWith('| ---')) {
      out.push(line)
      continue
    }
    i += 2
    const cards = []
    while (i < lines.length && lines[i].trim().startsWith('|')) {
      const row = lines[i].trim()
      const parts = row.split('|').slice(1, -1).map(part => part.trim())
      if (parts.length === 2) {
        const tag = parts[0]
        const cell = parts[1]
        const open = cell.indexOf('[')
        const mid = cell.indexOf('](')
        const close = mid > open ? cell.indexOf(')', mid + 2) : -1
        if (open >= 0 && mid > open && close > mid) {
          const title = cell.slice(open + 1, mid)
          const href = toSiteRoute(cell.slice(mid + 2, close))
          let desc = cell.slice(close + 1).trim()
          if (desc.startsWith('—')) desc = desc.slice(1).trim()
          cards.push('  <HomeCard tag="' + escapeAttr(tag) + '" title="' + escapeAttr(title) +
            '" desc="' + escapeAttr(desc) + '" to="' + escapeAttr(href) + '" />')
        }
      }
      i++
    }
    i--
    if (cards.length) {
      out.push('<div class="zw-card-grid">', ...cards, '</div>')
    }
  }
  return out
}

// GitHub raw Markdown keeps top language links and bottom guide links; VitePress already renders them in chrome.
function adaptForSite(doc, route) {
  const zh = route.startsWith('zh/')
  const isHome = route === 'index.md' || route === 'zh/index.md'
  const isReference = route === 'configuration.md' || route === 'zh/configuration.md'
  const lines = doc.replaceAll('\r\n', '\n').split('\n')
  const stripped = []
  let skippedTopNav = false
  let insertedWidget = false
  let seenH1 = false
  for (let i = 0; i < lines.length; i++) {
    const line = lines[i]
    if (!seenH1 && line.startsWith('# ')) {
      seenH1 = true
      stripped.push(line)
      continue
    }
    if (seenH1 && !skippedTopNav && isGithubNavBar(line)) {
      skippedTopNav = true
      if (lines[i + 1]?.trim() === '') i++
      continue
    }
    stripped.push(line)
    if ((isHome || isReference) && seenH1 && !insertedWidget && line.trim() !== '' && !line.startsWith('#') && !isGithubNavBar(line)) {
      insertedWidget = true
      stripped.push('', isHome ? '<TryBanner />' : '<EnvRecipesBar />')
    }
  }
  while (stripped.length && stripped[stripped.length - 1].trim() === '') stripped.pop()
  if (stripped.length && isGithubFooterBar(stripped[stripped.length - 1])) {
    stripped.pop()
    while (stripped.length && stripped[stripped.length - 1].trim() === '') stripped.pop()
  }
  let transformed = convertAlerts(stripped, zh)
  if (isHome) transformed = convertHomeTables(transformed)
  const body = transformed.join('\n') + '\n'
  if (isHome) return '---\npageClass: home-page\n---\n\n' + body
  if (isReference) return '---\npageClass: reference-page\n---\n\n' + body
  return body
}

function prepare() {
  mkdirSync(source + '/zh')
  mkdirSync(source + '/public/illustrations', { recursive: true })
  for (const name of readdirSync('../assets')) {
    if (name.endsWith('.png') || name.startsWith('zooway-logo')) {
      copyFileSync('../assets/' + name, source + '/public/illustrations/' + name)
    }
  }
  for (const [name, route] of pages) {
    let doc = readFileSync(guides + '/' + name, 'utf8')
    // GitHub source links stay relative in Git. In the site, keep guide links and fragments local.
    for (const [file, page] of pages) doc = doc.replaceAll('](' + file, '](/' + page)
    doc = doc.replaceAll('](../assets/', '](/illustrations/').replaceAll('](../', '](' + repo + '/blob/main/')
    writeFileSync(source + '/' + route, adaptForSite(doc, route))
  }
}

rmSync(source, { recursive: true, force: true })
mkdirSync(source)
try {
  prepare()
  await build('.')
} finally {
  rmSync(source, { recursive: true, force: true })
}

const npmCli = process.env.npm_execpath
for (const app of ['portal', 'control']) {
  const out = resolve('dist/demo', app)
  const buildArgs = ['run', 'build', '--', '--mode', 'pages', '--base', base + 'demo/' + app + '/', '--outDir', out]
  if (npmCli) {
    execFileSync(process.execPath, [npmCli, ...buildArgs], {
      cwd: '../' + app + '-fe', env: { ...process.env, VITE_ENABLE_DEMO_MODE: 'true' }, stdio: 'inherit',
    })
  } else {
    execFileSync(process.platform === 'win32' ? 'npm.cmd' : 'npm', buildArgs, {
      cwd: '../' + app + '-fe', env: { ...process.env, VITE_ENABLE_DEMO_MODE: 'true' }, stdio: 'inherit',
    })
  }
  // Also enforce the no-backend guarantee in the browser, including for future demo screens.
  const file = out + '/index.html'
  const policy = "connect-src 'none'; form-action 'none'; img-src 'self' data: blob:; base-uri 'none'"
  const html = readFileSync(file, 'utf8')
  if (!html.includes('<head>')) throw new Error('Missing demo page head')
  writeFileSync(file, html.replace('<head>', '<head><meta http-equiv="Content-Security-Policy" content="' + policy + '">'))
}
