<script setup>
import { ElAlert, ElButton, ElInput, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import { tr } from '../i18n/index.js'
import { computed, onMounted, ref } from 'vue'
import { Calendar, CheckCircle2, Copy, Play, Search, Sparkles, Tag } from 'lucide-vue-next'
import { portalApi } from '../api/client.js'

const emit = defineEmits(['toast', 'navigate', 'open-playground'])

const items = ref([])
const category = ref('all')
const query = ref('')

const catMeta = {
  protocol: { get label() { return tr('协议与入口') }, cls: 'primary' },
  model: { get label() { return tr('新模型上架') }, cls: 'success' },
  feature: { get label() { return tr('网关能力') }, cls: 'info' },
  pricing: { get label() { return tr('价格调整') }, cls: 'warning' },
  deprecation: { get label() { return tr('下线预告') }, cls: 'danger' },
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
        <ElInput v-model="query" :prefix-icon="Search" clearable :placeholder="tr('搜索模型名、协议或版本变更…')" />
      </div>
    </div>

    <div class="u-mb-5">
      <div class="tabs u-m-0">
        <ElButton link class="tab-btn" :class="{ active: category === 'all' }" @click="category = 'all'">{{ tr('全部记录 ({0})', [items.length]) }}</ElButton>
        <ElButton link class="tab-btn" :class="{ active: category === 'protocol' }" @click="category = 'protocol'">{{ tr('协议与入口') }}</ElButton>
        <ElButton link class="tab-btn" :class="{ active: category === 'model' }" @click="category = 'model'">{{ tr('新模型上架') }}</ElButton>
        <ElButton link class="tab-btn" :class="{ active: category === 'feature' }" @click="category = 'feature'">{{ tr('网关能力') }}</ElButton>
        <ElButton link class="tab-btn" :class="{ active: category === 'pricing' }" @click="category = 'pricing'">{{ tr('价格调整') }}</ElButton>
        <ElButton link class="tab-btn" :class="{ active: category === 'deprecation' }" @click="category = 'deprecation'">{{ tr('下线预告') }}</ElButton>
      </div>
    </div>

    <div v-if="!filtered.length" class="card empty-state u-empty-list"> {{ tr('暂无匹配的发布历史记录') }} </div>

    <div v-else class="timeline">
      <article v-for="rel in filtered" :key="rel.id" class="tl-row">
        <div class="tl-rail">
          <div class="tl-date num">
            <Calendar :size="12" class="u-align-icon u-mr-2" />{{ rel.date }}
          </div>
          <div class="tl-ver mono">{{ rel.version }}</div>
        </div>

        <div class="card tl-card">
          <div class="tl-head">
            <ElTag size="small" :type="catMeta[rel.category]?.cls || 'info'">{{ catMeta[rel.category]?.label || rel.category }}</ElTag>
            <h2>{{ rel.title }}</h2>
          </div>

          <p class="tl-sum">{{ rel.summary }}</p>

          <div v-if="rel.models?.length" class="tl-models">
            <span class="tl-models-label"><Tag :size="12" /> {{ tr('涉及模型：') }}</span>
            <ElTooltip v-for="m in rel.models" :key="m" :content="tr('点击前往 Playground 试调此模型')">
              <ElButton
                link class="model-pill mono"
              @click="emit('open-playground', { publicModel: m })">
                <span>{{ m }}</span>
                <Play :size="10" />
              </ElButton>
            </ElTooltip>
          </div>

          <ul v-if="rel.highlights?.length" class="tl-list">
            <li v-for="(h, i) in rel.highlights" :key="i">
              <CheckCircle2 :size="14" class="tl-ic" />
              <span>{{ h }}</span>
            </li>
          </ul>

          <ElAlert :closable="false" show-icon type="warning" v-if="rel.migrationNote"
            class="u-mt-4">
            <span><strong>{{ tr('迁移指引：') }}</strong> {{ rel.migrationNote }}</span>
          </ElAlert>
        </div>
      </article>
    </div>
  </div>
</template>

<style scoped>
.cl-wrap { max-width: 1120px; }
.cl-search { position: relative; display: inline-flex; align-items: center; width: min(290px, 100%); }

.timeline { display: flex; flex-direction: column; gap: var(--space-5); }
.tl-row {
  display: grid;
  grid-template-columns: 146px minmax(0, 1fr);
  gap: var(--space-5);
  align-items: start;
}
.tl-rail {
  padding-top: var(--space-5);
  text-align: right;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}
.tl-date { font-size: var(--font-size-13); font-weight: var(--weight-semibold); color: var(--text); }
.tl-ver { font-size: var(--font-size-12); color: var(--text-muted); }

.tl-card { padding: var(--space-5); }
.tl-head { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; margin-bottom: var(--space-3); }
.tl-head h2 { margin: 0; font-size: var(--font-size-16); font-weight: var(--weight-semibold); letter-spacing: -0.015em; color: var(--text); }
.tl-sum { margin: 0 0 var(--space-4); font-size: var(--font-size-13); color: var(--text-secondary); line-height: 1.6; }

.tl-models { display: flex; align-items: center; gap: var(--space-2); flex-wrap: wrap; margin-bottom: var(--space-4); }
.tl-models-label { display: inline-flex; align-items: center; gap: var(--space-2); font-size: var(--font-size-12); color: var(--text-muted); }
.model-pill {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-1) var(--space-3);
  border-radius: var(--radius-sm);
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  color: var(--text);
  font-size: var(--font-size-12);
  cursor: pointer;
}
.model-pill:hover { border-color: var(--accent); color: var(--accent-soft-text); }

.tl-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: var(--space-3); }
.tl-list li { display: flex; align-items: flex-start; gap: var(--space-3); font-size: var(--font-size-13); color: var(--text-secondary); line-height: 1.55; }
.tl-ic { color: var(--accent-soft-text); flex-shrink: 0; margin-top: var(--space-1); }

@media (width < 840px) {
  .tl-row { grid-template-columns: 1fr; gap: var(--space-2); }
  .tl-rail { text-align: left; flex-direction: row; align-items: center; gap: var(--space-3); padding-top: 0; }
}
</style>
