import { reactive } from 'vue'
import { locale } from '../i18n/index.js'
import { personalKey } from './modelKey.js'
import { knownRequestId } from './supportReport.js'

export function manualLink(chapter, site = {}) {
  if (site.hideTenantGuide) return ''
  // A site's own manual has its own anchors. Never append caller or request context.
  if (site.tenantGuideUrl) return site.tenantGuideUrl
  const suffix = locale.value === 'en' ? '' : '.zh-CN'
  return `https://github.com/zooway-dev/zooway/blob/main/docs/quickstart-api${suffix}.md#${chapter}`
}

// The browser isolates origins. A skipped guide is a preference, never evidence of a call.
// Only a recognized request number may survive a reload in this tab. Demo receipts live in memory.
export function firstRequestGuide(mode, userId, teamId) {
  if (!userId || !teamId) return null
  const key = `zooway.portal.guide.${mode}.${userId}.${teamId}`
  const guide = reactive({
    hidden: false,
    requestId: '',
    skip() {
      guide.hidden = true
      try { localStorage.setItem(key, 'hidden') } catch { /* Storage is optional. */ }
    },
    resume(restart = false) {
      guide.hidden = false
      if (restart) guide.requestId = ''
      try {
        localStorage.removeItem(key)
        if (restart) sessionStorage.removeItem(key)
      } catch { /* Keep the in-memory choice. */ }
    },
    remember(id) {
      if (guide.hidden || !knownRequestId(id)) return
      guide.requestId = id
      if (mode === 'live') {
        try { sessionStorage.setItem(key, id) } catch { /* Stay in memory. */ }
      }
    },
  })
  try {
    guide.hidden = localStorage.getItem(key) === 'hidden'
    const id = mode === 'live' && sessionStorage.getItem(key)
    if (knownRequestId(id)) guide.requestId = id
  } catch { /* Use the defaults when storage is unavailable. */ }
  return guide
}

// Team administrators can see other members' keys. Only suggest the caller's unexpired keys.
export function usableKeys(keys, userId, team, model) {
  if (!team.models?.includes(model)) return []
  return keys.filter(key => personalKey(key, userId, team.id) &&
    (!key.expiresAt || Date.parse(key.expiresAt) > Date.now()) &&
    (!key.allowedModels?.length || key.allowedModels.includes(model)))
}
