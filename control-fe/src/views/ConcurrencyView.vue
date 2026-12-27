<script setup>
import RowDelete from '../components/RowDelete.vue'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { tr } from '../i18n/index.js'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { Pencil, Plus, RefreshCw, Search, X } from 'lucide-vue-next'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import { endpointPage, publicationPage, teamPage, useTeamLabels } from '../components/catalog/routingChoices.js'
import { adminSession, controlApi, hasPerm, uuid } from '../api/client.js'
import { ElButton, ElInput, ElOption, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['navigate', 'toast'])

const CONCURRENCY_TABS = ['provider', 'customer']
const resolveConcurrencyTab = raw => CONCURRENCY_TABS.includes(raw) ? raw : 'provider'
const tab = ref(resolveConcurrencyTab(props.initialFilter?.tab))
watch(() => props.initialFilter?.tab, next => { tab.value = resolveConcurrencyTab(next) })
const concurrencyPageMeta = computed(() => ({
  provider: {
    title: tr('供应商共享并发'),
    subtitle: tr('管理跨团队共享的上游供应商并发资源池（按分钟预分配与 305 秒机动补领），防止上游触发限流。'),
  },
  customer: {
    title: tr('客户并发限额'),
    subtitle: tr('按团队、API Key、公开模型与接入点四个维度配置客户侧在途与持久并发上限。'),
  },
}[tab.value]))
const loading = ref(false)
const providerMap = ref({})
const customerRules = ref([])
const { canReadTeams, rememberTeam, teamLabel, isBuiltInTeam } = useTeamLabels()
const canReadKeys = computed(() => hasPerm('accounts'))
const providersFailed = ref(false)
const customersFailed = ref(false)
const saving = ref(false)
const provPage = ref(1)
const provPageSize = ref(10)
const provQuery = ref('')
const custPage = ref(1)
const custPageSize = ref(10)

const providerEntries = computed(() => Object.entries(providerMap.value || {}))
const filteredProviders = computed(() => {
  const q = provQuery.value.trim().toLowerCase()
  if (!q) return providerEntries.value
  return providerEntries.value.filter(([key, cfg]) =>
    key.toLowerCase().includes(q) || (cfg.endpoints || []).some(ep => ep.toLowerCase().includes(q)))
})
watch(provQuery, () => { provPage.value = 1 })
const pagedProviders = computed(() => filteredProviders.value.slice((provPage.value - 1) * provPageSize.value, provPage.value * provPageSize.value))
const pagedCustomers = computed(() => customerRules.value.slice((custPage.value - 1) * custPageSize.value, custPage.value * custPageSize.value))

const provDialog = ref(null)
const provForm = reactive({ key: '', isNew: true, total: 100, basePercent: 80, grantPercent: 20, endpoints: [] })
const endpointOwners = computed(() => {
  const owners = new Map()
  for (const [key, pool] of providerEntries.value) {
    for (const id of pool.endpoints || []) owners.set(id, key)
  }
  return owners
})
const duplicatePool = computed(() => provForm.isNew && Object.hasOwn(providerMap.value, provForm.key.trim()))
const ownerConflicts = computed(() => provForm.endpoints.filter(id =>
  endpointOwners.value.has(id) && endpointOwners.value.get(id) !== provForm.key.trim()))
const canSavePool = computed(() => hasPerm('catalog') && !saving.value && !providersFailed.value && Boolean(provForm.key.trim()) &&
  provForm.endpoints.length > 0 && !duplicatePool.value && !ownerConflicts.value.length)
const poolError = ref('')

const custDialog = ref(null)
const custForm = reactive({ ruleId: '', isNew: true, scope: 'team', teamId: '', target: '', limit: 20, preallocatePercent: 0, batchSize: 5 })
const scopeNames = computed(() => ({
  team: tr('团队'), api_key: 'API Key', public_model: tr('公开模型'), endpoint: tr('接入点'),
}))
const customerError = ref('')
const canSaveRule = computed(() => hasPerm('catalog') && !saving.value && !customersFailed.value && Boolean(custForm.teamId) &&
  (custForm.scope === 'team' || Boolean(custForm.target)) &&
  (!custForm.isNew || custForm.scope !== 'api_key' || canReadKeys.value))

const targetPage = computed(() => {
  if (custForm.scope === 'endpoint') return endpointPage
  if (custForm.scope === 'public_model') return publicationPage
  if (custForm.scope !== 'api_key' || !custForm.teamId || !canReadKeys.value) return
  const teamId = custForm.teamId
  return async filters => {
    const result = await controlApi.getTeamKeyPage(teamId, filters)
    const items = result.items.map(({ id, name, prefix }) => ({ id, name: [name, prefix].filter(Boolean).join(' · ') }))
    return { total: result.total, items }
  }
})

function changeScope(scope, teamId) {
  if (!custForm.isNew || (scope === custForm.scope && teamId === custForm.teamId)) return
  custForm.target = ''
  custForm.scope = scope
  custForm.teamId = teamId
  customerError.value = ''
}

let loadRevision = 0

async function load() {
  const revision = ++loadRevision
  if (!hasPerm('catalog')) {
    providerMap.value = {}
    customerRules.value = []
    loading.value = false
    return
  }
  loading.value = true
  try {
    const [p, c] = await Promise.allSettled([
      controlApi.listProviderConcurrency(),
      controlApi.listCustomerConcurrency(),
    ])
    if (revision !== loadRevision) return
    providersFailed.value = p.status === 'rejected'
    customersFailed.value = c.status === 'rejected'
    providerMap.value = p.value || {}
    customerRules.value = c.value || []
  } finally {
    if (revision === loadRevision) loading.value = false
  }
}

function openProv(key = null, cfg = null) {
  provForm.isNew = !key
  provForm.key = key || ''
  provForm.total = cfg?.total ?? 100
  provForm.basePercent = cfg?.basePercent ?? 80
  provForm.grantPercent = cfg?.grantPercent ?? 20
  provForm.endpoints = [...(cfg?.endpoints || [])]
  poolError.value = ''
  provDialog.value?.showModal()
}

async function saveProv() {
  if (!canSavePool.value) return
  saving.value = true
  poolError.value = ''
  try {
    await controlApi.saveProviderConcurrency(provForm.key.trim(), {
      total: Number(provForm.total),
      basePercent: Number(provForm.basePercent),
      grantPercent: Number(provForm.grantPercent),
      endpoints: [...provForm.endpoints],
    })
    provDialog.value?.close()
    await load()
    emit('toast', tr('供应商并发池配置已保存'))
  } catch (e) {
    poolError.value = e.message
    if (e.status === 409) await load()
  } finally {
    saving.value = false
  }
}

async function deleteProv(key) {
  try {
    await controlApi.deleteProviderConcurrency(key)
    await load()
    emit('toast', tr('已删除供应商并发池 {0}', key))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

function openCust(rule = null) {
  customerError.value = ''
  custForm.isNew = !rule
  custForm.ruleId = rule?.ruleId || uuid()
  custForm.scope = rule?.scope || 'team'
  custForm.teamId = rule?.teamId || ''
  custForm.target = rule?.target || ''
  custForm.limit = rule?.limit ?? 20
  custForm.preallocatePercent = rule?.preallocatePercent ?? 0
  custForm.batchSize = rule?.batchSize ?? 5
  custDialog.value?.showModal()
}

async function saveCust() {
  if (!canSaveRule.value) return
  saving.value = true
  customerError.value = ''
  try {
    await controlApi.saveCustomerConcurrency(custForm.ruleId, {
      scope: custForm.scope,
      teamId: custForm.teamId,
      target: custForm.scope === 'team' ? null : custForm.target,
      limit: Number(custForm.limit),
      preallocatePercent: Number(custForm.preallocatePercent),
      batchSize: Number(custForm.batchSize),
    })
    custDialog.value?.close()
    await load()
    emit('toast', tr('客户并发限额已保存'))
  } catch (e) {
    customerError.value = e.message
  } finally {
    saving.value = false
  }
}

async function deleteCust(ruleId) {
  try {
    await controlApi.deleteCustomerConcurrency(ruleId)
    await load()
    emit('toast', tr('客户并发规则已移除'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

onMounted(load)
watch(() => adminSession.mode, () => {
  provDialog.value?.close()
  custDialog.value?.close()
  load()
})
watch(canReadTeams, allowed => {
  if (!allowed && custForm.isNew) changeScope('team', '')
})
watch(canReadKeys, allowed => {
  if (!allowed && custForm.scope === 'api_key') changeScope('team', '')
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ concurrencyPageMeta.title }}</h1>
        <p>{{ concurrencyPageMeta.subtitle }}</p>
      </div>
      <ElButton class="btn" @click="load" :disabled="loading">
        <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
        <span>{{ tr('刷新') }}</span>
      </ElButton>
    </div>

    <template v-if="tab === 'provider'">
      <div class="card">
        <div class="card-header">
          <h2>
            <span>{{ tr('供应商资源池') }}</span>
            <ContextTip
              :title="tr('供应商共享并发与动态补领说明')"
              :summary="tr('多个 Gateway 实例共享同一供应商并发总额，防止压垮上游触发 429。')"
              :sections="[
                {
                  heading: tr('核心参数含义'),
                  items: [
                    tr('资源键（providerConcurrencyKey）标识共享并发池。每个接入点只能绑定到一个资源池。'),
                    tr('基础比例（如 80%）：按各在线 Pod 权重预先分配的保底在途名额。'),
                    tr('补领比例（如 20%）：留在公共机动池中，高负载 Pod 用完基础份额后可按批临时借调（单次租约默认 305 秒，带心跳续租）。'),
                    tr('持久任务：包含视频生成、文件 Batch 等跨请求占用的长任务名额。'),
                  ],
                },
              ]"
            />
          </h2>
          <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
            <ElButton class="btn btn-primary btn-sm" :disabled="loading || providersFailed" @click="openProv()">
              <Plus :size="14" :stroke-width="2" />
              <span>{{ tr('新增资源池') }}</span>
            </ElButton>
          </div>
        </div>
        <div class="filter-bar table-filters">
          <ElInput v-model="provQuery" clearable :placeholder="tr('按资源键或接入点筛选…')" :aria-label="tr('按资源键或接入点筛选…')">
            <template #prefix><Search :size="13" aria-hidden="true" /></template>
          </ElInput>
        </div>
        <div class="table-wrap filtered-table">
          <ElTable
            :data="pagedProviders.map(([key, cfg]) => ({ key, cfg }))"
            style="width: 100%"
            :empty-text="loading ? tr('加载中…') : providersFailed ? tr('无法读取资源池，请刷新后重试。') : provQuery.trim() ? tr('没有匹配项') : tr('暂无供应商并发配置。')"
          >
            <ElTableColumn :label="tr('资源键')" min-width="160">
              <template #default="{ row: { key } }">
                <span class="mono" style="font-weight: 600; white-space: nowrap">{{ key }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('总额与分配')" min-width="150">
              <template #default="{ row: { cfg } }">
                <div class="num"><strong>{{ cfg.total }}</strong></div>
                <div class="num" style="font-size: 11px; color: var(--text-muted); margin-top: 2px; white-space: nowrap">
                  {{ tr('基础 {0}% · 补领 {1}%', cfg.basePercent, cfg.grantPercent ?? '—') }}
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('实时水位')" min-width="185">
              <template #default="{ row: { cfg } }">
                <template v-if="cfg.liveUsage">
                  <div style="display: flex; justify-content: space-between; gap: 8px; font-size: 11.5px; margin-bottom: 4px; white-space: nowrap" class="num">
                    <span>{{ tr('在途 {0}/{1}', cfg.liveUsage.inFlight == null || cfg.liveUsage.inFlight < 0 ? tr('未知') : cfg.liveUsage.inFlight, cfg.total) }}</span>
                    <span>{{ tr('任务 {0} · {1}P', cfg.liveUsage.durableTasks == null || cfg.liveUsage.durableTasks < 0 ? tr('未知') : cfg.liveUsage.durableTasks, cfg.liveUsage.pods) }}</span>
                  </div>
                  <div class="meter">
                    <div class="meter-fill" :style="{ width: cfg.liveUsage.inFlight > 0 ? Math.min(100, Math.round((cfg.liveUsage.inFlight / Math.max(1, cfg.total)) * 100)) + '%' : '0%' }" />
                  </div>
                </template>
                <span v-else style="color: var(--text-muted); font-size: 12px">{{ tr('实时后端仅返回静态配置') }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('绑定接入点')" min-width="200">
              <template #default="{ row: { cfg } }">
                <div class="endpoint-tags">
                  <ElTag v-for="ep in cfg.endpoints || []" :key="ep" type="info" effect="light" size="small" class="mono">{{ ep }}</ElTag>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')" width="175">
              <template #default="{ row: { key, cfg } }">
                <div class="row-actions">
                  <ElButton size="small" @click="openProv(key, cfg)">
                    <Pencil :size="13" :stroke-width="1.8" />
                    <span>{{ tr('编辑') }}</span>
                  </ElButton>
                  <RowDelete :key="key" :label="tr('删除资源池')" :disabled="loading || saving"
                    :message="tr('确认删除供应商并发池「{0}」？', key)" @confirm="deleteProv(key)" />
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
        <PaginationBar v-model:page="provPage" v-model:page-size="provPageSize" :total="filteredProviders.length" />
      </div>
    </template>

    <template v-else>
      <div class="card">
        <div class="card-header">
          <h2>
            <span>{{ tr('客户并发限额') }}</span>
            <ContextTip
              :title="tr('客户并发限额')"
              :sections="[{ heading: tr('限额维度示例'), items: Object.entries(scopeNames).map(([id, label]) => label + ' · ' + id) }]"
            />
          </h2>
          <ElButton class="btn btn-primary btn-sm" :disabled="loading || customersFailed" @click="openCust()">
            <Plus :size="14" :stroke-width="2" />
            <span>{{ tr('新增限额规则') }}</span>
          </ElButton>
        </div>
        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="pagedCustomers" row-key="ruleId"
            :empty-text="loading ? tr('加载中…') : customersFailed ? tr('无法读取客户并发限额，请刷新后重试。') : tr('暂无客户并发限额规则。')">
            <ElTableColumn :label="tr('团队')">
              <template #default="{ row: r }">
                <ElTooltip :content="r.teamId">
                  <div class="mono">{{ teamLabel(r.teamId) }} <ElTag v-if="isBuiltInTeam(r.teamId)" type="info" effect="light" size="small">{{ tr('内置') }}</ElTag></div>
                </ElTooltip>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('维度与目标')">
              <template #default="{ row: r }">
                <ElTag type="primary" effect="light" size="small">{{ scopeNames[r.scope] }}</ElTag>
                <span class="mono" style="margin-left: 6px">{{ r.target || tr('（整团队）') }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('上限')">
              <template #default="{ row: r }"><div class="num" style="font-weight: 700">{{ r.limit }}</div></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('热点预分 / 批大小')">
              <template #default="{ row: r }">
                <div class="num">{{ tr('{0}% / 批 {1}', r.preallocatePercent, r.batchSize) }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('版本')">
              <template #default="{ row: r }"><div class="num">v{{ r.revision }}</div></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')">
              <template #default="{ row: r }">
                <div style="white-space: nowrap">
                  <ElButton class="btn btn-sm" @click="openCust(r)">
                    <Pencil :size="13" :stroke-width="1.8" />
                    <span>{{ tr('编辑') }}</span>
                  </ElButton>
                  <RowDelete :key="r.ruleId" :disabled="loading || saving"
                    :message="tr('确认删除「{0}」的并发限制「{1} · {2}」？', teamLabel(r.teamId), scopeNames[r.scope], r.target || tr('（整团队）'))"
                    @confirm="deleteCust(r.ruleId)" />
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
        <PaginationBar v-model:page="custPage" v-model:page-size="custPageSize" :total="customerRules.length" />
      </div>
    </template>

    <EditorDialog ref="provDialog" class="modal">
      <form class="modal-inner" @submit.prevent="saveProv">
        <div class="modal-header">
          <h3>{{ tr('{0}供应商共享并发池', provForm.isNew ? tr('新增') : tr('编辑')) }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="provDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </ElButton>
        </div>
        <div class="modal-body">
          <div class="field">
            <label for="pool-key">{{ tr('资源键') }}</label>
            <ElInput id="pool-key" v-model="provForm.key" class="mono" :disabled="!provForm.isNew" maxlength="256" required :placeholder="tr('例如：deepseek-main-acct')" />
            <span v-if="duplicatePool" class="choice-warning" role="alert">{{ tr('资源键已存在。请编辑已有资源池或更换资源键。') }}</span>
          </div>
          <div class="form-stack">
            <div class="field">
              <label>{{ tr('总额') }}</label>
              <ElInput v-model.number="provForm.total" class="num" type="number" min="0" required />
            </div>
            <div class="field">
              <label>{{ tr('基础预分比例') }}</label>
              <ElInput v-model.number="provForm.basePercent" class="num" type="number" min="0" max="100" required />
              <span class="field-focus-tip">{{ tr('取值范围：0–100%') }}</span>
            </div>
            <div class="field">
              <label>{{ tr('单次高峰补领比例') }}</label>
              <ElInput v-model.number="provForm.grantPercent" class="num" type="number" min="1" max="100" required />
              <span class="field-focus-tip">{{ tr('取值范围：1–100%') }}</span>
            </div>
          </div>
          <div class="field">
            <label>{{ tr('绑定接入点') }}</label>
            <CatalogPicker v-model="provForm.endpoints" :label="tr('绑定接入点')" :load-page="endpointPage" :disabled="saving" />
            <span class="hint">{{ tr('至少选择一个接入点。已绑定其他资源池的接入点须先解除原绑定。') }}</span>
            <div class="endpoint-tags">
              <ElButton v-for="id in provForm.endpoints" :key="id" class="btn btn-sm mono"
                :class="{ 'btn-danger': ownerConflicts.includes(id) }" :aria-label="tr('移除 {0}', id)"
                :disabled="saving" @click="provForm.endpoints.splice(provForm.endpoints.indexOf(id), 1)">
                <span>{{ id }}</span><X :size="14" />
              </ElButton>
            </div>
            <div v-if="ownerConflicts.length" role="alert" class="choice-warning">
              <div v-for="id in ownerConflicts" :key="id">{{ tr('接入点 {0} 已绑定资源池 {1}。', id, endpointOwners.get(id)) }}</div>
            </div>
            <p v-if="poolError" role="alert" class="choice-warning">{{ poolError }}</p>
          </div>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="provDialog?.close()">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit" :disabled="!canSavePool">{{ saving ? tr('保存中…') : tr('保存') }}</ElButton>
        </div>
      </form>
    </EditorDialog>

    <EditorDialog ref="custDialog" class="modal">
      <form class="modal-inner" @submit.prevent="saveCust">
        <div class="modal-header">
          <h3>{{ tr('配置客户并发限额') }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="custDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </ElButton>
        </div>
        <div class="modal-body form-grid form-rows">
          <div class="form-grid">
            <div class="field">
              <label>{{ tr('团队') }}</label>
              <CatalogPicker v-if="canReadTeams" :model-value="custForm.teamId" :label="tr('团队')" name-first :load-page="teamPage"
                :disabled="!custForm.isNew || saving" @update:model-value="changeScope(custForm.scope, $event)" @select="rememberTeam" />
              <template v-else>
                <ElInput class="mono" :model-value="custForm.teamId" :aria-label="tr('团队')" :placeholder="tr('输入团队 ID')"
                  :disabled="!custForm.isNew || saving" maxlength="36" required @update:model-value="val => changeScope(custForm.scope, String(val).trim())" />
                <span v-if="custForm.isNew" class="hint">{{ tr('搜索团队需要账号管理权限，可填写已知团队 ID。') }}</span>
              </template>
            </div>
            <div class="field">
              <label for="customer-scope">{{ tr('限额维度') }}</label>
              <ElSelect
                id="customer-scope"
                :model-value="custForm.scope"
                :disabled="!custForm.isNew || saving"
                :teleported="false"
                popper-class="zw-select-popper"
                :aria-label="tr('限额维度')"
                @update:model-value="changeScope($event, custForm.teamId)"
              >
                <ElOption
                  v-for="(label, scope) in scopeNames"
                  :key="scope"
                  :value="scope"
                  :label="label"
                  :disabled="scope === 'api_key' && !canReadKeys"
                />
              </ElSelect>
              <span v-if="custForm.isNew && !canReadKeys" class="hint">{{ tr('选择 API Key 需要账号管理权限。') }}</span>
            </div>
          </div>
          <div v-if="custForm.scope !== 'team'" class="field">
            <label>{{ scopeNames[custForm.scope] }}</label>
            <CatalogPicker :key="custForm.teamId + ':' + custForm.scope + ':' + canReadKeys" v-model="custForm.target" :load-page="targetPage"
              :name-first="custForm.scope === 'api_key'" :label="scopeNames[custForm.scope]" :disabled="!custForm.isNew || !custForm.teamId || saving || !targetPage" />
            <span v-if="!custForm.teamId" class="hint">{{ tr('请先选择团队。') }}</span>
            <span v-else-if="custForm.isNew && custForm.scope === 'api_key'" class="hint">{{ tr('仅搜索本团队的 Key 名称、ID、业务标签或脱敏前缀。请勿粘贴完整密钥。') }}</span>
          </div>
          <div v-if="!custForm.isNew" class="hint">{{ tr('已有规则的团队、维度和目标固定。如需更换，请新增规则。') }}</div>
          <div class="form-stack">
            <div class="field">
              <label>{{ tr('并发上限') }}</label>
              <ElInput v-model.number="custForm.limit" class="num" type="number" min="0" required />
            </div>
            <div class="field">
              <label>{{ tr('热点预分比例') }}</label>
              <ElInput v-model.number="custForm.preallocatePercent" class="num" type="number" min="0" max="100" required />
              <span class="field-focus-tip">{{ tr('取值范围：0–100%') }}</span>
            </div>
            <div class="field">
              <label>{{ tr('预分批大小') }}</label>
              <ElInput v-model.number="custForm.batchSize" class="num" type="number" min="1" required />
            </div>
          </div>
          <p v-if="customerError" class="choice-warning" role="alert">{{ customerError }}</p>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="custDialog?.close()">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit" :disabled="!canSaveRule">{{ saving ? tr('保存中…') : tr('保存规则') }}</ElButton>
        </div>
      </form>
    </EditorDialog>
  </div>
</template>

<style scoped>
.tabs, .card-header { flex-wrap: wrap; }
.card-header h2 { display: inline-flex; align-items: center; gap: 6px; }
.modal-body > * { flex-shrink: 0; }
.endpoint-tags { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.endpoint-tags > * { max-width: 100%; white-space: normal; overflow-wrap: anywhere; height: auto; }
.endpoint-tags .btn { min-height: 30px; text-align: left; }
.endpoint-tags .btn svg { flex-shrink: 0; }
.choice-warning { margin: 0; color: var(--danger); font-size: 13px; overflow-wrap: anywhere; }
.hint { font-size: 12px; color: var(--text-secondary); }
.meter {
  height: 6px;
  border-radius: 999px;
  background: rgba(118, 118, 128, 0.14);
  overflow: hidden;
}
.meter-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--accent);
}
</style>
