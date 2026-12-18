<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { Copy, Download, Eye, FileArchive, FileText, RefreshCw, Search, ShieldAlert, X } from 'lucide-vue-next'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import ContextTip from '../components/ContextTip.vue'
import { formatTime, portalApi, session } from '../api/client.js'
import { contextRange } from '../utils/routeContext.js'
import { copySupportReport } from '../utils/supportReport.js'
import {
  assembleInferenceAttempts,
  formatArchiveKind,
  formatBytes,
  formatCount,
  formatDurationMs,
  requestOperation,
  resolveTimeRange,
} from '../utils/format.js'

const props = defineProps({
  team: { type: Object, required: true },
  initialFilter: { type: Object, default: () => ({}) },
})
const emit = defineEmits(['toast', 'navigate'])

const tab = ref('logs') // 'logs' | 'archives'
const tz = computed(() => session.timeZone || 'Asia/Shanghai')
const timeRange = ref(contextRange(props.initialFilter, '7d', tz.value))
const inferencePresets = ['1h', '6h', '24h', '7d', '30d', 'today', 'yesterday']
const filters = reactive({
  directRequestId: props.initialFilter.requestId || '',
  archiveRequestId: '',
  archiveKeyId: '',
})

const visibilityBusy = ref(false)
const logsLoading = ref(false)
const logsError = ref('')
const logsNotice = ref('')
const logsPage = ref(1)
const logsPageSize = 20
const logsTotal = ref(0)
const logsItems = ref([])

const detailDialog = ref(null)
const detailLoading = ref(false)
const detailBusyMore = ref(false)
const detailError = ref('')
const detailRawMode = ref(false)
const detailState = reactive({
  requestId: '',
  operation: null,
  events: [],
  nextCursor: null,
  capture: null,
  code: null,
  detail: null,
})

const archivesLoading = ref(false)
const archivesError = ref('')
const archivesItems = ref([])
const archivesNextCursor = ref(null)
const downloadingId = ref('')
const teamKeys = ref([])

const visibilityOn = computed(() => !!session.user?.showInferenceLogs)
const windowSpec = computed(() => resolveTimeRange(timeRange.value, { timeZone: tz.value }))
const windowValid = computed(() => windowSpec.value.durationMs > 0 && windowSpec.value.days <= 31.001)
const totalLogPages = computed(() => Math.max(1, Math.ceil(logsTotal.value / logsPageSize)))
const assembledAttempts = computed(() => assembleInferenceAttempts(detailState.events))

function onRangeChange() {
  logsPage.value = 1
  if (tab.value === 'logs') loadLogs()
  else loadArchives(true)
}

async function toggleVisibility(next) {
  visibilityBusy.value = true
  try {
    await portalApi.setInferenceVisibility(next)
    emit('toast', next ? '已开启个人推理记录与原件查看' : '已关闭个人推理记录展示')
    if (next && tab.value === 'logs') {
      await loadLogs()
      if (props.initialFilter.requestId) openDetail(props.initialFilter.requestId)
    }
    if (!next) {
      logsItems.value = []
      logsTotal.value = 0
    }
  } catch (e) {
    emit('toast', e.message || '更新可见性失败', 'err')
  } finally {
    visibilityBusy.value = false
  }
}

async function loadLogs() {
  const teamId = props.team?.id
  if (!teamId) return
  if (!visibilityOn.value) {
    logsItems.value = []
    logsTotal.value = 0
    logsError.value = ''
    return
  }
  if (!windowValid.value) {
    logsError.value = '查询时间跨度需在 1 到 31 个自然日内'
    return
  }
  logsLoading.value = true
  logsError.value = ''
  logsNotice.value = ''
  try {
    const res = await portalApi.listInferenceLogs(teamId, {
      page: logsPage.value,
      size: logsPageSize,
      from: windowSpec.value.from,
      to: windowSpec.value.to,
    })
    if (teamId !== props.team.id || !visibilityOn.value) return
    logsItems.value = res?.items || []
    logsTotal.value = Number(res?.total || 0)
    if (res?.code === 'INFERENCE_ERRORS_ONLY') {
      logsNotice.value = res.detail || '当前平台采集策略为「仅错误请求」，正常 200 请求不会落盘内容。'
    } else if (res?.code === 'INFERENCE_CAPTURE_DISABLED') {
      logsNotice.value = res.detail || '当前平台已关闭推理正文采集。'
    }
  } catch (e) {
    if (teamId !== props.team.id) return
    logsItems.value = []
    logsTotal.value = 0
    logsError.value = e.message || '加载推理日志失败'
  } finally {
    if (teamId === props.team.id) logsLoading.value = false
  }
}

async function openDetail(requestId) {
  const rid = String(requestId || '').trim()
  if (!rid || !props.team?.id || !visibilityOn.value) return
  detailState.requestId = rid
  detailState.operation = null
  detailState.events = []
  detailState.nextCursor = null
  detailState.capture = null
  detailState.code = null
  detailState.detail = null
  detailRawMode.value = false
  detailError.value = ''
  if (detailDialog.value && !detailDialog.value.open) {
    detailDialog.value.showModal()
  }
  detailLoading.value = true
  try {
    const res = await portalApi.getInferenceLog(props.team.id, rid, { after: '0' })
    if (rid !== detailState.requestId) return
    const summary = logsItems.value.find(row => row.requestId === rid)
    detailState.operation = {
      api: res?.api || summary?.api, publicModel: res?.publicModel || summary?.publicModel,
      httpMethod: res?.httpMethod || summary?.httpMethod, requestPath: res?.requestPath || summary?.requestPath,
    }
    detailState.events = res?.events || []
    detailState.nextCursor = res?.nextCursor ?? null
    detailState.capture = res?.capture || null
    detailState.code = res?.code || null
    detailState.detail = res?.detail || null
  } catch (e) {
    if (rid === detailState.requestId) detailError.value = e.message || '读取推理事件详情失败'
  } finally {
    if (rid === detailState.requestId) detailLoading.value = false
  }
}

async function loadMoreEvents() {
  if (!detailState.nextCursor || detailBusyMore.value) return
  const rid = detailState.requestId
  detailBusyMore.value = true
  try {
    const res = await portalApi.getInferenceLog(props.team.id, rid, { after: detailState.nextCursor })
    if (rid !== detailState.requestId) return
    detailState.events = [...detailState.events, ...(res?.events || [])]
    detailState.nextCursor = res?.nextCursor ?? null
  } catch (e) {
    if (rid === detailState.requestId) detailError.value = e.message || '继续拉取事件失败'
  } finally {
    detailBusyMore.value = false
  }
}

async function loadArchives(reset = true) {
  if (!props.team?.id) return
  const hasReqId = !!filters.archiveRequestId.trim()
  if (!hasReqId && !windowValid.value) {
    archivesError.value = '未指定 Request ID 时，查询时间跨度需在 1 到 31 个自然日内'
    return
  }
  archivesLoading.value = true
  archivesError.value = ''
  try {
    const after = reset ? '0' : (archivesNextCursor.value || '0')
    const res = await portalApi.listArchives(props.team.id, {
      requestId: filters.archiveRequestId.trim(),
      keyId: filters.archiveKeyId,
      from: hasReqId ? undefined : windowSpec.value.from,
      to: hasReqId ? undefined : windowSpec.value.to,
      after,
      limit: 50,
    })
    const list = res?.items || []
    archivesItems.value = reset ? list : [...archivesItems.value, ...list]
    archivesNextCursor.value = res?.nextCursor ?? null
  } catch (e) {
    if (reset) archivesItems.value = []
    archivesError.value = e.message || '加载原件归档失败'
  } finally {
    archivesLoading.value = false
  }
}

async function downloadItem(item) {
  if (!props.team?.id || downloadingId.value) return
  downloadingId.value = item.id
  try {
    const { blob, filename } = await portalApi.downloadArchive(props.team.id, item.id)
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = filename || item.filename || `${item.id}.bin`
    document.body.appendChild(link)
    link.click()
    link.remove()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
    emit('toast', `已开始下载 ${link.download}`)
  } catch (e) {
    emit('toast', e.message || '下载归档失败', 'err')
  } finally {
    downloadingId.value = ''
  }
}

function jumpToArchives(requestId) {
  detailDialog.value?.close()
  filters.archiveRequestId = requestId
  tab.value = 'archives'
  loadArchives(true)
}

function statusBadgeClass(code) {
  if (code == null || code < 0) return 'badge'
  if (code >= 200 && code < 300) return 'badge-ok'
  if (code >= 500) return 'badge-danger'
  return 'badge-warn'
}

function partTypeLabel(type) {
  if (type === 'reasoning') return '思考链 (Reasoning)'
  if (type === 'tool_call') return '工具调用 (Tool Call)'
  if (type === 'text') return '回复正文'
  return type
}

async function loadTeamKeys() {
  if (!props.team?.id) return
  teamKeys.value = await portalApi.listKeys({ teamId: props.team.id }).catch(() => [])
}

watch(() => [props.team?.id, session.mode], async () => {
  logsPage.value = 1
  logsItems.value = []
  logsLoading.value = false
  logsTotal.value = 0
  detailDialog.value?.close()
  detailState.requestId = ''
  detailState.events = []
  await loadTeamKeys()
  if (tab.value === 'logs') await loadLogs()
  else await loadArchives(true)
}, { immediate: true })

watch(tab, (next) => {
  if (next === 'logs') loadLogs()
  else loadArchives(true)
})

function openRelated(page) {
  const model = detailState.operation?.publicModel ||
    (props.initialFilter.requestId === detailState.requestId ? props.initialFilter.model : '')
  emit('navigate', page, { requestId: detailState.requestId, model, from: windowSpec.value.from, to: windowSpec.value.to })
}

function copyDetailReport() {
  const summary = logsItems.value.find(row => row.requestId === detailState.requestId)
  const interrupted = assembledAttempts.value.some(attempt => attempt.interrupted || attempt.downstreamDetached)
  return copySupportReport(emit, props.team, {
    requestId: detailState.requestId,
    timestamp: summary?.timestamp,
    publicModel: detailState.operation?.publicModel || summary?.publicModel,
    httpStatus: summary?.httpStatus,
    code: detailError.value ? 'detail_unavailable' : interrupted ? 'interrupted' : null,
  })
}

onMounted(() => {
  if (props.initialFilter.requestId) openDetail(props.initialFilter.requestId)
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>推理记录与原件归档</h1>
        <p>查看本人名下 Key 在当前团队产生的推理调用事件、SSE 组装回答及媒体/文件归档原件（时区：{{ tz }}）。</p>
      </div>
      <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
        <div class="vis-switch">
          <span style="font-size: 12.5px; color: var(--text-secondary)">显示个人推理记录</span>
          <ContextTip
            title="个人推理记录开关说明"
            summary="控制您本人是否可在门户查询推理正文与下载原件归档；关闭仅隐藏门户展示，不影响模型正常调用、账务计费及平台合规审计。"
          />
          <input
            type="checkbox"
            class="switch"
            aria-label="显示个人推理记录"
            :checked="visibilityOn"
            :disabled="visibilityBusy"
            @change="toggleVisibility($event.target.checked)"
          />
        </div>
        <div class="tabs" style="margin: 0" role="tablist">
          <button type="button" class="tab-btn" role="tab" :aria-selected="tab === 'logs'" :class="{ active: tab === 'logs' }" @click="tab = 'logs'">
            推理日志
          </button>
          <button type="button" class="tab-btn" role="tab" :aria-selected="tab === 'archives'" :class="{ active: tab === 'archives' }" @click="tab = 'archives'">
            原件归档
          </button>
        </div>
      </div>
    </div>

    <div v-if="!visibilityOn" class="alert alert-warn" style="margin-bottom: 16px; display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap">
      <div style="display: flex; align-items: center; gap: 8px">
        <ShieldAlert :size="16" />
        <span>个人推理记录当前处于关闭状态。关闭期间无法查询推理明细或下载原件归档（运营审计不受影响）。</span>
      </div>
      <button type="button" class="btn btn-sm btn-primary" :disabled="visibilityBusy" @click="toggleVisibility(true)">
        {{ visibilityBusy ? '开启中…' : '立即开启查看' }}
      </button>
    </div>

    <!-- Shared Time Range & Filter Toolbar -->
    <div class="card card-pad" style="margin-bottom: 16px">
      <div class="filter-bar">
        <TimeRangePicker
          v-model="timeRange"
          align="left"
          :presets="inferencePresets"
          :time-zone="tz"
          :max-days="31"
        />

        <template v-if="tab === 'logs'">
          <form class="direct-lookup" @submit.prevent="openDetail(filters.directRequestId)">
            <input v-model="filters.directRequestId" class="input mono" placeholder="按 Request ID 直查详情…" style="width: 220px" />
            <button type="submit" class="btn" :disabled="!filters.directRequestId.trim() || !visibilityOn">
              <Search :size="14" /> 直查
            </button>
          </form>
          <button type="button" class="btn btn-primary" :disabled="logsLoading || !visibilityOn || !windowValid" @click="logsPage = 1; loadLogs()">
            <RefreshCw :size="14" /> 查询
          </button>
        </template>

        <template v-else>
          <input v-model="filters.archiveRequestId" class="input mono" placeholder="按 Request ID 过滤（可选）" style="width: 230px" />
          <select v-model="filters.archiveKeyId" class="select" style="width: 180px">
            <option value="">全部 API Key</option>
            <option v-for="k in teamKeys" :key="k.id" :value="k.id">{{ k.name }}</option>
          </select>
          <button type="button" class="btn btn-primary" :disabled="archivesLoading" @click="loadArchives(true)">
            <RefreshCw :size="14" /> 查询
          </button>
        </template>
      </div>
    </div>

    <!-- Tab 1: Inference Logs -->
    <div v-if="tab === 'logs'" class="card">
      <div class="card-header">
        <div>
          <h3>推理调用列表</h3>
          <div class="sub">仅展示当前登录用户在「{{ team.name }}」下的调用记录</div>
        </div>
        <span class="badge num">共 {{ logsTotal }} 条</span>
      </div>

      <div v-if="logsNotice" class="alert alert-info" style="margin: 12px 16px 0">{{ logsNotice }}</div>
      <div v-if="logsError" class="alert alert-danger" style="margin: 12px 16px 0">{{ logsError }}</div>

      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>时间</th>
              <th>Request ID</th>
              <th>协议 API</th>
              <th>公开模型 / 请求操作</th>
              <th>状态码</th>
              <th>耗时</th>
              <th>用量 Tokens</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in logsItems" :key="row.requestId">
              <td class="num" style="white-space: nowrap">{{ formatTime(row.timestamp) }}</td>
              <td class="mono" style="font-size: 12px">{{ row.requestId }}</td>
              <td class="mono" style="font-size: 12px">{{ row.api || '接口未记录' }}</td>
              <td class="mono" style="overflow-wrap: anywhere">{{ requestOperation(row).title }}</td>
              <td>
                <span class="badge num" :class="statusBadgeClass(row.httpStatus)">
                  {{ row.httpStatus == null || row.httpStatus < 0 ? '未知' : row.httpStatus }}
                </span>
              </td>
              <td class="num">{{ formatDurationMs(row.durationMs) }}</td>
              <td class="num">
                <span :style="{ color: row.usageTokens < 0 ? 'var(--text-muted)' : '' }">
                  {{ formatCount(row.usageTokens, '未知') }}
                </span>
              </td>
              <td>
                <div style="display: flex; gap: 6px; flex-wrap: wrap">
                  <button type="button" class="btn btn-sm" @click="openDetail(row.requestId)">
                    <Eye :size="13" /> 查看详情
                  </button>
                  <button v-if="row.httpStatus == null || row.httpStatus < 0 || row.httpStatus >= 400"
                    type="button" class="btn btn-sm" title="只复制排障字段，不含对话和密钥"
                    @click="copySupportReport(emit, team, row)">
                    <Copy :size="13" /> 复制报障信息
                  </button>
                </div>
              </td>
            </tr>
            <tr v-if="!logsLoading && !logsItems.length">
              <td colspan="8" class="empty-state">
                <FileText :size="20" style="opacity: 0.4; margin-bottom: 6px" />
                <div>{{ visibilityOn ? '所选时间窗口内暂无推理日志记录' : '已关闭个人推理记录展示' }}</div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="logsTotal > logsPageSize" class="pager">
        <span class="sub">第 {{ logsPage }} / {{ totalLogPages }} 页</span>
        <div style="display: flex; gap: 6px">
          <button type="button" class="btn btn-sm" :disabled="logsPage <= 1 || logsLoading" @click="logsPage--; loadLogs()">上一页</button>
          <button type="button" class="btn btn-sm" :disabled="logsPage >= totalLogPages || logsLoading" @click="logsPage++; loadLogs()">下一页</button>
        </div>
      </div>
    </div>

    <!-- Tab 2: Archives -->
    <div v-else class="card">
      <div class="card-header">
        <div>
          <h3>媒体与文件原件归档</h3>
          <div class="sub">归档仅保留流经网关的原始字节（图片、音频、Batch JSONL、附件等）；下载需保持个人推理记录开启。</div>
        </div>
        <span class="badge num">已加载 {{ archivesItems.length }} 条</span>
      </div>

      <div v-if="archivesError" class="alert alert-danger" style="margin: 12px 16px 0">{{ archivesError }}</div>

      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>归档时间</th>
              <th>Request ID</th>
              <th>类型</th>
              <th>媒体类型</th>
              <th>大小</th>
              <th>文件名 / SHA-256</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in archivesItems" :key="item.id">
              <td class="num" style="white-space: nowrap">{{ formatTime(item.createdAt) }}</td>
              <td class="mono" style="font-size: 12px">{{ item.requestId || '—' }}</td>
              <td><span class="badge" :title="item.kind || ''">{{ formatArchiveKind(item.kind) }}</span></td>
              <td class="mono" style="font-size: 12px">{{ item.mediaType || 'application/octet-stream' }}</td>
              <td class="num">{{ formatBytes(item.byteSize) }}</td>
              <td>
                <div class="mono" style="font-size: 12px">{{ item.filename || item.id }}</div>
                <div v-if="item.sha256" class="mono" style="font-size: 11px; color: var(--text-muted)">{{ item.sha256.slice(0, 16) }}…</div>
              </td>
              <td>
                <button
                  type="button"
                  class="btn btn-sm"
                  :disabled="!visibilityOn || downloadingId === item.id"
                  @click="downloadItem(item)"
                >
                  <Download :size="13" /> {{ downloadingId === item.id ? '下载中…' : '下载原件' }}
                </button>
              </td>
            </tr>
            <tr v-if="!archivesLoading && !archivesItems.length">
              <td colspan="7" class="empty-state">
                <FileArchive :size="20" style="opacity: 0.4; margin-bottom: 6px" />
                <div>当前筛选条件下暂无归档原件</div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="archivesNextCursor" class="pager">
        <span class="sub">还有更多归档记录</span>
        <button type="button" class="btn btn-sm" :disabled="archivesLoading" @click="loadArchives(false)">加载更多</button>
      </div>
    </div>

    <!-- Inference Detail Modal -->
    <dialog ref="detailDialog" class="modal modal-lg" @click.self="detailDialog?.close()">
      <div class="modal-inner">
        <div class="modal-header">
          <div>
            <h3>推理详情 · <span class="mono">{{ detailState.requestId }}</span></h3>
            <div v-if="detailState.operation" style="margin-top: 6px; overflow-wrap: anywhere">
              <strong>API / 路径</strong> <span class="mono">{{ requestOperation(detailState.operation).detail }}</span>
            </div>
            <div v-if="detailState.capture" class="sub" style="margin-top: 2px">
              采集级别：<span class="mono">{{ detailState.capture }}</span> · 已加载 {{ detailState.events.length }} 条事件
            </div>
          </div>
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <button v-if="!detailLoading" type="button" class="btn btn-sm" @click="copyDetailReport">
              <Copy :size="13" /> 复制报障信息
            </button>
            <button type="button" class="btn btn-sm" @click="jumpToArchives(detailState.requestId)">
              <FileArchive :size="13" /> 关联归档
            </button>
            <button type="button" class="btn btn-sm" @click="detailRawMode = !detailRawMode">
              {{ detailRawMode ? '结构化视图' : '原始事件 JSON' }}
            </button>
            <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="detailDialog?.close()">
              <X :size="16" />
            </button>
          </div>
        </div>

        <div class="modal-body" style="max-height: 70vh; overflow-y: auto">
          <div v-if="detailLoading" class="empty-state">正在加载推理事件流…</div>
          <div v-else-if="detailError" class="alert alert-danger">{{ detailError }}</div>
          <template v-else>
            <div class="filter-bar" style="margin-bottom: 12px">
              <button type="button" class="btn btn-sm" @click="openRelated('billing')">查看本次账单</button>
              <button type="button" class="btn btn-sm" @click="openRelated('monitoring')">查看同期流量</button>
            </div>
            <div v-if="detailState.code === 'INFERENCE_ERRORS_ONLY'" class="alert alert-info">
              {{ detailState.detail || '当前仅采集错误请求内容，本条正常请求未留存对话正文。' }}
            </div>
            <div v-else-if="detailState.code === 'INFERENCE_CAPTURE_DISABLED'" class="alert alert-warn">
              {{ detailState.detail || '平台当前已关闭推理正文采集，仅保留元数据。' }}
            </div>
            <div v-else-if="detailState.detail && !detailState.events.length" class="alert alert-info">
              {{ detailState.detail }}
            </div>

            <template v-if="!detailRawMode">
              <div v-if="!assembledAttempts.length" class="empty-state">暂无可展示的推理事件</div>
              <div v-for="att in assembledAttempts" :key="att.attemptId" class="attempt-card">
                <div class="attempt-head">
                  <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                    <span class="badge badge-info mono">Attempt {{ att.attemptId }}</span>
                    <span class="badge">{{ att.mode }}</span>
                    <span v-if="att.ttftMs != null" class="badge num">TTFT {{ formatDurationMs(att.ttftMs) }}</span>
                    <span v-if="att.interrupted" class="badge badge-danger">流式中断</span>
                    <span v-if="att.downstreamDetached" class="badge badge-warn">客户端提前断开</span>
                    <span v-if="att.projectionIncomplete" class="badge badge-warn">内容截断</span>
                    <span v-if="att.invalidEvents" class="badge badge-warn">异常帧 {{ att.invalidEvents }}</span>
                  </div>
                  <div v-if="Object.keys(att.finishReasons || {}).length" class="mono" style="font-size: 11.5px; color: var(--text-muted)">
                    finish: {{ Object.entries(att.finishReasons).map(([k, v]) => `#${k}=${v}`).join(', ') }}
                  </div>
                </div>

                <div v-if="att.reason || att.lastIssue" class="alert alert-warn" style="margin: 8px 0">
                  <strong v-if="att.reason">{{ att.reason }}：</strong>{{ att.lastIssue || '上游未正常结束流' }}
                </div>

                <div v-if="att.mode === 'sse_answer'" class="cand-list">
                  <div v-for="cand in att.candidates" :key="cand.index" class="cand-box">
                    <div v-if="att.candidates.length > 1" class="cand-title">候选输出 #{{ cand.index }}</div>
                    <div v-for="(part, idx) in cand.parts" :key="idx" class="part-block" :class="`part-${part.type}`">
                      <div class="part-label">
                        <span>{{ partTypeLabel(part.type) }}</span>
                        <span v-if="part.at" class="mono" style="font-size: 11px; color: var(--text-muted)">{{ part.at }}</span>
                      </div>
                      <pre class="part-content">{{ part.value }}</pre>
                    </div>
                  </div>
                </div>

                <div v-else-if="att.mode === 'sse_chunk'" class="part-block part-text">
                  <div class="part-label">SSE 文本增量汇总（{{ att.chunkCount }} 帧）</div>
                  <pre class="part-content">{{ att.chunkText }}</pre>
                </div>

                <div v-else class="part-block">
                  <div class="part-label">事件摘要（{{ att.events.length }} 条）</div>
                  <pre class="part-content">{{ JSON.stringify(att.events.map(e => ({ event: e.event, payload: e.payload })), null, 2) }}</pre>
                </div>

                <div v-if="att.unfinishedEvent || att.unfinishedBytes != null" class="sub" style="margin-top: 8px">
                  未完成尾部缓冲：{{ att.unfinishedEvent || '无名称' }}（{{ formatBytes(att.unfinishedBytes) }}）
                </div>
                <div v-if="att.usage" class="usage-strip num" style="display: flex; flex-wrap: wrap; gap: 10px; align-items: center">
                  <strong style="color: var(--text)">用量：</strong>
                  <span v-if="att.usage.promptTokens != null">输入 <strong>{{ formatCount(att.usage.promptTokens, '未知') }}</strong></span>
                  <span v-if="att.usage.cacheHitTokens != null || att.usage.cachedTokens != null">缓存命中 <strong>{{ formatCount(att.usage.cacheHitTokens ?? att.usage.cachedTokens, '未知') }}</strong></span>
                  <span v-if="att.usage.completionTokens != null || att.usage.outputTokens != null">输出 <strong>{{ formatCount(att.usage.completionTokens ?? att.usage.outputTokens, '未知') }}</strong></span>
                  <span v-if="att.usage.totalTokens != null">合计 <strong>{{ formatCount(att.usage.totalTokens, '未知') }}</strong></span>
                  <span v-if="att.usage.promptTokens == null && att.usage.totalTokens == null" class="mono">{{ JSON.stringify(att.usage) }}</span>
                </div>
              </div>
            </template>

            <pre v-else class="raw-json">{{ JSON.stringify(detailState.events, null, 2) }}</pre>

            <div v-if="detailState.nextCursor" style="display: flex; justify-content: center; margin-top: 12px">
              <button type="button" class="btn btn-sm" :disabled="detailBusyMore" @click="loadMoreEvents">
                {{ detailBusyMore ? '加载中…' : '加载更多事件（nextCursor）' }}
              </button>
            </div>
          </template>
        </div>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.vis-switch { display: inline-flex; align-items: center; gap: 8px; padding: 4px 10px; border-radius: 9px; background: var(--surface); border: 1px solid var(--border); }
.field-inline { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; color: var(--text-secondary); }
.direct-lookup { display: inline-flex; align-items: center; gap: 6px; margin-left: auto; }
.pager { display: flex; justify-content: space-between; align-items: center; padding: 12px 16px; border-top: 1px solid var(--border-subtle); }
.modal-lg { width: min(860px, 94vw); }
.attempt-card { border: 1px solid var(--border-subtle); border-radius: 12px; padding: 12px 14px; background: var(--surface-subtle); margin-bottom: 12px; }
.attempt-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 8px; }
.cand-list { display: flex; flex-direction: column; gap: 10px; }
.cand-title { font-size: 12px; font-weight: 600; color: var(--text-muted); margin-bottom: 4px; }
.part-block { background: var(--surface); border: 1px solid var(--border-subtle); border-radius: 9px; padding: 9px 11px; margin-bottom: 6px; }
.part-reasoning { background: rgba(118, 118, 128, 0.05); border-style: dashed; }
.part-tool_call { background: rgba(0, 113, 227, 0.04); border-color: rgba(0, 113, 227, 0.18); }
.part-label { display: flex; justify-content: space-between; align-items: center; font-size: 11.5px; font-weight: 600; color: var(--text-secondary); margin-bottom: 5px; }
.part-content { margin: 0; white-space: pre-wrap; word-break: break-word; font-size: 12.5px; line-height: 1.55; font-family: inherit; }
.part-tool_call .part-content { font-family: var(--font-mono); font-size: 12px; }
.usage-strip { margin-top: 8px; padding: 6px 9px; border-radius: 7px; background: rgba(0, 0, 0, 0.03); font-size: 11.5px; color: var(--text-secondary); overflow-x: auto; }
.raw-json { margin: 0; padding: 12px; border-radius: 10px; background: var(--code-bg, #1c1c1e); color: #f5f5f7; font-size: 12px; line-height: 1.5; overflow: auto; }
</style>
