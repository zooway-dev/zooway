import { computed, ref } from 'vue'
import { bindCommonLocale, interpolate } from '../../../common-fe/src/i18n.js'
import { english } from './en.js'

const preference = 'zooway.locale'

export function initialLocale(browser) {
  try {
    const saved = browser?.localStorage?.getItem(preference)
    if (saved === 'zh-CN' || saved === 'en') return saved
  } catch { /* Browsers can block storage in private mode. */ }
  const nav = browser?.navigator
  for (const language of nav?.languages?.length ? nav.languages : [nav?.language]) {
    const primary = language?.split('-', 1)[0].toLowerCase()
    if (primary === 'en') return 'en'
    if (primary === 'zh') return 'zh-CN'
  }
  return 'zh-CN'
}

export const locale = ref(initialLocale(globalThis.window))
bindCommonLocale(() => locale.value)

export function setLocale(next) {
  if (next !== 'zh-CN' && next !== 'en') return
  locale.value = next
  try { globalThis.window?.localStorage?.setItem(preference, next) } catch { /* Keep the in-memory choice. */ }
}

export function translator(extra) {
  return (source, ...values) => {
    const pattern = locale.value === 'en' ? english[source] ?? extra?.[source] ?? source : source
    return interpolate(pattern, values)
  }
}

export const tr = translator()

// An editable default follows the UI language until the very first input,
// including a deliberate clear. Never translate an operator's draft.
export function editableDefault(initial) {
  const draft = ref()
  return computed({ get: () => draft.value ?? initial(), set: text => { draft.value = text } })
}
