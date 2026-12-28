<script setup>
import { computed, ref } from 'vue'
import { ElSelect, ElOption, ElTag } from '../../../common-fe/src/utils/ui.js'
import { tr } from '../i18n/index.js'

const props = defineProps({
  modelValue: { type: String, default: '' },
  items: { type: Array, required: true },
  label: { type: String, required: true },
  hint: { type: String, required: true },
  placeholder: String,
  disabled: Boolean,
})
const emit = defineEmits(['update:modelValue'])
const query = ref('')
const chosen = computed(() => props.items.find(item => item.id === props.modelValue))

// Search only public captions, identifiers and masked descriptions, never a whole Key.
const results = computed(() => {
  const term = query.value.trim().toLowerCase()
  if (!term) return props.items
  return props.items.filter(item =>
    [item.id, item.label, item.detail].some(text => text?.toLowerCase().includes(term)))
})

function choose(id) {
  if (!props.disabled && results.value.some(item => item.id === id)) emit('update:modelValue', id)
}
</script>

<template>
  <ElSelect class="entity-select" filterable default-first-option :disabled="disabled || !items.length" :model-value="chosen?.id"
    :empty-values="[null, undefined]" :aria-label="label" :placeholder="placeholder || hint" :no-match-text="tr('没有匹配项')"
    :filter-method="text => query = text" @visible-change="query = ''" @update:model-value="choose"
    popper-class="portal-entity-options">
    <ElOption v-for="item in results" :key="item.id" :value="item.id" :label="item.label || item.id">
      <div class="entity-caption">
        <span :class="{ mono: !item.label }">{{ item.label || item.id }}</span>
        <ElTag v-if="item.badge" size="small" type="info">{{ item.badge }}</ElTag>
      </div>
      <div v-if="item.detail" class="entity-detail">{{ item.detail }}</div>
    </ElOption>
  </ElSelect>
</template>

<style scoped>
/* Keep the filter input and selection in one cell. The default absolutely
   positioned caption cannot grow the control for long masked Key names. */
.entity-select :deep(.el-select__selection) {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
}
.entity-select :deep(.el-select__selected-item) { grid-area: 1 / 1; }
.entity-select :deep(.el-select__placeholder:not(.is-transparent)) {
  position: static;
  transform: none;
  line-height: 1.5;
  white-space: normal;
  overflow-wrap: anywhere;
}
.entity-caption { display: flex; justify-content: space-between; align-items: center; gap: var(--space-4); }
.entity-detail { font-size: var(--font-size-12); font-weight: var(--weight-regular); color: var(--text-muted); }
:global(.portal-entity-options .el-select-dropdown__item) {
  min-width: min(300px, calc(100vw - 40px));
  max-width: min(500px, calc(100vw - 32px));
  height: auto;
  padding-block: var(--space-3);
  line-height: 1.5;
  white-space: normal;
  overflow-wrap: anywhere;
}
</style>
