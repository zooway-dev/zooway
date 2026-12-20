<script setup>
import { tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed } from 'vue'
import { ShieldCheck } from 'lucide-vue-next'
import { probePrice } from '../utils/probe.js'
import { bailianRegions } from '../utils/bailian.js'

const props = defineProps({ plan: { type: Object, required: true }, demo: Boolean })
const emit = defineEmits(['confirm', 'cancel', 'change-model'])
const quote = computed(() => props.plan.estimate)
const region = computed(() => bailianRegions.find(r => r.code === quote.value.region)?.name || quote.value.region || tr('未声明地域'))
</script>

<template>
  <section class="sub-box confirmation" :aria-label="tr('检测费用确认')">
    <div class="top">
      <strong>{{ quote.media ? tr('单次媒体检测') : tr('协议兼容性体检') }}</strong>
      <span class="badge badge-warn">{{ demo ? demoHints.probeBadge : tr('确认后可能产生费用') }}</span>
    </div>
    <dl>
      <dt>{{ tr('接入点') }}</dt><dd>{{ quote.endpointId }} · {{ quote.providerId }} · {{ region }}</dd>
      <dt>{{ tr('协议') }}</dt><dd>{{ quote.protocol }}</dd>
      <dt>{{ tr('公开模型') }}</dt><dd>
        <select v-if="plan.publicModels?.length > 1" class="select" :aria-label="tr('计费公开模型')"
          :value="quote.publicModel" @change="emit('change-model', $event.target.value)">
          <option v-for="model in plan.publicModels" :key="model" :value="model">{{ model }}</option>
        </select>
        <template v-else>{{ quote.publicModel }}</template>
        <span class="muted"> {{ tr('· 上游型号 {0}', quote.providerModel) }}</span>
      </dd>
      <dt>{{ tr('测试规格') }}</dt><dd>{{ quote.spec }}</dd>
      <dt>{{ tr('调用次数') }}</dt><dd>{{ tr('{0}{1} 次{2}', quote.media ? '' : tr('最多 '), quote.calls, quote.media ? tr(' · 不重试、不换站') : tr(' · 部分项目可能被网关拦截')) }}</dd>
      <dt>{{ tr('预计采购费') }}</dt><dd><strong>{{ probePrice(quote) }}</strong>
        <span v-if="quote.priceSource === 'DEFAULT_ZERO'" class="muted"> {{ tr('· 缺采购价卡') }}</span>
        <span v-else-if="quote.cardId" class="muted"> · {{ quote.cardId }}</span>
      </dd>
    </dl>
    <p v-if="quote.blocked" class="alert alert-warn" role="alert">{{ tr('{0} 本次不会调用上游。', quote.blocked) }}</p>
    <p v-else class="hint">
      <template v-if="!quote.media && quote.inputTokens != null">{{ tr('按请求字节数加余量估算输入 {0}、输出 {1} Token。', quote.inputTokens, quote.outputTokens) }}</template>
      {{ demo ? demoHints.probeReceipt : tr('使用管理员诊断团队额度，实际费用以供应商回执和账单为准。') }}
    </p>
    <div class="actions">
      <button type="button" class="btn btn-sm" @click="emit('cancel')">{{ tr('取消') }}</button>
      <button type="button" class="btn btn-sm btn-primary" :disabled="Boolean(quote.blocked) || !quote.calls" @click="emit('confirm')">
        <ShieldCheck :size="14" />{{ demo ? demoHints.probeConfirm : tr('确认发起') }}
      </button>
    </div>
  </section>
</template>

<style scoped>
.confirmation { margin: 12px 0; }
.top, .actions { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
.actions { justify-content: flex-end; margin-top: 12px; }
dl { display: grid; grid-template-columns: max-content 1fr; gap: 8px 16px; font-size: 13px; }
dt, .muted { color: var(--text-muted); }
dd { margin: 0; min-width: 0; overflow-wrap: anywhere; }
select { width: auto; max-width: 100%; }
</style>
