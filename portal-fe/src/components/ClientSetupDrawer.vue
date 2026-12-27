<script setup>
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { nextTick, ref } from 'vue'
import { tr } from '../i18n/index.js'
import KeyIssuePanel from './KeyIssuePanel.vue'

defineProps({ team: { type: Object, required: true } })
const emit = defineEmits(['choice', 'refresh', 'toast', 'open-playground', 'navigate'])
const dialog = ref(null)
const panel = ref(null)
const drawer = ref(true)

async function open(...args) {
  if (dialog.value?.open) return
  drawer.value = true
  dialog.value?.showModal()
  // Element Plus mounts the panel on the first open.
  await nextTick()
  if (dialog.value?.open) return panel.value?.open(...args)
}

async function openCreate(target) {
  if (dialog.value?.open) return
  drawer.value = false
  dialog.value?.showModal()
  await nextTick()
  if (dialog.value?.open && !panel.value?.openCreate(target)) dialog.value.close()
}

defineExpose({ open, openCreate })
</script>

<template>
  <EditorDialog ref="dialog" class="modal" :class="drawer ? 'client-drawer' : 'modal-lg'"
    :aria-label="drawer ? tr('接入我的软件') : tr('API Key 管理与安全护栏')" @cancel="panel?.closeCreate()"
    @close="!dialog?.open && panel?.reset()">
    <KeyIssuePanel ref="panel" :team="team" @close="dialog?.close()" @choice="emit('choice', $event)"
      @refresh="emit('refresh')" @toast="(...args) => emit('toast', ...args)" @navigate="emit('navigate', $event)"
      @open-playground="emit('open-playground', $event)" />
  </EditorDialog>
</template>

<style scoped>
/* ElDialog teleports the editor root outside the component's scoped tree. */
:global(.zw-editor.el-dialog.modal.client-drawer) {
  inset: 0 0 0 auto;
  margin: 0 0 0 auto;
  width: min(610px, 100vw);
  max-width: 100vw;
  height: 100dvh;
  max-height: 100dvh;
  border-radius: var(--radius-lg) 0 0 var(--radius-lg);
}
:global(.client-drawer.zw-editor > .el-dialog__body),
:global(.client-drawer.zw-editor .modal-inner) { height: 100%; max-height: none; }
</style>
