<script setup>
import { tr } from '../i18n/index.js'
import { ArrowUpRight } from 'lucide-vue-next'
import { mediaStatus, mediaUsage, probePrice } from '../utils/probe.js'
import { hasPerm } from '../api/client.js'
import { ElButton, ElTag } from '../utils/ui.js'

defineProps({ report: { type: Object, required: true }, busy: Boolean, canInspect: Boolean })
const emit = defineEmits(['refresh', 'inspect'])
</script>

<template>
  <section class="sub-box media-result" :aria-label="tr('媒体检测回执')">
    <div role="status" class="line">
      <ElTag :type="report.state === 'pass' ? 'success' : 'warning'" effect="light" size="small">{{ mediaStatus(report.state) }}</ElTag>
      <span>{{ report.detail }}</span>
    </div>
    <div class="line">
      <span>{{ tr('用量 · {0}', mediaUsage(report.receipt?.usage)) }}</span>
      <span v-if="report.receipt?.elapsedMs">{{ tr('任务耗时 · {0} ms', report.receipt.elapsedMs) }}</span>
      <span>{{ tr('提交耗时 · {0} ms', report.latencyMs) }}</span>
    </div>
    <div class="line">
      <span>{{ tr('预计采购费 · {0}', probePrice(report.estimate)) }}</span>
      <span>{{ tr('入账采购费 · {0}', report.receipt?.purchaseStatus ? probePrice(report.receipt) : tr('待确认')) }}</span>
    </div>
    <div v-if="report.requestId" class="line">
      {{ tr('请求 ID') }}
      <code>{{ report.requestId }}</code>
      <button v-if="canInspect && hasPerm('audit')" type="button" class="link-btn" @click="emit('inspect')">
        {{ tr('查看完整诊断') }}<ArrowUpRight :size="14" />
      </button>
    </div>
    <div v-else class="line">{{ tr('诊断 ID') }} <code>{{ report.parentRequestId }}</code></div>
    <div v-if="report.taskId" class="line">{{ tr('任务 ID') }} <code>{{ report.taskId }}</code></div>
    <ElButton v-if="report.requestId" class="btn btn-sm" :disabled="busy" @click="emit('refresh')">
      {{ busy ? tr('回查中…') : tr('查询原回执') }}
    </ElButton>
  </section>
</template>

<style scoped>
.media-result { margin-top: var(--space-4); font-size: var(--font-size-13); }
.line { display: flex; gap: var(--space-2) var(--space-5); margin-bottom: var(--space-3); align-items: center; flex-wrap: wrap; }
.line > * { min-width: 0; white-space: normal; overflow-wrap: anywhere; }
</style>
