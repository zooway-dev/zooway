import { computed, reactive, watch } from 'vue'
import { adminSession, controlApi, hasAnyPerm, hasPerm } from '../../api/client.js'

// Keep only names already selected in this view. Rendering a page of rules must not
// fetch the whole directory or send a separate request for every team on the page.
export function useTeamLabels() {
  const canReadTeams = computed(() => hasPerm('accounts'))
  const labels = reactive(new Map())
  watch([canReadTeams, () => adminSession.mode, () => adminSession.userId], () => labels.clear())
  function rememberTeam({ id, name }) {
    if (canReadTeams.value) labels.set(id, name)
  }
  function teamLabel(id) {
    return canReadTeams.value && labels.get(id) ? labels.get(id) + ' · ' + id : id
  }
  return { canReadTeams, rememberTeam, teamLabel }
}

export async function teamPage({ q, page, size }) {
  if (!hasPerm('accounts')) return { total: 0, items: [] }
  const result = await controlApi.getAccountPage('teams', page, size, q)
  return { ...result, items: result.items.map(({ id, name }) => ({ id, name })) }
}

export async function publicationPage(filters) {
  if (!hasAnyPerm(['catalog', 'audit'])) return { total: 0, items: [] }
  const result = await controlApi.listCatalog('publications', filters)
  // A channel alias is independently selectable even if its model ID matches another entry.
  return { ...result, items: result.items.map(({ publicModel, modelId, active }) => ({
    id: publicModel, name: modelId, modelId, active,
  })) }
}

export function endpointChoice({ id, providerId, upstreamModel, apiKeyEnv }) {
  return { id, providerId, upstreamModel, apiKeyEnv }
}

export async function endpointPage(filters) {
  if (!hasAnyPerm(['catalog', 'audit'])) return { total: 0, items: [] }
  const result = await controlApi.listCatalog('endpoints', filters)
  return { ...result, items: result.items.map(endpointChoice) }
}
