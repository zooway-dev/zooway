<script setup>
import { locale, tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import {
  Activity,
  AlertTriangle,
  ArrowRightLeft,
  BarChart3,
  BookOpen,
  Check,
  CheckCircle2,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  Code2,
  Copy,
  Download,
  Eye,
  FileArchive,
  FileJson,
  FileText,
  GitFork,
  Inbox,
  Layers,
  PanelLeftClose,
  PanelLeftOpen,
  Radio,
  RotateCcw,
  Search,
  Send,
  Sparkles,
  Unplug,
  X,
  XCircle,
  Zap,
} from 'lucide-vue-next'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import HistoryFilter from '../components/catalog/HistoryFilter.vue'
import RequestDiagnosis from '../components/reports/RequestDiagnosis.vue'
import { useTeamLabels } from '../components/catalog/routingChoices.js'
import { endpointChoices, keyChoices, keyItems, modelChoices, poolChoices, reportTeamItems, requestContext, teamChoices, updateFilter } from '../components/reports/reportChoices.js'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { assembleInferenceAttempts, createRelativeRange, formatBytes, formatCount, formatDurationMs, requestOperation, resolveTimeRange } from '../utils/format.js'
import { contextRange } from '../utils/routeContext.js'

const props = defineProps({
  initialFilter: { type: Object, default: () => ({}) },
})
const emit = defineEmits(['toast', 'navigate'])

const mainTab = ref('requests') // requests | events | archives

const loading = ref(false)
const detailLoading = ref(false)
const readError = ref('')
let listRevision = 0
let detailRevision = 0
const listVisible = ref(true)
const rawEvents = ref([])
const rawSummaryItems = ref([])
const { rememberTeam, teamLabel } = useTeamLabels()

// Grafana-style absolute & relative time ranges (31d max; 7d max when keyword is present)
const traceRange = ref(contextRange(props.initialFilter, '24h', adminSession.timeZone))
const tracePresets = ['15m', '1h', '6h', '24h', '7d', 'today', 'yesterday']
const filter = reactive({
  authKey: props.initialFilter.keyId || '',
  publicModel: props.initialFilter.model || '',
  teamId: props.initialFilter.teamId || '',
  stream: '', // '' | 'true' | 'false'
  businessId: props.initialFilter.businessId || '',
  requestId: props.initialFilter.requestId || '',
  endpointId: props.initialFilter.endpointId || '',
  outcome: '', // '' | 'ok' | 'error'
  keyword: '',
  durationMin: '',
  durationMax: '',
})
const committedFilter = reactive({ ...filter })
const committedRangeKey = ref(JSON.stringify(traceRange.value))
let committedWindow = resolveTimeRange(traceRange.value, { timeZone: adminSession.timeZone })

const filtersDirty = computed(() => {
  for (const k of Object.keys(filter)) {
    if (String(filter[k] ?? '') !== String(committedFilter[k] ?? '')) return true
  }
  return JSON.stringify(traceRange.value) !== committedRangeKey.value
})

const sortMode = ref('time_desc')
const listPage = ref(1)
const listPageSize = ref(10)
const serverTotal = ref(null)
let appliedQuery = null

const selectedRequestId = ref('')
const selectedEvents = ref([])
const selectedMeta = ref({})
const requestArchives = ref([])

// System Observability Events tab
const evRange = ref(createRelativeRange('24h', adminSession.timeZone))
const obsPresets = ['1h', '6h', '24h', '7d', '30d', 'today', 'yesterday']
const evFilter = reactive({ requestId: '', event: '' })
const sysEvents = ref([])
const sysEventsLoading = ref(false)

// Archives tab
const archRange = ref(createRelativeRange('7d', adminSession.timeZone))
const archFilter = reactive({ requestId: '', teamId: '', keyId: '' })
const archiveRows = ref([])
const archiveNextCursor = ref(null)
const archiveLoading = ref(false)
const downloadingArchiveId = ref('')
const poolPage = computed(() => poolChoices(filter.teamId, filter.publicModel))
const keyPage = computed(() => keyChoices(filter.teamId))
const archiveKeyPage = computed(() => keyChoices(archFilter.teamId))

function seenKeys(rows, teamId) {
  const keys = new Map()
  for (const row of rows) {
    if (row.keyId && (!teamId || row.teamId === teamId)) keys.set(row.keyId, { id: row.keyId, name: row.keyName })
  }
  return keyItems([...keys.values()])
}
const requestRows = computed(() => [...rawSummaryItems.value, ...rawEvents.value])
const requestTeams = computed(() => reportTeamItems(requestRows.value))
const requestKeys = computed(() => seenKeys(requestRows.value, filter.teamId))
const archiveKeys = computed(() => seenKeys(archiveRows.value, archFilter.teamId))

// Log stream inspection controls
const logViewMode = ref('all') // 'all' | 'stages' | 'sse'
const showAssembledSse = ref(false)
const expandedRows = ref(new Set())
const highlightedRowIdx = ref(-1)
const copiedId = ref(false)

// Custom Right-Click Context Menu & Rich Content Viewer Modal (JSON / Markdown / Raw)
const ctxMenu = reactive({ open: false, x: 0, y: 0, targetRow: null, assembledMode: false })
const viewerDialog = ref(null)
const viewerTab = ref('json') // 'json' | 'markdown' | 'raw'
const viewerData = ref(null)

const presetMs = { '15m': 15 * 60_000, '1h': 3600_000, '24h': 86400_000, '7d': 7 * 86400_000 }

// Keep unknown stage codes visible for diagnostics.
function zhStageInfo(ev) {
  if (!ev) return { label: tr('未知阶段'), short: tr('阶段'), icon: Activity }
  switch (ev.event) {
    case 'gateway_request_started':
      return { label: tr('入口受理'), short: tr('入口受理'), icon: Inbox }
    case 'chat_requesting':
      return { label: tr('接收请求入参'), short: tr('请求入参'), icon: FileText }
    case 'gateway_route_selected':
      if (ev.poolSource === 'failover_next_candidate') {
        return { label: tr('故障换站选路 ({0})', ev.attemptId || tr('备站')), short: tr('换站选路'), icon: ArrowRightLeft }
      }
      return { label: tr('选路委派 ({0})', ev.attemptId || 'att_01'), short: tr('选路 {0}', ev.attemptId || '').trim(), icon: GitFork }
    case 'upstream_attempt_started':
      return { label: tr('开始调用上游'), short: tr('开始调用上游'), icon: Send }
    case 'send_to_provider':
      return { label: tr('发往上游厂商'), short: tr('发往上游'), icon: Send }
    case 'upstream_attempt_finished':
      if (ev.failoverTriggered) {
        return { label: tr('上游异常换站 ({0})', ev.httpStatus || ''), short: tr('换站 {0}', ev.httpStatus || '').trim(), icon: ArrowRightLeft }
      }
      return { label: tr('上游尝试结束'), short: tr('尝试结束'), icon: AlertTriangle }
    case 'concurrency_rejected':
      return { label: tr('并发准入拒绝'), short: tr('并发拒绝'), icon: XCircle }
    case 'upstream_response':
      return { label: tr('上游首响返回'), short: tr('上游首响'), icon: Zap }
    case 'sse_answer':
      return { label: tr('SSE 回答段 #{0}', ev.payload?.partIndex ?? ''), short: tr('SSE 回答段'), icon: Sparkles }
    case 'sse_chunk': {
      const stageStr = String(ev.stage || '')
      if (stageStr.includes('[DONE]')) return { label: tr('SSE 结束标记 [DONE]'), short: tr('SSE 结束'), icon: Radio }
      if (stageStr.includes('usage')) return { label: tr('SSE 用量尾帧 #{0}', ev.sseIndex || ''), short: tr('SSE 用量帧'), icon: BarChart3 }
      if (stageStr.includes('detached')) return { label: tr('SSE 续读片段 #{0}', ev.sseIndex || ''), short: tr('SSE 续读'), icon: Radio }
      if (stageStr.includes('message_start')) return { label: tr('SSE 起始帧 (message_start)'), short: tr('SSE 起始帧'), icon: Radio }
      if (stageStr.includes('message_delta')) return { label: tr('SSE 终态帧 (message_delta)'), short: tr('SSE 终态帧'), icon: BarChart3 }
      return { label: tr('SSE 上游片段 #{0}', ev.sseIndex || ''), short: tr('SSE 片段'), icon: Radio }
    }
    case 'sse_downstream_detached':
      return { label: tr('客户端断连 · 协议续读'), short: tr('断连续读'), icon: Unplug }
    case 'received_no_stream_info':
      return { label: tr('收到非流式响应'), short: tr('收到响应'), icon: FileJson }
    case 'sse_attempt_usage':
      return { label: String(ev.stage || '').includes('detached') ? tr('流式终态计量 (断连续计)') : tr('流式终态计量'), short: tr('流式计量'), icon: BarChart3 }
    case 'json_attempt_usage':
      return { label: tr('非流式终态计量'), short: tr('普通计量'), icon: BarChart3 }
    case 'protocol_request_finished':
      return { label: tr('协议处理结束'), short: tr('协议处理结束'), icon: Activity }
    case 'gateway_request_finished':
      if (ev.signal === 'cancel') return { label: tr('下游连接关闭'), short: tr('下游关闭'), icon: Unplug }
      if (ev.httpStatus >= 400) return { label: tr('请求异常结束 ({0})', ev.httpStatus), short: tr('失败 {0}', ev.httpStatus), icon: XCircle }
      return { label: tr('请求结束'), short: tr('请求结束'), icon: Activity }
    default:
      return { label: ev.stage || ev.event, short: ev.stage || ev.event, icon: Activity }
  }
}

const requestSummaries = computed(() => {
  const summaryItemMap = new Map()
  for (const it of rawSummaryItems.value) {
    if (it?.requestId) summaryItemMap.set(it.requestId, it)
  }

  const byReq = new Map()
  for (const ev of rawEvents.value) {
    const id = ev.requestId || 'unknown'
    if (!byReq.has(id)) byReq.set(id, [])
    byReq.get(id).push(ev)
  }
  for (const it of rawSummaryItems.value) {
    if (it?.requestId && !byReq.has(it.requestId)) byReq.set(it.requestId, [])
  }
  if (selectedEvents.value.length && byReq.has(selectedRequestId.value)) {
    byReq.set(selectedRequestId.value, selectedEvents.value)
  }

  const summaries = []
  for (const [requestId, evs] of byReq.entries()) {
    const item = summaryItemMap.get(requestId) || null
    const sorted = [...evs].sort((a, b) => new Date(a.timestamp).getTime() - new Date(b.timestamp).getTime())
    const gwFinish = [...sorted].reverse().find(e => e.service === 'gateway' && e.event === 'gateway_request_finished')
    const gwStart = sorted.find(e => e.service === 'gateway' && e.event === 'gateway_request_started')
    const usageEv = [...sorted].reverse().find(e => e.reconciliation || e.usage)
    const delivery = sorted.find(e => e.ttftMs != null && (!gwFinish?.attemptId || e.attemptId === gwFinish.attemptId))
    const attempts = new Set(sorted.map(e => e.attemptId).filter(Boolean))
    const hasFailover = sorted.some(e => e.failoverTriggered || e.poolSource === 'failover_next_candidate')
    const detached = gwFinish?.signal === 'cancel' || sorted.some(e => e.event === 'sse_downstream_detached')
    const sseCount = sorted.filter(e => e.event === 'sse_chunk' || e.event === 'sse_answer').length
    const httpStatus = item?.httpStatus ?? gwFinish?.httpStatus ?? null
    const durationMs = item?.durationMs ?? gwFinish?.durationMs ?? null
    const ttftMs = item?.ttftMs ?? delivery?.ttftMs ?? null

    summaries.push({
      requestId,
      startTime: item?.startedAt || item?.timestamp || sorted[0]?.timestamp,
      endTime: sorted[sorted.length - 1]?.timestamp || item?.finishedAt,
      teamId: item?.teamId || gwFinish?.teamId || gwStart?.teamId || sorted.find(e => e.teamId)?.teamId || '',
      keyId: item?.keyId || sorted.find(e => e.keyId)?.keyId || '',
      authKeyShort: item?.authKeyShort || item?.keyId || sorted.find(e => e.authKeyShort)?.authKeyShort || sorted.find(e => e.keyId)?.keyId || '—',
      businessId: item?.businessId || sorted.find(e => e.businessId)?.businessId || '',
      publicModel: item?.publicModel || gwFinish?.publicModel || sorted.find(e => e.publicModel)?.publicModel || '',
      endpointId: item?.endpointId || gwFinish?.endpointId || [...sorted].reverse().find(e => e.endpointId)?.endpointId || '—',
      apiPath: item?.api || item?.apiPath || gwFinish?.api || gwStart?.api || gwFinish?.apiPath || gwStart?.apiPath || '',
      httpMethod: item?.httpMethod || gwFinish?.httpMethod || gwStart?.httpMethod,
      requestPath: item?.requestPath || gwFinish?.requestPath || gwStart?.requestPath,
      stream: item?.stream ?? sorted.find(e => e.streaming != null)?.streaming ?? gwFinish?.stream ?? gwStart?.stream ?? null,
      httpStatus: httpStatus >= 100 ? httpStatus : null,
      durationMs: durationMs < 0 ? null : durationMs,
      ttftMs: ttftMs < 0 ? null : ttftMs,
      usageTokens: item?.usageTokens ?? null,
      attemptCount: Math.max(1, attempts.size),
      hasFailover,
      detached,
      sseCount,
      reconciliation: usageEv?.reconciliation || null,
      events: sorted,
    })
  }

  if (serverTotal.value !== null) return summaries
  const cf = committedFilter
  const filtered = summaries.filter(s => {
    // A failed request can have no team/model yet. An exact lookup takes precedence
    // without clearing the list filters to which the operator will return.
    if (cf.requestId.trim() === s.requestId) return true
    if (cf.requestId.trim() && !s.requestId.toLowerCase().includes(cf.requestId.trim().toLowerCase())) return false
    if (cf.authKey.trim() && ![s.keyId, s.authKeyShort].some(id => id.toLowerCase().includes(cf.authKey.trim().toLowerCase()))) return false
    if (cf.publicModel && s.publicModel !== cf.publicModel) return false
    if (cf.teamId && s.teamId !== cf.teamId) return false
    if (cf.businessId.trim() && !(s.businessId || '').toLowerCase().includes(cf.businessId.trim().toLowerCase())) return false
    if (cf.endpointId.trim() && !s.events.some(e => (e.endpointId || '').toLowerCase().includes(cf.endpointId.trim().toLowerCase()))) return false
    if (cf.stream === 'true' && s.stream !== true) return false
    if (cf.stream === 'false' && s.stream !== false) return false
    if (cf.outcome === 'ok' && (s.httpStatus == null || s.httpStatus >= 400)) return false
    if (cf.outcome === 'error' && (s.httpStatus == null || s.httpStatus < 400)) return false
    if (cf.durationMin !== '' && (s.durationMs == null || s.durationMs < Number(cf.durationMin))) return false
    if (cf.durationMax !== '' && (s.durationMs == null || s.durationMs > Number(cf.durationMax))) return false
    if (cf.keyword.trim()) {
      const kw = cf.keyword.trim().toLowerCase()
      if (!JSON.stringify(s.events).toLowerCase().includes(kw)) return false
    }
    return true
  })

  if (sortMode.value === 'duration_desc') {
    filtered.sort((a, b) => Number(b.durationMs || 0) - Number(a.durationMs || 0))
  } else if (sortMode.value === 'ttft_desc') {
    filtered.sort((a, b) => Number(b.ttftMs || 0) - Number(a.ttftMs || 0))
  } else {
    filtered.sort((a, b) => new Date(b.startTime).getTime() - new Date(a.startTime).getTime())
  }
  return filtered
})

const totalListPages = computed(() => Math.max(1, Math.ceil((serverTotal.value ?? requestSummaries.value.length) / listPageSize.value)))
const pagedSummaries = computed(() => serverTotal.value !== null ? requestSummaries.value :
  requestSummaries.value.slice((listPage.value - 1) * listPageSize.value, listPage.value * listPageSize.value))
const activeSummary = computed(() =>
  requestSummaries.value.find(s => s.requestId === selectedRequestId.value) || null,
)
function openRelated(page) {
  const row = activeSummary.value
  if (!row) return
  const { from, to } = committedWindow
  emit('navigate', page, { ...requestContext(row.requestId, row, props.initialFilter), from, to })
}

const sseChunkEvents = computed(() => selectedEvents.value.filter(e => e.event === 'sse_chunk' || e.event === 'sse_answer'))
const keyStageEvents = computed(() => selectedEvents.value.filter(e => e.event !== 'sse_chunk' && e.event !== 'sse_answer'))
const assembledAttempts = computed(() => assembleInferenceAttempts(selectedEvents.value))
const outboundInspection = computed(() => {
  const routes = new Map()
  const outbound = []
  for (const ev of selectedEvents.value) {
    if (ev.event === 'send_to_provider') outbound.push(ev)
    if (ev.event === 'gateway_route_selected' && ev.attemptId && ev.endpointId) {
      routes.set(ev.attemptId, ev.endpointId)
    }
  }
  const meta = selectedMeta.value
  const summary = activeSummary.value
  // 换站后的请求摘要可能只记录最终接入点，不能据此给之前的出站尝试补值。
  const singleAttempt = outbound.length === 1 && summary?.attemptCount === 1 && !summary.hasFailover && !meta.truncated
  return outbound.map(e => {
    const matches = meta.attemptId ? e.attemptId === meta.attemptId : singleAttempt
    const fallback = matches && (meta.endpointId || (singleAttempt && summary.endpointId))
    return {
      attemptId: e.attemptId || 'default',
      endpointId: e.endpointId || routes.get(e.attemptId) || fallback || e.payload?.endpointId || '—',
      captureStatus: e.captureStatus || e.payload?.captureStatus || null,
      complete: e.complete ?? e.payload?.complete ?? null,
      outboundChanges: e.outboundChanges || e.payload?.outboundChanges || null,
    }
  })
})
const assembledSseText = computed(() => {
  const fromAnswers = assembledAttempts.value
    .filter(a => a.mode === 'sse_answer')
    .flatMap(a => a.candidates.flatMap(c => c.parts.map(p => p.value)))
    .join('\n')
  if (fromAnswers) return fromAnswers
  return selectedEvents.value.filter(e => e.event === 'sse_chunk').map(e => e.sseDelta || '').join('')
})

// Compact Lifecycle Steps Overview Strip (collapses consecutive SSE chunks into one crisp pill!)
const overviewSteps = computed(() => {
  const evs = selectedEvents.value
  if (!evs.length) return []
  const baseMs = new Date(evs[0].timestamp).getTime()
  const steps = []
  let i = 0
  while (i < evs.length) {
    const ev = evs[i]
    if (ev.event === 'sse_chunk') {
      const startIdx = i
      let count = 0
      while (i < evs.length && evs[i].event === 'sse_chunk') {
        count++
        i++
      }
      const delta = Math.max(0, new Date(evs[startIdx].timestamp).getTime() - baseMs)
      const isDetachedSse = String(evs[startIdx].stage || '').includes('detached')
      steps.push({
        key: `sse-${startIdx}`,
        targetEventIdx: startIdx,
        isSseGroup: true,
        title: isDetachedSse ? tr('断连续读 ×{0}帧', count) : tr('SSE 分片 ×{0}帧', count),
        deltaText: `+${delta}ms`,
        icon: Radio,
        tone: isDetachedSse ? 'warn' : 'info',
      })
      continue
    }
    const info = zhStageInfo(ev)
    const delta = Math.max(0, new Date(ev.timestamp).getTime() - baseMs)
    const isErr = ev.httpStatus != null && ev.httpStatus >= 400
    const isWarn = ev.failoverTriggered || ev.event === 'sse_downstream_detached' || ev.signal === 'cancel'
    steps.push({
      key: `ev-${i}`,
      targetEventIdx: i,
      isSseGroup: false,
      title: info.short,
      deltaText: i === 0 ? '0ms' : `+${delta}ms`,
      icon: info.icon,
      tone: isErr ? 'danger' : isWarn ? 'warn' : 'ok',
    })
    i++
  }
  return steps
})

const displayedLogRows = computed(() => {
  const src = logViewMode.value === 'stages'
    ? keyStageEvents.value
    : logViewMode.value === 'sse'
      ? sseChunkEvents.value
      : selectedEvents.value

  return src.map((ev, idx) => {
    const prev = idx > 0 ? src[idx - 1] : null
    const currMs = ev.timestamp ? new Date(ev.timestamp).getTime() : 0
    const prevMs = prev?.timestamp ? new Date(prev.timestamp).getTime() : currMs
    const deltaMs = idx === 0 ? 0 : Math.max(0, currMs - prevMs)
    const rawText = ev.logText || buildFallbackLogText(ev)
    const isLong = rawText.length > 180 || Boolean(ev.payload)
    const zh = zhStageInfo(ev)
    return {
      idx,
      origIdx: selectedEvents.value.indexOf(ev),
      ev,
      deltaMs,
      rawText,
      isLong,
      prettyPayload: ev.payload ? JSON.stringify(ev.payload, null, 2) : rawText,
      stageLabel: zh.label,
      stageCode: ev.stage || ev.event,
    }
  })
})

function buildFallbackLogText(ev) {
  const parts = []
  for (const [k, v] of Object.entries(ev || {})) {
    if (['timestamp', 'service', 'event', 'stage', 'requestId'].includes(k) || v == null) continue
    parts.push(`${k}: ${typeof v === 'object' ? JSON.stringify(v) : v}`)
  }
  return parts.join(', ') || ev.event
}

function fmtFullMs(iso) {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return String(iso)
  const pad = (n, w = 2) => String(n).padStart(w, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}.${pad(d.getMilliseconds(), 3)}`
}

function fmtShortMs(iso) {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return String(iso)
  const pad = (n, w = 2) => String(n).padStart(w, '0')
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}.${pad(d.getMilliseconds(), 3)}`
}

function teamName(id) {
  return id ? teamLabel(id) : '—'
}

// Jump from Steps Overview to corresponding row in the log table
function jumpToStep(step) {
  if (step.isSseGroup && logViewMode.value === 'stages') {
    logViewMode.value = 'all'
  } else if (!step.isSseGroup && logViewMode.value === 'sse') {
    logViewMode.value = 'all'
  }
  highlightedRowIdx.value = step.targetEventIdx
  setTimeout(() => {
    const el = document.getElementById(`trace-row-${step.targetEventIdx}`)
    el?.scrollIntoView({ behavior: 'smooth', block: 'center' })
  }, 40)
}

// --- Smart Prefix Stripper & Safe JSON / Markdown Parser (Zero Regexes) ---
function stripPrefixAndParseJson(text) {
  const src = String(text || '').trim()
  if (!src) return { strippedPrefix: '', parsed: null, cleanedText: '' }

  // Find first '{' or '[' and matching last '}' or ']'
  const firstBrace = src.indexOf('{')
  const firstBracket = src.indexOf('[')
  let start = -1
  let closeChar = ''
  if (firstBrace >= 0 && (firstBracket < 0 || firstBrace < firstBracket)) {
    start = firstBrace
    closeChar = '}'
  } else if (firstBracket >= 0) {
    start = firstBracket
    closeChar = ']'
  }

  if (start >= 0) {
    const end = src.lastIndexOf(closeChar)
    if (end > start) {
      const candidate = src.slice(start, end + 1)
      try {
        const parsed = JSON.parse(candidate)
        return {
          strippedPrefix: src.slice(0, start).trim(),
          parsed,
          cleanedText: candidate,
        }
      } catch {
        // Fallback: strip leading "data:" if present
      }
    }
  }

  const dataIdx = src.indexOf('data:')
  if (dataIdx >= 0 && dataIdx < 48) {
    const prefix = src.slice(0, dataIdx + 5).trim()
    const rest = src.slice(dataIdx + 5).trim()
    return { strippedPrefix: prefix, parsed: null, cleanedText: rest }
  }
  return { strippedPrefix: '', parsed: null, cleanedText: src }
}

function extractReadableMarkdownSource(parsed, fallbackText, sseDelta) {
  if (sseDelta) return { kind: 'text', text: sseDelta, messages: [] }
  if (parsed && typeof parsed === 'object') {
    const body = parsed.body || parsed
    if (Array.isArray(body.messages) && body.messages.length) {
      return {
        kind: 'messages',
        messages: body.messages.map(m => ({ role: m.role || 'user', content: typeof m.content === 'string' ? m.content : JSON.stringify(m.content, null, 2) })),
        text: '',
      }
    }
    const ch = Array.isArray(body.choices) ? body.choices[0] : null
    if (ch?.message?.content) return { kind: 'text', text: String(ch.message.content), messages: [] }
    if (ch?.delta?.content) return { kind: 'text', text: String(ch.delta.content), messages: [] }
    if (body.delta?.text) return { kind: 'text', text: String(body.delta.text), messages: [] }
    if (body.error?.message) return { kind: 'text', text: tr('### 上游错误 ({0})\n\n{1}', body.error.code || body.error.type || 'ERROR', body.error.message), messages: [] }
  }
  return { kind: 'text', text: String(fallbackText || ''), messages: [] }
}

// Safe Markdown block parser (headings, fenced code, ordered/unordered lists, paragraphs — zero v-html!)
function parseMarkdownBlocks(text) {
  const lines = String(text || '').replaceAll('\r\n', '\n').split('\n')
  const blocks = []
  let i = 0
  while (i < lines.length) {
    const line = lines[i]
    const trimmed = line.trim()
    if (!trimmed) { i++; continue }
    if (trimmed.startsWith('```')) {
      const lang = trimmed.slice(3).trim()
      const codeLines = []
      i++
      while (i < lines.length && !lines[i].trim().startsWith('```')) {
        codeLines.push(lines[i])
        i++
      }
      if (i < lines.length) i++
      blocks.push({ type: 'code', lang, text: codeLines.join('\n') })
      continue
    }
    if (trimmed.startsWith('### ')) { blocks.push({ type: 'h3', text: trimmed.slice(4) }); i++; continue }
    if (trimmed.startsWith('## ')) { blocks.push({ type: 'h2', text: trimmed.slice(3) }); i++; continue }
    if (trimmed.startsWith('# ')) { blocks.push({ type: 'h1', text: trimmed.slice(2) }); i++; continue }

    // Unordered or numbered list
    const isUl = trimmed.startsWith('- ') || trimmed.startsWith('* ')
    const dotPos = trimmed.indexOf('. ')
    const isOl = dotPos > 0 && dotPos <= 3 && !Number.isNaN(Number(trimmed.slice(0, dotPos)))
    if (isUl || isOl) {
      const items = []
      while (i < lines.length) {
        const t = lines[i].trim()
        const u = t.startsWith('- ') || t.startsWith('* ')
        const d = t.indexOf('. ')
        const o = d > 0 && d <= 3 && !Number.isNaN(Number(t.slice(0, d)))
        if (!u && !o) break
        items.push(u ? t.slice(2) : t.slice(d + 2))
        i++
      }
      blocks.push({ type: isOl ? 'ol' : 'ul', items })
      continue
    }
    blocks.push({ type: 'p', text: line })
    i++
  }
  return blocks
}

// Parse inline **bold** and `code` segments safely
function parseInline(text) {
  const s = String(text || '')
  const out = []
  let pos = 0
  while (pos < s.length) {
    const boldIdx = s.indexOf('**', pos)
    const codeIdx = s.indexOf('`', pos)
    let next = -1
    let kind = ''
    if (boldIdx >= 0 && (codeIdx < 0 || boldIdx < codeIdx)) { next = boldIdx; kind = 'bold' }
    else if (codeIdx >= 0) { next = codeIdx; kind = 'code' }
    if (next < 0) {
      out.push({ kind: 'text', text: s.slice(pos) })
      break
    }
    if (next > pos) out.push({ kind: 'text', text: s.slice(pos, next) })
    const delim = kind === 'bold' ? '**' : '`'
    const end = s.indexOf(delim, next + delim.length)
    if (end < 0) {
      out.push({ kind: 'text', text: s.slice(next) })
      break
    }
    out.push({ kind, text: s.slice(next + delim.length, end) })
    pos = end + delim.length
  }
  return out
}

function buildViewerStateFromRow(row) {
  const fromRaw = stripPrefixAndParseJson(row.rawText)
  const parsed = fromRaw.parsed || row.ev.payload || null
  const prettyJson = parsed ? JSON.stringify(parsed, null, 2) : ''
  const mdSrc = extractReadableMarkdownSource(parsed, fromRaw.cleanedText || row.rawText, row.ev.sseDelta)
  return {
    title: tr('{0}（{1}）', row.stageLabel, fmtFullMs(row.ev.timestamp)),
    strippedPrefix: fromRaw.strippedPrefix,
    hasJson: Boolean(parsed),
    prettyJson,
    mdKind: mdSrc.kind,
    mdMessages: mdSrc.messages.map(m => ({ role: m.role, blocks: parseMarkdownBlocks(m.content) })),
    mdBlocks: parseMarkdownBlocks(mdSrc.text),
    rawText: row.rawText,
    cleanedText: prettyJson || fromRaw.cleanedText || row.rawText,
  }
}

function buildViewerStateFromAssembled() {
  const text = assembledSseText.value
  const fromRaw = stripPrefixAndParseJson(text)
  return {
    title: tr('SSE 完整回复拼装预览（共 {0} 帧）', sseChunkEvents.value.length),
    strippedPrefix: fromRaw.strippedPrefix,
    hasJson: Boolean(fromRaw.parsed),
    prettyJson: fromRaw.parsed ? JSON.stringify(fromRaw.parsed, null, 2) : '',
    mdKind: 'text',
    mdMessages: [],
    mdBlocks: parseMarkdownBlocks(text),
    rawText: text,
    cleanedText: text,
  }
}

function openViewer(row, mode = 'auto') {
  ctxMenu.open = false
  const data = row ? buildViewerStateFromRow(row) : buildViewerStateFromAssembled()
  viewerData.value = data
  if (mode === 'auto') {
    viewerTab.value = data.hasJson ? 'json' : 'markdown'
  } else {
    viewerTab.value = mode
  }
  viewerDialog.value?.showModal()
}

function openContextMenu(event, row, assembledMode = false) {
  const menuW = 256
  const menuH = 236
  ctxMenu.x = Math.max(12, Math.min(event.clientX, window.innerWidth - menuW - 12))
  ctxMenu.y = Math.max(12, Math.min(event.clientY, window.innerHeight - menuH - 12))
  ctxMenu.targetRow = row
  ctxMenu.assembledMode = assembledMode
  ctxMenu.open = true
}

function closeContextMenu() {
  ctxMenu.open = false
}

function copyFromContext(cleanedOnly) {
  const data = ctxMenu.assembledMode
    ? buildViewerStateFromAssembled()
    : ctxMenu.targetRow
      ? buildViewerStateFromRow(ctxMenu.targetRow)
      : null
  ctxMenu.open = false
  if (!data) return
  copyText(cleanedOnly ? data.cleanedText : data.rawText, cleanedOnly ? tr('剥离前缀后的内容') : tr('原始日志'))
}

function toggleRowExpand(idx) {
  const next = new Set(expandedRows.value)
  if (next.has(idx)) next.delete(idx)
  else next.add(idx)
  expandedRows.value = next
}

function toggleExpandAll() {
  const expandable = displayedLogRows.value.filter(r => r.isLong).map(r => r.idx)
  if (expandedRows.value.size >= expandable.length && expandable.length > 0) {
    expandedRows.value = new Set()
  } else {
    expandedRows.value = new Set(expandable)
  }
}

async function copyText(text, label = tr('内容')) {
  try {
    await navigator.clipboard.writeText(text)
    emit('toast', tr('已复制{0}', label), 'ok')
  } catch {
    emit('toast', tr('复制失败，请手动选中复制'), 'info')
  }
}

async function copyReqId(id) {
  await copyText(id, ` RequestID ${id}`)
  copiedId.value = true
  setTimeout(() => { copiedId.value = false }, 1600)
}

function resetFilters() {
  traceRange.value = createRelativeRange('24h', adminSession.timeZone)
  Object.assign(filter, {
    authKey: '', publicModel: '', teamId: '', stream: '',
    businessId: '', requestId: '', endpointId: '', outcome: '', keyword: '', durationMin: '', durationMax: '',
  })
  searchTraces()
}

async function selectRequest(requestId, knownRes) {
  const current = ++detailRevision
  selectedEvents.value = []
  requestArchives.value = []
  selectedMeta.value = {}
  selectedRequestId.value = requestId
  logViewMode.value = 'all'
  showAssembledSse.value = false
  expandedRows.value = new Set()
  highlightedRowIdx.value = -1
  detailLoading.value = true
  try {
    const [res, arch] = await Promise.all([
      knownRes ? Promise.resolve(knownRes) : controlApi.getTraceRequest(requestId),
      controlApi.listRequestArchives(requestId).catch(() => ({ items: [] })),
    ])
    if (current !== detailRevision) return
    const events = (Array.isArray(res) ? res : (res?.events || [])).filter(event => event.requestId === requestId)
    selectedMeta.value = {
      capture: res?.capture, code: res?.code, detail: res?.detail,
      attemptId: res?.attemptId, endpointId: res?.endpointId, truncated: res?.truncated,
    }
    requestArchives.value = arch?.items || []
    selectedEvents.value = [...events].sort((a, b) => {
      if (a.event === 'sse_chunk' && b.event === 'sse_chunk' && a.attemptId === b.attemptId) return a.sseIndex - b.sseIndex
      return new Date(a.timestamp).getTime() - new Date(b.timestamp).getTime()
    })
  } catch (e) {
    if (current === detailRevision) readError.value = e.message
  } finally {
    if (current === detailRevision) detailLoading.value = false
  }
}

function changeListPage(page) {
  if (serverTotal.value !== null) return searchTraces(page)
  listPage.value = page
}

async function searchTraces(nextPage) {
  const paging = Number.isInteger(nextPage) && appliedQuery !== null
  const page = paging ? nextPage : 1
  const current = ++listRevision
  ++detailRevision
  loading.value = true
  detailLoading.value = false
  readError.value = ''
  rawEvents.value = []
  rawSummaryItems.value = []
  selectedEvents.value = []
  selectedRequestId.value = ''
  try {
    const win = resolveTimeRange(traceRange.value, { timeZone: adminSession.timeZone })
    const maxDays = filter.keyword.trim() ? 7 : 31
    if (!filter.requestId.trim() && (win.durationMs <= 0 || win.days > maxDays + 0.001)) {
      readError.value = filter.keyword.trim()
        ? tr('带关键字全文检索时时间窗口最长 7 天（当前 {0} 天），请缩小时间范围；您的关键字已保留。', win.days.toFixed(1))
        : tr('时间查询窗口最长 31 天（当前 {0} 天），请缩小时间范围。', win.days.toFixed(1))
      loading.value = false
      return
    }
    if (!paging) {
      Object.assign(committedFilter, { ...filter })
      committedRangeKey.value = JSON.stringify(traceRange.value)
      committedWindow = win
    }
    const query = paging ? appliedQuery : {
      teamId: filter.teamId || null,
      publicModel: filter.publicModel || null,
      endpointId: filter.endpointId.trim() || null,
      from: adminSession.mode === 'live' ? win.from : null,
      to: adminSession.mode === 'live' ? win.to : null,
      authKey: filter.authKey.trim(), stream: filter.stream, businessId: filter.businessId.trim(),
      outcome: filter.outcome, keyword: filter.keyword.trim(), durationMin: filter.durationMin, durationMax: filter.durationMax,
      size: listPageSize.value, sort: sortMode.value,
    }
    const exactId = !paging && filter.requestId.trim()
    const res = exactId ? await controlApi.getTraceRequest(exactId) : await controlApi.listTraceEvents({ ...query, page })
    if (current !== listRevision) return
    rawEvents.value = exactId ? (res.events || []).filter(event => event.requestId === exactId) : res.events || []
    rawSummaryItems.value = Array.isArray(res.items) ? res.items : []
    if (exactId && !rawEvents.value.length && !rawSummaryItems.value.length) rawSummaryItems.value = [{ requestId: exactId }]
    serverTotal.value = res.total ?? null
    appliedQuery = serverTotal.value === null ? null : query
    listPage.value = page
    if (requestSummaries.value.length) {
      const target = requestSummaries.value[0].requestId
      await selectRequest(target, exactId === target ? res : undefined)
    } else {
      selectedRequestId.value = ''
      selectedEvents.value = []
    }
  } catch (e) {
    if (current === listRevision) { readError.value = e.message; serverTotal.value = null; appliedQuery = null }
  } finally {
    if (current === listRevision) loading.value = false
  }
}

async function loadSysEvents() {
  const win = resolveTimeRange(evRange.value, { timeZone: adminSession.timeZone })
  if (win.durationMs <= 0 || win.days > 31.001) {
    emit('toast', tr('系统观测事件查询范围最长 31 天'), 'warn')
    return
  }
  sysEventsLoading.value = true
  try {
    const res = await controlApi.listObservabilityEvents({
      requestId: evFilter.requestId.trim() || undefined,
      event: evFilter.event.trim() || undefined,
      from: win.from,
      to: win.to,
      limit: 100,
    })
    sysEvents.value = res?.items || res?.events || (Array.isArray(res) ? res : [])
  } catch (e) {
    sysEvents.value = []
    emit('toast', e.message, 'danger')
  } finally {
    sysEventsLoading.value = false
  }
}

async function loadArchives(append = false) {
  const win = resolveTimeRange(archRange.value, { timeZone: adminSession.timeZone })
  if (win.durationMs <= 0 || win.days > 31.001) {
    emit('toast', tr('归档原件查询范围最长 31 天'), 'warn')
    return
  }
  archiveLoading.value = true
  try {
    const res = await controlApi.listAdminArchives({
      requestId: archFilter.requestId.trim() || undefined,
      teamId: archFilter.teamId || undefined,
      keyId: archFilter.keyId.trim() || undefined,
      from: win.from,
      to: win.to,
      after: append && archiveNextCursor.value ? archiveNextCursor.value : '0',
      limit: 50,
    })
    const list = res?.items || []
    archiveRows.value = append ? [...archiveRows.value, ...list] : list
    archiveNextCursor.value = res?.nextCursor || null
  } catch (e) {
    if (!append) archiveRows.value = []
    emit('toast', e.message, 'danger')
  } finally {
    archiveLoading.value = false
  }
}

async function downloadArchive(item) {
  downloadingArchiveId.value = item.id
  try {
    const { blob, filename } = await controlApi.downloadAdminArchive(item.id)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = filename || item.filename || `${item.id}.bin`
    document.body.appendChild(a)
    a.click()
    a.remove()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
    emit('toast', tr('已下载归档原件 {0}', a.download))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    downloadingArchiveId.value = ''
  }
}

watch(sortMode, () => { if (serverTotal.value !== null) searchTraces() })
watch(mainTab, next => {
  if (next === 'events') loadSysEvents()
  else if (next === 'archives') loadArchives(false)
})

function handleGlobalKeydown(e) {
  if (e.key === 'Escape') closeContextMenu()
}

onMounted(async () => {
  window.addEventListener('click', closeContextMenu)
  window.addEventListener('keydown', handleGlobalKeydown)
  await searchTraces()
})

onBeforeUnmount(() => {
  window.removeEventListener('click', closeContextMenu)
  window.removeEventListener('keydown', handleGlobalKeydown)
})

watch(() => adminSession.mode, () => {
  viewerDialog.value?.close()
  viewerData.value = null
  closeContextMenu()
  searchTraces()
})
</script>

<template>
  <div class="trace-page">
    <div class="page-head" style="margin-bottom: 2px">
      <div>
        <h1>{{ tr('全链路诊断与归档') }}</h1>
        <p>{{ tr('按请求 ID 查看每次尝试、上游响应与计费凭证，也可按团队、模型或关键词筛选。') }}</p>
      </div>
      <div class="tabs" style="margin: 0">
        <button type="button" class="tab-btn" :class="{ active: mainTab === 'requests' }" @click="mainTab = 'requests'">{{ tr('请求全链路诊断') }}</button>
        <button type="button" class="tab-btn" :class="{ active: mainTab === 'events' }" @click="mainTab = 'events'">{{ tr('系统事件') }}</button>
        <button type="button" class="tab-btn" :class="{ active: mainTab === 'archives' }" @click="mainTab = 'archives'">{{ tr('归档原件') }}</button>
      </div>
    </div>

    <template v-if="mainTab === 'requests'">
    <p v-if="readError" class="alert alert-warn" role="alert">{{ readError }}</p>
    <!-- Top Full 3-Row Search Bar -->
    <form class="card filter-panel" @submit.prevent="searchTraces()">
      <div class="fp-row">
        <div class="fp-field fp-fixed">
          <label>{{ tr('时间范围') }}</label>
          <TimeRangePicker
            v-model="traceRange"
            align="left"
            :presets="tracePresets"
            :time-zone="adminSession.timeZone"
            :max-days="filter.keyword.trim() ? 7 : 31"
          />
        </div>
        <div class="fp-field">
          <label>API Key</label>
          <HistoryFilter v-model="filter.authKey" label="API Key" :placeholder="tr('Key ID 或前缀')"
            :load-page="keyPage" :items="requestKeys" @submit="searchTraces()" />
        </div>
        <div class="fp-field">
          <label>{{ tr('模型名称') }}</label>
          <HistoryFilter v-model="filter.publicModel" :label="tr('公开模型')" :placeholder="tr('全部模型')"
            :load-page="modelChoices()" @submit="searchTraces()" />
        </div>
        <div class="fp-field">
          <label>{{ tr('所属团队') }}</label>
          <HistoryFilter :model-value="filter.teamId" :label="tr('团队')" :placeholder="tr('全部团队')" lazy
            :load-page="teamChoices()" :items="requestTeams" @update:model-value="updateFilter(filter, 'teamId', $event)"
            @select="rememberTeam" @submit="searchTraces()" />
        </div>
      </div>

      <div class="fp-row">
        <div class="fp-field fp-fixed">
          <label>{{ tr('是否流式') }}</label>
          <div class="tabs fp-tabs">
            <button type="button" class="tab-btn" :class="{ active: filter.stream === '' }" @click="filter.stream = ''">{{ tr('全部') }}</button>
            <button type="button" class="tab-btn" :class="{ active: filter.stream === 'true' }" @click="filter.stream = 'true'">{{ tr('流式 SSE') }}</button>
            <button type="button" class="tab-btn" :class="{ active: filter.stream === 'false' }" @click="filter.stream = 'false'">{{ tr('非流') }}</button>
          </div>
        </div>
        <div class="fp-field">
          <label>{{ tr('业务 ID') }}</label>
          <HistoryFilter v-model="filter.businessId" :label="tr('业务 ID')" :load-page="poolPage"
            :placeholder="tr('如 sales')" @submit="searchTraces()" />
        </div>
        <div class="fp-field">
          <label>{{ tr('请求 ID') }}</label>
          <HistoryFilter v-model="filter.requestId" :label="tr('请求 ID')" :placeholder="tr('请求 ID')" @submit="searchTraces()" />
        </div>
        <div class="fp-field">
          <label>{{ tr('接入点') }}</label>
          <HistoryFilter v-model="filter.endpointId" :label="tr('接入点')" :load-page="endpointChoices()"
            :placeholder="tr('如 chat-a')" @submit="searchTraces()" />
        </div>
      </div>

      <div class="fp-row">
        <div class="fp-field fp-fixed">
          <label>{{ tr('是否报错') }}</label>
          <div class="tabs fp-tabs">
            <button type="button" class="tab-btn" :class="{ active: filter.outcome === '' }" @click="filter.outcome = ''">{{ tr('全部') }}</button>
            <button type="button" class="tab-btn" :class="{ active: filter.outcome === 'ok' }" @click="filter.outcome = 'ok'">{{ tr('正常') }}</button>
            <button type="button" class="tab-btn" :class="{ active: filter.outcome === 'error' }" @click="filter.outcome = 'error'">{{ tr('报错') }}</button>
          </div>
        </div>
        <div class="fp-field" style="flex: 1.5">
          <label>{{ tr('日志内容') }}</label>
          <input
            v-model="filter.keyword"
            class="input"
            :placeholder="tr('搜索请求、响应或 SSE')"
            :title="tr('ES 底层使用短语全文检索 (match_phrase)，PG 兜底按子串匹配；填写关键词时时间跨度上限自动收紧至 7 天')"
          />
        </div>
        <div class="fp-field fp-fixed">
          <label>{{ tr('时长(ms)') }}</label>
          <div style="display: flex; align-items: center; gap: 6px">
            <input v-model="filter.durationMin" class="input num" type="number" :placeholder="tr('最小')" style="width: 78px" />
            <span style="color: var(--text-muted)">-</span>
            <input v-model="filter.durationMax" class="input num" type="number" :placeholder="tr('最大')" style="width: 78px" />
          </div>
        </div>
        <div class="fp-actions">
          <span v-if="filtersDirty" class="dirty-hint" :title="tr('筛选条件已变更，点击「开始查询」后生效')">{{ tr('条件待查询') }}</span>
          <button class="btn btn-primary" type="submit" :disabled="loading">
            <Search :size="14" /> {{ tr('开始查询') }}
          </button>
          <button class="btn btn-ghost" type="button" @click="resetFilters" :title="tr('重置条件并刷新')">
            <RotateCcw :size="14" />
          </button>
        </div>
      </div>
      <div v-if="filter.requestId.trim()" class="hint">{{ tr('指定请求 ID 时仅按该 ID 查询，清除后再应用其余筛选。') }}</div>
    </form>

    <!-- Main Split Workbench -->
    <div class="trace-split" :class="{ collapsed: !listVisible }">
      <!-- Left Request List -->
      <aside v-if="listVisible" class="card req-sidebar">
        <div class="rs-head">
          <select v-model="sortMode" class="select" style="height: 28px; font-size: 12px; width: auto; flex: 1">
            <option value="time_desc">{{ tr('按时间倒序 ({0})', requestSummaries.length) }}</option>
            <option value="duration_desc">{{ tr('按总耗时倒序') }}</option>
            <option value="ttft_desc">{{ tr('按首响倒序') }}</option>
          </select>
          <div class="rs-pager">
            <button type="button" class="btn btn-ghost btn-sm btn-icon" :disabled="listPage <= 1" @click="changeListPage(listPage - 1)"><ChevronLeft :size="14" /></button>
            <span class="num" style="font-size: 11.5px">{{ listPage }}/{{ totalListPages }}</span>
            <button type="button" class="btn btn-ghost btn-sm btn-icon" :disabled="listPage >= totalListPages" @click="changeListPage(listPage + 1)"><ChevronRight :size="14" /></button>
          </div>
          <button type="button" class="btn btn-ghost btn-sm btn-icon" :title="tr('收起请求列表')" @click="listVisible = false">
            <PanelLeftClose :size="14" />
          </button>
        </div>

        <div class="rs-list">
          <button
            v-for="s in pagedSummaries"
            :key="s.requestId"
            type="button"
            class="req-card"
            :class="{ active: selectedRequestId === s.requestId, err: s.httpStatus != null && s.httpStatus >= 400 }"
            @click="selectRequest(s.requestId)"
          >
            <div class="rc-model mono">{{ requestOperation(s).title }}</div>
            <div class="rc-meta num">
              {{ tr('耗时 {0}', formatDurationMs(s.durationMs, tr('未知'))) }}
              <template v-if="s.usageTokens != null"> · Tokens {{ formatCount(s.usageTokens, tr('未知')) }}</template>
              · {{ fmtShortMs(s.startTime) }}
            </div>
            <div class="rc-path mono">{{ s.apiPath || tr('接口未记录') }}</div>
            <div class="rc-key mono">{{ s.authKeyShort }} · {{ s.businessId || teamName(s.teamId) }}</div>
            <div class="rc-status">
              <span :class="s.httpStatus >= 400 ? 'st-err' : s.httpStatus >= 100 ? 'st-ok' : 'st-warn'">
                {{ s.httpStatus >= 100 ? `HTTP ${s.httpStatus}` : tr('待查') }}
              </span>
              <span v-if="s.stream != null"> · {{ s.stream ? tr('流式 ({0}段)', s.sseCount) : tr('非流式') }}</span>
              <span v-if="s.hasFailover" class="st-warn"> {{ tr('· 换站×{0}', s.attemptCount) }}</span>
              <span v-if="s.detached" class="st-warn"> {{ tr('· 断连续计') }}</span>
            </div>
          </button>
          <div v-if="!pagedSummaries.length" class="empty-state" style="padding: 32px 12px">{{ tr('暂无匹配请求') }}</div>
        </div>
      </aside>

      <!-- Right Full-Detail Log Inspector -->
      <section class="card log-workspace">
        <template v-if="activeSummary">
          <!-- Full-Width Status Summary Banner -->
          <div
            class="trace-banner"
            :class="activeSummary.httpStatus >= 400 ? 'banner-err' : activeSummary.detached || activeSummary.httpStatus < 100 ? 'banner-warn' : 'banner-ok'"
          >
            <button v-if="!listVisible" type="button" class="btn btn-sm" style="margin-right: 4px" @click="listVisible = true">
              <PanelLeftOpen :size="14" /> {{ tr('列表') }}
            </button>
            <div class="tb-info mono">
              <span class="tb-kv"><strong>RequestID</strong> {{ activeSummary.requestId }}</span>
              <span v-if="activeSummary.publicModel" class="tb-kv"><strong>{{ tr('模型') }}</strong> {{ activeSummary.publicModel }}</span>
              <span class="tb-kv tb-route"><strong>{{ tr('API / 路径') }}</strong> {{ requestOperation(activeSummary).detail }}</span>
              <span class="tb-kv"><strong>Endpoint</strong> {{ activeSummary.endpointId }}</span>
              <span class="tb-kv"><strong>{{ tr('开始时间') }}</strong> {{ fmtFullMs(activeSummary.startTime) }}</span>
              <span class="tb-kv"><strong>{{ tr('耗时') }}</strong> {{ activeSummary.durationMs != null ? `${activeSummary.durationMs}ms` : '—' }}</span>
              <span class="tb-kv"><strong>TTFT</strong> {{ activeSummary.ttftMs != null ? `${activeSummary.ttftMs}ms` : '—' }}</span>
              <span v-if="activeSummary.reconciliation" class="tb-kv">
                <strong>Tokens</strong> {{ tr('命中 {0} / 未命中 {1} / 输出 {2}', activeSummary.reconciliation.cacheHitTokens ?? activeSummary.reconciliation.cacheHit ?? '—', activeSummary.reconciliation.cacheMissTokens ?? activeSummary.reconciliation.cacheMiss ?? '—', activeSummary.reconciliation.outputTokens ?? activeSummary.reconciliation.output ?? '—') }}
              </span>
            </div>
            <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
              <button class="btn btn-sm" type="button" @click="copyReqId(activeSummary.requestId)">
                <Check v-if="copiedId" :size="13" />
                <Copy v-else :size="13" />
                <span>{{ copiedId ? tr('已复制') : tr('复制 ID') }}</span>
              </button>
              <button class="btn btn-sm" type="button" :title="tr('前往账务与任务运维核查计费与冻结状态')" @click="openRelated('billing')">{{ tr('账务') }}</button>
              <button class="btn btn-sm" type="button" :title="tr('前往「模型与渠道」查看该接入点的健康状态与配置')" @click="openRelated('catalog')">{{ tr('渠道') }}</button>
              <button class="btn btn-sm" type="button" @click="openRelated('pricing')">{{ tr('定价') }}</button>
              <button class="btn btn-sm" type="button" @click="openRelated('analytics')">{{ tr('流量') }}</button>
              <button v-if="hasPerm('catalog')" class="btn btn-sm" type="button" :title="tr('前往运营调试台复现模型调用')" @click="openRelated('playground')">{{ tr('复现') }}</button>
            </div>
          </div>

          <RequestDiagnosis v-if="!detailLoading && hasPerm('audit')" :key="activeSummary.requestId"
            :summary="activeSummary" :exact="committedFilter.requestId.trim() === activeSummary.requestId"
            :truncated="selectedMeta.truncated" @navigate="openRelated" />

          <!-- Restored Interactive Lifecycle Steps Overview Strip -->
          <div v-if="overviewSteps.length" class="steps-strip" :aria-label="tr('链路阶段概要')">
            <template v-for="(st, sIdx) in overviewSteps" :key="st.key">
              <button
                type="button"
                class="step-pill"
                :class="[`step-${st.tone}`, { active: highlightedRowIdx === st.targetEventIdx }]"
                @click="jumpToStep(st)"
                :title="tr('点击定位至对应日志行')"
              >
                <span class="step-icon"><component :is="st.icon" :size="12" /></span>
                <span class="step-text">
                  <strong>{{ st.title }}</strong>
                  <span class="num">{{ st.deltaText }}</span>
                </span>
              </button>
              <span v-if="sIdx < overviewSteps.length - 1" class="step-arrow" aria-hidden="true">→</span>
            </template>
          </div>

          <!-- SSE & Log Stream Toolbar -->
          <div class="log-toolbar">
            <div class="tabs fp-tabs">
              <button type="button" class="tab-btn" :class="{ active: logViewMode === 'all' }" @click="logViewMode = 'all'">
                <Layers :size="13" /> {{ tr('全部日志 ({0})', selectedEvents.length) }}
              </button>
              <button type="button" class="tab-btn" :class="{ active: logViewMode === 'stages' }" @click="logViewMode = 'stages'">
                <Activity :size="13" /> {{ tr('仅关键阶段 ({0})', keyStageEvents.length) }}
              </button>
              <button v-if="sseChunkEvents.length" type="button" class="tab-btn" :class="{ active: logViewMode === 'sse' }" @click="logViewMode = 'sse'">
                <Radio :size="13" /> {{ tr('仅 SSE 上游片段 ({0})', sseChunkEvents.length) }}
              </button>
            </div>

            <span class="hint-tip">{{ tr('右键任意日志内容可剥离') }} <code class="mono">data:</code> {{ tr('前缀并以 JSON / Markdown 渲染查看') }}</span>

            <div style="display: flex; gap: 8px; align-items: center; margin-left: auto; flex-wrap: wrap">
              <button
                v-if="sseChunkEvents.length"
                type="button"
                class="btn btn-sm"
                :class="{ 'btn-primary': showAssembledSse }"
                @click="showAssembledSse = !showAssembledSse"
              >
                <Sparkles :size="13" />
                <span>{{ showAssembledSse ? tr('收起拼装预览') : tr('拼装流式输出预览') }}</span>
              </button>
              <button type="button" class="btn btn-sm" @click="toggleExpandAll">
                <FileText :size="13" />
                <span>{{ expandedRows.size > 0 ? tr('全部收起') : tr('全部展开报文') }}</span>
              </button>
            </div>
          </div>

          <!-- Capture Mode / Errors-Only / Disabled Notice & Outbound / Archives Strips -->
          <div v-if="selectedMeta.code === 'INFERENCE_ERRORS_ONLY' || selectedMeta.code === 'INFERENCE_CAPTURE_DISABLED' || selectedMeta.detail" class="alert alert-info" style="margin: 10px 16px 0">
            <strong>{{ tr('采集策略提示（{0}）：', selectedMeta.code || selectedMeta.capture) }}</strong>
            <span v-if="selectedMeta.code === 'INFERENCE_ERRORS_ONLY'">{{ tr('当前仅留存异常正文，此请求在保留期内没有可展示的异常正文。') }}</span>
            <span v-else-if="selectedMeta.code === 'INFERENCE_CAPTURE_DISABLED'">{{ tr('推理正文留存已关闭。') }}</span>
            <span v-else>{{ selectedMeta.detail }}</span>
          </div>

          <div v-if="outboundInspection.length" style="padding: 8px 16px; border-bottom: 1px solid var(--border-subtle); background: var(--surface-subtle); display: flex; flex-wrap: wrap; gap: 8px; align-items: center; font-size: 12px">
            <strong>{{ tr('出站请求') }}</strong>
            <span v-for="(ob, idx) in outboundInspection" :key="idx" class="badge mono" style="white-space: normal; overflow-wrap: anywhere">
              {{ ob.attemptId }} ({{ ob.endpointId === '—' ? tr('接入点未记录') : ob.endpointId }})
              <template v-if="ob.captureStatus"> · {{ ob.captureStatus }}</template>
              <template v-if="ob.complete === false"> {{ tr('· 截断') }}</template>
              <template v-if="ob.outboundChanges"> {{ tr('· 改写:{0}', typeof ob.outboundChanges === 'string' ? ob.outboundChanges : JSON.stringify(ob.outboundChanges)) }}</template>
            </span>
          </div>

          <div v-if="requestArchives.length" style="padding: 8px 16px; border-bottom: 1px solid var(--border-subtle); display: flex; flex-wrap: wrap; gap: 8px; align-items: center; font-size: 12px">
            <strong><FileArchive :size="13" style="vertical-align: -2px; margin-right: 4px" />{{ tr('关联归档原件：') }}</strong>
            <button
              v-for="arch in requestArchives"
              :key="arch.id"
              type="button"
              class="btn btn-sm"
              :disabled="downloadingArchiveId === arch.id"
              @click="downloadArchive(arch)"
            >
              <Download :size="12" />
              <span class="mono">{{ arch.filename || arch.id }} ({{ formatBytes(arch.sizeBytes) }})</span>
            </button>
          </div>

          <!-- Optional Assembled SSE Text / Structured sse_answer Preview Card -->
          <div v-if="showAssembledSse && sseChunkEvents.length" class="assembled-box" @contextmenu.prevent="openContextMenu($event, null, true)">
            <div class="ab-head">
              <strong>{{ tr('SSE 回复还原') }}</strong>
              <div style="display: flex; gap: 6px">
                <button type="button" class="btn btn-sm btn-ghost" @click="openViewer(null, 'markdown')"><BookOpen :size="12" /> {{ tr('Markdown 渲染') }}</button>
                <button type="button" class="btn btn-sm btn-ghost" @click="copyText(assembledSseText, tr('完整回复文本'))"><Copy :size="12" /> {{ tr('复制全文') }}</button>
              </div>
            </div>
            <div v-if="assembledAttempts.some(a => a.mode === 'sse_answer')" style="padding: 10px 12px; display: flex; flex-direction: column; gap: 10px">
              <div v-for="att in assembledAttempts.filter(a => a.mode === 'sse_answer')" :key="att.attemptId" style="display: flex; flex-direction: column; gap: 6px">
                <div style="display: flex; gap: 6px; flex-wrap: wrap; align-items: center; font-size: 11.5px">
                  <span class="badge mono">{{ att.attemptId }}</span>
                  <span class="badge">{{ tr('{0} 段 sse_answer', att.answerSegments) }}</span>
                  <span v-if="att.ttftMs != null" class="badge num">TTFT {{ att.ttftMs }}ms</span>
                  <span v-if="att.interrupted" class="badge badge-warn">{{ tr('已中断') }}</span>
                  <span v-if="att.downstreamDetached" class="badge badge-warn">{{ tr('客户端断连续读') }}</span>
                  <span v-if="att.projectionIncomplete" class="badge badge-warn">{{ tr('投影不完整') }}</span>
                  <span v-if="Object.keys(att.finishReasons).length" class="badge mono">finish: {{ JSON.stringify(att.finishReasons) }}</span>
                </div>
                <div v-for="cand in att.candidates" :key="cand.index" style="border: 1px solid var(--border-subtle); border-radius: 8px; background: #fff; padding: 8px 10px">
                  <div v-if="att.candidates.length > 1" class="mono" style="font-size: 11px; color: var(--text-muted); margin-bottom: 4px">{{ tr('候选 #{0}', cand.index) }}</div>
                  <div v-for="(part, pIdx) in cand.parts" :key="pIdx" style="margin-bottom: 6px">
                    <span class="badge mono" style="margin-bottom: 3px">{{ part.type }}<template v-if="part.at"> · {{ part.at }}</template></span>
                    <pre class="ab-text" style="padding: 4px 0">{{ part.value }}</pre>
                  </div>
                </div>
              </div>
            </div>
            <pre v-else class="ab-text">{{ assembledSseText || tr('（无文本增量片段）') }}</pre>
          </div>

          <!-- 3-Column Chronological Millisecond Log Table (时间 | 日志内容 | 阶段[中文]) -->
          <div class="log-table-wrap">
            <table class="data-table log-table">
              <thead>
                <tr>
                  <th style="width: 202px">{{ tr('时间') }}</th>
                  <th>{{ tr('日志内容') }}</th>
                  <th style="width: 196px">{{ tr('阶段') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="row in displayedLogRows"
                  :key="row.idx"
                  :id="`trace-row-${row.origIdx}`"
                  :class="{
                    'row-sse': row.ev.event === 'sse_chunk',
                    'row-err': row.ev.httpStatus >= 400 || row.ev.failoverTriggered,
                    'row-detach': row.ev.event === 'sse_downstream_detached',
                    'row-highlight': highlightedRowIdx === row.origIdx,
                  }"
                >
                  <td class="col-time mono">
                    <div>{{ fmtFullMs(row.ev.timestamp) }}</div>
                    <div class="time-delta num">+{{ row.deltaMs }} ms</div>
                  </td>

                  <td class="col-content" @contextmenu.prevent="openContextMenu($event, row)">
                    <div v-if="row.ev.event === 'sse_chunk' && row.ev.sseDelta" class="sse-delta-pill">
                      <span class="sse-tag">{{ tr('片段文本') }}</span>
                      <span>{{ row.ev.sseDelta }}</span>
                    </div>

                    <div class="log-body-row" :class="{ expanded: expandedRows.has(row.idx) }">
                      <pre v-if="expandedRows.has(row.idx)" class="log-expanded mono">{{ row.prettyPayload }}</pre>
                      <div v-else class="log-clamped mono">{{ row.rawText }}</div>

                      <div class="log-row-actions">
                        <button v-if="row.isLong" type="button" class="link-btn" @click="toggleRowExpand(row.idx)">
                          <template v-if="expandedRows.has(row.idx)">{{ tr('收起') }} <ChevronUp :size="12" /></template>
                          <template v-else>{{ tr('展开') }} <ChevronDown :size="12" /></template>
                        </button>
                        <button type="button" class="copy-mini" :title="tr('格式化查看 (JSON / Markdown)')" @click="openViewer(row, 'auto')">
                          <Eye :size="13" />
                        </button>
                        <button type="button" class="copy-mini" :title="tr('复制本行日志')" @click="copyText(row.prettyPayload, tr('该阶段日志'))">
                          <Copy :size="12" />
                        </button>
                      </div>
                    </div>
                  </td>

                  <td class="col-stage">
                    <div class="stage-name">{{ row.stageLabel }}</div>
                    <div class="stage-tags">
                      <span class="badge" :class="row.ev.service === 'gateway' ? 'badge-brand' : 'badge-info'">{{ row.ev.service === 'gateway' ? tr('网关') : tr('协议') }}</span>
                      <span v-if="row.ev.attemptId" class="badge mono">{{ row.ev.attemptId }}</span>
                      <span v-if="row.ev.httpStatus != null" class="badge mono" :class="row.ev.httpStatus >= 400 ? 'badge-danger' : 'badge-ok'">{{ row.ev.httpStatus }}</span>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <div v-else class="empty-state" style="padding: 80px 24px">
          {{ detailLoading ? tr('正在加载链路详情…') : tr('请在左侧选择一条请求查看完整毫秒级日志与逐帧 SSE 片段') }}
        </div>
      </section>
    </div>
    </template>

    <!-- System Observability Events Tab -->
    <section v-else-if="mainTab === 'events'" class="card">
      <div class="card-header" style="flex-wrap: wrap; gap: 8px">
        <h3>{{ tr('系统事件') }}</h3>
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
          <TimeRangePicker
            v-model="evRange"
            align="left"
            :presets="obsPresets"
            :time-zone="adminSession.timeZone"
            :max-days="31"
          />
          <input v-model="evFilter.requestId" class="input mono" style="width: 190px" :placeholder="tr('Request ID（可选）')" @keydown.enter="loadSysEvents" />
          <input v-model="evFilter.event" class="input mono" style="width: 180px" :placeholder="tr('事件名（如 failover）')" @keydown.enter="loadSysEvents" />
          <button class="btn btn-primary btn-sm" type="button" :disabled="sysEventsLoading" @click="loadSysEvents">{{ tr('查询事件') }}</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="data-table">
          <thead><tr><th>{{ tr('时间') }}</th><th>{{ tr('服务 / 事件') }}</th><th>Request ID</th><th>{{ tr('模型 / Endpoint') }}</th><th>{{ tr('内容摘要') }}</th></tr></thead>
          <tbody>
            <tr v-for="(ev, idx) in sysEvents" :key="idx">
              <td class="mono" style="white-space: nowrap">{{ fmtShortMs(ev.timestamp) }}</td>
              <td>
                <span class="badge" :class="ev.service === 'gateway' ? 'badge-brand' : 'badge-info'">{{ ev.service || 'sys' }}</span>
                <span class="mono" style="margin-left: 5px; font-weight: 600">{{ ev.event }}</span>
              </td>
              <td class="mono">
                <button v-if="ev.requestId" class="link-btn mono" type="button" @click="mainTab = 'requests'; filter.requestId = ev.requestId; searchTraces()">{{ ev.requestId }}</button>
                <span v-else>—</span>
              </td>
              <td class="mono">{{ ev.publicModel || '—' }} <span style="color: var(--text-muted)">{{ ev.endpointId || '' }}</span></td>
              <td class="mono" style="font-size: 11.5px; max-width: 420px">{{ ev.logText || buildFallbackLogText(ev) }}</td>
            </tr>
            <tr v-if="!sysEvents.length && !sysEventsLoading"><td colspan="5" class="empty-state">{{ tr('该时间段内无观测事件。') }}</td></tr>
          </tbody>
        </table>
      </div>
    </section>

    <!-- Admin Archives Tab -->
    <section v-else class="card">
      <div class="card-header" style="flex-wrap: wrap; gap: 8px">
        <div>
          <h3>{{ tr('归档原件') }}</h3>
          <div class="sub">{{ tr('查询已归档的媒体、文件和音频。下载需要审计权限。') }}</div>
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
          <TimeRangePicker
            v-model="archRange"
            align="left"
            :presets="obsPresets"
            :time-zone="adminSession.timeZone"
            :max-days="31"
          />
          <input v-model="archFilter.requestId" class="input mono" style="width: 170px" placeholder="Request ID" @keydown.enter="loadArchives(false)" />
          <HistoryFilter :model-value="archFilter.teamId" :label="tr('团队')" :placeholder="tr('全部团队')" lazy
            :load-page="teamChoices()" :items="reportTeamItems(archiveRows)" @update:model-value="updateFilter(archFilter, 'teamId', $event)"
            style="width: 198px" @select="rememberTeam" @submit="loadArchives(false)" />
          <HistoryFilter v-model="archFilter.keyId" label="Key ID" :load-page="archiveKeyPage"
            :items="archiveKeys" style="width: 184px" @submit="loadArchives(false)" />
          <button class="btn btn-primary btn-sm" type="button" :disabled="archiveLoading" @click="loadArchives(false)">{{ tr('查询归档') }}</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="data-table">
          <thead><tr><th>{{ tr('归档 ID / 文件名') }}</th><th>{{ tr('Request ID / 团队') }}</th><th>{{ tr('类型 / 大小') }}</th><th>{{ tr('时间') }}</th><th style="text-align: right">{{ tr('下载') }}</th></tr></thead>
          <tbody>
            <tr v-for="a in archiveRows" :key="a.id">
              <td>
                <div class="mono" style="font-weight: 600">{{ a.filename || a.id }}</div>
                <div class="mono" style="font-size: 11px; color: var(--text-muted)">{{ a.id }}</div>
              </td>
              <td>
                <div class="mono">{{ a.requestId || '—' }}</div>
                <div style="font-size: 11.5px; color: var(--text-muted)">{{ teamName(a.teamId) }}</div>
              </td>
              <td>
                <span class="badge mono">{{ a.mediaType || a.contentType || 'binary' }}</span>
                <span class="num" style="margin-left: 6px; font-size: 12px">{{ formatBytes(a.sizeBytes) }}</span>
              </td>
              <td class="num">{{ fmtTime(a.createdAt || a.timestamp) }}</td>
              <td style="text-align: right">
                <button class="btn btn-sm btn-primary" type="button" :disabled="downloadingArchiveId === a.id" @click="downloadArchive(a)">
                  <Download :size="12" />
                  <span>{{ downloadingArchiveId === a.id ? tr('下载中…') : tr('下载原件') }}</span>
                </button>
              </td>
            </tr>
            <tr v-if="!archiveRows.length && !archiveLoading"><td colspan="5" class="empty-state">{{ tr('该筛选条件下无归档原件。') }}</td></tr>
          </tbody>
        </table>
      </div>
      <div v-if="archiveNextCursor" style="padding: 12px 16px; display: flex; justify-content: center; border-top: 1px solid var(--border-subtle)">
        <button class="btn btn-sm" type="button" :disabled="archiveLoading" @click="loadArchives(true)">{{ tr('加载更多归档') }}</button>
      </div>
    </section>

    <!-- Custom Right-Click Context Menu -->
    <div
      v-if="ctxMenu.open"
      class="ctx-menu"
      :style="{ left: ctxMenu.x + 'px', top: ctxMenu.y + 'px' }"
      @click.stop
    >
      <button type="button" class="ctx-item" @click="openViewer(ctxMenu.assembledMode ? null : ctxMenu.targetRow, 'json')">
        <FileJson :size="14" style="color: var(--accent)" />
        <span>{{ tr('查看格式化 JSON（自动剥离 data:）') }}</span>
      </button>
      <button type="button" class="ctx-item" @click="openViewer(ctxMenu.assembledMode ? null : ctxMenu.targetRow, 'markdown')">
        <BookOpen :size="14" style="color: var(--ok)" />
        <span>{{ tr('Markdown 渲染预览') }}</span>
      </button>
      <button type="button" class="ctx-item" @click="openViewer(ctxMenu.assembledMode ? null : ctxMenu.targetRow, 'raw')">
        <Code2 :size="14" style="color: var(--text-secondary)" />
        <span>{{ tr('查看纯文本原文') }}</span>
      </button>
      <div class="ctx-sep" />
      <button type="button" class="ctx-item" @click="copyFromContext(true)">
        <Copy :size="14" style="color: var(--text-secondary)" />
        <span>{{ tr('复制剥离前缀后的 JSON / 文本') }}</span>
      </button>
      <button type="button" class="ctx-item" @click="copyFromContext(false)">
        <Copy :size="14" style="color: var(--text-muted)" />
        <span>{{ tr('复制整行原始日志') }}</span>
      </button>
    </div>

    <!-- Rich Content Viewer Modal (JSON Pretty / Markdown Rendered / Raw Text) -->
    <dialog ref="viewerDialog" class="modal modal-lg" @click.self="viewerDialog?.close()">
      <div v-if="viewerData" class="modal-inner">
        <div class="modal-header">
          <div>
            <h3 style="margin: 0; font-size: 15.5px">{{ viewerData.title }}</h3>
            <div v-if="viewerData.strippedPrefix" style="font-size: 11.5px; color: var(--text-muted); margin-top: 3px">
              {{ tr('已自动剥离前缀：') }}<code class="mono">{{ viewerData.strippedPrefix }}</code>
            </div>
          </div>
          <div style="display: flex; align-items: center; gap: 10px">
            <div class="tabs fp-tabs">
              <button v-if="viewerData.hasJson" type="button" class="tab-btn" :class="{ active: viewerTab === 'json' }" @click="viewerTab = 'json'">{{ tr('JSON 格式化') }}</button>
              <button type="button" class="tab-btn" :class="{ active: viewerTab === 'markdown' }" @click="viewerTab = 'markdown'">{{ tr('Markdown 渲染') }}</button>
              <button type="button" class="tab-btn" :class="{ active: viewerTab === 'raw' }" @click="viewerTab = 'raw'">{{ tr('纯文本原文') }}</button>
            </div>
            <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="viewerDialog?.close()">
              <X :size="16" />
            </button>
          </div>
        </div>

        <div class="modal-body" style="max-height: 66vh; overflow-y: auto">
          <!-- Tab 1: Pretty JSON -->
          <pre v-if="viewerTab === 'json'" class="code-block viewer-pre">{{ viewerData.prettyJson || viewerData.cleanedText }}</pre>

          <!-- Tab 2: Safe Markdown Preview (supports both Messages array & single Markdown text) -->
          <div v-else-if="viewerTab === 'markdown'" class="md-preview">
            <template v-if="viewerData.mdKind === 'messages'">
              <div v-for="(msg, mIdx) in viewerData.mdMessages" :key="mIdx" class="md-msg-card">
                <div class="md-role mono">{{ msg.role }}</div>
                <div class="md-blocks">
                  <template v-for="(blk, bIdx) in msg.blocks" :key="bIdx">
                    <h1 v-if="blk.type === 'h1'">{{ blk.text }}</h1>
                    <h2 v-else-if="blk.type === 'h2'">{{ blk.text }}</h2>
                    <h3 v-else-if="blk.type === 'h3'">{{ blk.text }}</h3>
                    <pre v-else-if="blk.type === 'code'" class="code-block">{{ blk.text }}</pre>
                    <ol v-else-if="blk.type === 'ol'"><li v-for="(it, ii) in blk.items" :key="ii"><template v-for="(seg, si) in parseInline(it)" :key="si"><strong v-if="seg.kind === 'bold'">{{ seg.text }}</strong><code v-else-if="seg.kind === 'code'" class="md-code">{{ seg.text }}</code><span v-else>{{ seg.text }}</span></template></li></ol>
                    <ul v-else-if="blk.type === 'ul'"><li v-for="(it, ii) in blk.items" :key="ii"><template v-for="(seg, si) in parseInline(it)" :key="si"><strong v-if="seg.kind === 'bold'">{{ seg.text }}</strong><code v-else-if="seg.kind === 'code'" class="md-code">{{ seg.text }}</code><span v-else>{{ seg.text }}</span></template></li></ul>
                    <p v-else><template v-for="(seg, si) in parseInline(blk.text)" :key="si"><strong v-if="seg.kind === 'bold'">{{ seg.text }}</strong><code v-else-if="seg.kind === 'code'" class="md-code">{{ seg.text }}</code><span v-else>{{ seg.text }}</span></template></p>
                  </template>
                </div>
              </div>
            </template>
            <div v-else class="md-blocks">
              <template v-for="(blk, bIdx) in viewerData.mdBlocks" :key="bIdx">
                <h1 v-if="blk.type === 'h1'">{{ blk.text }}</h1>
                <h2 v-else-if="blk.type === 'h2'">{{ blk.text }}</h2>
                <h3 v-else-if="blk.type === 'h3'">{{ blk.text }}</h3>
                <pre v-else-if="blk.type === 'code'" class="code-block">{{ blk.text }}</pre>
                <ol v-else-if="blk.type === 'ol'"><li v-for="(it, ii) in blk.items" :key="ii"><template v-for="(seg, si) in parseInline(it)" :key="si"><strong v-if="seg.kind === 'bold'">{{ seg.text }}</strong><code v-else-if="seg.kind === 'code'" class="md-code">{{ seg.text }}</code><span v-else>{{ seg.text }}</span></template></li></ol>
                <ul v-else-if="blk.type === 'ul'"><li v-for="(it, ii) in blk.items" :key="ii"><template v-for="(seg, si) in parseInline(it)" :key="si"><strong v-if="seg.kind === 'bold'">{{ seg.text }}</strong><code v-else-if="seg.kind === 'code'" class="md-code">{{ seg.text }}</code><span v-else>{{ seg.text }}</span></template></li></ul>
                <p v-else><template v-for="(seg, si) in parseInline(blk.text)" :key="si"><strong v-if="seg.kind === 'bold'">{{ seg.text }}</strong><code v-else-if="seg.kind === 'code'" class="md-code">{{ seg.text }}</code><span v-else>{{ seg.text }}</span></template></p>
              </template>
            </div>
          </div>

          <!-- Tab 3: Raw Text -->
          <pre v-else class="code-block viewer-pre">{{ viewerData.rawText }}</pre>
        </div>

        <div class="modal-footer">
          <button class="btn" type="button" @click="copyText(viewerTab === 'raw' ? viewerData.rawText : viewerData.cleanedText, tr('当前视图内容'))">
            <Copy :size="13" /> {{ tr('复制当前内容') }}
          </button>
          <button class="btn btn-primary" type="button" @click="viewerDialog?.close()">{{ tr('关闭') }}</button>
        </div>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.trace-page { display: flex; flex-direction: column; gap: 14px; }

.filter-panel { padding: 14px 16px; display: flex; flex-direction: column; gap: 10px; }
.fp-row { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.fp-field { display: flex; align-items: center; gap: 8px; flex: 1; min-width: 190px; }
.fp-field.fp-fixed { flex: 0 0 auto; min-width: auto; }
.fp-field label { font-size: 12px; font-weight: 550; color: var(--text-secondary); white-space: nowrap; min-width: 54px; text-align: right; flex-shrink: 0; }
.fp-field .input, .fp-field .select { height: 34px; font-size: 12.5px; }
.fp-field .history-filter { flex: 1; }
.fp-field .history-filter :deep(.input) { height: 34px; font-size: 12.5px; }
@media (max-width: 1440px) {
  .fp-row { align-items: flex-end; }
  .fp-field { flex-direction: column; align-items: stretch; gap: 4px; }
  .fp-field label { text-align: left; }
}
.fp-tabs { margin: 0; overflow: visible; flex-shrink: 0; }
.fp-tabs .tab-btn { padding: 0 10px; }
.fp-actions { display: flex; align-items: center; gap: 6px; margin-left: auto; flex-shrink: 0; }
.dirty-hint {
  font-size: 11.5px;
  font-weight: 550;
  color: var(--warn);
  background: var(--warn-soft);
  padding: 3px 8px;
  border-radius: 999px;
  white-space: nowrap;
}

.trace-split { display: grid; grid-template-columns: 286px minmax(0, 1fr); gap: 14px; align-items: stretch; }
.trace-split.collapsed { grid-template-columns: 1fr; }

.req-sidebar {
  display: flex;
  flex-direction: column;
  height: clamp(580px, calc(100vh - 280px), 860px);
  overflow: hidden;
}
.rs-head { display: flex; align-items: center; gap: 6px; padding: 10px; border-bottom: 1px solid var(--border-subtle); background: var(--surface-subtle); flex-shrink: 0; }
.rs-pager { display: inline-flex; align-items: center; gap: 2px; flex-shrink: 0; }
.rs-list { flex: 1; min-height: 0; overflow-y: auto; padding: 8px; display: flex; flex-direction: column; gap: 8px; }

.req-card {
  width: 100%;
  text-align: left;
  padding: 10px 12px;
  border-radius: 9px;
  border: 1px solid var(--border-subtle);
  background: #fff;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 3px;
  transition: border-color 120ms ease, background-color 120ms ease;
}
.req-card:hover { border-color: var(--border-strong); background: var(--surface-subtle); }
.req-card.active { border-color: var(--accent); background: rgba(0, 113, 227, 0.06); box-shadow: inset 3px 0 0 var(--accent); }
.req-card.err:not(.active) { border-left: 3px solid var(--danger); }
.rc-model { font-size: 13px; font-weight: 650; color: var(--accent); overflow-wrap: anywhere; }
.rc-meta, .rc-path, .rc-key { font-size: 11.5px; color: var(--text-muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.rc-status { font-size: 12px; margin-top: 2px; color: var(--text-secondary); }
.st-ok { color: var(--ok); font-weight: 600; }
.st-err { color: var(--danger); font-weight: 600; }
.st-warn { color: var(--warn); font-weight: 600; }

.log-workspace {
  display: flex;
  flex-direction: column;
  height: clamp(580px, calc(100vh - 280px), 860px);
  min-width: 0;
  overflow: auto;
}
.log-workspace > * { flex-shrink: 0; }
@media (max-width: 1080px) {
  .trace-split { grid-template-columns: 1fr; }
  .req-sidebar, .log-workspace { height: auto; max-height: 620px; }
}

.trace-banner { display: flex; align-items: center; gap: 12px; padding: 11px 16px; border-bottom: 1px solid var(--border-subtle); flex-wrap: wrap; }
.banner-ok { background: rgba(52, 199, 89, 0.12); color: #125826; }
.banner-err { background: rgba(255, 59, 48, 0.1); color: #9c1c15; }
.banner-warn { background: rgba(255, 149, 0, 0.12); color: #8c4a00; }
.tb-info { flex: 1 1 330px; min-width: 0; display: flex; flex-wrap: wrap; gap: 6px 14px; font-size: 12px; line-height: 1.5; }
.tb-kv { display: inline-flex; align-items: baseline; gap: 5px; overflow-wrap: anywhere; }
.tb-route { white-space: normal; overflow-wrap: anywhere; }
.tb-route strong { white-space: nowrap; }
.tb-kv strong { opacity: 0.78; font-weight: 600; }

/* Restored Interactive Steps Overview Strip */
.steps-strip {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 10px 16px;
  border-bottom: 1px solid var(--border-subtle);
  background: #fff;
  flex-wrap: wrap;
}
.step-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 5px 9px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--surface-subtle);
  cursor: pointer;
  transition: border-color 120ms ease, background-color 120ms ease, box-shadow 120ms ease;
}
.step-pill:hover { border-color: var(--border-strong); background: #fff; }
.step-pill.active { border-color: var(--accent); box-shadow: 0 0 0 2px rgba(0, 113, 227, 0.14); background: #fff; }
.step-icon { width: 20px; height: 20px; border-radius: 999px; display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
.step-ok .step-icon { background: rgba(52, 199, 89, 0.15); color: var(--ok); }
.step-info .step-icon { background: rgba(0, 113, 227, 0.14); color: var(--accent); }
.step-warn .step-icon { background: rgba(255, 149, 0, 0.16); color: var(--warn); }
.step-danger .step-icon { background: rgba(255, 59, 48, 0.15); color: var(--danger); }
.step-text { display: flex; flex-direction: column; align-items: flex-start; line-height: 1.25; }
.step-text strong { font-size: 12px; color: var(--text); font-weight: 600; }
.step-text span { font-size: 11px; color: var(--text-muted); }
.step-arrow { color: var(--text-muted); font-size: 11px; opacity: 0.6; }

.log-toolbar { display: flex; align-items: center; gap: 10px; padding: 9px 16px; border-bottom: 1px solid var(--border-subtle); background: var(--surface-subtle); flex-wrap: wrap; }
.hint-tip { font-size: 12px; color: var(--text-muted); }

.assembled-box { margin: 12px 16px 4px; border: 1px solid rgba(0, 113, 227, 0.25); border-radius: 10px; background: #f6f9ff; overflow: hidden; }
.ab-head { display: flex; justify-content: space-between; align-items: center; padding: 7px 12px; font-size: 12px; color: var(--text-secondary); border-bottom: 1px solid rgba(0, 113, 227, 0.12); flex-wrap: wrap; gap: 8px; }
.ab-text { margin: 0; padding: 10px 12px; font-size: 13px; line-height: 1.65; white-space: pre-wrap; word-break: break-word; color: var(--text); font-family: inherit; }

.log-table-wrap { width: 100%; flex: 1; min-height: 220px; overflow: auto; }
.log-table { table-layout: fixed; }
.log-table td { vertical-align: top; padding: 11px 14px; }

.row-sse td { background: rgba(0, 113, 227, 0.018); }
.row-err td { background: rgba(255, 59, 48, 0.045); }
.row-detach td { background: rgba(255, 149, 0, 0.06); }
.row-highlight td { background: rgba(0, 113, 227, 0.09) !important; }

.col-time { font-size: 12px; color: var(--text-secondary); white-space: normal; }
.time-delta { font-size: 11px; color: var(--text-muted); margin-top: 3px; }

.col-content { min-width: 0; cursor: context-menu; }
.sse-delta-pill { display: inline-flex; align-items: baseline; gap: 6px; margin-bottom: 5px; padding: 3px 8px; border-radius: 6px; background: rgba(0, 113, 227, 0.09); color: var(--text); font-size: 12px; line-height: 1.45; max-width: 100%; word-break: break-word; }
.sse-tag { font-size: 10.5px; font-weight: 700; color: var(--accent); flex-shrink: 0; }

.log-body-row { display: flex; align-items: flex-start; gap: 8px; }
.log-body-row.expanded { flex-direction: column; gap: 6px; }
.log-clamped { flex: 1; min-width: 0; font-size: 12px; line-height: 1.55; color: var(--text); word-break: normal; overflow-wrap: break-word; display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
.log-expanded { width: 100%; box-sizing: border-box; flex: 1; min-width: 0; margin: 0; padding: 10px 12px; border-radius: 8px; background: #f6f7f9; border: 1px solid var(--border-subtle); font-size: 11.5px; line-height: 1.55; color: var(--text); white-space: pre-wrap; word-break: break-word; overflow-x: auto; }
.log-row-actions { display: inline-flex; align-items: center; gap: 4px; flex-shrink: 0; }
.link-btn { display: inline-flex; align-items: center; gap: 2px; border: 0; background: transparent; color: var(--accent); font-size: 12px; font-weight: 600; cursor: pointer; padding: 2px 4px; white-space: nowrap; }
.link-btn:hover { text-decoration: underline; }
.copy-mini { border: 0; background: transparent; color: var(--text-muted); cursor: pointer; padding: 3px; border-radius: 5px; }
.copy-mini:hover { color: var(--text); background: rgba(0, 0, 0, 0.05); }

.col-stage { vertical-align: top; overflow-wrap: anywhere; }
.stage-name { font-size: 12.5px; font-weight: 600; color: var(--text); margin-bottom: 5px; }
.stage-tags { display: flex; gap: 4px; flex-wrap: wrap; }
.stage-tags .badge { max-width: 100%; white-space: normal; overflow-wrap: anywhere; }

/* Custom Context Menu */
.ctx-menu {
  position: fixed;
  z-index: 999;
  width: 248px;
  padding: 5px;
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.97);
  backdrop-filter: blur(16px);
  border: 1px solid var(--border);
  box-shadow: 0 12px 32px rgba(0, 0, 0, 0.14);
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.ctx-item {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 7px 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text);
  font-size: 12.5px;
  cursor: pointer;
  text-align: left;
}
.ctx-item:hover { background: rgba(0, 113, 227, 0.09); color: var(--accent); }
.ctx-sep { height: 1px; background: var(--border-subtle); margin: 3px 6px; }

/* Rich Content Viewer Modal */
.viewer-pre { white-space: pre-wrap; word-break: break-word; }
.md-preview { display: flex; flex-direction: column; gap: 12px; font-size: 13.5px; line-height: 1.65; color: var(--text); }
.md-msg-card { padding: 12px 14px; border-radius: 10px; background: var(--surface-subtle); border: 1px solid var(--border-subtle); }
.md-role { font-size: 11px; font-weight: 700; text-transform: uppercase; color: var(--accent); margin-bottom: 6px; }
.md-blocks h1 { font-size: 18px; margin: 4px 0 8px; }
.md-blocks h2 { font-size: 16px; margin: 4px 0 6px; }
.md-blocks h3 { font-size: 14.5px; margin: 4px 0 6px; }
.md-blocks p { margin: 0 0 8px; }
.md-blocks p:last-child { margin-bottom: 0; }
.md-blocks ul, .md-blocks ol { margin: 4px 0 8px; padding-left: 20px; }
.md-blocks li { margin-bottom: 4px; }
.md-code { font-family: var(--font-mono); font-size: 12px; padding: 1px 5px; border-radius: 4px; background: rgba(0, 0, 0, 0.06); }
</style>
