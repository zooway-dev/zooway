<script setup>
import EditorDialog from '../../../../common-fe/src/components/EditorDialog.vue'
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { Crop, X } from 'lucide-vue-next'
import { tr } from '../../i18n/index.js'
import { cropSquare } from '../../utils/supportChannels.js'
import { ElButton, ElSlider } from '../../utils/ui.js'

const props = defineProps({ file: { type: Blob, required: true }, initial: Object, busy: Boolean, issue: String })
const emit = defineEmits(['apply', 'cancel'])
const dialog = ref(null)
const src = URL.createObjectURL(props.file)
const width = ref(0)
const height = ref(0)
const limit = computed(() => Math.min(width.value, height.value))
const area = ref(null)
const failed = ref(false)
let drag

onMounted(() => dialog.value.showModal())
onBeforeUnmount(() => {
  dialog.value?.close()
  URL.revokeObjectURL(src)
})

function ready(event) {
  width.value = event.target.naturalWidth
  height.value = event.target.naturalHeight
  area.value = props.initial ?? cropSquare(width.value, height.value, limit.value)
}

function resize(size) {
  const { x, y, size: old } = area.value
  const delta = (old - size) / 2
  area.value = cropSquare(width.value, height.value, size, x + delta, y + delta)
}

function nudge(event) {
  const delta = { ArrowUp: [0, -1], ArrowDown: [0, 1], ArrowRight: [1, 0], ArrowLeft: [-1, 0] }[event.key]
  if (!delta || !area.value) return
  event.preventDefault()
  const step = event.shiftKey ? 10 : 1
  const { x, y, size } = area.value
  area.value = cropSquare(width.value, height.value, size, x + delta[0] * step, y + delta[1] * step)
}

function start(event) {
  if (!area.value || props.busy || !event.isPrimary || event.button !== 0) return
  const surface = event.currentTarget
  const rect = surface.getBoundingClientRect()
  if (!rect.width || !rect.height) return
  surface.setPointerCapture(event.pointerId)
  const scale = width.value / rect.width
  const { size } = area.value
  if (!event.target.closest('.selection')) {
    area.value = cropSquare(width.value, height.value, size,
      (event.clientX - rect.left) * scale - size / 2, (event.clientY - rect.top) * scale - size / 2)
  }
  drag = { ...area.value, id: event.pointerId, corner: event.target.dataset.corner,
    left: event.clientX, top: event.clientY, scale }
}

function move(event) {
  if (event.pointerId !== drag?.id || props.busy) return
  const { x, y, size, corner, left, top, scale } = drag
  const dx = (event.clientX - left) * scale
  const dy = (event.clientY - top) * scale
  if (!corner) {
    area.value = cropSquare(width.value, height.value, size, x + dx, y + dy)
    return
  }
  // Keep the corner opposite the pointer fixed, including at the image edges.
  const west = corner.endsWith('w')
  const north = corner.startsWith('n')
  const bound = Math.min(west ? x + size : width.value - x, north ? y + size : height.value - y)
  const delta = Math.abs(dx) > Math.abs(dy) ? (west ? -dx : dx) : (north ? -dy : dy)
  const side = Math.min(bound, Math.max(32, Math.round(size + delta)))
  area.value = cropSquare(width.value, height.value, side, west ? x + size - side : x, north ? y + size - side : y)
}

function cancel() {
  if (!props.busy) emit('cancel')
}

const frameStyle = computed(() => ({
  left: area.value.x / width.value * 100 + '%', top: area.value.y / height.value * 100 + '%',
  width: area.value.size / width.value * 100 + '%', height: area.value.size / height.value * 100 + '%',
}))
const previewStyle = computed(() => ({
  width: width.value / area.value.size * 100 + '%',
  left: -area.value.x / area.value.size * 100 + '%', top: -area.value.y / area.value.size * 100 + '%',
}))
</script>

<template>
  <Teleport to="body">
    <EditorDialog class="modal crop-dialog" size="md" ref="dialog" aria-labelledby="crop-title" @cancel="cancel">
      <div class="modal-inner">
        <div class="modal-header">
          <h3 id="crop-title">{{ tr('裁剪渠道图片') }}</h3>
          <ElButton class="btn btn-icon btn-ghost" :disabled="busy" :aria-label="tr('关闭')" @click="cancel"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <p v-if="failed" role="alert">{{ tr('图片无法读取，请重新选择。') }}</p>
          <template v-else>
            <p id="crop-instructions">{{ tr('拖动选框或用方向键移动，拖动四角或滑动下方滑块调整大小。请保留二维码四周的白边。') }}</p>
            <div class="crop-workspace">
              <div class="stage">
                <div class="crop-surface" tabindex="0" role="group" aria-describedby="crop-instructions"
                  :aria-label="tr('裁剪区域')" :style="area ? { width: 'min(100%, ' + (44 * width / height) + 'dvh)' } : {}"
                  @pointerdown="start" @pointermove="move" @pointerup="move" @lostpointercapture="drag = null" @keydown="nudge">
                  <img :src="src" draggable="false" :alt="tr('渠道图片')" @load="ready" @error="failed = true" />
                  <div v-if="area" class="selection" :style="frameStyle">
                    <span v-for="corner in ['nw','ne','sw','se']" :key="corner" :data-corner="corner"></span>
                  </div>
                </div>
              </div>
              <div v-if="area" class="crop-controls">
                <div class="crop-preview"><img :src="src" :alt="tr('裁剪预览')" :style="previewStyle" draggable="false" /></div>
                <div class="size-controls">
                  <label for="crop-size">{{ tr('选框大小') }}</label>
                  <span class="num">{{ area.size }} × {{ area.size }} {{ tr('像素') }}</span>
                  <ElSlider
                    id="crop-size"
                    size="small"
                    :min="Math.min(limit, 32)"
                    :max="limit"
                    :model-value="area.size"
                    :disabled="busy"
                    :show-tooltip="false"
                    :aria-label="tr('选框大小')"
                    @update:model-value="resize(Number($event))"
                  />
                </div>
              </div>
            </div>
          </template>
          <p v-if="issue" class="error" role="alert">{{ issue }}</p>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" :disabled="busy" @click="cancel">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary apply-crop" :disabled="busy || !area || failed" @click="emit('apply', area)">
            <Crop :size="14" /> {{ busy ? tr('正在压缩…') : tr('应用裁剪') }}
          </ElButton>
        </div>
      </div>
    </EditorDialog>
  </Teleport>
</template>

<style scoped>
p { margin: 0; color: var(--text-muted); line-height: 1.55; font-size: var(--font-size-13); }
.error, [role="alert"] { color: var(--danger); }
.crop-workspace { display: grid; flex: none; grid-template-columns: minmax(0, 1fr) 166px; align-items: center; gap: var(--space-5); }
.stage { display: grid; place-items: center; grid-template-columns: minmax(0, 1fr); min-height: 150px; padding: var(--space-4); background: var(--surface-subtle); border: 1px solid var(--border); border-radius: var(--radius-md); }
.crop-surface { position: relative; overflow: hidden; cursor: crosshair; touch-action: none; user-select: none; }
.crop-surface:focus-visible { outline: 2px solid var(--accent); outline-offset: 3px; }
.crop-surface img { width: 100%; display: block; pointer-events: none; }
.selection, .crop-preview img { transition-property: none; }
.selection {
  position: absolute; cursor: move;
  outline: 100vmax solid var(--scrim);
  border: 2px solid var(--surface);
  box-shadow: var(--ring-selected);
}
.selection span { position: absolute; width: min(24px, 34%); height: min(24px, 34%); cursor: nwse-resize; }
.selection span::after { content: ''; display: block; width: min(12px, 100%); height: min(12px, 100%); border-radius: var(--radius-xs); border: 2px solid var(--surface); background: var(--accent); }
[data-corner="nw"] { top: 0; left: 0; }
.selection [data-corner="ne"] { top: 0; right: 0; transform: rotate(90deg); cursor: nesw-resize; }
.selection [data-corner="sw"] { bottom: 0; left: 0; transform: rotate(-90deg); cursor: nesw-resize; }
[data-corner="se"] { bottom: 0; right: 0; transform: rotate(180deg); }
.crop-controls, .size-controls { display: grid; gap: var(--space-4); }
.crop-preview { position: relative; overflow: hidden; aspect-ratio: 1; background: var(--surface); box-shadow: var(--ring-border); border-radius: var(--radius-sm); }
.crop-preview img { position: absolute; max-width: none; }
.size-controls { gap: var(--space-2); font-size: var(--font-size-13); min-width: 0; }
.num { font-size: var(--font-size-12); color: var(--text-muted); }
@media (width < 600px) {
  .crop-workspace { grid-template-columns: minmax(0, 1fr); gap: var(--space-5); }
  .crop-controls { grid-template-columns: minmax(60px, 28%) minmax(0, 1fr); align-items: center; }
  .modal-body { padding: var(--space-4); }
}
</style>
