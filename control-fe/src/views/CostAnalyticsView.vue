<script setup>
import TeamName from '../components/TeamName.vue'
import { locale, tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, onMounted, reactive, ref, watch } from 'vue'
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
import DonutChart from '../../../common-fe/src/components/DonutChart.vue'
import MultiSeriesChart from '../../../common-fe/src/components/MultiSeriesChart.vue'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import HistoryFilter from '../components/catalog/HistoryFilter.vue'
import EntityFilterGroup from '../components/reports/EntityFilterGroup.vue'
import { matchingPage } from '../components/reports/reportChoices.js'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import { DEMO_MODE_ENABLED, adminSession, controlApi, hasPerm } from '../api/client.js'
import {
  compareDecimalStrings, currencySymbol, formatChargeMoney, formatCount,
  formatExactDecimal, formatSummaryMoney, formatTokensCompact, isUnknownSentinel, resolveTimeRange, triggerBlobDownload,
} from '../utils/format.js'
import { contextRange } from '../utils/routeContext.js'
import { currencyFilterOptions, ElAlert, ElButton, ElInput, ElOption, ElSegmented, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'
import { useWorkspace } from '../utils/workspace.js'

const emit = defineEmits(['toast', 'navigate', 'drilldown-analytics'])
const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const packages = useWorkspace()
const costOnly = computed(() => !packages.value.contracts && ['internal', 'solo'].includes(adminSession.sitePreset))

const timeRange = ref(contextRange(props.initialFilter, '7d', adminSession.timeZone))
const costPresets = ['24h', '7d', '30d', 'month', 'today', 'yesterday']
const resolvedRange = computed(() => resolveTimeRange(timeRange.value, { timeZone: adminSession.timeZone }))
const tierFilter = ref('') // '' | 'KA' | 'GROWTH' | 'LONGTAIL'
const billingFilter = ref('') // '' | 'PREPAID' | 'POSTPAID'
const currencyFilter = ref('') // '' | 'CNY' | 'USD'
const currencyOptions = computed(() => currencyFilterOptions(tr('默认币种')))
const billingOptions = computed(() => [
  { value: '', label: tr('全部') },
  { value: 'PREPAID', label: tr('预付') },
  { value: 'POSTPAID', label: tr('后付') },
])
const orgTeamIdFilter = ref('') // '' | <team UUID>
const loading = ref(false)
const supported = ref(true)
const cost = ref(null)
const teamId = ref(props.initialFilter.teamId || '')
const publicModel = ref(props.initialFilter.model || '')
const allocationFilter = reactive({ teamId, publicModel })
const allocationOverrides = computed(() => ({
  team: { inputId: 'cost-team' },
  model: { inputId: 'cost-model' },
}))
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
    if (!names.has(row.id)) names.set(row.id, teamLabel(row))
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
  if (row.diagnosticTeam) return ''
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

function purchaseLabel(row, format = formatSummaryMoney) {
  if (row.defaultZeroAttempts > 0) return tr('成本待补')
  if (row.requests === 0) return '—'
  return format(row.purchaseCost ?? row.cost, activeCurrency.value, signed)
}

function teamLabel(row) {
  if (row.diagnosticTeam) return tr('站点试用与诊断')
  return row.name || row.teamName || row.teamId || row.id
}

const trendLabels = computed(() => trend.value.map(p => p.day))
const trendSeries = computed(() => [
  { key: 'revenue', label: tr('对客营收 ({0})', activeSymbol.value.trim()), color: '#0071e3', values: trend.value.map(p => p.revenue) },
  { key: 'cost', label: tr('采购成本 ({0})', activeSymbol.value.trim()), color: '#ff9500', values: trend.value.map(p => p.cost) },
  { key: 'profit', label: tr('净毛利 ({0})', activeSymbol.value.trim()), color: '#34c759', values: trend.value.map(p => p.profit) },
].filter(item => !costOnly.value || item.key === 'cost'))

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
  return list.filter(t => [teamLabel(t), orgDetail(t), t.owner, packages.value.contracts && t.pricingTag]
    .some(label => label && label.toLowerCase().includes(q)))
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
  t.orgAttribution !== 'missing' && t.runwayDays != null && t.runwayDays >= 0 && t.runwayDays < 5))
const invertedModels = computed(() => (cost.value?.byModelCost || []).filter(m => m.marginPct < 0))

function availableDays(value) {
  const days = Number(value)
  if (value == null || value === '' || !Number.isFinite(days) || days < 0) return tr('未知')
  if (days > 999) return tr('超过 999 天')
  return tr('约 {0} 天', days < 10 ? days.toFixed(1) : Math.round(days))
}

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
  if (tier === 'KA') return { label: tr('KA 大客户'), type: 'primary' }
  if (tier === 'GROWTH') return { label: tr('成长型'), type: 'success' }
  return { label: tr('长尾自助'), type: 'info' }
}

async function loadOrgOptions(filters = {}) {
  if (hasPerm('accounts')) {
    const result = await controlApi.getAccountPage('teams', filters.page, filters.size, filters.q)
    if (result.total) return {
      total: result.total,
      items: result.items.map(({ id, name, costCenter, diagnostic }) => diagnostic
        ? { id, name: tr('系统诊断团队'), diagnostic } : { id, name: costCenter ? name + ' · ' + costCenter : name }),
    }
  } else if (hasPerm('audit')) {
    const result = await controlApi.searchAccountChoices('teams', filters)
    if (result.total || !reportTeams.value.length) return result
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
watch(() => packages.value.contracts, enabled => {
  if (!enabled) tierFilter.value = ''
})
watch(costOnly, basic => {
  if (basic) billingFilter.value = ''
})
watch(locale, () => load(true))
watch(() => [tierFilter.value, billingFilter.value, currencyFilter.value, orgTeamIdFilter.value], load)
watch(timeRange, load, { deep: true })
watch(teamQuery, () => { teamPage.value = 1 })
watch(subTab, () => { subPage.value = 1 })
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ adminSession.sitePreset === 'internal' ? tr('部门成本分摊与用量分析') : packages.contracts ? tr('成本与大客户分析') : tr('用量与成本') }}</h1>
        <p v-if="adminSession.sitePreset === 'internal'">{{ tr('按组织树、部门成本中心与模型维度统计内部消耗，定位高耗部门与异常成本波动。') }}</p>
        <p v-else-if="packages.contracts">{{ tr('识别大客户、核算营收与采购毛利，及时预警预付余额不足与模型售价低于采购成本。') }}</p>
        <p v-else>{{ tr('按模型和供应商核对调用量与采购成本。') }}</p>
      </div>
      <div style="display: flex; gap: 8px; align-items: center; flex-shrink: 0">
        <TimeRangePicker
          v-model="timeRange"
          align="left"
          :presets="costPresets"
          :time-zone="adminSession.timeZone"
          :max-days="93"
          :absolute-supported="true"
        />
        <ElButton class="btn" @click="load" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>
    </div>

    <form class="cost-filters card form-grid-3" @submit.prevent="load">
      <div class="field">
        <label for="cost-org-team">{{ tr('组织部门') }}</label>
        <HistoryFilter kind="team" input-id="cost-org-team" v-model="orgTeamIdFilter" lazy :label="tr('组织部门')"
          :placeholder="tr('全部组织 / 部门')" :load-page="loadOrgOptions" />
        <span class="field-focus-tip">{{ tr('按组织子树汇总') }}</span>
      </div>
      <EntityFilterGroup
        inline
        :model="allocationFilter"
        :hide="['user', 'key', 'endpoint', 'business']"
        :overrides="allocationOverrides"
        :loaders="{ team: loadOrgOptions }"
        @submit="load"
      />
      <div class="field">
        <label for="cost-tag">{{ tr('业务标签') }}</label>
        <ElInput id="cost-tag" v-model="tag" class="mono" maxlength="20" :placeholder="tr('如 userapi-dev')" />
        <span class="field-focus-tip">{{ tr('可填业务标签或 Key 前缀，如 sk-userapi-dev-') }}</span>
      </div>
      <div v-if="!costOnly" class="field">
        <label>{{ tr('结算方式') }}</label>
        <ElSegmented v-model="billingFilter" size="small" :options="billingOptions" :aria-label="tr('结算方式')" />
      </div>
      <div v-if="packages.contracts" class="field">
        <label for="cost-tier">{{ tr('客户分级') }}</label>
        <ElSelect
          id="cost-tier"
          v-model="tierFilter"
          class="cost-tier-select"
          :empty-values="[null, undefined]"
          :placeholder="tr('全部客户分级')"
          :aria-label="tr('客户分级')"
          popper-class="zw-select-popper"
        >
          <ElOption value="" :label="tr('全部客户分级')" />
          <ElOption value="KA" :label="tr('仅看 KA 大客户')" />
          <ElOption value="GROWTH" :label="tr('成长型客户')" />
          <ElOption value="LONGTAIL" :label="tr('长尾 / 自助')" />
        </ElSelect>
      </div>
      <div class="field">
        <label>{{ tr('币种') }}</label>
        <ElSegmented v-model="currencyFilter" size="small" :options="currencyOptions" :aria-label="tr('币种')" />
      </div>
      <div class="filter-actions">
        <ElButton class="btn btn-primary" native-type="submit" :disabled="loading">{{ loading ? tr('查询中…') : tr('筛选报表') }}</ElButton>
        <ElButton class="btn" @click="clearAllocation">{{ tr('清除') }}</ElButton>
      </div>
      <p class="filter-note form-wide" role="status">
        <strong v-if="pendingFilter">{{ tr('条件已更改，点击「筛选报表」更新下方数据。') }}</strong>
        <strong v-if="historical">{{ tr('按受理时组织归属') }}</strong>
        <template v-if="historical"> {{ tr('· 团队调整前后的费用分行展示，迟到的账单仍归原部门。') }}</template>
        <template v-else-if="cost">{{ tr('此报表未提供历史组织快照。') }}</template>
        {{ tr('个人按 Key 持有人统计。模型和业务标签精确匹配，多个条件取交集。') }}
      </p>
    </form>

    <ElAlert v-if="!supported" type="warning" :closable="false" show-icon style="margin-bottom: 16px">
      {{ tr('当前实时后端尚未开放成本与毛利分析接口') }} <code class="mono">GET /admin/analytics/cost</code>{{ tr('（已登记在') }} <code class="mono">docs/frontend-api-gaps.md</code>{{ tr('）') }}<template v-if="DEMO_MODE_ENABLED">{{ demoHints.cost }}</template>{{ tr('。') }}
    </ElAlert>

    <ElAlert v-if="missingOrg" type="warning" :closable="false" show-icon style="margin-bottom: 16px">{{ tr('部分请求早于首份组织快照，仅保留原团队 ID，不按现有部门重新分摊。') }}</ElAlert>
    <ElAlert v-if="orgTeamIdFilter || cost?.orgTeamId" type="info" :closable="false" show-icon style="margin-bottom: 16px">
      <div class="alert-row">
        <div>
          <template v-if="costOnly">{{ tr('已包含选定部门及其下属部门的用量和成本。') }}</template>
          <template v-else>
            {{ tr('统计部门') }} <code class="mono">{{ orgTeamIdFilter || cost?.orgTeamId }}</code>
            {{ tr('及{0}下属团队的成本与毛利。', historical ? tr('请求受理时') : tr('当前')) }}
          </template>
        </div>
        <ElButton v-if="orgTeamIdFilter" class="btn btn-sm" @click="orgTeamIdFilter = ''">{{ tr('清除部门筛选') }}</ElButton>
      </div>
    </ElAlert>

    <template v-if="cost">
      <div class="kpi-grid" :class="{ 'basic-costs': !packages.contracts }">
        <div v-if="costOnly" class="kpi-card">
          <div class="kpi-label"><span>{{ tr('当前范围调用量') }}</span><Cpu :size="15" /></div>
          <div class="kpi-value num">{{ fmtInt(summary.requests) }}</div>
        </div>
        <div v-else class="kpi-card">
          <div class="kpi-label"><span>{{ tr('期间总营收（对客应收）') }}</span><CircleDollarSign :size="15" style="color: var(--accent)" /></div>
          <div class="kpi-value num">
            <ElTooltip :content="formatExactDecimal(summary.revenue, activeCurrency)">
              <span>{{ formatSummaryMoney(summary.revenue, activeCurrency, signed) }}</span>
            </ElTooltip>
          </div>
          <div class="kpi-sub num" style="color: var(--ok)">{{ tr('较上周期 {0}', summary.revenueDeltaPct != null ? `${Number(summary.revenueDeltaPct) >= 0 ? '+' : ''}${summary.revenueDeltaPct}%` : '—') }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label"><span>{{ tr('上游采购成本（应付）') }}</span><Wallet :size="15" style="color: var(--warn)" /></div>
          <div class="kpi-value num">
            <ElTooltip :content="summary.requests !== 0 && summary.purchaseCost != null ? formatExactDecimal(summary.purchaseCost, activeCurrency) : ''" :disabled="summary.requests === 0 || summary.purchaseCost == null">
              <span>{{ purchaseLabel(summary) }}</span>
            </ElTooltip>
          </div>
          <div v-if="summary.defaultZeroAttempts > 0" class="kpi-sub">{{ tr('{0} 次上游调用缺少采购价', fmtInt(summary.defaultZeroAttempts)) }}</div>
          <div v-else-if="summary.cacheSavings != null" class="kpi-sub num">
            {{ tr('Prompt 缓存命中预计节省') }}
            <ElTooltip :content="formatExactDecimal(summary.cacheSavings, activeCurrency)">
              <span>{{ formatSummaryMoney(summary.cacheSavings, activeCurrency, signed) }}</span>
            </ElTooltip>
          </div>
        </div>
        <div v-if="!costOnly" class="kpi-card">
          <div class="kpi-label"><span>{{ tr('综合毛利 / 毛利率') }}</span><TrendingUp :size="15" style="color: var(--ok)" /></div>
          <div class="kpi-value num" :style="{ color: compareDecimalStrings(summary.grossProfit, '0') < 0 ? 'var(--danger)' : 'var(--ok)' }">
            <ElTooltip :content="formatExactDecimal(summary.grossProfit, activeCurrency)">
              <span>{{ formatSummaryMoney(summary.grossProfit, activeCurrency, signed) }}</span>
            </ElTooltip>
          </div>
          <div class="kpi-sub num">
            {{ tr('毛利率') }} <strong>{{ summary.grossMarginPct != null ? `${summary.grossMarginPct}%` : '—' }}</strong>
            <span v-if="summary.invertedModelCount" style="color: var(--danger)"> {{ tr('· {0} 个模型倒挂', summary.invertedModelCount) }}</span>
          </div>
        </div>
        <div v-if="packages.contracts" class="kpi-card">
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

      <div class="finops-grid" :class="{ 'basic-costs': !packages.contracts }">
        <section class="card">
          <div class="card-header">
            <h2><TrendingUp :size="15" style="color: var(--accent)" /> {{ costOnly ? tr('采购成本趋势 ({0})', activeCurrency) : tr('营收、采购成本与净毛利趋势 ({0})', activeCurrency) }}</h2>
            <span v-if="!costOnly" style="font-size: 12px; color: var(--text-muted)">{{ tr('点击图例可独显单条趋势曲线，支持负毛利展示') }}</span>
          </div>
          <div class="card-body">
            <MultiSeriesChart :labels="trendLabels" :series="trendSeries" :unit-prefix="activeSymbol" :allow-negative="true" legend-mode="top" :height="210">
              <template #hover-value="{ value }">
                <span class="trend-exact">{{ value == null ? tr('未知') : formatExactDecimal(value, activeCurrency) }}</span>
              </template>
            </MultiSeriesChart>
          </div>
        </section>

        <section v-if="packages.contracts" class="card">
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
                  <strong><TeamName :name="t.name" :diagnostic="t.diagnosticTeam" /></strong>{{ tr('（KA 预付）可用余额仅剩') }} <strong>{{ availableDays(t.runwayDays) }}</strong>{{ tr('（日均') }}
                  <ElTooltip :content="formatExactDecimal(t.dailyBurn, activeCurrency)">
                    <span>{{ formatSummaryMoney(t.dailyBurn, activeCurrency, signed) }}</span>
                  </ElTooltip>{{ tr('）') }}
                </div>
                <ElButton class="btn btn-sm" @click="emit('navigate', 'accounts', context({ teamId: t.id }))">{{ tr('去充值') }}</ElButton>
              </div>
              <div v-for="m in invertedModels" :key="m.publicModel" class="risk-item risk-danger">
                <AlertTriangle :size="14" style="flex-shrink: 0; margin-top: 2px" />
                <div style="flex: 1">
                  <strong class="mono">{{ m.publicModel }}</strong> {{ tr('毛利率') }} <strong>{{ m.marginPct }}%</strong>{{ tr('：{0}', m.alert) }}
                </div>
                <ElButton class="btn btn-sm" @click="emit('navigate', 'pricing', context({ model: m.publicModel }))">{{ tr('调价') }}</ElButton>
              </div>
            </div>
          </div>
        </section>
      </div>

      <section class="card" style="margin-bottom: 16px">
        <div class="card-header">
          <h2><Building2 :size="15" style="color: var(--accent)" /> {{ packages.contracts ? tr('团队 / 客户花费、毛利与大客户识别排行') : tr('部门与团队') }}</h2>
        </div>
        <div class="filter-bar table-filters">
          <ElInput
            v-model="teamQuery"
            :placeholder="packages.contracts ? tr('搜索团队 / 负责人 / 合同…') : tr('搜索团队或负责人…')"
          >
            <template #prefix><Search :size="14" /></template>
          </ElInput>
        </div>
        <div class="table-wrap filtered-table">
          <ElTable class="zw-table" table-layout="auto" :data="pagedTeams" :row-key="versionKey" :empty-text="tr('选定周期内暂无已出账团队消费记录。')">
            <ElTableColumn :label="packages.contracts ? tr('团队 / 客户分级') : tr('团队')">
              <template #default="{ row: t }">
                <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                  <strong>{{ teamLabel(t) }}</strong>
                  <ElTag v-if="t.active === false" type="warning" effect="light" size="small">{{ tr('已停用') }}</ElTag>
                  <ElTag v-if="packages.contracts && !t.diagnosticTeam && t.tier" :type="tierBadge(t.tier).type" effect="light" size="small">{{ tierBadge(t.tier).label }}</ElTag>
                </div>
                <div v-if="orgDetail(t)" class="key-detail">{{ orgDetail(t) }}</div>
                <div v-if="!t.diagnosticTeam && (t.owner || t.activeKeys != null)" class="key-detail">{{ tr('当前负责人 {0} · {1} 把活跃 Key', t.owner || '—', t.activeKeys ?? '—') }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="packages.contracts" :label="tr('结算与定价策略')">
              <template #default="{ row: t }">
                <div style="white-space: nowrap">
                  <ElTag v-if="t.billingMode" :type="t.billingMode === 'PREPAID' ? 'primary' : 'info'" effect="light" size="small">{{ t.billingMode === 'PREPAID' ? tr('预付') : tr('授信后付') }}</ElTag>
                  <span v-else>{{ tr('未记录') }}</span>
                  <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 3px; white-space: nowrap">{{ t.pricingTag }}</div>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="costOnly" :label="tr('调用量')">
              <template #default="{ row: t }">
                <span class="num">{{ fmtInt(t.requests) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn v-else class-name="team-revenue" :label="tr('期间营收 (占比)')">
              <template #default="{ row: t }">
                <div class="bar-cell num">
                  <ElTooltip :content="formatExactDecimal(t.revenue, activeCurrency)">
                    <span style="font-weight: 650; min-width: 82px">{{ formatSummaryMoney(t.revenue, activeCurrency, signed) }}</span>
                  </ElTooltip>
                  <div class="bar-track"><div class="bar-fill" :style="{ width: ((t.revenue / maxTeamRev) * 100).toFixed(1) + '%' }" /></div>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('采购成本')">
              <template #default="{ row: t }">
                <div class="num">
                  <ElTooltip :content="t.cost == null ? '' : formatExactDecimal(t.cost, activeCurrency)" :disabled="t.cost == null">
                    <span>{{ purchaseLabel(t) }}</span>
                  </ElTooltip>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="!costOnly" :label="tr('毛利 / 毛利率')">
              <template #default="{ row: t }">
                <div class="num">
                  <div style="font-weight: 600">
                    <ElTooltip :content="formatExactDecimal(t.profit, activeCurrency)">
                      <span>{{ formatSummaryMoney(t.profit, activeCurrency, signed) }}</span>
                    </ElTooltip>
                  </div>
                  <ElTag :type="t.marginPct < 0 ? 'danger' : t.marginPct < 15 ? 'warning' : 'success'" effect="light" size="small">
                    {{ t.marginPct == null ? '—' : t.marginPct.toFixed(1) + '%' }}
                  </ElTag>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn v-if="!costOnly" :label="tr('预计可用天数 / 授信水位')">
              <template #default="{ row: t }">
                <template v-if="!t.billingMode || t.active === false || (t.billingMode === 'PREPAID' ? t.walletAvailable == null : t.creditLimit == null)">—</template>
                <template v-else-if="t.billingMode === 'PREPAID'">
                  <div class="num" style="font-size: 12.5px; white-space: nowrap">
                    {{ tr('可用') }}
                    <ElTooltip :content="isUnknownSentinel(t.walletAvailable) ? '' : formatExactDecimal(t.walletAvailable, activeCurrency)" :disabled="isUnknownSentinel(t.walletAvailable)">
                      <span>{{ formatSummaryMoney(t.walletAvailable, activeCurrency) }}</span>
                    </ElTooltip> ·
                    <strong style="white-space: nowrap" :style="{ color: t.runwayDays != null && t.runwayDays >= 0 && t.runwayDays < 5 ? 'var(--danger)' : 'var(--ok)' }">
                      {{ availableDays(t.runwayDays) }}
                    </strong>
                  </div>
                  <div style="font-size: 11px; color: var(--text-muted); white-space: nowrap">
                    {{ tr('日均消耗') }}
                    <ElTooltip :content="formatExactDecimal(t.dailyBurn, activeCurrency)">
                      <span>{{ formatSummaryMoney(t.dailyBurn, activeCurrency, signed) }}</span>
                    </ElTooltip>
                  </div>
                </template>
                <template v-else>
                  <div class="num" style="font-size: 12.5px">
                    {{ tr('已用') }}
                    <ElTooltip :content="isUnknownSentinel(t.creditUsed) ? '' : formatExactDecimal(t.creditUsed, activeCurrency)" :disabled="isUnknownSentinel(t.creditUsed)">
                      <span>{{ formatSummaryMoney(t.creditUsed, activeCurrency) }}</span>
                    </ElTooltip> /
                    <template v-if="isUnknownSentinel(t.creditLimit)">{{ tr('无限制') }}</template>
                    <ElTooltip v-else :content="formatExactDecimal(t.creditLimit, activeCurrency)">
                      <span>{{ formatSummaryMoney(t.creditLimit, activeCurrency) }}</span>
                    </ElTooltip>
                  </div>
                  <div style="font-size: 11px; color: var(--text-muted)">{{ t.statusNote }}</div>
                </template>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')">
              <template #default="{ row: t }">
                <ElButton
                  class="btn btn-sm"
                  @click="emit('drilldown-analytics', context({ teamId: t.id }))"
                >
                  <span>{{ tr('查流量') }}</span>
                  <ArrowRight :size="13" />
                </ElButton>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
        <PaginationBar v-model:page="teamPage" v-model:pageSize="teamPageSize" :total="filteredTeams.length" />
      </section>

      <section class="card">
        <div class="card-header">
          <div style="display: flex; align-items: center; gap: 12px; flex-wrap: wrap">
            <h2>{{ costOnly ? tr('用量与成本') : tr('成本与毛利细化拆解') }}</h2>
            <div class="tabs breakdown-tabs">
              <button type="button" class="tab-btn" :class="{ active: subTab === 'key' }" @click="subTab = 'key'">
                <KeyRound :size="13" /> {{ tr('按 API Key 分摊') }}
              </button>
              <button type="button" class="tab-btn" :class="{ active: subTab === 'user' }" @click="subTab = 'user'">
                <Users :size="13" /> {{ costOnly ? tr('按成员') : tr('按用户 / 成员花费') }}
              </button>
              <button type="button" class="tab-btn" :class="{ active: subTab === 'model' }" @click="subTab = 'model'">
                <Cpu :size="13" /> {{ costOnly ? tr('按模型') : tr('按公开模型毛利') }}
              </button>
              <button type="button" class="tab-btn" :class="{ active: subTab === 'provider' }" @click="subTab = 'provider'">
                <Server :size="13" /> {{ tr('按上游供应商采购') }}
              </button>
            </div>
          </div>
          <ElButton v-if="subTab === 'key'" class="btn btn-sm" :disabled="exporting || loading || pendingFilter || !activeSubRows.length" @click="exportKeys">
            <Download :size="14" /> {{ exporting ? tr('导出中…') : tr('导出全部匹配 Key 的 CSV') }}
          </ElButton>
        </div>

        <div class="table-wrap">
          <ElTable :key="subTab" class="zw-table" table-layout="auto" :data="pagedSubRows"
            :row-key="subTab === 'key' ? versionKey : undefined" :empty-text="tr('选定周期内暂无拆解明细。')">
            <template v-if="subTab === 'key'">
              <ElTableColumn :label="tr('API Key / 脱敏前缀')">
                <template #default="{ row: r }">
                  <strong>{{ r.diagnosticTeam ? tr('站点试用与诊断') : r.playground ? tr('在线体验') : r.keyName }}</strong>
                  <ElTooltip
                    v-if="r.keyPrefix && !r.playground"
                    :content="packages.security && !r.diagnosticTeam && r.keyId ? r.keyId : ''"
                    :disabled="!(packages.security && !r.diagnosticTeam && r.keyId)"
                  >
                    <div class="mono key-detail">{{ r.keyPrefix }}</div>
                  </ElTooltip>
                  <div v-else-if="r.keyId && !r.diagnosticTeam && packages.security" class="mono key-detail">ID {{ r.keyId }}</div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('团队 / 持有人')">
                <template #default="{ row: r }">
                  <span v-if="!r.diagnosticTeam">{{ teamLabel(r) }}</span> <ElTag v-if="r.active === false" type="warning" effect="light" size="small">{{ tr('已停用') }}</ElTag>
                  <div v-if="orgDetail(r)" class="key-detail">{{ orgDetail(r) }}</div>
                  <div class="key-detail">{{ r.user || tr('未关联成员') }}</div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('当前状态')">
                <template #default="{ row: r }">
                  <ElTag v-if="!r.keyId" type="info" effect="light" size="small">{{ tr('未归属') }}</ElTag>
                  <ElTag v-else-if="r.deleted" type="warning" effect="light" size="small">{{ tr('已撤销') }}</ElTag>
                  <ElTag v-else-if="r.expired" type="info" effect="light" size="small">{{ tr('已到期') }}</ElTag>
                  <ElTag v-else-if="r.deleted == null" type="info" effect="light" size="small">{{ tr('档案缺失') }}</ElTag>
                  <ElTag v-else type="success" effect="light" size="small">{{ tr('有效') }}</ElTag>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('调用量')">
                <template #default="{ row: r }">
                  <span class="num">{{ fmtInt(r.requests) }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn v-if="!costOnly" :label="tr('对客应收 ({0})', activeCurrency)">
                <template #default="{ row: r }">
                  <div class="num">
                    <ElTooltip :content="formatExactDecimal(r.revenue, activeCurrency)">
                      <span>{{ formatSummaryMoney(r.revenue, activeCurrency, signed) }}</span>
                    </ElTooltip>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('采购成本 ({0})', activeCurrency)">
                <template #default="{ row: r }">
                  <div class="num">
                    <ElTooltip :content="r.cost == null ? '' : formatExactDecimal(r.cost, activeCurrency)" :disabled="r.cost == null">
                      <span>{{ purchaseLabel(r) }}</span>
                    </ElTooltip>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn v-if="!costOnly" :label="tr('毛利')">
                <template #default="{ row: r }">
                  <div class="num">
                    <ElTag v-if="r.pending" type="warning" effect="light" size="small">{{ tr('{0} 项待核', fmtInt(r.pending)) }}</ElTag>
                    <ElTooltip v-else :content="formatExactDecimal(r.profit, activeCurrency)">
                      <span :style="{ color: compareDecimalStrings(r.profit, '0') < 0 ? 'var(--danger)' : 'var(--text)' }">{{ formatSummaryMoney(r.profit, activeCurrency, signed) }}</span>
                    </ElTooltip>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('操作')">
                <template #default="{ row: r }">
                  <ElButton v-if="r.keyId" class="btn btn-sm" @click="emit('drilldown-analytics', context({ teamId: r.teamId, keyId: r.keyId }))">
                    {{ tr('查流量') }} <ArrowRight :size="13" />
                  </ElButton>
                </template>
              </ElTableColumn>
            </template>
            <template v-else-if="subTab === 'user'">
              <ElTableColumn :label="tr('用户账号')">
                <template #default="{ row: r }">
                  <span class="mono" style="font-weight: 650">{{ r.user }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="packages.contracts ? tr('所属团队 / 分级') : tr('所属团队')">
                <template #default="{ row: r }">
                  {{ teamLabel(r) }}
                  <ElTag v-if="r.active === false" type="warning" effect="light" size="small">{{ tr('已停用') }}</ElTag>
                  <ElTag v-if="packages.contracts && !r.diagnosticTeam && r.tier" :type="tierBadge(r.tier).type" effect="light" size="small" style="margin-left: 6px">{{ tierBadge(r.tier).label }}</ElTag>
                  <div v-if="orgDetail(r)" class="key-detail">{{ orgDetail(r) }}</div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('名下 Key')">
                <template #default="{ row: r }">
                  <span class="num">{{ tr('{0} 把', r.keyCount) }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('调用量 / Tokens')">
                <template #default="{ row: r }">
                  <div class="num">
                    {{ fmtInt(r.requests) }} <span style="color: var(--text-muted)">/ {{ fmtTokens(r.tokens) }}</span>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('主力模型')">
                <template #default="{ row: r }">
                  <span class="mono" style="font-size: 12px">{{ r.topTrialModel || r.topModel }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="costOnly ? tr('采购成本') : tr('期间花费 (对客)')">
                <template #default="{ row: r }">
                  <div class="num">
                    <ElTooltip v-if="costOnly" :content="r.cost == null ? '' : formatExactDecimal(r.cost, activeCurrency)" :disabled="r.cost == null">
                      <span>{{ purchaseLabel(r) }}</span>
                    </ElTooltip>
                    <ElTooltip v-else :content="formatExactDecimal(r.revenue, activeCurrency)">
                      <span style="font-weight: 650">{{ formatSummaryMoney(r.revenue, activeCurrency, signed) }}</span>
                    </ElTooltip>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn v-if="!costOnly" :label="tr('毛利率')">
                <template #default="{ row: r }">
                  <div class="num">
                    <ElTag :type="r.marginPct < 15 ? 'warning' : 'success'" effect="light" size="small">{{ r.marginPct == null ? '—' : r.marginPct.toFixed(1) + '%' }}</ElTag>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('操作')">
                <template #default="{ row: r }">
                  <ElButton class="btn btn-sm" @click="emit('drilldown-analytics', context({ teamId: r.teamId, userId: r.userId || r.user }))">
                    <span>{{ tr('查流量') }}</span>
                    <ArrowRight :size="13" />
                  </ElButton>
                </template>
              </ElTableColumn>
            </template>
            <template v-else-if="subTab === 'model'">
              <ElTableColumn :label="tr('模型')">
                <template #default="{ row: r }">
                  <div class="mono" style="font-weight: 600; white-space: nowrap">
                    {{ r.trialModel || r.publicModel }}
                    <ElTag v-if="r.trialModel" type="info" effect="light" size="small">{{ tr('试用模型') }}</ElTag>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn v-if="packages.contracts" :label="tr('定价模式')">
                <template #default="{ row: r }">
                  <ElTag v-if="r.pricingMode" type="info" effect="light" size="small" class="mono">{{ r.pricingMode }}</ElTag><template v-else>—</template>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('调用量')">
                <template #default="{ row: r }">
                  <span class="num">{{ fmtInt(r.requests) }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn v-if="!costOnly" :label="tr('对客营收')">
                <template #default="{ row: r }">
                  <div class="num" style="font-weight: 600">
                    <ElTooltip :content="formatExactDecimal(r.revenue, activeCurrency)">
                      <span>{{ formatChargeMoney(r.revenue, activeCurrency, signed) }}</span>
                    </ElTooltip>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('采购成本')">
                <template #default="{ row: r }">
                  <div class="num">
                    <ElTooltip :content="r.cost == null ? '' : formatExactDecimal(r.cost, activeCurrency)" :disabled="r.cost == null">
                      <span>{{ purchaseLabel(r, formatChargeMoney) }}</span>
                    </ElTooltip>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn v-if="!costOnly" :label="tr('净毛利 / 毛利率')">
                <template #default="{ row: r }">
                  <div class="num">
                    <ElTooltip :content="formatExactDecimal(r.profit, activeCurrency)">
                      <span style="font-weight: 600" :style="{ color: compareDecimalStrings(r.profit, '0') < 0 ? 'var(--danger)' : 'var(--text)' }">{{ formatChargeMoney(r.profit, activeCurrency, signed) }}</span>
                    </ElTooltip>
                    <ElTag :type="r.marginPct < 0 ? 'danger' : r.marginPct < 15 ? 'warning' : 'success'" effect="light" size="small" style="margin-left: 6px">
                      {{ r.marginPct == null ? '—' : r.marginPct.toFixed(1) + '%' }}
                    </ElTag>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn v-if="!costOnly" :label="tr('风险提示')">
                <template #default="{ row: r }">
                  <span v-if="r.profit == null">—</span>
                  <span v-else-if="r.alert" style="font-size: 12px; color: var(--danger); font-weight: 550">{{ r.alert }}</span>
                  <span v-else style="font-size: 12px; color: var(--text-muted)">{{ tr('健康') }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('操作')">
                <template #default="{ row: r }">
                  <ElButton class="btn btn-sm" @click="emit('drilldown-analytics', context({ model: r.publicModel }))">
                    <span>{{ tr('查流量') }}</span>
                    <ArrowRight :size="13" />
                  </ElButton>
                </template>
              </ElTableColumn>
            </template>
            <template v-else>
              <ElTableColumn :label="tr('供应商')">
                <template #default="{ row: r }">
                  <ElTooltip :content="r.note || ''" :disabled="!r.note">
                    <strong>{{ r.providerName || (packages.routing ? r.providerId : tr('未知')) }}</strong>
                  </ElTooltip>
                  <div v-if="r.kind" class="key-detail">{{ r.kind }}</div>
                </template>
              </ElTableColumn>
              <ElTableColumn v-if="packages.routing" :label="tr('上游线路')">
                <template #default="{ row: r }">
                  <span class="mono">{{ r.endpoints }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('执行调用量')">
                <template #default="{ row: r }">
                  <span class="num">{{ fmtInt(r.requests) }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('期间采购支出')">
                <template #default="{ row: r }">
                  <div class="num">
                    <ElTooltip :content="r.cost == null ? '' : formatExactDecimal(r.cost, activeCurrency)" :disabled="r.cost == null">
                      <span>{{ purchaseLabel(r) }}</span>
                    </ElTooltip>
                  </div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('采购占比')">
                <template #default="{ row: r }">
                  <span class="num">{{ r.sharePct == null ? '—' : r.sharePct + '%' }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('均价 / 千 Token')">
                <template #default="{ row: r }">
                  <div class="num">
                    <ElTooltip :content="r.avgCostPer1k == null ? '' : formatExactDecimal(r.avgCostPer1k, activeCurrency)" :disabled="r.avgCostPer1k == null">
                      <span>{{ formatChargeMoney(r.avgCostPer1k, activeCurrency, signed) }}</span>
                    </ElTooltip>
                  </div>
                </template>
              </ElTableColumn>
            </template>
          </ElTable>
        </div>
        <PaginationBar v-model:page="subPage" v-model:pageSize="subPageSize" :total="activeSubRows.length" />
      </section>
    </template>
  </div>
</template>

<style scoped>
.table-wrap :deep(td.team-revenue) { min-width: 170px; }
.trend-exact { display: block; max-width: 110px; text-align: right; white-space: normal; overflow-wrap: anywhere; }
.cost-filters { padding: 14px 16px; margin-bottom: 16px; }
.cost-filters .field { flex: 0 0 auto; min-width: 0; margin: 0; font-size: 12px; color: var(--text-secondary); }
.cost-filters .field > :deep(.el-input) { width: 196px; }
.alert-row { display: flex; justify-content: space-between; align-items: center; gap: 12px; flex-wrap: wrap; }
.filter-actions { display: flex; gap: 8px; }
.cost-tier-select { width: 156px; max-width: 100%; }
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
.finops-grid.basic-costs { grid-template-columns: minmax(0, 1fr); }
.kpi-grid.basic-costs { grid-template-columns: repeat(auto-fit, minmax(min(240px, 100%), 1fr)); }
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
