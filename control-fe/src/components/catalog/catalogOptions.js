import { tr } from '../../i18n/index.js'
export { containsModelSecret } from '../../utils/format.js'

export const allProtocols = [
  'openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini', 'bedrock-converse', 'openai-batch',
  'openai-images', 'dashscope-image-sync', 'dashscope-image-async',
  'dashscope-video', 'dashscope-realtime', 'ark-images', 'ark-video', 'ark-system-one',
  'openai-embeddings', 'cohere-rerank', 'openai-audio-speech', 'openai-audio-transcription',
]

export const protocolsByCategory = {
  chat: ['openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini', 'bedrock-converse', 'openai-batch', 'ark-system-one'],
  image: ['openai-images', 'dashscope-image-sync', 'dashscope-image-async', 'ark-images'],
  'image-generation': ['openai-images', 'dashscope-image-sync', 'dashscope-image-async', 'ark-images'],
  video: ['dashscope-video', 'ark-video'],
  'video-generation': ['dashscope-video', 'ark-video'],
  realtime: ['dashscope-realtime'],
  embedding: ['openai-embeddings'],
  rerank: ['cohere-rerank'],
  audio: ['openai-audio-speech', 'openai-audio-transcription'],
  'speech-to-text': ['openai-audio-transcription', 'openai-audio-speech'],
}

export function protocolsForCategory(category) {
  const key = String(category || '').trim().toLowerCase()
  return protocolsByCategory[key] || allProtocols
}

export function routeLabel(ep, providerName) {
  const batch = ep.batchOnly || (ep.protocols?.length === 1 && ep.protocols[0] === 'openai-batch')
  return [providerName || ep.providerName || ep.providerId, ep.upstreamModel || ep.modelId, batch && tr('批处理')]
    .filter(Boolean).join(' · ')
}

// Equal labels may represent routes with different credentials. Leave explicit
// bindings intact but require enough detail to distinguish a new choice.
export function repeatedLabels(rows, labelOf) {
  const seen = new Set()
  const repeated = new Set()
  for (const row of rows) {
    const label = labelOf(row)
    if (seen.has(label)) repeated.add(label)
    seen.add(label)
  }
  return repeated
}

export function defaultProtocolForModel(model, providerId = '') {
  const pool = protocolsForCategory(model?.category)
  const prov = String(providerId || '').toLowerCase()
  const cat = String(model?.category || '').trim().toLowerCase()
  if ((cat === 'video' || cat === 'video-generation' || cat === 'image' || cat === 'image-generation')) {
    if (prov.includes('ark') || prov.includes('volcengine')) {
      const ark = pool.find(pr => pr.startsWith('ark-'))
      if (ark) return ark
    }
    if (prov.includes('bailian') || prov.includes('dashscope')) {
      const ds = pool.find(pr => pr.startsWith('dashscope-'))
      if (ds) return ds
    }
  }
  if (cat === 'chat' && (prov.includes('google') || prov.includes('gemini')) && pool.includes('google-gemini')) {
    return 'google-gemini'
  }
  return pool[0] || 'openai-chat'
}

export const catalogEntityNames = {
  get publications() { return tr('公开模型') },
  get endpoints() { return tr('接入模型') },
  get models() { return tr('模型型号') },
  get providers() { return tr('供应商') },
  get vendors() { return tr('模型厂商') },
  get users() { return tr('用户') },
}

export const modelBadges = [
  { tag: 'recommended', alias: 'featured', get label() { return tr('推荐') }, tone: 'badge-brand' },
  { tag: 'new', get label() { return tr('新') }, get action() { return tr('上新') }, tone: 'badge-ok' },
  { tag: 'hot', get label() { return tr('热门') }, tone: 'badge-warn' },
]

// 只回显手动标签，近 30 天自动显示的「新」不写回模型。
export function modelBadgesFor(tags) {
  const selected = new Set((tags || []).map(tag => tag.trim().toLowerCase()))
  return modelBadges.filter(badge => selected.has(badge.tag) || selected.has(badge.alias))
}

export const guestPriceHintMap = {
  MIN: {
    get short() { return tr('最低价起') },
    get title() { return tr('前台游客展示：最低价（带「起」）') },
    get preview() { return tr('输入 ¥2.00 起 · 缓存命中 ¥0.50 起 · 输出 ¥8.00 起（每百万 tokens）') },
    get note() { return tr('取所有已启用且勾选「计入前台展示价」接入点中的同币种最低刊例价。') },
  },
  AVG: {
    get short() { return tr('均价') },
    get title() { return tr('前台游客展示：渠道均价（带「平均」）') },
    get preview() { return tr('平均输入 ¥3.00 · 平均缓存命中 ¥0.65 · 平均输出 ¥10.00（每百万 tokens）') },
    get note() { return tr('取所有勾选「计入前台展示价」的不同接入点在该档刊例价的算术平均值。') },
  },
  MAX: {
    get short() { return tr('最高价') },
    get title() { return tr('前台游客展示：直接列最高价') },
    get preview() { return tr('输入 ¥4.00 · 缓存命中 ¥0.80 · 输出 ¥12.00（每百万 tokens）') },
    get note() { return tr('取所有勾选「计入前台展示价」接入点中的最高刊例价直接展示，避免低估预期。') },
  },
  NONE: {
    get short() { return tr('隐藏价格') },
    get title() { return tr('前台游客展示：隐藏价格') },
    get preview() { return tr('登录后查看报价') },
    get note() { return tr('游客可浏览模型说明与支持协议，但看不到价格区间。') },
  },
}

export function toggleArrayItem(arr, value) {
  const idx = arr.indexOf(value)
  if (idx >= 0) arr.splice(idx, 1)
  else arr.push(value)
}
