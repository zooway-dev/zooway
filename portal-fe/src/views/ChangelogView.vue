<script setup>
import { tr } from '../i18n/index.js'
import { computed, onMounted, ref } from 'vue'
import { AlertTriangle, Calendar, CheckCircle2, Copy, Play, Search, Sparkles, Tag } from 'lucide-vue-next'
import { portalApi } from '../api/client.js'

const emit = defineEmits(['toast', 'navigate', 'open-playground'])

const items = ref([])
const category = ref('all')
const query = ref('')

const catMeta = {
  protocol: { get label() { return tr('协议与入口') }, cls: 'badge-brand' },
  model: { get label() { return tr('新模型上架') }, cls: 'badge-ok' },
  feature: { get label() { return tr('网关能力') }, cls: 'badge-info' },
  pricing: { get label() { return tr('价格调整') }, cls: 'badge-warn' },
  deprecation: { get label() { return tr('下线预告') }, cls: 'badge-danger' },
}

const filtered = computed(() => {
  const q = query.value.trim().toLowerCase()
  return items.value.filter(it => {
    if (category.value !== 'all' && it.category !== category.value) return false
    if (!q) return true
    return (
      it.title.toLowerCase().includes(q) ||
      it.summary.toLowerCase().includes(q) ||
      (it.models || []).some(m => m.toLowerCase().includes(q)) ||
      (it.highlights || []).some(h => h.toLowerCase().includes(q))
    )
  })
})

async function copyModel(m) {
  try {
    await navigator.clipboard.writeText(m)
    emit('toast', tr('已复制模型名 {0}', [m]))
  } catch {}
}

onMounted(async () => {
  items.value = await portalApi.listChangelog()
})
</script>

<template>
  <div class="cl-wrap">
    <div class="page-head">
      <div>
        <h1>{{ tr('发布历史与变更日志') }}</h1>
        <p>{{ tr('实时同步 Zooway 新模型上架、OpenAI / Anthropic / Gemini 协议支持演进、刊例价调整与模型下线迁移公告。') }}</p>
      </div>
      <div class="cl-search">
        <Search :size="14" class="cl-search-ic" />
        <input v-model="query" class="input cl-search-in" :placeholder="tr('搜索模型名、协议或版本变更…')" />
      </div>
    </div>

    <div style="margin-bottom: 18px">
      <div class="tabs" style="margin: 0">
        <button type="button" class="tab-btn" :class="{ active: category === 'all' }" @click="category = 'all'">{{ tr('全部记录 ({0})', [items.length]) }}</button>
        <button type="button" class="tab-btn" :class="{ active: category === 'protocol' }" @click="category = 'protocol'">{{ tr('协议与入口') }}</button>
        <button type="button" class="tab-btn" :class="{ active: category === 'model' }" @click="category = 'model'">{{ tr('新模型上架') }}</button>
        <button type="button" class="tab-btn" :class="{ active: category === 'feature' }" @click="category = 'feature'">{{ tr('网关能力') }}</button>
        <button type="button" class="tab-btn" :class="{ active: category === 'pricing' }" @click="category = 'pricing'">{{ tr('价格调整') }}</button>
        <button type="button" class="tab-btn" :class="{ active: category === 'deprecation' }" @click="category = 'deprecation'">{{ tr('下线预告') }}</button>
      </div>
    </div>

    <div v-if="!filtered.length" class="card empty-state" style="padding: 54px 20px"> {{ tr('暂无匹配的发布历史记录') }} </div>

    <div v-else class="timeline">
      <article v-for="rel in filtered" :key="rel.id" class="tl-row">
        <div class="tl-rail">
          <div class="tl-date num">
            <Calendar :size="12" style="vertical-align: -1px; margin-right: 4px" />{{ rel.date }}
          </div>
          <div class="tl-ver mono">{{ rel.version }}</div>
        </div>

        <div class="card tl-card">
          <div class="tl-head">
            <span class="badge" :class="catMeta[rel.category]?.cls || ''">{{ catMeta[rel.category]?.label || rel.category }}</span>
            <h2>{{ rel.title }}</h2>
          </div>

          <p class="tl-sum">{{ rel.summary }}</p>

          <div v-if="rel.models?.length" class="tl-models">
            <span class="tl-models-label"><Tag :size="12" /> {{ tr('涉及模型：') }}</span>
            <button
              v-for="m in rel.models"
              :key="m"
              type="button"
              class="model-pill mono"
              :title="tr('点击前往 Playground 试调此模型')"
              @click="emit('open-playground', { publicModel: m })"
            >
              <span>{{ m }}</span>
              <Play :size="10" />
            </button>
          </div>

          <ul v-if="rel.highlights?.length" class="tl-list">
            <li v-for="(h, i) in rel.highlights" :key="i">
              <CheckCircle2 :size="14" class="tl-ic" />
              <span>{{ h }}</span>
            </li>
          </ul>

          <div v-if="rel.migrationNote" class="alert alert-warn" style="margin: 12px 0 0; display: flex; align-items: flex-start; gap: 8px">
            <AlertTriangle :size="15" style="flex-shrink: 0; margin-top: 2px" />
            <span><strong>{{ tr('迁移指引：') }}</strong> {{ rel.migrationNote }}</span>
          </div>
        </div>
      </article>
    </div>
  </div>
</template>

<style scoped>
.cl-wrap { max-width: 1120px; }
.cl-search { position: relative; display: inline-flex; align-items: center; width: min(290px, 100%); }
.cl-search-ic { position: absolute; left: 10px; color: var(--text-muted); pointer-events: none; }
.cl-search-in { padding-left: 30px; width: 100%; }

.timeline { display: flex; flex-direction: column; gap: 16px; }
.tl-row {
  display: grid;
  grid-template-columns: 146px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}
.tl-rail {
  padding-top: 14px;
  text-align: right;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.tl-date { font-size: 13px; font-weight: 600; color: var(--text); }
.tl-ver { font-size: 11.5px; color: var(--text-muted); }

.tl-card { padding: 18px 20px; }
.tl-head { display: flex; align-items: center; gap: 9px; flex-wrap: wrap; margin-bottom: 8px; }
.tl-head h2 { margin: 0; font-size: 15.5px; font-weight: 650; letter-spacing: -0.015em; color: var(--text); }
.tl-sum { margin: 0 0 12px; font-size: 13px; color: var(--text-secondary); line-height: 1.6; }

.tl-models { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 12px; }
.tl-models-label { display: inline-flex; align-items: center; gap: 4px; font-size: 12px; color: var(--text-muted); }
.model-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 8px;
  border-radius: 6px;
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  color: var(--text);
  font-size: 11.5px;
  cursor: pointer;
}
.model-pill:hover { border-color: var(--accent); color: var(--accent); }

.tl-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 7px; }
.tl-list li { display: flex; align-items: flex-start; gap: 8px; font-size: 13px; color: var(--text-secondary); line-height: 1.55; }
.tl-ic { color: var(--accent); flex-shrink: 0; margin-top: 3px; }

@media (max-width: 760px) {
  .tl-row { grid-template-columns: 1fr; gap: 6px; }
  .tl-rail { text-align: left; flex-direction: row; align-items: center; gap: 10px; padding-top: 0; }
}
</style>
