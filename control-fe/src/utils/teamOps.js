import { tr } from '../i18n/index.js'
import { addDecimalStrings, checkedAmount, checkedCurrency, compareDecimalStrings, formatDateTimeLocal, formatExactDecimal, isUnknownSentinel, zonedDateTimeToIso } from './format.js'

export function newTeamDraft(internal = false) {
  return { name: '', billingMode: internal ? 'INTERNAL' : 'PREPAID', currency: 'CNY', creditLimit: '', unlimited: false, neverExpires: true, until: '' }
}

export function teamModeOptions(internal, finance) {
  return [
    ...(internal ? [{ value: 'INTERNAL', label: tr('内部部门') }] : []),
    { value: 'PREPAID', label: tr('预付钱包') },
    { value: 'POSTPAID', label: finance ? tr('后付授信') : tr('后付（需财务权限）'), disabled: !finance },
  ]
}

export function newTeamPayload(form, timeZone, finance) {
  const { billingMode, unlimited } = form
  const postpaid = billingMode === 'POSTPAID'
  if (postpaid && !finance) throw new Error(tr('创建后付团队需要财务权限。'))
  const payload = { name: form.name.trim(), ...expiryPayload(form, timeZone, true) }
  if (billingMode === 'INTERNAL') return { ...payload, internalUse: true }
  if (!postpaid && billingMode !== 'PREPAID') throw new Error(tr('请核对站点用途和内部部门设置。'))
  if (!postpaid || !unlimited) payload.currency = checkedCurrency(form.currency)
  if (postpaid) payload.creditLimit = unlimited ? '-1' : checkedAmount(form.creditLimit, 'credit')
  return { ...payload, billingMode }
}

export function expiredTeam(team, now = Date.now()) {
  return Boolean(team?.expired || (team?.expiresAt && Date.parse(team.expiresAt) <= now))
}

export function expiresLabel(team, timeZone) {
  if (!team?.expiresAt) return tr('永不过期')
  const until = formatDateTimeLocal(team.expiresAt, timeZone, true).replace('T', ' ')
  return `${expiredTeam(team) ? tr('已到期') : tr('有效至')} ${until}`
}

export function expiryPayload(form, timeZone, creating = false) {
  if (form.neverExpires) return creating ? {} : { neverExpires: true }
  const local = form.until || ''
  const expiresAt = zonedDateTimeToIso(local, timeZone)
  // Reject a local clock time that falls in a daylight-saving gap.
  if (!expiresAt || formatDateTimeLocal(expiresAt, timeZone, true) !== (local.length === 16 ? local + ':00' : local)) {
    throw new Error(tr('请填写站点时区内有效的到期时间，或选择永不过期。'))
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
  return n == null ? tr('待确认') : isUnknownSentinel(n) ? tr('未设上限') : String(n)
}

export function creditChange(before, after, currency) {
  function limitText(value) {
    if (compareDecimalStrings(value, '-1') === 0) return tr('未设上限')
    if (!(compareDecimalStrings(value, '0') >= 0)) return tr('未记录')
    return [currency, formatExactDecimal(value)].filter(Boolean).join(' ')
  }
  return tr('{0} → {1}', limitText(before), limitText(after))
}

export function settlement(team, wallet) {
  if (!['PREPAID', 'POSTPAID'].includes(team.billingMode)) return tr('计费信息待确认')
  const prepaid = team.billingMode === 'PREPAID'
  const mode = prepaid ? tr('预付') : tr('后付')
  if (!wallet || wallet.billingMode !== team.billingMode) return tr('{0} · 币种和额度待确认', mode)
  if (prepaid) return tr('预付 · {0} · 余额 {1} · 可用 {2}', wallet.currency || tr('币种待确认'), formatExactDecimal(wallet.balance), formatExactDecimal(wallet.available))
  const currency = wallet.creditCurrency || wallet.currency || tr('按账单币种结算')
  const capped = compareDecimalStrings(wallet.creditLimit, '0') >= 0
  const knownUsage = compareDecimalStrings(wallet.creditUsed, '0') >= 0
  const credit = capped ? formatExactDecimal(wallet.creditLimit)
    : compareDecimalStrings(wallet.creditLimit, '-1') === 0 ? tr('未设上限') : tr('待确认')
  const used = knownUsage ? formatExactDecimal(wallet.creditUsed) : tr('待确认')
  const summary = tr('后付 · {0} · 授信 {1} · 已用 {2}', currency, credit, used)
  if (!capped || !knownUsage) return summary
  const available = compareDecimalStrings(wallet.creditLimit, wallet.creditUsed) > 0
    ? addDecimalStrings(wallet.creditLimit, '-' + wallet.creditUsed) : '0'
  return summary + ' · ' + tr('可用：') + formatExactDecimal(available)
}

function modelLines(team, preview, concurrency) {
  if (!preview) return [tr('生效授权与协议待确认')]
  const lines = []
  for (const model of preview.models) {
    if (!model.authorized || !team.models.includes(model.publicModel)) continue
    const protocols = model.apis.filter(p => p.endpoints.length).map(p => p.api)
    const rule = concurrency?.find(r => r.scope === 'public_model' && r.target === model.publicModel)
    const quota = rule ? tr(' · 模型并发 {0}', limit(rule.limit)) : ''
    lines.push(`${model.publicModel} · ${protocols.join(tr('、')) || tr('默认路由待确认')}${quota}`)
  }
  return lines.length ? lines : [tr('暂无已生效的模型授权')]
}

// Allow-list each displayed field. Pricing previews also contain costs, upstream channels and contract details.
export function deliveryText({ team, wallet, rates, limits, preview, members }, address, timeZone) {
  const rules = limits?.filter(r => r.teamId === team.id)
  const teamLimit = rules?.find(r => r.scope === 'team')
  const concurrency = rules ? (teamLimit ? limit(teamLimit.limit) : tr('未设团队上限')) : tr('待确认')
  const admins = members.filter(m => m.teamAdmin && m.status !== 'disabled').map(m => m.login)
  return [
    tr('客户交付单 · {0}', team.name),
    tr('管理员账号　{0}', admins.join(tr('、')) || tr('尚未指定可用管理员')),
    tr('模型 API 地址　{0}', address || tr('待确认')),
    tr('结算　{0}', settlement(team, wallet)),
    tr('团队有效期　{0}{1}', expiresLabel(team, timeZone), team.expiresAt ? ' (' + timeZone + ')' : ''),
    tr('团队限速　RPM {0} · TPM {1}', limit(rates?.rpmLimit), limit(rates?.tpmLimit)),
    tr('团队并发　{0}', concurrency),
    '', tr('授权模型与协议'),
    ...modelLines(team, preview, rules),
    '', tr('具体调用还受成员、Key 和渠道限制。请由管理员在门户创建并妥善保管 API Key。'),
  ].join('\n')
}
