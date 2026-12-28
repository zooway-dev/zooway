import { tr } from '../i18n/index.js'

export function channelStage(row) {
  const state = row.readiness
  if (!state) return { title: tr('未确认'), reason: tr('请刷新后核对渠道。') }
  if (!state.saved) return { title: tr('未保存'), reason: tr('请先配置并保存收款渠道。') }
  if (state.verified && state.evidence) {
    return { title: tr('已验证到账'), reason: tr('当前版本已有正式订单和匹配的充值流水。'), proof: state.evidence }
  }
  if (state.canOrder) {
    return { title: tr('能下单'), reason: tr('本地配置匹配 {0} 个 {1} 档位，当前版本尚未验证正式到账。', state.offers, state.currency) }
  }
  const title = tr('已保存')
  if (!row.enabled) return { title, reason: tr('渠道尚未启用。') }
  if (row.testMode) return { title, reason: tr('测试模式不能验证正式收款。') }
  if (!row.currencies?.includes(state.currency)) return { title, reason: tr('渠道不支持个人钱包币种 {0}。', state.currency) }
  return { title, reason: row.channel === 'creem'
    ? tr('需启用绑定商品的 {0} 固定充值档。', state.currency) : tr('需启用 {0} 充值档位。', state.currency) }
}

export const retailIssues = ['uncredited', 'failedCall', 'loss']

// Keep the exact report bounds. An order's create time may precede the failed call by months.
export function reviewTarget(issue, row, { from, to }) {
  const range = { from, to, retailIssue: issue }
  if (issue === 'uncredited') {
    return { ...range, tab: 'rechargeOrders', teamId: row.teamId, orderId: row.orderId,
      orderStatus: row.status, orderChannel: row.channel }
  }
  const bills = { ...range, tab: 'requests', model: row.publicModel }
  return issue === 'failedCall'
    ? { ...bills, teamId: row.teamId, requestId: row.requestId }
    : { ...bills, endpointId: row.endpointId, lossCurrency: row.currency }
}

export function reviewBillFilter(context) {
  if (!context?.model || !context.from || !context.to) return null
  if (context.retailIssue === 'failedCall') return { publicModel: context.model }
  if (context.retailIssue === 'loss' && context.endpointId && context.lossCurrency) {
    return { publicModel: context.model, lossEndpoint: context.endpointId, lossCurrency: context.lossCurrency }
  }
  return null
}
