import { computed, ref, shallowRef, toValue } from 'vue'
import { bindCommonLocale, interpolate } from '../../../common-fe/src/i18n.js'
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
bindCommonLocale(() => locale.value)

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
  return interpolate(text, values)
}
