<script setup>
import { tr } from '../../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, reactive, ref, useId, watch } from 'vue'
import { ArrowUpRight, ChevronLeft, Compass, Layers, RefreshCw, Search, X } from 'lucide-vue-next'
import { controlApi, hasPerm } from '../../api/client.js'
import { buildDiscoveredModelsImportDraft, buildMultiKeyChannelImportItems } from '../../utils/format.js'
import { ElTable, ElTableColumn, ElButton, ElAlert, ElCheckbox, ElInput, ElSwitch, ElTag } from '../../utils/ui.js'
import { allProtocols, toggleArrayItem } from './catalogOptions.js'
import { importReport } from './importReport.js'
import CatalogPicker from './CatalogPicker.vue'

const { active, loadCounts, host, discovering, fromEditor, providerDraft } = defineProps({
  active: Boolean, loadCounts: Function, host: Object, discovering: Boolean, fromEditor: Boolean, providerDraft: Boolean,
})
const emit = defineEmits(['toast', 'show-import', 'create', 'close'])
const canManage = computed(() => hasPerm('catalog'))
const enabledSwitchId = useId()
const importBusy = ref(false)
const importJsonText = ref('')
const importDisabled = computed(() => importBusy.value || !canManage.value || !importJsonText.value.trim())
// Include incomplete and escaped pasted credentials, even when JSON parsing fails.
const importJsonHasSecrets = computed(() => {
  const text = importJsonText.value
  if (text.includes('managedApiKey')) return true
  if (!text.includes('\\u')) return false
  try {
    return JSON.stringify(JSON.parse(text)).includes('managedApiKey')
  } catch {
    return true
  }
})
let choicesRevision = 0
let discoveryRevision = 0
let disposed = false
let draftRevision = 0
const importResult = ref(null)
const importSummary = computed(() => {
  const report = importResult.value
  if (!report) return ''
  if (report.state === 'unconfirmed') return tr('结果不完整或不一致，请核实后再试。')
  if (report.state === 'failed') return report.dryRun ? tr('预检未通过，整批未生效。') : tr('导入失败，整批未生效。')
  return report.dryRun
    ? tr('预检通过，共 {0} 条。尚未导入。', report.items.length)
    : tr('已成功导入 {0} 条。', report.items.length)
})

const multiKeyOpen = ref(true)
const multiKeyForm = reactive({
  providerId: '',
  modelId: '',
  upstreamModel: '',
  nameTemplate: '',
  startIndex: 1,
  protocols: ['openai-chat'],
  enabled: true,
  profile: '',
  keysText: '',
})
const multiKeyCount = computed(() =>
  String(multiKeyForm.keysText || '').split('\n').map(l => l.trim()).filter(Boolean).length,
)

// Provider Upstream Model Discovery Modal
const searchInput = ref(null)
const replacement = ref(null)
const existingCount = computed(() => {
  if (!importJsonText.value.trim() || importJsonHasSecrets.value) return null
  try {
    const value = JSON.parse(importJsonText.value)
    return Array.isArray(value) ? value.length : value?.items?.length
  } catch {
    return null
  }
})
const discoverProvider = ref(null)
const discoverLoading = ref(false)
const discoverResult = ref(null)
const discoverSearch = ref('')
const discoverSelectedIds = ref([])
const discoverFallbackModelId = ref('')
const discoverProtocols = ref(['openai-chat'])

const filteredDiscoveredModels = computed(() => {
  const list = discoverResult.value?.models || []
  const q = discoverSearch.value.trim().toLowerCase()
  if (!q) return list
  return list.filter(m =>
    String(m.id || '').toLowerCase().includes(q)
    || String(m.owned_by || '').toLowerCase().includes(q),
  )
})

watch([importJsonText, multiKeyForm], () => {
  draftRevision++
  importResult.value = null
}, { flush: 'sync' })

function clearImportSecrets() {
  multiKeyForm.keysText = ''
  if (importJsonHasSecrets.value) {
    importJsonText.value = ''
  }
}

const selectedProviders = ref([])
const selectedModels = ref([])
const fallbackModels = ref([])
const findProviders = filters => controlApi.listCatalog('providers', filters)
const findModels = filters => controlApi.listCatalog('models', filters)

// Refresh just the selected labels. Opening a picker uses server-side search and paging.
async function loadImportChoices() {
  if (!canManage.value) return
  const current = ++choicesRevision
  async function refresh(kind, id, target) {
    if (!id) return
    const choice = await controlApi.catalogChoice(kind, id)
    if (current === choicesRevision) target.value = choice ? [choice] : []
  }
  try {
    await Promise.all([
      refresh('providers', multiKeyForm.providerId, selectedProviders),
      refresh('models', multiKeyForm.modelId, selectedModels),
    ])
  } catch {
    if (current === choicesRevision) emit('toast', tr('选项刷新失败，已保留所选 ID。'), 'warn')
  }
}

function createChoice(kind, fallback = false) {
  if (!canManage.value || importBusy.value) return
  const current = discoveryRevision
  const provider = discoverProvider.value?.id
  emit('create', kind, choice => {
    if (disposed || !canManage.value) return
    if (fallback) {
      if (current !== discoveryRevision || !provider || discoverProvider.value?.id !== provider) return
      fallbackModels.value = [choice]
      discoverFallbackModelId.value = choice.id
      return
    }
    if (!active) return
    choicesRevision++
    if (kind === 'providers') {
      selectedProviders.value = [choice]
      multiKeyForm.providerId = choice.id
    } else {
      selectedModels.value = [choice]
      multiKeyForm.modelId = choice.id
    }
  }, fallback)
}

function generateMultiKeyImportJson() {
  if (importBusy.value || !canManage.value) return
  try {
    const items = buildMultiKeyChannelImportItems(multiKeyForm)
    importJsonText.value = JSON.stringify(items, null, 2)
    multiKeyForm.keysText = ''
    emit('toast', tr('已生成 {0} 条草稿。草稿仍含密钥，请勿分享。', items.length), 'warn')
  } catch (e) {
    emit('toast', e.message, 'warn')
  }
}

async function submitImport(items, dryRun, clearSubmitted) {
  if (items.length < 1 || items.length > 200) {
    emit('toast', tr('每次请导入 1 到 200 条。'), 'warn')
    return
  }
  importBusy.value = true
  importResult.value = null
  if (!dryRun) clearSubmitted()
  const current = draftRevision
  try {
    const result = await controlApi.importChannels({ dryRun, items })
    if (disposed || !canManage.value || current !== draftRevision) return
    const report = importReport(dryRun, items, result)
    importResult.value = report
    emit('toast', importSummary.value, report.state === 'applied' || report.state === 'prechecked' ? 'ok' : 'warn')
    if (report.state !== 'applied') return
    try {
      if (await loadCounts(['providers', 'endpoints']) !== false) return
    } catch {
      // Refresh cannot change the outcome of an already committed import.
    }
    if (!disposed && canManage.value && current === draftRevision) {
      emit('toast', tr('已保存，但列表刷新失败，请稍后手动刷新。'), 'warn')
    }
  } catch {
    if (disposed || !canManage.value || current !== draftRevision) return
    emit('toast', dryRun ? tr('预检请求失败，请重试。') : tr('无法确认导入结果，请先核实接入点和供应商再重试。'), 'danger')
  } finally {
    importBusy.value = false
  }
}

function runMultiKeyDirectImport(dryRun) {
  if (importBusy.value || !canManage.value) return
  try {
    return submitImport(buildMultiKeyChannelImportItems(multiKeyForm), dryRun, () => { multiKeyForm.keysText = '' })
  } catch (e) {
    emit('toast', e.message, 'warn')
  }
}

function runImport(dryRun) {
  if (importDisabled.value) return
  let parsed
  try {
    parsed = JSON.parse(importJsonText.value)
  } catch {
    // JSON.parse error messages can include fragments of the pasted key.
    emit('toast', tr('导入 JSON 格式无效，请检查后重试。'), 'warn')
    return
  }
  const items = Array.isArray(parsed) ? parsed : parsed?.items
  if (!Array.isArray(items)) {
    emit('toast', tr('导入 JSON 必须是条目数组或包含 items 数组的对象'), 'warn')
    return
  }
  return submitImport(items, dryRun, () => {
    if (importJsonHasSecrets.value) importJsonText.value = ''
  })
}

function openDiscoverModels(provider) {
  if (!provider?.id || !canManage.value) return
  discoverLoading.value = false
  discoverProvider.value = { id: provider.id }
  discoverResult.value = null
  discoverSearch.value = ''
  discoverSelectedIds.value = []
  discoverProtocols.value = ['openai-chat']
  discoverFallbackModelId.value = ''
  fallbackModels.value = []
  replacement.value = null
  nextTick(() => (searchInput.value?.input || searchInput.value)?.focus?.())
  return executeDiscoverModels()
}

async function executeDiscoverModels() {
  if (!discoverProvider.value?.id || discoverLoading.value || !hasPerm('catalog')) return
  const current = ++discoveryRevision
  discoverLoading.value = true
  try {
    const result = await controlApi.discoverProviderModels(discoverProvider.value.id)
    if (current !== discoveryRevision || !canManage.value) return
    if (result?.providerId && result.providerId !== discoverProvider.value.id) throw new Error(tr('配置已变化，请刷新后重新确认。'))
    const ids = new Set(result?.ok ? result.models?.map(item => item.id) : [])
    discoverSelectedIds.value = discoverSelectedIds.value.filter(id => ids.has(id))
    discoverResult.value = result
  } catch (e) {
    if (current !== discoveryRevision) return
    discoverSelectedIds.value = []
    discoverResult.value = {
      providerId: discoverProvider.value.id,
      ok: false,
      httpStatus: e.httpStatus || e.status || null,
      message: e.message || tr('上游模型发现调用失败'),
      models: [],
    }
  } finally {
    if (current === discoveryRevision) discoverLoading.value = false
  }
}

function resetDiscovery() {
  if (replacement.value) {
    replacement.value = null
    return false
  }
  discoveryRevision++
  exporting.value = false
  discoverLoading.value = false
  discoverResult.value = null
  discoverProvider.value = null
  discoverSelectedIds.value = []
  discoverSearch.value = ''
  fallbackModels.value = []
  discoverFallbackModelId.value = ''
  return true
}

function toggleDiscoverModel(id) {
  const idx = discoverSelectedIds.value.indexOf(id)
  if (idx >= 0) discoverSelectedIds.value.splice(idx, 1)
  else discoverSelectedIds.value.push(id)
}

function selectAllFilteredDiscovered() {
  const next = new Set(discoverSelectedIds.value)
  for (const m of filteredDiscoveredModels.value) next.add(m.id)
  discoverSelectedIds.value = Array.from(next)
}

function formatUnixCreated(sec) {
  const n = Number(sec)
  if (!Number.isFinite(n) || n <= 0) return '—'
  const d = new Date(n * 1000)
  if (Number.isNaN(d.getTime())) return '—'
  return d.toISOString().slice(0, 10)
}

const exporting = ref(false)
async function exportDiscoveredToImport() {
  if (!discoverProvider.value?.id || !canManage.value || discoverLoading.value || exporting.value) return
  const current = discoveryRevision
  exporting.value = true
  try {
    // Only drafting needs a complete ID/code match. A page of options could replace a real match with the fallback.
    const models = await controlApi.listCatalog('models')
    if (current !== discoveryRevision || !canManage.value || !discoverProvider.value) return
    if (!Array.isArray(models)) throw new Error(tr('无法核对本地型号，请重试。'))
    const selected = discoverResult.value.models.filter(m => discoverSelectedIds.value.includes(m.id))
    const items = buildDiscoveredModelsImportDraft({
      providerId: discoverProvider.value.id,
      selectedModels: selected,
      existingModels: models,
      fallbackModelId: discoverFallbackModelId.value,
      protocols: discoverProtocols.value,
    })
    if (providerDraft || importJsonText.value.trim()) {
      replacement.value = items
      return
    }
    acceptDraft(items)
  } catch (e) {
    if (current === discoveryRevision) emit('toast', e.message, 'warn')
  } finally {
    if (current === discoveryRevision) exporting.value = false
  }
}

function acceptDraft(items) {
  if (!canManage.value || !items?.length || !discoverProvider.value || disposed) return
  replacement.value = null
  importJsonText.value = JSON.stringify(items, null, 2)
  importResult.value = null
  resetDiscovery()
  emit('show-import')
  emit('toast', tr('已生成 {0} 条草稿，请在「批量导入」中预检后确认。', items.length), 'ok')
}

watch(() => active, shown => {
  if (!shown) {
    choicesRevision++
    draftRevision++
    importResult.value = null
    clearImportSecrets()
  }
})
onBeforeUnmount(() => {
  disposed = true
  choicesRevision++
  discoveryRevision++
  clearImportSecrets()
})
defineExpose({ openDiscoverModels, loadImportChoices, resetDiscovery })
</script>

<template>
  <div v-if="active" style="display: flex; flex-direction: column; gap: 16px">
    <!-- Multi-Key Bulk Endpoint Generator -->
    <div v-if="hasPerm('catalog')" class="card">
      <div class="card-header import-header">
        <div>
          <h3 style="display: inline-flex; align-items: center; gap: 6px">
            <Layers :size="15" style="color: var(--accent)" />
            <span>{{ tr('按 API Key 批量创建接入点') }}</span>
          </h3>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">
            {{ tr('选择供应商和底层型号，然后每行粘贴一把 API Key。每把密钥创建一个接入点。') }}
          </div>
        </div>
        <ElButton class="btn btn-sm btn-ghost" :aria-expanded="multiKeyOpen" aria-controls="multi-key-generator" @click="multiKeyOpen = !multiKeyOpen">
          {{ multiKeyOpen ? tr('收起生成器') : tr('展开生成器') }}
        </ElButton>
      </div>
      <div v-if="multiKeyOpen" id="multi-key-generator" class="card-body" style="display: flex; flex-direction: column; gap: 12px">
        <div class="form-grid import-fields" style="--field-label-max: 168px">
          <div class="field">
            <label>{{ tr('目标供应商') }}</label>
            <CatalogPicker v-model="multiKeyForm.providerId" :items="selectedProviders" :load-page="findProviders"
              :label="tr('目标供应商')" create-kind="providers" :disabled="importBusy" @create="createChoice" />
          </div>
          <div class="field">
            <label>{{ tr('模型型号') }}</label>
            <CatalogPicker v-model="multiKeyForm.modelId" :items="selectedModels" :load-page="findModels"
              :label="tr('模型型号')" create-kind="models" :disabled="importBusy" @create="createChoice" />
          </div>
          <div class="field">
            <label>{{ tr('上游模型名') }}</label>
            <ElInput v-model="multiKeyForm.upstreamModel" :readonly="importBusy" class="mono" :placeholder="multiKeyForm.modelId || tr('例如 deepseek-chat')" />
            <span class="field-focus-tip">{{ tr('可选，留空则沿用底层型号') }}</span>
          </div>
          <div class="field">
            <label>{{ tr('接入点 ID 命名模板') }}</label>
            <ElInput v-model="multiKeyForm.nameTemplate" :readonly="importBusy" class="mono" :placeholder="tr('如 primary-pool-{index}')" />
            <span class="field-focus-tip">{{ tr('支持 {index} 占位符，留空按默认规则自动拼接') }}</span>
          </div>
          <div class="field">
            <label>{{ tr('起始序号') }}</label>
            <ElInput v-model.number="multiKeyForm.startIndex" :readonly="importBusy" class="num" type="number" min="1" />
          </div>
          <div class="field">
            <label :for="enabledSwitchId">{{ tr('导入后立即启用接入模型') }}</label>
            <ElSwitch :id="enabledSwitchId" v-model="multiKeyForm.enabled" :disabled="importBusy" :aria-label="tr('导入后立即启用接入模型')" />
          </div>
          <div class="field form-wide">
            <label>{{ tr('开放协议') }}</label>
            <div class="chip-grid">
              <button
                v-for="pr in allProtocols.slice(0, 10)"
                :key="`mk-${pr}`"
                type="button"
                class="chip-toggle mono"
                :class="{ active: multiKeyForm.protocols.includes(pr) }"
                :disabled="importBusy"
                @click="toggleArrayItem(multiKeyForm.protocols, pr)"
              >
                {{ pr }}
              </button>
            </div>
            <span class="field-focus-tip">{{ tr('至少选择 1 项协议') }}</span>
          </div>

          <div class="field form-wide">
            <label for="mk-keys-textarea">{{ tr('上游 API Key') }}</label>
            <ElInput
              id="mk-keys-textarea"
              :readonly="importBusy"
              v-model="multiKeyForm.keysText"
              type="textarea"
              class="mono"
              :rows="4"
              autocomplete="off"
              spellcheck="false"
              :placeholder="tr('如：{0}', 'sk-xxxx-key-1\nsk-xxxx-key-2\nsk-xxxx-key-3')"
            />
            <div><ElTag type="info" effect="light" size="small" class="num">{{ tr('已识别 {0} 把 Key', multiKeyCount) }}</ElTag></div>
            <span class="field-focus-tip">{{ tr('每行粘贴一把密钥，每把创建一个接入点') }}</span>
          </div>
        </div>

        <div class="input-hint">
          {{ tr('生成草稿只清空上方输入框。草稿仍含密钥，请勿分享。预检保留输入，确认导入时清空本次提交的密钥。') }}
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
          <ElButton class="btn" :disabled="importBusy || !multiKeyCount" @click="generateMultiKeyImportJson">
            {{ tr('生成导入草稿') }}
          </ElButton>
          <ElButton class="btn btn-soft" :disabled="importBusy || !multiKeyCount" @click="runMultiKeyDirectImport(true)">
            {{ tr('预检') }}
          </ElButton>
          <ElButton class="btn btn-primary" :disabled="importBusy || !multiKeyCount" @click="runMultiKeyDirectImport(false)">
            {{ tr('确认导入') }}
          </ElButton>
          <ElButton class="btn btn-ghost btn-sm" :disabled="!multiKeyForm.keysText && !importJsonHasSecrets" @click="clearImportSecrets()">
            {{ tr('清空明文') }}
          </ElButton>
        </div>
      </div>
    </div>

    <div class="card">
      <div class="card-header import-header">
        <div>
          <h3>{{ tr('批量导入渠道') }}</h3>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">
            {{ tr('粘贴 JSON 条目数组，支持 provider 与 endpoint。可用 config.managedApiKey 指定托管密钥。建议先执行预检（dryRun）。正式导入时，任一条失败则整批都不会生效。') }}
          </div>
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <ElButton v-if="importJsonHasSecrets" class="btn btn-sm btn-ghost" @click="clearImportSecrets()">{{ tr('清空含密钥草稿') }}</ElButton>
          <ElButton class="btn" :disabled="importDisabled" @click="runImport(true)">{{ tr('预检') }}</ElButton>
          <ElButton class="btn btn-primary" :disabled="importDisabled" @click="runImport(false)">{{ tr('确认导入') }}</ElButton>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
        <ElAlert v-if="importJsonHasSecrets" type="warning" :closable="false" show-icon>
          {{ tr('草稿含有明文密钥，请勿分享。预检保留草稿，确认导入或离开本页签时清空含密钥的草稿。') }}
        </ElAlert>
        <ElInput v-model="importJsonText" type="textarea" :rows="10" autocomplete="off" spellcheck="false" :aria-label="tr('渠道导入 JSON')" :readonly="importBusy" class="mono" placeholder='[{ "kind": "endpoint", "id": "ep-1", "config": { "providerId": "...", "modelId": "...", "protocols": ["openai-chat"] } }]' />
        <div v-if="importResult" class="sub-box import-report" role="status">
          <ElTag :type="importResult.state === 'unconfirmed' ? 'warning' : importResult.state === 'failed' ? 'danger' : 'success'" effect="light" size="small">{{ importSummary }}</ElTag>
          <div v-if="importResult.items.length" class="table-wrap">
            <ElTable class="zw-table" table-layout="auto" :data="importResult.items" row-key="index">
              <ElTableColumn label="#">
                <template #default="{ row }"><div class="num">{{ row.index + 1 }}</div></template>
              </ElTableColumn>
              <ElTableColumn :label="tr('类型')">
                <template #default="{ row }"><div class="mono">{{ row.kind || '—' }}</div></template>
              </ElTableColumn>
              <ElTableColumn label="ID">
                <template #default="{ row }"><div class="mono">{{ row.id || '—' }}</div></template>
              </ElTableColumn>
              <ElTableColumn :label="tr('校验结果')">
                <template #default="{ row }">
                  <ElTag :type="row.valid ? 'success' : 'danger'" effect="light" size="small">{{ row.valid ? tr('通过') : tr('失败') }}</ElTag>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('说明')">
                <template #default="{ row }">{{ row.error || '—' }}</template>
              </ElTableColumn>
            </ElTable>
          </div>
        </div>
      </div>
    </div>
  </div>

  <!-- Keep the discovery selection in the importer while the catalog dialog changes steps. -->
  <Teleport v-if="discoverProvider && host" :to="host">
    <div v-show="discovering" class="modal-inner step-reveal">
      <div class="modal-header">
        <ElButton v-if="fromEditor" class="btn btn-ghost btn-sm modal-back" @click="emit('close')">
          <ChevronLeft :size="16" />{{ tr('返回编辑') }}
        </ElButton>
        <div>
          <h3 style="margin: 0; font-size: 15.5px">
            <Compass :size="15" style="vertical-align: -2px; margin-right: 6px; color: var(--accent)" />
            {{ tr('发现上游模型清单 ·') }} <span class="mono">{{ discoverProvider.id }}</span>
          </h3>
          <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 3px">
            {{ tr('即使供应商还没有接入点，也可查询上游模型。勾选模型后可以生成导入草稿。') }}
          </div>
        </div>
        <ElButton v-if="!fromEditor" class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="emit('close')"><X :size="16" /></ElButton>
      </div>
      <div class="modal-body discovery-body" :aria-busy="discoverLoading" :inert="!!replacement || exporting">
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
          <div style="flex: 1 1 220px; min-width: 0">
            <ElInput ref="searchInput" v-model="discoverSearch" clearable :aria-label="tr('按模型 ID 或 owned_by 搜索…')" :placeholder="tr('按模型 ID 或 owned_by 搜索…')">
              <template #prefix><Search :size="14" aria-hidden="true" /></template>
            </ElInput>
          </div>
          <div style="display: flex; gap: 6px; flex-wrap: wrap">
            <ElButton class="btn btn-sm" :disabled="!canManage || discoverLoading || exporting" @click="executeDiscoverModels">
              <RefreshCw :size="13" :class="{ spin: discoverLoading }" />
              <span>{{ discoverLoading ? tr('拉取中…') : tr('重新发现') }}</span>
            </ElButton>
            <ElButton v-if="filteredDiscoveredModels.length" class="btn btn-sm" :disabled="discoverLoading" @click="selectAllFilteredDiscovered">{{ tr('全选筛选结果（{0}）', filteredDiscoveredModels.length) }}</ElButton>
            <ElButton v-if="discoverSelectedIds.length" class="btn btn-sm btn-ghost" :disabled="discoverLoading" @click="discoverSelectedIds = []">{{ tr('清空勾选 ({0})', discoverSelectedIds.length) }}</ElButton>
          </div>
        </div>

        <div v-if="discoverLoading && !discoverResult" class="loading-note" role="status">{{ tr('正在从上游供应商拉取模型清单…') }}</div>
        <template v-else-if="discoverResult">
          <ElAlert v-if="!discoverResult.ok" type="error" :closable="false" show-icon>
            <strong>{{ tr('发现失败') }}</strong>
            <span v-if="discoverResult.httpStatus">{{ tr('（HTTP {0}）', discoverResult.httpStatus) }}</span>{{ tr('：{0}', discoverResult.message || tr('上游未返回有效的模型清单')) }}
          </ElAlert>
          <template v-else>
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12px; color: var(--text-secondary)">
              <ElTag type="success" effect="light" size="small">HTTP {{ discoverResult.httpStatus || 200 }}</ElTag>
              <span>{{ tr('共发现') }} <strong>{{ (discoverResult.models || []).length }}</strong> {{ tr('个模型，当前筛选 {0} 个，已勾选', filteredDiscoveredModels.length) }} <strong>{{ discoverSelectedIds.length }}</strong> {{ tr('个') }}</span>
            </div>

            <div class="table-wrap" :inert="discoverLoading" style="border: 1px solid var(--border); border-radius: 10px">
              <ElTable class="zw-table discovery-table" table-layout="auto" :data="filteredDiscoveredModels" row-key="id" row-class-name="discovery-row" @row-click="m => toggleDiscoverModel(m.id)"
                :empty-text="tr('无匹配的发现模型。')">
                <ElTableColumn width="36">
                  <template #default="{ row: m }">
                    <div @click.stop><ElCheckbox :aria-label="m.id" :model-value="discoverSelectedIds.includes(m.id)" @change="toggleDiscoverModel(m.id)" /></div>
                  </template>
                </ElTableColumn>
                <ElTableColumn :label="tr('模型 ID')">
                  <template #default="{ row: m }"><div class="mono" style="font-weight: 600">{{ m.id }}</div></template>
                </ElTableColumn>
                <ElTableColumn label="owned_by">
                  <template #default="{ row: m }">
                    <div class="mono" style="font-size: 12px; color: var(--text-secondary)">{{ m.owned_by || '—' }}</div>
                  </template>
                </ElTableColumn>
                <ElTableColumn :label="tr('发布日期 (created)')">
                  <template #default="{ row: m }">
                    <div class="num" style="font-size: 12px; color: var(--text-muted)">{{ formatUnixCreated(m.created) }}</div>
                  </template>
                </ElTableColumn>
              </ElTable>
            </div>

            <div class="sub-box" style="display: flex; flex-direction: column; gap: 10px">
              <div class="sub-box-title" style="margin: 0">{{ tr('导入草稿默认设置') }}</div>
              <div class="form-grid">
                <div class="field">
                  <label>{{ tr('默认底层型号') }}</label>
                  <CatalogPicker v-model="discoverFallbackModelId" :items="fallbackModels" :load-page="findModels"
                    :label="tr('默认底层型号')" :empty-label="tr('保留上游模型名（需先在模型库登记）')"
                    :create-kind="canManage ? 'models' : undefined" :disabled="exporting || !canManage" @create="createChoice($event, true)" />
                  <div class="input-hint">{{ tr('上游模型名与本地型号 ID 或编码匹配时自动关联。只有未匹配的模型才使用默认值。') }}</div>
                </div>
                <div class="field">
                  <label>{{ tr('默认开放协议') }}</label>
                  <div class="chip-grid">
                    <button
                      v-for="pr in ['openai-chat', 'openai-responses', 'anthropic-messages', 'openai-embeddings']"
                      :key="`disc-${pr}`"
                      type="button"
                      class="chip-toggle mono"
                      :class="{ active: discoverProtocols.includes(pr) }"
                      @click="toggleArrayItem(discoverProtocols, pr)"
                    >
                      {{ pr }}
                    </button>
                  </div>
                </div>
              </div>
            </div>
          </template>
        </template>
      </div>
      <div v-if="replacement" class="modal-footer draft-confirm">
        <span v-if="providerDraft">{{ tr('进入批量导入会放弃供应商编辑中未保存的内容。') }}</span>
        <span v-if="importJsonText.trim()">{{ existingCount == null ? tr('将替换已有导入草稿。') : tr('将替换原草稿中的 {0} 条记录。', existingCount) }}</span>
        <strong>{{ tr('新草稿包含 {0} 条记录，尚未导入。', replacement.length) }}</strong>
        <ElButton class="btn" @click="replacement = null">{{ tr('取消') }}</ElButton>
        <ElButton class="btn btn-primary" @click="acceptDraft(replacement)">{{ tr('确认并进入批量导入') }}<ArrowUpRight :size="14" /></ElButton>
      </div>
      <div v-else class="modal-footer" style="justify-content: space-between; flex-wrap: wrap; gap: 8px">
        <span style="font-size: 12px; color: var(--text-muted)">{{ tr('已勾选 {0} 个模型', discoverSelectedIds.length) }}</span>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <ElButton v-if="!fromEditor" class="btn" @click="emit('close')">{{ tr('关闭') }}</ElButton>
          <ElButton
            class="btn btn-primary"
            :disabled="!canManage || discoverLoading || exporting || !discoverSelectedIds.length || !discoverProtocols.length"
            @click="exportDiscoveredToImport"
          >
            {{ tr('生成草稿并进入批量导入') }}<ArrowUpRight :size="14" />
          </ElButton>
        </div>
      </div>
    </div>
  </Teleport>
</template>

<style scoped src="./catalog.css"></style>
<style scoped>
.import-header { flex-wrap: wrap; gap: 12px; }
.discovery-body > * { flex-shrink: 0; }
.discovery-body { min-height: min(250px, 40dvh); }
.discovery-body .table-wrap[inert] { opacity: 0.65; }
.discovery-body .field { min-width: 0; }
.discovery-table :deep(.el-table__body) { table-layout: fixed; }
.discovery-table :deep(.discovery-row) { cursor: pointer; }
.discovery-table :deep(.cell) { white-space: normal; overflow-wrap: anywhere; }
.discovery-table :deep(:is(th, td):first-child) { padding-inline: 8px; }
.draft-confirm { flex-wrap: wrap; font-size: 13px; }
.import-header > :first-child { flex: 1 1 320px; min-width: 0; overflow-wrap: anywhere; }
.import-header .btn { white-space: nowrap; }
.input-hint { color: var(--text-secondary); font-size: 12px; line-height: 1.55; }
.import-report { display: grid; gap: 8px; grid-template-columns: minmax(0, 1fr); }
.import-report > .el-tag { justify-self: start; white-space: normal; height: auto; }
.import-report :deep(td) { overflow-wrap: anywhere; }
.switch-label-text { font-size: inherit; cursor: pointer; }
</style>
