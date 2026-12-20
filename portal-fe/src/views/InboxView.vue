<script setup>
import { tr } from '../i18n/index.js'
import { computed, onMounted, ref } from 'vue'
import { ArrowRight, Bell, CheckCheck, Inbox, MailOpen, ShieldAlert, Sparkles, Wallet } from 'lucide-vue-next'
import { formatTime, portalApi } from '../api/client.js'

const emit = defineEmits(['navigate', 'toast', 'unread-change'])

const messages = ref([])
const filterCat = ref('all')
const selectedId = ref('')

const catMeta = {
  release: { get label() { return tr('发布与上新') }, cls: 'badge-brand', icon: Sparkles },
  billing: { get label() { return tr('账务与额度') }, cls: 'badge-warn', icon: Wallet },
  ops: { get label() { return tr('协议与运维') }, cls: 'badge-info', icon: ShieldAlert },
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
      <div style="display: flex; align-items: center; gap: 10px">
        <span class="badge" :class="unreadCount > 0 ? 'badge-brand' : ''">{{ tr('{0} 条未读', [unreadCount]) }}</span>
        <button class="btn" type="button" :disabled="unreadCount === 0" @click="markAllRead">
          <CheckCheck :size="14" /> {{ tr('全部标为已读') }} </button>
      </div>
    </div>

    <div class="inbox-tabs-bar">
      <div class="tabs" style="margin: 0">
        <button type="button" class="tab-btn" :class="{ active: filterCat === 'all' }" @click="filterCat = 'all'">{{ tr('全部 ({0})', [messages.length]) }}</button>
        <button type="button" class="tab-btn" :class="{ active: filterCat === 'unread' }" @click="filterCat = 'unread'">{{ tr('未读 ({0})', [unreadCount]) }}</button>
        <button type="button" class="tab-btn" :class="{ active: filterCat === 'billing' }" @click="filterCat = 'billing'">{{ tr('账务与额度') }}</button>
        <button type="button" class="tab-btn" :class="{ active: filterCat === 'release' }" @click="filterCat = 'release'">{{ tr('发布与上新') }}</button>
        <button type="button" class="tab-btn" :class="{ active: filterCat === 'ops' }" @click="filterCat = 'ops'">{{ tr('协议与运维') }}</button>
      </div>
    </div>

    <div class="inbox-grid">
      <!-- Left List -->
      <section class="card inbox-list">
        <div v-if="!filtered.length" class="empty-state" style="padding: 48px 20px">
          <Inbox :size="24" style="color: var(--text-muted); margin-bottom: 8px" />
          <div>{{ tr('当前分类下暂无站内信') }}</div>
        </div>
        <button
          v-for="m in filtered"
          :key="m.id"
          type="button"
          class="inbox-item"
          :class="{ active: selected?.id === m.id, unread: !m.read }"
          @click="selectMessage(m)"
        >
          <div class="inbox-item-top">
            <span class="badge" :class="catMeta[m.category]?.cls || ''">{{ catMeta[m.category]?.label || m.category }}</span>
            <span class="num" style="font-size: 11.5px; color: var(--text-muted)">{{ formatTime(m.createdAt) }}</span>
          </div>
          <div class="inbox-item-title">
            <span v-if="!m.read" class="unread-dot" :aria-label="tr('未读')" />
            <span>{{ m.title }}</span>
          </div>
          <div class="inbox-item-sum">{{ m.summary }}</div>
        </button>
      </section>

      <!-- Right Detail -->
      <section class="card inbox-detail">
        <template v-if="selected">
          <div class="detail-head">
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 8px">
              <span class="badge" :class="catMeta[selected.category]?.cls || ''">{{ catMeta[selected.category]?.label || selected.category }}</span>
              <span class="badge" :class="selected.read ? '' : 'badge-brand'">{{ selected.read ? tr('已读') : tr('未读') }}</span>
              <span class="num" style="font-size: 12px; color: var(--text-muted); margin-left: auto">{{ formatTime(selected.createdAt) }}</span>
            </div>
            <h2 style="margin: 0; font-size: 17px; font-weight: 650; letter-spacing: -0.015em">{{ selected.title }}</h2>
          </div>

          <div class="detail-body">{{ selected.content }}</div>

          <div v-if="selected.actionRoute" class="detail-foot">
            <button class="btn btn-primary" type="button" @click="emit('navigate', selected.actionRoute)">
              <span>{{ selected.actionLabel || tr('立即查看') }}</span>
              <ArrowRight :size="14" />
            </button>
          </div>
        </template>
        <div v-else class="empty-state" style="padding: 80px 24px">
          <MailOpen :size="26" style="color: var(--text-muted); margin-bottom: 8px" />
          <div>{{ tr('从左侧选择一条消息查看详情') }}</div>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.inbox-tabs-bar {
  margin-bottom: 14px;
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.inbox-grid {
  display: grid;
  grid-template-columns: 380px minmax(0, 1fr);
  gap: 16px;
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
  border: 0;
  border-bottom: 1px solid var(--border-subtle);
  background: transparent;
  padding: 14px 16px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 6px;
  flex-shrink: 0;
  transition: background-color 0.14s ease;
}
.inbox-item:last-child { border-bottom: 0; }
.inbox-item:hover { background: var(--surface-subtle); }
.inbox-item.active { background: rgba(0, 113, 227, 0.06); }
.inbox-item-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.inbox-item-title {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--text);
  line-height: 1.4;
}
.inbox-item.unread .inbox-item-title { font-weight: 650; }
.unread-dot {
  width: 7px;
  height: 7px;
  border-radius: 999px;
  background: var(--accent);
  margin-top: 6px;
  flex-shrink: 0;
}
.inbox-item-sum {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.5;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.inbox-detail {
  padding: 20px 24px;
  height: 100%;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.detail-head {
  flex-shrink: 0;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--border-subtle);
}
.detail-body {
  padding: 18px 0;
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  font-size: 13.5px;
  line-height: 1.75;
  color: var(--text-secondary);
  white-space: pre-wrap;
}
.detail-foot {
  flex-shrink: 0;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  justify-content: flex-end;
}
@media (max-width: 960px) {
  .inbox-grid { grid-template-columns: 1fr; height: auto; }
  .inbox-list, .inbox-detail { height: auto; }
  .inbox-detail { min-height: 360px; }
}
</style>
