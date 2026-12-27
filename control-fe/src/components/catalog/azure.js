import { tr } from '../../i18n/index.js'

const classic = '2024-10-21'
const alphaNumeric = char => char >= 'a' && char <= 'z' || char >= 'A' && char <= 'Z' || char >= '0' && char <= '9'

export function azureDeployment(value) {
  return typeof value === 'string' && value.length > 0 && value.length <= 64 &&
    alphaNumeric(value[0]) && alphaNumeric(value.at(-1)) &&
    [...value].every(char => alphaNumeric(char) || '-_.'.includes(char))
}

function azureHost(host) {
  const dot = host.indexOf('.')
  if (dot < 2 || dot > 63 || !['.openai.azure.com', '.services.ai.azure.com'].includes(host.slice(dot))) return false
  return host[0] !== '-' && host[dot - 1] !== '-' && [...host.slice(0, dot)].every(char => alphaNumeric(char) || char === '-')
}

// Keep the pasted path intact. Browser URL normalization would erase dot segments, ports or encoded separators.
export function azureAddress(input, savedVersion) {
  const text = input.trim()
  const invalid = () => ({ error: tr('请粘贴 Azure 公有云 HTTPS 资源地址、OpenAI v1 地址或经典聊天地址。') })
  if (text.length > 512 || text.slice(0, 8).toLowerCase() !== 'https://') return invalid()
  const start = text.indexOf('/', 8)
  const host = text.slice(8, start < 0 ? undefined : start).toLowerCase()
  if (!azureHost(host)) return invalid()
  const url = start < 0 ? '' : text.slice(start)
  const query = url.indexOf('?')
  const raw = query < 0 ? url : url.slice(0, query)
  const path = raw.endsWith('/') ? raw.slice(0, -1) : raw
  const origin = 'https://' + host
  if (!path && query < 0) return { origin, host, version: savedVersion || 'v1' }
  if (query < 0 && ['/openai/v1', '/openai/v1/chat/completions', '/openai/v1/responses'].includes(path)) {
    return { origin, host, version: 'v1' }
  }
  if (path.startsWith('/api/projects/') || path.includes('/agents')) return { error: tr('项目和智能体地址不能直接调用模型，请复制 Azure 资源的 OpenAI 地址。') }
  if (path === '/models' || path.startsWith('/models/')) return { error: tr('请将旧版模型推理地址换成资源的 /openai/v1 地址。') }
  if (path.startsWith('/anthropic/') || path.endsWith('/messages')) return { error: tr('第三方模型请使用支持 OpenAI Chat 的部署地址。') }
  const prefix = '/openai/deployments/'
  const suffix = '/chat/completions'
  if (!path.startsWith(prefix) || !path.endsWith(suffix)) return invalid()
  const deployment = path.slice(prefix.length, -suffix.length)
  if (!azureDeployment(deployment)) return invalid()
  if (query >= 0 && url.slice(query) !== '?api-version=' + classic) {
    return { error: tr('经典聊天地址只支持 api-version=2024-10-21，请核对地址参数。') }
  }
  return { origin, host, version: classic, deployment }
}

export function azureProtocols(binding) {
  return binding.version === 'v1' ? ['openai-chat', 'openai-responses'] : ['openai-chat']
}

export function azureSummary(host, deployment, protocols, identity) {
  return [host, deployment || tr('下一步填写部署名'), protocols.map(id =>
    id === 'openai-chat' ? 'Chat' : id === 'openai-responses' ? 'Responses' : id).join(' / '), identity || 'API Key'].join(' · ')
}
