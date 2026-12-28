<script setup>
import { ElButton } from '../../../common-fe/src/utils/ui.js'
import { ArrowUpRight, BookOpen } from 'lucide-vue-next'
import { session } from '../api/client.js'
import { tr } from '../i18n/index.js'
import { manualLink } from '../utils/firstRequest.js'

const props = defineProps({
  guide: Object,
  title: { type: String, required: true },
  chapter: { type: String, default: 'first-request' },
  complete: Boolean,
})
const emit = defineEmits(['confirm'])

function dismiss() {
  if (props.complete) emit('confirm')
  else props.guide.skip()
  document.getElementById('portal-help')?.focus({ preventScroll: true })
}
</script>

<template>
  <aside v-if="guide && !guide.hidden" class="first-request-tip card" :aria-label="tr('首次使用引导')">
    <div class="guide-copy">
      <strong>{{ title }}</strong>
      <div class="sub"><slot /></div>
    </div>
    <div class="filter-bar">
      <slot name="actions" />
      <a v-if="!session.siteSettings.hideTenantGuide" class="btn btn-ghost"
         :href="manualLink(chapter, session.siteSettings)" target="_blank" rel="noopener noreferrer">
        <BookOpen :size="15" aria-hidden="true" />{{ tr('查看手册') }}<ArrowUpRight :size="14" :aria-label="tr('新窗口')" />
      </a>
      <ElButton class="btn btn-ghost guide-skip" @click="dismiss">
        {{ complete ? tr('确认已核对') : tr('跳过引导') }}
      </ElButton>
    </div>
  </aside>
</template>

<style scoped>
.first-request-tip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-4);
  margin: 0 0 var(--space-5);
  padding: var(--space-4) var(--space-5);
  background: var(--accent-soft);
  border-color: transparent;
  box-shadow: none;
}
.guide-copy { flex: 1 1 250px; min-width: 0; overflow-wrap: anywhere; }
.guide-copy strong { color: var(--accent-soft-text); }
.guide-copy .sub { color: var(--text-secondary); margin-top: var(--space-1); }
.filter-bar { max-width: 100%; gap: var(--space-3); }
.filter-bar a { color: var(--accent-soft-text); }
.filter-bar .btn-ghost { padding: 0 var(--space-3); }
@media (width < 600px) {
  .first-request-tip { padding: var(--space-4); gap: var(--space-3); }
  .filter-bar :deep(.btn), .filter-bar :deep(.el-select__wrapper) { min-height: var(--touch-control-height); }
  .filter-bar :deep(.guide-next) { flex: 1 1 100%; }
}
</style>
