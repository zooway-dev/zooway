<script setup>
import { computed, ref, watch } from 'vue'
import { tr } from '../i18n.js'
import { parseTokenLimit, tokenLimitDraft } from '../utils/format.js'
import { ElInput, ElOption, ElSelect } from '../utils/ui.js'

defineOptions({ inheritAttrs: false })
const props = defineProps({ modelValue: [String, Number], disabled: Boolean })
const emit = defineEmits(['update:modelValue'])
// Open ambiguous lengths such as 128000 as exact Tokens, matching the original value.
function defaultKilo(tokens) {
  return Number(tokens) > 0 && tokens % 1024 === 0 && tokens % 1000 !== 0
}
const kilo = ref(defaultKilo(props.modelValue))
const draft = ref(tokenLimitDraft(props.modelValue, kilo.value))
const tokens = computed(() => parseTokenLimit(draft.value, kilo.value))
const invalid = computed(() => tokens.value === null)

watch(() => props.modelValue, value => {
  if (value === tokens.value) return
  kilo.value = defaultKilo(value)
  draft.value = tokenLimitDraft(value, kilo.value)
})

function edit(value) {
  draft.value = value
  emit('update:modelValue', tokens.value)
}

function changeUnit(next) {
  if (invalid.value) return
  draft.value = tokenLimitDraft(tokens.value, next)
  kilo.value = next
}
</script>

<template>
  <div class="token-limit">
    <ElInput v-bind="$attrs" :model-value="draft" class="num" :disabled="disabled"
      :inputmode="kilo ? 'decimal' : 'numeric'" :aria-invalid="invalid" @update:model-value="edit" />
    <ElSelect :model-value="kilo" :aria-label="tr('上限单位')" :disabled="disabled || invalid"
      :fit-input-width="false" @update:model-value="changeUnit">
      <ElOption label="Token" :value="false" />
      <ElOption label="K Token" :value="true">K Token (× 1024)</ElOption>
    </ElSelect>
    <span v-if="invalid" class="token-error" role="alert">{{ tr('换算后须为正整数 Token') }}</span>
  </div>
</template>

<style scoped>
.token-limit { display: grid; grid-template-columns: minmax(0, 1fr) 94px; gap: var(--space-2); align-items: center; min-width: 0; }
.token-limit :deep(.el-input), .token-limit :deep(.el-select) { min-width: 0; width: 100%; }
.token-error { grid-column: 1 / -1; font-size: var(--font-size-12); color: var(--danger); }
</style>
