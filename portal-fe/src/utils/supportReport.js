import { tr } from '../i18n/index.js'
// External error bodies and even error codes can echo a prompt or a credential.
// Only known codes have printable labels. Never copy the original message or request path.
const hints = new Map([
  [400, () => tr('请求参数未通过校验')],
  [401, () => tr('登录或调用凭据无效')],
  [402, () => tr('请核对余额或授信')],
  [403, () => tr('请求未获授权')],
  [404, () => tr('请求的资源不存在或不可见')],
  [408, () => tr('请求超时')],
  [413, () => tr('请求内容过大')],
  [422, () => tr('请求内容未通过校验')],
  [429, () => tr('请求受限，请稍后重试')],
  [500, () => tr('服务处理异常')],
  [502, () => tr('上游响应异常')],
  [503, () => tr('服务暂不可用')],
  [504, () => tr('等待上游响应超时')],
  ['WALLET_LEASE_RECALL_PENDING', () => tr('预付额度正在回收')],
  ['WALLET_ADMISSION_BUSY', () => tr('钱包准入繁忙')],
  ['authentication_error', () => tr('凭据校验失败')],
  ['permission_error', () => tr('请求未获授权')],
  ['invalid_request_error', () => tr('请求参数无效')],
  ['rate_limit_error', () => tr('请求受限')],
  ['context_length_exceeded', () => tr('请求超过上下文上限')],
  ['insufficient_quota', () => tr('可用额度不足')],
  ['timeout_error', () => tr('请求超时')],
  ['server_error', () => tr('服务处理异常')],
  ['api_error', () => tr('模型接口异常')],
  ['awaiting_usage', () => tr('等待用量回报')],
  ['awaiting_debit', () => tr('实扣待确认')],
  ['awaiting_outcome', () => tr('等待请求终态')],
  ['held', () => tr('费用待结算')],
  ['review', () => tr('费用待核')],
  ['review_undelivered', () => tr('未交付待核')],
  ['missing_usage', () => tr('用量缺失待核')],
  ['unknown_delivery', () => tr('交付待确认')],
  ['missing_price', () => tr('计价待核')],
  ['missing_team', () => tr('计费归属待核')],
  ['conflicting_records', () => tr('计量记录冲突')],
  ['not_billable', () => tr('本次请求不计费')],
  ['priced', () => tr('请核对本次出账')],
  ['receipt_unavailable', () => tr('暂时无法查询本次费用')],
  ['detail_unavailable', () => tr('暂时无法查询本次推理详情')],
  ['interrupted', () => tr('请求中断，请核对结果')],
])

export function needsTimeLookup({ requestId, code, httpStatus }) {
  return requestId !== undefined && !knownRequestId(requestId) &&
    (code === 'interrupted' || code === 'timeout_error' ||
      [code, httpStatus].some(status => Number.isInteger(status) && (status === 408 || status >= 500)))
}

function departmentHint(status, code) {
  if (status === 402 || code === 402 || code === 'insufficient_quota' ||
    code === 'WALLET_LEASE_RECALL_PENDING' || code === 'WALLET_ADMISSION_BUSY')
    return tr('请核对密钥所属部门，并联系管理员确认调用限制。')
}

// Public responses do not identify which internal gate rejected a call.
// Recommend checks using only known statuses, never copy arbitrary upstream text into guidance.
export function requestAdvice(issue = {}, internalUse = false) {
  const { httpStatus, code, credentialKind } = issue
  const status = Number.isInteger(code) && code >= 400 && code < 600 ? code : httpStatus
  const hint = internalUse && departmentHint(httpStatus, code)
  if (hint) return hint
  if (code === 'WALLET_LEASE_RECALL_PENDING' || code === 'WALLET_ADMISSION_BUSY')
    return tr('钱包暂时繁忙。请先按原请求号核对状态，稍后再操作。')
  if (needsTimeLookup(issue))
    return internalUse ? tr('未收到请求号，请按时间核对用量或联系管理员，避免重复发送。') :
      tr('未收到请求号，结果待确认。请按时间查账或联系管理员，避免重复发送。')
  if (code === 'interrupted' || status === 408 || status === 504 || code === 'timeout_error')
    return internalUse ? tr('请求中断或超时。服务可能仍在处理，请先按请求号核对用量。') :
      tr('请求中断或超时。服务可能仍在处理，请先按请求号核对结果和费用。')
  if (credentialKind === 'personal' && (status === 401 || code === 'authentication_error'))
    return tr('请检查 Key 是否已停用或过期。刚签发的 Key 可能还在同步，稍后可免费检查授权。')
  if (credentialKind === 'playground' && (status === 401 || code === 'authentication_error'))
    return tr('请重新登录并确认当前团队仍有调用权限。')
  if (status === 401 || code === 'authentication_error')
    return tr('检查登录状态和密钥是否有效。请勿发送完整密钥给支持人员。')
  if (status === 403 || status === 404 || code === 'permission_error')
    return tr('核对当前团队、密钥的模型授权和协议权限。')
  if (status === 402 || code === 'insufficient_quota')
    return tr('请核对团队可用余额或授信、密钥预算和冻结金额。具体限制待查。')
  if (status === 429 || code === 'rate_limit_error')
    return tr('请降低请求频率和同时运行的请求数。限速或并发限制的具体来源待查。')
  if (code === 'context_length_exceeded') return tr('请缩短对话历史或降低最大输出长度。')
  if ([400, 413, 422].includes(status) || code === 'invalid_request_error')
    return tr('核对所选模型支持的协议、必填参数和请求大小。')
  if (internalUse) return tr('请按请求号核对用量，必要时复制脱敏报障信息联系管理员。')
  if (status === 502 || status === 503)
    return tr('服务或上游暂不可用，无法确认是否已执行。请核对原账单，必要时复制报障信息联系管理员。')
  if (status >= 500 || code === 'server_error' || code === 'api_error')
    return tr('服务异常，暂时无法确认请求是否已执行。请先查账，并向支持人员提供脱敏报障信息。')
  return tr('结果待查，请核对请求号和账单，必要时复制脱敏报障信息。')
}

const hex = '0123456789abcdef'
const digits = '0123456789'
const letters = 'abcdefghijklmnopqrstuvwxyz'

export function isUuid(value) {
  if (typeof value !== 'string' || value.length !== 36) return false
  for (let i = 0; i < value.length; i++) {
    if (i === 8 || i === 13 || i === 18 || i === 23) {
      if (value[i] !== '-') return false
    } else if (!hex.includes(value[i].toLowerCase())) return false
  }
  return true
}

export function knownRequestId(id) {
  if (typeof id !== 'string' || !id || id.length > 70) return false
  if (isUuid(id)) return true
  if (id.startsWith('native-') && isUuid(id.slice(7))) return true
  if (id.startsWith('batch-') && id.length === 70) return [...id.slice(6)].every(c => hex.includes(c))
  if (id.startsWith('rt-') && isUuid(id.slice(3, 39)) && id[39] === '-' && id.length > 40)
    return [...id.slice(40)].every(c => digits.includes(c))
  // Demo data uses short, non-UUID request numbers.
  return id.startsWith('req_') && id.length > 4 && id.length <= 28 &&
    [...id.slice(4)].every(c => (letters + digits + '_').includes(c))
}

function modelLabel(model, allowed) {
  if (typeof model !== 'string' || !model) return tr('未记录')
  // A failed request can carry any model string. Only use an actual team catalog ID.
  if (model.length > 256 || !Array.isArray(allowed) || !allowed.includes(model)) return tr('已隐藏')
  const lower = model.toLowerCase()
  if (['sk-', 'lgk_', 'lgs_', 'lgo_', 'bearer', 'eyj'].some(marker => lower.includes(marker))) return tr('已隐藏')
  let run = 0
  for (const c of lower) {
    if ((letters + digits).includes(c)) {
      if (++run > 32) return tr('已隐藏')
    } else if ('.-_/:+'.includes(c) || (c >= '一' && c <= '鿿')) run = 0
    else return tr('已隐藏')
  }
  return model
}

export function supportReport(team, { requestId, timestamp, publicModel, httpStatus, code }) {
  const time = typeof timestamp === 'string' && timestamp.length <= 40 ? Date.parse(timestamp) : NaN
  const status = Number.isInteger(httpStatus) && httpStatus >= 100 && httpStatus <= 599 ? httpStatus : null
  const reason = hints.has(code) ? code : status >= 400 ? status : null
  const hint = team.internalUse && departmentHint(status, reason)
  return [
    tr('调用报障'),
    `requestId　${knownRequestId(requestId) ? requestId : tr('未返回或已隐藏')}`,
    tr('时间　{0}', [Number.isFinite(time) ? new Date(time).toISOString() : tr('未记录')]),
    tr('所选团队 ID　{0}', [isUuid(team.id) ? team.id : tr('未记录')]),
    tr('模型　{0}', [modelLabel(publicModel, team.models)]),
    tr('HTTP 状态　{0}', [status ?? tr('未记录')]),
    tr('错误码或状态　{0}', [reason ?? tr('未记录')]),
    tr('提示　{0}', [hint || hints.get(reason)?.() || tr('请核对本次请求的处理结果')]),
  ].join('\n')
}

export async function copySupportReport(emit, team, metadata) {
  try {
    await navigator.clipboard.writeText(supportReport(team, metadata))
    emit('toast', tr('已复制脱敏报障信息，可发给管理员。'), 'ok')
  } catch {
    emit('toast', tr('复制失败，请检查浏览器的剪贴板权限。'), 'warn')
  }
}
