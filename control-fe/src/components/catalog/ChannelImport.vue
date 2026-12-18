<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { Compass, Layers, RefreshCw, Search, X } from 'lucide-vue-next'
import { controlApi, hasPerm } from '../../api/client.js'
import { buildDiscoveredModelsImportDraft, buildMultiKeyChannelImportItems } from '../../utils/format.js'
import { allProtocols, toggleArrayItem } from './catalogOptions.js'

const { active, data, loadCounts } = defineProps({ active: Boolean, data: Object, loadCounts: Function })
const emit = defineEmits(['toast', 'show-import'])

// Bulk Import tab
const importBusy = ref(false)
const importJsonText = ref('')
const importDisabled = computed(() => importBusy.value || !hasPerm('catalog') || !importJsonText.value.trim())
// 手工粘贴的托管凭据草稿与多 Key 生成的草稿采用相同清理规则。
const importJsonHasSecrets = computed(() => {
  const text = importJsonText.value
  if (!text.includes('managedApiKey') && !text.includes('\\u')) return false
  try {
    const parsed = JSON.parse(text)
    const items = Array.isArray(parsed) ? parsed : parsed?.items
    return Array.isArray(items) && items.some(item => item?.config?.managedApiKey)
  } catch {
    return text.includes('managedApiKey')
  }
})
let choicesRevision = 0
let discoveryRevision = 0
let disposed = false
let draftRevision = 0
const importResult = ref(null)

// Multi-Key Bulk Endpoint Generator (pure frontend helper feeding channel-import)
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

async function loadImportChoices() {
  const current = ++choicesRevision
  const [provs, mods] = await Promise.all([
    controlApi.listCatalog('providers').catch(() => []),
    controlApi.listCatalog('models').catch(() => []),
  ])
  if (current !== choicesRevision) return
  data.providers = Array.isArray(provs) ? provs : (provs?.items || [])
  data.models = Array.isArray(mods) ? mods : (mods?.items || [])
  if (!multiKeyForm.providerId && data.providers.length) multiKeyForm.providerId = data.providers[0].id
  if (!multiKeyForm.modelId && data.models.length) multiKeyForm.modelId = data.models[0].id
}

function generateMultiKeyImportJson() {
  try {
    const items = buildMultiKeyChannelImportItems(multiKeyForm)
    importJsonText.value = JSON.stringify(items, null, 2)
    multiKeyForm.keysText = ''
    importResult.value = null
    emit('toast', `已拼装 ${items.length} 条托管凭据 Endpoint 草稿，原始 Key 输入框已清空；请先点击「仅预检」再正式提交`, 'ok')
  } catch (e) {
    emit('toast', e.message, 'warn')
  }
}

async function runMultiKeyDirectImport(dryRun) {
  if (importBusy.value || !hasPerm('catalog')) return
  let items
  try {
    items = buildMultiKeyChannelImportItems(multiKeyForm)
  } catch (e) {
    emit('toast', e.message, 'warn')
    return
  }
  importBusy.value = true
  try {
    if (!dryRun) multiKeyForm.keysText = ''
    const current = draftRevision
    const result = await controlApi.importChannels({ dryRun, items })
    if (disposed) return
    if (current === draftRevision) importResult.value = result
    if (!dryRun) {
      if (result?.valid !== false) {
        await loadCounts()
        emit('toast', `已通过 channel-import 批量导入 ${items.length} 条 Endpoint，明文 Key 已从内存清空`, 'ok')
      } else {
        emit('toast', '导入返回校验失败项，整批已回滚，明文 Key 已清空', 'warn')
      }
    } else if (current === draftRevision) {
      emit('toast', result?.valid === false ? '预检发现异常条目，请核对下方明细' : `预检全部通过（${items.length} 条），可点击「正式提交」`, result?.valid === false ? 'warn' : 'ok')
    }
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    importBusy.value = false
  }
}

async function openDiscoverModels(provider) {
  if (!provider?.id || !hasPerm('catalog')) return
  const current = ++discoveryRevision
  discoverLoading.value = false
  discoverProvider.value = provider
  discoverResult.value = null
  discoverSearch.value = ''
  discoverSelectedIds.value = []
  discoverProtocols.value = ['openai-chat']
  discoverDialog.value?.showModal()
  if (!data.models.length) {
    discoverLoading.value = true
    const models = await controlApi.listCatalog('models').catch(() => [])
    if (current !== discoveryRevision || !discoverDialog.value?.open) return
    data.models = models
    discoverLoading.value = false
  }
  if (!discoverFallbackModelId.value && data.models.length) {
    discoverFallbackModelId.value = data.models[0].id
  }
  await executeDiscoverModels()
}

async function executeDiscoverModels() {
  if (!discoverProvider.value?.id || discoverLoading.value || !hasPerm('catalog')) return
  const current = ++discoveryRevision
  discoverLoading.value = true
  try {
    const result = await controlApi.discoverProviderModels(discoverProvider.value.id)
    if (current !== discoveryRevision) return
    discoverResult.value = result
    discoverSelectedIds.value = []
  } catch (e) {
    if (current !== discoveryRevision) return
    discoverResult.value = {
      providerId: discoverProvider.value.id,
      ok: false,
      httpStatus: e.httpStatus || e.status || null,
      message: e.message || '上游模型发现调用失败',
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

function exportDiscoveredToImport() {
  if (!discoverProvider.value?.id) return
  try {
    const selected = (discoverResult.value?.models || []).filter(m => discoverSelectedIds.value.includes(m.id))
    const items = buildDiscoveredModelsImportDraft({
      providerId: discoverProvider.value.id,
      selectedModels: selected,
      existingModels: data.models,
      fallbackModelId: discoverFallbackModelId.value,
      protocols: discoverProtocols.value,
    })
    importJsonText.value = JSON.stringify(items, null, 2)
    importResult.value = null
    discoverDialog.value?.close()
    emit('show-import')
    emit('toast', `已生成 ${items.length} 条 Endpoint 导入草稿，请在「批量导入」先执行 dryRun 预检`, 'ok')
  } catch (e) {
    emit('toast', e.message, 'warn')
  }
}

async function runImport(dryRun) {
  if (importDisabled.value) return
  importBusy.value = true
  try {
    const parsed = JSON.parse(importJsonText.value)
    const items = Array.isArray(parsed) ? parsed : (Array.isArray(parsed?.items) ? parsed.items : null)
    if (!items) throw new Error('导入 JSON 必须是条目数组或包含 items 数组的对象')
    if (!dryRun && importJsonHasSecrets.value) importJsonText.value = ''
    const current = draftRevision
    const result = await controlApi.importChannels({ dryRun, items })
    if (disposed) return
    if (current === draftRevision) importResult.value = result
    if (!dryRun) {
      await loadCounts()
      emit('toast', result?.valid === false ? '导入已返回校验失败项，整批已回滚' : '批量导入提交成功')
    } else if (current === draftRevision) {
      emit('toast', result?.valid === false ? '预检发现异常条目，请查看明细' : '预检全部通过，可点击正式导入', result?.valid === false ? 'warn' : 'ok')
    }
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    importBusy.value = false
  }
}

watch(() => active, shown => {
  if (!shown) {
    choicesRevision++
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
      <div class="card-header">
        <div>
          <h3 style="display: inline-flex; align-items: center; gap: 6px">
            <Layers :size="15" style="color: var(--accent)" />
            <span>多 Key 批量生成同级 Endpoint（复用 channel-import）</span>
          </h3>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">
            将多把同供应商 API Key 拼装为合法的托管凭据 Endpoint 列表并直接走预检/原子提交；粘贴的明文 Key 在生成、提交、切页或关闭后立即清空内存。
          </div>
        </div>
        <button class="btn btn-sm btn-ghost" type="button" @click="multiKeyOpen = !multiKeyOpen">
          {{ multiKeyOpen ? '收起生成器' : '展开生成器' }}
        </button>
      </div>
      <div v-if="multiKeyOpen" class="card-body" style="display: flex; flex-direction: column; gap: 12px">
        <div class="form-grid" style="grid-template-columns: repeat(3, minmax(0, 1fr))">
          <div class="field">
            <label>目标供应商 (providerId)</label>
            <select v-model="multiKeyForm.providerId" class="select mono">
              <option v-for="p in data.providers" :key="p.id" :value="p.id">{{ p.id }} · {{ p.name }}</option>
            </select>
          </div>
          <div class="field">
            <label>底层型号 (modelId)</label>
            <select v-model="multiKeyForm.modelId" class="select mono">
              <option v-for="m in data.models" :key="m.id" :value="m.id">{{ m.id }} · {{ m.displayName }}</option>
            </select>
          </div>
          <div class="field">
            <label>上游模型名 (upstreamModel，留空同 modelId)</label>
            <input v-model="multiKeyForm.upstreamModel" class="input mono" :placeholder="multiKeyForm.modelId || '例如 deepseek-chat'" />
          </div>
          <div class="field">
            <label>Endpoint ID 命名模板（支持 {index}）</label>
            <input v-model="multiKeyForm.nameTemplate" class="input mono" placeholder="如 primary-pool-{index}（默认自动拼接）" />
          </div>
          <div class="field">
            <label>起始序号</label>
            <input v-model.number="multiKeyForm.startIndex" class="input num" type="number" min="1" />
          </div>
          <div class="field" style="justify-content: flex-end">
            <label class="inline-check" style="padding-bottom: 6px">
              <input v-model="multiKeyForm.enabled" class="switch" type="checkbox" role="switch" />
              <span>导入后立即启用 Endpoint</span>
            </label>
          </div>
        </div>

        <div class="field">
          <label>开放协议（至少选 1 项）</label>
          <div class="chip-grid">
            <button
              v-for="pr in allProtocols.slice(0, 10)"
              :key="`mk-${pr}`"
              type="button"
              class="chip-toggle mono"
              :class="{ active: multiKeyForm.protocols.includes(pr) }"
              @click="toggleArrayItem(multiKeyForm.protocols, pr)"
            >
              {{ pr }}
            </button>
          </div>
        </div>

        <div class="field">
          <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px">
            <label for="mk-keys-textarea">上游 API Keys（每行一把，写专用，提交/生成后立即清空）</label>
            <span class="badge num">已识别 {{ multiKeyCount }} 把 Key</span>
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

        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
          <button class="btn" type="button" :disabled="importBusy || !multiKeyCount" @click="generateMultiKeyImportJson">
            生成 channel-import JSON
          </button>
          <button class="btn btn-soft" type="button" :disabled="importBusy || !multiKeyCount" @click="runMultiKeyDirectImport(true)">
            直接预检 (dryRun)
          </button>
          <button class="btn btn-primary" type="button" :disabled="importBusy || !multiKeyCount" @click="runMultiKeyDirectImport(false)">
            直接原子提交导入
          </button>
          <button class="btn btn-ghost btn-sm" type="button" :disabled="!multiKeyForm.keysText && !importJsonHasSecrets" @click="clearImportSecrets()">
            清空明文
          </button>
        </div>
      </div>
    </div>

    <div class="card">
      <div class="card-header">
        <div>
          <h3>渠道批量导入（支持预检与整批原子回滚）</h3>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">
            粘贴 JSON 条目数组（支持 <code class="mono">provider</code> 与 <code class="mono">endpoint</code>，可使用 <code class="mono">config.managedApiKey</code>），建议先执行 <code class="mono">dryRun</code> 预检。
          </div>
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <button v-if="importJsonHasSecrets" class="btn btn-sm btn-ghost" type="button" @click="clearImportSecrets()">清空含密钥草稿</button>
          <button class="btn" type="button" :disabled="importDisabled" @click="runImport(true)">仅预检 (dryRun)</button>
          <button class="btn btn-primary" type="button" :disabled="importDisabled" @click="runImport(false)">正式提交导入</button>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
        <div v-if="importJsonHasSecrets" class="alert alert-warn" style="margin: 0">
          当前草稿包含托管明文 Key（<code class="mono">managedApiKey</code>），正式提交或离开本页签后将自动清空。
        </div>
        <textarea v-model="importJsonText" aria-label="渠道导入 JSON" :readonly="importBusy" class="textarea mono" rows="10" placeholder='[{ "kind": "endpoint", "id": "ep-1", "config": { "providerId": "...", "modelId": "...", "protocols": ["openai-chat"] } }]'></textarea>
        <div v-if="importResult" class="sub-box">
          <div style="display: flex; align-items: center; gap: 8px; margin-bottom: 8px">
            <span class="badge" :class="importResult.valid === false ? 'badge-danger' : 'badge-ok'">{{ importResult.dryRun ? '预检结果' : '导入结果' }}：{{ importResult.valid === false ? '存在失败项' : '全部通过' }}</span>
            <span style="font-size: 12px; color: var(--text-muted)">共 {{ (importResult.results || []).length }} 条</span>
          </div>
          <div v-if="(importResult.results || []).length" class="table-wrap">
            <table class="data-table">
              <thead><tr><th>#</th><th>类型</th><th>ID</th><th>结果</th><th>说明</th></tr></thead>
              <tbody>
                <tr v-for="(r, idx) in importResult.results" :key="idx">
                  <td class="num">{{ r.index ?? idx }}</td>
                  <td class="mono">{{ r.kind }}</td>
                  <td class="mono">{{ r.id }}</td>
                  <td><span class="badge" :class="r.valid === false || r.error ? 'badge-danger' : 'badge-ok'">{{ r.valid === false || r.error ? '失败' : '通过' }}</span></td>
                  <td style="font-size: 12px">{{ r.error || r.message || 'OK' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <pre v-else class="mono" style="margin: 0; font-size: 12px; white-space: pre-wrap">{{ JSON.stringify(importResult, null, 2) }}</pre>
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
            发现上游模型清单 · <span class="mono">{{ discoverProvider.id }}</span>
          </h3>
          <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 3px">
            直接按当前供应商快照（含 0 Endpoint 供应商）查询上游 <code class="mono">/models</code>，勾选后可一键生成 <code class="mono">channel-import</code> 草稿。
          </div>
        </div>
        <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="discoverDialog?.close()"><X :size="16" /></button>
      </div>
      <div class="modal-body" style="max-height: 70vh; overflow-y: auto">
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
          <div class="search-field" style="flex: 1; min-width: 220px">
            <Search :size="14" class="search-icon" />
            <input v-model="discoverSearch" class="input search-input" placeholder="按模型 ID 或 owned_by 搜索…" />
          </div>
          <div style="display: flex; gap: 6px; flex-wrap: wrap">
            <button class="btn btn-sm" type="button" :disabled="discoverLoading" @click="executeDiscoverModels">
              <RefreshCw :size="13" :class="{ spin: discoverLoading }" />
              <span>{{ discoverLoading ? '拉取中…' : '重新发现' }}</span>
            </button>
            <button v-if="filteredDiscoveredModels.length" class="btn btn-sm" type="button" @click="selectAllFilteredDiscovered">全选当前</button>
            <button v-if="discoverSelectedIds.length" class="btn btn-sm btn-ghost" type="button" @click="discoverSelectedIds = []">清空勾选 ({{ discoverSelectedIds.length }})</button>
          </div>
        </div>

        <div v-if="discoverLoading" class="empty-state">正在从上游供应商拉取模型清单…</div>
        <template v-else-if="discoverResult">
          <div v-if="!discoverResult.ok" class="alert alert-danger" role="alert" style="margin: 0">
            <strong>发现失败</strong>
            <span v-if="discoverResult.httpStatus">（HTTP {{ discoverResult.httpStatus }}）</span>：{{ discoverResult.message || '上游未返回有效的模型清单' }}
          </div>
          <template v-else>
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12px; color: var(--text-secondary)">
              <span class="badge badge-ok">HTTP {{ discoverResult.httpStatus || 200 }}</span>
              <span>共发现 <strong>{{ (discoverResult.models || []).length }}</strong> 个模型，当前筛选 {{ filteredDiscoveredModels.length }} 个，已勾选 <strong>{{ discoverSelectedIds.length }}</strong> 个</span>
            </div>

            <div class="table-wrap" style="border: 1px solid var(--border); border-radius: 10px; max-height: 280px; overflow-y: auto">
              <table class="data-table">
                <thead>
                  <tr>
                    <th style="width: 36px"></th>
                    <th>模型 ID</th>
                    <th>owned_by</th>
                    <th>发布日期 (created)</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="m in filteredDiscoveredModels" :key="m.id" style="cursor: pointer" @click="toggleDiscoverModel(m.id)">
                    <td @click.stop>
                      <input type="checkbox" :checked="discoverSelectedIds.includes(m.id)" @change="toggleDiscoverModel(m.id)" />
                    </td>
                    <td class="mono" style="font-weight: 600">{{ m.id }}</td>
                    <td class="mono" style="font-size: 12px; color: var(--text-secondary)">{{ m.owned_by || '—' }}</td>
                    <td class="num" style="font-size: 12px; color: var(--text-muted)">{{ formatUnixCreated(m.created) }}</td>
                  </tr>
                  <tr v-if="!filteredDiscoveredModels.length">
                    <td colspan="4" class="empty-state">无匹配的发现模型。</td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div class="sub-box" style="display: flex; flex-direction: column; gap: 10px">
              <div class="sub-box-title" style="margin: 0">生成导入草稿默认参数（精确匹配的 modelId 自动关联）</div>
              <div class="form-grid">
                <div class="field">
                  <label>未精确匹配时的默认 modelId</label>
                  <select v-model="discoverFallbackModelId" class="select mono">
                    <option value="">保留上游模型名（需先在模型库登记）</option>
                    <option v-for="m in data.models" :key="m.id" :value="m.id">{{ m.id }} · {{ m.displayName }}</option>
                  </select>
                </div>
                <div class="field">
                  <label>默认开放协议</label>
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
      <div class="modal-footer" style="justify-content: space-between">
        <span style="font-size: 12px; color: var(--text-muted)">已勾选 {{ discoverSelectedIds.length }} 个模型</span>
        <div style="display: flex; gap: 8px">
          <button class="btn" type="button" @click="discoverDialog?.close()">关闭</button>
          <button
            class="btn btn-primary"
            type="button"
            :disabled="!discoverSelectedIds.length"
            @click="exportDiscoveredToImport"
          >
            生成草稿并进入批量导入
          </button>
        </div>
      </div>
    </div>
  </dialog>
</template>

<style scoped src="./catalog.css"></style>
