<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { adminSession } from '../../api/client.js'
import { locale, tr } from '../../i18n/index.js'
import { teamLabel } from '../../utils/teamLabel.js'
import { ElInput, ElOption, ElSelect, ElTag } from '../../utils/ui.js'
import { containsModelSecret } from './catalogOptions.js'
import { entityFieldSpec } from './entityFieldSpecs.js'

// Unified searchable entity selector (ElSelect) with historical-ID fallback (allow-create),
// formula-computed semantic widths via `kind`, and secret-paste protection.
const props = defineProps({
  modelValue: { type: String, default: '' },
  kind: { type: String, default: '' },
  block: Boolean,
  namesOnly: Boolean,
  label: { type: String, default: '' },
  inputId: String,
  items: Array,
  loadPage: Function,
  placeholder: String,
  emptyLabel: String,
  maxlength: { type: [Number, String], default: 256 },
  disabled: Boolean,
  required: Boolean,
  lazy: Boolean,
})
const emit = defineEmits(['update:modelValue', 'select', 'submit'])

const spec = computed(() => entityFieldSpec(props.kind))
const effectiveLabel = computed(() => props.label || spec.value?.label || '')
const effectivePlaceholder = computed(() => props.placeholder || spec.value?.placeholder || effectiveLabel.value)
const rootStyle = computed(() => (!props.block && spec.value ? { '--hf-w': `${spec.value.widthPx}px` } : undefined))

const draft = ref(props.modelValue || '')
const rejected = ref(false)
const remoteItems = ref([])
const loading = ref(false)
const lookupHint = ref('')
const lookupFailed = ref(false)
const queryText = ref('')
const knownMap = new Map()
let revision = 0
let timer = null

const hasLookup = computed(() => Boolean(props.loadPage || props.items))

function displayNameOf(item) {
  if (!item) return ''
  if (item.diagnostic === true) return teamLabel(item)
  return item.localized?.displayName || item.displayName || item.localized?.name || item.name || item.providerId || ''
}

function remember(list) {
  for (const item of list || []) {
    if (item?.id) knownMap.set(item.id, item)
  }
}

watch(() => props.items, list => remember(list), { immediate: true })
watch(() => props.modelValue, value => {
  draft.value = value || ''
  rejected.value = false
})

const mergedOptions = computed(() => {
  const map = new Map()
  const add = item => {
    if (!item?.id || map.has(item.id)) return
    const title = displayNameOf(item)
    map.set(item.id, {
      id: item.id,
      title: title || item.id,
      showIdSub: Boolean(!props.namesOnly && title && title !== item.id),
      diagnostic: item.diagnostic === true,
      raw: item,
    })
  }
  for (const item of props.loadPage ? remoteItems.value : (props.items || [])) add(item)
  if (props.loadPage && props.items?.length) {
    for (const item of props.items) add(item)
  }
  if (draft.value && !map.has(draft.value)) {
    const cached = !props.namesOnly && knownMap.get(draft.value)
    if (cached) add(cached)
    else if (props.namesOnly) map.set(draft.value, { id: draft.value, title: tr('线路待核对'), raw: { disabled: true } })
    else map.set(draft.value, { id: draft.value, title: draft.value, showIdSub: false, diagnostic: false, raw: { id: draft.value } })
  }
  const list = [...map.values()]
  if (props.loadPage) return list
  const term = queryText.value.trim().toLowerCase()
  if (!term) return list
  return list.filter(opt => (!props.namesOnly && opt.id.toLowerCase().includes(term)) || opt.title.toLowerCase().includes(term))
})

function cancelLookup() {
  ++revision
  clearTimeout(timer)
  loading.value = false
  remoteItems.value = []
  lookupHint.value = ''
  lookupFailed.value = false
}

async function fetchRemote(term) {
  if (!props.loadPage || props.disabled) return
  if (containsModelSecret(term)) {
    rejected.value = true
    loading.value = false
    return
  }
  const current = ++revision
  loading.value = true
  lookupHint.value = ''
  lookupFailed.value = false
  try {
    const result = await props.loadPage({ q: term.trim(), page: 1, size: 50 })
    if (current !== revision) return
    if (!Array.isArray(result?.items)) throw new Error(tr('无法加载选项'))
    const rows = result.items.filter(r => r?.id)
    remember(rows)
    remoteItems.value = rows
    if (result.hint) lookupHint.value = result.hint
    else if (term.trim() && !rows.length && !props.items?.length) lookupHint.value = tr('没有匹配项')
  } catch (error) {
    if (current !== revision) return
    remoteItems.value = []
    lookupFailed.value = true
    lookupHint.value = error.status === 403 ? tr('当前账号无权搜索这些选项。') : tr('无法加载选项')
  } finally {
    if (current === revision) loading.value = false
  }
}

function onRemoteSearch(q) {
  cancelLookup()
  const text = String(q || '')
  queryText.value = text
  if (containsModelSecret(text)) {
    rejected.value = true
    return
  }
  rejected.value = false
  if (!props.loadPage) return
  timer = setTimeout(() => fetchRemote(text), text.trim() ? 160 : 0)
}

function onVisibleChange(visible) {
  // Opening already calls remote-method with the current query, including an empty one.
  if (visible) return
  cancelLookup()
  queryText.value = ''
}

watch([() => props.loadPage, () => props.disabled, locale, () => adminSession.mode, () => adminSession.userId,
  () => adminSession.permissions.join('/')], () => {
  cancelLookup()
  knownMap.clear()
  remember(props.items)
}, { flush: 'sync' })
onBeforeUnmount(cancelLookup)

// Preserved input/enter/paste/choose handlers keep historical-ID entry & secret-paste contracts intact.
function input(event, commit) {
  const value = typeof event === 'string' ? event : (event?.target?.value ?? '')
  rejected.value = containsModelSecret(value)
  if (rejected.value) {
    if (event?.target) event.target.value = draft.value
    return
  }
  draft.value = commit ? value.trim() : value
  if (commit || !props.lazy) emit('update:modelValue', draft.value)
}

function enter(event) {
  if (event?.isComposing) return
  event?.preventDefault?.()
  if (rejected.value) return
  if (event?.target) input(event, true)
  else {
    draft.value = String(draft.value || '').trim()
    emit('update:modelValue', draft.value)
  }
  if (!rejected.value) emit('submit')
}

function paste(event) {
  if (!containsModelSecret(event?.clipboardData?.getData('text') || '')) return
  event.preventDefault()
  rejected.value = true
}

function choose(item) {
  const id = String(item?.id ?? '').trim()
  rejected.value = containsModelSecret(id)
  if (rejected.value) return
  if (item?.id) remember([item])
  draft.value = id
  emit('update:modelValue', id)
  if (item) emit('select', item)
}

function onSelectChange(val) {
  const next = String(val ?? '').trim()
  if (containsModelSecret(next)) {
    rejected.value = true
    draft.value = props.modelValue || ''
    return
  }
  rejected.value = false
  draft.value = next
  emit('update:modelValue', next)
  const found = mergedOptions.value.find(o => o.id === next)?.raw || (next ? { id: next } : { id: '' })
  emit('select', found)
}

function onClear() {
  rejected.value = false
  draft.value = ''
  emit('update:modelValue', '')
  emit('select', { id: '' })
}
</script>

<template>
  <div class="history-filter" :data-entity-kind="kind || undefined" :style="rootStyle" @paste.capture="paste">
    <ElSelect
      v-if="hasLookup"
      :id="inputId"
      :model-value="draft"
      filterable
      :allow-create="!namesOnly"
      default-first-option
      :clearable="!required"
      :reserve-keyword="false"
      :remote="Boolean(loadPage)"
      remote-show-suffix
      :remote-method="loadPage ? onRemoteSearch : undefined"
      :filter-method="!loadPage ? onRemoteSearch : undefined"
      :loading="loading"
      :disabled="disabled"
      :placeholder="effectivePlaceholder"
      :aria-label="effectiveLabel"
      :no-match-text="lookupHint || tr('没有匹配项')"
      :no-data-text="lookupHint || tr('没有匹配项')"
      :loading-text="tr('加载中…')"
      popper-class="zw-select-popper"
      @visible-change="onVisibleChange"
      @update:model-value="onSelectChange"
      @clear="onClear"
    >
      <!-- Keep the full ID searchable and readable in the list. The field shows
           the business name without appending a second, potentially long UUID. -->
      <template #label="{ value, label }">{{ mergedOptions.find(opt => opt.id === value)?.title || label }}</template>
      <!-- Keep the popper open while remote options register. Otherwise an empty first
           query can emit visible-change(false) and discard its own results. -->
      <template v-if="loadPage" #empty>
        <span>{{ loading ? tr('加载中…') : lookupHint || tr('没有匹配项') }}</span>
      </template>
      <template v-if="lookupHint && mergedOptions.length" #header>
        <span :class="lookupFailed ? 'hf-err' : 'hint'" :role="lookupFailed ? 'alert' : 'status'">{{ lookupHint }}</span>
      </template>
      <ElOption
        v-for="opt in mergedOptions"
        :key="opt.id"
        :value="opt.id"
        :disabled="namesOnly && opt.raw.disabled"
        :label="opt.showIdSub ? `${opt.title} (${opt.id})` : opt.title"
      >
        <div class="zw-opt-row">
          <span class="zw-opt-title">
            <span>{{ opt.title }}</span>
            <ElTag v-if="opt.diagnostic" type="info" effect="light" size="small">{{ tr('内置') }}</ElTag>
          </span>
          <span v-if="opt.showIdSub" class="zw-opt-sub">{{ opt.id }}</span>
        </div>
      </ElOption>
    </ElSelect>

    <div v-else class="hf-plain">
      <ElInput
        :id="inputId"
        class="mono"
        :model-value="draft"
        autocomplete="off"
        :clearable="!required && !disabled"
        :disabled="disabled"
        :required="required"
        :maxlength="maxlength"
        :placeholder="effectivePlaceholder"
        :aria-label="effectiveLabel"
        @input="input($event, false)"
        @change="input($event, true)"
        @clear="onClear"
        @keydown.enter="enter"
      />
    </div>

    <span v-if="rejected" class="hf-err" role="alert">{{ tr('请勿输入完整 API Key。') }}</span>
  </div>
</template>

<style scoped>
.history-filter { display: flex; flex-direction: column; gap: var(--space-2); min-width: 0; max-width: 100%; width: var(--hf-container-w, var(--hf-w, 100%)); flex: 0 0 auto; }
.hf-plain { position: relative; width: 100%; display: flex; align-items: center; }
.hf-err { font-size: var(--font-size-12); color: var(--danger); }
</style>
