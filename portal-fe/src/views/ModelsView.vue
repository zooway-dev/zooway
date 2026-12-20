<script setup>
import { locale, tr } from '../i18n/index.js'
import LanguageSwitch from '../components/LanguageSwitch.vue'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import {
  ArrowLeftRight,
  AudioLines,
  Check,
  Copy,
  Film,
  Image as ImageIcon,
  KeyRound,
  Layers,
  Loader2,
  LockKeyhole,
  MessageSquare,
  RotateCcw,
  Search,
  SlidersHorizontal,
  Sparkles,
  Terminal,
  X,
} from 'lucide-vue-next'
import { modelQuote } from '../utils/modelQuote.js'
import { modelBadge } from '../utils/modelPromotion.js'
import ContextTip from '../components/ContextTip.vue'
import VendorLogo from '../components/VendorLogo.vue'
import { formatInt, portalApi, session } from '../api/client.js'
import {
  emptyModelReason,
  formatDateInput,
  formatDiscountLabel,
  isEpochDate,
  resolveModelApiUrls,
} from '../utils/format.js'

const props = defineProps({
  team: { type: Object, default: null },
})
const emit = defineEmits(['toast', 'login', 'navigate', 'open-playground'])

// 视角仅影响本页的目录请求，其他页面仍使用会话中选定的团队。
const catalogOperator = computed(() => session.user?.catalogOperator === true)
const showAll = ref(false)
const siteView = computed(() => catalogOperator.value && (!props.team || showAll.value))
const directoryTeam = computed(() => siteView.value ? null : props.team)
const privatePriceHint = computed(() => tr('私有签约模型 · 未公开报价'))
const conversionRequirement = computed(() => tr('请在团队设置和 API Key 上同时开启协议转换。'))
const BATCH_SIZE = 12
const BATCH_PROTOCOL = 'openai-batch'
const loading = ref(false)
const loadingMore = ref(false)
const error = ref('')
const showMobileFilters = ref(false)
const items = ref([])
const total = ref(0)
const facets = ref(null)
const nextPage = ref(0)
const today = ref(formatDateInput(new Date(), session.timeZone))
const sentinelRef = ref(null)
let observer = null
let loadSeq = 0

const hasMore = computed(() => items.value.length < total.value)

const filter = reactive({
  q: '',
  category: '',
  vendorIds: [],
  capabilities: [],
  modalities: [],
  protocols: [],
  minContext: '',
  sort: 'recommended',
})

const selected = ref(null)
const detailDialog = ref(null)
const detailCodeTab = ref('chat')
const copiedModel = ref('')
let modelCopyTimer
const copiedCode = ref(false)
const apiUrls = computed(() => resolveModelApiUrls(session.modelApiBase))

const categoryOptions = [
  { value: '', get label() { return tr('全部模型') }, icon: Sparkles },
  { value: 'chat', get label() { return tr('对话与推理') }, icon: MessageSquare },
  { value: 'batch', get label() { return tr('离线 Batch') }, icon: Layers },
  { value: 'image', get label() { return tr('图像生成') }, icon: ImageIcon },
  { value: 'video', get label() { return tr('视频生成') }, icon: Film },
  { value: 'realtime', get label() { return tr('实时语音') }, icon: AudioLines },
  { value: 'embedding', get label() { return tr('向量嵌入') }, icon: Sparkles },
  { value: 'rerank', get label() { return tr('重排模型') }, icon: Sparkles },
  { value: 'audio', get label() { return tr('音频处理') }, icon: AudioLines },
]

const capabilityMeta = [
  { id: 'reasoning', get label() { return tr('深度思考') } },
  { id: 'tool-calling', get label() { return tr('工具调用') } },
  { id: 'vision', get label() { return tr('视觉理解') } },
  { id: 'prompt-caching', get label() { return tr('Prompt 缓存') } },
  { id: 'async-task', get label() { return tr('异步任务') } },
  { id: 'realtime-websocket', get label() { return tr('实时语音 WS') } },
]

const modalityMeta = [
  { id: 'text', get label() { return tr('文本') } },
  { id: 'image', get label() { return tr('图像') } },
  { id: 'audio', get label() { return tr('音频') } },
  { id: 'video', get label() { return tr('视频') } },
]

const protocolMeta = [
  { id: 'openai-chat', label: 'OpenAI Chat' },
  { id: 'openai-responses', label: 'Responses' },
  { id: 'anthropic-messages', label: 'Messages' },
  { id: 'google-gemini', label: 'Gemini Native' },
  { id: 'bedrock-converse', label: 'Bedrock Converse' },
  { id: 'openai-batch', label: 'Batch' },
  { id: 'openai-images', label: 'Images' },
  { id: 'ark-images', get label() { return tr('方舟图像') } },
  { id: 'dashscope-video', get label() { return tr('百炼视频') } },
  { id: 'ark-video', get label() { return tr('方舟视频') } },
  { id: 'dashscope-realtime', label: 'Realtime' },
  { id: 'openai-embeddings', label: 'Embeddings' },
  { id: 'cohere-rerank', label: 'Rerank' },
  { id: 'openai-audio-speech', get label() { return tr('TTS 语音') } },
  { id: 'openai-audio-transcription', get label() { return tr('STT 转写') } },
]

const contextOptions = [
  { value: '', get label() { return tr('不限') } },
  { value: '131072', get label() { return tr('128K 以上') } },
  { value: '262144', get label() { return tr('256K 以上') } },
]

const facetVendors = computed(() => {
  if (facets.value?.vendors?.length) return facets.value.vendors
  const map = new Map()
  for (const item of items.value || []) {
    if (item.vendor?.id && !map.has(item.vendor.id)) {
      map.set(item.vendor.id, { id: item.vendor.id, name: item.vendor.name || item.vendor.id, logoUrl: item.vendor.logoUrl, count: 1 })
    }
  }
  return Array.from(map.values())
})

const activeFilterChips = computed(() => {
  const chips = []
  if (filter.category) {
    const c = categoryOptions.find(x => x.value === filter.category)
    chips.push({ key: 'category', value: filter.category, label: tr('分类：{0}', [c?.label || filter.category]) })
  }
  for (const vid of filter.vendorIds) {
    const v = facetVendors.value.find(x => x.id === vid)
    chips.push({ key: 'vendorIds', value: vid, label: tr('厂商：{0}', [v?.name || vid]) })
  }
  for (const cap of filter.capabilities) {
    const c = capabilityMeta.find(x => x.id === cap)
    chips.push({ key: 'capabilities', value: cap, label: tr('能力：{0}', [c?.label || cap]) })
  }
  for (const mod of filter.modalities) {
    const m = modalityMeta.find(x => x.id === mod)
    chips.push({ key: 'modalities', value: mod, label: tr('输入：{0}', [m?.label || mod]) })
  }
  for (const pr of filter.protocols) {
    const p = protocolMeta.find(x => x.id === pr)
    chips.push({ key: 'protocols', value: pr, label: tr('协议：{0}', [p?.label || pr]) })
  }
  if (filter.minContext) {
    const ctx = contextOptions.find(x => x.value === filter.minContext)
    chips.push({ key: 'minContext', value: filter.minContext, label: tr('上下文：{0}', [ctx?.label || filter.minContext]) })
  }
  return chips
})

function toggleArr(arr, val) {
  const idx = arr.indexOf(val)
  if (idx >= 0) arr.splice(idx, 1)
  else arr.push(val)
  reloadFromStart()
}

function removeChip(chip) {
  if (chip.key === 'category') filter.category = ''
  else if (chip.key === 'minContext') filter.minContext = ''
  else {
    const arr = filter[chip.key]
    const idx = arr.indexOf(chip.value)
    if (idx >= 0) arr.splice(idx, 1)
  }
  reloadFromStart()
}

function resetFilters() {
  filter.q = ''
  filter.category = ''
  filter.vendorIds.splice(0)
  filter.capabilities.splice(0)
  filter.modalities.splice(0)
  filter.protocols.splice(0)
  filter.minContext = ''
  filter.sort = 'recommended'
  return reloadFromStart()
}

async function fetchBatch(pageIdx, append) {
  const seq = ++loadSeq
  if (append) loadingMore.value = true
  else loading.value = true
  error.value = ''
  try {
    // 离线是同一公开模型的另一种交付方式，目录仍按原型号分页。
    const batchOnly = filter.category === 'batch'
    const res = await portalApi.listModels(
      {
        q: filter.q,
        category: batchOnly ? '' : filter.category,
        vendorIds: [...filter.vendorIds],
        capabilities: [...filter.capabilities],
        modalities: [...filter.modalities],
        protocols: batchOnly ? [BATCH_PROTOCOL] : [...filter.protocols],
        minContext: filter.minContext,
        sort: filter.sort,
        page: pageIdx,
        size: BATCH_SIZE,
      },
      directoryTeam.value?.id || null,
    )
    if (seq !== loadSeq) return
    today.value = formatDateInput(new Date(), session.timeZone)
    const batch = res.items || []
    if (append) {
      const seen = new Set(items.value.map(x => x.publicModel))
      for (const m of batch) {
        if (!seen.has(m.publicModel)) items.value.push(m)
      }
    } else {
      items.value = batch
    }
    total.value = Number(res.total ?? items.value.length)
    if (res.facets) facets.value = res.facets
    nextPage.value = pageIdx + 1
  } catch (e) {
    if (seq === loadSeq) error.value = e.message
  } finally {
    if (seq === loadSeq) {
      loading.value = false
      loadingMore.value = false
      await nextTick()
      checkAndFillViewport()
    }
  }
}

function reloadFromStart() {
  nextPage.value = 0
  return fetchBatch(0, false)
}

function loadMore() {
  if (loading.value || loadingMore.value || !hasMore.value) return
  fetchBatch(nextPage.value, true)
}

function checkAndFillViewport() {
  if (loading.value || loadingMore.value || !hasMore.value || !sentinelRef.value) return
  const rect = sentinelRef.value.getBoundingClientRect()
  if (rect.top <= window.innerHeight + 240) {
    loadMore()
  }
}

function capLabel(id) {
  return capabilityMeta.find(c => c.id === id)?.label || id
}

function categoryLabel(cat) {
  return categoryOptions.find(c => c.value === cat)?.label || cat
}

function formatDiscount(raw) {
  return formatDiscountLabel(raw)
}

function tokenLimit(value) {
  if (value == null || value === '' || value < 0) return '—'
  if (value >= 1_000_000 && value % 1_000_000 === 0) return `${value / 1_000_000}M`
  if (value >= 1_048_576 && value % 1_048_576 === 0) return `${value / 1_048_576}M`
  return value > 0 && value % 1024 === 0 ? `${value / 1024}K` : formatInt(value)
}

function modalityLabels(values) {
  const labels = modalityMeta.filter(m => values?.includes(m.id)).map(m => m.label)
  return labels.join(tr('、')) || '—'
}

function contextLimits(item) {
  const input = tokenLimit(item.contextWindow)
  const output = tokenLimit(item.maxOutputTokens)
  return input === '—' && output === '—' ? '—' : `${input} / ${output}`
}

function displayReleaseDate(item) {
  if (!item) return '—'
  if (item.releaseDate && !isEpochDate(item.releaseDate)) return item.releaseDate
  if (item.releaseMonth) return item.releaseMonth
  return item.version || '—'
}

function cardFeatureTags(item) {
  const tags = []
  if (item.contextWindow > 0) tags.push(tr('{0} 上下文', [tokenLimit(item.contextWindow)]))
  for (const c of item.capabilities || []) {
    if (c === 'streaming') continue
    const found = capabilityMeta.find(m => m.id === c)
    if (found) tags.push(found.label)
  }
  return tags
}

function hasProtocolConversion(item) {
  return (item?.protocolSupport || []).some(ps => ps.mode === 'converted' || ps.mode === 'mixed')
}

function protocolModeLabel(mode) {
  if (mode === 'native') return tr('原生')
  if (mode === 'mixed') return tr('原生 + 转换')
  if (mode === 'converted') return tr('协议转换')
  return mode || tr('原生')
}

function protocolModeClass(mode) {
  if (mode === 'native') return 'badge-ok'
  if (mode === 'mixed') return 'badge-brand'
  if (mode === 'converted') return 'badge-warn'
  return ''
}

function modelCards(model) {
  if (!model.protocols?.includes(BATCH_PROTOCOL)) return [model]
  const cards = []
  const online = model.protocols.filter(protocol => protocol !== BATCH_PROTOCOL)
  if (online.length) cards.push({
    ...model,
    protocols: online,
    protocolSupport: model.protocolSupport?.filter(ps => ps.protocol !== BATCH_PROTOCOL),
    capabilities: model.capabilities?.filter(c => c !== 'batch'),
  })
  // 未授权时不从混合模型的实时价推导离线报价。纯 Batch 沿用主报价。
  const price = model.batchPrice ?? (online.length ? null : model.price)
  // 全站只读视角仍展示没有公开报价的纯离线发布，不从在线渠道推断 Batch 授权。
  if (price || (siteView.value && !online.length)) cards.push({
    ...model,
    category: 'batch',
    displayName: tr('{0} · 离线 Batch', [model.displayName || model.publicModel]),
    description: tr('上传 JSONL 文件，异步处理同一模型的多条请求。'),
    protocols: [BATCH_PROTOCOL],
    protocolSupport: model.protocolSupport?.filter(ps => ps.protocol === BATCH_PROTOCOL),
    capabilities: model.capabilities?.filter(c => c !== 'batch' && c !== 'streaming'),
    price,
  })
  return cards
}

const pricedItems = computed(() => items.value.flatMap(modelCards)
  .filter(item => !filter.category || item.category === filter.category)
  .filter(item => !filter.protocols.length || filter.protocols.some(p => item.protocols?.includes(p)))
  .map(item => ({
    item,
    quote: modelQuote(item, directoryTeam.value),
    badge: modelBadge(item, today.value),
    features: cardFeatureTags(item),
  })))

// 目录总数按模型名统计。离线协议数量包含未授权渠道，仅在已加载完的结果中数离线卡。
const visibleCount = computed(() => hasMore.value ? total.value : new Set(pricedItems.value.map(row => row.item.publicModel)).size)
function categoryCount(category) {
  if (!category) return facets.value?.totalVisible ?? total.value
  if (category !== 'batch') return facets.value?.categories?.[category] ?? 0
  if (hasMore.value || (filter.category && filter.category !== 'batch')) return null
  return pricedItems.value.filter(row => row.item.category === 'batch').length
}
const selectedQuote = computed(() => modelQuote(selected.value, directoryTeam.value))
const selectedBadge = computed(() => selected.value && modelBadge(selected.value, today.value))
const selectedPriceTables = computed(() => selectedQuote.value?.tables || [])
const retrying = ref(new Set())

async function retryPrice(item, warnMissingPrice = true) {
  // 按视角隔离请求。切回原团队后，之前发出的详情也不能覆盖新结果。
  const pending = retrying.value
  if (pending.has(item.publicModel)) return
  pending.add(item.publicModel)
  const teamId = directoryTeam.value?.id ?? null
  try {
    const fresh = await portalApi.getModelDetail(item.publicModel, teamId)
    if (pending !== retrying.value) return
    const index = items.value.findIndex(m => m.publicModel === item.publicModel)
    if (index >= 0) items.value[index] = fresh
    const card = modelCards(fresh).find(row => row.category === item.category)
    if (selected.value?.publicModel === item.publicModel && selected.value.category === item.category) {
      if (!card) closeDetail()
      selected.value = card
    }
    if (warnMissingPrice && !modelQuote(card, directoryTeam.value)) emit('toast', tr('暂未获取到可用报价，请稍后重试。'), 'warn')
  } catch (e) {
    if (pending === retrying.value) emit('toast', e.message, 'danger')
  } finally {
    pending.delete(item.publicModel)
  }
}

function modeLabel(mode) {
  const map = {
    FIXED: tr('固定参考价'),
    FIXED_LIST: tr('固定对客刊例价'),
    ENDPOINT_LIST: tr('随实际交付渠道计价'),
    CONTRACT_NET: tr('合同协议净价'),
    MIN: tr('最低价参考（起）'),
    AVG: tr('渠道均价参考'),
    MAX: tr('渠道最高价参考'),
  }
  return map[mode] || mode || tr('未配置')
}

const detailCodeTabs = computed(() => {
  const m = selected.value
  if (!m) return []
  const protos = new Set(m.protocols || [])
  const tabs = []
  if (protos.has('openai-chat')) tabs.push({ id: 'chat', label: 'Chat' })
  if (protos.has('openai-responses')) tabs.push({ id: 'responses', label: 'Responses' })
  if (protos.has('anthropic-messages')) tabs.push({ id: 'messages', label: 'Messages' })
  if (protos.has('google-gemini')) tabs.push({ id: 'gemini', label: 'Gemini Native' })
  if (protos.has('openai-batch')) tabs.push({ id: 'batch', label: 'Batch' })
  if (protos.has('openai-chat') || protos.has('openai-responses')) tabs.push({ id: 'openai-sdk', label: 'OpenAI SDK' })
  if (protos.has('openai-images') || protos.has('ark-images')) tabs.push({ id: 'images', label: 'Images' })
  if (protos.has('dashscope-image-sync') || protos.has('dashscope-image-async')) tabs.push({ id: 'media-image', label: tr('异步生图/编辑') })
  if (protos.has('dashscope-video') || protos.has('ark-video')) tabs.push({ id: 'video', label: 'Video' })
  if (protos.has('dashscope-realtime')) tabs.push({ id: 'realtime', label: 'Realtime WS' })

  if (!tabs.length) {
    if (m.category === 'image') tabs.push({ id: 'images', label: 'Images' })
    else if (m.category === 'video') tabs.push({ id: 'video', label: 'Video' })
    else if (m.category === 'realtime') tabs.push({ id: 'realtime', label: 'Realtime WS' })
    else tabs.push({ id: 'chat', label: 'Chat' })
  }
  return tabs
})

const detailSnippet = computed(() => {
  const m = selected.value
  if (!m) return ''
  const id = m.publicModel
  const tab = detailCodeTab.value
  const urls = apiUrls.value
  if (tab === 'responses') {
    return `curl ${urls.responses} \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${id}",
    "input": "${tr('你好，请做个简短介绍')}",
    "stream": true
  }'`
  }
  if (tab === 'messages') {
    return `curl ${urls.messages} \\
  -H "x-api-key: $ZOOWAY_API_KEY" \\
  -H "anthropic-version: 2023-06-01" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${id}",
    "max_tokens": 1024,
    "messages": [{ "role": "user", "content": "${tr('你好')}" }]
  }'`
  }
  if (tab === 'gemini') {
    return `# ${tr('原生 Gemini 协议（支持 x-goog-api-key 或 Authorization: Bearer）')}
curl "${urls.geminiModels}/${id}:streamGenerateContent?alt=sse" \\
  -H "x-goog-api-key: $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "contents": [{ "role": "user", "parts": [{ "text": "${tr('你好，请做个简短介绍')}" }] }]
  }'`
  }
  if (tab === 'batch') {
    return `# 1. ${tr('上传 JSONL 输入文件（每行请求体指定 "model": "{0}"）', [id])}
curl ${urls.v1}/files \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -F "purpose=batch" -F "file=@tasks.jsonl"

# 2. ${tr('创建 Batch 离线任务')}
curl ${urls.v1}/batches \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "input_file_id": "file-xxxx",
    "endpoint": "/v1/chat/completions",
    "completion_window": "24h"
  }'`
  }
  if (tab === 'openai-sdk') {
    const usesResponses = !(m.protocols || []).includes('openai-chat') && (m.protocols || []).includes('openai-responses')
    return usesResponses
      ? `import OpenAI from 'openai'

const client = new OpenAI({
  baseURL: '${urls.v1}',
  apiKey: process.env.ZOOWAY_API_KEY,
})

const res = await client.responses.create({
  model: '${id}',
  input: '${tr('你好，请做个简短介绍')}',
})`
      : `import OpenAI from 'openai'

const client = new OpenAI({
  baseURL: '${urls.v1}',
  apiKey: process.env.ZOOWAY_API_KEY,
})

// ${tr('同时支持 client.chat.completions.create 与 client.responses.create')}
const res = await client.responses.create({
  model: '${id}',
  input: '${tr('你好，请做个简短介绍')}',
})`
  }
  if (tab === 'images') {
    const url = m.protocols?.includes('ark-images') && !m.protocols?.includes('openai-images')
      ? `${urls.root}api/v3/images/generations`
      : urls.images
    return `curl ${url} \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${id}",
    "prompt": "${tr('极简苹果风格的玻璃质感产品静物摄影，柔和自然光')}",
    "size": "1024x1024",
    "n": 1
  }'`
  }
  if (tab === 'media-image') {
    return `curl ${urls.root}api/v1/services/aigc/${m.protocols?.includes('dashscope-image-async') ? 'image-generation/generation' : 'multimodal-generation/generation'} \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${id}",
    "prompt": "${tr('将背景替换为清晨薄雾森林，保留主体质感')}",
    "size": "1024*1024"
  }'`
  }
  if (tab === 'video') {
    const ark = m.protocols?.includes('ark-video') && !m.protocols?.includes('dashscope-video')
    const url = ark ? urls.arkVideo : urls.dashscopeVideo
    const prompt = tr('清晨海面微光荡漾，航拍镜头缓慢推进')
    // DashScope prepaid requests inherit the resolution approved for the selected endpoint.
    const body = ark
      ? { model: id, prompt, duration: 5, resolution: '1080p' }
      : { model: id, input: { prompt }, parameters: { duration: 5 } }
    return `curl ${url} \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '${JSON.stringify(body, null, 2).replaceAll("'", "'\\''")}'`
  }
  if (tab === 'realtime') {
    return `// ${tr('WebSocket 双向实时语音连接')}
const ws = new WebSocket(
  '${urls.realtimeWs}?model=${id}',
  ['realtime', 'openai-insecure-api-key.' + process.env.ZOOWAY_API_KEY]
)`
  }
  return `curl ${urls.chatCompletions} \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": "${id}",
    "stream": true,
    "stream_options": { "include_usage": true },
    "messages": [{ "role": "user", "content": "${tr('你好')}" }]
  }'`
})

function openDetail(item) {
  selected.value = item
  detailCodeTab.value = detailCodeTabs.value[0]?.id || 'chat'
  copiedCode.value = false
  detailDialog.value?.showModal()
}

function closeDetail() {
  detailDialog.value?.close()
}

function trySelectedModel() {
  const publicModel = selected.value.publicModel
  closeDetail()
  emit('open-playground', { publicModel })
}

async function copyModelId(id) {
  try {
    await navigator.clipboard.writeText(id)
    copiedModel.value = id
    emit('toast', tr('已复制模型名 {0}', [id]))
    clearTimeout(modelCopyTimer)
    modelCopyTimer = setTimeout(() => { copiedModel.value = '' }, 1600)
  } catch {
    copiedModel.value = ''
    emit('toast', tr('复制失败'), 'warn')
  }
}

async function copyDetailSnippet() {
  try {
    await navigator.clipboard.writeText(detailSnippet.value)
    copiedCode.value = true
    emit('toast', tr('示例代码已复制'))
    setTimeout(() => { copiedCode.value = false }, 1600)
  } catch {
    emit('toast', tr('复制失败'), 'warn')
  }
}

function setupObserver() {
  if (observer) observer.disconnect()
  if (!sentinelRef.value || typeof IntersectionObserver === 'undefined') return
  observer = new IntersectionObserver(
    (entries) => {
      if (entries.some(e => e.isIntersecting)) loadMore()
    },
    { rootMargin: '240px 0px' },
  )
  observer.observe(sentinelRef.value)
  checkAndFillViewport()
}

onMounted(() => {
  window.addEventListener('scroll', checkAndFillViewport, { passive: true })
  window.addEventListener('resize', checkAndFillViewport, { passive: true })
  reloadFromStart()
  setupObserver()
})
onBeforeUnmount(() => {
  clearTimeout(modelCopyTimer)
  if (observer) observer.disconnect()
  window.removeEventListener('scroll', checkAndFillViewport)
  window.removeEventListener('resize', checkAndFillViewport)
})
watch(sentinelRef, setupObserver)

watch(locale, () => {
  copiedCode.value = false
  // The server localizes vendor facets, search results and detail fields independently.
  // A previous-language quote must not overwrite the new result.
  retrying.value = new Set()
  if (selected.value && detailDialog.value?.open) retryPrice(selected.value, false)
  reloadFromStart()
})

function resetDirectory() {
  closeDetail()
  selected.value = null
  retrying.value = new Set()
  items.value = []
  facets.value = null
  total.value = 0
  return resetFilters()
}

function switchScope(all) {
  if (!catalogOperator.value || !props.team || all === showAll.value) return
  showAll.value = all
  return resetDirectory()
}

// 无团队的用户登录、退出和撤权时，teamId 可能始终为空。
watch([() => props.team?.id, () => session.mode, () => session.token, () => session.user?.id, catalogOperator], () => {
  showAll.value = false
  resetDirectory()
})
</script>

<template>
  <div class="market-root">
    <!-- Top Hero / Context Bar -->
    <div class="page-head market-head">
      <div>
        <h1>{{ tr('模型广场') }}</h1>
        <p v-if="siteView">{{ tr('你拥有模型管理权限，可查看全站已上架模型，包括私有签约模型。') }}</p>
        <p v-else-if="directoryTeam"> {{ tr('已为') }} <strong>{{ directoryTeam.name }}</strong> {{ tr('展示授权模型与实时签约价') }} <template v-if="directoryTeam.discount && Number(directoryTeam.discount) < 1">{{ tr('（当前客户组 {0} 折）', [formatDiscount(directoryTeam.discount)]) }}</template>
        </p>
        <p v-else>{{ tr('当前显示公开参考价，登录后可查看所在团队的适用单价并在线体验对话模型。') }}</p>
      </div>
      <div v-if="directoryTeam" style="display: flex; gap: 8px; align-items: center">
        <button class="btn" type="button" @click="emit('navigate', 'keys')">
          <KeyRound :size="14" :stroke-width="1.8" />
          <span>API Keys</span>
        </button>
      </div>
    </div>

    <!-- Main 2-Column Marketplace Layout (Faceted Sidebar + Grid) -->
    <div class="market-layout">
      <!-- Left Faceted Filter Rail -->
      <aside class="card facet-rail" :class="{ open: showMobileFilters }">
        <div class="facet-head">
          <span class="facet-head-title">
            <SlidersHorizontal :size="14" :stroke-width="1.8" />
            <span>{{ tr('多维筛选') }}</span>
            <span v-if="activeFilterChips.length" class="facet-badge num">{{ activeFilterChips.length }}</span>
          </span>
          <button
            v-if="activeFilterChips.length || filter.q"
            class="btn btn-ghost btn-sm"
            type="button"
            style="height: 24px; padding: 0 7px; font-size: 11.5px"
            @click="resetFilters"
          >
            <RotateCcw :size="11.5" />
            <span>{{ tr('重置') }}</span>
          </button>
        </div>

        <div class="facet-body">
          <!-- Category -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('模型分类') }}</div>
            <div class="facet-list">
              <button
                v-for="cat in categoryOptions"
                :key="cat.value || 'all'"
                type="button"
                class="facet-row"
                :class="{ active: filter.category === cat.value }"
                @click="filter.category = cat.value; reloadFromStart()"
              >
                <span class="facet-row-left">
                  <component :is="cat.icon" :size="14" :stroke-width="1.75" />
                  <span>{{ cat.label }}</span>
                </span>
                <span class="facet-count num">
                  {{ categoryCount(cat.value) }}
                </span>
              </button>
            </div>
          </div>

          <!-- Vendors with real VendorLogo -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('模型厂商') }}</div>
            <div v-if="facetVendors.length" class="facet-list">
              <button
                v-for="v in facetVendors"
                :key="v.id"
                type="button"
                class="facet-row"
                :class="{ active: filter.vendorIds.includes(v.id) }"
                @click="toggleArr(filter.vendorIds, v.id)"
              >
                <span class="facet-row-left">
                  <VendorLogo :vendor-id="v.id" :vendor-name="v.name" :logo-url="v.logoUrl" :size="18" />
                  <span>{{ v.name }}</span>
                </span>
                <span class="facet-count num">{{ v.count }}</span>
              </button>
            </div>
            <div v-else class="sub" style="padding: 2px 4px">{{ tr('暂无已发布厂商') }}</div>
          </div>

          <!-- Capabilities -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('核心能力') }}</div>
            <div class="facet-chips">
              <button
                v-for="cap in capabilityMeta"
                :key="cap.id"
                type="button"
                class="facet-chip"
                :class="{ active: filter.capabilities.includes(cap.id) }"
                @click="toggleArr(filter.capabilities, cap.id)"
              >
                <span>{{ cap.label }}</span>
                <span v-if="facets?.capabilities?.[cap.id]" class="chip-n num">{{ facets.capabilities[cap.id] }}</span>
              </button>
            </div>
          </div>

          <!-- Context Window -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('上下文窗口') }}</div>
            <div class="facet-chips">
              <button
                v-for="ctx in contextOptions"
                :key="ctx.value || 'any'"
                type="button"
                class="facet-chip"
                :class="{ active: filter.minContext === ctx.value }"
                @click="filter.minContext = ctx.value; reloadFromStart()"
              >
                {{ ctx.label }}
              </button>
            </div>
          </div>

          <!-- Input Modalities -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('输入模态') }}</div>
            <div class="facet-chips">
              <button
                v-for="mod in modalityMeta"
                :key="mod.id"
                type="button"
                class="facet-chip"
                :class="{ active: filter.modalities.includes(mod.id) }"
                @click="toggleArr(filter.modalities, mod.id)"
              >
                {{ mod.label }}
              </button>
            </div>
          </div>

          <!-- Protocols -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('开放协议') }}</div>
            <div class="facet-chips">
              <button
                v-for="pr in protocolMeta"
                :key="pr.id"
                type="button"
                class="facet-chip"
                :class="{ active: filter.protocols.includes(pr.id) }"
                @click="toggleArr(filter.protocols, pr.id)"
              >
                {{ pr.label }}
              </button>
            </div>
          </div>
        </div>
      </aside>

      <!-- Right Main Content -->
      <div class="market-main">
        <!-- Toolbar -->
        <div class="market-toolbar">
          <div class="toolbar-left">
            <button class="btn mobile-filter-btn" type="button" @click="showMobileFilters = !showMobileFilters">
              <SlidersHorizontal :size="14" />
              <span>{{ tr('筛选') }}</span>
            </button>
            <div class="search-field market-search">
              <Search :size="14" :stroke-width="1.8" class="search-icon" />
              <input
                v-model="filter.q"
                class="input search-input"
                :placeholder="tr('搜索模型名称、Model ID、厂商或协议…')"
                @input="reloadFromStart()"
              />
              <button v-if="filter.q" type="button" class="clear-x" :aria-label="tr('清除搜索')" @click="filter.q = ''; reloadFromStart()">
                <X :size="13" />
              </button>
            </div>
            <span class="result-count num">{{ tr('模型数') }} <strong>{{ visibleCount }}</strong></span>
          </div>

          <div v-if="catalogOperator && team" class="tabs" role="group" :aria-label="tr('模型可见范围')">
            <button type="button" class="tab-btn" :class="{ active: !siteView }" :aria-pressed="!siteView" @click="switchScope(false)">{{ tr('当前团队') }}</button>
            <button type="button" class="tab-btn" :class="{ active: siteView }" :aria-pressed="siteView" @click="switchScope(true)">{{ tr('全站全部模型') }}</button>
          </div>
          <select v-model="filter.sort" class="select" style="width: 150px" :aria-label="tr('排序方式')" @change="reloadFromStart()">
            <option value="recommended">{{ tr('综合推荐') }}</option>
            <option value="newest">{{ tr('最新发布') }}</option>
            <option value="price_asc">{{ tr('输入单价由低到高') }}</option>
            <option value="context_desc">{{ tr('上下文由大到小') }}</option>
          </select>
        </div>

        <!-- Active Filter Chips -->
        <div v-if="activeFilterChips.length" class="active-chips-bar">
          <span v-for="chip in activeFilterChips" :key="`${chip.key}-${chip.value}`" class="active-chip">
            <span>{{ chip.label }}</span>
            <button type="button" :aria-label="tr('移除筛选')" @click="removeChip(chip)"><X :size="11.5" /></button>
          </span>
          <button class="btn btn-ghost btn-sm" type="button" style="height: 24px; font-size: 11.5px" @click="resetFilters">{{ tr('清空全部') }}</button>
        </div>

        <p v-if="error" class="alert alert-danger" role="alert">{{ error }}</p>

        <!-- Grid View (Infinite Scroll) -->
        <template v-if="pricedItems.length || hasMore">
          <div class="model-grid">
            <article v-for="{ item, quote, badge, features } in pricedItems" :key="`${item.category}:${item.publicModel}`" class="card model-card" @click="openDetail(item)">
              <div class="mc-head">
                <span v-if="item.guestVisible === false" class="badge private-badge"><LockKeyhole :size="11" aria-hidden="true" />{{ tr('私有') }}</span>
                <VendorLogo :model="item" :vendor-id="item.vendor?.id" :vendor-name="item.vendor?.name" :logo-url="item.vendor?.logoUrl" :size="34" />
                <div class="mc-title-col">
                  <div class="mc-title-row">
                    <h2 class="mc-title" :title="item.displayName || item.publicModel">
                      <button type="button" class="mc-open" aria-haspopup="dialog" @click.stop="openDetail(item)">
                        {{ item.displayName || item.publicModel }}
                      </button>
                    </h2>
                    <ContextTip
                      v-if="hasProtocolConversion(item)"
                      tone="warn"
                      :title="tr('协议转换')"
                      :summary="tr('可将客户端请求转换为上游支持的原生协议。')"
                      :note="conversionRequirement"
                      :width="300"
                    >
                      <template #trigger>
                        <span class="badge badge-warn mc-conversion"><ArrowLeftRight :size="13" aria-hidden="true" /></span>
                      </template>
                    </ContextTip>
                    <ContextTip v-if="badge" :title="badge.label" compact>
                      <template #trigger>
                        <span class="badge model-badge" :class="badge.tone">{{ badge.shortLabel }}</span>
                      </template>
                    </ContextTip>
                  </div>
                  <button
                    type="button"
                    class="mc-id-btn mono"
                    :aria-label="tr('复制模型 ID {0}', [item.publicModel])"
                    :title="tr('点击复制 {0}', [item.publicModel])"
                    @click.stop="copyModelId(item.publicModel)"
                  >
                    <span>{{ item.publicModel }}</span>
                    <Check v-if="copiedModel === item.publicModel" :size="11.5" style="color: var(--ok)" />
                    <Copy v-else :size="11.5" class="mc-copy-ic" />
                  </button>
                </div>
              </div>

              <p class="mc-desc">{{ item.description?.trim() }}</p>

              <div class="mc-tags">
                <span class="mc-tag mc-tag-cat" :title="item.category === 'batch' ? 'POST /v1/batches' : undefined">{{ categoryLabel(item.category) }}</span>
                <span v-for="tag in features.slice(0, 2)" :key="tag" class="mc-tag" :title="tag">{{ tag }}</span>
                <ContextTip v-if="features.length > 2" :title="tr('更多特性')" :summary="features.slice(2).join(tr('、'))" :width="240">
                  <template #trigger><span class="mc-tag mc-tag-more">+{{ features.length - 2 }}</span></template>
                </ContextTip>
              </div>

              <div v-if="quote" class="mc-price-box">
                <span v-if="directoryTeam && quote.mode === 'CONTRACT_NET'" class="badge badge-brand mc-pill">{{ tr('合同净价') }}</span>
                <span v-else-if="directoryTeam && formatDiscount(quote.discount)" class="badge badge-ok mc-pill">
                  {{ tr('{0} 折', [formatDiscount(quote.discount)]) }} </span>
                <div v-for="price in quote.tables" :key="price.currency" class="mc-price-row">
                  <div class="mc-price-cols" :class="{ 'mc-native': price.useNative }">
                    <div v-for="(cell, idx) in price.items" :key="cell.label" class="mc-price-cell">
                      <span class="mc-price-k">
                        {{ cell.label }}
                        <span v-if="!idx && price.currency !== 'CNY'" class="mc-price-unit">{{ price.currency }}</span>
                        <span v-if="!price.useNative && idx === price.items.length - 1" class="mc-price-unit" :title="tr('每百万 Token')">/ 1M</span>
                      </span>
                      <span class="mc-price-v num" :title="cell.val">{{ cell.val }}</span>
                    </div>
                  </div>
                  <div v-if="price.search" class="mc-search-price">
                    <span>{{ tr('联网搜索') }}</span>
                    <span class="mc-price-v num" :title="price.search">{{ price.search }}</span>
                  </div>
                </div>
              </div>
              <div v-else-if="item.guestVisible === false" class="mc-price-box mc-price-empty">{{ privatePriceHint }}</div>
              <div v-else-if="item.priceHidden" class="mc-price-box mc-price-empty">{{ tr('价格未公开') }}</div>
              <div v-else class="mc-price-box mc-price-empty">
                {{ directoryTeam ? tr('暂未获取到团队报价') : tr('暂无公开参考价') }}
                <button class="btn btn-sm" type="button" :disabled="retrying.has(item.publicModel)" @click.stop="retryPrice(item)">{{ tr('重试报价') }}</button>
              </div>
            </article>
          </div>

          <!-- Infinite Scroll Sentinel & Status Footer -->
          <div ref="sentinelRef" class="scroll-footer">
            <div v-if="loadingMore" class="scroll-status">
              <Loader2 :size="15" class="spin" />
              <span>{{ tr('正在加载更多模型…') }}</span>
            </div>
            <button v-else-if="hasMore" class="btn btn-sm" type="button" @click="loadMore"> {{ tr('加载更多（剩余 {0} 个）', [Math.max(0, total - items.length)]) }} </button>
            <div v-else class="scroll-end num">
              <span class="end-line" />
              <span>{{ tr('已展示全部 {0} 个模型', [visibleCount]) }}</span>
              <span class="end-line" />
            </div>
          </div>
        </template>

        <div v-else-if="!loading" class="card empty-state">
          <Search :size="26" style="opacity: 0.35" />
          <div v-if="directoryTeam && (!directoryTeam.models?.length || (!activeFilterChips.length && !filter.q))">{{ emptyModelReason(directoryTeam) || tr('当前团队暂无已上架模型，请联系管理员确认模型状态。') }}</div>
          <div v-else>{{ tr('当前筛选条件下未找到匹配模型') }}</div>
          <button v-if="activeFilterChips.length || filter.q" class="btn btn-sm" type="button" @click="resetFilters">{{ tr('清空筛选条件') }}</button>
        </div>
      </div>
    </div>

    <!-- Model Detail + Quickstart Dialog -->
    <dialog ref="detailDialog" class="modal modal-lg" @click.self="closeDetail">
      <div v-if="selected" class="modal-inner">
        <div class="modal-header">
          <div style="display: flex; align-items: center; gap: 12px">
            <VendorLogo :model="selected" :vendor-id="selected.vendor?.id" :vendor-name="selected.vendor?.name" :logo-url="selected.vendor?.logoUrl" :size="40" />
            <div>
              <div class="model-name-line">
                <h3>{{ selected.displayName || selected.publicModel }}</h3>
                <span v-if="selected.guestVisible === false" class="badge model-badge private-badge"><LockKeyhole :size="12" aria-hidden="true" />{{ tr('私有') }}</span>
                <span v-if="selectedBadge" class="badge model-badge" :class="selectedBadge.tone">{{ selectedBadge.label }}</span>
              </div>
              <div class="model-subtitle">
                <span class="mono">{{ selected.publicModel }}</span>
                <span class="badge">{{ categoryLabel(selected.category) }}</span>
                <span v-if="selected.license" class="badge">{{ selected.license }}</span>
              </div>
            </div>
          </div>
          <LanguageSwitch />
          <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="closeDetail">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>

        <div class="modal-body">
          <p
            v-if="selected.description?.trim() || selected.category === 'batch' || selected.documentationUrl"
            class="model-description"
          >
            {{ selected.description }}
            <template v-if="selected.category === 'batch'"> {{ tr('每行使用上方的公开模型名，上传后通过') }} <code>POST /v1/batches</code> {{ tr('创建离线任务。') }} </template>
            <a
              v-if="selected.documentationUrl"
              :href="selected.documentationUrl"
              target="_blank"
              rel="noopener noreferrer"
              class="model-docs"
            >{{ tr('官方文档 ↗') }}</a>
          </p>

          <div class="spec-grid">
            <div class="spec-box">
              <div class="hint">{{ tr('厂商与上架时间') }}</div>
              <div>{{ selected.vendor?.name }} · {{ displayReleaseDate(selected) }}</div>
            </div>
            <div class="spec-box">
              <div class="hint">{{ tr('上下文 / 最大输出') }}</div>
              <div class="num">{{ contextLimits(selected) }}</div>
            </div>
            <div class="spec-box">
              <div class="hint">{{ tr('输入 / 输出模态') }}</div>
              <div>{{ modalityLabels(selected.inputModalities) }} → {{ modalityLabels(selected.outputModalities) }}</div>
            </div>
            <div class="spec-box">
              <div class="hint">{{ tr('开放协议') }}</div>
              <div class="proto-pills">
                <span v-for="pr in selected.protocols || []" :key="pr" class="badge mono">{{ pr }}</span>
              </div>
            </div>
          </div>

          <section v-if="selected.aliases?.length" class="modal-section" aria-labelledby="channel-aliases">
            <div class="modal-section-head">
              <h3 id="channel-aliases">{{ tr('可用渠道别名') }}</h3>
              <span class="sub">{{ tr('用别名指定上游渠道，协议和价格以该别名为准。') }}</span>
            </div>
            <div class="channel-aliases">
              <button
                v-for="alias in selected.aliases"
                :key="alias.publicModel"
                type="button"
                class="btn channel-alias"
                :aria-label="tr('复制渠道别名 {0}{1}', [alias.publicModel, alias.guestVisible === false ? tr('（私有）') : ''])"
                @click="copyModelId(alias.publicModel)"
              >
                <span class="mono">{{ alias.publicModel }}</span>
                <span v-if="alias.guestVisible === false" class="badge private-badge">{{ tr('私有') }}</span>
                <Check v-if="copiedModel === alias.publicModel" :size="14" style="color: var(--ok)" />
                <Copy v-else :size="14" />
              </button>
            </div>
          </section>

          <div v-if="selected.category !== 'batch' && selected.protocolSupport?.length" class="modal-section">
            <div class="modal-section-head">
              <h3>{{ tr('协议支持与转换说明') }}</h3>
              <span class="sub">{{ conversionRequirement }}</span>
            </div>
            <div class="table-wrap modal-table-wrap">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>{{ tr('入口协议') }}</th>
                    <th>{{ tr('承载模式') }}</th>
                    <th>{{ tr('出站映射与已知限制') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="ps in selected.protocolSupport" :key="ps.protocol">
                    <td class="mono" style="font-weight: 500; white-space: nowrap">{{ ps.protocol }}</td>
                    <td><span class="badge" :class="protocolModeClass(ps.mode)">{{ protocolModeLabel(ps.mode) }}</span></td>
                    <td style="font-size: 12.5px; color: var(--text-secondary)">
                      <template v-if="ps.conversions?.length">
                        <div v-for="(conv, cIdx) in ps.conversions" :key="cIdx" style="margin-bottom: 4px">
                          <span class="mono" style="font-weight: 500">→ {{ conv.outboundProtocol }}</span>
                          <span v-if="conv.limitations?.length">{{ tr('：{0}', [conv.limitations.join(tr('；'))]) }}</span>
                        </div>
                      </template>
                      <span v-else>{{ tr('上游原生透传，无额外协议转换损耗') }}</span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>

          <div class="modal-section">
            <div class="modal-section-head">
              <h3>{{ selected.category === 'batch' ? tr('离线 Batch 计价明细') : tr('计价明细') }}</h3>
              <div style="display: flex; gap: 6px; align-items: center; flex-wrap: wrap">
                <span v-if="selectedQuote" class="badge badge-brand">{{ modeLabel(selectedQuote.mode) }}</span>
                <span v-if="formatDiscount(selectedQuote?.discount)" class="badge badge-ok"> {{ tr('签约 {0} 折', [formatDiscount(selectedQuote?.discount)]) }} </span>
              </div>
            </div>
            <div v-if="selectedPriceTables.length" style="display: flex; flex-direction: column; gap: 10px">
              <div v-for="tbl in selectedPriceTables" :key="tbl.currency" class="table-wrap modal-table-wrap">
                <div v-if="selectedPriceTables.length > 1" style="padding: 6px 12px; font-size: 12px; font-weight: 600; color: var(--text-muted); border-bottom: 1px solid var(--border-subtle)"> {{ tr('币种：{0}', [tbl.currency]) }}
                </div>
                <table v-if="!tbl.useNative && tbl.text.length" class="data-table">
                  <thead>
                    <tr>
                      <th>{{ tr('计费项') }}</th>
                      <th>{{ tr('计价单位') }}</th>
                      <th v-if="directoryTeam && selectedQuote.mode !== 'CONTRACT_NET'">{{ tr('刊例参考价') }}</th>
                      <th>{{ directoryTeam ? tr('团队适用单价') : tr('公开参考价') }} ({{ tbl.currency }})</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="row in tbl.text" :key="row.label">
                      <td style="font-weight: 500">{{ row.label }}</td>
                      <td style="color: var(--text-muted)">{{ row.unit }}</td>
                      <td v-if="directoryTeam && selectedQuote.mode !== 'CONTRACT_NET'" class="num" style="color: var(--text-muted)">{{ row.list ?? '—' }}</td>
                      <td class="num" style="font-weight: 600; color: var(--accent-soft-text)">{{ row.payable ?? '—' }}</td>
                    </tr>
                  </tbody>
                </table>
                <table v-if="tbl.native.length" class="data-table">
                  <thead>
                    <tr>
                      <th>{{ tr('计费维度') }}</th>
                      <th>{{ tr('内部键') }}</th>
                      <th v-if="directoryTeam && selectedQuote.mode !== 'CONTRACT_NET'">{{ tr('刊例价') }}</th>
                      <th>{{ directoryTeam ? tr('团队适用单价') : tr('公开参考价') }} ({{ tbl.currency }})</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="row in tbl.native" :key="row.key">
                      <td style="font-weight: 500">{{ row.label }}</td>
                      <td class="mono" style="color: var(--text-muted)">{{ row.key }}</td>
                      <td v-if="directoryTeam && selectedQuote.mode !== 'CONTRACT_NET'" class="num" style="color: var(--text-muted)">{{ row.list ?? '—' }}</td>
                      <td class="num" style="font-weight: 600; color: var(--accent-soft-text)">{{ row.payable ?? '—' }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
            <div v-else-if="selected.guestVisible === false" class="mc-price-box mc-price-empty">{{ privatePriceHint }}</div>
            <div v-else-if="selected.priceHidden" class="mc-price-box mc-price-empty">{{ tr('价格未公开') }}</div>
            <div v-else class="alert alert-info" style="margin: 0">
              {{ directoryTeam ? tr('暂未获取到团队报价') : tr('暂无公开参考价') }}
              <button class="btn btn-sm" type="button" :disabled="retrying.has(selected.publicModel)" @click="retryPrice(selected)">{{ tr('重试报价') }}</button>
            </div>
          </div>

          <!-- Light-Theme Quickstart Example -->
          <div class="modal-section">
            <div class="modal-section-head">
              <h3>
                <Terminal :size="14" style="color: var(--accent)" />
                <span>{{ tr('API 接入示例') }}</span>
              </h3>
              <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
                <div v-if="detailCodeTabs.length > 1" class="tabs" style="margin: 0">
                  <button
                    v-for="t in detailCodeTabs"
                    :key="t.id"
                    type="button"
                    class="tab-btn"
                    :class="{ active: detailCodeTab === t.id }"
                    @click="detailCodeTab = t.id"
                  >
                    {{ t.label }}
                  </button>
                </div>
                <button class="btn btn-sm" type="button" @click="copyDetailSnippet">
                  <Check v-if="copiedCode" :size="13" />
                  <Copy v-else :size="13" />
                  <span>{{ copiedCode ? tr('已复制') : tr('复制') }}</span>
                </button>
              </div>
            </div>
            <pre class="code-block"><code>{{ detailSnippet }}</code></pre>
          </div>
        </div>

        <div class="modal-footer">
          <button class="btn" type="button" @click="copyModelId(selected.publicModel)">
            <Check v-if="copiedModel === selected.publicModel" :size="14" :stroke-width="1.8" />
            <Copy v-else :size="14" :stroke-width="1.8" />
            <span>{{ copiedModel === selected.publicModel ? tr('已复制') : tr('复制模型名') }}</span>
          </button>
          <span v-if="siteView" class="scope-note">{{ tr('全站模型仅供查看，调用权限以团队授权为准。') }}</span>
          <button v-else class="btn" type="button" @click="closeDetail(); emit('navigate', 'keys')">
            <KeyRound :size="14" :stroke-width="1.8" />
            <span>{{ tr('签发 API Key') }}</span>
          </button>
          <button v-if="!siteView && selected.category === 'chat'" class="btn btn-primary" type="button" @click="trySelectedModel">
            <Terminal :size="14" :stroke-width="1.8" />
            <span>{{ tr('在线体验') }}</span>
          </button>
        </div>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.market-head { margin-bottom: 16px; }

.market-layout {
  display: grid;
  grid-template-columns: 236px minmax(0, 1fr);
  gap: 20px;
  align-items: start;
}

/* Left Faceted Filter Rail */
.facet-rail {
  position: sticky;
  top: 74px;
  max-height: calc(100vh - 94px);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.facet-head {
  padding: 12px 14px;
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.facet-head-title {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text);
}
.facet-badge {
  padding: 0 6px;
  height: 18px;
  line-height: 18px;
  border-radius: 999px;
  background: var(--accent);
  color: #ffffff;
  font-size: 11px;
  font-weight: 600;
}
.facet-body {
  padding: 12px 12px 16px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.facet-group {
  display: flex;
  flex-direction: column;
  gap: 7px;
}
.facet-label {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-muted);
  padding: 0 4px;
}
.facet-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.facet-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  padding: 6.5px 8px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 13px;
  cursor: pointer;
  text-align: left;
  transition: background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.facet-row:hover {
  background: var(--surface-hover);
  color: var(--text);
}
.facet-row.active {
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  font-weight: 600;
}
.facet-row-left {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.facet-count {
  font-size: 11.5px;
  color: var(--text-muted);
}
.facet-row.active .facet-count {
  color: var(--accent-soft-text);
}

.facet-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}
.facet-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 4px 9px;
  border-radius: 7px;
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--text-secondary);
  font-size: 12px;
  cursor: pointer;
  transition: background-color var(--dur-fast) var(--ease-apple), border-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.facet-chip:hover {
  border-color: var(--border-strong);
  color: var(--text);
}
.facet-chip.active {
  background: var(--accent-soft);
  border-color: rgba(0, 113, 227, 0.35);
  color: var(--accent-soft-text);
  font-weight: 500;
}
.chip-n {
  font-size: 10.5px;
  opacity: 0.7;
}

/* Right Main Column */
.market-main {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}
.market-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.toolbar-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex: 1;
  min-width: 240px;
}
.market-search {
  min-width: 0;
  max-width: 380px;
  position: relative;
}
.clear-x {
  position: absolute;
  right: 8px;
  border: 0;
  background: transparent;
  color: var(--text-muted);
  cursor: pointer;
  padding: 2px;
  display: inline-flex;
  align-items: center;
}
.result-count {
  font-size: 12.5px;
  color: var(--text-muted);
  white-space: nowrap;
}
.result-count strong { color: var(--text); font-weight: 600; }
.mobile-filter-btn { display: none; }

.active-chips-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}
.active-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 8px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  font-size: 12px;
  font-weight: 500;
}
.active-chip button {
  border: 0;
  background: transparent;
  color: inherit;
  cursor: pointer;
  padding: 0;
  display: inline-flex;
  align-items: center;
}

/* Model Grid & Cards */
.model-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  column-gap: 12px;
}
@media (min-width: 700px) {
  .model-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (min-width: 1020px) {
  .model-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (min-width: 1360px) {
  .model-grid { grid-template-columns: repeat(4, minmax(0, 1fr)); }
}

.model-card {
  position: relative;
  overflow: hidden;
  min-width: 0;
  margin-bottom: 12px;
  padding: 22px 14px 14px;
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  grid-template-rows: subgrid;
  grid-row: span 4;
  row-gap: 9px;
  cursor: pointer;
  transition: box-shadow var(--dur-mid) var(--ease-apple), border-color var(--dur-fast) var(--ease-apple);
}
.model-card:hover {
  border-color: rgba(0, 113, 227, 0.34);
  box-shadow: 0 2px 6px rgba(0, 0, 0, 0.04), 0 12px 26px rgba(0, 0, 0, 0.06);
}
.private-badge {
  background: color-mix(in srgb, var(--accent) 7%, var(--surface-subtle));
  color: var(--text-secondary);
}
.scope-note {
  font-size: 12px;
  color: var(--text-secondary);
}
.mc-head > .private-badge {
  position: absolute;
  top: 0;
  left: 0;
  height: 18px;
  padding: 0 8px 0 6px;
  gap: 3px;
  border-radius: 0 0 8px 0;
  font-size: 10.5px;
  line-height: 18px;
}
.mc-head {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}
.mc-title-col {
  min-width: 0;
  flex: 1;
}
.mc-title-row {
  display: flex;
  align-items: center;
  gap: 4px;
}
.mc-title-row .badge {
  flex: none;
  justify-content: center;
  width: 20px;
  min-width: 0;
  height: 20px;
  padding: 0;
  border-radius: 6px;
}
.mc-title-row .model-badge:lang(en) {
  width: auto;
  padding-inline: 5px;
  font-size: 10.5px;
}
.mc-title,
.mc-open {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.mc-title {
  flex: 1;
  min-width: 0;
  margin: 0;
  font-size: 13.5px;
  font-weight: 650;
  letter-spacing: -0.015em;
  line-height: 20px;
}
.mc-open {
  display: block;
  width: 100%;
  padding: 0;
  border: 0;
  background: transparent;
  color: inherit;
  font: inherit;
  letter-spacing: inherit;
  text-align: left;
  cursor: pointer;
}
.model-card:has(.mc-open:focus-visible) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}
.model-name-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 6px;
  font-weight: 600;
  overflow-wrap: anywhere;
}
.model-subtitle {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px;
  margin-top: 2px;
  color: var(--text-muted);
}
.model-subtitle > span {
  font-size: 12px;
  line-height: 18px;
}
.model-badge {
  flex: none;
  justify-content: center;
  min-width: 26px;
  padding: 2px 7px;
  border-radius: 999px;
  font-weight: 600;
  line-height: 16px;
}
.mc-pill {
  padding: 2px 6px;
  font-size: 11px;
  line-height: 16px;
}
.mc-id-btn {
  margin-top: 1px;
  display: flex;
  width: fit-content;
  line-height: 16px;
  align-items: center;
  gap: 5px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--text-muted);
  font-size: 11px;
  cursor: pointer;
  max-width: 100%;
}
.mc-id-btn span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.mc-id-btn:hover { color: var(--accent); }
.mc-copy-ic { opacity: 0.6; flex-shrink: 0; }
.mc-id-btn:hover .mc-copy-ic { opacity: 1; }

.mc-desc {
  margin: 0;
  font-size: 12px;
  color: var(--text-secondary);
  line-height: 1.5;
  overflow-wrap: anywhere;
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
  min-height: 54px;
}

.mc-tags {
  display: flex;
  flex-wrap: nowrap;
  align-items: center;
  gap: 3px;
}
.mc-tag {
  padding: 1px 3px;
  border-radius: 6px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: 11px;
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.mc-tag-cat {
  flex-shrink: 0;
  background: rgba(0, 113, 227, 0.08);
  border-color: transparent;
  color: var(--accent-soft-text);
  font-weight: 500;
}
.mc-tag-more {
  flex-shrink: 0;
  color: var(--text-muted);
}

.mc-price-box {
  min-height: 48px;
  padding: 6px 8px;
  border-radius: 8px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  align-self: stretch;
  align-content: center;
}
.mc-price-row { display: grid; width: 100%; gap: 4px; min-width: 0; }
.mc-price-cols {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 4px;
  min-width: 0;
}
.mc-price-cell {
  display: grid;
  gap: 2px;
  min-width: 0;
  line-height: 16px;
  font-size: 11px;
  color: var(--text-muted);
}
.mc-price-cols.mc-native {
  grid-template-columns: minmax(0, 1fr);
  gap: 2px;
}
.mc-native .mc-price-cell,
.mc-search-price {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  min-width: 0;
  font-size: 11.5px;
  color: var(--text-muted);
  line-height: 16px;
}
.mc-search-price {
  border-top: 1px solid var(--border-subtle);
  padding-top: 4px;
}
.mc-price-k { min-width: 0; overflow-wrap: anywhere; }
.mc-price-v {
  min-width: 0;
  font-size: 12px;
  font-weight: 650;
  font-variant-numeric: tabular-nums;
  line-height: 18px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  color: var(--text);
}
.mc-price-unit {
  font-size: 10px;
  margin-left: 2px;
  color: var(--text-muted);
  white-space: nowrap;
}
.mc-price-empty {
  font-size: 12px;
  color: var(--text-muted);
  justify-content: flex-start;
}

.scroll-footer {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 2px 0 6px;
  min-height: 32px;
}
.scroll-status {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-muted);
}
.scroll-end {
  display: flex;
  align-items: center;
  gap: 12px;
  width: 100%;
  font-size: 12px;
  color: var(--text-muted);
}
.end-line {
  flex: 1;
  height: 1px;
  background: var(--border-subtle);
}

.model-description {
  margin: 0;
  color: var(--text-secondary);
  line-height: 1.6;
  overflow-wrap: anywhere;
}
.model-docs {
  display: inline-block;
  color: var(--accent);
  font-weight: 500;
  text-decoration: none;
}
.model-docs:hover { text-decoration: underline; }
.channel-aliases {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.channel-alias {
  max-width: 100%;
  min-height: 36px;
  height: auto;
  padding: 7px 10px;
  white-space: normal;
  text-align: left;
}
.channel-alias .mono { min-width: 0; overflow-wrap: anywhere; }
.channel-alias .badge, .channel-alias svg { flex: none; }
.channel-alias svg { color: var(--text-muted); }

.spec-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.spec-box {
  padding: 10px 12px;
  border: 1px solid var(--border-subtle);
  border-radius: 10px;
  background: var(--surface-subtle);
}
.spec-box .hint {
  font-size: 12px;
  color: var(--text-muted);
  margin-bottom: 4px;
}
.proto-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}
.modal-table-wrap {
  border: 1px solid var(--border-subtle);
  border-radius: 10px;
  flex-shrink: 0;
}
.modal-table-wrap td.num { overflow-wrap: anywhere; }

@media (max-width: 1100px) {
  .market-layout { grid-template-columns: minmax(0, 1fr); }
  .mobile-filter-btn.btn { display: inline-flex; flex: none; white-space: nowrap; padding-inline: 10px; }
  .facet-rail { display: none; position: static; max-height: none; }
  .facet-rail.open { display: flex; }
}
@media (max-width: 680px) {
  .spec-grid { grid-template-columns: minmax(0, 1fr); }
  .modal-header, .modal-footer { flex-wrap: wrap; overflow-wrap: anywhere; }
}
</style>
