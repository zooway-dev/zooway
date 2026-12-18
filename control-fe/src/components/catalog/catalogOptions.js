export const allProtocols = [
  'openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini', 'bedrock-converse', 'openai-batch',
  'openai-images', 'dashscope-image-sync', 'dashscope-image-async',
  'dashscope-video', 'dashscope-realtime', 'ark-images', 'ark-video', 'ark-system-one',
  'openai-embeddings', 'cohere-rerank', 'openai-audio-speech', 'openai-audio-transcription',
]

export const catalogEntityTabs = new Set(['publications', 'endpoints', 'models', 'providers', 'vendors'])

export const modelBadges = [
  { tag: 'recommended', alias: 'featured', label: '推荐', tone: 'badge-brand' },
  { tag: 'new', label: '新', action: '上新', tone: 'badge-ok' },
  { tag: 'hot', label: '热门', tone: 'badge-warn' },
]

// 只回显手动标签，近 30 天自动显示的「新」不写回模型。
export function modelBadgesFor(tags) {
  const selected = new Set((tags || []).map(tag => tag.trim().toLowerCase()))
  return modelBadges.filter(badge => selected.has(badge.tag) || selected.has(badge.alias))
}

export const guestPriceHintMap = {
  MIN: {
    short: '¥起 (MIN)',
    title: '前台游客展示：最低价（带「起」）',
    preview: '输入 ¥2.00 起 · 缓存命中 ¥0.50 起 · 输出 ¥8.00 起（每百万 tokens）',
    note: '取所有已启用且勾选“参与游客报价”渠道中的同币种最低刊例价。',
  },
  AVG: {
    short: '均价 (AVG)',
    title: '前台游客展示：渠道均价（带「平均」）',
    preview: '平均输入 ¥3.00 · 平均缓存命中 ¥0.65 · 平均输出 ¥10.00（每百万 tokens）',
    note: '取所有参与游客报价的不同渠道在该档刊例价的算术平均值。',
  },
  MAX: {
    short: '最高价 (MAX)',
    title: '前台游客展示：直接列最高价',
    preview: '输入 ¥4.00 · 缓存命中 ¥0.80 · 输出 ¥12.00（每百万 tokens）',
    note: '取所有参与游客报价渠道中的最高刊例价直接展示，避免低估预期。',
  },
  NONE: {
    short: '隐藏价格',
    title: '前台游客展示：隐藏价格',
    preview: '登录后查看报价',
    note: '游客可浏览模型说明与支持协议，但看不到价格区间。',
  },
}

export function toggleArrayItem(arr, value) {
  const idx = arr.indexOf(value)
  if (idx >= 0) arr.splice(idx, 1)
  else arr.push(value)
}
