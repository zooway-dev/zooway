<script setup>
import { tr } from '../i18n/index.js'
import { computed } from 'vue'
import { ChevronLeft, ChevronRight } from 'lucide-vue-next'

const props = defineProps({
  page: { type: Number, required: true }, // 1-based
  pageSize: { type: Number, required: true },
  total: { type: Number, required: true },
  pageSizeOptions: { type: Array, default: () => [10, 20, 50] },
  compact: { type: Boolean, default: false },
})

const emit = defineEmits(['update:page', 'update:pageSize'])

const totalPages = computed(() => Math.max(1, Math.ceil(props.total / Math.max(1, props.pageSize))))
const startItem = computed(() => (props.total === 0 ? 0 : (props.page - 1) * props.pageSize + 1))
const endItem = computed(() => Math.min(props.total, props.page * props.pageSize))

const pageButtons = computed(() => {
  const tp = totalPages.value
  const cur = props.page
  if (tp <= 7) return Array.from({ length: tp }, (_, i) => i + 1)
  const items = [1]
  if (cur > 3) items.push('…')
  const start = Math.max(2, cur - 1)
  const end = Math.min(tp - 1, cur + 1)
  for (let p = start; p <= end; p++) items.push(p)
  if (cur < tp - 2) items.push('…')
  items.push(tp)
  return items
})

function go(p) {
  const clamped = Math.min(totalPages.value, Math.max(1, p))
  if (clamped !== props.page) emit('update:page', clamped)
}

function changeSize(e) {
  const next = Number(e.target.value)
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

    <div class="pg-controls">
      <label v-if="!compact && pageSizeOptions.length" class="pg-size">
        <span>{{ tr('每页') }}</span>
        <select class="select pg-select" :value="pageSize" @change="changeSize" :aria-label="tr('每页显示条数')">
          <option v-for="opt in pageSizeOptions" :key="opt" :value="opt">{{ tr('{0} 条', opt) }}</option>
        </select>
      </label>

      <div class="pg-nav">
        <button
          class="btn btn-sm pg-btn"
          type="button"
          :disabled="page <= 1"
          :aria-label="tr('上一页')"
          @click="go(page - 1)"
        >
          <ChevronLeft :size="14" :stroke-width="2" />
        </button>

        <template v-if="!compact">
          <template v-for="(item, idx) in pageButtons" :key="idx">
            <span v-if="item === '…'" class="pg-ellipsis">…</span>
            <button
              v-else
              class="btn btn-sm pg-num num"
              :class="{ 'pg-active': item === page }"
              type="button"
              @click="go(item)"
            >
              {{ item }}
            </button>
          </template>
        </template>
        <span v-else class="pg-mini-label num">{{ page }} / {{ totalPages }}</span>

        <button
          class="btn btn-sm pg-btn"
          type="button"
          :disabled="page >= totalPages"
          :aria-label="tr('下一页')"
          @click="go(page + 1)"
        >
          <ChevronRight :size="14" :stroke-width="2" />
        </button>
      </div>
    </div>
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
.pg-controls {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}
.pg-size {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-muted);
}
.pg-select {
  width: auto;
  height: 28px;
  font-size: 12px;
  padding: 0 26px 0 9px;
  border-radius: 7px;
}
.pg-nav {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.pg-btn {
  width: 28px;
  padding: 0;
}
.pg-num {
  min-width: 28px;
  padding: 0 7px;
  font-weight: 500;
}
.pg-active {
  background: var(--accent);
  border-color: transparent;
  color: #ffffff;
  font-weight: 600;
}
.pg-active:hover:not(:disabled) {
  background: var(--accent-hover);
}
.pg-ellipsis {
  padding: 0 4px;
  color: var(--text-muted);
}
.pg-mini-label {
  padding: 0 6px;
  font-size: 12px;
  color: var(--text-secondary);
}
</style>
