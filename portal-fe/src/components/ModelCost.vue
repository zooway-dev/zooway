<script setup>
import { ElButton } from '../../../common-fe/src/utils/ui.js'
import { computed } from 'vue'
import { tr } from '../i18n/index.js'
import { modelQuote } from '../utils/modelQuote.js'
import { paymentCheck, rechargeIntent } from '../utils/rechargeIntent.js'
import { compareDecimalStrings } from '../utils/format.js'

const props = defineProps({
  team: { type: Object, required: true }, model: Object, wallet: Object, intent: Object,
  disabled: Boolean, declined: Boolean, detailed: Boolean,
})
const emit = defineEmits(['recharge'])
const target = computed(() => rechargeIntent(props.intent))
const tables = computed(() => modelQuote(props.model, props.team)?.tables || [])
const funding = computed(() => {
  if (!target.value || props.team.billingMode !== 'PREPAID' || props.team.internalUse || !props.wallet) return null
  return paymentCheck(props.team, props.model, props.wallet, target.value)
})
</script>

<template>
  <div v-if="model && !team.internalUse" class="model-cost">
    <div v-for="table in tables" :key="table.currency" class="price-line num">
      <span>{{ table.currency }} · {{ table.unit }}</span>
      <template v-if="detailed">
        <span v-for="item in [...table.text, ...table.native]" :key="item.key">{{ item.label }} {{ item.payable }}</span>
      </template>
      <template v-else>
        <span v-for="item in table.items" :key="item.label">{{ item.label }} {{ item.val }}</span>
      </template>
    </div>
    <span v-if="funding?.error" class="notice" role="status">{{ funding.error }}</span>
    <span v-else-if="!tables.length" class="notice" role="status">{{ tr('暂未查到团队报价，请联系管理员。') }}</span>
    <ElButton v-else-if="funding?.paid && (declined || compareDecimalStrings(wallet.available, '0') <= 0)"
      class="btn btn-sm" :disabled="disabled" @click="emit('recharge', { intent: target, currency: wallet.currency })">
      {{ target.action === 'personal' ? tr('充值后接入软件') : tr('充值后继续体验') }}
    </ElButton>
  </div>
</template>

<style scoped>
.model-cost, .price-line { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2) var(--space-4); }
.model-cost { font-size: var(--font-size-13); line-height: 1.6; color: var(--text-secondary); overflow-wrap: anywhere; }
</style>
