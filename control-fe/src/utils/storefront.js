export function readinessRows(checks, preview) {
  const models = preview?.models || []
  const complete = models.filter(m => m.authorized && m.apis?.length && m.apis.every(a =>
    a.endpoints?.length && a.endpoints.every(e =>
      e.saleReady && e.purchaseReady && e.priceSource !== 'DEFAULT_ZERO' && !e.admissionIssues?.length)))
  const firstGap = models.find(m => !complete.includes(m))?.publicModel
  const signup = checks?.mailConfigured || checks?.socialSignIns > 0
  const configured = [checks?.mailConfigured && '已配置发信邮箱', checks?.socialSignIns > 0 && `${checks.socialSignIns} 个社交入口可自动开户`].filter(Boolean)
  const saved = '已保存 · 待验证'
  const rows = [
    {
      name: '注册与登录', status: signup ? saved : '缺少入口', ok: Boolean(signup),
      note: signup ? configured.join(' · ') : '配置 Control 注册 SMTP，或启用允许新用户自动开户的社交登录。',
      links: [['社交登录', 'identity', {}, 'security']],
    },
    {
      name: '接入点体检', status: checks?.verified > 0 ? '已验证' : checks?.published ? '待体检' : '未上架', ok: checks?.verified > 0,
      note: checks?.published ? `已上架 ${checks.published} 个，近 ${checks.days} 天 ${checks.verified} 个通过全部体检项。` : '先上架接入点，再手动发起体检。',
      links: [['查看接入点', 'catalog', { tab: 'endpoints' }, 'catalog']],
    },
    {
      name: '个人默认授权与价格', ok: Boolean(models.length && complete.length === models.length),
      status: !models.length ? '缺少默认模型' : firstGap ? '有缺项' : '试算通过',
      note: !models.length ? '新注册个人用户默认未获授权。' : `${complete.length} / ${models.length} 个模型具备可用协议、预付规格和购销报价。` + (firstGap ? `先核对 ${firstGap}。` : ''),
      links: [['默认授权', 'accounts', { tab: 'personalModels' }, 'accounts'], ['核对定价', 'pricing', { model: firstGap }, 'pricing']],
    },
    {
      name: '在线充值', ok: checks?.usableOffers > 0, status: checks?.usableOffers ? saved : '缺少可售组合',
      note: `${checks?.channels || 0} 个正式渠道中，${checks?.compatibleChannels || 0} 个支持 ${checks?.currency}，${checks?.offers || 0} 个同币种档位中 ${checks?.usableOffers || 0} 个可用。`,
      links: [['支付渠道', 'billing', { tab: 'rechargeChannels' }, 'finance'], ['充值档位', 'billing', { tab: 'rechargeOffers' }, 'finance']],
    },
  ]
  return rows.map((row, index) => (index === 2 ? preview : checks) ? row
    : { ...row, status: '未查到', note: '读取失败，请检查当前权限或刷新。', ok: false })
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
