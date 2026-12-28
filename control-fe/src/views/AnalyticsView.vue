<script setup>
import { CHART_COLORS } from '../../../common-fe/src/utils/palette.js'
import TeamName from '../components/TeamName.vue'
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
import DonutChart from '../../../common-fe/src/components/DonutChart.vue'
import MultiSeriesChart from '../../../common-fe/src/components/MultiSeriesChart.vue'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import EntityFilterGroup from '../components/reports/EntityFilterGroup.vue'
import { keyItems, reportTeamItems } from '../components/reports/reportChoices.js'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import { DEMO_MODE_ENABLED, adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { formatChargeMoney, formatCount, formatExactDecimal, formatPctRatio, formatTokensCompact, isUnknownSentinel, resolveTimeRange } from '../utils/format.js'
import { contextRange } from '../utils/routeContext.js'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { ElAlert, ElButton, ElCheckbox, ElInput, ElOption, ElSegmented, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({
  initialFilter: { type: Object, default: null },
})
const emit = defineEmits(['toast', 'inspect-trace', 'navigate'])
const slowSortOptions = computed(() => [
  { value: 'duration', label: tr('按总耗时') },
  { value: 'ttft', label: tr('按首响 TTFT') },
])
const extKindOptions = computed(() => [
  { value: 'grafana', label: 'Grafana' },
  { value: 'kibana', label: 'Kibana' },
  { value: 'other', label: tr('其他') },
])

const timeRange = ref(contextRange(props.initialFilter, '24h', adminSession.timeZone))
const analyticsPresets = ['15m', '1h', '6h', '24h', '7d', 'today', 'yesterday']
const resolvedRange = computed(() => resolveTimeRange(timeRange.value, { timeZone: adminSession.timeZone }))
const rangeLabel = computed(() => resolvedRange.value.label)
const loading = ref(false)
const supported = ref(true)
const analytics = ref(null)
const readError = ref('')
let revision = 0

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
  { key: 'total', label: tr('总调用量'), color: CHART_COLORS.blue, values: series.value.map(p => Number(p.total || 0)) },
])
const non200Series = computed(() => analytics.value?.non200ByModelSeries || [])
const ttftSeries = computed(() => analytics.value?.modelTtftSeries || [])
const tokenSeries = computed(() => analytics.value?.modelTokenSeries || [])

const triageItems = computed(() => {
  const { teamId, userId } = filters
  if (adminSession.mode === 'demo') {
    const keys = optionCatalog.keys.filter(k => !teamId || k.teamId === teamId)
    const users = teamId ? [...new Set(keys.map(k => k.ownerUser).filter(Boolean))] : optionCatalog.users
    return {
      team: optionCatalog.teams,
      user: users.map(id => ({ id })),
      key: keyItems(keys.filter(k => !userId || k.ownerUser === userId)),
      model: optionCatalog.models.map(id => ({ id })),
      endpoint: optionCatalog.endpoints.map(id => ({ id })),
      business: optionCatalog.businesses.filter(id => !teamId || keys.some(k => k.businessIds?.includes(id))).map(id => ({ id })),
    }
  }
  // Key options from accounts are team-wide. Under a member filter, EntityFilterGroup disables
  // remote key search so only keys observed in this member's traffic are suggested.
  const rows = (analytics.value?.byKey || []).filter(k => !teamId || k.teamId === teamId)
  const businesses = new Set((analytics.value?.slowRequests || []).map(row => row.businessId).filter(Boolean))
  return {
    team: reportTeamItems(rows),
    key: keyItems(rows),
    business: Array.from(businesses, id => ({ id })),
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

const pendingPreset = ref(null)
watch(extForm, () => { pendingPreset.value = null }, { flush: 'sync' })
function closeExternal() {
  if (pendingPreset.value) pendingPreset.value = null
  else extModal.value?.close()
}
function openAddExternal() {
  pendingPreset.value = null
  Object.assign(extForm, { name: '', kind: 'grafana', url: '', embed: true })
  extModal.value?.showModal()
}

function externalPreset(preset) {
  if (preset === 'traffic') {
    return { name: tr('Grafana · 模型流量与异常大盘'), kind: 'grafana', url: 'http://localhost:3000/d/zooway-traffic/traffic?kiosk=tv', embed: true }
  } else if (preset === 'jvm') {
    return { name: tr('Grafana · JVM 与 Netty 深度监控'), kind: 'grafana', url: 'http://localhost:3000/d/zooway-jvm/jvm-netty?kiosk=tv', embed: true }
  } else {
    return { name: tr('Kibana · 原始 Trace 日志检索'), kind: 'kibana', url: 'http://localhost:5601/app/discover?embed=true', embed: false }
  }
}

function applyPreset(preset) {
  const next = externalPreset(preset)
  if (extForm.name || extForm.url || extForm.kind !== 'grafana' || !extForm.embed) pendingPreset.value = next
  else Object.assign(extForm, next)
}

function replaceDraft() {
  Object.assign(extForm, pendingPreset.value)
  pendingPreset.value = null
}

async function saveExternal() {
  if (pendingPreset.value || !extForm.name.trim() || !extForm.url.trim()) return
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
      <div class="u-grow u-min-w-entity">
        <h1>{{ tr('流量与性能分析') }}</h1>
        <p>{{ tr('实时观测调用趋势、状态码分布、分模型首响 TTFT 与异常热点，支持按团队/Key 一键下钻排障。') }}</p>
      </div>
      <div class="u-actions-group u-fixed">
        <TimeRangePicker
          v-model="timeRange"
          :presets="analyticsPresets"
          :time-zone="adminSession.timeZone"
          :max-days="31"
        />
        <ElButton class="btn" :class="{ 'btn-primary': showExternal }" :aria-expanded="showExternal" aria-controls="analytics-external" @click="showExternal = !showExternal">
          <LayoutGrid :size="14" :stroke-width="1.8" />
          <span>{{ tr('外部大盘') }}</span>
          <span v-if="externalDashboards.length" class="ext-count">{{ externalDashboards.length }}</span>
        </ElButton>
        <ElButton class="btn" @click="load" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>
    </div>

    <!-- Incident Triage Global Filter Bar -->
    <section class="card triage-bar">
      <div class="triage-head">
        <span class="triage-title"><Filter :size="14" class="u-accent" /> {{ tr('报障下钻筛选') }}</span>
        <span class="u-caption">{{ tr('选中任意条件将联动重算下方全部趋势图、异常分布与慢请求，并自动比对全平台基线') }}</span>
        <ElButton v-if="activeFilterCount > 0" class="btn btn-sm btn-ghost u-push-right" @click="resetFilters">
          <RotateCcw :size="13" /> {{ tr('重置筛选 ({0})', activeFilterCount) }}
        </ElButton>
      </div>
      <EntityFilterGroup
        class="triage-grid filter-grid"
        :model="filters"
        id-prefix="traffic"
        lazy
        :auto-load="adminSession.mode !== 'demo'"
        :items="triageItems"
      />
      <span class="sub">
        <template v-if="!hasPerm('accounts')">{{ tr('先选团队，再按显示名搜索有调用记录的成员。') }} </template>
        {{ tr('可直接填历史 ID。业务池按业务 ID 筛选。切换团队会清除成员、Key 和业务 ID，切换成员会清除 Key。') }}
      </span>
    </section>

    <!-- Single-Point vs Global Blast-Radius Diagnosis Banner -->
    <div v-if="diagnosis && (Number(summary.totalRequests || 0) > 0 || activeFilterCount > 0)" class="blast-banner" :class="`blast-${diagnosis.severity}`">
      <div class="blast-main">
        <div class="blast-top">
          <ShieldAlert v-if="diagnosis.severity === 'warn'" :size="15" class="u-fixed" />
          <CheckCircle2 v-else :size="15" class="u-fixed" />
          <ElTag :type="diagnosis.severity === 'warn' ? 'warning' : diagnosis.severity === 'ok' ? 'success' : 'primary'" effect="light" size="small">{{ diagnosis.scopeLabel }}</ElTag>
          <strong>{{ diagnosis.headline }}</strong>
        </div>
        <div class="blast-detail">{{ diagnosis.detail }}</div>
      </div>
      <div v-if="diagnosis.actionRoute === 'cluster' || hasPerm('catalog')" class="blast-actions">
        <ElButton class="btn btn-sm" @click="emit('navigate', diagnosis.actionRoute, analysisContext())">
          <span>{{ diagnosis.actionLabel }}</span>
          <ArrowRight :size="13" />
        </ElButton>
      </div>
    </div>

    <!-- L2 Optional External Dashboards Drawer -->
    <section v-if="showExternal" id="analytics-external" class="card section-gap">
      <div class="card-header">
        <div class="u-actions-group">
          <h2><ExternalLink :size="15" class="u-accent" /> {{ tr('外部监控面板') }}</h2>
          <ElSelect
            v-if="externalDashboards.length"
            v-model="activeExternalId"
            popper-class="zw-select-popper"
            :aria-label="tr('外部监控面板')"
            class="u-w-entity u-limit-width-full"
          >
            <ElOption
              v-for="d in externalDashboards"
              :key="d.id"
              :value="d.id"
              :label="`${d.name} (${d.kind.toUpperCase()})`"
            />
          </ElSelect>
        </div>
        <div class="u-row u-gap-3">
          <a v-if="activeExternal" :href="resolvedExternalUrl(activeExternal)" target="_blank" rel="noopener noreferrer" class="btn btn-sm"><ExternalLink :size="13" /> {{ tr('打开大盘') }}</a>
          <ElButton :aria-label="tr('移除')" v-if="activeExternal && hasPerm('operations')" class="btn btn-sm btn-ghost" @click="removeExternal(activeExternal.id)"><Trash2 :size="13" /></ElButton>
          <ElButton v-if="hasPerm('operations')" class="btn btn-sm btn-primary" @click="openAddExternal"><Plus :size="13" /> {{ tr('绑定大盘') }}</ElButton>
        </div>
      </div>
      <div class="card-body">
        <div v-if="!externalDashboards.length" class="ext-empty">
          <p class="u-after-label u-semibold">{{ tr('零依赖开箱模式（尚未绑定外部 Grafana / Kibana）') }}</p>
          <p class="u-after-block u-size-12 u-secondary">
            {{ tr('如需查看长期趋势，有运营权限的管理员可在此添加 Grafana 或 Kibana 面板地址。') }}
          </p>
          <ElButton v-if="hasPerm('operations')" class="btn btn-sm" @click="openAddExternal"><Plus :size="13" /> {{ tr('配置外部 Grafana / Kibana 地址') }}</ElButton>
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

    <ElAlert v-if="readError" type="warning" :closable="false" show-icon role="alert" class="section-gap">{{ readError }}</ElAlert>
    <ElAlert v-else-if="!supported" type="warning" :closable="false" show-icon class="section-gap">
      {{ tr('当前实时后端尚未开放聚合统计接口') }} <code class="mono">GET /admin/analytics/overview</code>{{ tr('（已登记在') }} <code class="mono">docs/frontend-api-gaps.md</code>{{ tr('）') }}<template v-if="DEMO_MODE_ENABLED">{{ demoHints.analytics }}</template>{{ tr('。') }}
    </ElAlert>

    <template v-if="analytics">
      <!-- 4 KPI Cards -->
      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ activeFilterCount ? tr('当前范围调用量') : tr('总调用量') }} ({{ rangeLabel }})</span><Activity :size="15" class="u-accent" /></div>
          <div class="kpi-value num">{{ fmtInt(summary.totalRequests) }}</div>
          <div v-if="noRequests" class="kpi-sub">{{ tr('当前时段无请求') }}</div>
          <div v-else class="kpi-sub">{{ tr('平均 {0} QPS · 峰值 {1} QPS', summary.qpsAvg != null && Number(summary.qpsAvg) >= 0 ? Number(summary.qpsAvg).toLocaleString(locale, { maximumFractionDigits: 3 }) : tr('未知'), summary.qpsPeak != null && Number(summary.qpsPeak) >= 0 ? summary.qpsPeak : tr('未知')) }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('成功率 / 状态分布') }}</span><CheckCircle2 :size="15" class="u-ok" /></div>
          <div class="kpi-value num" :style="{ color: !noRequests && summary.successRate != null && Number(summary.successRate) >= 0 ? 'var(--ok)' : 'var(--text-muted)' }">{{ noRequests ? '—' : fmtPct(summary.successRate) }}</div>
          <div v-if="noRequests" class="kpi-sub">{{ tr('暂无样本') }}</div>
          <div v-else class="kpi-sub num">2xx {{ fmtInt(summary.count2xx) }} · <span class="u-warn">4xx {{ fmtInt(summary.count4xx) }}</span> · <span class="u-danger">5xx {{ fmtInt(summary.count5xx) }}</span></div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('端到端延迟 (P95 / P99)') }}</span><Timer :size="15" class="u-info" /></div>
          <div class="kpi-value num" :class="{ 'empty-metric': noRequests }">
            <template v-if="!noRequests && summary.p95Ms != null && Number(summary.p95Ms) >= 0">{{ fmtInt(summary.p95Ms) }} <span class="u-size-13 u-muted">ms</span></template>
            <template v-else>—</template>
          </div>
          <div v-if="noRequests" class="kpi-sub">{{ tr('暂无样本') }}</div>
          <div v-else class="kpi-sub num">{{ tr('P50 {0} · P99 {1} · 首响 {2}', fmtMs(summary.p50Ms), fmtMs(summary.p99Ms), fmtMs(summary.avgTtftMs)) }}</div>
        </div>
        <div v-if="noRequests || 'totalTokens' in summary" class="kpi-card">
          <div class="kpi-label"><span>{{ tr('Token 吞吐 / 缓存命中') }}</span><Zap :size="15" class="u-warn" /></div>
          <div class="kpi-value num" :class="{ 'empty-metric': noRequests }">{{ noRequests ? '—' : fmtTokens(summary.totalTokens) }}</div>
          <div v-if="noRequests" class="kpi-sub">{{ tr('暂无样本') }}</div>
          <div v-else class="kpi-sub num">{{ tr('Prompt 缓存命中率 {0}', fmtPct(summary.cacheHitRate)) }}</div>
        </div>
      </div>

      <!-- SECTION 1: Overall Traffic Trend + HTTP 200/4xx/5xx Status Breakdown (Spacious, Unfolded) -->
      <div class="analytics-grid section-gap">
        <section class="card">
          <div class="card-header">
            <h2><TrendingUp :size="15" class="u-accent" /> {{ tr('总调用量波动趋势') }}</h2>
            <span class="u-caption">{{ tr('悬停节点查看精确读数') }}</span>
          </div>
          <div class="card-body">
            <MultiSeriesChart :labels="timeLabels" :series="totalTrafficSeries" :unit="tr('次')" stat-mode="sum" area-single :height="210" />
          </div>
        </section>

        <section class="card">
          <div class="card-header">
            <h2><BarChart3 :size="15" class="u-info" /> {{ tr('HTTP 状态码分布 (200 / 4xx / 5xx)') }}</h2>
          </div>
          <div class="card-body">
            <div class="status-bar-track">
              <div class="sb-ok" :style="{ width: ((summary.count2xx / Math.max(1, summary.totalRequests)) * 100).toFixed(2) + '%' }" />
              <div class="sb-warn" :style="{ width: (100 * summary.count4xx / Math.max(1, summary.totalRequests)).toFixed(2) + '%' }" />
              <div class="sb-err" :style="{ width: (100 * summary.count5xx / Math.max(1, summary.totalRequests)).toFixed(2) + '%' }" />
            </div>
            <div class="status-list">
              <div v-if="!statusRows.length" class="sub u-py-5 u-text-center">{{ tr('当前时间窗口内暂无 HTTP 请求状态记录') }}</div>
              <div v-for="s in statusRows" :key="s.code" class="status-row">
                <div class="sr-left">
                  <ElTag :type="s.group === '2xx' ? 'success' : s.group === '4xx' ? 'warning' : s.group === '5xx' ? 'danger' : 'info'" effect="light" size="small" class="mono">{{ s.group == null ? tr('未知') : s.code }}</ElTag>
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
          <h2><AlertTriangle :size="15" class="u-danger" /> {{ tr('各模型非 200 响应趋势') }}</h2>
          <span class="u-caption">{{ tr('独立观测各模型 4xx/5xx 尖峰，点击右侧图例可独显单条异常曲线') }}</span>
        </div>
        <div class="card-body">
          <MultiSeriesChart :labels="timeLabels" :series="non200Series" :unit="tr('次')" stat-mode="sum" :height="220" />
        </div>
      </section>

      <!-- SECTION 3: Unfolded High-Cardinality Per-Model TTFT (10+ Models, Scrollable Legend) -->
      <section class="card section-gap">
        <div class="card-header">
          <h2><Timer :size="15" class="u-info" /> {{ tr('各模型流式首响 TTFT 趋势 (ms)') }}</h2>
          <span class="u-caption">{{ tr('右侧图例支持搜索与滚动，数十个模型同屏不溢出') }}</span>
        </div>
        <div class="card-body">
          <MultiSeriesChart :labels="timeLabels" :series="ttftSeries" unit="ms" stat-mode="avg" :height="220" />
        </div>
      </section>

      <!-- SECTION 4: Unfolded High-Cardinality Per-Model Token Consumption -->
      <section class="card section-gap">
        <div class="card-header">
          <h2><Zap :size="15" class="u-warn" /> {{ tr('各模型 Token 消耗趋势 (M)') }}</h2>
          <span class="u-caption">{{ tr('识别突发大流量消耗模型与时段波峰') }}</span>
        </div>
        <div class="card-body">
          <MultiSeriesChart :labels="timeLabels" :series="tokenSeries" unit="M" stat-mode="sum" :height="220" />
        </div>
      </section>

      <!-- SECTION 5: Unfolded Model Share & Key Share Donuts (Shared DonutChart Component) -->
      <div class="share-grid section-gap">
        <section class="card">
          <div class="card-header">
            <h2><PieChart :size="15" class="u-accent" /> {{ tr('模型消耗占比（共 {0} 个模型）', modelDonutItems.length) }}</h2>
            <div class="tabs u-m-0">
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
            <h2><KeyRound :size="15" class="u-warn" /> {{ tr('团队 / API Key Token 消耗占比') }}</h2>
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
          <h2><ShieldAlert :size="15" class="u-danger" /> {{ tr('团队 / Key × 非 200 状态异常交叉表') }}</h2>
          <span class="u-caption">{{ tr('一眼区分单个客户高频报错还是全站扩散；点击右侧准星立即聚焦排查') }}</span>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="keyStatusMatrix">
            <ElTableColumn :label="tr('团队 / API Key')">
              <template #default="{ row: r }">
                <span class="u-semibold">{{ r.keyName }}</span>
                <span class="u-caption u-ml-3"><TeamName :name="r.team" :diagnostic="r.diagnosticTeam" /></span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('Key 前缀')">
              <template #default="{ row: r }">
                <span class="mono u-caption">{{ r.prefix }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('异常状态码')">
              <template #default="{ row: r }">
                <ElTag :type="r.status.startsWith('5') ? 'danger' : 'warning'" effect="light" size="small" class="mono">{{ r.status }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('异常次数')">
              <template #default="{ row: r }">
                <span class="num u-semibold">{{ r.count }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('占该 Key 调用比')">
              <template #default="{ row: r }">
                <span class="num u-secondary">{{ r.sharePct.toFixed(2) }}%</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('最近发生')">
              <template #default="{ row: r }">
                <span class="num u-muted">{{ fmtTime(r.lastSeen) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('聚焦排查')">
              <template #default="{ row: r }">
                <ElButton
                  class="btn btn-sm"
                  :disabled="!r.keyId"
                  @click="focusByDimension({ keyId: r.keyId })"
                >
                  <Crosshair :size="13" /> {{ tr('聚焦') }}
                </ElButton>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </section>

      <!-- SECTION 7: Multi-Dimensional Breakdown Table -->
      <section class="card section-gap">
        <div class="card-header">
          <div class="u-actions u-gap-4">
            <h2>{{ tr('多维度调用量与健康细分') }}</h2>
            <div class="tabs u-m-0">
              <button type="button" class="tab-btn" :class="{ active: dimTab === 'model' }" @click="dimTab = 'model'"><Cpu :size="13" /> {{ tr('按模型 ({0})', (analytics.byModel || []).length) }}</button>
              <button type="button" class="tab-btn" :class="{ active: dimTab === 'key' }" @click="dimTab = 'key'"><KeyRound :size="13" /> {{ tr('按 API Key') }}</button>
              <button type="button" class="tab-btn" :class="{ active: dimTab === 'endpoint' }" @click="dimTab = 'endpoint'"><Server :size="13" /> {{ tr('按接入点') }}</button>
            </div>
          </div>
        </div>
        <div class="filter-bar table-filters">
          <ElInput v-model="dimQuery" :placeholder="tr('过滤名称 / ID…')" clearable>
            <template #prefix><Search :size="14" /></template>
          </ElInput>
        </div>
        <div class="table-wrap filtered-table">
          <ElTable :key="dimTab" class="zw-table" table-layout="auto" :data="pagedDimRows" row-key="id" :empty-text="tr('无匹配统计记录')">
            <ElTableColumn v-if="dimTab === 'model'" :label="tr('公开模型')">
              <template #default="{ row }">
                <span class="mono u-semibold u-nowrap">{{ row.id }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn v-else-if="dimTab === 'key'" :label="tr('API Key / 归属用户')">
              <template #default="{ row }">
                <div class="u-semibold">{{ row.name }}</div>
                <div class="mono u-caption">{{ row.prefix }} · {{ row.ownerUser }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn v-else :label="tr('接入点 ID / 供应商')">
              <template #default="{ row }">
                <div class="mono u-semibold">{{ row.id }}</div>
                <div class="u-caption">{{ row.provider }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="dimTab === 'key'" :label="tr('所属团队')">
              <template #default="{ row }">
                <TeamName :name="row.team" :diagnostic="row.diagnosticTeam" /><ElTag v-if="row.tier === 'KA'" type="primary" effect="light" size="small" class="u-ml-2">KA</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :class-name="dimTab === 'key' ? 'key-requests' : 'requests'" :label="tr('调用量占比')">
              <template #default="{ row }">
                <div class="bar-cell num">
                  <span class="bar-val">{{ fmtInt(row.requests) }}</span>
                  <div class="bar-track"><div class="bar-fill" :style="{ width: ((row.requests / maxDimRequests) * 100).toFixed(1) + '%' }" /></div>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('成功率')">
              <template #default="{ row }">
                <div class="num">
                  <ElTag :type="dimTab !== 'endpoint' || row.successRate >= 0.99 ? 'success' : 'warning'" effect="light" size="small">{{ fmtPct(row.successRate) }}</ElTag>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn label="4xx / 5xx">
              <template #default="{ row }">
                <span class="num"><span class="u-warn">{{ row.s4xx }}</span> / <span class="u-danger">{{ row.s5xx }}</span></span>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="dimTab === 'key'" label="Tokens">
              <template #default="{ row }">
                <span class="num">{{ fmtTokens(row.tokens) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="dimTab === 'endpoint'" :label="tr('触发换站')">
              <template #default="{ row }">
                <div class="num">
                  <ElTag v-if="row.failoverOut > 0" type="warning" effect="light" size="small">{{ tr('{0} 次', row.failoverOut) }}</ElTag><span v-else class="u-muted">{{ fmtInt(row.failoverOut) }}</span>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('P95 / 首响')">
              <template #default="{ row }">
                <div class="num">
                  {{ fmtInt(row.p95Ms) }}ms <span class="u-muted">/ {{ fmtInt(row.ttftMs) }}ms</span>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="dimTab === 'model'" label="Tokens">
              <template #default="{ row }">
                <span class="num">{{ fmtTokens(row.tokens) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="dimTab === 'model'" :label="tr('期间营收')">
              <template #default="{ row }">
                <ElTooltip :content="isUnknownSentinel(row.revenue) ? '—' : formatExactDecimal(row.revenue, row.currency || 'CNY')">
                  <span class="num u-semibold">{{ formatChargeMoney(row.revenue, row.currency || 'CNY') }}</span>
                </ElTooltip>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')">
              <template #default="{ row }">
                <ElButton v-if="dimTab === 'model'" class="btn btn-sm btn-ghost" :aria-label="tr('聚焦此模型')" @click="focusByDimension({ publicModel: row.id })"><Crosshair :size="13" /></ElButton>
                <ElButton v-else-if="dimTab === 'key'" class="btn btn-sm btn-ghost" :aria-label="tr('聚焦此 API Key')" @click="focusByDimension({ keyId: row.id })"><Crosshair :size="13" /></ElButton>
                <ElButton v-else class="btn btn-sm btn-ghost" :aria-label="tr('聚焦此接入点')" @click="focusByDimension({ endpointId: row.id })"><Crosshair :size="13" /></ElButton>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
        <PaginationBar v-model:page="dimPage" v-model:pageSize="dimPageSize" :total="activeDimRows.length" />
      </section>

      <!-- SECTION 8: Slow Requests Leaderboard -->
      <section class="card">
        <div class="card-header">
          <h2><AlertTriangle :size="15" class="u-warn" /> {{ tr('慢请求排行') }}</h2>
          <div class="u-actions-group">
            <ElSegmented v-model="slowSort" size="small" :options="slowSortOptions" :aria-label="tr('排序方式')" />
            <ElSelect
              v-model="slowThreshold"
              popper-class="zw-select-popper"
              :aria-label="tr('慢请求排行')"
              class="u-w-short"
            >
              <ElOption :value="1000" label="> 1,000 ms" />
              <ElOption :value="2000" label="> 2,000 ms" />
              <ElOption :value="5000" label="> 5,000 ms" />
              <ElOption :value="10000" label="> 10,000 ms" />
            </ElSelect>
          </div>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="pagedSlow" row-key="requestId">
            <template #empty>
              <Clock :size="16" class="u-align-icon u-mr-2" />{{ tr('当前筛选条件与阈值下暂无慢请求') }}
            </template>
            <ElTableColumn label="Request ID">
              <template #default="{ row: r }">
                <span class="mono u-semibold u-size-12">{{ r.requestId }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('模型 / 接入点')">
              <template #default="{ row: r }">
                <div class="mono u-semibold">{{ r.publicModel }}</div>
                <div class="mono u-caption">{{ r.endpointId }} · {{ r.stream == null ? '—' : r.stream ? 'SSE' : 'JSON' }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('团队 / 用户 / API Key')">
              <template #default="{ row: r }">
                <div><TeamName :name="r.teamName" :diagnostic="r.diagnosticTeam" /> <span class="mono u-caption">· {{ r.ownerUser }}</span></div>
                <div class="u-caption">{{ r.keyName }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('状态')">
              <template #default="{ row: r }">
                <ElTag :type="r.httpStatus == null || r.httpStatus < 0 ? 'info' : r.httpStatus < 300 ? 'success' : r.httpStatus < 500 ? 'warning' : 'danger'" effect="light" size="small" class="mono">{{ fmtStatus(r.httpStatus) }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('首响 TTFT')">
              <template #default="{ row: r }">
                <div class="num">
                  {{ fmtInt(r.ttftMs) }}<span v-if="r.ttftMs != null && r.ttftMs >= 0"> ms</span>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('总耗时')">
              <template #default="{ row: r }">
                <div class="num u-semibold" :style="{ color: r.durationMs >= 10000 ? 'var(--danger)' : 'var(--warn)' }">
                  {{ fmtInt(r.durationMs) }}<span v-if="r.durationMs != null && r.durationMs >= 0"> ms</span>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('发生时间')">
              <template #default="{ row: r }">
                <span class="num u-muted">{{ fmtTime(r.occurredAt) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="hasPerm('audit')" :label="tr('操作')">
              <template #default="{ row: r }">
                <ElTooltip :content="tr('查看完整调用链')">
                  <ElButton class="btn btn-sm" @click="emit('inspect-trace', r.requestId, analysisContext(r))"><span>{{ tr('排查链路') }}</span><ArrowRight :size="13" /></ElButton>
                </ElTooltip>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
        <PaginationBar v-model:page="slowPage" v-model:pageSize="slowPageSize" :total="filteredSlow.length" />
      </section>
      </template>
    </template>

    <!-- Add External Dashboard Modal -->
    <EditorDialog ref="extModal" class="modal" @cancel="closeExternal">
      <form class="modal-inner" @submit.prevent="saveExternal">
        <div class="modal-header">
          <h3>{{ tr('绑定外部监控大盘 (Grafana / Kibana)') }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="closeExternal"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <div class="u-flex u-gap-2 u-wrap">
            <ElButton class="btn btn-sm" @click="applyPreset('traffic')">{{ tr('填入 Grafana 流量模板') }}</ElButton>
            <ElButton class="btn btn-sm" @click="applyPreset('jvm')">{{ tr('填入 Grafana JVM 模板') }}</ElButton>
            <ElButton class="btn btn-sm" @click="applyPreset('kibana')">{{ tr('填入 Kibana 检索模板') }}</ElButton>
          </div>
          <ElAlert v-if="pendingPreset" type="warning" :closable="false" show-icon role="group">
            <div class="preset-confirm">
              <span>{{ tr('用「{0}」替换当前大盘设置？', pendingPreset.name) }}</span>
              <ElButton class="btn btn-sm" @click="pendingPreset = null">{{ tr('取消') }}</ElButton>
              <ElButton class="btn btn-sm btn-primary" @click="replaceDraft">{{ tr('替换草稿') }}</ElButton>
            </div>
          </ElAlert>
          <div class="field"><label>{{ tr('大盘名称') }}</label><ElInput v-model="extForm.name" required /></div>
          <div class="field"><label>{{ tr('平台类型') }}</label><ElSegmented v-model="extForm.kind" :options="extKindOptions" :aria-label="tr('平台类型')" /></div>
          <div class="field"><label>{{ tr('大盘 URL') }}</label><ElInput v-model="extForm.url" class="mono" required /></div>
          <ElCheckbox v-model="extForm.embed">{{ tr('允许通过 iframe 直接内嵌至当前页面') }}</ElCheckbox>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="closeExternal">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit" :disabled="!!pendingPreset">{{ tr('保存大盘') }}</ElButton>
        </div>
      </form>
    </EditorDialog>
  </div>
</template>

<style scoped>
.table-wrap :deep(td.requests) { min-width: 160px; }
.table-wrap :deep(td.key-requests) { min-width: 140px; }
.empty-metric { color: var(--text-muted); }
.preset-confirm { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); }
.section-gap { margin-bottom: var(--space-5); }
.triage-bar { padding: var(--space-5); margin-bottom: var(--space-5); display: flex; flex-direction: column; gap: var(--space-3); }
.triage-head { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; }
.triage-title { display: inline-flex; align-items: center; gap: var(--space-2); font-size: var(--font-size-13); font-weight: var(--weight-semibold); color: var(--text); }

.blast-banner { display: flex; align-items: center; justify-content: space-between; gap: var(--space-5); padding: var(--space-4) var(--space-5); border-radius: var(--radius-md); margin-bottom: var(--space-5); border: 1px solid var(--border); background: var(--surface); flex-wrap: wrap; }
.blast-ok { background: var(--ok-soft); border-color: color-mix(in srgb, var(--ok) 24%, transparent); }
.blast-warn { background: var(--warn-soft); border-color: color-mix(in srgb, var(--warn) 40%, transparent); }
.blast-info { background: var(--accent-soft); border-color: color-mix(in srgb, var(--accent) 24%, transparent); }
.blast-main { display: flex; flex-direction: column; gap: var(--space-2); flex: 1; min-width: 260px; }
.blast-top { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; font-size: var(--font-size-13); color: var(--text); }
.blast-detail { font-size: var(--font-size-12); color: var(--text-secondary); }
.blast-actions { flex-shrink: 0; }

.ext-count { background: var(--accent-soft); color: var(--accent-soft-text); font-size: var(--font-size-12); font-weight: var(--weight-bold); padding: 0 var(--space-2); border-radius: var(--radius-full); }
.btn-primary .ext-count { background: color-mix(in srgb, var(--surface) 24%, transparent); color: var(--surface); }
.ext-empty { text-align: center; padding: var(--space-5); background: var(--surface-subtle); border-radius: var(--radius-md); }
.ext-frame-wrap { border: 1px solid var(--border); border-radius: var(--radius-md); overflow: hidden; background: var(--surface); }
.ext-frame-bar { display: flex; justify-content: space-between; padding: var(--space-2) var(--space-4); font-size: var(--font-size-12); color: var(--text-muted); background: var(--surface-subtle); border-bottom: 1px solid var(--border-subtle); }
.ext-iframe { width: 100%; height: 480px; border: 0; display: block; background: var(--surface-subtle); }

.analytics-grid { display: grid; grid-template-columns: minmax(0, 1.55fr) minmax(300px, 1fr); gap: var(--space-5); }
.share-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--space-5); }
/* On vertical portrait monitors (e.g. 1080x1920), stack cleanly into spacious full-width cards */
@media (width < 1200px) {
  .analytics-grid, .share-grid { grid-template-columns: minmax(0, 1fr); }
}

.status-bar-track { display: flex; height: 10px; border-radius: var(--radius-full); overflow: hidden; background: var(--surface-subtle); margin-bottom: var(--space-5); gap: var(--space-1); }
.sb-ok { background: var(--ok); }
.sb-warn { background: var(--warn); }
.sb-err { background: var(--danger); }
.status-list { display: flex; flex-direction: column; gap: var(--space-3); }
.status-row { display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); padding: var(--space-2) 0; border-bottom: 1px solid var(--border-subtle); font-size: var(--font-size-12); }
.status-row:last-child { border-bottom: none; }
.sr-left { display: flex; align-items: center; gap: var(--space-3); min-width: 0; }
.sr-label { color: var(--text-secondary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.sr-right { display: flex; align-items: center; gap: var(--space-3); flex-shrink: 0; }
.sr-share { color: var(--text-muted); font-size: var(--font-size-12); min-width: 44px; text-align: right; }

.donut-layout { display: flex; align-items: center; gap: var(--space-6); flex-wrap: wrap; }
.donut-box { position: relative; width: 132px; height: 132px; flex-shrink: 0; }
.donut-svg { width: 132px; height: 132px; display: block; }
.donut-center { position: absolute; inset: 0; display: flex; flex-direction: column; align-items: center; justify-content: center; text-align: center; pointer-events: none; }
.donut-center strong { font-size: var(--font-size-16); font-weight: var(--weight-bold); color: var(--text); }
.donut-center span { font-size: var(--font-size-12); color: var(--text-muted); }
.donut-legend { flex: 1; min-width: 210px; display: flex; flex-direction: column; gap: var(--space-3); }
.scroll-legend { max-height: 185px; overflow-y: auto; padding-right: var(--space-2); }
.legend-dot { width: 8px; height: 8px; border-radius: var(--radius-full); flex-shrink: 0; }
.dl-row { display: flex; justify-content: space-between; align-items: center; gap: var(--space-3); font-size: var(--font-size-12); }
.dl-name { display: inline-flex; align-items: center; gap: var(--space-3); min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dl-val { display: inline-flex; align-items: center; gap: var(--space-3); flex-shrink: 0; }
.dl-val .muted { color: var(--text-muted); min-width: 38px; text-align: right; font-size: var(--font-size-12); }

.bar-cell { display: flex; align-items: center; gap: var(--space-3); }
.bar-val { min-width: 56px; font-weight: var(--weight-semibold); }
.bar-track { flex: 1; height: 6px; border-radius: var(--radius-full); background: var(--segment-bg); overflow: hidden; }
.bar-fill { height: 100%; border-radius: var(--radius-full); background: var(--accent); }
</style>
