<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Archive, Copy, Database, HardDrive, Play, RefreshCw, Trash2 } from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { formatBytes, shiftDateString } from '../utils/format.js'
import { cleanupCandidates, closedOnlineWeek, groupPartitionDays } from '../utils/storage.js'

const emit = defineEmits(['toast'])
const inventory = ref(null)
const error = ref('')
const tab = ref('partitions')
const loading = ref(false)
const action = ref('')
const busy = computed(() => loading.value || !!action.value)
const canOperate = computed(() => hasPerm('operations'))
const canFinance = computed(() => canOperate.value && hasPerm('finance'))
const days = computed(() => inventory.value ? groupPartitionDays(inventory.value.postgres) : [])
const es = computed(() => inventory.value?.elasticsearch)
const preflight = computed(() => inventory.value?.preflight)
const esAvailable = computed(() => es.value?.enabled && es.value.inventoryStatus !== 'unavailable')

const familyNames = { inference: '推理日志', archive: '归档清单与分片', audit: '追踪事件', requests: '请求摘要',
  'billing-evidence': '计费证据', nodes: '节点采样', 'customer-rates': '客户限速' }
const protection = { STORAGE_DAY_ACTIVE: '当日或未来数据', BILLING_EVIDENCE_IN_RETENTION: '计费凭证保留期内',
  STORAGE_FIXED_INDEX: '固定索引', STORAGE_LEGACY_MIXED_INDEX: '历史混合索引', STORAGE_AUDIT_PENDING: '审计尚未完成' }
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
const jobLabels = { queued: '排队中', running: '执行中', completed: '已完成', skipped_lock_timeout: '锁等待超时，已跳过',
  failed: '失败', interrupted: '执行中断' }
const historyKey = () => 'control.storage.repackJobIds' + (adminSession.mode === 'demo' ? '.demo' : '')
const history = ref(loadJobIds())
let pollTimer
let revision = 0
let pollRevision = 0

function loadJobIds() {
  try {
    const ids = JSON.parse(localStorage.getItem(historyKey()) || '[]')
    return Array.isArray(ids) ? ids.slice(0, 12) : []
  } catch {
    return []
  }
}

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
  if (!job?.id || !job.status || !Array.isArray(job.tables)) throw new Error('重组任务缺少 id、status 或 tables')
  activeJob.value = job
  stopped.value = false
  if (!history.value.includes(job.id)) {
    history.value = [job.id, ...history.value].slice(0, 12)
    try { localStorage.setItem(historyKey(), JSON.stringify(history.value)) } catch {}
  }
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
  clearTimeout(pollTimer)
  try {
    const job = await controlApi.getStorageRepackJob(id)
    if (current === pollRevision) setJob(job)
  } catch (e) {
    if (current === pollRevision) emit('toast', e.message, 'danger')
  }
}

async function loadInventory() {
  const current = ++revision
  ++pollRevision
  clearTimeout(pollTimer)
  loading.value = true
  error.value = ''
  resetConfirmations()
  try {
    const data = await controlApi.getStorageInventory()
    if (current !== revision) return
    inventory.value = data
    if (!selectedWeek.value) repack.week = repackWeeks.value[0]?.week || ''
    const activeId = data.preflight.activeJobId
    if (activeId && canFinance.value) await pollJob(activeId)
  } catch (e) {
    if (current !== revision) return
    inventory.value = null
    error.value = e.message || '读取存储盘点失败'
  } finally {
    if (current === revision) loading.value = false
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
    if (!Array.isArray(result?.objects) || result.releasedBytes == null) throw new Error('清理响应缺少 objects 或 releasedBytes，请核对盘点结果')
    cleanupResult.value = result
    emit('toast', '存储清理完成')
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
        throw new Error('财务周操作响应不完整，请刷新盘点核对状态')
      }
      emit('toast', drop ? '已删除离线分区，释放 ' + formatBytes(result.releasedBytes) : '已卸挂归档，原表仍占用空间')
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
  try {
    const job = acknowledgeStop
      ? await controlApi.acknowledgeRepackStop(activeJob.value.id, stopped.value)
      : await controlApi.startStorageRepack(repack.week, repack.acknowledge)
    if (current !== pollRevision) return
    setJob(job)
    emit('toast', acknowledgeStop ? '已确认原任务停止' : '已提交财务周重组任务')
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
    emit('toast', '手动命令已复制')
  } catch {
    emit('toast', '复制失败', 'warn')
  }
}

onMounted(loadInventory)
watch(() => adminSession.mode, () => {
  inventory.value = activeJob.value = cleanupResult.value = null
  history.value = loadJobIds()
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
        <h1>存储盘点与清理</h1>
        <p>查看日分区、财务周和存储余量。刷新只读取盘点结果。</p>
      </div>
      <button type="button" class="btn" :disabled="busy" @click="loadInventory">
        <RefreshCw :size="14" :class="{ spin: loading }" /> {{ loading ? '读取中…' : '刷新盘点' }}
      </button>
    </div>
    <div v-if="error" class="alert alert-danger" role="alert">{{ error }}</div>
    <template v-if="inventory">
      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-label">PostgreSQL 日分区 <Database :size="15" /></div>
          <div class="kpi-value num">{{ inventory.postgres.length }} 个</div>
          <div class="kpi-sub">覆盖 {{ days.length }} 个日期</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">财务周 <Archive :size="15" /></div>
          <div class="kpi-value num">{{ inventory.weeks.length }} 周</div>
          <div class="kpi-sub">按 UTC 周一归集</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">PostgreSQL 可用空间 <HardDrive :size="15" /></div>
          <div class="kpi-value num">{{ formatBytes(preflight.availableDiskBytes) }}</div>
          <div class="kpi-sub">{{ diskUnknown ? '未取得磁盘余量，重组前需人工核对' : '数据库所在磁盘' }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">Elasticsearch 可用空间</div>
          <div class="kpi-value num">{{ !es.enabled ? '未启用' : esAvailable ? formatBytes(es.disk.availableDiskBytes) : '暂不可用' }}</div>
          <div v-if="esAvailable" class="kpi-sub">{{ es.indices.length }} 个索引 · 高水位 {{ es.disk.highWatermark || '未知' }}</div>
          <div v-else class="kpi-sub">{{ es.enabled ? '清单读取失败' : '当前未配置 ES' }}</div>
        </div>
      </div>

      <div class="tabs">
        <button type="button" class="tab-btn" :class="{ active: tab === 'partitions' }" @click="tab = 'partitions'">日分区与 ES 清理</button>
        <button type="button" class="tab-btn" :class="{ active: tab === 'financial' }" @click="tab = 'financial'">财务周分区归档</button>
        <button type="button" class="tab-btn" :class="{ active: tab === 'repack' }" @click="tab = 'repack'">表空间重组 (Repack)</button>
      </div>

      <template v-if="tab === 'partitions'">
        <section class="card cleanup">
          <div class="card-header">
            <div>
              <h2>按范围清理</h2>
              <div class="sub">每次只清理一种数据。归档清单与分片一同处理。清理后无法恢复。</div>
            </div>
            <span class="badge badge-warn">需确认</span>
          </div>
          <div class="card-body stack">
            <div class="inputs">
              <label class="field">存储
                <select v-model="cleanup.backend" class="select" :disabled="busy">
                  <option value="pg">PostgreSQL</option>
                  <option value="es" :disabled="!esAvailable">Elasticsearch</option>
                </select>
              </label>
              <label class="field">数据类型
                <select v-model="cleanup.family" class="select" :disabled="busy">
                  <option value="">请选择数据类型</option>
                  <option v-for="family in families" :key="family" :value="family">{{ familyNames[family] }}</option>
                </select>
              </label>
              <label class="field">范围
                <select v-model="cleanup.mode" class="select" :disabled="busy">
                  <option value="before">早于指定日期（不含当天）</option>
                  <option value="day">仅指定当天</option>
                </select>
              </label>
              <label class="field">{{ cleanup.mode === 'day' ? '清理日期' : '截止日期' }}
                <input v-model="cleanup.date" type="date" class="input" :disabled="busy" />
              </label>
            </div>
            <div v-if="cleanup.date && cleanup.family" class="sub" role="status">
              盘点匹配 {{ candidates.length }} 个对象
              <span v-if="protectedRows.length" class="badge badge-warn">其中 {{ protectedRows.length }} 个受保护，请缩小范围</span>
            </div>
            <div class="actions">
              <label class="check"><input v-model="cleanup.confirm" type="checkbox" :disabled="!canClean" />确认清理所选数据，操作不可恢复</label>
              <button type="button" class="btn btn-danger" :disabled="!canClean || !cleanup.confirm" @click="runCleanup">
                <Trash2 :size="14" /> {{ action === 'cleanup' ? '清理中…' : '执行清理' }}
              </button>
            </div>
            <details v-if="cleanupResult" class="sub">
              <summary>已清理 {{ cleanupResult.objects.length }} 个对象，释放 {{ formatBytes(cleanupResult.releasedBytes) }}</summary>
              <div v-for="row in cleanupResult.objects" :key="row.name">{{ row.name }} · {{ row.day }} · {{ formatBytes(row.releasedBytes ?? row.bytes) }}</div>
            </details>
          </div>
        </section>

        <section class="card">
          <div class="card-header">
            <div>
              <h2>PostgreSQL 日分区</h2>
              <div class="sub">按分区日期汇总。展开可查看物理表、时区和保护原因。</div>
            </div>
            <span class="badge">{{ inventory.postgres.length }} 个分区 · {{ days.length }} 个日期</span>
          </div>
          <div class="table-wrap">
            <table class="data-table">
              <thead><tr><th>日期</th><th>分区数</th><th>估算行数</th><th>含索引占用</th><th>受保护</th><th>明细</th></tr></thead>
              <tbody>
                <template v-for="day in days" :key="day.day">
                  <tr>
                    <td class="mono">{{ day.day }}</td>
                    <td class="num">{{ day.members.length }}</td>
                    <td class="num">{{ day.rows < 0 ? '—' : day.rows.toLocaleString('zh-CN') }}</td>
                    <td class="num">{{ formatBytes(day.bytes) }}</td>
                    <td><span class="badge" :class="day.protected ? 'badge-warn' : 'badge-ok'">{{ day.protected }} / {{ day.members.length }}</span></td>
                    <td><button type="button" class="btn btn-sm" :aria-expanded="expandedDay === day.day" @click="expandedDay = expandedDay === day.day ? '' : day.day">{{ expandedDay === day.day ? '收起' : '展开' }}</button></td>
                  </tr>
                  <tr v-if="expandedDay === day.day">
                    <td colspan="6" class="detail">
                      <div v-for="p in day.members" :key="p.name" class="line">
                        <code>{{ p.name }}</code><span>{{ familyNames[p.family] || p.family }} · {{ p.zone === 'Z' ? 'UTC' : p.zone }}</span>
                        <span>{{ formatBytes(Number(p.tableBytes) + Number(p.indexBytes)) }}</span>
                        <span>{{ p.canClean ? '可清理' : protection[p.blockedBy] || p.blockedBy || '受保护' }}</span>
                      </div>
                    </td>
                  </tr>
                </template>
                <tr v-if="!days.length"><td colspan="6" class="empty-state">暂无 PostgreSQL 日分区。</td></tr>
              </tbody>
            </table>
          </div>
        </section>

        <section class="card">
          <div class="card-header"><h2>Elasticsearch 索引</h2><span v-if="esAvailable" class="badge">{{ es.indices.length }} 个</span></div>
          <div v-if="!es.enabled" class="card-body sub">未配置 Elasticsearch。</div>
          <div v-else-if="!esAvailable" class="card-body alert alert-warn">{{ es.detail || '无法读取索引，请稍后重试。' }}</div>
          <div v-else class="table-wrap">
            <table class="data-table">
              <thead><tr><th>索引名</th><th>文档数</th><th>分片数</th><th>存储占用</th><th>清理状态</th></tr></thead>
              <tbody>
                <tr v-for="idx in es.indices" :key="idx.name">
                  <td class="mono">{{ idx.name }}</td>
                  <td class="num">{{ idx.documents < 0 ? '—' : Number(idx.documents).toLocaleString('zh-CN') }}</td>
                  <td class="num">{{ idx.totalShards }}</td>
                  <td class="num">{{ formatBytes(idx.totalBytes) }}</td>
                  <td>{{ idx.canClean ? '可清理' : protection[idx.blockedBy] || idx.blockedBy || '受保护' }}</td>
                </tr>
                <tr v-if="!es.indices.length"><td colspan="5" class="empty-state">暂无 Elasticsearch 索引。</td></tr>
              </tbody>
            </table>
          </div>
        </section>
      </template>

      <section v-else-if="tab === 'financial'" class="card">
        <div class="card-header">
          <div>
            <h2>财务周分区归档</h2>
            <div class="sub">仅可归档已结束的在线周。先预检，再确认卸挂。卸挂后仍占用磁盘，核实外部备份后方可删除。</div>
          </div>
        </div>
        <div v-if="!canFinance" class="alert alert-warn">财务周操作需要财务和运维两项权限。</div>
        <div class="table-wrap">
          <table class="data-table">
            <thead><tr><th>财务周（UTC）</th><th>状态</th><th>叶表</th><th>含索引占用</th><th>操作</th></tr></thead>
            <tbody>
              <template v-for="w in inventory.weeks" :key="w.week">
                <tr>
                  <td class="mono">{{ w.week }} 至 {{ shiftDateString(w.week, 6) }}</td>
                  <td><span class="badge" :class="w.state === 'detached' ? 'badge-warn' : 'badge-info'">{{ w.state === 'current' ? '本周' : w.state === 'detached' ? '已卸挂' : '在线' }}</span></td>
                  <td>
                    <details>
                      <summary>{{ w.leaves.filter(l => l.present).length }} / {{ w.leaves.length }} 张</summary>
                      <div v-for="leaf in w.leaves" :key="leaf.name" class="leaf">
                        <code>{{ leaf.name }}</code>
                        <div class="sub">{{ !leaf.present ? '不存在' : leaf.attached ? '已挂接' : '已卸挂' }} · {{ formatBytes(Number(leaf.tableBytes) + Number(leaf.indexBytes)) }}</div>
                      </div>
                    </details>
                  </td>
                  <td class="num">{{ formatBytes(w.totalBytes) }}</td>
                  <td>
                    <div v-if="w.state === 'detached'" class="actions">
                      <template v-if="w.leaves.some(leaf => leaf.present)">
                        <label class="check"><input type="checkbox" :checked="confirmedWeek === w.week" :disabled="busy || !canFinance" @change="confirmedWeek = $event.target.checked ? w.week : ''" />已核实外部备份</label>
                        <button class="btn btn-sm btn-danger" type="button" :disabled="busy || !canFinance || confirmedWeek !== w.week" @click="runWeek(w, 'drop')">永久删除</button>
                      </template>
                      <span v-else class="sub">离线表已删除</span>
                    </div>
                    <div v-else-if="closedOnlineWeek(w)" class="actions">
                      <button class="btn btn-sm" type="button" :disabled="busy || !canFinance" @click="runWeek(w, 'precheck')">预检</button>
                      <label v-if="w.lastCheck.eligible" class="check"><input type="checkbox" :checked="confirmedWeek === w.week" :disabled="busy || !canFinance" @change="confirmedWeek = $event.target.checked ? w.week : ''" />确认卸挂</label>
                      <button class="btn btn-sm btn-primary" type="button" :disabled="busy || !canFinance || !w.lastCheck.eligible || confirmedWeek !== w.week" @click="runWeek(w, 'archive')">卸挂归档</button>
                    </div>
                    <span v-else class="sub">{{ w.leaves.every(l => l.attached) ? '财务周未结束' : '请核对叶表挂接状态' }}</span>
                  </td>
                </tr>
                <tr v-if="w.lastCheck.checkedAt && w.state !== 'detached'">
                  <td class="detail" colspan="5">
                    上次预检 {{ fmtTime(w.lastCheck.checkedAt) }}
                    <span class="badge" :class="w.lastCheck.eligible ? 'badge-ok' : 'badge-danger'">{{ w.lastCheck.eligible ? '可归档，提交时复核' : '暂不可归档' }}</span>
                    <div v-for="reason in w.lastCheck.reasons" :key="reason.code">{{ reason.detail || reason.code }}</div>
                  </td>
                </tr>
              </template>
              <tr v-if="!inventory.weeks.length"><td colspan="5" class="empty-state">暂无财务周分区。</td></tr>
            </tbody>
          </table>
        </div>
      </section>

      <section v-else class="card">
        <div class="card-header">
          <div>
            <h2>在线表空间重组 (pg_repack)</h2>
            <div class="sub">选择已结束的在线财务周。系统逐表重组，按最大叶表含索引大小的两倍预估额外空间。</div>
          </div>
          <span class="badge" :class="preflight.repackSupported ? 'badge-ok' : 'badge-warn'">{{ preflight.repackSupported ? '支持在线重组' : '暂不支持在线重组' }}</span>
        </div>
        <div class="card-body stack">
          <div v-if="!canFinance" class="alert alert-warn">重组与任务查询需要财务和运维两项权限。</div>
          <div v-if="!preflight.repackSupported" class="alert alert-warn" role="status">{{ preflight.reason || '重组环境不可用，请联系运维人员。' }}</div>
          <div v-if="preflight.activeJobId" class="sub">当前占用任务 <code>{{ preflight.activeJobId }}</code></div>
          <div class="actions">
            <label for="storage-week">财务周（UTC）</label>
            <select id="storage-week" v-model="repack.week" class="select" :disabled="busy || !repackWeeks.length">
              <option v-if="!repackWeeks.length" value="">暂无可重组财务周</option>
              <option v-for="w in repackWeeks" :key="w.week" :value="w.week">{{ w.week }} 至 {{ shiftDateString(w.week, 6) }}</option>
            </select>
            <span v-if="selectedWeek">预计额外空间 <strong>{{ formatBytes(selectedWeek.requiredExtraBytes) }}</strong></span>
            <span>磁盘可用 <strong>{{ formatBytes(preflight.availableDiskBytes) }}</strong></span>
          </div>
          <div v-if="insufficient" class="alert alert-danger">剩余磁盘空间不足，不能提交重组。</div>
          <label v-if="diskUnknown && preflight.repackSupported && selectedWeek" class="check">
            <input v-model="repack.acknowledge" type="checkbox" :disabled="busy || !canFinance" />
            无法自动获取磁盘余量，我已核实有足够额外空间
          </label>
          <div class="actions">
            <button type="button" class="btn btn-primary" :disabled="!canRepack" @click="runRepack()">
              <Play :size="14" /> 发起表空间重组
            </button>
            <span class="sub">数据库扩展 {{ preflight.extensionVersion || '未检测到' }} · 客户端 {{ preflight.cliVersion || '未检测到' }}</span>
          </div>
          <details v-if="selectedWeek && canFinance">
            <summary>查看本周 {{ selectedWeek.leaves.length }} 张叶表的手动命令</summary>
            <div v-for="leaf in selectedWeek.leaves" :key="leaf.name" class="command">
              <code>{{ leaf.manualCommand }}</code>
              <button type="button" class="btn btn-sm" @click="copyCmd(leaf.manualCommand)"><Copy :size="13" /> 复制</button>
            </div>
          </details>
          <div v-if="history.length && canFinance" class="actions">
            <span class="sub">本机历史任务</span>
            <button v-for="id in history" :key="id" type="button" class="btn btn-sm mono" :disabled="busy || (!!preflight.activeJobId && id !== preflight.activeJobId)" @click="pollJob(id)">{{ id }}</button>
          </div>
          <div v-if="activeJob && canFinance" class="detail stack">
            <div class="actions">
              <strong>任务 {{ activeJob.id }}</strong><span class="badge">{{ jobLabels[activeJob.status] || activeJob.status }}</span>
              <button type="button" class="btn btn-sm" :disabled="busy" @click="pollJob(activeJob.id)"><RefreshCw :size="12" /> 刷新状态</button>
            </div>
            <div class="sub">财务周 {{ activeJob.week }} · 创建于 {{ fmtTime(activeJob.createdAt) }}</div>
            <div v-if="activeJob.status === 'interrupted'" class="actions">
              <label class="check"><input v-model="stopped" type="checkbox" :disabled="busy" />已确认原节点的 pg_repack 进程退出</label>
              <button type="button" class="btn btn-sm btn-danger" :disabled="busy || !stopped" @click="runRepack(true)">确认中断停止</button>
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
    </template>
  </div>
</template>

<style scoped>
.storage { min-width: 0; }
.card + .card { margin-top: 16px; }
.stack { display: flex; flex-direction: column; gap: 14px; }
.stack .alert { margin: 0; }
.inputs { display: grid; gap: 12px; grid-template-columns: repeat(auto-fit, minmax(min(200px, 100%), 1fr)); }
.inputs .field { min-width: 0; margin: 0; font-size: 13px; }
.actions, .check, .line, .command { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.check { gap: 6px; font-size: 13px; cursor: pointer; }
.actions .select { width: auto; }
.actions .btn { max-width: 100%; white-space: normal; overflow-wrap: anywhere; }
.detail { background: var(--surface-subtle); padding: 14px; }
.line { justify-content: space-between; padding: 5px 0; }
.line code { min-width: min(340px, 100%); }
summary { cursor: pointer; color: var(--accent); }
code, .detail { overflow-wrap: anywhere; }
.command, .leaf { margin-top: 8px; }
.command code { min-width: 0; flex: 1; }
.leaf { max-width: 260px; white-space: normal; }
</style>
