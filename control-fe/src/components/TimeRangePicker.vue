<script setup>
import { tr } from '../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Calendar, Check, ChevronDown, ChevronLeft, ChevronRight, Clock } from 'lucide-vue-next'
import {
  PRESET_LABELS,
  calendarPresetRange,
  createRelativeRange,
  formatDateTimeLocal,
  resolveTimeRange,
  shiftTimeRange,
} from '../utils/format.js'

const props = defineProps({
  modelValue: {
    type: Object,
    required: true, // { mode: 'relative'|'absolute', preset, startLocal, endLocal, label }
  },
  presets: {
    type: Array,
    default: () => ['15m', '1h', '6h', '24h', '7d', 'today', 'yesterday'],
  },
  timeZone: {
    type: String,
    default: 'Asia/Shanghai',
  },
  maxDays: {
    type: Number,
    default: 31,
  },
  maxHours: {
    type: Number,
    default: 0, // if > 0 overrides maxDays display/check (e.g. 72h)
  },
  alignSeconds: {
    type: Number,
    default: 0, // e.g. 10 for 10s rate buckets
  },
  absoluteSupported: {
    type: Boolean,
    default: true,
  },
  unsupportedNote: {
    type: String,
    default: '',
  },
  align: {
    type: String,
    default: 'right', // 'left' | 'right'
  },
  disabled: {
    type: Boolean,
    default: false,
  },
})

const emit = defineEmits(['update:modelValue', 'change'])

const rootEl = ref(null)
const popoverEl = ref(null)
const open = ref(false)
const draftStart = ref('')
const draftEnd = ref('')
const popoverStyle = ref({})

const calendarPresetSet = new Set(['today', 'yesterday', 'day_before_to_yesterday'])

const resolved = computed(() =>
  resolveTimeRange(props.modelValue, {
    timeZone: props.timeZone,
    alignSeconds: props.alignSeconds,
  }),
)

const displayLabel = computed(() => resolved.value.label)
const unavailableReason = computed(() => props.unsupportedNote || tr('实时后端该接口暂仅支持相对预设（range），绝对时间段 from/to 已登记在 API 差异清单 B10。'))
const isAbsolute = computed(() => props.modelValue?.mode === 'absolute')

const relativePresets = computed(() => props.presets.filter(p => !calendarPresetSet.has(p)))
const calendarPresets = computed(() => props.presets.filter(p => calendarPresetSet.has(p)))

const draftResolved = computed(() => {
  if (!draftStart.value || !draftEnd.value) return null
  return resolveTimeRange(
    { mode: 'absolute', preset: '', startLocal: draftStart.value, endLocal: draftEnd.value },
    { timeZone: props.timeZone, alignSeconds: props.alignSeconds },
  )
})

const validationError = computed(() => {
  const r = draftResolved.value
  if (!r || !Number.isFinite(r.fromMs) || !Number.isFinite(r.toMs)) return tr('请填写完整的开始与结束时间')
  if (r.fromMs >= r.toMs) return tr('开始时间必须早于结束时间')
  if (props.maxHours > 0 && r.hours > props.maxHours + 0.001) {
    return tr('时间跨度不能超过 {0} 小时（当前 {1} 小时）', props.maxHours, r.hours.toFixed(1))
  }
  if (props.maxHours <= 0 && props.maxDays > 0 && r.days > props.maxDays + 0.001) {
    return tr('时间跨度不能超过 {0} 天（当前 {1} 天）', props.maxDays, r.days.toFixed(1))
  }
  return ''
})

const spanSummary = computed(() => {
  const r = draftResolved.value
  if (!r || r.durationMs <= 0) return ''
  const limit = props.maxHours > 0 ? tr('上限 {0} 小时', props.maxHours) : tr('上限 {0} 天', props.maxDays)
  if (r.hours < 48) return tr('跨度 {0} 小时 · {1}', r.hours.toFixed(1), limit)
  return tr('跨度 {0} 天 · {1}', r.days.toFixed(1), limit)
})

const canStepForward = computed(() => {
  if (!props.absoluteSupported) return false
  if (props.modelValue?.mode !== 'absolute') return false
  return resolved.value.toMs < Date.now() - 30_000
})

function syncDraftFromModel() {
  const r = resolved.value
  const withSec = props.alignSeconds > 0
  draftStart.value = props.modelValue?.startLocal || formatDateTimeLocal(new Date(r.fromMs), props.timeZone, withSec)
  draftEnd.value = props.modelValue?.endLocal || formatDateTimeLocal(new Date(r.toMs), props.timeZone, withSec)
}

function updatePosition() {
  const el = rootEl.value
  if (!el || typeof window === 'undefined') return
  const rect = el.getBoundingClientRect()
  const vw = window.innerWidth
  const vh = window.innerHeight
  const popW = Math.min(vw <= 620 ? 320 : 530, vw - 24)
  let left = props.align === 'left' ? rect.left : rect.right - popW
  if (props.align === 'right' && left < 12 && rect.left + popW <= vw - 12) {
    left = rect.left
  } else if (props.align === 'left' && left + popW > vw - 12 && rect.right - popW >= 12) {
    left = rect.right - popW
  }
  left = Math.max(12, Math.min(left, vw - popW - 12))

  const popH = popoverEl.value?.offsetHeight || 310
  const fitsBelow = rect.bottom + 6 + popH <= vh - 12
  const top = fitsBelow
    ? rect.bottom + 6
    : Math.max(12, Math.min(rect.top - popH - 6, vh - popH - 12))

  popoverStyle.value = {
    top: `${Math.round(top)}px`,
    left: `${Math.round(left)}px`,
    width: `${Math.round(popW)}px`,
  }
}

function showTopLayerPopover(el) {
  if (!el || typeof el.showPopover !== 'function') return
  try {
    if (!el.matches(':popover-open')) el.showPopover()
  } catch {
    // fallback to regular fixed positioning
  }
}

function hideTopLayerPopover(el) {
  if (!el || typeof el.hidePopover !== 'function') return
  try {
    if (el.matches(':popover-open')) el.hidePopover()
  } catch {
    // ignore if already detached
  }
}

function closePopover() {
  if (!open.value) return
  hideTopLayerPopover(popoverEl.value)
  open.value = false
}

function openPopover() {
  syncDraftFromModel()
  updatePosition()
  open.value = true
  nextTick(() => {
    showTopLayerPopover(popoverEl.value)
    updatePosition()
  })
}

function toggleOpen() {
  if (props.disabled) return
  if (open.value) closePopover()
  else openPopover()
}

function commitSelection(next) {
  emit('update:modelValue', next)
  emit('change', next)
  closePopover()
}

function selectPreset(preset) {
  if (calendarPresetSet.has(preset) && !props.absoluteSupported) return
  const next = calendarPresetSet.has(preset)
    ? calendarPresetRange(preset, props.timeZone)
    : createRelativeRange(preset, props.timeZone)
  if (!next) return
  draftStart.value = next.startLocal
  draftEnd.value = next.endLocal
  commitSelection(next)
}

function applyAbsolute() {
  if (!props.absoluteSupported || validationError.value) return
  commitSelection({
    mode: 'absolute',
    preset: '',
    startLocal: draftStart.value,
    endLocal: draftEnd.value,
    label: '',
  })
}

function stepWindow(dir) {
  if (props.disabled || !props.absoluteSupported) return
  if (dir > 0 && !canStepForward.value) return
  const next = shiftTimeRange(props.modelValue, dir, { timeZone: props.timeZone })
  commitSelection(next)
}

function onDocClick(e) {
  if (!open.value) return
  if (rootEl.value?.contains(e.target) || popoverEl.value?.contains(e.target)) return
  closePopover()
}

function onDocKeydown(e) {
  if (open.value && e.key === 'Escape') {
    e.preventDefault()
    e.stopPropagation()
    closePopover()
  }
}

function onViewportChange() {
  if (open.value) updatePosition()
}

watch(() => props.modelValue, () => {
  if (open.value) syncDraftFromModel()
}, { deep: true })

onMounted(() => {
  document.addEventListener('mousedown', onDocClick)
  document.addEventListener('keydown', onDocKeydown, true)
  window.addEventListener('resize', onViewportChange)
  window.addEventListener('scroll', onViewportChange, true)
})
onBeforeUnmount(() => {
  hideTopLayerPopover(popoverEl.value)
  document.removeEventListener('mousedown', onDocClick)
  document.removeEventListener('keydown', onDocKeydown, true)
  window.removeEventListener('resize', onViewportChange)
  window.removeEventListener('scroll', onViewportChange, true)
})
</script>

<template>
  <div ref="rootEl" class="trp-root">
    <div class="trp-group">
      <button
        type="button"
        class="trp-step"
        :disabled="disabled || !absoluteSupported"
        :title="absoluteSupported ? tr('向前平移一个时间窗口') : unavailableReason"
        :aria-label="tr('上一时间段')"
        @click="stepWindow(-1)"
      >
        <ChevronLeft :size="14" :stroke-width="2" />
      </button>

      <button
        type="button"
        class="trp-trigger"
        :class="{ open, absolute: isAbsolute }"
        :disabled="disabled"
        :aria-expanded="open"
        @click="toggleOpen"
      >
        <Calendar v-if="isAbsolute" :size="13.5" :stroke-width="1.9" class="trp-ic" />
        <Clock v-else :size="13.5" :stroke-width="1.9" class="trp-ic" />
        <span class="trp-label num" :title="isAbsolute ? displayLabel : undefined">{{ displayLabel }}</span>
        <span v-if="isAbsolute" class="trp-tz mono">{{ timeZone.split('/').pop() }}</span>
        <ChevronDown :size="13" :stroke-width="2" class="trp-caret" :class="{ rotated: open }" />
      </button>

      <button
        type="button"
        class="trp-step"
        :disabled="disabled || !canStepForward"
        :title="tr('向后平移一个时间窗口')"
        :aria-label="tr('下一时间段')"
        @click="stepWindow(1)"
      >
        <ChevronRight :size="14" :stroke-width="2" />
      </button>
    </div>

    <div
      v-if="open"
      ref="popoverEl"
      popover="manual"
      class="trp-popover"
      :style="popoverStyle"
    >
      <!-- Left: Absolute Time Range -->
      <div class="trp-abs">
        <div class="trp-col-head">
          <span>{{ tr('绝对时间范围') }}</span>
          <span class="badge mono" style="font-size: 10.5px">{{ timeZone }}</span>
        </div>

        <div class="trp-field">
          <label>{{ tr('开始时间 (From)') }}</label>
          <input
            v-model="draftStart"
            type="datetime-local"
            :step="alignSeconds > 0 ? alignSeconds : 60"
            class="input num trp-dt"
            :disabled="!absoluteSupported"
          />
        </div>

        <div class="trp-field">
          <label>{{ tr('结束时间 (To)') }}</label>
          <input
            v-model="draftEnd"
            type="datetime-local"
            :step="alignSeconds > 0 ? alignSeconds : 60"
            class="input num trp-dt"
            :disabled="!absoluteSupported"
          />
        </div>

        <div v-if="calendarPresets.length" class="trp-cal-bar">
          <button
            v-for="cp in calendarPresets"
            :key="cp"
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-soft': modelValue?.preset === cp }"
            :disabled="!absoluteSupported"
            @click="selectPreset(cp)"
          >
            {{ PRESET_LABELS[cp] || cp }}
          </button>
        </div>

        <div v-if="!absoluteSupported" class="trp-note">
          {{ unavailableReason }}
        </div>
        <div v-else-if="validationError" class="trp-err">
          {{ validationError }}
        </div>
        <div v-else-if="spanSummary" class="trp-span num">
          {{ spanSummary }}
        </div>

        <div class="trp-abs-foot">
          <button
            type="button"
            class="btn btn-primary btn-sm"
            style="width: 100%; justify-content: center"
            :disabled="!absoluteSupported || Boolean(validationError)"
            @click="applyAbsolute"
          >
            {{ tr('应用时间范围') }}
          </button>
        </div>
      </div>

      <!-- Right: Quick Relative Ranges -->
      <div class="trp-quick">
        <div class="trp-col-head"><span>{{ tr('快速相对区间') }}</span></div>
        <div class="trp-preset-list">
          <button
            v-for="p in relativePresets"
            :key="p"
            type="button"
            class="trp-preset-item"
            :class="{ active: modelValue?.mode === 'relative' && modelValue?.preset === p }"
            @click="selectPreset(p)"
          >
            <span>{{ PRESET_LABELS[p] || p }}</span>
            <Check v-if="modelValue?.mode === 'relative' && modelValue?.preset === p" :size="13" :stroke-width="2.2" />
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.trp-root {
  position: relative;
  display: inline-flex;
  max-width: 100%;
  min-width: 0;
  align-items: center;
  height: 34px;
}
.trp-group {
  display: inline-flex;
  align-items: center;
  height: 34px;
  box-sizing: border-box;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-strong);
  background: var(--surface);
  overflow: hidden;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.03);
}
.trp-step {
  display: inline-flex;
  flex-shrink: 0;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 100%;
  border: 0;
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease;
}
.trp-step:hover:not(:disabled) { background: var(--surface-subtle); color: var(--text); }
.trp-step:disabled { opacity: 0.35; cursor: not-allowed; }
.trp-trigger {
  display: inline-flex;
  min-width: 0;
  align-items: center;
  gap: 6px;
  height: 100%;
  padding: 0 11px;
  border: 0;
  border-left: 1px solid var(--border-subtle);
  border-right: 1px solid var(--border-subtle);
  background: transparent;
  color: var(--text);
  font-size: 12.5px;
  font-weight: 550;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color 140ms ease;
}
.trp-trigger:hover:not(:disabled),
.trp-trigger.open { background: var(--surface-subtle); }
.trp-trigger.absolute .trp-ic { color: var(--accent); }
.trp-ic { color: var(--text-secondary); flex-shrink: 0; }
.trp-label { max-width: 280px; overflow: hidden; text-overflow: ellipsis; }
.trp-tz {
  font-size: 10.5px;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--accent-soft);
  color: var(--accent-soft-text);
}
.trp-caret { color: var(--text-muted); transition: transform 160ms ease; flex-shrink: 0; }
.trp-caret.rotated { transform: rotate(180deg); }

.trp-popover {
  position: fixed;
  inset: auto;
  margin: 0;
  padding: 0;
  z-index: 1200;
  width: 530px;
  max-width: calc(100vw - 24px);
  display: grid;
  grid-template-columns: 1.4fr 0.9fr;
  background: var(--surface);
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: 12px;
  box-shadow: 0 18px 42px rgba(15, 23, 42, 0.16), 0 2px 8px rgba(15, 23, 42, 0.06);
  overflow: hidden;
}

.trp-abs {
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  border-right: 1px solid var(--border-subtle);
}
.trp-quick {
  padding: 14px 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  background: var(--surface-subtle);
}
.trp-col-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  font-weight: 650;
  color: var(--text-secondary);
  padding: 0 2px;
}
.trp-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.trp-field label {
  font-size: 11.5px;
  font-weight: 500;
  color: var(--text-muted);
}
.trp-dt {
  height: 34px;
  font-size: 12.5px;
  width: 100%;
}
.trp-cal-bar {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.trp-span {
  font-size: 11.5px;
  color: var(--text-secondary);
  background: var(--surface-subtle);
  padding: 5px 8px;
  border-radius: 7px;
}
.trp-err {
  font-size: 11.5px;
  color: var(--danger);
  background: var(--danger-soft);
  padding: 6px 8px;
  border-radius: 7px;
  line-height: 1.4;
}
.trp-note {
  font-size: 11.5px;
  color: var(--info);
  background: var(--info-soft);
  padding: 7px 9px;
  border-radius: 7px;
  line-height: 1.45;
}
.trp-abs-foot {
  margin-top: auto;
  padding-top: 2px;
}
.trp-preset-list {
  display: flex;
  flex-direction: column;
  gap: 2px;
  max-height: 260px;
  overflow-y: auto;
}
.trp-preset-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  padding: 7px 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--text);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  text-align: left;
  transition: background-color 120ms ease, color 120ms ease;
}
.trp-preset-item:hover { background: rgba(0, 0, 0, 0.05); }
.trp-preset-item.active {
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  font-weight: 600;
}

@media (max-width: 620px) {
  .trp-popover {
    grid-template-columns: 1fr;
    width: 320px;
  }
  .trp-abs { border-right: 0; border-bottom: 1px solid var(--border-subtle); }
}
</style>
