<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import { Save, X } from 'lucide-vue-next'
import { tr } from '../../i18n/index.js'
import { controlApi, hasAnyPerm, hasPerm } from '../../api/client.js'
import CatalogPicker from './CatalogPicker.vue'
import { containsModelSecret } from './catalogOptions.js'
import { publicationPage } from './routingChoices.js'

const props = defineProps({ team: { type: Object, required: true } })
const emit = defineEmits(['updated', 'toast'])
const canBrowse = computed(() => hasAnyPerm(['catalog', 'audit']))
const vendorId = ref('')
const onlySelected = ref(false)
const explicit = ref([...(props.team.models || [])])
const selectedItems = computed(() => explicit.value.map(id => ({ id })))
const effective = computed(() => props.team.effectiveModels)
const pasteOpen = ref(false)
const text = ref('')
const unmatched = ref([])
const busy = ref(false)
const error = ref('')
let disposed = false
onBeforeUnmount(() => { disposed = true })

function vendors(params) {
  return controlApi.listCatalog('vendors', params)
}

function publications(params) {
  return publicationPage(vendorId.value ? { ...params, vendorId: vendorId.value } : params)
}

function removeGrant(id) {
  explicit.value = explicit.value.filter(name => name !== id)
}

function parseNames(input) {
  return [...new Set(input.replaceAll('，', ',').replaceAll('\n', ',').replaceAll('\r', ',')
    .split(',').map(name => name.trim()).filter(Boolean))]
}

async function checkNames() {
  if (busy.value || !hasPerm('accounts')) return
  const existing = new Set(explicit.value)
  const names = parseNames(text.value).filter(name => !existing.has(name))
  if (names.some(containsModelSecret)) {
    text.value = names.filter(name => !containsModelSecret(name)).join('\n')
    error.value = tr('请勿输入完整 API Key。')
    unmatched.value = []
    return
  }
  error.value = ''
  busy.value = true
  try {
    const missing = []
    // Check exact publication names, including aliases. Bound simultaneous requests for large pastes.
    for (let i = 0; i < names.length; i += 6) {
      if (disposed || !hasPerm('accounts')) return
      const batch = names.slice(i, i + 6)
      const matches = await Promise.all(batch.map(name => {
        if (name.length > 256 || name.split('/').some(s => !s || s === '.' || s === '..')) return null
        return canBrowse.value ? controlApi.catalogChoice('publications', name) : { publicModel: name }
      }))
      matches.forEach((entry, index) => {
        if (entry) existing.add(entry.publicModel)
        else missing.push(batch[index])
      })
    }
    if (disposed) return
    explicit.value = [...existing]
    unmatched.value = missing
    text.value = missing.join('\n')
    pasteOpen.value = missing.length > 0
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}

async function saveModels() {
  if (busy.value || !hasPerm('accounts') || text.value.trim()) return
  const id = props.team.id
  const models = [...explicit.value]
  if (!models.length && props.team.models?.length && !window.confirm(tr('确认清空该团队的全部单独授权？'))) return
  busy.value = true
  error.value = ''
  let saved = false
  try {
    await controlApi.setTeamModels(id, models)
    saved = true
    const detail = await controlApi.getTeam(id)
    if (disposed) return
    explicit.value = [...detail.models]
    emit('updated', id, detail.models, detail.effectiveModels)
    emit('toast', tr('团队显式模型授权已更新'))
  } catch (e) {
    if (disposed) return
    if (saved) emit('updated', id, models, undefined)
    error.value = saved ? tr('授权变更已提交，回读失败，请重新查询准入状态。{0}', e.message) : e.message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="card-body grant-editor">
    <div class="grant-controls">
      <CatalogPicker v-if="canBrowse" v-model="vendorId" :label="tr('模型厂商')" :empty-label="tr('全部厂商')"
        :disabled="busy || onlySelected" :load-page="vendors" />
      <CatalogPicker :key="onlySelected ? 'selected' : vendorId" v-model="explicit" :label="tr('选择授权模型')"
        :items="selectedItems" :load-page="canBrowse && !onlySelected ? publications : undefined" :disabled="busy" />
      <label v-if="canBrowse" class="inline-check">
        <input v-model="onlySelected" type="checkbox" :disabled="busy" /> {{ tr('仅看已选') }}
      </label>
      <button type="button" class="btn" :disabled="busy" :aria-expanded="pasteOpen || !!text.trim()" @click="pasteOpen = !pasteOpen">{{ tr('批量粘贴') }}</button>
      <button class="btn btn-primary" type="button" :disabled="busy || !hasPerm('accounts') || !!text.trim()" @click="saveModels">
        <Save :size="14" :stroke-width="1.8" /> <span>{{ tr('保存授权') }}</span>
      </button>
    </div>
    <div v-if="!canBrowse" class="sub">{{ tr('无模型浏览权限。请粘贴准确的公开模型名，保存前无法核对发布状态。') }}</div>
    <div v-if="pasteOpen || text.trim()" class="paste-models">
      <textarea v-model="text" rows="3" class="input mono" :disabled="busy" :aria-label="tr('批量粘贴')"
        :placeholder="tr('每行一个公开模型名，也可用逗号分隔。')" @input="unmatched = []"></textarea>
      <div class="grant-controls">
        <button type="button" class="btn btn-sm" :disabled="busy || !text.trim()" @click="checkNames">{{ tr('加入已选') }}</button>
        <button type="button" class="btn btn-sm" :disabled="busy" @click="text = ''; unmatched = []; pasteOpen = false">{{ tr('取消') }}</button>
        <span v-if="unmatched.length" class="sub" role="alert">{{ tr('有 {0} 项未匹配，已保留在输入框中。其余项已选中。', unmatched.length) }}</span>
      </div>
    </div>
    <div v-if="error" role="alert" class="alert alert-warn">{{ error }}</div>
    <div v-if="explicit.length" class="grant-list">
      <button v-for="name in explicit" :key="name" type="button" class="badge badge-remove mono" :disabled="busy"
        :aria-label="tr('移除 {0}', name)" @click="removeGrant(name)"><span>{{ name }}</span><X :size="12" /></button>
    </div>
    <div class="grant-effective">
      <strong>{{ tr('当前生效的模型') }}</strong>
      <span v-if="effective" class="badge num">{{ effective.length }}</span>
      <span v-if="team.pricingGroup" class="badge">{{ team.pricingGroup }}</span>
      <p class="sub">{{ tr('仅显示已保存的结果。客户组和合同标签限制可用范围，不会自动添加模型。未上架或没有可用接入点的模型不会生效。') }}</p>
      <div v-if="effective?.length" class="grant-list">
        <span v-for="name in effective" :key="name" class="badge badge-ok mono">{{ name }}</span>
      </div>
      <span v-else-if="!effective" class="sub">{{ tr('暂时无法取得生效清单。') }}</span>
    </div>
  </div>
</template>

<style scoped>
.grant-editor, .paste-models { display: grid; grid-template-columns: minmax(0, 1fr); gap: 10px; }
.grant-controls, .grant-list { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.grant-controls > :deep(.catalog-picker) { flex: 1 1 162px; min-width: 0; }
.grant-controls .btn, .inline-check { flex: none; white-space: nowrap; }
.grant-list { gap: 6px; max-height: 150px; overflow-y: auto; }
.grant-list .badge { max-width: 100%; white-space: normal; overflow-wrap: anywhere; text-align: left; }
.grant-effective { border-top: 1px solid var(--border); padding-top: 10px; font-size: 13px; }
.grant-effective .badge { margin-left: 4px; }
.grant-effective .sub { margin: 5px 0; }
</style>
