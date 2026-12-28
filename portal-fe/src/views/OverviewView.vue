<script setup>
import { ElButton, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import { tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  ArrowUpRight,
  BarChart3,
  Cpu,
  RefreshCw,
  TrendingUp,
  Wallet,
  Zap,
} from 'lucide-vue-next'
import { formatInt, portalApi, session } from '../api/client.js'
import {
  buildDayWindow, defaultDayRange, formatChargeMoney, formatDateInput, formatDiscountLabel,
  formatExactDecimal, formatSummaryMoney, isExactZero, isUnknownSentinel,
} from '../utils/format.js'
import FirstRequestPanel from '../components/FirstRequestPanel.vue'

const panel = ref(null)
const keyCount = ref(null)
const props = defineProps({
  team: { type: Object, required: true },
  guide: Object,
  continueSoftware: Object,
})
const emit = defineEmits(['navigate', 'open-playground', 'toast', 'recharge', 'handled'])

const loading = ref(false)
const wallet = ref(null)
const statement = ref(null)
const hoveredDay = ref(null)
const primaryTotal = computed(() => statement.value?.totals?.find(t => t.currency === wallet.value?.currency) || statement.value?.totals?.[0] || null)
const totalRequests = computed(() => (statement.value?.statuses || []).reduce((s, r) => s + Number(r.requests || 0), 0))
// A priced amount on its own is not proof of a wallet debit on older servers.
const settlementRows = computed(() => statement.value?.settlements ??
  (statement.value?.totals || []).map(row => ({ kind: 'priced', currency: row.currency, amount: row.exact })))
const amounts = computed(() => settlementRows.value.filter(row => row.kind !== 'pending' && row.amount != null))
const pending = computed(() => settlementRows.value.filter(row => row.kind === 'pending'))
const corrections = computed(() => (statement.value?.totals || []).filter(row => row.adjustments != null && !isExactZero(row.adjustments)))
const settlementLabels = {
  get debited() { return tr('预付实扣') },
  get receivable() { return tr('后付应收') },
  get free() { return tr('免费') },
  get priced() { return tr('已计价') },
}
const walletCurrency = computed(() => wallet.value?.currency || 'CNY')
const creditCurrency = computed(() => wallet.value?.creditCurrency || 'CNY')
const trendCurrency = computed(() => primaryTotal.value?.currency || wallet.value?.currency || 'CNY')
const trend = computed(() => (statement.value?.dailyTrend || []).filter(d => d.amount != null && (d.currency === trendCurrency.value || session.mode === 'demo')))
const topModels = computed(() => (statement.value?.topModels || []).filter(m => m.amount != null && (m.currency === trendCurrency.value || session.mode === 'demo')))
const maxTrendAmount = computed(() => Math.max(1, ...trend.value.map(d => Number(d.amount || 0))))

function trendDay(day) {
  if (!day) return '—'
  // 日期或演示数据中的月日已经是日历标签，仅时间戳需要按会话时区换日。
  if (day.length === 5 || day.length === 10) return day.slice(-5)
  const date = new Date(day)
  return Number.isFinite(date.getTime()) ? formatDateInput(date, session.timeZone || 'Asia/Shanghai').slice(-5) : '—'
}

const avgCacheHit = computed(() => {
  if (session.mode !== 'demo') {
    const samples = (statement.value?.dailyTrend || []).filter(
      d => d.inputTokens != null && d.cacheHitTokens != null && Number(d.inputTokens) >= 0 && Number(d.cacheHitTokens) >= 0,
    )
    const inputs = samples.reduce((sum, d) => sum + Number(d.inputTokens), 0)
    return inputs > 0 ? `${(100 * samples.reduce((sum, d) => sum + Number(d.cacheHitTokens), 0) / inputs).toFixed(1)}%` : null
  }
  const valid = trend.value.filter(d => d.cacheHitRate != null && Number(d.cacheHitRate) >= 0)
  if (!valid.length) return null
  const avg = valid.reduce((s, d) => s + Number(d.cacheHitRate || 0), 0) / valid.length
  return `${(avg * 100).toFixed(1)}%`
})

let loadRevision = 0
async function load() {
  const revision = ++loadRevision
  hoveredDay.value = null
  loading.value = true
  try {
    const tz = session.timeZone || 'Asia/Shanghai'
    const range = defaultDayRange(7, tz)
    const win = buildDayWindow(range.startDate, range.endDate, tz)
    const [w, st] = await Promise.all([
      props.team.internalUse ? null : portalApi.getWallet(props.team.id).catch(() => null),
      portalApi.getBillingStatement(props.team.id, win.from, win.to).catch(() => {
        if (revision === loadRevision) emit('toast', tr('费用与用量暂时无法加载，请刷新重试。'), 'warn')
        return null
      }),
    ])
    if (revision !== loadRevision) return
    wallet.value = w
    statement.value = st
  } finally {
    if (revision === loadRevision) loading.value = false
  }
}

async function refresh() {
  if (loading.value) return
  loading.value = true
  const revision = loadRevision
  const models = props.team.models
  portalApi.getModelApiBase().catch(() => {})
  try {
    await portalApi.fetchMe()
  } catch {
    if (revision === loadRevision) emit('toast', tr('暂时无法刷新团队授权，请稍后重试。'), 'warn')
  }
  if (revision !== loadRevision) return
  // New grants also trigger the panel's team watcher.
  if (props.team.models === models) panel.value?.load()
  load()
}

onMounted(load)
onBeforeUnmount(() => { loadRevision++ })
watch([() => props.team.id, () => props.team.internalUse, () => session.mode, () => session.user?.id], () => {
  statement.value = null
  wallet.value = null
  keyCount.value = null
  load()
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ team.name }}</h1>
        <p v-if="team.internalUse || (!team.personal && team.pricingGroup)" class="u-actions-group">
          <span v-if="team.internalUse">{{ tr('用量计入内部部门，不向成员收费。') }}</span>
          <ElTag size="small" type="info" v-else-if="!team.personal && team.pricingGroup"> {{ tr('客户组 {0}', [team.pricingGroup]) }}<template v-if="formatDiscountLabel(team.discount)"> {{ tr('· {0} 折', [formatDiscountLabel(team.discount)]) }}</template>
          </ElTag>
        </p>
      </div>
      <div class="u-flex u-wrap u-gap-3">
        <ElButton class="btn" @click="refresh" :disabled="loading" :aria-busy="loading">
          <RefreshCw :size="14" />
          <span>{{ loading ? tr('刷新中…') : tr('刷新') }}</span>
        </ElButton>
        <ElButton class="btn" @click="emit('navigate', 'keys')">
          <span>{{ tr('管理 API Keys') }}</span><ArrowUpRight :size="14" aria-hidden="true" />
        </ElButton>
      </div>
    </div>

    <FirstRequestPanel ref="panel" :team="team" :guide="guide" :wallet="wallet"
      :continue-software="continueSoftware" @handled="emit('handled')"
      @recharge="emit('recharge', { ...$event, reloadWallet: load })"
      @key-count="keyCount = $event" @open-playground="emit('open-playground', $event)"
      @navigate="(view, filters) => emit('navigate', view, filters)" @toast="(message, kind) => emit('toast', message, kind)" />

    <div :class="team.internalUse || !avgCacheHit ? 'kpi-grid-3' : 'kpi-grid'">
      <div v-if="!team.internalUse" class="kpi-card">
        <div class="kpi-label">
          <span>{{ team.billingMode === 'PREPAID' ? tr('可用余额') : tr('授信额度') }}</span>
          <Wallet :size="15" class="u-accent" />
        </div>
        <template v-if="team.billingMode === 'PREPAID'">
          <ElTooltip :content="formatExactDecimal(wallet?.available, walletCurrency)">
            <div class="kpi-value num">
              {{ formatSummaryMoney(wallet?.available, walletCurrency) }}
            </div>
          </ElTooltip>
          <div class="kpi-sub num"> {{ tr('总余额') }} <ElTooltip :content="formatExactDecimal(wallet?.balance, walletCurrency)"><span>{{ formatSummaryMoney(wallet?.balance, walletCurrency) }}</span></ElTooltip> {{ tr('· 临时冻结') }} <ElTooltip :content="formatExactDecimal(wallet?.reserved, walletCurrency)"><span>{{ formatSummaryMoney(wallet?.reserved, walletCurrency) }}</span></ElTooltip>
          </div>
        </template>
        <template v-else-if="wallet?.creditLimit != null && wallet.creditLimit !== ''">
          <ElTooltip :content="isUnknownSentinel(wallet.creditLimit) ? tr('无限制') : formatExactDecimal(wallet.creditLimit, creditCurrency)">
            <div class="kpi-value num">
              {{ isUnknownSentinel(wallet?.creditLimit) ? tr('无限制') : formatSummaryMoney(wallet.creditLimit, creditCurrency) }}
            </div>
          </ElTooltip>
          <ElTooltip :content="formatExactDecimal(wallet?.creditUsed, creditCurrency)"><div class="kpi-sub num">{{ tr('已用授信 {0}', [formatSummaryMoney(wallet?.creditUsed, creditCurrency)]) }}</div></ElTooltip>
        </template>
        <div v-else class="kpi-value num">—</div>
      </div>

      <div v-if="team.internalUse" class="kpi-card">
        <div class="kpi-label">{{ tr('近 7 日请求数') }}</div>
        <div class="kpi-value num">{{ statement ? formatInt(totalRequests) : '—' }}</div>
        <div class="kpi-sub">
          <a href="#/billing" @click.prevent="emit('navigate', 'billing')">{{ tr('用量明细') }}<ArrowUpRight :size="13" /></a>
        </div>
      </div>
      <div v-else class="kpi-card">
        <div class="kpi-label">
          <span>{{ tr('近 7 日消费') }}<template v-if="amounts.length === 1"> · {{ settlementLabels[amounts[0].kind] }}</template></span>
          <TrendingUp :size="15" class="u-ok" />
        </div>
        <div v-for="row in amounts" :key="row.currency + row.kind" :class="amounts.length === 1 ? 'kpi-value num' : 'kpi-sub num'">
          <template v-if="amounts.length > 1">{{ settlementLabels[row.kind] }} {{ row.currency }}&nbsp;</template>
          <ElTooltip :content="formatExactDecimal(row.amount, row.currency)"><strong>{{ formatSummaryMoney(row.amount, row.currency, { sentinelUnknown: false }) }}</strong></ElTooltip>
        </div>
        <div v-if="!amounts.length && !pending.length" class="kpi-value num">—</div>
        <div v-for="row in pending" :key="row.currency" class="kpi-sub">
          <ElTag size="small" type="warning">{{ tr('待核') }} {{ row.currency }} {{ tr('{0} 笔', [formatInt(row.requests)]) }}</ElTag>
        </div>
        <div v-if="statement" class="kpi-sub num">
          {{ tr('{0} 笔', [formatInt(totalRequests)]) }}
          <template v-for="row in corrections" :key="row.currency"> {{ tr('· 调账') }} <ElTooltip :content="formatExactDecimal(row.adjustments, row.currency)"><span>{{ formatSummaryMoney(row.adjustments, row.currency, { sentinelUnknown: false }) }}</span></ElTooltip></template>
        </div>
      </div>

      <div class="kpi-card">
        <div class="kpi-label">
          <span>{{ tr('已授权模型 / Keys') }}</span>
          <Cpu :size="15" class="u-info" />
        </div>
        <div class="kpi-value num">{{ (team.models || []).length }} / {{ keyCount ?? '—' }}</div>
        <div class="kpi-sub">
          <a href="#/models" class="u-inline-row-group" @click.prevent="emit('navigate', 'models')">
            <span>{{ team.internalUse ? tr('查看授权模型') : team.personal ? tr('查看模型价格') : tr('查看签约报价') }}</span>
            <ArrowUpRight :size="13" />
          </a>
        </div>
      </div>

      <div v-if="avgCacheHit" class="kpi-card">
        <div class="kpi-label">
          <span>{{ tr('平均缓存命中率') }}</span>
          <Zap :size="15" class="u-warn" />
        </div>
        <div class="kpi-value num">{{ avgCacheHit }}</div>
        <div class="kpi-sub">{{ tr('近 7 日文本请求加权') }}</div>
      </div>
    </div>

    <div v-if="!team.internalUse && (trend.length || topModels.length)" class="overview-grid">
      <section class="card">
        <div class="card-header">
          <h2><BarChart3 :size="15" class="u-accent" /> {{ tr('近 7 日消费趋势') }}</h2>
          <ElTooltip v-if="hoveredDay" :content="formatExactDecimal(hoveredDay.amount, trendCurrency)">
            <ElTag size="small" type="primary" class="num">
              {{ trendDay(hoveredDay.day) }} · {{ formatSummaryMoney(hoveredDay.amount, trendCurrency, { sentinelUnknown: false }) }}<template v-if="hoveredDay.requests"> {{ tr('· {0} 次', [formatInt(hoveredDay.requests)]) }}</template>
            </ElTag>
          </ElTooltip>
        </div>
        <div class="card-body">
          <div v-if="trend.length" class="css-bars" role="img" :aria-label="tr('近 7 日消费柱状图')" @mouseleave="hoveredDay = null">
            <ElTooltip v-for="item in trend" :key="item.day" :content="formatExactDecimal(item.amount, trendCurrency)">
              <div
              class="cb-col"
              :class="{ active: hoveredDay?.day === item.day, dimmed: hoveredDay && hoveredDay.day !== item.day }"
                @mouseenter="hoveredDay = item"
              >
                <ElTooltip :content="formatExactDecimal(item.amount, trendCurrency)"><div class="cb-val num">{{ formatSummaryMoney(item.amount, trendCurrency, { sentinelUnknown: false }) }}</div></ElTooltip>
                <div class="cb-track">
                  <div
                    class="cb-bar"
                    :style="{ height: Math.max(8, Math.round((item.amount / maxTrendAmount) * 100)) + '%' }"
                  />
                </div>
                <div class="cb-day num">{{ trendDay(item.day) }}</div>
              </div>
            </ElTooltip>
          </div>
          <div v-else class="empty-state"> {{ tr('近 7 日暂无已计价请求。') }} </div>
        </div>
      </section>

      <section class="card">
        <div class="card-header">
          <h2>{{ tr('模型消费分布') }}</h2>
          <ElButton class="btn btn-sm btn-ghost" @click="emit('navigate', 'billing')">
            <span>{{ tr('全部明细') }}</span>
            <ArrowUpRight :size="13" />
          </ElButton>
        </div>
        <div class="card-body">
          <div v-if="topModels.length" class="rank-list">
            <div v-for="m in topModels" :key="m.publicModel" class="rank-row">
              <div class="rank-meta">
                <span class="mono u-medium">{{ m.publicModel }}</span>
                <ElTooltip :content="formatExactDecimal(m.amount, trendCurrency)"><span class="num u-secondary">{{ tr('{0} · {1} 次', [formatChargeMoney(m.amount, trendCurrency, { sentinelUnknown: false }), formatInt(m.requests)]) }}</span></ElTooltip>
              </div>
              <div class="progress-track">
                <div
                  class="progress-fill"
                  :style="{ width: Math.max(6, Math.round((m.amount / (topModels[0].amount || 1)) * 100)) + '%' }"
                />
              </div>
            </div>
          </div>
          <div v-else class="empty-state">{{ tr('暂无分模型排行数据。') }}</div>
        </div>
      </section>
    </div>

  </div>
</template>

<style scoped>
.kpi-card { min-width: 0; overflow-wrap: anywhere; }
.overview-grid {
  display: grid;
  grid-template-columns: 1.35fr 1fr;
  gap: var(--space-5);
}
.css-bars {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(42px, 1fr));
  gap: var(--space-3);
  height: 196px;
  align-items: end;
  padding-top: var(--space-3);
}
.cb-col {
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--space-2);
}
.cb-val { font-size: var(--font-size-12); font-weight: var(--weight-semibold); color: var(--text-secondary); white-space: nowrap; }
.cb-track {
  flex: 1;
  width: 100%;
  display: flex;
  align-items: flex-end;
  justify-content: center;
  border-bottom: 1px solid var(--border);
  padding-bottom: var(--space-hairline);
}
.cb-bar {
  width: min(36px, 72%);
  border-radius: var(--radius-sm) var(--radius-sm) var(--radius-xs) var(--radius-xs);
  background: linear-gradient(180deg, var(--accent) 0%, var(--accent-hover) 100%);
  transition: height var(--dur-mid) var(--ease-out-expo), opacity var(--dur-fast) ease, transform var(--dur-fast) var(--ease-out-expo);
}
.cb-col { cursor: pointer; transition: opacity var(--dur-fast) ease; }
.cb-col.dimmed { opacity: 0.45; }
.cb-col.active .cb-bar { transform: scaleY(1.03); transform-origin: bottom; }
.cb-col.active .cb-val { color: var(--accent-soft-text); font-weight: var(--weight-semibold); }
.cb-day { font-size: var(--font-size-12); color: var(--text-muted); white-space: nowrap; }
.rank-list { display: flex; flex-direction: column; gap: var(--space-5); }
.rank-meta { flex-wrap: wrap; overflow-wrap: anywhere; display: flex; justify-content: space-between; gap: var(--space-3); font-size: var(--font-size-13); margin-bottom: var(--space-2); }
.progress-track { height: 6px; border-radius: var(--radius-full); background: var(--segment-bg); overflow: hidden; }
.progress-fill { height: 100%; border-radius: var(--radius-full); background: var(--accent); }
@media (width < 1200px) {
  .overview-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
