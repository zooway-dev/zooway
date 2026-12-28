<script setup>
import { locale, tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Archive, Copy, Database, HardDrive, Play, RefreshCw, Trash2 } from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { formatBytes, shiftDateString } from '../utils/format.js'
import { cleanupCandidates, closedOnlineWeek, groupPartitionDays, repackStatusLabels as jobLabels } from '../utils/storage.js'
import RepackHistory from '../components/RepackHistory.vue'
import { ElAlert, ElButton, ElCheckbox, ElDatePicker, ElDisclosure, ElOption, ElSegmented, ElSelect, ElTable, ElTableColumn, ElTag, detailRowSpan, withDetailRows } from '../utils/ui.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['toast'])
const STORAGE_TABS = ['partitions', 'financial', 'repack']
const resolveStorageTab = raw => STORAGE_TABS.includes(raw) ? raw : 'partitions'
const inventory = ref(null)
const error = ref('')
const tab = ref(resolveStorageTab(props.initialFilter?.tab))
watch(() => props.initialFilter?.tab, next => { tab.value = resolveStorageTab(next) })
const storagePageMeta = computed(() => ({
  partitions: {
    title: tr('日分区与 ES 清理'),
    subtitle: tr('盘点 PostgreSQL 日分区与 Elasticsearch 索引，按数据类型与安全日期边界清理过期数据。'),
  },
  financial: {
    title: tr('财务周分区归档'),
    subtitle: tr('查看按 UTC 周一归集的财务账务周分区状态，执行已封账周期的归档操作。'),
  },
  repack: {
    title: tr('表空间重组'),
    subtitle: tr('核对磁盘余量与离线窗口条件，对已关闭在线周分区执行表空间整理并回看历史作业。'),
  },
}[tab.value]))
const loading = ref(false)
const action = ref('')
const busy = computed(() => loading.value || !!action.value)
const canOperate = computed(() => hasPerm('operations'))
const canFinance = computed(() => canOperate.value && hasPerm('finance'))
const days = computed(() => inventory.value ? groupPartitionDays(inventory.value.postgres) : [])
const es = computed(() => inventory.value?.elasticsearch)
const preflight = computed(() => inventory.value?.preflight)
const esAvailable = computed(() => es.value?.enabled && es.value.inventoryStatus !== 'unavailable')
const backendOptions = computed(() => [
  { value: 'pg', label: 'PostgreSQL' },
  { value: 'es', label: 'Elasticsearch', disabled: !esAvailable.value },
])
const modeOptions = computed(() => [
  { value: 'before', label: tr('早于指定日期（不含当天）') },
  { value: 'day', label: tr('仅指定当天') },
])

const familyNames = {
  get inference() { return tr('推理日志') },
  get archive() { return tr('归档清单与分片') },
  get audit() { return tr('追踪事件') },
  get requests() { return tr('请求摘要') },
  get 'billing-evidence'() { return tr('计费证据') },
  get nodes() { return tr('节点采样') },
  get 'customer-rates'() { return tr('客户限速') },
}
const protection = {
  get STORAGE_DAY_ACTIVE() { return tr('当日或未来数据') },
  get BILLING_EVIDENCE_IN_RETENTION() { return tr('计费凭证保留期内') },
  get STORAGE_FIXED_INDEX() { return tr('固定索引') },
  get STORAGE_LEGACY_MIXED_INDEX() { return tr('历史混合索引') },
  get STORAGE_AUDIT_PENDING() { return tr('审计尚未完成') },
}
const cleanup = reactive({ backend: 'pg', family: '', mode: 'before', date: '', confirm: false })
const families = computed(() => cleanup.backend === 'pg'
  ? ['inference', 'archive', 'audit', 'requests', 'billing-evidence', 'nodes']
  : ['inference', 'archive', 'audit', 'requests', 'customer-rates'])
const cleanupPayload = computed(() => ({
  backend: cleanup.backend, family: cleanup.family, [cleanup.mode]: cleanup.date, confirm: cleanup.confirm,
}))
const candidates = computed(() => inventory.value && cleanup.date && cleanup.family
  ? cleanupCandidates(inventory.value, cleanupPayload.value) : [])
const protectedRows = computed(() => candidates.value.filter(row => !row.canClean))
const canClean = computed(() => !busy.value && canOperate.value && (cleanup.backend === 'pg' || esAvailable.value)
  && candidates.value.length > 0 && !protectedRows.value.length)
const cleanupResult = ref(null)
const expandedDay = ref('')
const dayRows = computed(() => withDetailRows(days.value, day => day.day, day => expandedDay.value === day.day))
const daySpan = detailRowSpan(6)
const weekRows = computed(() => withDetailRows(
  inventory.value?.weeks || [],
  w => w.week,
  w => w.lastCheck.checkedAt && w.state !== 'detached',
))
const weekSpan = detailRowSpan(5)
watch(() => cleanup.backend, () => { cleanup.family = '' }, { flush: 'sync' })
watch(() => [cleanup.backend, cleanup.family, cleanup.mode, cleanup.date], () => {
  cleanup.confirm = false
  cleanupResult.value = null
}, { flush: 'sync' })

const confirmedWeek = ref('')
const repack = reactive({ week: '', acknowledge: false })
const repackWeeks = computed(() => inventory.value?.weeks.filter(row => closedOnlineWeek(row)) || [])
const selectedWeek = computed(() => repackWeeks.value.find(row => row.week === repack.week))
const diskUnknown = computed(() => preflight.value?.availableDiskBytes < 0)
const insufficient = computed(() => !diskUnknown.value && preflight.value?.availableDiskBytes < selectedWeek.value?.requiredExtraBytes)
const canRepack = computed(() => canFinance.value && !busy.value && selectedWeek.value
  && preflight.value.repackSupported && !preflight.value.activeJobId && !insufficient.value
  && (!diskUnknown.value || repack.acknowledge))
const activeJob = ref(null)
const stopped = ref(false)
let pollTimer
let revision = 0
let pollRevision = 0
const polling = ref(false)

function resetConfirmations() {
  cleanup.confirm = false
  confirmedWeek.value = ''
  repack.acknowledge = false
  stopped.value = false
}
watch(tab, resetConfirmations)
watch(() => repack.week, () => { repack.acknowledge = false }, { flush: 'sync' })

function setJob(job) {
  clearTimeout(pollTimer)
  if (!job?.id || !job.status || !Array.isArray(job.tables)) throw new Error(tr('重组任务缺少 id、status 或 tables'))
  activeJob.value = job
  stopped.value = false
  if (['queued', 'running', 'interrupted'].includes(job.status)) {
    preflight.value.activeJobId = job.id
    if (job.status !== 'interrupted') pollTimer = setTimeout(() => pollJob(job.id), 3000)
  } else if (preflight.value.activeJobId === job.id) {
    preflight.value.activeJobId = ''
  }
}

async function pollJob(id) {
  if (!canFinance.value) return
  const current = ++pollRevision
  polling.value = true
  clearTimeout(pollTimer)
  try {
    const job = await controlApi.getStorageRepackJob(id)
    if (current === pollRevision) setJob(job)
  } catch (e) {
    if (current === pollRevision) emit('toast', e.message, 'danger')
  } finally {
    if (current === pollRevision) polling.value = false
  }
}

async function loadInventory() {
  const current = ++revision
  const requestedLanguage = locale.value
  ++pollRevision
  polling.value = false
  clearTimeout(pollTimer)
  loading.value = true
  error.value = ''
  resetConfirmations()
  try {
    const data = await controlApi.getStorageInventory()
    if (current !== revision) return
    inventory.value = data
    if (requestedLanguage !== locale.value) refreshExplanations(locale.value)
    if (!selectedWeek.value) repack.week = repackWeeks.value[0]?.week || ''
    const activeId = data.preflight.activeJobId
    if (activeId && canFinance.value) await pollJob(activeId)
  } catch (e) {
    if (current !== revision) return
    inventory.value = null
    error.value = e.message || tr('读取存储盘点失败')
  } finally {
    if (current === revision) loading.value = false
  }
}

// Keep the inventory, operator confirmations and any active job polling intact.
// Only fetch translated availability messages when a reason is actually shown.
async function refreshExplanations(language) {
  const current = inventory.value
  if (!current || (!current.preflight.reason && !current.elasticsearch.detail)) return
  try {
    const next = await controlApi.getStorageInventory()
    if (locale.value !== language || inventory.value !== current) return
    if (!current.preflight.repackSupported && !next.preflight.repackSupported) {
      current.preflight.reason = next.preflight.reason
    }
    if (current.elasticsearch.inventoryStatus === 'unavailable' && next.elasticsearch.inventoryStatus === 'unavailable') {
      current.elasticsearch.detail = next.elasticsearch.detail
    }
  } catch (e) {
    if (locale.value === language && inventory.value === current) emit('toast', e.message, 'danger')
  }
}

async function runCleanup() {
  if (!canClean.value || !cleanup.confirm) return
  action.value = 'cleanup'
  cleanupResult.value = null
  const current = revision
  try {
    const result = await controlApi.cleanupStorage(cleanupPayload.value)
    if (current !== revision) return
    if (!Array.isArray(result?.objects) || result.releasedBytes == null) throw new Error(tr('清理响应缺少 objects 或 releasedBytes，请核对盘点结果'))
    cleanupResult.value = result
    emit('toast', tr('存储清理完成'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    // A failed request can still have removed earlier days. Refresh before offering another cleanup.
    action.value = ''
    if (current === revision) await loadInventory()
  }
}

async function runWeek(row, operation) {
  if (busy.value || !canFinance.value) return
  const confirm = confirmedWeek.value === row.week
  const drop = operation === 'drop'
  if (drop ? row.state !== 'detached' : !closedOnlineWeek(row)) return
  if (operation !== 'precheck' && !confirm) return
  if (operation === 'archive' && row.lastCheck.eligible !== true) return
  action.value = row.week
  const current = revision
  confirmedWeek.value = ''
  try {
    if (operation === 'precheck') {
      row.lastCheck = {}
      row.lastCheck = await controlApi.precheckFinancialWeek(row.week)
    } else {
      const result = drop
        ? await controlApi.dropDetachedFinancialWeek(row.week, confirm)
        : await controlApi.archiveFinancialWeek(row.week, confirm)
      if (current !== revision) return
      if (result?.releasedBytes == null || (drop ? !Array.isArray(result.removed) : result.state !== 'detached')) {
        throw new Error(tr('财务周操作响应不完整，请刷新盘点核对状态'))
      }
      emit('toast', drop ? tr('已删除离线分区，释放 ') + formatBytes(result.releasedBytes) : tr('已卸挂归档，原表仍占用空间'))
      await loadInventory()
    }
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    action.value = ''
  }
}

async function runRepack(acknowledgeStop = false) {
  if (busy.value || !canFinance.value) return
  if (acknowledgeStop ? !stopped.value || activeJob.value?.status !== 'interrupted' : !canRepack.value) return
  action.value = 'repack'
  const current = ++pollRevision
  polling.value = false
  try {
    const job = acknowledgeStop
      ? await controlApi.acknowledgeRepackStop(activeJob.value.id, stopped.value)
      : await controlApi.startStorageRepack(repack.week, repack.acknowledge)
    if (current !== pollRevision) return
    setJob(job)
    emit('toast', acknowledgeStop ? tr('已确认原任务停止') : tr('已提交财务周重组任务'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    action.value = ''
    repack.acknowledge = false
    stopped.value = false
  }
}

async function copyCmd(text) {
  try {
    await navigator.clipboard.writeText(text)
    emit('toast', tr('手动命令已复制'))
  } catch {
    emit('toast', tr('复制失败'), 'warn')
  }
}

onMounted(loadInventory)
watch(locale, refreshExplanations)
watch([() => adminSession.mode, () => adminSession.userId], () => {
  inventory.value = activeJob.value = cleanupResult.value = null
  loadInventory()
})
onBeforeUnmount(() => {
  ++revision
  ++pollRevision
  clearTimeout(pollTimer)
})
</script>

<template>
  <div class="storage">
    <div class="page-head">
      <div>
        <h1>{{ storagePageMeta.title }}</h1>
        <p>{{ storagePageMeta.subtitle }}</p>
      </div>
      <ElButton class="btn" :disabled="busy" @click="loadInventory">
        <RefreshCw :size="14" :class="{ spin: loading }" /> {{ loading ? tr('读取中…') : tr('刷新盘点') }}
      </ElButton>
    </div>
    <ElAlert v-if="error" type="error" :closable="false" show-icon role="alert" class="u-mb-5">{{ error }}</ElAlert>
    <template v-if="inventory">
      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('PostgreSQL 日分区') }} <Database :size="15" /></div>
          <div class="kpi-value num">{{ tr('{0} 个', inventory.postgres.length) }}</div>
          <div class="kpi-sub">{{ tr('覆盖 {0} 个日期', days.length) }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('财务周') }} <Archive :size="15" /></div>
          <div class="kpi-value num">{{ tr('{0} 周', inventory.weeks.length) }}</div>
          <div class="kpi-sub">{{ tr('按 UTC 周一归集') }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('PostgreSQL 可用空间') }} <HardDrive :size="15" /></div>
          <div class="kpi-value num">{{ formatBytes(preflight.availableDiskBytes) }}</div>
          <div class="kpi-sub">{{ diskUnknown ? tr('未取得磁盘余量，重组前需人工核对') : tr('数据库所在磁盘') }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('Elasticsearch 可用空间') }}</div>
          <div class="kpi-value num">{{ !es.enabled ? tr('未启用') : esAvailable ? formatBytes(es.disk.availableDiskBytes) : tr('暂不可用') }}</div>
          <div v-if="esAvailable" class="kpi-sub">{{ tr('{0} 个索引 · 高水位 {1}', es.indices.length, es.disk.highWatermark || tr('未知')) }}</div>
          <div v-else class="kpi-sub">{{ es.enabled ? tr('清单读取失败') : tr('当前未配置 ES') }}</div>
        </div>
      </div>

      <template v-if="tab === 'partitions'">
        <section class="card cleanup">
          <div class="card-header">
            <div>
              <h2>{{ tr('按范围清理') }}</h2>
              <div class="sub">{{ tr('每次只清理一种数据。归档清单与分片一同处理。清理后无法恢复。') }}</div>
            </div>
            <ElTag type="warning" effect="light" size="small">{{ tr('需确认') }}</ElTag>
          </div>
          <div class="card-body stack">
            <div class="inputs form-grid">
              <div class="field"><label>{{ tr('存储') }}</label>
                <ElSegmented v-model="cleanup.backend" :options="backendOptions" :disabled="busy" :aria-label="tr('存储')" />
              </div>
              <div class="field field-family"><label>{{ tr('数据类型') }}</label>
                <ElSelect
                  v-model="cleanup.family"
                  :disabled="busy"
                  :placeholder="tr('请选择数据类型')"
                  :aria-label="tr('数据类型')"
                  clearable
                  value-on-clear=""
                  popper-class="zw-select-popper"
                >
                  <ElOption v-for="family in families" :key="family" :value="family" :label="familyNames[family]" />
                </ElSelect>
              </div>
              <div class="field"><label>{{ tr('范围') }}</label>
                <ElSegmented v-model="cleanup.mode" :options="modeOptions" :disabled="busy" :aria-label="tr('范围')" />
              </div>
              <div class="field field-date"><label>{{ cleanup.mode === 'day' ? tr('清理日期') : tr('截止日期') }}</label>
                <ElDatePicker v-model="cleanup.date" type="date" value-format="YYYY-MM-DD" :placeholder="tr('选择日期')" :disabled="busy" />
              </div>
            </div>
            <div v-if="cleanup.date && cleanup.family" class="sub" role="status">
              {{ tr('盘点匹配 {0} 个对象', candidates.length) }}
              <ElTag v-if="protectedRows.length" type="warning" effect="light" size="small">{{ tr('其中 {0} 个受保护，请缩小范围', protectedRows.length) }}</ElTag>
            </div>
            <div class="actions">
              <ElCheckbox v-model="cleanup.confirm" :disabled="!canClean">{{ tr('确认清理所选数据，操作不可恢复') }}</ElCheckbox>
              <ElButton class="btn btn-danger" :disabled="!canClean || !cleanup.confirm" @click="runCleanup">
                <Trash2 :size="14" /> {{ action === 'cleanup' ? tr('清理中…') : tr('执行清理') }}
              </ElButton>
            </div>
            <ElDisclosure
              v-if="cleanupResult"
              class="sub"
              :title="tr('已清理 {0} 个对象，释放 {1}', cleanupResult.objects.length, formatBytes(cleanupResult.releasedBytes))"
            >
              <div v-for="row in cleanupResult.objects" :key="row.name">{{ row.name }} · {{ row.day }} · {{ formatBytes(row.releasedBytes ?? row.bytes) }}</div>
            </ElDisclosure>
          </div>
        </section>

        <section class="card">
          <div class="card-header">
            <div>
              <h2>{{ tr('PostgreSQL 日分区') }}</h2>
              <div class="sub">{{ tr('按分区日期汇总。展开可查看物理表、时区和保护原因。') }}</div>
            </div>
            <ElTag type="info" effect="light" size="small">{{ tr('{0} 个分区 · {1} 个日期', inventory.postgres.length, days.length) }}</ElTag>
          </div>
          <div class="table-wrap">
            <ElTable class="zw-table" table-layout="auto" :data="dayRows" row-key="key"
              :span-method="daySpan" :empty-text="tr('暂无 PostgreSQL 日分区。')">
              <ElTableColumn :label="tr('日期')">
                <template #default="{ row: { item: day, detail } }">
                  <div v-if="detail" :id="'partition-' + day.day" class="detail">
                    <div v-for="p in day.members" :key="p.name" class="line">
                      <code>{{ p.name }}</code><span>{{ familyNames[p.family] || p.family }} · {{ p.zone === 'Z' ? 'UTC' : p.zone }}</span>
                      <span>{{ formatBytes(Number(p.tableBytes) + Number(p.indexBytes)) }}</span>
                      <span>{{ p.canClean ? tr('可清理') : protection[p.blockedBy] || p.blockedBy || tr('受保护') }}</span>
                    </div>
                  </div>
                  <span v-else class="mono">{{ day.day }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('分区数')">
                <template #default="{ row: { item: day } }">
                  <span class="num">{{ day.members.length }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('估算行数')">
                <template #default="{ row: { item: day } }">
                  <div class="num">
                    {{ day.rows < 0 ? '—' : day.rows.toLocaleString(locale) }}
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('含索引占用')">
                <template #default="{ row: { item: day } }">
                  <span class="num">{{ formatBytes(day.bytes) }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('受保护')">
                <template #default="{ row: { item: day } }">
                  <ElTag :type="day.protected ? 'warning' : 'success'" effect="light" size="small">{{ day.protected }} / {{ day.members.length }}</ElTag>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('明细')">
                <template #default="{ row: { item: day } }">
                  <ElButton class="btn btn-sm" :aria-expanded="expandedDay === day.day" :aria-controls="'partition-' + day.day" @click="expandedDay = expandedDay === day.day ? '' : day.day">{{ expandedDay === day.day ? tr('收起') : tr('展开') }}</ElButton>
                </template>
              </ElTableColumn>
            </ElTable>
          </div>
        </section>

        <section class="card">
          <div class="card-header"><h2>{{ tr('Elasticsearch 索引') }}</h2><ElTag v-if="esAvailable" type="info" effect="light" size="small">{{ tr('{0} 个', es.indices.length) }}</ElTag></div>
          <div v-if="!es.enabled" class="card-body sub">{{ tr('未配置 Elasticsearch。') }}</div>
          <div v-else-if="!esAvailable" class="card-body">
            <ElAlert type="warning" :closable="false" show-icon>{{ es.detail || tr('无法读取索引，请稍后重试。') }}</ElAlert>
          </div>
          <div v-else class="table-wrap">
            <ElTable class="zw-table" table-layout="auto" :data="es.indices" row-key="name" :empty-text="tr('暂无 Elasticsearch 索引。')">
              <ElTableColumn :label="tr('索引名')">
                <template #default="{ row: idx }">
                  <span class="mono">{{ idx.name }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('文档数')">
                <template #default="{ row: idx }">
                  <div class="num">
                    {{ idx.documents < 0 ? '—' : Number(idx.documents).toLocaleString(locale) }}
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('分片数')">
                <template #default="{ row: idx }">
                  <span class="num">{{ idx.totalShards }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('存储占用')">
                <template #default="{ row: idx }">
                  <span class="num">{{ formatBytes(idx.totalBytes) }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('清理状态')">
                <template #default="{ row: idx }">{{ idx.canClean ? tr('可清理') : protection[idx.blockedBy] || idx.blockedBy || tr('受保护') }}</template>
              </ElTableColumn>
            </ElTable>
          </div>
        </section>
      </template>

      <section v-else-if="tab === 'financial'" class="card">
        <div class="card-header">
          <div>
            <h2>{{ tr('财务周分区归档') }}</h2>
            <div class="sub">{{ tr('仅可归档已结束的在线周。先预检，再确认卸挂。卸挂后仍占用磁盘，核实外部备份后方可删除。') }}</div>
          </div>
        </div>
        <ElAlert v-if="!canFinance" type="warning" :closable="false" show-icon class="card-alert">{{ tr('财务周操作需要财务和运维两项权限。') }}</ElAlert>
        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="weekRows" row-key="key"
            :span-method="weekSpan" :empty-text="tr('暂无财务周分区。')">
            <ElTableColumn :label="tr('财务周（UTC）')">
              <template #default="{ row: { item: w, detail } }">
                <div v-if="detail" class="detail">
                  {{ tr('上次预检 {0}', fmtTime(w.lastCheck.checkedAt)) }}
                  <ElTag :type="w.lastCheck.eligible ? 'success' : 'danger'" effect="light" size="small">{{ w.lastCheck.eligible ? tr('可归档，提交时复核') : tr('暂不可归档') }}</ElTag>
                  <div v-for="reason in w.lastCheck.reasons" :key="reason.code">{{ reason.detail || reason.code }}</div>
                </div>
                <span v-else class="mono">{{ tr('{0} 至 {1}', w.week, shiftDateString(w.week, 6)) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('状态')">
              <template #default="{ row: { item: w } }">
                <ElTag :type="w.state === 'detached' ? 'warning' : 'primary'" effect="light" size="small">{{ w.state === 'current' ? tr('本周') : w.state === 'detached' ? tr('已卸挂') : tr('在线') }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('叶表')">
              <template #default="{ row: { item: w } }">
                <ElDisclosure :title="tr('{0} / {1} 张', w.leaves.filter(l => l.present).length, w.leaves.length)">
                  <div v-for="leaf in w.leaves" :key="leaf.name" class="leaf">
                    <code>{{ leaf.name }}</code>
                    <div class="sub">{{ !leaf.present ? tr('不存在') : leaf.attached ? tr('已挂接') : tr('已卸挂') }} · {{ formatBytes(Number(leaf.tableBytes) + Number(leaf.indexBytes)) }}</div>
                  </div>
                </ElDisclosure>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('含索引占用')">
              <template #default="{ row: { item: w } }">
                <span class="num">{{ formatBytes(w.totalBytes) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')">
              <template #default="{ row: { item: w } }">
                <div v-if="w.state === 'detached'" class="actions">
                  <template v-if="w.leaves.some(leaf => leaf.present)">
                    <ElCheckbox :model-value="confirmedWeek === w.week" :disabled="busy || !canFinance" @update:model-value="checked => { confirmedWeek = checked ? w.week : '' }">{{ tr('已核实外部备份') }}</ElCheckbox>
                    <ElButton class="btn btn-sm btn-danger" :disabled="busy || !canFinance || confirmedWeek !== w.week" @click="runWeek(w, 'drop')">{{ tr('永久删除') }}</ElButton>
                  </template>
                  <span v-else class="sub">{{ tr('离线表已删除') }}</span>
                </div>
                <div v-else-if="closedOnlineWeek(w)" class="actions">
                  <ElButton class="btn btn-sm" :disabled="busy || !canFinance" @click="runWeek(w, 'precheck')">{{ tr('预检') }}</ElButton>
                  <ElCheckbox v-if="w.lastCheck.eligible" :model-value="confirmedWeek === w.week" :disabled="busy || !canFinance" @update:model-value="checked => { confirmedWeek = checked ? w.week : '' }">{{ tr('确认卸挂') }}</ElCheckbox>
                  <ElButton class="btn btn-sm btn-primary" :disabled="busy || !canFinance || !w.lastCheck.eligible || confirmedWeek !== w.week" @click="runWeek(w, 'archive')">{{ tr('卸挂归档') }}</ElButton>
                </div>
                <span v-else class="sub">{{ w.leaves.every(l => l.attached) ? tr('财务周未结束') : tr('请核对叶表挂接状态') }}</span>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </section>

      <section v-else class="card">
        <div class="card-header">
          <div>
            <h2>{{ tr('在线表空间重组 (pg_repack)') }}</h2>
            <div class="sub">{{ tr('选择已结束的在线财务周。系统逐表重组，按最大叶表含索引大小的两倍预估额外空间。') }}</div>
          </div>
          <ElTag :type="preflight.repackSupported ? 'success' : 'warning'" effect="light" size="small">{{ preflight.repackSupported ? tr('支持在线重组') : tr('暂不支持在线重组') }}</ElTag>
        </div>
        <div class="card-body stack">
          <ElAlert v-if="!canFinance" type="warning" :closable="false" show-icon>{{ tr('重组与任务查询需要财务和运维两项权限。') }}</ElAlert>
          <ElAlert v-if="!preflight.repackSupported" type="warning" :closable="false" show-icon role="status">{{ preflight.reason || tr('重组环境不可用，请联系运维人员。') }}</ElAlert>
          <div v-if="preflight.activeJobId && canFinance" class="sub">{{ tr('当前占用任务') }} <code>{{ preflight.activeJobId }}</code></div>
          <div class="actions">
            <div class="field field-week">
              <label for="storage-week">{{ tr('财务周') }}</label>
              <ElSelect
                id="storage-week"
                v-model="repack.week"
                class="week-select"
                :disabled="busy || !repackWeeks.length"
                :placeholder="tr('暂无可重组财务周')"
                :aria-label="tr('财务周')"
                popper-class="zw-select-popper"
              >
                <ElOption
                  v-for="w in repackWeeks"
                  :key="w.week"
                  :value="w.week"
                  :label="tr('{0} 至 {1}', w.week, shiftDateString(w.week, 6))"
                />
              </ElSelect>
              <span class="field-focus-tip">{{ tr('按 UTC 周界统计') }}</span>
            </div>
            <span v-if="selectedWeek">{{ tr('预计额外空间') }} <strong>{{ formatBytes(selectedWeek.requiredExtraBytes) }}</strong></span>
            <span>{{ tr('磁盘可用') }} <strong>{{ formatBytes(preflight.availableDiskBytes) }}</strong></span>
          </div>
          <ElAlert v-if="insufficient" type="error" :closable="false" show-icon>{{ tr('剩余磁盘空间不足，不能提交重组。') }}</ElAlert>
          <ElCheckbox v-if="diskUnknown && preflight.repackSupported && selectedWeek" v-model="repack.acknowledge" :disabled="busy || !canFinance">
            {{ tr('无法自动获取磁盘余量，我已核实有足够额外空间') }}
          </ElCheckbox>
          <div class="actions">
            <ElButton class="btn btn-primary" :disabled="!canRepack" @click="runRepack()">
              <Play :size="14" /> {{ tr('发起表空间重组') }}
            </ElButton>
            <span class="sub">{{ tr('数据库扩展 {0} · 客户端 {1}', preflight.extensionVersion || tr('未检测到'), preflight.cliVersion || tr('未检测到')) }}</span>
          </div>
          <ElDisclosure v-if="selectedWeek && canFinance" :title="tr('查看本周 {0} 张叶表的手动命令', selectedWeek.leaves.length)">
            <div v-for="leaf in selectedWeek.leaves" :key="leaf.name" class="command">
              <code>{{ leaf.manualCommand }}</code>
              <ElButton class="btn btn-sm" @click="copyCmd(leaf.manualCommand)"><Copy :size="13" /> {{ tr('复制') }}</ElButton>
            </div>
          </ElDisclosure>
          <div v-if="activeJob && canFinance" class="detail stack">
            <div class="actions">
              <strong>{{ tr('任务 {0}', activeJob.id) }}</strong><ElTag type="info" effect="light" size="small">{{ jobLabels[activeJob.status] || activeJob.status }}</ElTag>
              <ElButton class="btn btn-sm" :disabled="busy || polling" :aria-busy="polling" @click="pollJob(activeJob.id)"><RefreshCw :size="12" /> {{ tr('刷新状态') }}</ElButton>
            </div>
            <div class="sub">{{ tr('财务周 {0} · 创建于 {1}', activeJob.week, fmtTime(activeJob.createdAt)) }}</div>
            <div v-if="activeJob.status === 'interrupted'" class="actions">
              <ElCheckbox v-model="stopped" :disabled="busy">{{ tr('已确认原节点的 pg_repack 进程退出') }}</ElCheckbox>
              <ElButton class="btn btn-sm btn-danger" :disabled="busy || !stopped" @click="runRepack(true)">{{ tr('确认中断停止') }}</ElButton>
            </div>
            <div v-for="part in activeJob.tables" :key="part.table" class="line">
              <code>{{ part.table }}</code>
              <span>{{ jobLabels[part.status] || part.status }}</span>
              <span>{{ formatBytes(part.beforeBytes) }} → {{ formatBytes(part.afterBytes) }}</span>
              <span v-if="part.detail">{{ part.detail }}</span>
            </div>
          </div>
        </div>
      </section>
      <RepackHistory v-if="tab === 'repack' && canFinance" :weeks="inventory.weeks" :active-job="activeJob" @copy="copyCmd" />
    </template>
  </div>
</template>

<style scoped>
.storage { min-width: 0; }
.card + .card { margin-top: var(--space-5); }
.stack { display: flex; flex-direction: column; gap: var(--space-5); }
.stack :deep(.el-alert) { margin: 0; }
.card-alert { margin: var(--space-4) var(--space-5) 0; width: auto; }
.inputs .field { font-size: var(--font-size-13); }
.inputs .field-family :deep(.el-select) { width: 196px; }
.inputs .field-date :deep(.el-date-editor) { width: 168px; --el-date-editor-width: 168px; }
.actions, .line, .command { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); }
.actions .field { margin: 0; }
.actions .el-select.week-select { width: 240px; max-width: 100%; }
.actions .btn { max-width: 100%; white-space: normal; overflow-wrap: anywhere; }
.detail.stack, .zw-table :deep(td:has(.detail)) { background: var(--surface-subtle); padding: var(--space-5); }
.line { justify-content: space-between; padding: var(--space-2) 0; }
.line code { min-width: min(340px, 100%); }
code, .detail { overflow-wrap: anywhere; }
.command, .leaf { margin-top: var(--space-3); }
.command code { min-width: 0; flex: 1; }
.leaf { max-width: 260px; white-space: normal; }
</style>
