<script setup>
import { locale, tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { Search } from 'lucide-vue-next'

const props = defineProps({
  labels: { type: Array, required: true },
  series: { type: Array, required: true },
  unit: { type: String, default: '' },
  unitPrefix: { type: String, default: '' },
  statMode: { type: String, default: 'avg' },
  legendMode: { type: String, default: 'side' },
  areaSingle: { type: Boolean, default: false },
  allowNegative: { type: Boolean, default: false },
  height: { type: Number, default: 220 },
})

const plotRef = ref(null)
const measuredW = ref(720)
const hoverIdx = ref(-1)
const soloKey = ref('')
const legendQuery = ref('')

let ro = null
const gradId = `msAreaGrad-${Math.random().toString(36).slice(2, 8)}`

const chartW = computed(() => Math.max(240, measuredW.value))
const chartH = computed(() => props.height)
const padL = computed(() => (props.unitPrefix ? 60 : 50))
const padR = 16
const padT = 16
const padB = 28

const showSideLegend = computed(() => props.legendMode === 'side' && props.series.length > 1)
const showTopLegend = computed(() => props.legendMode === 'top' && props.series.length > 0)

function toValidNumber(raw) {
  if (raw === null || raw === undefined || raw === '') return null
  const n = Number(raw)
  if (!Number.isFinite(n)) return null
  if (!props.allowNegative && n < 0) return null
  return n
}

const visibleSeries = computed(() => {
  if (!soloKey.value) return props.series
  const match = props.series.filter(s => s.key === soloKey.value)
  return match.length ? match : props.series
})

const legendRows = computed(() => {
  const q = legendQuery.value.trim().toLowerCase()
  return props.series
    .map(s => {
      const valid = (s.values || []).map(toValidNumber).filter(v => v !== null)
      const hasData = valid.length > 0
      const sum = hasData ? valid.reduce((a, b) => a + b, 0) : null
      const peak = hasData ? Math.max(...valid) : null
      const avg = hasData ? sum / valid.length : null
      const latest = hasData ? valid[valid.length - 1] : null
      return {
        ...s,
        hasData,
        sum,
        peak,
        avg,
        latest,
        primaryStat: props.statMode === 'sum' ? sum : avg,
      }
    })
    .filter(r => !q || r.label.toLowerCase().includes(q))
    .sort((a, b) => (b.primaryStat ?? -Infinity) - (a.primaryStat ?? -Infinity))
})

function niceCeil(raw) {
  const v = Math.max(Math.abs(raw) * 1.12, 0.1)
  const exp = Math.floor(Math.log10(v))
  const mag = 10 ** exp
  const norm = v / mag
  const step = norm <= 1 ? 1 : norm <= 2 ? 2 : norm <= 2.5 ? 2.5 : norm <= 4 ? 4 : norm <= 5 ? 5 : norm <= 6 ? 6 : norm <= 8 ? 8 : 10
  return step * mag
}

const spec = computed(() => {
  const pts = props.labels || []
  const w = chartW.value
  const left = padL.value
  const plotW = Math.max(80, w - left - padR)
  const plotH = Math.max(60, chartH.value - padT - padB)
  const xStep = pts.length > 1 ? plotW / (pts.length - 1) : 0
  const xAt = (i) => left + i * xStep
  const hitW = Math.max(18, Math.min(48, xStep || 40))
  const estLabelW = (s) => Math.max(28, String(s || '').length * 7.2)
  const maxLabelW = pts.reduce((m, s) => Math.max(m, estLabelW(s)), 44)
  const xTickSet = new Set()
  if (pts.length === 1) {
    xTickSet.add(0)
  } else if (pts.length > 1) {
    const last = pts.length - 1
    const gapPx = 12
    const lastLeftEdge = xAt(last) - estLabelW(pts[last]) - gapPx
    xTickSet.add(0)
    let prevRightEdge = xAt(0) + estLabelW(pts[0])
    const targetCount = Math.min(pts.length, 9, Math.max(2, Math.floor((plotW + gapPx) / (maxLabelW + 16))))
    for (let k = 1; k < targetCount - 1; k++) {
      const idx = Math.round((k * last) / (targetCount - 1))
      if (idx <= 0 || idx >= last || xTickSet.has(idx)) continue
      const half = estLabelW(pts[idx]) / 2
      const leftEdge = xAt(idx) - half
      const rightEdge = xAt(idx) + half
      if (leftEdge >= prevRightEdge + gapPx && rightEdge <= lastLeftEdge) {
        xTickSet.add(idx)
        prevRightEdge = rightEdge
      }
    }
    if (lastLeftEdge >= prevRightEdge) xTickSet.add(last)
  }

  const allValid = visibleSeries.value.flatMap(s => (s.values || []).map(toValidNumber)).filter(v => v !== null)
  const rawMax = allValid.length ? Math.max(0, ...allValid) : 0
  const rawMin = props.allowNegative && allValid.length ? Math.min(0, ...allValid) : 0
  let yMax = rawMax > 0 ? niceCeil(rawMax) : (rawMin < 0 ? 0 : 2)
  if (props.unit === '%' && rawMax <= 100 && yMax > 100) yMax = 100
  const yMin = rawMin < 0 ? -niceCeil(Math.abs(rawMin)) : 0
  const span = Math.max(0.1, yMax - yMin)
  const yAt = (v) => padT + plotH - ((v - yMin) / span) * plotH
  const zeroY = yAt(0)

  const lines = visibleSeries.value.map(s => {
    const segments = []
    const dots = []
    let cur = []
    for (let i = 0; i < pts.length; i++) {
      const val = toValidNumber(s.values?.[i])
      if (val === null) {
        if (cur.length) { segments.push(cur); cur = [] }
      } else {
        const pt = { x: xAt(i), y: yAt(val), val, idx: i }
        cur.push(pt)
        dots.push(pt)
      }
    }
    if (cur.length) segments.push(cur)

    const polylines = segments
      .filter(seg => seg.length >= 2)
      .map(seg => seg.map(c => `${c.x.toFixed(1)},${c.y.toFixed(1)}`).join(' '))

    const areaPaths = props.areaSingle && visibleSeries.value.length === 1
      ? segments
          .filter(seg => seg.length >= 2)
          .map(seg =>
            `M ${seg[0].x.toFixed(1)} ${zeroY.toFixed(1)} ` +
            seg.map(c => `L ${c.x.toFixed(1)} ${c.y.toFixed(1)}`).join(' ') +
            ` L ${seg[seg.length - 1].x.toFixed(1)} ${zeroY.toFixed(1)} Z`
          )
      : []

    return { ...s, dots, polylines, areaPaths }
  })

  const fmtTick = (val) => {
    const sign = val < 0 ? '-' : ''
    const abs = Math.abs(val)
    if (props.unit === 'M') return `${sign}${props.unitPrefix}${Number.isInteger(abs) ? abs : Number(abs.toFixed(1))}M`
    if (abs > 0 && abs < 2 && !Number.isInteger(abs)) {
      const decimals = abs < 0.2 ? 2 : 1
      return `${sign}${props.unitPrefix}${Number(abs.toFixed(decimals))}`
    }
    return `${sign}${props.unitPrefix}${Math.round(abs).toLocaleString(locale.value)}`
  }
  const tickVals = yMin < 0 ? [yMin, 0, yMax] : [0, yMax * 0.5, yMax]
  const yTicks = tickVals.map(val => ({ y: yAt(val), label: fmtTick(val), isZero: val === 0 && yMin < 0 }))

  return { lines, yTicks, xAt, plotH, hitW, xTickSet }
})

const hoveredItems = computed(() => {
  if (hoverIdx.value < 0) return []
  return visibleSeries.value
    .map(s => {
      const raw = s.values?.[hoverIdx.value]
      return { key: s.key, label: s.label, color: s.color, raw, val: toValidNumber(raw) }
    })
    .sort((a, b) => (b.val ?? -Infinity) - (a.val ?? -Infinity))
})

const tooltipLeftPct = computed(() => {
  if (hoverIdx.value < 0 || !props.labels.length) return 50
  const ratio = hoverIdx.value / Math.max(1, props.labels.length - 1)
  return ratio > 0.58 ? Math.max(4, ratio * 100 - 38) : Math.min(62, ratio * 100 + 3)
})

function toggleSolo(key) {
  soloKey.value = soloKey.value === key ? '' : key
}

function fmtVal(v) {
  if (v === null || v === undefined) return tr('未知')
  const sign = v < 0 ? '-' : ''
  const abs = Math.abs(v)
  if (props.unit === 'M') return `${sign}${props.unitPrefix}${abs.toFixed(1)}M`
  if (abs > 0 && abs < 10 && !Number.isInteger(abs)) {
    return `${sign}${props.unitPrefix}${Number(abs.toFixed(2))}${props.unit}`
  }
  return `${sign}${props.unitPrefix}${Math.round(abs).toLocaleString(locale.value)}${props.unit}`
}

onMounted(() => {
  const el = plotRef.value
  if (!el) return
  const update = () => {
    const w = Math.round(el.clientWidth || 0)
    if (w > 120) measuredW.value = w
  }
  update()
  if (typeof ResizeObserver !== 'undefined') {
    ro = new ResizeObserver(update)
    ro.observe(el)
  }
})

onBeforeUnmount(() => {
  ro?.disconnect()
})
</script>

<template>
  <div>
    <div v-if="showTopLegend" class="ms-top-legend">
      <button
        v-for="s in series"
        :key="s.key"
        type="button"
        class="ms-top-pill"
        :class="{ active: soloKey === s.key, dimmed: soloKey && soloKey !== s.key }"
        :aria-pressed="soloKey === s.key"
        @click="toggleSolo(s.key)"
      >
        <span class="dot" :style="{ background: s.color }" />
        <span>{{ s.label }}</span>
      </button>
      <span class="ms-top-hint">{{ tr('悬停节点查看精确读数（空档代表缺失/未知）') }}</span>
    </div>

    <div class="ms-layout" :class="{ 'ms-single': !showSideLegend }">
      <div ref="plotRef" class="ms-plot" :style="{ height: chartH + 'px' }" @mouseleave="hoverIdx = -1">
        <svg :viewBox="`0 0 ${chartW} ${chartH}`" :width="chartW" :height="chartH" class="ms-svg">
          <defs>
            <linearGradient :id="gradId" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stop-color="#0071e3" stop-opacity="0.22" />
              <stop offset="100%" stop-color="#0071e3" stop-opacity="0.01" />
            </linearGradient>
          </defs>
          <g v-for="t in spec.yTicks" :key="t.y">
            <line
              :x1="padL"
              :y1="t.y"
              :x2="chartW - padR"
              :y2="t.y"
              :stroke="t.isZero ? 'rgba(0,0,0,0.18)' : 'rgba(0,0,0,0.06)'"
              :stroke-dasharray="t.isZero ? '' : '3 3'"
            />
            <text :x="padL - 8" :y="t.y + 4" text-anchor="end" font-size="11" fill="#636366">{{ t.label }}</text>
          </g>

          <g v-for="l in spec.lines" :key="l.key">
            <path v-for="(ap, idx) in l.areaPaths" :key="'a' + idx" :d="ap" :fill="`url(#${gradId})`" />
            <polyline
              v-for="(poly, idx) in l.polylines"
              :key="'p' + idx"
              :points="poly"
              fill="none"
              :stroke="l.color"
              :stroke-width="soloKey === l.key ? 2.6 : 1.9"
              stroke-linecap="round"
              stroke-linejoin="round"
              class="ms-line"
            />
            <circle
              v-for="c in l.dots"
              :key="c.idx"
              :cx="c.x"
              :cy="c.y"
              :r="hoverIdx === c.idx ? 4.2 : 2.1"
              :fill="l.color"
              stroke="#fff"
              stroke-width="1.2"
              class="ms-dot"
            />
          </g>

          <line
            v-if="hoverIdx >= 0"
            :x1="spec.xAt(hoverIdx)"
            :y1="padT"
            :x2="spec.xAt(hoverIdx)"
            :y2="padT + spec.plotH"
            stroke="rgba(0,113,227,0.32)"
            stroke-dasharray="3 3"
          />

          <g v-for="(lb, i) in labels" :key="lb + '-' + i">
            <text
              v-if="spec.xTickSet.has(i)"
              :x="spec.xAt(i)"
              :y="chartH - 7"
              :text-anchor="i === 0 ? 'start' : (i === labels.length - 1 ? 'end' : 'middle')"
              font-size="11"
              fill="#636366"
            >
              {{ lb }}
            </text>
            <rect :x="spec.xAt(i) - spec.hitW / 2" :y="padT" :width="spec.hitW" :height="spec.plotH" fill="transparent" style="cursor: crosshair" @mouseenter="hoverIdx = i" />
          </g>
        </svg>

        <Transition name="tip-fade">
          <div v-if="hoverIdx >= 0 && hoveredItems.length" class="ms-tooltip" :style="{ left: tooltipLeftPct + '%' }">
            <div class="tt-head">
              <strong>{{ labels[hoverIdx] }}</strong>
              <span>Top {{ Math.min(8, hoveredItems.length) }} / {{ hoveredItems.length }}</span>
            </div>
            <div class="tt-list">
              <div v-for="item in hoveredItems.slice(0, 8)" :key="item.key" class="tt-row">
                <span class="tt-name">
                  <span class="dot" :style="{ background: item.color }" />
                  <span class="mono">{{ item.label }}</span>
                </span>
                <strong class="num" :style="{ color: item.val === null ? 'var(--text-muted)' : '' }">
                  <slot name="hover-value" :value="item.raw">{{ fmtVal(item.val) }}</slot>
                </strong>
              </div>
            </div>
          </div>
        </Transition>
      </div>

      <div v-if="showSideLegend" class="ms-legend-col" :style="{ height: chartH + 'px' }">
        <div class="ms-legend">
          <div class="lg-tools">
            <div v-if="series.length > 5" class="lg-search">
              <Search :size="12" class="lg-s-icon" />
              <input v-model="legendQuery" class="lg-input" :placeholder="tr('筛 {0} 条曲线…', series.length)" />
            </div>
            <span v-else class="lg-caption">{{ tr('共 {0} 条曲线（点击独显）', series.length) }}</span>
            <button v-if="soloKey" type="button" class="lg-reset" @click="soloKey = ''">{{ tr('全部') }}</button>
          </div>
          <div class="lg-head">
            <span>{{ tr('曲线名称') }}</span>
            <span>{{ statMode === 'sum' ? tr('合计') : tr('均值') }}</span>
            <span>{{ tr('峰值') }}</span>
          </div>
          <div class="lg-scroll">
            <button
              v-for="r in legendRows"
              :key="r.key"
              type="button"
              class="lg-row"
              :class="{ active: soloKey === r.key, dimmed: soloKey && soloKey !== r.key }"
              :aria-pressed="soloKey === r.key"
              @click="toggleSolo(r.key)"
              :title="tr('点击独显或还原 {0}', r.label)"
            >
              <span class="lg-name">
                <span class="dot" :style="{ background: r.color }" />
                <span class="mono">{{ r.label }}</span>
              </span>
              <span class="num lg-val">{{ fmtVal(r.primaryStat) }}</span>
              <span class="num lg-peak">{{ fmtVal(r.peak) }}</span>
            </button>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.ms-top-legend { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px; }
.ms-top-pill { display: inline-flex; align-items: center; gap: 5px; padding: 2px 8px; border-radius: 6px; border: 1px solid transparent; background: transparent; font-size: 12px; color: var(--text-secondary); cursor: pointer; transition: background-color 140ms ease, opacity 140ms ease; }
.ms-top-pill:hover { background: var(--surface-hover); color: var(--text); }
.ms-top-pill.active { background: var(--accent-soft); color: var(--accent); font-weight: 600; }
.ms-top-pill.dimmed { opacity: 0.4; }
.ms-top-hint { margin-left: auto; font-size: 11.5px; color: var(--text-muted); }

.ms-layout { display: grid; grid-template-columns: minmax(0, 1fr) 340px; gap: 16px; align-items: stretch; }
.ms-layout.ms-single { grid-template-columns: 1fr; }
@media (max-width: 860px) { .ms-layout { grid-template-columns: 1fr; } }

.ms-plot { position: relative; min-width: 0; width: 100%; }
.ms-svg { width: 100%; height: 100%; display: block; }
.ms-line { transition: stroke-width 150ms ease, opacity 150ms ease; }
.ms-dot { transition: r 120ms ease; }

.ms-legend-col { position: relative; min-width: 0; }
.ms-legend { position: absolute; inset: 0; border: 1px solid var(--border-subtle); border-radius: 10px; background: var(--surface-subtle); padding: 9px; display: flex; flex-direction: column; gap: 6px; }
@media (max-width: 860px) {
  .ms-legend-col { height: auto !important; }
  .ms-legend { position: static; max-height: 220px; }
}

.ms-tooltip { position: absolute; top: 10px; width: 224px; max-height: 200px; overflow-y: auto; background: rgba(255, 255, 255, 0.96); backdrop-filter: blur(12px); border: 1px solid var(--border); border-radius: 10px; box-shadow: 0 8px 24px rgba(0, 0, 0, 0.1); padding: 8px 10px; pointer-events: none; z-index: 6; }
.tip-fade-enter-active { transition: opacity 140ms cubic-bezier(0.22, 1, 0.36, 1), transform 140ms cubic-bezier(0.22, 1, 0.36, 1); }
.tip-fade-leave-active { transition: opacity 90ms ease-out; }
.tip-fade-enter-from, .tip-fade-leave-to { opacity: 0; transform: translateY(3px); }

.tt-head { display: flex; justify-content: space-between; font-size: 11.5px; color: var(--text-muted); padding-bottom: 5px; margin-bottom: 5px; border-bottom: 1px solid var(--border-subtle); }
.tt-head strong { color: var(--text); }
.tt-list { display: flex; flex-direction: column; gap: 4px; }
.tt-row { display: flex; justify-content: space-between; align-items: center; gap: 8px; font-size: 11.5px; }
.tt-row strong { white-space: nowrap; flex-shrink: 0; }
.tt-name { display: inline-flex; align-items: center; gap: 5px; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--text-secondary); }
.dot { width: 7px; height: 7px; border-radius: 999px; flex-shrink: 0; }

.lg-tools { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }
.lg-search { position: relative; flex: 1; min-width: 0; }
.lg-s-icon { position: absolute; left: 8px; top: 7px; color: var(--text-muted); pointer-events: none; }
.lg-input { width: 100%; height: 26px; padding: 0 8px 0 24px; border: 1px solid var(--border); border-radius: 7px; background: #fff; font-size: 12px; color: var(--text); }
.lg-caption { font-size: 11.5px; color: var(--text-muted); flex: 1; }
.lg-reset { border: 0; background: rgba(0, 113, 227, 0.12); color: var(--accent); border-radius: 6px; padding: 3px 8px; font-size: 11.5px; font-weight: 600; cursor: pointer; flex-shrink: 0; white-space: nowrap; }
.lg-head { display: grid; grid-template-columns: minmax(0, 1fr) 54px 54px; gap: 6px; padding: 0 6px; font-size: 11.5px; font-weight: 600; color: var(--text-muted); flex-shrink: 0; }
.lg-head span:not(:first-child) { text-align: right; }

.lg-scroll { flex: 1; min-height: 0; overflow-y: auto; display: flex; flex-direction: column; gap: 2px; }
.lg-row { display: grid; grid-template-columns: minmax(0, 1fr) 54px 54px; gap: 6px; align-items: center; padding: 4px 6px; border: 0; border-radius: 6px; background: transparent; cursor: pointer; text-align: left; font-size: 11.5px; color: var(--text); transition: background-color 120ms ease, opacity 120ms ease; }
.lg-row:hover { background: rgba(0, 0, 0, 0.04); }
.lg-row.active { background: #fff; box-shadow: 0 1px 3px rgba(0, 0, 0, 0.08); font-weight: 600; }
.lg-row.dimmed { opacity: 0.42; }
.lg-name { display: inline-flex; align-items: center; gap: 6px; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.lg-val, .lg-peak { text-align: right; font-size: 11px; color: var(--text-secondary); }
.lg-row.active .lg-val { color: var(--text); }
</style>
