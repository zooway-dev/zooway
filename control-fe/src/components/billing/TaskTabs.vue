<script setup>
import { tr } from '../../i18n/index.js'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Copy, History, Layers, RotateCw, Unlock, X } from 'lucide-vue-next'
import PaginationBar from '../PaginationBar.vue'
import TimeRangePicker from '../TimeRangePicker.vue'
import { adminSession, controlApi, fmtTime, hasPerm } from '../../api/client.js'
import { useControlPage } from '../../api/useControlPage.js'
import { createRelativeRange, resolveTimeRange } from '../../utils/format.js'

const props = defineProps({ tab: String, billingPresets: Array, reload: Function })
const emit = defineEmits(['toast', 'trace', 'copy'])

// 93d Grafana-style ranges
const taskRange = ref(createRelativeRange('30d', adminSession.timeZone))
const taskStatusFilter = ref('')
const taskPage = ref(1)
const taskPageSize = ref(10)

const onLoadError = error => emit('toast', error.message, 'danger')
const taskList = useControlPage(() => {
  const win = resolveTimeRange(taskRange.value, { timeZone: adminSession.timeZone })
  return controlApi.getBillingOpsPage('tasks', taskPage.value, taskPageSize.value, taskStatusFilter.value, { from: win.from, to: win.to })
}, onLoadError)
const { items: tasks, total: taskTotal } = taskList

// Task Attempts modal
const attemptsDialog = ref(null)
const attemptsTarget = ref('')
const attemptsRows = ref([])
const attemptsLoading = ref(false)
const releasing = ref(false)
let attemptsRevision = 0
let active = true
onBeforeUnmount(() => { active = false })

// Batch inspection tab
const batchIdInput = ref('')
const batchId = computed(() => {
  // 受理前为提交 UUID，受理后为公开批次号。沿用 Batch 路径字符集和资源表的长度上限。
  const id = batchIdInput.value.trim()
  if (!id || id.length > 72) return ''
  for (const ch of id) {
    if (!'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_'.includes(ch)) return ''
  }
  return id
})
const batchDetail = ref(null)
const batchBusy = ref(false)

const taskLabels = {
  get pending_submission() { return tr('待提交') },
  get retry_pending() { return tr('等待重试') },
  get queued() { return tr('排队中') },
  get running() { return tr('正在运行') },
  get accepted() { return tr('已受理') },
  get acceptance_unknown() { return tr('受理状态未知') },
  get succeeded() { return tr('已成功') },
  get failed() { return tr('已失败') },
  get canceled() { return tr('已取消') },
  get cancelled() { return tr('已取消') },
  get review() { return tr('待复核') },
  get rejected() { return tr('已拒绝') },
}
const taskStatuses = Object.keys(taskLabels).filter(status => status !== 'rejected')

const meterLabels = {
  get pending() { return tr('待计量') },
  get collected() { return tr('已计量') },
  get metered() { return tr('已计量') },
  get not_billable() { return tr('无需计量') },
  get skipped() { return tr('无需计量') },
  get review() { return tr('计量待核') },
  get failed() { return tr('计量待核') },
}

function meterLabel({ taskStatus, meterStatus }) {
  if (meterStatus) return meterLabels[meterStatus] || meterStatus
  return ['rejected', 'failed', 'cancelled', 'canceled'].includes(taskStatus) ? tr('无计量') : '—'
}

async function openTaskAttempts(task) {
  const revision = ++attemptsRevision
  const reqId = task.submissionRequestId || task.id
  attemptsTarget.value = reqId
  attemptsRows.value = []
  attemptsLoading.value = true
  attemptsDialog.value?.showModal()
  try {
    const res = await controlApi.getTaskAttempts(reqId)
    if (revision !== attemptsRevision) return
    attemptsRows.value = Array.isArray(res) ? res : (res?.items || [])
  } catch (e) {
    if (revision === attemptsRevision) emit('toast', e.message, 'danger')
  } finally {
    if (revision === attemptsRevision) attemptsLoading.value = false
  }
}

async function releaseTaskSlot(requestId) {
  if (releasing.value || !hasPerm('operations')) return
  const reason = window.prompt(tr('释放任务 {0} 的持久并发占位，请输入审计原因：', requestId), tr('运维核实上游任务已超时挂起，人工释放持久名额'))
  if (reason === null) return
  releasing.value = true
  try {
    await controlApi.releaseTaskConcurrency(requestId, reason.trim() || 'manual release')
    emit('toast', tr('已释放任务 {0} 的持久并发占位', requestId))
    await props.reload()
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    releasing.value = false
  }
}

async function queryBatch() {
  const id = batchId.value
  if (!id || batchBusy.value) return
  batchBusy.value = true
  try {
    const data = await controlApi.getBatchDetail(id)
    if (id === batchId.value) batchDetail.value = data
  } catch (e) {
    batchDetail.value = null
    emit('toast', e.message, 'danger')
  } finally {
    batchBusy.value = false
  }
}

async function triggerBatchRecheck() {
  const id = batchId.value
  if (!id || batchBusy.value || !hasPerm('finance')) return
  batchBusy.value = true
  try {
    await controlApi.recheckBatch(id)
    if (!active || id !== batchId.value) return
    emit('toast', tr('已触发 Batch {0} 状态补查', id))
    const data = await controlApi.getBatchDetail(id)
    if (id === batchId.value) batchDetail.value = data
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    batchBusy.value = false
  }
}

function applyTaskRange() {
  const win = resolveTimeRange(taskRange.value, { timeZone: adminSession.timeZone })
  if (win.durationMs <= 0 || win.days > 93) {
    emit('toast', tr('任务列表查询窗口必须在 93 天以内'), 'warn')
    return
  }
  if (taskPage.value === 1) taskList.load()
  else taskPage.value = 1
}

watch([taskPage, taskPageSize], taskList.load)
watch(batchIdInput, () => { batchDetail.value = null })

defineExpose({ load: taskList.load, loading: taskList.loading, taskTotal, taskRange })
</script>

<template>
  <!-- 6. Async Tasks Tab -->
  <div v-if="tab === 'tasks'" class="card">
    <div class="card-header" style="flex-wrap: wrap; gap: 8px">
      <h2>{{ tr('异步任务列表 (Batch / Media)') }}</h2>
      <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
        <TimeRangePicker
          v-model="taskRange"
          align="left"
          :presets="billingPresets"
          :time-zone="adminSession.timeZone"
          :max-days="93"
        />
        <select v-model="taskStatusFilter" class="select" style="width: auto">
          <option value="">{{ tr('全部状态') }}</option>
          <option v-for="status in taskStatuses" :key="status" :value="status">
            {{ taskLabels[status] }}<template v-if="status === 'canceled' || status === 'cancelled'"> ({{ status }})</template>
          </option>
        </select>
        <button class="btn btn-primary btn-sm" type="button" @click="applyTaskRange">{{ tr('查询') }}</button>
      </div>
    </div>
    <div class="table-wrap">
      <table class="data-table tasks-table">
        <thead>
          <tr>
            <th>{{ tr('任务 ID / Request ID') }}</th>
            <th>{{ tr('类型 / Endpoint') }}</th>
            <th>{{ tr('任务状态') }}</th>
            <th>{{ tr('计量 / 并发状态') }}</th>
            <th>{{ tr('重试次数') }}</th>
            <th>{{ tr('创建时间') }}</th>
            <th style="text-align: right">{{ tr('操作') }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="t in tasks" :key="t.id">
            <td>
              <div class="id-row">
                <span class="mono id-ellipsis task-id-ell" style="font-weight: 600" :title="t.id">{{ t.id }}</span>
                <button
                  class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                  type="button"
                  :title="tr('复制完整任务 ID：{0}', t.id)"
                  @click="emit('copy', t.id, tr('已复制任务 ID'))"
                >
                  <Copy :size="11" />
                </button>
              </div>
              <button
                v-if="t.submissionRequestId && hasPerm('audit')"
                class="link-btn mono id-ellipsis task-id-ell id-sub"
                type="button"
                :title="tr('点击跳转到全链路诊断：{0}', t.submissionRequestId)"
                @click="emit('trace', t.submissionRequestId, t)"
              >
                {{ t.submissionRequestId }}
              </button>
              <div v-else class="mono id-sub id-ellipsis task-id-ell" :title="t.submissionRequestId">{{ t.submissionRequestId || '—' }}</div>
            </td>
            <td>
              <div><span class="badge">{{ t.kind }}</span></div>
              <div class="mono id-ellipsis endpoint-ell id-sub" :title="t.endpointId">{{ t.endpointId }}</div>
            </td>
            <td style="white-space: nowrap"><span class="badge" :class="t.taskStatus === 'succeeded' ? 'badge-ok' : t.taskStatus === 'failed' ? 'badge-danger' : 'badge-warn'">{{ taskLabels[t.taskStatus] || t.taskStatus }}</span></td>
            <td style="white-space: nowrap">
              <span class="badge">{{ meterLabel(t) }}</span>
              <span v-if="t.concurrencyReleased" class="badge badge-ok" style="margin-left: 4px">{{ tr('名额已释放') }}</span>
              <span v-else-if="t.concurrencyHeld" class="badge badge-warn" style="margin-left: 4px">{{ tr('占位中') }}</span>
            </td>
            <td class="num" style="white-space: nowrap">{{ t.submissionRetries ?? 0 }}</td>
            <td class="num" style="white-space: nowrap">{{ fmtTime(t.createdAtMs || t.createdAt) }}</td>
            <td style="text-align: right; white-space: nowrap">
              <div class="row-actions">
                <button class="btn btn-sm" type="button" @click="openTaskAttempts(t)">
                  <History :size="13" /> <span>{{ tr('尝试历史') }}</span>
                </button>
                <button v-if="t.submissionRequestId && hasPerm('operations')" :disabled="releasing" class="btn btn-sm btn-danger" type="button" @click="releaseTaskSlot(t.submissionRequestId)">
                  <Unlock :size="13" :stroke-width="1.8" />
                  <span>{{ tr('释放并发') }}</span>
                </button>
              </div>
            </td>
          </tr>
          <tr v-if="!tasks.length">
            <td colspan="7" class="empty-state">{{ tr('暂无异步任务。') }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <PaginationBar v-model:page="taskPage" v-model:page-size="taskPageSize" :total="taskTotal" />
  </div>

  <!-- 7. Batch Detail & Recheck Tab -->
  <div v-else-if="tab === 'batches'" class="card">
    <div class="card-header">
      <h2 style="display: inline-flex; align-items: center; gap: 6px"><Layers :size="15" /><span>{{ tr('批处理任务详情与补查') }}</span></h2>
    </div>
    <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
      <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
        <input v-model="batchIdInput" class="input mono" style="width: 300px" aria-label="Batch ID" :placeholder="tr('输入 Batch ID（如 batch_xxxx）')" @keydown.enter="queryBatch" />
        <button class="btn btn-primary" type="button" :disabled="batchBusy || !batchId" @click="queryBatch">{{ tr('查询详情') }}</button>
        <button class="btn" type="button" :disabled="batchBusy || !hasPerm('finance') || !batchId" @click="triggerBatchRecheck">
          <RotateCw :size="13" /> <span>{{ tr('触发上游补查') }}</span>
        </button>
      </div>
      <div v-if="batchIdInput.trim() && !batchId" role="alert">{{ tr('Batch ID 最多 72 个字符，只能包含英文字母、数字、连字符或下划线。') }}</div>
      <div v-if="batchDetail" class="sub-box">
        <div style="display: flex; gap: 10px; flex-wrap: wrap; align-items: center; margin-bottom: 10px">
          <span class="mono" style="font-weight: 600">{{ batchDetail.id || batchIdInput }}</span>
          <span v-if="batchDetail.status" class="badge badge-brand">{{ taskLabels[batchDetail.status] || batchDetail.status }}</span>
          <span v-if="batchDetail.endpointId" class="badge mono">{{ batchDetail.endpointId }}</span>
        </div>
        <pre class="code-block" style="margin: 0"><code>{{ JSON.stringify(batchDetail, null, 2) }}</code></pre>
      </div>
    </div>
  </div>

  <!-- Task Attempts Modal -->
  <dialog ref="attemptsDialog" class="modal modal-lg" @click.self="attemptsDialog?.close()">
    <div class="modal-inner">
      <div class="modal-header">
        <div>
          <h3>{{ tr('异步任务尝试历史') }}</h3>
          <div class="mono" style="font-size: 12px; color: var(--text-muted)">{{ attemptsTarget }}</div>
        </div>
        <button class="btn btn-ghost btn-sm btn-icon" type="button" @click="attemptsDialog?.close()"><X :size="16" /></button>
      </div>
      <div class="modal-body">
        <div v-if="attemptsLoading" class="empty-state">{{ tr('加载中…') }}</div>
        <div v-else class="table-wrap">
          <table class="data-table">
            <thead><tr><th>{{ tr('序号') }}</th><th>Attempt ID</th><th>{{ tr('开始时间') }}</th><th>{{ tr('上游状态') }}</th><th>{{ tr('结果') }}</th><th>{{ tr('上游说明') }}</th></tr></thead>
            <tbody>
              <tr v-for="(a, idx) in attemptsRows" :key="idx">
                <td class="num">{{ a.retry_number ?? a.retryNumber ?? idx }}</td>
                <td class="mono">{{ a.attempt_id || a.attemptId || '—' }}</td>
                <td class="num">{{ fmtTime(a.started_at || a.startedAt) }}</td>
                <td class="mono">{{ a.provider_status ?? a.providerStatus ?? '—' }}</td>
                <td><span class="badge">{{ a.outcome || a.status || '—' }}</span></td>
                <td style="font-size: 12px">{{ a.provider_message || a.providerMessage || '—' }}</td>
              </tr>
              <tr v-if="!attemptsRows.length"><td colspan="6" class="empty-state">{{ tr('暂无尝试历史记录。') }}</td></tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>
  </dialog>
</template>

<style scoped>
.id-ellipsis.task-id-ell { max-width: 175px; }
</style>
