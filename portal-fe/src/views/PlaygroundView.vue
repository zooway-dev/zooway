<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Copy, FileText, KeyRound, Play, RotateCcw, Sparkles, Terminal } from 'lucide-vue-next'
import { emptyModelReason, formatExactDecimal, formatSummaryMoney, isUnknownSentinel, requestChargeLabel } from '../utils/format.js'
import { validModelKey } from '../utils/modelKey.js'
import { copySupportReport } from '../utils/supportReport.js'
import ContextTip from '../components/ContextTip.vue'
import { portalApi, session, uuid } from '../api/client.js'
import { createSseStreamParser, parseNonStreamPreview, readModelPreview, readPlaygroundPreview } from '../api/modelPreview.js'

const props = defineProps({
  team: { type: Object, required: true },
  preset: { type: Object, default: null },
})
const emit = defineEmits(['toast', 'navigate', 'inspect-inference'])

const debugKey = ref(false)
const chatModels = ref([])
const loadingModels = ref(false)
const modelError = ref('')
const wallet = ref(null)
const walletStatus = ref('')
function walletDescription(format) {
  const w = wallet.value
  if (!w) return walletStatus.value || '正在查询余额…'
  if (w.billingMode === 'POSTPAID') {
    if (isUnknownSentinel(w.creditLimit)) return '后付 · 授信无限制'
    const currency = w.creditCurrency || 'CNY'
    return `后付 · 已用授信 ${format(w.creditUsed, currency)} / ${format(w.creditLimit, currency)}`
  }
  return `可用余额 ${format(w.available, w.currency || 'CNY')}`
}
const walletLabel = computed(() => walletDescription(formatSummaryMoney))
const walletTitle = computed(() => walletDescription(formatExactDecimal))
const running = ref(false)
const modelKey = ref('')
let activeCall
const form = reactive({
  keyId: '',
  publicModel: '',
  protocol: 'openai-chat',
  stream: true,
  maxTokens: '',
  systemPrompt: '你是 Zooway 助手，请用简洁清晰的结构化中文回答。',
  userPrompt: '请帮我列出在生产环境接入大模型网关时，最需要关注的 3 个高可用设计要点。',
})

const messages = ref([])
const messagesEl = ref(null)
const promptInputEl = ref(null)
const lastMeta = ref(null)

function scrollMessagesToBottom() {
  nextTick(() => {
    const el = messagesEl.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

function syncPromptHeight() {
  const el = promptInputEl.value
  if (!el) return
  if (typeof CSS !== 'undefined' && typeof CSS.supports === 'function' && CSS.supports('field-sizing', 'content')) {
    el.style.height = ''
    return
  }
  el.style.height = 'auto'
  el.style.height = `${Math.min(156, Math.max(48, el.scrollHeight))}px`
}

function onPromptKeydown(event) {
  if (event.key !== 'Enter' || event.shiftKey) return
  if (event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  runTest()
}

const teamKeys = computed(() => (session.demo?.keys || []).filter(k => k.teamId === props.team.id))
const selectedKey = computed(() => teamKeys.value.find(k => k.id === form.keyId) || teamKeys.value[0])
const availableModels = computed(() => {
  const list = chatModels.value.map(m => m.publicModel)
  const allowed = debugKey.value && session.mode === 'demo' && selectedKey.value?.allowedModels
  return allowed?.length ? list.filter(m => allowed.includes(m)) : list
})
const protocols = ['openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini']
const keyReady = computed(() => {
  if (!debugKey.value) return true
  return session.mode === 'demo' ? !!selectedKey.value : validModelKey(modelKey.value.trim())
})
const ready = computed(() => !running.value && !!form.publicModel && !!form.userPrompt.trim() && keyReady.value)
const unavailable = computed(() => {
  if (loadingModels.value) return '正在读取对话模型…'
  if (modelError.value) return modelError.value
  if (availableModels.value.length) return ''
  if (chatModels.value.length) return '当前 API Key 未授权对话模型，请切换 Key 或关闭指定 Key 调试。'
  return emptyModelReason(props.team) || '当前团队暂无已上架的对话模型，请联系管理员确认模型与协议授权。'
})

const samplePrompts = [
  '请帮我列出在生产环境接入大模型网关时，最需要关注的 3 个高可用设计要点。',
  '写一段 Python 代码，使用 OpenAI Responses API 发起流式对话并打印最终 usage。',
  '对比 Prompt 缓存命中与未命中在多轮客服场景下的成本差异。',
]

let viewRevision = 0
let walletRevision = 0

async function loadWallet(signal) {
  const revision = ++walletRevision
  try {
    const result = await portalApi.getWallet(props.team.id, signal)
    if (revision === walletRevision && !signal?.aborted) {
      wallet.value = result
      walletStatus.value = result ? '' : '余额暂不可用'
    }
  } catch {
    if (revision === walletRevision && !signal?.aborted) {
      wallet.value = null
      walletStatus.value = '余额暂不可用'
    }
  }
}

async function loadModels() {
  const revision = viewRevision
  const teamId = props.team.id
  const models = []
  loadingModels.value = true
  modelError.value = ''
  try {
    for (let page = 0; ; page++) {
      const result = await portalApi.listModels({ category: 'chat', page, size: 100, byPublication: true }, teamId)
      if (revision !== viewRevision) return
      models.push(...result.items)
      if (!result.items.length || models.length >= result.total) break
    }
    chatModels.value = models.filter(m => protocols.some(p => m.protocols?.includes(p)))
    selectAvailableModel()
  } catch {
    if (revision === viewRevision) modelError.value = '暂时无法加载对话模型，请重试。'
  } finally {
    if (revision === viewRevision) loadingModels.value = false
  }
}

watch(() => props.preset, preset => {
  debugKey.value = !!preset?.keyId
  form.keyId = preset?.keyId || teamKeys.value[0]?.id || ''
  form.publicModel = ''
  selectAvailableModel()
}, { immediate: true })

function selectAvailableModel() {
  const list = availableModels.value
  if (list.includes(form.publicModel)) return
  // 从详情页进入时，授权或目录可能已改变。不能静默替用户换成另一款计费模型。
  const preferred = props.preset?.publicModel || list[0]
  form.publicModel = list.includes(preferred) ? preferred : ''
}

watch([debugKey, selectedKey], selectAvailableModel)

watch(() => form.publicModel, model => {
  const supported = chatModels.value.find(m => m.publicModel === model)?.protocols || []
  if (!supported.includes(form.protocol)) form.protocol = protocols.find(p => supported.includes(p)) || 'openai-chat'
})

function toggleDebugKey() {
  debugKey.value = !debugKey.value
  modelKey.value = ''
  if (!form.keyId) form.keyId = teamKeys.value[0]?.id || ''
}

async function runTest() {
  if (!ready.value) return
  if (session.mode === 'live') return runLive()
  running.value = true
  const revision = viewRevision
  const reqId = uuid()
  const userText = form.userPrompt.trim()
  form.userPrompt = ''
  messages.value.push({ role: 'user', content: userText })
  const assistantMsg = reactive({
    role: 'assistant',
    content: '',
    reasoning: '',
    rawEvents: '',
    rawFrameCount: 0,
    model: form.publicModel,
    protocol: form.protocol,
  })
  messages.value.push(assistantMsg)
  scrollMessagesToBottom()

  const replyChunks = [
    `已通过 ${form.protocol} 协议成功调用 ${form.publicModel}（${debugKey.value ? selectedKey.value.keyPrefix : '在线体验'}）：\n\n`,
    '1. 多渠道有序故障切换：对上游 429 与 5xx 在响应提交前自动切换至同模型备用接入点，配合 Key 级渠道亲和稳定缓存命中。\n',
    '2. 四维并发与预付保护：通过团队 / Key / 模型 / 渠道四维限流与单 Key 日/月预算上限，防止业务异常流量刷爆钱包。\n',
    '3. 全链路 X-Request-Id 对账：每次调用统一返回 X-Request-Id，断连后仍准确完成终态 Token 核算与对账。',
  ]

  const start = performance.now()
  let ttft = null
  if (form.stream) {
    const parser = createSseStreamParser('openai-chat')
    const ssePayloads = [
      ...replyChunks.map(piece => JSON.stringify({
        id: reqId,
        object: 'chat.completion.chunk',
        model: form.publicModel,
        choices: [{ index: 0, delta: { content: piece }, finish_reason: null }],
      })),
      JSON.stringify({
        id: reqId,
        object: 'chat.completion.chunk',
        model: form.publicModel,
        choices: [],
        usage: { prompt_tokens: 588, completion_tokens: 194, total_tokens: 782, prompt_tokens_details: { cached_tokens: 420 } },
      }),
      '[DONE]',
    ]
    for (let i = 0; i < ssePayloads.length; i++) {
      await new Promise(r => setTimeout(r, i === 0 ? 180 : 120))
      if (viewRevision !== revision) return
      const frame = `data: ${ssePayloads[i]}\n\n`
      assistantMsg.rawEvents += frame
      const events = parser.push(frame)
      for (const ev of events) {
        if ((ev.text || ev.reasoning) && ttft == null) {
          ttft = Math.max(1, Math.round(performance.now() - start))
        }
        if (ev.text) assistantMsg.content += ev.text
        if (ev.reasoning) assistantMsg.reasoning += ev.reasoning
      }
      assistantMsg.rawFrameCount = parser.snapshot().frameCount
      scrollMessagesToBottom()
    }
  } else {
    await new Promise(r => setTimeout(r, 420))
    if (viewRevision !== revision) return
    ttft = Math.max(1, Math.round(performance.now() - start))
    assistantMsg.content = replyChunks.join('')
    scrollMessagesToBottom()
  }

  const durationMs = Math.round(performance.now() - start)
  lastMeta.value = {
    requestId: reqId,
    model: assistantMsg.model,
    httpStatus: 200,
    ttftMs: ttft,
    durationMs,
    cacheHit: 420,
    cacheMiss: 168,
    output: 194,
    charge: {
      ready: true, saleStatus: 'priced', saleAmount: '0.0005', saleCurrency: 'CNY',
      holdState: props.team.billingMode === 'PREPAID' ? 'settled' : 'none',
      holdAmount: '0.01', holdWalletBacked: props.team.billingMode === 'PREPAID',
    },
  }
  // Make the current demo receipt reachable without copying the prompt, generated text or any credential.
  const teamId = props.team.id
  const timestamp = new Date().toISOString()
  const rows = session.demo.inferenceLogs[teamId] ??= []
  rows.unshift({ requestId: reqId, timestamp, publicModel: assistantMsg.model, api: assistantMsg.protocol,
    httpStatus: 200, durationMs, usageTokens: 588 + 194 })
  session.demo.inferenceLogDetails[reqId] = {
    teamId, charge: lastMeta.value.charge, capture: 'full',
    events: [{ timestamp, event: 'request_received', attemptId: 'demo', payload: { publicModel: assistantMsg.model, api: assistantMsg.protocol } }],
  }
  running.value = false
}

async function runLive() {
  activeCall?.abort()
  const call = new AbortController()
  const teamId = props.team.id
  const request = { ...form, userPrompt: form.userPrompt.trim() }
  const usingKey = debugKey.value
  activeCall = call
  running.value = true
  const start = performance.now()
  const meta = reactive({
    httpStatus: null,
    requestId: null,
    timestamp: new Date().toISOString(),
    model: request.publicModel,
    ttftMs: null,
    durationMs: null,
    cacheHit: null,
    cacheMiss: null,
    output: null,
    retryHint: '',
  })
  lastMeta.value = meta
  const promptText = request.userPrompt
  form.userPrompt = ''
  const answer = reactive({
    role: 'assistant',
    model: form.publicModel,
    protocol: form.protocol,
    content: '',
    reasoning: '',
    rawEvents: '',
    rawFrameCount: 0,
    finished: false,
  })
  messages.value.push({ role: 'user', content: promptText }, answer)
  scrollMessagesToBottom()
  const parser = request.stream ? createSseStreamParser(request.protocol) : null
  const applySseEvents = (events) => {
    for (const ev of events) {
      // A stream may deliver an error frame after a successful HTTP handshake.
      if (!ev.text && !ev.reasoning && !ev.done && ev.raw.includes('"error"')) {
        const problem = previewError(ev.raw)
        if (problem) {
          meta.failed = true
          meta.errorCode = problem.code
        }
      }
      if ((ev.text || ev.reasoning) && meta.ttftMs == null) {
        meta.ttftMs = Math.max(1, Math.round(performance.now() - start))
      }
      if (ev.text) answer.content += ev.text
      if (ev.reasoning) answer.reasoning += ev.reasoning
    }
    const snap = parser.snapshot()
    answer.rawFrameCount = snap.frameCount
    answer.outputLimitReached = snap.outputLimitReached
    if (snap.usage) {
      const prompt = snap.usage.promptTokens
      const cached = snap.usage.cachedTokens ?? 0
      meta.cacheHit = cached
      meta.cacheMiss = prompt != null ? Math.max(0, prompt - cached) : null
      meta.output = snap.usage.completionTokens
    }
    scrollMessagesToBottom()
  }
  try {
    const onHeaders = (status, id) => {
      meta.httpStatus = status
      meta.requestId = id
    }
    const onText = text => {
      answer.rawEvents += text
      if (parser && (meta.httpStatus == null || (meta.httpStatus >= 200 && meta.httpStatus < 300))) {
        applySseEvents(parser.push(text))
      } else {
        answer.content += text
      }
    }
    const truncated = usingKey
      ? await readModelPreview(request, modelKey.value.trim(), call.signal, onHeaders, onText)
      : await readPlaygroundPreview(request, teamId, session.token, call.signal, onHeaders, onText)
    const problem = previewError(answer.rawEvents)
    if (problem) {
      answer.content = problem.message
      meta.failed = true
      meta.errorCode = problem.code
      meta.denied = !usingKey && problem.denied
    } else if (parser && (meta.httpStatus == null || (meta.httpStatus >= 200 && meta.httpStatus < 300))) {
      applySseEvents(parser.finish())
      if (!answer.content && !answer.reasoning && !answer.outputLimitReached && answer.rawEvents) {
        answer.content = answer.rawEvents
      }
    } else if (!request.stream && meta.httpStatus >= 200 && meta.httpStatus < 300) {
      const parsed = parseNonStreamPreview(answer.rawEvents, request.protocol)
      answer.content = parsed.content
      answer.reasoning = parsed.reasoning
      answer.outputLimitReached = parsed.outputLimitReached
      if (meta.ttftMs == null) meta.ttftMs = Math.max(1, Math.round(performance.now() - start))
      if (parsed.usage) {
        const prompt = parsed.usage.promptTokens
        const cached = parsed.usage.cachedTokens ?? 0
        meta.cacheHit = cached
        meta.cacheMiss = prompt != null ? Math.max(0, prompt - cached) : null
        meta.output = parsed.usage.completionTokens
      }
    }
    if (truncated) answer.content += '…'
    if (meta.httpStatus === 503 && (answer.rawEvents.includes('WALLET_LEASE_RECALL_PENDING') || answer.rawEvents.includes('WALLET_ADMISSION_BUSY'))) {
      meta.retryHint = '预付钱包额度正在回收或高并发排队中（503），请稍后直接重试。'
    }
  } catch (error) {
    if (!call.signal.aborted) {
      meta.failed = true
      meta.errorCode ??= 'interrupted'
      answer.content ||= '请求中断，请按请求号核对结果与费用。'
      emit('toast', error.message, 'danger')
    }
  } finally {
    answer.finished = true
    meta.durationMs = Math.round(performance.now() - start)
    if (activeCall === call && !call.signal.aborted) {
      running.value = false
      if (meta.failed || meta.httpStatus >= 400) {
        // Keep the failed turn's identity when the user changes models or retries.
        answer.issue = {
          requestId: meta.requestId, timestamp: meta.timestamp, publicModel: meta.model,
          httpStatus: meta.httpStatus, code: meta.errorCode,
        }
      }
      if (meta.requestId && !meta.denied) {
        if (request.stream && !meta.failed) readTiming(meta, teamId, call.signal)
        readCharge(meta, teamId, call.signal)
      }
    }
  }
}

// 网页校验失败时 HTTP 仍可为 200，模型原生错误也可能使用 JSON。
function previewError(text) {
  if (!text.trimStart().startsWith('{')) return null
  try {
    const data = JSON.parse(text)
    if (Number.isInteger(data.code) && data.code !== 200 && Object.hasOwn(data, 'data')) {
      return { message: data.message || '请求未通过校验', code: data.code, denied: [400, 401, 403, 422].includes(data.code) }
    }
    const problem = data.error || (data.type === 'response.failed' && data.response?.error)
    return problem?.message ? { message: problem.message, code: problem.code ?? problem.type } : null
  } catch {
    return null
  }
}

const receiptDelays = [0, 500, 1500, 3000]
async function readCharge(meta, teamId, signal) {
  for (const delay of receiptDelays) {
    if (delay) await new Promise(resolve => setTimeout(resolve, delay))
    if (signal.aborted || lastMeta.value !== meta) return
    const charge = await portalApi.getRequestBilling(teamId, meta.requestId, signal).catch(() => null)
    if (signal.aborted || lastMeta.value !== meta) return
    if (!charge) break
    meta.charge = charge
    if (charge.holdState === 'review') break
    if (charge.ready && charge.holdState !== 'held' && charge.saleStatus !== 'awaiting_outcome') break
  }
  if (!signal.aborted && lastMeta.value === meta) {
    meta.billingChecked = true
    loadWallet(signal)
  }
}

function statusBadgeClass(code) {
  if (code == null || code < 0) return ''
  if (code >= 200 && code < 300) return 'badge-ok'
  if (code >= 500) return 'badge-danger'
  return 'badge-warn'
}

function fmtTtft(ms) {
  if (ms == null) return '—'
  if (Number(ms) < 0) return '未知'
  return `${ms}ms`
}

async function readTiming(meta, teamId, signal) {
  for (const delay of receiptDelays) {
    if (delay) await new Promise(resolve => setTimeout(resolve, delay))
    if (signal.aborted || lastMeta.value !== meta) return
    const result = await portalApi.getRequestTiming(teamId, meta.requestId, signal).catch(() => null)
    if (!result || signal.aborted || lastMeta.value !== meta) return
    if (result.ready) {
      if (result.ttftMs != null && Number(result.ttftMs) >= 0) {
        meta.ttftMs = result.ttftMs
      }
      return
    }
  }
}

async function copyReqId() {
  if (!lastMeta.value?.requestId) return
  try {
    await navigator.clipboard.writeText(lastMeta.value.requestId)
    emit('toast', `已复制 ${lastMeta.value.requestId}`, 'ok')
  } catch {}
}

onMounted(() => {
  loadModels()
  loadWallet()
  nextTick(syncPromptHeight)
})
watch(() => form.userPrompt, () => nextTick(syncPromptHeight))
onBeforeUnmount(() => {
  viewRevision++
  walletRevision++
  modelKey.value = ''
  activeCall?.abort()
})
watch(() => [props.team.id, session.mode], () => {
  viewRevision++
  activeCall?.abort()
  activeCall = null
  running.value = false
  chatModels.value = []
  form.keyId = ''
  form.publicModel = ''
  debugKey.value = false
  wallet.value = null
  walletStatus.value = ''
  modelKey.value = ''
  messages.value = []
  lastMeta.value = null

  loadModels()
  loadWallet()
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>在线体验 Playground</h1>
        <p>选择团队和对话模型即可发送。每次仅发送当前问题和系统提示。</p>
      </div>
      <button class="btn" type="button" :disabled="running" @click="messages = []; lastMeta = null">
        <RotateCcw :size="14" /> 清空对话
      </button>
    </div>

    <div class="pg-layout">
      <!-- Left Config Panel -->
      <aside class="card pg-config">
        <div class="card-header">
          <h2><Terminal :size="15" style="color: var(--accent)" /> 调用参数</h2>
        </div>
        <div class="card-body pg-config-body">
          <div class="field">
            <label for="playground-model">对话模型</label>
            <select id="playground-model" v-model="form.publicModel" :disabled="running || !availableModels.length" class="select pg-select mono">
              <option v-if="!availableModels.length" value="" disabled>{{ loadingModels ? '载入中…' : '暂无可用对话模型' }}</option>
              <option v-else-if="!form.publicModel" value="" disabled>原模型不可用，请重新选择</option>
              <option v-for="m in availableModels" :key="m" :value="m">{{ m }}</option>
            </select>
          </div>

          <div class="field">
            <label for="playground-protocol">开放协议</label>
            <select id="playground-protocol" v-model="form.protocol" :disabled="running" class="select pg-select mono">
              <option value="openai-chat">openai-chat · Chat</option>
              <option value="openai-responses">openai-responses · Responses</option>
              <option value="anthropic-messages">anthropic-messages · Messages</option>
              <option value="google-gemini">google-gemini · Gemini Native</option>
            </select>
          </div>

          <button class="btn pg-debug-toggle" type="button" :disabled="running" :aria-expanded="debugKey" aria-controls="playground-debug-key" @click="toggleDebugKey">
            <KeyRound :size="14" /> 使用指定 API Key 调试
            <span>{{ debugKey ? '收起' : '展开' }}</span>
          </button>
          <div v-if="debugKey" id="playground-debug-key" class="field">
            <template v-if="session.mode === 'live'">
              <label for="playground-model-key">仅本页使用的 API Key</label>
              <input id="playground-model-key" v-model="modelKey" type="password" class="input" placeholder="粘贴当前团队的 sk- 密钥"
                autocomplete="off" spellcheck="false" :disabled="running" :aria-invalid="!!modelKey && !keyReady" aria-describedby="debug-key-tip" />
              <div id="debug-key-tip" class="hint">{{ modelKey && !keyReady ? '请粘贴完整的 sk- 密钥，不能使用脱敏值。' : '按这把密钥的白名单、预算和限流调用。收起后清除密钥并恢复在线体验。' }}</div>
            </template>
            <template v-else>
              <label for="playground-demo-key">演示 API Key</label>
              <select id="playground-demo-key" v-model="form.keyId" class="select pg-select" :disabled="running">
                <option v-if="!teamKeys.length" value="" disabled>当前团队暂无可用 API Key</option>
                <option v-for="k in teamKeys" :key="k.id" :value="k.id">{{ k.name }} · {{ k.keyPrefix }}</option>
              </select>
              <div v-if="selectedKey?.allowedModels?.length" class="hint">此 Key 仅限调用 {{ selectedKey.allowedModels.length }} 个模型</div>
              <button v-if="!teamKeys.length" class="btn btn-sm" type="button" @click="emit('navigate', 'keys')">前往创建 API Key</button>
            </template>
          </div>

          <div class="pg-switch-row">
            <label class="pg-switch-label">
              <input v-model="form.stream" :disabled="running" class="switch" type="checkbox" role="switch" />
              <span>流式输出 (SSE)</span>
            </label>
          </div>

          <div class="field">
            <label for="playground-max-tokens">最大输出 Token (max_tokens)</label>
            <input
              id="playground-max-tokens"
              v-model="form.maxTokens"
              class="input num"
              type="number"
              min="1"
              step="1"
              placeholder="留空表示不传（例如 128）"
            />
            <div class="hint">
              留空则不传该字段，避免误发送无上限输出。
            </div>
          </div>

          <div class="field pg-sys-field">
            <label>System Prompt</label>
            <textarea v-model="form.systemPrompt" class="textarea pg-sys-textarea" rows="3" />
          </div>
        </div>
      </aside>

      <!-- Right Interactive Execution Panel -->
      <section class="card pg-chat">
        <div class="card-header">
          <h2><Sparkles :size="15" style="color: var(--accent)" /> 对话与实时观测</h2>
          <span v-if="lastMeta" class="badge mono" :class="lastMeta.failed ? 'badge-warn' : statusBadgeClass(lastMeta.httpStatus)">
            HTTP {{ lastMeta.httpStatus == null || lastMeta.httpStatus < 0 ? '未知' : lastMeta.httpStatus }} · 首响 {{ fmtTtft(lastMeta.ttftMs) }} · 总计 {{ lastMeta.durationMs ?? '—' }}ms
          </span>
        </div>

        <div v-if="lastMeta?.retryHint" class="alert alert-warn" style="margin: 12px 16px 0; flex-shrink: 0">
          {{ lastMeta.retryHint }}
        </div>
        <div class="pg-live-note">
          <span :title="walletTitle">{{ team.name }} · {{ walletLabel }}</span>
          <span v-if="session.mode === 'demo'">演示数据，不实际扣费</span>
          <span v-else-if="debugKey">由指定 Key 所属团队计费，仅查当前团队本人账单</span>
          <span v-else>发送后按团队计费规则结算</span>
        </div>

        <div ref="messagesEl" class="pg-messages">
          <div v-if="unavailable" class="pg-empty" role="status">
            <p>{{ unavailable }}</p>
            <button v-if="modelError" class="btn btn-sm" type="button" @click="loadModels">重新加载模型</button>
          </div>
          <div v-else-if="!messages.length" class="pg-empty">
            <p style="margin: 0 0 10px; font-weight: 600; color: var(--text)">选择快捷测试问题或输入自定义 Prompt</p>
            <div class="sample-list">
              <button v-for="(sp, i) in samplePrompts" :key="i" type="button" class="sample-btn" @click="form.userPrompt = sp">
                {{ sp }}
              </button>
            </div>
          </div>

          <div v-for="(m, idx) in messages" :key="idx" class="msg-bubble" :class="`msg-${m.role}`">
            <div class="msg-head">
              <strong>{{ m.role === 'user' ? 'User' : m.model }}</strong>
              <span v-if="m.protocol" class="mono" style="font-size: 12px; color: var(--text-muted)">{{ m.protocol }}</span>
            </div>
            <div v-if="m.reasoning" class="msg-reasoning">
              <details>
                <summary>思考过程 ({{ m.reasoning.length }} 字符)</summary>
                <div class="msg-reasoning-body">{{ m.reasoning }}</div>
              </details>
            </div>
            <div v-if="m.finished && m.outputLimitReached && !m.issue && !m.content.trim()" class="alert alert-warn" role="status">
              {{ m.reasoning ? '思考已用完输出额度，未生成正文。' : '已达到输出上限，未生成正文。' }}请调高最大输出 Token（Max Tokens）后重试。
            </div>
            <div v-else class="msg-body">{{ m.content || (m.reasoning ? '' : m.finished ? '本次没有返回文本。' : '正在等待上游首响…') }}</div>
            <button v-if="m.issue" type="button" class="btn btn-sm" style="margin-top: 8px"
              title="只复制排障字段，不含对话和密钥" @click="copySupportReport(emit, team, m.issue)">
              <Copy :size="13" /> 复制报障信息
            </button>
            <details v-if="m.rawEvents" class="raw-sse-details">
              <summary>查看原始事件流{{ m.rawFrameCount ? `（${m.rawFrameCount} 帧）` : '' }}</summary>
              <pre class="raw-sse-pre mono">{{ m.rawEvents }}</pre>
            </details>
          </div>
        </div>

        <div v-if="lastMeta" class="pg-metrics num">
          <span class="pg-req-id">
            <strong>请求号</strong>
            <code class="mono">{{ lastMeta.requestId || '—' }}</code>
            <button v-if="lastMeta.requestId" type="button" class="btn btn-sm btn-ghost btn-icon" style="width: 24px; height: 24px" aria-label="复制 Request ID" title="复制 Request ID" @click="copyReqId"><Copy :size="12" /></button>
            <button
              v-if="lastMeta.requestId"
              type="button"
              class="btn btn-sm btn-ghost"
              style="height: 24px; padding: 0 7px; font-size: 11.5px; color: var(--accent)"
              @click="emit('inspect-inference', lastMeta.requestId, { model: lastMeta.model })"
            >
              <FileText :size="11.5" /> 查推理详情
            </button>
          </span>
          <template v-if="session.mode === 'demo' || lastMeta.output != null">
            <span style="display: inline-flex; align-items: center; gap: 4px">
              <span>命中 {{ lastMeta.cacheHit ?? '—' }} · 未命中 {{ lastMeta.cacheMiss ?? '—' }} · 输出 {{ lastMeta.output ?? '—' }}</span>
              <ContextTip
                title="Token 计费分项说明"
                summary="命中缓存和未命中的输入 Token 分别计量。结算金额以团队账单为准。"
              />
            </span>
          </template>
          <strong v-if="lastMeta.denied" class="pg-cost" role="status">未通过调用校验</strong>
          <strong v-else-if="lastMeta.billingChecked && !lastMeta.charge?.ready" class="pg-cost" role="status">暂未查到费用记录</strong>
          <strong v-else-if="lastMeta.requestId" class="pg-cost" role="status"
            :title="lastMeta.charge?.ready ? requestChargeLabel(lastMeta.charge, wallet?.currency || wallet?.creditCurrency, formatExactDecimal) : ''">
            {{ running && !lastMeta.charge ? '费用待结算' : requestChargeLabel(lastMeta.charge, wallet?.currency || wallet?.creditCurrency) }}
          </strong>
          <button v-if="lastMeta.requestId && !running" type="button" class="btn btn-sm" @click="emit('navigate', 'billing', { requestId: lastMeta.requestId, model: lastMeta.model })">查看账单</button>
        </div>

        <form class="pg-input-bar" @submit.prevent="runTest">
          <div class="pg-composer">
            <textarea
              ref="promptInputEl"
              v-model="form.userPrompt"
              class="pg-prompt-input"
              aria-label="测试提示词输入"
              rows="2"
              placeholder="输入测试内容…"
              @keydown="onPromptKeydown"
              @input="syncPromptHeight"
            />
            <div class="pg-composer-foot">
              <span class="pg-composer-hint">Enter 发送 · Shift+Enter 换行</span>
              <button
                class="btn btn-primary pg-send-btn"
                type="submit"
                :disabled="!ready"
              >
                <Play :size="13.5" /> {{ running ? '调用中…' : debugKey ? '发送测试' : '发送' }}
              </button>
            </div>
          </div>
        </form>
      </section>
    </div>
  </div>
</template>

<style scoped>
.pg-layout {
  display: grid;
  grid-template-columns: 336px minmax(0, 1fr);
  gap: 16px;
  align-items: stretch;
  height: clamp(520px, calc(100dvh - 236px), 740px);
}
.pg-config,
.pg-chat {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  min-width: 0;
  overflow: hidden;
}
.pg-config > .card-header,
.pg-chat > .card-header {
  min-height: 54px;
  padding: 12px 18px;
  flex-shrink: 0;
}
.pg-config-body {
  flex: 1;
  min-height: 0;
  padding: 16px 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}
.pg-select {
  width: 100%;
  min-width: 0;
  height: 34px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.pg-switch-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
}
.pg-switch-label {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  cursor: pointer;
}
.pg-sys-field {
  flex: 1;
  min-height: 104px;
  display: flex;
  flex-direction: column;
}
.pg-sys-textarea {
  flex: 1;
  min-height: 78px;
  resize: none;
}
.pg-debug-toggle { justify-content: flex-start; flex-shrink: 0; }
.pg-debug-toggle > span { margin-left: auto; color: var(--text-muted); }
.pg-debug-toggle[aria-expanded="true"] { color: var(--accent); }
.pg-live-note {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 4px 12px;
  flex-shrink: 0;
  padding: 8px 18px;
  font-size: 12px;
  color: var(--text-muted);
  background: var(--surface-subtle);
  border-bottom: 1px solid var(--border-subtle);
}
.pg-messages {
  flex: 1;
  min-height: 0;
  padding: 16px 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}
.pg-empty {
  margin: auto;
  width: 100%;
  text-align: center;
  padding: 20px 12px;
}
.sample-list { display: flex; flex-direction: column; gap: 8px; max-width: 560px; margin: 0 auto; }
.sample-btn {
  text-align: left;
  padding: 9px 12px;
  border-radius: 9px;
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  color: var(--text-secondary);
  font-size: 12.5px;
  cursor: pointer;
  transition: border-color var(--dur-fast) var(--ease-apple), background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.sample-btn:hover { border-color: var(--accent); color: var(--text); background: #fff; }

.msg-bubble { padding: 12px 14px; border-radius: 11px; border: 1px solid var(--border-subtle); flex-shrink: 0; }
.msg-user { background: rgba(0, 113, 227, 0.06); border-color: rgba(0, 113, 227, 0.16); }
.msg-assistant { background: var(--surface-subtle); }
.msg-head { display: flex; justify-content: space-between; font-size: 12px; margin-bottom: 6px; color: var(--text-secondary); }
.msg-body { font-size: 13px; line-height: 1.65; white-space: pre-wrap; word-break: break-word; }
.msg-reasoning { margin-bottom: 8px; font-size: 12px; color: var(--text-muted); }
.msg-reasoning summary { cursor: pointer; user-select: none; }
.msg-reasoning-body { margin-top: 6px; padding: 8px 10px; border-radius: 8px; background: rgba(15, 23, 42, 0.04); white-space: pre-wrap; word-break: break-word; line-height: 1.55; }
.raw-sse-details { margin-top: 8px; border-top: 1px dashed var(--border); padding-top: 6px; font-size: 11.5px; color: var(--text-muted); }
.raw-sse-details summary { cursor: pointer; user-select: none; }
.raw-sse-pre { margin: 6px 0 0; padding: 8px 10px; border-radius: 8px; background: rgba(15, 23, 42, 0.04); max-height: 180px; overflow: auto; white-space: pre-wrap; word-break: break-all; font-size: 11px; line-height: 1.45; }

.pg-metrics {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 9px 18px;
  background: var(--surface-subtle);
  border-top: 1px solid var(--border-subtle);
  font-size: 12px;
  color: var(--text-secondary);
}
.pg-req-id { display: inline-flex; flex-wrap: wrap; max-width: 100%; align-items: center; gap: 5px; }
.pg-req-id code, .pg-cost { overflow-wrap: anywhere; }
.pg-cost { margin-left: auto; color: var(--text); }
.pg-input-bar {
  flex-shrink: 0;
  padding: 12px 16px 14px;
  border-top: 1px solid var(--border-subtle);
  background: var(--surface);
}
.pg-composer {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px 9px;
  border: 1px solid var(--border-strong);
  border-radius: 12px;
  background: var(--surface-subtle);
  transition: border-color var(--dur-fast) var(--ease-apple), box-shadow var(--dur-fast) var(--ease-apple), background-color var(--dur-fast) var(--ease-apple);
}
.pg-composer:hover {
  border-color: rgba(0, 0, 0, 0.24);
}
.pg-composer:focus-within {
  background: var(--surface);
  border-color: var(--accent);
  box-shadow: 0 0 0 3px rgba(0, 113, 227, 0.14);
}
.pg-prompt-input {
  width: 100%;
  border: 0;
  padding: 0;
  margin: 0;
  background: transparent;
  color: var(--text);
  font: 13.5px/1.55 var(--font-sans);
  outline: none;
  resize: none;
  field-sizing: content;
  height: auto;
  min-height: 48px;
  max-height: 156px;
  overflow-y: auto;
  overscroll-behavior: contain;
}
.pg-prompt-input::placeholder {
  color: var(--text-muted);
}
.pg-composer-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding-top: 4px;
}
.pg-composer-hint {
  font-size: 11.5px;
  color: var(--text-muted);
  user-select: none;
}
.pg-send-btn {
  height: 32px;
  padding: 0 14px;
  font-size: 13px;
  border-radius: 8px;
  flex-shrink: 0;
}
@media (max-width: 1020px) {
  .pg-layout { grid-template-columns: 1fr; height: auto; }
  .pg-config, .pg-chat { height: auto; }
  .pg-chat { min-height: 520px; }
  .pg-messages { max-height: 460px; }
}
</style>
