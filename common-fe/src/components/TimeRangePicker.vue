<script setup>
import { ElButton, ElDatePicker, ElTag, ElTooltip } from '../utils/ui.js'
import { locale, tr } from '../i18n.js'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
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
  modelValue: { type: Object, required: true },
  presets: { type: Array, default: () => ['15m', '1h', '6h', '24h', '7d', 'today', 'yesterday'] },
  timeZone: { type: String, default: 'Asia/Shanghai' },
  maxDays: { type: Number, default: 31 },
  maxHours: { type: Number, default: 0 },
  alignSeconds: { type: Number, default: 0 },
  absoluteSupported: { type: Boolean, default: true },
  unsupportedNote: { type: String, default: '' },
  align: { type: String, default: 'right' },
  disabled: { type: Boolean, default: false },
})

const emit = defineEmits(['update:modelValue', 'change'])

const rootEl = ref(null)
const popupId = useId()
const popoverEl = ref(null)
const open = ref(false)
const draftStart = ref('')
const draftEnd = ref('')
const dateFormat = computed(() => props.alignSeconds > 0 ? 'YYYY-MM-DD HH:mm:ss' : 'YYYY-MM-DD HH:mm')
const valueFormat = computed(() => dateFormat.value.replace(' ', '[T]'))
const popoverStyle = ref({})

const calendarPresetSet = new Set(['today', 'yesterday', 'day_before_to_yesterday'])

const resolved = computed(() =>
  resolveTimeRange(props.modelValue, { timeZone: props.timeZone, alignSeconds: props.alignSeconds }),
)

const defaultNote = computed(() => props.unsupportedNote || tr('该接口暂仅支持相对时间范围。'))
const displayLabel = computed(() => resolved.value.label)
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
  if (!props.absoluteSupported || props.modelValue?.mode !== 'absolute') return false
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
  const popover = popoverEl.value
  if (!el || !popover || typeof window === 'undefined') return
  const rect = el.getBoundingClientRect()
  const vw = window.innerWidth
  const vh = window.innerHeight
  // The media query owns the column count and width. Anchor the painted
  // box so the two cannot diverge after a resize or browser zoom.
  const { width: popW, height: popH } = popover.getBoundingClientRect()
  let left = props.align === 'left' ? rect.left : rect.right - popW
  if (props.align === 'right' && left < 12 && rect.left + popW <= vw - 12) left = rect.left
  else if (props.align === 'left' && left + popW > vw - 12 && rect.right - popW >= 12) left = rect.right - popW
  left = Math.max(12, Math.min(left, vw - popW - 12))

  const fitsBelow = rect.bottom + 8 + popH <= vh - 12
  const top = fitsBelow ? rect.bottom + 8 : Math.max(12, Math.min(rect.top - popH - 8, vh - popH - 12))
  popoverStyle.value = { top: `${Math.round(top)}px`, left: `${Math.round(left)}px` }
}

function showTopLayerPopover(el) {
  if (!el || typeof el.showPopover !== 'function') return
  try { if (!el.matches(':popover-open')) el.showPopover() } catch {}
}

function hideTopLayerPopover(el) {
  if (!el || typeof el.hidePopover !== 'function') return
  try { if (el.matches(':popover-open')) el.hidePopover() } catch {}
}

function closePopover() {
  if (!open.value) return
  hideTopLayerPopover(popoverEl.value)
  open.value = false
}

function openPopover() {
  syncDraftFromModel()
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
  commitSelection({ mode: 'absolute', preset: '', startLocal: draftStart.value, endLocal: draftEnd.value, label: '' })
}

function stepWindow(dir) {
  if (props.disabled || !props.absoluteSupported) return
  if (dir > 0 && !canStepForward.value) return
  commitSelection(shiftTimeRange(props.modelValue, dir, { timeZone: props.timeZone }))
}

function onDocClick(e) {
  if (!open.value) return
  if (rootEl.value?.contains(e.target) || popoverEl.value?.contains(e.target)) return
  closePopover()
}

function onDocKeydown(e) {
  if (!open.value || e.key !== 'Escape' || e.isComposing || e.defaultPrevented) return
  // The EP input reports its open state before visible-change (end of
  // animation). An immediate Esc must dismiss the calendar alone.
  if (popoverEl.value?.querySelector('.el-date-editor input[aria-expanded="true"]')) return
  e.preventDefault()
  e.stopPropagation()
  closePopover()
  rootEl.value?.querySelector('.trp-trigger')?.focus({ preventScroll: true })
}

function onViewportChange() {
  if (open.value) updatePosition()
}

watch(() => props.modelValue, () => { if (open.value) syncDraftFromModel() }, { deep: true })
watch(() => locale.value, onViewportChange, { flush: 'post' })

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
      <ElTooltip :disabled="open" :content="absoluteSupported ? tr('向前平移一个时间窗口') : defaultNote">
        <ElButton class="trp-step" :disabled="disabled || !absoluteSupported"
          :aria-label="tr('上一时间段')" @click="stepWindow(-1)">
          <ChevronLeft :size="14" :stroke-width="2" />
        </ElButton>
      </ElTooltip>

      <ElButton
        native-type="button"
        class="trp-trigger"
        :class="{ open, absolute: isAbsolute }"
        :disabled="disabled"
        :aria-expanded="open" :aria-controls="popupId"
        @click="toggleOpen"
      >
        <Calendar v-if="isAbsolute" :size="13.5" :stroke-width="1.9" class="trp-ic" />
        <Clock v-else :size="13.5" :stroke-width="1.9" class="trp-ic" />
        <ElTooltip :disabled="open" :content="displayLabel"><span class="trp-label num">{{ displayLabel }}</span></ElTooltip>
        <span v-if="isAbsolute" class="trp-tz mono">{{ timeZone.split('/').pop() }}</span>
        <ChevronDown :size="13" :stroke-width="2" class="trp-caret" :class="{ rotated: open }" />
      </ElButton>

      <ElTooltip :disabled="open" :content="tr('向后平移一个时间窗口')">
        <ElButton class="trp-step" :disabled="disabled || !canStepForward"
          :aria-label="tr('下一时间段')" @click="stepWindow(1)">
          <ChevronRight :size="14" :stroke-width="2" />
        </ElButton>
      </ElTooltip>
    </div>

    <div
      v-if="open"
      ref="popoverEl" :id="popupId"
      popover="manual"
      class="trp-popover"
      :style="popoverStyle"
    >
      <div class="trp-abs">
        <div class="trp-col-head">
          <span>{{ tr('绝对时间范围') }}</span>
          <ElTag class="mono" size="small">{{ timeZone }}</ElTag>
        </div>

        <div class="trp-field">
          <label :for="popupId + '-from'">{{ tr('开始时间 (From)') }}</label>
          <ElDatePicker :id="popupId + '-from'" v-model="draftStart" type="datetime"
            :format="dateFormat" :value-format="valueFormat" class="num trp-dt"
            :disabled="!absoluteSupported" />
        </div>

        <div class="trp-field">
          <label :for="popupId + '-to'">{{ tr('结束时间 (To)') }}</label>
          <ElDatePicker :id="popupId + '-to'" v-model="draftEnd" type="datetime"
            :format="dateFormat" :value-format="valueFormat" class="num trp-dt"
            :disabled="!absoluteSupported" />
        </div>

        <div v-if="calendarPresets.length" class="trp-cal-bar">
          <ElButton
            v-for="cp in calendarPresets"
            :key="cp"
            native-type="button"
            class="btn btn-sm"
            :class="{ 'btn-soft': modelValue?.preset === cp }"
            :disabled="!absoluteSupported"
            @click="selectPreset(cp)"
          >
            {{ PRESET_LABELS[cp] || cp }}
          </ElButton>
        </div>

        <div v-if="!absoluteSupported" class="trp-note">{{ defaultNote }}</div>
        <div v-else-if="validationError" class="trp-err">{{ validationError }}</div>
        <div v-else-if="spanSummary" class="trp-span num">{{ spanSummary }}</div>

        <div class="trp-abs-foot">
          <ElButton
            native-type="button"
            class="btn btn-primary btn-sm u-width-full u-center"
            :disabled="!absoluteSupported || Boolean(validationError)"
            @click="applyAbsolute"
          >
            {{ tr('应用时间范围') }}
          </ElButton>
        </div>
      </div>

      <div class="trp-quick">
        <div class="trp-col-head"><span>{{ tr('快速相对区间') }}</span></div>
        <div class="trp-preset-list">
          <ElButton
            v-for="p in relativePresets"
            :key="p"
            native-type="button"
            class="trp-preset-item"
            :class="{ active: modelValue?.mode === 'relative' && modelValue?.preset === p }"
            @click="selectPreset(p)"
          >
            <span>{{ PRESET_LABELS[p] || p }}</span>
            <Check v-if="modelValue?.mode === 'relative' && modelValue?.preset === p" :size="13" :stroke-width="2.2" />
          </ElButton>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.trp-root { position: relative; min-width: 0; max-width: 100%; display: inline-flex; align-items: center; height: var(--form-control-height); }
.trp-group {
  display: inline-flex;
  align-items: center;
  height: var(--form-control-height);
  box-sizing: border-box;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-strong);
  background: var(--surface);
  overflow: hidden;
  box-shadow: var(--shadow-segment);
}
.trp-group .el-button {
  margin: 0;
  border-radius: 0;
}
.trp-step {
  padding: 0;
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
  transition: background-color var(--dur-fast) ease, color var(--dur-fast) ease;
}
.trp-step:hover:not(:disabled) { background: var(--surface-subtle); color: var(--text); }
.trp-step:disabled { opacity: 0.35; cursor: not-allowed; }
.trp-trigger {
  display: inline-flex;
  min-width: 0;
  align-items: center;
  gap: var(--space-2);
  height: 100%;
  padding: 0 var(--space-4);
  border: 0;
  border-left: 1px solid var(--border-subtle);
  border-right: 1px solid var(--border-subtle);
  background: transparent;
  color: var(--text);
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  cursor: pointer;
  white-space: nowrap;
  transition: background-color var(--dur-fast) ease;
}
.trp-trigger:hover:not(:disabled), .trp-trigger.open { background: var(--surface-subtle); }
.trp-trigger.absolute .trp-ic { color: var(--accent-soft-text); }
.trp-trigger :deep(> span) { min-width: 0; }
.trp-ic { color: var(--text-secondary); flex-shrink: 0; }
.trp-label { line-height: 1.5; max-width: 280px; overflow: hidden; text-overflow: ellipsis; }
.trp-tz { font-size: var(--font-size-12); padding: var(--space-hairline) var(--space-2); border-radius: var(--radius-xs); background: var(--accent-soft); color: var(--accent-soft-text); }
.trp-caret { color: var(--text-muted); transition: transform var(--dur-fast) ease; flex-shrink: 0; }
.trp-caret.rotated { transform: rotate(180deg); }

.trp-popover {
  position: fixed;
  inset: auto;
  margin: 0;
  padding: 0;
  z-index: var(--z-overlay);
  width: 530px;
  max-width: calc(100vw - var(--space-6));
  display: grid;
  grid-template-columns: 1.4fr 0.9fr;
  background: var(--surface);
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  box-shadow: var(--shadow-popover);
  overflow: hidden;
}
.trp-abs { padding: var(--space-5); display: flex; flex-direction: column; gap: var(--space-3); border-right: 1px solid var(--border-subtle); }
.trp-quick { padding: var(--space-5) var(--space-3); display: flex; flex-direction: column; gap: var(--space-3); background: var(--surface-subtle); }
.trp-col-head { display: flex; align-items: center; justify-content: space-between; font-size: var(--font-size-12); font-weight: var(--weight-semibold); color: var(--text-secondary); padding: 0 var(--space-1); }
.trp-field { display: flex; flex-direction: column; gap: var(--space-2); }
.trp-field label { font-size: var(--font-size-12); font-weight: var(--weight-medium); color: var(--text-muted); }
.trp-field :deep(.el-date-editor) { width: 100%; }
.trp-cal-bar { display: flex; flex-wrap: wrap; gap: var(--space-2); }
.trp-span { font-size: var(--font-size-12); color: var(--text-secondary); background: var(--surface-subtle); padding: var(--space-2) var(--space-3); border-radius: var(--radius-sm); }
.trp-err { font-size: var(--font-size-12); color: var(--danger); background: var(--danger-soft); padding: var(--space-2) var(--space-3); border-radius: var(--radius-sm); line-height: 1.4; }
.trp-note { font-size: var(--font-size-12); color: var(--info); background: var(--info-soft); padding: var(--space-3); border-radius: var(--radius-sm); line-height: 1.45; }
.trp-abs-foot { margin-top: auto; padding-top: var(--space-1); }
.trp-preset-list { display: flex; flex-direction: column; gap: var(--space-1); max-height: 260px; overflow-y: auto; }
.trp-preset-item {
  margin-left: 0;
  height: auto;
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  padding: var(--space-3);
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text);
  font-size: var(--font-size-12);
  font-weight: var(--weight-medium);
  cursor: pointer;
  text-align: left;
  transition: background-color var(--dur-fast) ease, color var(--dur-fast) ease;
}
.trp-preset-item :deep(> span) { width: 100%; justify-content: space-between; }
.trp-preset-item:hover { background: var(--border-subtle); }
.trp-preset-item.active { background: var(--accent-soft); color: var(--accent-soft-text); font-weight: var(--weight-semibold); }

@media (width < 600px) {
  .trp-popover { grid-template-columns: 1fr; width: 320px; }
  .trp-abs { border-right: 0; border-bottom: 1px solid var(--border-subtle); }
}
</style>
