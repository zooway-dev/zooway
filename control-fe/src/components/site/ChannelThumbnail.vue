<script setup>
import { ref, watch } from 'vue'
import { Image, ImageOff } from 'lucide-vue-next'
import { tr } from '../../i18n/index.js'
import { loadSupportImage } from '../../../../common-fe/src/utils/supportMedia.js'

const props = defineProps({ value: { type: String, required: true } })
const preview = ref('')
const failed = ref(false)

watch(() => props.value, (url, _, cleanup) => {
  preview.value = ''
  failed.value = false
  if (!url) return
  const controller = new AbortController()
  const timer = setTimeout(async () => {
    try {
      const src = await loadSupportImage(url, controller.signal)
      if (!controller.signal.aborted) preview.value = src
    } catch {
      if (!controller.signal.aborted) failed.value = true
    }
  }, url.startsWith('data:') ? 0 : 450)
  cleanup(() => {
    clearTimeout(timer)
    controller.abort()
  })
}, { immediate: true })
</script>

<template>
  <span class="thumb">
    <ImageOff v-if="failed" :size="17" role="img" :aria-label="tr('无法预览，请检查图片大小和跨域权限，或改用上传。')" />
    <img v-else-if="preview" :src="preview" :alt="tr('渠道图片')" @error="failed = true" />
    <Image v-else :size="17" />
  </span>
  <span v-if="failed" class="preview-error">{{ tr('无法预览，请检查图片大小和跨域权限，或改用上传。') }}</span>
</template>

<style scoped>
.thumb { display: grid; place-items: center; flex: 0 0 40px; height: 40px; border: 1px solid var(--border); background: var(--surface-subtle); border-radius: var(--radius-sm); color: var(--text-muted); }
.thumb img { width: 38px; height: 38px; object-fit: contain; }
.preview-error { white-space: normal; font-size: var(--font-size-12); line-height: 1.4; text-align: left; color: var(--danger); }
</style>
