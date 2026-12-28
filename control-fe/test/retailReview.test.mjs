import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createBillingApi } from '../src/api/billing.js'
import { demoEndpointCosts } from '../src/api/demoData.js'
import { demoChannelReadiness, demoRetailIssues } from '../src/api/retailDemo.js'
import { purchaseGaps } from '../src/utils/pricingCard.js'
import { channelStage, reviewBillFilter, reviewTarget } from '../src/utils/retailReview.js'
import { readContext, routeHash } from '../src/utils/routeContext.js'

const interval = { from: '2026-07-20T16:00:00.007Z', to: '2026-07-21T16:00:00.007Z' }

test('purchase gaps keep standby routes and distinguish zero, missing and future prices', () => {
  const endpoints = ['primary', 'backup'].map(id => ({
    id, enabled: true, protocols: ['openai-chat', 'openai-responses'],
  }))
  const publication = { active: true, publicModel: 'shared', endpoints: endpoints.map(ep => ({ endpointId: ep.id })) }
  const card = { effective_at: interval.from, cache_hit: '0', cache_miss: '0.00000000000000000001', output: '0' }
  const demo = { endpoints, publications: [
    publication, { ...publication, publicModel: 'other', apiEndpoints: { 'openai-chat': ['primary'] } },
    { ...publication, publicModel: 'inactive', active: false },
  ], pricing: {
    endpoints: endpoints.map(ep => ({ endpoint_id: ep.id, card_id: ep.id, purpose: 'PURCHASE', effective_at: interval.from })),
    cards: [{ ...card, card_id: 'primary' }, { ...card, card_id: 'backup', output: '-1' },
      { ...card, card_id: 'backup', effective_at: interval.to }],
  } }
  const costs = demoEndpointCosts(demo, interval.from)
  const gaps = purchaseGaps(costs, 'models', 'shared')
  assert.equal(gaps.length, 1)
  assert.equal(gaps[0].cost.endpointId, 'backup')
  assert.deepEqual(gaps[0].protocols, endpoints[1].protocols)
  assert.deepEqual(gaps[0].rates, ['output'])
  assert.deepEqual(purchaseGaps(costs, 'endpoints', 'primary'), [])
  assert.deepEqual(purchaseGaps(costs, 'models', 'other'), [])
  assert.deepEqual(purchaseGaps(demoEndpointCosts(demo, interval.to), 'models'), [])
})

test('shared payment evidence requires a live version, personal owner and exact credited amount', () => {
  const amount = '5.00000000000000000001'
  const entry = { kind: 'recharge', amount, reference: 'paid-id', createdAt: interval.to, currency: 'CNY' }
  const order = { channel: 'alipay', channelVersion: 3, teamId: 't', payerId: 'u', currency: 'CNY',
    status: 'paid', orderId: 'paid-id', offerId: 'o', providerTradeNo: 'example', paidAt: interval.from,
    createTime: interval.from, amount }
  const channel = { channel: order.channel, version: 3, currencies: ['CNY'], enabled: false }
  const demo = {
    teams: [{ id: 't', wallet: { currency: 'CNY', entries: [entry] } }],
    users: [{ id: 'u', personalTeamId: 't' }], rechargeOrders: [order],
    rechargeOffers: [{ id: 'o', currency: 'CNY', amount: '5', maxAmount: '6', enabled: true }],
    rechargeChannels: [channel],
  }
  const stage = () => channelStage(demoChannelReadiness(demo)[0])
  assert.equal(stage().title, '已保存')
  channel.enabled = true
  assert.equal(stage().proof.orderId, order.orderId)
  channel.version++
  assert.equal(stage().title, '能下单')
  channel.version--
  for (const change of [{ creemTestMode: true }, { manuallyCompleted: true }, { payerId: 'other' },
    { providerTradeNo: '' }, { amount: '5.00000000000000000002' }]) {
    demo.rechargeOrders = [{ ...order, ...change }]
    assert.equal(stage().proof, undefined)
  }
  const query = { issue: 'uncredited', ...interval, page: 1, size: 5 }
  assert.equal(demoRetailIssues(demo, query).total, 1)
  assert.equal(demoRetailIssues(demo, { ...query, to: interval.from }).total, 0)
})

test('retail drill-through preserves report bounds and uses any-attempt filter only for losses', async () => {
  const api = createBillingApi({ adminSession: { mode: 'live' }, liveRequest: (url, options) => {
    assert.equal(options.scope, 'finance')
    return Object.fromEntries(new URLSearchParams(url.split('?')[1]))
  } })
  const row = { publicModel: 'example/preview', endpointId: 'cloud/second', currency: 'USD',
    teamId: 'personal', requestId: 'request', orderId: 'o', channel: 'alipay', status: 'pending', secret: 'omit' }
  const go = issue => readContext(routeHash('billing', reviewTarget(issue, row, interval)))
  const loss = go('loss')
  const bills = await api.listBillingRequests({ ...interval, ...reviewBillFilter(loss) })
  assert.deepEqual(bills, { ...interval, page: '1', size: '50', publicModel: row.publicModel,
    lossEndpoint: row.endpointId, lossCurrency: row.currency })
  const failed = go('failedCall')
  assert.equal(failed.requestId, row.requestId)
  assert.equal(failed.teamId, row.teamId)
  assert.deepEqual(reviewBillFilter(failed), { publicModel: row.publicModel })
  assert.equal(reviewBillFilter({ ...loss, to: '' }), null)
  const order = go('uncredited')
  assert.deepEqual(order, { ...interval, tab: 'rechargeOrders', retailIssue: 'uncredited',
    teamId: row.teamId, orderChannel: row.channel, orderStatus: row.status, orderId: row.orderId })
  const query = await api.listRechargeOrders({ ...order, channel: order.orderChannel, status: order.orderStatus })
  assert.deepEqual(query, { ...interval, page: '1', size: '20', teamId: row.teamId, status: row.status, channel: row.channel })
})
