<script setup>
import { locale, tr } from '../i18n/index.js'
import { computed, onMounted, ref, watch } from 'vue'
import {
  Activity,
  AlertTriangle,
  ArrowRight,
  Clock,
  RefreshCw,
  ServerCrash,
  ShieldAlert,
  TrendingUp,
  Users,
  Wallet,
} from 'lucide-vue-next'
import StorefrontReadiness from '../components/StorefrontReadiness.vue'
import SitePresetChooser from '../components/navigation/SitePresetChooser.vue'
import { sitePresets } from '../utils/navigation.js'
import { alertContext } from '../utils/routeContext.js'
import ContextTip from '../components/ContextTip.vue'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import { formatBillingStatus, formatExactDecimal, formatPctRatio, formatSummaryMoney, isUnknownSentinel } from '../utils/format.js'

defineProps({ later: Boolean })
const emit = defineEmits(['navigate', 'inspect-trace', 'toast', 'later', 'features'])

const loading = ref(false)
const summary = ref({ supported: true, data: null })
const alerts = ref(null)
const pending = ref(null)
const users = ref(null)
const orders = ref(null)
const paid = ref(null)
const severe = ref(null)
const canReadBilling = computed(() => hasAnyPerm(['audit', 'finance']))
const canReadAlerts = computed(() => hasAnyPerm(['audit', 'operations']))
const retail = computed(() => adminSession.sitePreset === 'b2c')
const business = computed(() => adminSession.sitePreset === 'b2b')
const internal = computed(() => adminSession.sitePreset === 'internal')
const hasRetailUsers = computed(() => retail.value && hasPerm('accounts'))
const hasMetrics = computed(() => canReadBilling.value || canReadAlerts.value || hasRetailUsers.value)
const scenario = computed(() => sitePresets().find(p => p.id === adminSession.sitePreset))
const errors = ref([])
const totals = computed(() => summary.value.data?.traffic?.summary)
const reportWindow = computed(() => ({ from: summary.value.data?.from, to: summary.value.data?.to }))
let revision = 0

async function load() {
  const current = ++revision
  loading.value = true
  errors.value = []
  summary.value = { supported: true, data: null }
  alerts.value = null
  pending.value = null
  users.value = orders.value = paid.value = severe.value = null
  const jobs = []
  function read(target, request) {
    jobs.push(request.then(value => {
      if (current === revision) target.value = value
    }).catch(e => {
      if (current === revision) errors.value.push(e.message)
    }))
  }
  if (hasPerm('audit')) read(summary, controlApi.getDashboardSummary())
  if (canReadBilling.value) {
    read(alerts, controlApi.getBillingAlerts())
    read(pending, controlApi.getBillingOpsPage('pending', 1, 8))
  }
  if (canReadAlerts.value) {
    read(severe, controlApi.getAlertsData().then(data => data.history?.filter(item => item.severity === 'danger').length))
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

onMounted(load)
watch([() => adminSession.mode, () => adminSession.sitePreset, () => adminSession.permissions.join(','), locale], load)
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ tr('运营总览与告警') }}</h1>
        <p v-if="scenario">{{ scenario.label }} · {{ scenario.note }}</p>
        <p v-else>{{ tr('按当前权限查看关键指标和告警。') }}</p>
      </div>
      <button v-if="hasMetrics" class="btn" type="button" @click="load" :disabled="loading">
        <RefreshCw :size="14" />
        <span>{{ loading ? tr('刷新中…') : tr('刷新态势') }}</span>
      </button>
    </div>

    <div v-if="errors.length" class="alert alert-warn" role="alert">{{ errors.join(tr('。')) }}</div>
    <div v-if="severe || (canReadAlerts && !canReadBilling)" class="alert" :class="severe ? 'alert-warn' : 'alert-info'">
      <span v-if="severe">{{ tr('近期告警记录中有 {0} 条高危通知。', severe) }}</span>
      <button type="button" class="link-btn" @click="emit('navigate', 'alerts')">{{ tr('查看告警') }}</button>
    </div>
    <SitePresetChooser v-if="!adminSession.sitePreset && hasPerm('operations') && !later" welcome
      @later="emit('later')" @toast="(...args) => emit('toast', ...args)" />
    <slot />
    <div v-if="!hasMetrics" class="alert alert-info">
      {{ tr('当前账号无权查看全站指标，可从全部功能进入已授权的页面。') }}
      <button type="button" class="link-btn" @click="emit('features')">{{ tr('全部功能') }}</button>
    </div>
    <StorefrontReadiness v-if="hasPerm('audit')" :key="adminSession.mode" @navigate="(...args) => emit('navigate', ...args)" />
    <div v-if="canReadBilling || hasRetailUsers" class="kpi-grid" :class="adminSession.sitePreset">
      <div v-if="hasRetailUsers" class="kpi-card">
        <div class="kpi-label">{{ tr('门户用户数') }}<Users :size="15" /></div>
        <div class="kpi-value num">{{ users?.toLocaleString(locale) ?? '—' }}</div>
        <button class="link-btn" type="button" @click="emit('navigate', 'accounts')">{{ tr('租户与团队') }}</button>
      </div>
      <div v-if="retail && hasPerm('finance')" class="kpi-card">
        <div class="kpi-label">{{ tr('已支付 / 全部充值订单') }}<Wallet :size="15" /></div>
        <div class="kpi-value num">{{ paid ?? '—' }} / {{ orders ?? '—' }}</div>
        <button class="link-btn" type="button" @click="emit('navigate', 'billing', { tab: 'rechargeOrders' })">{{ tr('查看充值订单') }}</button>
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
          <button type="button" class="link-btn" @click="emit('navigate', 'analytics', reportWindow)">{{ business ? tr('按客户查看用量') : tr('按团队查看用量') }}</button>
          <button v-if="internal" type="button" class="link-btn" @click="emit('navigate', 'cluster')">{{ tr('查看服务健康') }}</button>
        </div>
      </div>

      <div v-if="hasPerm('audit')" class="kpi-card money">
        <div class="kpi-label">
          <span>{{ tr('24h 营收 / 采购') }}</span>
          <TrendingUp :size="15" style="color: var(--ok)" />
        </div>
        <template v-if="totals">
          <template v-if="summary.data.amounts?.length">
            <template v-for="amount in summary.data.amounts" :key="amount.currency">
              <div class="kpi-value num" :title="formatExactDecimal(amount.revenue, amount.currency)">{{ formatSummaryMoney(amount.revenue, amount.currency, { sentinelUnknown: false }) }}</div>
              <div class="kpi-sub num">
                {{ tr('采购') }} <span :title="formatExactDecimal(amount.cost, amount.currency)">{{ formatSummaryMoney(amount.cost, amount.currency, { sentinelUnknown: false }) }}</span>
                {{ tr('· 毛利率 {0}', amount.grossMarginRate == null ? '—' : `${(amount.grossMarginRate * 100).toFixed(1)}%`) }}
              </div>
            </template>
          </template>
          <template v-else>
            <div class="kpi-value num" :title="formatExactDecimal('0', 'CNY')">{{ formatSummaryMoney('0') }}</div>
            <div class="kpi-sub">{{ tr('近 24h 暂无已出账营收与采购') }}</div>
          </template>
        </template>
        <div v-else class="kpi-value num" :title="formatExactDecimal(summary.data?.revenue24h, 'CNY')">{{ formatSummaryMoney(summary.data?.revenue24h, 'CNY', { sentinelUnknown: false }) }}</div>
        <div v-if="!totals" class="kpi-sub num">
          <template v-if="summary.data">
            {{ tr('采购') }} <span :title="formatExactDecimal(summary.data.purchaseCost24h, 'CNY')">{{ formatSummaryMoney(summary.data.purchaseCost24h, 'CNY', { sentinelUnknown: false }) }}</span>
            {{ tr('· 毛利率 {0}', summary.data.grossMarginRate == null ? '—' : `${(summary.data.grossMarginRate * 100).toFixed(1)}%`) }}
          </template>
          <template v-else>{{ tr('实时模式可前往账务模块按账期查核') }}</template>
        </div>
        <div v-if="business" class="kpi-actions">
          <button type="button" class="link-btn" @click="emit('navigate', 'cost', reportWindow)">{{ tr('核对毛利') }}</button>
        </div>
      </div>

      <div v-if="canReadBilling" class="kpi-card pending">
        <div class="kpi-label">
          <span>{{ tr('待核账单队列') }}</span>
          <Clock :size="15" :style="{ color: pending == null ? 'var(--text-muted)' : pending.total ? 'var(--warn)' : 'var(--ok)' }" />
        </div>
        <div class="kpi-value num">{{ pending?.total ?? '—' }}</div>
        <div class="kpi-sub">
          <button class="btn btn-sm btn-ghost" style="padding: 0; height: auto" type="button" @click="emit('navigate', 'billing')">
            <span>{{ tr('前往处理待核账单') }}</span>
            <ArrowRight :size="13" />
          </button>
        </div>
      </div>

      <div v-if="canReadBilling" class="kpi-card">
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

    <div v-if="canReadBilling" class="dash-grid">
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
          <button class="btn btn-sm" type="button" @click="emit('navigate', 'billing')">{{ tr('前往处理冻结') }}</button>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>{{ tr('团队') }}</th>
                <th>{{ tr('超时金额 / 笔数') }}</th>
                <th>{{ tr('最早请求与节点') }}</th>
                <th>{{ tr('等待时长') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="t in alerts?.frozenTeams || []" :key="t.teamId">
                <td style="white-space: nowrap">
                  <div style="font-weight: 600">{{ t.teamName }}</div>
                  <div class="mono" style="color: var(--text-muted); font-size: 12px">…{{ t.teamId.slice(-8) }}</div>
                </td>
                <td class="num" style="white-space: nowrap">
                  <strong :title="isUnknownSentinel(t.overdueAmount) ? '—' : formatExactDecimal(t.overdueAmount, t.currency)">{{ formatSummaryMoney(t.overdueAmount, t.currency) }}</strong>
                  <span class="badge badge-warn" style="margin-left: 6px">{{ tr('{0} 笔', t.requestCount) }}</span>
                </td>
                <td>
                  <button
                    v-if="t.oldestRequestId && hasPerm('audit')"
                    class="link-btn mono"
                    type="button"
                    :title="tr('点击跳转到全链路诊断排查该请求')"
                    @click="emit('inspect-trace', t.oldestRequestId, alertContext({ ...t, time: t.oldestAt }))"
                  >
                    {{ t.oldestRequestId }}
                  </button>
                  <span v-else>{{ t.oldestRequestId || '—' }}</span>
                  <div style="font-size: 12px; color: var(--text-muted); white-space: nowrap; margin-top: 2px">
                    <button
                      v-if="t.oldestGatewayInstance && hasPerm('audit')"
                      class="link-btn mono"
                      style="font-size: 11.5px"
                      type="button"
                      :title="tr('查看该节点的集群监控与负载')"
                      @click="emit('navigate', 'cluster')"
                    >
                      {{ t.oldestGatewayInstance }}
                    </button>
                    <span v-else>{{ t.oldestGatewayInstance || '—' }}</span>
                    · {{ formatBillingStatus(t.oldestSaleStatus) }}
                  </div>
                </td>
                <td class="num" style="white-space: nowrap">{{ tr('{0} 分钟', Math.round((t.oldestAgeSeconds || 0) / 60)) }}</td>
              </tr>
              <tr v-if="alerts && !alerts.frozenTeams.length">
                <td colspan="4" class="empty-state">{{ tr('当前无超时冻结告警。') }}</td>
              </tr>
            </tbody>
          </table>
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
            <span class="badge">{{ tr('阈值 {0}s', alerts?.reportStallAfterSeconds ?? '—') }}</span>
            <button v-if="canReadAlerts" class="btn btn-sm" type="button" @click="emit('navigate', 'alerts')">{{ tr('看告警') }}</button>
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>{{ tr('服务角色 / 实例') }}</th>
                <th>{{ tr('积压字节') }}</th>
                <th>{{ tr('文件段') }}</th>
                <th>{{ tr('停滞时长') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="s in alerts?.stalledReporters || []" :key="`${s.role}-${s.instance}`">
                <td style="white-space: nowrap">
                  <span class="badge badge-info">{{ s.role }}</span>
                  <button v-if="hasPerm('audit')" class="link-btn mono" style="margin-left: 6px" type="button" :title="tr('前往节点与 JVM 监控查看该实例')" @click="emit('navigate', 'cluster')">
                    {{ s.instance }}
                  </button>
                  <span v-else>{{ s.instance }}</span>
                </td>
                <td class="num" style="white-space: nowrap">{{ Number(s.knownPendingBytes || 0).toLocaleString(locale) }} B</td>
                <td class="num" style="white-space: nowrap">{{ s.stalledSegments }}</td>
                <td class="num" style="color: var(--danger); font-weight: 600; white-space: nowrap">{{ tr('{0} 分钟', Math.round((s.stalledSeconds || 0) / 60)) }}</td>
              </tr>
              <tr v-if="alerts && !alerts.stalledReporters.length">
                <td colspan="4" class="empty-state">{{ tr('所有 Gateway / Protocol 节点账务上报正常。') }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </div>

    <section v-if="canReadBilling" class="card" style="margin-top: 16px">
      <div class="card-header">
        <h2>{{ tr('待核账单快照（最近 {0} 条）', pending?.items.length ?? '—') }}</h2>
        <button class="btn btn-sm btn-primary" type="button" @click="emit('navigate', 'billing')">{{ tr('打开账务工作台') }}</button>
      </div>
      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>Request ID</th>
              <th>Attempt ID</th>
              <th>{{ tr('方向') }}</th>
              <th>{{ tr('待核原因') }}</th>
              <th>{{ tr('发生时间') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(p, i) in pending?.items || []" :key="i">
              <td class="mono" style="font-weight: 500">
                <button v-if="hasPerm('audit')" class="link-btn mono" type="button" :title="tr('跳转至全链路诊断查看请求明细')" @click="emit('inspect-trace', p.requestId, alertContext({ ...p, time: p.eventTime }))">{{ p.requestId }}</button>
                <span v-else>{{ p.requestId }}</span>
              </td>
              <td class="mono">{{ p.attemptId || '—' }}</td>
              <td><span class="badge">{{ p.side === 'sale' ? tr('对客应收') : p.side === 'purchase' ? tr('采购成本') : p.side }}</span></td>
              <td>
                <span class="badge badge-warn" :title="p.status">{{ formatBillingStatus(p.status) }}</span>
              </td>
              <td class="num">{{ fmtTime(p.eventTime) }}</td>
            </tr>
            <tr v-if="pending && !pending.items.length">
              <td colspan="5" class="empty-state">{{ tr('无待核账单。') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
  </div>
</template>

<style scoped>
.b2b .money { order: -1; }
.internal .pending { order: 1; }
.b2c .traffic, .b2c .pending { order: 1; }
.alert { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin-bottom: 14px; }
.kpi-card { min-width: 0; overflow-wrap: anywhere; }
.kpi-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 5px 10px; margin-top: 8px; }
@media (min-width: 1121px) { .kpi-grid.b2c { grid-template-columns: repeat(3, minmax(0, 1fr)); } }
.dash-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.25fr) minmax(0, 1fr);
  gap: 16px;
}
@media (max-width: 960px) {
  .dash-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
