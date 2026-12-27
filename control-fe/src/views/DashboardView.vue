<script setup>
import TeamName from '../components/TeamName.vue'
import { locale, tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  Activity,
  AlertTriangle,
  ArrowRight,
  Clock,
  Copy,
  RefreshCw,
  ServerCrash,
  ShieldAlert,
  TrendingUp,
  Users,
  Wallet,
} from 'lucide-vue-next'
import StorefrontReadiness from '../components/StorefrontReadiness.vue'
import MultiSeriesChart from '../../../common-fe/src/components/MultiSeriesChart.vue'
import { sitePresetLabel, sitePresets } from '../utils/navigation.js'
import { alertContext } from '../utils/routeContext.js'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import { formatBillingStatus, formatExactDecimal, formatPctRatio, formatSummaryMoney, formatTokensCompact, isUnknownSentinel } from '../utils/format.js'
import { ElAlert, ElButton, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'

const emit = defineEmits(['navigate', 'inspect-trace', 'toast', 'trial'])
defineProps({ publicModel: String, canContinueSetup: Boolean })

const loading = ref(false)
const summary = ref({ supported: true, data: null })
const analytics = ref(null)
const alerts = ref(null)
const pending = ref(null)
const users = ref(null)
const orders = ref(null)
const paid = ref(null)
const severe = ref(null)
const alertHistory = ref([])
const canReadBilling = computed(() => hasAnyPerm(['audit', 'finance']))
const canReadAlerts = computed(() => hasAnyPerm(['audit', 'operations']))
const retail = computed(() => adminSession.sitePreset === 'b2c')
const business = computed(() => adminSession.sitePreset === 'b2b')
const internal = computed(() => adminSession.sitePreset === 'internal')
const costOnly = computed(() => internal.value || adminSession.sitePreset === 'solo')
const showOperations = computed(() => !costOnly.value && canReadBilling.value)
const hasRetailUsers = computed(() => retail.value && hasPerm('accounts'))
const hasMetrics = computed(() => canReadAlerts.value || (!costOnly.value && canReadBilling.value) || hasRetailUsers.value)
const scenario = computed(() => sitePresets().find(p => p.id === adminSession.sitePreset))
// The wizard owns first run. No recent traffic does not imply an empty installation.
const dailyAction = computed(() => {
  if (canReadAlerts.value && severe.value > 0) return { label: tr('查看告警'), route: 'alerts' }
  if (showOperations.value && pending.value?.total > 0) return { label: tr('前往处理待核账单'), route: 'billing', tab: 'pending' }
  if (internal.value && hasPerm('accounts')) return { label: tr('管理部门与成员'), route: 'accounts', tab: 'teams' }
  if (business.value && hasPerm('accounts')) return { label: tr('管理签约客户'), route: 'accounts', tab: 'teams' }
  if (retail.value && hasPerm('finance')) return { label: tr('查看充值订单'), route: 'billing', tab: 'rechargeOrders' }
  if (hasPerm('catalog')) return { label: tr('模型发布'), route: 'catalog', tab: 'publications' }
  return null
})
const errors = ref([])
const totals = computed(() => summary.value.data?.traffic?.summary)
const reportWindow = computed(() => ({ from: summary.value.data?.from, to: summary.value.data?.to }))
const trafficLabels = computed(() => (analytics.value?.timeSeries || []).map(p => p.at ? fmtTime(p.at) : p.label))
const trafficSeries = computed(() => {
  const pts = analytics.value?.timeSeries || []
  if (!pts.length) return []
  const list = [
    { key: 'total', label: tr('总调用量'), color: '#0071e3', values: pts.map(p => Number(p.total || 0)) },
  ]
  const errs = pts.map(p => Number(p.s4xx || 0) + Number(p.s5xx || 0))
  if (errs.some(v => v > 0)) {
    list.push({ key: 'errors', label: tr('异常请求'), color: '#ff3b30', values: errs })
  }
  return list
})
const topModels = computed(() =>
  [...(analytics.value?.byModel || [])]
    .sort((a, b) => Number(b.requests || 0) - Number(a.requests || 0))
    .slice(0, 6),
)
const audience = computed(() => JSON.stringify([
  adminSession.mode, adminSession.userId, adminSession.login, adminSession.signedIn, adminSession.sitePreset, adminSession.permissions, showOperations.value,
]))
let displayedFor = ''
let revision = 0

function exactTip(value, currency) {
  if (value == null || isUnknownSentinel(value)) return ''
  const tip = formatExactDecimal(value, currency)
  return tip && tip !== '—' ? tip : ''
}

async function load() {
  const current = ++revision
  loading.value = true
  errors.value = []
  // Refresh in place only for the same operator, permissions and site preset.
  if (displayedFor !== audience.value) {
    displayedFor = audience.value
    summary.value = { supported: true, data: null }
    analytics.value = null
    alerts.value = pending.value = null
    users.value = orders.value = paid.value = severe.value = null
    alertHistory.value = []
  }
  const jobs = []
  function read(target, request) {
    jobs.push(request.then(value => {
      if (current === revision) target.value = value
    }).catch(e => {
      if (current !== revision) return
      target.value = target === summary ? { supported: true, data: null } : null
      errors.value.push(e.message)
    }))
  }
  if (hasPerm('audit')) {
    read(summary, controlApi.getDashboardSummary())
    jobs.push(controlApi.getAnalytics({ range: '24h' }).then(res => {
      if (current === revision) analytics.value = res?.supported === false ? null : (res?.data || null)
    }).catch(() => {
      if (current === revision) analytics.value = null
    }))
  }
  if (canReadBilling.value && !costOnly.value) {
    if (showOperations.value) read(alerts, controlApi.getBillingAlerts())
    read(pending, controlApi.getBillingOpsPage('pending', 1, showOperations.value ? 8 : 1))
  }
  if (canReadAlerts.value) {
    jobs.push(controlApi.getAlertsData().then(data => {
      if (current !== revision) return
      const list = Array.isArray(data?.history) ? data.history : []
      alertHistory.value = list.slice(0, 6)
      severe.value = list.filter(item => item.severity === 'danger').length
    }).catch(e => {
      if (current !== revision) return
      alertHistory.value = []
      severe.value = null
      errors.value.push(e.message)
    }))
  }
  if (hasRetailUsers.value) read(users, controlApi.getAccountPage('users', 1, 1).then(page => page.total))
  if (retail.value && hasPerm('finance')) {
    read(orders, controlApi.listRechargeOrders({ size: 1 }).then(page => page.total))
    read(paid, controlApi.listRechargeOrders({ size: 1, status: 'paid' }).then(page => page.total))
  }
  await Promise.all(jobs)
  if (current !== revision) return
  loading.value = false
}

function copyTeamId(id) {
  navigator.clipboard?.writeText(id).catch(() => {})
  emit('toast', tr('已复制 Team ID'), 'info')
}

onMounted(load)
onBeforeUnmount(() => { revision++ })
watch([audience, locale], load)
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ tr('运营总览与告警') }}</h1>
        <p v-if="scenario">{{ scenario.label }} · {{ scenario.note }}</p>
        <p v-else-if="adminSession.sitePreset === 'solo'">{{ sitePresetLabel(adminSession.sitePreset) }} · {{ tr('用量与成本') }}</p>
        <p v-else>{{ tr('按当前权限查看关键指标和告警。') }}</p>
      </div>
      <div class="kpi-actions">
        <ElButton v-if="dailyAction && !canContinueSetup" class="btn btn-primary"
          @click="emit('navigate', dailyAction.route, dailyAction.tab ? { tab: dailyAction.tab } : undefined)">{{ dailyAction.label }}</ElButton>
        <ElButton v-if="hasPerm('catalog')" text class="btn btn-ghost" @click="emit('trial')">{{ tr('初始化引导') }}</ElButton>
        <ElButton v-if="hasMetrics" class="btn" @click="load" :disabled="loading" :aria-busy="loading">
          <RefreshCw :size="14" />
          <span>{{ loading ? tr('刷新中…') : tr('刷新态势') }}</span>
        </ElButton>
      </div>
    </div>

    <ElAlert v-if="errors.length" class="dash-alert" type="warning" :closable="false" show-icon role="alert">
      {{ errors.join(tr('。')) }}
    </ElAlert>
    <ElAlert v-if="severe || (canReadAlerts && !canReadBilling)" class="dash-alert" :type="severe ? 'warning' : 'info'" :closable="false" show-icon>
      <span class="dash-alert-inline">
        <span v-if="severe">{{ tr('近期告警记录中有 {0} 条高危通知。', severe) }}</span>
        <ElButton link type="primary" class="kpi-link" @click="emit('navigate', 'alerts')">{{ tr('查看告警') }}</ElButton>
      </span>
    </ElAlert>
    <slot />
    <ElAlert v-if="!hasMetrics" class="dash-alert" type="info" :closable="false" show-icon>
      <span class="dash-alert-inline">
        <span>{{ tr('当前账号无权查看全站指标，可从左侧导航进入已授权的页面。') }}</span>
        <ElButton link type="primary" class="kpi-link" @click="emit('navigate', 'settings', { tab: 'navigation' })">{{ tr('导航管理') }}</ElButton>
      </span>
    </ElAlert>
    <StorefrontReadiness v-if="hasPerm('audit') && !costOnly && !business || retail && publicModel" :key="audience"
      :public-model="retail ? publicModel : ''" @navigate="(...args) => emit('navigate', ...args)" />
    <div v-if="costOnly ? canReadAlerts : canReadBilling || hasRetailUsers" class="kpi-grid" :aria-busy="loading" :class="adminSession.sitePreset">
      <div v-if="hasRetailUsers" class="kpi-card">
        <div class="kpi-label">{{ tr('门户用户数') }}<Users :size="15" /></div>
        <div class="kpi-value num">{{ users?.toLocaleString(locale) ?? '—' }}</div>
        <ElButton link type="primary" class="kpi-link" @click="emit('navigate', 'accounts')">{{ tr('租户与团队') }}</ElButton>
      </div>
      <div v-if="retail && hasPerm('finance')" class="kpi-card">
        <div class="kpi-label">{{ tr('已支付 / 全部充值订单') }}<Wallet :size="15" /></div>
        <div class="kpi-value num">{{ paid ?? '—' }} / {{ orders ?? '—' }}</div>
        <ElButton link type="primary" class="kpi-link" @click="emit('navigate', 'billing', { tab: 'rechargeOrders' })">{{ tr('查看充值订单') }}</ElButton>
      </div>
      <div v-if="hasPerm('audit')" class="kpi-card traffic">
        <div class="kpi-label">
          <span>{{ tr('24h 请求量') }}</span>
          <Activity :size="15" style="color: var(--accent)" />
        </div>
        <div class="kpi-value num">
          <template v-if="summary.data">{{ Number(totals?.totalRequests ?? summary.data.requests24h).toLocaleString(locale) }}</template>
          <template v-else>—</template>
        </div>
        <div class="kpi-sub num">
          <template v-if="totals">{{ tr('成功率 {0} · 在线 Gateway {1} 个', formatPctRatio(totals.successRate, '—', 2), summary.data.quotaReportingGateways.length) }}</template>
          <template v-else-if="summary.data">{{ tr('成功率 {0} · 在线 Gateway {1} 个', formatPctRatio(summary.data.successRate, '—', 2), summary.data.onlineGateways?.length || 0) }}</template>
          <template v-else>—</template>
        </div>
        <div v-if="business || internal" class="kpi-actions">
          <ElButton link type="primary" class="kpi-link" @click="emit('navigate', 'analytics', reportWindow)">{{ business ? tr('按客户查看用量') : tr('按团队查看用量') }}</ElButton>
          <ElButton link type="primary" v-if="internal" class="kpi-link" @click="emit('navigate', 'alerts')">{{ tr('查看告警') }}</ElButton>
        </div>
      </div>

      <div v-if="hasPerm('audit') && costOnly" class="kpi-card">
        <div class="kpi-label">{{ tr('24h 采购成本') }}<Wallet :size="15" /></div>
        <template v-if="summary.data?.amounts?.length">
          <div v-for="amount in summary.data.amounts" :key="amount.currency" class="kpi-value num">
            {{ amount.defaultZeroAttempts > 0 ? tr('成本待补') : formatSummaryMoney(amount.cost, amount.currency) }}
          </div>
        </template>
        <div v-else class="kpi-value num">{{ formatSummaryMoney(summary.data?.purchaseCost24h, 'CNY') }}</div>
        <ElButton link type="primary" class="kpi-link" @click="emit('navigate', 'cost', reportWindow)">{{ tr('查看采购成本') }}</ElButton>
      </div>
      <div v-else-if="hasPerm('audit')" class="kpi-card money">
        <div class="kpi-label">
          <span>{{ tr('24h 营收 / 采购') }}</span>
          <TrendingUp :size="15" style="color: var(--ok)" />
        </div>
        <template v-if="totals">
          <template v-if="summary.data.amounts?.length">
            <template v-for="amount in summary.data.amounts" :key="amount.currency">
              <div class="kpi-value num">
                <ElTooltip :content="exactTip(amount.revenue, amount.currency)" :disabled="!exactTip(amount.revenue, amount.currency)">
                  <span>{{ formatSummaryMoney(amount.revenue, amount.currency, { sentinelUnknown: false }) }}</span>
                </ElTooltip>
              </div>
              <div v-if="amount.defaultZeroAttempts > 0" class="kpi-sub">{{ tr('成本待补') }}</div>
              <div v-else class="kpi-sub num">
                {{ tr('采购') }}
                <ElTooltip :content="exactTip(amount.cost, amount.currency)" :disabled="!exactTip(amount.cost, amount.currency)">
                  <span>{{ formatSummaryMoney(amount.cost, amount.currency, { sentinelUnknown: false }) }}</span>
                </ElTooltip>
                {{ tr('· 毛利率 {0}', amount.grossMarginRate == null ? '—' : `${(amount.grossMarginRate * 100).toFixed(1)}%`) }}
              </div>
            </template>
          </template>
          <template v-else>
            <div class="kpi-value num">—</div>
            <div class="kpi-sub">{{ tr('近 24h 暂无已出账营收与采购') }}</div>
          </template>
        </template>
        <div v-else class="kpi-value num">
          <ElTooltip :content="exactTip(summary.data?.revenue24h, 'CNY')" :disabled="!exactTip(summary.data?.revenue24h, 'CNY')">
            <span>{{ formatSummaryMoney(summary.data?.revenue24h, 'CNY', { sentinelUnknown: false }) }}</span>
          </ElTooltip>
        </div>
        <div v-if="!totals" class="kpi-sub num">
          <template v-if="summary.data">
            {{ tr('采购') }}
            <ElTooltip :content="exactTip(summary.data.purchaseCost24h, 'CNY')" :disabled="!exactTip(summary.data.purchaseCost24h, 'CNY')">
              <span>{{ formatSummaryMoney(summary.data.purchaseCost24h, 'CNY', { sentinelUnknown: false }) }}</span>
            </ElTooltip>
            {{ tr('· 毛利率 {0}', summary.data.grossMarginRate == null ? '—' : `${(summary.data.grossMarginRate * 100).toFixed(1)}%`) }}
          </template>
          <template v-else>{{ tr('实时模式可前往账务模块按账期查核') }}</template>
        </div>
        <div v-if="business" class="kpi-actions">
          <ElButton link type="primary" class="kpi-link" @click="emit('navigate', 'cost', reportWindow)">{{ tr('核对毛利') }}</ElButton>
        </div>
      </div>

      <div v-if="canReadBilling && !costOnly" class="kpi-card pending">
        <div class="kpi-label">
          <span>{{ tr('待核账单队列') }}</span>
          <Clock :size="15" :style="{ color: pending == null ? 'var(--text-muted)' : pending.total ? 'var(--warn)' : 'var(--ok)' }" />
        </div>
        <div class="kpi-value num">{{ pending?.total ?? '—' }}</div>
        <div class="kpi-sub">
          <ElButton link type="primary" class="kpi-link" @click="emit('navigate', 'billing', { tab: 'pending' })">
            <span>{{ tr('前往处理待核账单') }}</span>
            <ArrowRight :size="13" />
          </ElButton>
        </div>
      </div>

      <div v-if="!showOperations && canReadAlerts" class="kpi-card">
        <div class="kpi-label">{{ tr('近期高危告警') }}<AlertTriangle :size="15" /></div>
        <div class="kpi-value num">{{ severe ?? '—' }}</div>
        <ElButton link type="primary" class="kpi-link" @click="emit('navigate', 'alerts')">{{ tr('查看告警') }}</ElButton>
      </div>
      <div v-else-if="showOperations" class="kpi-card">
        <div class="kpi-label">
          <span>{{ tr('超时冻结 / 上报滞后') }}</span>
          <ShieldAlert :size="15" :style="{ color: ((alerts?.frozenTeams?.length || 0) + (alerts?.stalledReporters?.length || 0)) ? 'var(--danger)' : 'var(--ok)' }" />
        </div>
        <div class="kpi-value num" :style="{ color: ((alerts?.frozenTeams?.length || 0) + (alerts?.stalledReporters?.length || 0)) ? 'var(--danger)' : 'var(--ok)' }">
          {{ alerts ? (alerts.frozenTeams[0]?.affectedTeams ?? alerts.frozenTeams.length) : '—' }} / {{ alerts ? (alerts.stalledReporters[0]?.affectedReporters ?? alerts.stalledReporters.length) : '—' }}
        </div>
        <div class="kpi-sub num">{{ tr('检测于 {0}', fmtTime(alerts?.checkedAt)) }}</div>
      </div>
    </div>

    <div v-if="hasPerm('audit') && analytics" class="dash-grid dash-reports">
      <section class="card">
        <div class="card-header">
          <h2>{{ tr('24h 请求趋势') }}</h2>
          <ElButton size="small" @click="emit('navigate', 'analytics', reportWindow)">{{ tr('查看流量分析') }}</ElButton>
        </div>
        <div class="card-body">
          <MultiSeriesChart
            v-if="trafficSeries.length"
            :labels="trafficLabels"
            :series="trafficSeries"
            legend-mode="top"
            stat-mode="sum"
            :area-single="trafficSeries.length === 1"
            :height="210"
          />
          <div v-else class="empty-state">{{ tr('近 24h 暂无请求趋势样本。') }}</div>
        </div>
      </section>

      <section class="card">
        <div class="card-header">
          <h2>{{ tr('近 24h 热门模型') }}</h2>
          <ElButton size="small" @click="emit('navigate', 'cost', reportWindow)">{{ tr('查看成本分析') }}</ElButton>
        </div>
        <div class="dash-table-wrap">
          <ElTable :data="topModels" size="small" style="width: 100%" :empty-text="tr('近 24h 暂无模型调用记录。')">
            <ElTableColumn :label="tr('模型')" min-width="150" show-overflow-tooltip>
              <template #default="{ row }">
                <button
                  type="button"
                  class="link-btn mono"
                  @click="emit('navigate', 'analytics', { ...reportWindow, model: row.id })"
                >
                  {{ row.id }}
                </button>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('请求量')" width="90">
              <template #default="{ row }">
                <span class="num">{{ Number(row.requests || 0).toLocaleString(locale) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('Token 用量')" width="96">
              <template #default="{ row }">
                <span class="num">{{ row.tokens == null ? '—' : formatTokensCompact(row.tokens) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('成功率')" width="84">
              <template #default="{ row }">
                <span class="num">{{ formatPctRatio(row.successRate, '—', 2) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('P95 延迟')" width="90">
              <template #default="{ row }">
                <span class="num">{{ row.p95Ms == null ? '—' : `${Math.round(row.p95Ms)} ms` }}</span>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </section>
    </div>

    <div v-if="showOperations" class="dash-grid" style="margin-top: 16px">
      <section class="card">
        <div class="card-header">
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <AlertTriangle :size="15" style="color: var(--warn)" />
            <span>{{ tr('超时预扣冻结团队') }}</span>
            <ContextTip
              tone="warn"
              :title="tr('什么是超时预扣冻结？')"
              :summary="tr('预付团队请求出站前会按上限临时冻结余额；正常完结自动多退少不补。若因节点异常重启、长流断连或异步任务未回传终态导致长时间未结清，系统不会自动解冻，需人工核查。')"
            />
          </h2>
          <ElButton size="small" native-type="button" @click="emit('navigate', 'billing', { tab: 'alerts' })">{{ tr('前往处理冻结') }}</ElButton>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="alerts?.frozenTeams || []" row-key="teamId"
            :empty-text="!alerts ? tr('加载中…') : tr('当前无超时冻结告警。')">
            <ElTableColumn :label="tr('团队')">
              <template #default="{ row: t }">
                <div style="white-space: nowrap">
                  <div style="font-weight: 600"><TeamName :name="t.teamName" :diagnostic="t.diagnosticTeam" /></div>
                  <ElTooltip :content="t.teamId" :disabled="!t.teamId">
                    <button type="button" class="link-btn mono" style="color: var(--text-muted); font-size: 11.5px; display: inline-flex; align-items: center; gap: 4px; padding: 0" :aria-label="tr('复制团队 ID')" @click="copyTeamId(t.teamId)">
                      <span>{{ t.teamId.slice(0, 8) }}…{{ t.teamId.slice(-4) }}</span>
                      <Copy :size="11" aria-hidden="true" />
                    </button>
                  </ElTooltip>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('超时金额 / 笔数')">
              <template #default="{ row: t }">
                <div class="num" style="white-space: nowrap">
                  <ElTooltip :content="exactTip(t.overdueAmount, t.currency)" :disabled="!exactTip(t.overdueAmount, t.currency)">
                    <strong>{{ formatSummaryMoney(t.overdueAmount, t.currency) }}</strong>
                  </ElTooltip>
                  <ElTag type="warning" effect="light" size="small" style="margin-left: 6px">{{ tr('{0} 笔', t.requestCount) }}</ElTag>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('最早请求与节点')">
              <template #default="{ row: t }">
                <ElTooltip v-if="t.oldestRequestId && hasPerm('audit')" :content="tr('点击跳转到全链路诊断排查该请求')">
                  <button
                    class="link-btn mono"
                    type="button"
                    @click="emit('inspect-trace', t.oldestRequestId, alertContext({ ...t, time: t.oldestAt }))"
                  >
                    {{ t.oldestRequestId }}
                  </button>
                </ElTooltip>
                <span v-else>{{ t.oldestRequestId || '—' }}</span>
                <div style="font-size: 12px; color: var(--text-muted); white-space: nowrap; margin-top: 2px">
                  <ElTooltip v-if="t.oldestGatewayInstance && hasPerm('audit')" :content="tr('查看该节点的集群监控与负载')">
                    <button
                      class="link-btn mono"
                      style="font-size: 11.5px"
                      type="button"
                      @click="emit('navigate', 'cluster')"
                    >
                      {{ t.oldestGatewayInstance }}
                    </button>
                  </ElTooltip>
                  <span v-else>{{ t.oldestGatewayInstance || '—' }}</span>
                  · {{ formatBillingStatus(t.oldestSaleStatus) }}
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('等待时长')">
              <template #default="{ row: t }">
                <div class="num" style="white-space: nowrap">{{ tr('{0} 分钟', Math.round((t.oldestAgeSeconds || 0) / 60)) }}</div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </section>

      <section class="card">
        <div class="card-header">
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <ServerCrash :size="15" style="color: var(--danger)" />
            <span>{{ tr('账务日志上报停滞节点') }}</span>
            <ContextTip
              tone="warn"
              :title="tr('上报停滞意味着什么？')"
              :summary="tr('Gateway 与 Protocol 先落盘 JSONL 再异步直传 Control 账务。节点积压持续增长说明到 Control 的连接异常或该 Pod 负载过高，应立即查看节点监控与告警流水。')"
            />
          </h2>
          <div style="display: flex; align-items: center; gap: 6px">
            <ElTag type="info" effect="light" size="small">{{ tr('阈值 {0}s', alerts?.reportStallAfterSeconds ?? '—') }}</ElTag>
            <ElButton v-if="canReadAlerts" class="btn btn-sm" @click="emit('navigate', 'alerts')">{{ tr('看告警') }}</ElButton>
          </div>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="alerts?.stalledReporters || []" :row-key="s => `${s.role}-${s.instance}`"
            :empty-text="!alerts ? tr('加载中…') : tr('所有 Gateway / Protocol 节点账务上报正常。')">
            <ElTableColumn :label="tr('服务角色 / 实例')">
              <template #default="{ row: s }">
                <div style="white-space: nowrap">
                  <ElTag type="primary" effect="light" size="small">{{ s.role }}</ElTag>
                  <ElTooltip v-if="hasPerm('audit')" :content="tr('前往节点与 JVM 监控查看该实例')">
                    <button class="link-btn mono" style="margin-left: 6px" type="button" @click="emit('navigate', 'cluster')">
                      {{ s.instance }}
                    </button>
                  </ElTooltip>
                  <span v-else>{{ s.instance }}</span>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('积压字节')">
              <template #default="{ row: s }">
                <div class="num" style="white-space: nowrap">{{ Number(s.knownPendingBytes || 0).toLocaleString(locale) }} B</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('文件段')">
              <template #default="{ row: s }">
                <div class="num" style="white-space: nowrap">{{ s.stalledSegments }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('停滞时长')">
              <template #default="{ row: s }">
                <div class="num" style="color: var(--danger); font-weight: 600; white-space: nowrap">{{ tr('{0} 分钟', Math.round((s.stalledSeconds || 0) / 60)) }}</div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </section>
    </div>

    <section v-if="canReadAlerts && !showOperations" class="card" style="margin-top: 16px">
      <div class="card-header">
        <h2>{{ tr('近期告警记录') }}</h2>
        <ElButton size="small" @click="emit('navigate', 'alerts', { tab: 'rules' })">{{ tr('管理告警规则') }}</ElButton>
      </div>
      <div class="dash-table-wrap">
        <ElTable :data="alertHistory" size="small" style="width: 100%" :empty-text="tr('近期无告警记录，系统运行正常。')">
          <ElTableColumn :label="tr('时间')" width="150">
            <template #default="{ row }">
              <span class="num">{{ fmtTime(row.time) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('级别')" width="84">
            <template #default="{ row }">
              <ElTag :type="row.severity === 'danger' ? 'danger' : row.severity === 'warn' ? 'warning' : 'primary'" effect="light" size="small">
                {{ row.severity === 'danger' ? tr('高危') : row.severity === 'warn' ? tr('预警') : tr('测试') }}
              </ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('规则')" min-width="150" prop="ruleName" show-overflow-tooltip />
          <ElTableColumn :label="tr('摘要')" min-width="240" prop="summary" show-overflow-tooltip />
          <ElTableColumn :label="tr('操作')" width="100">
            <template #default="{ row }">
              <ElButton
                size="small"
                text
                type="primary"
                @click="alertContext(row).requestId ? emit('inspect-trace', alertContext(row).requestId, alertContext(row)) : emit('navigate', 'alerts')"
              >
                {{ tr('查看详情') }}
              </ElButton>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
    </section>

    <section v-if="showOperations" class="card" style="margin-top: 16px">
      <div class="card-header">
        <h2>{{ tr('待核账单快照（最近 {0} 条）', pending?.items.length ?? '—') }}</h2>
        <ElButton class="btn btn-sm btn-primary" @click="emit('navigate', 'billing')">{{ tr('打开账务工作台') }}</ElButton>
      </div>
      <div class="table-wrap">
        <ElTable class="zw-table" table-layout="auto" :data="pending?.items || []"
          :empty-text="!pending ? tr('加载中…') : tr('无待核账单。')">
          <ElTableColumn label="Request ID">
            <template #default="{ row: p }">
              <div class="mono" style="font-weight: 500">
                <ElTooltip v-if="hasPerm('audit')" :content="tr('跳转至全链路诊断查看请求明细')">
                  <button class="link-btn mono" type="button" @click="emit('inspect-trace', p.requestId, alertContext({ ...p, time: p.eventTime }))">{{ p.requestId }}</button>
                </ElTooltip>
                <span v-else>{{ p.requestId }}</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn label="Attempt ID">
            <template #default="{ row: p }"><div class="mono">{{ p.attemptId || '—' }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('方向')">
            <template #default="{ row: p }">
              <ElTag type="info" effect="light" size="small">{{ p.side === 'sale' ? tr('对客应收') : p.side === 'purchase' ? tr('采购成本') : p.side }}</ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('待核原因')">
            <template #default="{ row: p }">
              <ElTooltip :content="String(p.status || '')" :disabled="!p.status">
                <ElTag type="warning" effect="light" size="small">{{ formatBillingStatus(p.status) }}</ElTag>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('发生时间')">
            <template #default="{ row: p }"><div class="num">{{ fmtTime(p.eventTime) }}</div></template>
          </ElTableColumn>
        </ElTable>
      </div>
    </section>
  </div>
</template>

<style scoped>
.kpi-link.el-button { font: inherit; padding: 0; white-space: normal; text-align: left; }
.b2b .money { order: -1; }
.kpi-grid.internal, .kpi-grid.solo { grid-template-columns: repeat(auto-fit, minmax(min(100%, 220px), 1fr)); }
.b2c .traffic, .b2c .pending { order: 1; }
.dash-alert { margin-bottom: 14px; }
.dash-alert-inline { display: inline-flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.kpi-card { min-width: 0; overflow-wrap: anywhere; }
.kpi-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 5px 10px; margin-top: 8px; }
@media (min-width: 1121px) { .kpi-grid.b2c { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
.dash-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.25fr) minmax(0, 1fr);
  gap: 16px;
}
.dash-reports {
  margin-top: 16px;
}
.dash-table-wrap {
  padding: 0 4px 4px;
}
.dash-table-wrap :deep(.el-button.is-text) {
  padding-inline: 0;
}
@media (max-width: 960px) {
  .dash-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
