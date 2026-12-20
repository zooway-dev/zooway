import { tr } from '../i18n/index.js'
// https://help.aliyun.com/zh/model-studio/regions/
// A dedicated workspace host is preferred. Only some regions also have a shared DashScope host.
export const bailianRegions = [
  { code: 'cn-beijing', get name() { return tr('北京') }, shared: 'dashscope.aliyuncs.com' },
  { code: 'ap-southeast-1', get name() { return tr('新加坡') }, shared: 'dashscope-intl.aliyuncs.com' },
  { code: 'cn-hongkong', get name() { return tr('中国香港') }, shared: 'cn-hongkong.dashscope.aliyuncs.com' },
  { code: 'ap-northeast-1', get name() { return tr('东京') } },
  { code: 'eu-central-1', get name() { return tr('法兰克福') } },
  { code: 'us-east-1', get name() { return tr('弗吉尼亚') }, shared: 'dashscope-us.aliyuncs.com' },
]

export function bailianOrigin(region, workspace) {
  const id = workspace.trim()
  if (!id) {
    if (!region.shared) throw new Error(tr('百炼{0}地域需要填写业务空间 ID', region.name))
    return 'https://' + region.shared
  }
  if (id.length > 63 || id.startsWith('-') || id.endsWith('-') ||
      [...id].some(c => !'abcdefghijklmnopqrstuvwxyz0123456789-'.includes(c))) {
    throw new Error(tr('请填写百炼业务空间 ID，只含小写字母、数字和中间的短横线，无需填写完整网址。'))
  }
  return `https://${id}.${region.code}.maas.aliyuncs.com`
}

export function bailianLocation(provider) {
  if (!provider.baseUrl) return null
  if (provider.id !== 'bailian-beijing' && !provider.id?.startsWith('bailian.')) return null
  const origin = provider.baseUrl.endsWith('/') ? provider.baseUrl.slice(0, -1) : provider.baseUrl
  for (const region of bailianRegions) {
    if (region.shared && origin === 'https://' + region.shared) return { region, workspace: '' }
    const suffix = '.' + region.code + '.maas.aliyuncs.com'
    if (!origin.startsWith('https://') || !origin.endsWith(suffix)) continue
    const workspace = origin.slice('https://'.length, -suffix.length)
    if (workspace && !workspace.includes('.') && !workspace.includes('/')) return { region, workspace }
  }
  return null
}

export function selectBailianRegion(form, region) {
  // Compare with the original suggestion, even if the UI language has changed.
  if (!form.name || form.name === form.suggestedName) {
    form.suggestedName = region ? tr('阿里云百炼（{0}）', region.name) : ''
    form.name = form.suggestedName
  }
  form.id = region ? 'bailian.' + region.code : ''
  form.region = region
  form.workspace = ''
  form.baseUrl = ''
  // Keys belong to one region. Do not carry even unsaved credentials into a different selection.
  form.apiKeyEnv = ''
  form.managedApiKey = ''
  form.credAction = region ? 'managed' : 'keep'
}
