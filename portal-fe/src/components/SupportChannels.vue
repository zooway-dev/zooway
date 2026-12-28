<script setup>
import { ElButton } from '../../../common-fe/src/utils/ui.js'
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { ArrowUpRight, ChevronLeft, ChevronRight, Headset, MessageCircle, X } from 'lucide-vue-next'
import { portalApi } from '../api/client.js'
import { tr } from '../i18n/index.js'

const trigger = ref(null)
const panel = ref(null)
const strip = ref(null)
const cards = ref([])
const loading = ref(false)
const failed = ref(false)
const opened = ref(false)
const first = ref(0)
const capacity = ref(3)
const columns = computed(() => Math.min(capacity.value, cards.value.length || 1))
let pinned = false
let closeTimer

async function load() {
  if (loading.value || cards.value.length) return
  loading.value = true
  failed.value = false
  try {
    cards.value = await portalApi.getSupportChannels()
  } catch {
    failed.value = true
  } finally {
    loading.value = false
    await nextTick()
    position()
  }
}

function position() {
  if (!opened.value || !panel.value) return
  const button = trigger.value.ref.getBoundingClientRect()
  const width = document.documentElement.clientWidth
  capacity.value = window.matchMedia('(width < 600px)').matches ? 1
    : window.matchMedia('(width < 840px)').matches ? 2 : 3
  const ideal = columns.value === 1 && cards.value.length > 1 ? 302 : 222 + 202 * (columns.value - 1)
  const size = Math.min(ideal, width - 24)
  const left = Math.max(12, Math.min(button.left + (button.width - size) / 2, width - size - 12))
  Object.assign(panel.value.style, { width: `${size}px`, left: `${left}px`, top: `${button.bottom}px` })
  nextTick(syncScroll)
}

function show() {
  clearTimeout(closeTimer)
  if (opened.value) return
  panel.value.showPopover()
  opened.value = true
  window.addEventListener('resize', position)
  position()
  load()
}

function toggle() {
  if (opened.value && pinned) return panel.value.hidePopover()
  pinned = true
  show()
}

function cancelClose() {
  clearTimeout(closeTimer)
}

function leave() {
  cancelClose()
  if (!pinned) closeTimer = setTimeout(() => {
    if (!panel.value?.matches(':focus-within')) panel.value?.hidePopover()
  }, 220)
}

function closed() {
  clearTimeout(closeTimer)
  window.removeEventListener('resize', position)
  opened.value = false
  pinned = false
  first.value = 0
}

function stride() {
  if (!strip.value || strip.value.children.length < 2) return 0
  return strip.value.children[1].offsetLeft - strip.value.children[0].offsetLeft
}

function syncScroll() {
  if (!opened.value) return
  const width = stride()
  if (width > 0) first.value = Math.round(strip.value.scrollLeft / width)
}

function step(direction) {
  const width = stride()
  if (width > 0) strip.value.scrollBy({ left: width * direction })
}

onBeforeUnmount(closed)
</script>

<template>
  <div class="support" @pointerleave="leave">
    <ElButton class="btn btn-sm btn-ghost support-trigger" ref="trigger" popovertarget="site-support"
      :aria-label="tr('支持')" :aria-expanded="opened" aria-controls="site-support"
      @pointerenter="event => event.pointerType === 'mouse' && show()" @click.prevent="toggle">
      <Headset :size="15" aria-hidden="true" /><span>{{ tr('支持') }}</span>
    </ElButton>
    <div id="site-support" popover="auto" class="support-panel" ref="panel" :aria-label="tr('支持渠道')" role="region"
      @pointerenter="cancelClose" @beforetoggle="event => event.newState === 'closed' && closed()">
      <div class="support-content">
        <div class="support-title">
          <strong>{{ tr('支持渠道') }}</strong>
          <template v-if="cards.length > columns">
            <span class="count num">{{ first + 1 }}<template v-if="columns > 1">–{{ first + columns }}</template> / {{ cards.length }}</span>
            <ElButton class="btn btn-icon btn-sm btn-ghost previous" :aria-label="tr('上一组渠道')" :disabled="first <= 0"
              @click="step(-1)"><ChevronLeft :size="15" /></ElButton>
            <ElButton class="btn btn-icon btn-sm btn-ghost next" :aria-label="tr('下一组渠道')"
              :disabled="first + columns >= cards.length" @click="step(1)"><ChevronRight :size="15" /></ElButton>
          </template>
          <ElButton class="btn btn-icon btn-sm btn-ghost" :aria-label="tr('关闭')" @click="panel.hidePopover()"><X :size="14" /></ElButton>
        </div>
        <div v-if="loading" class="state" role="status">{{ tr('加载中…') }}</div>
        <div v-else-if="failed" class="state" role="alert">
          {{ tr('渠道加载失败') }}
          <ElButton class="btn btn-sm" @click="load">{{ tr('重试') }}</ElButton>
        </div>
        <div v-else ref="strip" class="support-strip" :style="{ '--columns': columns }" @scroll.passive="syncScroll">
          <component v-for="({ info, link, image, failed: imageFailed }, i) in cards" :key="i" :is="link ? 'a' : 'article'"
            class="support-card" :href="link ? info.linkUrl : undefined" :target="link === 'web' ? '_blank' : undefined"
            :rel="link ? 'noopener noreferrer' : undefined">
            <template v-if="info.imageUrl">
              <span v-if="imageFailed" class="unavailable">{{ tr('图片暂不可用') }}</span>
              <img v-else-if="image" :src="image" :alt="info.name" @error="cards[i].failed = true" />
              <span v-else class="unavailable">{{ tr('加载中…') }}</span>
            </template>
            <MessageCircle v-else class="contact-icon" :size="24" aria-hidden="true" />
            <strong>{{ info.name }} <ArrowUpRight v-if="link" :size="13" aria-hidden="true" /></strong>
            <span v-if="link" class="support-note">{{ link === 'web' ? tr('新窗口') : tr('打开外部应用') }}</span>
            <span v-if="info.note" class="support-note">{{ info.note }}</span>
          </component>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.support { flex: none; display: flex; }
.support-trigger { gap: var(--space-2); padding-inline: var(--space-3); white-space: nowrap; }
.support-trigger[aria-expanded="true"] { color: var(--accent-soft-text); background: var(--accent-soft); }
.support-panel {
  position: fixed; inset: auto; padding: var(--space-3) 0 0; margin: 0; border: 0;
  background: transparent; color: var(--text); overflow: visible;
}
.support-content {
  padding: var(--space-3) var(--space-5) var(--space-5); background: var(--surface); border: 1px solid var(--border); border-radius: var(--radius-lg);
  box-shadow: var(--shadow-modal); max-height: calc(100dvh - 80px); overflow-y: auto;
}
.support-title, .state { display: flex; align-items: center; gap: var(--space-2); }
.support-title { margin: 0 calc(-1 * var(--space-2)) var(--space-3) 0; }
.support-title strong { flex: 1; font-size: var(--font-size-13); white-space: nowrap; }
.count, .state, .unavailable, .support-note { color: var(--text-muted); font-size: var(--font-size-12); line-height: 1.5; }
.state { justify-content: center; min-height: 64px; gap: var(--space-3); }
.support-strip {
  display: grid; grid-auto-flow: column; gap: var(--space-3); overflow-x: auto; overscroll-behavior-x: contain;
  grid-auto-columns: calc((100% + var(--space-3)) / var(--columns) - var(--space-3));
  scroll-snap-type: x mandatory; scrollbar-width: none;
}
.support-card {
  scroll-snap-align: start; display: flex; flex-direction: column; align-items: center; gap: var(--space-2);
  border: 1px solid var(--border); background: var(--surface-subtle); padding: var(--space-4);
  border-radius: var(--radius-md); color: var(--text); text-align: center; overflow-wrap: anywhere; white-space: normal;
}
a.support-card { text-decoration: none; }
a.support-card:hover, a.support-card:focus-visible { border-color: var(--accent); background: var(--accent-soft); }
a.support-card:focus-visible { outline-offset: -3px; }
.support-card strong { font-size: var(--font-size-13); line-height: 1.45; }
.support-card strong svg { vertical-align: -2px; color: var(--accent-soft-text); }
.support-card img, .unavailable { width: 100%; aspect-ratio: 1; object-fit: contain; background: var(--surface); }
.unavailable { display: grid; place-items: center; }
.contact-icon { margin-block: var(--space-3); color: var(--accent-soft-text); }
@media (prefers-reduced-motion: no-preference) { .support-strip { scroll-behavior: smooth; } }
@media (width < 1200px) {
  .support-trigger { padding-inline: var(--space-2); width: 30px; }
  .support-trigger span { display: none; }
}
@media (pointer: coarse) {
  .support .support-trigger { min-height: 44px; min-width: 44px; }
  .support-title .btn { width: 38px; min-height: 40px; }
}
</style>
