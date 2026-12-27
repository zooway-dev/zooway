import { tr } from '../i18n/index.js'
import { targetFields } from './firstRequest.js'
import { compareDecimalStrings } from './format.js'
import { teamExpired } from './keyExpiry.js'
import { modelQuote } from './modelQuote.js'

// Never copy a playground draft, client configuration or Key into the order record.
export function rechargeIntent(source) {
  const { publicModel, protocol } = targetFields(source)
  const action = source?.action
  if (!publicModel || !['playground', 'personal'].includes(action)) return null
  return { publicModel, protocol, action }
}

export function recentCheckout(saved, userId, teamId, mode, now = Date.now()) {
  const age = Number.isFinite(saved?.createdAt) ? now - saved.createdAt : NaN
  return !!saved?.orderId && !!userId && !!teamId && saved.userId === userId && saved.teamId === teamId &&
    saved.mode === mode && age >= 0 && age < 2 * 3600_000
}

export function matchesCheckout(saved, detail) {
  return detail?.orderId === saved.orderId && detail.teamId === saved.teamId &&
    detail.payerId === saved.userId && detail.currency === saved.currency &&
    detail.channel === saved.channel && compareDecimalStrings(detail.amount, saved.amount) === 0
}

// A model-specific payment must use the team's actual rates for this exact publication.
// A wallet opened directly by the user does not depend on a particular publication.
export function paymentCheck(team, model, wallet, intent) {
  if (!intent || !team || team.internalUse || team.billingMode !== 'PREPAID' || teamExpired(team) ||
      !team.models?.includes(intent.publicModel) || (model?.publicModel || model?.name) !== intent.publicModel ||
      !model.protocols?.includes(intent.protocol)) return { error: tr('所选模型或协议已不可用，请重新选择。') }
  const converted = model.converted?.includes(intent.protocol) ||
    model.protocolSupport?.some(row => row.protocol === intent.protocol && row.mode === 'converted')
  if (converted && (intent.action !== 'personal' || !team.allowProtocolConversion)) {
    return { error: tr('此协议需要团队和 Key 同时开启协议转换。') }
  }
  if (wallet?.billingMode !== 'PREPAID' || !wallet.currency) return { error: tr('请先核对当前团队的预付钱包。') }
  const raw = model.price
  const entries = raw?.prices || (raw ? [raw] : [])
  const offer = entries.find(row => row?.currency === wallet.currency && row.payableRates)
  const quote = modelQuote(model, team)
  const table = quote?.tables.find(row => row.currency === wallet.currency)
  if (!offer || !table) return { error: tr('未找到与钱包币种相符的团队报价，请联系管理员。') }
  const rates = offer.payableRates
  const valid = ['cacheMiss', 'output'].every(key => compareDecimalStrings((rates.min || rates)[key], '0') >= 0 &&
    (!rates.min || compareDecimalStrings(rates.max?.[key], rates.min[key]) >= 0))
  if (!valid) return { error: tr('此模型的对话价格尚不完整，请联系管理员。') }
  const paid = [...table.text, ...table.native].some(item => item.paid)
  return { price: raw, currency: wallet.currency, paid, balance: wallet.available }
}

export async function reviewPayment(api, userId, teamId, intent) {
  const [user, model, wallet] = await Promise.all([
    api.fetchMe(), api.getModelDetail(intent.publicModel, teamId), api.getWallet(teamId),
  ])
  const team = user?.id === userId ? user.teams?.find(item => item.id === teamId) : null
  const result = paymentCheck(team, model, wallet, intent)
  // Freeze the reviewed quote even when the demo modifies its published rates in place.
  if (result.price) result.price = JSON.parse(JSON.stringify(result.price))
  return result
}
