import { tr } from '../i18n/index.js'
import { compareDecimalStrings, containsModelSecret } from './format.js'

// Control compares the persisted timestamps at database precision. Do not
// collapse distinct credit and request events to the same JS millisecond.
export function paidUsage(evidence, publicModel) {
  if (!publicModel || evidence?.confirmed !== true || evidence.publicModel !== publicModel ||
      !evidence.teamId || !evidence.payerId || !evidence.orderId || !evidence.requestId || !evidence.currency ||
      containsModelSecret(evidence.requestId) || !(compareDecimalStrings(evidence.amount, '0') > 0) ||
      !(compareDecimalStrings(evidence.saleAmount, '0') > 0)) return null
  return evidence
}

export function usableQuote(cost, settlementCurrency) {
  return cost?.saleReady === true && !!cost.currency && (!!cost.saleCardId || cost.saleMode === 'COST_PLUS') &&
    Array.isArray(cost.admissionIssues) && !cost.admissionIssues.length && cost.purchaseReady === true &&
    cost.priceSource === 'CARD' && !!cost.purchaseCardId && (!settlementCurrency || settlementCurrency === cost.currency)
}

function personalPricingRow(quote, publicModel, product) {
  const mode = product ? 'personal_product' : 'new_personal_user'
  const model = publicModel && quote?.targetMode === mode && !quote.teamId &&
    quote.models?.find(row => row.publicModel === publicModel)
  const apis = model?.apis || []
  const ok = Boolean(model?.authorized && !model.reasons?.length && model.ruleId && quote.settlementCurrency &&
    apis.length && apis.every(api => !api.reasons?.length && api.endpoints?.length &&
      api.endpoints.every(cost => usableQuote(cost, quote.settlementCurrency))))
  const candidates = apis.flatMap(api => api.endpoints || [])
  const gap = model?.reasons?.[0] || apis.find(api => api.reasons?.length)?.reasons[0] ||
    candidates.find(cost => cost.admissionIssues?.length)?.admissionIssues[0]
  let note = gap || tr('检查目标授权、候选线路、价格及准入限制。')
  if (!publicModel) note = tr('请先核对目标调用名及线路。')
  else if (!model) note = tr('读取失败，请检查当前权限或刷新。')
  else if (ok) note = product ? tr('按个人钱包核对购销价，不会授权或扣款。') : tr('按新用户当前可用范围和钱包币种试算通过。')
  const links = []
  let target = { tab: 'models', model: publicModel }
  if (product && model?.authorized && candidates.length && !ok) {
    const missing = candidates.filter(cost => !cost.purchaseReady || cost.priceSource !== 'CARD' || !cost.purchaseCardId)
    if (missing.length || !model.ruleId) links.push([tr('价目卡'), 'pricing', { tab: 'cards' }, 'pricing'])
    if (missing.length) {
      // One route can serve multiple protocols. Only preselect a single unambiguous route.
      const ids = new Set(missing.map(row => row.endpointId))
      const id = missing[0].endpointId
      target = ids.size === 1 && id && !containsModelSecret(id) ? { tab: 'endpoints', endpointId: id } : { tab: 'endpoints' }
      links.push([tr('采购定价'), 'pricing', target, 'pricing'])
      note = tr('先新建或复用价目卡，为每条线路补齐采购价，再核对售价。')
    }
  }
  links.push([tr('核对定价'), 'pricing', { tab: 'models', model: publicModel }, 'pricing'])
  return {
    name: product ? tr('个人钱包报价') : tr('新用户实际试算'), ok, note,
    status: ok ? tr('试算通过') : model ? tr('有缺项') : tr('未查到'),
    links, target,
  }
}

export function retailReadinessRows({ site, preview, product, defaults }, publicModel) {
  const [signup, , , checkout] = readinessRows(site, preview)
  const candidate = defaults?.candidates?.find(row => row.publicModel === publicModel)
  const selected = defaults?.defaultPersonalModels?.includes(publicModel) && candidate?.eligible
  // A publication open to all teams already grants new users access. The hypothetical
  // product check must never count as proof of this, even if it has the same price.
  const effective = preview?.targetMode === 'new_personal_user' && !preview.teamId &&
    preview.models?.some(row => row.publicModel === publicModel && row.authorized === true)
  const granted = Boolean(publicModel && (selected || effective))
  const registration = {
    name: tr('注册默认模型'), ok: granted, status: granted ? tr('已配置') : defaults ? tr('缺少默认模型') : tr('未查到'),
    note: effective ? tr('新注册用户已可使用这个模型，无需重复添加。')
      : defaults ? tr('仅在邮箱注册或首次社交登录创建个人团队时授权。已有团队、企业合同和诊断团队不变。')
      : tr('读取失败，请检查当前权限或刷新。'),
    links: [[tr('默认授权'), 'accounts', { tab: 'personalModels', model: publicModel }, 'accounts']],
  }
  signup.links.push([tr('邮件服务'), 'settings', { tab: 'mail' }, 'mail'])
  return [personalPricingRow(product, publicModel, true), registration,
    personalPricingRow(preview, publicModel, false), checkout, signup]
}

export function readinessRows(checks, preview) {
  const models = preview?.models || []
  const complete = models.filter(m => m.authorized && m.apis?.length && m.apis.every(a =>
    a.endpoints?.length && a.endpoints.every(e =>
      e.saleReady && e.purchaseReady && e.priceSource !== 'DEFAULT_ZERO' && !e.admissionIssues?.length)))
  const firstGap = models.find(m => !complete.includes(m))?.publicModel
  const signup = checks?.mailConfigured || checks?.socialSignIns > 0
  const configured = [checks?.mailConfigured && tr('已配置发信邮箱'), checks?.socialSignIns > 0 && tr('{0} 个社交入口可自动开户', checks.socialSignIns)].filter(Boolean)
  const saved = tr('已保存 · 待验证')
  const rows = [
    {
      name: tr('注册与登录'), status: signup ? saved : tr('缺少入口'), ok: Boolean(signup),
      note: signup ? configured.join(' · ') : tr('配置 Control 注册 SMTP，或启用允许新用户自动开户的社交登录。'),
      links: [[tr('社交登录'), 'identity', {}, 'security']],
    },
    {
      name: tr('接入点体检'), status: checks?.verified > 0 ? tr('已验证') : checks?.published ? tr('待体检') : tr('未上架'), ok: checks?.verified > 0,
      note: checks?.published ? tr('已上架 {0} 个，近 {1} 天 {2} 个通过全部体检项。', checks.published, checks.days, checks.verified) : tr('先上架接入点，再手动发起体检。'),
      links: [[tr('查看接入点'), 'catalog', { tab: 'endpoints' }, 'catalog']],
    },
    {
      name: tr('个人默认授权与价格'), ok: Boolean(models.length && complete.length === models.length),
      status: !models.length ? tr('缺少默认模型') : firstGap ? tr('有缺项') : tr('试算通过'),
      note: !models.length ? tr('新注册个人用户默认未获授权。') : tr('{0} / {1} 个模型具备可用协议、预付规格和购销报价。', complete.length, models.length) + (firstGap ? tr('先核对 {0}。', firstGap) : ''),
      links: [[tr('默认授权'), 'accounts', { tab: 'personalModels' }, 'accounts'], [tr('核对定价'), 'pricing', { model: firstGap }, 'pricing']],
    },
    {
      name: tr('在线充值'), ok: checks?.usableOffers > 0, status: checks?.usableOffers ? saved : tr('缺少可售组合'),
      note: tr('{0} 个正式渠道中，{1} 个支持 {2}，{3} 个同币种档位中 {4} 个可用。', checks?.channels || 0, checks?.compatibleChannels || 0, checks?.currency, checks?.offers || 0, checks?.usableOffers || 0),
      links: [[tr('支付渠道'), 'billing', { tab: 'rechargeChannels' }, 'finance'], [tr('充值档位'), 'billing', { tab: 'rechargeOffers' }, 'finance']],
    },
  ]
  return rows.map((row, index) => (index === 2 ? preview : checks) ? row
    : { ...row, status: tr('未查到'), note: tr('读取失败，请检查当前权限或刷新。'), ok: false })
}

export function demoReadiness(demo) {
  const currency = 'CNY'
  const enabled = demo.rechargeChannels.filter(c => c.enabled && !c.testMode)
  const channels = enabled.filter(c => c.currencies?.includes(currency))
  const offers = demo.rechargeOffers.filter(o => o.enabled && o.currency === currency)
  const ids = new Set(demo.publications.filter(p => p.active).flatMap(p => p.endpoints.map(e => e.endpointId)))
  const verified = [...ids].filter(id => {
    const report = demo.endpointProbes[id]
    return report?.cases?.length && report.cases.every(c => c.status === 'pass' && !c.localProfile) &&
      Date.parse(report.probedAt) >= Date.now() - 7 * 86400000
  })
  return {
    currency, mailConfigured: false, socialSignIns: demo.identityProviders.filter(p => p.enabled && p.portalEnabled &&
      p.jitProvision && !p.defaultTeamId && p.kind === 'oauth2' && ['github', 'linuxdo'].includes(p.preset)).length,
    days: 7, published: ids.size, verified: verified.length, channels: enabled.length, compatibleChannels: channels.length,
    offers: offers.length, usableOffers: offers.filter(o => channels.some(c => c.channel !== 'creem' || o.creemProductId)).length,
  }
}
