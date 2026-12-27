import { tr } from '../../i18n/index.js'

// Both entry points start private. An omitted all-team grant stays off on creation,
// including for catalog administrators without permission to manage team access.
export function publicationDraft(modelId, endpointId, { protocols = [] } = {}) {
  return {
    modelId, active: true, guestVisible: false, guestPriceMode: 'NONE',
    endpoints: endpointId ? [{ endpointId, publicQuote: false }] : [],
    apiEndpoints: Object.fromEntries(protocols.map(api => [api, [endpointId]])),
  }
}

// A default route makes *all* inbound protocols of a candidate available. Only
// extend it when every native protocol is already offered, without conversions.
async function coveredByExistingEndpoints(publication, endpoint, readEndpoint) {
  if (Object.keys(endpoint.protocolConversions || {}).length) return false
  const remaining = new Set(endpoint.protocols)
  for (const link of publication.endpoints) {
    const current = await readEndpoint(link.endpointId)
    if (current?.catalogRevision !== publication.catalogRevision) return false
    if (current.modelId !== publication.modelId || !current.enabled || current.validationStatus !== 'passed') continue
    for (const api of current.approvedProtocols || []) {
      if (current.protocols.includes(api)) remaining.delete(api)
    }
    if (!remaining.size) return true
  }
  return false
}

// Replace the implicit all-protocol map only with the same native and converted
// routes, in the same order. Never add the alternate to a second protocol.
export function explicitRoutes(orderedEndpoints) {
  const routes = new Map()
  for (const endpoint of orderedEndpoints) {
    if (!endpoint?.protocols?.length) return null
    const apis = new Set([...endpoint.protocols, ...Object.keys(endpoint.protocolConversions || {})])
    for (const api of apis) {
      if (api === 'bedrock-converse') continue
      if (!routes.has(api)) routes.set(api, [])
      routes.get(api).push(endpoint.id)
    }
  }
  return Object.fromEntries(routes)
}

async function mixedChange(publication, endpoint, protocol, readEndpoint) {
  const expectedRevision = publication.catalogRevision
  let routes = publication.apiEndpoints || {}
  if (!Object.keys(routes).length) {
    const existing = []
    for (const link of publication.endpoints) {
      const row = await readEndpoint(link.endpointId)
      if (row?.catalogRevision !== expectedRevision || row.id !== link.endpointId ||
          row.modelId !== (link.modelId || publication.modelId)) return { issue: 'revision' }
      existing.push(row)
    }
    routes = explicitRoutes(existing)
  }
  const order = routes?.[protocol]
  if (!order?.length || order.includes(endpoint.id)) return { issue: 'scope' }
  const endpoints = publication.endpoints.map(link => ({
    endpointId: link.endpointId, publicQuote: link.publicQuote === true, modelId: link.modelId || publication.modelId,
  }))
  if (!endpoints.some(link => link.endpointId === endpoint.id)) {
    endpoints.push({ endpointId: endpoint.id, modelId: endpoint.modelId, publicQuote: false })
  }
  const apiEndpoints = { ...routes, [protocol]: [...order, endpoint.id] }
  return {
    expectedRevision, protocols: [protocol], order: apiEndpoints[protocol],
    payload: { modelId: publication.modelId, allowMixedModels: true, endpoints, apiEndpoints },
  }
}

// A successful preview is usable only for these exact candidates and their models.
export function verifyMixedPreview(preview, payload, revision) {
  const rows = preview?.endpoints
  const stale = () => new Error(tr('模型与渠道配置已变化或无法核实。请重新检查后再预览。'))
  if (!preview?.allowMixedModels || preview.modelId !== payload.modelId ||
      preview.catalogRevision == null || revision != null && String(preview.catalogRevision) !== String(revision) ||
      !Array.isArray(rows) || rows.length !== payload.endpoints.length) throw stale()
  const foreign = new Set()
  for (const [index, row] of rows.entries()) {
    const expected = payload.endpoints[index]
    if (!row.modelId || !row.providerId || expected.endpointId !== row.endpointId ||
        row.modelId !== expected.modelId || row.publicQuote !== expected.publicQuote) throw stale()
    if (row.modelId !== payload.modelId) foreign.add(row.endpointId)
  }
  const routes = []
  for (const [api, ids] of Object.entries(payload.apiEndpoints)) {
    if (!ids.some(id => foreign.has(id))) continue
    const specs = preview.mixedRoutes?.[api]
    if (!specs || !(specs.contextWindow > 0) || !(specs.maxOutputTokens > 0) ||
        !specs.inputModalities?.includes('text') || !specs.outputModalities?.includes('text')) throw stale()
    routes.push({ api, specs, candidates: ids.map(id => rows.find(row => row.endpointId === id)) })
  }
  if (!routes.length || routes.some(route => route.candidates.includes(undefined))) throw stale()
  return { catalogRevision: preview.catalogRevision, routes }
}

export async function publicationChange({ target, publication, endpoint, protocols = [target.protocol] }, readEndpoint) {
  const { modelId, endpointId, protocol } = target
  if (publication === null) {
    if (!protocols.includes(protocol) || protocols.some(api =>
      !endpoint.protocols.includes(api) || !endpoint.approvedProtocols?.includes(api))) return { issue: 'scope' }
    return {
      createOnly: true, expectedRevision: endpoint.catalogRevision,
      payload: publicationDraft(modelId, endpointId, { protocols }), order: [endpointId], protocols,
    }
  }
  if (!publication?.active || !publication.modelId || !publication.endpoints?.length) return { issue: 'conflict' }
  const expectedRevision = publication.catalogRevision
  if (!expectedRevision || endpoint.catalogRevision !== expectedRevision) return { issue: 'revision' }
  if (publication.modelId !== modelId || publication.allowMixedModels && publication.endpoints.some(link => link.modelId && link.modelId !== modelId)) {
    if (endpoint.id !== endpointId || endpoint.modelId !== modelId || !endpoint.protocols?.includes(protocol) ||
        !endpoint.approvedProtocols?.includes(protocol)) return { issue: 'scope' }
    return mixedChange(publication, endpoint, protocol, readEndpoint)
  }
  const routes = publication.apiEndpoints || {}
  const specific = Object.keys(routes).length > 0
  const ids = publication.endpoints.map(link => link.endpointId)
  const order = specific ? routes[protocol] : ids
  if (!order?.length || order.includes(endpointId)) return { issue: 'scope' }
  if (!specific && !await coveredByExistingEndpoints(publication, endpoint, readEndpoint)) return { issue: 'scope' }
  const payload = {}
  if (!ids.includes(endpointId)) payload.endpoints = [...publication.endpoints, { endpointId, publicQuote: false }]
  if (specific) payload.apiEndpoints = { ...routes, [protocol]: [...order, endpointId] }
  return { expectedRevision, payload, protocols: specific ? [protocol] : endpoint.protocols, order: [...order, endpointId] }
}
