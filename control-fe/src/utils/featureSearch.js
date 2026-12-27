import { english } from '../i18n/en.js'
import { tr } from '../i18n/index.js'

const aliases = {
  'catalog.endpoints': [tr('模型与渠道'), tr('接入点')],
  'catalog.models': ['models'],
  'billing.requests': [tr('账单'), tr('待核账单')],
  observability: ['trace', tr('请求号')],
}

// The same labels are used in the sidebar and the dialog. Resolve both languages
// for the permitted destinations only, once per menu or locale change.
export function featureIndex(groups) {
  const labels = new Map()
  const entries = new Map()
  for (const { title, items } of groups) {
    for (const item of items) {
      if (item.unavailable || entries.has(item.id)) continue
      const terms = [item.label, title, ...(aliases[item.id] || [])].filter(Boolean)
      entries.set(item.id, { item, title, terms })
      for (const term of terms) labels.set(term, [term])
    }
  }
  for (const [zh, en] of Object.entries(english)) {
    labels.get(zh)?.push(en)
    labels.get(en)?.push(zh)
  }
  return Array.from(entries.values(), ({ item, title, terms }) => ({
    item, title,
    terms: terms.flatMap(term => labels.get(term)).map(text => text.toLowerCase()),
  }))
}

export function rejectSearch(value) {
  if (value.length > 128 || value.includes('\n') || value.includes('\r')) return true
  const lower = value.toLowerCase()
  return ['sk-', 'lgo_', 'lgs_', 'authorization:', 'bearer '].some(prefix => lower.includes(prefix))
}

export function searchFeatures(index, value) {
  if (rejectSearch(value)) return []
  const term = value.trim().toLowerCase()
  if (!term) return []
  const exact = [], prefix = [], part = []
  for (const entry of index) {
    if (entry.terms.includes(term)) exact.push(entry)
    else if (entry.terms.some(label => label.startsWith(term))) prefix.push(entry)
    else if (entry.terms.some(label => label.includes(term))) part.push(entry)
  }
  return [...exact, ...prefix, ...part]
}

// GatewayRequestId.createdAt accepts only canonical lowercase UUIDv7 strings.
function isGatewayRequestId(id) {
  if (id.length !== 36 || id[14] !== '7' || !'89ab'.includes(id[19])) return false
  for (let i = 0; i < id.length; i++) {
    const separator = i === 8 || i === 13 || i === 18 || i === 23
    if (separator ? id[i] !== '-' : !'0123456789abcdef'.includes(id[i])) return false
  }
  return true
}

export function searchRequestId(value, traces = []) {
  if (rejectSearch(value)) return ''
  const line = value.trim()
  const header = 'x-request-id:'
  const id = line.toLowerCase().startsWith(header) ? line.slice(header.length).trim() : line
  return isGatewayRequestId(id) || traces.some(row => row.requestId === id) ? id : ''
}

export function searchShortcut(event, inSearch = false) {
  if (event.defaultPrevented || event.repeat || event.isComposing || event.keyCode === 229 ||
      event.altKey || event.shiftKey || event.ctrlKey === event.metaKey || event.key?.toLowerCase() !== 'k') return false
  return inSearch || (!event.target?.isContentEditable &&
    !event.target?.closest?.('input,textarea,select,[role="textbox"],[role="combobox"],.monaco-editor,.cm-editor'))
}
