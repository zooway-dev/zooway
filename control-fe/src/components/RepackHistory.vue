<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Copy, RefreshCw } from 'lucide-vue-next'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { useControlPage } from '../api/useControlPage.js'
import { locale, tr } from '../i18n/index.js'
import { buildDayWindow, formatBytes } from '../utils/format.js'
import { closedOnlineWeek, repackStatusLabels as labels } from '../utils/storage.js'
import { ElAlert, ElButton, ElDatePicker, ElDisclosure, ElOption, ElSelect, ElTable, ElTableColumn, detailRowSpan, withDetailRows } from '../utils/ui.js'

const props = defineProps({ weeks: Array, activeJob: Object })
defineEmits(['copy'])
const authorized = computed(() => hasPerm('operations') && hasPerm('finance'))
const week = ref('')
const status = ref('')
const dates = ref([])
const page = ref(1)
const size = ref(10)
const error = ref('')
const legacy = ref(null)
const selected = ref('')
const detail = ref(null)
const detailError = ref('')
let detailRevision = 0

// Only older Controls lacking the list route need the browser's previous ID cache.
// An authorization or transport failure must never reveal it.
function previousJobs() {
  const key = 'control.storage.repackJobIds'
  const current = props.activeJob?.id
  let ids = current ? [current] : []
  try {
    const saved = JSON.parse(localStorage.getItem(key) || '[]')
    if (Array.isArray(saved)) ids = [...new Set([...ids, ...saved.filter(id => typeof id === 'string' && id)])].slice(0, 12)
    if (current) localStorage.setItem(key, JSON.stringify(ids))
  } catch {}
  return ids.map(id => ({ id }))
}

const { items, total, loading, load } = useControlPage(async () => {
  if (!authorized.value) return { items: [], total: 0 }
  const window = dates.value?.length === 2 ? buildDayWindow(...dates.value, adminSession.timeZone) : {}
  if (window.days > 31) throw new Error(tr('时间查询窗口最长 31 天（当前 {0} 天），请缩小时间范围。', window.days))
  return controlApi.listStorageRepackJobs({ week: week.value, status: status.value, from: window.from, to: window.to,
    page: page.value, size: size.value })
}, cause => {
  if (adminSession.mode === 'live' && authorized.value && [404, 405].includes(cause.status)) legacy.value = previousJobs()
  else error.value = cause.message || tr('任务加载失败，请重试。')
})
const rows = computed(() => legacy.value ?? items.value)
const historyRows = computed(() => withDetailRows(rows.value, row => row.id, row => selected.value === row.id))
const historySpan = detailRowSpan(5)
const commands = computed(() => {
  const current = props.weeks?.find(row => row.week === detail.value?.week)
  if (!current || !closedOnlineWeek(current)) return []
  return current.leaves.filter(leaf => detail.value.tables.some(part => part.table === leaf.name))
})

function closeDetail() {
  ++detailRevision
  selected.value = detailError.value = ''
  detail.value = null
}

function loadHistory() {
  closeDetail()
  items.value = []
  error.value = ''
  legacy.value = null
  return load()
}

// An older task can be inspected without replacing the running task's poller or stop confirmation.
async function openJob(id) {
  closeDetail()
  if (!authorized.value || !id) return
  const current = detailRevision
  selected.value = id
  try {
    const job = await controlApi.getStorageRepackJob(id)
    if (current !== detailRevision || !authorized.value) return
    if (job?.id !== id || !job.status || !Array.isArray(job.tables)) throw new Error(tr('重组任务缺少 id、status 或 tables'))
    detail.value = job
  } catch (cause) {
    if (current === detailRevision) detailError.value = cause.message || tr('任务加载失败，请重试。')
  }
}

watch([week, status, dates, size], () => { page.value = 1 }, { flush: 'sync' })
watch([week, status, dates, page, size], loadHistory)
// A running job may finish while the operator is inspecting an unrelated record.
watch([() => props.weeks, () => props.activeJob?.id, () => props.activeJob?.status], () => {
  if (legacy.value || error.value) loadHistory()
  else load()
})
watch(rows, current => {
  if (!selected.value) return
  const row = current.find(item => item.id === selected.value)
  if (!row) closeDetail()
  else if (detail.value && row.status && row.status !== detail.value.status) openJob(row.id)
})
watch(locale, () => { if (selected.value) openJob(selected.value) })
onMounted(loadHistory)
onBeforeUnmount(closeDetail)
</script>

<template>
  <section v-if="authorized" class="card">
    <div class="card-header">
      <h2>{{ tr('重组任务历史') }}</h2>
      <ElButton class="btn btn-sm" :disabled="loading" @click="loadHistory"><RefreshCw :size="13" /> {{ tr('刷新') }}</ElButton>
    </div>
    <div v-if="legacy" class="card-body">
      <ElAlert type="warning" :closable="false" show-icon>{{ tr('当前服务不支持历史列表，仅显示本机保存的任务号。') }}</ElAlert>
    </div>
    <div v-else class="card-body filters">
      <div class="field">
        <label>{{ tr('财务周') }}</label>
        <ElDatePicker v-model="week" type="date" value-format="YYYY-MM-DD" :disabled-date="date => date.getDay() !== 1"
          :placeholder="tr('选择周一')" :aria-label="tr('财务周（UTC）')" clearable />
        <span class="field-focus-tip">{{ tr('按 UTC 周界统计') }}</span>
      </div>
      <div class="field">
        <label>{{ tr('状态') }}</label>
        <ElSelect v-model="status" clearable value-on-clear="" :placeholder="tr('全部状态')" :aria-label="tr('状态')" popper-class="zw-select-popper">
          <ElOption v-for="key in Object.keys(labels)" :key="key" :label="labels[key]" :value="key" />
        </ElSelect>
      </div>
      <div class="field">
        <label>{{ tr('创建时间') }}</label>
        <ElDatePicker v-model="dates" type="daterange" value-format="YYYY-MM-DD" clearable :aria-label="tr('创建时间')"
          :start-placeholder="tr('起始日期')" :end-placeholder="tr('结束日期')" />
      </div>
    </div>
    <div v-if="error" class="card-body">
      <ElAlert type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
    </div>
    <div v-else-if="loading && !rows.length" class="card-body sub" role="status">{{ tr('读取中…') }}</div>
    <div v-else-if="!rows.length" class="card-body empty-state">{{ tr('没有符合条件的重组任务。') }}</div>
    <div v-else class="table-wrap">
      <ElTable class="zw-table" table-layout="auto" :data="historyRows" row-key="key" :span-method="historySpan">
        <ElTableColumn :label="tr('创建时间')">
          <template #default="{ row: { item: row, detail: expanded } }">
            <div v-if="expanded" :id="'repack-' + row.id" class="job-detail">
              <ElAlert v-if="detailError" type="error" :closable="false" show-icon role="alert">{{ detailError }}</ElAlert>
              <div v-else-if="!detail" class="sub" role="status">{{ tr('读取中…') }}</div>
              <template v-else>
                <strong>{{ labels[detail.status] || detail.status }}</strong> · {{ tr('财务周 {0} · 创建于 {1}', detail.week, fmtTime(detail.createdAt)) }}
                <div v-for="part in detail.tables" :key="part.table" class="result">
                  <code>{{ part.table }}</code>
                  <span>{{ labels[part.status] || part.status }}</span>
                  <span>{{ formatBytes(part.beforeBytes) }} → {{ formatBytes(part.afterBytes) }}</span>
                  <span v-if="part.detail">{{ part.detail }}</span>
                </div>
                <ElDisclosure v-if="commands.length" class="repack-commands" :title="tr('查看本周 {0} 张叶表的手动命令', commands.length)">
                  <div v-for="leaf in commands" :key="leaf.name" class="result">
                    <code>{{ leaf.manualCommand }}</code>
                    <ElButton class="btn btn-sm" @click="$emit('copy', leaf.manualCommand)"><Copy :size="13" /> {{ tr('复制') }}</ElButton>
                  </div>
                </ElDisclosure>
              </template>
            </div>
            <span v-else>{{ fmtTime(row.createdAt) }}</span>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('财务周（UTC）')">
          <template #default="{ row: { item: row } }">{{ row.week || '—' }}</template>
        </ElTableColumn>
        <ElTableColumn :label="tr('状态')">
          <template #default="{ row: { item: row } }">{{ labels[row.status] || '—' }}</template>
        </ElTableColumn>
        <ElTableColumn :label="tr('任务 ID')">
          <template #default="{ row: { item: row } }">
            <span class="mono job-id">{{ row.id }}</span>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('明细')">
          <template #default="{ row: { item: row } }">
            <ElButton class="btn btn-sm" :aria-expanded="selected === row.id" :aria-controls="'repack-' + row.id"
              @click="selected === row.id ? closeDetail() : openJob(row.id)">{{ selected === row.id ? tr('收起') : tr('查看详情') }}</ElButton>
          </template>
        </ElTableColumn>
      </ElTable>
    </div>
    <PaginationBar v-if="!legacy && !error && (total > 10 || page > 1)" v-model:page="page" v-model:page-size="size" :total="total" />
  </section>
</template>

<style scoped>
.filters, .result { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3) var(--space-5); }
.filters .field { margin: 0; flex: 0 0 auto; }
.filters :deep(.el-select) { width: 196px; }
.filters :deep(.el-date-editor--date) { width: 160px; }
.filters :deep(.el-date-editor--daterange) { width: 256px; }
.job-id, .job-detail, .result code { white-space: normal; overflow-wrap: anywhere; }
.zw-table :deep(td:has(.job-detail)) { background: var(--surface-subtle); }
.result, .repack-commands { margin-top: var(--space-3); }
</style>
