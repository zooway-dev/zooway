<script setup>
import { tr } from '../i18n/index.js'
import { nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { Info } from 'lucide-vue-next'

const props = defineProps({
  title: { type: String, default: '' },
  summary: { type: String, default: '' },
  sections: {
    type: Array,
    default: () => [], // [{ heading: string, items: string[], ordered?: boolean }]
  },
  note: { type: String, default: '' },
  tone: { type: String, default: 'info' }, // 'info' | 'warn'
  label: { type: String, default: '' },
  width: { type: Number, default: 380 },
})

const triggerEl = ref(null)
const popoverEl = ref(null)
const open = ref(false)
const pinned = ref(false)
const popStyle = ref({})
let closeTimer = null

function cancelClose() {
  if (closeTimer) {
    clearTimeout(closeTimer)
    closeTimer = null
  }
}

function updatePosition() {
  const el = triggerEl.value
  if (!el || typeof window === 'undefined') return
  const rect = el.getBoundingClientRect()
  const vw = window.innerWidth
  const vh = window.innerHeight
  const popW = Math.min(props.width, vw - 24)
  let left = rect.left + rect.width / 2 - popW / 2
  left = Math.max(12, Math.min(left, vw - popW - 12))
  const popH = popoverEl.value?.offsetHeight || 200
  const fitsBelow = rect.bottom + 8 + popH <= vh - 12
  const top = fitsBelow
    ? rect.bottom + 8
    : Math.max(12, Math.min(rect.top - popH - 8, vh - popH - 12))
  popStyle.value = {
    top: `${Math.round(top)}px`,
    left: `${Math.round(left)}px`,
    width: `${Math.round(popW)}px`,
  }
}

function showTopLayer(el) {
  if (!el || typeof el.showPopover !== 'function') return
  try {
    if (!el.matches(':popover-open')) el.showPopover()
  } catch {
    // fallback to regular fixed z-index
  }
}

function hideTopLayer(el) {
  if (!el || typeof el.hidePopover !== 'function') return
  try {
    if (el.matches(':popover-open')) el.hidePopover()
  } catch {
    // ignore
  }
}

function openPopover() {
  cancelClose()
  updatePosition()
  open.value = true
  nextTick(() => {
    showTopLayer(popoverEl.value)
    updatePosition()
  })
}

function closePopover() {
  cancelClose()
  pinned.value = false
  if (!open.value) return
  hideTopLayer(popoverEl.value)
  open.value = false
}

function scheduleClose() {
  if (pinned.value) return
  cancelClose()
  closeTimer = setTimeout(() => {
    if (!pinned.value) closePopover()
  }, 160)
}

function onTriggerClick() {
  if (open.value && pinned.value) {
    closePopover()
    return
  }
  pinned.value = true
  openPopover()
}

function onDocDown(e) {
  if (!open.value) return
  if (triggerEl.value?.contains(e.target) || popoverEl.value?.contains(e.target)) return
  closePopover()
}

function onDocKey(e) {
  if (open.value && e.key === 'Escape') {
    e.preventDefault()
    e.stopPropagation()
    closePopover()
  }
}

function onViewport() {
  if (open.value) updatePosition()
}

onMounted(() => {
  document.addEventListener('mousedown', onDocDown)
  document.addEventListener('keydown', onDocKey, true)
  window.addEventListener('resize', onViewport)
  window.addEventListener('scroll', onViewport, true)
})

onBeforeUnmount(() => {
  cancelClose()
  hideTopLayer(popoverEl.value)
  document.removeEventListener('mousedown', onDocDown)
  document.removeEventListener('keydown', onDocKey, true)
  window.removeEventListener('resize', onViewport)
  window.removeEventListener('scroll', onViewport, true)
})
</script>

<template>
  <span class="ctip-wrap">
    <button
      ref="triggerEl"
      type="button"
      class="ctip-btn"
      :class="[tone === 'warn' ? 'tone-warn' : 'tone-info', { active: open }]"
      :aria-label="title || label || tr('查看说明')"
      :aria-expanded="open"
      @mouseenter="openPopover"
      @mouseleave="scheduleClose"
      @focus="openPopover"
      @blur="scheduleClose"
      @click.stop="onTriggerClick"
    >
      <Info :size="13.5" :stroke-width="2" />
    </button>

    <div
      v-if="open"
      ref="popoverEl"
      popover="manual"
      role="tooltip"
      class="ctip-card"
      :class="tone === 'warn' ? 'card-warn' : 'card-info'"
      :style="popStyle"
      @mouseenter="cancelClose"
      @mouseleave="scheduleClose"
    >
      <div v-if="title" class="ctip-title">{{ title }}</div>
      <p v-if="summary" class="ctip-summary">{{ summary }}</p>
      <div v-for="(sec, idx) in sections" :key="idx" class="ctip-sec">
        <div v-if="sec.heading" class="ctip-sec-head">{{ sec.heading }}</div>
        <ol v-if="sec.ordered" class="ctip-list ctip-ol">
          <li v-for="(it, i) in sec.items" :key="i">{{ it }}</li>
        </ol>
        <ul v-else class="ctip-list">
          <li v-for="(it, i) in sec.items" :key="i">{{ it }}</li>
        </ul>
      </div>
      <slot />
      <div v-if="note" class="ctip-note">{{ note }}</div>
    </div>
  </span>
</template>

<style scoped>
.ctip-wrap {
  display: inline-flex;
  align-items: center;
  vertical-align: middle;
}
.ctip-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  padding: 0;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: var(--text-muted);
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease;
}
.ctip-btn:hover,
.ctip-btn.active {
  background: var(--accent-soft);
  color: var(--accent);
}
.ctip-btn.tone-warn:hover,
.ctip-btn.tone-warn.active {
  background: var(--warn-soft);
  color: var(--warn);
}
.ctip-card {
  position: fixed;
  inset: auto;
  margin: 0;
  padding: 13px 15px;
  z-index: 1250;
  max-width: calc(100vw - 24px);
  max-height: min(72vh, 460px);
  overflow-y: auto;
  background: var(--surface);
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: 11px;
  box-shadow: 0 16px 38px rgba(15, 23, 42, 0.16), 0 2px 6px rgba(15, 23, 42, 0.06);
  font-size: 12.5px;
  font-weight: 400;
  line-height: 1.55;
  text-align: left;
  white-space: normal;
}
.ctip-card.card-warn {
  border-color: rgba(255, 149, 0, 0.35);
}
.ctip-title {
  font-size: 13px;
  font-weight: 650;
  color: var(--text);
  margin-bottom: 5px;
}
.ctip-summary {
  margin: 0 0 8px;
  color: var(--text-secondary);
}
.ctip-sec {
  margin-top: 8px;
}
.ctip-sec-head {
  font-size: 12px;
  font-weight: 600;
  color: var(--text);
  margin-bottom: 4px;
}
.ctip-list {
  margin: 0;
  padding-left: 16px;
  display: flex;
  flex-direction: column;
  gap: 3px;
  color: var(--text-secondary);
}
.ctip-ol {
  padding-left: 18px;
}
.ctip-note {
  margin-top: 9px;
  padding: 7px 9px;
  border-radius: 7px;
  background: var(--surface-subtle);
  color: var(--text-secondary);
  font-size: 11.5px;
}
</style>
