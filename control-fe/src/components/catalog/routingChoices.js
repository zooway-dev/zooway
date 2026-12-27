import { computed, reactive, watch } from 'vue'
import { adminSession, controlApi, hasAnyPerm, hasPerm } from '../../api/client.js'
import { teamLabel as displayTeam } from '../../utils/teamLabel.js'

export function canSearchTeams() {
  return hasAnyPerm(['accounts', 'pricing', 'catalog', 'finance', 'audit'])
}

// Keep only names already selected in this view. Rendering a page of rules must not
// fetch the whole directory or send a separate request for every team on the page.
export function useTeamLabels() {
  const canReadTeams = computed(canSearchTeams)
  const labels = reactive(new Map())
  watch([canReadTeams, () => hasPerm('accounts'), () => adminSession.mode, () => adminSession.userId], () => labels.clear(), { flush: 'sync' })
  function rememberTeam(team) {
    if (canReadTeams.value) labels.set(team.id, team)
  }
  function teamLabel(id) {
    return canReadTeams.value && labels.get(id) ? displayTeam(labels.get(id)) : id
  }
  function isBuiltInTeam(id) {
    return canReadTeams.value && labels.get(id)?.diagnostic === true
  }
  return { canReadTeams, rememberTeam, teamLabel, isBuiltInTeam }
}

export async function teamPage({ q, page, size }) {
  if (!hasPerm('accounts')) return controlApi.searchAccountChoices('teams', { q, page, size })
  const result = await controlApi.getAccountPage('teams', page, size, q)
  return { ...result, items: result.items.map(row => row.diagnostic
    ? { id: row.id, name: displayTeam(row), diagnostic: true } : { id: row.id, name: row.name }) }
}

export async function customerTeamPage({ q, page, size, internalOnly = false, commercialOnly = false }) {
  if (!hasPerm('accounts')) return { total: 0, items: [] }
  const options = internalOnly ? { excludeDiagnostic: true, internalOnly } : { excludeDiagnostic: true }
  if (commercialOnly) options.commercialOnly = true
  const result = await controlApi.getAccountPage('teams', page, size, q, '', options)
  return { ...result, items: result.items.filter(row => !row.diagnostic && (!internalOnly || row.internalUse) &&
    (!commercialOnly || row.personal === false && !row.internalUse))
    .map(({ id, name }) => ({ id, name })) }
}

export async function availableMembers(teamId, { page, size, q }) {
  if (!teamId || !hasPerm('accounts')) return { items: [], total: 0 }
  const result = await controlApi.getAccountPage('users', page, size, q, teamId)
  return {
    ...result,
    items: result.items.map(({ id, login, displayName }) => ({ id, name: [login, displayName].filter(Boolean).join(' · ') })),
  }
}

export async function publicationPage(filters) {
  if (!hasAnyPerm(['catalog', 'audit'])) return { total: 0, items: [] }
  const result = await controlApi.listCatalog('publications', filters)
  // A channel alias is independently selectable even if its model ID matches another entry.
  return { ...result, items: result.items.map(({ publicModel, modelId, active }) => ({
    id: publicModel, name: modelId, modelId, active,
  })) }
}

export function endpointChoice({ id, providerId, modelId, upstreamModel, apiKeyEnv }) {
  return { id, providerId, modelId, upstreamModel, apiKeyEnv }
}

export async function endpointPage(filters) {
  if (!hasAnyPerm(['catalog', 'audit'])) return { total: 0, items: [] }
  const result = await controlApi.listCatalog('endpoints', filters)
  return { ...result, items: result.items.map(endpointChoice) }
}
