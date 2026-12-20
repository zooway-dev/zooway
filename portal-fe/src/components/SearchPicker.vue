<script setup>
import { computed, nextTick, ref, useId, watch } from 'vue'
import { Check, Search } from 'lucide-vue-next'
import { tr } from '../i18n/index.js'

// Both roots are siblings so label targets and layout classes stay on the actual button.
defineOptions({ inheritAttrs: false })
const props = defineProps({
  modelValue: { type: String, default: '' },
  items: { type: Array, required: true },
  label: { type: String, required: true },
  hint: { type: String, required: true },
  placeholder: String,
  disabled: Boolean,
})
const emit = defineEmits(['update:modelValue'])
const popupId = useId()
const trigger = ref(null)
const panel = ref(null)
const search = ref(null)
const open = ref(false)
const query = ref('')
const active = ref(0)
const caption = computed(() => {
  const item = props.items.find(item => item.id === props.modelValue)
  return item?.label || item?.id || props.placeholder || props.label
})
// Only the visible label, ID and detail are searchable. Never index the whole record.
const results = computed(() => {
  const term = query.value.trim().toLowerCase()
  if (!term) return props.items
  return props.items.filter(item => [item.id, item.label, item.detail].some(s => s?.toLowerCase().includes(term)))
})

function highlight(index) {
  active.value = Math.max(0, Math.min(index, results.value.length - 1))
  nextTick(() => panel.value?.querySelector('[data-active]')?.scrollIntoView({ block: 'nearest' }))
}
watch(results, () => { if (open.value) highlight(0) })
watch(() => props.disabled || !props.items.length, disabled => {
  if (disabled && open.value) panel.value.hidePopover()
})

// The top layer also works inside a native dialog and scrollable sidebars.
function position() {
  const box = trigger.value.getBoundingClientRect()
  const width = Math.min(Math.max(box.width, 340), window.innerWidth - 24)
  const above = box.top - 16
  const below = window.innerHeight - box.bottom - 16
  const up = below < 320 && above > below
  Object.assign(panel.value.style, {
    left: Math.max(12, Math.min(box.left, window.innerWidth - width - 12)) + 'px',
    width: width + 'px', maxHeight: Math.min(320, up ? above : below) + 'px',
    top: up ? 'auto' : box.bottom + 4 + 'px',
    bottom: up ? window.innerHeight - box.top + 4 + 'px' : 'auto',
  })
}
function prepare(event) {
  open.value = event.newState === 'open'
  query.value = ''
  if (open.value) position()
}
function focusSearch() {
  if (!open.value) return
  search.value?.focus({ preventScroll: true })
  highlight(props.items.findIndex(item => item.id === props.modelValue))
}
watch(open, (visible, _, onCleanup) => {
  if (!visible) return
  function follow(event) {
    if (!panel.value.contains(event.target)) position()
  }
  const observer = new IntersectionObserver(([entry]) => {
    if (!entry.isIntersecting) panel.value?.hidePopover()
  })
  observer.observe(trigger.value)
  document.addEventListener('scroll', follow, true)
  window.addEventListener('resize', position)
  onCleanup(() => {
    observer.disconnect()
    document.removeEventListener('scroll', follow, true)
    window.removeEventListener('resize', position)
  })
})

function close() {
  panel.value.hidePopover()
  trigger.value.focus({ preventScroll: true })
}
function choose(item) {
  if (!item || props.disabled) return
  close()
  emit('update:modelValue', item.id)
}
function onKey(event) {
  if (event.isComposing || event.keyCode === 229) return
  if (event.key === 'Tab') return close()
  if (event.key === 'ArrowDown') highlight(active.value + 1)
  else if (event.key === 'ArrowUp') highlight(active.value - 1)
  else if (event.key === 'Enter') choose(results.value[active.value])
  else if (event.key === 'Escape') close()
  else return
  event.preventDefault()
  event.stopPropagation()
}
</script>

<template>
  <button v-bind="$attrs" ref="trigger" class="select picker-trigger" type="button" :popovertarget="popupId"
    :disabled="disabled || !items.length" :aria-label="label" :aria-describedby="popupId + '-value'"
    :aria-expanded="open" aria-haspopup="listbox" :title="caption" @keydown.down.prevent="trigger.click()">
    <span :id="popupId + '-value'">{{ caption }}</span>
  </button>
  <div :id="popupId" ref="panel" class="picker-panel" popover="auto" @beforetoggle="prepare" @toggle="focusSearch">
    <template v-if="open">
      <div class="picker-search">
        <Search :size="15" aria-hidden="true" />
        <input ref="search" v-model="query" role="combobox" :aria-label="hint" aria-autocomplete="list"
          autocomplete="off" spellcheck="false" :placeholder="hint" :aria-controls="popupId + '-list'" aria-expanded="true"
          :aria-activedescendant="results[active] ? popupId + '-' + active : undefined" @keydown="onKey" />
      </div>
      <div :id="popupId + '-list'" class="picker-options" role="listbox" :aria-label="label">
        <div v-for="(item, index) in results" :id="popupId + '-' + index" :key="item.id" role="option"
          :aria-selected="item.id === modelValue" :data-active="index === active || undefined"
          @mousedown.prevent @click="choose(item)">
          <div>
            <div :class="{ mono: !item.label }">{{ item.label || item.id }}</div>
            <div v-if="item.detail" class="picker-detail">{{ item.detail }}</div>
          </div>
          <span v-if="item.badge" class="badge">{{ item.badge }}</span>
          <Check v-if="item.id === modelValue" :size="15" aria-hidden="true" />
        </div>
      </div>
      <div v-if="!results.length" class="picker-empty" role="status">{{ tr('没有匹配项') }}</div>
    </template>
  </div>
</template>

<style scoped>
.picker-trigger { text-align: left; }
.picker-trigger span { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.picker-panel {
  position: fixed;
  margin: 0;
  padding: 0;
  background: var(--surface);
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  box-shadow: 0 8px 28px rgba(0, 0, 0, 0.14);
  font: 13px/1.45 var(--font-sans);
  text-align: left;
}
.picker-panel:popover-open { display: flex; flex-direction: column; }
.picker-search { display: flex; align-items: center; gap: 8px; padding: 10px 12px; color: var(--text-muted); border-bottom: 1px solid var(--border); }
.picker-search:focus-within { color: var(--accent); border-color: var(--accent); }
.picker-search input { flex: 1; min-width: 0; padding: 0; border: 0; outline: none; background: transparent; color: var(--text); }
.picker-options { overflow-y: auto; overscroll-behavior: contain; padding: 4px; }
.picker-options [role="option"] { display: flex; align-items: center; gap: 8px; border-radius: 7px; padding: 8px; cursor: pointer; }
.picker-options [role="option"] > div { flex: 1; min-width: 0; overflow-wrap: anywhere; white-space: normal; }
.picker-options [role="option"]:hover { background: var(--surface-hover); }
.picker-options [role="option"][data-active] { background: var(--accent-soft); color: var(--accent-soft-text); }
.picker-options [aria-selected="true"] { color: var(--accent-soft-text); font-weight: 600; }
.picker-detail, .picker-empty { font-size: 12px; font-weight: 400; color: var(--text-muted); }
.picker-empty { padding: 8px 12px 16px; text-align: center; }
</style>
