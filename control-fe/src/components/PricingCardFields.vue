<script setup>
import { ref, watchEffect } from 'vue'
import { tr } from '../i18n/index.js'
import { CURRENCY_OPTIONS, ElDisclosure, ElInput, ElSegmented } from '../utils/ui.js'

const props = defineProps({
  cardForm: { type: Object, required: true },
  requireText: Boolean,
  fixedCurrency: String,
  defaultId: String,
  error: String,
})

const expanded = ref(false)
watchEffect(() => {
  if (!props.requireText) return
  const { id, multiplier, cacheWrite, cacheWrite1h } = props.cardForm
  if (props.error || !id || id !== props.defaultId || multiplier !== '1' || cacheWrite || cacheWrite1h) expanded.value = true
})
</script>

<template>
  <div class="text-rates">
    <div :class="fixedCurrency ? 'form-grid-3' : 'form-grid'">
      <slot v-if="!requireText" />
      <div class="form-wide">
        <strong>{{ tr('文本单价（每百万 Token）') }}</strong>
        <div class="sub">{{ requireText ? tr('请填写两种输入和输出单价。免费请填 0，缓存写入可选。') : tr('留空表示不适用，-1 表示未配置，0 表示免费。') }}</div>
      </div>
      <div v-if="!fixedCurrency" class="field"><label>{{ tr('币种') }}</label>
        <ElSegmented v-model="cardForm.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('币种')" />
      </div>
      <div class="field"><label>{{ tr('未命中输入') }}</label>
        <ElInput v-model="cardForm.cacheMiss" class="num" :aria-label="tr('未命中输入')" type="text" inputmode="decimal" :required="requireText" :placeholder="tr('如 2.000000')" />
      </div>
      <div class="field"><label>{{ tr('缓存命中输入') }}</label>
        <ElInput v-model="cardForm.cacheHit" class="num" :aria-label="tr('缓存命中输入')" type="text" inputmode="decimal" :required="requireText" :placeholder="tr('如 0.500000')" />
      </div>
      <div class="field"><label>{{ tr('输出生成') }}</label>
        <ElInput v-model="cardForm.output" class="num" :aria-label="tr('输出生成')" type="text" inputmode="decimal" :required="requireText" :placeholder="tr('如 8.000000')" />
      </div>
      <template v-if="!requireText">
        <div class="field"><label>{{ tr('价目倍率') }}</label>
          <ElInput v-model="cardForm.multiplier" class="num" :aria-label="tr('价目倍率')" type="text" inputmode="decimal" required :placeholder="tr('如：{0}', '1')" />
        </div>
        <div class="field"><label>{{ tr('5 分钟缓存写入') }}</label>
          <ElInput v-model="cardForm.cacheWrite" class="num" :aria-label="tr('5 分钟缓存写入')" type="text" inputmode="decimal" :placeholder="tr('可选')" />
        </div>
        <div class="field"><label>{{ tr('1 小时缓存写入') }}</label>
          <ElInput v-model="cardForm.cacheWrite1h" class="num" :aria-label="tr('1 小时缓存写入')" type="text" inputmode="decimal" :placeholder="tr('可选')" />
        </div>
      </template>
    </div>
  </div>
  <ElDisclosure v-if="requireText" class="rate-options" v-model:open="expanded"
    :title="tr('更多选项（方案编号 / 倍率 / 缓存写入）')" @invalid.capture="expanded = true">
    <div class="form-grid">
      <slot />
      <div class="field"><label>{{ tr('价目倍率') }}</label>
        <ElInput v-model="cardForm.multiplier" class="num" :aria-label="tr('价目倍率')" type="text" inputmode="decimal" required :placeholder="tr('如：{0}', '1')" />
      </div>
      <div class="field"><label>{{ tr('5 分钟缓存写入') }}</label>
        <ElInput v-model="cardForm.cacheWrite" class="num" :aria-label="tr('5 分钟缓存写入')" type="text" inputmode="decimal" :placeholder="tr('可选')" />
      </div>
      <div class="field"><label>{{ tr('1 小时缓存写入') }}</label>
        <ElInput v-model="cardForm.cacheWrite1h" class="num" :aria-label="tr('1 小时缓存写入')" type="text" inputmode="decimal" :placeholder="tr('可选')" />
      </div>
    </div>
  </ElDisclosure>
</template>

<style scoped>
.text-rates {
  padding: var(--space-5);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  font-size: var(--font-size-12);
}
.text-rates .sub { margin: var(--space-2) 0 0; }
</style>
