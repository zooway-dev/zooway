<script setup>
import { ElButton, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import { Languages } from 'lucide-vue-next'
import { locale, setLocale, tr } from '../i18n/index.js'
</script>

<template>
  <ElTooltip :content="tr('切换语言')">
    <ElButton class="btn btn-ghost btn-sm language-switch" :aria-label="tr('切换语言')"
      @mousedown.stop.prevent @click="setLocale(locale === 'en' ? 'zh-CN' : 'en')">
      <Languages :size="15" aria-hidden="true" />
      <span :lang="locale === 'en' ? 'zh-CN' : 'en'">{{ locale === 'en' ? '中文' : 'EN' }}</span>
    </ElButton>
  </ElTooltip>
</template>

<style scoped>
.language-switch { flex: none; gap: var(--space-2); min-width: 54px; padding-inline: var(--space-2); white-space: nowrap; }
.modal-header > .language-switch { margin-inline-start: auto; }
</style>
