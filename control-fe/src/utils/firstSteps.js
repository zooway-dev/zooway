import { tr } from '../i18n/index.js'
import { compareDecimalStrings, containsModelSecret, createRelativeRange, resolveTimeRange } from './format.js'
import { chargeText, guideReceipt, knownPurchase } from './guideReceipt.js'
import { localProbe } from './probe.js'
import { paidUsage, retailReadinessRows, usableQuote } from './storefront.js'

// Each instruction appears at most once per page and scenario unless the operator reopens the guide.
export function pageHint(preset, route) {
  if (!preset) return ''
  if (route === 'catalog') return tr('用「快速接入」选择供应商和对话模型。已有接入点可直接复用。')
  if (route === 'accounts') return preset === 'b2c' ? tr('核对新用户默认模型，已有团队的授权需单独检查。')
    : tr('选择交付团队，核对当前生效的模型和成员。')
  if (preset === 'internal' && (route === 'pricing' || route === 'billing')) return tr('内部部门只统计用量和采购成本，无需对客报价。')
  if (route === 'pricing') return tr('用目标团队试算，逐个检查候选接入点的采购价和对客价。')
  if (route === 'billing') return preset === 'b2c' ? tr('到账未明时查原充值订单，避免重复付款或补单。')
    : tr('按请求号查账，核对一次对客收费和每次上游尝试的成本。')
  if (route === 'playground') return tr('管理员试调使用诊断团队，无法验证租户授权和扣款。')
  return ''
}

export const guideProtocols = ['openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini']
const fields = ['modelId', 'publicModel', 'endpointId', 'protocol', 'teamId']

// Upstream IDs may have been typed before a local model or endpoint existed.
// Keep the pair only, never a pasted URL, a secret or an unbound model name.
function upstreamId(value) {
  if (typeof value !== 'string' || value.length > 256) return ''
  const id = value.trim()
  if (containsModelSecret(id) || id.toLowerCase().startsWith('sk-') || id.includes('://')) return ''
  for (const char of id) {
    if (char <= ' ' || '?&#=\\'.includes(char)) return ''
  }
  return id
}

export function upstreamSelection(source) {
  const providerId = upstreamId(source?.providerId)
  const upstreamModel = upstreamId(source?.upstreamModel)
  return providerId && upstreamModel ? { providerId, upstreamModel } : null
}

function savedSelection(source) {
  return { ...selection(source), ...upstreamSelection(source) }
}

// Keep selections in this tab. Never store a picker row, response, credential, or completion flag.
export function selection(source) {
  const result = {}
  for (const key of fields) {
    const id = source?.[key]
    result[key] = typeof id === 'string' && id.length <= 256 && !containsModelSecret(id) ? id.trim() : ''
  }
  if (!guideProtocols.includes(result.protocol)) result.protocol = ''
  if (result.teamId && typeof source?.memberId === 'string' && source.memberId) {
    const memberId = upstreamId(source.memberId)
    if (memberId) result.memberId = memberId
  }
  return result
}

export function readGuideTarget(key) {
  try { if (key) return savedSelection(JSON.parse(sessionStorage.getItem(key + '.target'))) } catch { /* Optional browser storage. */ }
  return selection()
}

export function saveGuideTarget(key, next) {
  const target = savedSelection(next)
  try { if (key) sessionStorage.setItem(key + '.target', JSON.stringify(target)) } catch { /* Keep the in-memory selection. */ }
  return target
}

export function chooseTarget(target, field, item) {
  const linked = field === 'publicModel' && item.allowMixedModels && item.endpoints?.find(row => row.endpointId === target.endpointId)
  const modelId = field === 'modelId' ? item.id : linked?.modelId || item.modelId
  const next = modelId !== undefined && modelId !== target.modelId ? { modelId, teamId: target.teamId, memberId: target.memberId } : { ...target }
  if (field === 'teamId' && item.id !== target.teamId) delete next.memberId
  next[field] = item.id
  if (field === 'publicModel' && item.endpoints?.length === 1) next.endpointId = item.endpoints[0].endpointId
  if (field === 'endpointId') {
    const protocols = guideProtocols.filter(id => item.protocols?.includes(id))
    if (!protocols.includes(next.protocol)) next.protocol = protocols[0] || ''
  }
  return selection(next)
}

export function ordinaryTeam(team, target, now, preset) {
  if (preset === 'b2b' && (team?.internalUse || team?.personal !== false)) return false
  if (preset === 'internal' && team?.internalUse !== true) return false
  return !!target.teamId && team?.id === target.teamId && team.diagnostic === false && team.expired === false &&
    (team.expiresAt == null || Date.parse(team.expiresAt) > now)
}

export function memberBills(api, target, team, window) {
  const { teamId, publicModel, protocol, endpointId, memberId } = target
  // An employee can use the model even when a backup route delivers it.
  const match = team.internalUse && memberId ? { memberId } : { endpointId }
  return api.listBillingRequests({
    teamId, publicModel, protocol, ...match, from: window.from, to: window.to,
    status: team.internalUse ? 'not_billable' : 'priced', size: 50,
  })
}

// Team detail contains only the first page. Match the saved member exactly,
// never replace them with the first name or another active colleague.
export async function teamWithMember(api, team, memberId) {
  if (!team.internalUse || !memberId || !team.membersTruncated || team.members?.some(row => row.id === memberId)) return team
  const result = await api.listTeamMembers(team.id, { q: memberId })
  const member = result.items.find(row => row.id === memberId)
  return member ? { ...team, members: [...(team.members || []), member] } : team
}

// Each result belongs to a single immutable selection. A late first round must not launch reads for a new session.
export async function readFirstSteps(api, session, target, current) {
  const { modelId, publicModel, endpointId, protocol, teamId } = target
  const has = scope => session.permissions.includes(scope)
  const catalog = has('catalog') || has('audit')
  const canBill = has('finance') || has('audit')
  const canPrice = has('pricing') || has('audit')
  const retail = session.sitePreset === 'b2c'
  const { from, to } = resolveTimeRange(createRelativeRange('7d', session.timeZone), { timeZone: session.timeZone })
  const result = { target, window: { from, to } }
  async function read(key, request) {
    try { result[key] = await request } catch { result.incomplete = true }
  }
  const reads = []
  if (catalog && modelId) reads.push(read('model', api.catalogDetail('models', modelId)))
  if (catalog && publicModel) reads.push(read('publication', api.catalogDetail('publications', publicModel)))
  if (catalog && endpointId) reads.push(read('endpoint', api.catalogDetail('endpoints', endpointId)))
  if (teamId && has('accounts')) reads.push(read('team', api.getTeam(teamId)))
  if (retail && has('audit')) reads.push(read('site', api.getStorefrontReadiness()))
  if (retail && has('accounts')) reads.push(read('defaults', api.getDefaultPersonalModels()))
  await Promise.all(reads)
  if (!current()) return result

  const { endpoint, team } = result
  const requests = []
  if (endpoint?.providerId && endpoint.id === endpointId) requests.push(read('provider', api.catalogDetail('providers', endpoint.providerId)))
  const route = modelId && publicModel && endpointId && protocol && published(result)
  if (route) requests.push(read('probe', api.getEndpointProbe(endpointId)))
  const preview = { publicModel, api: protocol, at: to, inputTokens: 1000, cacheHitTokens: 0, outputTokens: 500 }
  if (retail && route && canPrice) {
    requests.push(read('productQuote', api.pricingPreview({ ...preview, targetMode: 'personal_product' })))
    requests.push(read('defaultQuote', api.pricingPreview({ ...preview, targetMode: 'new_personal_user' })))
  }
  if (retail && route && has('finance')) requests.push(read('firstPaid', api.firstPaidUsage(publicModel)))
  if (teamId && has('accounts') && (team?.id !== teamId || typeof team.diagnostic !== 'boolean' || typeof team.expired !== 'boolean')) {
    result.team = null
    result.incomplete = true
  }
  if (ordinaryTeam(result.team, target, Date.now(), session.sitePreset)) {
    if (team.internalUse && target.memberId) requests.push(read('team', teamWithMember(api, team, target.memberId)))
    if (canBill && !team.internalUse) requests.push(read('wallet', api.getTeamWallet(teamId)))
    if (route && canPrice && !team.internalUse) requests.push(read('quote', api.pricingPreview({ ...preview, teamId })))
    if (route && canBill) requests.push(read('bills', memberBills(api, target, team, result.window)))
  }
  await Promise.all(requests)
  if (current() && has('catalog')) result.presetKey = await configuredPreset(api, result.provider)
  if (!current() || !result.bills?.items || !credentials(result)) return result
  const { usage, billed } = tenantEvidence(result)
  let bill = (session.sitePreset === 'b2b' && billed) || usage
  // The endpoint filter only matches final delivery. If it missed, look for an unfinished
  // request or another endpoint delivering this same team, public name and protocol.
  try {
    if (!bill) {
      const employee = team.internalUse && target.memberId ? { memberId: target.memberId } : {}
      const latest = await api.listBillingRequests({ teamId, publicModel, protocol, ...employee, from, to, size: 1 })
      if (!current()) return result
      bill = latest.items.find(row => memberRequest(row, result, Date.now()))
    }
    if (!bill) return result
    const detail = await api.getBillingRequest(bill.requestId)
    if (current()) result.receipt = guideReceipt(bill, detail)
  } catch {
    if (!current()) return result
    if (bill) result.receipt = guideReceipt(bill)
    result.incomplete = true
  }
  return result
}

export function validEndpoint({ model, endpoint, target }) {
  return !!target.modelId && model?.id === target.modelId && !!target.endpointId && endpoint?.id === target.endpointId &&
    endpoint.modelId === model.id && endpoint.enabled === true && endpoint.validationStatus === 'passed' &&
    endpoint.protocols?.includes(target.protocol) && endpoint.approvedProtocols?.includes(target.protocol)
}

// No saved choice is proof of a deployment credential. A replacement base URL
// may never inherit a key reserved for a supplier's factory destination.
export async function configuredPreset(api, provider) {
  if (provider?.credentialMode !== 'none' || provider.baseUrl) return false
  const flags = await api.presetCredentials().catch(() => null)
  return flags?.[provider.id]?.configured === true
}

export function credentials({ endpoint, provider, presetKey }) {
  if (!endpoint?.providerId || provider?.id !== endpoint.providerId) return false
  const source = endpoint.credentialMode === 'inherit' ? provider : endpoint
  return (source === provider && (['anonymous', 'identity'].includes(source.credentialMode) ||
    source.credentialMode === 'none' && !provider.baseUrl && presetKey === true)) ||
    (source.credentialMode === 'managed' && !!source.credentialKeyVersion) ||
    (source.credentialMode === 'env' && !!source.apiKeyEnv?.trim())
}

export function published(data) {
  const { publication: pub, target } = data
  if (!validEndpoint(data) || !target.publicModel || pub?.publicModel !== target.publicModel ||
      pub.active !== true) return false
  const link = pub.endpoints?.find(row => row.endpointId === target.endpointId)
  if (!link || (link.modelId || pub.modelId) !== target.modelId) return false
  const routes = pub.apiEndpoints || {}
  if (pub.modelId !== target.modelId) return pub.allowMixedModels === true && routes[target.protocol]?.includes(target.endpointId) === true
  return Object.keys(routes).length === 0 || routes[target.protocol]?.includes(target.endpointId) === true
}

const week = 7 * 86400000
// Re-evaluate the visible result at its next expiry without polling the API.
export function nextGuideExpiry(data, now) {
  const times = [
    data.probe?.data?.probedAt,
    data.receipt?.bill.acceptedAt,
    ...(data.bills?.items || []).map(row => row.acceptedAt),
  ].map(value => Date.parse(value) + week)
  times.push(Date.parse(data.team?.expiresAt))
  return Math.min(...times.filter(time => time > now))
}

function recent(date, window, now) {
  const time = Date.parse(date)
  return time >= Date.parse(window?.from) && time < Date.parse(window?.to) && time > now - week && time <= now
}

// Control discards latest_probe on transport changes. A probe may itself advance the global revision
// when capabilities change, so compare the plan and its estimate, then check the current route.
export function probeEvidence({ target, model, endpoint, probe, window }, now) {
  const report = probe?.data
  const estimate = report?.estimate
  if (!report?.probedAt) return { status: probe?.supported ? 'pending' : 'unknown', text: tr('请在接入点查看费用并手动体检。') }
  if (!recent(report.probedAt, window, now) || !report.requestId || report.endpointId !== target.endpointId ||
      report.protocol !== target.protocol || !estimate?.catalogRevision || String(report.catalogRevision) !== estimate.catalogRevision ||
      estimate.endpointId !== target.endpointId || estimate.publicModel !== target.publicModel || estimate.protocol !== target.protocol ||
      estimate.providerId !== endpoint.providerId || estimate.providerModel !== (endpoint.upstreamModel || model.modelCode) ||
      estimate.blocked || report.reportNotSaved) return { status: 'unknown', text: tr('报告已过期或与目标不符，请重新体检。') }
  const cases = report.cases
  const base = cases?.[0]
  if (base?.field !== 'base_liveness' || localProbe(base) || base.status !== 'pass' || report.httpStatus !== 200) {
    return { status: base?.status === 'fail' ? 'action' : 'unknown', text: tr('基础调用未通过或未获上游确认。') }
  }
  const all = cases.length === estimate.calls && cases.length > 1 && cases.every(row => row.status === 'pass' && !localProbe(row))
  return { status: 'done', text: all ? tr('基础调用及全部体检项通过。') : tr('基础调用通过，部分能力未通过或待确认。') }
}

export function quoteEvidence(data, personal) {
  const { target, window } = data
  const quote = personal ? data.defaultQuote : data.quote
  const mode = personal ? 'new_personal_user' : 'team'
  if (quote?.targetMode !== mode || (personal ? !!quote.teamId : quote.teamId !== target.teamId) ||
      Date.parse(quote.at) !== Date.parse(window?.to)) return { status: 'unknown', text: tr('待核对') }
  const model = quote.models?.find(row => row.publicModel === target.publicModel)
  const api = model?.apis?.find(row => row.api === target.protocol)
  const cost = api?.endpoints?.find(row => row.endpointId === target.endpointId)
  const reason = model?.reasons?.[0] || api?.reasons?.[0] || cost?.admissionIssues?.[0]
  if (reason) return { status: 'action', text: reason }
  if (cost?.priceSource === 'DEFAULT_ZERO') return { status: 'action', text: tr('缺少采购价，实际成本未知。') }
  if (model?.authorized !== true || !model.ruleId || !usableQuote(cost, quote.settlementCurrency)) {
    return { status: 'action', text: cost?.reasons?.[0] || tr('检查目标授权、候选线路、价格及准入限制。') }
  }
  const purchase = chargeText('priced', cost.purchaseAmount, cost.purchaseCurrency)
  const sale = chargeText('priced', cost.saleAmount, cost.currency)
  const status = compareDecimalStrings(cost.saleAmount, '0') === 0 ? tr('已配置零价，采购价有效。') : tr('购销报价试算通过')
  return { status: 'done', text: status + ' · ' + tr('试算采购 {0} · 对客 {1}', purchase, sale) }
}

function availableFunds(team, wallet) {
  if (!wallet || team.billingMode !== wallet.billingMode || wallet.teamId && wallet.teamId !== team.id) return false
  if (wallet.billingMode === 'PREPAID') return compareDecimalStrings(wallet.available, '0') > 0
  return wallet.billingMode === 'POSTPAID' && (compareDecimalStrings(wallet.creditLimit, '-1') === 0 ||
    (compareDecimalStrings(wallet.creditUsed, '0') >= 0 && compareDecimalStrings(wallet.creditLimit, wallet.creditUsed) > 0))
}

function memberRequest(bill, { target, window, team }, now) {
  if (team?.internalUse && target.memberId && bill?.memberId !== target.memberId) return false
  return bill?.teamId === target.teamId && bill.publicModel === target.publicModel && bill.protocol === target.protocol &&
    ['playground', 'personal'].includes(bill.credentialKind) && recent(bill.acceptedAt, window, now) &&
    !!bill.requestId && !containsModelSecret(bill.requestId)
}

export function memberReceipt(data, permissions, now = Date.now()) {
  if (!data?.receipt || !permissions.includes('accounts') || !permissions.some(p => p === 'catalog' || p === 'audit') ||
      !permissions.some(p => p === 'finance' || p === 'audit')) return
  if (ordinaryTeam(data.team, data.target, now) && published(data) && credentials(data) &&
      memberRequest(data.receipt.bill, data, now)) return data.receipt
}

export function tenantEvidence(data, now = Date.now()) {
  const { team, bills, target = {}, receipt } = data
  if (!ordinaryTeam(team, target, now)) return {}
  const candidates = receipt ? [receipt.bill] : bills?.items || []
  const teamBills = published(data) && credentials(data) && !receipt?.conflict ? candidates.filter(bill =>
    memberRequest(bill, data, now) &&
    bill.delivered === true && bill.deliveredEndpointId && bill.deliveredAttemptId &&
    (team.internalUse && target.memberId || bill.deliveredEndpointId === target.endpointId) &&
    (team.internalUse ? bill.saleStatus === 'not_billable' :
      bill.saleStatus === 'priced' && bill.saleCurrency && compareDecimalStrings(bill.saleAmount, '0') >= 0)) : []
  if (team.internalUse) {
    if (!target.memberId) return { departmentUsage: teamBills[0] }
    const employee = team.members?.find(row => row.id === target.memberId && row.status === 'active')
    return employee && team.effectiveModels?.includes(target.publicModel) ? { usage: teamBills[0] } : {}
  }
  const billed = teamBills.find(bill => compareDecimalStrings(bill.saleAmount, '0') > 0 &&
    (receipt ? receipt.verifiedCosts : bill.purchases?.length && bill.purchases.every(row => knownPurchase(row))))
  return { billed, usage: teamBills[0] }
}

// Only display conclusions the operator can check with their current permissions.
export function firstSteps(preset, data, permissions, now = Date.now()) {
  const { target, endpoint, team, wallet } = data
  const { teamId, publicModel, endpointId } = target
  const has = (...scopes) => scopes.some(scope => permissions.includes(scope))
  const catalog = has('catalog', 'audit')
  const accounts = has('accounts')
  const billing = has('finance', 'audit')
  const pricing = has('pricing', 'audit')
  const endpointLink = ['catalog', { tab: 'endpoints', endpointId }]
  const listing = ['catalog', { model: publicModel }]
  const account = tab => ['accounts', { teamId, model: publicModel, tab }]
  const price = ['pricing', { teamId, model: publicModel, tab: 'models' }]
  const bill = row => ['billing', { teamId, ...data.window, requestId: row?.requestId }]
  const steps = []
  function step(id, label, allowed, owner, link, status, evidence) {
    if (!allowed) steps.push({ id, label, status: 'help', ok: false, evidence: tr('请联系{0}管理员。', owner), link: false })
    else steps.push({ id, label, status, ok: status === 'done', evidence, link })
  }
  const supplier = tr('模型与路由')
  const tenants = tr('租户与团队')
  const finance = tr('账务与钱包')
  const rates = tr('价目与定价')
  const tenant = ordinaryTeam(team, target, now, preset)
  const lacksTeam = !tenant && preset === 'b2b' && (!teamId || team?.internalUse || team?.personal || team?.diagnostic) ? tr('请选择签约客户团队。')
    : !tenant && preset === 'internal' && !team?.internalUse ? tr('请选择内部部门。')
    : !teamId ? tr('先选择普通团队') : !team ? tr('团队信息待确认。')
    : team.diagnostic ? tr('请选择普通团队。') : tr('团队已过期，请更换或续期。')
  const connected = validEndpoint(data) && credentials(data)
  const listed = connected && published(data)
  const selected = target.modelId && endpointId && target.protocol
  const missing = tr('请先选择型号、接入点和协议。')
  const noRoute = tr('请先核对目标调用名及线路。')
  const configured = credentials(data)
  const connectionText = configured ? (endpoint.credentialMode === 'inherit' ? tr('已继承供应商凭据，协议校验通过。') : tr('已配置独立凭据，协议校验通过。'))
    : tr('请检查供应商凭据或接入点覆盖配置。')
  step('connection', tr('接入上游'), catalog, supplier, configured ? endpointLink : ['catalog', { tab: 'providers' }],
    !selected ? 'pending' : connected ? 'done' : !endpoint || !data.provider ? 'unknown' : 'action',
    !selected ? missing : !configured || connected ? connectionText : tr('请核对型号、启用状态和协议校验结果。'))
  step('publication', tr('发布模型'), catalog, supplier, listing,
    listed ? 'done' : !connected || !publicModel ? 'pending' : !data.publication ? 'unknown' : 'action',
    listed ? tr('所选协议已发布到目标接入点。') : noRoute)
  const probe = listed ? probeEvidence(data, now) : { status: 'pending', text: noRoute }
  step('probe', tr('基础对话体检'), catalog, supplier, endpointLink, probe.status, probe.text)

  function quoteStep(personalRow) {
    const personal = !!personalRow
    const label = personal ? tr('核对新用户实际报价') : preset === 'b2b' ? tr('核对采购价与合同售价') : tr('核对定价')
    const waiting = !personal && !tenant ? lacksTeam : !listed ? noRoute : ''
    let quote = waiting ? { status: 'pending', text: waiting } : quoteEvidence(data, personal)
    if (personal && quote.status === 'done' && !personalRow.ok) quote = { status: 'action', text: personalRow.note }
    step(personal ? 'defaults' : 'quote', label, catalog && pricing && (personal || accounts),
      !catalog ? supplier : !pricing ? rates : tenants, personal && accounts ? ['accounts', { tab: 'personalModels', model: publicModel }] : price,
      quote.status, quote.text)
  }
  if (preset === 'b2c') {
    const [product, registration, actual, checkout, signup] = retailReadinessRows({
      site: data.site, defaults: data.defaults, preview: data.defaultQuote, product: data.productQuote,
    }, publicModel)
    step('product', product.name, catalog && pricing, !catalog ? supplier : rates, ['pricing', product.target],
      !listed ? 'pending' : product.ok ? 'done' : 'action', listed ? product.note : noRoute)
    step('registration', registration.name, accounts, tenants, ['accounts', { tab: 'personalModels', model: publicModel }],
      registration.ok ? 'done' : 'action', registration.note)
    quoteStep(actual)
    step('checkout', checkout.name, has('audit'), tr('审计与观测'), has('finance') && ['billing', { tab: 'rechargeOffers' }],
      checkout.ok ? 'done' : 'action', checkout.note)
    step('signup', signup.name, has('audit'), tr('审计与观测'),
      has('security') ? ['identity'] : accounts && ['settings', { tab: 'mail' }],
      signup.ok ? 'done' : 'action', signup.ok ? tr('入口已配置，请实际验证注册') : signup.note)
    const proof = listed && paidUsage(data.firstPaid, publicModel)
    step('payment', tr('确认充值到账'), has('finance'), finance, ['billing', { teamId: proof?.teamId, orderId: proof?.orderId, tab: 'rechargeOrders' }],
      proof ? 'done' : 'unknown', proof ? tr('订单 {0}', proof.orderId) + ' · ' + chargeText('priced', proof.amount, proof.currency) : tr('未确认'))
    const receiptLink = proof ? ['billing', { teamId: proof.teamId, requestId: proof.requestId }]
      : bill(memberReceipt(data, permissions, now)?.bill)
    step('debit', tr('核对首笔实扣'), has('finance'), finance, receiptLink, proof ? 'done' : 'unknown',
      proof ? tr('请求 {0}', proof.requestId) + ' · ' + chargeText('priced', proof.saleAmount, proof.currency) : tr('未确认'))
    if (!teamId) return steps
  }

  const access = tenant && publicModel && team.effectiveModels?.includes(publicModel)
  const member = tenant && team.members?.find(row => row.id && row.status === 'active' &&
    (!team.internalUse || !target.memberId || row.id === target.memberId))
  const teamState = !teamId ? 'pending' : team ? 'action' : 'unknown'
  step('grants', preset === 'b2c' ? tr('核对已有团队授权') : tr('授权团队'), accounts && catalog, !accounts ? tenants : supplier, account('grants'),
    !tenant ? teamState : !publicModel ? 'pending' : access ? 'done' : 'action',
    !tenant ? lacksTeam : access ? tr('调用名已在团队有效范围内。') : tr('请核对这个调用名的有效授权。'))
  step('member', tr('确认团队成员'), accounts, tenants, account('members'),
    !tenant ? teamState : member ? 'done' : team.membersTruncated ? 'unknown' : 'action',
    !tenant ? lacksTeam : member ? tr('团队已有启用的门户成员。') : tr('请检查成员及账号状态。'))
  if (!team?.internalUse && (tenant || preset !== 'internal')) {
    quoteStep()
    const funds = tenant && availableFunds(team, wallet)
    const credit = wallet?.billingMode === 'POSTPAID'
    step('funds', tr('设置预付或授信'), accounts && billing, !accounts ? tenants : finance, account('wallet'),
      !tenant ? teamState : !wallet ? 'unknown' : funds ? 'done' : 'action',
      !tenant ? lacksTeam : !wallet ? tr('待核对') : credit
        ? funds ? tr('有可用授信。') : tr('授信不足，请核对应收。')
        : funds ? tr('有可用预付余额。') : tr('余额不足，请核对冻结与充值。'))
  }

  const { billed, usage, departmentUsage } = tenant ? tenantEvidence(data, now) : {}
  const billAccess = accounts && catalog && billing
  const receipt = memberReceipt(data, permissions, now)
  const original = usage || departmentUsage || receipt?.bill
  const owner = !accounts ? tenants : !catalog ? supplier : finance
  const pending = !tenant ? lacksTeam : !listed ? noRoute : tr('尚未确认此目标的近期交付及账单。')
  step('usage', tr('核对成员调用与用量'), billAccess, owner, bill(original),
    !tenant ? teamState : !listed ? 'pending' : usage ? 'done' : 'unknown',
    usage ? team.internalUse ? [member.login, usage.deliveredEndpointId === endpointId ? tr('已核对所选员工的调用用量，不向部门收费。')
      : tr('所选员工已成功调用，由其他线路交付。')].filter(Boolean).join(' · ')
      : (usage.credentialKind === 'personal' ? tr('个人 Key 已调用并入账。') : tr('在线体验已调用并入账。'))
      : departmentUsage ? tr('部门已有用量，请选择员工核对本人调用。')
      : tenant && team.internalUse && !target.memberId ? tr('请先选择要核对的员工。')
      : receipt ? deliveryText(receipt, endpointId) : pending)
  if (preset === 'b2b' && !team?.internalUse) {
    step('settlement', tr('核对客户账单与上游成本'), billAccess, owner, bill(billed || original),
      !tenant ? teamState : billed ? 'done' : 'unknown',
      billed ? tr('已核对客户收费和每次尝试的成本。') : tr('请核对客户收费和所有上游采购记录。'))
  }
  return steps
}

export function deliveryText({ bill, attempts, conflict, undelivered }, endpointId) {
  if (conflict) return tr('账单与明细不一致，请重新检查原请求。')
  if (undelivered) return tr('本次请求未交付，请按请求号核对采购和费用。')
  if (bill.delivered !== true || !bill.deliveredEndpointId || !bill.deliveredAttemptId) return tr('交付待确认，请先查原请求，避免重复发送。')
  if (bill.deliveredEndpointId === endpointId) {
    return attempts.some(row => row.endpointId && row.endpointId !== endpointId)
      ? tr('换站后由所选线路 {0} 交付。', endpointId) : tr('所选线路 {0} 已交付。', endpointId)
  }
  if (attempts.some(row => row.endpointId === endpointId)) {
    return tr('所选线路 {0} 未交付，换站后由 {1} 交付。', endpointId, bill.deliveredEndpointId)
  }
  return tr('模型由 {0} 交付，未验证所选线路 {1}。', bill.deliveredEndpointId, endpointId)
}
