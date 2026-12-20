<script setup>
import { onMounted, ref } from 'vue'
import { Pin, PinOff, RotateCcw, X } from 'lucide-vue-next'
import { tr } from '../../i18n/index.js'

const props = defineProps({ groups: Array, preferences: Object, canConfigure: Boolean })
const emit = defineEmits(['close', 'navigate', 'pin', 'fold', 'restore'])
const dialog = ref(null)
onMounted(() => dialog.value.showModal())

function open(id, filter) {
  dialog.value.close()
  emit('navigate', id, filter)
}

function pinned(item) {
  return props.preferences.pins.includes(item.id)
}
</script>

<template>
  <dialog ref="dialog" class="modal all-features" :aria-label="tr('全部功能')" @click.self="dialog.close()" @close="emit('close')">
    <div class="modal-inner">
      <header class="modal-header">
        <h3>{{ tr('全部功能') }}</h3>
        <button class="btn btn-ghost btn-icon" type="button" :aria-label="tr('关闭')" @click="dialog.close()"><X :size="16" /></button>
      </header>
      <div class="modal-body">
        <p class="sub">{{ tr('置顶和分组展开偏好仅影响当前账号在本浏览器中的侧边栏。') }}</p>
        <div class="choices">
          <section v-for="group in groups" :key="group.id">
            <header>
              <strong>{{ group.title || tr('总览') }}</strong>
              <label v-if="group.title">
                <input type="checkbox" :checked="!(preferences.folds[group.id] ?? group.folded)"
                  @change="emit('fold', group)" />
                {{ tr('默认展开') }}
              </label>
            </header>
            <div v-for="item in group.items" :key="item.id" class="choice">
              <button class="btn btn-ghost destination" type="button" @click="open(item.id)">
                <component :is="item.icon" :size="16" />{{ item.label }}
              </button>
              <button v-if="item.id !== 'dashboard'" class="btn btn-ghost btn-sm btn-icon" type="button"
                :class="{ pinned: pinned(item) }" :aria-pressed="pinned(item)" :data-pin="item.id"
                :title="pinned(item) ? tr('取消置顶') : tr('置顶')"
                :aria-label="pinned(item) ? tr('取消置顶{0}', item.label) : tr('置顶{0}', item.label)"
                @click="emit('pin', item.id)">
                <PinOff v-if="pinned(item)" :size="15" /><Pin v-else :size="15" />
              </button>
            </div>
          </section>
        </div>
      </div>
      <footer class="modal-footer">
        <button class="btn btn-ghost" type="button" @click="emit('restore')"><RotateCcw :size="14" />{{ tr('恢复站点布局') }}</button>
        <button v-if="canConfigure" class="btn" type="button" @click="open('settings', { tab: 'navigation' })">{{ tr('导航管理') }}</button>
        <button class="btn btn-primary" type="button" @click="dialog.close()">{{ tr('完成') }}</button>
      </footer>
    </div>
  </dialog>
</template>

<style scoped>
.all-features { width: min(860px, 95vw); }
.choices { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); align-items: start; gap: 16px 28px; }
.choices section { min-width: 0; }
.choices header, .choices label, .choice { display: flex; align-items: center; gap: 6px; }
.choices header, .choice { justify-content: space-between; }
.choices header { padding: 8px; font-size: 13px; border-bottom: 1px solid var(--border-subtle); }
.choices label { color: var(--text-secondary); font-size: 12px; flex-shrink: 0; cursor: pointer; }
.destination { flex: 1; justify-content: start; white-space: normal; text-align: left; height: auto; min-width: 0; }
.destination :deep(svg) { flex-shrink: 0; }
.pinned { color: var(--accent); background: var(--accent-soft); }
.modal-footer { flex-wrap: wrap; }
.modal-footer .btn:first-child { margin-right: auto; }
@media (max-width: 680px) { .choices { grid-template-columns: 1fr; } }
</style>
