// https://help.aliyun.com/zh/model-studio/regions/
// A dedicated workspace host is preferred. Only some regions also have a shared DashScope host.
export const bailianRegions = [
  { code: 'cn-beijing', name: '北京', shared: 'dashscope.aliyuncs.com' },
  { code: 'ap-southeast-1', name: '新加坡', shared: 'dashscope-intl.aliyuncs.com' },
  { code: 'cn-hongkong', name: '中国香港', shared: 'cn-hongkong.dashscope.aliyuncs.com' },
  { code: 'ap-northeast-1', name: '东京' },
  { code: 'eu-central-1', name: '法兰克福' },
  { code: 'us-east-1', name: '弗吉尼亚', shared: 'dashscope-us.aliyuncs.com' },
]

export function bailianOrigin(region, workspace) {
  const id = workspace.trim()
  if (!id) {
    if (!region.shared) throw new Error(`百炼${region.name}地域需要填写业务空间 ID`)
    return 'https://' + region.shared
  }
  if (id.length > 63 || id.startsWith('-') || id.endsWith('-') ||
      [...id].some(c => !'abcdefghijklmnopqrstuvwxyz0123456789-'.includes(c))) {
    throw new Error('请填写百炼业务空间 ID，只含小写字母、数字和中间的短横线，无需填写完整网址。')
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
  const previous = form.region
  if (!form.name || form.name === `阿里云百炼（${previous?.name}）`) {
    form.name = region ? `阿里云百炼（${region.name}）` : ''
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
