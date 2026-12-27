<script setup>
import { tr } from '../i18n/index.js'
import { formatExactDecimal, formatSummaryMoney, isExactZero } from '../utils/format.js'
import { ElAlert, ElButton, ElTable, ElTableColumn, ElTooltip } from '../utils/ui.js'

defineProps({ rows: Array, loading: Boolean })
const emit = defineEmits(['retry'])
</script>

<template>
  <div v-if="loading" role="status">{{ tr('正在查询团队累计账款…') }}</div>
  <ElAlert v-else-if="!rows" type="warning" :closable="false" show-icon role="alert">
    {{ tr('暂时无法读取该团队的累计账款。') }}
    <ElButton class="btn btn-sm" @click="emit('retry')">{{ tr('重试') }}</ElButton>
  </ElAlert>
  <template v-else>
    <div class="table-wrap">
      <ElTable class="zw-table" :aria-label="tr('后付账款团队累计')" table-layout="auto" :data="rows" row-key="currency"
        row-class-name="num" :empty-text="tr('暂无后付账款。')">
        <ElTableColumn :label="tr('币种')">
          <template #default="{ row }">{{ row.currency || tr('币种待核') }}</template>
        </ElTableColumn>
        <ElTableColumn :label="tr('应收')">
          <template #default="{ row }">
            <span :title="formatExactDecimal(row.receivable, row.currency)">{{ formatSummaryMoney(row.receivable, row.currency, { sentinelUnknown: false }) }}</span>
            <div v-if="row.archivedNet != null && !isExactZero(row.archivedNet)" class="sub" :title="formatExactDecimal(row.archivedNet, row.currency)">
              {{ tr('含已归档净额 {0}', formatSummaryMoney(row.archivedNet, row.currency, { sentinelUnknown: false })) }}
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('调整')">
          <template #default="{ row }">
            <ElTooltip :content="formatExactDecimal(row.adjustment, row.currency)">
              <span>{{ formatSummaryMoney(row.adjustment, row.currency, { sentinelUnknown: false }) }}</span>
            </ElTooltip>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('已收')">
          <template #default="{ row }">
            <ElTooltip :content="formatExactDecimal(row.received, row.currency)">
              <span>{{ formatSummaryMoney(row.received, row.currency) }}</span>
            </ElTooltip>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('未收欠款')">
          <template #default="{ row }">
            <ElTooltip :content="formatExactDecimal(row.outstanding, row.currency)">
              <strong>{{ formatSummaryMoney(row.outstanding, row.currency) }}</strong>
            </ElTooltip>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('待核（笔）')">
          <template #default="{ row }">{{ row.pendingCount }}</template>
        </ElTableColumn>
      </ElTable>
    </div>
    <div class="sub">{{ tr('应收包括在库原应收与已归档净额，调整只列在库调账。回款按团队和币种汇总，未分摊到具体账期，待核单独计数。') }}</div>
  </template>
</template>

<style scoped>
.zw-table :deep(:is(th, td):not(:first-child) .cell) { white-space: nowrap; }
</style>
