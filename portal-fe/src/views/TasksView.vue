<script setup>
import { tr, useMessage } from '../i18n/index.js'
import { computed, reactive, ref, watch } from 'vue'
import { RefreshCw } from 'lucide-vue-next'
import PaginationBar from '../components/PaginationBar.vue'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import ContextTip from '../components/ContextTip.vue'
import { formatTime, portalApi, session } from '../api/client.js'
import { resolveTimeRange } from '../utils/format.js'
import { contextRange } from '../utils/routeContext.js'

const props = defineProps({
  team: { type: Object, required: true },
  initialFilter: { type: Object, default: () => ({}) },
})
const emit = defineEmits(['navigate', 'inspect-inference'])

const tz = computed(() => session.timeZone || 'Asia/Shanghai')
const timeRange = ref(contextRange(props.initialFilter, '30d', tz.value))
const taskPresets = ['24h', '7d', '30d', '90d', 'today', 'yesterday']
const windowSpec = computed(() => resolveTimeRange(timeRange.value, { timeZone: tz.value }))
const windowValid = computed(() => windowSpec.value.durationMs > 0 && windowSpec.value.days <= 93.001)

const loading = ref(false)
const supported = ref(true)
const error = useMessage()
const tasks = ref([])
const total = ref(0)
const kindFilter = ref('')
const page = ref(1)
const pageSize = ref(10)

let loadRevision = 0
async function load() {
  if (!windowValid.value) {
    error.value = () => tr('任务查询跨度需在 1 到 93 个自然日内')
    return
  }
  const revision = ++loadRevision
  tasks.value = []
  error.value = ''
  loading.value = true
  try {
    const res = await portalApi.listTeamTasks(props.team.id, {
      page: page.value,
      size: pageSize.value,
      kind: kindFilter.value,
      from: windowSpec.value.from,
      to: windowSpec.value.to,
    })
    if (revision !== loadRevision) return
    supported.value = res.supported
    tasks.value = res.items || []
    total.value = res.total || 0
  } catch (e) {
    if (revision === loadRevision) error.value = e.message || (() => tr('加载异步任务失败'))
  } finally {
    if (revision === loadRevision) loading.value = false
  }
}

function onRangeChange() {
  page.value = 1
  load()
}

const kindLabels = {
  get media() { return tr('异步媒体') },
  get media_batch() { return tr('媒体批次') },
  get batch() { return tr('文件批处理') },
}

const taskStatusLabels = {
  get accepted() { return tr('已受理') },
  get queued() { return tr('排队中') },
  get running() { return tr('执行中') },
  get succeeded() { return tr('已完成') },
  get failed() { return tr('已失败') },
  get canceled() { return tr('已取消') },
  get cancelled() { return tr('已取消') },
  get rejected() { return tr('已拒绝') },
  get retry_pending() { return tr('待重试') },
  get acceptance_unknown() { return tr('受理待确认') },
  get review() { return tr('待核查') },
}

const meterStatusLabels = {
  get pending() { return tr('待计量') },
  get metered() { return tr('已计量') },
  get collected() { return tr('已计量') },
  get skipped() { return tr('无需计量') },
  get not_billable() { return tr('无需计量') },
  get failed() { return tr('计量待核') },
  get review() { return tr('计量待核') },
}

function meterLabel({ taskStatus, meterStatus }) {
  if (meterStatus) return meterStatusLabels[meterStatus] || meterStatus
  return ['rejected', 'failed', 'canceled', 'cancelled'].includes(taskStatus) ? tr('无计量') : tr('待受理')
}

function badgeFor(status) {
  if (status === 'succeeded' || status === 'metered' || status === 'collected') return 'badge-ok'
  if (status === 'accepted' || status === 'queued' || status === 'running' || status === 'pending' || status === 'retry_pending') return 'badge-warn'
  if (status === 'failed' || status === 'rejected' || status === 'acceptance_unknown' || status === 'review') return 'badge-danger'
  return ''
}

watch([() => props.team.id, () => session.mode, kindFilter, pageSize], () => { page.value = 1 })
watch([() => props.team.id, () => session.mode, kindFilter, page, pageSize], load, { immediate: true })
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ tr('异步任务中心') }}</h1>
        <p>{{ tr('集中跟踪团队提交的图片/视频异步生成、媒体批次与 Kimi 文件 Batch 的受理、补偿重试与计量进度（时区：{0}）。', [tz]) }}</p>
      </div>
      <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
        <TimeRangePicker
          v-model="timeRange"
          align="left"
          :presets="taskPresets"
          :time-zone="tz"
          :max-days="93"
          @change="onRangeChange"
        />
        <select v-model="kindFilter" class="select" style="width: auto" :aria-label="tr('任务类型筛选')">
          <option value="">{{ tr('全部任务类型') }}</option>
          <option value="media">{{ tr('异步媒体') }}</option>
          <option value="media_batch">{{ tr('媒体批次') }}</option>
          <option value="batch">{{ tr('文件批处理') }}</option>
        </select>
        <button class="btn" type="button" @click="load" :disabled="loading || !windowValid">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </button>
      </div>
    </div>

    <div v-if="!supported" class="alert alert-warn" style="margin-bottom: 16px"> {{ tr('当前后端暂未开放门户异步任务查询接口。') }} </div>
    <div v-if="error" class="alert alert-danger" style="margin-bottom: 16px">{{ error }}</div>

    <div class="card">
      <div class="table-wrap">
        <table class="data-table tasks-table">
          <thead>
            <tr>
              <th>{{ tr('任务 ID / Request ID') }}</th>
              <th>{{ tr('类型与协议') }}</th>
              <th>{{ tr('模型') }}</th>
              <th>
                <span style="display: inline-flex; align-items: center; gap: 4px">
                  <span>{{ tr('任务 / 计量状态') }}</span>
                  <ContextTip
                    :title="tr('异步任务如何完成计费与解冻？')"
                    :summary="tr('异步视频/图片或批处理任务提交时会按上限预扣钱包余额；后台轮询拿到上游终态后自动按实际产出（秒数/张数/行数）结算扣款并退回差额。')"
                  />
                </span>
              </th>
              <th>{{ tr('说明') }}</th>
              <th>{{ tr('提交时间') }}</th>
              <th style="text-align: right">{{ tr('关联') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="t in tasks" :key="t.id">
              <td>
                <div class="mono id-ellipsis" style="font-weight: 600" :title="t.id">{{ t.id }}</div>
                <button
                  v-if="t.requestId"
                  class="link-btn mono id-ellipsis"
                  style="font-size: 12px"
                  type="button"
                  :title="tr('查看推理日志与归档原件：{0}', [t.requestId])"
                  @click="emit('inspect-inference', t.requestId, { model: t.publicModel, from: windowSpec.from, to: windowSpec.to })"
                >
                  {{ t.requestId }}
                </button>
              </td>
              <td style="white-space: nowrap">
                <span class="badge badge-info">{{ kindLabels[t.kind] || t.kind }}</span>
                <div class="mono" style="margin-top: 3px; color: var(--text-muted); font-size: 12px">{{ t.api }}</div>
              </td>
              <td class="mono">
                <span class="model-ellipsis" :title="t.publicModel">{{ t.publicModel }}</span>
              </td>
              <td>
                <div style="display: flex; flex-wrap: wrap; gap: 5px">
                  <span class="badge" :class="badgeFor(t.taskStatus)">{{ taskStatusLabels[t.taskStatus] || t.taskStatus }}</span>
                  <span class="badge" :class="badgeFor(t.meterStatus)">{{ meterLabel(t) }}</span>
                </div>
              </td>
              <td class="task-summary-cell">{{ t.summary || '—' }}</td>
              <td class="num" style="white-space: nowrap">{{ formatTime(t.createdAt) }}</td>
              <td style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" @click="emit('navigate', 'billing', { requestId: t.requestId, model: t.publicModel, from: windowSpec.from, to: windowSpec.to })">{{ tr('看账单') }}</button>
              </td>
            </tr>
            <tr v-if="!tasks.length">
              <td colspan="7" class="empty-state">{{ tr('选定区间内暂无异步任务记录。') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="total" />
    </div>
  </div>
</template>

<style scoped>
.filter-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.field-inline { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; color: var(--text-secondary); }
.tasks-table th { white-space: nowrap; }
.tasks-table th, .tasks-table td { padding: 9px 8px; }
.id-ellipsis {
  display: block;
  max-width: 195px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: left;
}
.model-ellipsis {
  display: block;
  max-width: 145px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.task-summary-cell { min-width: 110px; max-width: 180px; font-size: 12.5px; line-height: 1.5; color: var(--text-secondary); }
</style>
