<script setup>
import { Trash2 } from 'lucide-vue-next'
import { tr } from '../i18n/index.js'
import { ElButton, ElPopconfirm } from '../utils/ui.js'

defineProps({
  message: { type: String, required: true },
  label: String,
  confirmText: String,
  disabled: Boolean,
})
const emit = defineEmits(['review', 'confirm'])
</script>

<template>
  <ElPopconfirm :key="message" :title="message" :confirm-button-text="confirmText || tr('确认删除')"
    :cancel-button-text="tr('取消')" :disabled="disabled" @before-show="emit('review')" @confirm="!disabled && emit('confirm')">
    <template #reference>
      <ElButton size="small" type="danger" plain :disabled="disabled" :aria-label="label || tr('删除')">
        <Trash2 :size="13" :stroke-width="1.8" /><span>{{ tr('删除') }}</span>
      </ElButton>
    </template>
  </ElPopconfirm>
</template>
