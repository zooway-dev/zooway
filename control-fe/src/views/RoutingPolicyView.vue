<script setup>
import { tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { AlertTriangle, ArrowDown, ArrowUp, Pencil, Plus, RefreshCw, Save, Trash2, X } from 'lucide-vue-next'
import PaginationBar from '../components/PaginationBar.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import { allProtocols } from '../components/catalog/catalogOptions.js'
import { endpointPage, publicationPage, teamPage, useTeamLabels } from '../components/catalog/routingChoices.js'
import { adminSession, controlApi, hasAnyPerm, hasPerm, uuid } from '../api/client.js'
import { findMissingDefaultPoolGroups, hasPlatformDefaultPool, isNamedPoolMissingPlatformDefault } from '../utils/format.js'

const emit = defineEmits(['toast'])

const tab = ref('pools')
const busy = ref(false)
const canReadGroups = computed(() => hasAnyPerm(['pricing', 'audit']))
const { canReadTeams, rememberTeam, teamLabel } = useTeamLabels()

// Business pools
const pools = ref([])
const poolsFailed = ref(false)
const poolPage = ref(1)
const poolPageSize = ref(10)
const pagedPools = computed(() => pools.value.slice((poolPage.value - 1) * poolPageSize.value, poolPage.value * poolPageSize.value))
const missingDefaultGroups = computed(() => findMissingDefaultPoolGroups(pools.value))
const poolDialog = ref(null)
const poolOpen = ref(false)
const hasSavedRouting = ref(false)
const poolForm = reactive({
  id: '',
  isExisting: false,
  scopeType: 'team',
  teamId: '',
  groupId: '',
  publicModel: '',
  api: 'openai-chat',
  businessId: '',
  // The picker, bulk editor and move buttons all edit the same ordered rows.
  get endpointsText() { return this.memberRows.map(row => row.endpointId).join('\n') },
  set endpointsText(text) {
    const ids = text.replaceAll(',', '\n').replaceAll('，', '\n').split('\n').map(id => id.trim()).filter(Boolean)
    setMembers(ids)
  },
  enableRouting: false,
  priceBasis: 'SALE',
  ttftWeight: 0,
  priceWeight: 0,
  busyWeight: 0,
  memberRows: [], // [{ endpointId, priority, weight }]
})

const formMissingDefaultPool = computed(() => isNamedPoolMissingPlatformDefault(pools.value, poolForm))
const memberIds = computed(() => poolForm.memberRows.map(row => row.endpointId))
const poolOptions = ref(null)
const loadingOptions = ref(false)
const optionsFailed = ref(false)
const eligibleIds = computed(() => new Set(poolOptions.value?.map(row => row.id)))
const invalidIds = computed(() => poolOptions.value ? memberIds.value.filter(id => !eligibleIds.value.has(id)) : [])
const tooManyMembers = computed(() => (poolForm.enableRouting || hasSavedRouting.value) && memberIds.value.length > 512)
const invalidPool = computed(() => !poolForm.publicModel || !memberIds.value.length || loadingOptions.value ||
  optionsFailed.value || invalidIds.value.length > 0 || tooManyMembers.value || !hasPerm('catalog') ||
  (poolForm.enableRouting && poolForm.priceBasis === 'PURCHASE' && !hasPerm('pricing')))
const submitting = ref(false)
const previewReceipt = ref(null)
const previewPanel = ref(null)
const previewError = ref('')
const riskAccepted = ref(false)
const draftStamp = computed(() => JSON.stringify([adminSession.mode, poolOpen.value, poolForm]))
const preview = computed(() => previewReceipt.value?.stamp === draftStamp.value ? previewReceipt.value.result : null)
const legacy = computed(() => preview.value?.samples.find(s => s.kind === 'legacy'))
const previousLoss = computed(() => preview.value?.previousDefaultLost)
const needsConsent = computed(() => Boolean(previousLoss.value || preview.value?.teamOverrideLost ||
  preview.value?.platformDefaultLost || preview.value?.newlyDeniedCalls > 0 || (legacy.value?.before.allowed && !legacy.value.after.allowed)))
const sampleLabels = {
  get draft() { return tr('本池业务') },
  get other() { return tr('其他未配置业务') },
  get legacy() { return tr('未传标识的老客户端') },
}
const scopeLabels = {
  get publication() { return tr('按发布时的渠道顺序') },
  get team() { return tr('团队池') },
  get group() { return tr('客户组池') },
  get platform() { return tr('平台池') },
}

function clearPreview() {
  previewReceipt.value = null
  previewError.value = ''
  riskAccepted.value = false
}

watch(draftStamp, clearPreview)

function matchLabel(match) {
  if (!match.allowed) return match.poolId ? tr('拒绝 · 无共同候选') : tr('拒绝 · 无匹配池')
  return match.poolId === poolForm.id ? tr('命中本池') : scopeLabels[match.scope]
}

function rowMissingDefaultPool(pool) {
  if (!pool || !String(pool.businessId || '').trim()) return false
  return !hasPlatformDefaultPool(pools.value, pool.publicModel, pool.api)
}

function openCreateDefaultPool(group) {
  openPoolModal(null)
  poolForm.scopeType = 'platform'
  poolForm.teamId = ''
  poolForm.groupId = ''
  poolForm.publicModel = group.publicModel
  poolForm.api = group.api
  poolForm.businessId = ''
  setMembers(group.sampleEndpoints || [])
}

let groupList = null
async function groupPage({ q, page, size }) {
  if (!canReadGroups.value) return { items: [], total: 0 }
  // Without an ID the live pricing endpoint returns distinct IDs, never price history.
  groupList ??= controlApi.listPricingHistory('groups').catch(error => {
    groupList = null
    throw error
  })
  const ids = new Set((await groupList).map(row => row.id ?? row.group_id))
  const term = q.toLowerCase()
  const matches = [...ids].filter(id => id.toLowerCase().includes(term))
  const items = matches.slice((page - 1) * size, page * size).map(id => ({ id }))
  return { items, total: matches.length }
}

function changeScope(scope) {
  if (scope === poolForm.scopeType) return
  poolForm.scopeType = scope
  poolForm.teamId = ''
  poolForm.groupId = ''
}

let optionRevision = 0
async function loadPoolOptions() {
  const revision = ++optionRevision
  poolOptions.value = null
  optionsFailed.value = false
  loadingOptions.value = false
  if (!poolOpen.value || !poolForm.publicModel || !hasPerm('catalog')) return
  loadingOptions.value = true
  try {
    const ids = await controlApi.listPoolEndpoints(poolForm.publicModel, poolForm.api)
    if (revision !== optionRevision) return
    poolOptions.value = ids.map(id => ({ id }))
  } catch {
    if (revision === optionRevision) optionsFailed.value = true
  } finally {
    if (revision === optionRevision) loadingOptions.value = false
  }
}

watch([poolOpen, () => poolForm.publicModel, () => poolForm.api, () => hasPerm('catalog')], loadPoolOptions)
watch([poolOpen, canReadGroups], () => { groupList = null })

// Chat failover
const failover = reactive({ defaultStatusesText: '', overrides: [] })
const failoverEtag = ref('')
const invalidOverride = computed(() => {
  const ids = failover.overrides.map(row => row.endpointId)
  return ids.includes('') || new Set(ids).size !== ids.length
})
let overrideKey = 0

async function providerPage(filters) {
  if (!hasPerm('catalog')) return { total: 0, items: [] }
  const result = await controlApi.listCatalog('providers', filters)
  return { ...result, items: result.items.map(({ id, name }) => ({ id, name })) }
}

// Task retry rules (upgraded from original control-fe)
let retryRowKey = 0
const retryRules = ref([])
const retrySaved = ref('[]')
const retryEtag = ref('')
let loadRevision = 0

const retryPayload = computed(() => retryRules.value.map(r => ({
  providerId: r.providerId || null,
  status: Number(r.status),
  messageContains: r.messageContains || null,
  maxRetries: Number(r.maxRetries),
})))
const retryDirty = computed(() => JSON.stringify(retryPayload.value) !== retrySaved.value)

async function loadAll() {
  const current = ++loadRevision
  failoverEtag.value = ''
  retryEtag.value = ''
  if (!hasPerm('catalog')) {
    pools.value = []
    retryRules.value = []
    failover.overrides = []
    busy.value = false
    return
  }
  busy.value = true
  try {
    const [bps, cf, rr] = await Promise.all([
      controlApi.listBusinessPools().catch(() => null),
      controlApi.getChatFailover().catch(() => ({ data: { defaultStatuses: [], endpointStatuses: {} }, etag: '' })),
      controlApi.getTaskRetryRules().catch(() => ({ data: [], etag: '' })),
    ])
    if (current !== loadRevision) return
    poolsFailed.value = !Array.isArray(bps)
    pools.value = poolsFailed.value ? [] : bps

    failoverEtag.value = cf.etag || ''
    failover.defaultStatusesText = (cf.data?.defaultStatuses || []).join(', ')
    failover.overrides = Object.entries(cf.data?.endpointStatuses || {}).map(([endpointId, list]) => ({
      endpointId, key: ++overrideKey,
      statusesText: (list || []).join(', '),
    }))

    retryEtag.value = rr.etag || ''
    retryRules.value = (rr.data || []).map(r => ({ providerId: null, messageContains: null, ...r, key: ++retryRowKey }))
    retrySaved.value = JSON.stringify(retryPayload.value)
  } finally {
    if (current === loadRevision) busy.value = false
  }
}

function setMembers(ids) {
  const existing = new Map(poolForm.memberRows.map(r => [r.endpointId, r]))
  poolForm.memberRows = [...new Set(ids)].map(endpointId => existing.get(endpointId) || { endpointId, priority: 100, weight: 100 })
}

function moveMember(index, offset) {
  const [row] = poolForm.memberRows.splice(index, 1)
  poolForm.memberRows.splice(index + offset, 0, row)
}

function openPoolModal(existing = null) {
  clearPreview()
  hasSavedRouting.value = Boolean(existing?.routing)
  if (existing) {
    poolForm.id = existing.id
    poolForm.isExisting = true
    poolForm.scopeType = existing.teamId ? 'team' : existing.groupId ? 'group' : 'platform'
    poolForm.teamId = existing.teamId || ''
    poolForm.groupId = existing.groupId || ''
    poolForm.publicModel = existing.publicModel
    poolForm.api = existing.api
    poolForm.businessId = existing.businessId || ''
    const rt = existing.routing || null
    poolForm.enableRouting = Boolean(rt)
    poolForm.priceBasis = rt?.priceBasis || 'SALE'
    poolForm.ttftWeight = Number(rt?.ttft ?? 0)
    poolForm.priceWeight = Number(rt?.price ?? 0)
    poolForm.busyWeight = Number(rt?.busy ?? 0)
    const members = rt?.members || {}
    poolForm.memberRows = (existing.endpoints || []).map(ep => ({
      endpointId: ep,
      priority: Number(members[ep]?.priority ?? 100),
      weight: Number(members[ep]?.weight ?? 100),
    }))
  } else {
    poolForm.id = uuid()
    poolForm.isExisting = false
    poolForm.scopeType = 'team'
    poolForm.teamId = ''
    poolForm.groupId = ''
    poolForm.publicModel = ''
    poolForm.api = 'openai-chat'
    poolForm.businessId = ''
    poolForm.enableRouting = false
    poolForm.priceBasis = 'SALE'
    poolForm.ttftWeight = 0
    poolForm.priceWeight = 0
    poolForm.busyWeight = 0
    poolForm.memberRows = []
  }
  poolOpen.value = true
  poolDialog.value?.showModal()
}

function poolPayload() {
  const payload = {
    teamId: poolForm.scopeType === 'team' ? (poolForm.teamId || null) : null,
    groupId: poolForm.scopeType === 'group' ? (poolForm.groupId.trim() || null) : null,
    publicModel: poolForm.publicModel.trim(),
    api: poolForm.api.trim(),
    businessId: poolForm.businessId.trim() || null,
    endpoints: memberIds.value,
  }
  if (poolForm.enableRouting) {
    const members = Object.fromEntries(poolForm.memberRows.map(row =>
      [row.endpointId, { priority: Number(row.priority), weight: Number(row.weight) }]))
    payload.routing = {
      members,
      ttft: Number(poolForm.ttftWeight),
      price: Number(poolForm.priceWeight),
      busy: Number(poolForm.busyWeight),
      priceBasis: poolForm.priceBasis,
    }
  }
  return payload
}

async function savePool() {
  if (submitting.value || invalidPool.value) return
  const payload = poolPayload()
  if ((poolForm.scopeType === 'team' && !payload.teamId) || (poolForm.scopeType === 'group' && !payload.groupId)) {
    previewError.value = tr('请先指定当前受众，或选择平台范围。')
    return
  }
  const stamp = draftStamp.value
  submitting.value = true
  previewError.value = ''
  try {
    if (!preview.value) {
      riskAccepted.value = false
      const result = await controlApi.previewBusinessPool(poolForm.id, payload)
      if (stamp !== draftStamp.value) return
      if (!['draft', 'other', 'legacy'].every(kind => result?.samples?.some(s => s.kind === kind &&
        typeof s.before?.allowed === 'boolean' && typeof s.after?.allowed === 'boolean'))) {
        throw new Error(tr('试算返回的业务样例不完整，请重新试算。'))
      }
      previewReceipt.value = { stamp, result }
      await nextTick()
      previewPanel.value?.focus()
      return
    }
    if (needsConsent.value && !riskAccepted.value) return
    await controlApi.saveBusinessPool(poolForm.id, payload)
    poolDialog.value?.close()
    await loadAll()
    emit('toast', tr('业务候选池已保存'))
  } catch (e) {
    if (stamp === draftStamp.value) {
      clearPreview()
      previewError.value = e.message
    }
  } finally {
    submitting.value = false
  }
}

async function clearPoolRouting() {
  if (!poolForm.id || !hasSavedRouting.value || submitting.value) return
  submitting.value = true
  try {
    await controlApi.deleteBusinessPoolRouting(poolForm.id)
    hasSavedRouting.value = false
    poolForm.enableRouting = false
    clearPreview()
    await loadAll()
    emit('toast', tr('已清除该业务池的动态选路策略'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    submitting.value = false
  }
}

async function removePool(id) {
  try {
    await controlApi.deleteBusinessPool(id)
    await loadAll()
    emit('toast', tr('业务候选池已删除'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

function parseStatusList(text) {
  return text.split(',').map(s => s.trim()).filter(Boolean).map(Number)
}

async function saveFailover() {
  if (!failoverEtag.value || busy.value || invalidOverride.value) return
  try {
    const endpointStatuses = Object.fromEntries(failover.overrides.map(row =>
      [row.endpointId, parseStatusList(row.statusesText)]))
    await controlApi.saveChatFailover({
      defaultStatuses: parseStatusList(failover.defaultStatusesText),
      endpointStatuses,
    }, failoverEtag.value)
    await loadAll()
    emit('toast', tr('对话故障切换策略已保存，网关下次刷新配置时生效。'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

function moveRetry(index, offset) {
  const [row] = retryRules.value.splice(index, 1)
  retryRules.value.splice(index + offset, 0, row)
}

async function saveRetryRules() {
  if (!retryEtag.value || busy.value) return
  try {
    await controlApi.saveTaskRetryRules(retryPayload.value, retryEtag.value)
    await loadAll()
    emit('toast', tr('异步任务补偿规则已保存（含 ETag 并发校验）'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

onMounted(loadAll)
watch(() => adminSession.mode, () => {
  poolDialog.value?.close()
  poolOpen.value = false
  loadAll()
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ tr('路由池与容错策略') }}</h1>
        <p>{{ tr('维护按业务上下文（X-Business-Id）的候选池、对话故障切换状态码，以及异步任务的自动补偿重试规则。') }}</p>
      </div>
      <button class="btn" type="button" @click="loadAll" :disabled="busy">
        <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: busy }" />
        <span>{{ tr('重新载入') }}</span>
      </button>
    </div>

    <div class="tabs">
      <button class="tab-btn" :class="{ active: tab === 'pools' }" type="button" @click="tab = 'pools'">{{ tr('业务候选池 ({0})', pools.length) }}</button>
      <button class="tab-btn" :class="{ active: tab === 'failover' }" type="button" @click="tab = 'failover'">{{ tr('对话故障切换') }}</button>
      <button class="tab-btn" :class="{ active: tab === 'retry' }" type="button" @click="tab = 'retry'">{{ tr('异步任务补偿 ({0})', retryRules.length) }}</button>
    </div>

    <template v-if="tab === 'pools'">
      <div class="card">
        <div class="card-header">
          <h2>{{ tr('业务路由池') }}</h2>
          <button class="btn btn-primary btn-sm" type="button" :disabled="busy || submitting || poolsFailed" @click="openPoolModal()">
            <Plus :size="14" :stroke-width="2" />
            <span>{{ tr('新增业务池') }}</span>
          </button>
        </div>
        <p class="pool-guide">
          {{ tr('按团队、客户组或整个平台配置路由池。客户端可通过请求头指定业务，例如') }}
          <code class="mono">X-Business-Id: support-chat</code>
        </p>
        <div
          v-if="missingDefaultGroups.length"
          class="alert alert-warn"
          role="alert"
          style="margin: 12px 16px 0; display: flex; flex-direction: column; gap: 8px"
        >
          <div style="display: flex; align-items: flex-start; gap: 8px">
            <AlertTriangle :size="16" style="flex-shrink: 0; margin-top: 2px" />
            <div>
              <strong>{{ tr('缺少平台默认兜底池提醒：') }}</strong>
              {{ tr('以下模型和协议缺少平台默认池。未传') }} <code class="mono">X-Business-Id</code> {{ tr('的请求若也没有适用的团队或客户组默认池，将被拒绝。可先补建平台默认池。') }}
            </div>
          </div>
          <div style="display: flex; flex-wrap: wrap; gap: 8px; padding-left: 24px">
            <button
              v-for="g in missingDefaultGroups"
              :key="`${g.publicModel}:${g.api}`"
              type="button"
              class="btn btn-sm"
              :disabled="busy || submitting"
              style="flex-wrap: wrap; max-width: 100%; height: auto; min-height: 28px; white-space: normal; overflow-wrap: anywhere"
              @click="openCreateDefaultPool(g)"
            >
              <Plus :size="12" />
              <span class="mono">{{ g.publicModel }} · {{ g.api }}</span>
              <span>{{ tr('补建平台默认池') }}</span>
            </button>
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>{{ tr('作用范围') }}</th>
                <th>{{ tr('公开模型 / API') }}</th>
                <th>{{ tr('业务标识 (X-Business-Id)') }}</th>
                <th>{{ tr('候选接入点顺序') }}</th>
                <th style="text-align: right">{{ tr('操作') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="p in pagedPools" :key="p.id">
                <td style="white-space: nowrap">
                  <span v-if="p.teamId" class="badge badge-brand">{{ tr('团队: {0}', teamLabel(p.teamId)) }}</span>
                  <span v-else-if="p.groupId" class="badge badge-info">{{ tr('客户组: {0}', p.groupId) }}</span>
                  <span v-else class="badge">{{ tr('整个平台') }}</span>
                </td>
                <td style="white-space: nowrap">
                  <div class="mono" style="font-weight: 600">{{ p.publicModel }}</div>
                  <div class="mono" style="color: var(--text-muted); font-size: 12px">{{ p.api }}</div>
                </td>
                <td class="mono" style="white-space: nowrap">
                  <span>{{ p.businessId || tr('默认池') }}</span>
                  <span
                    v-if="rowMissingDefaultPool(p)"
                    class="badge badge-warn"
                    style="margin-left: 6px; font-family: inherit"
                    :title="tr('该模型和协议缺少平台默认池，未传业务标识且没有团队或客户组默认池的请求将被拒绝')"
                  >
                    {{ tr('缺默认池') }}
                  </span>
                </td>
                <td>
                  <div style="display: flex; flex-wrap: wrap; gap: 4px; align-items: center">
                    <span v-for="(ep, i) in p.endpoints || []" :key="ep" class="badge mono">
                      {{ i + 1 }}. {{ ep }}
                    </span>
                    <span v-if="p.routing" class="badge badge-brand">{{ tr('动态选路 ({0})', p.routing.priceBasis || 'SALE') }}</span>
                    <span v-if="p.cacheAffinityRisk" class="badge badge-warn">{{ tr('缓存亲和风险') }}</span>
                  </div>
                </td>
                <td style="text-align: right; white-space: nowrap">
                  <div style="display: inline-flex; align-items: center; gap: 4px">
                    <button class="btn btn-sm" type="button" :disabled="busy || submitting" @click="openPoolModal(p)">
                      <Pencil :size="13" :stroke-width="1.8" />
                      <span>{{ tr('编辑') }}</span>
                    </button>
                    <button class="btn btn-sm btn-ghost btn-icon" style="color: var(--danger)" type="button" :aria-label="tr('删除业务池')" :title="tr('删除业务池')" @click="removePool(p.id)">
                      <Trash2 :size="13" :stroke-width="1.8" />
                    </button>
                  </div>
                </td>
              </tr>
              <tr v-if="!pools.length">
                <td colspan="5" class="empty-state">{{ busy ? tr('加载中…') : poolsFailed ? tr('无法读取业务路由池，请重新载入。') : tr('尚未配置业务候选池，将沿用模型发布默认顺序。') }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="poolPage" v-model:page-size="poolPageSize" :total="pools.length" />
      </div>
    </template>

    <template v-else-if="tab === 'failover'">
      <div class="card">
        <div class="card-header">
          <h2>{{ tr('对话换站状态码策略（Chat / Responses / Messages）') }}</h2>
          <span class="mono" style="color: var(--text-muted)">ETag: {{ failoverEtag || '—' }}</span>
        </div>
        <form class="card-body" style="display: flex; flex-direction: column; gap: 14px" @submit.prevent="saveFailover">
          <div class="alert alert-info">
            {{ tr('仅允许配置供应商完整返回的') }} <strong>429</strong> {{ tr('或') }} <strong>500–599</strong>{{ tr('。本地超时、半包、SSE 已提交后不会换站；endpoint 覆盖清单会整组替换默认清单。') }}
          </div>
          <div class="field">
            <label>{{ tr('全局默认可换站状态码（逗号分隔，留空表示默认关闭状态码换站）') }}</label>
            <input v-model="failover.defaultStatusesText" class="input mono" :placeholder="tr('例如：429, 503')" />
          </div>

          <div>
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <strong style="font-size: 13px">{{ tr('按接入点单独覆盖') }}</strong>
              <button class="btn btn-sm" type="button" @click="failover.overrides.push({ key: ++overrideKey, endpointId: '', statusesText: '429, 503' })">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('添加覆盖') }}</span>
              </button>
            </div>
            <div v-for="(row, idx) in failover.overrides" :key="row.key" class="override-row">
              <CatalogPicker v-model="row.endpointId" :load-page="endpointPage" :label="tr('换站接入点 {0}', idx + 1)" :disabled="busy" />
              <input v-model="row.statusesText" class="input mono" :aria-label="tr('状态码')" placeholder="429, 500, 503" />
              <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('移除')" :aria-label="tr('移除')" @click="failover.overrides.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
            <p v-if="invalidOverride" class="choice-warning" role="alert">{{ tr('请为每条换站规则选择不同的接入点。') }}</p>
          </div>

          <div>
            <button class="btn btn-primary" type="submit" :disabled="busy || !failoverEtag || invalidOverride">
              <Save :size="14" :stroke-width="1.8" />
              <span>{{ tr('保存对话换站策略') }}</span>
            </button>
          </div>
        </form>
      </div>
    </template>

    <template v-else>
      <div class="card">
        <div class="card-header">
          <div>
            <h2>{{ tr('异步任务补偿重试规则（图片 / 视频 / Batch）') }}</h2>
          </div>
          <span class="mono" style="color: var(--text-muted)">ETag: {{ retryEtag || '—' }}</span>
        </div>
        <form class="card-body" @submit.prevent="saveRetryRules">
          <p style="margin: 0 0 12px; color: var(--text-secondary)">
            {{ tr('供应商专属规则优先；同一范围内含消息片段的规则优先（区分大小写）；多个片段命中时按自上而下顺序选择。额外次数填 0 可关闭该条件重试。') }}
          </p>
          <div v-for="(rule, i) in retryRules" :key="rule.key" class="retry-row">
            <CatalogPicker :model-value="rule.providerId || ''" :load-page="providerPage" :label="tr('重试供应商 {0}', i + 1)"
              :empty-label="tr('全部供应商')" :disabled="busy" @update:model-value="rule.providerId = $event || null" />
            <input v-model.number="rule.status" class="input num" type="number" min="400" max="599" required :placeholder="tr('状态码')" />
            <input v-model="rule.messageContains" class="input" maxlength="512" :placeholder="tr('消息包含片段（留空=全部）')" />
            <input v-model.number="rule.maxRetries" class="input num" type="number" min="0" required :placeholder="tr('额外次数')" />
            <div style="display: flex; gap: 4px">
              <button class="btn btn-sm btn-icon" type="button" :title="tr('上移')" :disabled="i === 0" @click="moveRetry(i, -1)">
                <ArrowUp :size="13" :stroke-width="1.8" />
              </button>
              <button class="btn btn-sm btn-icon" type="button" :title="tr('下移')" :disabled="i === retryRules.length - 1" @click="moveRetry(i, 1)">
                <ArrowDown :size="13" :stroke-width="1.8" />
              </button>
              <button class="btn btn-sm btn-danger btn-icon" type="button" :title="tr('移除')" @click="retryRules.splice(i, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
          </div>
          <div style="display: flex; justify-content: space-between; margin-top: 14px">
            <button class="btn" type="button" @click="retryRules.push({ key: ++retryRowKey, providerId: null, status: 429, messageContains: null, maxRetries: 1 })">
              <Plus :size="14" :stroke-width="2" />
              <span>{{ tr('添加规则') }}</span>
            </button>
            <button class="btn btn-primary" type="submit" :disabled="!retryDirty || busy || !retryEtag">
              <Save :size="14" :stroke-width="1.8" />
              <span>{{ tr('保存规则') }}</span>
            </button>
          </div>
        </form>
      </div>
    </template>

    <dialog ref="poolDialog" class="modal" @click.self="poolDialog?.close()" @close="poolOpen = false">
      <form class="modal-inner" @submit.prevent="savePool">
        <div class="modal-header">
          <h3>{{ tr('配置业务候选池') }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="poolDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field">
              <label for="routing-scope">{{ tr('归属层级') }}</label>
              <select id="routing-scope" :value="poolForm.scopeType" class="select" @change="changeScope($event.target.value)">
                <option value="team">{{ tr('指定团队') }}</option>
                <option value="group">{{ tr('指定客户组') }}</option>
                <option value="platform">{{ tr('整个平台') }}</option>
              </select>
            </div>
            <div v-if="poolForm.scopeType === 'team'" class="field">
              <label>{{ tr('团队') }}</label>
              <CatalogPicker v-if="canReadTeams" v-model="poolForm.teamId" name-first :load-page="teamPage" :label="tr('团队')" @select="rememberTeam" />
              <template v-else>
                <input v-model.trim="poolForm.teamId" class="input mono" :aria-label="tr('团队')" :placeholder="tr('输入团队 ID')" required />
                <span class="hint">{{ tr('搜索团队需要账号管理权限，可填写已知团队 ID。') }}</span>
              </template>
            </div>
            <div v-else-if="poolForm.scopeType === 'group'" class="field">
              <label>{{ tr('客户组 ID') }}</label>
              <CatalogPicker v-if="canReadGroups" v-model="poolForm.groupId" :load-page="groupPage" :label="tr('客户组 ID')" />
              <template v-else>
                <input v-model.trim="poolForm.groupId" class="input mono" :aria-label="tr('客户组 ID')" placeholder="enterprise-vip" required />
                <span class="hint">{{ tr('搜索客户组需要定价或审计权限，可填写已知客户组 ID。') }}</span>
              </template>
            </div>
            <div class="field">
              <label>{{ tr('公开模型') }}</label>
              <CatalogPicker v-model="poolForm.publicModel" :load-page="publicationPage" :label="tr('公开模型')" />
            </div>
            <div class="field">
              <label for="routing-api">{{ tr('开放协议 API') }}</label>
              <select id="routing-api" v-model="poolForm.api" class="select mono">
                <option v-for="api in allProtocols" :key="api" :value="api">{{ api }}</option>
              </select>
            </div>
          </div>
          <div class="field">
            <label>{{ tr('业务标识 X-Business-Id（留空表示该层级的默认业务池）') }}</label>
            <input v-model="poolForm.businessId" class="input mono" maxlength="128" :placeholder="tr('例如 support-chat 或 offline-eval')" />
          </div>
          <div v-if="formMissingDefaultPool && !preview" class="alert alert-warn" role="alert" style="margin: 0; display: flex; align-items: flex-start; gap: 8px">
            <AlertTriangle :size="15" style="flex-shrink: 0; margin-top: 2px" />
            <div>
              {{ tr('草稿生效后，当前模型和协议将没有平台级默认池。请先试算未传业务标识的客户端会受到什么影响。') }}
            </div>
          </div>
          <div class="field">
            <label>{{ tr('候选接入点顺序') }}</label>
            <CatalogPicker :model-value="memberIds" :items="poolOptions || []" :label="tr('候选接入点顺序')"
              :disabled="!poolOptions" @update:model-value="setMembers" />
            <span v-if="!poolForm.publicModel" class="hint">{{ tr('请先选择公开模型和协议。') }}</span>
            <span v-else-if="loadingOptions" class="hint" role="status">{{ tr('加载中…') }}</span>
            <div v-else-if="optionsFailed" role="alert">
              {{ tr('无法加载选项') }}
              <button type="button" class="btn btn-sm" @click="loadPoolOptions">{{ tr('重试') }}</button>
            </div>
            <span v-else-if="!poolOptions?.length" class="choice-warning" role="status">{{ tr('该模型在此协议下没有可用的接入点。') }}</span>
            <span v-else class="hint">{{ tr('只列出此模型已发布且通过协议校验的接入点。新增候选排在末尾。') }}</span>
            <details v-if="poolOptions?.length">
              <summary>{{ tr('批量替换顺序') }}</summary>
              <label for="pool-endpoints">{{ tr('每行一个接入点 ID，或用逗号分隔。重复项只保留首次出现的位置。') }}</label>
              <textarea id="pool-endpoints" v-model.lazy="poolForm.endpointsText" class="textarea mono" rows="3" @input="clearPreview" />
            </details>
            <p v-if="!optionsFailed && !loadingOptions && invalidIds.length" role="alert" class="choice-warning">
              {{ tr('请移除该模型和协议下不可用的接入点：{0}', invalidIds.join(tr('、'))) }}
            </p>
            <ol v-if="memberIds.length" class="member-order">
              <li v-for="(id, i) in memberIds" :key="id">
                <span class="mono">{{ i + 1 }}. {{ id }}</span>
                <div class="member-actions">
                  <button class="btn btn-sm btn-icon" type="button" :aria-label="tr('上移 {0}', id)" :title="tr('上移')" :disabled="i === 0" @click="moveMember(i, -1)">
                    <ArrowUp :size="14" />
                  </button>
                  <button class="btn btn-sm btn-icon" type="button" :aria-label="tr('下移 {0}', id)" :title="tr('下移')" :disabled="i === memberIds.length - 1" @click="moveMember(i, 1)">
                    <ArrowDown :size="14" />
                  </button>
                  <button class="btn btn-sm btn-icon btn-danger" type="button" :aria-label="tr('移除 {0}', id)" :title="tr('移除')" @click="poolForm.memberRows.splice(i, 1)">
                    <Trash2 :size="14" />
                  </button>
                </div>
              </li>
            </ol>
          </div>

          <div class="field" style="padding: 12px; border-radius: 9px; background: var(--surface-subtle); border: 1px solid var(--border-subtle)">
            <div style="display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 8px">
              <label style="display: inline-flex; align-items: center; gap: 8px; margin: 0; cursor: pointer">
                <input v-model="poolForm.enableRouting" type="checkbox" class="switch" />
                <strong>{{ tr('启用动态加权选路 (routing)') }}</strong>
              </label>
              <button v-if="hasSavedRouting" type="button" class="btn btn-sm btn-danger" :disabled="submitting" @click="clearPoolRouting">{{ tr('清除动态选路') }}</button>
            </div>
            <span v-if="hasSavedRouting && !poolForm.enableRouting" class="hint">{{ tr('保存时保留已有策略和剩余成员的参数。点击「清除动态选路」会立即删除已保存的策略。') }}</span>
            <p v-if="tooManyMembers" class="choice-warning" role="alert">{{ tr('动态选路最多支持 512 个接入点。') }}</p>
            <template v-if="poolForm.enableRouting">
              <div class="form-grid" style="margin-bottom: 10px">
                <div class="field"><label>{{ tr('比价基准 (priceBasis)') }}</label><select v-model="poolForm.priceBasis" class="select"><option value="SALE">{{ tr('对客售价 (SALE)') }}</option><option value="PURCHASE" :disabled="!hasPerm('pricing')">{{ tr('采购成本 (PURCHASE)') }}</option></select>
                  <span v-if="!hasPerm('pricing')" class="hint">{{ tr('按采购成本选路需要定价权限。') }}</span>
                </div>
                <div class="field"><label>{{ tr('TTFT 权重') }}</label><input v-model.number="poolForm.ttftWeight" type="number" step="any" min="0" max="1000" required class="input num" /></div>
                <div class="field"><label>{{ tr('价格权重') }}</label><input v-model.number="poolForm.priceWeight" type="number" step="any" min="0" max="1000" required class="input num" /></div>
                <div class="field"><label>{{ tr('繁忙惩罚权重 (busy)') }}</label><input v-model.number="poolForm.busyWeight" type="number" step="any" min="0" max="1000" required class="input num" /></div>
              </div>
              <div v-if="poolForm.memberRows.length" class="table-wrap">
                <table class="data-table">
                  <thead><tr><th>{{ tr('接入点') }}</th><th style="width: 110px">{{ tr('优先级') }}</th><th style="width: 110px">{{ tr('权重') }}</th></tr></thead>
                  <tbody>
                    <tr v-for="m in poolForm.memberRows" :key="m.endpointId">
                      <td class="mono member-id">{{ m.endpointId }}</td>
                      <td><input v-model.number="m.priority" :aria-label="tr('{0} 优先级', m.endpointId)" type="number" min="0" max="1000" required class="input num" style="height: 28px" /></td>
                      <td><input v-model.number="m.weight" :aria-label="tr('{0} 权重', m.endpointId)" type="number" min="0.001" max="1000" step="any" required class="input num" style="height: 28px" /></td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>
          </div>
          <section v-if="preview" ref="previewPanel" tabindex="-1" class="impact" aria-live="polite">
            <strong>{{ tr('{0} · 近 24 小时', adminSession.mode === 'demo' ? demoHints.routing : tr('保存前试算')) }}</strong>
            <p v-if="preview.legacyCalls == null">{{ tr('当前受众缺少可核实的记录，无法统计未传业务标识和新增拒绝次数。') }}</p>
            <p v-else>{{ tr('当前受众中已确认') }} <strong>{{ preview.legacyCalls }}</strong> {{ tr('次未传业务标识，按草稿预计新增拒绝') }} <strong>{{ preview.newlyDeniedCalls }}</strong> {{ tr('次。') }}</p>
            <p v-if="preview.unknownCalls" class="impact-note">{{ tr('同一协议有 {0} 次缺少模型或选路记录，无法核实，未计入上方统计。', preview.unknownCalls) }}</p>
            <div class="table-wrap">
              <table class="data-table">
                <thead><tr><th>{{ tr('样例') }}</th><th>{{ tr('保存前') }}</th><th>{{ tr('保存后') }}</th></tr></thead>
                <tbody>
                  <tr v-for="sample in preview.samples" :key="sample.kind">
                    <th scope="row">{{ sampleLabels[sample.kind] }}<div class="mono impact-note">{{ sample.businessId || tr('未传') }}</div></th>
                    <td v-for="side in ['before', 'after']" :key="side">
                      <strong :class="{ denied: !sample[side].allowed }">{{ matchLabel(sample[side]) }}</strong>
                      <div class="mono impact-note">{{ sample[side].endpoints?.join(tr('、')) }}</div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p class="impact-note">{{ tr('仅核对业务池与已发布候选。样例按所选层级及其上级匹配，历史统计按当前团队和客户组逐一核对。') }}</p>
            <div v-if="needsConsent" class="alert alert-warn" role="alert">
              <strong>{{ tr('未传 X-Business-Id 的请求将开始被拒绝。') }}</strong>
              <p v-if="preview.platformDefaultLost">{{ tr('同模型和协议下，其他没有适用默认池的团队也会受影响。') }}</p>
              <p v-if="preview.teamOverrideLost">{{ tr('此客户组内有团队的默认池与草稿没有共同的接入点。') }}</p>
              <p v-if="previousLoss">
                {{ tr('原默认池失效 · {0} / {1} · {2}。', previousLoss.publicModel, previousLoss.api, previousLoss.teamId ? tr('团队 ') + previousLoss.teamId : previousLoss.groupId ? tr('客户组 ') + previousLoss.groupId : tr('平台')) }}
                <template v-if="previousLoss.newlyDeniedCalls == null">{{ tr('原范围缺少完整记录，无法统计影响次数。') }}</template>
                <template v-else>{{ tr('原范围内可核实的新增拒绝 {0} 次，与当前范围可能重叠，请勿相加。', previousLoss.newlyDeniedCalls) }}</template>
              </p>
              <p>{{ tr('建议先补默认池，业务标识留空，并保留可用接入点。') }}</p>
              <label><input v-model="riskAccepted" type="checkbox" /> {{ tr('我已确认拒绝风险，仍要保存') }}</label>
            </div>
            <p v-else-if="!legacy?.after.allowed" class="alert alert-warn">{{ tr('当前样例已被拒绝，保存后仍无可用的默认池。') }}</p>
          </section>
          <p v-if="previewError" role="alert" class="alert alert-danger">{{ previewError }}</p>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="poolDialog?.close()">{{ tr('取消') }}</button>
          <button v-if="preview" class="btn" type="button" :disabled="submitting" @click="clearPreview(); savePool()">{{ tr('重新试算') }}</button>
          <button class="btn btn-primary" type="submit" :disabled="submitting || invalidPool || (needsConsent && !riskAccepted)">
            {{ !preview ? (submitting ? tr('试算中…') : tr('试算影响')) : submitting ? tr('保存中…') : tr('确认保存') }}
          </button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.pool-guide { margin: 12px 16px; color: var(--text-secondary); font-size: 13px; overflow-wrap: anywhere; }
.member-order { display: grid; grid-template-columns: minmax(0, 1fr); gap: 5px; padding: 0; margin: 4px 0 0; }
.member-order li, .member-actions { display: flex; align-items: center; gap: 6px; }
.member-order li { justify-content: space-between; font-size: 13px; }
.member-id, .member-order span, .choice-warning { overflow-wrap: anywhere; white-space: normal; }
.choice-warning { margin: 4px 0; font-size: 13px; color: var(--danger); }
.modal-body > * { flex-shrink: 0; }
details { font-size: 13px; }
summary { cursor: pointer; color: var(--accent); }
details[open] summary { margin-bottom: 6px; }
.tabs, .card-header { flex-wrap: wrap; }
.impact { display: grid; grid-template-columns: minmax(0, 1fr); gap: 8px; flex-shrink: 0; font-size: 13px; line-height: 1.6; scroll-margin: 12px; }
.impact p { margin: 0; }
.impact .alert { display: grid; gap: 6px; margin: 0; }
.impact th, .impact td { vertical-align: top; white-space: normal; overflow-wrap: anywhere; }
.impact .denied { color: var(--danger); }
.impact-note { color: var(--text-secondary); font-size: 12px; }
.modal-footer { flex-wrap: wrap; }
.override-row {
  display: grid;
  grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr) auto;
  gap: 8px;
  margin-bottom: 8px;
}
.retry-row {
  display: grid;
  grid-template-columns: minmax(0, 1.4fr) 90px minmax(0, 1.3fr) 90px auto;
  gap: 8px;
  padding: 8px 0;
  border-top: 1px solid var(--border);
  align-items: center;
}
@media (max-width: 820px) {
  .override-row, .retry-row { grid-template-columns: minmax(0, 1fr); }
}
</style>
