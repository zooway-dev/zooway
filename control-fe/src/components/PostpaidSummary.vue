<script setup>
import { tr } from '../i18n/index.js'
import { formatExactDecimal, formatSummaryMoney, isExactZero } from '../utils/format.js'

defineProps({ rows: Array })
</script>

<template>
  <div v-if="!rows" class="alert alert-warn" role="alert">{{ tr('未能加载累计账款，请重新打开详情。') }}</div>
  <template v-else>
    <div class="table-wrap">
      <table class="data-table" :aria-label="tr('后付账款团队累计')">
        <thead><tr><th>{{ tr('币种') }}</th><th>{{ tr('应收') }}</th><th>{{ tr('调整') }}</th><th>{{ tr('已收') }}</th><th>{{ tr('未收欠款') }}</th><th>{{ tr('待核（笔）') }}</th></tr></thead>
        <tbody>
          <tr v-for="row in rows" :key="row.currency" class="num">
            <td>{{ row.currency || tr('币种待核') }}</td>
            <td>
              <span :title="formatExactDecimal(row.receivable, row.currency)">{{ formatSummaryMoney(row.receivable, row.currency, { sentinelUnknown: false }) }}</span>
              <div v-if="row.archivedNet != null && !isExactZero(row.archivedNet)" class="sub" :title="formatExactDecimal(row.archivedNet, row.currency)">
                {{ tr('含已归档净额 {0}', formatSummaryMoney(row.archivedNet, row.currency, { sentinelUnknown: false })) }}
              </div>
            </td>
            <td :title="formatExactDecimal(row.adjustment, row.currency)">{{ formatSummaryMoney(row.adjustment, row.currency, { sentinelUnknown: false }) }}</td>
            <td :title="formatExactDecimal(row.received, row.currency)">{{ formatSummaryMoney(row.received, row.currency) }}</td>
            <td :title="formatExactDecimal(row.outstanding, row.currency)"><strong>{{ formatSummaryMoney(row.outstanding, row.currency) }}</strong></td>
            <td>{{ row.pendingCount }}</td>
          </tr>
          <tr v-if="!rows.length"><td colspan="6" class="empty-state">{{ tr('暂无后付账款。') }}</td></tr>
        </tbody>
      </table>
    </div>
    <div class="sub">{{ tr('应收包括在库原应收与已归档净额，调整只列在库调账。回款按团队和币种汇总，未分摊到具体账期，待核单独计数。') }}</div>
  </template>
</template>

<style scoped>
th:not(:first-child), td:not(:first-child) { text-align: right; white-space: nowrap; }
</style>
