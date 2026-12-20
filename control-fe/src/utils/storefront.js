import { tr } from '../i18n/index.js'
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
