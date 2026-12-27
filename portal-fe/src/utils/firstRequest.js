import { reactive } from 'vue'
import { locale, tr } from '../i18n/index.js'
import { personalKey } from './modelKey.js'
import { teamExpired } from './keyExpiry.js'
import { clientOptions, protocolOrder } from './clientSetup.js'
import { compareDecimalStrings, isEpochDate, requestChargeState } from './format.js'
import { isUuid, knownRequestId } from './supportReport.js'

export function manualLink(chapter, site = {}) {
  if (site.hideTenantGuide) return ''
  // A site's own manual has its own anchors. Never append caller or request context.
  if (site.tenantGuideUrl) return site.tenantGuideUrl
  const suffix = locale.value === 'en' ? '' : '.zh-CN'
  return `https://github.com/zooway-dev/zooway/blob/main/docs/quickstart-api${suffix}.md#${chapter}`
}

const demoTargets = new Map()

// Store only published identifiers. Never serialize a form, a Key, a receipt or an API response.
export function targetFields(source) {
  const { publicModel, protocol, client, example } = source || {}
  if (typeof publicModel !== 'string' || !publicModel || publicModel.length > 256 ||
      ['sk-', 'lgs_', 'lgo_', 'lgk_'].some(prefix => publicModel.startsWith(prefix)) ||
      !protocolOrder.includes(protocol)) return {}
  const target = { publicModel, protocol }
  if (example === 'openai' && protocol === 'openai-chat') target.example = example
  if (clientOptions.some(option => option.id === client && option.protocols.includes(protocol))) target.client = client
  return target
}

function pathState(source) {
  const requestId = knownRequestId(source?.requestId) ? source.requestId : ''
  return { ...targetFields(source), requestId, checkedId: requestId === source?.checkedId ? requestId : '' }
}

export function sameTarget(left, right) {
  return !!left?.publicModel && !!left.protocol &&
    left.publicModel === right?.publicModel && left.protocol === right.protocol
}

// Neither an HTTP success nor a stored request number proves delivery.
export function deliveredReceipt(receipt, teamId, requestId) {
  if (!knownRequestId(requestId) || receipt?.ready !== true || receipt.delivered !== true || receipt.requestId !== requestId ||
      receipt.teamId !== teamId || !receipt.publicModel || !protocolOrder.includes(receipt.protocol)) return false
  return receipt.credentialKind === 'playground' ||
    (receipt.credentialKind === 'personal' && isUuid(receipt.keyId))
}

export function reviewableReceipt(receipt, teamId, requestId, internalUse = false) {
  if (!deliveredReceipt(receipt, teamId, requestId)) return false
  const state = requestChargeState(receipt)
  if (internalUse ? state !== 'not_billable' : !['debited', 'free', 'receivable', 'priced'].includes(state)) return false
  if (receipt.billingMode !== undefined &&
      (isEpochDate(receipt.acceptedAt) || !Number.isFinite(Date.parse(receipt.acceptedAt)))) return false
  if (Object.values(receipt.nativeLines || {}).some(line => !(compareDecimalStrings(line?.quantity, '0') >= 0))) return false
  return ['cacheHitTokens', 'cacheMissTokens', 'outputTokens'].every(field =>
    compareDecimalStrings(receipt[field], '0') >= 0)
}

// Web Storage isolates sites by origin. Only visibility persists beyond the current tab.
// A demo reset must never restore a request number into a new set of simulated receipts.
export function firstRequestGuide(mode, userId, teamId, internalUse = false) {
  if (!userId || !teamId) return null
  const key = `zooway.portal.guide.${mode}.${userId}.${teamId}`
  let saved
  try {
    const raw = mode === 'live' ? sessionStorage.getItem(key) : demoTargets.get(key)
    saved = knownRequestId(raw) ? { previous: raw } : JSON.parse(raw || '{}')
  } catch { /* Start without a saved target. */ }
  function persist() {
    const raw = JSON.stringify({ active: guide.active, selection: targetFields(guide.selection),
      playground: pathState(guide.playground), personal: pathState(guide.personal), previous: guide.previous })
    if (mode === 'demo') demoTargets.set(key, raw)
    else {
      try { sessionStorage.setItem(key, raw) } catch { /* Stay in memory. */ }
    }
  }
  const guide = reactive({
    hidden: false,
    reopened: {},
    active: saved?.active === 'personal' ? 'personal' : 'playground',
    selection: targetFields(saved?.selection),
    playground: pathState(saved?.playground),
    personal: pathState(saved?.personal),
    // A previous request can be looked up but does not prove anything about the current target.
    previous: knownRequestId(saved?.previous) ? saved.previous : '',
    get current() { return this[this.active] },
    get requestId() { return this.current.requestId || this.previous },
    skip() {
      guide.hidden = true
      try { localStorage.setItem(key, 'hidden') } catch { /* Storage is optional. */ }
    },
    resume(restart = false) {
      guide.hidden = false
      guide.reopened = restart ? {} : { playground: true, personal: true }
      if (restart) {
        guide.previous = ''
        guide.selection = {}
        guide.active = 'playground'
        guide.playground = pathState()
        guide.personal = pathState()
        demoTargets.delete(key)
        try { sessionStorage.removeItem(key) } catch { /* Stay in memory. */ }
      }
      try { localStorage.removeItem(key) } catch { /* Keep the in-memory choice. */ }
    },
    select(target) {
      guide.selection = targetFields(target)
      persist()
    },
    choose(kind, target, requestId = '') {
      const fields = targetFields(target)
      if (!fields.publicModel || !['personal', 'playground'].includes(kind)) return
      if (requestId && !knownRequestId(requestId)) return
      guide.active = kind
      if (!sameTarget(guide[kind], fields)) {
        // Keep the old number available for lookup without binding it to another alias or protocol.
        if (guide[kind].requestId) guide.previous = guide[kind].requestId
        guide[kind] = pathState()
      }
      const path = guide[kind]
      Object.assign(path, fields)
      if (requestId) {
        if (requestId !== path.requestId) path.checkedId = ''
        path.requestId = requestId
        if (guide.previous === requestId) guide.previous = ''
      }
      if (!fields.example && sameTarget(guide.selection, fields)) fields.example = guide.selection.example
      guide.selection = fields
      persist()
    },
    remember(id, kind, target) {
      if (!knownRequestId(id)) return
      if (kind) return guide.choose(kind, target, id)
      if (id === guide.playground.requestId || id === guide.personal.requestId) return
      guide.previous = id
      persist()
    },
    matches(receipt) {
      const path = guide[receipt?.credentialKind]
      return sameTarget(path, receipt) && path.requestId === receipt.requestId
    },
    collapsed(kind, target) {
      const path = guide[kind]
      return sameTarget(path, target) && !!path.checkedId && path.checkedId === path.requestId && !guide.reopened[kind]
    },
    confirm(receipt) {
      if (!guide.matches(receipt) || !reviewableReceipt(receipt, teamId, receipt.requestId, internalUse)) return
      guide.reopened[receipt.credentialKind] = false
      guide[receipt.credentialKind].checkedId = receipt.requestId
      persist()
    },
  })
  try { guide.hidden = localStorage.getItem(key) === 'hidden' } catch { /* Keep defaults. */ }
  return guide
}

export function keyProblem(key, { team, model, needsConversion, now = Date.now() } = {}) {
  if (key.enabled === false || key.revoked || key.deleted) return tr('此 Key 已停用或吊销。')
  if (key.expiresAt && !(Date.parse(key.expiresAt) > now)) return tr('此 Key 已过期或到期时间无效。')
  if (!team?.internalUse && compareDecimalStrings(key.budgetLimit, '0') > 0 && compareDecimalStrings(key.budgetUsed, key.budgetLimit) >= 0) {
    return tr('此 Key 的本期预算已用完。')
  }
  if (model && key.allowedModels?.length && !key.allowedModels.includes(model)) return tr('此 Key 未授权所选模型。')
  if (needsConversion && !key.protocolConversionEffective) return tr('此协议需要团队和 Key 同时开启协议转换。')
  return ''
}

// Team administrators can see other members' keys. Only suggest the caller's unexpired keys.
export function usableKeys(keys, userId, team, model, { needsConversion, now = Date.now() } = {}) {
  if (!team.models?.includes(model) || teamExpired(team, now) || (needsConversion && !team.allowProtocolConversion)) return []
  return keys.filter(key => personalKey(key, userId, team.id) && !keyProblem(key, { team, model, needsConversion, now }))
}
