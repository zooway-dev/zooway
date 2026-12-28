<script setup>
import { ElInput, ElOption, ElSelect } from '../../../common-fe/src/utils/ui.js'
import { useId } from 'vue'
import { tr } from '../i18n/index.js'

defineProps({ internal: Boolean, editing: Boolean })
const period = defineModel('period')
const currency = defineModel('currency')
const budget = defineModel('budget')
const rpm = defineModel('rpm')
const tpm = defineModel('tpm')
const ips = defineModel('ips')
const id = useId()
</script>

<template>
  <div class="key-limit-fields">
    <div v-if="!internal" class="field">
      <label :for="id + '-budget'">{{ tr('预算上限') }}</label>
      <div class="budget-inputs">
        <ElSelect v-model="period" :aria-label="tr('预算周期')">
          <ElOption value="daily" :label="tr('每日')" />
          <ElOption value="monthly" :label="tr('每月')" />
        </ElSelect>
        <ElSelect v-model="currency" :aria-label="tr('预算币种')">
          <ElOption value="CNY" label="CNY" />
          <ElOption value="USD" label="USD" />
        </ElSelect>
        <ElInput :id="id + '-budget'" v-model="budget" class="num" type="text" inputmode="decimal"
          :aria-describedby="id + '-budget-help'" :placeholder="tr('如：500 或 1200.50')" />
      </div>
      <small :id="id + '-budget-help'" class="hint">{{ editing ? tr('留空清除为无限制') : tr('留空表示无限制') }}</small>
    </div>
    <div class="u-stack u-gap-2">
      <div class="grid-2">
        <div class="field">
          <label :for="id + '-rpm'">{{ tr('每分钟请求数') }}</label>
          <ElInput :id="id + '-rpm'" v-model="rpm" class="num" type="text" inputmode="numeric"
            :aria-describedby="id + '-rate-help'" :placeholder="tr('如：{0}', ['120'])" />
        </div>
        <div class="field">
          <label :for="id + '-tpm'">{{ tr('每分钟 Token 数') }}</label>
          <ElInput :id="id + '-tpm'" v-model="tpm" class="num" type="text" inputmode="numeric"
            :aria-describedby="id + '-rate-help'" :placeholder="tr('如：{0}', ['240000'])" />
        </div>
      </div>
      <small :id="id + '-rate-help'" class="hint">{{ editing ? tr('留空将清除对应的 RPM 或 TPM 限制。') : tr('RPM 和 TPM 留空表示不限速。') }}</small>
    </div>
    <div class="field">
      <label :for="id + '-ip'">{{ tr('来源 IP') }}</label>
      <ElInput type="textarea" :id="id + '-ip'" v-model="ips" class="mono" :rows="3" :aria-describedby="id + '-ip-help'"
        :placeholder="tr('如：{0}', ['10.20.0.0/16\n203.0.113.18'])" />
      <small :id="id + '-ip-help'" class="hint">{{ tr('填写 IP 或 CIDR，每行一条或用逗号分隔，最多 256 条。留空允许所有来源。') }}</small>
    </div>
  </div>
</template>

<style scoped>
.key-limit-fields { display: grid; gap: var(--space-5); }
.grid-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: var(--space-5); }
.budget-inputs { display: grid; grid-template-columns: 104px 88px minmax(0, 1fr); gap: var(--space-2); }
@media (width < 840px) {
  .grid-2 { grid-template-columns: minmax(0, 1fr); }
  .budget-inputs .el-input { grid-column: 1 / -1; }
  .budget-inputs { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
