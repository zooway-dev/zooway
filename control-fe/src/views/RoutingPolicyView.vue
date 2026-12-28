<script setup>
import RowDelete from '../components/RowDelete.vue'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import EntityTag from '../../../common-fe/src/components/EntityTag.vue'
import { locale, tr } from '../i18n/index.js'
import { purchaseBasisLabel } from '../i18n/en/routing.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { AlertTriangle, ArrowDown, ArrowUp, Pencil, Plus, RefreshCw, Save, Trash2, X } from 'lucide-vue-next'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import { allProtocols } from '../components/catalog/catalogOptions.js'
import { endpointPage, publicationPage, teamPage, useTeamLabels } from '../components/catalog/routingChoices.js'
import { adminSession, controlApi, hasAnyPerm, hasPerm, uuid } from '../api/client.js'
import { findMissingDefaultPoolGroups, hasPlatformDefaultPool, isNamedPoolMissingPlatformDefault } from '../utils/format.js'
import { ElAlert, ElButton, ElCheckbox, ElDisclosure, ElInput, ElOption, ElSelect, ElSwitch, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['toast'])

const ROUTING_TABS = ['pools', 'failover', 'retry']
const resolveRoutingTab = raw => ROUTING_TABS.includes(raw) ? raw : 'pools'
const tab = ref(resolveRoutingTab(props.initialFilter?.tab))
watch(() => props.initialFilter?.tab, next => { tab.value = resolveRoutingTab(next) })
const routingPageMeta = computed(() => ({
  pools: {
    title: tr('业务候选池'),
    subtitle: tr('按业务上下文（X-Business-Id）、团队或客户组维护候选线路顺序与动态加权选路规则。'),
  },
  failover: {
    title: tr('对话故障切换'),
    subtitle: tr('配置对话请求遇到上游 4xx / 5xx 状态码时的全局默认与单接入点换站切换规则。'),
  },
  retry: {
    title: tr('异步任务补偿'),
    subtitle: tr('配置供应商或全局级异步任务异常补偿重试条件与额外尝试次数。'),
  },
}[tab.value]))
const busy = ref(false)
const canReadGroups = computed(() => hasAnyPerm(['pricing', 'audit']))
const { canReadTeams, rememberTeam, teamLabel, isBuiltInTeam } = useTeamLabels()

// Business pools
const pools = ref([])
const poolsFailed = ref(false)
const poolPage = ref(1)
const poolPageSize = ref(10)
const pagedPools = computed(() => pools.value.slice((poolPage.value - 1) * poolPageSize.value, poolPage.value * poolPageSize.value))
const missingDefaultGroups = computed(() => findMissingDefaultPoolGroups(pools.value))
const poolDialog = ref(null)
const poolOpen = ref(false)
const poolAdvancedOpen = ref(false)
const hasSavedRouting = ref(false)
const poolForm = reactive({
  id: '',
  isExisting: false,
  scopeType: 'platform',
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
const selectedTeamChoices = computed(() => {
  if (!poolForm.teamId || !canReadTeams.value) return []
  const name = teamLabel(poolForm.teamId)
  if (!name || name === poolForm.teamId) return []
  return [{ id: poolForm.teamId, name, diagnostic: isBuiltInTeam(poolForm.teamId) }]
})
const poolAdvancedCustomized = computed(() => Boolean(
  poolForm.scopeType !== 'platform'
  || poolForm.businessId.trim()
  || poolForm.enableRouting
  || hasSavedRouting.value,
))
const poolAdvancedSummary = computed(() => {
  if (!poolAdvancedCustomized.value) return tr('默认：整个平台 · 顺序选路')
  const parts = []
  if (poolForm.scopeType === 'team') {
    parts.push(poolForm.teamId ? tr('团队: {0}', teamLabel(poolForm.teamId)) : tr('指定团队'))
  } else if (poolForm.scopeType === 'group') {
    parts.push(poolForm.groupId.trim() ? tr('客户组: {0}', poolForm.groupId.trim()) : tr('指定客户组'))
  } else {
    parts.push(tr('整个平台'))
  }
  if (poolForm.businessId.trim()) parts.push(poolForm.businessId.trim())
  if (poolForm.enableRouting || hasSavedRouting.value) parts.push(tr('动态加权'))
  return parts.join(' · ')
})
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
    if (hasPerm('accounts') && pools.value.some(p => p.teamId)) {
      controlApi.getAccountPage('teams', 1, 100).then(page => {
        if (current !== loadRevision || !hasPerm('accounts')) return
        for (const team of page?.items || []) rememberTeam(team)
      }).catch(() => {})
    }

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
    poolAdvancedOpen.value = Boolean(existing.teamId || existing.groupId || existing.businessId || existing.routing)
  } else {
    poolForm.id = uuid()
    poolForm.isExisting = false
    poolForm.scopeType = 'platform'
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
    poolAdvancedOpen.value = false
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
    poolAdvancedOpen.value = true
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
    emit('toast', tr('异步任务补偿规则已保存'))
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
        <h1>{{ routingPageMeta.title }}</h1>
        <p>{{ routingPageMeta.subtitle }}</p>
      </div>
      <ElButton class="btn" @click="loadAll" :disabled="busy">
        <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: busy }" />
        <span>{{ tr('重新载入') }}</span>
      </ElButton>
    </div>

    <template v-if="tab === 'pools'">
      <div class="card">
        <div class="card-header">
          <h2>{{ tr('业务路由池') }}</h2>
          <ElButton class="btn btn-primary btn-sm" :disabled="busy || submitting || poolsFailed" @click="openPoolModal()">
            <Plus :size="14" :stroke-width="2" />
            <span>{{ tr('新增业务池') }}</span>
          </ElButton>
        </div>
        <p class="pool-guide">
          {{ tr('按团队、客户组或整个平台配置路由池。客户端可通过请求头指定业务，例如') }}
          <code class="mono">X-Business-Id: support-chat</code>
        </p>
        <div
          v-if="missingDefaultGroups.length"
          class="missing-default-banner"
          role="alert"
        >
          <div class="mdb-copy">
            <AlertTriangle :size="15" class="mdb-icon" aria-hidden="true" />
            <span>
              <strong>{{ tr('缺少平台默认兜底池提醒：') }}</strong>
              {{ tr('以下模型和协议缺少平台默认池。未传') }} <code class="mono">X-Business-Id</code> {{ tr('的请求若也没有适用的团队或客户组默认池，将被拒绝。可先补建平台默认池。') }}
            </span>
          </div>
          <div class="mdb-actions">
            <div
              v-for="g in missingDefaultGroups"
              :key="`${g.publicModel}:${g.api}`"
              class="mdb-item"
            >
              <span class="mono mdb-target">{{ g.publicModel }} · {{ g.api }}</span>
              <ElButton
                class="btn btn-sm mdb-btn"
                :disabled="busy || submitting"
                @click="openCreateDefaultPool(g)"
              >
                <Plus :size="12" aria-hidden="true" />
                <span>{{ tr('补建默认池') }}</span>
              </ElButton>
            </div>
          </div>
        </div>
        <div class="table-wrap">
          <ElTable
            :data="pagedPools"
            class="u-width-full"
            :empty-text="busy ? tr('加载中…') : poolsFailed ? tr('无法读取业务路由池，请重新载入。') : tr('尚未配置业务候选池，将沿用模型发布默认顺序。')"
          >
            <ElTableColumn :label="tr('作用范围')" min-width="190">
              <template #default="{ row: p }">
                <template v-if="p.teamId">
                  <EntityTag type="primary" :text="tr('团队: {0}', teamLabel(p.teamId))" :detail="p.teamId" />
                  <ElTag v-if="isBuiltInTeam(p.teamId)" type="info" effect="light" size="small" class="u-ml-2">{{ tr('内置') }}</ElTag>
                </template>
                <ElTag v-else-if="p.groupId" type="primary" effect="light" size="small">{{ tr('客户组: {0}', p.groupId) }}</ElTag>
                <ElTag v-else type="info" effect="light" size="small">{{ tr('整个平台') }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('公开模型 / API')" min-width="175">
              <template #default="{ row: p }">
                <div class="mono u-semibold">{{ p.publicModel }}</div>
                <div class="mono u-caption">{{ p.api }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('业务标识 (X-Business-Id)')" min-width="175">
              <template #default="{ row: p }">
                <span class="mono">{{ p.businessId || tr('默认池') }}</span>
                <ElTooltip v-if="rowMissingDefaultPool(p)" :content="tr('该模型和协议缺少平台默认池，未传业务标识且没有团队或客户组默认池的请求将被拒绝')">
                  <ElTag type="warning" effect="light" size="small" class="u-ml-2 u-inherit-font">
                    {{ tr('缺默认池') }}
                  </ElTag>
                </ElTooltip>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('候选接入点顺序')" min-width="230">
              <template #default="{ row: p }">
                <div class="u-actions u-gap-2">
                  <EntityTag v-for="(ep, i) in p.endpoints || []" :key="ep" :ordinal="i + 1" :text="ep" mono />
                  <ElTag v-if="p.routing" type="primary" effect="light" size="small">{{ tr('动态选路 ({0})', p.routing.priceBasis || 'SALE') }}</ElTag>
                  <ElTag v-if="p.cacheAffinityRisk" type="warning" effect="light" size="small">{{ tr('缓存亲和风险') }}</ElTag>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')" width="175">
              <template #default="{ row: p }">
                <div class="pool-row-actions">
                  <ElButton size="small" :disabled="busy || submitting" @click="openPoolModal(p)">
                    <Pencil :size="13" :stroke-width="1.8" />
                    <span>{{ tr('编辑') }}</span>
                  </ElButton>
                  <RowDelete :key="p.id" :label="tr('删除业务池')" :disabled="busy || submitting"
                    :message="tr('确认删除「{0}」用于 {1} 的业务池「{2}」？', p.teamId ? teamLabel(p.teamId) : p.groupId || tr('整个平台'), p.publicModel + ' · ' + p.api, p.businessId || tr('默认池'))"
                    @confirm="removePool(p.id)" />
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
        <PaginationBar v-model:page="poolPage" v-model:page-size="poolPageSize" :total="pools.length" />
      </div>
    </template>

    <template v-else-if="tab === 'failover'">
      <div class="card">
        <div class="card-header">
          <h2>{{ tr('对话换站状态码策略（Chat / Responses / Messages）') }}</h2>
        </div>
        <form class="card-body u-stack u-gap-4" @submit.prevent="saveFailover">
          <ElAlert type="info" :closable="false" show-icon>
            {{ tr('仅允许配置供应商完整返回的') }} <strong>429</strong> {{ tr('或') }} <strong>500–599</strong>{{ tr('。本地超时、半包、SSE 已提交后不会换站；endpoint 覆盖清单会整组替换默认清单。') }}
          </ElAlert>
          <div class="field">
            <label>{{ tr('全局默认换站状态码') }}</label>
            <ElInput v-model="failover.defaultStatusesText" class="mono u-limit-w-search" :placeholder="tr('例如：429, 503')" />
            <span class="field-focus-tip">{{ tr('多个状态码用逗号分隔，留空表示默认关闭状态码换站') }}</span>
          </div>

          <div>
            <div class="u-row u-between u-mb-3">
              <strong class="u-size-13">{{ tr('按接入点单独覆盖') }}</strong>
              <ElButton class="btn btn-sm" @click="failover.overrides.push({ key: ++overrideKey, endpointId: '', statusesText: '429, 503' })">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('添加覆盖') }}</span>
              </ElButton>
            </div>
            <div v-for="(row, idx) in failover.overrides" :key="row.key" class="override-row">
              <CatalogPicker v-model="row.endpointId" :load-page="endpointPage" :label="tr('换站接入点 {0}', idx + 1)" :disabled="busy" />
              <ElInput v-model="row.statusesText" class="mono" :aria-label="tr('状态码')" :placeholder="tr('如：{0}', '429, 500, 503')" />
              <ElButton class="btn btn-sm btn-danger btn-icon" :aria-label="tr('移除')" @click="failover.overrides.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </ElButton>
            </div>
            <p v-if="invalidOverride" class="choice-warning" role="alert">{{ tr('请为每条换站规则选择不同的接入点。') }}</p>
          </div>

          <div>
            <ElButton class="btn btn-primary" native-type="submit" :disabled="busy || !failoverEtag || invalidOverride">
              <Save :size="14" :stroke-width="1.8" />
              <span>{{ tr('保存对话换站策略') }}</span>
            </ElButton>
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
        </div>
        <form class="card-body" @submit.prevent="saveRetryRules">
          <p class="u-after-block u-secondary">
            {{ tr('供应商专属规则优先；同一范围内含消息片段的规则优先（区分大小写）；多个片段命中时按自上而下顺序选择。额外次数填 0 可关闭该条件重试。') }}
          </p>
          <div v-if="retryRules.length" class="retry-head" aria-hidden="true">
            <span>{{ tr('供应商') }}</span>
            <span>{{ tr('状态码') }}</span>
            <span>{{ tr('消息片段') }}</span>
            <span>{{ tr('额外次数') }}</span>
            <span>{{ tr('操作') }}</span>
          </div>
          <div v-for="(rule, i) in retryRules" :key="rule.key" class="retry-row">
            <CatalogPicker :model-value="rule.providerId || ''" :load-page="providerPage" :label="tr('重试供应商 {0}', i + 1)"
              :empty-label="tr('全部供应商')" :disabled="busy" @update:model-value="rule.providerId = $event || null" />
            <ElInput v-model.number="rule.status" class="num" type="number" min="400" max="599" required :placeholder="tr('状态码')" />
            <ElInput v-model="rule.messageContains" maxlength="512" :placeholder="tr('消息包含片段（留空=全部）')" />
            <ElInput v-model.number="rule.maxRetries" class="num" type="number" min="0" required :placeholder="tr('额外次数')" />
            <div class="u-flex u-gap-2">
              <ElButton class="btn btn-sm btn-icon" :aria-label="tr('上移')" :disabled="i === 0" @click="moveRetry(i, -1)">
                <ArrowUp :size="13" :stroke-width="1.8" />
              </ElButton>
              <ElButton class="btn btn-sm btn-icon" :aria-label="tr('下移')" :disabled="i === retryRules.length - 1" @click="moveRetry(i, 1)">
                <ArrowDown :size="13" :stroke-width="1.8" />
              </ElButton>
              <ElButton class="btn btn-sm btn-danger btn-icon" :aria-label="tr('移除')" @click="retryRules.splice(i, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </ElButton>
            </div>
          </div>
          <div class="u-flex u-between u-mt-4">
            <ElButton class="btn" @click="retryRules.push({ key: ++retryRowKey, providerId: null, status: 429, messageContains: null, maxRetries: 1 })">
              <Plus :size="14" :stroke-width="2" />
              <span>{{ tr('添加规则') }}</span>
            </ElButton>
            <ElButton class="btn btn-primary" native-type="submit" :disabled="!retryDirty || busy || !retryEtag">
              <Save :size="14" :stroke-width="1.8" />
              <span>{{ tr('保存规则') }}</span>
            </ElButton>
          </div>
        </form>
      </div>
    </template>

    <EditorDialog ref="poolDialog" class="modal" drawer size="lg" aria-labelledby="pool-editor-title" @close="poolOpen = false">
      <form class="modal-inner" @submit.prevent="savePool">
        <div class="modal-header">
          <h3 id="pool-editor-title">{{ tr('配置业务候选池') }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="poolDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </ElButton>
        </div>
        <div class="modal-body form-grid form-rows">
          <div class="form-grid">
            <div class="field">
              <label>{{ tr('公开模型') }}</label>
              <CatalogPicker v-model="poolForm.publicModel" :load-page="publicationPage" :label="tr('公开模型')" />
            </div>
            <div class="field">
              <label for="routing-api">{{ tr('开放协议 API') }}</label>
              <ElSelect
                id="routing-api"
                v-model="poolForm.api"
                class="mono"
                :aria-label="tr('开放协议 API')"
                :teleported="false"
                popper-class="zw-select-popper"
              >
                <ElOption v-for="api in allProtocols" :key="api" :value="api" :label="api" />
              </ElSelect>
            </div>
          </div>

          <ElAlert v-if="formMissingDefaultPool && !preview" type="warning" :closable="false" show-icon>
            {{ tr('草稿生效后，当前模型和协议将没有平台级默认池。请先试算未传业务标识的客户端会受到什么影响。') }}
          </ElAlert>

          <div class="field">
            <label>{{ tr('候选接入点顺序') }}</label>
            <CatalogPicker :model-value="memberIds" :items="poolOptions || []" :label="tr('候选接入点顺序')"
              :disabled="!poolOptions" @update:model-value="setMembers" />
            <span v-if="!poolForm.publicModel" class="hint">{{ tr('请先选择公开模型和协议。') }}</span>
            <span v-else-if="loadingOptions" class="hint" role="status">{{ tr('加载中…') }}</span>
            <div v-else-if="optionsFailed" role="alert">
              {{ tr('无法加载选项') }}
              <ElButton class="btn btn-sm" @click="loadPoolOptions">{{ tr('重试') }}</ElButton>
            </div>
            <span v-else-if="!poolOptions?.length" class="choice-warning" role="status">{{ tr('该模型在此协议下没有可用的接入点。') }}</span>
            <span v-else class="hint">{{ tr('只列出此模型已发布且通过协议校验的接入点。新增候选排在末尾。') }}</span>
            <p v-if="!optionsFailed && !loadingOptions && invalidIds.length" role="alert" class="choice-warning">
              {{ tr('请移除该模型和协议下不可用的接入点：{0}', invalidIds.join(tr('、'))) }}
            </p>
            <ol v-if="memberIds.length" class="member-order">
              <li v-for="(id, i) in memberIds" :key="id">
                <span class="mono">{{ i + 1 }}. {{ id }}</span>
                <div class="member-actions">
                  <ElTooltip :content="tr('上移')">
                    <ElButton class="btn btn-sm btn-icon" :aria-label="tr('上移 {0}', id)" :disabled="i === 0" @click="moveMember(i, -1)">
                      <ArrowUp :size="14" />
                    </ElButton>
                  </ElTooltip>
                  <ElTooltip :content="tr('下移')">
                    <ElButton class="btn btn-sm btn-icon" :aria-label="tr('下移 {0}', id)" :disabled="i === memberIds.length - 1" @click="moveMember(i, 1)">
                      <ArrowDown :size="14" />
                    </ElButton>
                  </ElTooltip>
                  <ElTooltip :content="tr('移除')">
                    <ElButton class="btn btn-sm btn-icon btn-danger" :aria-label="tr('移除 {0}', id)" @click="poolForm.memberRows.splice(i, 1)">
                      <Trash2 :size="14" />
                    </ElButton>
                  </ElTooltip>
                </div>
              </li>
            </ol>
          </div>

          <ElDisclosure
            class="adv-disclosure"
            data-advanced="routing-pool"
            v-model:open="poolAdvancedOpen"
          >
            <template #title>
              <div class="adv-summary-main">
                <span class="adv-title">{{ tr('高级设置') }}</span>
                <span class="adv-subtitle">{{ tr('按团队/客户组分层、业务标识、批量排序与动态加权选路') }}</span>
              </div>
              <div class="adv-summary-side">
                <ElTag v-if="poolAdvancedCustomized" type="primary" effect="light" size="small">{{ poolAdvancedSummary }}</ElTag>
                <span v-else class="adv-default-hint">{{ poolAdvancedSummary }}</span>
              </div>
            </template>
            <div class="form-grid form-rows">
              <div class="form-stack">
                <div class="field">
                  <label for="routing-scope">{{ tr('归属层级') }}</label>
                  <ElSelect
                    id="routing-scope"
                    :model-value="poolForm.scopeType"
                    :aria-label="tr('归属层级')"
                    :teleported="false"
                    popper-class="zw-select-popper"
                    @update:model-value="changeScope($event)"
                  >
                    <ElOption value="platform" :label="tr('整个平台')" />
                    <ElOption value="team" :label="tr('指定团队')" />
                    <ElOption value="group" :label="tr('指定客户组')" />
                  </ElSelect>
                </div>
                <div v-if="poolForm.scopeType === 'team'" class="field">
                  <label>{{ tr('团队') }}</label>
                  <CatalogPicker v-if="canReadTeams" v-model="poolForm.teamId" name-first :items="selectedTeamChoices" :load-page="teamPage" :label="tr('团队')" @select="rememberTeam" />
                  <template v-else>
                    <ElInput v-model.trim="poolForm.teamId" class="mono" :aria-label="tr('团队')" :placeholder="tr('输入团队 ID')" required />
                    <span class="hint">{{ tr('搜索团队需要账号管理权限，可填写已知团队 ID。') }}</span>
                  </template>
                </div>
                <div v-else-if="poolForm.scopeType === 'group'" class="field">
                  <label>{{ tr('客户组 ID') }}</label>
                  <CatalogPicker v-if="canReadGroups" v-model="poolForm.groupId" :load-page="groupPage" :label="tr('客户组 ID')" />
                  <template v-else>
                    <ElInput v-model.trim="poolForm.groupId" class="mono" :aria-label="tr('客户组 ID')" :placeholder="tr('如：{0}', 'enterprise-vip')" required />
                    <span class="hint">{{ tr('搜索客户组需要定价或审计权限，可填写已知客户组 ID。') }}</span>
                  </template>
                </div>
              </div>

              <div class="field">
                <label>{{ tr('业务标识') }}</label>
                <ElInput v-model="poolForm.businessId" class="mono" maxlength="128" :placeholder="tr('如 support-chat')" />
                <span class="field-focus-tip">{{ tr('对应请求头 X-Business-Id，留空表示该层级的默认业务池') }}</span>
              </div>

              <div v-if="poolOptions?.length" class="field">
                <label for="pool-endpoints">{{ tr('批量替换顺序') }}</label>
                <ElInput id="pool-endpoints" v-model.lazy="poolForm.endpointsText" type="textarea" class="mono" :rows="3" @input="clearPreview" />
                <span class="hint">{{ tr('每行一个接入点 ID，或用逗号分隔。重复项只保留首次出现的位置。') }}</span>
              </div>

              <div class="form-grid form-rows routing-weight-box">
                <div class="field">
                  <label for="routing-enable-dynamic" class="u-clickable"><strong>{{ tr('动态加权') }}</strong></label>
                  <div class="field-action u-between">
                    <ElSwitch id="routing-enable-dynamic" v-model="poolForm.enableRouting" :aria-label="tr('动态加权')" />
                    <ElButton v-if="hasSavedRouting" class="btn btn-sm btn-danger" :disabled="submitting" @click="clearPoolRouting">{{ tr('清除动态选路') }}</ElButton>
                  </div>
                </div>
                <span v-if="hasSavedRouting && !poolForm.enableRouting" class="hint">{{ tr('保存时保留已有策略和剩余成员的参数。点击「清除动态选路」会立即删除已保存的策略。') }}</span>
                <p v-if="tooManyMembers" class="choice-warning" role="alert">{{ tr('动态选路最多支持 512 个接入点。') }}</p>
                <template v-if="poolForm.enableRouting">
                  <div class="form-grid u-mb-3">
                    <div class="field">
                      <label>{{ tr('比价基准') }}</label>
                      <ElSelect
                        v-model="poolForm.priceBasis"
                        :aria-label="tr('比价基准')"
                        :teleported="false"
                        popper-class="zw-select-popper"
                      >
                        <ElOption value="SALE" :label="tr('对客售价')" />
                        <ElOption value="PURCHASE" :label="locale === 'en' ? purchaseBasisLabel : tr('采购成本')" :disabled="!hasPerm('pricing')" />
                      </ElSelect>
                      <span v-if="!hasPerm('pricing')" class="hint">{{ tr('按采购成本选路需要定价权限。') }}</span>
                    </div>
                    <div class="field"><label>{{ tr('TTFT 权重') }}</label><ElInput v-model.number="poolForm.ttftWeight" type="number" step="any" min="0" max="1000" required class="num" /></div>
                    <div class="field"><label>{{ tr('价格权重') }}</label><ElInput v-model.number="poolForm.priceWeight" type="number" step="any" min="0" max="1000" required class="num" /></div>
                    <div class="field"><label>{{ tr('繁忙惩罚权重') }}</label><ElInput v-model.number="poolForm.busyWeight" type="number" step="any" min="0" max="1000" required class="num" /></div>
                  </div>
                  <div v-if="poolForm.memberRows.length" class="table-wrap">
                    <ElTable class="zw-table" table-layout="auto" :data="poolForm.memberRows" row-key="endpointId">
                      <ElTableColumn :label="tr('接入点')">
                        <template #default="{ row: m }"><div class="mono member-id">{{ m.endpointId }}</div></template>
                      </ElTableColumn>
                      <ElTableColumn width="110" :label="tr('优先级')">
                        <template #default="{ row: m }">
                          <ElInput v-model.number="m.priority" size="small" :aria-label="tr('{0} 优先级', m.endpointId)" type="number" min="0" max="1000" required class="num" />
                        </template>
                      </ElTableColumn>
                      <ElTableColumn width="110" :label="tr('权重')">
                        <template #default="{ row: m }">
                          <ElInput v-model.number="m.weight" size="small" :aria-label="tr('{0} 权重', m.endpointId)" type="number" min="0.001" max="1000" step="any" required class="num" />
                        </template>
                      </ElTableColumn>
                    </ElTable>
                  </div>
                </template>
              </div>
            </div>
          </ElDisclosure>
          <section v-if="preview" ref="previewPanel" tabindex="-1" class="impact" aria-live="polite">
            <strong>{{ tr('{0} · 近 24 小时', adminSession.mode === 'demo' ? demoHints.routing : tr('保存前试算')) }}</strong>
            <p v-if="preview.legacyCalls == null">{{ tr('当前受众缺少可核实的记录，无法统计未传业务标识和新增拒绝次数。') }}</p>
            <p v-else>{{ tr('当前受众中已确认') }} <strong>{{ preview.legacyCalls }}</strong> {{ tr('次未传业务标识，按草稿预计新增拒绝') }} <strong>{{ preview.newlyDeniedCalls }}</strong> {{ tr('次。') }}</p>
            <p v-if="preview.unknownCalls" class="impact-note">{{ tr('同一协议有 {0} 次缺少模型或选路记录，无法核实，未计入上方统计。', preview.unknownCalls) }}</p>
            <div class="table-wrap">
              <ElTable class="zw-table" table-layout="auto" :data="preview.samples" row-key="kind">
                <ElTableColumn :label="tr('样例')">
                  <template #default="{ row: sample }">
                    <div role="rowheader">{{ sampleLabels[sample.kind] }}<div class="mono impact-note">{{ sample.businessId || tr('未传') }}</div></div>
                  </template>
                </ElTableColumn>
                <ElTableColumn v-for="side in ['before', 'after']" :key="side" :label="side === 'before' ? tr('保存前') : tr('保存后')">
                  <template #default="{ row: sample }">
                    <strong :class="{ denied: !sample[side].allowed }">{{ matchLabel(sample[side]) }}</strong>
                    <div class="mono impact-note">{{ sample[side].endpoints?.join(tr('、')) }}</div>
                  </template>
                </ElTableColumn>
              </ElTable>
            </div>
            <p class="impact-note">{{ tr('仅核对业务池与已发布候选。样例按所选层级及其上级匹配，历史统计按当前团队和客户组逐一核对。') }}</p>
            <ElAlert v-if="needsConsent" type="warning" :closable="false" show-icon>
              <div class="impact-alert">
                <strong>{{ tr('未传 X-Business-Id 的请求将开始被拒绝。') }}</strong>
                <p v-if="preview.platformDefaultLost">{{ tr('同模型和协议下，其他没有适用默认池的团队也会受影响。') }}</p>
                <p v-if="preview.teamOverrideLost">{{ tr('此客户组内有团队的默认池与草稿没有共同的接入点。') }}</p>
                <p v-if="previousLoss">
                  {{ tr('原默认池失效 · {0} / {1} · {2}。', previousLoss.publicModel, previousLoss.api, previousLoss.teamId ? tr('团队 ') + previousLoss.teamId : previousLoss.groupId ? tr('客户组 ') + previousLoss.groupId : tr('平台')) }}
                  <template v-if="previousLoss.newlyDeniedCalls == null">{{ tr('原范围缺少完整记录，无法统计影响次数。') }}</template>
                  <template v-else>{{ tr('原范围内可核实的新增拒绝 {0} 次，与当前范围可能重叠，请勿相加。', previousLoss.newlyDeniedCalls) }}</template>
                </p>
                <p>{{ tr('建议先补默认池，业务标识留空，并保留可用接入点。') }}</p>
                <ElCheckbox v-model="riskAccepted">{{ tr('我已确认拒绝风险，仍要保存') }}</ElCheckbox>
              </div>
            </ElAlert>
            <ElAlert v-else-if="!legacy?.after.allowed" type="warning" :closable="false" show-icon>{{ tr('当前样例已被拒绝，保存后仍无可用的默认池。') }}</ElAlert>
          </section>
          <ElAlert v-if="previewError" type="error" :closable="false" show-icon>{{ previewError }}</ElAlert>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="poolDialog?.close()">{{ tr('取消') }}</ElButton>
          <ElButton v-if="preview" class="btn" :disabled="submitting" @click="clearPreview(); savePool()">{{ tr('重新试算') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit" :disabled="submitting || invalidPool || (needsConsent && !riskAccepted)">
            {{ !preview ? (submitting ? tr('试算中…') : tr('试算影响')) : submitting ? tr('保存中…') : tr('确认保存') }}
          </ElButton>
        </div>
      </form>
    </EditorDialog>
  </div>
</template>

<style scoped>
.pool-guide { margin: var(--space-4) var(--space-5); color: var(--text-secondary); font-size: var(--font-size-13); overflow-wrap: anywhere; }
.member-order { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-2); padding: 0; margin: var(--space-2) 0 0; }
.member-order li, .member-actions { display: flex; align-items: center; gap: var(--space-2); }
.member-order li { justify-content: space-between; font-size: var(--font-size-13); }
.member-id, .member-order span, .choice-warning { overflow-wrap: anywhere; white-space: normal; }
.choice-warning { margin: var(--space-2) 0; font-size: var(--font-size-13); color: var(--danger); }
.modal-body > * { flex-shrink: 0; }
.adv-summary-main {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-2) var(--space-3);
  min-width: 0;
}
.adv-title { font-size: var(--font-size-13); font-weight: var(--weight-semibold); color: var(--text); }
.adv-subtitle { font-size: var(--font-size-12); color: var(--text-muted); }
.adv-summary-side {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
  flex-shrink: 0;
}
.adv-default-hint { font-size: var(--font-size-12); color: var(--text-muted); }
.routing-weight-box {
  padding: var(--space-4);
  border-radius: var(--radius-sm);
  background: var(--surface);
  border: 1px solid var(--border-subtle);
}
.tabs, .card-header { flex-wrap: wrap; }
.impact { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); flex-shrink: 0; font-size: var(--font-size-13); line-height: 1.6; scroll-margin: var(--space-4); }
.impact p { margin: 0; }
.impact-alert { display: grid; gap: var(--space-2); }
.impact th, .impact td { vertical-align: top; white-space: normal; overflow-wrap: anywhere; }
.impact .denied { color: var(--danger); }
.impact-note { color: var(--text-secondary); font-size: var(--font-size-12); }
.modal-footer { flex-wrap: wrap; }
.override-row {
  display: grid;
  grid-template-columns: minmax(220px, 1.2fr) minmax(200px, 1fr) auto;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
}
.retry-head {
  display: grid;
  grid-template-columns: minmax(200px, 1.3fr) 96px minmax(220px, 2fr) 96px 104px;
  gap: var(--space-3);
  padding: 0 0 var(--space-2);
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  color: var(--text-muted);
}
.retry-row {
  display: grid;
  grid-template-columns: minmax(200px, 1.3fr) 96px minmax(220px, 2fr) 96px 104px;
  gap: var(--space-3);
  padding: var(--space-3) 0;
  border-top: 1px solid var(--border);
  align-items: center;
}
.missing-default-banner {
  margin: var(--space-4) var(--space-5) 0;
  padding: var(--space-3) var(--space-5);
  border-radius: var(--radius-md);
  background: var(--warn-soft);
  border: 1px solid color-mix(in srgb, var(--warn) 24%, transparent);
  color: var(--warn);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3) var(--space-5);
  flex-wrap: wrap;
  font-size: var(--font-size-12);
  line-height: 1.5;
}
.mdb-copy {
  display: flex;
  align-items: flex-start;
  gap: var(--space-3);
  flex: 1 1 380px;
  min-width: 0;
}
.mdb-icon { flex-shrink: 0; margin-top: var(--space-1); color: var(--warn); }
.mdb-actions { display: flex; flex-wrap: wrap; gap: var(--space-3); flex-shrink: 0; }
.mdb-item {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
  padding: var(--space-1) var(--space-2) var(--space-1) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--surface);
  border: 1px solid color-mix(in srgb, var(--warn) 24%, transparent);
}
.mdb-target { font-size: var(--font-size-12); color: var(--text); }
.mdb-btn { white-space: nowrap; }
@media (width < 840px) {
  .retry-head { display: none; }
  .override-row, .retry-row { grid-template-columns: minmax(0, 1fr); }
}
</style>
