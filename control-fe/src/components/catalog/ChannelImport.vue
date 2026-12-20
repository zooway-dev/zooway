<script setup>
import { tr } from '../../i18n/index.js'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { Compass, Layers, RefreshCw, Search, X } from 'lucide-vue-next'
import { controlApi, hasPerm } from '../../api/client.js'
import { buildDiscoveredModelsImportDraft, buildMultiKeyChannelImportItems } from '../../utils/format.js'
import { allProtocols, toggleArrayItem } from './catalogOptions.js'
import CatalogPicker from './CatalogPicker.vue'

const { active, loadCounts } = defineProps({ active: Boolean, loadCounts: Function })
const emit = defineEmits(['toast', 'show-import', 'create'])
const canManage = computed(() => hasPerm('catalog'))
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
const discoverDialog = ref(null)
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
  emit('create', kind, choice => {
    if (disposed || !canManage.value) return
    if (fallback) {
      if (current !== discoveryRevision || !discoverDialog.value?.open) return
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
  })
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

// A 200 response covers success, dry runs, and a rollback. Only trust corresponding
// rows in request order, never copy arbitrary server fields into the result table.
function importReport(dryRun, items, result) {
  const unknown = { state: 'unconfirmed', dryRun, items: [] }
  if (!Array.isArray(result?.items) || result.items.length !== items.length) return unknown
  const rows = []
  for (const [index, item] of items.entries()) {
    const row = result.items[index]
    const kind = typeof item?.kind === 'string' ? item.kind : null
    const id = typeof item?.id === 'string' ? item.id.trim() : null
    if (row?.index !== index || (row.kind ?? null) !== kind || (row.id ?? null) !== id) return unknown
    if (typeof row.valid !== 'boolean') return unknown
    if (row.valid && (!id || !['provider', 'endpoint'].includes(kind) || row.error != null)) return unknown
    if (!row.valid && (typeof row.error !== 'string' || !row.error.trim())) return unknown
    rows.push({ index, kind, id, valid: row.valid, error: row.error })
  }
  const valid = rows.every(row => row.valid)
  if (result.dryRun !== dryRun || result.applied !== (!dryRun && valid)) return { ...unknown, items: rows }
  return { state: valid ? (dryRun ? 'prechecked' : 'applied') : 'failed', dryRun, items: rows }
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
  discoverDialog.value?.showModal()
  return executeDiscoverModels()
}

async function executeDiscoverModels() {
  if (!discoverProvider.value?.id || discoverLoading.value || !hasPerm('catalog')) return
  const current = ++discoveryRevision
  discoverLoading.value = true
  discoverSelectedIds.value = []
  try {
    const result = await controlApi.discoverProviderModels(discoverProvider.value.id)
    if (current !== discoveryRevision) return
    discoverResult.value = result
  } catch (e) {
    if (current !== discoveryRevision) return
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
  if (discoverDialog.value?.open) return
  discoveryRevision++
  discoverLoading.value = false
  discoverResult.value = null
  discoverProvider.value = null
  discoverSelectedIds.value = []
  discoverSearch.value = ''
  fallbackModels.value = []
  discoverFallbackModelId.value = ''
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
    if (current !== discoveryRevision || !canManage.value || !discoverDialog.value?.open) return
    if (!Array.isArray(models)) throw new Error(tr('无法核对本地型号，请重试。'))
    const selected = discoverResult.value.models.filter(m => discoverSelectedIds.value.includes(m.id))
    const items = buildDiscoveredModelsImportDraft({
      providerId: discoverProvider.value.id,
      selectedModels: selected,
      existingModels: models,
      fallbackModelId: discoverFallbackModelId.value,
      protocols: discoverProtocols.value,
    })
    importJsonText.value = JSON.stringify(items, null, 2)
    importResult.value = null
    discoverDialog.value.close()
    emit('show-import')
    emit('toast', tr('已生成 {0} 条草稿，请在「批量导入」中预检后确认。', items.length), 'ok')
  } catch (e) {
    if (current === discoveryRevision) emit('toast', e.message, 'warn')
  } finally {
    exporting.value = false
  }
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
defineExpose({ openDiscoverModels, loadImportChoices })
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
        <button class="btn btn-sm btn-ghost" type="button" @click="multiKeyOpen = !multiKeyOpen">
          {{ multiKeyOpen ? tr('收起生成器') : tr('展开生成器') }}
        </button>
      </div>
      <div v-if="multiKeyOpen" class="card-body" style="display: flex; flex-direction: column; gap: 12px">
        <div class="form-grid import-fields">
          <div class="field">
            <label>{{ tr('目标供应商') }}</label>
            <CatalogPicker v-model="multiKeyForm.providerId" :items="selectedProviders" :load-page="findProviders"
              :label="tr('目标供应商')" create-kind="providers" :disabled="importBusy" @create="createChoice" />
          </div>
          <div class="field">
            <label>{{ tr('底层型号') }}</label>
            <CatalogPicker v-model="multiKeyForm.modelId" :items="selectedModels" :load-page="findModels"
              :label="tr('底层型号')" create-kind="models" :disabled="importBusy" @create="createChoice" />
          </div>
          <div class="field">
            <label>{{ tr('上游模型名 (upstreamModel，留空同 modelId)') }}</label>
            <input v-model="multiKeyForm.upstreamModel" :readonly="importBusy" class="input mono" :placeholder="multiKeyForm.modelId || tr('例如 deepseek-chat')" />
          </div>
          <div class="field">
            <label>{{ tr('Endpoint ID 命名模板（支持 {index}）') }}</label>
            <input v-model="multiKeyForm.nameTemplate" :readonly="importBusy" class="input mono" :placeholder="tr('如 primary-pool-{index}（默认自动拼接）')" />
          </div>
          <div class="field">
            <label>{{ tr('起始序号') }}</label>
            <input v-model.number="multiKeyForm.startIndex" :readonly="importBusy" class="input num" type="number" min="1" />
          </div>
          <div class="field" style="justify-content: flex-end">
            <label class="inline-check" style="padding-bottom: 6px">
              <input v-model="multiKeyForm.enabled" :disabled="importBusy" class="switch" type="checkbox" role="switch" />
              <span>{{ tr('导入后立即启用 Endpoint') }}</span>
            </label>
          </div>
        </div>

        <div class="field">
          <label>{{ tr('开放协议（至少选 1 项）') }}</label>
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
        </div>

        <div class="field">
          <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px">
            <label for="mk-keys-textarea">{{ tr('上游 API Key（每行一把）') }}</label>
            <span class="badge num">{{ tr('已识别 {0} 把 Key', multiKeyCount) }}</span>
          </div>
          <textarea
            id="mk-keys-textarea"
            :readonly="importBusy"
            v-model="multiKeyForm.keysText"
            class="textarea mono"
            rows="4"
            autocomplete="off"
            spellcheck="false"
            placeholder="sk-xxxx-key-1&#10;sk-xxxx-key-2&#10;sk-xxxx-key-3"
          />
        </div>

        <div class="input-hint">
          {{ tr('生成草稿只清空上方输入框。草稿仍含密钥，请勿分享。预检保留输入，确认导入时清空本次提交的密钥。') }}
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
          <button class="btn" type="button" :disabled="importBusy || !multiKeyCount" @click="generateMultiKeyImportJson">
            {{ tr('生成导入草稿') }}
          </button>
          <button class="btn btn-soft" type="button" :disabled="importBusy || !multiKeyCount" @click="runMultiKeyDirectImport(true)">
            {{ tr('预检') }}
          </button>
          <button class="btn btn-primary" type="button" :disabled="importBusy || !multiKeyCount" @click="runMultiKeyDirectImport(false)">
            {{ tr('确认导入') }}
          </button>
          <button class="btn btn-ghost btn-sm" type="button" :disabled="!multiKeyForm.keysText && !importJsonHasSecrets" @click="clearImportSecrets()">
            {{ tr('清空明文') }}
          </button>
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
          <button v-if="importJsonHasSecrets" class="btn btn-sm btn-ghost" type="button" @click="clearImportSecrets()">{{ tr('清空含密钥草稿') }}</button>
          <button class="btn" type="button" :disabled="importDisabled" @click="runImport(true)">{{ tr('预检') }}</button>
          <button class="btn btn-primary" type="button" :disabled="importDisabled" @click="runImport(false)">{{ tr('确认导入') }}</button>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
        <div v-if="importJsonHasSecrets" class="alert alert-warn" style="margin: 0">
          {{ tr('草稿含有明文密钥，请勿分享。预检保留草稿，确认导入或离开本页签时清空含密钥的草稿。') }}
        </div>
        <textarea v-model="importJsonText" autocomplete="off" spellcheck="false" :aria-label="tr('渠道导入 JSON')" :readonly="importBusy" class="textarea mono" rows="10" placeholder='[{ "kind": "endpoint", "id": "ep-1", "config": { "providerId": "...", "modelId": "...", "protocols": ["openai-chat"] } }]'></textarea>
        <div v-if="importResult" class="sub-box import-report" role="status">
          <strong :class="['badge', importResult.state === 'unconfirmed' ? 'badge-warn' : importResult.state === 'failed' ? 'badge-danger' : 'badge-ok']">{{ importSummary }}</strong>
          <div v-if="importResult.items.length" class="table-wrap">
            <table class="data-table">
              <thead><tr><th>#</th><th>{{ tr('类型') }}</th><th>ID</th><th>{{ tr('校验结果') }}</th><th>{{ tr('说明') }}</th></tr></thead>
              <tbody>
                <tr v-for="row in importResult.items" :key="row.index">
                  <td class="num">{{ row.index + 1 }}</td>
                  <td class="mono">{{ row.kind || '—' }}</td>
                  <td class="mono">{{ row.id || '—' }}</td>
                  <td><span class="badge" :class="row.valid ? 'badge-ok' : 'badge-danger'">{{ row.valid ? tr('通过') : tr('失败') }}</span></td>
                  <td>{{ row.error || '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </div>
  </div>

  <!-- Provider Upstream Model Discovery Modal -->
  <dialog ref="discoverDialog" @close="resetDiscovery" class="modal modal-lg" @click.self="discoverDialog?.close()">
    <div v-if="discoverProvider" class="modal-inner">
      <div class="modal-header">
        <div>
          <h3 style="margin: 0; font-size: 15.5px">
            <Compass :size="15" style="vertical-align: -2px; margin-right: 6px; color: var(--accent)" />
            {{ tr('发现上游模型清单 ·') }} <span class="mono">{{ discoverProvider.id }}</span>
          </h3>
          <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 3px">
            {{ tr('即使供应商还没有接入点，也可查询上游模型。勾选模型后可以生成导入草稿。') }}
          </div>
        </div>
        <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="discoverDialog?.close()"><X :size="16" /></button>
      </div>
      <div class="modal-body" style="max-height: 70vh; overflow-y: auto">
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
          <div class="search-field" style="flex: 1 1 220px; min-width: 0">
            <Search :size="14" class="search-icon" />
            <input v-model="discoverSearch" :aria-label="tr('按模型 ID 或 owned_by 搜索…')" class="input search-input" :placeholder="tr('按模型 ID 或 owned_by 搜索…')" />
          </div>
          <div style="display: flex; gap: 6px; flex-wrap: wrap">
            <button class="btn btn-sm" type="button" :disabled="!canManage || discoverLoading || exporting" @click="executeDiscoverModels">
              <RefreshCw :size="13" :class="{ spin: discoverLoading }" />
              <span>{{ discoverLoading ? tr('拉取中…') : tr('重新发现') }}</span>
            </button>
            <button v-if="!discoverLoading && filteredDiscoveredModels.length" class="btn btn-sm" type="button" @click="selectAllFilteredDiscovered">{{ tr('全选筛选结果（{0}）', filteredDiscoveredModels.length) }}</button>
            <button v-if="discoverSelectedIds.length" class="btn btn-sm btn-ghost" type="button" @click="discoverSelectedIds = []">{{ tr('清空勾选 ({0})', discoverSelectedIds.length) }}</button>
          </div>
        </div>

        <div v-if="discoverLoading" class="empty-state">{{ tr('正在从上游供应商拉取模型清单…') }}</div>
        <template v-else-if="discoverResult">
          <div v-if="!discoverResult.ok" class="alert alert-danger" role="alert" style="margin: 0">
            <strong>{{ tr('发现失败') }}</strong>
            <span v-if="discoverResult.httpStatus">{{ tr('（HTTP {0}）', discoverResult.httpStatus) }}</span>{{ tr('：{0}', discoverResult.message || tr('上游未返回有效的模型清单')) }}
          </div>
          <template v-else>
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12px; color: var(--text-secondary)">
              <span class="badge badge-ok">HTTP {{ discoverResult.httpStatus || 200 }}</span>
              <span>{{ tr('共发现') }} <strong>{{ (discoverResult.models || []).length }}</strong> {{ tr('个模型，当前筛选 {0} 个，已勾选', filteredDiscoveredModels.length) }} <strong>{{ discoverSelectedIds.length }}</strong> {{ tr('个') }}</span>
            </div>

            <div class="table-wrap" style="border: 1px solid var(--border); border-radius: 10px; max-height: 280px; overflow-y: auto">
              <table class="data-table">
                <thead>
                  <tr>
                    <th style="width: 36px"></th>
                    <th>{{ tr('模型 ID') }}</th>
                    <th>owned_by</th>
                    <th>{{ tr('发布日期 (created)') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="m in filteredDiscoveredModels" :key="m.id" style="cursor: pointer" @click="toggleDiscoverModel(m.id)">
                    <td @click.stop>
                      <input type="checkbox" :aria-label="m.id" :checked="discoverSelectedIds.includes(m.id)" @change="toggleDiscoverModel(m.id)" />
                    </td>
                    <td class="mono" style="font-weight: 600">{{ m.id }}</td>
                    <td class="mono" style="font-size: 12px; color: var(--text-secondary)">{{ m.owned_by || '—' }}</td>
                    <td class="num" style="font-size: 12px; color: var(--text-muted)">{{ formatUnixCreated(m.created) }}</td>
                  </tr>
                  <tr v-if="!filteredDiscoveredModels.length">
                    <td colspan="4" class="empty-state">{{ tr('无匹配的发现模型。') }}</td>
                  </tr>
                </tbody>
              </table>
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
      <div class="modal-footer" style="justify-content: space-between; flex-wrap: wrap; gap: 8px">
        <span style="font-size: 12px; color: var(--text-muted)">{{ tr('已勾选 {0} 个模型', discoverSelectedIds.length) }}</span>
        <div style="display: flex; gap: 8px">
          <button class="btn" type="button" @click="discoverDialog?.close()">{{ tr('关闭') }}</button>
          <button
            class="btn btn-primary"
            type="button"
            :disabled="!canManage || discoverLoading || exporting || !discoverSelectedIds.length || !discoverProtocols.length"
            @click="exportDiscoveredToImport"
          >
            {{ tr('生成草稿并进入批量导入') }}
          </button>
        </div>
      </div>
    </div>
  </dialog>
</template>

<style scoped src="./catalog.css"></style>
<style scoped>
.import-header { flex-wrap: wrap; gap: 12px; }
.import-header > :first-child { flex: 1 1 320px; min-width: 0; overflow-wrap: anywhere; }
.import-header .btn { white-space: nowrap; }
.import-fields { grid-template-columns: repeat(auto-fit, minmax(min(100%, 250px), 1fr)); }
.input-hint { color: var(--text-secondary); font-size: 12px; line-height: 1.55; }
.import-report { display: grid; gap: 8px; grid-template-columns: minmax(0, 1fr); }
.import-report > .badge { justify-self: start; white-space: normal; height: auto; }
.import-report td { overflow-wrap: anywhere; }
</style>
