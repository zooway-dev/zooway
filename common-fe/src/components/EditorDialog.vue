<script setup>
import { computed, nextTick, ref, useAttrs, watchPostEffect } from 'vue'
import { ElDialog, ElDrawer } from '../utils/ui.js'

defineOptions({ inheritAttrs: false })
const props = defineProps({
  onCancel: Function,
  drawer: Boolean,
  size: { type: String, default: 'md', validator: (size, props) => size === 'md' || size === 'lg' || (!props.drawer && size === 'sm') },
})
const emit = defineEmits(['close'])
const attrs = useAttrs()
// SSR has no overlay host. Render the same editor fields for server-side checks.
const server = import.meta.env.SSR
// Both overlays mount their slot lazily. Only ElDialog exposes its content ref.
const content = ref(null)
const open = ref(false)
const body = computed(() => content.value?.parentElement)
const element = computed(() => body.value?.closest('.zw-editor'))

let opening = false
function showModal() {
  if (open.value) return
  opening = true
  open.value = true
}
function close() { open.value = false }
function afterLeave() {
  if (open.value) return
  element.value?.removeAttribute('data-editor-open')
  element.value?.removeAttribute('data-page-gutter')
  emit('close')
}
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
  // The focus trap can run after the form has focused its first input.
  if (!opening || (event.target !== element.value && !event.target.matches('.el-drawer__sr-focus'))) return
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

// Keep the marker through leave, unless another editor takes over during the fade.
// The root box stays narrower by the reserved gutter even when clientWidth grows.
function markOpen(editor) {
  const root = editor.ownerDocument.documentElement
  const hasGutter = root.getBoundingClientRect().width < window.innerWidth
  root.querySelector('.zw-editor-overlay.is-leaving .zw-editor[data-editor-open]')?.removeAttribute('data-editor-open')
  editor.toggleAttribute('data-page-gutter', hasGutter)
  editor.setAttribute('data-editor-open', 'true')
}

watchPostEffect(() => {
  const editor = element.value
  if (!editor) return
  if (open.value && !editor.hasAttribute('data-editor-open')) markOpen(editor)
  // ElDialog places the modal role on the overlay. ElDrawer owns the role directly.
  const overlay = editor.closest('[role="dialog"]')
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
  <component v-else :is="drawer ? ElDrawer : ElDialog" v-bind="$attrs" :model-value="open"
    class="zw-editor" :class="{ 'modal-sm': size === 'sm', 'modal-lg': !drawer && size === 'lg' }"
    :size="drawer ? (size === 'lg' ? 'var(--drawer-lg)' : 'var(--drawer-md)') : undefined"
    :with-header="drawer ? false : undefined" tabindex="-1"
    :modal-class="{ 'zw-editor-overlay': true, 'is-leaving': !open }" append-to-body align-center
    :lock-scroll="false" :show-close="false" :before-close="cancel"
    :close-on-press-escape="false" @keydown.esc.capture="captureEscape" @keydown.esc="escape"
    @focusin="preserveEditorFocus" @focusout="recoverFocus"
    @opened="opening = false" @closed="afterLeave">
    <div ref="content" class="zw-editor-content"><slot /></div>
  </component>
</template>
