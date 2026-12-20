<script setup>
import { tr } from '../i18n/index.js'
import { mediaStatus, mediaUsage, probePrice } from '../utils/probe.js'
import { hasPerm } from '../api/client.js'

defineProps({ report: { type: Object, required: true }, busy: Boolean })
const emit = defineEmits(['refresh', 'inspect'])
</script>

<template>
  <section class="sub-box media-result" :aria-label="tr('媒体检测回执')">
    <div role="status" class="line">
      <span class="badge" :class="report.state === 'pass' ? 'badge-ok' : 'badge-warn'">{{ mediaStatus(report.state) }}</span>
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
      <button v-if="hasPerm('audit')" type="button" class="link-btn mono" @click="emit('inspect')">{{ report.requestId }}</button>
      <code v-else>{{ report.requestId }}</code>
    </div>
    <div v-else class="line">{{ tr('诊断 ID') }} <code>{{ report.parentRequestId }}</code></div>
    <div v-if="report.taskId" class="line">{{ tr('任务 ID') }} <code>{{ report.taskId }}</code></div>
    <button v-if="report.requestId" type="button" class="btn btn-sm" :disabled="busy" @click="emit('refresh')">
      {{ busy ? tr('回查中…') : tr('查询原回执') }}
    </button>
  </section>
</template>

<style scoped>
.media-result { margin-top: 12px; font-size: 13px; }
.line { display: flex; gap: 6px 14px; margin-bottom: 10px; align-items: center; flex-wrap: wrap; }
.line > * { min-width: 0; white-space: normal; overflow-wrap: anywhere; }
</style>
