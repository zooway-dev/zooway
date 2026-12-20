<script setup>
import { locale, tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import {
  Activity,
  AlertTriangle,
  ArrowRight,
  BarChart3,
  CheckCircle2,
  Clock,
  Cpu,
  Crosshair,
  ExternalLink,
  Filter,
  KeyRound,
  LayoutGrid,
  PieChart,
  Plus,
  RefreshCw,
  RotateCcw,
  Search,
  Server,
  ShieldAlert,
  Timer,
  Trash2,
  TrendingUp,
  X,
  Zap,
} from 'lucide-vue-next'
import DonutChart from '../components/DonutChart.vue'
import MultiSeriesChart from '../components/MultiSeriesChart.vue'
import PaginationBar from '../components/PaginationBar.vue'
import HistoryFilter from '../components/catalog/HistoryFilter.vue'
import { endpointChoices, keyChoices, keyItems, modelChoices, poolChoices, reportTeamItems, teamChoices, updateFilter, userChoices } from '../components/reports/reportChoices.js'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import { DEMO_MODE_ENABLED, adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { formatChargeMoney, formatCount, formatExactDecimal, formatPctRatio, formatTokensCompact, isUnknownSentinel, resolveTimeRange } from '../utils/format.js'
import { contextRange } from '../utils/routeContext.js'

const props = defineProps({
  initialFilter: { type: Object, default: null },
})
const emit = defineEmits(['toast', 'inspect-trace', 'navigate'])

const timeRange = ref(contextRange(props.initialFilter, '24h', adminSession.timeZone))
const analyticsPresets = ['15m', '1h', '6h', '24h', '7d', 'today', 'yesterday']
const resolvedRange = computed(() => resolveTimeRange(timeRange.value, { timeZone: adminSession.timeZone }))
const rangeLabel = computed(() => resolvedRange.value.label)
const loading = ref(false)
const supported = ref(true)
const analytics = ref(null)
const readError = ref('')
let revision = 0
const liveFilterLabels = {
  get teamId() { return tr('团队') },
  get userId() { return tr('用户') },
  keyId: 'API Key',
  get publicModel() { return tr('公开模型') },
  get endpointId() { return tr('接入点') },
  get businessId() { return tr('业务池') },
}
const liveFilterPlaceholders = {
  get teamId() { return tr('团队 ID') },
  get userId() { return tr('用户 ID') },
  keyId: 'Key ID',
  get publicModel() { return tr('模型名') },
  endpointId: 'Endpoint ID',
  get businessId() { return tr('业务 ID') },
}

// Incident Triage Global Filters (Team / User / Key / Public Model / Endpoint / Business Pool)
const filters = reactive({
  teamId: '',
  userId: '',
  keyId: '',
  publicModel: '',
  endpointId: '',
  businessId: '',
})

const optionCatalog = reactive({
  teams: [],
  users: [],
  keys: [],
  models: [],
  endpoints: [],
  businesses: [],
})

const modelShareMetric = ref('tokens') // 'tokens' | 'requests'
const dimTab = ref('model') // 'model' | 'key' | 'endpoint'
const dimQuery = ref('')
const dimPage = ref(1)
const dimPageSize = ref(10)

const slowSort = ref('duration') // 'duration' | 'ttft'
const slowThreshold = ref(2000)
const slowPage = ref(1)
const slowPageSize = ref(10)

// L2 Optional External Dashboards (Grafana / Kibana)
const showExternal = ref(false)
const externalDashboards = ref([])
const activeExternalId = ref('')
const extModal = ref(null)
const extForm = reactive({ name: '', kind: 'grafana', url: '', embed: true })

const summary = computed(() => analytics.value?.summary || {})
const noRequests = computed(() => summary.value.totalRequests === 0 || summary.value.totalRequests === '0')
const diagnosis = computed(() => analytics.value?.diagnosis || null)
const series = computed(() => analytics.value?.timeSeries || [])
const timeLabels = computed(() => series.value.map(p => p.at ? fmtTime(p.at) : p.label))
const statusRows = computed(() => analytics.value?.statusBreakdown || [])

const totalTrafficSeries = computed(() => [
  { key: 'total', label: tr('总调用量'), color: '#0071e3', values: series.value.map(p => Number(p.total || 0)) },
])
const non200Series = computed(() => analytics.value?.non200ByModelSeries || [])
const ttftSeries = computed(() => analytics.value?.modelTtftSeries || [])
const tokenSeries = computed(() => analytics.value?.modelTokenSeries || [])

const choices = computed(() => {
  const { teamId, userId, publicModel } = filters
  if (adminSession.mode === 'demo') {
    const keys = optionCatalog.keys.filter(k => !teamId || k.teamId === teamId)
    const users = teamId ? [...new Set(keys.map(k => k.ownerUser).filter(Boolean))] : optionCatalog.users
    return {
      teamId: { items: optionCatalog.teams },
      userId: { items: users.map(id => ({ id })) },
      keyId: { items: keyItems(keys.filter(k => !userId || k.ownerUser === userId)) },
      publicModel: { items: optionCatalog.models.map(id => ({ id })) },
      endpointId: { items: optionCatalog.endpoints.map(id => ({ id })) },
      businessId: { items: optionCatalog.businesses.filter(id => !teamId || keys.some(k => k.businessIds?.includes(id))).map(id => ({ id })) },
    }
  }
  // Key options from accounts are team-wide. Under a member filter, only suggest keys
  // from this member's traffic. The server, not a mutable login, identifies the owner.
  const rows = (analytics.value?.byKey || []).filter(k => !teamId || k.teamId === teamId)
  const businesses = new Set((analytics.value?.slowRequests || []).map(row => row.businessId).filter(Boolean))
  return {
    teamId: { loadPage: teamChoices(), items: reportTeamItems(rows) },
    userId: { loadPage: userChoices(teamId) },
    keyId: { loadPage: userId ? undefined : keyChoices(teamId), items: keyItems(rows) },
    publicModel: { loadPage: modelChoices() },
    endpointId: { loadPage: endpointChoices() },
    businessId: { loadPage: poolChoices(teamId, publicModel), items: Array.from(businesses, id => ({ id })) },
  }
})

const activeFilterCount = computed(() =>
  ['teamId', 'userId', 'keyId', 'publicModel', 'endpointId', 'businessId'].filter(k => Boolean(filters[k])).length,
)

const modelDonutItems = computed(() => {
  const rows = [...(analytics.value?.byModel || [])]
  return rows
    .map(r => {
      const value = Number(modelShareMetric.value === 'tokens' ? r.tokens : r.requests) || 0
      return {
        label: r.id,
        value,
        valueText: modelShareMetric.value === 'tokens' ? fmtTokens(value) : fmtInt(value),
      }
    })
    .filter(r => r.value > 0)
    .sort((a, b) => b.value - a.value)
})
const modelDonutTotal = computed(() => modelShareMetric.value === 'tokens' && !analytics.value?.byModel?.some(r => r.tokens != null)
  ? null : modelDonutItems.value.reduce((s, r) => s + r.value, 0))

const keyDonutItems = computed(() => {
  const rows = [...(analytics.value?.byKey || [])]
  return rows
    .map(r => {
      const value = r.tokens
      return { key: r.id, label: r.name ?? r.id, value, valueText: fmtTokens(value) }
    })
    .filter(r => r.value > 0)
    .sort((a, b) => b.value - a.value)
})
const keyDonutTotal = computed(() => analytics.value?.byKey?.some(r => r.tokens != null)
  ? keyDonutItems.value.reduce((s, r) => s + Number(r.value), 0) : null)

const keyStatusMatrix = computed(() => analytics.value?.keyStatusMatrix || [])

const activeDimRows = computed(() => {
  const q = dimQuery.value.trim().toLowerCase()
  const src = dimTab.value === 'model'
    ? (analytics.value?.byModel || [])
    : dimTab.value === 'key'
      ? (analytics.value?.byKey || [])
      : (analytics.value?.byEndpoint || [])
  if (!q) return src
  return src.filter(r => Object.values(r).some(v => String(v ?? '').toLowerCase().includes(q)))
})

const maxDimRequests = computed(() => Math.max(1, ...activeDimRows.value.map(r => Number(r.requests || 0))))
const pagedDimRows = computed(() =>
  activeDimRows.value.slice((dimPage.value - 1) * dimPageSize.value, dimPage.value * dimPageSize.value),
)

const filteredSlow = computed(() => {
  const list = [...(analytics.value?.slowRequests || [])].filter(r => {
    const val = slowSort.value === 'ttft' ? r.ttftMs : r.durationMs
    return val != null && Number(val) >= slowThreshold.value
  })
  list.sort((a, b) => (slowSort.value === 'ttft' ? Number(b.ttftMs ?? -1) - Number(a.ttftMs ?? -1) : Number(b.durationMs ?? -1) - Number(a.durationMs ?? -1)))
  return list
})
const pagedSlow = computed(() =>
  filteredSlow.value.slice((slowPage.value - 1) * slowPageSize.value, slowPage.value * slowPageSize.value),
)

const activeExternal = computed(() =>
  externalDashboards.value.find(d => d.id === activeExternalId.value) || externalDashboards.value[0] || null,
)

function resolvedExternalUrl(dash) {
  if (!dash?.url) return ''
  const sep = dash.url.includes('?') ? '&' : '?'
  const r = resolvedRange.value
  if (r.mode === 'absolute' && Number.isFinite(r.fromMs) && Number.isFinite(r.toMs)) {
    return `${dash.url}${sep}from=${r.fromMs}&to=${r.toMs}`
  }
  return `${dash.url}${sep}from=now-${encodeURIComponent(r.preset || '24h')}&to=now`
}

function resetFilters() {
  Object.assign(filters, { teamId: '', userId: '', keyId: '', publicModel: '', endpointId: '', businessId: '' })
}

function focusByDimension(patch) {
  Object.assign(filters, patch)
  window.scrollTo({ top: 0, behavior: 'smooth' })
}

function openAddExternal() {
  Object.assign(extForm, { name: '', kind: 'grafana', url: '', embed: true })
  extModal.value?.showModal()
}

function applyPreset(preset) {
  if (preset === 'traffic') {
    Object.assign(extForm, { name: tr('Grafana · 模型流量与异常大盘'), kind: 'grafana', url: 'http://localhost:3000/d/zooway-traffic/traffic?kiosk=tv', embed: true })
  } else if (preset === 'jvm') {
    Object.assign(extForm, { name: tr('Grafana · JVM 与 Netty 深度监控'), kind: 'grafana', url: 'http://localhost:3000/d/zooway-jvm/jvm-netty?kiosk=tv', embed: true })
  } else {
    Object.assign(extForm, { name: tr('Kibana · 原始 Trace 日志检索'), kind: 'kibana', url: 'http://localhost:5601/app/discover?embed=true', embed: false })
  }
}

async function saveExternal() {
  if (!extForm.name.trim() || !extForm.url.trim()) return
  const next = [...externalDashboards.value, { id: `ext-${Date.now()}`, name: extForm.name.trim(), kind: extForm.kind, url: extForm.url.trim(), embed: !!extForm.embed }]
  const res = await controlApi.saveExternalDashboards(next)
  externalDashboards.value = next
  activeExternalId.value = next[next.length - 1].id
  extModal.value?.close()
  emit('toast', res.supported ? tr('已添加外部监控大盘') : tr('当前后端尚未开放配置接口，仅在本次视图生效'), res.supported ? 'ok' : 'info')
}

async function removeExternal(id) {
  const next = externalDashboards.value.filter(d => d.id !== id)
  await controlApi.saveExternalDashboards(next)
  externalDashboards.value = next
  activeExternalId.value = next[0]?.id || ''
  emit('toast', tr('已移除外部大盘配置'), 'info')
}

function fmtInt(n) {
  return formatCount(n, tr('未知'))
}

function fmtTokens(n) {
  return formatTokensCompact(n, tr('未知'))
}

function fmtPct(ratio) {
  return formatPctRatio(ratio, tr('未知'), 2)
}

function fmtMs(n) {
  if (n == null || n === '') return tr('未知')
  const v = Number(n)
  if (!Number.isFinite(v) || v < 0) return tr('未知')
  return `${Math.round(v).toLocaleString(locale.value)} ms`
}

function fmtStatus(code) {
  if (code == null || Number(code) < 0) return tr('未知')
  return String(code)
}

async function loadOptionsIfEmpty() {
  if (optionCatalog.keys.length && adminSession.mode === 'demo') return
  try {
    const res = await controlApi.getAnalytics({ range: '24h' })
    if (res.data) {
      optionCatalog.teams = res.data.filterOptions?.teams || []
      optionCatalog.users = res.data.filterOptions?.users || []
      optionCatalog.businesses = res.data.filterOptions?.businesses || []
      optionCatalog.keys = res.data.filterOptions?.keys || res.data.byKey || []
      optionCatalog.models = (res.data.byModel || []).map(m => m.id)
      optionCatalog.endpoints = (res.data.byEndpoint || []).map(e => e.id)
    }
  } catch {}
}

async function load() {
  const current = ++revision
  analytics.value = null
  readError.value = ''
  loading.value = true
  try {
    if (adminSession.mode === 'demo') await loadOptionsIfEmpty()
    const r = resolvedRange.value
    const [res, ext] = await Promise.all([
      controlApi.getAnalytics({
        range: r.mode === 'relative' ? (r.preset || '24h') : '24h',
        from: r.mode === 'absolute' ? r.from : undefined,
        to: r.mode === 'absolute' ? r.to : undefined,
        ...filters,
      }),
      controlApi.getExternalDashboards().catch(() => ({ items: [] })),
    ])
    if (current !== revision) return
    supported.value = res.supported
    analytics.value = res.data
    externalDashboards.value = ext.items || []
    if (!activeExternalId.value && externalDashboards.value.length) {
      activeExternalId.value = externalDashboards.value[0].id
    }
  } catch (e) {
    if (current === revision) readError.value = e.message
  } finally {
    if (current === revision) loading.value = false
  }
}

for (const field of Object.keys(filters)) filters[field] = props.initialFilter?.[field] || ''
if (props.initialFilter?.model) filters.publicModel = props.initialFilter.model

function analysisContext(row = {}) {
  const { from, to } = resolvedRange.value
  return { ...filters, teamId: row.teamId || filters.teamId, model: row.publicModel || filters.publicModel,
    keyId: row.keyId || filters.keyId, endpointId: row.endpointId || filters.endpointId,
    businessId: row.businessId || filters.businessId,
    requestId: row.requestId || props.initialFilter?.requestId, from, to }
}

onMounted(load)
watch(locale, () => {
  optionCatalog.keys = []
  load()
})
watch(() => [adminSession.mode, filters.teamId, filters.userId, filters.keyId, filters.publicModel, filters.endpointId, filters.businessId], load)
watch(timeRange, load, { deep: true })
watch([dimTab, dimQuery], () => { dimPage.value = 1 })
watch([slowSort, slowThreshold], () => { slowPage.value = 1 })
</script>

<template>
  <div>
    <div class="page-head">
      <div style="flex: 1; min-width: 260px">
        <h1>{{ tr('流量与性能分析') }}</h1>
        <p>{{ tr('实时观测调用趋势、状态码分布、分模型首响 TTFT 与异常热点，支持按团队/Key 一键下钻排障。') }}</p>
      </div>
      <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap; flex-shrink: 0">
        <TimeRangePicker
          v-model="timeRange"
          :presets="analyticsPresets"
          :time-zone="adminSession.timeZone"
          :max-days="31"
        />
        <button class="btn" :class="{ 'btn-primary': showExternal }" type="button" @click="showExternal = !showExternal">
          <LayoutGrid :size="14" :stroke-width="1.8" />
          <span>{{ tr('外部大盘') }}</span>
          <span v-if="externalDashboards.length" class="ext-count">{{ externalDashboards.length }}</span>
        </button>
        <button class="btn" type="button" @click="load" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </button>
      </div>
    </div>

    <!-- Incident Triage Global Filter Bar -->
    <section class="card triage-bar">
      <div class="triage-head">
        <span class="triage-title"><Filter :size="14" style="color: var(--accent)" /> {{ tr('报障下钻筛选') }}</span>
        <span style="font-size: 12px; color: var(--text-muted)">{{ tr('选中任意条件将联动重算下方全部趋势图、异常分布与慢请求，并自动比对全平台基线') }}</span>
        <button v-if="activeFilterCount > 0" type="button" class="btn btn-sm btn-ghost" style="margin-left: auto" @click="resetFilters">
          <RotateCcw :size="13" /> {{ tr('重置筛选 ({0})', activeFilterCount) }}
        </button>
      </div>
      <div class="triage-grid">
        <div v-for="(label, name) in liveFilterLabels" :key="name" class="field">
          <label :for="'traffic-' + name">{{ label }}</label>
          <HistoryFilter :input-id="'traffic-' + name" :label="label" lazy :placeholder="liveFilterPlaceholders[name]"
            v-bind="choices[name]" :model-value="filters[name]" @update:model-value="updateFilter(filters, name, $event)" />
        </div>
      </div>
      <span class="sub">{{ tr('可直接填历史 ID。业务池按业务 ID 筛选。切换团队会清除成员、Key 和业务 ID，切换成员会清除 Key。') }}</span>
    </section>

    <!-- Single-Point vs Global Blast-Radius Diagnosis Banner -->
    <div v-if="diagnosis && (Number(summary.totalRequests || 0) > 0 || activeFilterCount > 0)" class="blast-banner" :class="`blast-${diagnosis.severity}`">
      <div class="blast-main">
        <div class="blast-top">
          <ShieldAlert v-if="diagnosis.severity === 'warn'" :size="15" style="flex-shrink: 0" />
          <CheckCircle2 v-else :size="15" style="flex-shrink: 0" />
          <span class="badge" :class="diagnosis.severity === 'warn' ? 'badge-warn' : diagnosis.severity === 'ok' ? 'badge-ok' : 'badge-info'">{{ diagnosis.scopeLabel }}</span>
          <strong>{{ diagnosis.headline }}</strong>
        </div>
        <div class="blast-detail">{{ diagnosis.detail }}</div>
      </div>
      <div v-if="diagnosis.actionRoute === 'cluster' || hasPerm('catalog')" class="blast-actions">
        <button class="btn btn-sm" type="button" @click="emit('navigate', diagnosis.actionRoute, analysisContext())">
          <span>{{ diagnosis.actionLabel }}</span>
          <ArrowRight :size="13" />
        </button>
      </div>
    </div>

    <!-- L2 Optional External Dashboards Drawer -->
    <section v-if="showExternal" class="card section-gap">
      <div class="card-header">
        <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
          <h2><ExternalLink :size="15" style="color: var(--accent)" /> {{ tr('外部监控面板') }}</h2>
          <select v-if="externalDashboards.length" v-model="activeExternalId" class="select" style="width: auto; min-width: 240px">
            <option v-for="d in externalDashboards" :key="d.id" :value="d.id">{{ d.name }} ({{ d.kind.toUpperCase() }})</option>
          </select>
        </div>
        <div style="display: flex; gap: 8px; align-items: center">
          <a v-if="activeExternal" :href="resolvedExternalUrl(activeExternal)" target="_blank" rel="noopener noreferrer" class="btn btn-sm"><ExternalLink :size="13" /> {{ tr('新窗口打开') }}</a>
          <button v-if="activeExternal && hasPerm('operations')" class="btn btn-sm btn-ghost" type="button" @click="removeExternal(activeExternal.id)"><Trash2 :size="13" /></button>
          <button v-if="hasPerm('operations')" class="btn btn-sm btn-primary" type="button" @click="openAddExternal"><Plus :size="13" /> {{ tr('绑定大盘') }}</button>
        </div>
      </div>
      <div class="card-body">
        <div v-if="!externalDashboards.length" class="ext-empty">
          <p style="margin: 0 0 6px; font-weight: 600">{{ tr('零依赖开箱模式（尚未绑定外部 Grafana / Kibana）') }}</p>
          <p style="margin: 0 0 12px; font-size: 12.5px; color: var(--text-secondary)">
            {{ tr('如需查看长期趋势，有运营权限的管理员可在此添加 Grafana 或 Kibana 面板地址。') }}
          </p>
          <button v-if="hasPerm('operations')" class="btn btn-sm" type="button" @click="openAddExternal"><Plus :size="13" /> {{ tr('配置外部 Grafana / Kibana 地址') }}</button>
        </div>
        <div v-else-if="activeExternal && activeExternal.embed" class="ext-frame-wrap">
          <div class="ext-frame-bar mono">
            <span>{{ tr('嵌入地址：{0}', resolvedExternalUrl(activeExternal)) }}</span>
            <span>{{ tr('时间范围：{0}', rangeLabel) }}</span>
          </div>
          <iframe :src="resolvedExternalUrl(activeExternal)" class="ext-iframe" :title="tr('外部看板')" referrerpolicy="no-referrer" />
        </div>
      </div>
    </section>

    <div v-if="readError" class="alert alert-warn section-gap" role="alert">{{ readError }}</div>
    <div v-else-if="!supported" class="alert alert-warn section-gap">
      {{ tr('当前实时后端尚未开放聚合统计接口') }} <code class="mono">GET /admin/analytics/overview</code>{{ tr('（已登记在') }} <code class="mono">docs/frontend-api-gaps.md</code>{{ tr('）') }}<template v-if="DEMO_MODE_ENABLED">{{ demoHints.analytics }}</template>{{ tr('。') }}
    </div>

    <template v-if="analytics">
      <!-- 4 KPI Cards -->
      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ activeFilterCount ? tr('当前范围调用量') : tr('总调用量') }} ({{ rangeLabel }})</span><Activity :size="15" style="color: var(--accent)" /></div>
          <div class="kpi-value num">{{ fmtInt(summary.totalRequests) }}</div>
          <div v-if="noRequests" class="kpi-sub">{{ tr('当前时段无请求') }}</div>
          <div v-else class="kpi-sub">{{ tr('平均 {0} QPS · 峰值 {1} QPS', summary.qpsAvg != null && Number(summary.qpsAvg) >= 0 ? Number(summary.qpsAvg).toLocaleString(locale, { maximumFractionDigits: 3 }) : tr('未知'), summary.qpsPeak != null && Number(summary.qpsPeak) >= 0 ? summary.qpsPeak : tr('未知')) }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('成功率 / 状态分布') }}</span><CheckCircle2 :size="15" style="color: var(--ok)" /></div>
          <div class="kpi-value num" :style="{ color: !noRequests && summary.successRate != null && Number(summary.successRate) >= 0 ? 'var(--ok)' : 'var(--text-muted)' }">{{ noRequests ? '—' : fmtPct(summary.successRate) }}</div>
          <div v-if="noRequests" class="kpi-sub">{{ tr('暂无样本') }}</div>
          <div v-else class="kpi-sub num">2xx {{ fmtInt(summary.count2xx) }} · <span style="color: var(--warn)">4xx {{ fmtInt(summary.count4xx) }}</span> · <span style="color: var(--danger)">5xx {{ fmtInt(summary.count5xx) }}</span></div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('端到端延迟 (P95 / P99)') }}</span><Timer :size="15" style="color: var(--info)" /></div>
          <div class="kpi-value num" :class="{ 'empty-metric': noRequests }">
            <template v-if="!noRequests && summary.p95Ms != null && Number(summary.p95Ms) >= 0">{{ fmtInt(summary.p95Ms) }} <span style="font-size: 13px; color: var(--text-muted)">ms</span></template>
            <template v-else>—</template>
          </div>
          <div v-if="noRequests" class="kpi-sub">{{ tr('暂无样本') }}</div>
          <div v-else class="kpi-sub num">{{ tr('P50 {0} · P99 {1} · 首响 {2}', fmtMs(summary.p50Ms), fmtMs(summary.p99Ms), fmtMs(summary.avgTtftMs)) }}</div>
        </div>
        <div v-if="noRequests || 'totalTokens' in summary" class="kpi-card">
          <div class="kpi-label"><span>{{ tr('Token 吞吐 / 缓存命中') }}</span><Zap :size="15" style="color: var(--warn)" /></div>
          <div class="kpi-value num" :class="{ 'empty-metric': noRequests }">{{ noRequests ? '—' : fmtTokens(summary.totalTokens) }}</div>
          <div v-if="noRequests" class="kpi-sub">{{ tr('暂无样本') }}</div>
          <div v-else class="kpi-sub num">{{ tr('Prompt 缓存命中率 {0}', fmtPct(summary.cacheHitRate)) }}</div>
        </div>
      </div>

      <!-- SECTION 1: Overall Traffic Trend + HTTP 200/4xx/5xx Status Breakdown (Spacious, Unfolded) -->
      <div class="analytics-grid section-gap">
        <section class="card">
          <div class="card-header">
            <h2><TrendingUp :size="15" style="color: var(--accent)" /> {{ tr('总调用量波动趋势') }}</h2>
            <span style="font-size: 12px; color: var(--text-muted)">{{ tr('悬停节点查看精确读数') }}</span>
          </div>
          <div class="card-body">
            <MultiSeriesChart :labels="timeLabels" :series="totalTrafficSeries" :unit="tr('次')" stat-mode="sum" area-single :height="210" />
          </div>
        </section>

        <section class="card">
          <div class="card-header">
            <h2><BarChart3 :size="15" style="color: var(--info)" /> {{ tr('HTTP 状态码分布 (200 / 4xx / 5xx)') }}</h2>
          </div>
          <div class="card-body">
            <div class="status-bar-track">
              <div class="sb-ok" :style="{ width: ((summary.count2xx / Math.max(1, summary.totalRequests)) * 100).toFixed(2) + '%' }" />
              <div class="sb-warn" :style="{ width: (100 * summary.count4xx / Math.max(1, summary.totalRequests)).toFixed(2) + '%' }" />
              <div class="sb-err" :style="{ width: (100 * summary.count5xx / Math.max(1, summary.totalRequests)).toFixed(2) + '%' }" />
            </div>
            <div class="status-list">
              <div v-if="!statusRows.length" class="sub" style="padding: 16px 0; text-align: center">{{ tr('当前时间窗口内暂无 HTTP 请求状态记录') }}</div>
              <div v-for="s in statusRows" :key="s.code" class="status-row">
                <div class="sr-left">
                  <span class="badge mono" :class="s.group === '2xx' ? 'badge-ok' : s.group === '4xx' ? 'badge-warn' : s.group === '5xx' ? 'badge-danger' : ''">{{ s.group == null ? tr('未知') : s.code }}</span>
                  <span class="sr-label">{{ s.label }}</span>
                </div>
                <div class="sr-right num">
                  <strong>{{ fmtInt(s.count) }}</strong>
                  <span class="sr-share">{{ s.share.toFixed(2) }}%</span>
                </div>
              </div>
            </div>
          </div>
        </section>
      </div>

      <template v-if="Array.isArray(analytics.byModel)">
      <!-- SECTION 2: Unfolded High-Cardinality Non-200 by Model (Scrollable Right Legend Table) -->
      <section class="card section-gap">
        <div class="card-header">
          <h2><AlertTriangle :size="15" style="color: var(--danger)" /> {{ tr('各模型非 200 响应趋势') }}</h2>
          <span style="font-size: 12px; color: var(--text-muted)">{{ tr('独立观测各模型 4xx/5xx 尖峰，点击右侧图例可独显单条异常曲线') }}</span>
        </div>
        <div class="card-body">
          <MultiSeriesChart :labels="timeLabels" :series="non200Series" :unit="tr('次')" stat-mode="sum" :height="220" />
        </div>
      </section>

      <!-- SECTION 3: Unfolded High-Cardinality Per-Model TTFT (10+ Models, Scrollable Legend) -->
      <section class="card section-gap">
        <div class="card-header">
          <h2><Timer :size="15" style="color: var(--info)" /> {{ tr('各模型流式首响 TTFT 趋势 (ms)') }}</h2>
          <span style="font-size: 12px; color: var(--text-muted)">{{ tr('右侧图例支持搜索与滚动，数十个模型同屏不溢出') }}</span>
        </div>
        <div class="card-body">
          <MultiSeriesChart :labels="timeLabels" :series="ttftSeries" unit="ms" stat-mode="avg" :height="220" />
        </div>
      </section>

      <!-- SECTION 4: Unfolded High-Cardinality Per-Model Token Consumption -->
      <section class="card section-gap">
        <div class="card-header">
          <h2><Zap :size="15" style="color: var(--warn)" /> {{ tr('各模型 Token 消耗趋势 (M)') }}</h2>
          <span style="font-size: 12px; color: var(--text-muted)">{{ tr('识别突发大流量消耗模型与时段波峰') }}</span>
        </div>
        <div class="card-body">
          <MultiSeriesChart :labels="timeLabels" :series="tokenSeries" unit="M" stat-mode="sum" :height="220" />
        </div>
      </section>

      <!-- SECTION 5: Unfolded Model Share & Key Share Donuts (Shared DonutChart Component) -->
      <div class="share-grid section-gap">
        <section class="card">
          <div class="card-header">
            <h2><PieChart :size="15" style="color: var(--accent)" /> {{ tr('模型消耗占比（共 {0} 个模型）', modelDonutItems.length) }}</h2>
            <div class="tabs" style="margin: 0">
              <button type="button" class="tab-btn" :class="{ active: modelShareMetric === 'tokens' }" @click="modelShareMetric = 'tokens'">{{ tr('按 Token') }}</button>
              <button type="button" class="tab-btn" :class="{ active: modelShareMetric === 'requests' }" @click="modelShareMetric = 'requests'">{{ tr('按调用量') }}</button>
            </div>
          </div>
          <div class="card-body">
            <DonutChart
              :items="modelDonutItems"
              :center-value="noRequests ? '—' : modelShareMetric === 'tokens' ? fmtTokens(modelDonutTotal) : fmtInt(modelDonutTotal)"
              :center-label="modelShareMetric === 'tokens' ? tr('总 Tokens') : tr('总调用')"
              :mono-labels="true"
            />
          </div>
        </section>

        <section class="card">
          <div class="card-header">
            <h2><KeyRound :size="15" style="color: var(--warn)" /> {{ tr('团队 / API Key Token 消耗占比') }}</h2>
          </div>
          <div class="card-body">
            <DonutChart
              :items="keyDonutItems"
              :center-value="noRequests ? '—' : fmtTokens(keyDonutTotal)"
              center-label="Top Keys"
            />
          </div>
        </section>
      </div>

      <!-- SECTION 6: Dedicated Unfolded Key × Non-200 Anomaly Cross Matrix -->
      <section v-if="Array.isArray(analytics.keyStatusMatrix)" class="card section-gap">
        <div class="card-header">
          <h2><ShieldAlert :size="15" style="color: var(--danger)" /> {{ tr('团队 / Key × 非 200 状态异常交叉表') }}</h2>
          <span style="font-size: 12px; color: var(--text-muted)">{{ tr('一眼区分单个客户高频报错还是全站扩散；点击右侧准星立即聚焦排查') }}</span>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>{{ tr('团队 / API Key') }}</th>
                <th>{{ tr('Key 前缀') }}</th>
                <th>{{ tr('异常状态码') }}</th>
                <th style="text-align: right">{{ tr('异常次数') }}</th>
                <th style="text-align: right">{{ tr('占该 Key 调用比') }}</th>
                <th style="text-align: right">{{ tr('最近发生') }}</th>
                <th style="text-align: right">{{ tr('聚焦排查') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(r, idx) in keyStatusMatrix" :key="idx">
                <td>
                  <span style="font-weight: 600">{{ r.keyName }}</span>
                  <span style="font-size: 12px; color: var(--text-muted); margin-left: 8px">{{ r.team }}</span>
                </td>
                <td class="mono" style="font-size: 12px; color: var(--text-muted)">{{ r.prefix }}</td>
                <td><span class="badge mono" :class="r.status.startsWith('5') ? 'badge-danger' : 'badge-warn'">{{ r.status }}</span></td>
                <td class="num" style="text-align: right; font-weight: 650">{{ r.count }}</td>
                <td class="num" style="text-align: right; color: var(--text-secondary)">{{ r.sharePct.toFixed(2) }}%</td>
                <td class="num" style="text-align: right; color: var(--text-muted)">{{ fmtTime(r.lastSeen) }}</td>
                <td style="text-align: right">
                  <button
                    class="btn btn-sm"
                    type="button"
                    :disabled="!r.keyId"
                    @click="focusByDimension({ keyId: r.keyId })"
                  >
                    <Crosshair :size="13" /> {{ tr('聚焦') }}
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <!-- SECTION 7: Multi-Dimensional Breakdown Table -->
      <section class="card section-gap">
        <div class="card-header">
          <div style="display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
            <h2>{{ tr('多维度调用量与健康细分') }}</h2>
            <div class="tabs" style="margin: 0">
              <button type="button" class="tab-btn" :class="{ active: dimTab === 'model' }" @click="dimTab = 'model'"><Cpu :size="13" /> {{ tr('按模型 ({0})', (analytics.byModel || []).length) }}</button>
              <button type="button" class="tab-btn" :class="{ active: dimTab === 'key' }" @click="dimTab = 'key'"><KeyRound :size="13" /> {{ tr('按 API Key') }}</button>
              <button type="button" class="tab-btn" :class="{ active: dimTab === 'endpoint' }" @click="dimTab = 'endpoint'"><Server :size="13" /> {{ tr('按接入点') }}</button>
            </div>
          </div>
          <div style="position: relative; width: 220px">
            <Search :size="14" style="position: absolute; left: 10px; top: 9px; color: var(--text-muted); pointer-events: none" />
            <input v-model="dimQuery" class="input" style="padding-left: 30px" :placeholder="tr('过滤名称 / ID…')" />
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr v-if="dimTab === 'model'">
                <th>{{ tr('公开模型') }}</th>
                <th>{{ tr('调用量占比') }}</th>
                <th style="text-align: right">{{ tr('成功率') }}</th>
                <th style="text-align: right">4xx / 5xx</th>
                <th style="text-align: right">{{ tr('P95 / 首响') }}</th>
                <th style="text-align: right">Tokens</th>
                <th style="text-align: right">{{ tr('期间营收') }}</th>
                <th style="text-align: right">{{ tr('下钻') }}</th>
              </tr>
              <tr v-else-if="dimTab === 'key'">
                <th>{{ tr('API Key / 归属用户') }}</th>
                <th>{{ tr('所属团队') }}</th>
                <th>{{ tr('调用量占比') }}</th>
                <th style="text-align: right">{{ tr('成功率') }}</th>
                <th style="text-align: right">4xx / 5xx</th>
                <th style="text-align: right">Tokens</th>
                <th style="text-align: right">{{ tr('P95 / 首响') }}</th>
                <th style="text-align: right">{{ tr('下钻') }}</th>
              </tr>
              <tr v-else>
                <th>{{ tr('Endpoint ID / 供应商') }}</th>
                <th>{{ tr('调用量占比') }}</th>
                <th style="text-align: right">{{ tr('成功率') }}</th>
                <th style="text-align: right">4xx / 5xx</th>
                <th style="text-align: right">{{ tr('触发换站') }}</th>
                <th style="text-align: right">{{ tr('P95 / 首响') }}</th>
                <th style="text-align: right">{{ tr('下钻') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in pagedDimRows" :key="row.id">
                <template v-if="dimTab === 'model'">
                  <td class="mono" style="font-weight: 600; white-space: nowrap">{{ row.id }}</td>
                  <td style="min-width: 160px">
                    <div class="bar-cell num">
                      <span class="bar-val">{{ fmtInt(row.requests) }}</span>
                      <div class="bar-track"><div class="bar-fill" :style="{ width: ((row.requests / maxDimRequests) * 100).toFixed(1) + '%' }" /></div>
                    </div>
                  </td>
                  <td class="num" style="text-align: right"><span class="badge badge-ok">{{ fmtPct(row.successRate) }}</span></td>
                  <td class="num" style="text-align: right"><span style="color: var(--warn)">{{ row.s4xx }}</span> / <span style="color: var(--danger)">{{ row.s5xx }}</span></td>
                  <td class="num" style="text-align: right">{{ fmtInt(row.p95Ms) }}ms <span style="color: var(--text-muted)">/ {{ fmtInt(row.ttftMs) }}ms</span></td>
                  <td class="num" style="text-align: right">{{ fmtTokens(row.tokens) }}</td>
                  <td class="num" style="text-align: right; font-weight: 600"
                    :title="isUnknownSentinel(row.revenue) ? '—' : formatExactDecimal(row.revenue, row.currency || 'CNY')">{{ formatChargeMoney(row.revenue, row.currency || 'CNY') }}</td>
                  <td style="text-align: right">
                    <button class="btn btn-sm btn-ghost" type="button" :title="tr('聚焦此模型')" @click="focusByDimension({ publicModel: row.id })"><Crosshair :size="13" /></button>
                  </td>
                </template>

                <template v-else-if="dimTab === 'key'">
                  <td>
                    <div style="font-weight: 600">{{ row.name }}</div>
                    <div class="mono" style="font-size: 11.5px; color: var(--text-muted)">{{ row.prefix }} · {{ row.ownerUser }}</div>
                  </td>
                  <td><span>{{ row.team }}</span><span v-if="row.tier === 'KA'" class="badge badge-brand" style="margin-left: 6px">KA</span></td>
                  <td style="min-width: 140px">
                    <div class="bar-cell num">
                      <span class="bar-val">{{ fmtInt(row.requests) }}</span>
                      <div class="bar-track"><div class="bar-fill" :style="{ width: ((row.requests / maxDimRequests) * 100).toFixed(1) + '%' }" /></div>
                    </div>
                  </td>
                  <td class="num" style="text-align: right"><span class="badge badge-ok">{{ fmtPct(row.successRate) }}</span></td>
                  <td class="num" style="text-align: right"><span style="color: var(--warn)">{{ row.s4xx }}</span> / <span style="color: var(--danger)">{{ row.s5xx }}</span></td>
                  <td class="num" style="text-align: right">{{ fmtTokens(row.tokens) }}</td>
                  <td class="num" style="text-align: right">{{ fmtInt(row.p95Ms) }}ms <span style="color: var(--text-muted)">/ {{ fmtInt(row.ttftMs) }}ms</span></td>
                  <td style="text-align: right">
                    <button class="btn btn-sm btn-ghost" type="button" :title="tr('聚焦此 API Key')" @click="focusByDimension({ keyId: row.id })"><Crosshair :size="13" /></button>
                  </td>
                </template>

                <template v-else>
                  <td>
                    <div class="mono" style="font-weight: 600">{{ row.id }}</div>
                    <div style="font-size: 11.5px; color: var(--text-muted)">{{ row.provider }}</div>
                  </td>
                  <td style="min-width: 160px">
                    <div class="bar-cell num">
                      <span class="bar-val">{{ fmtInt(row.requests) }}</span>
                      <div class="bar-track"><div class="bar-fill" :style="{ width: ((row.requests / maxDimRequests) * 100).toFixed(1) + '%' }" /></div>
                    </div>
                  </td>
                  <td class="num" style="text-align: right"><span class="badge" :class="row.successRate >= 0.99 ? 'badge-ok' : 'badge-warn'">{{ fmtPct(row.successRate) }}</span></td>
                  <td class="num" style="text-align: right"><span style="color: var(--warn)">{{ row.s4xx }}</span> / <span style="color: var(--danger)">{{ row.s5xx }}</span></td>
                  <td class="num" style="text-align: right"><span v-if="row.failoverOut > 0" class="badge badge-warn">{{ tr('{0} 次', row.failoverOut) }}</span><span v-else style="color: var(--text-muted)">{{ fmtInt(row.failoverOut) }}</span></td>
                  <td class="num" style="text-align: right">{{ fmtInt(row.p95Ms) }}ms <span style="color: var(--text-muted)">/ {{ fmtInt(row.ttftMs) }}ms</span></td>
                  <td style="text-align: right">
                    <button class="btn btn-sm btn-ghost" type="button" :title="tr('聚焦此接入点')" @click="focusByDimension({ endpointId: row.id })"><Crosshair :size="13" /></button>
                  </td>
                </template>
              </tr>
              <tr v-if="!pagedDimRows.length"><td colspan="8" style="text-align: center; color: var(--text-muted); padding: 28px">{{ tr('无匹配统计记录') }}</td></tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="dimPage" v-model:pageSize="dimPageSize" :total="activeDimRows.length" />
      </section>

      <!-- SECTION 8: Slow Requests Leaderboard -->
      <section class="card">
        <div class="card-header">
          <h2><AlertTriangle :size="15" style="color: var(--warn)" /> {{ tr('慢请求排行') }}</h2>
          <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
            <select v-model="slowSort" class="select" style="width: auto">
              <option value="duration">{{ tr('按总耗时排序') }}</option>
              <option value="ttft">{{ tr('按首响 TTFT 排序') }}</option>
            </select>
            <select v-model.number="slowThreshold" class="select" style="width: auto">
              <option :value="1000">&gt; 1,000 ms</option>
              <option :value="2000">&gt; 2,000 ms</option>
              <option :value="5000">&gt; 5,000 ms</option>
              <option :value="10000">&gt; 10,000 ms</option>
            </select>
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>Request ID</th>
                <th>{{ tr('模型 / Endpoint') }}</th>
                <th>{{ tr('团队 / 用户 / API Key') }}</th>
                <th>{{ tr('状态') }}</th>
                <th style="text-align: right">{{ tr('首响 TTFT') }}</th>
                <th style="text-align: right">{{ tr('总耗时') }}</th>
                <th style="text-align: right">{{ tr('发生时间') }}</th>
                <th v-if="hasPerm('audit')" style="text-align: right">{{ tr('操作') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r in pagedSlow" :key="r.requestId">
                <td class="mono" style="font-weight: 600; font-size: 12px">{{ r.requestId }}</td>
                <td>
                  <div class="mono" style="font-weight: 550">{{ r.publicModel }}</div>
                  <div class="mono" style="font-size: 11.5px; color: var(--text-muted)">{{ r.endpointId }} · {{ r.stream == null ? '—' : r.stream ? 'SSE' : 'JSON' }}</div>
                </td>
                <td>
                  <div>{{ r.teamName }} <span class="mono" style="font-size: 11px; color: var(--text-muted)">· {{ r.ownerUser }}</span></div>
                  <div style="font-size: 11.5px; color: var(--text-muted)">{{ r.keyName }}</div>
                </td>
                <td><span class="badge mono" :class="r.httpStatus == null || r.httpStatus < 0 ? '' : r.httpStatus < 300 ? 'badge-ok' : r.httpStatus < 500 ? 'badge-warn' : 'badge-danger'">{{ fmtStatus(r.httpStatus) }}</span></td>
                <td class="num" style="text-align: right">{{ fmtInt(r.ttftMs) }}<span v-if="r.ttftMs != null && r.ttftMs >= 0"> ms</span></td>
                <td class="num" style="text-align: right; font-weight: 650" :style="{ color: r.durationMs >= 10000 ? 'var(--danger)' : 'var(--warn)' }">{{ fmtInt(r.durationMs) }}<span v-if="r.durationMs != null && r.durationMs >= 0"> ms</span></td>
                <td class="num" style="text-align: right; color: var(--text-muted)">{{ fmtTime(r.occurredAt) }}</td>
                <td v-if="hasPerm('audit')" style="text-align: right">
                  <button class="btn btn-sm" type="button" :title="tr('查看完整调用链')" @click="emit('inspect-trace', r.requestId, analysisContext(r))"><span>{{ tr('排查链路') }}</span><ArrowRight :size="13" /></button>
                </td>
              </tr>
              <tr v-if="!pagedSlow.length">
                <td :colspan="hasPerm('audit') ? 8 : 7" style="text-align: center; color: var(--text-muted); padding: 28px"><Clock :size="16" style="vertical-align: -3px; margin-right: 6px" />{{ tr('当前筛选条件与阈值下暂无慢请求') }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="slowPage" v-model:pageSize="slowPageSize" :total="filteredSlow.length" />
      </section>
      </template>
    </template>

    <!-- Add External Dashboard Modal -->
    <dialog ref="extModal" class="modal" @click.self="extModal?.close()">
      <form class="modal-inner" @submit.prevent="saveExternal">
        <div class="modal-header">
          <h3>{{ tr('绑定外部监控大盘 (Grafana / Kibana)') }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="extModal?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div style="display: flex; gap: 6px; flex-wrap: wrap">
            <button type="button" class="btn btn-sm" @click="applyPreset('traffic')">{{ tr('填入 Grafana 流量模板') }}</button>
            <button type="button" class="btn btn-sm" @click="applyPreset('jvm')">{{ tr('填入 Grafana JVM 模板') }}</button>
            <button type="button" class="btn btn-sm" @click="applyPreset('kibana')">{{ tr('填入 Kibana 检索模板') }}</button>
          </div>
          <div class="field"><label>{{ tr('大盘名称') }}</label><input v-model="extForm.name" class="input" required /></div>
          <div class="field"><label>{{ tr('平台类型') }}</label><select v-model="extForm.kind" class="select"><option value="grafana">Grafana</option><option value="kibana">Kibana</option><option value="other">{{ tr('其他') }}</option></select></div>
          <div class="field"><label>{{ tr('大盘 URL') }}</label><input v-model="extForm.url" class="input mono" required /></div>
          <label style="display: flex; align-items: center; gap: 8px; font-size: 13px; cursor: pointer">
            <input v-model="extForm.embed" type="checkbox" /><span>{{ tr('允许通过 iframe 直接内嵌至当前页面') }}</span>
          </label>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="extModal?.close()">{{ tr('取消') }}</button>
          <button class="btn btn-primary" type="submit">{{ tr('保存大盘') }}</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.empty-metric { color: var(--text-muted); }
.section-gap { margin-bottom: 18px; }
.triage-bar { padding: 14px 16px; margin-bottom: 14px; display: flex; flex-direction: column; gap: 10px; }
.triage-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.triage-title { display: inline-flex; align-items: center; gap: 6px; font-size: 13px; font-weight: 600; color: var(--text); }
.triage-grid { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 8px; }
@media (max-width: 1380px) { .triage-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
@media (max-width: 680px) { .triage-grid { grid-template-columns: 1fr; } }

.blast-banner { display: flex; align-items: center; justify-content: space-between; gap: 14px; padding: 12px 16px; border-radius: 12px; margin-bottom: 18px; border: 1px solid var(--border); background: var(--surface); flex-wrap: wrap; }
.blast-ok { background: rgba(52, 199, 89, 0.06); border-color: rgba(52, 199, 89, 0.25); }
.blast-warn { background: rgba(255, 149, 0, 0.08); border-color: rgba(255, 149, 0, 0.35); }
.blast-info { background: rgba(0, 113, 227, 0.06); border-color: rgba(0, 113, 227, 0.25); }
.blast-main { display: flex; flex-direction: column; gap: 4px; flex: 1; min-width: 260px; }
.blast-top { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 13px; color: var(--text); }
.blast-detail { font-size: 12px; color: var(--text-secondary); }
.blast-actions { flex-shrink: 0; }

.ext-count { background: rgba(0, 113, 227, 0.14); color: var(--accent); font-size: 11px; font-weight: 700; padding: 0 6px; border-radius: 999px; }
.btn-primary .ext-count { background: rgba(255, 255, 255, 0.24); color: #fff; }
.ext-empty { text-align: center; padding: 20px 16px; background: var(--surface-subtle); border-radius: 10px; }
.ext-frame-wrap { border: 1px solid var(--border); border-radius: 10px; overflow: hidden; background: #fff; }
.ext-frame-bar { display: flex; justify-content: space-between; padding: 6px 12px; font-size: 11.5px; color: var(--text-muted); background: var(--surface-subtle); border-bottom: 1px solid var(--border-subtle); }
.ext-iframe { width: 100%; height: 480px; border: 0; display: block; background: #fafafa; }

.analytics-grid { display: grid; grid-template-columns: minmax(0, 1.55fr) minmax(300px, 1fr); gap: 18px; }
.share-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 18px; }
/* On vertical portrait monitors (e.g. 1080x1920), stack cleanly into spacious full-width cards */
@media (max-width: 1180px) {
  .analytics-grid, .share-grid { grid-template-columns: minmax(0, 1fr); }
}

.status-bar-track { display: flex; height: 10px; border-radius: 999px; overflow: hidden; background: var(--surface-subtle); margin-bottom: 14px; gap: 2px; }
.sb-ok { background: #34c759; }
.sb-warn { background: #ff9500; }
.sb-err { background: #ff3b30; }
.status-list { display: flex; flex-direction: column; gap: 8px; }
.status-row { display: flex; align-items: center; justify-content: space-between; gap: 10px; padding: 5px 0; border-bottom: 1px solid var(--border-subtle); font-size: 12.5px; }
.status-row:last-child { border-bottom: none; }
.sr-left { display: flex; align-items: center; gap: 8px; min-width: 0; }
.sr-label { color: var(--text-secondary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.sr-right { display: flex; align-items: center; gap: 8px; flex-shrink: 0; }
.sr-share { color: var(--text-muted); font-size: 12px; min-width: 44px; text-align: right; }

.donut-layout { display: flex; align-items: center; gap: 22px; flex-wrap: wrap; }
.donut-box { position: relative; width: 132px; height: 132px; flex-shrink: 0; }
.donut-svg { width: 132px; height: 132px; display: block; }
.donut-center { position: absolute; inset: 0; display: flex; flex-direction: column; align-items: center; justify-content: center; text-align: center; pointer-events: none; }
.donut-center strong { font-size: 15px; font-weight: 700; color: var(--text); }
.donut-center span { font-size: 10.5px; color: var(--text-muted); }
.donut-legend { flex: 1; min-width: 210px; display: flex; flex-direction: column; gap: 7px; }
.scroll-legend { max-height: 185px; overflow-y: auto; padding-right: 4px; }
.legend-dot { width: 8px; height: 8px; border-radius: 999px; flex-shrink: 0; }
.dl-row { display: flex; justify-content: space-between; align-items: center; gap: 10px; font-size: 12.5px; }
.dl-name { display: inline-flex; align-items: center; gap: 7px; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dl-val { display: inline-flex; align-items: center; gap: 8px; flex-shrink: 0; }
.dl-val .muted { color: var(--text-muted); min-width: 38px; text-align: right; font-size: 11.5px; }

.bar-cell { display: flex; align-items: center; gap: 10px; }
.bar-val { min-width: 56px; font-weight: 600; }
.bar-track { flex: 1; height: 6px; border-radius: 999px; background: rgba(118, 118, 128, 0.14); overflow: hidden; }
.bar-fill { height: 100%; border-radius: 999px; background: var(--accent); }
</style>
