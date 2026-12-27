<script setup>
import { computed, nextTick, ref, useAttrs, watchPostEffect } from 'vue'
import { ElDialog } from '../utils/ui.js'

defineOptions({ inheritAttrs: false })
const props = defineProps({ onCancel: Function })
const emit = defineEmits(['close'])
const attrs = useAttrs()
// SSR has no overlay host. Render the same editor fields for server-side checks.
const server = import.meta.env.SSR
const base = ref(null)
const open = ref(false)
const element = computed(() => base.value?.dialogContentRef?.$el)
const body = computed(() => element.value?.querySelector(':scope > .el-dialog__body'))

let opening = false
function showModal() {
  if (open.value) return
  opening = true
  open.value = true
}
function close() { open.value = false }
function cancel() {
  // Editors own the decision to go back a step, keep a busy form, or close.
  if (props.onCancel) props.onCancel()
  else close()
}
function escape(event) {
  if (event.defaultPrevented || event.isComposing) return
  event.preventDefault()
  event.stopPropagation()
  if (!event.repeat) cancel()
}
function captureEscape(event) {
  // A popover can already be visible while focus is still on its trigger.
  // Keep Escape in the browser's top layer until its toggle event runs.
  const picker = element.value?.querySelector('[popover]:popover-open')
  if (picker && !picker.contains(event.target)) {
    event.stopPropagation()
    return
  }
  // ElSelect consumes Esc even when closed. An expanded picker gets the first Esc.
  if (event.target?.matches?.('.el-select__input[aria-expanded="false"]')) escape(event)
}
function preserveEditorFocus(event) {
  // A form can focus its first field on nextTick before ElDialog focuses the container.
  if (!opening) return
  opening = false
  const field = event.relatedTarget
  if (body.value?.contains(field)) field.focus()
}
function recoverFocus(event) {
  // Removing the focused confirmation button can leave Esc addressed to the page.
  if (event.relatedTarget) return
  nextTick(() => {
    if (open.value && document.activeElement === document.body) element.value?.focus({ preventScroll: true })
  })
}

// Element Plus places the modal role on the overlay, one level above the editor.
watchPostEffect(() => {
  const overlay = element.value?.closest('[role="dialog"]')
  if (!overlay) return
  for (const name of ['aria-label', 'aria-labelledby']) {
    if (attrs[name]) overlay.setAttribute(name, attrs[name])
    else overlay.removeAttribute(name)
  }
})
defineExpose({ open, showModal, close, body, querySelector: selector => element.value?.querySelector(selector) })
</script>

<template>
  <div v-if="server" v-bind="$attrs" role="dialog" class="zw-editor"><slot /></div>
  <ElDialog v-else ref="base" v-bind="$attrs" :model-value="open" class="zw-editor" :data-editor-open="open || undefined"
    modal-class="zw-editor-overlay" append-to-body align-center :show-close="false" :before-close="cancel"
    :close-on-press-escape="false" @keydown.esc.capture="captureEscape" @keydown.esc="escape"
    @focusin.self="preserveEditorFocus" @focusout="recoverFocus"
    @opened="opening = false" @closed="!open && emit('close')">
    <slot />
  </ElDialog>
</template>
