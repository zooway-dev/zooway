<script setup>
import { tr } from '../../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { ArrowUpRight, Copy, History, Layers, RotateCw, Unlock, X } from 'lucide-vue-next'
import PaginationBar from '../../../../common-fe/src/components/PaginationBar.vue'
import TimeRangePicker from '../../../../common-fe/src/components/TimeRangePicker.vue'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../../api/client.js'
import { useControlPage } from '../../api/useControlPage.js'
import { createRelativeRange, resolveTimeRange } from '../../utils/format.js'
import EditorDialog from '../../../../common-fe/src/components/EditorDialog.vue'
import { ElAlert, ElButton, ElInput, ElOption, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip, detailRowSpan, withDetailRows } from '../../utils/ui.js'

const props = defineProps({ tab: String, billingPresets: Array, reload: Function })
const emit = defineEmits(['toast', 'trace', 'copy'])

// 93d Grafana-style ranges
const taskRange = ref(createRelativeRange('30d', adminSession.timeZone))
const taskStatusFilter = ref('')
const taskPage = ref(1)
const taskPageSize = ref(10)

const canReadBilling = computed(() => hasAnyPerm(['finance', 'audit']))
const taskError = ref('')
const taskList = useControlPage(() => {
  taskError.value = ''
  const win = resolveTimeRange(taskRange.value, { timeZone: adminSession.timeZone })
  return controlApi.getBillingOpsPage('tasks', taskPage.value, taskPageSize.value, taskStatusFilter.value, { from: win.from, to: win.to })
}, error => { taskError.value = error.message || tr('任务加载失败，请重试。') })
const { items: tasks, total: taskTotal } = taskList

// Task Attempts modal
const attemptsDialog = ref(null)
const attemptsTarget = ref('')
const attemptsRows = ref([])
const attemptsLoading = ref(false)
const attemptsError = ref('')
const releasing = ref(false)
const releaseReview = ref(null)
const taskRows = computed(() => withDetailRows(
  tasks.value,
  task => task.submissionRequestId || task.id,
  task => releaseReview.value && releaseReview.value.requestId === task.submissionRequestId && hasPerm('operations'),
))
const taskSpan = detailRowSpan(7)
let attemptsRevision = 0
let active = true
onBeforeUnmount(() => { active = false; ++attemptsRevision })
watch([() => props.tab, () => adminSession.mode, () => adminSession.userId, () => hasPerm('operations')], () => {
  ++attemptsRevision
  attemptsDialog.value?.close()
  releaseReview.value = null
}, { flush: 'sync' })
watch(tasks, () => { releaseReview.value = null })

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
  get unknown() { return tr('状态未知') },
  get expired() { return tr('已过期') },
  get succeeded() { return tr('已成功') },
  get failed() { return tr('已失败') },
  get canceled() { return tr('已取消') },
  get cancelled() { return tr('已取消') },
  get review() { return tr('待复核') },
  get rejected() { return tr('已拒绝') },
}
const taskStatuses = Object.keys(taskLabels).filter(status => status !== 'rejected')

function attemptResult(row) {
  const outcome = row.outcome || row.status
  if (outcome === 'awaiting_response') return tr('等待上游响应')
  return taskLabels[outcome] || outcome || '—'
}

function providerStatus(row) {
  const status = row.provider_status ?? row.providerStatus
  return status === -1 || status === '-1' ? '—' : status ?? '—'
}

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

const batchEndpoint = computed(() => batchDetail.value?.endpointId ?? batchDetail.value?.endpoint_id)
const batchStatus = computed(() => {
  const row = batchDetail.value
  const meterStatus = row?.meterStatus ?? row?.meter_status
  if (meterStatus) return meterLabel({ meterStatus })
  return taskLabels[row?.status] || row?.status
})

async function openTaskAttempts(task) {
  const revision = ++attemptsRevision
  const reqId = task.submissionRequestId || task.id
  attemptsTarget.value = reqId
  attemptsRows.value = []
  attemptsError.value = ''
  attemptsLoading.value = true
  if (!attemptsDialog.value?.open) attemptsDialog.value?.showModal()
  try {
    const res = await controlApi.getTaskAttempts(reqId)
    if (revision !== attemptsRevision) return
    attemptsRows.value = Array.isArray(res) ? res : (res?.items || [])
  } catch (e) {
    if (revision === attemptsRevision) attemptsError.value = e.message || tr('任务加载失败，请重试。')
  } finally {
    if (revision === attemptsRevision) attemptsLoading.value = false
  }
}

function canRelease(task) {
  return hasPerm('operations') && task?.submissionRequestId && task.concurrencyHeld === true &&
    task.concurrencyReleasable === true && !task.concurrencyReleased
}

function reviewSlot(task, event) {
  if (!canRelease(task) || releasing.value) return
  releaseReview.value = { requestId: task.submissionRequestId, reason: '' }
  const row = event?.currentTarget?.closest('tr')
  nextTick(() => row?.nextElementSibling?.querySelector('textarea')?.focus())
}

async function releaseTaskSlot(task) {
  const review = releaseReview.value
  const requestId = task?.submissionRequestId
  if (!requestId || review?.requestId !== requestId || !review.reason.trim() || !tasks.value.includes(task) ||
      !canRelease(task) || releasing.value || !active) return
  releasing.value = true
  try {
    await controlApi.releaseTaskConcurrency(requestId, review.reason.trim())
    if (releaseReview.value === review) emit('toast', tr('已释放任务 {0} 的持久并发占位', requestId))
  } catch (e) {
    if (releaseReview.value === review) emit('toast', tr('释放结果待核对，请查看最新任务状态。{0}', e.message), 'danger')
  } finally {
    if (active && releaseReview.value === review) {
      releaseReview.value = null
      await props.reload()
    }
    releasing.value = false
  }
}

async function queryBatch() {
  const id = batchId.value
  if (!id || batchBusy.value || !canReadBilling.value) return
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
        <ElSelect
          v-model="taskStatusFilter"
          style="width: 196px"
          popper-class="zw-select-popper"
          :empty-values="[null, undefined]"
          :placeholder="tr('全部状态')"
          :aria-label="tr('任务状态')"
        >
          <ElOption value="" :label="tr('全部状态')" />
          <ElOption
            v-for="status in taskStatuses"
            :key="status"
            :value="status"
            :label="status === 'canceled' || status === 'cancelled' ? `${taskLabels[status]} (${status})` : taskLabels[status]"
          />
        </ElSelect>
        <ElButton class="btn btn-primary btn-sm" @click="applyTaskRange">{{ tr('查询') }}</ElButton>
      </div>
    </div>
    <div class="table-wrap">
      <ElTable class="zw-table tasks-table" table-layout="auto" :data="taskRows" row-key="key" :span-method="taskSpan">
        <template #empty>
          <span :role="taskError ? 'alert' : 'status'">{{ taskError || (taskList.loading.value ? tr('加载中…') : tr('暂无异步任务。')) }}</span>
        </template>
        <ElTableColumn :label="tr('任务 ID / Request ID')">
          <template #default="{ row: { item: t, detail } }">
            <form v-if="detail" class="task-release" @submit.prevent="releaseTaskSlot(t)">
              <label class="field">
                {{ tr('释放任务 {0} 的持久并发占位，请输入审计原因：', releaseReview.requestId) }}
                <ElInput v-model="releaseReview.reason" type="textarea" :rows="2" required maxlength="1000" :disabled="releasing" />
              </label>
              <span class="hint">{{ tr('释放并发名额不会取消上游任务，也不会释放冻结资金。') }}</span>
              <ElButton class="btn btn-sm" :disabled="releasing" @click="releaseReview = null">{{ tr('取消') }}</ElButton>
              <ElButton native-type="submit" class="btn btn-sm btn-danger" :disabled="releasing || !releaseReview.reason.trim()">{{ tr('确认释放并发名额') }}</ElButton>
            </form>
            <template v-else>
              <div class="id-row">
                <span class="mono id-ellipsis task-id-ell" style="font-weight: 600" :title="t.id">{{ t.id }}</span>
                <ElButton
                  class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                  :aria-label="tr('复制完整任务 ID：{0}', t.id)"
                  @click="emit('copy', t.id, tr('已复制任务 ID'))"
                >
                  <Copy :size="11" />
                </ElButton>
              </div>
              <ElTooltip
                v-if="t.submissionRequestId && hasPerm('audit')"
                :content="tr('点击跳转到全链路诊断：{0}', t.submissionRequestId)"
              >
                <button
                  class="link-btn mono task-trace id-sub" :aria-label="tr('全链路诊断 · {0}', t.submissionRequestId)"
                  type="button"
                  @click="emit('trace', t.submissionRequestId, t)"
                >
                  <span class="id-ellipsis task-id-ell">{{ t.submissionRequestId }}</span> {{ tr('全链路') }} <ArrowUpRight :size="14" aria-hidden="true" />
                </button>
              </ElTooltip>
              <div v-else class="mono id-sub id-ellipsis task-id-ell" :title="t.submissionRequestId">{{ t.submissionRequestId || '—' }}</div>
            </template>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('类型 / 接入模型')">
          <template #default="{ row: { item: t } }">
            <div><ElTag type="info" effect="light" size="small">{{ t.kind }}</ElTag></div>
            <div class="mono id-ellipsis endpoint-ell id-sub" :title="t.endpointId">{{ t.endpointId }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('任务状态')">
          <template #default="{ row: { item: t } }">
            <div style="white-space: nowrap">
              <ElTag :type="t.taskStatus === 'succeeded' ? 'success' : t.taskStatus === 'failed' ? 'danger' : 'warning'" effect="light" size="small">{{ taskLabels[t.taskStatus] || t.taskStatus }}</ElTag>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="canReadBilling ? tr('计量 / 并发状态') : tr('并发状态')">
          <template #default="{ row: { item: t } }">
            <div style="white-space: nowrap">
              <ElTag v-if="canReadBilling" type="info" effect="light" size="small">{{ meterLabel(t) }}</ElTag>
              <ElTag v-if="t.concurrencyReleased" type="success" effect="light" size="small" style="margin-left: 4px">{{ tr('名额已释放') }}</ElTag>
              <ElTag v-else-if="t.concurrencyHeld" type="warning" effect="light" size="small" style="margin-left: 4px">{{ tr('占位中') }}</ElTag>
              <span v-else-if="!canReadBilling">{{ tr('未占位') }}</span>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('重试次数')">
          <template #default="{ row: { item: t } }">
            <span class="num" style="white-space: nowrap">{{ t.submissionRetries ?? 0 }}</span>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('创建时间')">
          <template #default="{ row: { item: t } }">
            <span class="num" style="white-space: nowrap">{{ fmtTime(t.createdAtMs || t.createdAt) }}</span>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('操作')">
          <template #default="{ row: { item: t } }">
            <div style="white-space: nowrap">
              <div class="row-actions">
                <ElButton class="btn btn-sm" @click="openTaskAttempts(t)">
                  <History :size="13" /> <span>{{ tr('尝试历史') }}</span>
                </ElButton>
                <ElButton v-if="canRelease(t)" :disabled="releasing || !!releaseReview" class="btn btn-sm btn-danger" @click="reviewSlot(t, $event)">
                  <Unlock :size="13" :stroke-width="1.8" />
                  <span>{{ tr('释放并发') }}</span>
                </ElButton>
              </div>
            </div>
          </template>
        </ElTableColumn>
      </ElTable>
    </div>
    <PaginationBar v-model:page="taskPage" v-model:page-size="taskPageSize" :total="taskTotal" />
  </div>

  <!-- 7. Batch Detail & Recheck Tab -->
  <div v-else-if="tab === 'batches' && canReadBilling" class="card">
    <div class="card-header">
      <h2 style="display: inline-flex; align-items: center; gap: 6px"><Layers :size="15" /><span>{{ tr('批处理任务详情与补查') }}</span></h2>
    </div>
    <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
      <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
        <ElInput v-model="batchIdInput" class="mono" style="width: 300px" aria-label="Batch ID" :placeholder="tr('输入 Batch ID（如 batch_xxxx）')" @keydown.enter="queryBatch" />
        <ElButton class="btn btn-primary" :disabled="batchBusy || !batchId" @click="queryBatch">{{ tr('查询详情') }}</ElButton>
        <ElButton class="btn" :disabled="batchBusy || !hasPerm('finance') || !batchId" @click="triggerBatchRecheck">
          <RotateCw :size="13" /> <span>{{ tr('触发上游补查') }}</span>
        </ElButton>
      </div>
      <div v-if="batchIdInput.trim() && !batchId" role="alert">{{ tr('Batch ID 最多 72 个字符，只能包含英文字母、数字、连字符或下划线。') }}</div>
      <div v-if="batchDetail" class="sub-box">
        <div style="display: flex; gap: 10px; flex-wrap: wrap; align-items: center; margin-bottom: 10px">
          <span class="mono" style="font-weight: 600">{{ batchDetail.id || batchIdInput }}</span>
          <ElTag v-if="batchStatus" type="primary" effect="light" size="small">{{ batchStatus }}</ElTag>
          <ElTag v-if="batchEndpoint" type="info" effect="light" size="small" class="mono">{{ batchEndpoint }}</ElTag>
        </div>
        <pre class="code-block" style="margin: 0"><code>{{ JSON.stringify(batchDetail, null, 2) }}</code></pre>
      </div>
    </div>
  </div>

  <!-- Task Attempts Modal -->
  <EditorDialog ref="attemptsDialog" class="modal modal-lg">
    <div class="modal-inner">
      <div class="modal-header">
        <div>
          <h3>{{ tr('异步任务尝试历史') }}</h3>
          <div class="mono" style="font-size: 12px; color: var(--text-muted)">{{ attemptsTarget }}</div>
        </div>
        <ElButton :aria-label="tr('关闭')" class="btn btn-ghost btn-sm btn-icon" @click="attemptsDialog?.close()"><X :size="16" /></ElButton>
      </div>
      <div class="modal-body">
        <div v-if="attemptsLoading" class="empty-state">{{ tr('加载中…') }}</div>
        <ElAlert v-else-if="attemptsError" type="error" :closable="false" show-icon role="alert">{{ attemptsError }}</ElAlert>
        <div v-else class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="attemptsRows" :empty-text="tr('暂无尝试历史记录。')">
            <ElTableColumn :label="tr('序号')">
              <template #default="{ row: a, $index: idx }">
                <span class="num">{{ a.retry_number ?? a.retryNumber ?? idx }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn label="Attempt ID">
              <template #default="{ row: a }">
                <span class="mono">{{ a.attempt_id || a.attemptId || '—' }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('开始时间')">
              <template #default="{ row: a }">
                <span class="num">{{ fmtTime(a.started_at || a.startedAt) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('上游状态')">
              <template #default="{ row: a }">
                <span class="mono">{{ providerStatus(a) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('结果')">
              <template #default="{ row: a }"><ElTag type="info" effect="light" size="small">{{ attemptResult(a) }}</ElTag></template>
            </ElTableColumn>
            <ElTableColumn v-if="canReadBilling" :label="tr('上游说明')">
              <template #default="{ row: a }">
                <span style="font-size: 12px">{{ a.provider_message || a.providerMessage || '—' }}</span>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </div>
    </div>
  </EditorDialog>
</template>

<style scoped>
.id-ellipsis.task-id-ell { max-width: 175px; }
.task-trace, .task-release { display: flex; align-items: center; gap: 8px; }
.task-release { position: sticky; left: 0; max-width: min(740px, calc(100vw - 90px)); flex-wrap: wrap; white-space: normal; }
.task-release .field { flex: 1 0 100%; }
</style>
