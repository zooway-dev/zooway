// A route is not a dispatch. Even a send event precedes the provider's response.
// Only trusted envelopes contribute facts. Never search prompts or provider text for error names.
const admissionStages = new Map([
  ['account_snapshot', 'access'], ['web_session', 'access'], ['playground', 'access'],
  ['wallet_reserve', 'budget'], ['wallet_lease', 'budget'],
  ['customer_rate', 'rate'],
  ['customer_concurrency', 'concurrency'], ['provider_concurrency', 'concurrency'],
  ['channel_health', 'channel'], ['model_catalog', 'channel'],
])
const sends = new Set(['upstream_attempt_started', 'send_to_provider', 'send_to_provider_delta'])
const replies = new Set(['upstream_response', 'received_no_stream_info', 'sse_answer', 'sse_chunk'])
const finishes = new Set(['upstream_attempt_finished', 'inference_upstream_result', 'media_upstream_result'])

function validationError(event, status) {
  if (!event || event.complete === false) return false
  const error = event.payload?.error
  return [400, 413, 415, 422].includes(status) &&
    (['invalid_request_error', 'request_too_large'].includes(error?.type) || error?.status === 'INVALID_ARGUMENT')
}

function attemptFacts(attemptId, events, entry) {
  const gateway = events.filter(e => e.service === 'gateway')
  const protocol = events.filter(e => e.service === 'protocol')
  const route = gateway.find(e => e.event === 'gateway_route_selected')
  const admission = gateway.find(e => e.event === 'gateway_request_error')
  const denied = gateway.find(e => e.event === 'concurrency_rejected')
  const error = gateway.find(e => e.event === 'gateway_error_response' && e.complete !== false)
  const type = error?.payload?.error?.type
  const end = gateway.find(e => e.event === 'gateway_request_finished')
  const gatewayStatus = admission?.httpStatus ?? denied?.httpStatus ?? end?.httpStatus ?? error?.payload?.error?.code
  const finish = protocol.find(e => finishes.has(e.event))
  const status = finish?.httpStatus >= 100 ? finish.httpStatus : null
  const replied = !!status || protocol.some(e => replies.has(e.event) && e.complete !== false)
  const started = replied || protocol.some(e => sends.has(e.event))
  const explicitRejection = admissionStages.get(admission?.failureStage) || (denied ? 'concurrency' : '')
  let problem = explicitRejection
  if (status >= 400 || finish?.reason === 'upstream_error') problem = 'provider'
  else if (!started && (type === 'authentication_error' || type === 'permission_error')) problem = 'access'
  else if (!started && (validationError(error, gatewayStatus) ||
    validationError(protocol.find(e => e.event === 'protocol_error_response'), gatewayStatus))) problem = 'protocol'

  // The ledger takes precedence over an earlier provider usage sample.
  const usage = entry?.usageStatus ? entry.usageStatus === 'consistent'
    : finish?.usageFinal === true && (finish.event !== 'upstream_attempt_finished' || finish.reconciliation?.status === 'consistent')
  return {
    attemptId, entry, problem, routed: !!route, started, replied, usage, status, gatewayStatus,
    rejected: !!explicitRejection && !started && !entry && end?.dispatched !== true,
    endpointId: route?.endpointId || finish?.endpointId || entry?.endpointId || denied?.endpointId,
    evidence: [admission?.failureStage, admission?.failureCode, denied?.reason, type, finish?.reason].filter(Boolean).join(' · '),
  }
}

export function diagnoseRequest(summary, ledger, truncated) {
  const requestId = summary.requestId
  const bill = ledger?.requestId === requestId ? ledger : null
  const events = summary.events.filter(event => event.requestId === requestId)
  const partial = !!truncated || events.some(e => e.complete === false || e.captureStatus)
  const groups = new Map()
  for (const event of events) {
    if (!event.attemptId) continue
    if (!groups.has(event.attemptId)) groups.set(event.attemptId, [])
    groups.get(event.attemptId).push(event)
  }
  const entries = new Map()
  for (const row of bill?.attempts || []) {
    if (!row.attemptId || (row.requestId && row.requestId !== requestId)) continue
    if (!groups.has(row.attemptId)) groups.set(row.attemptId, [])
    entries.set(row.attemptId, row)
  }
  const attempts = Array.from(groups, ([id, rows]) => attemptFacts(id, rows, entries.get(id)))
  const end = events.find(e => e.service === 'gateway' && e.event === 'gateway_request_finished')
  const outcomes = (bill?.evidence || []).filter(row => (!row.requestId || row.requestId === requestId) &&
    (row.event === 'request_outcome' || row.event === 'native_delivery'))
  if (end) outcomes.push(end)
  const delivery = new Set(outcomes.map(row => row.delivery).filter(Boolean))
  if (bill?.deliveredAttemptId) delivery.add('delivered')
  const conflict = !!bill?.outcomeConflict || delivery.size > 1
  const delivered = !conflict && delivery.size === 1 ? delivery.values().next().value : ''
  const notSent = !partial && !conflict && delivered !== 'delivered' && outcomes.some(row => row.dispatched === false) &&
    !outcomes.some(row => row.dispatched === true) && !attempts.some(a => a.started || a.entry)
  const last = attempts.find(a => a.attemptId === end?.attemptId) || (!end && attempts.length === 1 ? attempts[0] : null)
  const status = end?.httpStatus ?? summary.httpStatus
  const success = delivered === 'delivered' || (end && status >= 200 && status < 300 && !summary.detached && end.signal !== 'cancel' && !delivered)
  // A successful retry must not inherit the first provider's failure.
  const problem = partial || conflict ? '' : success ? 'ok' : last?.problem || ''
  return { attempts, partial, conflict, bill, delivered, notSent, problem, status }
}
