import { containsModelSecret } from './format.js'
import { guideProtocols, published, selection, validEndpoint } from './firstSteps.js'

// The endpoint can serve several names, each with its own protocol routes. A
// check for one of those names must never include another name's protocols.
export function deliveryProtocols(data, publication = data.publication) {
  const usable = publication ? published : validEndpoint
  return guideProtocols.filter(protocol => usable({
    ...data, publication, target: { ...data.target, publicModel: publication?.publicModel, protocol },
  }))
}

export function sameProbeTarget(data, evidence) {
  if (!evidence?.catalogRevision || typeof evidence.catalogRevision !== 'string' || evidence.media) return false
  const { target, endpoint, model } = data
  return evidence.endpointId === target.endpointId && evidence.protocol === target.protocol &&
    evidence.publicModel === target.publicModel && evidence.providerId === endpoint.providerId &&
    evidence.providerModel === (endpoint.upstreamModel || model.modelCode || model.id) &&
    (!endpoint.catalogRevision || String(endpoint.catalogRevision) === evidence.catalogRevision)
}

// A customer selection never determines the payer for a diagnostic probe.
export function preparationTarget(step, data, facts, teamId) {
  if (!['specs', 'purchase', 'sale', 'diagnostic'].includes(step) || !sameProbeTarget(data, facts) ||
      facts.modelId !== data.model.id || !Number.isSafeInteger(Number(facts.catalogRevision))) return null
  const target = selection({ ...data.target, teamId })
  if (!target.protocol || !target.endpointId || !target.publicModel || !target.modelId) return null
  const { providerId, providerModel, catalogRevision, teamId: diagnosticTeamId } = facts
  if ([providerId, providerModel].some(id => !id || containsModelSecret(id)) ||
      diagnosticTeamId && containsModelSecret(diagnosticTeamId)) return null
  return { ...target, step, providerId, upstreamModel: providerModel, catalogRevision, diagnosticTeamId }
}

export function samePreparation(facts, target) {
  return !!facts && !!target && facts.endpointId === target.endpointId && facts.modelId === target.modelId &&
    facts.protocol === target.protocol && facts.publicModel === target.publicModel &&
    facts.providerId === target.providerId && facts.providerModel === target.upstreamModel &&
    String(facts.catalogRevision) === String(target.catalogRevision) && facts.teamId === target.diagnosticTeamId
}
