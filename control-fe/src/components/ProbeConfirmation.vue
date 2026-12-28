<script setup>
import { tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed } from 'vue'
import { ShieldCheck } from 'lucide-vue-next'
import { probePrice } from '../utils/probe.js'
import { compareDecimalStrings, formatExactDecimal } from '../utils/format.js'
import { bailianRegions } from '../utils/bailian.js'
import { teamLabel } from '../utils/teamLabel.js'
import { ElButton, ElAlert, ElOption, ElSelect, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ plan: { type: Object, required: true }, demo: Boolean })
const emit = defineEmits(['confirm', 'cancel', 'change-model'])
const quote = computed(() => props.plan.estimate)
// Allow a line break before the separator, never between it and its label.
const separator = ' ·\u00a0'
const region = computed(() => bailianRegions.find(r => r.code === quote.value.region)?.name || quote.value.region || tr('未声明地域'))
const saleLabel = computed(() => ({
  FIXED_LIST: tr('固定价目卡'), ENDPOINT_LIST: tr('接入点报价'), CONTRACT_NET: tr('合同净价'),
})[quote.value.saleMode])
</script>

<template>
  <section class="sub-box confirmation" :aria-label="tr('检测费用确认')">
    <div class="top">
      <strong>{{ quote.media ? tr('单次媒体检测') : tr('协议兼容性体检') }}</strong>
      <ElTag type="warning" effect="light" size="small">{{ demo ? demoHints.probeBadge : tr('确认后可能产生费用') }}</ElTag>
    </div>
    <dl>
      <dt>{{ tr('接入点') }}</dt><dd>{{ quote.endpointId }}{{ separator }}{{ quote.providerId }}{{ separator }}{{ region }}</dd>
      <dt>{{ tr('协议') }}</dt><dd>{{ quote.protocol }}</dd>
      <dt>{{ tr('公开模型') }}</dt><dd>
        <ElSelect
          v-if="plan.publicModels?.length > 1"
          class="probe-model-select"
          :aria-label="tr('计费公开模型')"
          :model-value="quote.publicModel"
          popper-class="zw-select-popper"
          :teleported="false"
          @change="emit('change-model', $event)"
        >
          <ElOption v-for="model in plan.publicModels" :key="model" :value="model" :label="model" />
        </ElSelect>
        <template v-else>{{ quote.publicModel }}</template>
        <span class="muted">{{ separator }}{{ tr('上游型号 {0}', quote.providerModel) }}</span>
      </dd>
      <dt>{{ tr('测试规格') }}</dt><dd>{{ quote.spec?.replaceAll(' · ', separator) }}</dd>
      <dt>{{ tr('调用次数') }}</dt><dd>
        {{ quote.media ? tr('{0} 次', quote.calls) : tr('最多 {0} 次', quote.calls) }}{{ separator }}{{ quote.media ? tr('不重试、不换站') : tr('部分项目可能被网关拦截') }}
      </dd>
      <dt>{{ tr('预计采购费') }}</dt><dd><strong>{{ probePrice(quote) }}</strong>
        <span v-if="quote.priceSource === 'DEFAULT_ZERO'" class="muted">{{ separator }}{{ tr('缺采购价卡') }}</span>
        <span v-else-if="quote.cardId" class="muted">{{ separator }}{{ quote.cardId }}</span>
      </dd>
      <dt>{{ tr('付款团队') }}</dt><dd>
        <ElTooltip :content="quote.teamId || ''" :disabled="!quote.teamId">
          <span :tabindex="quote.teamId ? 0 : undefined">
            {{ quote.teamName ? teamLabel({ name: quote.teamName, diagnostic: true }) : '—' }}
            <ElTag v-if="quote.teamName" type="info" effect="light" size="small">{{ tr('内置') }}</ElTag>
          </span>
        </ElTooltip>
      </dd>
      <dt>{{ tr('诊断团队报价') }}</dt><dd>
        <strong>{{ probePrice({ currency: quote.saleCurrency, amount: quote.saleAmount }) }}</strong>
        <span v-if="saleLabel" class="muted">{{ separator }}{{ saleLabel }}</span>
      </dd>
    </dl>
    <ElAlert v-if="quote.blocked" type="warning" :closable="false" show-icon role="alert">{{ tr('{0} 本次不会调用上游。', quote.blocked) }}</ElAlert>
    <ElAlert v-else-if="quote.insufficientFunds" type="warning" :closable="false" show-icon role="alert">{{ tr('可用额度不足，请先核对诊断团队的余额或授信。') }}</ElAlert>
    <p v-else class="hint">
      <template v-if="!demo && !quote.media && quote.inputTokens != null">{{ tr('按请求字节数加余量估算输入 {0}、输出 {1} Token。', quote.inputTokens, quote.outputTokens) }}</template>
      {{ demo ? demoHints.probeReceipt : tr('本次体检由诊断团队结算，实际费用以供应商回执和账单为准。') }}
    </p>
    <p v-if="!quote.blocked && compareDecimalStrings(quote.visionHold, '0') > 0" class="hint">
      {{ tr('图像检查需临时预留 {0}，请另留前几项的费用。', formatExactDecimal(quote.visionHold, quote.saleCurrency)) }}
    </p>
    <div class="actions">
      <ElButton class="btn btn-sm" @click="emit('cancel')">{{ tr('取消') }}</ElButton>
      <ElButton class="btn btn-sm btn-primary" :disabled="Boolean(quote.blocked) || quote.insufficientFunds || !quote.calls" @click="emit('confirm')">
        <ShieldCheck :size="14" />{{ demo ? demoHints.probeConfirm : tr('确认发起') }}
      </ElButton>
    </div>
  </section>
</template>

<style scoped>
.confirmation { margin: var(--space-4) 0; }
.top, .actions { display: flex; flex-wrap: wrap; gap: var(--space-3); align-items: center; }
.actions { justify-content: flex-end; margin-top: var(--space-4); }
dl { display: grid; grid-template-columns: fit-content(38%) minmax(0, 1fr); gap: var(--space-3) var(--space-5); font-size: var(--font-size-13); }
dt, .muted { color: var(--text-muted); }
dd { margin: 0; min-width: 0; overflow-wrap: anywhere; }
.el-select.probe-model-select { width: min(260px, 100%); max-width: 100%; vertical-align: middle; }
</style>
