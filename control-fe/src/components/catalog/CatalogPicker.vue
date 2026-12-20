<script setup>
import { computed, nextTick, ref, useId, watch } from 'vue'
import { Check, ListPlus, Plus, Search } from 'lucide-vue-next'
import { locale, tr } from '../../i18n/index.js'
import { catalogEntityNames, containsModelSecret } from './catalogOptions.js'

const props = defineProps({
  modelValue: { type: [String, Array], default: '' },
  items: { type: Array, default: () => [] },
  label: { type: String, required: true },
  loadPage: Function,
  emptyLabel: String,
  createKind: String,
  disabled: Boolean,
  append: Boolean,
  searchOnly: Boolean,
  nameFirst: Boolean,
})
const emit = defineEmits(['update:modelValue', 'select', 'create'])

const id = useId()
const trigger = ref(null)
const panel = ref(null)
const search = ref(null)
const open = ref(false)
const query = ref('')
const active = ref(0)
const blocked = computed(() => containsModelSecret(query.value))
const createLabel = computed(() => props.createKind && tr('新增{0}', catalogEntityNames[props.createKind]))

// Search only display fields. In particular, never index provider credentials.
function name(item) {
  return item.localized?.displayName || item.displayName || item.localized?.name || item.name || item.providerId
}
const pageSize = 50
const page = ref(1)
const remoteItems = ref([])
const total = ref(0)
const loading = ref(false)
const failed = ref(false)
const multiple = computed(() => Array.isArray(props.modelValue))
const selected = computed(() => new Set(multiple.value ? props.modelValue : [props.modelValue]))
const picked = ref(null)
const caption = computed(() => {
  if (multiple.value) return selected.value.size ? tr('已选 {0} 项', selected.value.size) : tr('请选择')
  const item = props.items.find(item => item.id === props.modelValue)
    || (picked.value?.id === props.modelValue && picked.value)
  const detail = item && name(item)
  if (detail && detail !== props.modelValue) {
    return props.nameFirst ? detail + ' · ' + props.modelValue : props.modelValue + ' · ' + detail
  }
  return props.modelValue || props.emptyLabel || tr('请选择')
})
const results = computed(() => {
  if (blocked.value) return []
  if (props.loadPage) return remoteItems.value
  const term = query.value.trim().toLowerCase()
  if (!term) return props.items
  return props.items.filter(item =>
    [item.id, name(item), item.displayName, item.name, item.modelCode, item.upstreamModel, item.providerId]
      .some(value => value?.toLowerCase().includes(term)))
})

function highlight(index) {
  active.value = Math.max(0, Math.min(index, results.value.length - 1))
  nextTick(() => panel.value?.querySelector('[data-active]')?.scrollIntoView({ block: 'nearest' }))
}
// Revoke the previous request as soon as text or scope changes, including during debounce.
let revision = 0
watch([open, query, locale, () => props.loadPage, () => props.disabled], ([shown, text], _, onCleanup) => {
  revision++
  if (!shown) return
  if (props.disabled) return panel.value?.hidePopover()
  if (!props.loadPage) return highlight(0)
  remoteItems.value = []
  loading.value = true
  failed.value = false
  page.value = 1
  total.value = 0
  const timer = setTimeout(() => fetchPage(1), text.trim() ? 180 : 0)
  onCleanup(() => clearTimeout(timer))
}, { flush: 'sync' })

async function fetchPage(number) {
  if (!open.value || props.disabled || !props.loadPage) return
  if (blocked.value) {
    loading.value = false
    return
  }
  const current = ++revision
  page.value = number
  remoteItems.value = []
  failed.value = false
  loading.value = true
  search.value?.focus({ preventScroll: true })
  try {
    const result = await props.loadPage({ q: query.value.trim(), page: number, size: pageSize })
    if (current !== revision) return
    if (!Array.isArray(result?.items) || result.items.some(row => !row?.id) || !Number.isInteger(result.total)) {
      failed.value = true
      return
    }
    total.value = result.total
    remoteItems.value = result.items
    highlight(remoteItems.value.findIndex(item => selected.value.has(item.id)))
  } catch {
    if (current === revision) failed.value = true
  } finally {
    if (current === revision) loading.value = false
  }
}

// A popover in the browser's top layer can extend past the dialog's scrollable body.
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
  if (!open.value) {
    query.value = ''
    remoteItems.value = []
    return
  }
  position()
}

function focusSearch() {
  if (!open.value) return
  search.value?.focus({ preventScroll: true })
  highlight(results.value.findIndex(item => selected.value.has(item.id)))
}

watch(open, (shown, _, onCleanup) => {
  if (!shown) return
  const body = trigger.value.closest('.modal-body')
  function followTrigger(event) {
    if (!trigger.value || panel.value?.contains(event.target)) return
    const box = trigger.value.getBoundingClientRect()
    const bounds = body?.getBoundingClientRect() || { top: 0, bottom: window.innerHeight }
    if (box.top >= bounds.bottom || box.bottom <= bounds.top) panel.value.hidePopover()
    else position()
  }
  window.addEventListener('scroll', followTrigger, true)
  window.addEventListener('resize', position)
  onCleanup(() => {
    window.removeEventListener('scroll', followTrigger, true)
    revision++
    window.removeEventListener('resize', position)
  })
})

function onFocusOut(event) {
  if (event.relatedTarget && !panel.value?.contains(event.relatedTarget)) panel.value?.hidePopover()
}
function onEscape(event) {
  if (event.isComposing) return
  event.preventDefault()
  event.stopPropagation()
  close()
}
function create(event) {
  event.currentTarget.focus({ preventScroll: true })
  emit('create', props.createKind)
}
function close() {
  panel.value.hidePopover()
  trigger.value.focus({ preventScroll: true })
}
function choose(item) {
  if (!item || props.disabled) return
  if (multiple.value) {
    const ids = new Set(selected.value)
    if (ids.has(item.id)) ids.delete(item.id)
    else ids.add(item.id)
    emit('update:modelValue', [...ids])
    search.value?.focus({ preventScroll: true })
    return
  }
  picked.value = { id: item.id, name: name(item) }
  emit('update:modelValue', item.id)
  emit('select', item)
  close()
}
function selectPage() {
  if (props.disabled || loading.value) return
  emit('update:modelValue', [...new Set([...selected.value, ...results.value.map(item => item.id)])])
  search.value?.focus({ preventScroll: true })
}
function onKey(event) {
  if (event.isComposing) return
  if (event.key === 'ArrowDown') highlight(active.value + 1)
  else if (event.key === 'ArrowUp') highlight(active.value - 1)
  else if (event.key === 'Enter') choose(results.value[active.value])
  else if (event.key === 'PageDown' && page.value * pageSize < total.value && !loading.value) fetchPage(page.value + 1)
  else if (event.key === 'PageUp' && page.value > 1 && !loading.value) fetchPage(page.value - 1)
  else if (event.key === 'Tab' && !multiple.value && !props.loadPage && !props.emptyLabel) return close()
  else return
  event.preventDefault()
  event.stopPropagation()
}
</script>

<template>
  <div class="catalog-picker">
    <button ref="trigger" type="button" :popovertarget="id" :disabled="disabled"
      :class="searchOnly ? 'btn btn-icon' : append ? 'btn btn-sm' : 'select mono picker-trigger'" :aria-label="label"
      :aria-expanded="open" aria-haspopup="listbox" :title="append || searchOnly ? label : caption" :aria-describedby="append || searchOnly ? undefined : id + '-value'"
      @keydown.down.prevent="trigger.click()">
      <Search v-if="searchOnly" :size="15" aria-hidden="true" />
      <template v-else>
        <ListPlus v-if="append" :size="15" />
        <span :id="id + '-value'">{{ append ? label : caption }}</span>
      </template>
    </button>
    <button v-if="createLabel" type="button" class="btn btn-icon picker-create" :disabled="disabled"
      :aria-label="createLabel" :title="createLabel" :data-create="createKind" @click="create">
      <Plus :size="16" />
    </button>
    <div :id="id" ref="panel" class="picker-panel" popover="auto" @beforetoggle="prepare" @toggle="focusSearch"
      @keydown.esc="onEscape"
      @focusout="onFocusOut">
      <template v-if="open">
        <div class="picker-search">
          <Search :size="15" aria-hidden="true" />
          <input ref="search" v-model="query" role="combobox" :aria-label="label" aria-autocomplete="list"
            autocomplete="off" maxlength="256" :placeholder="tr('搜索 ID 或名称')" :aria-controls="id + '-list'" aria-expanded="true"
            :aria-activedescendant="results[active] ? id + '-' + active : undefined" @keydown="onKey" />
        </div>
        <div v-if="multiple || emptyLabel" class="picker-actions">
          <template v-if="multiple">
            <button type="button" class="btn btn-sm" :disabled="!results.length" @click="selectPage">
              {{ loadPage ? tr('全选本页（{0}）', results.length) : tr('全选筛选结果（{0}）', results.length) }}
            </button>
            <button type="button" class="btn btn-sm btn-ghost" :disabled="!selected.size" @click="emit('update:modelValue', [])">
              {{ tr('清空勾选 ({0})', selected.size) }}
            </button>
          </template>
          <button v-else type="button" class="btn btn-sm btn-ghost picker-reset" @click="choose({ id: '' })">{{ emptyLabel }}</button>
        </div>
        <div :id="id + '-list'" class="picker-options" role="listbox" :aria-label="label" :aria-multiselectable="multiple" :aria-busy="loading">
          <div v-for="(item, index) in results" :id="id + '-' + index" :key="item.id" role="option"
            :aria-selected="selected.has(item.id)" :data-active="index === active || undefined"
            @mousedown.prevent @click="choose(item)">
            <div>
              <div class="mono">{{ item.id }}</div>
              <div v-if="name(item) && name(item) !== item.id" class="picker-detail">{{ name(item) }}</div>
            </div>
            <Check v-if="selected.has(item.id)" :size="15" />
          </div>
        </div>
        <div v-if="blocked" class="picker-empty" role="alert">{{ tr('请勿输入完整 API Key。') }}</div>
        <div v-else-if="loading" class="picker-empty" role="status">{{ tr('加载中…') }}</div>
        <div v-else-if="failed" class="picker-actions" role="alert">
          <span>{{ tr('无法加载选项') }}</span>
          <button type="button" class="btn btn-sm" @click="fetchPage(page)">{{ tr('重试') }}</button>
        </div>
        <div v-else-if="!results.length" class="picker-empty" role="status">{{ tr('没有匹配项') }}</div>
        <div v-if="total > pageSize && !failed" class="picker-actions">
          <button type="button" class="btn btn-sm" :disabled="loading || page === 1" @click="fetchPage(page - 1)">{{ tr('上一页') }}</button>
          <span role="status">{{ page }} / {{ Math.ceil(total / pageSize) }}</span>
          <button type="button" class="btn btn-sm" :disabled="loading || page * pageSize >= total" @click="fetchPage(page + 1)">{{ tr('下一页') }}</button>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.catalog-picker { display: flex; align-items: center; gap: 6px; min-width: 0; }
.picker-trigger { flex: 1; min-width: 0; text-align: left; }
.picker-trigger span { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.picker-create { flex: 0 0 34px; height: 34px; color: var(--accent); }
.picker-panel {
  position: fixed;
  margin: 0;
  padding: 0;
  background: var(--surface);
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  box-shadow: 0 8px 28px rgba(0, 0, 0, 0.14);
}
.picker-panel:popover-open { display: flex; flex-direction: column; }
.picker-search { display: flex; align-items: center; gap: 8px; padding: 10px 12px; color: var(--text-muted); border-bottom: 1px solid var(--border); }
.picker-search input { flex: 1; min-width: 0; padding: 0; border: 0; background: transparent; color: var(--text); font: inherit; outline: none; }
.picker-actions { display: flex; align-items: center; flex-wrap: wrap; justify-content: space-between; gap: 6px; padding: 6px 10px; font-size: 12px; }
.picker-reset { white-space: normal; text-align: left; height: auto; }
.picker-search:focus-within { box-shadow: inset 0 -2px var(--accent); }
.picker-options { overflow-y: auto; overscroll-behavior: contain; padding: 4px; }
.picker-options [role="option"] {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 7px 10px;
  border-radius: var(--radius-sm);
  font-size: 13px;
  cursor: pointer;
  overflow-wrap: anywhere;
}
.picker-options [role="option"]:hover { background: var(--surface-hover); }
.picker-options [data-active] { background: var(--accent-soft); }
.picker-options [aria-selected="true"] { color: var(--accent-soft-text); }
.picker-options svg { flex-shrink: 0; }
.picker-detail { font-size: 12px; color: var(--text-muted); }
.picker-empty { padding: 10px 12px 18px; text-align: center; color: var(--text-muted); }
</style>
