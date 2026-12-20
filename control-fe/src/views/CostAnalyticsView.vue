<script setup>
import { locale, tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, onMounted, ref, watch } from 'vue'
import {
  AlertTriangle,
  ArrowRight,
  Building2,
  CircleDollarSign,
  Cpu,
  Crown,
  Download,
  Flame,
  KeyRound,
  PieChart,
  RefreshCw,
  Search,
  Server,
  TrendingUp,
  Users,
  Wallet,
} from 'lucide-vue-next'
import DonutChart from '../components/DonutChart.vue'
import MultiSeriesChart from '../components/MultiSeriesChart.vue'
import PaginationBar from '../components/PaginationBar.vue'
import HistoryFilter from '../components/catalog/HistoryFilter.vue'
import { matchingPage, modelChoices } from '../components/reports/reportChoices.js'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import { DEMO_MODE_ENABLED, adminSession, controlApi, hasPerm } from '../api/client.js'
import {
  compareDecimalStrings, currencySymbol, formatChargeMoney, formatCount,
  formatExactDecimal, formatSummaryMoney, formatTokensCompact, isUnknownSentinel, resolveTimeRange, triggerBlobDownload,
} from '../utils/format.js'
import { contextRange } from '../utils/routeContext.js'

const emit = defineEmits(['toast', 'navigate', 'drilldown-analytics'])
const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })

const timeRange = ref(contextRange(props.initialFilter, '7d', adminSession.timeZone))
const costPresets = ['24h', '7d', '30d', 'month', 'today', 'yesterday']
const resolvedRange = computed(() => resolveTimeRange(timeRange.value, { timeZone: adminSession.timeZone }))
const tierFilter = ref('') // '' | 'KA' | 'GROWTH' | 'LONGTAIL'
const billingFilter = ref('') // '' | 'PREPAID' | 'POSTPAID'
const currencyFilter = ref('') // '' | 'CNY' | 'USD'
const orgTeamIdFilter = ref('') // '' | <team UUID>
const loading = ref(false)
const supported = ref(true)
const cost = ref(null)
const teamId = ref(props.initialFilter.teamId || '')
const publicModel = ref(props.initialFilter.model || '')
const tag = ref('')
const keyTag = computed(() => {
  const value = tag.value.trim()
  return value.length > 4 && value.startsWith('sk-') && value.endsWith('-') ? value.slice(3, -1) : value
})
const lastQuery = ref({})
const exporting = ref(false)
const reportTeams = computed(() => {
  const names = new Map()
  for (const row of cost.value?.byTeam || []) {
    if (!names.has(row.id)) names.set(row.id, row.name || row.id)
    if (row.parentTeamId && !names.has(row.parentTeamId)) names.set(row.parentTeamId, row.parentTeamName || row.parentTeamId)
  }
  return Array.from(names, ([id, name]) => ({ id, name: tr('{0}（历史记录）', name) }))
})
const historical = computed(() => cost.value?.orgAttribution === 'historical')
const missingOrg = computed(() => cost.value?.byTeam?.some(t => t.orgAttribution === 'missing'))
function versionKey(row) {
  // A rename of the parent can split a child's version into two historical rows.
  return JSON.stringify([row.teamId || row.id, row.orgVersionId, row.parentTeamName, row.keyId])
}
function orgDetail(row) {
  if (row.orgAttribution === 'missing') return tr('缺少受理时组织快照')
  if (row.orgAttribution !== 'historical') return ''
  const parent = row.parentTeamId ? (row.parentTeamName || row.parentTeamId) : tr('顶级团队')
  return tr('{0} · 成本中心 {1}', parent, row.costCenter || tr('未设置'))
}
const pendingFilter = computed(() => Boolean(cost.value) && (
  teamId.value !== (lastQuery.value.teamId || '') || publicModel.value.trim() !== (lastQuery.value.publicModel || '') ||
  keyTag.value !== (lastQuery.value.keyTag || '')
))
let loadRevision = 0
let requestedQuery

const activeCurrency = computed(() => cost.value?.currency || currencyFilter.value || 'CNY')
const activeSymbol = computed(() => currencySymbol(activeCurrency.value))

const hoverIdx = ref(-1)
const teamQuery = ref('')
const teamPage = ref(1)
const teamPageSize = ref(10)

const subTab = ref('key')
const subPage = ref(1)
const subPageSize = ref(10)

const summary = computed(() => cost.value?.summary || {})
const trend = computed(() => cost.value?.dailyTrend || [])
const tierSummary = computed(() => cost.value?.tierSummary || [])

// 报表已排除未知金额并合并调账，汇总后可能恰好为 -1。
const signed = { sentinelUnknown: false }

const trendLabels = computed(() => trend.value.map(p => p.day))
const trendSeries = computed(() => [
  { key: 'revenue', label: tr('对客营收 ({0})', activeSymbol.value.trim()), color: '#0071e3', values: trend.value.map(p => p.revenue) },
  { key: 'cost', label: tr('采购成本 ({0})', activeSymbol.value.trim()), color: '#ff9500', values: trend.value.map(p => p.cost) },
  { key: 'profit', label: tr('净毛利 ({0})', activeSymbol.value.trim()), color: '#34c759', values: trend.value.map(p => p.profit) },
])

const tierDonutItems = computed(() =>
  tierSummary.value.map(s => ({
    key: s.tier,
    label: `${s.label} (${s.teams})`,
    value: s.revenue,
    valueText: formatSummaryMoney(s.revenue, activeCurrency.value, signed),
    valueTitle: formatExactDecimal(s.revenue, activeCurrency.value),
    pct: Number(s.sharePct || 0),
    color: s.color,
  })),
)

const filteredTeams = computed(() => {
  const q = teamQuery.value.trim().toLowerCase()
  const list = cost.value?.byTeam || []
  if (!q) return list
  return list.filter(t => `${t.name || t.id} ${orgDetail(t)} ${t.owner} ${t.pricingTag}`.toLowerCase().includes(q))
})
const maxTeamRev = computed(() => Math.max(1, ...filteredTeams.value.map(t => Number(t.revenue || 0))))
const pagedTeams = computed(() =>
  filteredTeams.value.slice((teamPage.value - 1) * teamPageSize.value, teamPage.value * teamPageSize.value),
)

const activeSubRows = computed(() => {
  if (subTab.value === 'key') return cost.value?.byKey || []
  if (subTab.value === 'user') return cost.value?.byUser || []
  if (subTab.value === 'model') return cost.value?.byModelCost || []
  return cost.value?.byProviderCost || []
})
const pagedSubRows = computed(() =>
  activeSubRows.value.slice((subPage.value - 1) * subPageSize.value, subPage.value * subPageSize.value),
)

const runwayRiskTeams = computed(() => (cost.value?.byTeam || []).filter(t => t.active !== false &&
  t.orgAttribution !== 'missing' && t.runwayDays != null && t.runwayDays < 5))
const invertedModels = computed(() => (cost.value?.byModelCost || []).filter(m => m.marginPct < 0))

function fmtInt(n) {
  return formatCount(n, tr('未知'))
}

function fmtTokens(n) {
  return formatTokensCompact(n, tr('未知'))
}

function fmtMetricPct(v) {
  if (v === null || v === undefined || v === '') return '—'
  return `${Number(v).toFixed(1)}%`
}

function tierBadge(tier) {
  if (tier === 'KA') return { label: tr('KA 大客户'), cls: 'badge-brand' }
  if (tier === 'GROWTH') return { label: tr('成长型'), cls: 'badge-info' }
  return { label: tr('长尾自助'), cls: '' }
}

async function loadOrgOptions(filters = {}) {
  if (hasPerm('accounts')) {
    const result = await controlApi.getAccountPage('teams', filters.page, filters.size, filters.q)
    if (result.total) return {
      total: result.total,
      items: result.items.map(({ id, name, costCenter }) => ({ id, name: costCenter ? name + ' · ' + costCenter : name })),
    }
  }
  // Historical names are search hints only. Allocation always uses the server's recorded versions.
  return matchingPage(reportTeams.value, filters)
}

async function load(refreshLabels = false) {
  const current = ++loadRevision
  loading.value = true
  try {
    const r = resolvedRange.value
    // Reuse the submitted filters, including any request still in flight.
    const query = refreshLabels === true && requestedQuery ? requestedQuery : {
      range: r.mode === 'relative' ? (r.preset || '7d') : '7d',
      from: r.mode === 'absolute' ? r.from : undefined,
      to: r.mode === 'absolute' ? r.to : undefined,
      tier: tierFilter.value,
      billingMode: billingFilter.value,
      currency: currencyFilter.value,
      orgTeamId: orgTeamIdFilter.value || undefined,
      teamId: teamId.value,
      publicModel: publicModel.value.trim(),
      keyTag: keyTag.value,
    }
    requestedQuery = query
    const res = await controlApi.getCostAnalytics(query)
    if (current !== loadRevision) return
    supported.value = res.supported
    cost.value = res.data
    lastQuery.value = { ...query, from: res.data?.from || r.from, to: res.data?.to || r.to, currency: activeCurrency.value }
    if (res.data?.from && res.data?.to) requestedQuery = lastQuery.value
    if (refreshLabels !== true) {
      subPage.value = 1
      teamPage.value = 1
    }
  } catch (e) {
    if (current !== loadRevision) return
    cost.value = null
    emit('toast', e.message, 'danger')
  } finally {
    if (current === loadRevision) loading.value = false
  }
}

function clearAllocation() {
  teamId.value = ''
  publicModel.value = ''
  tag.value = ''
  load()
}

function context(overrides) {
  const { teamId, publicModel, from, to } = lastQuery.value
  return { teamId, model: publicModel, from, to, requestId: props.initialFilter.requestId, ...overrides }
}

async function exportKeys() {
  if (exporting.value || pendingFilter.value || loading.value || !cost.value?.byKey?.length) return
  exporting.value = true
  try {
    const file = await controlApi.exportCostKeys(lastQuery.value, cost.value.byKey)
    triggerBlobDownload(file.blob, file.filename || 'cost-keys.csv')
  } catch (e) {
    emit('toast', e.status === 403 ? tr('请确认当前账号有成本分析的审计权限。') : e.message, 'danger')
  } finally {
    exporting.value = false
  }
}

onMounted(load)
watch(() => adminSession.mode, load)
watch(locale, () => load(true))
watch(() => [tierFilter.value, billingFilter.value, currencyFilter.value, orgTeamIdFilter.value], load)
watch(timeRange, load, { deep: true })
watch(teamQuery, () => { teamPage.value = 1 })
watch(subTab, () => { subPage.value = 1 })
</script>

<template>
  <div>
    <div class="page-head">
      <div style="flex: 1; min-width: 280px">
        <h1>{{ tr('成本与大客户分析') }}</h1>
        <p>{{ tr('识别 KA 大客户、核算营收与采购毛利，及时预警预付余额跑道耗尽与模型价格倒挂。') }}</p>
      </div>
      <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap; flex: 1 1 auto; justify-content: flex-end; min-width: 0">
        <TimeRangePicker
          v-model="timeRange"
          align="left"
          :presets="costPresets"
          :time-zone="adminSession.timeZone"
          :max-days="93"
          :absolute-supported="true"
        />
        <select v-model="currencyFilter" class="select" style="width: auto">
          <option value="">{{ tr('默认币种') }}</option>
          <option value="CNY">CNY (¥)</option>
          <option value="USD">USD ($)</option>
        </select>
        <select v-model="tierFilter" class="select" style="width: auto">
          <option value="">{{ tr('全部客户分级') }}</option>
          <option value="KA">{{ tr('仅看 KA 大客户') }}</option>
          <option value="GROWTH">{{ tr('成长型客户') }}</option>
          <option value="LONGTAIL">{{ tr('长尾 / 自助') }}</option>
        </select>
        <select v-model="billingFilter" class="select" style="width: auto">
          <option value="">{{ tr('全部结算方式') }}</option>
          <option value="PREPAID">{{ tr('预付钱包 (PREPAID)') }}</option>
          <option value="POSTPAID">{{ tr('授信后付 (POSTPAID)') }}</option>
        </select>
        <HistoryFilter v-model="orgTeamIdFilter" lazy style="width: 222px" :label="tr('按组织子树汇总')"
          :placeholder="tr('全部组织 / 部门')" :load-page="loadOrgOptions" />
        <button class="btn" type="button" @click="load" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </button>
      </div>
    </div>

    <form class="cost-filters card" @submit.prevent="load">
      <div class="field"><label for="cost-team">{{ tr('单个团队') }}</label>
        <HistoryFilter input-id="cost-team" v-model="teamId" :label="tr('单个团队')" :placeholder="tr('全部团队')" :load-page="loadOrgOptions" @submit="load" />
      </div>
      <div class="field"><label for="cost-model">{{ tr('公开模型') }}</label>
        <HistoryFilter input-id="cost-model" v-model="publicModel" :label="tr('公开模型')" :placeholder="tr('全部模型')" :load-page="modelChoices()" @submit="load" />
      </div>
      <label class="field">{{ tr('业务标签') }}
        <input v-model="tag" class="input mono" maxlength="20" :placeholder="tr('如 userapi-dev 或 sk-userapi-dev-')" />
      </label>
      <div class="filter-actions">
        <button class="btn btn-primary" type="submit" :disabled="loading">{{ loading ? tr('查询中…') : tr('筛选报表') }}</button>
        <button class="btn" type="button" @click="clearAllocation">{{ tr('清除') }}</button>
      </div>
      <p class="filter-note" role="status">
        <strong v-if="pendingFilter">{{ tr('条件已更改，点击「筛选报表」更新下方数据。') }}</strong>
        <strong v-if="historical">{{ tr('按受理时组织归属') }}</strong>
        <template v-if="historical"> {{ tr('· 团队调整前后的费用分行展示，迟到的账单仍归原部门。') }}</template>
        <template v-else-if="cost">{{ tr('此报表未提供历史组织快照。') }}</template>
        {{ tr('个人按 Key 持有人统计。模型和业务标签精确匹配，多个条件取交集。') }}
      </p>
    </form>

    <div v-if="!supported" class="alert alert-warn" style="margin-bottom: 16px">
      {{ tr('当前实时后端尚未开放成本与毛利分析接口') }} <code class="mono">GET /admin/analytics/cost</code>{{ tr('（已登记在') }} <code class="mono">docs/frontend-api-gaps.md</code>{{ tr('）') }}<template v-if="DEMO_MODE_ENABLED">{{ demoHints.cost }}</template>{{ tr('。') }}
    </div>

    <p v-if="missingOrg" class="alert alert-warn">{{ tr('部分请求早于首份组织快照，仅保留原团队 ID，不按现有部门重新分摊。') }}</p>
    <div v-if="orgTeamIdFilter || cost?.orgTeamId" class="alert alert-info" style="margin-bottom: 16px; display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap">
      <div>
        {{ tr('统计部门') }} <code class="mono">{{ orgTeamIdFilter || cost?.orgTeamId }}</code>
        {{ tr('及{0}下属团队的成本与毛利。', historical ? tr('请求受理时') : tr('当前')) }}
      </div>
      <button v-if="orgTeamIdFilter" type="button" class="btn btn-sm" @click="orgTeamIdFilter = ''">{{ tr('清除部门筛选') }}</button>
    </div>

    <template v-if="cost">
      <!-- 4 FinOps KPIs -->
      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('期间总营收（对客应收）') }}</span><CircleDollarSign :size="15" style="color: var(--accent)" /></div>
          <div class="kpi-value num" :title="formatExactDecimal(summary.revenue, activeCurrency)">{{ formatSummaryMoney(summary.revenue, activeCurrency, signed) }}</div>
          <div class="kpi-sub num" style="color: var(--ok)">{{ tr('较上周期 {0}', summary.revenueDeltaPct != null ? `${Number(summary.revenueDeltaPct) >= 0 ? '+' : ''}${summary.revenueDeltaPct}%` : '—') }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('上游采购成本（应付）') }}</span><Wallet :size="15" style="color: var(--warn)" /></div>
          <div class="kpi-value num" :title="formatExactDecimal(summary.purchaseCost, activeCurrency)">{{ formatSummaryMoney(summary.purchaseCost, activeCurrency, signed) }}</div>
          <div class="kpi-sub num">{{ tr('Prompt 缓存命中预计节省') }} <span :title="formatExactDecimal(summary.cacheSavings, activeCurrency)">{{ formatSummaryMoney(summary.cacheSavings, activeCurrency, signed) }}</span></div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('综合毛利 / 毛利率') }}</span><TrendingUp :size="15" style="color: var(--ok)" /></div>
          <div class="kpi-value num" :style="{ color: compareDecimalStrings(summary.grossProfit, '0') < 0 ? 'var(--danger)' : 'var(--ok)' }" :title="formatExactDecimal(summary.grossProfit, activeCurrency)">{{ formatSummaryMoney(summary.grossProfit, activeCurrency, signed) }}</div>
          <div class="kpi-sub num">
            {{ tr('毛利率') }} <strong>{{ summary.grossMarginPct != null ? `${summary.grossMarginPct}%` : '—' }}</strong>
            <span v-if="summary.invertedModelCount" style="color: var(--danger)"> {{ tr('· {0} 个模型倒挂', summary.invertedModelCount) }}</span>
          </div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('KA 大客户集中度 / 预警') }}</span><Crown :size="15" style="color: var(--info)" /></div>
          <div class="kpi-value num">{{ summary.kaTop3SharePct != null ? `${summary.kaTop3SharePct}%` : '—' }}</div>
          <div class="kpi-sub num">
            {{ tr('前三大客户占总营收 ·') }}
            <span :style="{ color: summary.runwayAlertCount ? 'var(--danger)' : 'var(--ok)' }">
              {{ tr('{0} 个客户余额 < 3 天', summary.runwayAlertCount ?? 0) }}
            </span>
          </div>
        </div>
      </div>

      <!-- Row 2: Revenue / Cost / Profit Trend + Customer Tier & Risk Radar -->
      <div class="finops-grid">
        <section class="card">
          <div class="card-header">
            <h2><TrendingUp :size="15" style="color: var(--accent)" /> {{ tr('营收、采购成本与净毛利趋势 ({0})', activeCurrency) }}</h2>
            <span style="font-size: 12px; color: var(--text-muted)">{{ tr('点击图例可独显单条趋势曲线，支持负毛利展示') }}</span>
          </div>
          <div class="card-body">
            <MultiSeriesChart :labels="trendLabels" :series="trendSeries" :unit-prefix="activeSymbol" :allow-negative="true" legend-mode="top" :height="210">
              <template #hover-value="{ value }">
                <span class="trend-exact">{{ value == null ? tr('未知') : formatExactDecimal(value, activeCurrency) }}</span>
              </template>
            </MultiSeriesChart>
          </div>
        </section>

        <section class="card">
          <div class="card-header">
            <h2><PieChart :size="15" style="color: var(--info)" /> {{ tr('客户分层与经营风险雷达') }}</h2>
          </div>
          <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
            <DonutChart
              :items="tierDonutItems"
              :center-value="summary.kaTop3SharePct != null && Number(summary.kaTop3SharePct) >= 0 ? `${summary.kaTop3SharePct}%` : '—'"
              :center-label="tr('前三大客户')"
              :size="120"
              :stroke-width="16"
              :scrollable="false"
            />

            <!-- Actionable Risk Radar -->
            <div class="risk-list">
              <div v-for="t in runwayRiskTeams" :key="versionKey(t)" class="risk-item risk-warn">
                <Flame :size="14" style="flex-shrink: 0; margin-top: 2px" />
                <div style="flex: 1">
                  <strong>{{ t.name }}</strong>{{ tr('（KA 预付）可用余额仅剩') }} <strong>{{ tr('{0} 天', t.runwayDays) }}</strong>{{ tr('（日均') }} <span :title="formatExactDecimal(t.dailyBurn, activeCurrency)">{{ formatSummaryMoney(t.dailyBurn, activeCurrency, signed) }}</span>{{ tr('）') }}
                </div>
                <button class="btn btn-sm" type="button" @click="emit('navigate', 'accounts', context({ teamId: t.id }))">{{ tr('去充值') }}</button>
              </div>
              <div v-for="m in invertedModels" :key="m.publicModel" class="risk-item risk-danger">
                <AlertTriangle :size="14" style="flex-shrink: 0; margin-top: 2px" />
                <div style="flex: 1">
                  <strong class="mono">{{ m.publicModel }}</strong> {{ tr('毛利率') }} <strong>{{ m.marginPct }}%</strong>{{ tr('：{0}', m.alert) }}
                </div>
                <button class="btn btn-sm" type="button" @click="emit('navigate', 'pricing', context({ model: m.publicModel }))">{{ tr('调价') }}</button>
              </div>
            </div>
          </div>
        </section>
      </div>

      <!-- Row 3: Team / KA Customer Spend, Margin & Balance Runway Leaderboard -->
      <section class="card" style="margin-bottom: 16px">
        <div class="card-header">
          <h2><Building2 :size="15" style="color: var(--accent)" /> {{ tr('团队 / 客户花费、毛利与大客户识别排行') }}</h2>
          <div style="position: relative; width: 220px">
            <Search :size="14" style="position: absolute; left: 10px; top: 9px; color: var(--text-muted); pointer-events: none" />
            <input v-model="teamQuery" class="input" style="padding-left: 30px" :placeholder="tr('搜索团队 / 负责人 / 合同…')" />
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>{{ tr('团队 / 客户分级') }}</th>
                <th>{{ tr('结算与定价策略') }}</th>
                <th>{{ tr('期间营收 (占比)') }}</th>
                <th style="text-align: right">{{ tr('采购成本') }}</th>
                <th style="text-align: right">{{ tr('毛利 / 毛利率') }}</th>
                <th>{{ tr('当前余额跑道 / 授信水位') }}</th>
                <th style="text-align: right">{{ tr('下钻') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="t in pagedTeams" :key="versionKey(t)">
                <td>
                  <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                    <span :title="t.id" style="font-weight: 600">{{ t.name || t.id }}</span>
                    <span v-if="t.active === false" class="badge badge-warn">{{ tr('已停用') }}</span>
                    <span v-if="t.tier" class="badge" :class="tierBadge(t.tier).cls">{{ tierBadge(t.tier).label }}</span>
                  </div>
                  <div v-if="orgDetail(t)" class="key-detail">{{ orgDetail(t) }}</div>
                  <div v-if="t.owner || t.activeKeys != null" style="font-size: 11.5px; color: var(--text-muted)">{{ tr('当前负责人 {0} · {1} 把活跃 Key', t.owner || '—', t.activeKeys ?? '—') }}</div>
                </td>
                <td style="white-space: nowrap">
                  <span v-if="t.billingMode" class="badge" :class="t.billingMode === 'PREPAID' ? 'badge-brand' : 'badge-info'">{{ t.billingMode === 'PREPAID' ? tr('预付') : tr('授信后付') }}</span>
                  <span v-else>{{ tr('未记录') }}</span>
                  <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 3px; white-space: nowrap">{{ t.pricingTag }}</div>
                </td>
                <td style="min-width: 170px">
                  <div class="bar-cell num">
                    <span style="font-weight: 650; min-width: 82px" :title="formatExactDecimal(t.revenue, activeCurrency)">{{ formatSummaryMoney(t.revenue, activeCurrency, signed) }}</span>
                    <div class="bar-track"><div class="bar-fill" :style="{ width: ((t.revenue / maxTeamRev) * 100).toFixed(1) + '%' }" /></div>
                  </div>
                </td>
                <td class="num" style="text-align: right; color: var(--text-secondary)" :title="formatExactDecimal(t.cost, activeCurrency)">{{ formatSummaryMoney(t.cost, activeCurrency, signed) }}</td>
                <td class="num" style="text-align: right">
                  <div style="font-weight: 600" :title="formatExactDecimal(t.profit, activeCurrency)">{{ formatSummaryMoney(t.profit, activeCurrency, signed) }}</div>
                  <span class="badge" :class="t.marginPct < 0 ? 'badge-danger' : t.marginPct < 15 ? 'badge-warn' : 'badge-ok'">
                    {{ t.marginPct == null ? '—' : t.marginPct.toFixed(1) + '%' }}
                  </span>
                </td>
                <td>
                  <template v-if="!t.billingMode || t.active === false || (t.billingMode === 'PREPAID' ? t.walletAvailable == null : t.creditLimit == null)">—</template>
                  <template v-else-if="t.billingMode === 'PREPAID'">
                    <div class="num" style="font-size: 12.5px; white-space: nowrap">
                      {{ tr('可用') }} <span :title="isUnknownSentinel(t.walletAvailable) ? '—' : formatExactDecimal(t.walletAvailable, activeCurrency)">{{ formatSummaryMoney(t.walletAvailable, activeCurrency) }}</span> ·
                      <strong style="white-space: nowrap" :style="{ color: t.runwayDays != null && t.runwayDays >= 0 && t.runwayDays < 5 ? 'var(--danger)' : 'var(--ok)' }">
                        {{ t.runwayDays != null && t.runwayDays >= 0 ? tr('约 {0} 天', t.runwayDays) : tr('未知') }}
                      </strong>
                    </div>
                    <div style="font-size: 11px; color: var(--text-muted); white-space: nowrap">{{ tr('日均消耗') }} <span :title="formatExactDecimal(t.dailyBurn, activeCurrency)">{{ formatSummaryMoney(t.dailyBurn, activeCurrency, signed) }}</span></div>
                  </template>
                  <template v-else>
                    <div class="num" style="font-size: 12.5px">
                      {{ tr('已用') }} <span :title="isUnknownSentinel(t.creditUsed) ? '—' : formatExactDecimal(t.creditUsed, activeCurrency)">{{ formatSummaryMoney(t.creditUsed, activeCurrency) }}</span> /
                      <template v-if="isUnknownSentinel(t.creditLimit)">{{ tr('无限制') }}</template>
                      <span v-else :title="formatExactDecimal(t.creditLimit, activeCurrency)">{{ formatSummaryMoney(t.creditLimit, activeCurrency) }}</span>
                    </div>
                    <div style="font-size: 11px; color: var(--text-muted)">{{ t.statusNote }}</div>
                  </template>
                </td>
                <td style="text-align: right">
                  <button
                    class="btn btn-sm"
                    type="button"
                    @click="emit('drilldown-analytics', context({ teamId: t.id }))"
                  >
                    <span>{{ tr('查流量') }}</span>
                    <ArrowRight :size="13" />
                  </button>
                </td>
              </tr>
              <tr v-if="!pagedTeams.length">
                <td colspan="7" class="empty-state">{{ tr('选定周期内暂无已出账团队消费记录。') }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="teamPage" v-model:pageSize="teamPageSize" :total="filteredTeams.length" />
      </section>

      <section class="card">
        <div class="card-header">
          <div style="display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
            <h2>{{ tr('成本与毛利细化拆解') }}</h2>
            <div class="tabs breakdown-tabs">
              <button type="button" class="tab-btn" :class="{ active: subTab === 'key' }" @click="subTab = 'key'">
                <KeyRound :size="13" /> {{ tr('按 API Key 分摊') }}
              </button>
              <button type="button" class="tab-btn" :class="{ active: subTab === 'user' }" @click="subTab = 'user'">
                <Users :size="13" /> {{ tr('按用户 / 成员花费') }}
              </button>
              <button type="button" class="tab-btn" :class="{ active: subTab === 'model' }" @click="subTab = 'model'">
                <Cpu :size="13" /> {{ tr('按公开模型毛利') }}
              </button>
              <button type="button" class="tab-btn" :class="{ active: subTab === 'provider' }" @click="subTab = 'provider'">
                <Server :size="13" /> {{ tr('按上游供应商采购') }}
              </button>
            </div>
          </div>
          <button v-if="subTab === 'key'" type="button" class="btn btn-sm" :disabled="exporting || loading || pendingFilter || !activeSubRows.length" @click="exportKeys">
            <Download :size="14" /> {{ exporting ? tr('导出中…') : tr('导出全部匹配 Key 的 CSV') }}
          </button>
        </div>

        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr v-if="subTab === 'key'">
                <th>{{ tr('API Key / 脱敏前缀') }}</th>
                <th>{{ tr('团队 / 持有人') }}</th>
                <th>{{ tr('当前状态') }}</th>
                <th style="text-align: right">{{ tr('调用量') }}</th>
                <th style="text-align: right">{{ tr('对客应收 ({0})', activeCurrency) }}</th>
                <th style="text-align: right">{{ tr('采购成本 ({0})', activeCurrency) }}</th>
                <th style="text-align: right">{{ tr('毛利') }}</th>
                <th style="text-align: right">{{ tr('下钻') }}</th>
              </tr>
              <tr v-else-if="subTab === 'user'">
                <th>{{ tr('用户账号') }}</th>
                <th>{{ tr('所属团队 / 分级') }}</th>
                <th style="text-align: right">{{ tr('名下 Key') }}</th>
                <th style="text-align: right">{{ tr('调用量 / Tokens') }}</th>
                <th>{{ tr('主力模型') }}</th>
                <th style="text-align: right">{{ tr('期间花费 (对客)') }}</th>
                <th style="text-align: right">{{ tr('毛利率') }}</th>
                <th style="text-align: right">{{ tr('下钻') }}</th>
              </tr>
              <tr v-else-if="subTab === 'model'">
                <th>{{ tr('公开模型') }}</th>
                <th>{{ tr('定价模式') }}</th>
                <th style="text-align: right">{{ tr('调用量') }}</th>
                <th style="text-align: right">{{ tr('对客营收') }}</th>
                <th style="text-align: right">{{ tr('采购成本') }}</th>
                <th style="text-align: right">{{ tr('净毛利 / 毛利率') }}</th>
                <th>{{ tr('风险提示') }}</th>
                <th style="text-align: right">{{ tr('下钻') }}</th>
              </tr>
              <tr v-else>
                <th>{{ tr('上游供应商 (Provider)') }}</th>
                <th>{{ tr('类型 / 渠道 Endpoints') }}</th>
                <th style="text-align: right">{{ tr('执行调用量') }}</th>
                <th style="text-align: right">{{ tr('期间采购支出') }}</th>
                <th style="text-align: right">{{ tr('采购占比') }}</th>
                <th style="text-align: right">{{ tr('均价 / 千次调用') }}</th>
                <th>{{ tr('采购备注') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(r, idx) in pagedSubRows" :key="subTab === 'key' ? versionKey(r) : idx">
                <template v-if="subTab === 'key'">
                  <td>
                    <strong>{{ r.playground ? tr('在线体验') : r.keyName }}</strong>
                    <div v-if="r.keyPrefix && !r.playground" class="mono key-detail" :title="r.keyId">{{ r.keyPrefix }}</div>
                    <div v-else-if="r.keyId" class="mono key-detail">ID {{ r.keyId }}</div>
                  </td>
                  <td>{{ r.teamName || r.teamId }} <span v-if="r.active === false" class="badge badge-warn">{{ tr('已停用') }}</span>
                    <div v-if="orgDetail(r)" class="key-detail">{{ orgDetail(r) }}</div>
                    <div class="key-detail">{{ r.user || tr('未关联成员') }}</div>
                  </td>
                  <td>
                    <span v-if="!r.keyId" class="badge">{{ tr('未归属') }}</span>
                    <span v-else-if="r.deleted" class="badge badge-warn">{{ tr('已撤销') }}</span>
                    <span v-else-if="r.expired" class="badge">{{ tr('已到期') }}</span>
                    <span v-else-if="r.deleted == null" class="badge">{{ tr('档案缺失') }}</span>
                    <span v-else class="badge badge-ok">{{ tr('有效') }}</span>
                  </td>
                  <td class="num" style="text-align: right">{{ fmtInt(r.requests) }}</td>
                  <td class="num" style="text-align: right" :title="formatExactDecimal(r.revenue, activeCurrency)">{{ formatSummaryMoney(r.revenue, activeCurrency, signed) }}</td>
                  <td class="num" style="text-align: right" :title="formatExactDecimal(r.cost, activeCurrency)">{{ formatSummaryMoney(r.cost, activeCurrency, signed) }}</td>
                  <td class="num" style="text-align: right">
                    <span v-if="r.pending" class="badge badge-warn">{{ tr('{0} 项待核', fmtInt(r.pending)) }}</span>
                    <span v-else :style="{ color: compareDecimalStrings(r.profit, '0') < 0 ? 'var(--danger)' : 'var(--text)' }" :title="formatExactDecimal(r.profit, activeCurrency)">{{ formatSummaryMoney(r.profit, activeCurrency, signed) }}</span>
                  </td>
                  <td style="text-align: right">
                    <button v-if="r.keyId" class="btn btn-sm" type="button" @click="emit('drilldown-analytics', context({ teamId: r.teamId, keyId: r.keyId }))">
                      {{ tr('查流量') }} <ArrowRight :size="13" />
                    </button>
                  </td>
                </template>
                <template v-else-if="subTab === 'user'">
                  <td class="mono" style="font-weight: 650">{{ r.user }}</td>
                  <td>
                    <span>{{ r.teamName || r.teamId }}</span>
                    <span v-if="r.active === false" class="badge badge-warn">{{ tr('已停用') }}</span>
                    <span v-if="r.tier" class="badge" :class="tierBadge(r.tier).cls" style="margin-left: 6px">{{ tierBadge(r.tier).label }}</span>
                    <div v-if="orgDetail(r)" class="key-detail">{{ orgDetail(r) }}</div>
                  </td>
                  <td class="num" style="text-align: right">{{ tr('{0} 把', r.keyCount) }}</td>
                  <td class="num" style="text-align: right">{{ fmtInt(r.requests) }} <span style="color: var(--text-muted)">/ {{ fmtTokens(r.tokens) }}</span></td>
                  <td class="mono" style="font-size: 12px">{{ r.topModel }}</td>
                  <td class="num" style="text-align: right; font-weight: 650" :title="formatExactDecimal(r.revenue, activeCurrency)">{{ formatSummaryMoney(r.revenue, activeCurrency, signed) }}</td>
                  <td class="num" style="text-align: right">
                    <span class="badge" :class="r.marginPct < 15 ? 'badge-warn' : 'badge-ok'">{{ r.marginPct == null ? '—' : r.marginPct.toFixed(1) + '%' }}</span>
                  </td>
                  <td style="text-align: right">
                    <button class="btn btn-sm" type="button" @click="emit('drilldown-analytics', context({ teamId: r.teamId, userId: r.userId || r.user }))">
                      <span>{{ tr('查流量') }}</span>
                      <ArrowRight :size="13" />
                    </button>
                  </td>
                </template>

                <template v-else-if="subTab === 'model'">
                  <td class="mono" style="font-weight: 600; white-space: nowrap">{{ r.publicModel }}</td>
                  <td><span class="badge mono">{{ r.pricingMode }}</span></td>
                  <td class="num" style="text-align: right">{{ fmtInt(r.requests) }}</td>
                  <td class="num" style="text-align: right; font-weight: 600" :title="formatExactDecimal(r.revenue, activeCurrency)">{{ formatChargeMoney(r.revenue, activeCurrency, signed) }}</td>
                  <td class="num" style="text-align: right; color: var(--text-secondary)" :title="formatExactDecimal(r.cost, activeCurrency)">{{ formatChargeMoney(r.cost, activeCurrency, signed) }}</td>
                  <td class="num" style="text-align: right">
                    <span style="font-weight: 600" :style="{ color: compareDecimalStrings(r.profit, '0') < 0 ? 'var(--danger)' : 'var(--text)' }" :title="formatExactDecimal(r.profit, activeCurrency)">{{ formatChargeMoney(r.profit, activeCurrency, signed) }}</span>
                    <span class="badge" :class="r.marginPct < 0 ? 'badge-danger' : r.marginPct < 15 ? 'badge-warn' : 'badge-ok'" style="margin-left: 6px">
                      {{ r.marginPct == null ? '—' : r.marginPct.toFixed(1) + '%' }}
                    </span>
                  </td>
                  <td>
                    <span v-if="r.alert" style="font-size: 12px; color: var(--danger); font-weight: 550">{{ r.alert }}</span>
                    <span v-else style="font-size: 12px; color: var(--text-muted)">{{ tr('健康') }}</span>
                  </td>
                  <td style="text-align: right">
                    <button class="btn btn-sm" type="button" @click="emit('drilldown-analytics', context({ model: r.publicModel }))">
                      <span>{{ tr('查流量') }}</span>
                      <ArrowRight :size="13" />
                    </button>
                  </td>
                </template>

                <template v-else>
                  <td class="mono" style="font-weight: 600">{{ r.providerId }}</td>
                  <td>
                    <span class="badge">{{ r.kind }}</span>
                    <div class="mono" style="font-size: 11.5px; color: var(--text-muted); margin-top: 3px">{{ r.endpoints }}</div>
                  </td>
                  <td class="num" style="text-align: right">{{ fmtInt(r.requests) }}</td>
                  <td class="num" style="text-align: right; font-weight: 650" :title="formatExactDecimal(r.cost, activeCurrency)">{{ formatSummaryMoney(r.cost, activeCurrency, signed) }}</td>
                  <td class="num" style="text-align: right">{{ r.sharePct }}%</td>
                  <td class="num" style="text-align: right" :title="formatExactDecimal(r.avgCostPer1k, activeCurrency)">{{ formatChargeMoney(r.avgCostPer1k, activeCurrency, signed) }}</td>
                  <td style="font-size: 12px; color: var(--text-secondary)">{{ r.note }}</td>
                </template>
              </tr>
              <tr v-if="!pagedSubRows.length">
                <td :colspan="subTab === 'provider' ? 7 : 8" class="empty-state">{{ tr('选定周期内暂无拆解明细。') }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="subPage" v-model:pageSize="subPageSize" :total="activeSubRows.length" />
      </section>
    </template>
  </div>
</template>

<style scoped>
.trend-exact { display: block; max-width: 110px; text-align: right; white-space: normal; overflow-wrap: anywhere; }
.cost-filters { display: flex; flex-wrap: wrap; align-items: end; gap: 12px; padding: 16px; margin-bottom: 16px; }
.cost-filters .field { flex: 1 1 220px; min-width: 0; margin: 0; font-size: 12px; color: var(--text-secondary); }
.filter-actions { display: flex; gap: 8px; }
.filter-note { margin: 0; flex-basis: 100%; font-size: 12px; line-height: 1.6; color: var(--text-secondary); }
.filter-note strong { color: var(--accent); }
.breakdown-tabs { margin: 0; max-width: 100%; flex-wrap: wrap; }
.key-detail { margin-top: 4px; font-size: 12px; color: var(--text-secondary); overflow-wrap: anywhere; }
.finops-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.45fr) minmax(320px, 1fr);
  gap: 16px;
  margin-bottom: 16px;
}
@media (max-width: 1100px) {
  .finops-grid { grid-template-columns: 1fr; }
}
.mini-legend { display: flex; gap: 14px; font-size: 12px; color: var(--text-secondary); margin-bottom: 6px; flex-wrap: wrap; }
.lg-item { display: inline-flex; align-items: center; gap: 5px; }
.lg-dot { width: 8px; height: 8px; border-radius: 999px; flex-shrink: 0; }
.hover-readout { font-size: 11.5px; color: var(--text); background: var(--surface-subtle); padding: 2px 8px; border-radius: 6px; }
.line-svg { width: 100%; height: auto; display: block; }

.donut-layout { display: flex; align-items: center; gap: 18px; flex-wrap: wrap; }
.donut-box { position: relative; width: 120px; height: 120px; flex-shrink: 0; }
.donut-svg { width: 120px; height: 120px; display: block; }
.donut-center { position: absolute; inset: 0; display: flex; flex-direction: column; align-items: center; justify-content: center; text-align: center; pointer-events: none; }
.donut-center strong { font-size: 15px; font-weight: 700; color: var(--text); }
.donut-center span { font-size: 10.5px; color: var(--text-muted); }
.donut-legend { flex: 1; min-width: 190px; display: flex; flex-direction: column; gap: 8px; }
.dl-row { display: flex; justify-content: space-between; align-items: center; gap: 10px; font-size: 12.5px; }
.dl-name { display: inline-flex; align-items: center; gap: 7px; }
.dl-val { display: inline-flex; align-items: center; gap: 8px; flex-shrink: 0; }
.dl-val .muted { color: var(--text-muted); min-width: 38px; text-align: right; font-size: 11.5px; }

.risk-list { display: flex; flex-direction: column; gap: 8px; padding-top: 8px; border-top: 1px solid var(--border-subtle); }
.risk-item {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 11px;
  border-radius: 9px;
  font-size: 12px;
  line-height: 1.45;
}
.risk-warn { background: rgba(255, 149, 0, 0.09); color: #8c4a00; }
.risk-danger { background: rgba(255, 59, 48, 0.08); color: #b42318; }

.bar-cell { display: flex; align-items: center; gap: 10px; }
.bar-track { flex: 1; height: 6px; border-radius: 999px; background: rgba(118, 118, 128, 0.14); overflow: hidden; }
.bar-fill { height: 100%; border-radius: 999px; background: var(--accent); }
</style>
