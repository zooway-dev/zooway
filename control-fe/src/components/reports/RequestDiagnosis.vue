<script setup>
import { computed, ref, watch } from 'vue'
import { adminSession, controlApi, hasPerm } from '../../api/client.js'
import { tr } from '../../i18n/index.js'
import { formatBillingStatus, formatChargeMoney, formatExactDecimal, isUnknownSentinel } from '../../utils/format.js'
import { purchasePlaceholder } from '../../utils/guideReceipt.js'
import { diagnoseRequest } from './requestDiagnosis.js'
import { ElButton, ElDisclosure, ElTag, ElTooltip } from '../../utils/ui.js'

const props = defineProps({
  summary: { type: Object, required: true },
  exact: Boolean,
  truncated: Boolean,
})
const emit = defineEmits(['navigate'])
const opened = ref(props.exact || props.summary.httpStatus >= 400)
const ledger = ref(null)
const reading = ref(false)
const unavailable = ref(false)
const facts = computed(() => diagnoseRequest(props.summary, ledger.value, props.truncated))
const bill = computed(() => facts.value.bill)

// A list query selects its first row automatically. Read the ledger only for an opened diagnosis.
watch([() => props.summary.requestId, () => adminSession.mode, () => hasPerm('audit'), opened],
  async ([id, , permitted, expanded], _, cleanup) => {
    ledger.value = null
    unavailable.value = false
    reading.value = false
    if (!id || !expanded || !permitted) return
    let active = true
    cleanup(() => { active = false })
    reading.value = true
    try {
      const result = await controlApi.getBillingRequest(id)
      if (active && result?.requestId === id) ledger.value = result
    } catch (error) {
      if (active) unavailable.value = error.status !== 404
    } finally {
      if (active) reading.value = false
    }
  }, { immediate: true })

function cause(kind) {
  switch (kind) {
    case 'access': return tr('身份与授权')
    case 'budget': return tr('预算与资金准入')
    case 'rate': return tr('请求或用量限速')
    case 'concurrency': return tr('并发准入')
    case 'channel': return tr('渠道可用性')
    case 'protocol': return tr('协议与参数校验')
    case 'provider': return tr('上游错误')
    case 'ok': return tr('请求已响应')
    default: return tr('待查')
  }
}

function amountKnown(value, currency) {
  return !!currency && value != null && value !== '' && !isUnknownSentinel(value)
}
</script>

<template>
  <ElDisclosure v-model:open="opened" class="request-diagnosis">
    <template #title>
      <span class="diagnosis-title">
        <strong>{{ tr('请求排障') }}</strong> · {{ cause(facts.problem) }}
        <span v-if="facts.status >= 100"> · {{ `HTTP ${facts.status}` }}</span>
        <span v-if="facts.partial"> · {{ tr('记录不完整') }}</span>
      </span>
    </template>
    <div v-if="opened" class="diagnosis-body">
      <div v-if="facts.partial || facts.conflict || bill?.evidenceExpired" class="notice">
        {{ tr('事件不完整、凭证已过期或存在冲突。仅展示已有证据，缺失环节待查。') }}
      </div>
      <div v-else-if="!summary.events.length" class="notice">{{ tr('未查到链路事件。请核对请求 ID 或稍后等待上报。') }}</div>
      <div v-if="!facts.problem && facts.status === 429">{{ tr('仅凭 429 无法区分限速、并发或上游拒绝。请检查各次尝试。') }}</div>
      <div v-if="!facts.problem && facts.status === 402">{{ tr('仅凭 402 无法区分钱包余额、授信或 Key 预算。请核对团队与 Key。') }}</div>
      <div class="evidence-line">
        <strong>{{ tr('交付') }} · {{ facts.delivered === 'delivered' ? tr('已交付') : facts.delivered === 'undelivered' ? tr('未交付') : tr('待查') }}</strong>
        <span v-if="facts.notSent">{{ tr('未外发') }}</span>
        <span v-if="reading">{{ tr('正在核对账单…') }}</span>
        <span v-else-if="!bill?.saleStatus">{{ unavailable ? tr('账单读取失败，费用待查') : tr('未查到账单，费用待查') }}</span>
        <template v-else>
          <span>{{ tr('对客') }} · {{ formatBillingStatus(bill.saleStatus) }}</span>
          <span v-if="amountKnown(bill.saleAmount, bill.saleCurrency)" class="num" :title="formatExactDecimal(bill.saleAmount, bill.saleCurrency)">
            {{ formatChargeMoney(bill.saleAmount, bill.saleCurrency) }}
          </span>
          <span v-if="bill.adjustments?.length">{{ tr('调整记录 {0} 条', bill.adjustments.length) }}</span>
        </template>
        <ElButton v-if="hasPerm('accounts') && ['access','budget','rate'].includes(facts.problem)" class="btn btn-sm" @click="emit('navigate', 'accounts')">{{ tr('核对团队与 Key') }}</ElButton>
        <ElButton v-if="hasPerm('catalog') && facts.problem === 'concurrency'" class="btn btn-sm" @click="emit('navigate', 'concurrency')">{{ tr('并发调度') }}</ElButton>
      </div>
      <div v-if="facts.attempts.length" class="hint">{{ tr('选路和开始外发都不能证明上游已收到请求。以下记录按尝试 ID 匹配。') }}</div>
      <div v-for="a in facts.attempts" :key="a.attemptId" class="attempt">
        <div class="evidence-line attempt-head">
          <strong class="mono">{{ a.attemptId }}</strong>
          <span v-if="a.endpointId" class="mono attempt-ep">{{ a.endpointId }}</span>
          <ElTag v-if="a.problem" type="warning" effect="light" size="small">{{ cause(a.problem) }}</ElTag>
          <span v-if="a.evidence" class="mono attempt-ep">{{ a.evidence }}</span>
          <ElTag v-if="bill?.deliveredAttemptId === a.attemptId && facts.delivered === 'delivered'" type="success" effect="light" size="small">{{ tr('已交付') }}</ElTag>
        </div>
        <div class="evidence-line attempt-facts">
          <span class="ev-item"><span class="ev-k">{{ tr('选路') }}</span> {{ a.routed ? tr('已选路') : tr('待查') }}</span>
          <span class="ev-item"><span class="ev-k">{{ tr('外发') }}</span> {{ a.started ? tr('已开始') : !facts.partial && !facts.conflict && (a.rejected || facts.notSent) ? tr('未外发') : tr('待查') }}</span>
          <span class="ev-item"><span class="ev-k">{{ tr('上游响应') }}</span> {{ a.status ? `HTTP ${a.status}` : a.replied ? tr('已收到') : tr('待查') }}</span>
          <span class="ev-item"><span class="ev-k">{{ tr('用量') }}</span> {{ a.usage ? tr('已确认') : tr('待查') }}</span>
          <span class="ev-item"><span class="ev-k">{{ tr('采购') }}</span> {{ purchasePlaceholder(a.entry) || (a.entry?.purchaseStatus ? formatBillingStatus(a.entry.purchaseStatus) : tr('待查')) }}</span>
          <ElTooltip
            v-if="!purchasePlaceholder(a.entry) && amountKnown(a.entry?.purchaseAmount, a.entry?.purchaseCurrency)"
            :content="formatExactDecimal(a.entry.purchaseAmount, a.entry.purchaseCurrency)"
            :disabled="!formatExactDecimal(a.entry.purchaseAmount, a.entry.purchaseCurrency)"
          >
            <span class="num ev-amount">{{ formatChargeMoney(a.entry.purchaseAmount, a.entry.purchaseCurrency) }}</span>
          </ElTooltip>
        </div>
      </div>
    </div>
  </ElDisclosure>
</template>

<style scoped>
.request-diagnosis { flex: none; font-size: var(--font-size-12); line-height: 1.55; overflow-wrap: anywhere; }
.diagnosis-body { display: grid; gap: var(--space-3); }
.evidence-line { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2) var(--space-5); line-height: 1.55; }
.attempt { padding: var(--space-3) var(--space-4); border-radius: var(--radius-sm); background: var(--surface-subtle); border: 1px solid var(--border-subtle); display: grid; gap: var(--space-3); }
.attempt-ep { color: var(--text-secondary); }
.attempt-facts { gap: var(--space-2) var(--space-5); font-size: var(--font-size-12); color: var(--text); }
.ev-item { display: inline-flex; align-items: baseline; gap: var(--space-2); }
.ev-k { color: var(--text-muted); }
.ev-amount { font-weight: var(--weight-semibold); color: var(--text); }
.notice { color: var(--warn); }
</style>
