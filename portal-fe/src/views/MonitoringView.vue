<script setup>
import { ElAlert, ElButton, ElCheckbox, ElInput, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import { locale, tr, useMessage } from '../i18n/index.js'
import { computed, onMounted, ref, watch } from 'vue'
import {
  Activity,
  ArrowUpRight,
  AlertTriangle,
  BarChart3,
  Check,
  CheckCircle2,
  Copy,
  Cpu,
  KeyRound,
  PieChart,
  RefreshCw,
  Search,
  ShieldCheck,
  Timer,
  TrendingUp,
  Zap,
} from 'lucide-vue-next'
import ClientSetupDrawer from '../components/ClientSetupDrawer.vue'
import PortalEntitySelect from '../components/PortalEntitySelect.vue'
import DonutChart from '../../../common-fe/src/components/DonutChart.vue'
import MultiSeriesChart from '../../../common-fe/src/components/MultiSeriesChart.vue'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import { formatInt, formatTime, portalApi, session } from '../api/client.js'
import { formatChargeMoney, formatDurationMs, formatExactDecimal, formatPctRatio, formatSummaryMoney, formatTokensCompact, resolveTimeRange } from '../utils/format.js'
import { contextRange } from '../utils/routeContext.js'
import { personalKey, validModelKey } from '../utils/modelKey.js'

const props = defineProps({
  team: { type: Object, required: true },
  initialFilter: { type: Object, default: () => ({}) },
})
const emit = defineEmits(['navigate', 'inspect-inference', 'toast', 'open-playground'])
const createKey = ref(null)
const issueModel = ref('')
const issueModels = computed(() => (props.team.models || []).map(id => ({ id })))

const timeRange = ref(contextRange(props.initialFilter, '24h', session.timeZone))
const monitorPresets = ['15m', '1h', '6h', '24h', '7d', 'today', 'yesterday']
const resolvedRange = computed(() => resolveTimeRange(timeRange.value, { timeZone: session.timeZone }))
const loading = ref(false)
const supported = ref(true)
const readError = useMessage()
let revision = 0
const ownedKeys = ref([])
const keyQuery = ref('')
const filteredKeys = computed(() => {
  const text = keyQuery.value.trim()
  if (!text) return ownedKeys.value
  if (validModelKey(text)) return []
  const term = text.toLowerCase()
  return ownedKeys.value.filter(k => [k.name, k.keyPrefix].some(s => s?.toLowerCase().includes(term)))
})
const selectedKeyIds = ref([]) // empty => all owned keys of current user in props.team
const analytics = ref(null)

// Trend chart tab: 'traffic' | 'non200' | 'ttft' | 'tokens'
const chartMode = ref('traffic')
const hoverIdx = ref(-1)

// Donut metric: 'tokens' | 'requests'
const shareMetric = ref('tokens')

// Model table pagination & search
const modelQuery = ref(props.initialFilter.model || '')
const modelPage = ref(1)
const modelPageSize = ref(10)

// Slow requests pagination & filter
const slowOnlyError = ref(false)
const slowPage = ref(1)
const slowPageSize = ref(10)

const summary = computed(() => analytics.value?.summary || {})
const series = computed(() => analytics.value?.timeSeries || [])
const statusRows = computed(() => analytics.value?.statusBreakdown || [])
const keyRows = computed(() => analytics.value?.byKey || [])

const isAllKeysSelected = computed(() => !selectedKeyIds.value.length)

const effectiveKeyCount = computed(() => isAllKeysSelected.value
  ? ownedKeys.value.length : ownedKeys.value.filter(k => selectedKeyIds.value.includes(k.id)).length)

const timeLabels = computed(() => series.value.map(p => p.at ? formatTime(p.at) : p.label))

const activeChartConfig = computed(() => {
  const pts = series.value
  if (chartMode.value === 'traffic' || !Array.isArray(analytics.value?.byModel)) {
    return {
      series: [{ key: 'total', label: tr('总调用量'), color: '#0071e3', values: pts.map(p => (p.total == null || p.total < 0 ? null : Number(p.total))) }],
      unit: '',
      areaSingle: true,
    }
  }
  if (chartMode.value === 'non200') {
    return { series: analytics.value?.non200ByModelSeries || [], unit: tr('次'), areaSingle: false }
  }
  if (chartMode.value === 'ttft') {
    return { series: analytics.value?.modelTtftSeries || [], unit: 'ms', areaSingle: false }
  }
  return {
    series: [{ key: 'tokensM', label: tr('Token 消耗 (M)'), color: '#5856d6', values: pts.map(p => (p.tokensM == null || Number(p.tokensM) < 0 ? null : Number(p.tokensM))) }],
    unit: 'M',
    areaSingle: true,
  }
})

const modelDonutItems = computed(() =>
  [...(analytics.value?.byModel || [])]
    .map(r => {
      const raw = shareMetric.value === 'tokens' ? r.tokens : r.requests
      const value = raw != null && Number(raw) > 0 ? Number(raw) : 0
      return {
        label: r.publicModel,
        value,
        valueText: shareMetric.value === 'tokens' ? fmtTokens(value) : formatInt(value),
      }
    })
    .filter(r => r.value > 0)
    .sort((a, b) => b.value - a.value),
)
const modelDonutTotal = computed(() => shareMetric.value === 'tokens' && !analytics.value?.byModel?.some(r => r.tokens != null && Number(r.tokens) >= 0)
  ? null : modelDonutItems.value.reduce((s, r) => s + r.value, 0))

const filteredModels = computed(() => {
  const q = modelQuery.value.trim().toLowerCase()
  const list = analytics.value?.byModel || []
  if (!q) return list
  return list.filter(m => m.publicModel.toLowerCase().includes(q))
})
const maxModelReqs = computed(() => Math.max(1, ...filteredModels.value.map(m => Number(m.requests || 0))))
const pagedModels = computed(() =>
  filteredModels.value.slice((modelPage.value - 1) * modelPageSize.value, modelPage.value * modelPageSize.value),
)

const filteredSlow = computed(() => {
  const list = analytics.value?.slowRequests || []
  if (!slowOnlyError.value) return list
  return list.filter(r => r.httpStatus != null && r.httpStatus !== 200)
})
const pagedSlow = computed(() =>
  filteredSlow.value.slice((slowPage.value - 1) * slowPageSize.value, slowPage.value * slowPageSize.value),
)

function fmtTokens(n) {
  return formatTokensCompact(n, tr('未知'))
}

function fmtPct(ratio) {
  return formatPctRatio(ratio, tr('未知'), 2)
}

function fmtMs(ms) {
  return formatDurationMs(ms, tr('未知'))
}

function httpTagType(code) {
  if (code == null || code < 0) return 'info'
  if (code < 300) return 'success'
  if (code < 500) return 'warning'
  return 'danger'
}

function selectAllKeys() {
  selectedKeyIds.value = []
}

function toggleKey(keyId) {
  const set = new Set(selectedKeyIds.value)
  if (set.has(keyId)) set.delete(keyId)
  else set.add(keyId)
  // Explicitly selecting every key should not silently include keys issued later.
  selectedKeyIds.value = [...set]
}

function searchKey(event) {
  if (event.isComposing || event.keyCode === 229) return
  if (event.key === 'Escape') keyQuery.value = ''
  if (event.key === 'Enter' && filteredKeys.value.length === 1) toggleKey(filteredKeys.value[0].id)
}

async function copyRequestId(requestId) {
  try {
    await navigator.clipboard.writeText(requestId)
    emit('toast', tr('已复制请求号 {0}', [requestId]), 'ok')
  } catch {
    emit('toast', tr('请手动复制 {0}', [requestId]), 'info')
  }
}

async function load() {
  const current = ++revision
  readError.value = ''
  analytics.value = null
  supported.value = true
  if (!props.team?.id) return
  loading.value = true
  try {
    const r = resolvedRange.value
    const res = await portalApi.getKeyScopedAnalytics(props.team.id, {
      range: r.mode === 'relative' ? (r.preset || '24h') : '24h',
      from: r.mode === 'absolute' ? r.from : undefined,
      to: r.mode === 'absolute' ? r.to : undefined,
      keyIds: selectedKeyIds.value,
    })
    if (current !== revision) return
    supported.value = res.supported
    ownedKeys.value = (res.ownedKeys || []).filter(k => personalKey(k, session.user?.id, props.team.id))
    analytics.value = res.data
  } catch (e) {
    if (current === revision) {
      ownedKeys.value = []
      readError.value = e.message || (() => tr('加载监控数据失败'))
    }
  } finally {
    if (current === revision) loading.value = false
  }
}

onMounted(load)
watch([() => props.team?.id, () => session.mode, () => session.user?.id, () => session.authRevision], () => {
  issueModel.value = ''
  keyQuery.value = ''
  ownedKeys.value = []
  modelPage.value = 1
  slowPage.value = 1
  if (selectedKeyIds.value.length) selectedKeyIds.value = []
  else load()
})
watch([selectedKeyIds, locale], load)
watch(timeRange, load, { deep: true })
watch(modelQuery, () => { modelPage.value = 1 })
watch(slowOnlyError, () => { slowPage.value = 1 })
</script>

<template>
  <div>
    <ClientSetupDrawer ref="createKey" :team="team" @refresh="load" @navigate="emit('navigate', $event)"
      @open-playground="emit('open-playground', $event)" @toast="(...args) => emit('toast', ...args)" />
    <div class="page-head">
      <div style="flex: 1; min-width: 280px">
        <h1>{{ tr('监控与调用统计') }}</h1>
        <p>{{ tr('按您个人归属的 API Key 实时观测调用量、200/4xx/5xx 状态码、分模型首响 TTFT、Token 消耗与慢请求明细。') }}</p>
      </div>
      <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap; flex-shrink: 0">
        <TimeRangePicker
          v-model="timeRange"
          :presets="monitorPresets"
          :time-zone="session.timeZone"
          :max-days="31"
        />
        <ElButton class="btn" @click="load" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>
    </div>

    <!-- Strict Key-Ownership Scope Bar -->
    <section class="card scope-card">
      <div class="scope-top">
        <div class="scope-badge">
          <ShieldCheck :size="15" style="color: var(--ok); flex-shrink: 0" />
          <span> {{ tr('数据权限范围：仅统计账号') }} <strong class="mono">{{ session.user?.login }}</strong> {{ tr('在「') }} <strong>{{ team.name }}</strong> {{ tr('」名下归属的') }} <strong>{{ ownedKeys.length }}</strong> {{ tr('把 API Key（已选') }} <strong>{{ effectiveKeyCount }}</strong> {{ tr('把）；服务端按 Key 归属强隔离，不包含其他成员 Key 及内部上游路由信息。') }} </span>
        </div>
      </div>

      <div v-if="ownedKeys.length" class="key-chips">
        <ElInput class="key-search" id="monitor-key-search" v-model="keyQuery" type="search" autocomplete="off" spellcheck="false"
          :aria-label="tr('搜索个人 Key 名称或脱敏前缀')" :placeholder="tr('搜索个人 Key 名称或脱敏前缀')" @keydown="searchKey" />
        <ElButton link class="key-chip" :class="{ active: isAllKeysSelected }" :aria-pressed="isAllKeysSelected"
          @click="selectAllKeys">
          <Check v-if="isAllKeysSelected" :size="12" />
          <span>{{ tr('全部我的 Key ({0})', [ownedKeys.length]) }}</span>
        </ElButton>
        <ElButton
          link v-for="k in filteredKeys" :key="k.id" class="key-chip" :class="{ active: selectedKeyIds.includes(k.id) }"
          :aria-pressed="selectedKeyIds.includes(k.id)" @click="toggleKey(k.id)">
          <Check v-if="selectedKeyIds.includes(k.id)" :size="12" aria-hidden="true" />
          <KeyRound v-else :size="12" aria-hidden="true" />
          <span>{{ k.name }}</span>
          <span class="mono chip-prefix">{{ k.keyPrefix }}</span>
        </ElButton>
        <span v-if="!filteredKeys.length" class="sub" role="status">{{ tr('没有匹配项') }}</span>
      </div>
    </section>

    <ElAlert :closable="false" show-icon type="warning" v-if="readError" role="alert">{{ readError }}</ElAlert>
    <ElAlert :closable="false" show-icon type="warning" v-else-if="!supported" style="margin-bottom: 16px">
      {{ tr('当前实时后端尚未开放租户侧监控接口') }}
      <code class="mono">GET /account/teams/{team}/analytics/overview</code>
    </ElAlert>

    <!-- Empty State when User Owns 0 Keys in Active Team -->
    <div v-else-if="loading" class="empty-state" role="status">{{ tr('读取中…') }}</div>
    <div v-else-if="!ownedKeys.length" class="card empty-state">
      <KeyRound :size="28" style="color: var(--text-muted); margin-bottom: 8px" />
      <p style="margin: 0 0 6px; font-weight: 600">{{ tr('您在「{0}」尚未创建归属本人的 API Key', [team.name]) }}</p>
      <p style="margin: 0 0 14px; font-size: 13px; color: var(--text-muted)"> {{ tr('基于数据权限隔离策略，您仅可查看归属自己名下 API Key 的调用统计与错误日志。') }} </p>
      <div v-if="issueModels.length" class="filter-bar" style="justify-content: center">
        <PortalEntitySelect :items="issueModels" v-model="issueModel" :label="tr('选择授权模型')" :placeholder="tr('选择授权模型')"
          :hint="tr('搜索公开模型名或渠道别名')" />
        <ElButton class="btn btn-primary" :disabled="!team.models.includes(issueModel)"
          @click="createKey?.openCreate({ publicModel: issueModel })">{{ tr('前往创建 API Key') }}</ElButton>
      </div>
      <p v-else class="sub">{{ tr('暂无授权模型，请联系平台管理员在运营后台分配。') }}</p>
    </div>

    <ElAlert :closable="false" show-icon type="warning" v-else-if="!analytics" role="status">{{ tr('所选 Key 已不可用，请重新选择。') }}</ElAlert>
    <template v-else-if="analytics">
      <!-- 4 Customer KPIs -->
      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('我的 Key 总调用 ({0})', [resolvedRange.label]) }}</span><Activity :size="15" style="color: var(--accent)" /></div>
          <div class="kpi-value num">{{ formatInt(summary.totalRequests) }}</div>
          <div class="kpi-sub num">{{ tr('平均 {0} QPS · 覆盖 {1} 把 Key', [summary.qpsAvg != null && Number(summary.qpsAvg) >= 0 ? Number(summary.qpsAvg).toLocaleString(locale, { maximumFractionDigits: 3 }) : tr('未知'), effectiveKeyCount]) }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('请求成功率 / 状态码') }}</span><CheckCircle2 :size="15" style="color: var(--ok)" /></div>
          <div class="kpi-value num" style="color: var(--ok)">{{ fmtPct(summary.successRate) }}</div>
          <div class="kpi-sub num">
            2xx {{ formatInt(summary.count2xx) }} ·
            <span style="color: var(--warn)">4xx {{ formatInt(summary.count4xx) }}</span> ·
            <span style="color: var(--danger)">5xx {{ formatInt(summary.count5xx) }}</span>
          </div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('端到端 P95 / 首响 TTFT') }}</span><Timer :size="15" style="color: var(--info)" /></div>
          <div class="kpi-value num">{{ fmtMs(summary.p95Ms) }}</div>
          <div class="kpi-sub num">{{ tr('流式平均首响 {0}', [fmtMs(summary.avgTtftMs)]) }}</div>
        </div>
        <div v-if="'totalTokens' in summary" class="kpi-card">
          <div class="kpi-label"><span>{{ tr('Token 消耗{0}', [!team.internalUse && summary.estimatedCost != null ? tr(' / 期间估算') : '']) }}</span><Zap :size="15" style="color: var(--warn)" /></div>
          <div class="kpi-value num">{{ fmtTokens(summary.totalTokens) }}</div>
          <div class="kpi-sub num"> {{ tr('缓存命中 {0}', [fmtPct(summary.cacheHitRate)]) }} <ElTooltip v-if="!team.internalUse && summary.estimatedCost != null" :content="formatExactDecimal(summary.estimatedCost, 'CNY')"><span> {{ tr('· 估算 {0}', [formatSummaryMoney(summary.estimatedCost)]) }}</span></ElTooltip>
          </div>
        </div>
      </div>

      <!-- Row 2: Multi-Mode Trend Chart + Status Breakdown -->
      <div class="analytics-grid">
        <section class="card">
          <div class="card-header">
            <h2><TrendingUp :size="15" style="color: var(--accent)" /> {{ tr('调用与异常波动趋势') }}</h2>
            <div v-if="Array.isArray(analytics.byModel)" class="tabs" style="margin: 0">
              <ElButton link class="tab-btn" :class="{ active: chartMode === 'traffic' }" @click="chartMode = 'traffic'">{{ tr('调用量') }}</ElButton>
              <ElButton link class="tab-btn" :class="{ active: chartMode === 'non200' }" @click="chartMode = 'non200'">{{ tr('模型 × 非 200') }}</ElButton>
              <ElButton link class="tab-btn" :class="{ active: chartMode === 'ttft' }" @click="chartMode = 'ttft'">{{ tr('分模型 TTFT') }}</ElButton>
              <ElButton link class="tab-btn" :class="{ active: chartMode === 'tokens' }" @click="chartMode = 'tokens'">{{ tr('Token 消耗') }}</ElButton>
            </div>
          </div>
          <div class="card-body">
            <MultiSeriesChart
              :labels="timeLabels"
              :series="activeChartConfig.series"
              :unit="activeChartConfig.unit"
              :area-single="activeChartConfig.areaSingle"
              legend-mode="top"
              :height="210"
            />
          </div>
        </section>

        <section class="card">
          <div class="card-header">
            <h2><BarChart3 :size="15" style="color: var(--info)" /> {{ tr('响应状态分布') }}</h2>
          </div>
          <div class="card-body">
            <div class="status-bar-track">
              <div class="sb-ok" :style="{ width: ((summary.count2xx / Math.max(1, summary.totalRequests)) * 100).toFixed(2) + '%' }" />
              <div class="sb-warn" :style="{ width: (100 * summary.count4xx / Math.max(1, summary.totalRequests)).toFixed(2) + '%' }" />
              <div class="sb-err" :style="{ width: (100 * summary.count5xx / Math.max(1, summary.totalRequests)).toFixed(2) + '%' }" />
            </div>
            <div class="status-list">
              <div v-for="s in statusRows" :key="s.code" class="status-row">
                <div class="sr-left">
                  <ElTag size="small" class="mono"
                    :type="s.group === '2xx' ? 'success' : s.group === '4xx' ? 'warning' : s.group === '5xx' ? 'danger' : 'info'">{{ s.group == null ? tr('未知') : s.code }}</ElTag>
                  <span class="sr-label">{{ s.label }}</span>
                </div>
                <div class="sr-right num">
                  <strong>{{ formatInt(s.count) }}</strong>
                  <span class="sr-share">{{ s.share.toFixed(2) }}%</span>
                </div>
              </div>
            </div>
          </div>
        </section>
      </div>

      <template v-if="Array.isArray(analytics.byModel)">
      <!-- Row 3: Model Share Donut + Owned API Key Comparison -->
      <div class="share-grid">
        <section class="card">
          <div class="card-header">
            <h2><PieChart :size="15" style="color: var(--accent)" /> {{ tr('模型消耗占比') }}</h2>
            <div class="tabs" style="margin: 0">
              <ElButton link class="tab-btn" :class="{ active: shareMetric === 'tokens' }"
                @click="shareMetric = 'tokens'">{{ tr('按 Token') }}</ElButton>
              <ElButton link class="tab-btn" :class="{ active: shareMetric === 'requests' }"
                @click="shareMetric = 'requests'">{{ tr('按调用量') }}</ElButton>
            </div>
          </div>
          <div class="card-body">
            <DonutChart
              :items="modelDonutItems"
              :center-value="shareMetric === 'tokens' ? fmtTokens(modelDonutTotal) : formatInt(modelDonutTotal)"
              :center-label="shareMetric === 'tokens' ? 'Tokens' : tr('调用次数')"
              :mono-labels="true"
            />
          </div>
        </section>

        <section class="card">
          <div class="card-header">
            <h2><KeyRound :size="15" style="color: var(--warn)" /> {{ tr('我的 API Key 调用对比') }}</h2>
          </div>
          <div class="table-wrap">
            <ElTable class="zw-table key-cmp-table" table-layout="auto" :data="keyRows" row-key="id">
              <ElTableColumn label="API Key">
                <template #default="{ row: k }">
                  <div style="font-weight: 600; white-space: nowrap">{{ k.name }}</div>
                  <div class="mono" style="font-size: 12px; color: var(--text-muted)">{{ k.prefix }}</div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('调用量')">
                <template #default="{ row: k }"><div class="num" style="font-weight: 600; white-space: nowrap">{{ formatInt(k.requests) }}</div></template>
              </ElTableColumn>
              <ElTableColumn :label="tr('成功率 / 异常')">
                <template #default="{ row: k }">
                  <div class="num" style="white-space: nowrap">
                    <ElTag size="small" type="success">{{ fmtPct(k.successRate) }}</ElTag>
                    <div style="font-size: 11.5px; margin-top: 3px">
                      <span style="color: var(--warn)">4xx {{ k.s4xx }}</span> · <span style="color: var(--danger)">5xx {{ k.s5xx }}</span>
                    </div>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="team.internalUse ? tr('Token 消耗') : tr('Tokens / 估算')">
                <template #default="{ row: k }">
                  <div class="num" style="white-space: nowrap">
                    <ElTooltip v-if="!team.internalUse && k.cost != null" :content="formatExactDecimal(k.cost, 'CNY')"><div style="font-weight: 600">{{ formatSummaryMoney(k.cost) }}</div></ElTooltip>
                    <div style="font-size: 12px; color: var(--text-muted)">{{ fmtTokens(k.tokens) }}</div>
                  </div>
                </template>
              </ElTableColumn>
            </ElTable>
          </div>
        </section>
      </div>

      <!-- Row 4: Per-Model Detailed Breakdown -->
      <section class="card" style="margin-bottom: 16px">
        <div class="card-header">
          <h2><Cpu :size="15" style="color: var(--accent)" /> {{ tr('分模型调用与耗时明细') }}</h2>
        </div>
        <div class="filter-bar table-filters">
          <ElInput v-model="modelQuery" :prefix-icon="Search" clearable :placeholder="tr('搜索公开模型…')" :aria-label="tr('搜索公开模型…')" />
        </div>
        <div class="table-wrap filtered-table">
          <ElTable class="zw-table" table-layout="auto" :data="pagedModels" row-key="publicModel">
            <ElTableColumn :label="tr('公开模型')">
              <template #default="{ row: m }"><div class="mono" style="font-weight: 600">{{ m.publicModel }}</div></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('调用量占比')">
              <template #default="{ row: m }">
                <div style="min-width: 170px">
                  <div class="bar-cell num">
                    <span class="bar-val">{{ formatInt(m.requests) }}</span>
                    <div class="bar-track"><div class="bar-fill" :style="{ width: ((m.requests / maxModelReqs) * 100).toFixed(1) + '%' }" /></div>
                  </div>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('成功率')">
              <template #default="{ row: m }"><div class="num"><ElTag size="small" type="success">{{ fmtPct(m.successRate) }}</ElTag></div></template>
            </ElTableColumn>
            <ElTableColumn label="4xx / 5xx">
              <template #default="{ row: m }">
                <div class="num">
                  <span style="color: var(--warn)">{{ m.s4xx }}</span> / <span style="color: var(--danger)">{{ m.s5xx }}</span>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('P95 / 首响')">
              <template #default="{ row: m }"><div class="num">{{ fmtMs(m.p95Ms) }} <span style="color: var(--text-muted)">/ {{ fmtMs(m.ttftMs) }}</span></div></template>
            </ElTableColumn>
            <ElTableColumn label="Tokens">
              <template #default="{ row: m }"><div class="num">{{ fmtTokens(m.tokens) }}</div></template>
            </ElTableColumn>
            <ElTableColumn v-if="!team.internalUse" :label="tr('估算消费')">
              <template #default="{ row: m }"><ElTooltip :content="formatExactDecimal(m.cost, 'CNY')"><div class="num" style="font-weight: 600">{{ formatChargeMoney(m.cost) }}</div></ElTooltip></template>
            </ElTableColumn>
            <template #empty>{{ tr('无匹配模型调用记录') }}</template>
          </ElTable>
        </div>
        <PaginationBar v-model:page="modelPage" v-model:pageSize="modelPageSize" :total="filteredModels.length" />
      </section>

      <!-- Row 5: Customer Slow / Error Requests (with Request ID copy, zero internal upstream info) -->
      <section class="card">
        <div class="card-header">
          <h2><AlertTriangle :size="15" style="color: var(--warn)" /> {{ tr('慢请求与异常请求') }}</h2>
          <ElCheckbox style="display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; color: var(--text-secondary); cursor: pointer"
            v-model="slowOnlyError">
            <span>{{ tr('仅看非 200 异常') }}</span>
          </ElCheckbox>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="pagedSlow" row-key="requestId">
            <ElTableColumn label="X-Request-Id">
              <template #default="{ row: r }">
                <div class="mono" style="font-weight: 600; font-size: 12px">
                  <ElTooltip :content="tr('前往推理与归档查看完整事件详情')">
                    <ElButton link class="link-btn mono"
                    @click="emit('inspect-inference', r.requestId, { model: r.publicModel, from: resolvedRange.from, to: resolvedRange.to })">{{ r.requestId }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                  </ElTooltip>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('调用 API Key')">
              <template #default="{ row: r }">
                <div style="font-weight: 550">{{ r.keyName }}</div>
                <div class="mono" style="font-size: 11px; color: var(--text-muted)">{{ r.keyPrefix }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('公开模型')">
              <template #default="{ row: r }">
                <span class="mono">{{ r.publicModel }}</span>
                <ElTag size="small" type="info" style="margin-left: 6px">{{ r.stream == null ? '—' : r.stream ? 'SSE' : 'JSON' }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('状态')">
              <template #default="{ row: r }">
                <ElTag size="small" class="mono" :type="httpTagType(r.httpStatus)">{{ r.httpStatus == null || r.httpStatus < 0 ? tr('未知') : r.httpStatus }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('首响 TTFT')">
              <template #default="{ row: r }"><div class="num">{{ fmtMs(r.ttftMs) }}</div></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('总耗时')">
              <template #default="{ row: r }">
                <div class="num" style="font-weight: 650" :style="{ color: r.durationMs >= 8000 ? 'var(--danger)' : r.durationMs >= 0 ? 'var(--warn)' : 'var(--text-muted)' }">
                  {{ fmtMs(r.durationMs) }}
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('发生时间')">
              <template #default="{ row: r }"><div class="num" style="color: var(--text-muted)">{{ formatTime(r.occurredAt) }}</div></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')">
              <template #default="{ row: r }">
                <div style="white-space: nowrap">
                  <ElButton class="btn btn-sm"
                    @click="emit('inspect-inference', r.requestId, { model: r.publicModel, from: resolvedRange.from, to: resolvedRange.to })">{{ tr('查看推理详情') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                  <ElButton class="btn btn-sm btn-ghost btn-icon" style="margin-left: 4px"
                    @click="copyRequestId(r.requestId)" :aria-label="tr('复制 X-Request-Id')">
                    <Copy :size="13" />
                  </ElButton>
                </div>
              </template>
            </ElTableColumn>
            <template #empty>{{ tr('当前筛选条件下暂无记录') }}</template>
          </ElTable>
        </div>
        <PaginationBar v-model:page="slowPage" v-model:pageSize="slowPageSize" :total="filteredSlow.length" />
      </section>
      </template>
    </template>
  </div>
</template>

<style scoped>
.scope-card {
  padding: 13px 16px;
  margin-bottom: 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.scope-badge {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-secondary);
  overflow-wrap: anywhere;
}
.key-search { width: min(290px, 100%); }
.key-chips {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.key-chip {
  display: inline-flex;
  align-items: center;
  max-width: 100%;
  white-space: normal;
  overflow-wrap: anywhere;
  gap: 6px;
  padding: 6px 11px;
  border-radius: 999px;
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  color: var(--text-secondary);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color var(--dur-fast) var(--ease-apple), border-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.key-chip:hover { border-color: var(--border-strong); color: var(--text); }
.key-chip.active {
  background: rgba(0, 113, 227, 0.1);
  border-color: var(--accent);
  color: var(--accent);
  font-weight: 600;
}
.chip-prefix { font-size: 12px; }
@media (max-width: 680px) {
  .key-search :deep(.el-input__wrapper), .key-chip { min-height: 44px; }
}

.analytics-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.55fr) minmax(300px, 1fr);
  gap: 16px;
  margin-bottom: 16px;
}
.share-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.25fr);
  gap: 16px;
  margin-bottom: 16px;
}
@media (max-width: 1080px) {
  .analytics-grid, .share-grid { grid-template-columns: minmax(0, 1fr); }
}

.chart-legend {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 8px;
  font-size: 12px;
  color: var(--text-secondary);
}
.legend-item { display: inline-flex; align-items: center; gap: 5px; }
.legend-dot { width: 8px; height: 8px; border-radius: 999px; flex-shrink: 0; }
.hover-readout { margin-left: auto; font-size: 11.5px; color: var(--text); background: var(--surface-subtle); padding: 2px 8px; border-radius: 6px; }
.hover-hint { margin-left: auto; font-size: 11.5px; color: var(--text-muted); }
.svg-wrap { width: 100%; }
.trend-svg { width: 100%; height: auto; display: block; }

.status-bar-track {
  display: flex;
  height: 10px;
  border-radius: 999px;
  overflow: hidden;
  background: var(--surface-subtle);
  margin-bottom: 14px;
  gap: 2px;
}
.sb-ok { background: #34c759; }
.sb-warn { background: #ff9500; }
.sb-err { background: #ff3b30; }

.status-list { display: flex; flex-direction: column; gap: 8px; }
.status-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 5px 0;
  border-bottom: 1px solid var(--border-subtle);
  font-size: 12.5px;
}
.status-row:last-child { border-bottom: none; }
.sr-left { display: flex; align-items: center; gap: 8px; min-width: 0; }
.sr-label { color: var(--text-secondary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.sr-right { display: flex; align-items: center; gap: 8px; flex-shrink: 0; }
.sr-share { color: var(--text-muted); font-size: 12px; min-width: 44px; text-align: right; }

.donut-layout { display: flex; align-items: center; gap: 22px; flex-wrap: wrap; }
.donut-box { position: relative; width: 132px; height: 132px; flex-shrink: 0; }
.donut-svg { width: 132px; height: 132px; display: block; }
.donut-center {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  pointer-events: none;
}
.donut-center strong { font-size: 15px; font-weight: 700; color: var(--text); }
.donut-center span { font-size: 10.5px; color: var(--text-muted); }
.donut-legend { flex: 1; min-width: 190px; display: flex; flex-direction: column; gap: 8px; }
.dl-row { display: flex; justify-content: space-between; align-items: center; gap: 10px; font-size: 12.5px; }
.dl-name { display: inline-flex; align-items: center; gap: 7px; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dl-val { display: inline-flex; align-items: center; gap: 8px; flex-shrink: 0; }
.dl-val .muted { color: var(--text-muted); min-width: 38px; text-align: right; font-size: 11.5px; }

.bar-cell { display: flex; align-items: center; gap: 10px; }
.bar-val { min-width: 56px; font-weight: 600; }
.bar-track { flex: 1; height: 6px; border-radius: 999px; background: rgba(118, 118, 128, 0.14); overflow: hidden; }
.bar-fill { height: 100%; border-radius: 999px; background: var(--accent); }
</style>
