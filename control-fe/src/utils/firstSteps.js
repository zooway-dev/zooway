import { tr } from '../i18n/index.js'
import { compareDecimalStrings, createRelativeRange, resolveTimeRange } from './format.js'
import { readinessRows } from './storefront.js'

// Each instruction appears at most once per page and scenario unless the operator reopens the guide.
export function pageHint(preset, route) {
  if (!preset) return ''
  if (route === 'catalog') return tr('先连接供应商，再把可用接入点加入公开模型并上架。')
  if (route === 'accounts') return preset === 'b2c' ? tr('核对新用户默认模型，已有团队的授权需单独检查。')
    : tr('选择交付团队，核对当前生效的模型和成员。')
  if (route === 'pricing') return tr('用目标团队试算，逐个检查候选接入点的采购价和对客价。')
  if (route === 'billing') return preset === 'b2c' ? tr('到账未明时查原充值订单，避免重复付款或补单。')
    : tr('按请求号查账，核对一次对客收费和每次上游尝试的成本。')
  if (route === 'playground') return tr('管理员试调使用诊断团队，无法验证租户授权和扣款。')
  return ''
}

// Restrict lookups to small pages. A missing row cannot prove that no earlier transaction exists.
export async function readFirstSteps(api, session, teamId, current) {
  const has = scope => session.permissions.includes(scope)
  const canBill = has('finance') || has('audit')
  const canPrice = has('pricing') || has('audit')
  const retail = session.sitePreset === 'b2c'
  const result = {}
  async function read(key, request) {
    try { result[key] = await request } catch { result.incomplete = true }
  }
  const requests = []
  if (has('audit')) requests.push(read('site', api.getStorefrontReadiness()))
  if (retail && canPrice) requests.push(read('defaultQuote', api.pricingPreview({ targetMode: 'new_personal_user' })))
  if (teamId && has('accounts')) requests.push(read('team', api.getTeam(teamId)))
  await Promise.all(requests)
  if (!teamId || !has('accounts') || !current()) return result
  const team = result.team
  if (!team || team.id !== teamId || (session.mode !== 'demo' && typeof team.diagnostic !== 'boolean')) {
    result.team = null
    result.incomplete = true
    return result
  }
  if (team.diagnostic) return result

  const { from, to } = resolveTimeRange(createRelativeRange('7d', session.timeZone), { timeZone: session.timeZone })
  result.window = { from, to }
  const records = []
  if (!retail) records.push(read('keys', api.getTeamKeyPage(teamId, { size: 1 })))
  if (session.sitePreset === 'b2b' && canPrice) records.push(read('quote', api.pricingPreview({ teamId })))
  if (session.sitePreset === 'b2b' && canBill) records.push(read('wallet', api.getTeamWallet(teamId)))
  if (canBill) records.push(read('bills', api.listBillingRequests({ teamId, from, to, status: 'priced', size: 50 })))
  if (retail && canBill) records.push(read('entries', api.listAdminWalletEntries(teamId, { from, to, limit: 100 })))
  if (retail && has('finance')) records.push(read('orders', api.listRechargeOrders({ teamId, status: 'paid', size: 50 })))
  await Promise.all(records)
  return result
}

function availableFunds(team, wallet) {
  if (!wallet || !team || team.billingMode !== wallet.billingMode) return false
  if (wallet.billingMode === 'PREPAID') return compareDecimalStrings(wallet.available, '0') > 0
  return wallet.billingMode === 'POSTPAID' && (compareDecimalStrings(wallet.creditLimit, '-1') === 0 ||
    compareDecimalStrings(wallet.creditLimit, wallet.creditUsed) > 0)
}

export function tenantEvidence(data) {
  const { team, entries = [], orders, bills } = data
  if (!team || team.diagnostic) return {}
  const teamBills = bills?.items?.filter(bill => bill.teamId === team.id && bill.saleStatus === 'priced' && bill.requestId) || []
  const billed = teamBills.find(bill => compareDecimalStrings(bill.saleAmount, '0') > 0 && bill.purchases?.length &&
    bill.purchases.every(row => row.attempts > 0 && row.pendingAttempts === 0))
  // Wallet history returns JDBC request_id, demo rows use requestId. A priced row alone is not a debit.
  const ledger = entries.filter(entry => !entry.teamId || entry.teamId === team.id)
  const charged = teamBills.find(bill => compareDecimalStrings(bill.saleAmount, '0') > 0 &&
    ledger.some(entry => entry.kind === 'sale' && (entry.request_id ?? entry.requestId) === bill.requestId &&
      entry.currency === bill.saleCurrency && compareDecimalStrings(entry.amount, '-' + bill.saleAmount) === 0))
  // A promotional bonus is booked separately. Sandbox orders do not validate live payments.
  const paid = orders?.items?.find(order => order.teamId === team.id && order.status === 'paid' && order.orderId &&
    !order.creemTestMode && compareDecimalStrings(order.amount, '0') > 0 &&
    ledger.some(entry => entry.kind === 'recharge' && entry.reference === order.orderId &&
      entry.currency === order.currency && compareDecimalStrings(entry.amount, order.amount) === 0))
  return { paid, billed, charged, usage: teamBills[0] }
}

export function firstSteps(preset, data, permissions) {
  const { site, team, defaultQuote, quote, keys, wallet } = data
  const { paid, billed, charged, usage } = tenantEvidence(data)
  const [registration, connection, defaults] = readinessRows(site, defaultQuote)
  const has = (...scopes) => scopes.some(scope => permissions.includes(scope))
  const tenant = team && !team.diagnostic
  const teamId = tenant ? team.id : ''
  const account = has('accounts') && ['accounts', { teamId }]
  const payment = has('finance') && ['billing', { teamId, tab: 'rechargeOrders' }]
  const bill = candidate => has('finance', 'audit') && ['billing', { teamId, ...data.window, requestId: candidate?.requestId }]
  const listing = has('catalog', 'audit') && ['catalog']
  const pricing = has('pricing', 'audit') && ['pricing', { teamId }]
  const step = (label, ok, evidence, link) => ({ label, ok: Boolean(ok), evidence, link })
  const check = tr('待核对')
  const useTeam = teamId ? check : has('accounts') ? tr('先选择普通团队') : tr('需相应权限')
  if (preset === 'b2c') {
    return [
      step(tr('验证个人注册'), false, registration.ok ? tr('入口已配置，请实际验证注册') : registration.status,
        has('security') ? ['identity'] : has('accounts') && ['settings', { tab: 'mail' }]),
      step(tr('核对默认授权与报价'), defaults.ok, defaults.status,
        has('accounts') ? ['accounts', { tab: 'personalModels' }] : pricing),
      step(tr('确认充值到账'), paid, paid ? tr('订单与钱包流水匹配') : useTeam, payment),
      step(tr('核对首笔实扣'), charged, charged ? tr('已匹配扣款流水') : useTeam, bill(charged)),
    ]
  }
  const usableKey = tenant && keys?.total > 0
  const keyStep = step(tr('交付团队 Key'), usableKey, usableKey ? tr('已签发，需确认收到') : useTeam, account)
  if (preset === 'b2b') {
    const quoted = teamId && quote?.teamId === teamId && readinessRows(site, quote)[2].ok
    const funds = availableFunds(tenant && team, wallet)
    return [
      step(tr('核对采购价与合同售价'), quoted, quoted ? tr('购销报价试算通过') : useTeam, pricing),
      step(tr('设置预付或授信'), funds, funds ? tr('有可用余额或授信') : useTeam, account),
      keyStep,
      step(tr('核对客户账单与上游成本'), billed, billed ? tr('已有购销记录') : useTeam, bill(billed)),
    ]
  }
  const effective = tenant && !team.expired && team.effectiveModels?.length
  return [
    step(tr('接入上游'), site?.verified > 0, connection.status, listing && ['catalog', { tab: 'endpoints' }]),
    step(tr('发布模型'), site?.published > 0, site ? tr('{0} 个可用接入点', site.published) : check, listing),
    step(tr('授权团队'), effective, effective ? tr('{0} 个模型已生效', effective) : useTeam, account),
    step(tr('用团队 Key 调用并查用量'), usableKey && usage, usage ? tr('已有租户账单') : keyStep.evidence, bill(usage)),
  ]
}
