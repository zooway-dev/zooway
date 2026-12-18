<script setup>
import { computed } from 'vue'
import { ShieldCheck } from 'lucide-vue-next'
import { probePrice } from '../utils/probe.js'
import { bailianRegions } from '../utils/bailian.js'

const props = defineProps({ plan: { type: Object, required: true }, demo: Boolean })
const emit = defineEmits(['confirm', 'cancel', 'change-model'])
const quote = computed(() => props.plan.estimate)
const region = computed(() => bailianRegions.find(r => r.code === quote.value.region)?.name || quote.value.region || '未声明地域')
</script>

<template>
  <section class="sub-box confirmation" aria-label="检测费用确认">
    <div class="top">
      <strong>{{ quote.media ? '单次媒体检测' : '协议兼容性体检' }}</strong>
      <span class="badge badge-warn">{{ demo ? '仅演示' : '确认后可能产生费用' }}</span>
    </div>
    <dl>
      <dt>接入点</dt><dd>{{ quote.endpointId }} · {{ quote.providerId }} · {{ region }}</dd>
      <dt>协议</dt><dd>{{ quote.protocol }}</dd>
      <dt>公开模型</dt><dd>
        <select v-if="plan.publicModels?.length > 1" class="select" aria-label="计费公开模型"
          :value="quote.publicModel" @change="emit('change-model', $event.target.value)">
          <option v-for="model in plan.publicModels" :key="model" :value="model">{{ model }}</option>
        </select>
        <template v-else>{{ quote.publicModel }}</template>
        <span class="muted"> · 上游型号 {{ quote.providerModel }}</span>
      </dd>
      <dt>测试规格</dt><dd>{{ quote.spec }}</dd>
      <dt>调用次数</dt><dd>{{ quote.media ? '' : '最多 ' }}{{ quote.calls }} 次{{ quote.media ? ' · 不重试、不换站' : ' · 部分项目可能被网关拦截' }}</dd>
      <dt>预计采购费</dt><dd><strong>{{ probePrice(quote) }}</strong>
        <span v-if="quote.priceSource === 'DEFAULT_ZERO'" class="muted"> · 缺采购价卡</span>
        <span v-else-if="quote.cardId" class="muted"> · {{ quote.cardId }}</span>
      </dd>
    </dl>
    <p v-if="quote.blocked" class="alert alert-warn" role="alert">{{ quote.blocked }} 本次不会调用上游。</p>
    <p v-else class="hint">
      <template v-if="!quote.media && quote.inputTokens != null">按请求字节数加余量估算输入 {{ quote.inputTokens }}、输出 {{ quote.outputTokens }} Token。</template>
      {{ demo ? '演示使用模拟回执。' : '使用管理员诊断团队额度，实际费用以供应商回执和账单为准。' }}
    </p>
    <div class="actions">
      <button type="button" class="btn btn-sm" @click="emit('cancel')">取消</button>
      <button type="button" class="btn btn-sm btn-primary" :disabled="Boolean(quote.blocked) || !quote.calls" @click="emit('confirm')">
        <ShieldCheck :size="14" />{{ demo ? '确认发起模拟检测' : '确认发起' }}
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
