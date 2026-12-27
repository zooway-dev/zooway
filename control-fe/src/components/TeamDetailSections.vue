<script setup>
import { ElDisclosure } from '../utils/ui.js'

defineProps({ internal: Boolean, expand: Boolean, policyTitle: String })
</script>

<template>
  <template v-if="internal">
    <slot name="funding" />
    <slot name="access" />
    <ElDisclosure :title="policyTitle" :open="expand">
      <slot name="contract" />
      <slot name="limits" />
    </ElDisclosure>
  </template>
  <template v-else>
    <slot name="contract" />
    <slot name="funding" />
    <slot name="limits" />
    <slot name="access" />
  </template>
</template>
