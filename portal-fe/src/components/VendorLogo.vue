<script setup>
import { ElTooltip } from '../../../common-fe/src/utils/ui.js'
import { computed, ref, watch } from 'vue'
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
  vendorId: { type: String, default: '' },
  vendorName: { type: String, default: '' },
  logoUrl: { type: String, default: '' },
  model: { type: Object, default: null },
  size: { type: Number, default: 40 },
})

const externalFailed = ref(false)
watch(() => props.logoUrl, () => { externalFailed.value = false })

function alibabaLogo(model) {
  for (const field of [model?.modelCode, model?.modelId, model?.publicModel, model?.displayName]) {
    if (typeof field !== 'string' || !field) continue
    const name = field.trim().toLowerCase().split('/').at(-1)
    if (name.startsWith('wan') || name.startsWith('万相') || name.startsWith('通义万相')) return wanSvg
    if (name.startsWith('qwen') || name.startsWith('千问') || name.startsWith('通义千问')) return qwenSvg
  }
  return qwenSvg
}

function vendorIcon(value) {
  const id = (value || '').trim().toLowerCase()
  if (id === 'minimax' || id.includes('稀宇')) return minimaxSvg
  if (id === 'kling' || id.includes('可灵')) return klingSvg
  if (id === 'stepfun' || id.includes('阶跃星辰')) return stepfunSvg
  if (id === 'xiaomi' || id === 'mimo' || id.includes('小米')) return xiaomiSvg
  if (id === 'antdigital' || id.includes('蚂蚁数科') || id.includes('百灵')) return antdigitalSvg
  if (id === 'unisound' || id.includes('云知声')) return unisoundSvg
  if (id.startsWith('zhipu') || id.startsWith('zai') || id.startsWith('z.ai') || id.includes('智谱')) return zaiSvg
  if (id.includes('deepseek')) return deepseekSvg
  if (id === 'alibaba' || id === '阿里巴巴') return alibabaLogo(props.model)
  if (id.includes('qwen') || id.includes('bailian')) return qwenSvg
  if (id === 'wan' || id.startsWith('wan-')) return wanSvg
  if (id.includes('doubao') || id === 'ark' || id.startsWith('ark-') || id.includes('volc')) return doubaoSvg
  if (id.includes('moonshot') || id.includes('kimi')) return kimiSvg
  if (id.includes('anthropic') || id.includes('claude')) return anthropicSvg
  if (id.includes('openai')) return openaiSvg
  if (id.includes('google') || id.includes('gemini')) return geminiSvg
}

const logoSrc = computed(() => {
  if (externalFailed.value) return openaiSvg
  return props.logoUrl?.trim() || vendorIcon(props.vendorId) || vendorIcon(props.vendorName) || openaiSvg
})

const radius = computed(() => Math.max(5, Math.round(props.size * 0.24)))
const pad = computed(() => Math.max(2, Math.round(props.size * 0.14)))
</script>

<template>
  <ElTooltip :content="vendorName || vendorId">
    <span
      class="vendor-logo"
      :style="{
        width: size + 'px',
        height: size + 'px',
        borderRadius: radius + 'px',
        padding: pad + 'px',
      }"
    aria-hidden="true"
    >
      <img :src="logoSrc" :alt="vendorName || vendorId" class="vendor-img" @error="externalFailed = true" />
    </span>
  </ElTooltip>
</template>

<style scoped>
.vendor-logo {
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
.vendor-img {
  width: 100%;
  height: 100%;
  object-fit: contain;
  display: block;
}
</style>
