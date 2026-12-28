<script setup>
import { computed } from 'vue'
import { formatInt, session } from '../api/client.js'
import { tr } from '../i18n/index.js'
import { compareDecimalStrings, formatExactDecimal } from '../utils/format.js'
import { exactExpiry, keyLifetime } from '../utils/keyExpiry.js'

const props = defineProps({
  record: { type: Object, required: true },
  internalUse: Boolean,
  now: Number,
})
const scope = computed(() => {
  const names = props.record.allowedModels
  if (!names?.length) return tr('全部授权模型')
  return names.length === 1 ? names[0] : tr('限定 {0} 个模型', [names.length])
})
const budget = computed(() => {
  const { budgetLimit, budgetCurrency, budgetPeriod } = props.record
  if (!(compareDecimalStrings(budgetLimit, '0') > 0)) return tr('预算不限')
  return [budgetPeriod === 'daily' ? tr('日限') : tr('月限'), budgetCurrency, formatExactDecimal(budgetLimit)].join(' ')
})
</script>

<template>
  <div class="key-summary">
    <strong>{{ scope }}</strong>
    <span v-if="!internalUse">{{ budget }}</span>
    <span>{{ tr('RPM：{0}', [record.rpmLimit > 0 ? formatInt(record.rpmLimit) : tr('无限制')]) }}</span>
    <span>{{ tr('TPM：{0}', [record.tpmLimit > 0 ? formatInt(record.tpmLimit) : tr('无限制')]) }}</span>
    <span v-if="record.allowedIps?.length">{{ tr('IP 白名单 {0}', [record.allowedIps.length]) }}</span>
    <span>{{ keyLifetime(record.expiresAt, now) }}</span>
    <span v-if="record.expiresAt">{{ exactExpiry(record.expiresAt, session.timeZone) }}</span>
  </div>
</template>

<style scoped>
.key-summary { display: flex; flex-wrap: wrap; gap: var(--space-2) var(--space-5); font-size: var(--font-size-12); color: var(--text-secondary); overflow-wrap: anywhere; }
.key-summary strong { color: var(--accent-soft-text); }
</style>
