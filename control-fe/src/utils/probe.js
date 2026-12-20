import { tr } from '../i18n/index.js'
// Older reports marked local rejections as failures. They contain no supplier verdict.
export function localProbe(row) {
  return row.status === 'blocked' || Boolean(row.localProfile)
}

// Chat diagnostics use the original field names. Only Protocol prepares and transforms the request.
export const chatRules = [
  { field: 'role: developer', value: 'role: developer -> system', get label() { return tr('developer 角色转为 system') } },
  { field: 'max_completion_tokens', value: 'max_completion_tokens -> max_tokens', get label() { return tr('max_completion_tokens 改为 max_tokens') } },
  { field: 'response_format.json_schema', value: 'response_format', get label() { return tr('JSON Schema 改为 JSON 对象并附带提示，不保证严格匹配') } },
  { field: 'stream_options.include_usage', strip: true, value: 'stream_options', get label() { return tr('移除 stream_options，可能拿不到流式用量') } },
  { field: 'reasoning_effort', strip: true, value: 'reasoning_effort', get label() { return tr('移除 reasoning_effort') } },
]

export function compatSettings(compat) {
  return { stripFields: [...(compat?.stripFields || [])], rewriteRules: [...(compat?.rewriteRules || [])],
    hideUnrequestedUsageFrame: Boolean(compat?.hideUnrequestedUsageFrame) }
}

export function probeState(row, saved, verified = false) {
  if (localProbe(row)) return { label: tr('本地拦截'), badge: 'badge-warn' }
  if (row.status === 'pass') return { label: tr('原生支持'), badge: 'badge-ok' }
  if (row.status !== 'fail') return { label: tr('效果未确认'), badge: 'badge-warn' }
  const rule = chatRules.find(r => r.field === row.field)
  const advised = rule && row.suggestion?.field === rule.value && row.suggestion.type === (rule.strip ? 'strip' : 'rewrite')
  if ((row.httpStatus && ![400, 422].includes(row.httpStatus)) || (!advised && row.supported !== false)) {
    return { label: tr('上游报错'), badge: 'badge-danger' }
  }
  if (!rule || !(rule.strip ? saved?.stripFields : saved?.rewriteRules)?.includes(rule.value)) {
    return { label: tr('不支持'), badge: 'badge-danger' }
  }
  return verified
    ? { label: tr('网关已适配'), badge: 'badge-info', retry: true }
    : { label: tr('已开启转换待复测'), badge: 'badge-warn', retry: true }
}

export function compatRequest(endpointId, field, publicModel) {
  return { endpointId, ...(publicModel ? { publicModel } : {}), protocol: 'openai-chat', features: [field],
    prompt: 'Reply with JSON {"ok":true}.', stream: field === 'stream_options.include_usage', applyCompatTransform: true }
}

function wireMatches(field, body) {
  if (!body) return false
  if (field === 'role: developer') return body.messages?.some(m => m.role === 'system') && !body.messages.some(m => m.role === 'developer')
  if (field === 'max_completion_tokens') return body.max_tokens > 0 && !Object.hasOwn(body, 'max_completion_tokens')
  if (field === 'response_format.json_schema') return body.response_format?.type === 'json_object' && !body.response_format.json_schema
  if (field === 'stream_options.include_usage') return body.stream === true && !Object.hasOwn(body, 'stream_options')
  return field === 'reasoning_effort' && !Object.hasOwn(body, 'reasoning_effort')
}

export function verifiedCompat(request, result) {
  const field = request.features[0]
  if (result?.ok !== true || result.httpStatus !== 200 || result.notDispatched || result.bodyTruncated ||
      !result.requestId || result.endpointId !== request.endpointId || !wireMatches(field, result.outboundBody)) return false
  try {
    if (request.stream) {
      let text = ''
      for (const line of result.bodyText.split('\n')) {
        if (!line.startsWith('data:')) continue
        const data = line.slice(5).trim()
        if (data === '[DONE]') return Boolean(text.trim())
        const response = JSON.parse(data)
        if (response.error) return false
        const delta = response.choices?.[0]?.delta?.content
        if (delta != null && typeof delta !== 'string') return false
        text += delta || ''
      }
      return false
    }
    const response = JSON.parse(result.bodyText)
    const text = response.choices?.[0]?.message?.content
    if (response.error || typeof text !== 'string' || !text.trim()) return false
    if (field !== 'response_format.json_schema') return true
    const object = JSON.parse(text)
    return object !== null && typeof object === 'object' && !Array.isArray(object)
  } catch {
    return false
  }
}

export function probeSummary(cases = []) {
  let blocked = 0, failed = 0, uncertain = 0
  for (const row of cases) {
    if (localProbe(row)) blocked++
    else if (row.status === 'fail') failed++
    else if (row.status !== 'pass') uncertain++
  }
  const parts = []
  if (failed) parts.push(tr('{0} 项上游报错', failed))
  if (blocked) parts.push(tr('{0} 项本地拦截', blocked))
  if (uncertain) parts.push(tr('{0} 项效果未确认', uncertain))
  if (!cases.length) parts.push(tr('暂无结果'))
  return { text: parts.join(' · ') || tr('全部通过'), passed: !parts.length }
}

export function probeLabel(row) {
  if (row.field === 'tools') return tr('普通工具调用')
  if (row.field === 'tool_choice.function') return tr('指定函数调用（关闭思考）')
  if (row.capability === 'vision') return tr('图片理解')
  return row.label || row.field
}

export const supportedProbeProtocols = new Set([
  'openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini',
  'ark-images', 'openai-images', 'dashscope-image-sync', 'dashscope-image-async', 'dashscope-video', 'ark-video',
])

export function demoProbeEstimate(demo, id, protocol, publicModel) {
  const endpoint = demo.endpoints.find(e => e.id === id)
  const publicModels = demo.publications.filter(p => p.active && p.endpoints.some(e => e.endpointId === id)).map(p => p.publicModel)
  if (!publicModels.length) publicModels.push(endpoint.modelId)
  const video = protocol === 'dashscope-video' || protocol === 'ark-video'
  const media = video || protocol.includes('image')
  const providerId = endpoint.providerId
  const region = providerId === 'bailian-beijing' || providerId === 'volcengine-ark-beijing' ? 'cn-beijing' : null
  const estimate = {
    endpointId: id, protocol, publicModel: publicModel || publicModels[0], providerId, region, media,
    providerModel: endpoint.upstreamModel || endpoint.modelId, currency: 'CNY',
    spec: video ? tr('文生视频 1 条 · 480P · 2 秒') : media ? tr('文生图 1 张 · 1024x1024') : tr('每项输出 16 至 64 Token'),
    calls: media ? 1 : demo.endpointProbes?.[id]?.cases?.length || 8,
    priceSource: 'CARD', amount: video ? '0.60' : media ? '0.10' : '0.0036',
  }
  return { estimate, publicModels }
}

export function mediaStatus(state) {
  return { processing: tr('处理中'), pass: tr('已完成'), fail: tr('未通过'), unknown: tr('结果待确认') }[state] || tr('结果待确认')
}

export function mergeProbeReceipt(report, receipt) {
  if (!receipt || !report.requestId || receipt.requestId !== report.requestId || (report.taskId && receipt.taskId !== report.taskId)) return report
  const statuses = { accepted: 'processing', queued: 'processing', running: 'processing', succeeded: 'pass', failed: 'fail', cancelled: 'fail', expired: 'fail', unknown: 'unknown', acceptance_unknown: 'unknown' }
  const state = statuses[receipt.taskStatus] || report.state
  const detail = receipt.taskStatus === 'succeeded' ? tr('已按原任务 ID 收到完成回执。')
    : state === 'fail' ? tr('供应商任务未成功，请凭请求 ID 核对详情。')
      : state === 'processing' ? tr('已受理，正在按原任务 ID 回查。') : report.detail
  return { ...report, state, receipt, detail, taskId: receipt.taskId, cases: [{ field: 'base_liveness', status: state, detail }] }
}

export function mediaUsage(usage = {}) {
  const parts = []
  const images = usage.output_image_count ?? usage.generated_images ?? (usage.duration == null ? usage.image_count : null)
  if (images != null) parts.push(tr('{0} 张', images))
  if (usage.duration != null) parts.push(tr('{0} 秒', usage.duration))
  const tokens = usage.completion_tokens ?? usage.total_tokens
  if (tokens != null) parts.push(`${tokens} Token`)
  return parts.join(' · ') || tr('等待用量回执')
}

export function probePrice(cost) {
  if (!cost?.currency || cost.amount == null || cost.priceSource === 'DEFAULT_ZERO') return tr('费用未知，可能产生费用')
  return `${cost.currency} ${cost.amount}`
}
