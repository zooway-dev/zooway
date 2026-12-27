<script setup>
import { ElAlert, ElButton, ElInput, ElOption, ElSelect, ElSwitch, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import LanguageSwitch from '../components/LanguageSwitch.vue'
import { tr, useMessage } from '../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ArrowUpRight, Copy, Download, Eye, FileArchive, FileText, RefreshCw, Search, X } from 'lucide-vue-next'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import PortalEntitySelect from '../components/PortalEntitySelect.vue'
import { formatTime, portalApi, session } from '../api/client.js'
import { safeHistoryText } from '../api/observability.js'
import { contextRange } from '../utils/routeContext.js'
import { copySupportReport, isUuid, knownRequestId, requestAdvice } from '../utils/supportReport.js'
import { keyOption, personalKey } from '../utils/modelKey.js'
import {
  assembleInferenceAttempts,
  formatArchiveKind,
  formatBytes,
  formatCount,
  formatDurationMs,
  requestChargeLabel,
  requestOperation,
  resolveTimeRange,
} from '../utils/format.js'

const props = defineProps({
  team: { type: Object, required: true },
  initialFilter: { type: Object, default: () => ({}) },
  returnTo: Object,
})
const emit = defineEmits(['toast', 'navigate', 'remember', 'resumed'])

const tab = ref('logs') // 'logs' | 'archives'
const tz = computed(() => session.timeZone || 'Asia/Shanghai')
const timeRange = ref(contextRange(props.initialFilter, '7d', tz.value))
const inferencePresets = ['1h', '6h', '24h', '7d', '30d', 'today', 'yesterday']
const filters = reactive({
  directRequestId: props.initialFilter.requestId || '',
  publicModel: props.initialFilter.requestId ? '' : props.initialFilter.model || '',
  logKeyId: '',
  outcome: '',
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
const logsQueried = ref(false)
const historicalKey = ref(false)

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
const logKeyOptions = computed(() => [...archiveKeyOptions.value, { id: 'history', label: tr('按历史 ID 查询') }])
const logKeyId = computed(() => filters.logKeyId.trim().toLowerCase())
const invalidLogKey = computed(() => (historicalKey.value || !!logKeyId.value) && !isUuid(logKeyId.value))
const invalidLogModel = computed(() => !safeHistoryText(filters.publicModel))
const archiveKeyId = computed(() => filters.archiveKeyId.trim().toLowerCase())
const invalidKeyId = computed(() => !!archiveKeyId.value && !isUuid(archiveKeyId.value))
let keyRevision = 0
let archiveRevision = 0
let detailRevision = 0
let logsRevision = 0
let visibilityRevision = 0
let relatedRevision = 0
let pendingDownload
const related = ref('')
const relatedLoading = ref(false)
const relatedError = useMessage()
const relatedItems = ref([])
const relatedCursor = ref(null)
const receipt = ref(null)
const archiveFrom = ref('')
const relatedPanel = ref(null)
let relatedFocus

const visibilityOn = computed(() => !!session.user?.showInferenceLogs)
const windowSpec = computed(() => resolveTimeRange(timeRange.value, { timeZone: tz.value }))
const windowValid = computed(() => windowSpec.value.durationMs > 0 && windowSpec.value.days <= 31.001)
const totalLogPages = computed(() => Math.max(1, Math.ceil(logsTotal.value / logsPageSize)))
const assembledAttempts = computed(() => assembleInferenceAttempts(detailState.events))

function selectLogKey(id) {
  historicalKey.value = id === 'history'
  filters.logKeyId = historicalKey.value ? '' : id
}

function resetLogQuery() {
  logsRevision++
  logsPage.value = 1
  logsItems.value = []
  logsTotal.value = 0
  logsLoading.value = logsQueried.value = false
  logsNotice.value = logsError.value = ''
}

async function toggleVisibility(next) {
  if (visibilityBusy.value) return
  const revision = ++visibilityRevision
  const before = detailRevision
  visibilityBusy.value = true
  try {
    await portalApi.setInferenceVisibility(next)
    if (revision !== visibilityRevision) return
    emit('toast', next ? tr('已开启个人推理记录与原件查看') : tr('已关闭个人推理记录展示'))
    if (next && tab.value === 'logs') {
      await loadTab()
      if (revision === visibilityRevision && before === detailRevision && tab.value === 'logs' && props.initialFilter.requestId) {
        openDetail(props.initialFilter.requestId)
      }
    }
  } catch (e) {
    if (revision === visibilityRevision) emit('toast', e.message || tr('更新可见性失败'), 'err')
  } finally {
    if (revision === visibilityRevision) visibilityBusy.value = false
  }
}

async function loadLogs() {
  const revision = ++logsRevision
  const teamId = props.team?.id
  if (!teamId) return
  if (!visibilityOn.value) {
    logsItems.value = []
    logsTotal.value = 0
    logsError.value = ''
    return
  }
  if (invalidLogKey.value || invalidLogModel.value) return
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
      publicModel: filters.publicModel.trim(),
      keyId: logKeyId.value,
      outcome: filters.outcome,
      from: windowSpec.value.from,
      to: windowSpec.value.to,
    })
    if (revision !== logsRevision || teamId !== props.team.id || !visibilityOn.value) return
    logsQueried.value = true
    logsItems.value = res?.items || []
    logsTotal.value = Number(res?.total || 0)
    if (res?.code === 'INFERENCE_ERRORS_ONLY') {
      logsNotice.value = res.detail || (() => tr('当前平台采集策略为「仅错误请求」，正常 200 请求不会落盘内容。'))
    } else if (res?.code === 'INFERENCE_CAPTURE_DISABLED') {
      logsNotice.value = res.detail || (() => tr('当前平台已关闭推理正文采集。'))
    }
  } catch (e) {
    if (revision !== logsRevision || teamId !== props.team.id) return
    logsItems.value = []
    logsTotal.value = 0
    logsError.value = e.message || (() => tr('加载推理日志失败'))
  } finally {
    if (revision === logsRevision) logsLoading.value = false
  }
}

async function openDetail(requestId) {
  const rid = String(requestId || '').trim()
  if (!rid || !props.team?.id || !visibilityOn.value) return
  if (!safeHistoryText(rid)) {
    emit('toast', tr('请填写请求号或对外调用名，最多 256 个字符，勿粘贴密钥。'), 'warn')
    return
  }
  const revision = ++detailRevision
  resetRelated()
  detailBusyMore.value = false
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
    if (revision !== detailRevision || rid !== detailState.requestId || !visibilityOn.value) return
    if (res?.requestId && res.requestId !== rid) throw new Error(tr('读取推理事件详情失败'))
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
    if (revision === detailRevision && rid === detailState.requestId) detailError.value = e.message || (() => tr('读取推理事件详情失败'))
  } finally {
    if (revision === detailRevision && rid === detailState.requestId) detailLoading.value = false
  }
}

async function loadMoreEvents() {
  if (!detailState.nextCursor || detailBusyMore.value) return
  const rid = detailState.requestId
  const revision = detailRevision
  detailBusyMore.value = true
  try {
    const res = await portalApi.getInferenceLog(props.team.id, rid, { after: detailState.nextCursor })
    if (revision !== detailRevision || rid !== detailState.requestId || !visibilityOn.value) return
    if (res?.requestId && res.requestId !== rid) throw new Error(tr('读取推理事件详情失败'))
    detailState.events = [...detailState.events, ...(res?.events || [])]
    detailState.nextCursor = res?.nextCursor ?? null
  } catch (e) {
    if (revision === detailRevision && rid === detailState.requestId) detailError.value = e.message || (() => tr('继续拉取事件失败'))
  } finally {
    if (revision === detailRevision) detailBusyMore.value = false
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

function cancelDownload() {
  pendingDownload?.abort()
  pendingDownload = null
  downloadingId.value = ''
}

async function downloadItem(item) {
  if (!props.team?.id || !visibilityOn.value || downloadingId.value) return
  const controller = new AbortController()
  pendingDownload = controller
  downloadingId.value = item.id
  try {
    const { blob, filename, archiveComplete } = await portalApi.downloadArchive(props.team.id, item.id, { signal: controller.signal })
    if (controller.signal.aborted || !visibilityOn.value) return
    if (archiveComplete == null || (item.complete === true && item.bytes != null && item.bytes >= 0 && Number(item.bytes) !== blob.size))
      throw new Error(tr('无法确认归档内容完整性，请刷新清单后重试。'))
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = filename || item.filename || `${item.id}.bin`
    document.body.appendChild(link)
    link.click()
    link.remove()
    setTimeout(() => URL.revokeObjectURL(url), 1000)
    if (archiveComplete) emit('toast', tr('已开始下载 {0}', [link.download]))
    else emit('toast', tr('归档尚未收齐，仅下载了已收到的部分。'), 'warn')
  } catch (e) {
    if (!controller.signal.aborted) emit('toast', e.message || tr('下载归档失败'), 'err')
  } finally {
    if (pendingDownload === controller) {
      pendingDownload = null
      downloadingId.value = ''
    }
  }
}

function resetRelated() {
  relatedRevision++
  related.value = relatedError.value = ''
  relatedLoading.value = false
  relatedItems.value = []
  relatedCursor.value = receipt.value = null
  relatedFocus = null
}

function clearDetail() {
  detailRevision++
  resetRelated()
  detailState.requestId = ''
  detailState.events = []
  detailState.operation = null
  detailState.capture = detailState.code = detailState.detail = detailState.nextCursor = null
  detailRawMode.value = false
  detailError.value = ''
  detailLoading.value = detailBusyMore.value = false
}

function cancelRelated() {
  if (!related.value) {
    detailDialog.value?.close()
    return
  }
  const focus = relatedFocus
  resetRelated()
  nextTick(() => focus?.focus({ preventScroll: true }))
}

function toggleRelated(section) {
  if (section === related.value) return cancelRelated()
  resetRelated()
  related.value = section
  relatedFocus = detailDialog.value?.body?.ownerDocument.activeElement
  nextTick(() => relatedPanel.value?.scrollIntoView({ block: 'nearest' }))
  return readRelated()
}

async function readRelated(more = false) {
  const teamId = props.team.id
  const requestId = detailState.requestId
  if (!requestId || !visibilityOn.value || !related.value || relatedLoading.value) return
  const revision = ++relatedRevision
  relatedLoading.value = true
  relatedError.value = ''
  try {
    if (related.value === 'billing') {
      const bill = await portalApi.getRequestBilling(teamId, requestId)
      if (revision !== relatedRevision) return
      receipt.value = bill?.ready === true && bill.teamId === teamId && bill.requestId === requestId ? bill : null
      return
    }
    const after = more && relatedCursor.value ? relatedCursor.value : '0'
    const result = await portalApi.listArchives(teamId, { requestId, after, limit: 20 })
    if (revision !== relatedRevision) return
    const rows = (result?.items || []).filter(item => item.requestId === requestId && (!item.teamId || item.teamId === teamId))
    relatedItems.value = more ? [...relatedItems.value, ...rows] : rows
    relatedCursor.value = result?.nextCursor || null
  } catch {
    if (revision !== relatedRevision) return
    relatedError.value = () => related.value === 'billing'
      ? (props.team.internalUse ? tr('暂时无法读取本次用量') : tr('暂时无法读取本次费用')) : tr('加载原件归档失败')
  } finally {
    if (revision === relatedRevision) relatedLoading.value = false
  }
}

function enterArchives() {
  archiveFrom.value = detailState.requestId
  detailDialog.value?.close()
  tab.value = 'archives'
}

function returnToLog() {
  tab.value = 'logs'
  openDetail(archiveFrom.value)
  archiveFrom.value = ''
}

function statusTagType(code) {
  if (code == null || code < 0) return 'info'
  if (code >= 200 && code < 300) return 'success'
  if (code >= 500) return 'danger'
  return 'warning'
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
    teamKeys.value = (rows || []).filter(k => personalKey(k, session.user?.id, teamId) && isUuid(k.id))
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
  if (tab.value === 'archives' || visibilityOn.value) loadTeamKeys()
  return tab.value === 'logs' ? loadLogs() : loadArchives(true)
}

// A cursor must only continue the exact query it belongs to.
watch([logKeyId, historicalKey, () => filters.publicModel, () => filters.outcome, timeRange],
  resetLogQuery, { deep: true, flush: 'sync' })
watch([archiveKeyId, () => filters.archiveRequestId, timeRange], resetArchives, { deep: true, flush: 'sync' })
watch([() => props.team?.id, () => session.mode, () => session.user?.id, () => session.authRevision], (_, previous) => {
  keyRevision++
  visibilityRevision++
  visibilityBusy.value = false
  teamKeys.value = []
  filters.archiveRequestId = ''
  filters.archiveKeyId = ''
  if (previous.length) {
    filters.directRequestId = filters.publicModel = filters.outcome = ''
    selectLogKey('')
  }
  resetArchives()
  resetLogQuery()
  detailDialog.value?.close()
  archiveFrom.value = ''
  cancelDownload()
  clearDetail()
  if (!previous.length && props.returnTo) {
    filters.publicModel = props.returnTo.publicModel || ''
    filters.outcome = props.returnTo.outcome || ''
    historicalKey.value = !!props.returnTo.historicalKey
    filters.logKeyId = props.returnTo.logKeyId || ''
    filters.directRequestId = props.returnTo.directRequestId
    timeRange.value = contextRange(props.returnTo, '7d', tz.value)
    logsPage.value = props.returnTo.page
  }
  loadTab()
}, { immediate: true })

watch(tab, loadTab)
watch(visibilityOn, allowed => {
  if (allowed) return
  cancelDownload()
  resetLogQuery()
  archiveFrom.value = ''
  clearDetail()
  detailDialog.value?.close()
}, { flush: 'sync' })
onBeforeUnmount(() => {
  visibilityRevision++
  detailRevision++
  relatedRevision++
  logsRevision++
  archiveRevision++
  keyRevision++
  cancelDownload()
})

function openRelated(page) {
  const model = detailState.operation?.publicModel ||
    (props.initialFilter.requestId === detailState.requestId ? props.initialFilter.model : '')
  const context = { model, from: windowSpec.value.from, to: windowSpec.value.to }
  const directRequestId = knownRequestId(filters.directRequestId) ? filters.directRequestId : ''
  if (knownRequestId(detailState.requestId)) {
    emit('remember', {
      ...context, requestId: detailState.requestId, page: logsPage.value, directRequestId,
      publicModel: invalidLogModel.value ? '' : filters.publicModel.trim(), outcome: filters.outcome,
      logKeyId: invalidLogKey.value ? '' : logKeyId.value, historicalKey: historicalKey.value,
    })
  }
  if (page === 'billing') context.requestId = detailState.requestId
  emit('navigate', page, context)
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
  if (props.returnTo) {
    openDetail(props.returnTo.requestId)
    emit('resumed')
  } else if (props.initialFilter.requestId) openDetail(props.initialFilter.requestId)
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
          <ElSwitch
            :aria-label="tr('显示个人推理记录')" :model-value="visibilityOn" :disabled="visibilityBusy"
            @change="toggleVisibility($event)" />
        </div>
        <div class="tabs" style="margin: 0" role="tablist">
          <ElButton link class="tab-btn" role="tab" :aria-selected="tab === 'logs'" :class="{ active: tab === 'logs' }"
            @click="tab = 'logs'"> {{ tr('推理日志') }} </ElButton>
          <ElButton link class="tab-btn" role="tab" :aria-selected="tab === 'archives'"
            :class="{ active: tab === 'archives' }" @click="tab = 'archives'"> {{ tr('原件归档') }} </ElButton>
        </div>
      </div>
    </div>

    <ElAlert :closable="false" show-icon type="warning" v-if="!visibilityOn"
      class="action-alert" style="margin-bottom: 16px">
      <span>{{ tr('个人推理记录已关闭。您仍可查看本人在当前团队的归档清单。开启后可查看推理明细和下载原件。运营审计不受影响。') }}</span>
      <ElButton class="btn btn-sm btn-primary" :disabled="visibilityBusy" @click="toggleVisibility(true)">
        {{ visibilityBusy ? tr('开启中…') : tr('立即开启查看') }}
      </ElButton>
    </ElAlert>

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
            <ElInput v-model="filters.directRequestId" class="mono" :placeholder="tr('按 Request ID 直查详情…')"
              style="width: 220px" />
            <ElButton native-type="submit" class="btn" :disabled="!filters.directRequestId.trim() || !visibilityOn">
              <Search :size="14" /> {{ tr('直查') }} </ElButton>
          </form>
        </template>

        <template v-else>
          <ElInput v-model="filters.archiveRequestId" class="mono" :placeholder="tr('按 Request ID 过滤（可选）')"
            style="width: 230px" />
          <PortalEntitySelect id="archive-key-picker" :items="archiveKeyOptions" :model-value="archiveKeyId"
            :label="tr('选择归档 Key')" :hint="tr('搜索名称、ID、标签或密钥前缀')" :placeholder="tr('按历史 ID 查询')"
            @update:model-value="filters.archiveKeyId = $event" />
          <ElInput id="archive-key-id" v-model="filters.archiveKeyId" class="mono" autocomplete="off" spellcheck="false"
            :aria-label="tr('归档 Key ID')" :placeholder="tr('Key ID（含已撤销）')" :aria-invalid="invalidKeyId"
            aria-describedby="archive-key-hint" @keyup.enter="loadArchives(true)" />
          <ElButton class="btn btn-primary" :aria-busy="archivesLoading" :disabled="archivesLoading || invalidKeyId"
            @click="loadArchives(true)">
            <RefreshCw :size="14" /> {{ tr('查询') }} </ElButton>
          <div id="archive-key-hint" class="sub" role="status">
            {{ invalidKeyId ? tr('请填写 Key 的 UUID，勿粘贴密钥。') : tr('已撤销的 Key 可直接输入 ID 查历史记录。') }}
            <template v-if="keyLoadError">
              {{ tr('暂时无法读取个人 Key。') }}
              <ElButton class="btn btn-sm" @click="loadTeamKeys">{{ tr('重试') }}</ElButton>
            </template>
          </div>
        </template>
      </div>
      <form v-if="tab === 'logs' && visibilityOn" class="log-filters" @submit.prevent="logsPage = 1; loadLogs()">
        <div class="field">
          <label for="log-model">{{ tr('公开模型') }}</label>
          <ElSelect id="log-model" v-model="filters.publicModel" filterable allow-create default-first-option
            clearable :value-on-clear="''" :placeholder="tr('选择或输入对外调用名')" :aria-invalid="invalidLogModel" aria-describedby="log-filter-hint">
            <ElOption v-for="name in team.models" :key="name" :value="name" :label="name" />
          </ElSelect>
        </div>
        <div class="field">
          <label for="log-key-picker">API Key</label>
          <PortalEntitySelect id="log-key-picker" :items="logKeyOptions"
            :model-value="historicalKey ? 'history' : logKeyId" :label="tr('选择 API Key')" :hint="tr('搜索名称、ID、标签或密钥前缀')"
            @update:model-value="selectLogKey" />
        </div>
        <div v-if="historicalKey" class="field historical-key">
          <label for="log-key-id">{{ tr('Key ID（含已撤销）') }}</label>
          <ElInput id="log-key-id" v-model="filters.logKeyId" class="mono" autocomplete="off" spellcheck="false"
            :aria-invalid="invalidLogKey" aria-describedby="log-filter-hint" :placeholder="tr('输入 Key 的 UUID')" />
        </div>
        <div class="field log-outcome">
          <label for="log-outcome">{{ tr('HTTP 状态码') }}</label>
          <ElSelect :empty-values="[null, undefined]" id="log-outcome" v-model="filters.outcome">
            <ElOption value="" :label="tr('全部状态')" />
            <ElOption value="ok" label="100–399" />
            <ElOption value="error" label="400–599" />
            <ElOption value="unknown" :label="tr('未知')" />
          </ElSelect>
        </div>
        <ElButton native-type="submit" class="btn btn-primary" :aria-busy="logsLoading"
          :disabled="logsLoading || !windowValid || invalidLogKey || invalidLogModel">
          <RefreshCw :size="14" /> {{ tr('查询') }}
        </ElButton>
        <div id="log-filter-hint" class="sub" role="status">
          <span v-if="invalidLogModel">{{ tr('请填写请求号或对外调用名，最多 256 个字符，勿粘贴密钥。') }}</span>
          <span v-else-if="invalidLogKey">{{ tr('请填写 Key 的 UUID，勿粘贴密钥。') }}</span>
          <template v-else-if="keyLoadError">
            {{ tr('暂时无法读取个人 Key。') }}
            <ElButton class="btn btn-sm" @click="loadTeamKeys">{{ tr('重试') }}</ElButton>
          </template>
        </div>
      </form>
    </div>

    <!-- Tab 1: Inference Logs -->
    <div v-if="tab === 'logs'" class="card">
      <div class="card-header">
        <div>
          <h3>{{ tr('推理调用列表') }}</h3>
          <div class="sub">{{ tr('仅展示当前登录用户在「{0}」下的调用记录', [team.name]) }}</div>
        </div>
        <ElTag size="small" type="info" class="num">{{ tr('共 {0} 条', [logsTotal]) }}</ElTag>
      </div>

      <ElAlert :closable="false" show-icon type="info" v-if="logsNotice" class="filter-feedback">{{ logsNotice }}</ElAlert>
      <ElAlert :closable="false" show-icon type="error" v-if="logsError" class="filter-feedback">{{ logsError }}</ElAlert>

      <div class="table-wrap">
        <ElTable class="zw-table" table-layout="auto" :data="logsItems" row-key="requestId">
          <ElTableColumn :label="tr('时间')">
            <template #default="{ row }"><div class="num" style="white-space: nowrap">{{ formatTime(row.timestamp) }}</div></template>
          </ElTableColumn>
          <ElTableColumn label="Request ID">
            <template #default="{ row }"><div class="mono" style="font-size: 12px">{{ row.requestId }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('协议 API')">
            <template #default="{ row }"><div class="mono" style="font-size: 12px">{{ row.api || tr('接口未记录') }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('公开模型 / 请求操作')">
            <template #default="{ row }"><div class="mono" style="overflow-wrap: anywhere">{{ requestOperation(row).title }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('状态码')">
            <template #default="{ row }">
              <ElTag size="small" class="num" :type="statusTagType(row.httpStatus)">
                {{ row.httpStatus == null || row.httpStatus < 0 ? tr('未知') : row.httpStatus }}
              </ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('耗时')">
            <template #default="{ row }"><div class="num">{{ formatDurationMs(row.durationMs) }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('用量 Tokens')">
            <template #default="{ row }">
              <div class="num">
                <span :style="{ color: row.usageTokens < 0 ? 'var(--text-muted)' : '' }">
                  {{ formatCount(row.usageTokens, tr('未知')) }}
                </span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')">
            <template #default="{ row }">
              <div style="display: flex; gap: 6px; flex-wrap: wrap">
                <ElButton class="btn btn-sm" @click="openDetail(row.requestId)">
                  <Eye :size="13" /> {{ tr('查看详情') }} </ElButton>
                <ElTooltip v-if="row.httpStatus == null || row.httpStatus < 0 || row.httpStatus >= 400" :content="tr('只复制排障字段，不含对话和密钥')">
                  <ElButton
                  class="btn btn-sm" @click="copySupportReport(emit, team, row)">
                    <Copy :size="13" /> {{ tr('复制报障信息') }} </ElButton>
                </ElTooltip>
              </div>
            </template>
          </ElTableColumn>
          <template #empty>
            <span v-if="!logsLoading"><FileText :size="20" style="opacity: 0.4; margin-bottom: 6px" />
            <div v-if="!visibilityOn">{{ tr('已关闭个人推理记录展示') }}</div>
            <div v-else-if="!logsError">{{ logsQueried ? tr('所选条件下暂无推理日志记录') : tr('筛选已更改，点击查询查看记录。') }}</div></span>
          </template>
        </ElTable>
      </div>

      <div v-if="logsTotal > logsPageSize" class="pager">
        <span class="sub">{{ tr('第 {0} / {1} 页', [logsPage, totalLogPages]) }}</span>
        <div style="display: flex; gap: 6px">
          <ElButton class="btn btn-sm" :disabled="logsPage <= 1 || logsLoading" @click="logsPage--; loadLogs()">{{ tr('上一页') }}</ElButton>
          <ElButton class="btn btn-sm" :disabled="logsPage >= totalLogPages || logsLoading"
            @click="logsPage++; loadLogs()">{{ tr('下一页') }}</ElButton>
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
        <ElButton v-if="archiveFrom && visibilityOn" class="btn btn-sm" @click="returnToLog">
          {{ tr('返回推理详情') }}<ArrowUpRight :size="14" aria-hidden="true" />
        </ElButton>
        <ElTag size="small" type="info" class="num">{{ tr('已加载 {0} 条', [archivesItems.length]) }}</ElTag>
      </div>

      <ElAlert :closable="false" show-icon type="error" v-if="archivesError" class="filter-feedback">{{ archivesError }}</ElAlert>

      <div class="table-wrap">
        <ElTable class="zw-table" table-layout="auto" :data="archivesItems" row-key="id">
          <ElTableColumn :label="tr('归档时间')">
            <template #default="{ row: item }"><div class="num" style="white-space: nowrap">{{ formatTime(item.archivedAt || item.createdAt) }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('请求号 / Key ID')">
            <template #default="{ row: item }">
              <div class="mono" style="font-size: 12px">
                {{ item.requestId || '—' }}
                <div v-if="isUuid(item.keyId)" class="sub">{{ item.keyId }}</div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('类型')">
            <template #default="{ row: item }"><ElTooltip :content="item.kind || ''"><ElTag size="small" type="info">{{ formatArchiveKind(item.kind) }}</ElTag></ElTooltip></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('媒体类型')">
            <template #default="{ row: item }"><div class="mono" style="font-size: 12px">{{ item.contentType || item.mediaType || 'application/octet-stream' }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('大小')">
            <template #default="{ row: item }">
              <div class="num">
                {{ formatBytes(item.bytes ?? item.byteSize) }}
                <ElTag v-if="item.complete === false" size="small" type="warning">{{ tr('未收齐') }}</ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('文件名 / SHA-256')">
            <template #default="{ row: item }">
              <div class="mono" style="font-size: 12px">{{ item.filename || item.id }}</div>
              <div v-if="item.sha256" class="mono" style="font-size: 11px; color: var(--text-muted)">{{ item.sha256.slice(0, 16) }}…</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')">
            <template #default="{ row: item }">
              <ElButton
                class="btn btn-sm" v-if="visibilityOn" :disabled="!!downloadingId" @click="downloadItem(item)">
                <Download :size="13" /> {{ downloadingId === item.id ? tr('下载中…') : item.complete === false ? tr('下载已有部分') : tr('下载原件') }}
              </ElButton>
              <span v-else class="sub">{{ tr('开启个人推理记录后可下载') }}</span>
            </template>
          </ElTableColumn>
          <template #empty>
            <span v-if="!archivesError"><FileArchive :size="20" style="opacity: 0.4; margin-bottom: 6px" />
            <div role="status">{{ archivesLoading ? tr('读取中…') : archivesQueried ? tr('当前筛选条件下暂无归档原件') : tr('调整筛选后，点击查询查看归档。') }}</div></span>
          </template>
        </ElTable>
      </div>

      <div v-if="archivesNextCursor" class="pager">
        <span class="sub">{{ tr('还有更多归档记录') }}</span>
        <ElButton class="btn btn-sm" :disabled="archivesLoading" @click="loadArchives(false)">{{ tr('加载更多') }}</ElButton>
      </div>
    </div>

    <!-- Inference Detail Modal -->
    <EditorDialog ref="detailDialog" class="modal modal-lg inference-detail" @cancel="cancelRelated"
      @close="!detailDialog?.open && clearDetail()">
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
            <ElButton v-if="!detailLoading" class="btn btn-sm" @click="copyDetailReport">
              <Copy :size="13" /> {{ tr('复制报障信息') }} </ElButton>
            <ElButton class="btn btn-sm" @click="detailRawMode = !detailRawMode">
              {{ detailRawMode ? tr('结构化视图') : tr('原始事件 JSON') }}
            </ElButton>
            <LanguageSwitch />
            <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="detailDialog?.close()">
              <X :size="16" />
            </ElButton>
          </div>
        </div>

        <div class="modal-body" style="max-height: 70vh; overflow-y: auto">
          <div v-if="detailLoading" class="empty-state">{{ tr('正在加载推理事件流…') }}</div>
          <ElAlert :closable="false" show-icon type="error" v-else-if="detailError">
            {{ detailError }}
            <ElButton class="btn btn-sm" @click="openDetail(detailState.requestId)">{{ tr('重试') }}</ElButton>
          </ElAlert>
          <template v-else>
            <div class="filter-bar">
              <ElButton class="btn btn-sm" :aria-expanded="related === 'archives'" aria-controls="related-request"
                @click="toggleRelated('archives')">
                <FileArchive :size="13" />{{ tr('关联归档') }}
              </ElButton>
              <ElButton class="btn btn-sm" :aria-expanded="related === 'billing'" aria-controls="related-request"
                @click="toggleRelated('billing')">
                {{ team.internalUse ? tr('核对用量') : tr('查看本次账单') }}
              </ElButton>
              <ElButton class="btn btn-sm" @click="openRelated('monitoring')">
                {{ tr('查看同期流量') }}<ArrowUpRight :size="14" aria-hidden="true" />
              </ElButton>
            </div>
            <section v-if="related" id="related-request" ref="relatedPanel" class="related-panel" :class="related === 'billing' ? 'related-bill' : 'related-archive'">
              <div class="filter-bar">
                <strong>{{ related === 'billing' ? (team.internalUse ? tr('用量明细') : tr('本次费用')) : tr('关联归档') }}</strong>
                <ElButton class="btn btn-sm" :aria-busy="relatedLoading" :disabled="relatedLoading"
                  @click="readRelated()">
                  <RefreshCw :size="13" />{{ tr('重新检查') }}
                </ElButton>
                <ElButton class="btn btn-sm" @click="cancelRelated">{{ tr('收起') }}</ElButton>
              </div>
              <p v-if="relatedLoading" role="status">{{ tr('读取中…') }}</p>
              <ElAlert :closable="false" show-icon type="warning" v-else-if="relatedError" role="alert">{{ relatedError }}</ElAlert>
              <template v-else-if="related === 'billing'">
                <p v-if="team.internalUse" class="num" role="status">
                  {{ receipt?.ready ? tr('命中 {0} · 未命中 {1} · 输出 {2}', [formatCount(receipt.cacheHitTokens, tr('未知')), formatCount(receipt.cacheMissTokens, tr('未知')), formatCount(receipt.outputTokens, tr('未知'))]) : tr('用量待确认') }}
                </p>
                <p v-else class="num" role="status">{{ requestChargeLabel(receipt) }}</p>
                <p v-if="receipt?.publicModel" class="mono">{{ receipt.publicModel }} · {{ receipt.protocol }}</p>
              </template>
              <template v-if="related === 'archives'">
                <div v-for="item in relatedItems" :key="item.id" class="archive-file">
                  <div>
                    <strong>{{ item.filename || item.id }}</strong>
                    <div class="sub">{{ formatArchiveKind(item.kind) }} · {{ formatBytes(item.bytes ?? item.byteSize) }} · {{ formatTime(item.archivedAt || item.createdAt) }}</div>
                  </div>
                  <ElButton class="btn btn-sm" :disabled="!visibilityOn || !!downloadingId" @click="downloadItem(item)">
                    <Download :size="13" />{{ downloadingId === item.id ? tr('下载中…') : item.complete === false ? tr('下载已有部分') : tr('下载原件') }}
                  </ElButton>
                </div>
                <p v-if="!relatedLoading && !relatedError && !relatedItems.length" role="status">{{ tr('当前筛选条件下暂无归档原件') }}</p>
                <ElButton v-if="relatedCursor" class="btn btn-sm" :disabled="relatedLoading" @click="readRelated(true)">{{ tr('加载更多') }}</ElButton>
                <ElButton class="btn btn-sm" @click="enterArchives">
                  {{ tr('进入归档列表') }}<ArrowUpRight :size="14" aria-hidden="true" />
                </ElButton>
              </template>
              <ElButton v-else class="btn btn-sm" @click="openRelated('billing')">
                {{ team.internalUse ? tr('用量明细') : tr('查看钱包与账单') }}<ArrowUpRight :size="14" aria-hidden="true" />
              </ElButton>
            </section>
            <ElAlert :closable="false" show-icon type="warning"
              v-if="detailIssue.httpStatus >= 400 || detailIssue.code === 'interrupted'" role="status">
              {{ requestAdvice(detailIssue, team.internalUse) }}
            </ElAlert>
            <ElAlert :closable="false" show-icon type="info" v-if="detailState.code === 'INFERENCE_ERRORS_ONLY'">
              {{ detailState.detail || tr('当前仅采集错误请求内容，本条正常请求未留存对话正文。') }}
            </ElAlert>
            <ElAlert :closable="false" show-icon type="warning"
              v-else-if="detailState.code === 'INFERENCE_CAPTURE_DISABLED'">
              {{ detailState.detail || tr('平台当前已关闭推理正文采集，仅保留元数据。') }}
            </ElAlert>
            <ElAlert :closable="false" show-icon type="info"
              v-else-if="detailState.detail && !detailState.events.length">
              {{ detailState.detail }}
            </ElAlert>

            <template v-if="!detailRawMode">
              <div v-if="!assembledAttempts.length" class="empty-state">{{ tr('暂无可展示的推理事件') }}</div>
              <div v-for="att in assembledAttempts" :key="att.attemptId" class="attempt-card">
                <div class="attempt-head">
                  <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                    <ElTag size="small" type="info" class="mono">{{ tr('尝试 {0}', [att.attemptId]) }}</ElTag>
                    <ElTag size="small" type="info">{{ att.mode }}</ElTag>
                    <ElTag size="small" type="info" v-if="att.ttftMs != null" class="num">TTFT {{ formatDurationMs(att.ttftMs) }}</ElTag>
                    <ElTag size="small" type="danger" v-if="att.interrupted">{{ tr('流式中断') }}</ElTag>
                    <ElTag size="small" type="warning" v-if="att.downstreamDetached">{{ tr('客户端提前断开') }}</ElTag>
                    <ElTag size="small" type="warning" v-if="att.projectionIncomplete">{{ tr('内容截断') }}</ElTag>
                    <ElTag size="small" type="warning" v-if="att.invalidEvents">{{ tr('异常帧 {0}', [att.invalidEvents]) }}</ElTag>
                  </div>
                  <div v-if="Object.keys(att.finishReasons || {}).length" class="mono" style="font-size: 11.5px; color: var(--text-muted)">
                    finish: {{ Object.entries(att.finishReasons).map(([k, v]) => `#${k}=${v}`).join(', ') }}
                  </div>
                </div>

                <ElAlert :closable="false" show-icon type="warning" v-if="att.reason || att.lastIssue"
                  style="margin: 8px 0">
                  <strong v-if="att.reason">{{ tr('{0}：', [att.reason]) }}</strong> {{ att.lastIssue || tr('上游未正常结束流') }}
                </ElAlert>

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
              <ElButton class="btn btn-sm" :disabled="detailBusyMore" @click="loadMoreEvents">
                {{ detailBusyMore ? tr('加载中…') : tr('加载更多事件（nextCursor）') }}
              </ElButton>
            </div>
          </template>
        </div>
      </div>
    </EditorDialog>
  </div>
</template>

<style scoped>
.filter-feedback { margin: 12px 16px 0; width: auto; }
.inference-detail .modal-header { flex-wrap: wrap; overflow-wrap: anywhere; }
.inference-detail .modal-body > * { flex-shrink: 0; }
.related-panel { padding: 14px; border-radius: var(--radius-md); background: var(--surface-subtle); font-size: 13px; overflow-wrap: anywhere; }
.related-panel .filter-bar { margin: 0 0 10px; }
.archive-file { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 12px; }
@media (max-width: 560px) {
  .inference-detail .modal-header, .inference-detail .modal-body { padding: 12px; }
  .inference-detail .btn-sm { height: auto; min-height: 40px; white-space: normal; }
}
:deep(#archive-key-picker) { width: min(240px, 100%); }
#archive-key-id { flex: 1 1 260px; max-width: 360px; }
#archive-key-hint { width: 100%; }
.vis-switch { display: inline-flex; align-items: center; gap: 8px; padding: 4px 10px; border-radius: 9px; background: var(--surface); border: 1px solid var(--border); }
.field-inline { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; color: var(--text-secondary); }
.direct-lookup { display: inline-flex; align-items: center; gap: 6px; margin-left: auto; }
.log-filters { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 10px; margin-top: 12px; }
.log-filters .field { min-width: 0; flex: 1 1 202px; }
.log-filters .log-outcome { flex-basis: 136px; }
.log-filters .historical-key { flex-basis: 305px; }
#log-key-id { font-size: 12px; }
.log-filters .field > :is(input, select, button) { width: 100%; }
#log-filter-hint { width: 100%; }
#log-filter-hint:empty { display: none; }
@media (max-width: 560px) {
  .direct-lookup { width: 100%; }
  .direct-lookup .el-input { flex: 1; min-width: 0; }
  .log-filters .field:not(.log-outcome) { flex-basis: 100%; }
}
.pager { display: flex; justify-content: space-between; align-items: center; padding: 12px 16px; border-top: 1px solid var(--border-subtle); }
:global(.zw-editor.el-dialog.modal.inference-detail) { width: min(860px, 94vw); }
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
