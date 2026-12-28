import { contextRange, createRouteContext, orderContext } from '../../../common-fe/src/utils/routeContext.js'
import { containsModelSecret } from './format.js'
import { guideProtocols } from './firstSteps.js'

const { routeHash, readContext } = createRouteContext({
  fields: ['teamId', 'requestId', 'model', 'from', 'to', 'userId', 'keyId', 'endpointId', 'businessId', 'tab',
    'walletPage', 'walletSize', 'holdState', 'orderId', 'retailIssue', 'orderChannel', 'orderStatus', 'lossCurrency', 'issuePage'],
  protocols: guideProtocols,
  hasSecret: containsModelSecret,
})

export { contextRange, orderContext, readContext, routeHash }

export function alertContext(row) {
  // Recorded timeouts use their submission request ID. Ordinary delivery IDs identify notifications only.
  const timeout = row.ruleId === 'rule-batch-timeout' || row.ruleId === 'rule-media-timeout'
  const marker = ' requestId='
  const suffix = timeout ? (row.summary || '').lastIndexOf(marker) : -1
  const requestId = row.requestId || (timeout && row.delivery === 'recorded' ? row.id : '') ||
    (suffix >= 0 ? row.summary.slice(suffix + marker.length).trim() : '')
  const context = { teamId: row.teamId, model: row.publicModel || row.model, requestId, from: row.from, to: row.to }
  const at = Date.parse(row.time)
  if (Number.isFinite(at) && !(context.from && context.to)) {
    context.from = new Date(at - 3600_000).toISOString()
    context.to = new Date(at + 1000).toISOString()
  }
  return context
}
