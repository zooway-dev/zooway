<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import {
  Activity,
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
import DonutChart from '../components/DonutChart.vue'
import MultiSeriesChart from '../components/MultiSeriesChart.vue'
import PaginationBar from '../components/PaginationBar.vue'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import { formatInt, formatTime, portalApi, session } from '../api/client.js'
import { formatChargeMoney, formatDurationMs, formatExactDecimal, formatPctRatio, formatSummaryMoney, formatTokensCompact, resolveTimeRange } from '../utils/format.js'
import { contextRange } from '../utils/routeContext.js'

const props = defineProps({
  team: { type: Object, required: true },
  initialFilter: { type: Object, default: () => ({}) },
})
const emit = defineEmits(['navigate', 'inspect-inference', 'toast'])

const timeRange = ref(contextRange(props.initialFilter, '24h', session.timeZone))
const monitorPresets = ['15m', '1h', '6h', '24h', '7d', 'today', 'yesterday']
const resolvedRange = computed(() => resolveTimeRange(timeRange.value, { timeZone: session.timeZone }))
const loading = ref(false)
const supported = ref(true)
const readError = ref('')
let revision = 0
const ownedKeys = ref([])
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

const isAllKeysSelected = computed(() =>
  ownedKeys.value.length > 0 && (!selectedKeyIds.value.length || selectedKeyIds.value.length === ownedKeys.value.length),
)

const effectiveKeyCount = computed(() =>
  isAllKeysSelected.value ? ownedKeys.value.length : selectedKeyIds.value.length,
)

const timeLabels = computed(() => series.value.map(p => p.at ? formatTime(p.at) : p.label))

const activeChartConfig = computed(() => {
  const pts = series.value
  if (chartMode.value === 'traffic' || !Array.isArray(analytics.value?.byModel)) {
    return {
      series: [{ key: 'total', label: '总调用量', color: '#0071e3', values: pts.map(p => (p.total == null || p.total < 0 ? null : Number(p.total))) }],
      unit: '',
      areaSingle: true,
    }
  }
  if (chartMode.value === 'non200') {
    return { series: analytics.value?.non200ByModelSeries || [], unit: '次', areaSingle: false }
  }
  if (chartMode.value === 'ttft') {
    return { series: analytics.value?.modelTtftSeries || [], unit: 'ms', areaSingle: false }
  }
  return {
    series: [{ key: 'tokensM', label: 'Token 消耗 (M)', color: '#5856d6', values: pts.map(p => (p.tokensM == null || Number(p.tokensM) < 0 ? null : Number(p.tokensM))) }],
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
  return formatTokensCompact(n, '未知')
}

function fmtPct(ratio) {
  return formatPctRatio(ratio, '未知', 2)
}

function fmtMs(ms) {
  return formatDurationMs(ms, '未知')
}

function httpBadgeClass(code) {
  if (code == null || code < 0) return ''
  if (code < 300) return 'badge-ok'
  if (code < 500) return 'badge-warn'
  return 'badge-danger'
}

function selectAllKeys() {
  selectedKeyIds.value = []
}

function toggleKey(keyId) {
  if (isAllKeysSelected.value) {
    selectedKeyIds.value = [keyId]
    return
  }
  const set = new Set(selectedKeyIds.value)
  if (set.has(keyId)) {
    set.delete(keyId)
    selectedKeyIds.value = set.size ? Array.from(set) : []
  } else {
    set.add(keyId)
    selectedKeyIds.value = set.size >= ownedKeys.value.length ? [] : Array.from(set)
  }
}

function isKeyChecked(keyId) {
  return isAllKeysSelected.value || selectedKeyIds.value.includes(keyId)
}

async function copyRequestId(requestId) {
  try {
    await navigator.clipboard.writeText(requestId)
    emit('toast', `已复制请求号 ${requestId}`, 'ok')
  } catch {
    emit('toast', `请手动复制 ${requestId}`, 'info')
  }
}

async function load() {
  const current = ++revision
  readError.value = ''
  ownedKeys.value = []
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
    ownedKeys.value = res.ownedKeys || []
    analytics.value = res.data
  } catch (e) {
    if (current === revision) readError.value = e.message || '加载监控数据失败'
  } finally {
    if (current === revision) loading.value = false
  }
}

onMounted(load)
watch(() => props.team?.id, () => {
  selectedKeyIds.value = []
  modelPage.value = 1
  slowPage.value = 1
  load()
})
watch(() => [session.mode, selectedKeyIds.value.join(',')], load)
watch(timeRange, load, { deep: true })
watch(modelQuery, () => { modelPage.value = 1 })
watch(slowOnlyError, () => { slowPage.value = 1 })
</script>

<template>
  <div>
    <div class="page-head">
      <div style="flex: 1; min-width: 280px">
        <h1>监控与调用统计</h1>
        <p>按您个人归属的 API Key 实时观测调用量、200/4xx/5xx 状态码、分模型首响 TTFT、Token 消耗与慢请求明细。</p>
      </div>
      <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap; flex-shrink: 0">
        <TimeRangePicker
          v-model="timeRange"
          :presets="monitorPresets"
          :time-zone="session.timeZone"
          :max-days="31"
        />
        <button class="btn" type="button" @click="load" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>刷新</span>
        </button>
      </div>
    </div>

    <!-- Strict Key-Ownership Scope Bar -->
    <section class="card scope-card">
      <div class="scope-top">
        <div class="scope-badge">
          <ShieldCheck :size="15" style="color: var(--ok); flex-shrink: 0" />
          <span>
            数据权限范围：仅统计账号 <strong class="mono">{{ session.user?.login }}</strong> 在「<strong>{{ team.name }}</strong>」名下归属的
            <strong>{{ ownedKeys.length }}</strong> 把 API Key（已选 <strong>{{ effectiveKeyCount }}</strong> 把）；服务端按 Key 归属强隔离，不包含其他成员 Key 及内部上游路由信息。
          </span>
        </div>
      </div>

      <div v-if="ownedKeys.length" class="key-chips">
        <button type="button" class="key-chip" :class="{ active: isAllKeysSelected }" @click="selectAllKeys">
          <Check v-if="isAllKeysSelected" :size="12" />
          <span>全部我的 Key ({{ ownedKeys.length }})</span>
        </button>
        <button
          v-for="k in ownedKeys"
          :key="k.id"
          type="button"
          class="key-chip"
          :class="{ active: !isAllKeysSelected && isKeyChecked(k.id) }"
          @click="toggleKey(k.id)"
        >
          <KeyRound :size="12" />
          <span>{{ k.name }}</span>
          <span class="mono chip-prefix">{{ k.keyPrefix }}</span>
        </button>
      </div>
    </section>

    <p v-if="readError" class="alert alert-warn" role="alert">{{ readError }}</p>
    <div v-else-if="!supported" class="alert alert-warn" style="margin-bottom: 16px">
      当前实时后端尚未开放租户侧监控接口 <code class="mono">GET /account/teams/{team}/analytics/overview</code>（须服务端校验 Key 归属当前用户，详见 <code class="mono">docs/frontend-api-gaps.md</code>）；可切至「演示」模式体验完整监控视图。
    </div>

    <!-- Empty State when User Owns 0 Keys in Active Team -->
    <div v-else-if="!ownedKeys.length" class="card empty-state">
      <KeyRound :size="28" style="color: var(--text-muted); margin-bottom: 8px" />
      <p style="margin: 0 0 6px; font-weight: 600">您在「{{ team.name }}」尚未创建归属本人的 API Key</p>
      <p style="margin: 0 0 14px; font-size: 13px; color: var(--text-muted)">
        基于数据权限隔离策略，您仅可查看归属自己名下 API Key 的调用统计与错误日志。
      </p>
      <button class="btn btn-primary" type="button" @click="emit('navigate', 'keys')">前往创建 API Key →</button>
    </div>

    <template v-else-if="analytics">
      <!-- 4 Customer KPIs -->
      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-label"><span>我的 Key 总调用 ({{ resolvedRange.label }})</span><Activity :size="15" style="color: var(--accent)" /></div>
          <div class="kpi-value num">{{ formatInt(summary.totalRequests) }}</div>
          <div class="kpi-sub num">平均 {{ summary.qpsAvg != null && Number(summary.qpsAvg) >= 0 ? Number(summary.qpsAvg).toLocaleString('zh-CN', { maximumFractionDigits: 3 }) : '未知' }} QPS · 覆盖 {{ effectiveKeyCount }} 把 Key</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>请求成功率 / 状态码</span><CheckCircle2 :size="15" style="color: var(--ok)" /></div>
          <div class="kpi-value num" style="color: var(--ok)">{{ fmtPct(summary.successRate) }}</div>
          <div class="kpi-sub num">
            2xx {{ formatInt(summary.count2xx) }} ·
            <span style="color: var(--warn)">4xx {{ formatInt(summary.count4xx) }}</span> ·
            <span style="color: var(--danger)">5xx {{ formatInt(summary.count5xx) }}</span>
          </div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>端到端 P95 / 首响 TTFT</span><Timer :size="15" style="color: var(--info)" /></div>
          <div class="kpi-value num">{{ fmtMs(summary.p95Ms) }}</div>
          <div class="kpi-sub num">流式平均首响 {{ fmtMs(summary.avgTtftMs) }}</div>
        </div>
        <div v-if="'totalTokens' in summary" class="kpi-card">
          <div class="kpi-label"><span>Token 消耗{{ summary.estimatedCost != null ? ' / 期间估算' : '' }}</span><Zap :size="15" style="color: var(--warn)" /></div>
          <div class="kpi-value num">{{ fmtTokens(summary.totalTokens) }}</div>
          <div class="kpi-sub num">
            缓存命中 {{ fmtPct(summary.cacheHitRate) }}
            <span v-if="summary.estimatedCost != null" :title="formatExactDecimal(summary.estimatedCost, 'CNY')"> · 估算 {{ formatSummaryMoney(summary.estimatedCost) }}</span>
          </div>
        </div>
      </div>

      <!-- Row 2: Multi-Mode Trend Chart + Status Breakdown -->
      <div class="analytics-grid">
        <section class="card">
          <div class="card-header">
            <h2><TrendingUp :size="15" style="color: var(--accent)" /> 调用与异常波动趋势</h2>
            <div v-if="Array.isArray(analytics.byModel)" class="tabs" style="margin: 0">
              <button type="button" class="tab-btn" :class="{ active: chartMode === 'traffic' }" @click="chartMode = 'traffic'">调用量</button>
              <button type="button" class="tab-btn" :class="{ active: chartMode === 'non200' }" @click="chartMode = 'non200'">模型 × 非 200</button>
              <button type="button" class="tab-btn" :class="{ active: chartMode === 'ttft' }" @click="chartMode = 'ttft'">分模型 TTFT</button>
              <button type="button" class="tab-btn" :class="{ active: chartMode === 'tokens' }" @click="chartMode = 'tokens'">Token 消耗</button>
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
            <h2><BarChart3 :size="15" style="color: var(--info)" /> 响应状态分布</h2>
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
                  <span class="badge mono" :class="s.group === '2xx' ? 'badge-ok' : s.group === '4xx' ? 'badge-warn' : s.group === '5xx' ? 'badge-danger' : ''">{{ s.code }}</span>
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
            <h2><PieChart :size="15" style="color: var(--accent)" /> 模型消耗占比</h2>
            <div class="tabs" style="margin: 0">
              <button type="button" class="tab-btn" :class="{ active: shareMetric === 'tokens' }" @click="shareMetric = 'tokens'">按 Token</button>
              <button type="button" class="tab-btn" :class="{ active: shareMetric === 'requests' }" @click="shareMetric = 'requests'">按调用量</button>
            </div>
          </div>
          <div class="card-body">
            <DonutChart
              :items="modelDonutItems"
              :center-value="shareMetric === 'tokens' ? fmtTokens(modelDonutTotal) : formatInt(modelDonutTotal)"
              :center-label="shareMetric === 'tokens' ? 'Tokens' : '调用次数'"
              :mono-labels="true"
            />
          </div>
        </section>

        <section class="card">
          <div class="card-header">
            <h2><KeyRound :size="15" style="color: var(--warn)" /> 我的 API Key 调用对比</h2>
          </div>
          <div class="table-wrap">
            <table class="data-table key-cmp-table">
              <thead>
                <tr>
                  <th>API Key</th>
                  <th style="text-align: right">调用量</th>
                  <th style="text-align: right">成功率 / 异常</th>
                  <th style="text-align: right">Tokens / 估算</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="k in keyRows" :key="k.id">
                  <td>
                    <div style="font-weight: 600; white-space: nowrap">{{ k.name }}</div>
                    <div class="mono" style="font-size: 12px; color: var(--text-muted)">{{ k.prefix }}</div>
                  </td>
                  <td class="num" style="text-align: right; font-weight: 600; white-space: nowrap">{{ formatInt(k.requests) }}</td>
                  <td class="num" style="text-align: right; white-space: nowrap">
                    <span class="badge badge-ok">{{ fmtPct(k.successRate) }}</span>
                    <div style="font-size: 11.5px; margin-top: 3px">
                      <span style="color: var(--warn)">4xx {{ k.s4xx }}</span> · <span style="color: var(--danger)">5xx {{ k.s5xx }}</span>
                    </div>
                  </td>
                  <td class="num" style="text-align: right; white-space: nowrap">
                    <div v-if="k.cost != null" style="font-weight: 600" :title="formatExactDecimal(k.cost, 'CNY')">{{ formatSummaryMoney(k.cost) }}</div>
                    <div style="font-size: 12px; color: var(--text-muted)">{{ fmtTokens(k.tokens) }}</div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
      </div>

      <!-- Row 4: Per-Model Detailed Breakdown -->
      <section class="card" style="margin-bottom: 16px">
        <div class="card-header">
          <h2><Cpu :size="15" style="color: var(--accent)" /> 分模型调用与耗时明细</h2>
          <div style="position: relative; width: 220px">
            <Search :size="14" style="position: absolute; left: 10px; top: 9px; color: var(--text-muted); pointer-events: none" />
            <input v-model="modelQuery" class="input" style="padding-left: 30px" placeholder="搜索公开模型…" />
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>公开模型</th>
                <th>调用量占比</th>
                <th style="text-align: right">成功率</th>
                <th style="text-align: right">4xx / 5xx</th>
                <th style="text-align: right">P95 / 首响</th>
                <th style="text-align: right">Tokens</th>
                <th style="text-align: right">估算消费</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="m in pagedModels" :key="m.publicModel">
                <td class="mono" style="font-weight: 600">{{ m.publicModel }}</td>
                <td style="min-width: 170px">
                  <div class="bar-cell num">
                    <span class="bar-val">{{ formatInt(m.requests) }}</span>
                    <div class="bar-track"><div class="bar-fill" :style="{ width: ((m.requests / maxModelReqs) * 100).toFixed(1) + '%' }" /></div>
                  </div>
                </td>
                <td class="num" style="text-align: right"><span class="badge badge-ok">{{ fmtPct(m.successRate) }}</span></td>
                <td class="num" style="text-align: right">
                  <span style="color: var(--warn)">{{ m.s4xx }}</span> / <span style="color: var(--danger)">{{ m.s5xx }}</span>
                </td>
                <td class="num" style="text-align: right">{{ fmtMs(m.p95Ms) }} <span style="color: var(--text-muted)">/ {{ fmtMs(m.ttftMs) }}</span></td>
                <td class="num" style="text-align: right">{{ fmtTokens(m.tokens) }}</td>
                <td class="num" style="text-align: right; font-weight: 600" :title="formatExactDecimal(m.cost, 'CNY')">{{ formatChargeMoney(m.cost) }}</td>
              </tr>
              <tr v-if="!pagedModels.length">
                <td colspan="7" style="text-align: center; color: var(--text-muted); padding: 24px">无匹配模型调用记录</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="modelPage" v-model:pageSize="modelPageSize" :total="filteredModels.length" />
      </section>

      <!-- Row 5: Customer Slow / Error Requests (with Request ID copy, zero internal upstream info) -->
      <section class="card">
        <div class="card-header">
          <h2><AlertTriangle :size="15" style="color: var(--warn)" /> 慢请求与异常请求记录（可直接点 Request ID 排查推理详情）</h2>
          <label style="display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; color: var(--text-secondary); cursor: pointer">
            <input v-model="slowOnlyError" type="checkbox" />
            <span>仅看非 200 异常</span>
          </label>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>X-Request-Id</th>
                <th>调用 API Key</th>
                <th>公开模型</th>
                <th>状态</th>
                <th style="text-align: right">首响 TTFT</th>
                <th style="text-align: right">总耗时</th>
                <th style="text-align: right">发生时间</th>
                <th style="text-align: right">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r in pagedSlow" :key="r.requestId">
                <td class="mono" style="font-weight: 600; font-size: 12px">
                  <button class="link-btn mono" type="button" title="前往推理与归档查看完整事件详情" @click="emit('inspect-inference', r.requestId, { model: r.publicModel, from: resolvedRange.from, to: resolvedRange.to })">{{ r.requestId }}</button>
                </td>
                <td>
                  <div style="font-weight: 550">{{ r.keyName }}</div>
                  <div class="mono" style="font-size: 11px; color: var(--text-muted)">{{ r.keyPrefix }}</div>
                </td>
                <td>
                  <span class="mono">{{ r.publicModel }}</span>
                  <span class="badge" style="margin-left: 6px">{{ r.stream == null ? '—' : r.stream ? 'SSE' : 'JSON' }}</span>
                </td>
                <td><span class="badge mono" :class="httpBadgeClass(r.httpStatus)">{{ r.httpStatus == null || r.httpStatus < 0 ? '未知' : r.httpStatus }}</span></td>
                <td class="num" style="text-align: right">{{ fmtMs(r.ttftMs) }}</td>
                <td class="num" style="text-align: right; font-weight: 650" :style="{ color: r.durationMs >= 8000 ? 'var(--danger)' : r.durationMs >= 0 ? 'var(--warn)' : 'var(--text-muted)' }">{{ fmtMs(r.durationMs) }}</td>
                <td class="num" style="text-align: right; color: var(--text-muted)">{{ formatTime(r.occurredAt) }}</td>
                <td style="text-align: right; white-space: nowrap">
                  <button class="btn btn-sm" type="button" @click="emit('inspect-inference', r.requestId, { model: r.publicModel, from: resolvedRange.from, to: resolvedRange.to })">查看详情</button>
                  <button class="btn btn-sm btn-ghost btn-icon" style="margin-left: 4px" type="button" @click="copyRequestId(r.requestId)" title="复制 X-Request-Id">
                    <Copy :size="13" />
                  </button>
                </td>
              </tr>
              <tr v-if="!pagedSlow.length">
                <td colspan="8" style="text-align: center; color: var(--text-muted); padding: 24px">当前筛选条件下暂无记录</td>
              </tr>
            </tbody>
          </table>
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
}
.key-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.key-chip {
  display: inline-flex;
  align-items: center;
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
.chip-prefix { font-size: 11px; opacity: 0.78; }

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
  .analytics-grid, .share-grid { grid-template-columns: 1fr; }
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
