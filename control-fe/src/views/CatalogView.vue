<script setup>
import RowDelete from '../components/RowDelete.vue'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { locale, tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Activity, ArrowUpRight, Compass, Eye, Globe, Pencil, Plug, Plus, RefreshCw, Search, X } from 'lucide-vue-next'
import CatalogEditor from '../components/catalog/CatalogEditor.vue'
import ChannelImport from '../components/catalog/ChannelImport.vue'
import ChannelOperations from '../components/catalog/ChannelOperations.vue'
import { catalogEntityNames, guestPriceHintMap, modelBadgesFor, repeatedLabels, routeLabel } from '../components/catalog/catalogOptions.js'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import ProbeConfirmation from '../components/ProbeConfirmation.vue'
import CompatRules from '../components/CompatRules.vue'
import MediaProbeReport from '../components/MediaProbeReport.vue'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { guideProtocols } from '../utils/firstSteps.js'
import { mediaStatus, mergeProbeReceipt, probeSummary, supportedProbeProtocols } from '../utils/probe.js'
import { bailianLocation } from '../utils/bailian.js'
import { formatCredentialSummary, formatTokenLimit, isEpochDate } from '../utils/format.js'
import { ElAlert, ElButton, ElDisclosure, ElInput, ElOption, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'
import { useWorkspace } from '../utils/workspace.js'

const packages = useWorkspace()
const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['navigate', 'inspect-trace', 'toast', 'connect'])

const CATALOG_TABS = ['publications', 'endpoints', 'models', 'providers', 'vendors', 'health', 'import', 'prepaidBatch']

function resolveCatalogTab(filter = props.initialFilter) {
  if (CATALOG_TABS.includes(filter?.tab)) return filter.tab
  if (filter?.endpointId) return 'endpoints'
  return 'publications'
}

const tab = ref(resolveCatalogTab())
const loading = ref(false)
const search = ref(props.initialFilter.endpointId || props.initialFilter.model || '')
const filteredRoute = computed(() => !packages.value.routing && search.value && search.value === props.initialFilter.endpointId)
let lastFilterSearch = search.value

const catalogPageMeta = computed(() => ({
  publications: {
    title: tr('模型发布'),
    subtitle: packages.value.routing ? tr('配置对外公开模型名、游客报价口径、授权受众与候选接入点的有序路由。') : tr('设置调用名、上游线路和开放范围。'),
  },
  endpoints: {
    title: tr('接入模型'),
    subtitle: packages.value.routing ? tr('管理上游接入模型的凭据、开放协议、兼容转换规则与连通性体检。') : tr('查看供应商、接入型号和线路状态。'),
  },
  models: {
    title: tr('模型型号'),
    subtitle: tr('维护模型型号规格、上下文窗口、最大输出 Token、模态能力与广场角标。'),
  },
  providers: {
    title: tr('供应商'),
    subtitle: tr('登记上游模型供应商的默认地址与凭据，支持直接发现上游可用模型清单。'),
  },
  vendors: {
    title: tr('模型厂商'),
    subtitle: tr('维护模型原始厂商基础信息、展示名称与品牌图标。'),
  },
  health: {
    title: tr('渠道健康与冷却'),
    subtitle: tr('查看接入点熔断状态、连续失败次数与凭据冷却期，轮换密钥后快速恢复路由。'),
  },
  import: {
    title: tr('批量导入'),
    subtitle: tr('按 API Key 批量生成接入点，或通过 JSON 草稿预检并整批导入供应商与渠道。'),
  },
  prepaidBatch: {
    title: tr('Kimi 预付 Batch'),
    subtitle: tr('管理预付团队使用 Kimi 官方原生 Batch 渠道的准入校验与授权开关。'),
  },
}[tab.value] || {
  title: tr('模型发布'),
  subtitle: tr('配置对外公开模型名、游客报价口径、授权受众与候选接入点的有序路由。'),
}))

const editor = ref(null)
const fallbackEditor = ref(null)
const catalogDialog = ref(null)
const workspace = ref('')
const fromEditor = ref(false)
const providerDraft = ref(false)
const channelImport = ref(null)
const operations = ref(null)
const healthLoading = computed(() => operations.value?.healthLoading)

// 权限变化时重建编辑器与导入组件，跨页签只保留非敏感输入。
const session = ref(0)
const canManage = computed(() => hasPerm('catalog'))
const commercialPreset = computed(() => !['internal', 'solo'].includes(adminSession.sitePreset))

function isProtocolApproved(ep, protocol) {
  const status = String(ep?.validationStatus || '').toUpperCase()
  if (status && status !== 'VALID' && status !== 'PASSED') return false
  if (Array.isArray(ep?.approvedProtocols)) return ep.approvedProtocols.includes(protocol)
  return true
}

function protocolSupportTooltip(support) {
  if (!support) return ''
  if (support.mode === 'native') return tr('原生支持')
  const parts = [support.mode === 'mixed' ? tr('原生与转换') : tr('仅转换')]
  for (const item of support.conversions || []) {
    const notes = item.limitations?.length ? `（${item.limitations.join('；')}）` : ''
    parts.push(`${tr('转换至 {0}', item.outboundProtocol)}${notes}`)
  }
  parts.push(tr('发布后需由客户在团队与 Key 两级开启协议转换开关才会命中转换路由。'))
  return parts.join(' · ')
}

const BUILTIN_PROVIDER_URLS = {
  'deepseek-official': 'https://api.deepseek.com',
  'kimi-official': 'https://api.moonshot.cn/v1',
  'bailian-beijing': 'https://dashscope.aliyuncs.com',
  'volcengine-ark-beijing': 'https://ark.cn-beijing.volces.com',
  'google-official': 'https://generativelanguage.googleapis.com',
  openrouter: 'https://openrouter.ai/api/v1',
}

function providerDisplayUrl(provider) {
  return provider?.baseUrl || BUILTIN_PROVIDER_URLS[provider?.id] || '—'
}
const rowAction = computed(() => canManage.value
  ? { icon: Pencil, label: tr('编辑') }
  : { icon: Eye, label: tr('查看') })
const emptyChoices = () => ({
  publications: [],
  endpoints: [],
  models: [],
  providers: [],
  vendors: [],
})

const data = ref(emptyChoices())
const providerNames = computed(() => new Map(data.value.providers.map(p => [p.id, p.localized?.name || p.name])))
function routeName(ep) {
  return routeLabel(ep, providerNames.value.get(ep.providerId))
}
const deleting = reactive(new Set())
let returnRequest = props.initialFilter.requestId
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
const canLeaveProbe = computed(() => !editingCompat.value && !probeLoading.value && !estimating.value && !probePlan.value)
let probeVersion = 0
let estimatingModel
let receiptTimer
let receiptVersion = 0

const isEntityTab = computed(() => Object.hasOwn(catalogEntityNames, tab.value))

const page = ref(1)
const pageSize = ref(10)

const counts = reactive({ publications: 0, endpoints: 0, models: 0, providers: 0, vendors: 0 })
const paged = ref([])
const repeatedNames = computed(() => tab.value === 'endpoints' && !packages.value.routing
  ? repeatedLabels(paged.value, routeName) : new Set())
const total = ref(0)
let revision = 0

function forwardToast(...args) {
  emit('toast', ...args)
}

function cancelPendingEditor() {
  returnRequest = null
  editor.value?.cancelPending()
}

function editItem(kind, item) {
  cancelPendingEditor()
  if (item) editor.value.openEdit(kind, item)
  else if (canManage.value) editor.value.openCreate(kind)
}

async function publishEndpoint(ep) {
  if (!canManage.value || !ep?.id) return
  cancelPendingEditor()
  tab.value = 'publications'
  emit('navigate', 'catalog', { tab: 'publications' })
  await nextTick()
  if (!disposed && tab.value === 'publications') {
    editor.value?.openPublishFromEndpoint(ep)
  }
}

function showWorkspace(step) {
  workspace.value = step
  if (!catalogDialog.value?.open) catalogDialog.value?.showModal()
}

function closeWorkspace() {
  workspace.value = ''
  fromEditor.value = providerDraft.value = false
  catalogDialog.value?.close()
}

function openDiscovery(provider, fromForm = false, dirty = false) {
  if (!provider?.id || !canManage.value) return
  cancelPendingEditor()
  fromEditor.value = fromForm
  providerDraft.value = dirty
  showWorkspace('discover')
  channelImport.value.openDiscoverModels(provider)
}

function cancelWorkspace() {
  if (workspace.value === 'editor') return editor.value.closeEditor()
  if (workspace.value === 'fallback') return fallbackEditor.value.closeEditor()
  fallbackEditor.value?.cancelPending()
  if (!channelImport.value?.resetDiscovery()) return
  if (!fromEditor.value) return closeWorkspace()
  workspace.value = 'editor'
  nextTick(() => editor.value?.focusProvider())
}

function showImport() {
  if (fromEditor.value) editor.value.closeEditor()
  else closeWorkspace()
  tab.value = 'import'
}

function openChoice(kind, accept, fallback) {
  if (!canManage.value) return
  const target = fallback ? fallbackEditor : editor
  target.value?.openCreate(kind, false, accept)
}

function connect() {
  if (!canManage.value) return
  cancelPendingEditor()
  emit('connect')
}

function guestModeBadge(p) {
  if (!p.guestVisible) return tr('仅签约可见')
  const info = guestPriceHintMap[p.guestPriceMode || 'NONE']
  return tr('游客:{0}', info?.short || tr('未知'))
}

function modelLimits({ contextWindow, maxOutputTokens }, exact = false) {
  const format = value => {
    const label = formatTokenLimit(value)
    return exact && label !== '—' ? String(value) : label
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

function deleteMessage(kind, label) {
  return tr('确认逻辑下线/删除 {0} 条目「{1}」？引用未解除时后端会拒绝删除。', catalogEntityNames[kind], label)
}

async function confirmDelete(kind, id, label = id) {
  const target = kind + '/' + id
  if (!canManage.value || tab.value !== kind || deleting.has(target)) return
  deleting.add(target)
  const current = session.value
  try {
    await controlApi.deleteCatalog(kind, id)
    if (current !== session.value) return
    await loadAll()
    if (current === session.value) emit('toast', tr('已删除 {0}', label))
  } catch (e) {
    if (current === session.value) emit('toast', e.message, 'danger')
  } finally {
    if (current === session.value) deleting.delete(target)
  }
}

async function loadCounts(kinds = Object.keys(counts)) {
  if (disposed) return
  const current = session.value
  const loaded = await Promise.all(kinds.map(async kind => {
    if (kind === 'providers' && tab.value === 'endpoints' && !packages.value.routing) {
      const providers = await controlApi.listCatalog(kind).catch(() => null)
      if (current === session.value && providers) {
        data.value.providers = providers
        counts.providers = providers.length
      }
      return Boolean(providers)
    }
    const result = await controlApi.listCatalog(kind, { page: 1, size: 1 }).catch(() => null)
    if (current === session.value && result) counts[kind] = result.total
    return Boolean(result)
  }))
  return loaded.every(Boolean)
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
    if (kind === 'endpoints' && (packages.value.routing || returnRequest)) {
      await Promise.all(result.items.map(async ep => {
        const previous = probeMap[ep.id]
        const pr = await controlApi.getEndpointProbe(ep.id).catch(() => null)
        if (current !== revision || previous !== probeMap[ep.id]) return
        probeMap[ep.id] = pr?.supported ? (pr.data || {}) : null
        if (probeTarget.value?.id === ep.id && !probeLoading.value && !editingCompat.value) probeReport.value = probeMap[ep.id]
        if (returnRequest && ep.id === props.initialFilter.endpointId) resumeMedia(ep, probeMap[ep.id])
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
  const [, countsLoaded] = await Promise.all([loadPage(), loadCounts(others)])
  return countsLoaded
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
  cancelPendingEditor()
  closeProbe()
  probeTarget.value = ep
  probeReport.value = probeMap[ep.id] || null
  probeProtocol.value = ep.protocols?.includes(probeReport.value?.protocol) ? probeReport.value.protocol : ep.protocols?.[0] || 'openai-chat'
  probeDialog.value?.showModal()
  if (probeReport.value?.media && probeReport.value.requestId) refreshReceipt(false)
}

function reportModel(ep, report, protocol) {
  const estimate = report?.estimate
  if (!ep || !estimate?.publicModel || estimate.endpointId !== ep.id || estimate.protocol !== protocol ||
      report.protocol !== protocol || !ep.protocols?.includes(protocol) || report.endpointId && report.endpointId !== ep.id ||
      ep.providerId && estimate.providerId !== ep.providerId) return ''
  return estimate.publicModel
}

function resumeMedia(ep, report) {
  const requestId = returnRequest
  returnRequest = null
  if (!hasPerm('audit') || !requestId || workspace.value || probeTarget.value) return
  if (report?.media && report.requestId === requestId && props.initialFilter.model &&
      reportModel(ep, report, report.protocol) === props.initialFilter.model) openProbeModal(ep)
  else emit('toast', tr('原报告已变化，请按原请求 ID 核对，勿重复提交。'), 'warn')
}

function inspectMedia() {
  const report = probeReport.value
  const model = reportModel(probeTarget.value, report, probeProtocol.value)
  if (!hasPerm('audit') || !canLeaveProbe.value || !report?.media || !report.requestId || !model) return
  const context = { model, endpointId: probeTarget.value.id }
  emit('inspect-trace', report.requestId, context, { tab: 'endpoints', ...context, requestId: report.requestId })
}

function goProbe(page) {
  const ep = probeTarget.value
  if (!canManage.value || !canLeaveProbe.value || !ep?.id || probeReport.value?.media) return
  if (page === 'outbound') return emit('navigate', 'outbound')
  const protocol = probeProtocol.value
  const context = { endpointId: ep.id }
  if (guideProtocols.includes(protocol) && ep.protocols?.includes(protocol)) {
    context.protocol = protocol
    const model = reportModel(ep, probeReport.value, protocol)
    if (model) context.model = model
  }
  emit('navigate', 'playground', context)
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
  estimatingModel = publicModel
  estimating.value = true
  probeFailure.value = ''
  probePlan.value = null
  try {
    const preview = await controlApi.estimateEndpointProbe(id, protocol, publicModel)
    if (version !== probeVersion) return
    if (preview?.estimate?.endpointId !== id || preview.estimate.protocol !== protocol) throw new Error(tr('预估与当前接入点不一致，请重新读取。'))
    probePlan.value = preview
  } catch (e) {
    if (version === probeVersion) probeFailure.value = e.message
  } finally {
    if (version === probeVersion) estimating.value = false
  }
}

// The translated test spec is part of the confirmation. Drop it immediately
// and fetch a fresh estimate only if the operator already requested one.
function refreshProbeLanguage() {
  if (!estimating.value && !probePlan.value) return
  const publicModel = probePlan.value?.estimate.publicModel ?? estimatingModel
  resetQuote()
  return previewProbe(publicModel)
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
    if (!res.supported || !res.data?.probedAt) throw new Error(tr('未取得体检报告，请核对已上架的接入点和协议。'))
    const report = res.data
    probeMap[id] = report
    if (probeTarget.value?.id !== id) return
    probeReport.value = report
    if (report.reportNotSaved) emit('toast', tr('本次结果未写入历史，请保留请求 ID，避免重复发起。'), 'warn')
    if (report.media) {
      if (report.requestId && report.state !== 'fail' && probeDialog.value?.open) refreshReceipt(false)
      return
    }
    const summary = probeSummary(report.cases)
    emit('toast', tr('体检完成，{0}', summary.text), summary.passed ? 'ok' : 'warn')
  } catch (e) {
    if (version === probeVersion) probeFailure.value = tr('{0} 如请求已发出，请先核对原请求，避免重复计费。', e.message)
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
    if (manual && !receipt) emit('toast', tr('还没有新回执，请保留原请求 ID。'), 'info')
  } catch (e) {
    if (manual && version === receiptVersion) emit('toast', e.message, 'warn')
  } finally {
    if (version === receiptVersion) checkingReceipt.value = false
  }
  if (version !== receiptVersion) return
  const expired = Date.now() - Date.parse(report.probedAt) >= 300000
  if (current.state === 'processing' && expired) {
    current = { ...current, state: 'unknown', detail: tr('回查超时，可继续查询原任务。请勿重复提交。') }
  }
  probeMap[id] = probeReport.value = current
  if (!expired && (current.state === 'processing' || (current.state === 'pass' && !current.receipt?.purchaseStatus))) {
    receiptTimer = setTimeout(() => refreshReceipt(false), 5000)
  }
}

function compatSaved(id, appliedCompat) {
  if (probeTarget.value?.id !== id) return
  probeMap[id] = probeReport.value = { ...probeReport.value, appliedCompat }
  emit('toast', tr('兼容规则已保存，网关刷新后生效。'))
}

function compatRefresh(id, report) {
  if (!canManage.value || probeTarget.value?.id !== id || probeLoading.value || !report ||
      report.endpointId && report.endpointId !== id || report.estimate?.endpointId && report.estimate.endpointId !== id) return
  resetQuote()
  probeMap[id] = probeReport.value = report
}

function badgeTagType(cls) {
  if (cls === 'badge-ok') return 'success'
  if (cls === 'badge-warn') return 'warning'
  if (cls === 'badge-danger') return 'danger'
  if (cls === 'badge-brand' || cls === 'badge-info') return 'primary'
  return 'info'
}

function probeBadge(epId) {
  const rep = probeMap[epId]
  if (!rep?.probedAt) return null
  if (rep.media) return { type: rep.state === 'pass' ? 'success' : 'warning', text: mediaStatus(rep.state) }
  const summary = probeSummary(rep.cases)
  return { type: summary.passed ? 'success' : 'warning', text: tr('原生 {0}ms · {1}', rep.latencyMs, summary.text) }
}

onMounted(loadAll)
defineExpose({ loadAll, cancelPendingEditor })
onBeforeUnmount(() => {
  disposed = true
  revision++
  session.value++
  closeProbe()
})
watch([canManage, () => adminSession.userId, () => adminSession.mode, () => adminSession.signedIn], async () => {
  const current = ++session.value
  revision++
  returnRequest = null
  closeWorkspace()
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
watch(() => props.initialFilter, (filter) => {
  const nextTab = resolveCatalogTab(filter)
  if (nextTab !== tab.value) tab.value = nextTab
  const nextSearch = filter?.endpointId || filter?.model || ''
  if (nextSearch !== lastFilterSearch) {
    lastFilterSearch = nextSearch
    search.value = nextSearch
  }
  if (filter?.requestId) returnRequest = filter.requestId
}, { deep: true })
watch(tab, () => {
  // Each tab renders a different row shape. Drop stale rows before the next page arrives.
  paged.value = []
  total.value = 0
})
watch([tab, search], () => { page.value = 1 })
watch([tab, locale, () => packages.value.routing], () => {
  if (tab.value === 'endpoints' && !packages.value.routing) loadCounts(['providers'])
})
watch([tab, search, page, pageSize], () => {
  cancelPendingEditor()
  loadPage()
})
watch(locale, refreshProbeLanguage, { flush: 'sync' })
watch(locale, () => loadPage())
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ catalogPageMeta.title }}</h1>
        <p>{{ catalogPageMeta.subtitle }}</p>
      </div>
      <ElButton v-if="canManage" native-type="button" data-guide="connect" @click="connect">
        <Plug :size="15" /><span>{{ tr('快速接入') }}</span>
      </ElButton>
    </div>

    <div class="catalog-actions">
      <ElButton v-if="isEntityTab && filteredRoute" class="btn" @click="search = ''">
        {{ tr('已按线路筛选 · 清除筛选') }}<X :size="14" />
      </ElButton>
      <div v-else-if="isEntityTab" class="search-field">
        <ElInput v-model="search" class="search-input" clearable :placeholder="tr('过滤当前列表…')" :aria-label="tr('过滤当前列表…')">
          <template #prefix><Search :size="14" :stroke-width="1.8" aria-hidden="true" /></template>
        </ElInput>
      </div>
      <ElButton class="btn" @click="isEntityTab ? loadAll() : loadPage()" :disabled="loading || healthLoading">
        <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading || healthLoading }" />
        <span>{{ tr('刷新') }}</span>
      </ElButton>
      <ElButton v-if="isEntityTab && canManage" class="btn btn-primary" @click="editItem(tab)">
        <Plus :size="15" :stroke-width="2" />
        <span>{{ tr('新增{0}', catalogEntityNames[tab]) }}</span>
      </ElButton>
    </div>

    <div v-if="isEntityTab" class="card">
      <div class="table-wrap">
        <ElTable v-if="tab === 'publications'" :data="paged" style="width: 100%" :empty-text="tr('暂无匹配记录。')">
          <ElTableColumn :label="packages.routing ? tr('公开模型 / 模型型号') : tr('公开模型')" min-width="200">
            <template #default="{ row: p }">
              <div class="mono" style="font-weight: 600">{{ p.publicModel }}</div>
              <div v-if="packages.routing && p.modelId && p.modelId !== p.publicModel" class="mono" style="font-size: 12px; color: var(--text-muted)">{{ tr('底层：{0}', p.modelId) }}</div>
              <div v-if="packages.routing && p.allowMixedModels" class="sub">
                {{ tr('跨型号主备') }} · {{ [...new Set(p.endpoints.map(link => link.modelId))].join(' / ') }}
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="commercialPreset ? tr('状态 / 游客口径') : tr('发布状态')" min-width="200">
            <template #default="{ row: p }">
              <div style="display: flex; flex-wrap: wrap; gap: 4px">
                <ElTag v-if="!p.active" type="danger" effect="light" size="small">{{ tr('已停用') }}</ElTag>
                <ElTag v-else-if="p.openToAllTeams && !p.groupIds?.length && !p.contractTags?.length" type="success" effect="light" size="small">{{ tr('已对全部团队开放') }}</ElTag>
                <ElTag v-else-if="p.authorizedTeamCount > 0" type="success" effect="light" size="small">{{ tr('已对 {0} 个团队开放', p.authorizedTeamCount) }}</ElTag>
                <ElTag v-else type="info" effect="light" size="small">{{ tr('已上架') }}</ElTag>
                <ElTag v-if="commercialPreset" type="info" effect="light" size="small">{{ guestModeBadge(p) }}</ElTag>
              </div>
              <div v-if="packages.routing && p.active && p.protocolSupport?.length" class="protocol-support-tags">
                <ElTooltip
                  v-for="support in p.protocolSupport"
                  :key="support.protocol"
                  :content="protocolSupportTooltip(support)"
                >
                  <ElTag
                    :type="support.mode === 'native' ? 'success' : 'primary'"
                    effect="light"
                    size="small"
                    class="mono"
                  >
                    {{ support.protocol }}
                  </ElTag>
                </ElTooltip>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="packages.contracts ? tr('授权客户组') : tr('开放范围')" min-width="150">
            <template #default="{ row: p }">
              <div style="display: flex; flex-wrap: wrap; gap: 4px">
                <template v-if="packages.contracts">
                  <ElTag v-for="g in p.groupIds || []" :key="g" type="primary" effect="light" size="small">{{ g }}</ElTag>
                  <ElTag v-for="tag in p.contractTags || []" :key="'tag-' + tag" type="info" effect="light" size="small">{{ tag }}</ElTag>
                </template>
                <ElTag v-if="!packages.contracts && (p.groupIds?.length || p.contractTags?.length)" type="info" effect="light" size="small">{{ tr('仅限符合条件的团队') }}</ElTag>
                <ElTag v-else :type="p.openToAllTeams ? 'success' : 'info'" effect="light" size="small">{{ p.openToAllTeams ? tr('全部团队可用') : tr('仅显式团队授权') }}</ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="packages.routing ? tr('候选接入模型顺序') : tr('上游线路')" min-width="160">
            <template #default="{ row: p }">
              <span v-if="!packages.routing">{{ tr('{0} 条线路', p.endpoints?.length || 0) }}</span>
              <div v-else style="display: flex; flex-wrap: wrap; gap: 4px">
                <ElTag v-for="(ep, idx) in p.endpoints || []" :key="ep.endpointId" type="info" effect="light" size="small" class="mono">
                  {{ idx + 1 }}. {{ ep.endpointId }}<template v-if="ep.publicQuote"> {{ tr('· 公开报价') }}</template>
                </ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')" width="195">
            <template #default="{ row: p }">
              <div class="ep-actions">
                <ElButton size="small" @click="editItem('publications', p)">
                  <component :is="rowAction.icon" :size="13" :stroke-width="1.8" />
                  <span>{{ rowAction.label }}</span>
                </ElButton>
                <RowDelete :key="p.publicModel" :message="deleteMessage('publications', p.publicModel)"
                  :disabled="!canManage || deleting.has('publications/' + p.publicModel)" :label="tr('逻辑下线/删除')"
                  @review="cancelPendingEditor" @confirm="confirmDelete('publications', p.publicModel)" />
              </div>
            </template>
          </ElTableColumn>
        </ElTable>

        <ElTable v-else-if="tab === 'endpoints'" :data="paged" class="compact-ep-table" style="width: 100%" :empty-text="tr('暂无匹配记录。')">
          <ElTableColumn v-if="packages.routing" :label="tr('接入点 ID')" min-width="180">
            <template #default="{ row: e }">
              <div class="mono">{{ e.id }}</div>
              <div v-if="conversionCount(e.protocolConversions)" style="font-size: 11px; color: var(--accent)">{{ tr('含 {0} 条协议转换', conversionCount(e.protocolConversions)) }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('供应商 / 型号 / 凭据')" min-width="260">
            <template #default="{ row: e }">
              <div class="ep-primary-line">
                <span class="ep-provider-name">{{ packages.routing ? e.providerId : providerNames.get(e.providerId) || e.providerId }}</span>
                <span class="ep-sep" aria-hidden="true">·</span>
                <span class="mono ep-model-code">{{ packages.routing ? e.modelId : e.upstreamModel || e.modelId }}</span>
              </div>
              <div class="ep-cred-line">
                <ElTag :type="badgeTagType(formatCredentialSummary(e, true).badgeClass)" effect="light" size="small">{{ formatCredentialSummary(e, true).badgeLabel }}</ElTag>
                <span class="mono" style="font-size: 11px; color: var(--text-muted)">{{ formatCredentialSummary(e, true).detail }}</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('开放协议')" min-width="210">
            <template #default="{ row: e }">
              <div style="display: flex; flex-wrap: wrap; gap: 4px">
                <template v-for="pr in e.protocols || []" :key="pr">
                  <ElTooltip v-if="!isProtocolApproved(e, pr)" :content="tr('该协议尚未通过网关校验，暂不接收真实流量')">
                    <ElTag type="warning" effect="light" size="small" class="mono">{{ pr }}</ElTag>
                  </ElTooltip>
                  <ElTag v-else type="primary" effect="light" size="small" class="mono">{{ pr }}</ElTag>
                </template>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('状态与校验')" min-width="155">
            <template #default="{ row: e }">
              <div style="display: flex; flex-wrap: wrap; gap: 4px; align-items: center">
                <ElTag :type="e.enabled ? 'success' : 'danger'" effect="light" size="small">{{ e.enabled ? tr('启用') : tr('停用') }}</ElTag>
                <ElTag v-if="e.validationStatus" :type="String(e.validationStatus).toUpperCase() === 'VALID' || String(e.validationStatus).toUpperCase() === 'PASSED' ? 'success' : String(e.validationStatus).toUpperCase() === 'FAILED' ? 'danger' : 'warning'" effect="light" size="small">
                  {{ String(e.validationStatus).toUpperCase() === 'VALID' || String(e.validationStatus).toUpperCase() === 'PASSED' ? tr('校验通过') : String(e.validationStatus).toUpperCase() === 'FAILED' ? tr('校验失败') : tr('校验:{0}', e.validationStatus) }}
                </ElTag>
                <ElTag v-if="packages.routing && probeBadge(e.id)" :type="probeBadge(e.id).type" effect="light" size="small" class="mono">{{ probeBadge(e.id).text }}</ElTag>
              </div>
              <div v-if="e.validationError" style="font-size: 11px; color: var(--danger); margin-top: 3px; max-width: 150px">{{ e.validationError }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')" :width="packages.routing ? 365 : 290">
            <template #default="{ row: e }">
              <span v-if="repeatedNames.has(routeName(e))" class="hint">{{ tr('请在路由治理中区分同名线路') }}</span>
              <div v-else class="ep-actions">
                <ElTooltip v-if="packages.routing" :content="tr('测活与上游协议字段兼容性体检')">
                  <ElButton size="small" @click="openProbeModal(e)">
                    <Activity :size="13" :stroke-width="1.8" />
                    <span>{{ tr('测活') }}</span>
                  </ElButton>
                </ElTooltip>
                <ElButton v-if="canManage && e.enabled" size="small" type="primary" plain @click="publishEndpoint(e)">
                  <Globe :size="13" :stroke-width="1.8" aria-hidden="true" />
                  <span>{{ tr('去发布') }}</span>
                </ElButton>
                <ElButton size="small" @click="editItem('endpoints', e)">
                  <component :is="rowAction.icon" :size="13" :stroke-width="1.8" />
                  <span>{{ rowAction.label }}</span>
                </ElButton>
                <RowDelete :key="e.id" :message="deleteMessage('endpoints', packages.routing ? e.id : routeName(e))"
                  :disabled="!canManage || deleting.has('endpoints/' + e.id)" :label="tr('逻辑下线/删除')"
                  @review="cancelPendingEditor" @confirm="confirmDelete('endpoints', e.id, packages.routing ? e.id : routeName(e))" />
              </div>
            </template>
          </ElTableColumn>
        </ElTable>

        <ElTable v-else-if="tab === 'models'" :data="paged" style="width: 100%" :empty-text="tr('暂无匹配记录。')">
          <ElTableColumn :label="packages.routing ? tr('型号 ID / 显示名') : tr('型号')" min-width="210">
            <template #default="{ row: m }">
              <div class="model-heading">
                {{ m.localized?.displayName ?? m.displayName }}
                <ElTag v-if="m.version" type="info" effect="light" size="small" class="mono">{{ m.version }}</ElTag>
                <ElTag v-for="badge in modelBadgesFor(m.tags)" :key="badge.tag" :type="badgeTagType(badge.tone)" effect="light" size="small">{{ badge.label }}</ElTag>
              </div>
              <div v-if="packages.routing || m.modelCode && m.modelCode !== (m.localized?.displayName ?? m.displayName)" class="mono" style="color: var(--text-muted); font-size: 12px">{{ packages.routing ? m.id : m.modelCode }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('厂商 / 分类')" min-width="165">
            <template #default="{ row: m }">
              <ElTooltip :content="m.vendorId || ''" :disabled="!packages.routing || !m.vendorId">
                <span class="model-vendor">{{ m.localized?.vendorName ?? (m.vendorName || m.vendorId) }}<ElTag type="info" effect="light" size="small">{{ m.category }}</ElTag></span>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('上下文 / 最大输出')" min-width="145" class-name="num">
            <template #default="{ row: m }">
              <ElTooltip :content="modelLimits(m, true)" :disabled="modelLimits(m, true) === modelLimits(m)">
                <span>{{ modelLimits(m) }}</span>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('能力标签')" min-width="200">
            <template #default="{ row: m }">
              <div style="display: flex; flex-wrap: wrap; gap: 4px">
                <ElTag v-for="cap in (m.capabilities || []).slice(0, 4)" :key="cap" type="info" effect="light" size="small">{{ cap }}</ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('发布日期')" width="115">
            <template #default="{ row: m }">
              <span class="num">{{ !isEpochDate(m.releaseDate) ? m.releaseDate : (m.releaseMonth || '—') }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')" width="195">
            <template #default="{ row: m }">
              <div class="ep-actions">
                <ElButton size="small" @click="editItem('models', m)">
                  <component :is="rowAction.icon" :size="13" :stroke-width="1.8" />
                  <span>{{ rowAction.label }}</span>
                </ElButton>
                <RowDelete :key="m.id" :message="deleteMessage('models', m.id)"
                  :disabled="!canManage || deleting.has('models/' + m.id)" :label="tr('逻辑下线/删除')"
                  @review="cancelPendingEditor" @confirm="confirmDelete('models', m.id)" />
              </div>
            </template>
          </ElTableColumn>
        </ElTable>

        <ElTable v-else-if="tab === 'providers'" :data="paged" style="width: 100%" :empty-text="tr('暂无匹配记录。')">
          <ElTableColumn :label="packages.routing ? tr('供应商 / ID') : tr('供应商')" min-width="190">
            <template #default="{ row: p }">
              <div style="font-weight: 600">{{ p.localized?.name ?? p.name }}</div>
              <div v-if="packages.routing" class="mono" style="font-size: 11.5px; color: var(--text-muted)">{{ p.id }}</div>
              <div v-if="bailianLocation(p)" class="hint">{{ tr('百炼 · {0}', bailianLocation(p).region.name) }}</div>
              <div v-else-if="p.id === 'bailian-beijing' && !p.baseUrl" class="hint">{{ tr('百炼 · 部署默认地址') }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('默认 Base URL / 凭据')" min-width="250">
            <template #default="{ row: p }">
              <div class="mono" style="font-size: 12px; word-break: break-all">{{ providerDisplayUrl(p) }}</div>
              <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap; margin-top: 4px">
                <ElTag :type="badgeTagType(formatCredentialSummary(p, false).badgeClass)" effect="light" size="small">{{ formatCredentialSummary(p, false).badgeLabel }}</ElTag>
                <span class="mono" style="font-size: 11px; color: var(--text-muted)">{{ formatCredentialSummary(p, false).detail }}</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('说明')" min-width="190">
            <template #default="{ row: p }">
              <span style="font-size: 12.5px; color: var(--text-secondary)">{{ p.description || '—' }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')" width="305">
            <template #default="{ row: p }">
              <div class="ep-actions">
                <ElTooltip v-if="hasPerm('catalog') && !p.providerAuth?.azure" :content="tr('仅获取型号清单，不发送对话。')">
                  <ElButton size="small" @click="openDiscovery(p)">
                    <Compass :size="13" :stroke-width="1.8" />
                    <span>{{ tr('检查连接') }}</span>
                  </ElButton>
                </ElTooltip>
                <ElButton size="small" @click="editItem('providers', p)">
                  <component :is="rowAction.icon" :size="13" :stroke-width="1.8" />
                  <span>{{ rowAction.label }}</span>
                </ElButton>
                <RowDelete :key="p.id" :message="deleteMessage('providers', p.id)"
                  :disabled="!canManage || deleting.has('providers/' + p.id)" :label="tr('逻辑下线/删除')"
                  @review="cancelPendingEditor" @confirm="confirmDelete('providers', p.id)" />
              </div>
            </template>
          </ElTableColumn>
        </ElTable>

        <ElTable v-else :data="paged" style="width: 100%" :empty-text="tr('暂无匹配记录。')">
          <ElTableColumn :label="tr('厂商 ID')" width="150">
            <template #default="{ row: v }">
              <span class="mono" style="font-weight: 600">{{ v.id }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('名称 / Logo')" min-width="200">
            <template #default="{ row: v }">
              <div style="display: flex; align-items: center; gap: 8px">
                <img v-if="v.logoUrl" :src="v.logoUrl" alt="" style="width: 20px; height: 20px; border-radius: 4px; object-fit: contain" />
                <span>{{ v.localized?.name ?? v.name }}</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('说明')" min-width="240">
            <template #default="{ row: v }">
              <span>{{ v.localized?.description ?? (v.description || '—') }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')" width="195">
            <template #default="{ row: v }">
              <div class="ep-actions">
                <ElButton size="small" @click="editItem('vendors', v)">
                  <component :is="rowAction.icon" :size="13" :stroke-width="1.8" />
                  <span>{{ rowAction.label }}</span>
                </ElButton>
                <RowDelete :key="v.id" :message="deleteMessage('vendors', v.id)"
                  :disabled="!canManage || deleting.has('vendors/' + v.id)" :label="tr('逻辑下线/删除')"
                  @review="cancelPendingEditor" @confirm="confirmDelete('vendors', v.id)" />
              </div>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
      <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="total" />
    </div>

    <ChannelOperations :key="'ops-' + session" ref="operations" :tab="tab"
      @navigate="emit('navigate', $event)" @toast="forwardToast" />
    <ChannelImport :key="'import-' + session" ref="channelImport" :active="tab === 'import'" :load-counts="loadCounts"
      :host="catalogDialog?.body" :discovering="workspace === 'discover'" :from-editor="fromEditor" :provider-draft="providerDraft"
      @create="openChoice" @show-import="showImport" @close="cancelWorkspace" @toast="forwardToast" />
    <EditorDialog ref="catalogDialog" class="modal modal-lg" :aria-label="workspace === 'discover' ? tr('发现模型') : tr('模型与渠道')"
      @cancel="cancelWorkspace" />
    <!-- The editor loads its draft before opening ElDialog's lazy body. -->
    <Teleport :to="catalogDialog?.body" :disabled="!catalogDialog?.body">
      <CatalogEditor :visible="workspace === 'editor' && !!catalogDialog?.body"
        :key="'editor-' + session + tab" ref="editor" :data="data" :load-all="loadAll"
        @open="showWorkspace('editor')" @close="closeWorkspace"
        @discover="(provider, dirty) => openDiscovery(provider, true, dirty)" @toast="forwardToast" />
      <CatalogEditor v-if="workspace === 'discover' || workspace === 'fallback'" :visible="workspace === 'fallback'"
        ref="fallbackEditor" :data="data" :load-all="loadAll" :return-label="tr('发现模型')"
        @open="showWorkspace('fallback')" @close="showWorkspace('discover')" @toast="forwardToast" />
    </Teleport>

    <!-- Endpoint Liveness & Protocol Field Compatibility Probe Modal -->
    <EditorDialog ref="probeDialog" @close="!probeDialog?.open && closeProbe()" class="modal modal-lg">
      <div v-if="probeTarget" class="modal-inner">
        <div class="modal-header">
          <div>
            <h3 style="margin: 0; font-size: 15.5px">
              <Activity :size="15" style="vertical-align: -2px; margin-right: 6px; color: var(--accent)" />
              {{ tr('渠道测活与协议字段兼容性体检 ·') }} <span class="mono">{{ packages.routing ? probeTarget.id : routeName(probeTarget) }}</span>
            </h3>
            <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 3px">
              {{ adminSession.mode === 'demo' ? demoHints.probes : tr('查看报告不产生费用。发起体检会逐项调用上游，可能产生费用。') }}
            </div>
          </div>
          <ElButton :aria-label="tr('关闭')" class="btn btn-ghost btn-sm btn-icon" @click="probeDialog?.close()"><X :size="16" /></ElButton>
        </div>

        <div class="modal-body" style="max-height: 70vh; overflow-y: auto">
          <div style="display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap">
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
              <ElSelect
                v-model="probeProtocol"
                class="mono"
                :aria-label="tr('体检协议')"
                :disabled="probeLoading || probePending || editingCompat"
                :teleported="false"
                popper-class="zw-select-popper"
                style="width: 240px; max-width: 100%"
                @change="resetQuote"
              >
                <ElOption v-for="pr in probeTarget.protocols || ['openai-chat']" :key="pr" :value="pr" :label="pr" />
              </ElSelect>
              <ElButton v-if="!probePlan" class="btn btn-primary btn-sm"
                :disabled="probeLoading || estimating || probePending || editingCompat || !hasPerm('catalog') || !supportedProbeProtocols.has(probeProtocol)"
                @click="previewProbe()">
                <RefreshCw :size="13" :class="{ spin: probeLoading || estimating }" />
                <span>{{ probeLoading ? tr('正在执行检测…') : estimating ? tr('读取报价…') : probePending ? tr('请等待原任务') : tr('查看预计费用') }}</span>
              </ElButton>
            </div>
            <div v-if="probeReport?.probedAt" class="num" style="font-size: 12px; color: var(--text-muted)">
              {{ tr('上次体检 {0} · {1} · 基础延迟', probeReport.protocol, fmtTime(probeReport.probedAt)) }} <strong>{{ probeReport.latencyMs }}ms</strong>
              <span v-if="probeReport.upstreamRequestId"> {{ tr('· 上游 ID') }} <code class="mono">{{ probeReport.upstreamRequestId }}</code></span>
            </div>
          </div>

          <div v-if="!supportedProbeProtocols.has(probeProtocol)" class="hint">{{ tr('此协议尚无自动体检方案，不会外发请求。') }}</div>
          <ElAlert v-if="probeFailure" type="warning" :closable="false" show-icon>{{ probeFailure }}</ElAlert>
          <ProbeConfirmation v-if="probePlan" :plan="probePlan" :demo="adminSession.mode === 'demo'"
            @change-model="previewProbe" @cancel="resetQuote" @confirm="executeProbe" />
          <MediaProbeReport v-if="probeReport?.media && probeReport.protocol === probeProtocol" :report="probeReport" :busy="checkingReceipt"
            :can-inspect="canLeaveProbe && !!reportModel(probeTarget, probeReport, probeProtocol)" @refresh="refreshReceipt()" @inspect="inspectMedia" />
          <template v-else-if="probeReport">
            <div v-if="probeReport.requestId" class="hint">{{ tr('体检 ID ·') }} <code>{{ probeReport.requestId }}</code></div>
            <CompatRules :endpoint-id="probeTarget.id" :protocol="probeProtocol" :report="probeReport"
              :busy="probeLoading || estimating || !!probePlan" @editing="editingCompat = $event" @saved="compatSaved" @refresh="compatRefresh" />
          </template>
          <p v-else-if="probeProtocol === 'openai-chat'" class="hint">{{ tr('未读取到兼容配置。请刷新接入点后查看。') }}</p>
        </div>

        <div class="modal-footer" style="justify-content: space-between; flex-wrap: wrap">
          <span v-if="probeReport?.media" class="hint">{{ tr('回查只读取原任务，不会再次生成。') }}</span>
          <span v-else-if="editingCompat" class="hint">{{ tr('请先完成规则编辑或取消复测，再前往其他页面。') }}</span>
          <div v-else-if="canManage" style="display: flex; gap: 6px; flex-wrap: wrap">
            <ElButton v-if="packages.security" class="btn btn-sm" :disabled="!canLeaveProbe" @click="goProbe('outbound')">{{ tr('去出站策略') }}<ArrowUpRight :size="14" /></ElButton>
            <ElButton class="btn btn-sm" :disabled="!canLeaveProbe" @click="goProbe('playground')">{{ tr('去调试台复现') }}<ArrowUpRight :size="14" /></ElButton>
          </div>
          <ElButton class="btn" @click="probeDialog?.close()">{{ tr('关闭') }}</ElButton>
        </div>
      </div>
    </EditorDialog>
  </div>
</template>

<style scoped src="../components/catalog/catalog.css"></style>
<style scoped>
.protocol-support-tags { display: flex; flex-wrap: wrap; gap: 4px; margin-top: 5px; }
.model-vendor { display: inline-flex; flex-wrap: wrap; align-items: center; gap: 6px; max-width: 100%; }
.model-heading { display: flex; align-items: center; flex-wrap: wrap; gap: 4px; font-weight: 600; }
.catalog-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 14px; }
.catalog-actions .search-field { flex: 1 1 180px; max-width: 320px; min-width: 0; }
.catalog-actions .btn { white-space: nowrap; }
@media (max-width: 540px) {
  .catalog-actions .search-field { flex-basis: 100%; max-width: none; }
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
  white-space: nowrap;
}
.ep-primary-line {
  display: flex;
  align-items: baseline;
  gap: 6px;
  flex-wrap: wrap;
  line-height: 1.35;
}
.ep-provider-name {
  font-size: 13px;
  font-weight: 600;
  color: var(--text);
}
.ep-sep {
  color: var(--text-muted);
}
.ep-model-code {
  font-size: 12px;
  color: var(--text-secondary);
}
.ep-cred-line {
  display: flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
  margin-top: 4px;
}
.ep-actions {
  display: inline-flex;
  align-items: center;
  justify-content: flex-start;
  flex-wrap: nowrap;
  gap: 6px;
}
.ep-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}
.ep-actions :deep(.el-button--small) {
  padding: 0 9px;
}
.compact-ep-table .ep-actions .btn-sm:not(.btn-icon) {
  padding: 0 8px;
}
</style>
