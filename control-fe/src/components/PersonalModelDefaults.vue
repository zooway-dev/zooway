<script setup>
import { tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowUpRight, Save } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm } from '../api/client.js'
import { ElAlert, ElButton, ElCheckbox, ElInput, ElTable, ElTableColumn, ElTag } from '../utils/ui.js'

const emit = defineEmits(['toast', 'navigate'])
const props = defineProps({ initialModel: String })
const discardReview = ref(false)
let revision = 0
const busy = ref(false)
const loaded = ref(false)
const error = ref('')
const search = ref(props.initialModel || '')
watch(() => props.initialModel, value => { search.value = value || '' })
const rows = ref([])
const saved = ref([])
const selected = ref([])
const changed = computed(() => selected.value.length !== saved.value.length || selected.value.some(id => !saved.value.includes(id)))
const invalid = computed(() => rows.value.filter(r => !r.eligible && selected.value.includes(r.publicModel)))
const filtered = computed(() => {
  const query = search.value.trim().toLowerCase()
  return rows.value.filter(r => r.publicModel.toLowerCase().includes(query))
})

function toggleModel(model, checked) {
  if (checked) {
    if (!selected.value.includes(model)) selected.value = [...selected.value, model]
  } else {
    selected.value = selected.value.filter(id => id !== model)
  }
}

watch(selected, () => { discardReview.value = false }, { deep: true, flush: 'sync' })
watch(() => [adminSession.mode, adminSession.userId, hasPerm('accounts')], () => {
  ++revision
  loaded.value = busy.value = false
  selected.value = []
  saved.value = []
  rows.value = []
  refresh()
}, { flush: 'sync' })
onBeforeUnmount(() => { ++revision })

async function refresh(save = false, discard = false) {
  if (busy.value || !hasPerm('accounts')) return
  if (save && (!loaded.value || !changed.value || invalid.value.length)) return
  if (!save && changed.value && !(discard && discardReview.value)) {
    discardReview.value = true
    return
  }
  discardReview.value = false
  const current = ++revision
  busy.value = true
  error.value = ''
  try {
    const result = save
      ? await controlApi.saveDefaultPersonalModels([...selected.value])
      : await controlApi.getDefaultPersonalModels()
    if (current !== revision) return
    saved.value = result.defaultPersonalModels
    selected.value = [...saved.value]
    const available = new Set(result.candidates.map(r => r.publicModel))
    const removed = saved.value.filter(id => !available.has(id)).map(publicModel => ({ publicModel, eligible: false }))
    rows.value = [...removed, ...result.candidates]
    loaded.value = true
    if (save) emit('toast', tr('注册默认模型已保存'))
  } catch (e) {
    if (current === revision) error.value = e.message || tr('读取或保存注册默认模型失败，请重试。')
  } finally {
    if (current === revision) busy.value = false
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
      <ElButton class="btn btn-primary" native-type="button" :disabled="busy || !loaded || !changed || !!invalid.length" @click="refresh(true)">
        <Save :size="14" aria-hidden="true" /> {{ tr('保存选择') }}
      </ElButton>
    </div>
    <div class="card-body">
      <ElAlert v-if="discardReview" class="defaults-alert" type="warning" :closable="false" show-icon role="alert">
        {{ tr('刷新会丢弃尚未保存的模型选择，继续吗？') }}
        <ElButton native-type="button" class="btn btn-sm" @click="discardReview = false">{{ tr('继续编辑') }}</ElButton>
        <ElButton native-type="button" class="btn btn-sm btn-danger" @click="refresh(false, true)">{{ tr('放弃并刷新') }}</ElButton>
      </ElAlert>
      <ElAlert v-if="error" class="defaults-alert" type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
      <div v-if="loaded" class="defaults-filter">
        <ElInput v-model="search" type="search" :aria-label="tr('搜索公开模型名')" :placeholder="tr('搜索公开模型名')" />
        <strong>{{ tr('已选 {0} 个', selected.length) }}</strong>
        <span class="sub">{{ tr('可以留空。仅可选择已发布、有可用接入点且无群组或合同标签限制的模型。') }}</span>
      </div>
      <ElAlert v-if="invalid.length" class="defaults-alert" type="warning" :closable="false" show-icon role="alert">
        {{ tr('请先取消已失效的选择再保存。{0}', invalid.map(row => row.publicModel).join(tr('、'))) }}
      </ElAlert>
      <div v-if="busy" role="status" class="sub">{{ tr('正在更新默认模型…') }}</div>
      <div v-if="loaded" class="table-wrap">
        <ElTable class="zw-table" table-layout="auto" :data="filtered" row-key="publicModel">
          <ElTableColumn :label="tr('公开模型名')" min-width="200">
            <template #default="{ row }">
                <ElCheckbox
                  class="defaults-choice"
                  :model-value="selected.includes(row.publicModel)"
                  :disabled="busy || (!row.eligible && !selected.includes(row.publicModel))"
                  @update:model-value="toggleModel(row.publicModel, $event)"
                >
                  <span class="mono">{{ row.publicModel }}</span>
                </ElCheckbox>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('发布状态')" min-width="110">
            <template #default="{ row }">{{ row.published ? tr('已发布') : tr('未发布') }}</template>
          </ElTableColumn>
          <ElTableColumn :label="tr('个人团队授权')" min-width="150">
            <template #default="{ row }"><ElTag :type="row.eligible ? 'success' : 'info'" effect="light" size="small">{{ row.eligible ? tr('可授权') : tr('不可授权') }}</ElTag></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('当前定价')" min-width="150">
            <template #default="{ row }"><ElTag :type="row.priced ? 'primary' : 'warning'" effect="light" size="small">{{ row.priced ? tr('已配置定价策略') : tr('无生效定价策略') }}</ElTag></template>
          </ElTableColumn>
          <template #empty>
              {{ search ? tr('没有匹配的模型。') : tr('请先在「模型与渠道」中发布模型。') }}
              <ElButton v-if="!search && hasPerm('catalog')" class="btn btn-sm" native-type="button" @click="hasPerm('catalog') && emit('navigate', 'catalog')">
                {{ tr('管理模型') }} <ArrowUpRight :size="14" aria-hidden="true" />
              </ElButton>
          </template>
        </ElTable>
      </div>
      <p v-if="loaded" class="sub">{{ tr('授权后仍需匹配到有效报价才能预付调用。请核对定价策略和渠道价格。') }}</p>
    </div>
  </section>
</template>

<style scoped>
.defaults-alert { margin-bottom: var(--space-3); }
.defaults-filter { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; margin-bottom: var(--space-4); }
.defaults-filter .el-input { width: min(100%, 240px); }
.defaults-choice { min-height: 32px; }
</style>
