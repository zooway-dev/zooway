<script setup>
import { ElButton, ElDatePicker, ElOption, ElSelect } from '../../../common-fe/src/utils/ui.js'
import { useId } from 'vue'
import { tr } from '../i18n/index.js'
import { exactExpiry, keyLifetime } from '../utils/keyExpiry.js'

defineProps({
  timeZone: { type: String, required: true },
  editing: Boolean,
  current: String,
  now: Number,
  invalid: Boolean,
})
const preset = defineModel('preset', { type: String, required: true })
const local = defineModel('local', { type: String, required: true })
const id = useId()
</script>

<template>
  <div class="field expiry-field">
    <label :for="id">{{ tr('有效期') }}</label>
    <div class="expiry-options">
      <ElSelect :id="id" v-model="preset" :aria-describedby="editing ? id + '-current' : undefined">
        <ElOption v-if="editing" value="keep" :label="tr('保持原有效期')" />
        <ElOption value="never" :label="editing ? tr('设为永不过期') : tr('永不过期')" />
        <ElOption value="1h" :label="tr('1 小时后自动失效')" />
        <ElOption value="1d" :label="tr('1 天后自动失效')" />
        <ElOption value="7d" :label="editing ? tr('重置为 7 天后过期') : tr('7 天后自动失效')" />
        <ElOption value="30d" :label="editing ? tr('重置为 30 天后过期') : tr('30 天后自动失效')" />
        <ElOption value="90d" :label="editing ? tr('重置为 90 天后过期') : tr('90 天后自动失效')" />
        <ElOption value="custom" :label="tr('指定到期时间')" />
      </ElSelect>
      <ElButton v-for="item in [{ id: '1h', text: tr('1 小时') }, { id: '1d', text: tr('1 天') }]" :key="item.id"
        class="btn" :class="{ 'btn-soft': preset === item.id }" :aria-pressed="preset === item.id"
        @click="preset = item.id">{{ item.text }}</ElButton>
    </div>
    <small v-if="editing" :id="id + '-current'" class="hint">{{ tr('当前有效期 {0}', [keyLifetime(current, now)]) }}</small>
    <div v-if="preset === 'custom'" class="field u-mt-4">
      <label :for="id + '-date'">{{ tr('到期时间') }} · {{ timeZone }}</label>
      <ElDatePicker type="datetime" value-format="YYYY-MM-DDTHH:mm:ss" format="YYYY-MM-DD HH:mm:ss" :value-on-clear="''"
        :id="id + '-date'" v-model="local" :aria-invalid="invalid"
        :aria-describedby="invalid ? id + '-error' : undefined" />
      <small v-if="invalid" :id="id + '-error'" class="expiry-error" role="alert">{{ tr('请填写该时区内有效且晚于当前时间的日期和时间。') }}</small>
    </div>
    <small v-else-if="preset === 'keep' && current" class="hint">{{ exactExpiry(current, timeZone) }}</small>
    <small v-else-if="editing && preset === 'never' && current" class="hint">{{ tr('保存后将清除原到期时间。') }}</small>
    <small v-else-if="preset !== 'never' && preset !== 'keep'" class="hint">{{ tr('从提交时起算，1 天按 24 小时计算。') }}</small>
  </div>
</template>

<style scoped>
.expiry-options { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-2); }
.expiry-options .el-select { flex: 1 1 164px; min-width: 0; }
.expiry-field .el-input { min-width: 0; }
.expiry-error { color: var(--danger); }
@media (width < 600px) {
  .expiry-options .btn { flex: 1; }
  .expiry-options .el-select { flex-basis: 100%; }
  .expiry-options :deep(.el-select__wrapper), .expiry-field :deep(.el-input__wrapper) { min-height: var(--touch-control-height); }
}
</style>
