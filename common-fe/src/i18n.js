// Shared locale bridge and dictionary for common-fe. Zero third-party imports
// so Node ESM tests and Vite builds both load without a separate node_modules.

let readLocale = () => 'zh-CN'

export function bindCommonLocale(reader) {
  readLocale = reader
}

export const locale = {
  get value() {
    return readLocale()
  },
}

// Only numbered slots in the source string are interpreted. Values such as
// model IDs, decimal strings, user input and upstream diagnostics stay literal.
export function interpolate(pattern, values) {
  if (!values?.length) return pattern
  let out = ''
  let start = 0
  for (let cursor = 0; cursor < pattern.length; cursor++) {
    if (pattern[cursor] !== '{') continue
    let end = cursor + 1
    while (pattern[end] >= '0' && pattern[end] <= '9') end++
    if (end === cursor + 1 || pattern[end] !== '}') continue
    const index = Number(pattern.slice(cursor + 1, end))
    if (index >= values.length) continue
    out += pattern.slice(start, cursor) + String(values[index] ?? '')
    start = end + 1
    cursor = end
  }
  return out + pattern.slice(start)
}

export const commonEnglish = {
  '上限单位': 'Limit unit',
  '换算后须为正整数 Token': 'The limit must be a whole, positive number of tokens.',
  '文件接口': 'File API',
  '批处理': 'Batch',
  '异步任务': 'Async task',
  '媒体批处理': 'Media batch',
  '对话': 'Chat',
  '消息': 'Messages',
  '响应': 'Responses',
  '实时语音': 'Realtime audio',
  '模型接口': 'Models API',
  '接口未记录': 'API not recorded',
  '今天': 'Today',
  '昨天': 'Yesterday',
  '前天至昨天': 'Previous two days',
  '本月': 'This month',
  '近 15 分钟': 'Last 15 min',
  '近 30 分钟': 'Last 30 min',
  '近 1 小时': 'Last hour',
  '近 6 小时': 'Last 6 hours',
  '近 24 小时': 'Last 24 hours',
  '近 72 小时': 'Last 72 hours',
  '近 3 天': 'Last 3 days',
  '近 7 天': 'Last 7 days',
  '近 30 天': 'Last 30 days',
  '近 90 天': 'Last 90 days',
  '未配置': 'Not configured',
  '免费': 'Free',
  '未知': 'Unknown',
  'LDAP 域账号': 'LDAP',
  'OIDC 单点登录': 'OIDC single sign-on',
  'GitHub 登录': 'GitHub sign-in',
  'Linux.do 登录': 'Linux.do sign-in',
  '飞书扫码': 'Scan with Feishu',
  '钉钉扫码': 'Scan with DingTalk',
  '企业微信扫码': 'Scan with WeCom',
  'OAuth2 登录': 'OAuth2 sign-in',
  '外部登录': 'External sign-in',
  '文本输入': 'Text input',
  '音频输入': 'Audio input',
  '文本输出': 'Text output',
  '音频输出': 'Audio output',
  '文本缓存命中': 'Text cache hit',
  '音频缓存命中': 'Audio cache hit',
  '视频输入图片': 'Image input for video',
  '视频输出 Token（含视频输入）': 'Video output tokens (video input)',
  '视频输出 Token（无视频输入）': 'Video output tokens (no video input)',
  '千问 1K 输入图片': 'Qwen 1K image input',
  '千问 2K 输入图片': 'Qwen 2K image input',
  '千问 1K 输出图片': 'Qwen 1K image output',
  '千问 2K 输出图片': 'Qwen 2K image output',
  '联网搜索': 'Web search',
  '输入图片': 'Image input',
  '输出图片': 'Image output',
  '生成视频': 'Video generation',
  '推理调用': 'Inference calls',
  '重排检索': 'Rerank searches',
  '语音合成': 'Speech synthesis',
  '音频转写': 'Audio transcription',
  '2K 分辨率': '2K resolution',
  '4K 分辨率': '4K resolution',
  '文/图生视频': 'Text/image to video',
  '含视频输入': 'With video input',
  '图片生成': 'Image generation',
  '图片编辑': 'Image editing',
  '720p 视频': '720p video',
  '1080p 视频': '1080p video',
  '视频时长': 'Video length',
  '语音输入': 'Voice input',
  '语音输出': 'Voice output',
  '语音合成字符': 'Speech characters',
  '弹性档': 'Flex',
  '快速档': 'Priority',
  '保障包': 'Reserved',
  '缓存命中': 'Cache hits',
  '未命中输入': 'Uncached input',
  '输出': 'Output',
  '缓存写入（5 分钟）': 'Cache writes (5 min)',
  '缓存写入（1 小时）': 'Cache writes (1h)',
  '易支付 (EPay)': 'EPay',
  '待支付': 'Pending',
  '已入账': 'Credited',
  '支付失败': 'Payment failed',
  '已过期': 'Expired',
  '尚未登记同币种个人预付钱包': 'No personal prepaid wallet in this currency',
  '已达返佣上限或比例为 0': 'Reward cap reached or rate is zero',
  '当前并发导出已满，请稍后重试。': 'Export capacity reached. Try again later.',
  '导出参数无效或导出行数超过 50,000 行，请缩小时间范围后重试。': 'Invalid export settings or more than 50,000 rows. Narrow the time range and retry.',
  '上一时间段': 'Previous period',
  '上限 {0} 天': 'Up to {0} days',
  '上限 {0} 小时': 'Up to {0} hours',
  '下一时间段': 'Next period',
  '全部': 'All',
  '共 0 条': '0 items',
  '共 {0} 条曲线（点击独显）': '{0} series (click to isolate)',
  '其他': 'Other',
  '合计': 'Total',
  '向前平移一个时间窗口': 'Move back one window',
  '向后平移一个时间窗口': 'Move forward one window',
  '均值': 'Average',
  '峰值': 'Peak',
  '应用时间范围': 'Apply range',
  '开始时间 (From)': 'From',
  '开始时间必须早于结束时间': 'Start time must precede end time.',
  '快速相对区间': 'Relative ranges',
  '悬停节点查看精确读数（空档代表缺失/未知）': 'Hover over a point for exact values. Gaps indicate missing or unknown data.',
  '时间跨度不能超过 {0} 天（当前 {1} 天）': 'Maximum range is {0} days (currently {1} days).',
  '时间跨度不能超过 {0} 小时（当前 {1} 小时）': 'Maximum range is {0} hours (currently {1} hours).',
  '暂无占比数据': 'No breakdown available',
  '曲线名称': 'Series',
  '条': 'total',
  '查看说明': 'Show details',
  '点击独显或还原 {0}': 'Show only {0} or restore all',
  '第 {0}–{1} 条，共': '{0}–{1} of',
  '筛 {0} 条曲线…': 'Filter {0} series…',
  '结束时间 (To)': 'To',
  '绝对时间范围': 'Absolute range',
  '该接口暂仅支持相对时间范围。': 'This live API supports relative ranges only.',
  '请填写完整的开始与结束时间': 'Enter both start and end times.',
  '跨度 {0} 天 · {1}': '{0} d · {1}',
  '跨度 {0} 小时 · {1}': '{0} h · {1}',
}

export function tr(source, ...values) {
  const pattern = locale.value === 'en' ? commonEnglish[source] ?? source : source
  return interpolate(pattern, values)
}
