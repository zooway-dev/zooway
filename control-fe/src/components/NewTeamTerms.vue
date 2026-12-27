<script setup>
import { computed } from 'vue'
import { tr } from '../i18n/index.js'
import { internalDepartmentLimits } from '../utils/teamLabel.js'
import { CURRENCY_OPTIONS, ElAlert, ElCheckbox, ElDatePicker, ElDisclosure, ElInput, ElSegmented } from '../utils/ui.js'

const props = defineProps({
  newTeam: { type: Object, required: true },
  newTeamModeOptions: { type: Array, required: true },
  timeZone: { type: String, required: true },
  disabled: Boolean,
})
const emit = defineEmits(['modeChange'])
const expiryTitle = computed(() => {
  const form = props.newTeam
  const label = form.billingMode === 'INTERNAL' ? tr('部门有效期') : tr('团队有效期')
  const until = form.until ? form.until.replace('T', ' ') + ' · ' + props.timeZone : tr('请选择到期时间')
  return label + ' · ' + (form.neverExpires ? tr('永不过期') : until)
})

const newTeamQuotaMode = computed({
  get: () => (props.newTeam.unlimited ? 'unlimited' : 'capped'),
  set: value => { props.newTeam.unlimited = value === 'unlimited' },
})

const postpaidQuotaOptions = computed(() => [
  { value: 'unlimited', label: tr('不限额度') },
  { value: 'capped', label: tr('设置消费硬上限（防刷爆）') },
])
</script>

<template>
  <div class="field">
    <label for="new-team-mode">{{ tr('结算方式') }}</label>
    <ElSegmented :disabled="disabled" id="new-team-mode" v-model="newTeam.billingMode" :options="newTeamModeOptions" @change="emit('modeChange')" />
  </div>
  <ElAlert v-if="newTeam.billingMode === 'INTERNAL'" type="info" :closable="false" show-icon>
    {{ internalDepartmentLimits() }} {{ tr('创建后不能改为收费团队。') }}
  </ElAlert>
  <div v-else-if="newTeam.billingMode === 'PREPAID' || !newTeam.unlimited" class="field">
    <label for="new-team-currency">{{ newTeam.billingMode === 'PREPAID' ? tr('钱包币种') : tr('授信币种') }}</label>
    <ElSegmented :disabled="disabled" id="new-team-currency" v-model="newTeam.currency" :options="CURRENCY_OPTIONS"
      :aria-label="newTeam.billingMode === 'PREPAID' ? tr('钱包币种') : tr('授信币种')" />
  </div>
  <template v-if="newTeam.billingMode === 'POSTPAID'">
    <div class="field">
      <label for="new-team-quota-mode">{{ tr('额度控制') }}</label>
      <ElSegmented :disabled="disabled" id="new-team-quota-mode" v-model="newTeamQuotaMode" :options="postpaidQuotaOptions" :aria-label="tr('额度控制')" />
    </div>
    <div v-if="!newTeam.unlimited" class="field">
      <label for="new-team-credit">{{ tr('授信上限') }}</label>
      <ElInput :disabled="disabled" id="new-team-credit" v-model="newTeam.creditLimit" class="num" type="text" inputmode="decimal"
        :placeholder="tr('如 500')" maxlength="68" required />
      <span class="field-focus-tip">{{ tr('达到上限后自动拦截新调用，防止被刷爆') }}</span>
    </div>
    <ElAlert v-else type="warning" :closable="false" show-icon role="status">
      {{ tr('此团队可持续后付，系统不会按授信上限拦截调用。') }}
    </ElAlert>
  </template>
  <ElDisclosure :title="expiryTitle" :open="!newTeam.neverExpires">
    <div class="form-stack">
      <div class="field">
        <label>{{ newTeam.billingMode === 'INTERNAL' ? tr('部门有效期') : tr('团队有效期') }}</label>
        <ElCheckbox :disabled="disabled" v-model="newTeam.neverExpires" class="inline-check">{{ tr('永不过期') }}</ElCheckbox>
      </div>
      <div v-if="!newTeam.neverExpires" class="field">
        <label for="new-team-until">{{ tr('到期时间') }}</label>
        <ElDatePicker :disabled="disabled"
          id="new-team-until"
          v-model="newTeam.until"
          type="datetime"
          value-format="YYYY-MM-DDTHH:mm:ss"
          format="YYYY-MM-DD HH:mm:ss"
          value-on-clear=""
          :placeholder="tr('选择日期')"
          :aria-label="tr('到期时间（{0}）', timeZone)"
          :teleported="false"
          style="width: min(220px, 100%); --el-date-editor-width: min(220px, 100%)"
        />
        <span class="field-focus-tip">{{ tr('时区：{0}', timeZone) }}</span>
        <span class="hint">{{ tr('到期停止新调用，仍可登录查账。') }}</span>
      </div>
    </div>
  </ElDisclosure>
</template>
