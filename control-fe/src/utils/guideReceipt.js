import { tr } from '../i18n/index.js'
import { addDecimalStrings, compareDecimalStrings, formatBillingStatus, formatExactDecimal } from './format.js'

function sameRequest(bill, detail) {
  if (detail.requestId !== bill.requestId || detail.teamId !== bill.teamId || detail.publicModel !== bill.publicModel ||
      Date.parse(detail.acceptedAt) !== Date.parse(bill.acceptedAt) || detail.saleStatus !== bill.saleStatus ||
      detail.outcomeConflict || detail.protocol && detail.protocol !== bill.protocol ||
      detail.credentialKind && detail.credentialKind !== bill.credentialKind) return false
  const quote = detail.saleQuote
  if (bill.saleStatus === 'priced' && (bill.saleCurrency !== detail.saleCurrency ||
      compareDecimalStrings(bill.saleAmount, detail.saleAmount) !== 0 ||
      quote?.publicModel && quote.publicModel !== bill.publicModel || quote?.teamId && quote.teamId !== bill.teamId ||
      quote?.endpointId && quote.endpointId !== bill.deliveredEndpointId)) return false
  return !bill.delivered || detail.deliveredAttemptId === bill.deliveredAttemptId
}

// The list groups costs by currency. A missing card can only be cleared by the
// same request's proof that a specific attempt was rejected before execution.
export function knownPurchase(group, rows) {
  if (!(group.attempts > 0) || group.pendingAttempts !== 0) return false
  const matching = rows?.filter(row => row.purchaseCurrency === group.currency)
  if (matching && matching.length !== group.attempts) return false
  const rejected = matching?.filter(row => row.purchaseQuote?.priceSource === 'DEFAULT_ZERO' &&
    row.purchaseQuote.reason === 'rejected_before_execution').length || 0
  if (group.defaultZeroAttempts !== rejected) return false
  if (group.statuses?.length === 1 && group.statuses[0] === 'not_billable') {
    return !matching || matching.every(row => row.purchaseStatus === 'not_billable')
  }
  if (!group.currency || !(compareDecimalStrings(group.amount, '0') >= 0)) return false
  if (!matching) return true
  const priced = matching.filter(row => row.purchaseStatus === 'priced')
  if (!priced.length || !priced.every(row => compareDecimalStrings(row.purchaseAmount, '0') >= 0)) return false
  const sum = priced.reduce((total, row) => addDecimalStrings(total, row.purchaseAmount), '0')
  return compareDecimalStrings(group.amount, sum) === 0
}

function purchaseState(row) {
  if (row.receiptReview || row.usageStatus === 'conflicting_records') return 'conflicting_records'
  if (row.purchaseStatus !== 'priced') return row.purchaseStatus || 'review'
  const quote = row.purchaseQuote
  // Control books a proven pre-execution refusal as priced zero, even without a supplier card.
  if (row.usageStatus === 'not_billable' && quote?.reason === 'rejected_before_execution' &&
      compareDecimalStrings(row.purchaseAmount, '0') === 0) return 'rejected'
  if (quote?.priceSource === 'DEFAULT_ZERO') return 'missing_card'
  if (!quote?.cardId || row.usageStatus !== 'consistent' || !row.purchaseCurrency ||
      !(compareDecimalStrings(row.purchaseAmount, '0') >= 0)) return 'review'
  return 'priced'
}

// A default zero is a ledger placeholder. Only a confirmed refusal proves that the attempt cost zero.
export function purchasePlaceholder(row) {
  if (row?.purchaseQuote?.priceSource !== 'DEFAULT_ZERO') return ''
  const state = purchaseState(row)
  if (state === 'rejected') return ''
  return state === 'missing_card' ? tr('成本待补') : formatBillingStatus(state)
}

// Keep the raw event journal and full quotes out of the guide.
export function guideReceipt(bill, detail) {
  if (!detail) return { bill, attempts: [], unavailable: true }
  const mismatch = { bill, attempts: [], conflict: true }
  if (!sameRequest(bill, detail)) return mismatch
  const rows = detail.attempts || []
  const ids = new Set()
  for (const row of rows) {
    if (!row.attemptId || ids.has(row.attemptId) || row.requestId !== bill.requestId ||
        row.publicModel && row.publicModel !== bill.publicModel ||
        row.purchaseQuote?.endpointId && row.purchaseQuote.endpointId !== row.endpointId) return mismatch
    ids.add(row.attemptId)
  }
  const winner = bill.delivered && rows.find(row => row.attemptId === bill.deliveredAttemptId)
  if (bill.delivered && (!winner || winner.endpointId !== bill.deliveredEndpointId ||
      winner.publicModel !== bill.publicModel || bill.saleStatus === 'priced' && winner.usageStatus !== 'consistent')) return mismatch
  const outcomes = detail.evidence?.filter(row => row.event === 'request_outcome' && row.requestId === bill.requestId)
  const outcome = outcomes?.length === 1 && outcomes[0]
  if (outcome && bill.delivered && (outcome.delivery !== 'delivered' || outcome.teamId && outcome.teamId !== bill.teamId ||
      outcome.publicModel && outcome.publicModel !== bill.publicModel ||
      outcome.deliveredAttemptId !== bill.deliveredAttemptId || outcome.attemptId !== bill.deliveredAttemptId)) return mismatch
  const attempts = rows.map(row => ({
    id: row.attemptId, endpointId: row.endpointId, delivered: row === winner,
    state: purchaseState(row), amount: row.purchaseAmount, currency: row.purchaseCurrency,
  }))
  const incomplete = !outcome || detail.evidenceExpired || outcome.attemptCount !== attempts.length ||
    !bill.purchases?.length || bill.purchases.reduce((total, row) => total + row.attempts, 0) !== attempts.length
  const adjusted = !!detail.adjustments?.length || bill.saleAdjustment != null && compareDecimalStrings(bill.saleAdjustment, '0') !== 0
  const held = ['held', 'review'].includes(detail.holdState)
  const undelivered = !bill.delivered && outcome?.delivery === 'undelivered' &&
    ['not_billable', 'review_undelivered'].includes(bill.saleStatus)
  const saleCard = detail.saleQuote?.cardId || detail.saleQuote?.purchaseBasis?.cardId
  const verifiedCosts = !!winner && bill.saleStatus === 'priced' && !!saleCard && !incomplete && !adjusted && !held &&
    new Set(bill.purchases.map(group => group.currency)).size === bill.purchases.length &&
    bill.purchases.every(group => knownPurchase(group, rows)) &&
    attempts.every(row => row.endpointId && ['priced', 'not_billable', 'rejected'].includes(row.state))
  const usage = winner && { hit: winner.cacheHit, miss: winner.cacheMiss, output: winner.outputTokens,
    write: winner.cacheWrite, write1h: winner.cacheWrite1h }
  return { bill, attempts, usage, incomplete, adjusted, held, undelivered, verifiedCosts }
}

export function chargeText(status, amount, currency) {
  if (status === 'rejected') return tr('执行前被拒绝，不计费')
  if (status === 'missing_card') return tr('缺少采购价，实际成本未知。')
  if (status !== 'priced') return formatBillingStatus(status)
  if (!currency || !(compareDecimalStrings(amount, '0') >= 0)) return tr('待核对')
  return formatExactDecimal(amount) + ' ' + currency
}

export function usageText({ hit, miss, write, write1h, output }) {
  const count = value => compareDecimalStrings(value, '0') >= 0 ? formatExactDecimal(value) : tr('未知')
  const tokens = [tr('未命中输入 {0}', count(miss)), tr('缓存命中 {0}', count(hit))]
  if (compareDecimalStrings(write, '0') >= 0) tokens.push(tr('缓存写入 {0}', count(write)))
  if (compareDecimalStrings(write1h, '0') >= 0) tokens.push(tr('1 小时缓存写入 {0}', count(write1h)))
  tokens.push(tr('输出 {0}', count(output)))
  return tokens.join(' · ')
}
