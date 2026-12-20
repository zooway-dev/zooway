<script setup>
import LanguageSwitch from '../components/LanguageSwitch.vue'
import { tr, useMessage } from '../i18n/index.js'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { Copy, Download, Eye, FileArchive, FileText, RefreshCw, Search, ShieldAlert, X } from 'lucide-vue-next'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import ContextTip from '../components/ContextTip.vue'
import SearchPicker from '../components/SearchPicker.vue'
import { formatTime, portalApi, session } from '../api/client.js'
import { contextRange } from '../utils/routeContext.js'
import { copySupportReport, isUuid, requestAdvice } from '../utils/supportReport.js'
import { keyOption, personalKey } from '../utils/modelKey.js'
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
const logsError = useMessage()
const logsNotice = useMessage()
const logsPage = ref(1)
const logsPageSize = 20
const logsTotal = ref(0)
const logsItems = ref([])

const detailDialog = ref(null)
const detailLoading = ref(false)
const detailBusyMore = ref(false)
const detailError = useMessage()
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
const archivesError = useMessage()
const archivesItems = ref([])
const archivesQueried = ref(false)
const archivesNextCursor = ref(null)
const downloadingId = ref('')
const teamKeys = ref([])
const keyLoadError = ref(false)
const archiveKeyOptions = computed(() => [
  { id: '', label: tr('全部 API Key') },
  ...teamKeys.value.map(keyOption),
])
const archiveKeyId = computed(() => filters.archiveKeyId.trim().toLowerCase())
const invalidKeyId = computed(() => !!archiveKeyId.value && !isUuid(archiveKeyId.value))
let keyRevision = 0
let archiveRevision = 0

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
    emit('toast', next ? tr('已开启个人推理记录与原件查看') : tr('已关闭个人推理记录展示'))
    if (next && tab.value === 'logs') {
      await loadLogs()
      if (props.initialFilter.requestId) openDetail(props.initialFilter.requestId)
    }
    if (!next) {
      logsItems.value = []
      logsTotal.value = 0
    }
  } catch (e) {
    emit('toast', e.message || tr('更新可见性失败'), 'err')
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
    logsError.value = () => tr('查询时间跨度需在 1 到 31 个自然日内')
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
      logsNotice.value = res.detail || (() => tr('当前平台采集策略为「仅错误请求」，正常 200 请求不会落盘内容。'))
    } else if (res?.code === 'INFERENCE_CAPTURE_DISABLED') {
      logsNotice.value = res.detail || (() => tr('当前平台已关闭推理正文采集。'))
    }
  } catch (e) {
    if (teamId !== props.team.id) return
    logsItems.value = []
    logsTotal.value = 0
    logsError.value = e.message || (() => tr('加载推理日志失败'))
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
    if (rid === detailState.requestId) detailError.value = e.message || (() => tr('读取推理事件详情失败'))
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
    if (rid === detailState.requestId) detailError.value = e.message || (() => tr('继续拉取事件失败'))
  } finally {
    detailBusyMore.value = false
  }
}

async function loadArchives(reset = true) {
  if (!props.team?.id || invalidKeyId.value) return
  const hasReqId = !!filters.archiveRequestId.trim()
  if (!hasReqId && !windowValid.value) {
    archivesError.value = () => tr('未指定 Request ID 时，查询时间跨度需在 1 到 31 个自然日内')
    return
  }
  archivesLoading.value = true
  archivesError.value = ''
  const revision = ++archiveRevision
  try {
    const after = reset ? '0' : (archivesNextCursor.value || '0')
    const res = await portalApi.listArchives(props.team.id, {
      requestId: filters.archiveRequestId.trim(),
      keyId: archiveKeyId.value,
      from: hasReqId ? undefined : windowSpec.value.from,
      to: hasReqId ? undefined : windowSpec.value.to,
      after,
      limit: 50,
    })
    if (revision !== archiveRevision) return
    const list = res?.items || []
    archivesQueried.value = true
    archivesItems.value = reset ? list : [...archivesItems.value, ...list]
    archivesNextCursor.value = res?.nextCursor ?? null
  } catch (e) {
    if (revision !== archiveRevision) return
    if (reset) archivesItems.value = []
    archivesError.value = e.message || (() => tr('加载原件归档失败'))
  } finally {
    if (revision === archiveRevision) archivesLoading.value = false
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
    emit('toast', tr('已开始下载 {0}', [link.download]))
  } catch (e) {
    emit('toast', e.message || tr('下载归档失败'), 'err')
  } finally {
    downloadingId.value = ''
  }
}

function jumpToArchives(requestId) {
  detailDialog.value?.close()
  filters.archiveRequestId = requestId
  filters.archiveKeyId = ''
  if (tab.value === 'archives') loadArchives(true)
  else tab.value = 'archives'
}

function statusBadgeClass(code) {
  if (code == null || code < 0) return 'badge'
  if (code >= 200 && code < 300) return 'badge-ok'
  if (code >= 500) return 'badge-danger'
  return 'badge-warn'
}

function partTypeLabel(type) {
  if (type === 'reasoning') return tr('思考链 (Reasoning)')
  if (type === 'tool_call') return tr('工具调用 (Tool Call)')
  if (type === 'text') return tr('回复正文')
  return type
}

async function loadTeamKeys() {
  if (!props.team?.id) return
  const revision = ++keyRevision
  keyLoadError.value = false
  const teamId = props.team.id
  try {
    const rows = await portalApi.listKeys({ teamId })
    if (revision !== keyRevision) return
    teamKeys.value = rows.filter(k => personalKey(k, session.user?.id, teamId))
  } catch {
    if (revision !== keyRevision) return
    teamKeys.value = []
    keyLoadError.value = true
  }
}

function resetArchives() {
  archiveRevision++
  archivesQueried.value = false
  archivesItems.value = []
  archivesNextCursor.value = null
  archivesLoading.value = false
  archivesError.value = ''
}

function loadTab() {
  if (tab.value === 'logs') return loadLogs()
  loadTeamKeys()
  loadArchives(true)
}

// A cursor must only continue the exact query it belongs to.
watch([archiveKeyId, () => filters.archiveRequestId, timeRange], resetArchives, { deep: true, flush: 'sync' })
watch([() => props.team?.id, () => session.mode, () => session.user?.id], (_, previous) => {
  keyRevision++
  teamKeys.value = []
  filters.archiveRequestId = ''
  filters.archiveKeyId = ''
  if (previous.length) filters.directRequestId = ''
  resetArchives()
  logsPage.value = 1
  logsItems.value = []
  logsLoading.value = false
  logsTotal.value = 0
  detailDialog.value?.close()
  detailState.requestId = ''
  detailState.events = []
  loadTab()
}, { immediate: true })

watch(tab, loadTab)

function openRelated(page) {
  const model = detailState.operation?.publicModel ||
    (props.initialFilter.requestId === detailState.requestId ? props.initialFilter.model : '')
  emit('navigate', page, { requestId: detailState.requestId, model, from: windowSpec.value.from, to: windowSpec.value.to })
}

const detailIssue = computed(() => {
  const summary = logsItems.value.find(row => row.requestId === detailState.requestId)
  const interrupted = assembledAttempts.value.some(attempt => attempt.interrupted || attempt.downstreamDetached)
  return {
    requestId: detailState.requestId,
    timestamp: summary?.timestamp,
    publicModel: detailState.operation?.publicModel || summary?.publicModel,
    httpStatus: summary?.httpStatus,
    code: detailError.value ? 'detail_unavailable' : interrupted ? 'interrupted' : null,
  }
})

function copyDetailReport() {
  return copySupportReport(emit, props.team, detailIssue.value)
}

onMounted(() => {
  if (props.initialFilter.requestId) openDetail(props.initialFilter.requestId)
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ tr('推理记录与原件归档') }}</h1>
        <p>{{ tr('查看本人名下 Key 在当前团队产生的推理调用事件、SSE 组装回答及媒体/文件归档原件（时区：{0}）。', [tz]) }}</p>
      </div>
      <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
        <div class="vis-switch">
          <span style="font-size: 12.5px; color: var(--text-secondary)">{{ tr('显示个人推理记录') }}</span>
          <ContextTip
            :title="tr('个人推理记录开关说明')"
            :summary="tr('控制您本人是否可在门户查询推理正文与下载原件归档；关闭仅隐藏门户展示，不影响模型正常调用、账务计费及平台合规审计。')"
          />
          <input
            type="checkbox"
            class="switch"
            :aria-label="tr('显示个人推理记录')"
            :checked="visibilityOn"
            :disabled="visibilityBusy"
            @change="toggleVisibility($event.target.checked)"
          />
        </div>
        <div class="tabs" style="margin: 0" role="tablist">
          <button type="button" class="tab-btn" role="tab" :aria-selected="tab === 'logs'" :class="{ active: tab === 'logs' }" @click="tab = 'logs'"> {{ tr('推理日志') }} </button>
          <button type="button" class="tab-btn" role="tab" :aria-selected="tab === 'archives'" :class="{ active: tab === 'archives' }" @click="tab = 'archives'"> {{ tr('原件归档') }} </button>
        </div>
      </div>
    </div>

    <div v-if="!visibilityOn" class="alert alert-warn" style="margin-bottom: 16px; display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap">
      <div style="display: flex; align-items: center; gap: 8px">
        <ShieldAlert :size="16" />
        <span>{{ tr('个人推理记录当前处于关闭状态。关闭期间无法查询推理明细或下载原件归档（运营审计不受影响）。') }}</span>
      </div>
      <button type="button" class="btn btn-sm btn-primary" :disabled="visibilityBusy" @click="toggleVisibility(true)">
        {{ visibilityBusy ? tr('开启中…') : tr('立即开启查看') }}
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
            <input v-model="filters.directRequestId" class="input mono" :placeholder="tr('按 Request ID 直查详情…')" style="width: 220px" />
            <button type="submit" class="btn" :disabled="!filters.directRequestId.trim() || !visibilityOn">
              <Search :size="14" /> {{ tr('直查') }} </button>
          </form>
          <button type="button" class="btn btn-primary" :disabled="logsLoading || !visibilityOn || !windowValid" @click="logsPage = 1; loadLogs()">
            <RefreshCw :size="14" /> {{ tr('查询') }} </button>
        </template>

        <template v-else>
          <input v-model="filters.archiveRequestId" class="input mono" :placeholder="tr('按 Request ID 过滤（可选）')" style="width: 230px" />
          <SearchPicker id="archive-key-picker" :items="archiveKeyOptions" :model-value="archiveKeyId"
            :label="tr('选择归档 Key')" :hint="tr('搜索名称、ID、标签或密钥前缀')" :placeholder="tr('按历史 ID 查询')"
            @update:model-value="filters.archiveKeyId = $event" />
          <input id="archive-key-id" v-model="filters.archiveKeyId" class="input mono" autocomplete="off" spellcheck="false"
            :aria-label="tr('归档 Key ID')" :placeholder="tr('Key ID（含已撤销）')" :aria-invalid="invalidKeyId"
            aria-describedby="archive-key-hint" @keyup.enter="loadArchives(true)" />
          <button type="button" class="btn btn-primary" :disabled="archivesLoading || invalidKeyId" @click="loadArchives(true)">
            <RefreshCw :size="14" /> {{ tr('查询') }} </button>
          <div id="archive-key-hint" class="sub" role="status">
            {{ invalidKeyId ? tr('请填写 Key 的 UUID，勿粘贴密钥。') : tr('已撤销的 Key 可直接输入 ID 查历史记录。') }}
            <template v-if="keyLoadError">
              {{ tr('暂时无法读取个人 Key。') }}
              <button type="button" class="btn btn-sm" @click="loadTeamKeys">{{ tr('重试') }}</button>
            </template>
          </div>
        </template>
      </div>
    </div>

    <!-- Tab 1: Inference Logs -->
    <div v-if="tab === 'logs'" class="card">
      <div class="card-header">
        <div>
          <h3>{{ tr('推理调用列表') }}</h3>
          <div class="sub">{{ tr('仅展示当前登录用户在「{0}」下的调用记录', [team.name]) }}</div>
        </div>
        <span class="badge num">{{ tr('共 {0} 条', [logsTotal]) }}</span>
      </div>

      <div v-if="logsNotice" class="alert alert-info" style="margin: 12px 16px 0">{{ logsNotice }}</div>
      <div v-if="logsError" class="alert alert-danger" style="margin: 12px 16px 0">{{ logsError }}</div>

      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>{{ tr('时间') }}</th>
              <th>Request ID</th>
              <th>{{ tr('协议 API') }}</th>
              <th>{{ tr('公开模型 / 请求操作') }}</th>
              <th>{{ tr('状态码') }}</th>
              <th>{{ tr('耗时') }}</th>
              <th>{{ tr('用量 Tokens') }}</th>
              <th>{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in logsItems" :key="row.requestId">
              <td class="num" style="white-space: nowrap">{{ formatTime(row.timestamp) }}</td>
              <td class="mono" style="font-size: 12px">{{ row.requestId }}</td>
              <td class="mono" style="font-size: 12px">{{ row.api || tr('接口未记录') }}</td>
              <td class="mono" style="overflow-wrap: anywhere">{{ requestOperation(row).title }}</td>
              <td>
                <span class="badge num" :class="statusBadgeClass(row.httpStatus)">
                  {{ row.httpStatus == null || row.httpStatus < 0 ? tr('未知') : row.httpStatus }}
                </span>
              </td>
              <td class="num">{{ formatDurationMs(row.durationMs) }}</td>
              <td class="num">
                <span :style="{ color: row.usageTokens < 0 ? 'var(--text-muted)' : '' }">
                  {{ formatCount(row.usageTokens, tr('未知')) }}
                </span>
              </td>
              <td>
                <div style="display: flex; gap: 6px; flex-wrap: wrap">
                  <button type="button" class="btn btn-sm" @click="openDetail(row.requestId)">
                    <Eye :size="13" /> {{ tr('查看详情') }} </button>
                  <button v-if="row.httpStatus == null || row.httpStatus < 0 || row.httpStatus >= 400"
                    type="button" class="btn btn-sm" :title="tr('只复制排障字段，不含对话和密钥')"
                    @click="copySupportReport(emit, team, row)">
                    <Copy :size="13" /> {{ tr('复制报障信息') }} </button>
                </div>
              </td>
            </tr>
            <tr v-if="!logsLoading && !logsItems.length">
              <td colspan="8" class="empty-state">
                <FileText :size="20" style="opacity: 0.4; margin-bottom: 6px" />
                <div>{{ visibilityOn ? tr('所选时间窗口内暂无推理日志记录') : tr('已关闭个人推理记录展示') }}</div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="logsTotal > logsPageSize" class="pager">
        <span class="sub">{{ tr('第 {0} / {1} 页', [logsPage, totalLogPages]) }}</span>
        <div style="display: flex; gap: 6px">
          <button type="button" class="btn btn-sm" :disabled="logsPage <= 1 || logsLoading" @click="logsPage--; loadLogs()">{{ tr('上一页') }}</button>
          <button type="button" class="btn btn-sm" :disabled="logsPage >= totalLogPages || logsLoading" @click="logsPage++; loadLogs()">{{ tr('下一页') }}</button>
        </div>
      </div>
    </div>

    <!-- Tab 2: Archives -->
    <div v-else class="card">
      <div class="card-header">
        <div>
          <h3>{{ tr('媒体与文件原件归档') }}</h3>
          <div class="sub">{{ tr('归档仅保留流经网关的原始字节（图片、音频、Batch JSONL、附件等）；下载需保持个人推理记录开启。') }}</div>
        </div>
        <span class="badge num">{{ tr('已加载 {0} 条', [archivesItems.length]) }}</span>
      </div>

      <div v-if="archivesError" class="alert alert-danger" style="margin: 12px 16px 0">{{ archivesError }}</div>

      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>{{ tr('归档时间') }}</th>
              <th>{{ tr('请求号 / Key ID') }}</th>
              <th>{{ tr('类型') }}</th>
              <th>{{ tr('媒体类型') }}</th>
              <th>{{ tr('大小') }}</th>
              <th>{{ tr('文件名 / SHA-256') }}</th>
              <th>{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in archivesItems" :key="item.id">
              <td class="num" style="white-space: nowrap">{{ formatTime(item.archivedAt || item.createdAt) }}</td>
              <td class="mono" style="font-size: 12px">
                {{ item.requestId || '—' }}
                <div v-if="isUuid(item.keyId)" class="sub">{{ item.keyId }}</div>
              </td>
              <td><span class="badge" :title="item.kind || ''">{{ formatArchiveKind(item.kind) }}</span></td>
              <td class="mono" style="font-size: 12px">{{ item.contentType || item.mediaType || 'application/octet-stream' }}</td>
              <td class="num">{{ formatBytes(item.bytes ?? item.byteSize) }}</td>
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
                  <Download :size="13" /> {{ downloadingId === item.id ? tr('下载中…') : tr('下载原件') }}
                </button>
              </td>
            </tr>
            <tr v-if="!archivesError && !archivesItems.length">
              <td colspan="7" class="empty-state">
                <FileArchive :size="20" style="opacity: 0.4; margin-bottom: 6px" />
                <div role="status">{{ archivesLoading ? tr('读取中…') : archivesQueried ? tr('当前筛选条件下暂无归档原件') : tr('调整筛选后，点击查询查看归档。') }}</div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="archivesNextCursor" class="pager">
        <span class="sub">{{ tr('还有更多归档记录') }}</span>
        <button type="button" class="btn btn-sm" :disabled="archivesLoading" @click="loadArchives(false)">{{ tr('加载更多') }}</button>
      </div>
    </div>

    <!-- Inference Detail Modal -->
    <dialog ref="detailDialog" class="modal modal-lg" @click.self="detailDialog?.close()">
      <div class="modal-inner">
        <div class="modal-header">
          <div>
            <h3>{{ tr('推理详情 ·') }} <span class="mono">{{ detailState.requestId }}</span></h3>
            <div v-if="detailState.operation" style="margin-top: 6px; overflow-wrap: anywhere">
              <strong>{{ tr('API / 路径') }}</strong> <span class="mono">{{ requestOperation(detailState.operation).detail }}</span>
            </div>
            <div v-if="detailState.capture" class="sub" style="margin-top: 2px"> {{ tr('采集级别：') }} <span class="mono">{{ detailState.capture }}</span> {{ tr('· 已加载 {0} 条事件', [detailState.events.length]) }} </div>
          </div>
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <button v-if="!detailLoading" type="button" class="btn btn-sm" @click="copyDetailReport">
              <Copy :size="13" /> {{ tr('复制报障信息') }} </button>
            <button type="button" class="btn btn-sm" @click="jumpToArchives(detailState.requestId)">
              <FileArchive :size="13" /> {{ tr('关联归档') }} </button>
            <button type="button" class="btn btn-sm" @click="detailRawMode = !detailRawMode">
              {{ detailRawMode ? tr('结构化视图') : tr('原始事件 JSON') }}
            </button>
            <LanguageSwitch />
            <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="detailDialog?.close()">
              <X :size="16" />
            </button>
          </div>
        </div>

        <div class="modal-body" style="max-height: 70vh; overflow-y: auto">
          <div v-if="detailLoading" class="empty-state">{{ tr('正在加载推理事件流…') }}</div>
          <div v-else-if="detailError" class="alert alert-danger">{{ detailError }}</div>
          <template v-else>
            <div class="filter-bar" style="margin-bottom: 12px">
              <button type="button" class="btn btn-sm" @click="openRelated('billing')">{{ tr('查看本次账单') }}</button>
              <button type="button" class="btn btn-sm" @click="openRelated('monitoring')">{{ tr('查看同期流量') }}</button>
            </div>
            <div v-if="detailIssue.httpStatus >= 400 || detailIssue.code === 'interrupted'" class="alert alert-warn" role="status">
              {{ requestAdvice(detailIssue) }}
            </div>
            <div v-if="detailState.code === 'INFERENCE_ERRORS_ONLY'" class="alert alert-info">
              {{ detailState.detail || tr('当前仅采集错误请求内容，本条正常请求未留存对话正文。') }}
            </div>
            <div v-else-if="detailState.code === 'INFERENCE_CAPTURE_DISABLED'" class="alert alert-warn">
              {{ detailState.detail || tr('平台当前已关闭推理正文采集，仅保留元数据。') }}
            </div>
            <div v-else-if="detailState.detail && !detailState.events.length" class="alert alert-info">
              {{ detailState.detail }}
            </div>

            <template v-if="!detailRawMode">
              <div v-if="!assembledAttempts.length" class="empty-state">{{ tr('暂无可展示的推理事件') }}</div>
              <div v-for="att in assembledAttempts" :key="att.attemptId" class="attempt-card">
                <div class="attempt-head">
                  <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                    <span class="badge badge-info mono">{{ tr('尝试 {0}', [att.attemptId]) }}</span>
                    <span class="badge">{{ att.mode }}</span>
                    <span v-if="att.ttftMs != null" class="badge num">TTFT {{ formatDurationMs(att.ttftMs) }}</span>
                    <span v-if="att.interrupted" class="badge badge-danger">{{ tr('流式中断') }}</span>
                    <span v-if="att.downstreamDetached" class="badge badge-warn">{{ tr('客户端提前断开') }}</span>
                    <span v-if="att.projectionIncomplete" class="badge badge-warn">{{ tr('内容截断') }}</span>
                    <span v-if="att.invalidEvents" class="badge badge-warn">{{ tr('异常帧 {0}', [att.invalidEvents]) }}</span>
                  </div>
                  <div v-if="Object.keys(att.finishReasons || {}).length" class="mono" style="font-size: 11.5px; color: var(--text-muted)">
                    finish: {{ Object.entries(att.finishReasons).map(([k, v]) => `#${k}=${v}`).join(', ') }}
                  </div>
                </div>

                <div v-if="att.reason || att.lastIssue" class="alert alert-warn" style="margin: 8px 0">
                  <strong v-if="att.reason">{{ tr('{0}：', [att.reason]) }}</strong> {{ att.lastIssue || tr('上游未正常结束流') }}
                </div>

                <div v-if="att.mode === 'sse_answer'" class="cand-list">
                  <div v-for="cand in att.candidates" :key="cand.index" class="cand-box">
                    <div v-if="att.candidates.length > 1" class="cand-title">{{ tr('候选输出 #{0}', [cand.index]) }}</div>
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
                  <div class="part-label">{{ tr('SSE 文本增量汇总（{0} 帧）', [att.chunkCount]) }}</div>
                  <pre class="part-content">{{ att.chunkText }}</pre>
                </div>

                <div v-else class="part-block">
                  <div class="part-label">{{ tr('事件摘要（{0} 条）', [att.events.length]) }}</div>
                  <pre class="part-content">{{ JSON.stringify(att.events.map(e => ({ event: e.event, payload: e.payload })), null, 2) }}</pre>
                </div>

                <div v-if="att.unfinishedEvent || att.unfinishedBytes != null" class="sub" style="margin-top: 8px"> {{ tr('未完成尾部缓冲：{0}（{1}）', [att.unfinishedEvent || tr('无名称'), formatBytes(att.unfinishedBytes)]) }} </div>
                <div v-if="att.usage" class="usage-strip num" style="display: flex; flex-wrap: wrap; gap: 10px; align-items: center">
                  <strong style="color: var(--text)">{{ tr('用量：') }}</strong>
                  <span v-if="att.usage.promptTokens != null">{{ tr('输入') }} <strong>{{ formatCount(att.usage.promptTokens, tr('未知')) }}</strong></span>
                  <span v-if="att.usage.cacheHitTokens != null || att.usage.cachedTokens != null">{{ tr('缓存命中') }} <strong>{{ formatCount(att.usage.cacheHitTokens ?? att.usage.cachedTokens, tr('未知')) }}</strong></span>
                  <span v-if="att.usage.completionTokens != null || att.usage.outputTokens != null">{{ tr('输出') }} <strong>{{ formatCount(att.usage.completionTokens ?? att.usage.outputTokens, tr('未知')) }}</strong></span>
                  <span v-if="att.usage.totalTokens != null">{{ tr('合计') }} <strong>{{ formatCount(att.usage.totalTokens, tr('未知')) }}</strong></span>
                  <span v-if="att.usage.promptTokens == null && att.usage.totalTokens == null" class="mono">{{ JSON.stringify(att.usage) }}</span>
                </div>
              </div>
            </template>

            <pre v-else class="raw-json">{{ JSON.stringify(detailState.events, null, 2) }}</pre>

            <div v-if="detailState.nextCursor" style="display: flex; justify-content: center; margin-top: 12px">
              <button type="button" class="btn btn-sm" :disabled="detailBusyMore" @click="loadMoreEvents">
                {{ detailBusyMore ? tr('加载中…') : tr('加载更多事件（nextCursor）') }}
              </button>
            </div>
          </template>
        </div>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
:deep(#archive-key-picker) { width: min(240px, 100%); }
#archive-key-id { flex: 1 1 260px; max-width: 360px; }
#archive-key-hint { width: 100%; }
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
