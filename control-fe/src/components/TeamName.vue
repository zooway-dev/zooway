<script setup>
import { tr } from '../i18n/index.js'
import { ElTag } from '../utils/ui.js'

defineProps({ diagnostic: Boolean, name: String })
</script>

<template>
  <span v-if="diagnostic">{{ tr('系统诊断团队') }} <ElTag type="primary" effect="light" size="small">{{ tr('内置') }}</ElTag></span>
  <span v-else>{{ name || '—' }}</span>
</template>
