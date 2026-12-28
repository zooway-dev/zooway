<script setup>
import { computed, nextTick, ref, useId, watch } from 'vue'
import { Check, ListPlus, Plus, Search } from 'lucide-vue-next'
import { adminSession } from '../../api/client.js'
import { locale, tr } from '../../i18n/index.js'
import { teamLabel } from '../../utils/teamLabel.js'
import { ElButton, ElInput, ElTag, ElTooltip } from '../../utils/ui.js'
import { catalogEntityNames, containsModelSecret, repeatedLabels } from './catalogOptions.js'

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
  namesOnly: Boolean,
})
const emit = defineEmits(['update:modelValue', 'select', 'create'])

const id = useId()
const trigger = ref(null)
const captionTip = ref(null)
function bindTrigger(button) {
  trigger.value = button?.$el
}
const panel = ref(null)
const search = ref(null)
const open = ref(false)
const query = ref('')
const active = ref(0)
const blocked = computed(() => containsModelSecret(query.value))
const createLabel = computed(() => props.createKind && tr('新增{0}', catalogEntityNames[props.createKind]))

// Search only display fields. In particular, never index provider credentials.
function name(item) {
  if (item.diagnostic === true) return teamLabel(item)
  return item.localized?.displayName || item.displayName || item.localized?.name || item.name || item.providerId
}
// A local list can use short captions only if each choice is still unambiguous.
const duplicates = computed(() => props.namesOnly ? repeatedLabels(props.items, name) : new Set())
function useName(item) {
  return props.namesOnly && item && name(item) && !duplicates.value.has(name(item))
}
const pageSize = 50
const page = ref(1)
const remoteItems = ref([])
const total = ref(0)
const loading = ref(false)
const failed = ref(false)
const lookupHint = ref('')
const multiple = computed(() => Array.isArray(props.modelValue))
const selected = computed(() => new Set(multiple.value ? props.modelValue : [props.modelValue]))
const hasSelection = computed(() => multiple.value ? selected.value.size > 0 : Boolean(props.modelValue))
const picked = ref(null)
const currentChoice = computed(() => {
  if (multiple.value) return null
  return props.items.find(item => item.id === props.modelValue)
    || (picked.value?.id === props.modelValue ? picked.value : null)
})
const caption = computed(() => {
  if (multiple.value) return selected.value.size ? tr('已选 {0} 项', selected.value.size) : tr('请选择')
  const item = currentChoice.value
  const detail = item && name(item)
  if (useName(item)) return detail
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
const reader = () => props.loadPage && JSON.stringify([
  adminSession.mode, adminSession.signedIn, adminSession.userId, adminSession.login, adminSession.permissions,
])
watch(reader, () => { picked.value = null }, { flush: 'sync' })
watch([open, query, locale, () => props.loadPage, () => props.disabled, reader], ([shown, text], _, onCleanup) => {
  revision++
  remoteItems.value = []
  loading.value = failed.value = false
  lookupHint.value = ''
  page.value = 1
  total.value = 0
  if (!shown) return
  if (props.disabled) return panel.value?.hidePopover()
  if (!props.loadPage) return highlight(0)
  loading.value = true
  const timer = setTimeout(() => fetchPage(1), text.trim() ? 180 : 0)
  onCleanup(() => clearTimeout(timer))
}, { flush: 'sync' })

function focusSearchInput() {
  ;(search.value?.input || search.value)?.focus?.({ preventScroll: true })
}

async function fetchPage(number) {
  if (!open.value || props.disabled || !props.loadPage) return
  if (blocked.value) {
    loading.value = false
    return
  }
  const current = ++revision
  // Only a page turn in the same search may keep the inert, previous rows.
  failed.value = false
  lookupHint.value = ''
  loading.value = true
  focusSearchInput()
  try {
    const result = await props.loadPage({ q: query.value.trim(), page: number, size: pageSize })
    if (current !== revision) return
    if (!Array.isArray(result?.items) || result.items.some(row => !row?.id) || !Number.isInteger(result.total)) {
      failed.value = true
      return
    }
    total.value = result.total
    lookupHint.value = result.hint || ''
    remoteItems.value = result.items
    highlight(remoteItems.value.findIndex(item => selected.value.has(item.id)))
  } catch (error) {
    if (current === revision) {
      failed.value = true
      if (error.status === 403) lookupHint.value = tr('当前账号无权搜索这些选项。')
    }
  } finally {
    if (current === revision) {
      if (failed.value) remoteItems.value = []
      page.value = number
      loading.value = false
    }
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
    return
  }
  position()
}

function focusSearch() {
  if (!open.value) return
  focusSearchInput()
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
  // Cancel the queued focus tooltip so the next Escape reaches the parent editor.
  captionTip.value?.onClose()
}
function choose(item) {
  if (!item || props.disabled || loading.value) return
  if (multiple.value) {
    const ids = new Set(selected.value)
    if (ids.has(item.id)) ids.delete(item.id)
    else ids.add(item.id)
    emit('update:modelValue', [...ids])
    focusSearchInput()
    return
  }
  picked.value = { id: item.id, name: name(item), diagnostic: item.diagnostic === true }
  emit('update:modelValue', item.id)
  emit('select', item)
  close()
}
function selectPage() {
  if (props.disabled || loading.value) return
  emit('update:modelValue', [...new Set([...selected.value, ...results.value.map(item => item.id)])])
  focusSearchInput()
}
function clearSelection() {
  // Keep Esc inside the popover when clearing disables its focused button.
  focusSearchInput()
  emit('update:modelValue', [])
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
    <ElTooltip ref="captionTip" :content="caption" :disabled="open || append || searchOnly || !caption" popper-class="zw-passive-tip"
      :trigger="['hover', 'focus']" :trigger-keys="[]">
      <ElButton :ref="bindTrigger" :popovertarget="id" :disabled="disabled"
        :class="searchOnly ? 'btn btn-icon' : append ? 'btn btn-sm' : 'select mono picker-trigger'" :aria-label="label"
        :aria-expanded="open" aria-haspopup="listbox" :aria-describedby="append || searchOnly ? undefined : id + '-value'"
        @keydown.down.prevent="trigger.click()">
        <Search v-if="searchOnly" :size="15" aria-hidden="true" />
        <template v-else>
          <ListPlus v-if="append" :size="15" />
          <ElTag v-else-if="currentChoice?.diagnostic" type="info" effect="light" size="small">{{ tr('内置') }}</ElTag>
          <span :id="id + '-value'" class="picker-value" :class="{ 'is-placeholder': !append && !hasSelection }">{{ append ? label : caption }}</span>
        </template>
      </ElButton>
    </ElTooltip>
    <ElButton v-if="createLabel" class="btn btn-icon picker-create" :disabled="disabled"
      :aria-label="createLabel" :data-create="createKind" @click="create">
      <Plus :size="16" />
    </ElButton>
    <div :id="id" ref="panel" class="picker-panel" popover="auto" @beforetoggle="prepare" @toggle="focusSearch"
      @keydown.esc="onEscape"
      @focusout="onFocusOut">
      <template v-if="open">
        <div class="picker-search">
          <ElInput ref="search" v-model="query" container-role="combobox" :aria-label="label" aria-autocomplete="list"
            autocomplete="off" maxlength="256" :placeholder="tr('搜索 ID 或名称')" :aria-controls="id + '-list'" aria-expanded="true"
            :aria-activedescendant="!loading && results[active] ? id + '-' + active : undefined" @keydown="onKey">
            <template #prefix><Search :size="15" aria-hidden="true" /></template>
          </ElInput>
        </div>
        <div v-if="multiple || emptyLabel" class="picker-actions">
          <template v-if="multiple">
            <ElButton native-type="button" size="small" :disabled="loading || !results.length" @click="selectPage">
              {{ loadPage ? tr('全选本页（{0}）', results.length) : tr('全选筛选结果（{0}）', results.length) }}
            </ElButton>
            <ElButton native-type="button" size="small" text :disabled="!selected.size" @click="clearSelection">
              {{ tr('清空勾选 ({0})', selected.size) }}
            </ElButton>
          </template>
          <ElButton v-else class="btn btn-sm btn-ghost picker-reset" :disabled="loading" @click="choose({ id: '' })">{{ emptyLabel }}</ElButton>
        </div>
        <div :id="id + '-list'" class="picker-options" role="listbox" :aria-label="label" :aria-multiselectable="multiple" :aria-busy="loading" :inert="loading">
          <div v-for="(item, index) in results" :id="id + '-' + index" :key="item.id" role="option"
            :aria-selected="selected.has(item.id)" :data-active="index === active || undefined"
            @mousedown.prevent @click="choose(item)">
            <div>
              <div class="mono">{{ useName(item) ? name(item) : item.id }} <ElTag v-if="item.diagnostic" type="info" effect="light" size="small">{{ tr('内置') }}</ElTag></div>
              <div v-if="!useName(item) && name(item) && name(item) !== item.id" class="picker-detail">{{ name(item) }}</div>
            </div>
            <Check v-if="selected.has(item.id)" :size="15" />
          </div>
        </div>
        <div v-if="blocked" class="picker-empty" role="alert">{{ tr('请勿输入完整 API Key。') }}</div>
        <div v-else-if="loading" class="picker-empty loading-note" :class="{ 'picker-overlay': results.length }" role="status">{{ tr('加载中…') }}</div>
        <div v-else-if="failed" class="picker-actions" role="alert">
          <span>{{ lookupHint || tr('无法加载选项') }}</span>
          <ElButton v-if="!lookupHint" class="btn btn-sm" @click="fetchPage(page)">{{ tr('重试') }}</ElButton>
        </div>
        <div v-else-if="!results.length" class="picker-empty" role="status">{{ lookupHint || tr('没有匹配项') }}</div>
        <div v-if="total > pageSize && !failed" class="picker-actions">
          <ElButton class="btn btn-sm" :disabled="loading || page === 1" @click="fetchPage(page - 1)">{{ tr('上一页') }}</ElButton>
          <span role="status">{{ page }} / {{ Math.ceil(total / pageSize) }}</span>
          <ElButton class="btn btn-sm" :disabled="loading || page * pageSize >= total" @click="fetchPage(page + 1)">{{ tr('下一页') }}</ElButton>
        </div>
      </template>
    </div>
  </div>
</template>

<style scoped>
.catalog-picker { display: flex; align-items: center; gap: var(--space-2); min-width: 0; }
.catalog-picker .el-button + .el-button { margin-inline-start: 0; }
.picker-trigger {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: var(--space-2);
  height: var(--form-control-height);
  min-height: var(--form-control-height);
  padding: 0 var(--space-7) 0 var(--space-4);
  border: 0;
  border-radius: var(--radius-sm);
  background-color: var(--surface);
  box-shadow: var(--ring-control);
  color: var(--text);
  font-size: var(--font-size-12);
  line-height: 1.35;
  text-align: left;
  transition: box-shadow var(--dur-fast) var(--ease-apple), background-color var(--dur-fast) var(--ease-apple);
}
.picker-trigger:hover:not(:disabled) {
  box-shadow: var(--ring-hover);
}
.picker-trigger:focus,
.picker-trigger:focus-visible,
.picker-trigger[aria-expanded="true"] {
  outline: none;
  box-shadow: var(--ring-focus);
}
.picker-trigger:disabled {
  background-color: var(--surface-subtle);
  color: var(--text-muted);
  box-shadow: var(--ring-border);
  cursor: not-allowed;
}
.picker-trigger .el-tag { flex: none; }
.picker-trigger :deep(> span) { min-width: 0; width: 100%; justify-content: flex-start; gap: inherit; }
.picker-trigger .picker-value {
  flex: 1;
  min-width: 0;
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.picker-trigger .is-placeholder {
  color: var(--text-muted);
  font-family: var(--font-sans);
  font-size: var(--font-size-13);
}
.picker-create { flex: 0 0 var(--form-control-height); width: var(--form-control-height); height: var(--form-control-height); border-radius: var(--radius-sm); color: var(--accent-soft-text); }
.picker-panel {
  position: fixed;
  margin: 0;
  padding: 0;
  background: var(--surface);
  backdrop-filter: saturate(180%) blur(16px);
  color: var(--text);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  box-shadow: var(--shadow-popover);
  overflow: hidden;
}
.picker-panel:popover-open { display: flex; flex-direction: column; }
.picker-search {
  padding: var(--space-2) var(--space-2) var(--space-2);
}
.picker-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: var(--space-2);
  padding: var(--space-2) var(--space-3);
  font-size: var(--font-size-12);
  border-top: 1px solid var(--border-subtle);
}
.picker-search + .picker-actions {
  border-top: 0;
  border-bottom: 1px solid var(--border-subtle);
}
.picker-reset { white-space: normal; text-align: left; height: auto; }
.picker-options {
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: var(--space-2);
  display: flex;
  flex-direction: column;
  gap: var(--space-hairline);
}
.picker-options[inert] { opacity: 0.55; }
.picker-overlay { position: absolute; top: 50%; align-self: center; background: var(--surface); border-radius: var(--radius-sm); pointer-events: none; }
.picker-options [role="option"] {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  min-height: 34px;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  line-height: 1.38;
  font-size: var(--font-size-13);
  color: var(--text);
  cursor: pointer;
  overflow-wrap: anywhere;
  transition: background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.picker-options [role="option"]:hover { background: var(--surface-hover); }
.picker-options [data-active] { background: var(--border-subtle); }
.picker-options [aria-selected="true"] {
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  font-weight: var(--weight-semibold);
}
.picker-options [aria-selected="true"]:hover,
.picker-options [aria-selected="true"][data-active] {
  background: var(--accent-soft);
}
.picker-options [aria-selected="true"] svg { color: var(--accent-soft-text); }
.picker-options svg { flex-shrink: 0; }
.picker-detail { font-size: var(--font-size-12); font-weight: var(--weight-regular); color: var(--text-muted); }
.picker-empty { padding: var(--space-3) var(--space-4) var(--space-5); text-align: center; color: var(--text-muted); font-size: var(--font-size-12); }
</style>
