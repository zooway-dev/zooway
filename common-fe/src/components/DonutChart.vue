<script setup>
import { ElTooltip } from '../utils/ui.js'
import { tr } from '../i18n.js'
import { computed, ref } from 'vue'

const props = defineProps({
  items: { type: Array, required: true }, // [{ key?, label, value, valueText?, valueTitle?, pct?, color? }]
  centerValue: { type: String, default: '' },
  centerLabel: { type: String, default: '' },
  size: { type: Number, default: 132 },
  strokeWidth: { type: Number, default: 18 },
  monoLabels: { type: Boolean, default: false },
  scrollable: { type: Boolean, default: true },
  maxArcs: { type: Number, default: 6 },
})

const hoveredKey = ref('')
const palette = ['#0071e3', '#34c759', '#ff9500', '#5856d6', '#af52de', '#00a3c4', '#e11d48', '#10b981', '#f59e0b', '#64748b']

const model = computed(() => {
  const valid = (props.items || []).filter(r => Number(r.value || 0) > 0)
  const total = Math.max(1, valid.reduce((s, r) => s + Number(r.value || 0), 0))
  const list = valid.map((item, idx) => ({
    ...item,
    _key: item.key ?? item.label,
    pct: item.pct != null ? Number(item.pct) : (Number(item.value || 0) / total) * 100,
    color: item.color || (idx < props.maxArcs ? palette[idx % palette.length] : '#94a3b8'),
  }))

  const arcItems = list.slice(0, props.maxArcs)
  const restSum = list.slice(props.maxArcs).reduce((s, r) => s + Number(r.value || 0), 0)
  if (restSum > 0) {
    arcItems.push({ _key: '__other__', label: tr('其他'), value: restSum, pct: (restSum / total) * 100, color: '#cbd5e1' })
  }

  const cx = props.size / 2
  const r = Math.max(24, cx - props.strokeWidth / 2 - 4)
  const c = 2 * Math.PI * r
  let offset = 0
  const arcs = arcItems.map(item => {
    const len = (Number(item.value || 0) / total) * c
    const arc = { ...item, dash: `${len.toFixed(2)} ${(c - len).toFixed(2)}`, offset: (-offset).toFixed(2) }
    offset += len
    return arc
  })
  return { cx, r, arcs, list }
})
</script>

<template>
  <div class="dn-layout">
    <div class="dn-box" :style="{ width: size + 'px', height: size + 'px' }">
      <svg :viewBox="`0 0 ${size} ${size}`" class="dn-svg">
        <circle :cx="model.cx" :cy="model.cx" :r="model.r" fill="none" stroke="rgba(118,118,128,0.12)" :stroke-width="strokeWidth" />
        <circle
          v-for="s in model.arcs"
          :key="s._key"
          :cx="model.cx"
          :cy="model.cx"
          :r="model.r"
          fill="none"
          :stroke="s.color"
          :stroke-width="hoveredKey === s._key ? strokeWidth + 3 : strokeWidth"
          :stroke-dasharray="s.dash"
          :stroke-dashoffset="s.offset"
          :opacity="hoveredKey && hoveredKey !== s._key ? 0.35 : 1"
          :transform="`rotate(-90 ${model.cx} ${model.cx})`"
          class="dn-arc"
          @mouseenter="hoveredKey = s._key"
          @mouseleave="hoveredKey = ''"
        />
      </svg>
      <div class="dn-center num">
        <strong>{{ centerValue }}</strong>
        <span>{{ centerLabel }}</span>
      </div>
    </div>

    <div class="dn-legend" :class="{ 'dn-scroll': scrollable }">
      <div v-if="!model.list.length" class="dn-empty">{{ tr('暂无占比数据') }}</div>
      <div
        v-for="s in model.list"
        :key="s._key"
        class="dn-row"
        :class="{ active: hoveredKey === s._key, dimmed: hoveredKey && hoveredKey !== s._key }"
        @mouseenter="hoveredKey = s._key"
        @mouseleave="hoveredKey = ''"
      >
        <span class="dn-name">
          <span class="dn-dot" :style="{ background: s.color }" />
          <span :class="{ mono: monoLabels }">{{ s.label }}</span>
        </span>
        <span class="dn-val num">
          <ElTooltip :content="s.valueTitle" :disabled="!s.valueTitle"><strong>{{ s.valueText ?? s.value }}</strong></ElTooltip>
          <span class="dn-pct">{{ s.pct.toFixed(1) }}%</span>
        </span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.dn-layout { display: flex; align-items: center; gap: 20px; min-width: 0; }
@media (max-width: 560px) {
  .dn-layout { flex-direction: column; align-items: stretch; }
  .dn-box { margin: 0 auto; }
}
.dn-box { position: relative; flex-shrink: 0; }
.dn-svg { width: 100%; height: 100%; display: block; overflow: visible; }
.dn-arc { cursor: pointer; transition: stroke-width 150ms cubic-bezier(0.22, 1, 0.36, 1), opacity 150ms ease; }
.dn-center {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  pointer-events: none;
}
.dn-center strong { font-size: 15.5px; font-weight: 650; color: var(--text); line-height: 1.15; }
.dn-center span { font-size: 11.5px; color: var(--text-muted); margin-top: 2px; }
.dn-legend { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 5px; }
.dn-scroll { max-height: 214px; overflow-y: auto; padding-right: 4px; }
.dn-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 6px;
  border-radius: 6px;
  font-size: 12.5px;
  transition: background-color 140ms ease, opacity 140ms ease;
}
.dn-row.active { background: var(--surface-hover); }
.dn-row.dimmed { opacity: 0.45; }
.dn-name { display: inline-flex; align-items: center; gap: 7px; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--text); }
.dn-dot { width: 7px; height: 7px; border-radius: 999px; flex-shrink: 0; }
.dn-val { display: inline-flex; align-items: baseline; gap: 8px; flex-shrink: 0; }
.dn-pct { font-size: 11.5px; color: var(--text-muted); min-width: 38px; text-align: right; }
.dn-empty { font-size: 12px; color: var(--text-muted); padding: 6px 2px; }
</style>
