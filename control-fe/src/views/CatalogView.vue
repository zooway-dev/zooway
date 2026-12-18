<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Activity, Compass, Pencil, Plus, RefreshCw, Search, Trash2, X } from 'lucide-vue-next'
import CatalogEditor from '../components/catalog/CatalogEditor.vue'
import ChannelImport from '../components/catalog/ChannelImport.vue'
import ChannelOperations from '../components/catalog/ChannelOperations.vue'
import { catalogEntityTabs, guestPriceHintMap, modelBadgesFor } from '../components/catalog/catalogOptions.js'
import PaginationBar from '../components/PaginationBar.vue'
import ProbeConfirmation from '../components/ProbeConfirmation.vue'
import CompatRules from '../components/CompatRules.vue'
import MediaProbeReport from '../components/MediaProbeReport.vue'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { mediaStatus, mergeProbeReceipt, probeSummary, supportedProbeProtocols } from '../utils/probe.js'
import { bailianLocation } from '../utils/bailian.js'
import { formatCredentialSummary, isEpochDate } from '../utils/format.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['navigate', 'inspect-trace', 'toast'])

const tab = ref(props.initialFilter.endpointId || props.initialFilter.tab === 'endpoints' ? 'endpoints' : 'publications')
const loading = ref(false)
const search = ref(props.initialFilter.endpointId || props.initialFilter.model || '')

const editor = ref(null)
const channelImport = ref(null)
const operations = ref(null)
const healthLoading = computed(() => operations.value?.healthLoading)

// 编辑、发现和导入共用已加载的目录选项，切换页签时保留非敏感表单状态。
const session = ref(0)
const canManage = computed(() => hasPerm('catalog'))
const emptyChoices = () => ({
  publications: [],
  endpoints: [],
  models: [],
  providers: [],
  vendors: [],
})

const data = ref(emptyChoices())
const deleting = new Set()
let disposed = false

// Endpoint Liveness & Protocol Field Compatibility Probe Modal
const probeDialog = ref(null)
const probeTarget = ref(null)
const probeProtocol = ref('openai-chat')
const probeLoading = ref(false)
const probeReport = ref(null)
const editingCompat = ref(false)
const probeMap = reactive({})
const probePlan = ref(null)
const probeFailure = ref('')
const checkingReceipt = ref(false)
const estimating = ref(false)
const probePending = computed(() => probeReport.value?.media && probeReport.value.state === 'processing')
let probeVersion = 0
let receiptTimer
let receiptVersion = 0

const isEntityTab = computed(() => catalogEntityTabs.has(tab.value))

const page = ref(1)
const pageSize = ref(10)

const counts = reactive({ publications: 0, endpoints: 0, models: 0, providers: 0, vendors: 0 })
const paged = ref([])
const total = ref(0)
let revision = 0

function forwardToast(...args) {
  emit('toast', ...args)
}

function guestModeBadge(p) {
  if (!p.guestVisible) return '仅签约可见'
  const info = guestPriceHintMap[p.guestPriceMode || 'NONE']
  return `游客:${info?.short || p.guestPriceMode}`
}

function modelLimits({ contextWindow, maxOutputTokens }) {
  const format = value => {
    const tokens = Number(value)
    if (value == null || value === '' || !Number.isInteger(tokens) || tokens < 0) return '—'
    return tokens > 0 && tokens % 1024 === 0 ? `${tokens / 1024}K` : String(tokens)
  }
  const context = format(contextWindow)
  const output = format(maxOutputTokens)
  return context === '—' && output === '—' ? '—' : `${context} / ${output}`
}

function conversionCount(raw) {
  if (!raw) return 0
  if (Array.isArray(raw)) return raw.length
  if (typeof raw === 'object') return Object.keys(raw).length
  return 0
}

async function deleteItem(kind, id) {
  const target = kind + '/' + id
  if (!canManage.value || deleting.has(target)) return
  if (!window.confirm(`确认逻辑下线/删除 ${kind} 条目「${id}」？引用未解除时后端会拒绝删除。`)) return
  deleting.add(target)
  const current = session.value
  try {
    await controlApi.deleteCatalog(kind, id)
    if (current !== session.value) return
    await loadAll()
    if (current === session.value) emit('toast', `已删除 ${id}`)
  } catch (e) {
    if (current === session.value) emit('toast', e.message, 'danger')
  } finally {
    if (current === session.value) deleting.delete(target)
  }
}

async function loadCounts(kinds = Object.keys(counts)) {
  if (disposed) return
  const current = session.value
  await Promise.all(kinds.map(async kind => {
    const result = await controlApi.listCatalog(kind, { page: 1, size: 1 }).catch(() => null)
    if (current === session.value && result) counts[kind] = result.total
  }))
}

async function loadPage() {
  if (disposed) return
  const current = ++revision
  const kind = tab.value
  loading.value = isEntityTab.value
  if (kind === 'health') return operations.value?.loadHealth()
  if (kind === 'prepaidBatch') return operations.value?.loadPrepaidBatchOptions()
  if (kind === 'import') return channelImport.value?.loadImportChoices()
  try {
    const result = await controlApi.listCatalog(kind, { q: search.value.trim(), page: page.value, size: pageSize.value })
    if (current !== revision) return
    paged.value = result.items
    total.value = result.total
    if (!search.value.trim()) counts[kind] = result.total
    if (kind === 'endpoints') {
      await Promise.all(result.items.map(async ep => {
        const previous = probeMap[ep.id]
        const pr = await controlApi.getEndpointProbe(ep.id).catch(() => null)
        if (current !== revision || previous !== probeMap[ep.id]) return
        probeMap[ep.id] = pr?.supported ? (pr.data || {}) : null
        if (probeTarget.value?.id === ep.id && !probeLoading.value && !editingCompat.value) probeReport.value = probeMap[ep.id]
      }))
    }
  } catch (e) {
    if (current === revision) { paged.value = []; total.value = 0; emit('toast', e.message, 'danger') }
  } finally {
    if (current === revision) loading.value = false
  }
}

async function loadAll() {
  const others = Object.keys(counts).filter(kind => kind !== tab.value || search.value.trim())
  await Promise.all([loadPage(), loadCounts(others)])
}

function closeProbe() {
  probeVersion++
  receiptVersion++
  clearTimeout(receiptTimer)
  estimating.value = false
  checkingReceipt.value = false
  probePlan.value = null
  probeFailure.value = ''
  editingCompat.value = false
  probeTarget.value = null
  probeReport.value = null
}

function openProbeModal(ep) {
  closeProbe()
  probeTarget.value = ep
  probeReport.value = probeMap[ep.id] || null
  probeProtocol.value = ep.protocols?.includes(probeReport.value?.protocol) ? probeReport.value.protocol : ep.protocols?.[0] || 'openai-chat'
  probeDialog.value?.showModal()
  if (probeReport.value?.media && probeReport.value.requestId) refreshReceipt(false)
}

function resetQuote() {
  probeVersion++
  probePlan.value = null
  probeFailure.value = ''
  estimating.value = false
}

async function previewProbe(publicModel) {
  if (!canManage.value || !supportedProbeProtocols.has(probeProtocol.value)) return
  if (!probeTarget.value || probeLoading.value || probePending.value || estimating.value || editingCompat.value) return
  const version = ++probeVersion
  const id = probeTarget.value.id
  const protocol = probeProtocol.value
  estimating.value = true
  probeFailure.value = ''
  probePlan.value = null
  try {
    const preview = await controlApi.estimateEndpointProbe(id, protocol, publicModel)
    if (version !== probeVersion) return
    if (preview?.estimate?.endpointId !== id || preview.estimate.protocol !== protocol) throw new Error('预估与当前接入点不一致，请重新读取。')
    probePlan.value = preview
  } catch (e) {
    if (version === probeVersion) probeFailure.value = e.message
  } finally {
    if (version === probeVersion) estimating.value = false
  }
}

async function executeProbe() {
  const estimate = probePlan.value?.estimate
  const id = probeTarget.value?.id
  const protocol = probeProtocol.value
  if (!canManage.value || !supportedProbeProtocols.has(protocol)) return
  if (!estimate || estimate.blocked || probeLoading.value || probePending.value || editingCompat.value ||
      estimate.endpointId !== id || estimate.protocol !== protocol) return
  const version = probeVersion
  const currentSession = session.value
  probePlan.value = null
  probeFailure.value = ''
  probeLoading.value = true
  receiptVersion++
  clearTimeout(receiptTimer)
  checkingReceipt.value = false
  try {
    const res = await controlApi.runEndpointProbe(id, protocol, estimate)
    if (currentSession !== session.value) return
    if (!res.supported || !res.data?.probedAt) throw new Error('未取得体检报告，请核对已上架的接入点和协议。')
    const report = res.data
    probeMap[id] = report
    if (probeTarget.value?.id !== id) return
    probeReport.value = report
    if (report.reportNotSaved) emit('toast', '本次结果未写入历史，请保留请求 ID，避免重复发起。', 'warn')
    if (report.media) {
      if (report.requestId && report.state !== 'fail' && probeDialog.value?.open) refreshReceipt(false)
      return
    }
    const summary = probeSummary(report.cases)
    emit('toast', `体检完成，${summary.text}`, summary.passed ? 'ok' : 'warn')
  } catch (e) {
    if (version === probeVersion) probeFailure.value = `${e.message} 如请求已发出，请先核对原请求，避免重复计费。`
  } finally {
    if (currentSession === session.value) probeLoading.value = false
  }
}

async function refreshReceipt(manual = true) {
  const report = probeReport.value
  const id = probeTarget.value?.id
  if (!report?.media || !report.requestId || checkingReceipt.value || !id) return
  const version = ++receiptVersion
  clearTimeout(receiptTimer)
  checkingReceipt.value = true
  let current = report
  try {
    const receipt = await controlApi.probeReceipt(id, report)
    if (version !== receiptVersion) return
    current = mergeProbeReceipt(report, receipt)
    if (manual && !receipt) emit('toast', '还没有新回执，请保留原请求 ID。', 'info')
  } catch (e) {
    if (manual && version === receiptVersion) emit('toast', e.message, 'warn')
  } finally {
    if (version === receiptVersion) checkingReceipt.value = false
  }
  if (version !== receiptVersion) return
  const expired = Date.now() - Date.parse(report.probedAt) >= 300000
  if (current.state === 'processing' && expired) {
    current = { ...current, state: 'unknown', detail: '回查超时，可继续查询原任务。请勿重复提交。' }
  }
  probeMap[id] = probeReport.value = current
  if (!expired && (current.state === 'processing' || (current.state === 'pass' && !current.receipt?.purchaseStatus))) {
    receiptTimer = setTimeout(() => refreshReceipt(false), 5000)
  }
}

function compatSaved(id, appliedCompat) {
  if (probeTarget.value?.id !== id) return
  probeMap[id] = probeReport.value = { ...probeReport.value, appliedCompat }
  emit('toast', '兼容规则已保存，网关刷新后生效。')
}

function probeBadge(epId) {
  const rep = probeMap[epId]
  if (!rep?.probedAt) return null
  if (rep.media) return { cls: rep.state === 'pass' ? 'badge-ok' : 'badge-warn', text: mediaStatus(rep.state) }
  const summary = probeSummary(rep.cases)
  return { cls: summary.passed ? 'badge-ok' : 'badge-warn', text: `原生 ${rep.latencyMs}ms · ${summary.text}` }
}

onMounted(loadAll)
onBeforeUnmount(() => {
  disposed = true
  revision++
  session.value++
  closeProbe()
})
watch(canManage, async () => {
  const current = ++session.value
  revision++
  probeDialog.value?.close()
  closeProbe()
  probeLoading.value = false
  for (const key of Object.keys(probeMap)) delete probeMap[key]
  deleting.clear()
  paged.value = []
  total.value = 0
  for (const kind of Object.keys(counts)) counts[kind] = 0
  data.value = emptyChoices()
  // 写权限变化时重建弹窗和表单，等新组件挂载后再加载当前页签。
  await nextTick()
  if (current === session.value) loadAll()
})
watch(tab, () => {
  // Each tab renders a different row shape. Drop stale rows before the next page arrives.
  paged.value = []
  total.value = 0
})
watch([tab, search], () => { page.value = 1 })
watch([tab, search, page, pageSize], loadPage)
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>模型目录与渠道发布</h1>
        <p>统一管理厂商、供应商、模型卡、接入点（Endpoint）和对外公开模型的有序路由。</p>
      </div>
      <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
        <div v-if="isEntityTab" class="search-field">
          <Search :size="14" :stroke-width="1.8" class="search-icon" />
          <input v-model="search" class="input search-input" style="width: 240px" placeholder="过滤当前列表…" />
        </div>
        <button class="btn" type="button" @click="isEntityTab ? loadAll() : loadPage()" :disabled="loading || healthLoading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading || healthLoading }" />
          <span>刷新</span>
        </button>
        <button v-if="isEntityTab && canManage" class="btn btn-primary" type="button" @click="editor.openCreate(tab)">
          <Plus :size="15" :stroke-width="2" />
          <span>新增</span>
        </button>
      </div>
    </div>

    <div class="tabs catalog-tabs">
      <button class="tab-btn" :class="{ active: tab === 'publications' }" type="button" @click="tab = 'publications'">公开模型发布 ({{ counts.publications }})</button>
      <button class="tab-btn" :class="{ active: tab === 'endpoints' }" type="button" @click="tab = 'endpoints'">接入点 Endpoints ({{ counts.endpoints }})</button>
      <button class="tab-btn" :class="{ active: tab === 'models' }" type="button" @click="tab = 'models'">模型库 ({{ counts.models }})</button>
      <button class="tab-btn" :class="{ active: tab === 'providers' }" type="button" @click="tab = 'providers'">供应商 ({{ counts.providers }})</button>
      <button class="tab-btn" :class="{ active: tab === 'vendors' }" type="button" @click="tab = 'vendors'">模型厂商 ({{ counts.vendors }})</button>
      <button class="tab-btn" :class="{ active: tab === 'health' }" type="button" @click="tab = 'health'">渠道健康与冷却</button>
      <button class="tab-btn" :class="{ active: tab === 'import' }" type="button" @click="tab = 'import'">批量导入</button>
      <button class="tab-btn" :class="{ active: tab === 'prepaidBatch' }" type="button" @click="tab = 'prepaidBatch'">Kimi 预付 Batch</button>
    </div>

    <div v-if="isEntityTab" class="card">
      <div class="table-wrap">
        <table v-if="tab === 'publications'" class="data-table">
          <thead>
            <tr>
              <th>公开模型 / 底层型号</th>
              <th>状态 / 游客口径</th>
              <th>授权客户组</th>
              <th>候选 Endpoint 顺序</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="p in paged" :key="p.publicModel">
              <td style="white-space: nowrap">
                <div class="mono" style="font-weight: 600">{{ p.publicModel }}</div>
                <div v-if="p.modelId && p.modelId !== p.publicModel" class="mono" style="font-size: 12px; color: var(--text-muted)">底层：{{ p.modelId }}</div>
              </td>
              <td style="white-space: nowrap">
                <div style="display: flex; flex-wrap: wrap; gap: 4px">
                  <span class="badge" :class="p.active ? 'badge-ok' : 'badge-danger'">{{ p.active ? '已上架' : '已停用' }}</span>
                  <span class="badge">{{ guestModeBadge(p) }}</span>
                </div>
              </td>
              <td>
                <div style="display: flex; flex-wrap: wrap; gap: 4px">
                  <span v-for="g in p.groupIds || []" :key="g" class="badge badge-brand">{{ g }}</span>
                  <span v-if="!(p.groupIds || []).length" style="color: var(--text-muted)">仅显式团队授权</span>
                </div>
              </td>
              <td>
                <div style="display: flex; flex-wrap: wrap; gap: 4px">
                  <span v-for="(ep, idx) in p.endpoints || []" :key="ep.endpointId" class="badge mono">
                    {{ idx + 1 }}. {{ ep.endpointId }}<template v-if="ep.publicQuote"> · 公开报价</template>
                  </span>
                </div>
              </td>
              <td style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" style="margin-right: 5px" @click="editor.openEdit('publications', p)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>编辑</span>
                </button>
                <button class="btn btn-sm btn-danger btn-icon" type="button" :disabled="!canManage" title="逻辑下线/删除" @click="deleteItem('publications', p.publicModel)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </td>
            </tr>
          </tbody>
        </table>

        <table v-else-if="tab === 'endpoints'" class="data-table compact-ep-table">
          <thead>
            <tr>
              <th>Endpoint ID</th>
              <th>供应商 / 型号 / 凭据</th>
              <th>开放协议</th>
              <th>状态与校验</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="e in paged" :key="e.id">
              <td class="mono ep-id-cell">
                <div>{{ e.id }}</div>
                <div v-if="conversionCount(e.protocolConversions)" style="font-size: 11px; color: var(--accent)">含 {{ conversionCount(e.protocolConversions) }} 条协议转换</div>
              </td>
              <td class="ep-provider-cell">
                <div class="mono" style="font-size: 12px">{{ e.providerId }}</div>
                <div class="mono" style="font-size: 11.5px; color: var(--text-secondary); margin-top: 2px">{{ e.modelId }}</div>
                <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap; margin-top: 3px">
                  <span class="badge" :class="formatCredentialSummary(e, true).badgeClass">{{ formatCredentialSummary(e, true).badgeLabel }}</span>
                  <span class="mono" style="font-size: 11px; color: var(--text-muted)">{{ formatCredentialSummary(e, true).detail }}</span>
                </div>
              </td>
              <td class="ep-proto-cell">
                <div style="display: flex; flex-wrap: wrap; gap: 3px">
                  <span v-for="pr in e.protocols || []" :key="pr" class="badge badge-info mono">{{ pr }}</span>
                </div>
                <div v-if="Array.isArray(e.approvedProtocols) && e.approvedProtocols.length" style="margin-top: 3px; font-size: 11px; color: var(--text-muted)">
                  已核准：{{ e.approvedProtocols.join(', ') }}
                </div>
              </td>
              <td class="ep-status-cell">
                <div style="display: flex; flex-wrap: wrap; gap: 4px; align-items: center">
                  <span class="badge" :class="e.enabled ? 'badge-ok' : 'badge-danger'">{{ e.enabled ? '启用' : '停用' }}</span>
                  <span v-if="e.validationStatus" class="badge" :class="String(e.validationStatus).toUpperCase() === 'VALID' || String(e.validationStatus).toUpperCase() === 'PASSED' ? 'badge-ok' : String(e.validationStatus).toUpperCase() === 'FAILED' ? 'badge-danger' : 'badge-warn'" :title="e.validationError || e.validationStatus">
                    {{ String(e.validationStatus).toUpperCase() === 'VALID' || String(e.validationStatus).toUpperCase() === 'PASSED' ? '校验通过' : String(e.validationStatus).toUpperCase() === 'FAILED' ? '校验失败' : `校验:${e.validationStatus}` }}
                  </span>
                  <span v-if="probeBadge(e.id)" class="badge mono" :class="probeBadge(e.id).cls">{{ probeBadge(e.id).text }}</span>
                </div>
                <div v-if="e.validationError" style="font-size: 11px; color: var(--danger); margin-top: 3px; max-width: 150px">{{ e.validationError }}</div>
              </td>
              <td class="ep-action-cell">
                <div class="ep-actions">
                  <button class="btn btn-sm" type="button" @click="openProbeModal(e)" title="测活与上游协议字段兼容性体检">
                    <Activity :size="13" :stroke-width="1.8" />
                    <span>测活</span>
                  </button>
                  <button class="btn btn-sm" type="button" @click="editor.openEdit('endpoints', e)">
                    <Pencil :size="13" :stroke-width="1.8" />
                    <span>编辑</span>
                  </button>
                  <button class="btn btn-sm btn-danger btn-icon" type="button" :disabled="!canManage" title="逻辑下线/删除" @click="deleteItem('endpoints', e.id)">
                    <Trash2 :size="13" :stroke-width="1.8" />
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>

        <table v-else-if="tab === 'models'" class="data-table">
          <thead>
            <tr>
              <th>型号 ID / 显示名</th>
              <th>厂商 / 分类</th>
              <th>上下文 / 最大输出</th>
              <th>能力标签</th>
              <th>发布日期</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="m in paged" :key="m.id">
              <td>
                <div class="model-heading">
                  {{ m.displayName }}
                  <span v-if="m.version" class="badge mono">{{ m.version }}</span>
                  <span v-for="badge in modelBadgesFor(m.tags)" :key="badge.tag" class="badge" :class="badge.tone">{{ badge.label }}</span>
                </div>
                <div class="mono" style="color: var(--text-muted)">{{ m.id }}</div>
              </td>
              <td :title="m.vendorId">{{ m.vendorName || m.vendorId }} · <span class="badge">{{ m.category }}</span></td>
              <td class="num">{{ modelLimits(m) }}</td>
              <td>
                <span v-for="cap in (m.capabilities || []).slice(0, 4)" :key="cap" class="badge" style="margin: 2px 4px 2px 0">{{ cap }}</span>
              </td>
              <td class="num">{{ !isEpochDate(m.releaseDate) ? m.releaseDate : (m.releaseMonth || '—') }}</td>
              <td style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" style="margin-right: 5px" @click="editor.openEdit('models', m)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>编辑</span>
                </button>
                <button class="btn btn-sm btn-danger btn-icon" type="button" :disabled="!canManage" title="逻辑下线/删除" @click="deleteItem('models', m.id)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </td>
            </tr>
          </tbody>
        </table>

        <table v-else-if="tab === 'providers'" class="data-table">
          <thead>
            <tr>
              <th>供应商 / ID</th>
              <th>默认 Base URL / 凭据</th>
              <th>说明</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="p in paged" :key="p.id">
              <td style="white-space: nowrap">
                <div style="font-weight: 600">{{ p.name }}</div>
                <div class="mono" style="font-size: 11.5px; color: var(--text-muted)">{{ p.id }}</div>
                <div v-if="bailianLocation(p)" class="hint">百炼 · {{ bailianLocation(p).region.name }}</div>
                <div v-else-if="p.id === 'bailian-beijing' && !p.baseUrl" class="hint">百炼 · 部署默认地址</div>
              </td>
              <td style="max-width: 280px">
                <div class="mono" style="font-size: 12px; word-break: break-all">{{ p.baseUrl || '—' }}</div>
                <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap; margin-top: 4px">
                  <span class="badge" :class="formatCredentialSummary(p, false).badgeClass">{{ formatCredentialSummary(p, false).badgeLabel }}</span>
                  <span class="mono" style="font-size: 11px; color: var(--text-muted)">{{ formatCredentialSummary(p, false).detail }}</span>
                </div>
              </td>
              <td style="font-size: 12.5px; color: var(--text-secondary)">{{ p.description || '—' }}</td>
              <td style="text-align: right; white-space: nowrap">
                <button v-if="hasPerm('catalog')" class="btn btn-sm btn-soft" type="button" style="margin-right: 4px" title="无需已有 Endpoint，直接向上游拉取模型清单" @click="channelImport.openDiscoverModels(p)">
                  <Compass :size="13" :stroke-width="1.8" />
                  <span>发现模型</span>
                </button>
                <button class="btn btn-sm" type="button" style="margin-right: 4px" @click="editor.openEdit('providers', p)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>编辑</span>
                </button>
                <button class="btn btn-sm btn-danger btn-icon" type="button" :disabled="!canManage" title="逻辑下线/删除" @click="deleteItem('providers', p.id)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </td>
            </tr>
          </tbody>
        </table>

        <table v-else class="data-table">
          <thead>
            <tr>
              <th>Vendor ID</th>
              <th>名称 / Logo</th>
              <th>说明</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="v in paged" :key="v.id">
              <td class="mono" style="font-weight: 600">{{ v.id }}</td>
              <td>
                <div style="display: flex; align-items: center; gap: 8px">
                  <img v-if="v.logoUrl" :src="v.logoUrl" alt="" style="width: 20px; height: 20px; border-radius: 4px; object-fit: contain" />
                  <span>{{ v.name }}</span>
                </div>
              </td>
              <td>{{ v.description || '—' }}</td>
              <td style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" style="margin-right: 5px" @click="editor.openEdit('vendors', v)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>编辑</span>
                </button>
                <button class="btn btn-sm btn-danger btn-icon" type="button" :disabled="!canManage" title="逻辑下线/删除" @click="deleteItem('vendors', v.id)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="total" />
    </div>

    <ChannelOperations :key="'ops-' + session" ref="operations" :tab="tab" :data="data"
      @navigate="emit('navigate', $event)" @toast="forwardToast" />
    <ChannelImport :key="'import-' + session" ref="channelImport" :active="tab === 'import'" :data="data" :load-counts="loadCounts"
      @show-import="tab = 'import'" @toast="forwardToast" />
    <CatalogEditor :key="'editor-' + session + tab" ref="editor" :data="data" :load-all="loadAll"
      @discover="channelImport.openDiscoverModels($event)" @toast="forwardToast" />

    <!-- Endpoint Liveness & Protocol Field Compatibility Probe Modal -->
    <dialog ref="probeDialog" @close="!probeDialog?.open && closeProbe()" class="modal modal-lg" @click.self="probeDialog?.close()">
      <div v-if="probeTarget" class="modal-inner">
        <div class="modal-header">
          <div>
            <h3 style="margin: 0; font-size: 15.5px">
              <Activity :size="15" style="vertical-align: -2px; margin-right: 6px; color: var(--accent)" />
              渠道测活与协议字段兼容性体检 · <span class="mono">{{ probeTarget.id }}</span>
            </h3>
            <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 3px">
              {{ adminSession.mode === 'demo' ? '演示模式使用模拟结果，不会调用上游。' : '查看报告不产生费用。发起体检会逐项调用上游，可能产生费用。' }}
            </div>
          </div>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" @click="probeDialog?.close()"><X :size="16" /></button>
        </div>

        <div class="modal-body" style="max-height: 70vh; overflow-y: auto">
          <div style="display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap">
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
              <select v-model="probeProtocol" aria-label="体检协议" :disabled="probeLoading || probePending || editingCompat" @change="resetQuote" class="select mono" style="width: auto">
                <option v-for="pr in probeTarget.protocols || ['openai-chat']" :key="pr" :value="pr">{{ pr }}</option>
              </select>
              <button v-if="!probePlan" class="btn btn-primary btn-sm" type="button"
                :disabled="probeLoading || estimating || probePending || editingCompat || !hasPerm('catalog') || !supportedProbeProtocols.has(probeProtocol)"
                @click="previewProbe()">
                <RefreshCw :size="13" :class="{ spin: probeLoading || estimating }" />
                <span>{{ probeLoading ? '正在执行检测…' : estimating ? '读取报价…' : probePending ? '请等待原任务' : '查看预计费用' }}</span>
              </button>
            </div>
            <div v-if="probeReport?.probedAt" class="num" style="font-size: 12px; color: var(--text-muted)">
              上次体检 {{ probeReport.protocol }} · {{ fmtTime(probeReport.probedAt) }} · 基础延迟 <strong>{{ probeReport.latencyMs }}ms</strong>
              <span v-if="probeReport.upstreamRequestId"> · 上游 ID <code class="mono">{{ probeReport.upstreamRequestId }}</code></span>
            </div>
          </div>

          <div v-if="!supportedProbeProtocols.has(probeProtocol)" class="hint">此协议尚无自动体检方案，不会外发请求。</div>
          <div v-if="probeFailure" class="alert alert-warn" role="alert">{{ probeFailure }}</div>
          <ProbeConfirmation v-if="probePlan" :plan="probePlan" :demo="adminSession.mode === 'demo'"
            @change-model="previewProbe" @cancel="resetQuote" @confirm="executeProbe" />
          <MediaProbeReport v-if="probeReport?.media && probeReport.protocol === probeProtocol" :report="probeReport" :busy="checkingReceipt"
            @refresh="refreshReceipt()" @inspect="probeDialog?.close(); emit('inspect-trace', probeReport.requestId, { model: probeReport.estimate?.publicModel })" />
          <template v-else-if="probeReport">
            <div v-if="probeReport.requestId" class="hint">体检 ID · <code>{{ probeReport.requestId }}</code></div>
            <CompatRules :endpoint-id="probeTarget.id" :protocol="probeProtocol" :report="probeReport"
              :busy="probeLoading || estimating || !!probePlan" @editing="editingCompat = $event" @saved="compatSaved" />
          </template>
          <p v-else-if="probeProtocol === 'openai-chat'" class="hint">未读取到兼容配置。请刷新接入点后查看。</p>
        </div>

        <div class="modal-footer" style="justify-content: space-between; flex-wrap: wrap">
          <span v-if="probeReport?.media" class="hint">回查只读取原任务，不会再次生成。</span>
          <div v-else style="display: flex; gap: 6px">
            <button class="btn btn-sm" type="button" @click="probeDialog?.close(); emit('navigate', 'outbound')">去出站策略</button>
            <button class="btn btn-sm" type="button" @click="probeDialog?.close(); emit('navigate', 'playground', { endpointId: probeTarget.id })">去调试台复现</button>
          </div>
          <button class="btn" type="button" @click="probeDialog?.close()">关闭</button>
        </div>
      </div>
    </dialog>
  </div>
</template>

<style scoped src="../components/catalog/catalog.css"></style>
<style scoped>
.model-heading { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; font-weight: 600; }
.catalog-tabs {
  flex-wrap: wrap;
  overflow-x: visible;
  row-gap: 4px;
}
.compact-ep-table th,
.compact-ep-table td {
  padding: 10px 10px;
}
.ep-id-cell {
  font-weight: 600;
  max-width: 220px;
  overflow-wrap: break-word;
}
.ep-provider-cell {
  max-width: 195px;
  overflow-wrap: break-word;
}
.ep-proto-cell {
  max-width: 148px;
}
.ep-status-cell {
  max-width: 155px;
}
.ep-action-cell {
  text-align: right;
  white-space: nowrap;
}
.ep-actions {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 4px;
}
.compact-ep-table .ep-actions .btn-sm:not(.btn-icon) {
  padding: 0 8px;
}
</style>
