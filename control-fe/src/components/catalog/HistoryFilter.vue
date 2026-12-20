<script setup>
import { ref, watch } from 'vue'
import { tr } from '../../i18n/index.js'
import CatalogPicker from './CatalogPicker.vue'
import { containsModelSecret } from './catalogOptions.js'

// Historical identifiers remain valid filters even after an object leaves the live catalog.
const props = defineProps({
  modelValue: { type: String, default: '' },
  label: { type: String, required: true },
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
const draft = ref(props.modelValue)
const rejected = ref(false)
watch(() => props.modelValue, value => {
  draft.value = value
  rejected.value = false
})

function input(event, commit) {
  const value = event.target.value
  rejected.value = containsModelSecret(value)
  if (rejected.value) {
    event.target.value = draft.value
    return
  }
  draft.value = commit ? value.trim() : value
  if (commit || !props.lazy) emit('update:modelValue', draft.value)
}

function enter(event) {
  if (event.isComposing) return
  event.preventDefault()
  if (rejected.value) return
  input(event, true)
  if (!rejected.value) emit('submit')
}

function paste(event) {
  if (!containsModelSecret(event.clipboardData?.getData('text') || '')) return
  event.preventDefault()
  rejected.value = true
}

function choose(item) {
  rejected.value = containsModelSecret(item.id)
  if (rejected.value) return
  draft.value = item.id
  emit('update:modelValue', item.id)
  emit('select', item)
}
</script>

<template>
  <div class="history-filter">
    <input :id="inputId" class="input mono" type="search" autocomplete="off" :aria-label="label" :title="draft || label"
      :value="draft" :disabled="disabled" :required="required" :maxlength="maxlength" :placeholder="placeholder || label"
      :aria-invalid="rejected || undefined" @input="input($event, false)" @paste="paste"
      @change="input($event, true)" @keydown.enter="enter" />
    <CatalogPicker v-if="items || loadPage" search-only :label="tr('搜索{0}', label)"
      :disabled="disabled" :model-value="modelValue" :load-page="loadPage" :items="items"
      :empty-label="required ? undefined : emptyLabel || tr('清空')" @select="choose" />
    <span v-if="rejected" role="alert">{{ tr('请勿输入完整 API Key。') }}</span>
  </div>
</template>

<style scoped>
.history-filter { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; min-width: 0; max-width: 100%; }
.history-filter > input { flex: 1; min-width: 0; }
.history-filter > span { flex: 1 0 100%; font-size: 12px; color: var(--danger); }
</style>
