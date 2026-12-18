<script setup>
import { mediaStatus, mediaUsage, probePrice } from '../utils/probe.js'
import { hasPerm } from '../api/client.js'

defineProps({ report: { type: Object, required: true }, busy: Boolean })
const emit = defineEmits(['refresh', 'inspect'])
</script>

<template>
  <section class="sub-box media-result" aria-label="媒体检测回执">
    <div role="status" class="line">
      <span class="badge" :class="report.state === 'pass' ? 'badge-ok' : 'badge-warn'">{{ mediaStatus(report.state) }}</span>
      <span>{{ report.detail }}</span>
    </div>
    <div class="line">
      <span>用量 · {{ mediaUsage(report.receipt?.usage) }}</span>
      <span v-if="report.receipt?.elapsedMs">任务耗时 · {{ report.receipt.elapsedMs }} ms</span>
      <span>提交耗时 · {{ report.latencyMs }} ms</span>
    </div>
    <div class="line">
      <span>预计采购费 · {{ probePrice(report.estimate) }}</span>
      <span>入账采购费 · {{ report.receipt?.purchaseStatus ? probePrice(report.receipt) : '待确认' }}</span>
    </div>
    <div v-if="report.requestId" class="line">
      请求 ID
      <button v-if="hasPerm('audit')" type="button" class="link-btn mono" @click="emit('inspect')">{{ report.requestId }}</button>
      <code v-else>{{ report.requestId }}</code>
    </div>
    <div v-else class="line">诊断 ID <code>{{ report.parentRequestId }}</code></div>
    <div v-if="report.taskId" class="line">任务 ID <code>{{ report.taskId }}</code></div>
    <button v-if="report.requestId" type="button" class="btn btn-sm" :disabled="busy" @click="emit('refresh')">
      {{ busy ? '回查中…' : '查询原回执' }}
    </button>
  </section>
</template>

<style scoped>
.media-result { margin-top: 12px; font-size: 13px; }
.line { display: flex; gap: 6px 14px; margin-bottom: 10px; align-items: center; flex-wrap: wrap; }
.line > * { min-width: 0; white-space: normal; overflow-wrap: anywhere; }
</style>
