<script setup>
import { ElButton, ElCheckbox, ElInput, ElTag } from '../../../common-fe/src/utils/ui.js'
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
    <ElInput ref="search" v-model="query" type="search" autocomplete="off" spellcheck="false"
      :aria-label="tr('搜索公开模型名或渠道别名')" :placeholder="tr('搜索公开模型名或渠道别名')" @keydown="searchKey" />
    <div class="allowlist-tools">
      <strong role="status">{{ tr('已选 {0} 个模型', [selected.size]) }}</strong>
      <ElCheckbox v-model="onlySelected">{{ tr('仅看已选') }}</ElCheckbox>
      <ElButton class="btn btn-sm" :disabled="allSelected" @click="selectResults">{{ tr('全选搜索结果（{0}）', [selectable.length]) }}</ElButton>
      <ElButton class="btn btn-sm" :disabled="!selected.size" @click="clearSelection">{{ tr('清空选择') }}</ElButton>
    </div>
    <div v-if="results.length" ref="list" class="allowlist-models" @keydown.esc.prevent.stop="search.focus()">
      <ElCheckbox v-for="(name, index) in results" :key="name" :class="{ active: selected.has(name) }"
        :model-value="selected.has(name)" @change="toggle(name, index)" @keydown.enter.prevent="toggle(name, index)" @keydown.up.prevent="focusOption(index - 1)" @keydown.down.prevent="focusOption(index + 1)" @keydown.home.prevent="focusOption(0)" @keydown.end.prevent="focusOption(results.length - 1)">
        <span class="mono">{{ name }}</span>
        <ElTag size="small" type="warning" v-if="!granted.has(name)">{{ tr('已不在团队授权范围') }}</ElTag>
      </ElCheckbox>
    </div>
    <div v-else class="hint" role="status">{{ granted.size ? tr('没有匹配项') : tr('当前团队暂无授权模型。') }}</div>
    <div v-if="error && (granted.size || selected.size)" class="allowlist-warning" role="status">{{ error }}</div>
  </div>
</template>

<style scoped>
.model-allowlist { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); margin-top: var(--space-2); }
.allowlist-tools { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); font-size: var(--font-size-12); }
.allowlist-tools strong { margin-right: auto; }
.model-allowlist .el-checkbox { min-height: 30px; margin: 0; height: auto; }
.allowlist-models :deep(.el-checkbox__label) { display: flex; flex: 1; min-width: 0; align-items: center; flex-wrap: wrap; gap: var(--space-2); white-space: normal; }
.allowlist-models { max-height: min(200px, 35vh); overflow-y: auto; overscroll-behavior: contain; padding: var(--space-2); border: 1px solid var(--border); border-radius: var(--radius-sm); }
.allowlist-models .el-checkbox { display: flex; padding: var(--space-2) var(--space-3); border-radius: var(--radius-sm); }
.allowlist-models .el-checkbox:hover { background: var(--surface-hover); }
.allowlist-models .el-checkbox.active { background: var(--accent-soft); color: var(--accent-soft-text); }
.allowlist-models .el-checkbox:focus-within { outline: 2px solid var(--accent); outline-offset: -2px; }
.allowlist-models .mono { flex: 1; overflow-wrap: anywhere; min-width: 0; }
.allowlist-warning { color: var(--warn); font-size: var(--font-size-12); }
</style>
