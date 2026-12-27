<script setup>
import { computed } from 'vue'
import { Plus, Route, Server } from 'lucide-vue-next'
import deepseekSvg from '../assets/vendors/deepseek.svg'
import qwenSvg from '../assets/vendors/qwen.svg'
import kimiSvg from '../assets/vendors/kimi.svg'
import doubaoSvg from '../assets/vendors/doubao.svg'
import wanSvg from '../assets/vendors/wan.svg'
import zaiSvg from '../assets/vendors/zai.svg'
import minimaxSvg from '../assets/vendors/minimax.svg'
import klingSvg from '../assets/vendors/kling.svg'
import stepfunSvg from '../assets/vendors/stepfun.svg'
import xiaomiSvg from '../assets/vendors/xiaomi.svg'
import antdigitalSvg from '../assets/vendors/antdigital.svg'
import unisoundSvg from '../assets/vendors/unisound.svg'
import anthropicSvg from '../assets/vendors/anthropic.svg'
import openaiSvg from '../assets/vendors/openai.svg'
import geminiSvg from '../assets/vendors/gemini.svg'

const props = defineProps({
  provider: { type: Object, default: null },
  providerId: { type: String, default: '' },
  providerName: { type: String, default: '' },
  custom: Boolean,
  size: { type: Number, default: 26 },
})

function matchSvg(value) {
  const id = (value || '').trim().toLowerCase()
  if (!id) return ''
  if (id.includes('deepseek')) return deepseekSvg
  if (id.includes('kimi') || id.includes('moonshot')) return kimiSvg
  if (id.includes('bailian') || id.includes('qwen') || id.includes('dashscope') || id.includes('alibaba') || id.includes('aliyun')) return qwenSvg
  if (id.includes('volc') || id.includes('ark') || id.includes('doubao') || id.includes('bytedance')) return doubaoSvg
  if (id.includes('google') || id.includes('gemini') || id.includes('vertex')) return geminiSvg
  if (id.includes('anthropic') || id.includes('claude')) return anthropicSvg
  if (id.includes('openai')) return openaiSvg
  if (id.includes('minimax')) return minimaxSvg
  if (id.includes('zhipu') || id.startsWith('zai') || id.includes('bigmodel')) return zaiSvg
  if (id.includes('kling')) return klingSvg
  if (id.includes('stepfun')) return stepfunSvg
  if (id.includes('xiaomi') || id.includes('mimo')) return xiaomiSvg
  if (id.includes('antdigital')) return antdigitalSvg
  if (id.includes('unisound')) return unisoundSvg
  if (id === 'wan' || id.startsWith('wan-')) return wanSvg
  return ''
}

const rawId = computed(() => (props.provider?.id || props.providerId || '').trim().toLowerCase())
const rawName = computed(() => (props.provider?.name || props.providerName || '').trim())
const rawUrl = computed(() => (props.provider?.baseUrl || '').trim().toLowerCase())
const svgSrc = computed(() => (props.custom ? '' : matchSvg(rawId.value) || matchSvg(rawName.value) || matchSvg(rawUrl.value)))
const kind = computed(() => {
  if (props.custom) return 'custom'
  if (svgSrc.value) return 'svg'
  if (rawId.value.includes('openrouter') || rawName.value.toLowerCase().includes('openrouter')) return 'openrouter'
  return 'generic'
})

const radius = computed(() => Math.max(6, Math.round(props.size * 0.26)))
const pad = computed(() => Math.max(3, Math.round(props.size * 0.14)))
const iconSize = computed(() => Math.max(13, Math.round(props.size * 0.56)))
</script>

<template>
  <span
    class="provider-logo"
    :class="'provider-logo--' + kind"
    :style="{
      width: size + 'px',
      height: size + 'px',
      borderRadius: radius + 'px',
      padding: kind === 'svg' ? pad + 'px' : '0px',
    }"
    aria-hidden="true"
  >
    <img v-if="kind === 'svg'" :src="svgSrc" alt="" class="provider-logo-img" />
    <Plus v-else-if="kind === 'custom'" :size="iconSize" :stroke-width="2.1" />
    <Route v-else-if="kind === 'openrouter'" :size="iconSize" :stroke-width="2" />
    <Server v-else :size="iconSize" :stroke-width="1.9" />
  </span>
</template>

<style scoped>
.provider-logo {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  background: #ffffff;
  border: 1px solid rgba(0, 0, 0, 0.085);
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.04);
  overflow: hidden;
  user-select: none;
}
.provider-logo-img {
  width: 100%;
  height: 100%;
  object-fit: contain;
  display: block;
}
.provider-logo--openrouter {
  background: rgba(99, 102, 241, 0.1);
  border-color: rgba(99, 102, 241, 0.22);
  color: #4f46e5;
}
.provider-logo--generic {
  background: var(--surface-subtle);
  border-color: var(--border);
  color: var(--text-secondary);
}
.provider-logo--custom {
  background: var(--surface);
  border-style: dashed;
  border-color: var(--border-strong);
  color: var(--text-secondary);
}
</style>
