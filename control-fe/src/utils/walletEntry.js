import { adminSession, controlApi, uuid } from '../api/client.js'
import { tr } from '../i18n/index.js'
import { checkedAmount, checkedCurrency } from './format.js'

export function freshEntry(wallet) {
  const prepaid = wallet.billingMode === 'PREPAID'
  const currency = prepaid ? wallet.currency : wallet.creditCurrency
  return { prepaid, currency: currency || 'CNY', amount: '', reason: '', reference: '', reenter: false, busy: false, error: '' }
}

export function entryKey(teamId, wallet) {
  return `llm_control_entry/${adminSession.mode}/${adminSession.userId}/${teamId}/${wallet.billingMode}`
}

export function loadEntry(id, wallet) {
  const key = entryKey(id, wallet)
  const pending = adminSession.pendingWalletEntries.get(key)
  if (pending) return pending
  const form = freshEntry(wallet)
  // Only the idempotency reference survives reload. Bank details and amounts stay in memory.
  if (adminSession.mode === 'live' && adminSession.userId) {
    form.reference = sessionStorage.getItem(key) || ''
    form.reenter = !!form.reference
  }
  return form
}

export function forgetEntry(key, entries) {
  entries.delete(key)
  sessionStorage.removeItem(key)
}

export function reviewEntry(team, form) {
  const currency = checkedCurrency(form.currency)
  const amount = checkedAmount(form.amount, form.prepaid ? 'funding' : 'receipt')
  const reason = form.reason.trim()
  if (!reason) throw new Error(tr('请填写入账原因或银行流水号。'))
  const direction = form.prepaid ? (amount.startsWith('-') ? tr('预付扣减') : tr('预付充值')) : tr('后付回款')
  const verify = tr('团队　{0}（{1}）\n方向　{2}\n金额　{3} {4}\n原因　{5}', team.name, team.id, direction, currency, amount, reason)
  return { payload: { currency, amount, reason }, direction, verify }
}

// The team page and first-time setup share the same pending reference, including after navigation.
export async function postEntry(team, wallet, form, payload) {
  const key = entryKey(team.id, wallet)
  const pendingEntries = adminSession.pendingWalletEntries
  form.reference ||= uuid()
  pendingEntries.set(key, form)
  if (adminSession.mode === 'live' && adminSession.userId) sessionStorage.setItem(key, form.reference)
  form.reenter = false
  if (form.prepaid) await controlApi.fundWallet(team.id, form.reference, payload)
  else await controlApi.recordPostpaidReceipt(team.id, form.reference, payload)
  forgetEntry(key, pendingEntries)
  Object.assign(form, freshEntry(wallet))
  return pendingEntries === adminSession.pendingWalletEntries
}
