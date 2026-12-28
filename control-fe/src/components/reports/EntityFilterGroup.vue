<script setup>
import { computed } from 'vue'
import HistoryFilter from '../catalog/HistoryFilter.vue'
import { DEFAULT_ENTITY_FILTERS, ENTITY_FIELD_SPECS, resolveEntityFilterKinds } from '../catalog/entityFieldSpecs.js'
import { endpointChoices, keyChoices, modelChoices, poolChoices, teamChoices, updateFilter, userChoices } from './reportChoices.js'

// Composite multi-entity filter bar for high-frequency operational dimensions
// (team / user / key / model / endpoint / business / request).
// Supports picking a subset via `fields`, hiding unused fields via `hide`,
// automatic formula-computed per-kind widths, and RBAC-safe cascading lookups.
const props = defineProps({
  model: { type: Object, required: true },
  fields: { type: Array, default: () => DEFAULT_ENTITY_FILTERS },
  hide: { type: Array, default: () => [] },
  fieldKeys: { type: Object, default: () => ({}) },
  overrides: { type: Object, default: () => ({}) },
  items: { type: Object, default: () => ({}) },
  loaders: { type: Object, default: () => ({}) },
  autoLoad: { type: Boolean, default: true },
  cascade: { type: Boolean, default: true },
  showLabels: { type: Boolean, default: true },
  inline: { type: Boolean, default: false },
  fieldClass: { type: String, default: '' },
  idPrefix: { type: String, default: '' },
  lazy: { type: Boolean, default: false },
})
const emit = defineEmits(['change', 'select', 'submit'])

function keyOf(kind) {
  return props.fieldKeys?.[kind] || ENTITY_FIELD_SPECS[kind]?.fieldKey || kind
}

// Memoize cascading default loaders by exact reactive dependency to avoid flushing unrelated dropdown caches.
const teamVal = computed(() => String(props.model?.[keyOf('team')] || ''))
const userVal = computed(() => String(props.model?.[keyOf('user')] || ''))
const modelVal = computed(() => String(props.model?.[keyOf('model')] || ''))
const defaultTeamLoader = computed(() => (props.autoLoad ? teamChoices() : undefined))
const defaultUserLoader = computed(() => (props.autoLoad ? userChoices(teamVal.value) : undefined))
const defaultKeyLoader = computed(() => (props.autoLoad && !userVal.value ? keyChoices(teamVal.value) : undefined))
const defaultModelLoader = computed(() => (props.autoLoad ? modelChoices() : undefined))
const defaultEndpointLoader = computed(() => (props.autoLoad ? endpointChoices() : undefined))
const defaultBusinessLoader = computed(() => (props.autoLoad ? poolChoices(teamVal.value, modelVal.value) : undefined))

function resolveLoader(kind) {
  if (props.loaders && Object.prototype.hasOwnProperty.call(props.loaders, kind)) {
    return props.loaders[kind] || undefined
  }
  if (!props.autoLoad) return undefined
  if (kind === 'team') return defaultTeamLoader.value
  if (kind === 'user') return defaultUserLoader.value
  if (kind === 'key') return defaultKeyLoader.value
  if (kind === 'model') return defaultModelLoader.value
  if (kind === 'endpoint') return defaultEndpointLoader.value
  if (kind === 'business') return defaultBusinessLoader.value
  return undefined
}

const entries = computed(() => resolveEntityFilterKinds(props.fields, props.hide).map(kind => {
  const spec = ENTITY_FIELD_SPECS[kind]
  const fieldKey = keyOf(kind)
  const extra = props.overrides?.[kind] || {}
  const inputId = extra.inputId || (props.idPrefix ? `${props.idPrefix}-${fieldKey}` : undefined)
  return {
    kind,
    fieldKey,
    inputId,
    label: extra.label || spec.label,
    placeholder: extra.placeholder || spec.placeholder,
    lazy: extra.lazy ?? props.lazy,
    disabled: Boolean(extra.disabled),
    required: Boolean(extra.required),
    items: props.items?.[kind],
    loadPage: resolveLoader(kind),
  }
}))

function onUpdate(entry, value) {
  const previous = props.model[entry.fieldKey]
  if (props.cascade) updateFilter(props.model, entry.fieldKey, value)
  else props.model[entry.fieldKey] = value
  emit('change', { kind: entry.kind, fieldKey: entry.fieldKey, value, previous })
}

function onSelect(entry, item) {
  emit('select', { kind: entry.kind, fieldKey: entry.fieldKey, item })
}

function onSubmit(entry) {
  emit('submit', { kind: entry.kind, fieldKey: entry.fieldKey })
}
</script>

<template>
  <div class="entity-filter-group" :class="{ 'efg-inline': inline }">
    <template v-for="entry in entries" :key="entry.kind">
      <div v-if="showLabels" class="field" :class="fieldClass">
        <label :for="entry.inputId">{{ entry.label }}</label>
        <HistoryFilter
          :kind="entry.kind"
          :input-id="entry.inputId"
          :label="entry.label"
          :placeholder="entry.placeholder"
          :lazy="entry.lazy"
          :disabled="entry.disabled"
          :required="entry.required"
          :items="entry.items"
          :load-page="entry.loadPage"
          :model-value="model[entry.fieldKey] || ''"
          @update:model-value="onUpdate(entry, $event)"
          @select="onSelect(entry, $event)"
          @submit="onSubmit(entry)"
        />
      </div>
      <HistoryFilter
        v-else
        :kind="entry.kind"
        :input-id="entry.inputId"
        :label="entry.label"
        :placeholder="entry.placeholder"
        :lazy="entry.lazy"
        :disabled="entry.disabled"
        :required="entry.required"
        :items="entry.items"
        :load-page="entry.loadPage"
        :model-value="model[entry.fieldKey] || ''"
        @update:model-value="onUpdate(entry, $event)"
        @select="onSelect(entry, $event)"
        @submit="onSubmit(entry)"
      />
    </template>
  </div>
</template>

<style scoped>
.entity-filter-group:not(.filter-grid) {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-3) var(--space-5);
}
.entity-filter-group.efg-inline {
  display: contents;
}
.entity-filter-group > .field {
  flex: 0 0 auto;
  min-width: 0;
  margin: 0;
}
@media (width < 840px) {
  .entity-filter-group > .field {
    flex: 1 1 100%;
  }
}
</style>
