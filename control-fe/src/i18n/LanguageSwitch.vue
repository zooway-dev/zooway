<script setup>
import { computed } from 'vue'
import { Languages } from 'lucide-vue-next'
import { locale, setLocale } from './index.js'

const target = computed(() => locale.value === 'en'
  ? { code: 'zh-CN', name: '切换到简体中文', label: '中文' }
  : { code: 'en', name: 'Switch to English', label: 'EN' })
</script>

<template>
  <button class="btn btn-ghost btn-sm language-switch" type="button"
    :lang="target.code" :title="target.name" :aria-label="target.name" @click="setLocale(target.code)">
    <Languages :size="15" aria-hidden="true" /> {{ target.label }}
  </button>
</template>

<style scoped>
.language-switch { flex: none; min-width: 62px; }
</style>
