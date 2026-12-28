import { tr } from '../../i18n/index.js'
import { compareDecimalStrings } from '../../utils/format.js'

const outputLimits = {
  'openai-chat': 'max_tokens',
  'openai-responses': 'max_output_tokens',
  'anthropic-messages': 'max_tokens',
  'google-gemini': 'generationConfig.maxOutputTokens',
}

// Immediate feedback for common mistakes, including in the offline demo.
// Control and Protocol own the final per-protocol restrictions and the site's credential names.
const reservedFields = new Set([
  'model', 'modelid', 'provider', 'providerid', 'deployment', 'endpoint', 'endpointid', 'routing', 'route',
  'stream', 'streamoptions', 'includeusage', 'usage', 'messages', 'input', 'contents', 'prompt', 'system',
  'systemprompt', 'instructions', 'systeminstruction', 'tools', 'toolchoice', 'toolconfig', 'functions', 'functioncall',
  'functiondeclarations', 'functioncallingconfig', 'tooldefinitions', 'inputschema',
  'responseformat', 'outputformat', 'responseschema', 'responsejsonschema', 'jsonschema', 'structuredoutputs',
  'structuredoutput', 'text', 'outputconfig',
  'n', 'bestof', 'candidatecount', 'numreturnsequences', 'numbeams', 'servicetier',
  'maxtokens', 'maxcompletiontokens', 'maxoutputtokens', 'maxnewtokens', 'maxtokenstosample', 'maxlength',
  'reasoning', 'reasoningeffort', 'thinking', 'thinkingconfig', 'thinkingbudget', 'budgettokens', 'reasoningbudget',
  'thinkingbudgettokens', 'reasoningbudgettokens', 'reasoningtokens', 'thinkingtokens', 'tokenbudget',
  'thinkingtokenbudget', 'reasoningtokenbudget', 'reasoningmaxtokens', 'thinkingmaxtokens', 'thinkinglevel',
  'maxreasoningtokens', 'maxthinkingtokens', 'modalities', 'responsemodalities', 'audio', 'imageconfig', 'speechconfig',
  'previousresponseid', 'conversation', 'background', 'container', 'session', 'sessionid', 'generatecontentrequest',
  'websearchoptions', 'fileids', 'attachments', 'retrieval', 'cachedcontent', 'filedata', 'grounding', 'storereferences',
  'filesearch', 'datasources', 'enablesearch', 'websearch', 'mcpservers', 'authorization', 'apikey', 'accesskey',
  'headers', 'extraheaders', 'baseurl',
])
const protocolFields = {
  'openai-chat': ['prediction', 'websearchpreview'],
  'openai-responses': ['maxtoolcalls', 'truncation', 'include', 'contextmanagement'],
  'anthropic-messages': ['anthropicversion', 'anthropicbeta', 'contextmanagement', 'cachecontrol'],
  'google-gemini': ['responsemimetype', 'mediaresolution', 'safetysettings'],
}
// The isolation page also displays RuntimeCatalog.Transport.MANAGED_HEADERS.
export const managedReservedHeaders = [
  'host', 'content-length', 'transfer-encoding', 'connection', 'keep-alive', 'upgrade', 'http2-settings',
  'te', 'trailer', 'expect', 'proxy-connection', 'proxy-authorization', 'proxy-authenticate',
  'content-type', 'content-encoding', 'accept', 'accept-encoding', 'authorization', 'x-api-key', 'x-goog-api-key',
  'x-goog-user-project', 'x-amz-security-token', 'x-amz-date', 'x-amz-content-sha256',
  'x-business-id', 'cookie', 'set-cookie', 'x-request-id', 'request-id', 'x-attempt-id', 'x-request-deadline-ms', 'x-ds-trace-id',
  'x-gateway-attempt-result', 'x-gateway-public-model', 'x-gateway-endpoint-id', 'x-gateway-failover',
  'x-gateway-request-profile', 'x-gateway-task-error', 'x-gateway-prepaid-max-output-tokens',
  'x-gateway-media-prepaid-limits', 'x-gateway-channel-outcome', 'x-gateway-probe-id', 'x-gateway-system-prompt-versions',
  'x-gateway-mixed-catalog-revision', 'x-gateway-gemini-action', 'x-gateway-allow-protocol-conversion',
  'x-gateway-key-id', 'x-gateway-team-id', 'x-gateway-user-id', 'x-gateway-task-admission-denied',
  'x-gateway-batch-filename', 'x-gateway-batch-provider', 'x-gateway-media-acceptance', 'x-gateway-media-create-trace',
  'x-gateway-media-owner', 'x-gateway-media-started-at', 'x-gateway-media-submission', 'x-gateway-media-terminal-status',
]
const reservedHeaders = new Set([
  ...managedReservedHeaders, 'apikey', 'api-key', 'origin', 'referer', 'forwarded', 'via', 'x-real-ip', 'user-agent',
  'traceparent', 'tracestate', 'baggage', 'anthropic-version', 'anthropic-beta', 'ark-beta-systemone-api',
  'www-authenticate', 'authentication-info', 'date', 'server', 'retry-after', 'location', 'refresh', 'cache-control',
  'true-client-ip', 'cf-connecting-ip', 'x-api-token', 'x-access-token', 'x-csrf-token', 'x-xsrf-token',
  'x-http-method', 'x-http-method-override', 'x-method-override', 'x-original-url', 'x-rewrite-url',
  'range', 'accept-ranges', 'max-forwards', 'cookie2', 'set-cookie2', 'link', 'alt-svc', 'vary', 'expires',
  'last-modified', 'etag', 'pragma', 'strict-transport-security', 'permissions-policy', 'referrer-policy',
  'clear-site-data', 'x-content-type-options', 'x-xss-protection', 'x-frame-options', 'x-permitted-cross-domain-policies',
  'report-to', 'reporting-endpoints', 'nel',
])
const reservedPrefixes = [
  'x-gateway-', 'x-internal-', 'x-forwarded-', 'proxy-', 'sec-', 'content-', 'accept-', 'if-', 'access-control-',
  'cross-origin-', 'x-accel-', 'x-auth-', 'cf-access-', 'x-amz-', 'x-ms-authorization', 'x-goog-auth',
]
const sensitiveSegments = new Set([
  'auth', 'authorization', 'authz', 'apikey', 'key', 'token', 'secret', 'credential', 'credentials',
  'signature', 'sig', 'password', 'session', 'cookie', 'bearer', 'jwt', 'csrf', 'xsrf',
])

export const generators = [
  'unix-seconds', 'unix-millis', 'iso-8601-utc', 'http-date',
  'uuid-v4', 'uuid-v7', 'uuid-hex', 'request-id', 'attempt-id', 'public-model',
]

export function rewriteProtocols(endpoint) {
  // Conversion targets must be in protocols. The inbound aliases are never rule groups.
  return Object.keys(outputLimits).filter(id => !endpoint || endpoint.protocols?.includes(id))
}

function ruleList(config, key) {
  return Object.hasOwn(outputLimits, key) ? config?.body?.[key] : config?.[key]
}

export function effectiveRewriteCount(item, provider) {
  const protocols = rewriteProtocols(item.providerId ? item : null)
  if (!protocols.length) return 0
  return [...protocols, 'requestHeaders', 'responseHeaders'].reduce((count, key) => {
    const rules = ruleList(item.rewrite, key) ?? ruleList(provider?.rewrite, key)
    return count + (rules?.length || 0)
  }, 0)
}

// Keep each type's input separately so switching to Delete, a cap or another value type is reversible.
export function ruleDraft(key, rule = {}) {
  const limit = rule.op === 'capOutput'
  const body = Object.hasOwn(outputLimits, key)
  const kind = ['template', 'generator'].find(k => rule[k] != null) ||
    (limit || rule.value == null ? 'string' : typeof rule.value)
  // Forwarding is an operation. Keep the last write type and its draft when switching back and forth.
  const forward = !body && rule.template == null && rule.generator == null && rule.value == null
  return {
    op: forward ? 'from' : rule.op ?? 'set', path: limit ? '' : rule.path ?? rule.name ?? '', kind,
    limitPath: limit ? rule.path : outputLimits[key], limit: limit ? String(rule.value) : '',
    string: kind === 'string' ? rule.value ?? '' : '', number: kind === 'number' ? String(rule.value) : '',
    boolean: rule.value === true, from: rule.from ?? '', template: rule.template ?? '',
    generator: rule.generator ?? 'unix-millis',
  }
}

export function rewriteDraft(item, provider) {
  const endpoint = !!item.providerId
  const protocols = rewriteProtocols(endpoint ? item : null)
  if (!protocols.length) return null
  const groups = [...protocols, 'requestHeaders', 'responseHeaders'].map(key => {
    const local = ruleList(item.rewrite, key)
    const inherited = ruleList(provider?.rewrite, key) ?? []
    const mode = !endpoint || local?.length ? 'custom' : local == null ? 'inherit' : 'off'
    const rows = (local?.length ? local : inherited).map(row => ruleDraft(key, row))
    return { key, body: Object.hasOwn(outputLimits, key), mode, rows, inherited }
  })
  return { groups, endpoint, original: JSON.stringify(groups) }
}

export function rewriteChanged(draft) {
  return !!draft && JSON.stringify(draft.groups) !== draft.original
}

function numeric(text) {
  const raw = String(text ?? '').trim()
  const n = Number(raw)
  // Require an exact JSON round trip. A text value can still carry a long identifier.
  if (!raw || !Number.isFinite(n) || (Number.isInteger(n) && !Number.isSafeInteger(n))
      || (String(n) !== raw && compareDecimalStrings(raw, String(n)) !== 0)) {
    throw new Error(tr('请输入可精确保存的数字，长标识请选文本。'))
  }
  return n
}

function validGenerator(raw, response) {
  // Keep underscores in zone names intact.
  const name = raw.startsWith('time:') ? raw : raw.replaceAll('_', '-')
  if (name.startsWith('random-hex:')) {
    const size = name.slice(11)
    return String(Number(size)) === size && Number.isInteger(Number(size)) && Number(size) >= 1 && Number(size) <= 64
  }
  if (name.startsWith('time:')) return name.indexOf(':', 5) > 5 && !name.endsWith(':')
  return generators.includes(name) && !(response && name === 'attempt-id')
}

function validTemplate(text, response) {
  let start = 0
  let count = 0
  while (start < text.length) {
    const token = text.indexOf('${', start)
    if (token < 0) break
    const end = text.indexOf('}', token + 2)
    if (end < 0 || ++count > 16) return false
    const name = text.slice(token + 2, end)
    if (name.includes('{') || name.includes('$') || !validGenerator(name, response)) return false
    start = end + 1
  }
  return count > 0
}

function typedValue(row, group) {
  const response = group.key === 'responseHeaders'
  const kind = row.op === 'from' ? 'from' : row.kind
  const input = row[kind]
  if (kind === 'number') return { value: numeric(input) }
  if (kind === 'boolean') return { value: input }
  if (input.length > 2048 || new TextEncoder().encode(input).length > 2048) throw new Error(tr('单个值最多 2048 字节。'))
  if (!group.body && (!input || input.trim() !== input || [...input].some(c => c < ' ' || c > '~'))) {
    throw new Error(tr('头值不能为空或含首尾空格，仅支持可打印的 ASCII 字符。'))
  }
  if (!group.body && kind === 'string' && input.includes('${') ||
      kind === 'template' && !validTemplate(input, response) ||
      kind === 'generator' && !validGenerator(input, response)) {
    throw new Error(tr('请检查动态值名称、格式及使用范围，模板不能嵌套。'))
  }
  return kind === 'string' ? { value: input } : { [kind]: input }
}

function checkFieldType(path, { value, generator }) {
  const numeric = typeof value === 'number' || ['unix-millis', 'unix-seconds'].includes(generator?.replaceAll('_', '-'))
  if (['store', 'enable_thinking', 'parallel_tool_calls'].includes(path) && typeof value !== 'boolean') {
    throw new Error(tr('此字段只接受布尔值。'))
  }
  if (['temperature', 'top_p', 'frequency_penalty', 'presence_penalty', 'generationConfig.temperature',
    'generationConfig.topP', 'generationConfig.frequencyPenalty', 'generationConfig.presencePenalty'].includes(path) && !numeric) {
    throw new Error(tr('此字段只接受数字。'))
  }
  if (['seed', 'top_k', 'generationConfig.seed', 'generationConfig.topK'].includes(path) &&
    (!numeric || !generator && !Number.isInteger(value))) throw new Error(tr('此字段只接受整数。'))
  if ((['user', 'stop', 'prompt_cache_key', 'metadata.user_id'].includes(path) || path.startsWith('client_metadata.')) &&
    (numeric || typeof value === 'boolean')) throw new Error(tr('此字段只接受文本，可用模板将动态值转为文本。'))
}

function bodyRule(row, group, seen) {
  if (row.op === 'capOutput') {
    if (seen.has(outputLimits[group.key]) || !Number.isSafeInteger(Number(row.limit)) || Number(row.limit) < 1) {
      throw new Error(tr('每个协议只能设置一个输出上限，须为正整数 Token。'))
    }
    seen.add(outputLimits[group.key])
    return { op: 'capOutput', path: row.limitPath, value: Number(row.limit) }
  }
  const path = row.path.trim()
  const parts = path.split('.')
  if (!path || path.length > 128 || parts.length > 4 || parts.some(part => !validName(part, true))) {
    throw new Error(tr('请输入 1 至 4 层字段名，用点分隔，不支持数组或通配符。'))
  }
  for (const [index, part] of parts.entries()) {
    const name = part.toLowerCase().replaceAll('_', '').replaceAll('-', '')
    const metadata = index === 1 && parts.length === 2 && ['metadata', 'client_metadata'].includes(parts[0])
    const reserved = reservedFields.has(name) || protocolFields[group.key].includes(name) ||
      name === 'store' && path !== 'store' || name === 'enablethinking' && path !== 'enable_thinking' ||
      name === 'generationconfig' && (group.key !== 'google-gemini' || index || !path.startsWith('generationConfig.'))
    if (!name || ['prototype', 'constructor', 'proto'].includes(name) || !metadata && reserved) {
      throw new Error(tr('字段 {0} 受保护。限制输出请选“最多输出”。', part))
    }
  }
  if ([...seen].some(p => p === path || p.startsWith(path + '.') || path.startsWith(p + '.'))) {
    throw new Error(tr('同一协议下不能重复改写同一字段或其父子路径。'))
  }
  seen.add(path)
  const { op } = row
  const value = op === 'delete' ? {} : typedValue(row, group)
  if (path === 'store' && group.key === 'openai-responses' && value.value !== false) {
    throw new Error(tr('Responses 的 store 只能设为布尔值 false。'))
  }
  if (op !== 'delete') checkFieldType(path, value)
  return { op, path, ...value }
}

function validName(name, body) {
  if (!name || name.length > 128) return false
  const letters = 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ' + (body ? '_' : '')
  const allowed = letters + '0123456789-'
  return letters.includes(name[0]) && [...name].every(c => allowed.includes(c))
}

// Prefix forwarding keeps the name. Exact names may be mapped to a different target.
function checkHeader(header, blocked, allowed) {
  const key = header.toLowerCase()
  if (!validName(header, false)) throw new Error(tr('请输入完整头名，以字母开头，仅含字母、数字或连字符。'))
  if (blocked.has(key) || key.split('-').some(part => sensitiveSegments.has(part)) ||
      !allowed && (reservedHeaders.has(key) || reservedPrefixes.some(prefix => key.startsWith(prefix)))) {
    throw new Error(tr('头名 {0} 已保留、被禁用或与现有配置冲突。', header))
  }
}

function checkPrefix(name, blocked, sameName) {
  const fixed = name.slice(0, -1)
  if (!sameName || fixed.length < 3 || fixed.length > 127 || !fixed.endsWith('-') || !validName(fixed, false)) {
    throw new Error(tr('前缀须以 -* 结尾，星号前至少 3 个字符，仅支持同名透传。'))
  }
  const prefix = fixed.toLowerCase()
  if (prefix.split('-').some(part => sensitiveSegments.has(part)) ||
      [...reservedHeaders, ...blocked].some(header => header.startsWith(prefix)) ||
      reservedPrefixes.some(p => p.startsWith(prefix) || prefix.startsWith(p))) {
    throw new Error(tr('头名 {0} 已保留、被禁用或与现有配置冲突。', name))
  }
}

function overlaps(first, second) {
  return first.endsWith('*') && second.startsWith(first.slice(0, -1)) ||
    second.endsWith('*') && first.startsWith(second.slice(0, -1))
}

function headerRule(row, group, rules, blocked) {
  const name = row.path.trim()
  const value = row.op === 'from' && !row.from ? {} : typedValue(row, group)
  const key = name.toLowerCase()
  const from = row.op === 'from' ? value.from?.toLowerCase() ?? key : ''
  const response = group.key === 'responseHeaders'
  if (key.endsWith('*')) checkPrefix(name, blocked, key === from)
  else {
    checkHeader(name, blocked, !response && key === 'user-agent' && key === from)
    if (from && from !== key) {
      checkHeader(value.from, blocked, response && ['request-id', 'x-request-id', 'x-ds-trace-id'].includes(from))
    }
  }
  for (const rule of rules) {
    const previous = rule.name.toLowerCase()
    if (previous === key) throw new Error(tr('同一层存在重复的请求头名（忽略大小写）：{0}', name))
    if (overlaps(previous, key) || overlaps(previous, from) || overlaps(rule.from?.toLowerCase() ?? '', key)) {
      throw new Error(tr('同组前缀不能覆盖其他规则的来源或目标头名。'))
    }
  }
  return { name, ...value }
}

// A missing group inherits, [] disables and a non-empty array replaces a whole group.
export function rewritePatch(draft, blocked = new Set()) {
  if (!rewriteChanged(draft)) return {}
  const rewrite = {}
  for (const group of draft.groups) {
    if (group.mode === 'inherit') continue
    const rows = group.mode === 'off' ? [] : group.rows
    if (rows.length > 32) return { issue: { key: group.key, error: tr('每组最多 32 条规则。') } }
    if (!rows.length && !draft.endpoint) continue
    if (!rows.length && group.mode === 'custom') {
      return { issue: { key: group.key, error: tr('请添加规则，或选择继承或关闭。') } }
    }
    const rules = []
    const seen = new Set()
    for (const row of rows) {
      try {
        rules.push(group.body ? bodyRule(row, group, seen) : headerRule(row, group, rules, blocked))
      } catch (error) {
        return { issue: { key: group.key, index: rules.length, error: error.message } }
      }
    }
    if (group.body) (rewrite.body ??= {})[group.key] = rules
    else rewrite[group.key] = rules
  }
  return { rewrite }
}
