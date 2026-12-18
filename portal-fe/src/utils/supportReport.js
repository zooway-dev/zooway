// External error bodies and even error codes can echo a prompt or a credential.
// Only known codes have printable labels. Never copy the original message or request path.
const hints = new Map([
  [400, '请求参数未通过校验'],
  [401, '登录或调用凭据无效'],
  [402, '请核对余额或授信'],
  [403, '请求未获授权'],
  [404, '请求的资源不存在或不可见'],
  [408, '请求超时'],
  [413, '请求内容过大'],
  [422, '请求内容未通过校验'],
  [429, '请求受限，请稍后重试'],
  [500, '服务处理异常'],
  [502, '上游响应异常'],
  [503, '服务暂不可用'],
  [504, '等待上游响应超时'],
  ['WALLET_LEASE_RECALL_PENDING', '预付额度正在回收'],
  ['WALLET_ADMISSION_BUSY', '钱包准入繁忙'],
  ['authentication_error', '凭据校验失败'],
  ['permission_error', '请求未获授权'],
  ['invalid_request_error', '请求参数无效'],
  ['rate_limit_error', '请求受限'],
  ['context_length_exceeded', '请求超过上下文上限'],
  ['insufficient_quota', '可用额度不足'],
  ['timeout_error', '请求超时'],
  ['server_error', '服务处理异常'],
  ['api_error', '模型接口异常'],
  ['awaiting_usage', '等待用量回报'],
  ['awaiting_outcome', '等待请求终态'],
  ['review', '费用待核'],
  ['review_undelivered', '未交付待核'],
  ['missing_price', '计价待核'],
  ['missing_team', '计费归属待核'],
  ['conflicting_records', '计量记录冲突'],
  ['not_billable', '本次请求不计费'],
  ['priced', '请核对本次出账'],
  ['receipt_unavailable', '暂时无法查询本次费用'],
  ['detail_unavailable', '暂时无法查询本次推理详情'],
  ['interrupted', '请求中断，请核对结果'],
])

const hex = '0123456789abcdef'
const digits = '0123456789'
const letters = 'abcdefghijklmnopqrstuvwxyz'

function isUuid(value) {
  if (typeof value !== 'string' || value.length !== 36) return false
  for (let i = 0; i < value.length; i++) {
    if (i === 8 || i === 13 || i === 18 || i === 23) {
      if (value[i] !== '-') return false
    } else if (!hex.includes(value[i].toLowerCase())) return false
  }
  return true
}

function knownRequestId(id) {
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
  if (typeof model !== 'string' || !model) return '未记录'
  // A failed request can carry any model string. Only use an actual team catalog ID.
  if (model.length > 256 || !Array.isArray(allowed) || !allowed.includes(model)) return '已隐藏'
  const lower = model.toLowerCase()
  if (['sk-', 'lgk_', 'lgs_', 'lgo_', 'bearer', 'eyj'].some(marker => lower.includes(marker))) return '已隐藏'
  let run = 0
  for (const c of lower) {
    if ((letters + digits).includes(c)) {
      if (++run > 32) return '已隐藏'
    } else if ('.-_/:+'.includes(c) || (c >= '一' && c <= '鿿')) run = 0
    else return '已隐藏'
  }
  return model
}

export function supportReport(team, { requestId, timestamp, publicModel, httpStatus, code }) {
  const time = typeof timestamp === 'string' && timestamp.length <= 40 ? Date.parse(timestamp) : NaN
  const status = Number.isInteger(httpStatus) && httpStatus >= 100 && httpStatus <= 599 ? httpStatus : null
  const reason = hints.has(code) ? code : status >= 400 ? status : null
  return [
    '调用报障',
    `requestId　${knownRequestId(requestId) ? requestId : '未返回或已隐藏'}`,
    `时间　${Number.isFinite(time) ? new Date(time).toISOString() : '未记录'}`,
    `所选团队 ID　${isUuid(team.id) ? team.id : '未记录'}`,
    `模型　${modelLabel(publicModel, team.models)}`,
    `HTTP 状态　${status ?? '未记录'}`,
    `错误码或状态　${reason ?? '未记录'}`,
    `提示　${hints.get(reason) ?? '请核对本次请求的处理结果'}`,
  ].join('\n')
}

export async function copySupportReport(emit, team, metadata) {
  try {
    await navigator.clipboard.writeText(supportReport(team, metadata))
    emit('toast', '已复制脱敏报障信息，可发给管理员。', 'ok')
  } catch {
    emit('toast', '复制失败，请检查浏览器的剪贴板权限。', 'warn')
  }
}
