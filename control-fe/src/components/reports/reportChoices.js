import { controlApi, hasAnyPerm, hasPerm } from '../../api/client.js'
import { containsModelSecret } from '../catalog/catalogOptions.js'
import { canSearchTeams, endpointPage, publicationPage, teamPage } from '../catalog/routingChoices.js'

// Audit grants access to reports, but not to the live account or business pool lists.
export const teamChoices = () => canSearchTeams() ? teamPage : undefined
export const modelChoices = () => hasAnyPerm(['catalog', 'audit']) ? publicationPage : undefined
export const endpointChoices = () => hasAnyPerm(['catalog', 'audit']) ? endpointPage : undefined

// Auditors and finance staff without directory access can reuse IDs in rows they can already read.
export function reportTeamItems(rows) {
  const teams = new Map()
  for (const row of rows) {
    if (row.teamId && !teams.get(row.teamId)) teams.set(row.teamId, row.teamName || row.team)
  }
  return Array.from(teams, ([id, name]) => ({ id, name }))
}

export function userChoices(teamId) {
  if (!hasPerm('accounts')) {
    if (teamId && hasPerm('audit')) return filters => controlApi.searchAccountChoices('users', filters, teamId)
    return
  }
  return async ({ q, page, size }) => {
    if (!hasPerm('accounts')) return { items: [], total: 0 }
    const result = teamId
      ? await controlApi.listTeamMembers(teamId, { q, page, size })
      : await controlApi.getAccountPage('users', page, size, q)
    return {
      total: result.total,
      items: result.items.map(({ id, displayName, login }) => ({ id, name: [login, displayName].filter(Boolean).join(' · ') })),
    }
  }
}

export function keyItems(rows) {
  return rows.filter(row => row.id && !row.playground && !row.diagnostic && !containsModelSecret(row.id))
    .map(({ id, name, prefix }) => ({
      id,
      name: [name, (prefix?.includes('••••') || prefix?.includes('****')) && prefix].filter(text => text && !containsModelSecret(text)).join(' · '),
    }))
}

export function keyChoices(teamId) {
  if (!teamId || !hasPerm('accounts')) return
  return async filters => {
    if (!hasPerm('accounts')) return { items: [], total: 0 }
    const result = await controlApi.getTeamKeyPage(teamId, filters)
    return { total: result.total, items: keyItems(result.items) }
  }
}

export function matchingPage(rows, { q = '', page = 1, size = 50 }) {
  const term = q.trim().toLowerCase()
  const matches = rows.filter(row => !term || [row.id, row.name].some(text => text?.toLowerCase().includes(term)))
  return { total: matches.length, items: matches.slice((page - 1) * size, page * size) }
}

export function poolChoices(teamId, model) {
  if (!hasPerm('catalog')) return
  // Traffic is filtered by X-Business-Id. More than one pool can serve that ID.
  let choices
  return async filters => {
    if (!hasPerm('catalog')) return { items: [], total: 0 }
    if (!choices) {
      const rows = await controlApi.listBusinessPools()
      const pools = new Map()
      for (const row of rows) {
        if (!row.businessId || (teamId && row.teamId && teamId !== row.teamId)) continue
        if (model && row.publicModel && row.publicModel !== model) continue
        if (!pools.has(row.businessId)) pools.set(row.businessId, [])
        pools.get(row.businessId).push(row.id)
      }
      choices = Array.from(pools, ([id, poolIds]) => ({ id, name: poolIds.join(' · ') }))
    }
    return matchingPage(choices, filters)
  }
}

export function updateFilter(filters, name, value) {
  // Initial links bypass this edit handler and retain all supplied historical IDs.
  const narrowing = value && value !== filters[name]
  if (narrowing && name === 'teamId') {
    if ('userId' in filters) filters.userId = ''
    if ('businessId' in filters) filters.businessId = ''
  }
  if (narrowing && (name === 'teamId' || name === 'userId')) {
    if ('keyId' in filters) filters.keyId = ''
    if ('authKey' in filters) filters.authKey = ''
  }
  filters[name] = value
}

// Keep cross-page filters only for the same request. Never carry a previous team's Key
// or business filter onto a different request, even when the route is stale.
export function requestContext(requestId, row, initial) {
  const sameTeam = !row.teamId || !initial.teamId || row.teamId === initial.teamId
  const previous = requestId === initial.requestId && sameTeam ? initial : {}
  return {
    requestId, teamId: row.teamId || previous.teamId, model: row.publicModel || previous.model,
    keyId: row.keyId || previous.keyId, businessId: row.businessId || previous.businessId,
    endpointId: row.endpointId && row.endpointId !== '—' ? row.endpointId : previous.endpointId,
  }
}
