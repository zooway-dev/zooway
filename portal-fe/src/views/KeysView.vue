<script setup>
import { ElAlert, ElButton, ElCheckbox, ElPopconfirm, ElSwitch, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import LanguageSwitch from '../components/LanguageSwitch.vue'
import { tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ArrowUpRight, Copy, Plus, SlidersHorizontal, Terminal, Trash2, X } from 'lucide-vue-next'
import { keyOption, personalKey } from '../utils/modelKey.js'
import { keyProblem, usableKeys } from '../utils/firstRequest.js'
import { clientUrls } from '../utils/clientSetup.js'
import { budgetFields, guardrailDefaults, modelRestrictionError, parseIpListScan, useKeyTarget } from '../utils/keyGuardrails.js'
import { exactExpiry, keyExpiryFields, keyLifetime, teamExpired, teamExpiryNotice, useKeyTime } from '../utils/keyExpiry.js'
import KeyLimitFields from '../components/KeyLimitFields.vue'
import KeyExpiryField from '../components/KeyExpiryField.vue'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import ClientSetupDrawer from '../components/ClientSetupDrawer.vue'
import ModelAllowlist from '../components/ModelAllowlist.vue'
import FirstRequestTip from '../components/FirstRequestTip.vue'
import PortalEntitySelect from '../components/PortalEntitySelect.vue'
import { formatInt, formatTime, portalApi, session } from '../api/client.js'
import { formatDateTimeLocal, formatExactDecimal, formatSummaryMoney, isUnknownSentinel } from '../utils/format.js'

const clientSetup = ref(null)
const props = defineProps({
  team: { type: Object, required: true },
  initialFilter: { type: Object, default: () => ({}) },
  guide: Object,
})
const emit = defineEmits(['toast', 'open-playground', 'navigate'])

const loading = ref(false)
const loadError = ref(false)
const keys = ref([])
const guardrailDialog = ref(null)
const revoking = ref(false)
const editingKey = ref(null)
const guardForm = reactive({ ...guardrailDefaults, expirePreset: 'keep', allowedModels: [] })

const page = ref(1)
const pageSize = ref(10)
const teamKeys = computed(() => keys.value.filter(k => k.teamId === props.team.id))
const now = useKeyTime(teamKeys, () => props.team)
const teamUnavailable = computed(() => teamExpired(props.team, now.value))
const deadline = computed(() => teamExpiryNotice(props.team, now.value, session.timeZone))
const editExpiry = computed(() => keyExpiryFields(guardForm, session.timeZone, true, now.value))
const editDeadline = computed(() => teamExpiryNotice(props.team, now.value, session.timeZone,
  guardForm.expirePreset === 'keep' ? editingKey.value?.expiresAt : editExpiry.value?.expiresAt))
const pagedKeys = computed(() => teamKeys.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value))
const teamModels = computed(() => props.team?.models || [])
const grantedNames = computed(() => new Set(teamModels.value))
const guidedModel = computed(() => grantedNames.value.has(props.initialFilter.model) ? props.initialFilter.model : '')
const guidedTarget = computed(() => props.guide?.personal?.publicModel === guidedModel.value ? props.guide.personal : null)
const { targetLoading, targetError, needsConversion, checkTarget } = useKeyTarget(() => props.team, guidedTarget)
const guidedKeys = computed(() => {
  if (targetLoading.value || targetError.value) return []
  return usableKeys(teamKeys.value, session.user?.id, props.team, guidedModel.value, {
    needsConversion: needsConversion.value, now: now.value,
  }).map(keyOption)
})
const selectedId = ref('')
const selectedKey = computed(() => guidedKeys.value.find(key => key.id === selectedId.value) || guidedKeys.value[0])
const editModelError = computed(() => modelRestrictionError(guardForm, grantedNames.value))
const apiUrls = computed(() => {
  if (session.modelBaseStatus === 'error' || session.modelBaseStatus === 'loading') return null
  try { return clientUrls(session.modelApiBase) } catch { return null }
})
const ownsKey = key => personalKey(key, session.user?.id, props.team.id)
function hasBudgetLimit(k) {
  if (!k || isUnknownSentinel(k.budgetLimit)) return false
  const n = Number(k.budgetLimit)
  return Number.isFinite(n) && n > 0
}

function budgetPct(k) {
  if (!hasBudgetLimit(k)) return 0
  const used = Math.max(0, Number(k.budgetUsed || 0))
  const lim = Number(k.budgetLimit)
  return Math.min(100, Math.round((used / lim) * 100))
}

function hasPositiveLimit(val) {
  if (val == null || isUnknownSentinel(val)) return false
  const n = Number(val)
  return Number.isFinite(n) && n > 0
}

let keyListRevision = 0
let identityRevision = 0
function clearIdentity() {
  identityRevision++
  keyListRevision++
  editingKey.value = null
  revoking.value = false
  selectedId.value = ''
  guardrailDialog.value?.close()
}

async function load() {
  const revision = ++keyListRevision
  const team = props.team
  keys.value = []
  loading.value = true
  loadError.value = false
  try {
    const result = await portalApi.listKeys({ teamId: team.id, scope: team.teamAdmin ? 'team' : undefined })
    if (revision === keyListRevision) keys.value = result || []
  } catch (e) {
    if (revision === keyListRevision) {
      loadError.value = true
      emit('toast', e.message, 'danger')
    }
  } finally {
    if (revision === keyListRevision) loading.value = false
  }
}

function createForModel() {
  if (!guidedModel.value) return
  clientSetup.value?.openCreate(guidedTarget.value || { publicModel: guidedModel.value })
}

function tryGuidedKey(keyId) {
  now.value = Date.now()
  if (!guidedKeys.value.some(key => key.id === keyId)) return
  emit('open-playground', { keyId, publicModel: guidedModel.value, protocol: guidedTarget.value?.protocol })
}

function setupKey(key, selection = null) {
  if (!key || !ownsKey(key) || teamExpired(props.team) || keyProblem(key, { team: props.team })) return
  clientSetup.value?.open(key.allowedModels || [], selection?.publicModel, selection?.protocol, selection?.client, key.id)
}

function setupGuidedKey() {
  const key = teamKeys.value.find(k => k.id === selectedKey.value?.id)
  setupKey(key, guidedTarget.value || { publicModel: guidedModel.value })
}

function chooseClient(selection) {
  props.guide?.choose('personal', selection)
}

function openGuardrails(k) {
  if (!ownsKey(k)) return
  now.value = Date.now()
  editingKey.value = k
  Object.assign(guardForm, {
    expirePreset: 'keep',
    expireLocal: k.expiresAt && Number.isFinite(Date.parse(k.expiresAt)) ? formatDateTimeLocal(k.expiresAt, session.timeZone, true) : '',
    budgetPeriod: k.budgetPeriod || 'monthly',
    budgetCurrency: k.budgetCurrency || 'CNY',
    budgetLimit: hasBudgetLimit(k) ? String(k.budgetLimit) : '',
    rpmLimit: hasPositiveLimit(k.rpmLimit) ? String(k.rpmLimit) : '',
    tpmLimit: hasPositiveLimit(k.tpmLimit) ? String(k.tpmLimit) : '',
    allowedIpsText: (k.allowedIps || []).join('\n'),
    restrictModels: Boolean(k.allowedModels?.length),
    allowedModels: [...(k.allowedModels || [])],
  })
  guardrailDialog.value?.showModal()
}

async function saveGuardrails() {
  now.value = Date.now()
  if (!editingKey.value || !ownsKey(editingKey.value) || editModelError.value || !editExpiry.value) return
  const ips = parseIpListScan(guardForm.allowedIpsText)
  if (ips.length > 256) {
    emit('toast', tr('IP 白名单最多配置 256 条'), 'danger')
    return
  }
  const rpmStr = String(guardForm.rpmLimit || '').trim()
  const tpmStr = String(guardForm.tpmLimit || '').trim()

  const payload = {
    ...editExpiry.value,
    ...budgetFields(props.team, guardForm, true),
    rpmLimit: rpmStr ? Number.parseInt(rpmStr, 10) : -1,
    tpmLimit: tpmStr ? Number.parseInt(tpmStr, 10) : -1,
    allowedModels: guardForm.restrictModels ? [...guardForm.allowedModels] : [],
    allowedIps: ips,
  }
  const revision = identityRevision
  try {
    await portalApi.updateKeyGuardrails(editingKey.value.id, payload)
    if (revision !== identityRevision) return
    guardrailDialog.value?.close()
    await load()
    if (revision === identityRevision) emit('toast', tr('已更新 Key 安全护栏规则'))
  } catch (e) {
    if (revision === identityRevision) emit('toast', e.message, 'danger')
  }
}

async function togglePolicy(key, patch) {
  if (!ownsKey(key)) return
  const revision = identityRevision
  const next = {
    retryEnabled: patch.retryEnabled ?? key.retryEnabled,
    affinityEnabled: patch.affinityEnabled ?? key.affinityEnabled,
  }
  if (!next.retryEnabled) next.affinityEnabled = false
  try {
    await portalApi.updateKeyPolicy(key.id, next)
    if (revision !== identityRevision) return
    key.retryEnabled = next.retryEnabled
    key.affinityEnabled = next.affinityEnabled
    emit('toast', tr('已更新 {0} 的路由策略', [key.name]))
  } catch (e) {
    if (revision === identityRevision) emit('toast', e.message, 'danger')
  }
}

async function toggleProtocolConversion(key, enabled) {
  if (!ownsKey(key)) return
  const revision = identityRevision
  try {
    await portalApi.setKeyProtocolConversion(key.id, enabled)
    if (revision !== identityRevision) return
    key.allowProtocolConversion = enabled
    key.protocolConversionEffective = enabled && !!props.team?.allowProtocolConversion
    emit('toast', enabled ? tr('已开启 {0} 的协议转换开关', [key.name]) : tr('已关闭 {0} 的协议转换开关', [key.name]))
  } catch (e) {
    if (revision === identityRevision) emit('toast', e.message, 'danger')
  }
}

async function confirmRevoke(key) {
  if (!ownsKey(key) || revoking.value) return
  const revision = identityRevision
  revoking.value = true
  try {
    await portalApi.revokeKey(key.id)
    if (revision !== identityRevision) return
    emit('toast', tr('已吊销 {0}（各 Gateway 最多 30 秒生效）', [key.name]))
    await load()
  } catch (e) {
    if (revision === identityRevision) emit('toast', e.message, 'danger')
  } finally {
    if (revision === identityRevision) revoking.value = false
  }
}

async function copyText(val, label = tr('内容')) {
  try {
    await navigator.clipboard.writeText(val)
    emit('toast', tr('已复制{0}', [label]))
  } catch {
    emit('toast', tr('复制失败'), 'warn')
  }
}

onMounted(load)
onBeforeUnmount(clearIdentity)
const identity = [() => props.team.id, () => props.team.teamAdmin, () => props.team.internalUse, () => session.mode, () => session.user?.id, () => session.authRevision]
watch(identity, clearIdentity, { flush: 'sync' })
watch(identity, load)
</script>

<template>
  <div>
    <ClientSetupDrawer ref="clientSetup" :team="team" @choice="chooseClient" @refresh="load"
      @open-playground="emit('open-playground', $event)" @toast="(...args) => emit('toast', ...args)" @navigate="emit('navigate', $event)" />
    <div class="page-head">
      <div>
        <h1>{{ tr('API Key 管理与安全护栏') }}</h1>
        <p v-if="team.internalUse">{{ tr('为「{0}」签发调用凭证，可设置请求和 Token 限速、IP 白名单、有效期、可用模型与协议转换。', [team.name]) }}</p>
        <p v-else>{{ tr('为团队') }} <strong>{{ team.name }}</strong> {{ tr('签发调用凭证，可独立配置单 Key 预算上限、RPM/TPM 限速、IP 白名单、有效期、模型白名单与协议转换。') }}</p>
        <p v-if="team.teamAdmin">{{ tr('可查看本组 Key 清单，只有持有人能修改或撤销自己的 Key。') }}</p>
      </div>
      <div class="u-flex u-gap-3 u-wrap">
        <ElButton class="btn" @click="clientSetup?.open()">
          <Terminal :size="14" /> {{ tr('接入我的软件') }} </ElButton>
        <ElButton class="btn btn-primary"
          @click="guide?.hidden && guidedModel ? createForModel() : clientSetup?.openCreate()">
          <Plus :size="15" :stroke-width="2" />
          <span>{{ tr('新建 API Key') }}</span>
        </ElButton>
      </div>
    </div>

    <ElAlert v-if="deadline && teamUnavailable" type="warning" show-icon :closable="false">{{ deadline }}</ElAlert>
    <p v-else-if="deadline" class="sub" role="status">{{ deadline }}</p>
    <div v-if="!team.allowProtocolConversion && teamKeys.some(key => key.allowProtocolConversion)" class="filter-bar sub">
      {{ tr('团队尚未开启协议转换。') }}
      <ElButton v-if="team.teamAdmin" class="btn btn-sm" @click="emit('navigate', 'settings')">
        {{ tr('管理团队协议') }}<ArrowUpRight :size="14" aria-hidden="true" />
      </ElButton>
      <span v-else>{{ team.internalUse ? tr('请联系部门管理员。') : tr('请联系团队管理员。') }}</span>
    </div>
    <FirstRequestTip v-if="!teamUnavailable" :guide="guide" :title="guidedModel || tr('选择已授权的对话模型')">
      <span v-if="!guidedModel">{{ tr('在工作台免费查授权，再为所选模型准备个人 Key。') }}</span>
      <span v-else-if="loading || targetLoading" role="status">{{ tr('正在核对团队授权与个人 Key…') }}</span>
      <span v-else-if="targetError" role="alert">{{ tr('无法核对所选模型和协议，请重试或重新选择。') }}</span>
      <span v-else-if="loadError" role="alert">{{ tr('无法核对模型或 Key，请刷新后重试。') }}</span>
      <span v-else-if="selectedKey">{{ team.internalUse ? tr('选用本人的 Key。请先核对限速、IP 限制和有效期。') : tr('选用本人的 Key。请先核对预算、IP 限制和有效期。') }}</span>
      <span v-else>{{ tr('先为此模型新建个人 Key，核对权限后再签发。完整密钥只显示一次。') }}</span>
      <template #actions>
        <ElButton v-if="!guidedModel" class="btn guide-next" @click="emit('navigate', 'overview')">{{ tr('查看授权模型') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
        <ElButton v-else-if="targetError" class="btn guide-next" @click="checkTarget">{{ tr('重试') }}</ElButton>
        <ElButton v-else-if="loadError" class="btn guide-next" @click="load">{{ tr('重试') }}</ElButton>
        <template v-else-if="!loading && !targetLoading && selectedKey">
          <PortalEntitySelect id="guide-key" :model-value="selectedKey.id" :items="guidedKeys"
            @update:model-value="selectedId = $event" :label="tr('选择 API Key')" :hint="tr('搜索名称、ID、标签或密钥前缀')" />
          <ElButton class="btn btn-primary guide-next" @click="tryGuidedKey(selectedKey.id)">
            {{ tr('用我的 Key 试调') }}<ArrowUpRight :size="14" aria-hidden="true" />
          </ElButton>
          <ElButton class="btn guide-next" @click="setupGuidedKey">{{ tr('接入我的软件') }}</ElButton>
        </template>
        <ElButton v-else-if="!loading && !targetLoading" class="btn btn-primary guide-next" @click="createForModel">
          {{ tr('为此模型新建 Key') }}
        </ElButton>
      </template>
    </FirstRequestTip>

    <div class="card">
      <div class="table-wrap">
        <ElTable class="zw-table keys-table" table-layout="auto" :data="pagedKeys" row-key="id">
          <ElTableColumn :label="tr('名称与标识')">
            <template #default="{ row: k }">
              <div class="u-semibold">{{ k.name }}</div>
              <div class="key-meta mono">
                <span>{{ k.keyPrefix || k.id }}</span>
                <span v-if="formatTime(k.lastUsedAt) !== '—'">{{ formatTime(k.lastUsedAt) }}</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="team.internalUse ? tr('有效期') : tr('预算护栏 / 有效期')">
            <template #default="{ row: k }">
              <div class="u-min-w-term">
                <template v-if="!team.internalUse && hasBudgetLimit(k)">
                  <div class="num u-flex u-size-12 u-between u-mb-2">
                    <ElTooltip :content="formatExactDecimal(k.budgetLimit, k.budgetCurrency || 'CNY')"><span>{{ k.budgetPeriod === 'daily' ? tr('日限') : tr('月限') }} {{ formatSummaryMoney(k.budgetLimit, k.budgetCurrency || 'CNY') }}</span></ElTooltip>
                    <strong>{{ budgetPct(k) }}%</strong>
                  </div>
                  <div class="mini-track">
                    <div class="mini-fill" :style="{ width: budgetPct(k) + '%', background: budgetPct(k) >= 80 ? 'var(--danger)' : 'var(--accent)' }" />
                  </div>
                </template>
                <ElTag size="small" type="info" v-else-if="!team.internalUse">{{ tr('预算不限') }}</ElTag>
                <div class="lifetime" :class="{ expired: k.expiresAt && Date.parse(k.expiresAt) <= now }">{{ keyLifetime(k.expiresAt, now) }}</div>
                <div v-if="k.expiresAt" class="lifetime">{{ exactExpiry(k.expiresAt, session.timeZone) }}</div>
                <small v-if="keyProblem(k, { team, now }) && !(k.expiresAt && Date.parse(k.expiresAt) <= now)" class="expired">{{ keyProblem(k, { team, now }) }}</small>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('模型 / IP / 限速')">
            <template #default="{ row: k }">
              <div class="u-flex u-wrap u-gap-2">
                <ElTag size="small" :type="k.allowedModels?.length ? 'primary' : 'info'">
                  {{ k.allowedModels?.length ? tr('限定 {0} 个模型', [k.allowedModels.length]) : tr('全部授权模型') }}
                </ElTag>
                <ElTag size="small" type="info" v-if="k.allowedIps?.length">{{ tr('IP 白名单 {0}', [k.allowedIps.length]) }}</ElTag>
              </div>
              <div class="num key-limits">
                <span>{{ tr('RPM：{0}', [hasPositiveLimit(k.rpmLimit) ? `${formatInt(k.rpmLimit)}/min` : tr('无限制')]) }}</span>
                <span>{{ tr('TPM：{0}', [hasPositiveLimit(k.tpmLimit) ? `${formatInt(k.tpmLimit)}/min` : tr('无限制')]) }}</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('故障重试 / 协议转换')">
            <template #default="{ row: k }">
              <div class="u-stack u-gap-2">
                <label class="switch-label">
                  <ElSwitch :model-value="k.retryEnabled" :disabled="!ownsKey(k)"
                    @change="togglePolicy(k, { retryEnabled: $event })" />
                  <span>{{ tr('有序重试') }}</span>
                </label>
                <label class="switch-label" :style="{ opacity: k.retryEnabled ? 1 : 0.48 }">
                  <ElSwitch :model-value="k.affinityEnabled" :disabled="!ownsKey(k) || !k.retryEnabled"
                    @change="togglePolicy(k, { affinityEnabled: $event })" />
                  <span>{{ tr('渠道亲和') }}</span>
                </label>
                <label class="switch-label">
                  <ElSwitch :model-value="!!k.allowProtocolConversion" :disabled="!ownsKey(k)"
                    @change="toggleProtocolConversion(k, $event)" />
                  <span>{{ tr('协议转换') }}</span>
                  <ElTag size="small" type="success" v-if="k.protocolConversionEffective" class="u-size-12">{{ tr('已生效') }}</ElTag>
                  <ElTooltip v-else-if="k.allowProtocolConversion" :content="tr('团队级协议转换未开启')">
                    <ElTag size="small" type="warning" class="u-size-12">{{ tr('待团队开启') }}</ElTag>
                  </ElTooltip>
                </label>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('近 24h 调用')">
            <template #default="{ row: k }">
              <div class="num u-semibold u-nowrap">
                {{ k.requests24h == null || k.requests24h < 0 ? tr('未知') : formatInt(k.requests24h) }}
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')">
            <template #default="{ row: k }">
              <div class="u-nowrap">
                <div class="row-actions">
                  <ElTooltip :content="tr('在 Playground 使用此 Key 在线试调')">
                    <ElButton class="btn btn-sm"
                      :disabled="teamUnavailable || !ownsKey(k) || !!keyProblem(k, { team, now })" @click="emit('open-playground', { keyId: k.id })">
                      {{ tr('试调') }}<ArrowUpRight :size="14" aria-hidden="true" /> </ElButton>
                  </ElTooltip>
                  <ElTooltip :content="tr('根据此 Key 的授权生成软件配置')">
                    <ElButton class="btn btn-sm"
                      :disabled="teamUnavailable || !ownsKey(k) || !!keyProblem(k, { team, now })" @click="setupKey(k)">
                      <Terminal :size="13" /> {{ tr('接入向导') }} </ElButton>
                  </ElTooltip>
                  <ElTooltip :content="tr('配置护栏')">
                    <ElButton :disabled="!ownsKey(k)" class="btn btn-sm btn-ghost btn-icon" :aria-label="tr('配置安全护栏')"
                      @click="openGuardrails(k)">
                      <SlidersHorizontal :size="13" />
                    </ElButton>
                  </ElTooltip>
                  <ElPopconfirm :title="tr('吊销 {0}（{1}）？最多 30 秒后，该 Key 的调用将返回 401，且不可恢复。', [k.name, k.keyPrefix])"
                    :width="310" :confirm-button-text="tr('确认吊销')" :cancel-button-text="tr('取消')"
                    confirm-button-type="danger" @confirm="confirmRevoke(k)">
                    <template #reference>
                      <ElButton class="btn btn-sm btn-ghost btn-icon u-danger" :disabled="!ownsKey(k) || revoking"
                        :aria-label="tr('吊销 API Key')">
                        <Trash2 :size="13" />
                      </ElButton>
                    </template>
                  </ElPopconfirm>
                </div>
              </div>
            </template>
          </ElTableColumn>
          <template #empty>{{ tr('当前团队暂无 API Key，点击右上角「新建 API Key」签发。') }}</template>
        </ElTable>
      </div>
      <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="teamKeys.length" />
    </div>

    <ElAlert :closable="false" show-icon type="info" v-if="apiUrls && !team.internalUse"
      class="action-alert u-mt-4">
      <span>
        <strong>{{ tr('兼容客户端余额查询：') }}</strong> {{ tr('ChatBox / NextChat / Cherry Studio 等客户端可直接携带普通模型 Key 查询') }} <code class="mono">{{ apiUrls.rootNoSlash }}/v1/dashboard/billing/subscription</code><span class="url-join">{{ tr('与') }}</span><code class="mono">{{ apiUrls.rootNoSlash }}/v1/dashboard/billing/usage</code> {{ tr('（亦支持省略') }} <code class="mono">/v1</code>{{ tr('；支持') }} <code class="mono">start_date</code> / <code class="mono">end_date</code>{{ tr('，不含诊断 Key）。') }} </span>
      <ElButton class="btn btn-sm"
        @click="copyText(`${apiUrls.rootNoSlash}/v1/dashboard/billing/subscription`, tr('余额查询地址'))">
        <Copy :size="12" /> {{ tr('复制余额查询地址') }} </ElButton>
    </ElAlert>

    <!-- Edit Guardrails Modal -->
    <EditorDialog ref="guardrailDialog" class="modal" @close="editingKey = null">
      <form class="modal-inner" @submit.prevent="saveGuardrails">
        <div class="modal-header">
          <h3>{{ tr('配置 Key 安全护栏 · {0}', [editingKey?.name]) }}</h3>
          <LanguageSwitch />
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="guardrailDialog?.close()"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <KeyExpiryField v-model:preset="guardForm.expirePreset" v-model:local="guardForm.expireLocal" editing
            :current="editingKey?.expiresAt" :time-zone="session.timeZone" :now="now" :invalid="!!guardForm.expireLocal && !editExpiry" />
          <small v-if="editDeadline" class="deadline" role="status">{{ editDeadline }}</small>
          <KeyLimitFields editing :internal="team.internalUse" v-model:period="guardForm.budgetPeriod"
            v-model:currency="guardForm.budgetCurrency" v-model:budget="guardForm.budgetLimit"
            v-model:rpm="guardForm.rpmLimit" v-model:tpm="guardForm.tpmLimit" v-model:ips="guardForm.allowedIpsText" />
          <div class="u-stack u-gap-2">
            <ElCheckbox class="scope-toggle" v-model="guardForm.restrictModels" aria-describedby="edit-key-scope">
              <span>{{ tr('限制可用模型') }}</span>
            </ElCheckbox>
            <small id="edit-key-scope" class="hint">{{ tr('关闭后，这把 Key 可使用团队授权的全部模型。') }}</small>
            <ModelAllowlist v-if="editingKey && guardForm.restrictModels" v-model="guardForm.allowedModels" :models="teamModels" :error="editModelError" />
          </div>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="guardrailDialog?.close()">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit" :disabled="!!editModelError || !editExpiry">{{ tr('保存护栏') }}</ElButton>
        </div>
      </form>
    </EditorDialog>

  </div>
</template>

<style scoped>
.url-join { margin-inline: var(--space-3); }
:deep(#guide-key) { width: min(300px, 100%); }
.switch-label { display: inline-flex; align-items: center; gap: var(--space-2); font-size: var(--font-size-12); cursor: pointer; white-space: nowrap; }
.switch-label > span { white-space: nowrap; }
.key-meta { display: flex; flex-wrap: wrap; gap: var(--space-1) var(--space-3); font-size: var(--font-size-12); color: var(--text-muted); margin-top: var(--space-1); }
.key-meta > span { white-space: nowrap; }
.keys-table :deep(td:first-child .cell) { overflow-wrap: anywhere; }
.key-meta > span:first-child { white-space: normal; }
@media (width < 1200px) {
  .keys-table :deep(.el-table__cell) { padding-inline: var(--space-3); }
}
.key-limits { display: flex; flex-wrap: wrap; gap: var(--space-1) var(--space-3); font-size: var(--font-size-12); color: var(--text-muted); margin-top: var(--space-2); }
.key-limits > span { white-space: nowrap; }
.lifetime { margin-top: var(--space-2); font-size: var(--font-size-12); color: var(--text-muted); overflow-wrap: anywhere; }
.expired { color: var(--danger); }
.deadline { color: var(--warn); }
.modal-body > * { flex-shrink: 0; }
.scope-toggle { display: flex; align-items: center; gap: var(--space-3); font-size: var(--font-size-13); cursor: pointer; }
.scope-toggle .el-switch { flex-shrink: 0; }
.mini-track { height: 5px; border-radius: var(--radius-full); background: var(--segment-bg); overflow: hidden; }
.mini-fill { height: 100%; border-radius: var(--radius-full); }
@media (width < 840px) {
  .modal-footer .btn { height: auto; min-height: var(--touch-control-height); white-space: normal; }
}
</style>
