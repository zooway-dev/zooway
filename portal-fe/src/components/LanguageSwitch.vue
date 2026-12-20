<script setup>
import { Languages } from 'lucide-vue-next'
import { locale, setLocale, tr } from '../i18n/index.js'
</script>

<template>
  <button type="button" class="btn btn-ghost btn-sm language-switch"
    :title="tr('切换语言')" :aria-label="tr('切换语言')"
    @mousedown.stop.prevent
    @click="setLocale(locale === 'en' ? 'zh-CN' : 'en')">
    <Languages :size="15" aria-hidden="true" />
    <span :lang="locale === 'en' ? 'zh-CN' : 'en'">{{ locale === 'en' ? '中文' : 'EN' }}</span>
  </button>
</template>

<style scoped>
.language-switch { flex: none; gap: 5px; min-width: 54px; padding-inline: 6px; white-space: nowrap; }
.modal-header > .language-switch { margin-inline-start: auto; }
</style>
