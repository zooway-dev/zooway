import { explicitDiagnostics } from '../utils/teamLabel.js'

export function demoPersonal(state, team) {
  return team?.personal === true || Boolean(team && state.users?.some(user => user.personalTeamId === team.id))
}

// Match the live distinction between stored grants, eligible teams and usable routes.
export function demoAudience(pub, group, tags) {
  return !pub.groupIds?.length && !pub.contractTags?.length ||
    !!pub.groupIds?.includes(group) || !!pub.contractTags?.some(tag => tags.includes(tag))
}

export function demoGrant(team, pub) {
  if (!team || !pub || team.deleted || pub.deleted) return false
  if (explicitDiagnostics(team)) return !!team.models?.includes(pub.publicModel)
  if (team.diagnostic) return !team.deniedModels?.includes(pub.publicModel)
  return !!(pub.openToAllTeams || team.models?.includes(pub.publicModel))
}

export function demoAccess(team, pub) {
  return demoGrant(team, pub) && ((team.diagnostic && !explicitDiagnostics(team)) ||
    demoAudience(pub, team.pricingGroup, team.tags || []))
}

function available(state, pub) {
  if (pub.deleted || !pub.active) return false
  const routes = Object.entries(pub.apiEndpoints || {})
  return pub.endpoints?.some(link => {
    const ep = state.endpoints?.find(e => e.id === link.endpointId && !e.deleted && e.enabled)
    if (!ep || link.deleted) return false
    const apis = ep.approvedProtocols ?? ep.protocols ?? []
    return routes.length ? routes.some(([api, ids]) => apis.includes(api) && ids.includes(ep.id)) : apis.length > 0
  })
}

export function demoEffectiveModels(state, team) {
  const publications = state.publications || []
  const names = new Set(team.diagnostic && !explicitDiagnostics(team) ? [] : team.models)
  for (const pub of publications) {
    if (available(state, pub) && demoAccess(team, pub)) names.add(pub.publicModel)
    else names.delete(pub.publicModel)
  }
  return [...names]
}

export function demoScope(state, pub) {
  const authorizedTeamCount = available(state, pub) ? (state.teams || []).filter(team =>
    !team.diagnostic && !team.expired && !(Date.parse(team.expiresAt) <= Date.now()) && demoAccess(team, pub)).length : 0
  const protocols = new Map()
  const routes = pub.apiEndpoints || {}
  for (const link of pub.active && !pub.deleted ? pub.endpoints || [] : []) {
    const ep = state.endpoints?.find(row => row.id === link.endpointId && !row.deleted && row.enabled)
    if (!ep || link.deleted) continue
    for (const api of ep.approvedProtocols ?? ep.protocols ?? []) {
      if (Object.keys(routes).length && !routes[api]?.includes(ep.id)) continue
      if (!protocols.has(api)) protocols.set(api, new Set())
      protocols.get(api).add(ep.protocolConversions?.[api] || '')
    }
  }
  const protocolSupport = Array.from(protocols, ([protocol, targets]) => ({
    protocol, mode: !targets.has('') ? 'converted' : targets.size > 1 ? 'mixed' : 'native',
    conversions: [...targets].filter(Boolean).map(outboundProtocol => ({ outboundProtocol, limitations: [] })),
  }))
  const { metadata, purchaseReference, ...fields } = pub
  return { ...fields, openToAllTeams: pub.openToAllTeams === true, authorizedTeamCount, protocolSupport }
}
