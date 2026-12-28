<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ArrowLeft, ArrowRight, Check, CheckCircle2, RefreshCw, Send } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm, uuid } from '../api/client.js'
import { locale, tr } from '../i18n/index.js'
import { containsModelSecret, isValidManagedApiKey } from '../utils/format.js'
import { guideProtocols, upstreamSelection } from '../utils/firstSteps.js'
import { ElAlert, ElButton, ElInput, ElTag, ElTooltip } from '../utils/ui.js'
import ProviderLogo from './ProviderLogo.vue'
import { credentialState, prepareTrial, validProviderAddress } from './catalog/firstModel.js'
import { readProviderConnection, safeId, searchCatalog, upstreamChoices } from './catalog/quickConnect.js'

const PRESET_PROVIDER_URLS = {
  'deepseek-official': 'https://api.deepseek.com',
  'kimi-official': 'https://api.moonshot.cn/v1',
  'bailian-beijing': 'https://dashscope.aliyuncs.com',
  'volcengine-ark-beijing': 'https://ark.cn-beijing.volces.com',
  'amazon-bedrock': 'https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1',
  'google-vertex': 'https://aiplatform.googleapis.com/v1/publishers/google',
  'google-official': 'https://generativelanguage.googleapis.com',
  openrouter: 'https://openrouter.ai/api/v1',
}

const props = defineProps({
  stage: { type: String, default: '' },
  step: { type: Number, default: 0 },
  needsConfigure: { type: Boolean, default: false },
  hasNextStep: { type: Boolean, default: true },
})
const emit = defineEmits(['success', 'busy', 'update:stage', 'update:step', 'update:needsConfigure', 'next'])
const canManage = computed(() => adminSession.signedIn && hasPerm('catalog'))
const localStage = ref('provider')
const activeStage = computed({
  get: () => {
    if (props.stage) return props.stage
    if (props.step === 2) return 'model'
    return localStage.value
  },
  set: value => {
    localStage.value = value
    emit('update:stage', value)
    emit('update:step', value === 'model' ? 2 : 1)
  },
})
const activeStep = computed({
  get: () => (activeStage.value === 'model' ? 2 : 1),
  set: value => {
    activeStage.value = value === 2 ? 'model' : 'provider'
  },
})

const providers = ref([])
const presets = shallowRef(null)
const selected = ref('')
const custom = computed(() => selected.value === 0)
const connection = ref(null)
const provider = computed(() => connection.value?.provider)
const name = ref('')
const address = ref('')
const secret = ref(null)
const secretDraft = ref('')
const keyEntered = ref(false)
const keyRemoved = ref(false)
const keySaved = ref(false)
const editingKey = ref(false)
const credential = computed(() => credentialState(provider.value, presets.value))
const needsKey = computed(() => custom.value || editingKey.value || credential.value === 'missing')
const upstream = ref('')
const discovered = ref(null)
const result = shallowRef(null)
const phase = ref('')
const failure = ref('')
const busy = computed(() => !!phase.value)
let generation = 0
const pendingProvider = ref('')
let draftId = ''

function label(row) {
  return (locale.value === 'en' && row?.localized?.name) || row?.name || row?.id || ''
}

function providerDefaultUrl(row) {
  return row?.baseUrl || PRESET_PROVIDER_URLS[row?.id] || ''
}

function providerHost(row) {
  const raw = providerDefaultUrl(row)
  if (!raw) return ''
  try {
    const parsed = new URL(raw)
    let path = parsed.pathname || ''
    while (path.endsWith('/')) path = path.slice(0, -1)
    return parsed.host + path
  } catch {
    return raw
  }
}

function providerDesc(row) {
  const text = (locale.value === 'en' && row?.localized?.description) || row?.description || ''
  if (text) return text
  if (row?.id === 'openrouter') return tr('多模型聚合路由，统一 OpenAI 兼容入口')
  return ''
}

function isConfigured(row) {
  return ['configured', 'reference', 'preset'].includes(credentialState(row, presets.value))
}

function credentialLine(row) {
  if (!row) return ''
  if (row.credentialMask) return tr('API Key：{0}', row.credentialMask)
  if (row.apiKeyEnv) return tr('环境变量：{0}', row.apiKeyEnv)
  if (credentialState(row, presets.value) === 'preset') return tr('站点预置密钥')
  return ''
}

function secretEl() {
  return secret.value?.input || secret.value
}

function readKey() {
  const el = secretEl()
  return el && 'value' in el ? el.value : secretDraft.value
}

function onSecretInput(val) {
  keyEntered.value = !!(typeof val === 'string' ? val : val?.target?.value)
  keyRemoved.value = false
  failure.value = ''
}

const ready = computed(() => !busy.value && canManage.value && !pendingProvider.value &&
  (custom.value ? !!name.value.trim() && !!address.value.trim() : provider.value && !['unknown', 'address'].includes(credential.value)) &&
  (!needsKey.value || keyEntered.value))

const configureVerified = computed(() =>
  !custom.value && !editingKey.value && !!provider.value && !needsKey.value &&
  !['unknown', 'address'].includes(credential.value) && discovered.value !== null,
)
const canProceedFromConfigure = computed(() =>
  !busy.value && (configureVerified.value || ready.value),
)
const previewModels = computed(() => {
  const list = discovered.value || []
  return list.length < 5 ? list : list.slice(0, 6)
})

const choices = computed(() => {
  const existing = connection.value?.endpoints.filter(row => row.enabled) || []
  // Prefer the models the supplier actually returned over factory suggestions.
  return discovered.value?.length ? discovered.value.map(id => ({ id })) : upstreamChoices(existing, [])
})
const candidates = computed(() => {
  const model = upstream.value.trim()
  const query = choices.value.some(row => row.id === model) ? '' : model.toLowerCase()
  return choices.value.filter(choice => choice.id.toLowerCase().includes(query)).slice(0, 6)
})
const cost = computed(() => {
  switch (result.value?.costStatus) {
    case 'missing_price': return tr('成本待补')
    case 'usage_only': return tr('仅记录用量')
    case 'off': return tr('未启用费用核算')
    default: return tr('用量与成本待核')
  }
})
const validUsage = computed(() =>
  Number.isInteger(result.value?.usage?.promptTokens) && result.value.usage.promptTokens >= 0 &&
  Number.isInteger(result.value?.usage?.completionTokens) && result.value.usage.completionTokens >= 0,
)
const step2Tag = computed(() => {
  if (result.value) return { type: 'success', text: tr('已验证可用') }
  if (phase.value === 'discover' || phase.value === 'check') return { type: 'info', text: tr('正在获取清单…') }
  if (discovered.value?.length) return { type: 'success', text: tr('已读取 {0} 个型号', discovered.value.length) }
  if (keySaved.value) return { type: 'success', text: tr('已保存供应商密钥。') }
  return { type: 'success', text: tr('已配置') }
})
const trialTooltip = computed(() => tr('向所选供应商发送一次短消息，费用由站点承担。最多输出 128 Token，每分钟最多 3 次，不会自动发布。'))

function selectedTarget() {
  if (!canManage.value || !provider.value || busy.value || pendingProvider.value) return null
  const pair = upstreamSelection({ providerId: provider.value.id, upstreamModel: upstream.value })
  if (!pair) return null
  // A single current catalog match lets the delivery view recheck it directly.
  // Ambiguous or unregistered models need the existing picker and import preview.
  const lines = upstreamChoices(connection.value.endpoints, []).find(row => row.id === pair.upstreamModel)?.lines
  const line = lines?.length === 1 && lines[0]
  const protocol = line?.enabled && guideProtocols.find(api => line.protocols.includes(api) && line.approvedProtocols?.includes(api))
  if (!protocol || line.validationStatus !== 'passed') return pair
  return { ...pair, modelId: line.modelId, endpointId: line.id, protocol }
}
defineExpose({ selectedTarget })

function clearKey() {
  const el = secretEl()
  if (el && 'value' in el) el.value = ''
  secretDraft.value = ''
  keyEntered.value = false
  keyRemoved.value = false
}

function resetResult() {
  if (result.value) emit('success', null)
  result.value = null
  failure.value = ''
}

function resetProvider() {
  clearKey()
  resetResult()
  connection.value = discovered.value = null
  keySaved.value = false
  editingKey.value = false
  draftId = ''
  pendingProvider.value = name.value = address.value = upstream.value = ''
}

async function run(stepName, task) {
  if (!canManage.value || busy.value) return
  const token = ++generation
  const current = () => token === generation && canManage.value
  phase.value = stepName
  if (stepName !== 'read') emit('busy', true)
  resetResult()
  try {
    await task(current)
  } catch (error) {
    if (!current()) return
    if (pendingProvider.value && error.status === 400) pendingProvider.value = ''
    if (pendingProvider.value && (!error.status || error.status >= 500)) {
      failure.value = tr('请先刷新，核对供应商是否已保存。')
    } else if (phase.value === 'trial' && (!error.status || error.status >= 500)) {
      failure.value = tr('未收到有效回复，请核对调用记录后再试，避免重复产生费用。')
    } else if (error.status === 409) failure.value = tr('接入配置已变化，请刷新后再试。')
    else if (phase.value === 'discover') discovered.value = []
    else if (stepName === 'read') failure.value = tr('无法读取供应商，请刷新后再试。')
    else failure.value = error.message || tr('接入未完成，请刷新后核对已保存的配置。')
  } finally {
    if (current()) {
      phase.value = ''
      if (stepName !== 'read') emit('busy', false)
    }
  }
}

async function loadConnection(id, current) {
  const next = await readProviderConnection(controlApi, id, current)
  if (!current()) return
  if (next.provider.catalogRevision == null) throw new Error(tr('接入配置已变化，请刷新后再试。'))
  connection.value = next
  selected.value = id
  pendingProvider.value = ''
  const idx = providers.value.findIndex(row => row.id === id)
  if (idx >= 0) providers.value[idx] = next.provider
  else providers.value.push(next.provider)
}

function refresh() {
  return run('read', async current => {
    const [rows, flags] = await Promise.all([
      searchCatalog(controlApi, 'providers', '', current),
      controlApi.presetCredentials().catch(() => null),
    ])
    if (!current()) return
    const preferred = rows.find(row => credentialState(row, flags) === 'preset')
    const saved = rows.find(row => row.id === pendingProvider.value)
    providers.value = rows
    presets.value = flags
    if (!saved) pendingProvider.value = ''
    if (custom.value && !saved) return
    const id = saved?.id || selected.value || preferred?.id
    if (!id) { selected.value = rows.length ? '' : 0; return }
    clearKey()
    connection.value = discovered.value = null
    await loadConnection(id, current)
  })
}

function choose(id) {
  if (busy.value || id === selected.value) return
  resetProvider()
  selected.value = id ?? ''
  if (id === 0) {
    emit('update:needsConfigure', true)
    activeStage.value = 'configure'
    return
  }
  if (id) return run('read', current => loadConnection(id, current))
}

async function selectCard(id) {
  if (busy.value) return
  if (id === 0) {
    if (!custom.value) choose(0)
    emit('update:needsConfigure', true)
    activeStage.value = 'configure'
    return
  }
  if (selected.value !== id) await choose(id)
  else if (!connection.value) await run('read', current => loadConnection(id, current))
  if (selected.value !== id || !provider.value || failure.value) return
  if (!needsKey.value && !['unknown', 'address'].includes(credential.value)) {
    emit('update:needsConfigure', false)
    activeStage.value = 'model'
    if (discovered.value === null) await submit(true)
  } else {
    emit('update:needsConfigure', true)
    activeStage.value = 'configure'
  }
}

async function testConfigureConnection() {
  if (!ready.value) return
  await submit(true)
}

async function saveAndNext() {
  if (configureVerified.value) {
    activeStage.value = 'model'
    return
  }
  if (!ready.value) return
  await submit(true)
  if (!failure.value && provider.value && !needsKey.value && !['unknown', 'address'].includes(credential.value)) {
    activeStage.value = 'model'
  }
}

function backToProviders() {
  if (busy.value) return
  clearKey()
  editingKey.value = false
  failure.value = ''
  activeStage.value = 'provider'
}

function startEditKey() {
  if (busy.value) return
  clearKey()
  failure.value = ''
  editingKey.value = true
}

function cancelEditKey() {
  if (busy.value) return
  clearKey()
  failure.value = ''
  editingKey.value = false
}

function backFromModel() {
  if (busy.value) return
  activeStage.value = props.needsConfigure ? 'configure' : 'provider'
}

async function saveKey(current) {
  const managedApiKey = readKey()
  if (!isValidManagedApiKey(managedApiKey)) throw new Error(tr('请核对密钥，去掉空格或换行。'))
  const baseUrl = address.value.trim()
  if (custom.value && !validProviderAddress(baseUrl)) throw new Error(tr('请填写有效的 API 地址，去掉用户名、密码、查询参数和片段。'))
  if (containsModelSecret(name.value) || [name.value, baseUrl, upstream.value].some(text => text.includes(managedApiKey))) {
    throw new Error(tr('请勿输入完整 API Key。'))
  }
  // A lost response can precede commit. A negative refresh must not turn a retry into a second provider.
  if (custom.value && !draftId) draftId = 'provider-' + uuid()
  const id = custom.value ? draftId : provider.value.id
  const body = custom.value ? { name: name.value.trim(), baseUrl, managedApiKey } : { managedApiKey }
  const options = custom.value
    ? { createOnly: true }
    : editingKey.value
      ? { expectedRevision: provider.value.catalogRevision }
      : { onlyIfUnconfigured: true, expectedRevision: provider.value.catalogRevision }
  pendingProvider.value = id
  clearKey()
  await controlApi.saveCatalog('providers', id, body, options)
  if (!current()) return
  keySaved.value = true
  editingKey.value = false
  await loadConnection(id, current)
  if (current() && (provider.value.credentialMode !== 'managed' || (baseUrl && provider.value.baseUrl !== baseUrl))) {
    throw new Error(tr('接入配置已变化，请刷新后再试。'))
  }
}

function submit(checkOnly) {
  const model = upstream.value.trim()
  if (!ready.value || (!checkOnly && !safeId(model))) return
  return run(checkOnly ? 'check' : 'prepare', async current => {
    if (needsKey.value) await saveKey(current)
    if (!current()) return
    const providerId = provider.value.id
    if (checkOnly) {
      phase.value = 'discover'
      discovered.value = null
      const response = await controlApi.discoverProviderModels(providerId, provider.value.catalogRevision)
      if (!current()) return
      const matches = response?.providerId === providerId && response.ok === true && Array.isArray(response.models)
      discovered.value = matches ? [...new Set(response.models.map(row => row.id).filter(safeId))] : []
      return
    }
    const line = await prepareTrial(controlApi, connection.value, model, current)
    if (!current() || !line) return
    phase.value = 'trial'
    const reply = await controlApi.trialEndpoint(line.id, line.catalogRevision)
    if (!current()) return
    if (reply?.ok !== true || typeof reply.reply !== 'string' || !reply.reply.trim()) throw new Error()
    result.value = { ...reply, providerId, providerName: label(provider.value), modelId: line.modelId,
      upstreamModel: model, endpointId: line.id }
    emit('success', result.value)
  })
}

watch(upstream, resetResult, { flush: 'sync' })
watch([() => name.value.trim(), () => address.value.trim()], ([, url], [, previous]) => {
  draftId = ''
  if (url !== previous && keyEntered.value) {
    clearKey()
    keyRemoved.value = true
  }
}, { flush: 'sync' })
watch([() => adminSession.mode, () => adminSession.userId, canManage], () => {
  ++generation
  if (busy.value && phase.value !== 'read') emit('busy', false)
  resetProvider()
  selected.value = phase.value = ''
  emit('update:needsConfigure', false)
  activeStage.value = 'provider'
  providers.value = []
  presets.value = null
  if (canManage.value) refresh()
}, { flush: 'sync' })
onMounted(refresh)
onBeforeUnmount(() => { ++generation; clearKey() })
</script>

<template>
  <section class="card first-model" :aria-busy="busy">
    <div v-if="!canManage" class="fm-body">
      <ElAlert type="warning" :closable="false" show-icon>{{ tr('请联系{0}管理员。', tr('模型与路由')) }}</ElAlert>
    </div>

    <!-- Step 1: Provider card grid -->
    <div v-else-if="activeStage === 'provider'" class="fm-body">
      <div class="fm-card-head">
        <div>
          <h2>{{ tr('选择供应商') }}</h2>
          <p class="fm-card-sub">{{ tr('点击已配置密钥的供应商直接进入下一步，或点击未配置的供应商填写密钥。') }}</p>
        </div>
        <ElButton text size="small" :disabled="busy" @click="refresh">
          <RefreshCw :size="13" :class="{ spin: phase === 'read' }" aria-hidden="true" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>

      <div class="provider-grid">
        <button
          v-for="row in providers"
          :key="row.id"
          type="button"
          class="provider-card"
          :class="{ selected: selected === row.id }"
          :disabled="busy"
          :aria-pressed="selected === row.id"
          @click="selectCard(row.id)"
        >
          <span class="provider-card-top">
            <span class="provider-card-brand">
              <ProviderLogo :provider="row" :size="24" />
              <strong class="provider-card-name">{{ label(row) }}</strong>
            </span>
            <ElTag v-if="isConfigured(row)" type="success" effect="light" size="small">{{ tr('已配置') }}</ElTag>
          </span>
          <span class="provider-card-host" :class="{ mono: !!providerHost(row) }">
            {{ providerHost(row) || tr('使用站点预设的 API 地址') }}
          </span>
          <span v-if="providerDesc(row)" class="provider-card-desc">{{ providerDesc(row) }}</span>
        </button>

        <button
          type="button"
          class="provider-card provider-card-custom"
          :class="{ selected: custom }"
          :disabled="busy"
          :aria-pressed="custom"
          @click="selectCard(0)"
        >
          <span class="provider-card-top">
            <span class="provider-card-brand">
              <ProviderLogo custom :size="24" />
              <strong class="provider-card-name">{{ tr('自定义供应商') }}</strong>
            </span>
          </span>
          <span class="provider-card-host">{{ tr('OpenAI 兼容接口') }}</span>
          <span class="provider-card-desc">{{ tr('接入任意兼容 OpenAI 的接口') }}</span>
        </button>
      </div>

      <ElAlert
        v-if="failure"
        type="error"
        :closable="false"
        show-icon
        role="alert"
      >
        <div class="fm-error-inline">
          <span>{{ failure }}</span>
          <ElButton size="small" :disabled="busy" @click="refresh">{{ tr('刷新') }}</ElButton>
        </div>
      </ElAlert>
    </div>

    <!-- Step 2 (conditional): Configure unconfigured or custom provider -->
    <div v-else-if="activeStage === 'configure'" class="fm-body step-reveal">
      <div class="step2-provider-bar">
        <div class="step2-provider-left">
          <ProviderLogo :provider="custom ? null : provider" :custom="custom" :size="30" />
          <div class="step2-provider-info">
            <div class="step2-provider-line">
              <strong>{{ custom ? tr('配置自定义供应商') : label(provider) }}</strong>
              <ElTag v-if="configureVerified" type="success" effect="light" size="small">
                {{ discovered?.length ? tr('已读取 {0} 个型号', discovered.length) : tr('已验证可用') }}
              </ElTag>
            </div>
            <span class="meta-url" :class="{ mono: !custom && !!providerDefaultUrl(provider) }">
              {{ custom ? tr('填写供应商名称、接口地址与密钥后，可获取模型清单，不会发送对话。') : (providerDefaultUrl(provider) || tr('使用站点预设的 API 地址')) }}
            </span>
            <span v-if="!custom && credentialLine(provider)" class="meta-credential mono">
              {{ credentialLine(provider) }}
            </span>
          </div>
        </div>
        <ElButton text size="small" :disabled="busy" @click="backToProviders">
          {{ tr('更换供应商') }}
        </ElButton>
      </div>

      <ElAlert v-if="!custom && provider && credential === 'address'" type="warning" :closable="false" show-icon>
        {{ tr('此供应商已修改 API 地址。请在供应商设置中核对地址并明确指定密钥，或恢复预置地址后刷新。') }}
      </ElAlert>
      <ElAlert v-else-if="!custom && provider && credential === 'unknown'" type="warning" :closable="false" show-icon>
        {{ tr('暂时无法确认预置密钥，请重新读取。') }}
      </ElAlert>

      <div v-else-if="custom || needsKey" class="fm-fields">
        <template v-if="custom">
          <div class="fm-row">
            <label for="first-provider-name" class="fm-label">{{ tr('供应商名称') }}</label>
            <div class="fm-control">
              <ElInput
                id="first-provider-name"
                v-model="name"
                class="fm-input-main"
                :disabled="busy || !!pendingProvider"
                :placeholder="tr('例如 我的中转供货商')"
                autocomplete="off"
                :maxlength="256"
                @input="failure = ''"
              />
            </div>
          </div>
          <div class="fm-row">
            <label for="first-provider-url" class="fm-label">{{ tr('API 地址') }}</label>
            <div class="fm-control">
              <ElInput
                id="first-provider-url"
                v-model="address"
                class="mono fm-input-main"
                :disabled="busy || !!pendingProvider"
                :placeholder="tr('如：{0}', 'https://api.deepseek.com')"
                autocomplete="off"
                :maxlength="2048"
                spellcheck="false"
                @input="failure = ''"
              />
              <span class="hint">{{ tr('填写兼容 OpenAI 对话的 API 地址，保留所需的版本路径。') }}</span>
            </div>
          </div>
        </template>

        <div v-if="needsKey" class="fm-row">
          <label for="first-provider-key" class="fm-label">{{ tr('供应商密钥') }}</label>
          <div class="fm-control">
            <ElInput
              id="first-provider-key"
              ref="secret"
              v-model="secretDraft"
              type="password"
              show-password
              class="mono fm-input-main"
              :disabled="busy || !!pendingProvider"
              :placeholder="editingKey ? tr('输入新的 API Key 覆盖当前密钥') : tr('输入供应商提供的 API Key')"
              autocomplete="new-password"
              :maxlength="8192"
              spellcheck="false"
              @input="onSecretInput"
            />
            <span v-if="keyRemoved" class="hint warn-text" role="status">
              {{ tr('API 地址已更改，原密钥已清空。请为新地址重新输入密钥。') }}
            </span>
            <span class="hint">{{ tr('保存后用于连接此供应商，不会自动发布模型。') }}</span>
          </div>
        </div>
      </div>

      <div v-if="configureVerified && !failure" class="trial-result configure-result step-reveal" role="status">
        <div class="configure-result-head">
          <CheckCircle2 :size="16" class="trial-ok-icon" aria-hidden="true" />
          <span class="trial-reply">
            {{ discovered.length
              ? tr('连接成功，已读取 {0} 个型号。', discovered.length)
              : tr('已保存密钥，该地址未返回模型清单，可在下一步手动填写。') }}
          </span>
        </div>
        <ul v-if="previewModels.length" class="discovered-list" :class="{ compact: discovered.length >= 5 }">
          <li v-for="id in previewModels" :key="id" class="discovered-item">
            <span class="discovered-dot" aria-hidden="true">·</span>
            <span class="mono">{{ id }}</span>
          </li>
          <li v-if="discovered.length > previewModels.length" class="discovered-item discovered-more">
            <span class="discovered-dot" aria-hidden="true">·</span>
            <span>{{ tr('等共 {0} 个型号', discovered.length) }}</span>
          </li>
        </ul>
      </div>

      <ElAlert
        v-if="failure || (!busy && pendingProvider)"
        type="error"
        :closable="false"
        show-icon
        role="alert"
      >
        <div class="fm-error-inline">
          <span v-if="failure">{{ failure }}</span>
          <ElButton size="small" :disabled="busy" @click="refresh">{{ tr('刷新') }}</ElButton>
        </div>
      </ElAlert>

      <footer class="fm-footer">
        <div class="fm-footer-left">
          <ElButton v-if="editingKey" :disabled="busy" @click="cancelEditKey">
            <span>{{ tr('取消修改') }}</span>
          </ElButton>
          <ElButton v-else :disabled="busy" @click="backToProviders">
            <ArrowLeft :size="14" aria-hidden="true" />
            <span>{{ tr('上一步') }}</span>
          </ElButton>
          <ElButton
            v-if="configureVerified"
            :disabled="busy"
            @click="startEditKey"
          >
            <span>{{ tr('修改密钥') }}</span>
          </ElButton>
          <ElButton
            v-else-if="needsKey || !configureVerified"
            :disabled="!ready"
            :aria-busy="phase === 'check' || phase === 'discover'"
            @click="testConfigureConnection"
          >
            <RefreshCw :size="13" :class="{ spin: phase === 'check' || phase === 'discover' }" aria-hidden="true" />
            <span>
              {{ phase === 'check' ? tr('保存中…') : phase === 'discover' ? tr('正在获取清单…') : needsKey ? tr('保存并获取模型清单') : tr('获取模型清单') }}
            </span>
          </ElButton>
        </div>
        <ElButton
          type="primary"
          class="fm-next"
          :disabled="!canProceedFromConfigure"
          :aria-busy="phase === 'check' || phase === 'discover'"
          @click="saveAndNext"
        >
          <span>
            {{ configureVerified ? tr('下一步') : phase === 'check' ? tr('保存中…') : phase === 'discover' ? tr('正在获取清单…') : tr('保存并下一步') }}
          </span>
          <ArrowRight :size="14" aria-hidden="true" />
        </ElButton>
      </footer>
    </div>

    <!-- Step 2 / Step 3: Select chat model & optional trial -->
    <div v-else class="fm-body step-reveal">
      <div class="step2-provider-bar">
        <div class="step2-provider-left">
          <ProviderLogo :provider="provider" :size="30" />
          <div class="step2-provider-info">
            <div class="step2-provider-line">
              <strong>{{ provider ? label(provider) : '' }}</strong>
              <ElTag :type="step2Tag.type" effect="light" size="small">{{ step2Tag.text }}</ElTag>
            </div>
            <span class="meta-url" :class="{ mono: !!providerDefaultUrl(provider) }">
              {{ providerDefaultUrl(provider) || tr('使用站点预设的 API 地址') }}
            </span>
            <span v-if="credentialLine(provider)" class="meta-credential mono">
              {{ credentialLine(provider) }}
            </span>
          </div>
        </div>
        <ElButton text size="small" :disabled="busy" @click="backToProviders">
          {{ tr('更换供应商') }}
        </ElButton>
      </div>

      <div class="fm-fields">
        <div class="fm-row">
          <label for="first-model-name" class="fm-label">{{ tr('对话模型') }}</label>
          <div class="fm-control">
            <div class="fm-model-bar">
              <ElInput
                id="first-model-name"
                v-model="upstream"
                class="mono fm-input-main"
                :disabled="busy"
                :maxlength="256"
                :placeholder="tr('选择或输入对话型号')"
                autocomplete="off"
                spellcheck="false"
                clearable
              />
              <ElButton
                :disabled="!ready"
                :aria-busy="phase === 'check' || phase === 'discover'"
                @click="submit(true)"
              >
                <RefreshCw :size="13" :class="{ spin: phase === 'check' || phase === 'discover' }" aria-hidden="true" />
                <span>{{ phase === 'discover' ? tr('正在获取清单…') : tr('重新获取') }}</span>
              </ElButton>
            </div>

            <div v-if="candidates.length" class="model-suggestions">
              <button
                v-for="row in candidates"
                :key="row.id"
                class="model-chip mono"
                type="button"
                :disabled="busy"
                :aria-pressed="row.id === upstream"
                @click="upstream = row.id"
              >
                <Check v-if="row.id === upstream" :size="12" :stroke-width="2.5" aria-hidden="true" />
                <span>{{ row.id }}</span>
              </button>
            </div>

            <span class="hint" role="status">
              {{ phase === 'discover' ? tr('正在获取清单…') :
                discovered === null ? tr('可点选上方候选模型或直接输入模型名。') :
                  discovered.length ? tr('已读取 {0} 个型号，也可直接手填。', discovered.length) :
                    tr('未能获取型号清单，可直接填写供应商提供的对话型号。') }}
            </span>
            <span v-if="containsModelSecret(upstream)" class="hint warn-text">{{ tr('请勿输入完整 API Key。') }}</span>
          </div>
        </div>
      </div>

      <ElAlert
        v-if="failure || (!busy && pendingProvider)"
        type="error"
        :closable="false"
        show-icon
        role="alert"
      >
        <div class="fm-error-inline">
          <span v-if="failure">{{ failure }}</span>
          <ElButton size="small" :disabled="busy" @click="refresh">{{ tr('刷新') }}</ElButton>
        </div>
      </ElAlert>

      <div v-if="result" class="trial-result step-reveal" role="status">
        <CheckCircle2 :size="16" class="trial-ok-icon" aria-hidden="true" />
        <div class="trial-result-body">
          <span class="trial-reply">{{ result.reply }}</span>
          <span v-if="validUsage" class="trial-tokens num">
            {{ tr('输入 {0}，输出 {1} Token', result.usage.promptTokens, result.usage.completionTokens) }}
          </span>
        </div>
      </div>

      <footer class="fm-footer">
        <div class="fm-footer-left">
          <ElButton :disabled="busy" @click="backFromModel">
            <ArrowLeft :size="14" aria-hidden="true" />
            <span>{{ tr('上一步') }}</span>
          </ElButton>
          <ElTooltip :content="trialTooltip" placement="top">
            <span class="tooltip-wrap">
              <ElButton
                :disabled="!ready || !safeId(upstream.trim())"
                :aria-busy="phase === 'trial' || phase === 'prepare'"
                @click="submit(false)"
              >
                <Send :size="13" aria-hidden="true" />
                <span>
                  {{ phase === 'prepare' ? tr('正在校验接入…') : phase === 'trial' ? tr('正在发送…') : result ? tr('再次发送测试消息') : tr('发送测试消息') }}
                </span>
              </ElButton>
            </span>
          </ElTooltip>
          <span class="hint">{{ tr('可跳过，测试费用由站点承担。') }}</span>
        </div>
        <ElButton type="primary" class="fm-next" :disabled="busy" @click="emit('next')">
          <span>{{ hasNextStep ? tr('下一步') : tr('进入工作台') }}</span>
          <ArrowRight :size="14" aria-hidden="true" />
        </ElButton>
      </footer>
    </div>
  </section>
</template>

<style scoped>
.first-model {
  border-radius: var(--radius-lg);
  overflow: hidden;
  min-height: var(--wizard-card-height, 400px);
  display: flex;
  flex-direction: column;
}
.fm-body {
  flex: 1 1 auto;
  padding: var(--space-6);
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}
.fm-body p {
  margin: 0;
}

.fm-card-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-4);
}
.fm-card-head h2 {
  margin: 0;
  font-size: var(--font-size-16);
  font-weight: var(--weight-semibold);
  letter-spacing: -0.015em;
}
.fm-card-sub {
  margin-top: var(--space-2) !important;
  font-size: var(--font-size-13);
  color: var(--text-secondary);
  line-height: 1.5;
}

.provider-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  grid-auto-rows: 1fr;
  gap: var(--space-4);
}
.provider-card {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  justify-content: flex-start;
  gap: var(--space-2);
  height: 100%;
  min-height: 108px;
  padding: var(--space-4);
  border: 1.5px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface);
  text-align: left;
  cursor: pointer;
  min-width: 0;
  overflow: hidden;
  transition: border-color var(--dur-fast) var(--ease-apple), background-color var(--dur-fast) var(--ease-apple), box-shadow var(--dur-fast) var(--ease-apple);
}
.provider-card:hover:not(:disabled) {
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
  background: color-mix(in srgb, var(--accent) 4%, transparent);
}
.provider-card.selected {
  border-color: var(--accent);
  background: var(--accent-soft);
  box-shadow: var(--ring-highlight);
}
.provider-card:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}
.provider-card-custom {
  border-style: dashed;
  background: var(--surface-subtle);
}
.provider-card-custom.selected {
  border-style: solid;
  background: var(--accent-soft);
}
.provider-card-top {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  flex-wrap: nowrap;
}
.provider-card-brand {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
  min-width: 0;
  flex: 1 1 auto;
}
.provider-card-top :deep(.el-tag) {
  flex-shrink: 0;
}
.provider-card-name {
  flex: 1 1 auto;
  min-width: 0;
  font-size: var(--font-size-13);
  font-weight: var(--weight-semibold);
  color: var(--text);
  line-height: 1.35;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.provider-card.selected .provider-card-name {
  color: var(--accent-soft-text);
}
.provider-card-host {
  font-size: var(--font-size-12);
  color: var(--text-muted);
  width: 100%;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.provider-card-desc {
  width: 100%;
  max-width: 100%;
  font-size: var(--font-size-12);
  color: var(--text-secondary);
  line-height: 1.45;
  overflow-wrap: anywhere;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.step2-provider-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  flex-wrap: wrap;
  padding: var(--space-4) var(--space-5);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
.step2-provider-left {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  min-width: 0;
  flex: 1 1 auto;
}
.step2-provider-info {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  min-width: 0;
}
.step2-provider-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-3);
}
.step2-provider-line strong {
  font-size: var(--font-size-14);
  font-weight: var(--weight-semibold);
  color: var(--text);
}

.fm-fields {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}
.fm-row {
  display: grid;
  grid-template-columns: 88px minmax(0, 1fr);
  column-gap: var(--space-5);
  align-items: start;
}
.fm-label {
  padding-top: var(--space-3);
  font-size: var(--font-size-13);
  font-weight: var(--weight-semibold);
  color: var(--text-secondary);
  line-height: 1.4;
}
.fm-control {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  min-width: 0;
}
.fm-input-main {
  width: 100%;
  max-width: 420px;
}
.fm-model-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-3);
}

.meta-url {
  font-size: var(--font-size-12);
  color: var(--text-muted);
  overflow-wrap: anywhere;
}
.meta-credential {
  font-size: var(--font-size-12);
  color: var(--text-secondary);
  overflow-wrap: anywhere;
}

.model-suggestions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
.model-chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-2) var(--space-4);
  border-radius: var(--radius-full);
  border: 1px solid var(--border);
  background: var(--surface);
  color: var(--text-secondary);
  font-size: var(--font-size-12);
  cursor: pointer;
  max-width: 100%;
  overflow-wrap: anywhere;
  white-space: normal;
  transition: border-color var(--dur-fast) var(--ease-apple), background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.model-chip:hover:not(:disabled) {
  border-color: var(--border-strong);
  color: var(--text);
  background: var(--surface-subtle);
}
.model-chip[aria-pressed="true"] {
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  font-weight: var(--weight-semibold);
}
.model-chip:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.hint {
  color: var(--text-muted);
  font-size: var(--font-size-12);
  line-height: 1.5;
  overflow-wrap: anywhere;
}
.warn-text {
  color: var(--warn);
}

.fm-error-inline {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--space-3) var(--space-4);
}

.trial-result {
  display: flex;
  align-items: flex-start;
  gap: var(--space-3);
  padding: var(--space-4) var(--space-5);
  border-radius: var(--radius-md);
  background: var(--ok-soft);
  border: 1px solid color-mix(in srgb, var(--ok) 24%, transparent);
  overflow-wrap: anywhere;
}
.configure-result {
  flex-direction: column;
  gap: var(--space-3);
}
.configure-result-head {
  display: flex;
  align-items: center;
  gap: var(--space-3);
}
.discovered-list {
  list-style: none;
  margin: 0;
  padding: var(--space-2) 0 0 var(--space-6);
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  width: 100%;
  border-top: 1px solid var(--ok-soft);
}
.discovered-list.compact {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-2) var(--space-5);
}
.discovered-item {
  display: flex;
  align-items: baseline;
  gap: var(--space-2);
  font-size: var(--font-size-12);
  line-height: 1.45;
  color: var(--text);
  min-width: 0;
  overflow-wrap: anywhere;
}
.discovered-dot {
  color: var(--ok);
  font-weight: var(--weight-bold);
  flex-shrink: 0;
}
.discovered-more {
  color: var(--text-secondary);
}
.trial-ok-icon {
  color: var(--ok);
  flex-shrink: 0;
  margin-top: var(--space-1);
}
.trial-result-body {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: var(--space-2) var(--space-4);
  min-width: 0;
  flex: 1 1 auto;
}
.trial-reply {
  font-size: var(--font-size-13);
  line-height: 1.55;
  color: var(--text);
  white-space: pre-wrap;
}
.trial-tokens {
  font-size: var(--font-size-12);
  color: var(--text-secondary);
  white-space: nowrap;
}

.fm-footer {
  margin-top: auto;
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--space-3) var(--space-4);
  padding-top: var(--space-5);
  border-top: 1px solid var(--border-subtle);
}
.fm-footer-left {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-3);
}
.tooltip-wrap {
  display: inline-flex;
}
.fm-next {
  font-weight: var(--weight-semibold);
}

@media (width < 901px) {
  .provider-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (width < 600px) {
  .first-model {
    min-height: 0;
  }
  .fm-body {
    padding: var(--space-5);
  }
  .fm-row {
    grid-template-columns: minmax(0, 1fr);
    row-gap: var(--space-2);
  }
  .fm-label {
    padding-top: 0;
  }
  .fm-input-main {
    max-width: none;
  }
}
@media (width < 600px) {
  .provider-grid {
    grid-template-columns: 1fr;
  }
}
</style>
