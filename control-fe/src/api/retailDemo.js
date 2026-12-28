import { addDecimalStrings, compareDecimalStrings } from '../utils/format.js'

function personal(demo, team, owner) {
  return owner && demo.users?.some(user => user.id === owner && user.personalTeamId === team)
}

function orders(demo) {
  return (demo.rechargeOrders || []).filter(row => !row.creemTestMode && personal(demo, row.teamId, row.payerId) &&
    !(row.channel === 'stripe' && [row.providerTradeNo, row.checkoutSessionId].some(id => id?.startsWith('cs_test_')))).map(row => {
    const wallet = demo.teams.find(team => team.id === row.teamId)?.wallet
    const entry = wallet?.currency === row.currency && wallet.entries?.find(item =>
      item.kind === 'recharge' && item.reference === row.orderId && item.currency === row.currency &&
      !compareDecimalStrings(item.amount, row.amount))
    const live = row.channel !== 'stripe' || row.providerTradeNo?.startsWith('cs_live_') && row.providerTradeNo.length > 8 &&
      (!row.checkoutSessionId || row.checkoutSessionId === row.providerTradeNo)
    const verified = live && row.status === 'paid' && !row.manuallyCompleted && row.providerTradeNo &&
      compareDecimalStrings(row.amount, '0') > 0 && Date.parse(entry?.createdAt) >= Date.parse(row.paidAt)
    return { ...row, creditedAt: entry?.createdAt, verified }
  })
}

export function demoChannelReadiness(demo) {
  const currency = demo.personalWalletCurrency || 'CNY'
  const paid = orders(demo).filter(row => row.verified).sort((a, b) => Date.parse(b.creditedAt) - Date.parse(a.creditedAt))
  return JSON.parse(JSON.stringify(demo.rechargeChannels || [])).map(ch => {
    const offers = (demo.rechargeOffers || []).filter(o => o.enabled && o.currency === currency &&
      (ch.channel !== 'creem' || o.mode === 'fixed' && o.creemProductId))
    const saved = ch.version > 0
    const canOrder = saved && ch.enabled && !ch.testMode && ch.currencies.includes(currency) && offers.length > 0
    const proof = canOrder && paid.find(o => o.channel === ch.channel && o.channelVersion === ch.version && o.currency === currency &&
      offers.some(f => f.id === o.offerId && (ch.channel !== 'creem' || f.creemProductId === o.creemProductId) &&
        compareDecimalStrings(o.amount, f.amount) >= 0 && compareDecimalStrings(o.amount, f.maxAmount) <= 0))
    const evidence = proof ? { teamId: proof.teamId, orderId: proof.orderId, creditedAt: proof.creditedAt } : null
    return { ...ch, readiness: { saved, canOrder, currency, offers: offers.length, verified: !!proof, evidence } }
  })
}

function failedCalls(demo, bills) {
  const credits = orders(demo).filter(row => row.verified).sort((a, b) => Date.parse(b.creditedAt) - Date.parse(a.creditedAt))
  const latest = new Set()
  const issues = []
  for (const bill of bills) {
    const key = JSON.stringify([bill.team_id, bill.public_model])
    if (latest.has(key)) continue
    latest.add(key)
    if (!bill.evidence?.some(e => e.event === 'request_outcome' && e.delivery === 'undelivered')) continue
    const credit = credits.find(c => c.teamId === bill.team_id && c.payerId === bill.user_id && Date.parse(c.creditedAt) < Date.parse(bill.accepted_at))
    if (credit) issues.push({ teamId: bill.team_id, orderId: credit.orderId, creditedAt: credit.creditedAt, channel: credit.channel,
      requestId: bill.request_id, acceptedAt: bill.accepted_at, publicModel: bill.public_model })
  }
  return issues
}

function routeLosses(bills) {
  const routes = new Map()
  for (const bill of bills) {
    for (const a of bill.attempts || []) {
      const key = JSON.stringify([bill.public_model, a.endpoint_id, a.purchase_currency])
      const row = routes.get(key) || { publicModel: bill.public_model, endpointId: a.endpoint_id, currency: a.purchase_currency, loss: '0' }
      if (a.purchase_status !== 'priced' || a.purchase_quote?.priceSource === 'DEFAULT_ZERO' || bill.adjustments?.length ||
          bill.sale_status !== 'priced' || bill.sale_currency !== row.currency) row.unknown = true
      row.loss = addDecimalStrings(row.loss, a.purchase_amount)
      if (bill.delivered_attempt_id === a.attempt_id) row.loss = addDecimalStrings(row.loss, '-' + bill.sale_amount)
      routes.set(key, row)
    }
  }
  return [...routes.values()].filter(row => !row.unknown && compareDecimalStrings(row.loss, '0') > 0)
}

export function demoRetailIssues(demo, { issue, from, to, page, size }) {
  const inRange = value => Date.parse(value) >= Date.parse(from) && Date.parse(value) < Date.parse(to)
  const bills = Object.values(demo.billingDetails || {}).filter(b => inRange(b.accepted_at) &&
    personal(demo, b.team_id, b.user_id) && ['personal', 'playground'].includes(b.credential_kind))
    .sort((a, b) => Date.parse(b.accepted_at) - Date.parse(a.accepted_at))
  const rows = issue === 'uncredited' ? orders(demo).filter(o => inRange(o.createTime) && !o.creditedAt)
    : issue === 'failedCall' ? failedCalls(demo, bills) : routeLosses(bills)
  return { items: rows.slice((page - 1) * size, page * size), total: rows.length, page, size }
}
