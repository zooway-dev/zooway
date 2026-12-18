<script setup>
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { AlertTriangle, ArrowDown, ArrowUp, Pencil, Plus, RefreshCw, Save, Trash2, X } from 'lucide-vue-next'
import PaginationBar from '../components/PaginationBar.vue'
import { adminSession, controlApi, uuid } from '../api/client.js'
import { findMissingDefaultPoolGroups, hasPlatformDefaultPool, isNamedPoolMissingPlatformDefault } from '../utils/format.js'

const emit = defineEmits(['toast'])

const tab = ref('pools')
const busy = ref(false)
const providers = ref([])
const endpoints = ref([])
const publications = ref([])
const teams = ref([])

// Business pools
const pools = ref([])
const poolPage = ref(1)
const poolPageSize = ref(10)
const pagedPools = computed(() => pools.value.slice((poolPage.value - 1) * poolPageSize.value, poolPage.value * poolPageSize.value))
const missingDefaultGroups = computed(() => findMissingDefaultPoolGroups(pools.value))
const poolDialog = ref(null)
const poolForm = reactive({
  id: '',
  isExisting: false,
  scopeType: 'team',
  teamId: '',
  groupId: '',
  publicModel: '',
  api: 'openai-chat',
  businessId: '',
  endpointsText: '',
  enableRouting: false,
  priceBasis: 'SALE',
  ttftWeight: 0,
  priceWeight: 0,
  busyWeight: 0,
  memberRows: [], // [{ endpointId, priority, weight }]
})

const formMissingDefaultPool = computed(() => isNamedPoolMissingPlatformDefault(pools.value, poolForm))
const submitting = ref(false)
const previewReceipt = ref(null)
const previewPanel = ref(null)
const previewError = ref('')
const riskAccepted = ref(false)
const draftStamp = computed(() => JSON.stringify([adminSession.mode, poolForm]))
const preview = computed(() => previewReceipt.value?.stamp === draftStamp.value ? previewReceipt.value.result : null)
const legacy = computed(() => preview.value?.samples.find(s => s.kind === 'legacy'))
const previousLoss = computed(() => preview.value?.previousDefaultLost)
const needsConsent = computed(() => Boolean(previousLoss.value || preview.value?.teamOverrideLost ||
  preview.value?.platformDefaultLost || preview.value?.newlyDeniedCalls > 0 || (legacy.value?.before.allowed && !legacy.value.after.allowed)))
const sampleLabels = { draft: '本池业务', other: '其他未配置业务', legacy: '未传标识的老客户端' }
const scopeLabels = { publication: '按发布目录', team: '团队池', group: '客户组池', platform: '平台池' }

function clearPreview() {
  previewReceipt.value = null
  previewError.value = ''
  riskAccepted.value = false
}

watch(draftStamp, clearPreview)

function matchLabel(match) {
  if (!match.allowed) return match.poolId ? '拒绝 · 无共同候选' : '拒绝 · 无匹配池'
  return match.poolId === poolForm.id ? '命中本池' : scopeLabels[match.scope]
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
  if (group.sampleEndpoints?.length) {
    poolForm.endpointsText = group.sampleEndpoints.join(', ')
    syncMemberRows()
  }
}

const apiOptions = [
  'openai-chat', 'openai-responses', 'anthropic-messages', 'google-gemini', 'ark-system-one', 'bedrock-converse',
  'openai-batch', 'openai-images', 'ark-images', 'dashscope-image-sync', 'dashscope-image-async',
  'dashscope-video', 'ark-video', 'dashscope-realtime',
  'openai-embeddings', 'cohere-rerank', 'openai-audio-speech', 'openai-audio-transcription',
]

// Chat failover
const failover = reactive({ defaultStatusesText: '', overrides: [] })
const failoverEtag = ref('')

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
  busy.value = true
  failoverEtag.value = ''
  retryEtag.value = ''
  try {
    const [provs, eps, pubs, tms, bps, cf, rr] = await Promise.all([
      controlApi.listCatalog('providers').catch(() => []),
      controlApi.listCatalog('endpoints').catch(() => []),
      controlApi.listCatalog('publications').catch(() => []),
      controlApi.listTeams().catch(() => []),
      controlApi.listBusinessPools().catch(() => []),
      controlApi.getChatFailover().catch(() => ({ data: { defaultStatuses: [], endpointStatuses: {} }, etag: '' })),
      controlApi.getTaskRetryRules().catch(() => ({ data: [], etag: '' })),
    ])
    if (current !== loadRevision) return
    providers.value = provs || []
    endpoints.value = eps || []
    publications.value = pubs || []
    teams.value = tms || []
    pools.value = bps || []

    failoverEtag.value = cf.etag || ''
    failover.defaultStatusesText = (cf.data?.defaultStatuses || []).join(', ')
    failover.overrides = Object.entries(cf.data?.endpointStatuses || {}).map(([endpointId, list]) => ({
      endpointId,
      statusesText: (list || []).join(', '),
    }))

    retryEtag.value = rr.etag || ''
    retryRules.value = (rr.data || []).map(r => ({ providerId: null, messageContains: null, ...r, key: ++retryRowKey }))
    retrySaved.value = JSON.stringify(retryPayload.value)
  } finally {
    if (current === loadRevision) busy.value = false
  }
}

function syncMemberRows() {
  const eps = poolForm.endpointsText.split(',').map(s => s.trim()).filter(Boolean)
  const existing = new Map(poolForm.memberRows.map(r => [r.endpointId, r]))
  poolForm.memberRows = eps.map(ep => existing.get(ep) || { endpointId: ep, priority: 100, weight: 100 })
}

function openPoolModal(existing = null) {
  clearPreview()
  if (existing) {
    poolForm.id = existing.id
    poolForm.isExisting = true
    poolForm.scopeType = existing.teamId ? 'team' : existing.groupId ? 'group' : 'platform'
    poolForm.teamId = existing.teamId || ''
    poolForm.groupId = existing.groupId || ''
    poolForm.publicModel = existing.publicModel
    poolForm.api = existing.api
    poolForm.businessId = existing.businessId || ''
    poolForm.endpointsText = (existing.endpoints || []).join(', ')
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
    poolForm.teamId = teams.value[0]?.id || ''
    poolForm.groupId = ''
    poolForm.publicModel = publications.value[0]?.publicModel || ''
    poolForm.api = 'openai-chat'
    poolForm.businessId = ''
    poolForm.endpointsText = ''
    poolForm.enableRouting = false
    poolForm.priceBasis = 'SALE'
    poolForm.ttftWeight = 0
    poolForm.priceWeight = 0
    poolForm.busyWeight = 0
    poolForm.memberRows = []
  }
  poolDialog.value?.showModal()
}

function poolPayload() {
  const list = poolForm.endpointsText.split(',').map(s => s.trim()).filter(Boolean)
  const payload = {
    teamId: poolForm.scopeType === 'team' ? (poolForm.teamId || null) : null,
    groupId: poolForm.scopeType === 'group' ? (poolForm.groupId.trim() || null) : null,
    publicModel: poolForm.publicModel.trim(),
    api: poolForm.api.trim(),
    businessId: poolForm.businessId.trim() || null,
    endpoints: list,
  }
  if (poolForm.enableRouting) {
    syncMemberRows()
    const members = {}
    for (const row of poolForm.memberRows) {
      members[row.endpointId] = { priority: Math.round(Number(row.priority)), weight: Number(row.weight) }
    }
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
  if (submitting.value) return
  const payload = poolPayload()
  if ((poolForm.scopeType === 'team' && !payload.teamId) || (poolForm.scopeType === 'group' && !payload.groupId)) {
    previewError.value = '请先指定当前受众，或选择平台范围。'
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
        throw new Error('试算返回的业务样例不完整，请重新试算。')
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
    emit('toast', '业务候选池已保存')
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
  if (!poolForm.id || !poolForm.isExisting) return
  try {
    await controlApi.deleteBusinessPoolRouting(poolForm.id)
    poolForm.enableRouting = false
    await loadAll()
    emit('toast', '已清除该业务池的动态选路策略')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function removePool(id) {
  try {
    await controlApi.deleteBusinessPool(id)
    await loadAll()
    emit('toast', '业务候选池已删除')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

function parseStatusList(text) {
  return text.split(',').map(s => s.trim()).filter(Boolean).map(Number)
}

async function saveFailover() {
  if (!failoverEtag.value || busy.value) return
  try {
    const endpointStatuses = {}
    for (const row of failover.overrides) {
      if (row.endpointId.trim()) endpointStatuses[row.endpointId.trim()] = parseStatusList(row.statusesText)
    }
    await controlApi.saveChatFailover({
      defaultStatuses: parseStatusList(failover.defaultStatusesText),
      endpointStatuses,
    }, failoverEtag.value)
    await loadAll()
    emit('toast', '对话故障切换策略已保存（Gateway 下次刷新目录生效）')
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
    emit('toast', '异步任务补偿规则已保存（含 ETag 并发校验）')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

function teamName(id) {
  return teams.value.find(t => t.id === id)?.name || id
}

onMounted(loadAll)
watch(() => adminSession.mode, loadAll)
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>路由池与容错策略</h1>
        <p>维护按业务上下文（X-Business-Id）的候选池、对话故障切换状态码，以及异步任务的自动补偿重试规则。</p>
      </div>
      <button class="btn" type="button" @click="loadAll" :disabled="busy">
        <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: busy }" />
        <span>重新载入</span>
      </button>
    </div>

    <div class="tabs">
      <button class="tab-btn" :class="{ active: tab === 'pools' }" type="button" @click="tab = 'pools'">业务候选池 ({{ pools.length }})</button>
      <button class="tab-btn" :class="{ active: tab === 'failover' }" type="button" @click="tab = 'failover'">对话故障切换</button>
      <button class="tab-btn" :class="{ active: tab === 'retry' }" type="button" @click="tab = 'retry'">异步任务补偿 ({{ retryRules.length }})</button>
    </div>

    <template v-if="tab === 'pools'">
      <div class="card">
        <div class="card-header">
          <h2>业务上下文候选池（按团队 / 客户组 / 平台与 X-Business-Id 选池）</h2>
          <button class="btn btn-primary btn-sm" type="button" @click="openPoolModal()">
            <Plus :size="14" :stroke-width="2" />
            <span>新增业务池</span>
          </button>
        </div>
        <div
          v-if="missingDefaultGroups.length"
          class="alert alert-warn"
          role="alert"
          style="margin: 12px 16px 0; display: flex; flex-direction: column; gap: 8px"
        >
          <div style="display: flex; align-items: flex-start; gap: 8px">
            <AlertTriangle :size="16" style="flex-shrink: 0; margin-top: 2px" />
            <div>
              <strong>缺少平台默认兜底池提醒：</strong>
              以下模型和协议缺少平台默认池。未传 <code class="mono">X-Business-Id</code> 的请求若也没有适用的团队或客户组默认池，将被拒绝。可先补建平台默认池。
            </div>
          </div>
          <div style="display: flex; flex-wrap: wrap; gap: 8px; padding-left: 24px">
            <button
              v-for="g in missingDefaultGroups"
              :key="`${g.publicModel}:${g.api}`"
              type="button"
              class="btn btn-sm"
              @click="openCreateDefaultPool(g)"
            >
              <Plus :size="12" />
              <span class="mono">{{ g.publicModel }} · {{ g.api }}</span>
              <span>补建平台默认池</span>
            </button>
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>作用范围</th>
                <th>公开模型 / API</th>
                <th>业务标识 (X-Business-Id)</th>
                <th>有序候选 Endpoints</th>
                <th style="text-align: right">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="p in pagedPools" :key="p.id">
                <td style="white-space: nowrap">
                  <span v-if="p.teamId" class="badge badge-brand">团队: {{ teamName(p.teamId) }}</span>
                  <span v-else-if="p.groupId" class="badge badge-info">客户组: {{ p.groupId }}</span>
                  <span v-else class="badge">整个平台</span>
                </td>
                <td style="white-space: nowrap">
                  <div class="mono" style="font-weight: 600">{{ p.publicModel }}</div>
                  <div class="mono" style="color: var(--text-muted); font-size: 12px">{{ p.api }}</div>
                </td>
                <td class="mono" style="white-space: nowrap">
                  <span>{{ p.businessId || '默认池' }}</span>
                  <span
                    v-if="rowMissingDefaultPool(p)"
                    class="badge badge-warn"
                    style="margin-left: 6px; font-family: inherit"
                    title="该模型和协议缺少平台默认池，未传业务标识且没有团队或客户组默认池的请求将被拒绝"
                  >
                    缺默认池
                  </span>
                </td>
                <td>
                  <div style="display: flex; flex-wrap: wrap; gap: 4px; align-items: center">
                    <span v-for="(ep, i) in p.endpoints || []" :key="ep" class="badge mono">
                      {{ i + 1 }}. {{ ep }}
                    </span>
                    <span v-if="p.routing" class="badge badge-brand">动态选路 ({{ p.routing.priceBasis || 'SALE' }})</span>
                    <span v-if="p.cacheAffinityRisk" class="badge badge-warn">缓存亲和风险</span>
                  </div>
                </td>
                <td style="text-align: right; white-space: nowrap">
                  <div style="display: inline-flex; align-items: center; gap: 4px">
                    <button class="btn btn-sm" type="button" @click="openPoolModal(p)">
                      <Pencil :size="13" :stroke-width="1.8" />
                      <span>编辑</span>
                    </button>
                    <button class="btn btn-sm btn-ghost btn-icon" style="color: var(--danger)" type="button" aria-label="删除业务池" title="删除业务池" @click="removePool(p.id)">
                      <Trash2 :size="13" :stroke-width="1.8" />
                    </button>
                  </div>
                </td>
              </tr>
              <tr v-if="!pools.length">
                <td colspan="5" class="empty-state">尚未配置业务候选池，将沿用模型发布默认顺序。</td>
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
          <h2>对话换站状态码策略（Chat / Responses / Messages）</h2>
          <span class="mono" style="color: var(--text-muted)">ETag: {{ failoverEtag || '—' }}</span>
        </div>
        <form class="card-body" style="display: flex; flex-direction: column; gap: 14px" @submit.prevent="saveFailover">
          <div class="alert alert-info">
            仅允许配置供应商完整返回的 <strong>429</strong> 或 <strong>500–599</strong>。本地超时、半包、SSE 已提交后不会换站；endpoint 覆盖清单会整组替换默认清单。
          </div>
          <div class="field">
            <label>全局默认可换站状态码（逗号分隔，留空表示默认关闭状态码换站）</label>
            <input v-model="failover.defaultStatusesText" class="input mono" placeholder="例如：429, 503" />
          </div>

          <div>
            <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
              <strong style="font-size: 13px">按 Endpoint 单独覆盖</strong>
              <button class="btn btn-sm" type="button" @click="failover.overrides.push({ endpointId: endpoints[0]?.id || '', statusesText: '429, 503' })">
                <Plus :size="13" :stroke-width="2" />
                <span>添加覆盖</span>
              </button>
            </div>
            <div v-for="(row, idx) in failover.overrides" :key="idx" class="override-row">
              <select v-model="row.endpointId" class="select mono">
                <option v-for="ep in endpoints" :key="ep.id" :value="ep.id">{{ ep.id }} ({{ ep.providerId }})</option>
              </select>
              <input v-model="row.statusesText" class="input mono" placeholder="429, 500, 503" />
              <button class="btn btn-sm btn-danger btn-icon" type="button" title="移除" @click="failover.overrides.splice(idx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
          </div>

          <div>
            <button class="btn btn-primary" type="submit" :disabled="busy || !failoverEtag">
              <Save :size="14" :stroke-width="1.8" />
              <span>保存对话换站策略</span>
            </button>
          </div>
        </form>
      </div>
    </template>

    <template v-else>
      <div class="card">
        <div class="card-header">
          <div>
            <h2>异步任务补偿重试规则（图片 / 视频 / Batch）</h2>
          </div>
          <span class="mono" style="color: var(--text-muted)">ETag: {{ retryEtag || '—' }}</span>
        </div>
        <form class="card-body" @submit.prevent="saveRetryRules">
          <p style="margin: 0 0 12px; color: var(--text-secondary)">
            供应商专属规则优先；同一范围内含消息片段的规则优先（区分大小写）；多个片段命中时按自上而下顺序选择。额外次数填 0 可关闭该条件重试。
          </p>
          <div v-for="(rule, i) in retryRules" :key="rule.key" class="retry-row">
            <select v-model="rule.providerId" class="select" aria-label="供应商">
              <option :value="null">全部供应商</option>
              <option v-for="p in providers" :key="p.id" :value="p.id">{{ p.name }} · {{ p.id }}</option>
            </select>
            <input v-model.number="rule.status" class="input num" type="number" min="400" max="599" required placeholder="状态码" />
            <input v-model="rule.messageContains" class="input" maxlength="512" placeholder="消息包含片段（留空=全部）" />
            <input v-model.number="rule.maxRetries" class="input num" type="number" min="0" required placeholder="额外次数" />
            <div style="display: flex; gap: 4px">
              <button class="btn btn-sm btn-icon" type="button" title="上移" :disabled="i === 0" @click="moveRetry(i, -1)">
                <ArrowUp :size="13" :stroke-width="1.8" />
              </button>
              <button class="btn btn-sm btn-icon" type="button" title="下移" :disabled="i === retryRules.length - 1" @click="moveRetry(i, 1)">
                <ArrowDown :size="13" :stroke-width="1.8" />
              </button>
              <button class="btn btn-sm btn-danger btn-icon" type="button" title="移除" @click="retryRules.splice(i, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </button>
            </div>
          </div>
          <div style="display: flex; justify-content: space-between; margin-top: 14px">
            <button class="btn" type="button" @click="retryRules.push({ key: ++retryRowKey, providerId: null, status: 429, messageContains: null, maxRetries: 1 })">
              <Plus :size="14" :stroke-width="2" />
              <span>添加规则</span>
            </button>
            <button class="btn btn-primary" type="submit" :disabled="!retryDirty || busy || !retryEtag">
              <Save :size="14" :stroke-width="1.8" />
              <span>保存规则</span>
            </button>
          </div>
        </form>
      </div>
    </template>

    <dialog ref="poolDialog" class="modal" @click.self="poolDialog?.close()">
      <form class="modal-inner" @submit.prevent="savePool">
        <div class="modal-header">
          <h3>配置业务候选池</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="poolDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field">
              <label>归属层级</label>
              <select v-model="poolForm.scopeType" class="select">
                <option value="team">指定团队</option>
                <option value="group">指定客户组</option>
                <option value="platform">整个平台</option>
              </select>
            </div>
            <div v-if="poolForm.scopeType === 'team'" class="field">
              <label>团队</label>
              <input v-if="!teams.length" v-model.trim="poolForm.teamId" class="input mono" placeholder="输入团队 ID" required />
              <select v-else v-model="poolForm.teamId" class="select" required>
                <option v-if="poolForm.teamId && !teams.some(t => t.id === poolForm.teamId)" :value="poolForm.teamId">{{ poolForm.teamId }}</option>
                <option v-for="t in teams" :key="t.id" :value="t.id">{{ t.name }}</option>
              </select>
            </div>
            <div v-else-if="poolForm.scopeType === 'group'" class="field">
              <label>客户组 ID</label>
              <input v-model="poolForm.groupId" class="input mono" placeholder="enterprise-vip" required />
            </div>
            <div class="field">
              <label>公开模型</label>
              <input v-model="poolForm.publicModel" class="input mono" required />
            </div>
            <div class="field">
              <label>开放协议 API</label>
              <select v-model="poolForm.api" class="select mono">
                <option v-for="api in apiOptions" :key="api" :value="api">{{ api }}</option>
              </select>
            </div>
          </div>
          <div class="field">
            <label>业务标识 X-Business-Id（留空表示该层级的默认业务池）</label>
            <input v-model="poolForm.businessId" class="input mono" maxlength="128" placeholder="例如 support-chat 或 offline-eval" />
          </div>
          <div v-if="formMissingDefaultPool && !preview" class="alert alert-warn" role="alert" style="margin: 0; display: flex; align-items: flex-start; gap: 8px">
            <AlertTriangle :size="15" style="flex-shrink: 0; margin-top: 2px" />
            <div>
              草稿生效后，当前模型和协议将没有平台级默认池。请先试算未传业务标识的客户端会受到什么影响。
            </div>
          </div>
          <div class="field">
            <label>有序 Endpoint ID 列表（逗号分隔，须属于该模型已发布渠道）</label>
            <input v-model="poolForm.endpointsText" class="input mono" required placeholder="primary-chat, backup-chat" @blur="syncMemberRows" />
          </div>

          <div class="field" style="padding: 12px; border-radius: 9px; background: var(--surface-subtle); border: 1px solid var(--border-subtle)">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px; margin-bottom: 8px">
              <label style="display: inline-flex; align-items: center; gap: 8px; margin: 0; cursor: pointer">
                <input v-model="poolForm.enableRouting" type="checkbox" class="switch" @change="syncMemberRows" />
                <strong>启用动态加权选路 (routing)</strong>
              </label>
              <button v-if="poolForm.isExisting && poolForm.enableRouting" type="button" class="btn btn-sm btn-danger" @click="clearPoolRouting">清除动态选路</button>
            </div>
            <template v-if="poolForm.enableRouting">
              <div class="form-grid" style="margin-bottom: 10px">
                <div class="field"><label>比价基准 (priceBasis)</label><select v-model="poolForm.priceBasis" class="select"><option value="SALE">对客售价 (SALE)</option><option value="PURCHASE">采购成本 (PURCHASE)</option></select></div>
                <div class="field"><label>TTFT 权重</label><input v-model.number="poolForm.ttftWeight" type="number" step="0.1" min="0" class="input num" /></div>
                <div class="field"><label>价格权重</label><input v-model.number="poolForm.priceWeight" type="number" step="0.1" min="0" class="input num" /></div>
                <div class="field"><label>繁忙惩罚权重 (busy)</label><input v-model.number="poolForm.busyWeight" type="number" step="0.1" min="0" class="input num" /></div>
              </div>
              <div v-if="poolForm.memberRows.length" class="table-wrap">
                <table class="data-table">
                  <thead><tr><th>成员 Endpoint</th><th style="width: 110px">Priority</th><th style="width: 110px">Weight</th></tr></thead>
                  <tbody>
                    <tr v-for="m in poolForm.memberRows" :key="m.endpointId">
                      <td class="mono">{{ m.endpointId }}</td>
                      <td><input v-model.number="m.priority" type="number" min="0" max="1000" class="input num" style="height: 28px" /></td>
                      <td><input v-model.number="m.weight" type="number" min="0.001" max="1000" step="0.1" class="input num" style="height: 28px" /></td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>
          </div>
          <section v-if="preview" ref="previewPanel" tabindex="-1" class="impact" aria-live="polite">
            <strong>{{ adminSession.mode === 'demo' ? '演示样例' : '保存前试算' }} · 近 24 小时</strong>
            <p v-if="preview.legacyCalls == null">当前受众缺少可核实的记录，无法统计未传业务标识和新增拒绝次数。</p>
            <p v-else>当前受众中已确认 <strong>{{ preview.legacyCalls }}</strong> 次未传业务标识，按草稿预计新增拒绝 <strong>{{ preview.newlyDeniedCalls }}</strong> 次。</p>
            <p v-if="preview.unknownCalls" class="impact-note">同一协议有 {{ preview.unknownCalls }} 次缺少模型或选路记录，无法核实，未计入上方统计。</p>
            <div class="table-wrap">
              <table class="data-table">
                <thead><tr><th>样例</th><th>保存前</th><th>保存后</th></tr></thead>
                <tbody>
                  <tr v-for="sample in preview.samples" :key="sample.kind">
                    <th scope="row">{{ sampleLabels[sample.kind] }}<div class="mono impact-note">{{ sample.businessId || '未传' }}</div></th>
                    <td v-for="side in ['before', 'after']" :key="side">
                      <strong :class="{ denied: !sample[side].allowed }">{{ matchLabel(sample[side]) }}</strong>
                      <div class="mono impact-note">{{ sample[side].endpoints?.join('、') }}</div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p class="impact-note">仅核对业务池与已发布候选。样例按所选层级及其上级匹配，历史统计按当前团队和客户组逐一核对。</p>
            <div v-if="needsConsent" class="alert alert-warn" role="alert">
              <strong>未传 X-Business-Id 的请求将开始被拒绝。</strong>
              <p v-if="preview.platformDefaultLost">同模型和协议下，其他没有适用默认池的团队也会受影响。</p>
              <p v-if="preview.teamOverrideLost">此客户组内有团队的默认池与草稿没有共同的接入点。</p>
              <p v-if="previousLoss">
                原默认池失效 · {{ previousLoss.publicModel }} / {{ previousLoss.api }} ·
                {{ previousLoss.teamId ? '团队 ' + previousLoss.teamId : previousLoss.groupId ? '客户组 ' + previousLoss.groupId : '平台' }}。
                <template v-if="previousLoss.newlyDeniedCalls == null">原范围缺少完整记录，无法统计影响次数。</template>
                <template v-else>原范围内可核实的新增拒绝 {{ previousLoss.newlyDeniedCalls }} 次，与当前范围可能重叠，请勿相加。</template>
              </p>
              <p>建议先补默认池，业务标识留空，并保留可用接入点。</p>
              <label><input v-model="riskAccepted" type="checkbox" /> 我已确认拒绝风险，仍要保存</label>
            </div>
            <p v-else-if="!legacy?.after.allowed" class="alert alert-warn">当前样例已被拒绝，保存后仍无可用的默认池。</p>
          </section>
          <p v-if="previewError" role="alert" class="alert alert-danger">{{ previewError }}</p>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="poolDialog?.close()">取消</button>
          <button v-if="preview" class="btn" type="button" :disabled="submitting" @click="clearPreview(); savePool()">重新试算</button>
          <button class="btn btn-primary" type="submit" :disabled="submitting || (needsConsent && !riskAccepted)">
            {{ !preview ? (submitting ? '试算中…' : '试算影响') : submitting ? '保存中…' : '确认保存' }}
          </button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.impact { display: grid; grid-template-columns: minmax(0, 1fr); gap: 8px; flex-shrink: 0; font-size: 13px; line-height: 1.6; scroll-margin: 12px; }
.impact p { margin: 0; }
.impact .alert { display: grid; gap: 6px; margin: 0; }
.impact th, .impact td { vertical-align: top; white-space: normal; overflow-wrap: anywhere; }
.impact .denied { color: var(--danger); }
.impact-note { color: var(--text-secondary); font-size: 12px; }
.modal-footer { flex-wrap: wrap; }
.override-row {
  display: grid;
  grid-template-columns: 1.4fr 1fr auto;
  gap: 8px;
  margin-bottom: 8px;
}
.retry-row {
  display: grid;
  grid-template-columns: 1.4fr 90px 1.3fr 90px auto;
  gap: 8px;
  padding: 8px 0;
  border-top: 1px solid var(--border);
  align-items: center;
}
@media (max-width: 820px) {
  .override-row, .retry-row { grid-template-columns: 1fr; }
}
</style>
