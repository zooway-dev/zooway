import { computed, ref, shallowRef, toValue } from 'vue'
import { english, demoEnglish } from './messages.js'

const storageKey = 'zooway.locale'

export function resolveLocale(saved, languages = []) {
  if (saved === 'en' || saved === 'zh-CN') return saved
  for (const language of languages) {
    const primary = String(language).toLowerCase().split('-')[0]
    if (primary === 'en') return 'en'
    if (primary === 'zh') return 'zh-CN'
  }
  return 'zh-CN'
}

function initialLocale() {
  if (typeof window === 'undefined') return 'zh-CN'
  let saved
  try { saved = window.localStorage?.getItem(storageKey) } catch { /* Storage is optional. */ }
  const browser = window.navigator
  return resolveLocale(saved, browser?.languages?.length ? browser.languages : [browser?.language])
}

export const locale = ref(initialLocale())

export function setLocale(language) {
  if (language !== 'en' && language !== 'zh-CN') return
  locale.value = language
  try { window.localStorage.setItem(storageKey, language) } catch { /* Keep the in-memory preference. */ }
}

// Validation messages may outlive a language switch. Keep the local formatter
// until display, while leaving server-supplied error strings untouched.
export function useMessage() {
  const message = shallowRef('')
  return computed({ get: () => toValue(message.value), set: value => { message.value = value } })
}

// Only translate UI literals. Interpolate in a single pass so placeholder-like
// content in a user name, model ID or error message is never interpreted twice.
export function tr(source, values) {
  const text = locale.value === 'en' ? english[source] ?? demoEnglish[source] ?? source : source
  if (!values) return text
  let result = ''
  let start = 0
  for (let i = 0; i < text.length - 2; i++) {
    if (text[i] !== '{' || text[i + 2] !== '}') continue
    const index = text.charCodeAt(i + 1) - 48
    if (index < 0 || index >= values.length) continue
    result += text.slice(start, i) + (values[index] ?? '')
    i += 2
    start = i + 1
  }
  return result + text.slice(start)
}
