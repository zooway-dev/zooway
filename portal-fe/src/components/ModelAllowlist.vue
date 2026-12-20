<script setup>
import { computed, nextTick, ref } from 'vue'
import { tr } from '../i18n/index.js'

const props = defineProps({
  models: { type: Array, required: true },
  modelValue: { type: Array, required: true },
  error: String,
})
const emit = defineEmits(['update:modelValue'])
const query = ref('')
const onlySelected = ref(false)
const search = ref(null)
const list = ref(null)
const granted = computed(() => new Set(props.models))
const selected = computed(() => new Set(props.modelValue))
// Do not silently discard saved entries when a team's grants change.
const unavailable = computed(() => [...selected.value].filter(name => !granted.value.has(name)))
const results = computed(() => {
  const term = query.value.trim().toLowerCase()
  return [...unavailable.value, ...granted.value].filter(name =>
    (!onlySelected.value || selected.value.has(name)) && name.toLowerCase().includes(term))
})
const selectable = computed(() => results.value.filter(name => granted.value.has(name)))
const allSelected = computed(() => selectable.value.every(name => selected.value.has(name)))

function selectResults() {
  emit('update:modelValue', [...new Set([...selected.value, ...selectable.value])])
}
function focusOption(index) {
  const last = results.value.length - 1
  if (index < 0 || last < 0) search.value?.focus()
  else list.value?.querySelectorAll('input')[Math.min(index, last)]?.focus()
}
function toggle(name, index) {
  if (selected.value.has(name)) {
    emit('update:modelValue', props.modelValue.filter(value => value !== name))
    if (onlySelected.value || !granted.value.has(name)) nextTick(() => focusOption(index))
  } else if (granted.value.has(name)) {
    emit('update:modelValue', [...props.modelValue, name])
  }
}
function clearSelection() {
  emit('update:modelValue', [])
  onlySelected.value = false
  search.value?.focus()
}
function searchKey(event) {
  if (event.isComposing || event.keyCode === 229) return
  if (event.key === 'Escape' && query.value) query.value = ''
  else if (event.key === 'ArrowDown') focusOption(0)
  else if (event.key !== 'Enter') return
  event.preventDefault()
  event.stopPropagation()
}
</script>

<template>
  <div class="model-allowlist" role="group" :aria-label="tr('授权模型')">
    <input ref="search" v-model="query" class="input" type="search" autocomplete="off" spellcheck="false"
      :aria-label="tr('搜索公开模型名或渠道别名')" :placeholder="tr('搜索公开模型名或渠道别名')"
      @keydown="searchKey" />
    <div class="allowlist-tools">
      <strong role="status">{{ tr('已选 {0} 个模型', [selected.size]) }}</strong>
      <label><input v-model="onlySelected" type="checkbox" /> {{ tr('仅看已选') }}</label>
      <button class="btn btn-sm" type="button" :disabled="allSelected"
        @click="selectResults">{{ tr('全选搜索结果（{0}）', [selectable.length]) }}</button>
      <button class="btn btn-sm" type="button" :disabled="!selected.size" @click="clearSelection">{{ tr('清空选择') }}</button>
    </div>
    <div v-if="results.length" ref="list" class="allowlist-models" @keydown.esc.prevent.stop="search.focus()">
      <label v-for="(name, index) in results" :key="name" :class="{ active: selected.has(name) }">
        <input type="checkbox" :checked="selected.has(name)" @change="toggle(name, index)"
          @keydown.enter.prevent="toggle(name, index)" @keydown.up.prevent="focusOption(index - 1)"
          @keydown.down.prevent="focusOption(index + 1)" @keydown.home.prevent="focusOption(0)"
          @keydown.end.prevent="focusOption(results.length - 1)" />
        <span class="mono">{{ name }}</span>
        <span v-if="!granted.has(name)" class="badge badge-warn">{{ tr('已不在团队授权范围') }}</span>
      </label>
    </div>
    <div v-else class="hint" role="status">{{ granted.size ? tr('没有匹配项') : tr('当前团队暂无授权模型。') }}</div>
    <div v-if="error && (granted.size || selected.size)" class="allowlist-warning" role="status">{{ error }}</div>
  </div>
</template>

<style scoped>
.model-allowlist { display: grid; grid-template-columns: minmax(0, 1fr); gap: 8px; margin-top: 4px; }
.allowlist-tools, .model-allowlist label { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; font-size: 12px; }
.allowlist-tools strong { margin-right: auto; }
.model-allowlist label { cursor: pointer; min-height: 30px; }
.model-allowlist input[type="checkbox"] { margin: 0; accent-color: var(--accent); }
.allowlist-models { max-height: min(200px, 35vh); overflow-y: auto; overscroll-behavior: contain; padding: 4px; border: 1px solid var(--border); border-radius: var(--radius-sm); }
.allowlist-models label { padding: 6px 8px; border-radius: 6px; }
.allowlist-models label:hover { background: var(--surface-hover); }
.allowlist-models label.active { background: var(--accent-soft); color: var(--accent-soft-text); }
.allowlist-models label:focus-within { outline: 2px solid var(--accent); outline-offset: -2px; }
.allowlist-models .mono { flex: 1; overflow-wrap: anywhere; min-width: 0; }
.allowlist-warning { color: var(--warn); font-size: 12px; }
</style>
