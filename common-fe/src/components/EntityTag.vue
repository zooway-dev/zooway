<script setup>
import { ElTag, ElTooltip } from '../utils/ui.js'

defineProps({
  text: { type: String, required: true },
  detail: String,
  ordinal: Number,
  type: { type: String, default: 'info' },
  mono: Boolean,
})
</script>

<template>
  <ElTag class="entity-tag" :type="type" effect="light" size="small">
    <span v-if="ordinal" class="num">{{ ordinal }}.</span>
    <ElTooltip :content="detail ? text + ' · ' + detail : text" :trigger="['hover', 'focus']" :trigger-keys="[]">
      <span class="entity-code" :class="{ mono }" tabindex="0">{{ text }}</span>
    </ElTooltip>
    <slot />
  </ElTag>
</template>
