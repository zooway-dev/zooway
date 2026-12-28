<script setup>
import { ElAlert, ElButton, ElDisclosure, ElInput, ElOption, ElSelect, ElSwitch, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import TokenLimitInput from '../../../common-fe/src/components/TokenLimitInput.vue'
import { locale, tr, useMessage } from '../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ArrowUpRight, Copy, Play, RotateCcw, Sparkles, Terminal } from 'lucide-vue-next'
import { addDecimalStrings, buildDayWindow, emptyModelReason, formatDateInput, formatExactDecimal, formatSummaryMoney, isUnknownSentinel, requestChargeLabel, requestChargeState } from '../utils/format.js'
import { keyOption, personalKey, validModelKey } from '../utils/modelKey.js'
import { copySupportReport, knownRequestId, needsTimeLookup, requestAdvice } from '../utils/supportReport.js'
import { keyProblem, sameTarget } from '../utils/firstRequest.js'
import { teamExpired, teamExpiryNotice, useKeyTime } from '../utils/keyExpiry.js'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import ModelCost from '../components/ModelCost.vue'
import FirstRequestTip from '../components/FirstRequestTip.vue'
import PortalEntitySelect from '../components/PortalEntitySelect.vue'
import { chatPublications } from '../utils/clientSetup.js'
import { portalApi, session, uuid } from '../api/client.js'
import { demoBuild } from '../api/http.js'
import { checkModelAccess, createSseStreamParser, parseNonStreamPreview, readModelPreview, readPlaygroundPreview } from '../api/modelPreview.js'

const props = defineProps({
  team: { type: Object, required: true },
  preset: { type: Object, default: null },
  guide: Object,
})
const emit = defineEmits(['toast', 'navigate', 'inspect-inference', 'remember', 'recharge'])

const demoEnabled = demoBuild === true
const debugKey = ref(false)
const chatModels = ref([])
const loadingModels = ref(false)
const modelError = useMessage()
const wallet = ref(null)
const postpaid = ref(null)
const walletStatus = useMessage()
function walletDescription(format) {
  const w = wallet.value
  if (!w) return walletStatus.value || tr('正在查询余额…')
  if (w.billingMode === 'POSTPAID') {
    if (w.creditLimit == null || w.creditLimit === '') return tr('余额暂不可用')
    if (isUnknownSentinel(w.creditLimit)) return tr('后付 · 授信无限制')
    const currency = w.creditCurrency
    if (!currency) return tr('余额暂不可用')
    return tr('后付 · 已用授信 {0} / {1}', [format(w.creditUsed, currency), format(w.creditLimit, currency)])
  }
  return w.currency ? tr('可用余额 {0}', [format(w.available, w.currency)]) : tr('余额暂不可用')
}
const walletLabel = computed(() => walletDescription(formatSummaryMoney))
const walletTitle = computed(() => walletDescription(formatExactDecimal))
const running = ref(false)
const modelKey = ref('')
let activeCall
const drafts = reactive({})
const form = reactive({
  keyId: '',
  publicModel: '',
  protocol: 'openai-chat',
  stream: true,
  maxTokens: '',
  get systemPrompt() { return drafts.systemPrompt ?? tr('你是 Zooway 助手，请用简洁清晰的结构化中文回答。') },
  set systemPrompt(value) { drafts.systemPrompt = value },
  get userPrompt() { return drafts.userPrompt ?? tr('请帮我列出在生产环境接入大模型网关时，最需要关注的 3 个高可用设计要点。') },
  set userPrompt(value) { drafts.userPrompt = value },
})

const messages = ref([])
const messagesEl = ref(null)
const lastMeta = ref(null)
const lastIssue = computed(() => messages.value.at(-1)?.issue)
function quotaDeclined(issue) {
  return issue?.httpStatus === 402 || issue?.code === 402 || issue?.code === 'insufficient_quota'
}
const declined = computed(() => quotaDeclined(lastIssue.value))
const fundingDetail = computed(() => {
  const w = wallet.value
  if (!w) return walletStatus.value || tr('正在查询余额…')
  if (w.billingMode === 'PREPAID' && w.currency) {
    return tr('当前团队可用 {0}，冻结 {1}。请查看钱包中的充值方式，或联系管理员。', [
      formatExactDecimal(w.available, w.currency), formatExactDecimal(w.reserved, w.currency),
    ])
  }
  if (w.billingMode !== 'POSTPAID') return tr('余额暂不可用')
  const account = postpaid.value?.find(row => row.currency && row.currency === w.creditCurrency)
  const due = account ? formatExactDecimal(account.receivable, account.currency) : tr('未知')
  return tr('{0}，累计应收 {1}。请联系管理员核对授信和回款。', [walletTitle.value, due])
})

function goTo(page, context) {
  if (running.value) return
  // Only non-sensitive controls can be restored on Back. No prompt, message or pasted Key leaves this component.
  emit('remember', {
    publicModel: form.publicModel, protocol: form.protocol, stream: form.stream, maxTokens: form.maxTokens,
    debugKey: debugKey.value, keyId: debugKey.value ? form.keyId : '',
  })
  if (page === 'inference') emit('inspect-inference', context.requestId, { model: context.model })
  else if (context) emit('navigate', page, context)
  else emit('navigate', page)
}

function findByTime(issue) {
  const zone = session.timeZone || 'Asia/Shanghai'
  const start = Date.parse(issue.timestamp)
  const end = Math.max(start, Date.now())
  const { from, to } = buildDayWindow(formatDateInput(start, zone), formatDateInput(end, zone), zone)
  goTo('billing', { from, to })
}

function scrollMessagesToBottom() {
  nextTick(() => {
    const el = messagesEl.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

function onPromptKeydown(event) {
  if (event.key !== 'Enter' || event.shiftKey) return
  if (event.isComposing || event.keyCode === 229) return
  event.preventDefault()
  runTest()
}

const liveKeys = ref(null)
const teamKeys = computed(() => session.mode === 'demo'
  ? (session.demo?.keys || []).filter(k => k.teamId === props.team.id)
  : liveKeys.value || [])
const now = useKeyTime(teamKeys, () => props.team)
const selectedKey = computed(() => teamKeys.value.find(k => k.id === form.keyId))
const keyOptions = computed(() => teamKeys.value.map(keyOption))
const modelOptions = computed(() => {
  const keyRequired = debugKey.value && session.mode === 'demo'
  if (keyRequired && !selectedKey.value) return []
  const allowed = new Set(keyRequired ? selectedKey.value.allowedModels : [])
  return chatModels.value.filter(m => !allowed.size || allowed.has(m.publicModel))
    .map(({ publicModel, displayName }) => ({ id: publicModel, detail: displayName !== publicModel ? displayName : '' }))
})
const availableModels = computed(() => modelOptions.value.map(item => item.id))
const selectedModel = computed(() => chatModels.value.find(m => m.publicModel === form.publicModel))
const supported = computed(() => selectedModel.value?.protocols || [])
const needsConversion = computed(() => !!selectedModel.value?.converted?.includes(form.protocol))
const keyNotice = computed(() => {
  if (!debugKey.value || !form.keyId || (session.mode === 'live' && !liveKeys.value)) return ''
  if (!selectedKey.value) return tr('所选 Key 已不可见，请切换 Key 或核对是否已撤销。')
  return keyProblem(selectedKey.value, {
    team: props.team,
    model: form.publicModel || props.preset?.publicModel, needsConversion: needsConversion.value, now: now.value,
  })
})
const accessResult = useMessage()
const checkingAccess = ref(false)
let accessCall
function clearAccess() {
  accessCall?.abort()
  accessCall = null
  checkingAccess.value = false
  accessResult.value = ''
}

async function checkAccess() {
  if (session.mode !== 'live' || !debugKey.value || running.value || checkingAccess.value ||
      !validModelKey(modelKey.value.trim()) || !form.publicModel) return
  clearAccess()
  checkingAccess.value = true
  const call = new AbortController()
  accessCall = call
  const status = await checkModelAccess(modelKey.value.trim(), form.publicModel, call.signal).catch(() => 'unavailable')
  if (call.signal.aborted) return
  checkingAccess.value = false
  if (status === 'authorized') accessResult.value = () => props.team.internalUse
    ? tr('模型授权已确认。上游可用性仍需另行核对。')
    : tr('模型授权已确认。余额、预算和上游可用性仍需另行核对。')
  else if (status === 'missing') accessResult.value = () => tr('此 Key 未授权所选模型。')
  else if (status === 'unauthorized') accessResult.value = () => requestAdvice({ credentialKind: 'personal', httpStatus: 401 })
  else accessResult.value = () => tr('暂时无法检查授权，请稍后重查。')
}
watch([modelKey, debugKey, () => form.publicModel, () => form.protocol, () => form.keyId,
  () => session.mode, () => session.user?.id, () => props.team.id, () => session.authRevision], clearAccess, { flush: 'sync' })

const keyReady = computed(() => {
  if (!debugKey.value) return true
  return session.mode === 'demo' ? !!selectedKey.value : validModelKey(modelKey.value.trim())
})
const pathKind = computed(() => debugKey.value ? 'personal' : 'playground')
const guideCollapsed = computed(() => props.guide?.collapsed?.(pathKind.value, form))
const previousRequest = computed(() => {
  const path = props.guide?.[pathKind.value]
  return !lastMeta.value && !guideCollapsed.value && sameTarget(path, form) ? path.requestId : ''
})
const ready = computed(() => form.maxTokens !== null && !running.value && !loadingModels.value && !modelError.value && !!form.protocol &&
  !teamExpired(props.team, now.value) && !keyNotice.value && !checkingAccess.value &&
  (!needsConversion.value || (debugKey.value && props.team.allowProtocolConversion)) &&
  !!form.publicModel && !!form.userPrompt.trim() && keyReady.value)
const unavailable = computed(() => {
  if (teamExpired(props.team, now.value)) return teamExpiryNotice(props.team, now.value, session.timeZone)
  if (loadingModels.value) return tr('正在读取对话模型…')
  if (modelError.value) return modelError.value
  if (needsConversion.value && !props.team.allowProtocolConversion) return tr('此协议需要团队和 Key 同时开启协议转换。')
  if (needsConversion.value && !debugKey.value) return tr('此协议仅支持转换。请用已开启协议转换的个人 Key 试调，或切换到原生协议在线体验。')
  if (availableModels.value.length) return ''
  if (chatModels.value.length) return tr('当前 API Key 未授权对话模型，请切换 Key 或关闭指定 Key 调试。')
  return emptyModelReason(props.team) || tr('当前团队暂无已上架的对话模型，请联系管理员确认模型与协议授权。')
})

const samplePrompts = computed(() => [
  tr('请帮我列出在生产环境接入大模型网关时，最需要关注的 3 个高可用设计要点。'),
  tr('写一段 Python 代码，使用 OpenAI Responses API 发起流式对话并打印最终 usage。'),
  tr('对比 Prompt 缓存命中与未命中在多轮客服场景下的成本差异。'),
])

let viewRevision = 0
let modelRevision = 0
let walletRevision = 0

async function loadWallet(signal, checkFunds = false) {
  const revision = ++walletRevision
  if (props.team.internalUse) return
  if (checkFunds) {
    wallet.value = null
    postpaid.value = null
    walletStatus.value = ''
  }
  try {
    const result = await portalApi.getWallet(props.team.id, signal)
    if (revision === walletRevision && !signal?.aborted) {
      wallet.value = result
      walletStatus.value = result ? '' : () => tr('余额暂不可用')
      if (checkFunds && result?.billingMode === 'POSTPAID') {
        const rows = await portalApi.getPostpaidSummary(props.team.id).catch(() => null)
        if (revision === walletRevision && !signal?.aborted) postpaid.value = rows
      }
    }
  } catch {
    if (revision === walletRevision && !signal?.aborted) {
      wallet.value = null
      walletStatus.value = () => tr('余额暂不可用')
    }
  }
}

async function loadModels() {
  const revision = ++modelRevision
  loadingModels.value = true
  modelError.value = ''
  try {
    const models = await chatPublications(portalApi, props.team, () => revision === modelRevision)
    if (revision !== modelRevision) return
    chatModels.value = models
    selectAvailableModel()
  } catch {
    if (revision === modelRevision) modelError.value = () => tr('暂时无法加载对话模型，请重试。')
  } finally {
    if (revision === modelRevision) loadingModels.value = false
  }
}

let preferredProtocol = ''
watch(() => props.preset, preset => {
  const restored = !!preset?.restore && props.guide?.current?.publicModel === preset.publicModel
  preferredProtocol = preset?.protocol || (restored && props.guide.current.protocol) || ''
  if (preset?.draft) {
    form.stream = preset.draft.stream
    form.maxTokens = preset.draft.maxTokens
  }
  debugKey.value = preset?.draft?.debugKey ?? (!!preset?.keyId || (restored && props.guide.active === 'personal'))
  modelKey.value = ''
  form.keyId = preset?.draft ? preset.keyId : preset?.keyId || teamKeys.value[0]?.id || ''
  form.publicModel = ''
  selectAvailableModel()
  // The page can stay mounted while the customer pays and reconfirms a revised offer.
  if (preset?.resumed) loadModels()
}, { immediate: true })

// Key metadata describes the chosen record only. The gateway validates the manually pasted credential.
watch([debugKey, () => form.keyId, () => props.team.id, () => session.mode, () => session.user?.id],
  async ([enabled, keyId, teamId, mode, userId], _, onCleanup) => {
    liveKeys.value = null
    if (!enabled || !keyId || mode !== 'live' || !userId) return
    let active = true
    onCleanup(() => { active = false })
    const keys = await portalApi.listKeys({ teamId, scope: 'own' }).catch(() => null)
    if (active && Array.isArray(keys)) liveKeys.value = keys.filter(key => personalKey(key, userId, teamId))
  }, { immediate: true })

function selectAvailableModel() {
  const list = availableModels.value
  if (list.includes(form.publicModel)) return
  // 从详情页进入时，授权或目录可能已改变。不能静默替用户换成另一款计费模型。
  const preferred = props.preset?.publicModel || list[0]
  form.publicModel = list.includes(preferred) ? preferred : ''
  if (form.publicModel) {
    form.protocol = preferredProtocol || supported.value[0]
    if (!supported.value.includes(form.protocol)) form.protocol = ''
  }
}

watch([debugKey, selectedKey], selectAvailableModel)

watch(supported, protocols => {
  if (!form.publicModel || protocols.includes(form.protocol)) return
  const lostProtocol = form.publicModel === props.preset?.publicModel && preferredProtocol && !protocols.includes(preferredProtocol)
  form.protocol = lostProtocol ? '' : protocols[0] || ''
})

function toggleDebugKey() {
  debugKey.value = !debugKey.value
  modelKey.value = ''
  if (!form.keyId) form.keyId = teamKeys.value[0]?.id || ''
}

function changeKey() {
  modelKey.value = ''
  form.keyId = ''
  nextTick(() => document.getElementById('playground-model-key')?.focus())
}

function manageKeys(target) {
  if (running.value) return
  if (target.publicModel && target.protocol) props.guide?.choose('personal', target)
  goTo('keys', { model: target.publicModel || props.preset?.publicModel })
}

async function runTest() {
  if (!ready.value || teamExpired(props.team)) return
  if (debugKey.value && selectedKey.value && keyProblem(selectedKey.value, {
    team: props.team,
    model: form.publicModel, needsConversion: needsConversion.value,
  })) return
  if (session.mode === 'live') return runLive()
  if (!demoEnabled) return
  running.value = true
  const revision = viewRevision
  const reqId = uuid()
  const identity = debugKey.value ? { credentialKind: 'personal', keyId: form.keyId } : { credentialKind: 'playground' }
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
    tr('已通过 {0} 协议成功调用 {1}（{2}）：\n\n', [form.protocol, form.publicModel, debugKey.value ? selectedKey.value.keyPrefix : tr('在线体验')]),
    tr('1. 多渠道有序故障切换：对上游 429 与 5xx 在响应提交前自动切换至同模型备用接入点，配合 Key 级渠道亲和稳定缓存命中。\n'),
    tr('2. 四维并发与预付保护：通过团队 / Key / 模型 / 渠道四维限流与单 Key 日/月预算上限，防止业务异常流量刷爆钱包。\n'),
    tr('3. 全链路 X-Request-Id 对账：每次调用统一返回 X-Request-Id，断连后仍准确完成终态 Token 核算与对账。'),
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
  const timestamp = new Date().toISOString()
  // Make the current demo receipt reachable without copying the prompt, generated text or any credential.
  const teamId = props.team.id
  const prepaid = !props.team.internalUse && props.team.billingMode === 'PREPAID'
  const rows = session.demo.inferenceLogs[teamId] ??= []
  rows.unshift({ requestId: reqId, timestamp, keyId: identity.keyId, publicModel: assistantMsg.model, api: assistantMsg.protocol,
    httpStatus: 200, durationMs, usageTokens: 588 + 194 })
  session.demo.inferenceLogDetails[reqId] = {
    teamId, capture: 'full',
    events: [{ timestamp, event: 'request_received', attemptId: 'demo', payload: { publicModel: assistantMsg.model, api: assistantMsg.protocol } }],
  }
  const bills = session.demo.billingRequests[teamId] ??= []
  const wallet = session.demo.wallets?.[teamId]
  const bill = {
    ...identity, protocol: assistantMsg.protocol, publicModel: assistantMsg.model, delivered: true,
    requestId: reqId, acceptedAt: timestamp,
    ...(props.team.internalUse
      ? { status: 'not_billable', mode: 'INTERNAL', amount: '-1', currency: '' }
      : { status: 'priced', amount: '0.0005', currency: wallet?.currency || 'CNY' }),
    billingMode: props.team.billingMode, holdState: prepaid ? 'settled' : 'none',
    cacheHitTokens: 420, cacheMissTokens: 168, cacheWriteTokens: 0, outputTokens: 194,
  }
  bills.unshift(bill)
  if (prepaid && wallet) {
    const debit = '-' + bill.amount
    wallet.entries.unshift({ kind: 'sale', reference: reqId, requestId: reqId, amount: debit, createdAt: timestamp })
    wallet.reservations.unshift({ requestId: reqId, publicModel: bill.publicModel, api: bill.protocol,
      amount: '0.01', state: bill.holdState, createdAt: timestamp })
    wallet.balance = addDecimalStrings(wallet.balance, debit)
    wallet.available = addDecimalStrings(wallet.available, debit)
  }
  const charge = await portalApi.getRequestBilling(teamId, reqId)
  if (viewRevision !== revision) return
  lastMeta.value = {
    ...identity, requestId: reqId, timestamp, model: bill.publicModel, protocol: bill.protocol,
    httpStatus: 200, ttftMs: ttft, durationMs, charge,
    cacheHit: bill.cacheHitTokens, cacheMiss: bill.cacheMissTokens, output: bill.outputTokens,
  }
  props.guide?.remember(reqId, identity.credentialKind, bill)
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
    protocol: request.protocol,
    credentialKind: usingKey ? 'personal' : 'playground',
    ttftMs: null,
    durationMs: null,
    cacheHit: null,
    cacheMiss: null,
    output: null,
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
      if (activeCall !== call || call.signal.aborted) return
      meta.httpStatus = status
      meta.requestId = id
      // The page can close while a stream is still running. Keep the number without claiming delivery.
      if (knownRequestId(id)) props.guide?.remember(id)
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
      if (!truncated && !parser.snapshot().done && !meta.failed) {
        meta.failed = true
        meta.errorCode = 'interrupted'
      }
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
  } catch {
    if (!call.signal.aborted) {
      meta.failed = true
      meta.errorCode ??= 'interrupted'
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
          httpStatus: meta.httpStatus, code: meta.errorCode, credentialKind: meta.credentialKind, protocol: meta.protocol,
        }
        if (!form.userPrompt && (meta.denied || [400, 401, 402, 403, 422, 429].includes(meta.httpStatus))) form.userPrompt = promptText
        if (declined.value) loadWallet(call.signal, true)
        scrollMessagesToBottom()
      }
      if (meta.requestId && !meta.denied) {
        props.guide?.remember(meta.requestId, meta.credentialKind, request)
        if (request.stream && !answer.issue) readTiming(meta, teamId, call.signal)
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
      return { message: data.message || tr('请求未通过校验'), code: data.code, denied: [400, 401, 403, 422].includes(data.code) }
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
    if (charge.ready && (charge.requestId !== meta.requestId || charge.teamId !== teamId ||
        charge.credentialKind !== meta.credentialKind || charge.publicModel !== meta.model ||
        (charge.protocol && charge.protocol !== meta.protocol))) break
    meta.charge = charge
    if (!['pending', 'held', 'awaiting_debit'].includes(requestChargeState(charge))) break
  }
  if (!signal.aborted && lastMeta.value === meta) {
    meta.billingChecked = true
    if (!declined.value) loadWallet(signal)
  }
}

function statusTagType(code) {
  if (code == null || code < 0) return 'info'
  if (code >= 200 && code < 300) return 'success'
  if (code >= 500) return 'danger'
  return 'warning'
}

function fmtTtft(ms) {
  if (ms == null) return '—'
  if (Number(ms) < 0) return tr('未知')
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
  if (!knownRequestId(lastMeta.value?.requestId)) return
  try {
    await navigator.clipboard.writeText(lastMeta.value.requestId)
    emit('toast', tr('已复制 {0}', [lastMeta.value.requestId]), 'ok')
  } catch {}
}

onMounted(() => {
  loadModels()
  loadWallet()
})
watch(locale, loadModels)
onBeforeUnmount(() => {
  modelRevision++
  viewRevision++
  walletRevision++
  modelKey.value = ''
  activeCall?.abort()
  clearAccess()
})
watch([() => props.team.id, () => props.team.internalUse, () => session.mode, () => session.user?.id, () => session.authRevision], () => {
  viewRevision++
  activeCall?.abort()
  activeCall = null
  running.value = false
  chatModels.value = []
  form.keyId = ''
  form.publicModel = ''
  preferredProtocol = ''
  delete drafts.userPrompt
  delete drafts.systemPrompt
  debugKey.value = false
  wallet.value = null
  postpaid.value = null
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
        <h1>{{ tr('在线体验') }}</h1>
        <p>{{ tr('选择团队和对话模型即可发送。每次仅发送当前问题和系统提示。') }}</p>
      </div>
      <ElButton class="btn" :disabled="running" @click="messages = []; lastMeta = null">
        <RotateCcw :size="14" /> {{ tr('清空对话') }} </ElButton>
    </div>

    <FirstRequestTip v-if="!running && (lastMeta?.failed || lastMeta?.httpStatus >= 400)"
      :guide="guide" :title="tr('调用报障')" chapter="support">
      {{ tr('可复制回复下方的脱敏报障信息。请勿分享完整密钥或对话。') }}
      <template #actions>
        <ElButton v-if="knownRequestId(lastMeta.requestId) && !lastMeta.denied" class="btn guide-next"
          :disabled="running" @click="goTo('billing', { requestId: lastMeta.requestId, model: lastMeta.model })">
          {{ team.internalUse ? tr('用量明细') : tr('核对上次账单') }}<ArrowUpRight :size="14" aria-hidden="true" />
        </ElButton>
      </template>
    </FirstRequestTip>
    <FirstRequestTip v-else-if="!running && (previousRequest || (knownRequestId(lastMeta?.requestId) && !lastMeta.denied))"
      :guide="guide" :title="team.internalUse ? tr('核对用量') : tr('核对首笔账单')" chapter="first-bill">
      {{ team.internalUse ? tr('保留请求号 {0}，用它核对本人用量。', [previousRequest || lastMeta.requestId]) : tr('保留请求号 {0}，用它核对本人用量与费用。', [previousRequest || lastMeta.requestId]) }}
      <template #actions>
        <ElButton class="btn btn-primary guide-next" :disabled="running"
          @click="goTo('billing', { requestId: previousRequest || lastMeta.requestId, model: lastMeta?.model || form.publicModel })">
          {{ team.internalUse ? tr('用量明细') : tr('核对上次账单') }}<ArrowUpRight :size="14" aria-hidden="true" />
        </ElButton>
      </template>
    </FirstRequestTip>
    <FirstRequestTip v-else-if="!running && !guideCollapsed && team.models?.length" :guide="guide" :title="tr('首次调用')">
      <template v-if="demoEnabled && session.mode === 'demo'">{{ tr('演示数据，不实际扣费') }}</template>
      <template v-else-if="team.internalUse">{{ debugKey ? tr('请使用本部门的完整 Key。其他团队的 Key 适用该团队的计费规则。') : tr('用量计入部门，不向成员收费。') }}</template>
      <template v-else-if="debugKey">{{ tr('手动粘贴当前团队的完整 Key，确认模型和费用后再发送。') }}</template>
      <template v-else>{{ tr('确认模型和费用后再发送。在线体验按当前团队计费，也可指定个人 Key。') }}</template>
    </FirstRequestTip>
    <div class="pg-layout">
      <!-- Left Config Panel -->
      <aside class="card pg-config">
        <div class="card-header">
          <h2><Terminal :size="15" class="u-accent" /> {{ tr('调用参数') }}</h2>
        </div>
        <div class="card-body pg-config-body">
          <div class="field">
            <label for="playground-model">{{ tr('对话模型') }}</label>
            <PortalEntitySelect id="playground-model" v-model="form.publicModel" class="pg-select mono"
              :items="modelOptions" :disabled="running || loadingModels || !!modelError" :label="tr('对话模型')"
              :hint="tr('搜索模型名、渠道别名或展示名')"
              :placeholder="loadingModels ? tr('载入中…') : availableModels.length ? tr('原模型不可用，请重新选择') : tr('暂无可用对话模型')" />
          </div>

          <div class="field">
            <label for="playground-protocol">{{ tr('开放协议') }}</label>
            <ElSelect :empty-values="[null, undefined]" id="playground-protocol" v-model="form.protocol"
              :disabled="running || !supported.length" class="pg-select mono">
              <ElOption v-if="!form.protocol" disabled value="" :label="tr('原协议不可用，请重新选择')" />
              <ElOption v-if="supported.includes('openai-chat')" value="openai-chat" label="openai-chat · Chat" />
              <ElOption v-if="supported.includes('openai-responses')" value="openai-responses" label="openai-responses · Responses" />
              <ElOption v-if="supported.includes('anthropic-messages')" value="anthropic-messages" label="anthropic-messages · Messages" />
              <ElOption v-if="supported.includes('google-gemini')" value="google-gemini" label="google-gemini · Gemini Native" />
            </ElSelect>
          </div>

          <ModelCost :team="team" :model="selectedModel" :wallet="wallet"
            :intent="debugKey ? null : { publicModel: form.publicModel, protocol: form.protocol, action: 'playground' }"
            :disabled="running" :declined="declined && lastIssue?.publicModel === form.publicModel"
            @recharge="emit('recharge', { ...$event, reloadWallet: loadWallet })" />

          <ElDisclosure class="pg-debug" :open="debugKey" :disabled="running" @update:open="toggleDebugKey">
            <template #title>{{ tr('使用指定 API Key 调试') }}</template>
            <div v-if="debugKey" id="playground-debug-key" class="field">
              <template v-if="session.mode === 'live'">
                <label for="playground-model-key">{{ tr('仅本页使用的 API Key') }}</label>
                <ElInput id="playground-model-key" v-model="modelKey" type="password" :placeholder="tr('粘贴当前团队的 sk- 密钥')"
                  autocomplete="off" spellcheck="false" :disabled="running" :aria-invalid="!!modelKey && !keyReady"
                  aria-describedby="debug-key-tip" />
                <div id="debug-key-tip" class="hint">{{ modelKey && !keyReady ? tr('请粘贴完整的 sk- 密钥，不能使用脱敏值。') : team.internalUse ? tr('按这把密钥的白名单和限速调用。收起后清除密钥并恢复在线体验。') : tr('按这把密钥的白名单、预算和限流调用。收起后清除密钥并恢复在线体验。') }}</div>
                <ElButton class="btn btn-sm" :disabled="!keyReady || !form.publicModel || running || checkingAccess"
                  @click="checkAccess">
                  {{ checkingAccess ? tr('正在核对授权…') : tr('免费检查 Key 授权') }}
                </ElButton>
                <div v-if="accessResult" class="hint" role="status">{{ accessResult }}</div>
              </template>
              <template v-else-if="demoEnabled">
                <label for="playground-demo-key">{{ tr('演示 API Key') }}</label>
                <PortalEntitySelect id="playground-demo-key" v-model="form.keyId" class="pg-select" :items="keyOptions"
                  :disabled="running" :label="tr('演示 API Key')" :hint="tr('搜索名称、ID、标签或密钥前缀')"
                  :placeholder="teamKeys.length ? tr('演示 API Key') : tr('当前团队暂无可用 API Key')" />
                <div v-if="selectedKey?.allowedModels?.length" class="hint">{{ tr('此 Key 仅限调用 {0} 个模型', [selectedKey.allowedModels.length]) }}</div>
              </template>
              <div v-if="keyNotice" class="notice" role="alert">{{ keyNotice }}</div>
              <div v-if="!running" class="pg-actions">
                <ElButton v-if="keyNotice && session.mode === 'live'" class="btn btn-sm" @click="changeKey">{{ tr('切换 Key') }}</ElButton>
                <ElButton class="btn btn-sm" :disabled="running" @click="manageKeys(form)">{{ tr('管理 API Keys') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                <ElButton v-if="!needsConversion" class="btn btn-sm" @click="toggleDebugKey">{{ tr('改用在线体验') }}</ElButton>
              </div>
            </div>
          </ElDisclosure>

          <ElDisclosure class="pg-options">
            <template #title>{{ tr('高级设置') }}</template>
            <div class="pg-switch-row">
              <label class="pg-switch-label">
                <ElSwitch v-model="form.stream" :disabled="running" />
                <span>{{ tr('流式输出') }}</span>
              </label>
            </div>

            <div class="field">
              <label for="playground-max-tokens">{{ tr('最大输出 Token') }}</label>
              <TokenLimitInput id="playground-max-tokens" v-model="form.maxTokens" :placeholder="tr('留空不传')" />
              <div class="hint"> {{ tr('留空则不传该字段，避免误发送无上限输出。') }} </div>
            </div>

            <div class="field pg-sys-field">
              <label for="playground-system-prompt">{{ tr('系统提示词') }}</label>
              <ElInput type="textarea" id="playground-system-prompt" v-model="form.systemPrompt" class="pg-sys-textarea"
                :rows="3" />
            </div>
          </ElDisclosure>
        </div>
      </aside>

      <!-- Right Interactive Execution Panel -->
      <section class="card pg-chat">
        <div class="card-header">
          <h2><Sparkles :size="15" class="u-accent" /> {{ tr('对话与实时观测') }}</h2>
          <ElTag size="small" v-if="lastMeta" class="mono"
            :type="lastMeta.failed ? 'warning' : statusTagType(lastMeta.httpStatus)"> {{ tr('HTTP {0} · 首响 {1} · 总计 {2}ms', [lastMeta.httpStatus == null || lastMeta.httpStatus < 0 ? tr('未知') : lastMeta.httpStatus, fmtTtft(lastMeta.ttftMs), lastMeta.durationMs ?? '—']) }} </ElTag>
        </div>

        <div class="pg-live-note">
          <span v-if="team.internalUse">{{ team.name }} · {{ tr('内部部门') }}</span>
          <ElTooltip v-else :content="walletTitle"><span>{{ team.name }} · {{ walletLabel }}</span></ElTooltip>
          <span v-if="demoEnabled && session.mode === 'demo'">{{ tr('演示数据，不实际扣费') }}</span>
          <span v-else-if="team.internalUse">{{ debugKey ? tr('请使用本部门的完整 Key。其他团队的 Key 适用该团队的计费规则。') : tr('用量计入部门，不向成员收费。') }}</span>
          <span v-else-if="debugKey">{{ tr('由指定 Key 所属团队计费，仅查当前团队本人账单') }}</span>
          <span v-else>{{ tr('发送后按团队计费规则结算') }}</span>
        </div>

        <div ref="messagesEl" class="pg-messages">
          <div v-if="unavailable" class="pg-empty" role="status">
            <p>{{ unavailable }}</p>
            <ElButton v-if="modelError" class="btn btn-sm" @click="loadModels">{{ tr('重新加载模型') }}</ElButton>
            <ElButton v-else-if="!loadingModels && !running" class="btn btn-sm" :disabled="running"
              @click="goTo('settings')">{{ tr('个人与团队设置') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
          </div>
          <div v-else-if="!messages.length" class="pg-empty">
            <p class="u-after-row u-semibold u-text">{{ tr('选择快捷测试问题或输入自定义 Prompt') }}</p>
            <div class="sample-list">
              <ElButton link v-for="(sp, i) in samplePrompts" :key="i" class="sample-btn" @click="form.userPrompt = sp">
                {{ sp }}
              </ElButton>
            </div>
          </div>

          <div v-for="(m, idx) in messages" :key="idx" class="msg-bubble" :class="`msg-${m.role}`">
            <div class="msg-head">
              <strong>{{ m.role === 'user' ? tr('用户') : m.model }}</strong>
              <span v-if="m.protocol" class="mono u-caption">{{ m.protocol }}</span>
            </div>
            <div v-if="m.reasoning" class="msg-reasoning">
              <ElDisclosure>
                <template #title>{{ tr('思考过程 ({0} 字符)', [m.reasoning.length]) }}</template>
                <div class="msg-reasoning-body">{{ m.reasoning }}</div>
              </ElDisclosure>
            </div>
            <ElAlert :closable="false" show-icon type="warning"
              v-if="m.finished && m.outputLimitReached && !m.issue && !m.content.trim()" role="status">
              {{ tr('{0}请调高最大输出 Token（Max Tokens）后重试。', [m.reasoning ? tr('思考已用完输出额度，未生成正文。') : tr('已达到输出上限，未生成正文。')]) }} </ElAlert>
            <div v-else-if="quotaDeclined(m.issue) && !m.rawFrameCount" class="msg-body">{{ tr('可用额度不足') }}</div>
            <div v-else class="msg-body">{{ m.content || (m.reasoning || m.issue ? '' : m.finished ? tr('本次没有返回文本。') : tr('正在等待上游首响…')) }}</div>
            <div v-if="m.issue" class="pg-recovery">
              <div role="status">
                {{ requestAdvice(m.issue, team.internalUse) }}
                <div v-if="!team.internalUse && m.issue === lastIssue && declined">{{ fundingDetail }}</div>
              </div>
              <div class="pg-actions">
                <ElButton v-if="needsTimeLookup(m.issue)" class="btn btn-sm" :disabled="running"
                  @click="findByTime(m.issue)">{{ team.internalUse ? tr('按时间查用量') : tr('按时间查账') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                <ElButton v-else-if="m.issue === lastIssue && (declined || !knownRequestId(m.issue.requestId))"
                  class="btn btn-sm" :disabled="running" @click="goTo('billing')">{{ team.internalUse ? tr('用量明细') : tr('钱包与账单') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                <ElButton v-if="m.issue === lastIssue && m.issue.credentialKind === 'personal'" class="btn btn-sm"
                  :disabled="running" @click="manageKeys(m.issue)">{{ tr('管理 API Keys') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                <ElButton v-if="m.issue === lastIssue && [403, 404].includes(m.issue.code || m.issue.httpStatus)"
                  class="btn btn-sm" :disabled="running" @click="goTo('settings')">{{ tr('个人与团队设置') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                <ElButton v-if="knownRequestId(m.issue.requestId) && m.issue !== lastIssue" class="btn btn-sm"
                  :disabled="running"
                  @click="goTo('billing', { requestId: m.issue.requestId, model: m.issue.publicModel })">
                  {{ team.internalUse ? tr('用量明细') : tr('查看账单') }}<ArrowUpRight :size="14" aria-hidden="true" />
                </ElButton>
                <ElTooltip :content="tr('只复制排障字段，不含对话和密钥')">
                  <ElButton class="btn btn-sm"
                  @click="copySupportReport(emit, team, m.issue)">
                    <Copy :size="13" aria-hidden="true" /> {{ tr('复制报障信息') }}
                  </ElButton>
                </ElTooltip>
              </div>
            </div>
            <ElDisclosure v-if="m.rawEvents" class="raw-sse-details">
              <template #title>{{ tr('查看原始事件流{0}', [m.rawFrameCount ? tr('（{0} 帧）', [m.rawFrameCount]) : '']) }}</template>
              <pre class="raw-sse-pre mono">{{ m.rawEvents }}</pre>
            </ElDisclosure>
          </div>
        </div>

        <div v-if="lastMeta" class="pg-metrics num">
          <span class="pg-req-id">
            <strong>{{ tr('请求号') }}</strong>
            <code class="mono">{{ lastMeta.requestId || '—' }}</code>
            <ElButton v-if="knownRequestId(lastMeta.requestId)" class="btn btn-sm btn-ghost btn-icon u-icon-box"
              :aria-label="tr('复制 Request ID')" @click="copyReqId"><Copy :size="12" /></ElButton>
            <ElButton
              v-if="knownRequestId(lastMeta.requestId) && session.user?.showInferenceLogs" class="btn btn-sm btn-ghost u-compact-action u-accent"
              :disabled="running"
              @click="goTo('inference', { requestId: lastMeta.requestId, model: lastMeta.model })">
              {{ tr('查推理详情') }}<ArrowUpRight :size="14" aria-hidden="true" /> </ElButton>
          </span>
          <template v-if="session.mode === 'demo' || lastMeta.output != null">
            <span class="u-inline-row-group">
              <span>{{ tr('命中 {0} · 未命中 {1} · 输出 {2}', [lastMeta.cacheHit ?? '—', lastMeta.cacheMiss ?? '—', lastMeta.output ?? '—']) }}</span>
              <ContextTip
                v-if="!team.internalUse"
                :title="tr('Token 计费分项说明')"
                :summary="tr('命中缓存和未命中的输入 Token 分别计量。结算金额以团队账单为准。')"
              />
            </span>
          </template>
          <strong v-if="lastMeta.denied" class="pg-cost" role="status">{{ tr('未通过调用校验') }}</strong>
          <strong v-else-if="team.internalUse && lastMeta.requestId" class="pg-cost" role="status">
            {{ lastMeta.charge?.saleStatus === 'not_billable' ? tr('不计费') : tr('用量待确认') }}
          </strong>
          <strong v-else-if="lastMeta.billingChecked && !lastMeta.charge?.ready" class="pg-cost" role="status">{{ tr('暂未查到费用记录') }}</strong>
          <ElTooltip v-else-if="lastMeta.requestId" :content="lastMeta.charge?.ready ? requestChargeLabel(lastMeta.charge, wallet?.currency || wallet?.creditCurrency, formatExactDecimal) : ''" :disabled="!lastMeta.charge?.ready">
            <strong class="pg-cost" role="status">
              {{ running && !lastMeta.charge ? tr('费用待结算') : requestChargeLabel(lastMeta.charge, wallet?.currency || wallet?.creditCurrency) }}
            </strong>
          </ElTooltip>
          <ElButton v-if="knownRequestId(lastMeta.requestId) && !running && !lastMeta.denied" class="btn btn-sm"
            :disabled="running" @click="goTo('billing', { requestId: lastMeta.requestId, model: lastMeta.model })">{{ team.internalUse ? tr('用量明细') : tr('查看账单') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
        </div>

        <form class="pg-input-bar" @submit.prevent="runTest">
          <div class="pg-composer">
            <ElInput
              type="textarea" :autosize="{ minRows: 2, maxRows: 7 }" v-model="form.userPrompt" class="pg-prompt-input"
              :aria-label="tr('测试提示词输入')" :rows="2" :placeholder="tr('输入测试内容…')" @keydown="onPromptKeydown"
              resize="none" />
            <div class="pg-composer-foot">
              <span class="pg-composer-hint">{{ tr('Enter 发送 · Shift+Enter 换行') }}</span>
              <ElButton class="btn btn-primary pg-send-btn" native-type="submit" :disabled="!ready">
                <Play :size="13.5" /> {{ running ? tr('调用中…') : debugKey ? tr('发送测试') : tr('发送') }}
              </ElButton>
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
  gap: var(--space-5);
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
  padding: var(--space-4) var(--space-5);
  flex-shrink: 0;
}
.pg-config-body {
  flex: 1;
  min-height: 0;
  padding: var(--space-5);
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}
.pg-config-body > * { flex-shrink: 0; }
.pg-config-body .zw-collapse :deep(.el-collapse-item__content) {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-4);
  padding-bottom: var(--space-5);
}
.pg-select {
  width: 100%;
  min-width: 0;
}
.pg-switch-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: var(--space-3);
}
.pg-switch-label {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
  font-size: var(--font-size-13);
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
.pg-actions { display: flex; flex-wrap: wrap; gap: var(--space-3); }
.pg-recovery { display: grid; gap: var(--space-3); color: var(--text-secondary); line-height: 1.6; margin-top: var(--space-2); font-size: var(--font-size-13); }
.notice { font-size: var(--font-size-13); color: var(--danger); }
.pg-live-note {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--space-2) var(--space-4);
  flex-shrink: 0;
  padding: var(--space-3) var(--space-5);
  font-size: var(--font-size-12);
  color: var(--text-muted);
  background: var(--surface-subtle);
  border-bottom: 1px solid var(--border-subtle);
}
.pg-messages {
  flex: 1;
  min-height: 0;
  padding: var(--space-5);
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}
.pg-empty {
  margin: auto;
  width: 100%;
  text-align: center;
  padding: var(--space-5) var(--space-4);
}
.sample-list { display: flex; flex-direction: column; gap: var(--space-3); max-width: 560px; margin: 0 auto; }
.sample-btn {
  text-align: left;
  white-space: normal;
  line-height: 1.5;
  justify-content: flex-start;
  overflow-wrap: anywhere;
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-sm);
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  color: var(--text-secondary);
  font-size: var(--font-size-12);
  cursor: pointer;
  transition: border-color var(--dur-fast) var(--ease-apple), background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.sample-btn:hover { border-color: var(--accent); color: var(--text); background: var(--surface); }

.msg-bubble { padding: var(--space-4) var(--space-5); border-radius: var(--radius-md); border: 1px solid var(--border-subtle); flex-shrink: 0; }
.msg-user { background: var(--accent-soft); border-color: var(--accent-soft); }
.msg-assistant { background: var(--surface-subtle); }
.msg-head { display: flex; justify-content: space-between; font-size: var(--font-size-12); margin-bottom: var(--space-2); color: var(--text-secondary); }
.msg-body { font-size: var(--font-size-13); line-height: 1.65; white-space: pre-wrap; word-break: break-word; }
.msg-reasoning { margin-bottom: var(--space-3); font-size: var(--font-size-12); color: var(--text-muted); }
.msg-reasoning-body { margin-top: var(--space-2); padding: var(--space-3); border-radius: var(--radius-sm); background: var(--surface-hover); white-space: pre-wrap; word-break: break-word; line-height: 1.55; }
.raw-sse-details { margin-top: var(--space-3); border-top: 1px dashed var(--border); padding-top: var(--space-2); font-size: var(--font-size-12); color: var(--text-muted); }
.raw-sse-pre { margin: var(--space-2) 0 0; padding: var(--space-3); border-radius: var(--radius-sm); background: var(--surface-hover); max-height: 180px; overflow: auto; white-space: pre-wrap; word-break: break-all; font-size: var(--font-size-12); line-height: 1.45; }

.pg-metrics {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: var(--space-4);
  flex-wrap: wrap;
  padding: var(--space-3) var(--space-5);
  background: var(--surface-subtle);
  border-top: 1px solid var(--border-subtle);
  font-size: var(--font-size-12);
  color: var(--text-secondary);
}
.pg-req-id { display: inline-flex; flex-wrap: wrap; max-width: 100%; align-items: center; gap: var(--space-2); }
.pg-req-id code, .pg-cost { overflow-wrap: anywhere; }
.pg-cost { margin-left: auto; color: var(--text); }
.pg-input-bar {
  flex-shrink: 0;
  padding: var(--space-4) var(--space-5) var(--space-5);
  border-top: 1px solid var(--border-subtle);
  background: var(--surface);
}
.pg-composer {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding: var(--space-3) var(--space-4) var(--space-3);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  transition: border-color var(--dur-fast) var(--ease-apple), box-shadow var(--dur-fast) var(--ease-apple), background-color var(--dur-fast) var(--ease-apple);
}
.pg-composer:hover {
  border-color: color-mix(in srgb, var(--text) 24%, transparent);
}
.pg-composer:focus-within {
  background: var(--surface);
  border-color: var(--accent);
  box-shadow: var(--ring-focus);
}
.pg-prompt-input :deep(.el-textarea__inner) {
  width: 100%;
  box-shadow: none;
  border: 0;
  padding: 0;
  margin: 0;
  background: transparent;
  color: var(--text);
  font: var(--font-size-13)/1.55 var(--font-sans);
  outline: none;
  resize: none;
  overflow-y: auto;
  overscroll-behavior: contain;
}
.pg-prompt-input :deep(.el-textarea__inner::placeholder) {
  color: var(--text-muted);
}
.pg-composer-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding-top: var(--space-2);
}
.pg-composer-hint {
  font-size: var(--font-size-12);
  color: var(--text-muted);
  user-select: none;
}
.pg-send-btn {
  height: 32px;
  padding: 0 var(--space-5);
  font-size: var(--font-size-13);
  border-radius: var(--radius-sm);
  flex-shrink: 0;
}
@media (width < 1200px) {
  .pg-layout { grid-template-columns: 1fr; height: auto; }
  .pg-config, .pg-chat { height: auto; }
  .pg-chat { min-height: 520px; }
  .pg-messages { max-height: 460px; }
  .pg-actions .btn, #playground-debug-key .btn { min-height: var(--touch-control-height); white-space: normal; height: auto; }
}
</style>
