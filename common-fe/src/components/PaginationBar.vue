<script setup>
import { computed } from 'vue'
import { tr } from '../i18n.js'
import { ElPagination } from '../utils/ui.js'

const props = defineProps({
  page: { type: Number, required: true }, // 1-based
  pageSize: { type: Number, required: true },
  total: { type: Number, required: true },
  pageSizeOptions: { type: Array, default: () => [10, 20, 50] },
  compact: { type: Boolean, default: false },
})

const emit = defineEmits(['update:page', 'update:pageSize'])

const startItem = computed(() => (props.total === 0 ? 0 : (props.page - 1) * props.pageSize + 1))
const endItem = computed(() => Math.min(props.total, props.page * props.pageSize))
const layout = computed(() => {
  if (props.compact) return 'prev, slot, next'
  return props.pageSizeOptions.length ? 'sizes, prev, pager, next' : 'prev, pager, next'
})
const totalPages = computed(() => Math.max(1, Math.ceil(props.total / Math.max(1, props.pageSize))))

function onCurrentChange(next) {
  if (next !== props.page) emit('update:page', next)
}

function onSizeChange(next) {
  emit('update:pageSize', next)
  emit('update:page', 1)
}
</script>

<template>
  <div class="pg-bar" :class="{ 'pg-compact': compact }">
    <div class="pg-info num">
      <template v-if="total > 0">
        {{ tr('第 {0}–{1} 条，共', startItem, endItem) }} <strong>{{ total }}</strong> {{ tr('条') }}
      </template>
      <template v-else>{{ tr('共 0 条') }}</template>
    </div>

    <ElPagination
      size="small"
      background
      :current-page="page"
      :page-size="pageSize"
      :page-sizes="pageSizeOptions"
      :total="total"
      :layout="layout"
      :pager-count="5"
      :teleported="false"
      @update:current-page="onCurrentChange"
      @update:page-size="onSizeChange"
    >
      <span v-if="compact" class="pg-mini-label num">{{ page }} / {{ totalPages }}</span>
    </ElPagination>
  </div>
</template>

<style scoped>
.pg-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 16px;
  border-top: 1px solid var(--border-subtle);
  background: var(--surface);
  font-size: 12.5px;
  color: var(--text-muted);
}
.pg-compact {
  padding: 8px 12px;
  background: var(--surface-subtle);
}
.pg-info strong {
  color: var(--text);
  font-weight: 600;
}
.pg-mini-label {
  padding: 0 8px;
  font-size: 12px;
  color: var(--text-secondary);
}
</style>
