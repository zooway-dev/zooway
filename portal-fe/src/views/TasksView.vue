<script setup>
import { ElAlert, ElButton, ElOption, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import { tr, useMessage } from '../i18n/index.js'
import { computed, ref, watch } from 'vue'
import { RefreshCw } from 'lucide-vue-next'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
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
const scope = ref('own')
const summary = ref([])
const kindFilter = ref('')
const page = ref(1)
const pageSize = ref(10)

let loadRevision = 0
async function load() {
  const revision = ++loadRevision
  tasks.value = []
  summary.value = []
  total.value = 0
  supported.value = true
  if (!windowValid.value) {
    loading.value = false
    error.value = () => tr('任务查询跨度需在 1 到 93 个自然日内')
    return
  }
  error.value = ''
  loading.value = true
  try {
    const res = await portalApi.listTeamTasks(props.team.id, {
      page: page.value,
      size: pageSize.value,
      kind: kindFilter.value,
      scope: scope.value,
      from: windowSpec.value.from,
      to: windowSpec.value.to,
    })
    if (revision !== loadRevision) return
    supported.value = res.supported
    tasks.value = res.items || []
    summary.value = res.summary || []
    total.value = res.total || 0
  } catch (e) {
    if (revision === loadRevision) error.value = e.message || (() => tr('加载异步任务失败'))
  } finally {
    if (revision === loadRevision) loading.value = false
  }
}

function onRangeChange() {
  if (page.value === 1) load()
  else page.value = 1
}

const kindLabels = {
  get media() { return tr('异步媒体') },
  get media_batch() { return tr('媒体批次') },
  get batch() { return tr('文件批处理') },
}

const taskStatusLabels = {
  get pending_submission() { return tr('提交中') },
  get executing() { return tr('执行中') },
  get partial_failure() { return tr('部分失败') },
  get expired() { return tr('已过期') },
  get unknown() { return tr('未知') },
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
  if (status === 'succeeded' || status === 'metered' || status === 'collected') return 'success'
  if (status === 'accepted' || status === 'queued' || status === 'running' || status === 'pending' || status === 'retry_pending') return 'warning'
  if (status === 'failed' || status === 'rejected' || status === 'acceptance_unknown' || status === 'review') return 'danger'
  return 'info'
}

const filters = [() => props.team.id, () => session.mode, () => session.user?.id, () => session.authRevision, scope, kindFilter, pageSize]
watch(filters, () => { page.value = 1 })
watch([...filters, page], load, { immediate: true })
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ tr('异步任务中心') }}</h1>
        <p>{{ tr('集中跟踪团队提交的图片/视频异步生成、媒体批次与 Kimi 文件 Batch 的受理、补偿重试与计量进度（时区：{0}）。', [tz]) }}</p>
      </div>
      <div class="filter-bar">
        <TimeRangePicker
          v-model="timeRange"
          align="left"
          :presets="taskPresets"
          :time-zone="tz"
          :max-days="93"
          @change="onRangeChange"
        />
        <ElSelect v-model="scope" :aria-label="tr('任务范围')">
          <ElOption value="own" :label="tr('我的任务')" />
          <ElOption value="team" :label="tr('团队任务')" />
        </ElSelect>
        <ElSelect :empty-values="[null, undefined]" v-model="kindFilter" :aria-label="tr('任务类型筛选')">
          <ElOption value="" :label="tr('全部任务类型')" />
          <ElOption value="media" :label="tr('异步媒体')" />
          <ElOption value="media_batch" :label="tr('媒体批次')" />
          <ElOption value="batch" :label="tr('文件批处理')" />
        </ElSelect>
        <ElButton class="btn" @click="load" :disabled="loading || !windowValid">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>
    </div>

    <ElAlert :closable="false" show-icon type="warning" v-if="!supported" style="margin-bottom: 16px"> {{ tr('当前后端暂未开放门户异步任务查询接口。') }} </ElAlert>
    <ElAlert :closable="false" show-icon type="error" v-if="error" style="margin-bottom: 16px">{{ error }}</ElAlert>

    <div class="card">
      <div v-if="scope === 'own' && supported && !loading && !error" class="card-header">
        <div class="filter-bar">
          <strong>{{ tr('我的任务共 {0} 项', [total]) }}</strong>
          <ElTag size="small" v-for="row in summary" :key="row.status" :type="badgeFor(row.status)">
            {{ taskStatusLabels[row.status] || row.status }} {{ row.tasks }}
          </ElTag>
        </div>
      </div>
      <div class="table-wrap">
        <ElTable class="zw-table tasks-table" table-layout="auto" :data="tasks" row-key="id">
          <ElTableColumn :label="tr('任务 ID / Request ID')">
            <template #default="{ row: t }">
              <ElTooltip :content="t.id"><div class="mono id-ellipsis" style="font-weight: 600">{{ t.id }}</div></ElTooltip>
              <ElTooltip v-if="t.requestId" :content="tr('查看推理日志与归档原件：{0}', [t.requestId])">
                <ElButton
                  link class="link-btn mono id-ellipsis" style="font-size: 12px"
                @click="emit('inspect-inference', t.requestId, { model: t.publicModel, from: windowSpec.from, to: windowSpec.to })">
                  {{ t.requestId }}
                </ElButton>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('类型与协议')">
            <template #default="{ row: t }">
              <div style="white-space: nowrap">
                <ElTag size="small" type="info">{{ kindLabels[t.kind] || t.kind }}</ElTag>
                <div class="mono" style="margin-top: 3px; color: var(--text-muted); font-size: 12px">{{ t.api }}</div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('模型')">
            <template #default="{ row: t }"><div class="mono"><ElTooltip :content="t.publicModel"><span class="model-ellipsis">{{ t.publicModel }}</span></ElTooltip></div></template>
          </ElTableColumn>
          <ElTableColumn>
            <template #header>
              <span style="display: inline-flex; align-items: center; gap: 4px">
                <span>{{ tr('任务 / 计量状态') }}</span>
                <ContextTip
                  v-if="!team.internalUse"
                  :title="tr('异步任务如何完成计费与解冻？')"
                  :summary="tr('异步视频/图片或批处理任务提交时会按上限预扣钱包余额；后台轮询拿到上游终态后自动按实际产出（秒数/张数/行数）结算扣款并退回差额。')"
                />
              </span>
            </template>
            <template #default="{ row: t }">
              <div style="display: flex; flex-wrap: wrap; gap: 5px">
                <ElTag size="small" :type="badgeFor(t.taskStatus)">{{ taskStatusLabels[t.taskStatus] || t.taskStatus || tr('未知') }}</ElTag>
                <ElTag size="small" :type="badgeFor(t.meterStatus)">{{ meterLabel(t) }}</ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('说明')">
            <template #default="{ row: t }"><div class="task-summary-cell">{{ t.summary || '—' }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('提交时间')">
            <template #default="{ row: t }"><div class="num" style="white-space: nowrap">{{ formatTime(t.createdAt) }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('关联')">
            <template #default="{ row: t }">
              <div style="white-space: nowrap">
                <ElButton class="btn btn-sm"
                  @click="emit('navigate', 'billing', { requestId: t.requestId, model: t.publicModel, from: windowSpec.from, to: windowSpec.to })">{{ team.internalUse ? tr('用量明细') : tr('看账单') }}</ElButton>
              </div>
            </template>
          </ElTableColumn>
          <template #empty>{{ tr('选定区间内暂无异步任务记录。') }}</template>
        </ElTable>
      </div>
      <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="total" />
    </div>
  </div>
</template>

<style scoped>
.filter-bar { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.page-head .filter-bar { flex: 0 1 632px; }
.page-head .filter-bar .el-select { flex: 1 1 130px; }
.field-inline { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; color: var(--text-secondary); }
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
