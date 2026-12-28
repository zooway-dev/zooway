<script setup>
import { ElButton, ElTag } from '../../../common-fe/src/utils/ui.js'
import { tr } from '../i18n/index.js'
import { computed, onMounted, ref } from 'vue'
import { ArrowRight, Bell, CheckCheck, Inbox, MailOpen, ShieldAlert, Sparkles, Wallet } from 'lucide-vue-next'
import { formatTime, portalApi } from '../api/client.js'

const emit = defineEmits(['navigate', 'toast', 'unread-change'])

const messages = ref([])
const filterCat = ref('all')
const selectedId = ref('')

const catMeta = {
  release: { get label() { return tr('发布与上新') }, cls: 'primary', icon: Sparkles },
  billing: { get label() { return tr('账务与额度') }, cls: 'warning', icon: Wallet },
  ops: { get label() { return tr('协议与运维') }, cls: 'info', icon: ShieldAlert },
}

const unreadCount = computed(() => messages.value.filter(m => !m.read).length)

const filtered = computed(() => {
  if (filterCat.value === 'all') return messages.value
  if (filterCat.value === 'unread') return messages.value.filter(m => !m.read)
  return messages.value.filter(m => m.category === filterCat.value)
})

const selected = computed(() => {
  const found = filtered.value.find(m => m.id === selectedId.value)
  return found || filtered.value[0] || null
})

async function load() {
  messages.value = await portalApi.listInbox()
  if (messages.value.length && !selectedId.value) {
    selectedId.value = messages.value[0].id
  }
  emit('unread-change', unreadCount.value)
}

async function selectMessage(msg) {
  selectedId.value = msg.id
  if (!msg.read) {
    await portalApi.markInboxRead(msg.id)
    msg.read = true
    emit('unread-change', unreadCount.value)
  }
}

async function markAllRead() {
  await portalApi.markAllInboxRead()
  for (const m of messages.value) m.read = true
  emit('unread-change', 0)
  emit('toast', tr('全部站内信已标记为已读'))
}

onMounted(load)
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ tr('站内信中心') }}</h1>
        <p>{{ tr('集中接收团队账务余额提醒、单 Key 预算护栏通知、新模型上线及网关协议运维公告。') }}</p>
      </div>
      <div class="u-row u-gap-3">
        <ElTag size="small" :type="unreadCount > 0 ? 'primary' : 'info'">{{ tr('{0} 条未读', [unreadCount]) }}</ElTag>
        <ElButton class="btn" :disabled="unreadCount === 0" @click="markAllRead">
          <CheckCheck :size="14" /> {{ tr('全部标为已读') }} </ElButton>
      </div>
    </div>

    <div class="inbox-tabs-bar">
      <div class="tabs u-m-0">
        <ElButton link class="tab-btn" :class="{ active: filterCat === 'all' }" @click="filterCat = 'all'">{{ tr('全部 ({0})', [messages.length]) }}</ElButton>
        <ElButton link class="tab-btn" :class="{ active: filterCat === 'unread' }" @click="filterCat = 'unread'">{{ tr('未读 ({0})', [unreadCount]) }}</ElButton>
        <ElButton link class="tab-btn" :class="{ active: filterCat === 'billing' }" @click="filterCat = 'billing'">{{ tr('账务与额度') }}</ElButton>
        <ElButton link class="tab-btn" :class="{ active: filterCat === 'release' }" @click="filterCat = 'release'">{{ tr('发布与上新') }}</ElButton>
        <ElButton link class="tab-btn" :class="{ active: filterCat === 'ops' }" @click="filterCat = 'ops'">{{ tr('协议与运维') }}</ElButton>
      </div>
    </div>

    <div class="inbox-grid">
      <!-- Left List -->
      <section class="card inbox-list">
        <div v-if="!filtered.length" class="empty-state u-empty-list">
          <Inbox :size="24" class="u-muted u-mb-3" />
          <div>{{ tr('当前分类下暂无站内信') }}</div>
        </div>
        <ElButton
          link v-for="m in filtered" :key="m.id" class="inbox-item"
          :class="{ active: selected?.id === m.id, unread: !m.read }" @click="selectMessage(m)">
          <div class="inbox-item-top">
            <ElTag size="small" :type="catMeta[m.category]?.cls || 'info'">{{ catMeta[m.category]?.label || m.category }}</ElTag>
            <span class="num u-caption">{{ formatTime(m.createdAt) }}</span>
          </div>
          <div class="inbox-item-title">
            <span v-if="!m.read" class="unread-dot" :aria-label="tr('未读')" />
            <span>{{ m.title }}</span>
          </div>
          <div class="inbox-item-sum">{{ m.summary }}</div>
        </ElButton>
      </section>

      <!-- Right Detail -->
      <section class="card inbox-detail">
        <template v-if="selected">
          <div class="detail-head">
            <div class="u-actions-group u-mb-3">
              <ElTag size="small" :type="catMeta[selected.category]?.cls || 'info'">{{ catMeta[selected.category]?.label || selected.category }}</ElTag>
              <ElTag size="small" :type="selected.read ? 'info' : 'primary'">{{ selected.read ? tr('已读') : tr('未读') }}</ElTag>
              <span class="num u-caption u-push-right">{{ formatTime(selected.createdAt) }}</span>
            </div>
            <h2 class="u-m-0 u-size-16 u-semibold u-tight">{{ selected.title }}</h2>
          </div>

          <div class="detail-body">{{ selected.content }}</div>

          <div v-if="selected.actionRoute" class="detail-foot">
            <ElButton class="btn btn-primary" @click="emit('navigate', selected.actionRoute)">
              <span>{{ selected.actionLabel || tr('立即查看') }}</span>
              <ArrowRight :size="14" />
            </ElButton>
          </div>
        </template>
        <div v-else class="empty-state u-empty-page">
          <MailOpen :size="26" class="u-muted u-mb-3" />
          <div>{{ tr('从左侧选择一条消息查看详情') }}</div>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.inbox-tabs-bar {
  margin-bottom: var(--space-5);
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.inbox-grid {
  display: grid;
  grid-template-columns: 380px minmax(0, 1fr);
  gap: var(--space-5);
  align-items: stretch;
  height: clamp(500px, calc(100dvh - 220px), 680px);
}
.inbox-list {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}
.inbox-item {
  width: 100%;
  text-align: left;
  white-space: normal;
  overflow-wrap: anywhere;
  align-items: stretch;
  border: 0;
  border-bottom: 1px solid var(--border-subtle);
  background: transparent;
  padding: var(--space-5);
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  flex-shrink: 0;
  transition: background-color var(--dur-fast) ease;
}
.inbox-item:last-child { border-bottom: 0; }
.inbox-item:hover { background: var(--surface-subtle); }
.inbox-item.active { background: var(--accent-soft); }
.inbox-item-top { display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); }
.inbox-item-title {
  display: flex;
  align-items: flex-start;
  gap: var(--space-3);
  font-size: var(--font-size-13);
  font-weight: var(--weight-semibold);
  color: var(--text);
  line-height: 1.4;
}
.inbox-item.unread .inbox-item-title { font-weight: var(--weight-semibold); }
.unread-dot {
  width: 7px;
  height: 7px;
  border-radius: var(--radius-full);
  background: var(--accent);
  margin-top: var(--space-2);
  flex-shrink: 0;
}
.inbox-item-sum {
  font-size: var(--font-size-12);
  color: var(--text-muted);
  line-height: 1.5;
}
.inbox-detail {
  padding: var(--space-5) var(--space-6);
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.detail-head {
  flex-shrink: 0;
  padding-bottom: var(--space-5);
  border-bottom: 1px solid var(--border-subtle);
}
.detail-body {
  padding: var(--space-5) 0;
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  font-size: var(--font-size-13);
  line-height: 1.75;
  color: var(--text-secondary);
  white-space: pre-wrap;
}
.detail-foot {
  flex-shrink: 0;
  padding-top: var(--space-5);
  border-top: 1px solid var(--border-subtle);
  display: flex;
  justify-content: flex-end;
}
@media (width < 1200px) {
  .inbox-grid { grid-template-columns: 1fr; height: auto; }
  .inbox-list, .inbox-detail { height: auto; }
  .inbox-detail { min-height: 360px; }
}
</style>
