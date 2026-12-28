<script setup>
import { ElAlert, ElButton, ElInput, ElOption, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { locale, tr } from '../i18n/index.js'
import AuthModal from '../components/AuthModal.vue'
import KeyIssuePanel from '../components/KeyIssuePanel.vue'
import { teamExpired } from '../utils/keyExpiry.js'
import LanguageSwitch from '../components/LanguageSwitch.vue'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import {
  ArrowLeftRight,
  ArrowUpRight,
  ExternalLink,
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
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import VendorLogo from '../components/VendorLogo.vue'
import { portalApi, session } from '../api/client.js'
import { formatTokenLimit } from '../../../common-fe/src/utils/format.js'
import {
  emptyModelReason,
  formatDateInput,
  formatDiscountLabel,
  isEpochDate,
  resolveModelApiUrls,
} from '../utils/format.js'

const props = defineProps({
  team: { type: Object, default: null },
  modelIntent: Object,
  narrow: Boolean,
})
const emit = defineEmits(['toast', 'navigate', 'open-playground', 'resume', 'remember-model'])

// 视角仅影响本页的目录请求，其他页面仍使用会话中选定的团队。
const catalogOperator = computed(() => session.user?.catalogOperator === true)
const showAll = ref(false)
const siteView = computed(() => catalogOperator.value && (!props.team || showAll.value))
const directoryTeam = computed(() => siteView.value ? null : props.team)
const privatePriceHint = computed(() => tr('私有签约模型 · 未公开报价'))
const conversionRequirement = computed(() => {
  if (!directoryTeam.value) return tr('请在团队设置和 API Key 上同时开启协议转换。')
  if (directoryTeam.value.allowProtocolConversion) return tr('团队已开启协议转换，还需在个人 Key 上开启。')
  if (directoryTeam.value.internalUse && !directoryTeam.value.teamAdmin) return tr('部门尚未开启协议转换，请联系部门管理员。')
  return directoryTeam.value.teamAdmin ? tr('团队尚未开启协议转换。') : tr('团队尚未开启协议转换，请联系团队管理员。')
})
const BATCH_SIZE = 12
const BATCH_PROTOCOL = 'openai-batch'
const loading = ref(false)
const loadingMore = ref(false)
const error = ref('')
const showMobileFilters = ref(false)
const filterToggle = ref(null)
const filterRail = ref(null)
watch(() => props.narrow, async narrow => {
  const toggle = filterToggle.value?.ref
  const rail = filterRail.value
  if (narrow && !showMobileFilters.value && rail?.contains(document.activeElement)) {
    await nextTick()
    toggle?.focus({ preventScroll: true })
  } else if (!narrow && toggle === document.activeElement) {
    await nextTick()
    rail?.querySelector('button:enabled')?.focus({ preventScroll: true })
  }
})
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

const sortOptions = computed(() => [
  { value: 'recommended', label: tr('综合推荐') },
  { value: 'newest', label: tr('最新发布') },
  ...(directoryTeam.value?.internalUse ? [] : [{ value: 'price_asc', label: tr('输入单价由低到高') }]),
  { value: 'context_desc', label: tr('上下文由大到小') },
])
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
    const vendor = item.vendor
    if (!vendor?.id) continue
    const previous = map.get(vendor.id)
    if (previous) previous.count++
    else map.set(vendor.id, { id: vendor.id, name: vendor.name || vendor.id, logoUrl: vendor.logoUrl, count: 1 })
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

function exactLimit(value) {
  return value == null || value === '' || value < 0 ? '—' : `${value} Token`
}

function modalityLabels(values) {
  const labels = modalityMeta.filter(m => values?.includes(m.id)).map(m => m.label)
  return labels.join(tr('、')) || '—'
}

function contextLimits(item, format = formatTokenLimit) {
  const input = format(item.contextWindow)
  const output = format(item.maxOutputTokens)
  return input === '—' && output === '—' ? '—' : `${input} / ${output}`
}

function displayReleaseDate(item) {
  if (!item) return '—'
  if (item.releaseDate && !isEpochDate(item.releaseDate)) return item.releaseDate
  if (item.releaseMonth) return item.releaseMonth
  return item.version || '—'
}

function lifecycleLabel(raw) {
  const value = String(raw ?? '').trim().toLowerCase()
  if (!value || value === 'active') return ''
  if (value === 'preview') return tr('预览中')
  if (value === 'deprecated') return tr('已弃用')
  if (value === 'retired') return tr('已退役')
  return String(raw).trim()
}

function cardFeatureTags(item) {
  const tags = []
  const status = lifecycleLabel(item.lifecycle)
  if (status) tags.push(status)
  if (item.contextWindow > 0) tags.push(tr('{0} 上下文', [formatTokenLimit(item.contextWindow)]))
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

function protocolTagType(mode) {
  if (mode === 'native') return 'success'
  if (mode === 'mixed') return 'primary'
  if (mode === 'converted') return 'warning'
  return 'info'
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
    if (fresh?.publicModel !== item.publicModel) throw new Error(tr('无法核对所选模型和协议，请重试或重新选择。'))
    const index = items.value.findIndex(m => m.publicModel === item.publicModel)
    if (index >= 0) items.value[index] = fresh
    const card = modelCards(fresh).find(row => row.category === item.category)
    if (selected.value?.publicModel === item.publicModel && selected.value.category === item.category) {
      modelUnavailable.value = !card
      if (card) selected.value = card
      else if (issuingKey.value) {
        issuePanel.value?.reset()
        backToDetail()
      }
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

const issuePanel = ref(null)
const loginPanel = ref(null)
const loginIntent = ref(null)
const issuingKey = ref(false)
const checkingModel = ref(false)
const modelUnavailable = ref(false)
const resumePlayground = ref(false)
const detailBody = ref(null)
let detailRevision = 0
let originalFocus
const detailProtocol = computed(() => {
  const protocols = selected.value?.protocols || []
  const tab = detailCodeTab.value
  const requested = {
    chat: 'openai-chat', responses: 'openai-responses', messages: 'anthropic-messages',
    gemini: 'google-gemini', batch: BATCH_PROTOCOL,
    'openai-sdk': protocols.includes('openai-responses') ? 'openai-responses' : 'openai-chat',
  }[tab]
  if (requested && protocols.includes(requested)) return requested
  if (selected.value?.category !== 'chat') return protocols[0]
})
const canUseModel = computed(() => {
  if (!selected.value || checkingModel.value || modelUnavailable.value || siteView.value) return false
  if (!session.user) return true
  return !!directoryTeam.value?.models?.includes(selected.value.publicModel) && !teamExpired(directoryTeam.value)
})

function openDetail(item) {
  detailRevision++
  selected.value = item
  modelUnavailable.value = checkingModel.value = resumePlayground.value = false
  detailCodeTab.value = detailCodeTabs.value[0]?.id || 'chat'
  copiedCode.value = false
  if (!detailDialog.value?.open) detailDialog.value?.showModal()
  nextTick(() => { if (detailBody.value) detailBody.value.scrollTop = 0 })
}

function closeDetail() {
  detailRevision++
  originalFocus = null
  loginIntent.value = null
  issuingKey.value = checkingModel.value = resumePlayground.value = false
  issuePanel.value?.reset()
  detailDialog.value?.close()
}

function backToDetail() {
  issuingKey.value = false
  const focus = originalFocus
  originalFocus = null
  nextTick(() => focus?.focus({ preventScroll: true }))
}

function cancelDetail() {
  if (loginIntent.value) loginPanel.value?.closeLogin()
  else if (issuingKey.value) issuePanel.value?.closeCreate()
  else closeDetail()
}

function startLogin(action) {
  originalFocus = detailDialog.value?.body?.ownerDocument?.activeElement
  loginIntent.value = { publicModel: selected.value.publicModel, action }
  nextTick(() => loginPanel.value?.openLogin())
}

function issueSelectedModel() {
  if (!canUseModel.value) return
  if (!session.user) return startLogin('issue')
  const { publicModel } = selected.value
  const protocol = detailProtocol.value
  const client = detailCodeTab.value === 'openai-sdk' ? 'openai' : undefined
  if (!originalFocus) originalFocus = detailDialog.value?.body?.ownerDocument?.activeElement
  issuingKey.value = true
  nextTick(() => {
    if (issuingKey.value && canUseModel.value && selected.value?.publicModel === publicModel) {
      if (issuePanel.value?.openCreate({ publicModel, protocol, client }) === false) backToDetail()
    } else backToDetail()
  })
}

function leaveDetail(page, preset) {
  if (page === 'settings' && !directoryTeam.value?.teamAdmin) return
  const { publicModel, category } = selected.value
  emit('remember-model', { publicModel, category, tab: detailCodeTab.value, scroll: detailBody.value?.scrollTop })
  closeDetail()
  if (page === 'playground') emit('open-playground', preset)
  else emit('navigate', page)
}

function trySelectedModel() {
  if (!canUseModel.value || selected.value.category !== 'chat') return
  if (!session.user) return startLogin('playground')
  leaveDetail('playground', { publicModel: selected.value.publicModel, protocol: detailProtocol.value })
}

async function readDetail(intent) {
  const { publicModel, action, category, tab } = intent
  const team = directoryTeam.value
  const revision = ++detailRevision
  checkingModel.value = true
  modelUnavailable.value = false
  try {
    if (session.user && (!team?.models?.includes(publicModel) || teamExpired(team))) throw new Error()
    const item = await portalApi.getModelDetail(publicModel, team?.id || null)
    if (revision !== detailRevision) return
    const cards = item?.publicModel === publicModel ? modelCards(item) : []
    const card = category ? cards.find(row => row.category === category) : cards[0]
    if (!card) throw new Error()
    openDetail(card)
    if (tab && detailCodeTabs.value.some(t => t.id === tab)) detailCodeTab.value = tab
    if (action === 'issue') issueSelectedModel()
    if (action === 'playground') resumePlayground.value = true
    await nextTick()
    if (detailBody.value && intent.scroll) detailBody.value.scrollTop = intent.scroll
  } catch {
    if (revision !== detailRevision) return
    checkingModel.value = false
    if (selected.value?.publicModel === publicModel && detailDialog.value?.open) modelUnavailable.value = true
    else emit('toast', tr('无法核对所选模型和协议，请重试或重新选择。'), 'warn')
  }
}

async function finishLogin(authenticated) {
  const intent = loginIntent.value
  if (!intent) return
  if (!authenticated) {
    loginIntent.value = null
    backToDetail()
    return
  }
  // The account and its initial team are published together. Wait for the new props before checking the model.
  await nextTick()
  if (loginIntent.value !== intent) return
  loginIntent.value = null
  if (!session.user) return backToDetail()
  return readDetail({ ...intent, category: selected.value?.category, tab: detailCodeTab.value })
}

function resumeModel() {
  if (!props.modelIntent) return
  const intent = props.modelIntent
  emit('resume')
  readDetail(intent)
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
  resumeModel()
})
watch(() => props.modelIntent, resumeModel)
onBeforeUnmount(() => {
  detailRevision++
  loadSeq++
  retrying.value = new Set()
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
  if (selected.value && detailDialog.value?.open && !loginIntent.value && !checkingModel.value) retryPrice(selected.value, false)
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
watch([() => props.team?.id, () => props.team?.internalUse, () => session.mode, () => session.token, () => session.user?.id, catalogOperator], () => {
  showAll.value = false
  if (loginIntent.value) {
    retrying.value = new Set()
    items.value = []
    facets.value = null
    reloadFromStart()
    return
  }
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
        <p v-else-if="directoryTeam?.internalUse">{{ tr('显示「{0}」已授权的模型。用量计入部门，不向成员收费。', [directoryTeam.name]) }}</p>
        <p v-else-if="directoryTeam"> {{ tr('已为') }} <strong>{{ directoryTeam.name }}</strong> {{ tr('展示授权模型与实时签约价') }} <template v-if="directoryTeam.discount && Number(directoryTeam.discount) < 1">{{ tr('（当前客户组 {0} 折）', [formatDiscount(directoryTeam.discount)]) }}</template>
        </p>
        <p v-else>{{ tr('当前显示公开参考价，登录后可查看所在团队的适用单价并在线体验对话模型。') }}</p>
      </div>
      <div v-if="directoryTeam" class="u-row u-gap-3">
        <ElButton class="btn" @click="emit('navigate', 'keys')">
          <KeyRound :size="14" :stroke-width="1.8" />
          <span>{{ tr('管理 API Keys') }}</span><ArrowUpRight :size="14" aria-hidden="true" />
        </ElButton>
      </div>
    </div>

    <!-- Main 2-Column Marketplace Layout (Faceted Sidebar + Grid) -->
    <div class="market-layout" :class="{ narrow }">
      <!-- Toolbar -->
      <div class="market-toolbar">
        <div class="toolbar-left">
          <ElButton ref="filterToggle" class="btn mobile-filter-btn" :aria-expanded="showMobileFilters" aria-controls="model-filters"
            @click="showMobileFilters = !showMobileFilters">
            <SlidersHorizontal :size="14" />
            <span>{{ tr('筛选') }}</span>
          </ElButton>
          <div class="search-field market-search">
            <ElInput :prefix-icon="Search"
              v-model="filter.q" class="search-input" :placeholder="tr('搜索模型名称、Model ID、厂商或协议…')"
              @input="reloadFromStart()" />
            <ElButton link v-if="filter.q" class="clear-x" :aria-label="tr('清除搜索')"
              @click="filter.q = ''; reloadFromStart()">
              <X :size="13" />
            </ElButton>
          </div>
          <span class="result-count num">
            <span>{{ tr('模型数') }} <strong>{{ visibleCount }}</strong></span>
            <span v-if="hasMore || visibleCount !== pricedItems.length">{{ tr('已展示 {0} 张卡片', [pricedItems.length]) }}</span>
          </span>
        </div>

        <div v-if="catalogOperator && team" class="tabs" role="group" :aria-label="tr('模型可见范围')">
          <ElButton link class="tab-btn" :class="{ active: !siteView }" :aria-pressed="!siteView"
            @click="switchScope(false)">{{ tr('当前团队') }}</ElButton>
          <ElButton link class="tab-btn" :class="{ active: siteView }" :aria-pressed="siteView"
            @click="switchScope(true)">{{ tr('全站全部模型') }}</ElButton>
        </div>
        <ElSelect v-model="filter.sort" class="u-w-short" :aria-label="tr('排序方式')" @change="reloadFromStart()">
          <ElOption v-for="sort in sortOptions" :key="sort.value" :value="sort.value" :label="sort.label" />
        </ElSelect>
      </div>

      <!-- Left Faceted Filter Rail -->
      <aside ref="filterRail" id="model-filters" class="card facet-rail" :class="{ open: showMobileFilters }">
        <div class="facet-head">
          <span class="facet-head-title">
            <SlidersHorizontal :size="14" :stroke-width="1.8" />
            <span>{{ tr('多维筛选') }}</span>
            <span v-if="activeFilterChips.length" class="facet-badge num">{{ activeFilterChips.length }}</span>
          </span>
          <ElButton
            v-if="activeFilterChips.length || filter.q" class="btn btn-ghost btn-sm u-compact-action"
            @click="resetFilters">
            <RotateCcw :size="11.5" />
            <span>{{ tr('重置') }}</span>
          </ElButton>
        </div>

        <div class="facet-body">
          <!-- Category -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('模型分类') }}</div>
            <div class="facet-list">
              <ElButton
                link v-for="cat in categoryOptions" :key="cat.value || 'all'" class="facet-row"
                :class="{ active: filter.category === cat.value }"
                @click="filter.category = cat.value; reloadFromStart()">
                <span class="facet-row-left">
                  <component :is="cat.icon" :size="14" :stroke-width="1.75" />
                  <span>{{ cat.label }}</span>
                </span>
                <span class="facet-count num">
                  {{ categoryCount(cat.value) }}
                </span>
              </ElButton>
            </div>
          </div>

          <!-- Vendors with real VendorLogo -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('厂商（按模型数）') }}</div>
            <div v-if="facetVendors.length" class="facet-list">
              <ElButton
                link v-for="v in facetVendors" :key="v.id" class="facet-row"
                :class="{ active: filter.vendorIds.includes(v.id) }" @click="toggleArr(filter.vendorIds, v.id)">
                <span class="facet-row-left">
                  <VendorLogo :vendor-id="v.id" :vendor-name="v.name" :logo-url="v.logoUrl" :size="18" />
                  <span>{{ v.name }}</span>
                </span>
                <span class="facet-count num">{{ v.count }}</span>
              </ElButton>
            </div>
            <div v-else class="sub u-compact-inset">{{ tr('暂无已发布厂商') }}</div>
          </div>

          <!-- Capabilities -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('核心能力') }}</div>
            <div class="facet-chips">
              <ElButton
                link v-for="cap in capabilityMeta" :key="cap.id" class="facet-chip"
                :class="{ active: filter.capabilities.includes(cap.id) }"
                @click="toggleArr(filter.capabilities, cap.id)">
                <span>{{ cap.label }}</span>
                <span v-if="facets?.capabilities?.[cap.id]" class="chip-n num">{{ facets.capabilities[cap.id] }}</span>
              </ElButton>
            </div>
          </div>

          <!-- Context Window -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('上下文窗口') }}</div>
            <div class="facet-chips">
              <ElButton
                link v-for="ctx in contextOptions" :key="ctx.value || 'any'" class="facet-chip"
                :class="{ active: filter.minContext === ctx.value }"
                @click="filter.minContext = ctx.value; reloadFromStart()">
                {{ ctx.label }}
              </ElButton>
            </div>
          </div>

          <!-- Input Modalities -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('输入模态') }}</div>
            <div class="facet-chips">
              <ElButton
                link v-for="mod in modalityMeta" :key="mod.id" class="facet-chip"
                :class="{ active: filter.modalities.includes(mod.id) }" @click="toggleArr(filter.modalities, mod.id)">
                {{ mod.label }}
              </ElButton>
            </div>
          </div>

          <!-- Protocols -->
          <div class="facet-group">
            <div class="facet-label">{{ tr('开放协议') }}</div>
            <div class="facet-chips">
              <ElButton
                link v-for="pr in protocolMeta" :key="pr.id" class="facet-chip"
                :class="{ active: filter.protocols.includes(pr.id) }" @click="toggleArr(filter.protocols, pr.id)">
                {{ pr.label }}
              </ElButton>
            </div>
          </div>
        </div>
      </aside>

      <!-- Right Main Content -->
      <div class="market-main">
        <!-- Active Filter Chips -->
        <div v-if="activeFilterChips.length" class="active-chips-bar">
          <span v-for="chip in activeFilterChips" :key="`${chip.key}-${chip.value}`" class="active-chip">
            <span>{{ chip.label }}</span>
            <ElButton link :aria-label="tr('移除筛选')" @click="removeChip(chip)"><X :size="11.5" /></ElButton>
          </span>
          <ElButton class="btn btn-ghost btn-sm u-compact-action" @click="resetFilters">{{ tr('清空全部') }}</ElButton>
        </div>

        <ElAlert :closable="false" show-icon type="error" v-if="error" role="alert">{{ error }}</ElAlert>

        <!-- Grid View (Infinite Scroll) -->
        <template v-if="pricedItems.length || hasMore">
          <div class="model-grid">
            <article v-for="{ item, quote, badge, features } in pricedItems" :key="`${item.category}:${item.publicModel}`" class="card model-card" @click="openDetail(item)">
              <div class="mc-head">
                <ElTag size="small" type="info" v-if="item.guestVisible === false" class="private-badge"><LockKeyhole :size="11" aria-hidden="true" />{{ tr('私有') }}</ElTag>
                <VendorLogo :model="item" :vendor-id="item.vendor?.id" :vendor-name="item.vendor?.name" :logo-url="item.vendor?.logoUrl" :size="34" />
                <div class="mc-title-col">
                  <div class="mc-title-row">
                    <ElTooltip :content="item.displayName || item.publicModel">
                      <h2 class="mc-title">
                        <ElButton link class="mc-open" aria-haspopup="dialog" @click.stop="openDetail(item)">
                          {{ item.displayName || item.publicModel }}
                        </ElButton>
                      </h2>
                    </ElTooltip>
                    <ContextTip
                      v-if="hasProtocolConversion(item)"
                      tone="warn"
                      :title="tr('协议转换')"
                      :summary="tr('可将客户端请求转换为上游支持的原生协议。')"
                      :note="tr('请在团队设置和 API Key 上同时开启协议转换。')"
                      :width="300"
                    >
                      <template #trigger>
                        <ElTag size="small" type="warning" class="mc-conversion"><ArrowLeftRight :size="13" aria-hidden="true" /></ElTag>
                      </template>
                    </ContextTip>
                    <ContextTip v-if="badge" :title="badge.label" compact>
                      <template #trigger>
                        <ElTag size="small" class="model-badge" :type="badge.tone">{{ badge.shortLabel }}</ElTag>
                      </template>
                    </ContextTip>
                  </div>
                  <ElTooltip :content="tr('点击复制 {0}', [item.publicModel])">
                    <ElButton
                      link class="mc-id-btn mono" :aria-label="tr('复制模型 ID {0}', [item.publicModel])" @click.stop="copyModelId(item.publicModel)">
                      <span>{{ item.publicModel }}</span>
                      <Check v-if="copiedModel === item.publicModel" :size="11.5" class="u-ok" />
                      <Copy v-else :size="11.5" class="mc-copy-ic" />
                    </ElButton>
                  </ElTooltip>
                </div>
              </div>

              <p class="mc-desc">{{ item.description?.trim() }}</p>

              <div class="mc-tags">
                <ElTooltip content="POST /v1/batches" :disabled="item.category !== 'batch'"><span class="mc-tag mc-tag-cat">{{ categoryLabel(item.category) }}</span></ElTooltip>
                <ElTooltip v-for="tag in features.slice(0, 2)" :key="tag"
                  :content="tag === tr('{0} 上下文', [formatTokenLimit(item.contextWindow)]) ? exactLimit(item.contextWindow) : tag">
                  <span class="mc-tag">{{ tag }}</span>
                </ElTooltip>
                <ContextTip v-if="features.length > 2" :title="tr('更多特性')" :summary="features.slice(2).join(tr('、'))" :width="240">
                  <template #trigger><span class="mc-tag mc-tag-more">+{{ features.length - 2 }}</span></template>
                </ContextTip>
              </div>

              <div v-if="quote?.mode === 'INTERNAL'" class="mc-price-box">{{ tr('用量计入部门，不向成员收费。') }}</div>
              <div v-else-if="quote" class="mc-price-box">
                <ElTag size="small" type="primary" v-if="directoryTeam && quote.mode === 'CONTRACT_NET'" class="mc-pill">{{ tr('合同净价') }}</ElTag>
                <ElTag size="small" type="success" v-else-if="directoryTeam && formatDiscount(quote.discount)"
                  class="mc-pill">
                  {{ tr('{0} 折', [formatDiscount(quote.discount)]) }} </ElTag>
                <div v-for="price in quote.tables" :key="price.currency" class="mc-price-row">
                  <div class="mc-price-cols" :class="{ 'mc-native': price.useNative }">
                    <div v-for="(cell, idx) in price.items" :key="cell.label" class="mc-price-cell">
                      <span class="mc-price-k">
                        {{ cell.label }}
                        <span v-if="!idx && price.currency !== 'CNY'" class="mc-price-unit">{{ price.currency }}</span>
                        <ElTooltip v-if="!price.useNative && idx === price.items.length - 1" :content="tr('每百万 Token')"><span class="mc-price-unit">/ 1M</span></ElTooltip>
                      </span>
                      <ElTooltip :content="cell.val"><span class="mc-price-v num">{{ cell.val }}</span></ElTooltip>
                    </div>
                  </div>
                  <div v-if="price.search" class="mc-search-price">
                    <span>{{ tr('联网搜索') }}</span>
                    <ElTooltip :content="price.search"><span class="mc-price-v num">{{ price.search }}</span></ElTooltip>
                  </div>
                </div>
              </div>
              <div v-else-if="item.guestVisible === false" class="mc-price-box mc-price-empty">{{ privatePriceHint }}</div>
              <div v-else-if="item.priceHidden" class="mc-price-box mc-price-empty">{{ tr('价格未公开') }}</div>
              <div v-else class="mc-price-box mc-price-empty">
                {{ directoryTeam ? tr('暂未获取到团队报价') : tr('暂无公开参考价') }}
                <ElButton class="btn btn-sm" :disabled="retrying.has(item.publicModel)" @click.stop="retryPrice(item)">{{ tr('重试报价') }}</ElButton>
              </div>
            </article>
          </div>

          <!-- Infinite Scroll Sentinel & Status Footer -->
          <div ref="sentinelRef" class="scroll-footer">
            <div v-if="loadingMore" class="scroll-status">
              <Loader2 :size="15" class="spin" />
              <span>{{ tr('正在加载更多模型…') }}</span>
            </div>
            <ElButton v-else-if="hasMore" class="btn btn-sm" @click="loadMore"> {{ tr('加载更多（剩余 {0} 个）', [Math.max(0, total - items.length)]) }} </ElButton>
            <div v-else class="scroll-end num">
              <span class="end-line" />
              <span>{{ tr('已展示全部 {0} 个模型', [visibleCount]) }}</span>
              <span class="end-line" />
            </div>
          </div>
        </template>

        <div v-else-if="!loading" class="card empty-state">
          <Search :size="26" class="u-disabled" />
          <div v-if="directoryTeam && (!directoryTeam.models?.length || (!activeFilterChips.length && !filter.q))">{{ emptyModelReason(directoryTeam) || tr('当前团队暂无已上架模型，请联系管理员确认模型状态。') }}</div>
          <div v-else>{{ tr('当前筛选条件下未找到匹配模型') }}</div>
          <ElButton v-if="activeFilterChips.length || filter.q" class="btn btn-sm" @click="resetFilters">{{ tr('清空筛选条件') }}</ElButton>
        </div>
      </div>
    </div>

    <!-- Model Detail + Quickstart Dialog -->
    <EditorDialog ref="detailDialog" class="modal modal-lg" @cancel="cancelDetail">
      <AuthModal v-if="loginIntent" ref="loginPanel" :model-intent="loginIntent" :site-name="session.siteSettings.siteName || 'Zooway'"
        @close="finishLogin" @toast="(...args) => emit('toast', ...args)" />
      <KeyIssuePanel v-if="issuingKey && directoryTeam" ref="issuePanel" :team="directoryTeam" @close="backToDetail"
        @open-playground="leaveDetail('playground', $event)" @navigate="leaveDetail($event)" @toast="(...args) => emit('toast', ...args)" />
      <div v-if="selected" v-show="!loginIntent && !issuingKey" class="modal-inner">
        <div class="modal-header">
          <div class="u-row u-gap-4">
            <VendorLogo :model="selected" :vendor-id="selected.vendor?.id" :vendor-name="selected.vendor?.name" :logo-url="selected.vendor?.logoUrl" :size="40" />
            <div>
              <div class="model-name-line">
                <h3>{{ selected.displayName || selected.publicModel }}</h3>
                <ElTag size="small" type="info" v-if="selected.guestVisible === false" class="model-badge private-badge"><LockKeyhole :size="12" aria-hidden="true" />{{ tr('私有') }}</ElTag>
                <ElTag size="small" v-if="selectedBadge" class="model-badge" :type="selectedBadge.tone">{{ selectedBadge.label }}</ElTag>
              </div>
              <div class="model-subtitle">
                <span class="mono">{{ selected.publicModel }}</span>
                <ElTag size="small" type="info">{{ categoryLabel(selected.category) }}</ElTag>
                <ElTag size="small" type="info" v-if="lifecycleLabel(selected.lifecycle)">{{ lifecycleLabel(selected.lifecycle) }}</ElTag>
                <ElTag size="small" type="info" v-if="selected.license">{{ selected.license }}</ElTag>
              </div>
            </div>
          </div>
          <LanguageSwitch />
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="closeDetail">
            <X :size="16" :stroke-width="1.8" />
          </ElButton>
        </div>

        <div ref="detailBody" class="modal-body">
          <p v-if="checkingModel" class="sub" role="status">{{ tr('正在核对团队授权与个人 Key…') }}</p>
          <ElAlert :closable="false" show-icon type="warning" v-else-if="!siteView && !canUseModel" role="alert">
            {{ tr('无法核对所选模型和协议，请重试或重新选择。') }}
            <ElButton class="btn btn-sm"
              @click="readDetail({ publicModel: selected.publicModel, category: selected.category, tab: detailCodeTab })">{{ tr('重试') }}</ElButton>
          </ElAlert>
          <ElAlert :closable="false" show-icon type="info" v-else-if="resumePlayground && directoryTeam" role="status">
            {{ directoryTeam.internalUse ? tr('已核对「{0}」的模型授权。用量计入部门。', [directoryTeam.name]) : tr('已核对「{0}」的模型授权。进入在线体验后，请在发送前核对费用。', [directoryTeam.name]) }}
          </ElAlert>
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
            >{{ tr('官方文档') }}<ExternalLink :size="14" :aria-label="tr('新窗口')" /></a>
          </p>

          <div class="spec-grid">
            <div class="spec-box">
              <div class="hint">{{ tr('厂商与上架时间') }}</div>
              <div>{{ selected.vendor?.name }} · {{ displayReleaseDate(selected) }}</div>
            </div>
            <div class="spec-box">
              <div class="hint">{{ tr('上下文 / 最大输出') }}</div>
              <ElTooltip :content="contextLimits(selected, exactLimit)">
                <div class="num" tabindex="0">{{ contextLimits(selected) }}</div>
              </ElTooltip>
            </div>
            <div class="spec-box">
              <div class="hint">{{ tr('输入 / 输出模态') }}</div>
              <div>{{ modalityLabels(selected.inputModalities) }} → {{ modalityLabels(selected.outputModalities) }}</div>
            </div>
            <div class="spec-box">
              <div class="hint">{{ tr('开放协议') }}</div>
              <div class="proto-pills">
                <ElTag size="small" type="info" v-for="pr in selected.protocols || []" :key="pr" class="mono">{{ pr }}</ElTag>
              </div>
            </div>
          </div>

          <section v-if="selected.aliases?.length" class="modal-section" aria-labelledby="channel-aliases">
            <div class="modal-section-head">
              <h3 id="channel-aliases">{{ tr('可用渠道别名') }}</h3>
              <span class="sub">{{ directoryTeam?.internalUse ? tr('用别名指定上游渠道，协议以该别名为准。') : tr('用别名指定上游渠道，协议和价格以该别名为准。') }}</span>
            </div>
            <div class="channel-aliases">
              <div v-for="alias in selected.aliases" :key="alias.publicModel" class="alias-option">
              <ElButton class="btn channel-alias"
                :aria-label="tr('复制渠道别名 {0}{1}', [alias.publicModel, alias.guestVisible === false ? tr('（私有）') : ''])"
                @click="copyModelId(alias.publicModel)">
                <span class="mono">{{ alias.publicModel }}</span>
                <ElTag size="small" type="info" v-if="alias.guestVisible === false" class="private-badge">{{ tr('私有') }}</ElTag>
                <Check v-if="copiedModel === alias.publicModel" :size="14" class="u-ok" />
                <Copy v-else :size="14" />
              </ElButton>
              <ElButton v-if="!siteView" class="btn btn-sm" :disabled="checkingModel"
                @click="readDetail({ publicModel: alias.publicModel, category: selected.category })">{{ tr('查看此渠道') }}</ElButton>
              </div>
            </div>
          </section>

          <div v-if="selected.category !== 'batch' && selected.protocolSupport?.length" class="modal-section">
            <div class="modal-section-head">
              <h3>{{ tr('协议支持与转换说明') }}</h3>
              <span v-if="hasProtocolConversion(selected)" class="sub">{{ conversionRequirement }}</span>
              <ElButton v-if="hasProtocolConversion(selected) && directoryTeam?.teamAdmin && !directoryTeam.allowProtocolConversion"
                class="btn btn-sm" @click="leaveDetail('settings')">
                {{ tr('管理团队协议') }}<ArrowUpRight :size="14" aria-hidden="true" />
              </ElButton>
            </div>
            <div class="table-wrap modal-table-wrap">
              <ElTable class="zw-table" table-layout="auto" :data="selected.protocolSupport" row-key="protocol">
                <ElTableColumn :label="tr('入口协议')">
                  <template #default="{ row: ps }"><div class="mono u-medium u-nowrap">{{ ps.protocol }}</div></template>
                </ElTableColumn>
                <ElTableColumn :label="tr('承载模式')">
                  <template #default="{ row: ps }"><ElTag size="small" :type="protocolTagType(ps.mode)">{{ protocolModeLabel(ps.mode) }}</ElTag></template>
                </ElTableColumn>
                <ElTableColumn :label="tr('出站映射与已知限制')">
                  <template #default="{ row: ps }">
                    <div class="u-size-12 u-secondary">
                      <template v-if="ps.conversions?.length">
                        <div v-for="(conv, cIdx) in ps.conversions" :key="cIdx" class="u-mb-2">
                          <span class="mono u-medium">→ {{ conv.outboundProtocol }}</span>
                          <span v-if="conv.limitations?.length">{{ tr('：{0}', [conv.limitations.join(tr('；'))]) }}</span>
                        </div>
                      </template>
                      <span v-else>{{ tr('上游原生透传，无额外协议转换损耗') }}</span>
                    </div>
                  </template>
                </ElTableColumn>
              </ElTable>
            </div>
          </div>

          <ElAlert :closable="false" show-icon type="info" v-if="selectedQuote?.mode === 'INTERNAL'">{{ tr('用量计入部门，不向成员收费。') }}</ElAlert>
          <div v-else class="modal-section">
            <div class="modal-section-head">
              <h3>{{ selected.category === 'batch' ? tr('离线 Batch 计价明细') : tr('计价明细') }}</h3>
              <div class="u-actions u-gap-2">
                <ElTag size="small" type="primary" v-if="selectedQuote">{{ modeLabel(selectedQuote.mode) }}</ElTag>
                <ElTag size="small" type="success" v-if="formatDiscount(selectedQuote?.discount)"> {{ tr('签约 {0} 折', [formatDiscount(selectedQuote?.discount)]) }} </ElTag>
              </div>
            </div>
            <div v-if="selectedPriceTables.length" class="u-stack u-gap-3">
              <div v-for="tbl in selectedPriceTables" :key="tbl.currency" class="table-wrap modal-table-wrap">
                <div v-if="selectedPriceTables.length > 1" class="u-caption u-compact-row u-semibold u-bottom-divider"> {{ tr('币种：{0}', [tbl.currency]) }}
                </div>
                <ElTable v-if="!tbl.useNative && tbl.text.length" class="zw-table" table-layout="auto" :data="tbl.text" row-key="key">
                  <ElTableColumn :label="tr('计费项')">
                    <template #default="{ row }"><div class="u-medium">{{ row.label }}</div></template>
                  </ElTableColumn>
                  <ElTableColumn :label="tr('计价单位')">
                    <template #default="{ row }"><div class="u-muted">{{ row.unit }}</div></template>
                  </ElTableColumn>
                  <ElTableColumn v-if="directoryTeam && selectedQuote.mode !== 'CONTRACT_NET'" :label="tr('刊例参考价')">
                    <template #default="{ row }"><div class="num u-muted">{{ row.list ?? '—' }}</div></template>
                  </ElTableColumn>
                  <ElTableColumn>
                    <template #header>
                      {{ directoryTeam ? tr('团队适用单价') : tr('公开参考价') }} ({{ tbl.currency }})
                    </template>
                    <template #default="{ row }"><div class="num u-semibold u-accent">{{ row.payable ?? '—' }}</div></template>
                  </ElTableColumn>
                </ElTable>
                <ElTable v-if="tbl.native.length" class="zw-table" table-layout="auto" :data="tbl.native" row-key="key">
                  <ElTableColumn :label="tr('计费维度')">
                    <template #default="{ row }"><div class="u-medium">{{ row.label }}</div></template>
                  </ElTableColumn>
                  <ElTableColumn :label="tr('内部键')">
                    <template #default="{ row }"><div class="mono u-muted">{{ row.key }}</div></template>
                  </ElTableColumn>
                  <ElTableColumn v-if="directoryTeam && selectedQuote.mode !== 'CONTRACT_NET'" :label="tr('刊例价')">
                    <template #default="{ row }"><div class="num u-muted">{{ row.list ?? '—' }}</div></template>
                  </ElTableColumn>
                  <ElTableColumn>
                    <template #header>
                      {{ directoryTeam ? tr('团队适用单价') : tr('公开参考价') }} ({{ tbl.currency }})
                    </template>
                    <template #default="{ row }"><div class="num u-semibold u-accent">{{ row.payable ?? '—' }}</div></template>
                  </ElTableColumn>
                </ElTable>
              </div>
            </div>
            <div v-else-if="selected.guestVisible === false" class="mc-price-box mc-price-empty">{{ privatePriceHint }}</div>
            <div v-else-if="selected.priceHidden" class="mc-price-box mc-price-empty">{{ tr('价格未公开') }}</div>
            <ElAlert :closable="false" show-icon type="info" v-else class="u-m-0">
              {{ directoryTeam ? tr('暂未获取到团队报价') : tr('暂无公开参考价') }}
              <ElButton class="btn btn-sm" :disabled="retrying.has(selected.publicModel)" @click="retryPrice(selected)">{{ tr('重试报价') }}</ElButton>
            </ElAlert>
          </div>

          <!-- Light-Theme Quickstart Example -->
          <div class="modal-section">
            <div class="modal-section-head">
              <h3>
                <Terminal :size="14" class="u-accent" />
                <span>{{ tr('API 接入示例') }}</span>
              </h3>
              <div class="u-actions-group">
                <div v-if="detailCodeTabs.length > 1" class="tabs u-m-0">
                  <ElButton
                    link v-for="t in detailCodeTabs" :key="t.id" class="tab-btn"
                    :class="{ active: detailCodeTab === t.id }" @click="detailCodeTab = t.id">
                    {{ t.label }}
                  </ElButton>
                </div>
                <ElButton class="btn btn-sm" @click="copyDetailSnippet">
                  <Check v-if="copiedCode" :size="13" />
                  <Copy v-else :size="13" />
                  <span>{{ copiedCode ? tr('已复制') : tr('复制') }}</span>
                </ElButton>
              </div>
            </div>
            <pre class="code-block"><code>{{ detailSnippet }}</code></pre>
          </div>
        </div>

        <div class="modal-footer">
          <ElButton class="btn" @click="copyModelId(selected.publicModel)">
            <Check v-if="copiedModel === selected.publicModel" :size="14" :stroke-width="1.8" />
            <Copy v-else :size="14" :stroke-width="1.8" />
            <span>{{ copiedModel === selected.publicModel ? tr('已复制') : tr('复制模型名') }}</span>
          </ElButton>
          <span v-if="siteView" class="scope-note">{{ tr('全站模型仅供查看，调用权限以团队授权为准。') }}</span>
          <ElButton v-else class="btn" :disabled="!canUseModel" @click="issueSelectedModel">
            <KeyRound :size="14" :stroke-width="1.8" />
            <span>{{ tr('签发 API Key') }}</span>
          </ElButton>
          <ElButton v-if="!siteView && selected.category === 'chat'" class="btn btn-primary" :disabled="!canUseModel"
            @click="trySelectedModel">
            <span>{{ tr('在线体验') }}</span><ArrowUpRight :size="14" aria-hidden="true" />
          </ElButton>
        </div>
      </div>
    </EditorDialog>
  </div>
</template>

<style scoped>
.alias-option { display: flex; align-items: center; gap: var(--space-2); flex-wrap: wrap; min-width: 0; }
.model-docs svg { margin-inline-start: var(--space-2); vertical-align: text-bottom; }
.market-head { margin-bottom: var(--space-5); }

.market-layout {
  display: grid;
  grid-template-columns: 236px minmax(0, 1fr);
  grid-template-rows: auto 1fr;
  gap: var(--space-5);
  align-items: start;
}

/* Left Faceted Filter Rail */
.facet-rail {
  grid-area: 1 / 1 / 3 / 2;
  position: sticky;
  top: 74px;
  max-height: calc(100vh - 94px);
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.facet-head {
  padding: var(--space-4) var(--space-5);
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.facet-head-title {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  font-size: var(--font-size-13);
  font-weight: var(--weight-semibold);
  color: var(--text);
}
.facet-badge {
  padding: 0 var(--space-2);
  height: 18px;
  line-height: 18px;
  border-radius: var(--radius-full);
  background: var(--accent);
  color: var(--surface);
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
}
.facet-body {
  padding: var(--space-4) var(--space-4) var(--space-5);
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}
.facet-group {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}
.facet-label {
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  color: var(--text-muted);
  padding: 0 var(--space-2);
}
.facet-list {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}
.facet-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  width: 100%;
  padding: var(--space-3);
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-secondary);
  font-size: var(--font-size-13);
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
  font-weight: var(--weight-semibold);
}
.facet-row-left {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
  min-width: 0;
}
.facet-count {
  font-size: var(--font-size-12);
  color: var(--text-muted);
}
.facet-row.active .facet-count {
  color: var(--accent-soft-text);
}

.facet-chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
.facet-chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--text-secondary);
  font-size: var(--font-size-12);
  cursor: pointer;
  transition: background-color var(--dur-fast) var(--ease-apple), border-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.facet-chip:hover {
  border-color: var(--border-strong);
  color: var(--text);
}
.facet-chip.active {
  background: var(--accent-soft);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
  color: var(--accent-soft-text);
  font-weight: var(--weight-medium);
}
.chip-n {
  font-size: var(--font-size-12);
  opacity: 0.7;
}

/* Right Main Column */
.market-main {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
  min-width: 0;
}
.market-toolbar {
  grid-column: 2;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
}
.toolbar-left {
  display: flex;
  align-items: center;
  gap: var(--space-3);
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
  padding: var(--space-1);
  display: inline-flex;
  align-items: center;
}
.result-count {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1) var(--space-3);
  font-size: var(--font-size-12);
  color: var(--text-muted);
  white-space: nowrap;
}
.result-count strong { color: var(--text); font-weight: var(--weight-semibold); }
.mobile-filter-btn { display: none; }

.active-chips-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
.active-chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-1) var(--space-3);
  border-radius: var(--radius-full);
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  font-size: var(--font-size-12);
  font-weight: var(--weight-medium);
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
  column-gap: var(--space-4);
}
@media (min-width: 600px) {
  .model-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    /* The four subgrid tracks end with the quote, which may include a Batch rate. */
    grid-auto-rows: auto auto auto minmax(min-content, 1fr);
    align-items: stretch;
  }
}
@media (min-width: 840px) {
  .model-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}

.model-card {
  position: relative;
  overflow: hidden;
  min-width: 0;
  margin-bottom: var(--space-4);
  padding: var(--space-6) var(--space-5) var(--space-5);
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  grid-template-rows: subgrid;
  grid-row: span 4;
  row-gap: var(--space-3);
  cursor: pointer;
  transition: box-shadow var(--dur-mid) var(--ease-apple), border-color var(--dur-fast) var(--ease-apple);
}
.model-card:hover {
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
  box-shadow: var(--shadow-card);
}
.private-badge {
  background: color-mix(in srgb, var(--accent) 7%, var(--surface-subtle));
  color: var(--text-secondary);
}
.scope-note {
  font-size: var(--font-size-12);
  color: var(--text-secondary);
}
.mc-head > .private-badge {
  position: absolute;
  top: 0;
  left: 0;
  height: 18px;
  padding: 0 var(--space-3) 0 var(--space-2);
  gap: var(--space-1);
  border-radius: 0 0 var(--radius-sm) 0;
  font-size: var(--font-size-12);
  line-height: 18px;
}
.mc-head {
  display: flex;
  align-items: flex-start;
  gap: var(--space-3);
}
.mc-title-col {
  min-width: 0;
  flex: 1;
}
.mc-title-row {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}
.mc-title-row .el-tag {
  flex: none;
  justify-content: center;
  width: 20px;
  min-width: 0;
  height: 20px;
  padding: 0;
  border-radius: var(--radius-sm);
}
.mc-title-row .model-badge:lang(en) {
  width: auto;
  padding-inline: var(--space-2);
  font-size: var(--font-size-12);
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
  font-size: var(--font-size-13);
  font-weight: var(--weight-semibold);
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
  gap: var(--space-2);
  font-weight: var(--weight-semibold);
  overflow-wrap: anywhere;
}
.model-subtitle {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-3);
  margin-top: var(--space-1);
  color: var(--text-muted);
}
.model-subtitle > span {
  font-size: var(--font-size-12);
  line-height: 18px;
}
.model-badge {
  flex: none;
  justify-content: center;
  min-width: 26px;
  padding: var(--space-1) var(--space-3);
  border-radius: var(--radius-full);
  font-weight: var(--weight-semibold);
  line-height: 16px;
}
.mc-pill {
  padding: var(--space-1) var(--space-2);
  font-size: var(--font-size-12);
  line-height: 16px;
}
.mc-id-btn {
  margin-top: var(--space-hairline);
  display: flex;
  width: fit-content;
  line-height: 16px;
  align-items: center;
  gap: var(--space-2);
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--text-muted);
  font-size: var(--font-size-12);
  cursor: pointer;
  max-width: 100%;
}
.mc-id-btn span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.mc-id-btn:hover { color: var(--accent-soft-text); }
.mc-copy-ic { opacity: 0.6; flex-shrink: 0; }
.mc-id-btn:hover .mc-copy-ic { opacity: 1; }

.mc-desc {
  margin: 0;
  font-size: var(--font-size-12);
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
  gap: var(--space-1);
}
.mc-tag {
  padding: var(--space-hairline) var(--space-1);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: var(--font-size-12);
  color: var(--text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.mc-tag-cat {
  flex-shrink: 0;
  background: var(--accent-soft);
  border-color: transparent;
  color: var(--accent-soft-text);
  font-weight: var(--weight-medium);
}
.mc-tag-more {
  flex-shrink: 0;
  color: var(--text-muted);
}

.mc-price-box {
  min-height: 48px;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  align-self: stretch;
  align-content: center;
}
.mc-price-row { display: grid; width: 100%; gap: var(--space-2); min-width: 0; }
.mc-price-cols {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-2);
  min-width: 0;
}
.mc-price-cell {
  display: grid;
  gap: var(--space-1);
  min-width: 0;
  line-height: 16px;
  font-size: var(--font-size-12);
  color: var(--text-muted);
}
.mc-price-cols.mc-native {
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-1);
}
.mc-native .mc-price-cell,
.mc-search-price {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--space-3);
  min-width: 0;
  font-size: var(--font-size-12);
  color: var(--text-muted);
  line-height: 16px;
}
.mc-search-price {
  border-top: 1px solid var(--border-subtle);
  padding-top: var(--space-2);
}
.mc-price-k { min-width: 0; overflow-wrap: anywhere; }
.mc-price-v {
  min-width: 0;
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  font-variant-numeric: tabular-nums;
  line-height: 1.5;
  overflow-wrap: anywhere;
  color: var(--text);
}
.mc-price-unit {
  font-size: var(--font-size-12);
  margin-left: var(--space-1);
  color: var(--text-muted);
  white-space: nowrap;
}
.mc-price-empty {
  font-size: var(--font-size-12);
  color: var(--text-muted);
  justify-content: flex-start;
}

.scroll-footer {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: var(--space-1) 0 var(--space-2);
  min-height: 32px;
}
.scroll-status {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
  font-size: var(--font-size-12);
  color: var(--text-muted);
}
.scroll-end {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  width: 100%;
  font-size: var(--font-size-12);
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
  color: var(--accent-soft-text);
  font-weight: var(--weight-medium);
  text-decoration: none;
}
.model-docs:hover { text-decoration: underline; }
.channel-aliases {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-3);
}
.channel-alias {
  max-width: 100%;
  min-height: 36px;
  height: auto;
  padding: var(--space-3);
  white-space: normal;
  text-align: left;
}
.channel-alias .mono { min-width: 0; overflow-wrap: anywhere; }
.channel-alias .el-tag, .channel-alias svg { flex: none; }
.channel-alias svg { color: var(--text-muted); }

.spec-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-3);
}
.spec-box {
  padding: var(--space-3) var(--space-4);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
}
.spec-box .hint {
  font-size: var(--font-size-12);
  color: var(--text-muted);
  margin-bottom: var(--space-2);
}
.proto-pills {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
.modal-table-wrap {
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  flex-shrink: 0;
}
.modal-table-wrap :deep(td .num) { overflow-wrap: anywhere; }

.market-layout.narrow { grid-template-columns: minmax(0, 1fr); grid-template-rows: auto; }
.narrow .market-toolbar, .narrow .facet-rail { grid-area: auto; }
.narrow .mobile-filter-btn.btn { display: inline-flex; flex: none; white-space: nowrap; padding-inline: var(--space-3); }
.narrow .facet-rail:not(.open) { display: none; }
.narrow .facet-rail { position: static; max-height: none; }
@media (width < 600px) {
  .spec-grid { grid-template-columns: minmax(0, 1fr); }
  .modal-header, .modal-footer { flex-wrap: wrap; overflow-wrap: anywhere; }
}
</style>
