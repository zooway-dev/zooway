<script setup>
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
} from 'lucide-vue-next'
import StorefrontReadiness from '../components/StorefrontReadiness.vue'
import { alertContext } from '../utils/routeContext.js'
import ContextTip from '../components/ContextTip.vue'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { formatBillingStatus, formatExactDecimal, formatPctRatio, formatSummaryMoney, isUnknownSentinel } from '../utils/format.js'

const emit = defineEmits(['navigate', 'inspect-trace', 'toast'])

const loading = ref(false)
const summary = ref({ supported: true, data: null })
const alerts = ref(null)
const pending = ref(null)
const errors = ref([])
const totals = computed(() => summary.value.data?.traffic?.summary)
let revision = 0

async function load() {
  const current = ++revision
  loading.value = true
  errors.value = []
  summary.value = { supported: true, data: null }
  alerts.value = null
  pending.value = null
  const [sum, al, pend] = await Promise.allSettled([
    controlApi.getDashboardSummary(), controlApi.getBillingAlerts(), controlApi.getBillingOpsPage('pending', 1, 8),
  ])
  if (current !== revision) return
  if (sum.status === 'fulfilled') summary.value = sum.value
  if (al.status === 'fulfilled') alerts.value = al.value
  if (pend.status === 'fulfilled') pending.value = pend.value
  for (const result of [sum, al, pend]) {
    if (result.status === 'rejected') errors.value.push(result.reason.message)
  }
  loading.value = false
}

onMounted(load)
watch(() => adminSession.mode, load)
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>运营总览与告警</h1>
        <p>实时关注平台调用态势、营收毛利、预付超时冻结以及多 Pod 账务上报健康状态。</p>
      </div>
      <button class="btn" type="button" @click="load" :disabled="loading">
        <RefreshCw :size="14" />
        <span>{{ loading ? '刷新中…' : '刷新态势' }}</span>
      </button>
    </div>

    <div v-if="errors.length" class="alert alert-warn" role="alert">{{ errors.join('。') }}</div>
    <StorefrontReadiness v-if="hasPerm('audit')" :key="adminSession.mode" @navigate="(...args) => emit('navigate', ...args)" />
    <div class="kpi-grid">
      <div class="kpi-card">
        <div class="kpi-label">
          <span>24h 请求量</span>
          <Activity :size="15" style="color: var(--accent)" />
        </div>
        <div class="kpi-value num">
          <template v-if="summary.data">{{ Number(totals?.totalRequests ?? summary.data.requests24h).toLocaleString('zh-CN') }}</template>
          <template v-else>—</template>
        </div>
        <div class="kpi-sub num">
          <template v-if="totals">成功率 {{ formatPctRatio(totals.successRate, '—', 2) }} · 在线 Gateway {{ summary.data.quotaReportingGateways.length }} 个</template>
          <template v-else-if="summary.data">成功率 {{ formatPctRatio(summary.data.successRate, '—', 2) }} · 在线 Gateway {{ summary.data.onlineGateways?.length || 0 }} 个</template>
          <template v-else>待接入 /admin/dashboard/summary</template>
        </div>
      </div>

      <div class="kpi-card">
        <div class="kpi-label">
          <span>24h 营收 / 采购</span>
          <TrendingUp :size="15" style="color: var(--ok)" />
        </div>
        <template v-if="totals">
          <template v-if="summary.data.amounts?.length">
            <template v-for="amount in summary.data.amounts" :key="amount.currency">
              <div class="kpi-value num" :title="formatExactDecimal(amount.revenue, amount.currency)">{{ formatSummaryMoney(amount.revenue, amount.currency, { sentinelUnknown: false }) }}</div>
              <div class="kpi-sub num">
                采购 <span :title="formatExactDecimal(amount.cost, amount.currency)">{{ formatSummaryMoney(amount.cost, amount.currency, { sentinelUnknown: false }) }}</span>
                · 毛利率 {{ amount.grossMarginRate == null ? '—' : `${(amount.grossMarginRate * 100).toFixed(1)}%` }}
              </div>
            </template>
          </template>
          <template v-else>
            <div class="kpi-value num" :title="formatExactDecimal('0', 'CNY')">{{ formatSummaryMoney('0') }}</div>
            <div class="kpi-sub">近 24h 暂无已出账营收与采购</div>
          </template>
        </template>
        <div v-else class="kpi-value num" :title="formatExactDecimal(summary.data?.revenue24h, 'CNY')">{{ formatSummaryMoney(summary.data?.revenue24h, 'CNY', { sentinelUnknown: false }) }}</div>
        <div v-if="!totals" class="kpi-sub num">
          <template v-if="summary.data">
            采购 <span :title="formatExactDecimal(summary.data.purchaseCost24h, 'CNY')">{{ formatSummaryMoney(summary.data.purchaseCost24h, 'CNY', { sentinelUnknown: false }) }}</span>
            · 毛利率 {{ summary.data.grossMarginRate == null ? '—' : `${(summary.data.grossMarginRate * 100).toFixed(1)}%` }}
          </template>
          <template v-else>实时模式可前往账务模块按账期查核</template>
        </div>
      </div>

      <div class="kpi-card">
        <div class="kpi-label">
          <span>待核账单队列</span>
          <Clock :size="15" :style="{ color: pending == null ? 'var(--text-muted)' : pending.total ? 'var(--warn)' : 'var(--ok)' }" />
        </div>
        <div class="kpi-value num">{{ pending?.total ?? '—' }}</div>
        <div class="kpi-sub">
          <button class="btn btn-sm btn-ghost" style="padding: 0; height: auto" type="button" @click="emit('navigate', 'billing')">
            <span>前往处理待核账单</span>
            <ArrowRight :size="13" />
          </button>
        </div>
      </div>

      <div class="kpi-card">
        <div class="kpi-label">
          <span>超时冻结 / 上报滞后</span>
          <ShieldAlert :size="15" :style="{ color: ((alerts?.frozenTeams?.length || 0) + (alerts?.stalledReporters?.length || 0)) ? 'var(--danger)' : 'var(--ok)' }" />
        </div>
        <div class="kpi-value num" :style="{ color: ((alerts?.frozenTeams?.length || 0) + (alerts?.stalledReporters?.length || 0)) ? 'var(--danger)' : 'var(--ok)' }">
          {{ alerts ? (alerts.frozenTeams[0]?.affectedTeams ?? alerts.frozenTeams.length) : '—' }} / {{ alerts ? (alerts.stalledReporters[0]?.affectedReporters ?? alerts.stalledReporters.length) : '—' }}
        </div>
        <div class="kpi-sub num">检测于 {{ fmtTime(alerts?.checkedAt) }}</div>
      </div>
    </div>

    <div class="dash-grid">
      <section class="card">
        <div class="card-header">
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <AlertTriangle :size="15" style="color: var(--warn)" />
            <span>超时预扣冻结团队</span>
            <ContextTip
              tone="warn"
              title="什么是超时预扣冻结？"
              summary="预付团队请求出站前会按上限临时冻结余额；正常完结自动多退少不补。若因节点异常重启、长流断连或异步任务未回传终态导致长时间未结清，系统不会自动解冻，需人工核查。"
            />
          </h2>
          <button class="btn btn-sm" type="button" @click="emit('navigate', 'billing')">前往处理冻结</button>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>团队</th>
                <th>超时金额 / 笔数</th>
                <th>最早请求与节点</th>
                <th>等待时长</th>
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
                  <span class="badge badge-warn" style="margin-left: 6px">{{ t.requestCount }} 笔</span>
                </td>
                <td>
                  <button
                    v-if="t.oldestRequestId"
                    class="link-btn mono"
                    type="button"
                    title="点击跳转到全链路诊断排查该请求"
                    @click="emit('inspect-trace', t.oldestRequestId, alertContext({ ...t, time: t.oldestAt }))"
                  >
                    {{ t.oldestRequestId }}
                  </button>
                  <div style="font-size: 12px; color: var(--text-muted); white-space: nowrap; margin-top: 2px">
                    <button
                      v-if="t.oldestGatewayInstance"
                      class="link-btn mono"
                      style="font-size: 11.5px"
                      type="button"
                      title="查看该节点的集群监控与负载"
                      @click="emit('navigate', 'cluster')"
                    >
                      {{ t.oldestGatewayInstance }}
                    </button>
                    <span v-else>—</span>
                    · {{ formatBillingStatus(t.oldestSaleStatus) }}
                  </div>
                </td>
                <td class="num" style="white-space: nowrap">{{ Math.round((t.oldestAgeSeconds || 0) / 60) }} 分钟</td>
              </tr>
              <tr v-if="alerts && !alerts.frozenTeams.length">
                <td colspan="4" class="empty-state">当前无超时冻结告警。</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <section class="card">
        <div class="card-header">
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <ServerCrash :size="15" style="color: var(--danger)" />
            <span>账务日志上报停滞节点</span>
            <ContextTip
              tone="warn"
              title="上报停滞意味着什么？"
              summary="Gateway 与 Protocol 先落盘 JSONL 再异步直传 Control 账务。节点积压持续增长说明到 Control 的连接异常或该 Pod 负载过高，应立即查看节点监控与告警流水。"
            />
          </h2>
          <div style="display: flex; align-items: center; gap: 6px">
            <span class="badge">阈值 {{ alerts?.reportStallAfterSeconds ?? '—' }}s</span>
            <button class="btn btn-sm" type="button" @click="emit('navigate', 'alerts')">看告警</button>
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>服务角色 / 实例</th>
                <th>积压字节</th>
                <th>文件段</th>
                <th>停滞时长</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="s in alerts?.stalledReporters || []" :key="`${s.role}-${s.instance}`">
                <td style="white-space: nowrap">
                  <span class="badge badge-info">{{ s.role }}</span>
                  <button class="link-btn mono" style="margin-left: 6px" type="button" title="前往节点与 JVM 监控查看该实例" @click="emit('navigate', 'cluster')">
                    {{ s.instance }}
                  </button>
                </td>
                <td class="num" style="white-space: nowrap">{{ Number(s.knownPendingBytes || 0).toLocaleString('zh-CN') }} B</td>
                <td class="num" style="white-space: nowrap">{{ s.stalledSegments }}</td>
                <td class="num" style="color: var(--danger); font-weight: 600; white-space: nowrap">{{ Math.round((s.stalledSeconds || 0) / 60) }} 分钟</td>
              </tr>
              <tr v-if="alerts && !alerts.stalledReporters.length">
                <td colspan="4" class="empty-state">所有 Gateway / Protocol 节点账务上报正常。</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </div>

    <section class="card" style="margin-top: 16px">
      <div class="card-header">
        <h2>待核账单快照（最近 {{ pending?.items.length ?? '—' }} 条）</h2>
        <button class="btn btn-sm btn-primary" type="button" @click="emit('navigate', 'billing')">打开账务工作台</button>
      </div>
      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>Request ID</th>
              <th>Attempt ID</th>
              <th>方向</th>
              <th>待核原因</th>
              <th>发生时间</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(p, i) in pending?.items || []" :key="i">
              <td class="mono" style="font-weight: 500">
                <button class="link-btn mono" type="button" title="跳转至全链路诊断查看请求明细" @click="emit('inspect-trace', p.requestId, alertContext({ ...p, time: p.eventTime }))">{{ p.requestId }}</button>
              </td>
              <td class="mono">{{ p.attemptId || '—' }}</td>
              <td><span class="badge">{{ p.side === 'sale' ? '对客应收' : p.side === 'purchase' ? '采购成本' : p.side }}</span></td>
              <td>
                <span class="badge badge-warn" :title="p.status">{{ formatBillingStatus(p.status) }}</span>
              </td>
              <td class="num">{{ fmtTime(p.eventTime) }}</td>
            </tr>
            <tr v-if="pending && !pending.items.length">
              <td colspan="5" class="empty-state">无待核账单。</td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
  </div>
</template>

<style scoped>
.dash-grid {
  display: grid;
  grid-template-columns: 1.25fr 1fr;
  gap: 16px;
}
@media (max-width: 960px) {
  .dash-grid { grid-template-columns: 1fr; }
}
</style>
