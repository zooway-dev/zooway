<script setup>
import { ArrowUpRight, Eye, EyeOff, Pin, PinOff } from 'lucide-vue-next'
import { tr } from '../../i18n/index.js'
import { NON_HIDEABLE_NAV_ITEMS } from '../../utils/navigation.js'
import { ElButton, ElCheckbox, ElTag, ElTooltip } from '../../utils/ui.js'

const props = defineProps({
  groups: { type: Array, required: true },
  state: { type: Object, required: true },
  readonly: Boolean,
})
const emit = defineEmits(['open', 'pin', 'hide', 'fold'])

function pinned(item) {
  return (props.state.pins || []).includes(item.id)
}

function isHidden(item) {
  return (props.state.hidden || []).includes(item.id)
}

function canHide(item) {
  return !NON_HIDEABLE_NAV_ITEMS.has(item.id)
}

function isExpanded(group) {
  return !(props.state.folds?.[group.id] ?? group.folded ?? false)
}

function hiddenCount(group) {
  return (group.items || []).filter(isHidden).length
}
</script>

<template>
  <div class="choices">
    <section v-for="group in groups" :key="group.id">
      <header>
        <span class="group-title-wrap">
          <strong>{{ group.title || tr('总览') }}</strong>
          <ElTag v-if="hiddenCount(group)" type="info" effect="light" size="small">{{ tr('已隐藏 {0}', hiddenCount(group)) }}</ElTag>
        </span>
        <ElCheckbox v-if="group.title && !readonly" class="group-expand-check" :model-value="isExpanded(group)" @change="emit('fold', group)">
          {{ tr('默认展开') }}
        </ElCheckbox>
      </header>
      <div v-for="item in group.items" :key="item.id" class="choice" :class="{ muted: isHidden(item) }">
        <ElButton text class="btn btn-ghost destination" native-type="button" :disabled="item.unavailable" @click="emit('open', item)">
          <component :is="item.icon" :size="16" />
          <span>{{ item.label }}</span>
          <ElTag v-if="isHidden(item)" type="info" effect="light" size="small">{{ tr('已隐藏') }}</ElTag>
          <ArrowUpRight v-if="!item.unavailable" :size="13" aria-hidden="true" />
        </ElButton>
        <div v-if="!readonly" class="choice-actions">
          <ElTooltip
            v-if="item.id !== 'dashboard' && !isHidden(item)"
            :content="pinned(item) ? tr('取消置顶') : tr('置顶')"
            :disabled="!(pinned(item) ? tr('取消置顶') : tr('置顶'))"
          >
            <ElButton size="small" text
              class="btn btn-ghost btn-sm btn-icon"
              native-type="button"
              :class="{ pinned: pinned(item) }"
              :aria-pressed="pinned(item)"
              :data-pin="item.id"
              :aria-label="pinned(item) ? tr('取消置顶{0}', item.label) : tr('置顶{0}', item.label)"
              @click="emit('pin', item.id)"
            >
              <PinOff v-if="pinned(item)" :size="15" /><Pin v-else :size="15" />
            </ElButton>
          </ElTooltip>
          <ElTooltip
            v-if="canHide(item)"
            :content="isHidden(item) ? tr('在侧栏显示') : tr('从侧栏隐藏')"
            :disabled="!(isHidden(item) ? tr('在侧栏显示') : tr('从侧栏隐藏'))"
          >
            <ElButton size="small" text
              class="btn btn-ghost btn-sm btn-icon"
              native-type="button"
              :class="{ hiddenAct: isHidden(item) }"
              :aria-pressed="isHidden(item)"
              :data-hide="item.id"
              :aria-label="isHidden(item) ? tr('恢复显示{0}', item.label) : tr('隐藏{0}', item.label)"
              @click="emit('hide', item.id)"
            >
              <Eye v-if="isHidden(item)" :size="15" /><EyeOff v-else :size="15" />
            </ElButton>
          </ElTooltip>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.choices { display: grid; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); align-items: start; gap: var(--space-5) var(--space-6); }
.choices section { min-width: 0; }
.choices header, .choice, .choice-actions, .group-title-wrap { display: flex; align-items: center; gap: var(--space-2); }
.choices header, .choice { justify-content: space-between; }
.choices header { padding: var(--space-3); font-size: var(--font-size-13); border-bottom: 1px solid var(--border-subtle); }
.group-expand-check { --el-checkbox-text-color: var(--text-secondary); --el-checkbox-font-size: var(--font-size-12); flex-shrink: 0; }
.choice.muted .destination { opacity: 0.56; }
.choice-actions { flex-shrink: 0; }
.destination { flex: 1; justify-content: start; white-space: normal; text-align: left; height: auto; min-width: 0; }
.destination :deep(svg) { flex-shrink: 0; }
.pinned { color: var(--accent-soft-text); background: var(--accent-soft); }
.hiddenAct { color: var(--warn); background: var(--warn-soft); }
.choice-actions .el-button + .el-button { margin-left: 0; }
.destination :deep(> span) { min-width: 0; }
@media (width < 840px) { .choices { grid-template-columns: 1fr; } }
</style>
