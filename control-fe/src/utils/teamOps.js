import { compareDecimalStrings, formatDateTimeLocal, formatExactDecimal, isUnknownSentinel, zonedDateTimeToIso } from './format.js'

export function expiredTeam(team, now = Date.now()) {
  return Boolean(team?.expired || (team?.expiresAt && Date.parse(team.expiresAt) <= now))
}

export function expiresLabel(team, timeZone) {
  if (!team?.expiresAt) return '永不过期'
  const until = formatDateTimeLocal(team.expiresAt, timeZone, true).replace('T', ' ')
  return `${expiredTeam(team) ? '已到期' : '有效至'} ${until}`
}

export function expiryPayload(form, timeZone, creating = false) {
  if (form.neverExpires) return creating ? {} : { neverExpires: true }
  const local = form.until || ''
  const expiresAt = zonedDateTimeToIso(local, timeZone)
  // Reject a local clock time that falls in a daylight-saving gap.
  if (!expiresAt || formatDateTimeLocal(expiresAt, timeZone, true) !== (local.length === 16 ? local + ':00' : local)) {
    throw new Error('请填写站点时区内有效的到期时间，或选择永不过期。')
  }
  return { expiresAt }
}

export function publicAddress(baseUrl, siteOrigin) {
  if (!baseUrl || baseUrl.startsWith('//') || baseUrl.includes('\\')) return ''
  try {
    const relative = baseUrl.startsWith('/')
    const site = relative ? new URL(siteOrigin) : null
    if (site && (site.pathname !== '/' || site.search || site.hash || site.username || site.password)) return ''
    const url = relative ? new URL(baseUrl, site) : new URL(baseUrl)
    if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password || url.search || url.hash) return ''
    return url.href
  } catch {
    return ''
  }
}

function limit(n) {
  return n == null ? '待确认' : isUnknownSentinel(n) ? '未设上限' : String(n)
}

function settlement(team, wallet) {
  if (!['PREPAID', 'POSTPAID'].includes(team.billingMode)) return '计费信息待确认'
  const prepaid = team.billingMode === 'PREPAID'
  const mode = prepaid ? '预付' : '后付'
  if (!wallet || wallet.billingMode !== team.billingMode) return `${mode} · 币种和额度待确认`
  if (prepaid) return `预付 · ${wallet.currency || '币种待确认'} · 余额 ${formatExactDecimal(wallet.balance)} · 可用 ${formatExactDecimal(wallet.available)}`
  const currency = wallet.creditCurrency || wallet.currency || '按账单币种结算'
  const credit = wallet.creditLimit == null ? '待确认'
    : compareDecimalStrings(wallet.creditLimit, '-1') === 0 ? '未设上限' : formatExactDecimal(wallet.creditLimit)
  return `后付 · ${currency} · 授信 ${credit} · 已用 ${formatExactDecimal(wallet.creditUsed)}`
}

function modelLines(team, preview, concurrency) {
  if (!preview) return ['生效授权与协议待确认']
  const lines = []
  for (const model of preview.models) {
    if (!model.authorized || !team.models.includes(model.publicModel)) continue
    const protocols = model.apis.filter(p => p.endpoints.length).map(p => p.api)
    const rule = concurrency?.find(r => r.scope === 'public_model' && r.target === model.publicModel)
    const quota = rule ? ` · 模型并发 ${limit(rule.limit)}` : ''
    lines.push(`${model.publicModel} · ${protocols.join('、') || '默认路由待确认'}${quota}`)
  }
  return lines.length ? lines : ['暂无已生效的模型授权']
}

// Allow-list each displayed field. Pricing previews also contain costs, upstream channels and contract details.
export function deliveryText({ team, wallet, rates, limits, preview, members }, address, timeZone) {
  const rules = limits?.filter(r => r.teamId === team.id)
  const teamLimit = rules?.find(r => r.scope === 'team')
  const concurrency = rules ? (teamLimit ? limit(teamLimit.limit) : '未设团队上限') : '待确认'
  const admins = members.filter(m => m.teamAdmin && m.status !== 'disabled').map(m => m.login)
  return [
    `客户交付单 · ${team.name}`,
    `管理员账号　${admins.join('、') || '尚未指定可用管理员'}`,
    `模型 API 地址　${address || '待确认'}`,
    `结算　${settlement(team, wallet)}`,
    `团队有效期　${expiresLabel(team, timeZone)}${team.expiresAt ? ' (' + timeZone + ')' : ''}`,
    `团队限速　RPM ${limit(rates?.rpmLimit)} · TPM ${limit(rates?.tpmLimit)}`,
    `团队并发　${concurrency}`,
    '', '授权模型与协议',
    ...modelLines(team, preview, rules),
    '', '具体调用还受成员、Key 和渠道限制。请由管理员在门户创建并妥善保管 API Key。',
  ].join('\n')
}
