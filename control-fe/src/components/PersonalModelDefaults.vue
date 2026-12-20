<script setup>
import { tr } from '../i18n/index.js'
import { computed, onMounted, ref } from 'vue'
import { Save } from 'lucide-vue-next'
import { controlApi } from '../api/client.js'

const emit = defineEmits(['toast'])
const busy = ref(false)
const loaded = ref(false)
const error = ref('')
const search = ref('')
const rows = ref([])
const saved = ref([])
const selected = ref([])
const changed = computed(() => selected.value.length !== saved.value.length || selected.value.some(id => !saved.value.includes(id)))
const invalid = computed(() => rows.value.filter(r => !r.eligible && selected.value.includes(r.publicModel)))
const filtered = computed(() => {
  const query = search.value.trim().toLowerCase()
  return rows.value.filter(r => r.publicModel.toLowerCase().includes(query))
})

async function refresh(save = false) {
  if (busy.value) return
  if (save && (!loaded.value || !changed.value || invalid.value.length)) return
  if (!save && changed.value && !window.confirm(tr('刷新会丢弃尚未保存的模型选择，继续吗？'))) return
  busy.value = true
  error.value = ''
  try {
    const result = save
      ? await controlApi.saveDefaultPersonalModels([...selected.value])
      : await controlApi.getDefaultPersonalModels()
    saved.value = result.defaultPersonalModels
    selected.value = [...saved.value]
    const available = new Set(result.candidates.map(r => r.publicModel))
    const removed = saved.value.filter(id => !available.has(id)).map(publicModel => ({ publicModel, eligible: false }))
    rows.value = [...removed, ...result.candidates]
    loaded.value = true
    if (save) emit('toast', tr('注册默认模型已保存'))
  } catch (e) {
    error.value = e.message || tr('读取或保存注册默认模型失败，请重试。')
  } finally {
    busy.value = false
  }
}

defineExpose({ refresh })
onMounted(() => refresh())
</script>

<template>
  <section class="card">
    <div class="card-header">
      <div>
        <h2>{{ tr('新注册个人团队的默认模型') }}</h2>
        <div class="sub">{{ tr('仅在邮箱注册或首次社交登录创建个人团队时授权。已有团队、企业合同和诊断团队不变。') }}</div>
      </div>
      <button class="btn btn-primary" type="button" :disabled="busy || !loaded || !changed || !!invalid.length" @click="refresh(true)">
        <Save :size="14" aria-hidden="true" /> {{ tr('保存选择') }}
      </button>
    </div>
    <div class="card-body">
      <div v-if="error" class="alert alert-danger" role="alert">{{ error }}</div>
      <div v-if="loaded" class="defaults-filter">
        <input v-model="search" type="search" class="input" :aria-label="tr('搜索公开模型名')" :placeholder="tr('搜索公开模型名')" />
        <strong>{{ tr('已选 {0} 个', selected.length) }}</strong>
        <span class="sub">{{ tr('可以留空。仅可选择已发布、有可用接入点且无群组或合同标签限制的模型。') }}</span>
      </div>
      <div v-if="invalid.length" class="alert alert-warn" role="alert">
        {{ tr('请先取消已失效的选择再保存。{0}', invalid.map(row => row.publicModel).join(tr('、'))) }}
      </div>
      <div v-if="busy" role="status" class="sub">{{ tr('正在更新默认模型…') }}</div>
      <div v-if="loaded" class="table-wrap">
        <table class="data-table">
          <thead><tr><th>{{ tr('公开模型名') }}</th><th>{{ tr('发布状态') }}</th><th>{{ tr('个人团队授权') }}</th><th>{{ tr('当前定价') }}</th></tr></thead>
          <tbody>
            <tr v-for="row in filtered" :key="row.publicModel">
              <td>
                <label class="defaults-choice">
                  <input v-model="selected" type="checkbox" :value="row.publicModel" :disabled="busy || (!row.eligible && !selected.includes(row.publicModel))" />
                  <span class="mono">{{ row.publicModel }}</span>
                </label>
              </td>
              <td>{{ row.published ? tr('已发布') : tr('未发布') }}</td>
              <td><span class="badge" :class="row.eligible ? 'badge-ok' : ''">{{ row.eligible ? tr('可授权') : tr('不可授权') }}</span></td>
              <td><span class="badge" :class="row.priced ? 'badge-info' : 'badge-warn'">{{ row.priced ? tr('已配置定价策略') : tr('无生效定价策略') }}</span></td>
            </tr>
            <tr v-if="!filtered.length"><td colspan="4" class="empty-state">{{ search ? tr('没有匹配的模型。') : tr('请先在「模型与渠道」中发布模型。') }}</td></tr>
          </tbody>
        </table>
      </div>
      <p v-if="loaded" class="sub">{{ tr('授权后仍需匹配到有效报价才能预付调用。请核对定价策略和渠道价格。') }}</p>
    </div>
  </section>
</template>

<style scoped>
.defaults-filter, .defaults-choice { display: flex; align-items: center; gap: 8px; }
.defaults-filter { flex-wrap: wrap; margin-bottom: 12px; }
.defaults-filter input { width: min(100%, 240px); }
.defaults-choice { min-height: 32px; }
</style>
