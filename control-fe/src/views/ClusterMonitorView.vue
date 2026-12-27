<script setup>
import { locale, tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, onMounted, ref, watch } from 'vue'
import {
  Activity,
  AlertTriangle,
  ArrowDownUp,
  Cpu,
  Database,
  ExternalLink,
  HardDrive,
  Layers,
  Network,
  RefreshCw,
  Server,
  ShieldCheck,
  Zap,
} from 'lucide-vue-next'
import MultiSeriesChart from '../../../common-fe/src/components/MultiSeriesChart.vue'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import { DEMO_MODE_ENABLED, adminSession, controlApi, fmtTime } from '../api/client.js'
import { createRelativeRange, resolveTimeRange } from '../utils/format.js'
import { ElButton, ElAlert, ElTag, ElTooltip } from '../utils/ui.js'

const emit = defineEmits(['toast', 'navigate'])

const loading = ref(false)
const supported = ref(true)
const demoTopology = ref('multi-pod') // 'multi-pod' | 'hybrid' | 'embedded'
const nodeFilter = ref('online')
const timeRange = ref(createRelativeRange('30m', adminSession.timeZone))
const clusterPresets = ['30m', '1h', '6h', '24h', '72h', 'today', 'yesterday']
const clusterMeta = ref({
  deployMode: 'multi-pod',
  telemetryMode: 'persisted-72h',
  seriesMode: 'latest-30m',
  statusAsOf: '',
  retentionHours: 72,
  timeZone: adminSession.timeZone,
  prometheusExposed: null,
  grafanaUrl: '',
})
const nodes = ref([])
const onlineNodes = computed(() => nodes.value.filter(n => n.status !== 'offline'))
const offlineNodes = computed(() => nodes.value.filter(n => n.status === 'offline'))
const selectedInstance = ref('')
const nodeKey = node => node?.bootId || node?.instance || ''

const isSingleEmbedded = computed(() =>
  nodes.value.length === 1 && onlineNodes.value.length === 1 &&
  (clusterMeta.value.deployMode === 'embedded' || (nodes.value[0]?.modules?.length || 0) >= 2),
)

const filteredNodes = computed(() => {
  if (nodeFilter.value === 'offline') return offlineNodes.value
  if (nodeFilter.value === 'abnormal') return onlineNodes.value.filter(n => n.status !== 'healthy')
  if (nodeFilter.value === 'online') return onlineNodes.value
  return onlineNodes.value.filter(n => n.modules.includes(nodeFilter.value))
})

const activeNode = computed(() =>
  filteredNodes.value.find(n => nodeKey(n) === selectedInstance.value) || filteredNodes.value[0] || null,
)

const hasNetty = computed(() => {
  const mods = activeNode.value?.modules || []
  return Boolean(activeNode.value?.netty) && (mods.includes('gateway') || mods.includes('protocol'))
})

const hasControl = computed(() => {
  const mods = activeNode.value?.modules || []
  return Boolean(activeNode.value?.control) && mods.includes('control')
})

const clusterTotals = computed(() => {
  const online = onlineNodes.value
  const warnCount = online.filter(n => n.status !== 'healthy').length
  if (adminSession.mode === 'live') {
    const gateways = online.filter(n => n.modules.includes('gateway'))
    const hostNetworks = new Map(online.map(n => [n.hostMetrics.networkScope || nodeKey(n), n.hostMetrics]))
    const sum = readings => readings.length && readings.every(Number.isFinite) ? readings.reduce((a, b) => a + b, 0) : null
    return {
      totalPods: online.length,
      totalInFlight: sum(gateways.map(n => n.hostMetrics.inFlight)) ?? '—',
      totalNetIn: sum([...hostNetworks.values()].map(h => h.netInMbps))?.toFixed(1) ?? '—',
      totalNetOut: sum([...hostNetworks.values()].map(h => h.netOutMbps))?.toFixed(1) ?? '—',
      warnCount,
    }
  }
  const totalInFlight = online.reduce((s, n) => s + Number(n.hostMetrics?.inFlight || 0), 0)
  const totalNetIn = online.reduce((s, n) => s + Number(n.hostMetrics?.netInMbps || 0), 0)
  const totalNetOut = online.reduce((s, n) => s + Number(n.hostMetrics?.netOutMbps || 0), 0)
  return {
    totalPods: online.length,
    totalInFlight,
    totalNetIn: totalNetIn.toFixed(1),
    totalNetOut: totalNetOut.toFixed(1),
    warnCount,
  }
})

const deployModeLabel = computed(() => {
  if (clusterMeta.value.deployMode === 'embedded') return tr('单进程全嵌入模式 (All-in-One JVM)')
  if (clusterMeta.value.deployMode === 'hybrid') {
    const mods = Array.from(new Set(onlineNodes.value.flatMap(n => n.modules || [])))
      .map(m => moduleLabelMap[m]?.full || m)
    return mods.length ? tr('混合嵌入模式 ({0})', mods.join(' + ')) : tr('混合嵌入模式')
  }
  return tr('多 Pod 独立部署模式')
})

const moduleLabelMap = {
  gateway: { short: 'GW', full: 'Gateway', tagType: 'primary' },
  protocol: { short: 'PROTO', full: 'Protocol', tagType: 'info' },
  control: { short: 'CTRL', full: 'Control', tagType: 'info' },
}

function metricOrNull(v) {
  if (v === null || v === undefined || v === '') return null
  const n = Number(v)
  return Number.isFinite(n) && n >= 0 ? n : null
}

function fmtNum(v, digits = 2, fallback = '—') {
  const n = metricOrNull(v)
  if (n === null) return fallback
  return Number(n.toFixed(digits)).toLocaleString(locale.value, { maximumFractionDigits: digits })
}

function fmtUnit(v, unit, digits = 0, fallback = '—') {
  const n = metricOrNull(v)
  if (n === null) return fallback
  const text = digits > 0 ? Number(n.toFixed(digits)).toString() : Math.round(n).toLocaleString(locale.value)
  return `${text}${unit}`
}

function formatClusterTick(raw) {
  const s = String(raw || '').trim()
  if (!s || s.length <= 8) return s
  const d = new Date(s)
  if (Number.isNaN(d.getTime())) return s
  const preset = timeRange.value?.mode === 'relative' ? timeRange.value.preset : ''
  const showDate = preset === '24h' || preset === '72h' || timeRange.value?.mode === 'absolute'
  try {
    const parts = new Intl.DateTimeFormat(locale.value, {
      timeZone: clusterMeta.value.timeZone || adminSession.timeZone || 'Asia/Shanghai',
      month: showDate ? '2-digit' : undefined,
      day: showDate ? '2-digit' : undefined,
      hour: '2-digit',
      minute: '2-digit',
      hourCycle: 'h23',
    }).formatToParts(d)
    const get = (t) => parts.find(p => p.type === t)?.value || ''
    return showDate ? `${get('month')}-${get('day')} ${get('hour')}:${get('minute')}` : `${get('hour')}:${get('minute')}`
  } catch {
    return fmtTime(s, clusterMeta.value.timeZone)
  }
}

const seriesLabels = computed(() => (activeNode.value?.series || []).map(p => formatClusterTick(p.t)))

const hostSeries = computed(() => {
  const s = activeNode.value?.series || []
  return [
    { key: 'cpu', label: 'CPU %', color: '#0071e3', values: s.map(p => metricOrNull(p.cpu)) },
    { key: 'mem', label: tr('内存 %'), color: '#5856d6', values: s.map(p => metricOrNull(p.mem)) },
  ]
})

const netSeries = computed(() => {
  const s = activeNode.value?.series || []
  return [
    { key: 'netIn', label: tr('入站带宽 (Mbps)'), color: '#34c759', values: s.map(p => metricOrNull(p.netIn)) },
    { key: 'netOut', label: tr('出站带宽 (Mbps)'), color: '#0071e3', values: s.map(p => metricOrNull(p.netOut)) },
  ]
})

const memSeries = computed(() => {
  const s = activeNode.value?.series || []
  return [
    { key: 'heapMb', label: 'Heap Used (MiB)', color: '#ff9500', values: s.map(p => metricOrNull(p.heapMb)) },
    { key: 'directMb', label: 'Direct Buffer (MiB)', color: '#af52de', values: s.map(p => metricOrNull(p.directMb)) },
  ]
})

const heapSegments = computed(() => {
  const j = activeNode.value?.jvm
  if (!j || !j.heapMaxMb) return []
  if (j.namedPools) {
    const colors = ['#0071e3', '#34c759', '#ff9500']
    return Object.entries(j.namedPools).filter(([, p]) => p.type === 'Heap')
      .map(([name, p], i) => ({ key: name, label: name, mb: p.usedMb, pct: p.usedMb / j.heapMaxMb * 100, color: colors[i % colors.length] }))
  }
  const max = j.heapMaxMb
  return [
    { key: 'eden', label: 'G1 Eden', mb: j.pools.eden.usedMb, pct: (j.pools.eden.usedMb / max) * 100, color: '#0071e3' },
    { key: 'survivor', label: 'G1 Survivor', mb: j.pools.survivor.usedMb, pct: (j.pools.survivor.usedMb / max) * 100, color: '#34c759' },
    { key: 'oldGen', label: 'G1 Old Gen', mb: j.pools.oldGen.usedMb, pct: (j.pools.oldGen.usedMb / max) * 100, color: '#ff9500' },
  ]
})

const memoryPoolRows = computed(() => {
  const j = activeNode.value?.jvm
  if (!j) return []
  const p = j.pools
  const oh = j.offHeap
  if (j.namedPools) {
    const pools = Object.entries(j.namedPools).map(([name, pool]) => ({
      group: pool.type, name, used: pool.usedMb, committed: pool.committedMb, max: pool.maxMb, color: pool.type === 'Heap' ? '#0071e3' : '#5856d6',
    }))
    return pools.concat(Object.entries(oh).map(([name, buffer]) => ({
      group: 'Off-Heap', name, used: buffer.usedMb, committed: buffer.capacityMb, max: buffer.maxMb, color: '#af52de',
    })))
  }
  return [
    { group: 'Heap', name: 'G1 Eden Space', used: p.eden.usedMb, committed: p.eden.committedMb, max: p.eden.maxMb, color: '#0071e3' },
    { group: 'Heap', name: 'G1 Survivor Space', used: p.survivor.usedMb, committed: p.survivor.committedMb, max: p.survivor.maxMb, color: '#34c759' },
    { group: 'Heap', name: 'G1 Old Gen', used: p.oldGen.usedMb, committed: p.oldGen.committedMb, max: p.oldGen.maxMb, color: '#ff9500' },
    { group: 'Non-Heap', name: 'Metaspace', used: p.metaspace.usedMb, committed: p.metaspace.committedMb, max: p.metaspace.maxMb, color: '#5856d6' },
    { group: 'Non-Heap', name: 'CodeCache', used: p.codeCache.usedMb, committed: p.codeCache.committedMb, max: p.codeCache.maxMb, color: '#00a3c4' },
    { group: 'Non-Heap', name: 'Compressed Class', used: p.compressedClass.usedMb, committed: p.compressedClass.committedMb, max: p.compressedClass.maxMb, color: '#8e8e93' },
    { group: 'Off-Heap', name: tr('Direct Buffer ({0} 块)', oh.direct.count), used: oh.direct.usedMb, committed: oh.direct.capacityMb, max: oh.direct.maxMb, color: '#af52de' },
    { group: 'Off-Heap', name: tr('Mapped Buffer ({0} 块)', oh.mapped.count), used: oh.mapped.usedMb, committed: oh.mapped.capacityMb, max: null, color: '#64748b' },
  ]
})

const threadSegments = computed(() => {
  const st = activeNode.value?.jvm?.threads?.states
  if (!st) return []
  const total = Math.max(1, st.runnable + st.waiting + st.timedWaiting + st.blocked)
  return [
    { key: 'runnable', label: 'RUNNABLE', count: st.runnable, pct: (st.runnable / total) * 100, color: '#34c759' },
    { key: 'waiting', label: 'WAITING', count: st.waiting, pct: (st.waiting / total) * 100, color: '#0071e3' },
    { key: 'timedWaiting', label: 'TIMED_WAITING', count: st.timedWaiting, pct: (st.timedWaiting / total) * 100, color: '#5856d6' },
    { key: 'blocked', label: 'BLOCKED', count: st.blocked, pct: (st.blocked / total) * 100, color: '#ff3b30' },
  ]
})

function toneForPct(pct) {
  if (pct >= 75) return 'var(--danger)'
  if (pct >= 60) return 'var(--warn)'
  return 'var(--accent)'
}

function pctOf(used, max) {
  if (!max) return 0
  return Math.min(100, Math.round((used / max) * 100))
}

function openGrafana() {
  if (clusterMeta.value.grafanaUrl) {
    const sep = clusterMeta.value.grafanaUrl.includes('?') ? '&' : '?'
    const target = `${clusterMeta.value.grafanaUrl}${sep}var-instance=${encodeURIComponent(activeNode.value?.instance || '')}`
    window.open(target, '_blank', 'noopener,noreferrer')
    return
  }
  emit('toast', tr('尚未配置 CONTROL_GRAFANA_URL：当前已展示最长 {0} 小时持久化节点监控，对接 Prometheus 后可一键跳转 Grafana', clusterMeta.value.retentionHours || 72), 'info')
}

function buildRangeQuery() {
  if (timeRange.value?.mode === 'relative' && timeRange.value?.preset === '30m') return {}
  const resolved = resolveTimeRange(timeRange.value, { timeZone: adminSession.timeZone })
  return { from: resolved.from, to: resolved.to }
}

let revision = 0
async function load(keepFilter = false) {
  const current = ++revision
  nodes.value = []
  loading.value = true
  try {
    const query = buildRangeQuery()
    const res = await controlApi.listClusterNodes(demoTopology.value, query)
    if (current !== revision) return
    supported.value = res.supported
    clusterMeta.value = {
      deployMode: res.deployMode || 'multi-pod',
      telemetryMode: res.telemetryMode || 'persisted-72h',
      seriesMode: res.seriesMode || (!query.from ? 'latest-30m' : 'peak-15m'),
      statusAsOf: res.statusAsOf || '',
      retentionHours: res.retentionHours || 72,
      timeZone: res.timeZone || adminSession.timeZone,
      prometheusExposed: res.prometheusExposed ?? null,
      grafanaUrl: res.grafanaUrl || '',
      metricsPath: res.metricsPath,
    }
    nodes.value = res.nodes || []
    if (keepFilter !== true) nodeFilter.value = 'online'
    if (!nodes.value.some(n => nodeKey(n) === selectedInstance.value)) {
      selectedInstance.value = nodeKey(nodes.value[0])
    }
  } catch (e) {
    if (current === revision) emit('toast', e.message, 'danger')
  } finally {
    if (current === revision) loading.value = false
  }
}

onMounted(load)
watch(() => [adminSession.mode, demoTopology.value], load)
watch(locale, () => { if (adminSession.mode === 'demo') load(true) })
watch(timeRange, load, { deep: true })
</script>

<template>
  <div>
    <div class="page-head">
      <div style="flex: 1; min-width: 280px">
        <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
          <h1>{{ tr('节点与 JVM / Netty 监控') }}</h1>
          <ElTag type="primary" effect="light" size="small">{{ deployModeLabel }}</ElTag>
          <ElTag type="info" effect="light" size="small" class="mono">{{ clusterMeta.seriesMode || 'latest-30m' }}</ElTag>
        </div>
        <p>
          {{ tr('以真实 JVM / Pod 实例为主体，动态组合 Gateway / Protocol / Control 运行态；支持最近 {0} 小时任意绝对时段回查，同时兼容 Prometheus + Grafana 外接。', clusterMeta.retentionHours || 72) }}
          <span v-if="clusterMeta.statusAsOf" class="mono" style="margin-left: 6px; font-size: 11.5px; color: var(--text-muted); white-space: nowrap">{{ tr('采样截至 {0}', fmtTime(clusterMeta.statusAsOf, clusterMeta.timeZone)) }}</span>
        </p>
      </div>
      <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap; flex-shrink: 0">
        <TimeRangePicker
          v-model="timeRange"
          align="left"
          :presets="clusterPresets"
          :time-zone="adminSession.timeZone"
          :max-hours="clusterMeta.retentionHours || 72"
        />
        <ElTooltip v-if="adminSession.mode === 'demo'" :content="demoHints.topology" :disabled="!demoHints.topology">
          <div class="tabs" style="margin: 0">
            <button type="button" class="tab-btn" :class="{ active: demoTopology === 'multi-pod' }" @click="demoTopology = 'multi-pod'">{{ tr('独立多 Pod') }}</button>
            <button type="button" class="tab-btn" :class="{ active: demoTopology === 'hybrid' }" @click="demoTopology = 'hybrid'">{{ tr('混合嵌入') }}</button>
            <button type="button" class="tab-btn" :class="{ active: demoTopology === 'embedded' }" @click="demoTopology = 'embedded'">{{ tr('单进程') }}</button>
          </div>
        </ElTooltip>
        <ElTooltip :content="tr('配置 CONTROL_GRAFANA_URL 后可一键跳转外置 Grafana')">
          <ElButton class="btn" @click="openGrafana">
            <ExternalLink :size="14" :stroke-width="1.8" />
            <span>Grafana</span>
          </ElButton>
        </ElTooltip>
        <ElButton class="btn" @click="load" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>
    </div>

    <ElAlert v-if="!supported" type="warning" :closable="false" show-icon style="margin-bottom: 16px">
      {{ tr('当前实时后端尚未接入实例指标接口') }} <code class="mono">GET /admin/cluster/nodes</code>{{ tr('（详见') }} <code class="mono">docs/frontend-api-gaps.md</code>{{ tr('）') }}<template v-if="DEMO_MODE_ENABLED">{{ demoHints.cluster }}</template>{{ tr('。') }}
    </ElAlert>

    <template v-if="nodes.length">
      <!-- ADAPTIVE TOP AREA: Single-Process Embedded Banner vs Multi-Pod Cluster Summary & Selector -->
      <section v-if="isSingleEmbedded && activeNode" class="card embedded-banner">
        <div class="eb-left">
          <div class="eb-title-row">
            <span class="pod-dot" :class="activeNode.status === 'healthy' ? 'dot-ok' : 'dot-warn'" />
            <span class="mono eb-name">{{ activeNode.instance }}</span>
            <ElTag v-for="m in activeNode.modules" :key="m" :type="moduleLabelMap[m]?.tagType || 'info'" effect="light" size="small">{{ moduleLabelMap[m]?.full }}</ElTag>
            <ElTag :type="activeNode.status === 'healthy' ? 'success' : 'warning'" effect="light" size="small">
              {{ tr('单 JVM 共享内存 · {0}', activeNode.status === 'healthy' ? tr('健康') : tr('异常')) }}
            </ElTag>
          </div>
          <div class="eb-meta mono">
            {{ tr('{0} · PID {1} · {2} · 运行 {3} · Load {4} · FD {5}/{6}', activeNode.host, activeNode.pid, activeNode.jvm.version, activeNode.uptime, fmtNum(activeNode.hostMetrics.load1m, 2), activeNode.hostMetrics.fdUsed ?? '—', activeNode.hostMetrics.fdMax ?? '—') }}
          </div>
        </div>
        <div class="eb-metrics num">
          <div class="eb-stat">
            <span>{{ tr('CPU / 内存') }}</span>
            <strong>{{ fmtUnit(activeNode.hostMetrics.cpuPct, '%', 1) }} / {{ fmtUnit(activeNode.hostMetrics.memPct, '%', 1) }}</strong>
          </div>
          <div class="eb-stat">
            <span>{{ tr('在途请求') }}</span>
            <strong>{{ activeNode.hostMetrics.inFlight ?? '—' }}</strong>
          </div>
          <div class="eb-stat">
            <span>{{ tr('实时吞吐') }}</span>
            <strong>↓ {{ fmtNum(activeNode.hostMetrics.netInMbps, 2) }} / ↑ {{ fmtNum(activeNode.hostMetrics.netOutMbps, 2) }} Mbps</strong>
          </div>
          <div class="eb-stat">
            <span>{{ tr('采集源') }}</span>
            <strong style="color: var(--accent)">{{ clusterMeta.seriesMode || 'latest-30m' }} · {{ clusterMeta.retentionHours || 72 }}h</strong>
          </div>
        </div>
      </section>

      <template v-else>
        <!-- Multi-Pod Cluster KPIs -->
        <div class="kpi-grid">
          <div class="kpi-card">
            <div class="kpi-label"><span>{{ tr('在线 JVM 实例') }}</span><Server :size="15" style="color: var(--accent)" /></div>
            <div class="kpi-value num">{{ clusterTotals.totalPods }}</div>
            <div class="kpi-sub">{{ tr('按真实进程去重，不重复统计嵌入模块') }}</div>
          </div>
          <div class="kpi-card">
            <div class="kpi-label"><span>{{ tr('集群在途请求') }}</span><Activity :size="15" style="color: var(--info)" /></div>
            <div class="kpi-value num">{{ clusterTotals.totalInFlight }}</div>
            <div class="kpi-sub">{{ tr('含流式 SSE、异步提交与 Realtime 连接') }}</div>
          </div>
          <div class="kpi-card">
            <div class="kpi-label"><span>{{ tr('集群实时吞吐带宽') }}</span><ArrowDownUp :size="15" style="color: var(--ok)" /></div>
            <div class="kpi-value num" style="font-size: 22px">
              ↓ {{ clusterTotals.totalNetIn }} / ↑ {{ clusterTotals.totalNetOut }} <span style="font-size: 13px; color: var(--text-muted)">Mbps</span>
            </div>
            <div class="kpi-sub">{{ tr('入站（上游回包）/ 出站（对客 SSE & 媒体）') }}</div>
          </div>
          <div class="kpi-card">
            <div class="kpi-label">
              <span>{{ tr('在线异常实例') }}</span>
              <AlertTriangle v-if="clusterTotals.warnCount" :size="15" style="color: var(--danger)" />
              <ShieldCheck v-else-if="clusterTotals.totalPods" :size="15" style="color: var(--ok)" />
            </div>
            <div class="kpi-value num" :style="{ color: clusterTotals.warnCount ? 'var(--danger)' : clusterTotals.totalPods ? 'var(--ok)' : 'var(--text-muted)' }">{{ clusterTotals.warnCount }}</div>
            <div class="kpi-sub">{{ !clusterTotals.totalPods ? tr('当前没有在线实例') : clusterTotals.warnCount ? tr('选择异常实例查看详情') : tr('在线实例全部健康') }}</div>
          </div>
        </div>

        <!-- Module Filter Strip + Instance Cards -->
        <div class="filter-row">
          <div class="tabs" style="margin: 0">
            <button type="button" class="tab-btn" :class="{ active: nodeFilter === 'online' }" :aria-pressed="nodeFilter === 'online'" @click="nodeFilter = 'online'">{{ tr('在线实例 ({0})', onlineNodes.length) }}</button>
            <button v-if="clusterTotals.warnCount" type="button" class="tab-btn" :class="{ active: nodeFilter === 'abnormal' }" :aria-pressed="nodeFilter === 'abnormal'" @click="nodeFilter = 'abnormal'">{{ tr('仅异常 ({0})', clusterTotals.warnCount) }}</button>
            <button v-for="(label, mod) in moduleLabelMap" :key="mod" type="button" class="tab-btn"
              :class="{ active: nodeFilter === mod }" :aria-pressed="nodeFilter === mod" @click="nodeFilter = mod">{{ tr('含 {0}', label.full) }}</button>
            <button v-if="offlineNodes.length" type="button" class="tab-btn" :class="{ active: nodeFilter === 'offline' }"
              :aria-pressed="nodeFilter === 'offline'" @click="nodeFilter = 'offline'">{{ tr('历史离线 ({0})', offlineNodes.length) }}</button>
          </div>
          <span style="font-size: 12px; color: var(--text-muted)">
            <span class="mono">{{ clusterMeta.metricsPath || '/actuator/prometheus' }}</span> {{ tr('{0} · {1} · 保留 {2}h', clusterMeta.prometheusExposed == null ? '—' : clusterMeta.prometheusExposed ? tr('已就绪') : tr('未启用'), clusterMeta.seriesMode || 'latest-30m', clusterMeta.retentionHours || 72) }}
          </span>
        </div>

        <p v-if="!filteredNodes.length" class="empty-state">{{ tr('没有符合条件的在线实例。') }}</p>
        <div v-else class="pod-grid" :style="{ '--cols': Math.min(5, Math.max(2, filteredNodes.length)) }">
          <button
            v-for="n in filteredNodes"
            :key="nodeKey(n)"
            type="button"
            class="card pod-card"
            :class="{ active: nodeKey(activeNode) === nodeKey(n), warn: n.status !== 'healthy' && n.status !== 'offline' }"
            @click="selectedInstance = nodeKey(n)"
          >
            <div class="pod-head">
              <div style="display: flex; align-items: center; gap: 6px; min-width: 0">
                <span class="pod-dot" :class="n.status === 'offline' ? 'dot-offline' : n.status === 'healthy' ? 'dot-ok' : 'dot-warn'" />
                <span class="mono pod-name" :title="n.instance">{{ n.instance }}</span>
              </div>
              <div class="pod-mods">
                <ElTag v-for="m in n.modules" :key="m" :type="moduleLabelMap[m]?.tagType || 'info'" effect="light" size="small" class="pod-role">{{ moduleLabelMap[m]?.short }}</ElTag>
              </div>
            </div>

            <div class="pod-meta mono">{{ tr('{0} · 运行 {1}', n.host, n.uptime) }}</div>
            <div v-if="n.status === 'offline'" class="pod-meta mono">{{ tr('已离线 · 末次采样 {0}', fmtTime(n.sampledAt, clusterMeta.timeZone)) }}</div>

            <div class="pod-bars">
              <div class="pb-row num">
                <span>CPU</span>
                <div class="pb-track"><div class="pb-fill" :style="{ width: n.hostMetrics.cpuPct + '%', background: toneForPct(n.hostMetrics.cpuPct) }" /></div>
                <strong>{{ n.hostMetrics.cpuPct?.toFixed(0) ?? '—' }}%</strong>
              </div>
              <div class="pb-row num">
                <span>{{ tr('内存') }}</span>
                <div class="pb-track"><div class="pb-fill" :style="{ width: n.hostMetrics.memPct + '%', background: toneForPct(n.hostMetrics.memPct) }" /></div>
                <strong>{{ n.hostMetrics.memPct?.toFixed(0) ?? '—' }}%</strong>
              </div>
            </div>

            <div class="pod-foot num">
              <span>↓{{ fmtNum(n.hostMetrics.netInMbps, 2) }} / ↑{{ fmtNum(n.hostMetrics.netOutMbps, 2) }} Mbps</span>
              <span>{{ tr('在途') }} <strong>{{ n.hostMetrics.inFlight ?? '—' }}</strong></span>
            </div>
          </button>
        </div>
      </template>

      <!-- SELECTED INSTANCE DEEP TELEMETRY -->
      <template v-if="activeNode">
        <ElAlert v-if="activeNode.warningNote" type="warning" :closable="false" show-icon style="margin-bottom: 16px">
          <strong>{{ activeNode.instance }}</strong>{{ tr('：{0}', activeNode.warningNote) }}
        </ElAlert>

        <!-- ROW 1: Host CPU/Mem & Network Bandwidth -->
        <div class="charts-2col">
          <section class="card">
            <div class="card-header">
              <h2><Cpu :size="15" style="color: var(--accent)" /> {{ tr('{0} · 主机 CPU 与内存', activeNode.instance) }}</h2>
              <span class="num" style="font-size: 12px; color: var(--text-muted)">
                {{ activeNode.hostMetrics.cpuCores ?? '—' }} vCPU · Load {{ fmtNum(activeNode.hostMetrics.load1m, 2) }} · {{ fmtNum(activeNode.hostMetrics.memUsedMb, 0) }}/{{ fmtNum(activeNode.hostMetrics.memTotalMb, 0) }} MiB
              </span>
            </div>
            <div class="card-body">
              <div style="display: flex; justify-content: flex-end; margin-bottom: 4px">
                <span class="mono" style="font-size: 11.5px; color: var(--text-muted)">FD {{ activeNode.hostMetrics.fdUsed ?? '—' }} / {{ activeNode.hostMetrics.fdMax ?? '—' }}</span>
              </div>
              <MultiSeriesChart :labels="seriesLabels" :series="hostSeries" unit="%" legend-mode="top" :height="170" />
            </div>
          </section>

          <section class="card">
            <div class="card-header">
              <h2><Network :size="15" style="color: var(--ok)" /> {{ tr('{0} · 出入网络带宽', activeNode.instance) }}</h2>
              <span class="num" style="font-size: 12px; color: var(--text-muted)">
                {{ tr('活跃 TCP {0} · PID {1}', activeNode.hostMetrics.activeTcp ?? '—', activeNode.pid) }}
              </span>
            </div>
            <div class="card-body">
              <div style="display: flex; justify-content: flex-end; margin-bottom: 4px">
                <span class="num" style="font-size: 11.5px; color: var(--text-muted)">↓ {{ fmtNum(activeNode.hostMetrics.netInMbps, 2) }} / ↑ {{ fmtNum(activeNode.hostMetrics.netOutMbps, 2) }} Mbps</span>
              </div>
              <MultiSeriesChart :labels="seriesLabels" :series="netSeries" unit=" Mbps" legend-mode="top" :height="170" />
            </div>
          </section>
        </div>

        <!-- ROW 2: Deep JDK 21 JVM Memory Pools & GC / ThreadMXBean -->
        <div class="charts-2col">
          <section class="card">
            <div class="card-header">
              <h2><HardDrive :size="15" style="color: var(--warn)" /> {{ tr('JVM 内存分区（Heap / Non-Heap / 堆外）') }}</h2>
              <span class="mono" style="font-size: 11.5px; color: var(--text-muted)">{{ activeNode.jvm.version }}</span>
            </div>
            <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
              <!-- Stacked Heap Bar -->
              <div>
                <div class="jb-head num">
                  <span>{{ tr('Heap 总占用（Eden + Survivor + Old Gen）') }}</span>
                  <strong>{{ activeNode.jvm.heapUsedMb }} / {{ activeNode.jvm.heapMaxMb }} MiB ({{ pctOf(activeNode.jvm.heapUsedMb, activeNode.jvm.heapMaxMb) }}%)</strong>
                </div>
                <div class="stacked-bar">
                  <div
                    v-for="seg in heapSegments"
                    :key="seg.key"
                    class="sb-seg"
                    :style="{ width: seg.pct + '%', background: seg.color }"
                    :title="`${seg.label}: ${seg.mb} MiB`"
                  />
                </div>
              </div>

              <!-- Compact Memory Pools Matrix -->
              <div class="pool-matrix">
                <div v-for="r in memoryPoolRows" :key="r.name" class="pm-row">
                  <div class="pm-name">
                    <span class="lg-dot" :style="{ background: r.color }" />
                    <span>{{ r.name }}</span>
                    <span class="pm-tag">{{ r.group }}</span>
                  </div>
                  <div class="pb-track pm-bar">
                    <div
                      class="pb-fill"
                      :style="{
                        width: (r.max ? pctOf(r.used, r.max) : Math.min(100, Math.round((r.used / Math.max(1, r.committed)) * 100))) + '%',
                        background: r.max && pctOf(r.used, r.max) >= 75 ? 'var(--danger)' : r.color,
                      }"
                    />
                  </div>
                  <div class="pm-val num">
                    <strong>{{ r.used }}</strong>
                    <span class="muted"> / {{ r.max ? `${r.max}M` : `${r.committed}M` }}</span>
                  </div>
                </div>
              </div>

              <!-- Heap vs Direct Buffer Dual Line Trend -->
              <div style="padding-top: 8px; border-top: 1px solid var(--border-subtle)">
                <MultiSeriesChart :labels="seriesLabels" :series="memSeries" unit="M" legend-mode="top" :height="165" />
              </div>
            </div>
          </section>

          <section class="card">
            <div class="card-header">
              <h2><Zap :size="15" style="color: var(--info)" /> {{ tr('JVM GC 与线程状态画像') }}</h2>
              <span class="num" style="font-size: 12px; color: var(--text-muted)">
                Committed Heap {{ activeNode.jvm.heapCommittedMb }} MiB
              </span>
            </div>
            <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
              <!-- GC KPI Grid -->
              <div class="kv-grid" style="margin-bottom: 0">
                <div class="kv-box">
                  <div class="kv-k">{{ tr('Young GC 次数 / P99 停顿') }}</div>
                  <div class="kv-v num">{{ tr('{0} 次 · {1}', activeNode.jvm.gc.youngCount ?? '—', fmtUnit(activeNode.jvm.gc.youngPauseP99Ms, ' ms', 1)) }}</div>
                  <div class="kv-sub num">{{ tr('累计 {0}', activeNode.jvm.gc.youngTimeMs == null ? '—' : `${(activeNode.jvm.gc.youngTimeMs / 1000).toFixed(2)} s`) }}</div>
                </div>
                <div class="kv-box">
                  <div class="kv-k">{{ tr('Old / Full GC 次数') }}</div>
                  <div class="kv-v num" :style="{ color: activeNode.jvm.gc.oldCount > 0 ? 'var(--danger)' : 'var(--ok)' }">
                    {{ tr('{0} 次', activeNode.jvm.gc.oldCount) }}
                  </div>
                  <div class="kv-sub num">{{ tr('累计 {0} ms', activeNode.jvm.gc.oldTimeMs) }}</div>
                </div>
                <div class="kv-box">
                  <div class="kv-k">{{ tr('GC 暂停占比 (Overhead)') }}</div>
                  <div class="kv-v num" :style="{ color: activeNode.jvm.gc.overheadPct >= 2 ? 'var(--warn)' : 'var(--text)' }">
                    {{ activeNode.jvm.gc.overheadPct?.toFixed(2) ?? '—' }}%
                  </div>
                  <div class="kv-sub">{{ tr('建议长期 < 2.0%') }}</div>
                </div>
                <div class="kv-box">
                  <div class="kv-k">{{ tr('死锁检测 (ThreadMXBean)') }}</div>
                  <div class="kv-v num" :style="{ color: activeNode.jvm.threads.deadlocked > 0 ? 'var(--danger)' : 'var(--ok)' }">
                    {{ activeNode.jvm.threads.deadlocked > 0 ? tr('{0} 死锁', activeNode.jvm.threads.deadlocked) : tr('0 死锁') }}
                  </div>
                  <div class="kv-sub">
                    <ShieldCheck :size="12" style="vertical-align: -2px; color: var(--ok)" /> {{ tr('周期性无锁健康检查') }}
                  </div>
                </div>
              </div>

              <!-- ThreadMXBean State Breakdown -->
              <div class="sub-panel">
                <div class="pool-head">
                  <span style="font-weight: 600; font-size: 13px">{{ tr('线程状态分布') }}</span>
                  <span class="num" style="font-size: 12px; color: var(--text-muted)">
                    {{ tr('活跃') }} <strong>{{ activeNode.jvm.threads.live }}</strong> {{ tr('· 守护 {0} · 峰值 {1}', activeNode.jvm.threads.daemon, activeNode.jvm.threads.peak) }}
                  </span>
                </div>
                <div class="stacked-bar" style="margin-bottom: 10px">
                  <div
                    v-for="seg in threadSegments"
                    :key="seg.key"
                    class="sb-seg"
                    :style="{ width: seg.pct + '%', background: seg.color }"
                    :title="`${seg.label}: ${seg.count}`"
                  />
                </div>
                <div class="thread-grid">
                  <div v-for="seg in threadSegments" :key="seg.key" class="th-cell">
                    <div class="th-label">
                      <span class="lg-dot" :style="{ background: seg.color }" />
                      <span class="mono">{{ seg.label }}</span>
                    </div>
                    <strong class="num" :style="{ color: seg.key === 'blocked' && seg.count > 0 ? 'var(--danger)' : 'var(--text)' }">
                      {{ seg.count }}
                    </strong>
                  </div>
                </div>
              </div>

              <!-- BufferPoolMXBean Quick Summary -->
              <div class="sub-panel">
                <div class="pool-head" style="margin-bottom: 8px">
                  <div class="pool-label">
                    {{ tr('JVM 堆外缓冲池') }}
                    <ContextTip :title="tr('JVM 堆外缓冲池')" :summary="tr('数据来自 BufferPoolMXBean，分别统计直接缓冲区和内存映射缓冲区的使用量。')" />
                  </div>
                  <span class="mono" style="font-size: 11.5px; color: var(--text-muted)">Direct / Mapped</span>
                </div>
                <div class="kv-grid" style="margin-bottom: 0">
                  <div class="kv-mini">
                    <span class="kv-k">Direct ByteBuffer</span>
                    <div class="num" style="font-weight: 650; font-size: 13.5px">
                      {{ fmtNum(activeNode.jvm.offHeap.direct.usedMb, 2) }}<template v-if="metricOrNull(activeNode.jvm.offHeap.direct.maxMb) !== null"> / {{ fmtNum(activeNode.jvm.offHeap.direct.maxMb, 0) }}</template> MiB
                    </div>
                    <div class="kv-sub num">{{ tr('{0} 块 · 容量 {1}', activeNode.jvm.offHeap.direct.count ?? '—', fmtUnit(activeNode.jvm.offHeap.direct.capacityMb, ' MiB', 2)) }}</div>
                  </div>
                  <div class="kv-mini">
                    <span class="kv-k">Mapped ByteBuffer</span>
                    <div class="num" style="font-weight: 650; font-size: 13.5px">
                      {{ fmtUnit(activeNode.jvm.offHeap.mapped.usedMb, ' MiB', 2) }}
                    </div>
                    <div class="kv-sub num">{{ tr('{0} 块 · 容量 {1}', activeNode.jvm.offHeap.mapped.count ?? '—', fmtUnit(activeNode.jvm.offHeap.mapped.capacityMb, ' MiB', 2)) }}</div>
                  </div>
                </div>
              </div>
            </div>
          </section>
        </div>

        <!-- ROW 3: Dynamically Composed Subsystem Panels (Netty + Control side-by-side when Embedded!) -->
        <div :class="hasNetty && hasControl ? 'charts-2col' : 'single-col'" style="margin-bottom: 0">
          <!-- Netty & WebFlux Engine Panel -->
          <section v-if="hasNetty" class="card">
            <div class="card-header">
              <h2><Layers :size="15" style="color: var(--accent)" /> {{ tr('Netty & WebFlux 响应式运行态') }}</h2>
              <span class="mono" style="font-size: 11.5px; color: var(--text-muted)">
                PooledByteBufAllocator · {{ activeNode.netty.eventLoop.threads }} EventLoop
              </span>
            </div>
            <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
              <!-- PooledByteBufAllocator + EventLoop -->
              <div class="netty-grid">
                <div class="kv-box">
                  <div class="kv-k">{{ tr('Netty Direct Arena 已用') }}</div>
                  <div class="kv-v num">{{ fmtUnit(activeNode.netty.allocator.usedDirectMb, ' MiB', 2) }}</div>
                  <div class="kv-sub num">{{ activeNode.netty.allocator.directArenas ?? '—' }} Arenas<template v-if="metricOrNull(activeNode.netty.allocator.chunkSizeMb) !== null"> · Chunk {{ fmtNum(activeNode.netty.allocator.chunkSizeMb, 1) }}M</template></div>
                </div>
                <div class="kv-box">
                  <div class="kv-k" style="display: inline-flex; align-items: center; gap: 4px">
                    <span>{{ tr('Pinned Direct（防泄漏雷达）') }}</span>
                    <ContextTip
                      tone="warn"
                      :title="tr('Netty Pinned Direct 与 EventLoop 指标含义')"
                      :summary="tr('Pinned Direct 表示仍被未释放 ByteBuf 钉住的堆外直接内存。')"
                      :sections="[
                        {
                          heading: tr('运维关注点'),
                          items: [
                            tr('正常流量下 Pinned Direct 会随请求结束回落；若持续攀升不回落，说明存在流式响应缓冲区泄漏风险，可能导致堆外 OOM。'),
                            tr('EventLoop Pending 持续堆积说明 IO 线程被阻塞，建议先检查上游超时、慢流连接或扩容 Pod。'),
                          ],
                        },
                      ]"
                    />
                  </div>
                  <div class="kv-v num" :style="{ color: (metricOrNull(activeNode.netty.allocator.pinnedDirectMb) ?? 0) >= 40 ? 'var(--danger)' : metricOrNull(activeNode.netty.allocator.pinnedDirectMb) === null ? 'var(--text-muted)' : 'var(--ok)' }">
                    {{ fmtUnit(activeNode.netty.allocator.pinnedDirectMb, ' MiB', 2) }}
                  </div>
                  <div class="kv-sub">{{ metricOrNull(activeNode.netty.allocator.pinnedDirectMb) === null ? tr('当前未上报') : activeNode.netty.allocator.pinnedDirectMb >= 40 ? tr('偏高：排查未 release 的 DataBuffer') : tr('释放正常') }}</div>
                </div>
                <div class="kv-box">
                  <div class="kv-k">EventLoop Pending Tasks</div>
                  <div class="kv-v num" :style="{ color: activeNode.netty.eventLoop.pendingTasks >= 10 ? 'var(--danger)' : activeNode.netty.eventLoop.pendingTasks > 0 ? 'var(--warn)' : 'var(--ok)' }">
                    {{ activeNode.netty.eventLoop.pendingTasks }}
                  </div>
                  <div class="kv-sub num">{{ tr('近 30m 峰值 {0} · CPU {1}', activeNode.netty.eventLoop.maxPendingTasks ?? '—', fmtUnit(activeNode.netty.eventLoop.cpuPct, '%', 2)) }}</div>
                </div>
                <div class="kv-box">
                  <div class="kv-k">Netty Heap Pool / Arenas</div>
                  <div class="kv-v num">{{ fmtUnit(activeNode.netty.allocator.usedHeapMb, ' MiB', 2) }}</div>
                  <div class="kv-sub num">{{ activeNode.netty.allocator.heapArenas ?? '—' }} Heap Arenas</div>
                </div>
              </div>

              <!-- Gateway HttpServer Inbound Streams (if module includes gateway) -->
              <div v-if="activeNode.netty.httpServer" class="sub-panel">
                <div class="pool-head" style="margin-bottom: 6px">
                  <span style="font-weight: 600; font-size: 13px">{{ tr('Gateway Netty HttpServer 入口连接') }}</span>
                  <span class="mono" style="font-size: 11.5px; color: var(--text-muted)">{{ tr('305s 总超时链路') }}</span>
                </div>
                <div class="inbound-row num">
                  <span>{{ tr('活跃连接') }} <strong>{{ activeNode.netty.httpServer.activeConnections }}</strong></span>
                  <span>{{ tr('活跃 SSE 流') }} <strong style="color: var(--accent)">{{ activeNode.netty.httpServer.sseStreams }}</strong></span>
                  <span>Realtime WebSocket <strong style="color: var(--info)">{{ activeNode.netty.httpServer.wsConnections }}</strong></span>
                </div>
              </div>

              <!-- Reactor Netty Client Connection Pools -->
              <div class="sub-panel" style="display: flex; flex-direction: column; gap: 10px">
                <div class="pool-label">
                  {{ tr('Reactor Netty 出站连接池') }}
                  <ContextTip :title="tr('Reactor Netty 出站连接池')" :summary="tr('按 ConnectionProvider 统计各连接池的活跃连接、空闲连接和等待请求。')" />
                </div>
                <div v-for="pool in activeNode.netty.clientPools" :key="pool.name" class="cp-item">
                  <div class="pool-head">
                    <span style="font-size: 12.5px; font-weight: 550">{{ pool.name }}</span>
                    <span class="num" style="font-size: 12px">
                      {{ tr('活跃') }} <strong>{{ pool.active }}</strong> {{ tr('· 空闲 {0} · 上限 {1}', pool.idle, pool.max) }}
                      <ElTag v-if="pool.pending > 0" type="danger" effect="light" size="small" style="margin-left: 6px">{{ tr('排队 {0}', pool.pending) }}</ElTag>
                      <span v-else style="color: var(--text-muted); margin-left: 6px">{{ tr('排队 0') }}<template v-if="metricOrNull(pool.acquireP99Ms) !== null"> · P99 {{ fmtNum(pool.acquireP99Ms, 1) }} ms</template></span>
                    </span>
                  </div>
                  <div class="pb-track">
                    <div
                      class="pb-fill"
                      :style="{
                        width: Math.max(4, pctOf(pool.active, pool.max)) + '%',
                        background: pool.pending > 0 ? 'var(--danger)' : 'var(--accent)',
                      }"
                    />
                  </div>
                </div>
              </div>
            </div>
          </section>

          <!-- Control Servlet & HikariCP Panel -->
          <section v-if="hasControl" class="card">
            <div class="card-header">
              <h2><Database :size="15" style="color: var(--info)" /> {{ tr('Control Servlet 与 HikariCP 数据库运行态') }}</h2>
              <span class="mono" style="font-size: 11.5px; color: var(--text-muted)">{{ activeNode.control.servlet.container }}</span>
            </div>
            <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
              <!-- Servlet Container Thread Pool -->
              <div class="sub-panel">
                <div class="pool-head">
                  <span style="font-weight: 600; font-size: 13px">{{ tr('Servlet 容器业务线程池') }}</span>
                  <span class="num" style="font-size: 12px">
                    {{ tr('繁忙') }} <strong>{{ activeNode.control.servlet.busyThreads ?? '—' }}</strong> {{ tr('· 当前 {0} · 上限 {1} · 队列 {2}', activeNode.control.servlet.currentThreads ?? '—', activeNode.control.servlet.maxThreads ?? '—', activeNode.control.servlet.queueSize ?? '—') }}
                  </span>
                </div>
                <div class="pb-track">
                  <div
                    class="pb-fill"
                    :style="{
                      width: Math.max(4, pctOf(activeNode.control.servlet.busyThreads, activeNode.control.servlet.maxThreads)) + '%',
                      background: toneForPct(pctOf(activeNode.control.servlet.busyThreads, activeNode.control.servlet.maxThreads)),
                    }"
                  />
                </div>
              </div>

              <!-- HikariCP Main Pool -->
              <div class="sub-panel">
                <div class="pool-head">
                  <span style="font-weight: 600; font-size: 13px">{{ tr('HikariCP 主业务连接池（PostgreSQL）') }}</span>
                  <span class="num" style="font-size: 12px">
                    {{ tr('活跃') }} <strong>{{ activeNode.control.hikariMain.active ?? '—' }}</strong> {{ tr('· 空闲 {0} · 上限 {1} · 排队 {2}', activeNode.control.hikariMain.idle ?? '—', activeNode.control.hikariMain.max ?? '—', activeNode.control.hikariMain.pending ?? '—') }}<template v-if="metricOrNull(activeNode.control.hikariMain.acquireP99Ms) !== null"> · P99 {{ fmtNum(activeNode.control.hikariMain.acquireP99Ms, 1) }} ms</template>
                  </span>
                </div>
                <div class="pb-track">
                  <div
                    class="pb-fill"
                    :style="{
                      width: Math.max(5, pctOf(activeNode.control.hikariMain.active, activeNode.control.hikariMain.max)) + '%',
                      background: 'var(--accent)',
                    }"
                  />
                </div>
              </div>

              <!-- Dedicated provider concurrency grant pool -->
              <div class="sub-panel">
                <div class="pool-head">
                  <span class="pool-label">{{ tr('供应商并发补领连接池') }}</span>
                  <span class="num" style="font-size: 12px">
                    {{ tr('本实例占用 / 上限') }} <strong>{{ activeNode.control.hikariGrant.active }} / {{ activeNode.control.hikariGrant.max }}</strong>
                    {{ tr('· 近 15 分钟拒绝 {0} 次', activeNode.control.hikariGrant.busyRejections15m) }}
                  </span>
                </div>
                <div class="pb-track">
                  <div
                    class="pb-fill"
                    :style="{
                      width: Math.max(6, pctOf(activeNode.control.hikariGrant.active, activeNode.control.hikariGrant.max)) + '%',
                      background: activeNode.control.hikariGrant.active >= activeNode.control.hikariGrant.max ? 'var(--danger)' : 'var(--info)',
                    }"
                  />
                </div>
                <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 6px">
                  {{ tr('补领使用独立连接池。连接用尽时，新请求直接返回繁忙，避免挤占管理和账务查询的连接。') }}
                </div>
              </div>
            </div>
          </section>
        </div>
      </template>
    </template>
  </div>
</template>

<style scoped>
.embedded-banner {
  padding: 16px 18px;
  margin-bottom: 16px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
}
.eb-left { display: flex; flex-direction: column; gap: 6px; min-width: 280px; }
.eb-title-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.eb-name { font-weight: 700; font-size: 15px; }
.eb-meta { font-size: 12px; color: var(--text-muted); }
.eb-metrics { display: flex; gap: 22px; flex-wrap: wrap; }
.eb-stat { display: flex; flex-direction: column; gap: 2px; }
.eb-stat span { font-size: 11.5px; color: var(--text-muted); }
.eb-stat strong { font-size: 14px; font-weight: 650; color: var(--text); }

.filter-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
  flex-wrap: wrap;
}

.pod-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 10px;
  margin-bottom: 16px;
  align-items: stretch;
}
@media (max-width: 1120px) {
  .pod-grid { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (max-width: 820px) {
  .pod-grid { grid-template-columns: 1fr; }
}

.pod-card {
  padding: 12px;
  text-align: left;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 8px;
  transition: border-color var(--dur-fast) var(--ease-apple), box-shadow var(--dur-fast) var(--ease-apple);
}
.pod-card:hover { border-color: var(--border-strong); }
.pod-card.active {
  border-color: var(--accent);
  box-shadow: 0 0 0 2px rgba(0, 113, 227, 0.14);
}
.pod-card.warn:not(.active) { border-color: rgba(161, 82, 6, 0.35); }
.pod-head { display: flex; align-items: center; justify-content: space-between; gap: 4px; }
.pod-dot { width: 7px; height: 7px; border-radius: 999px; flex-shrink: 0; }
.dot-ok { background: #34c759; box-shadow: 0 0 0 3px rgba(52, 199, 89, 0.16); }
.dot-offline { background: var(--text-muted); }
.dot-warn { background: #ff9500; box-shadow: 0 0 0 3px rgba(255, 149, 0, 0.2); }
.pod-name { font-weight: 650; font-size: 12px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pod-mods { display: flex; gap: 3px; flex-shrink: 0; }
.pod-role { height: 18px; line-height: 16px; padding: 0 5px; font-size: 9.5px; letter-spacing: 0.02em; flex-shrink: 0; }
.pod-meta { font-size: 11px; color: var(--text-muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

.pod-bars { display: flex; flex-direction: column; gap: 5px; }
.pb-row { display: grid; grid-template-columns: 28px 1fr 32px; align-items: center; gap: 6px; font-size: 11px; color: var(--text-muted); }
.pb-row strong { text-align: right; color: var(--text); }
.pb-track { height: 6px; border-radius: 999px; background: rgba(118, 118, 128, 0.14); overflow: hidden; }
.pb-fill { height: 100%; border-radius: 999px; transition: width 240ms var(--ease-apple); }
.pod-foot { display: flex; justify-content: space-between; font-size: 11px; color: var(--text-muted); padding-top: 6px; border-top: 1px solid var(--border-subtle); }

.charts-2col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
  margin-bottom: 16px;
}
.single-col {
  display: grid;
  grid-template-columns: 1fr;
  gap: 16px;
  margin-bottom: 16px;
}
@media (max-width: 1120px) {
  .charts-2col { grid-template-columns: 1fr; }
}

.mini-legend { display: flex; align-items: center; gap: 14px; font-size: 12px; color: var(--text-secondary); margin-bottom: 6px; flex-wrap: wrap; }
.lg-item { display: inline-flex; align-items: center; gap: 5px; }
.lg-dot { width: 8px; height: 8px; border-radius: 999px; flex-shrink: 0; }
.lg-right { margin-left: auto; font-size: 11.5px; color: var(--text-muted); }
.line-svg { width: 100%; height: auto; display: block; }

.jb-head { display: flex; justify-content: space-between; gap: 8px; font-size: 12px; color: var(--text-secondary); margin-bottom: 6px; }
.stacked-bar {
  height: 10px;
  border-radius: 999px;
  background: rgba(118, 118, 128, 0.14);
  overflow: hidden;
  display: flex;
  gap: 2px;
}
.sb-seg { height: 100%; transition: width 240ms var(--ease-apple); }

.pool-matrix { display: flex; flex-direction: column; gap: 7px; }
.pm-row {
  display: grid;
  grid-template-columns: minmax(175px, 1.35fr) 1fr 94px;
  align-items: center;
  gap: 10px;
  font-size: 12px;
}
.pm-name { display: inline-flex; align-items: center; gap: 6px; color: var(--text); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.pm-tag { font-size: 10px; color: var(--text-muted); background: var(--surface-subtle); padding: 0 5px; border-radius: 4px; border: 1px solid var(--border-subtle); }
.pm-val { text-align: right; font-size: 12px; white-space: nowrap; }
.pm-val .muted { color: var(--text-muted); }

.kv-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin-bottom: 14px;
}
.netty-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  align-items: stretch;
}
.kv-box {
  padding: 11px 13px;
  border-radius: 10px;
  background: var(--surface-subtle);
  display: flex;
  flex-direction: column;
  justify-content: space-between;
}
.kv-mini {
  padding: 9px 11px;
  border-radius: 8px;
  background: var(--surface-subtle);
  display: flex;
  flex-direction: column;
  justify-content: space-between;
}
.kv-k { font-size: 12px; color: var(--text-muted); margin-bottom: 3px; }
.kv-v { font-size: 14.5px; font-weight: 650; color: var(--text); }
.kv-sub { font-size: 12px; color: var(--text-muted); margin-top: 2px; }

.sub-panel {
  padding: 14px 0 0;
  border-top: 1px solid var(--border-subtle);
  background: transparent;
}
.pool-head { display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 6px; flex-wrap: wrap; }
.pool-label { display: inline-flex; align-items: center; gap: 5px; font-weight: 600; font-size: 13px; }

.thread-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.th-cell {
  background: var(--surface-subtle);
  border-radius: 8px;
  padding: 8px 11px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.th-label { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; color: var(--text-muted); white-space: nowrap; }
.th-cell strong { font-size: 14px; }

.inbound-row {
  display: flex;
  gap: 20px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: var(--text-secondary);
}
.inbound-row strong { color: var(--text); margin-left: 4px; }
.cp-item { display: flex; flex-direction: column; gap: 4px; }
</style>
