<script setup>
import { ElAlert, ElButton, ElDisclosure, ElTag } from '../../../common-fe/src/utils/ui.js'
import { locale, tr, useMessage } from '../i18n/index.js'
import LanguageSwitch from './LanguageSwitch.vue'
import KeySummary from './KeySummary.vue'
import PortalEntitySelect from './PortalEntitySelect.vue'
import { computed, nextTick, onBeforeUnmount, ref, useId, watch } from 'vue'
import { ArrowUpRight, BookOpen, Check, Copy, KeyRound, Terminal, X } from 'lucide-vue-next'
import { portalApi, session } from '../api/client.js'
import { accessCheck, agyWires, authorizedModels, clientConfig, clientOptions, ClientSetupError, keyPlaceholder, protocolFor } from '../utils/clientSetup.js'
import { keyProblem, manualLink, usableKeys } from '../utils/firstRequest.js'
import { keyOption, personalKey } from '../utils/modelKey.js'
import { teamExpired, teamExpiryNotice } from '../utils/keyExpiry.js'

const props = defineProps({
  team: { type: Object, required: true },
  keys: { type: Array, default: () => [] },
  keyLoading: Boolean,
  keyError: Boolean,
  now: Number,
})
const emit = defineEmits(['choice', 'create', 'refresh', 'close', 'navigate'])
const modelId = useId()
const createButton = ref(null)
const heading = ref(null)
const loading = ref(false)
const error = useMessage()
const models = ref([])
const client = ref('curl')
const clientGuide = computed(() => manualLink(client.value === 'agy' ? 'antigravity-cli' : 'client-setup', session.siteSettings))
const selected = ref('')
const copied = ref('')
const copyError = useMessage()
const allowed = ref([])
const preferred = ref('')
const preferredProtocol = ref('')
const pinnedId = ref('')
const chosenId = ref('')
const teamUnavailable = computed(() => teamExpired(props.team, props.now))
const mine = computed(() => props.keys.filter(key => personalKey(key, session.user?.id, props.team.id)))
const pinned = computed(() => mine.value.find(key => key.id === pinnedId.value))
const pinnedProblem = computed(() => {
  if (!pinnedId.value || props.keyLoading) return ''
  if (!pinned.value || props.keyError) return tr('无法核对此 Key，请刷新后重试。')
  const problem = keyProblem(pinned.value, { team: props.team, model: preferred.value, now: props.now })
  if (problem) return problem
  const names = pinned.value.allowedModels
  if (names?.length && models.value.length && !models.value.some(model => names.includes(model.name))) return tr('此 Key 未授权所选模型。')
  return ''
})
const compatible = computed(() => {
  if (pinnedId.value && (!pinned.value || pinnedProblem.value)) return []
  const key = pinned.value
  const grants = new Set(props.team.models || [])
  return models.value.flatMap(model => {
    if (!grants.has(model.name)) return []
    if (key?.allowedModels?.length && !key.allowedModels.includes(model.name)) return []
    const protocols = !props.team.allowProtocolConversion || (key && !key.protocolConversionEffective)
      ? model.protocols.filter(p => !model.converted?.includes(p)) : model.protocols
    const candidate = { ...model, protocols }
    return protocolFor(client.value, candidate) ? [candidate] : []
  })
})
const options = computed(() => compatible.value.map(m => ({
  id: m.name,
  detail: client.value === 'agy' ? m.protocols.filter(p => agyWires[p]).join(' · ') : protocolFor(client.value, m),
})))
const selectedModel = computed(() => compatible.value.find(m => m.name === selected.value))
const agyProtocols = computed(() => client.value === 'agy' ? selectedModel.value?.protocols.filter(p => agyWires[p]) || [] : [])
const current = computed(() => {
  const model = selectedModel.value
  if (!model || !preferredProtocol.value) return model
  const target = { ...model, protocols: [preferredProtocol.value] }
  if (!protocolFor(client.value, target)) return model
  return model.protocols.includes(preferredProtocol.value) ? target : undefined
})
const protocol = computed(() => protocolFor(client.value, current.value))
const needsConversion = computed(() => !!current.value?.converted?.includes(protocol.value))
const matches = computed(() => usableKeys(mine.value, session.user?.id, props.team, selected.value, {
  needsConversion: needsConversion.value, now: props.now,
}))
const selectedKey = computed(() => {
  const id = pinnedId.value || chosenId.value
  return id ? matches.value.find(key => key.id === id) : matches.value[0]
})
const deadline = computed(() => teamExpiryNotice(props.team, props.now, session.timeZone, selectedKey.value?.expiresAt))
const keyOptions = computed(() => matches.value.map(keyOption))
const problems = computed(() => [...new Set(mine.value.map(key =>
  keyProblem(key, { team: props.team, model: selected.value, now: props.now })).filter(Boolean))].join(' '))
const config = computed(() => {
  try {
    if (!current.value || loading.value || teamUnavailable.value || session.modelBaseStatus === 'loading' || (pinnedId.value && !selectedKey.value)) return { blocks: [] }
    if (session.modelBaseStatus === 'error') return { blocks: [], message: tr('模型 API 地址无效，请联系管理员核对。') }
    return {
      blocks: clientConfig(client.value, current.value, session.modelApiBase),
      check: { label: tr('免费检查 Key 授权 · Bash'), text: accessCheck(session.modelApiBase) },
    }
  } catch (error) {
    return { blocks: [], message: error instanceof ClientSetupError ? error.message : tr('模型 API 地址无效，请联系管理员核对。') }
  }
})

let revision = 0
function reset() {
  revision++
  models.value = []
  allowed.value = []
  pinnedId.value = chosenId.value = ''
  selected.value = preferred.value = preferredProtocol.value = ''
  copied.value = copyError.value = error.value = ''
  loading.value = false
}

async function open(restrictions = [], model = '', protocol = '', software = 'curl', keyId = '') {
  reset()
  const ticket = revision
  const team = props.team
  allowed.value = [...restrictions]
  pinnedId.value = keyId
  preferred.value = model
  preferredProtocol.value = protocol
  client.value = software
  loading.value = true
  emit('refresh')
  nextTick(() => { if (ticket === revision) heading.value?.focus({ preventScroll: true }) })
  await refreshModels(ticket, team, model, protocol, restrictions)
}

async function refreshModels(ticket, team, model, protocol, restrictions) {
  try {
    const [, choices] = await Promise.all([
      portalApi.getModelApiBase(),
      authorizedModels(portalApi, team, model ? [model] : restrictions, () => ticket === revision),
    ])
    if (ticket !== revision) return
    models.value = model ? choices.filter(m => m.name === model && (!protocol || m.protocols.includes(protocol)) &&
      (!restrictions.length || restrictions.includes(model))) : choices
    // Keep a previously chosen name even after revocation. Never substitute another publication.
    if (!selected.value) selected.value = model || compatible.value[0]?.name || ''
  } catch {
    if (ticket === revision) error.value = () => tr('暂时无法获取接入地址或授权模型，请重试。')
  } finally {
    if (ticket === revision) loading.value = false
  }
}

function refresh() {
  loading.value = true
  error.value = ''
  emit('refresh')
  return refreshModels(++revision, props.team, preferred.value, preferredProtocol.value, allowed.value)
}

function selection() {
  return { publicModel: selected.value, protocol: protocol.value, client: client.value }
}

function createForModel() {
  if (!current.value || config.value.message || pinnedId.value || props.keyLoading || props.keyError || teamExpired(props.team)) return
  const target = selection()
  if (!props.team.models?.includes(target.publicModel) || !current.value.protocols.includes(target.protocol)) return
  emit('create', target)
}

function choose(id) {
  if (client.value !== id && !preferred.value) preferredProtocol.value = ''
  client.value = id
  if (!current.value && !preferred.value) selected.value = compatible.value[0]?.name || ''
  if (!current.value) return
  if (preferred.value) preferredProtocol.value = protocol.value
  emit('choice', selection())
}

function chooseModel(name) {
  if (selected.value !== name && !preferred.value) preferredProtocol.value = ''
  selected.value = name
  if (current.value) emit('choice', selection())
}

function chooseProtocol(id) {
  if (!agyProtocols.value.includes(id)) return
  preferredProtocol.value = id
  emit('choice', selection())
}

async function copy(block) {
  const currentBlock = () => config.value.blocks.includes(block) || config.value.check === block
  if (!currentBlock()) return
  const ticket = revision
  copied.value = copyError.value = ''
  try {
    await navigator.clipboard.writeText(block.text)
    if (ticket === revision && currentBlock()) copied.value = block.label
  } catch {
    if (ticket === revision && currentBlock()) copyError.value = () => tr('无法写入剪贴板，请选中下方配置手动复制。')
  }
}

// Choices contain only published model IDs and protocol IDs, both language independent.
watch([client, selected, protocol, locale], () => { copied.value = copyError.value = '' })
watch([selected, protocol], () => { chosenId.value = '' })
watch(compatible, choices => {
  if (!preferred.value && !selected.value && choices.length) selected.value = choices[0].name
})
onBeforeUnmount(reset)
watch([() => props.team.models, () => props.team.allowProtocolConversion], refresh)
defineExpose({ open, focusCreate: () => (createButton.value?.ref || heading.value)?.focus({ preventScroll: true }) })
</script>

<template>
    <div class="modal-inner setup-panel step-reveal">
      <div class="modal-header">
        <h3 ref="heading" tabindex="-1"><Terminal :size="16" /> {{ tr('接入我的软件') }}</h3>
        <LanguageSwitch />
        <ElButton class="btn btn-ghost btn-icon btn-sm" :aria-label="tr('关闭')" @click="emit('close')"><X :size="16" /></ElButton>
      </div>
      <div class="modal-body">
        <div class="copy-bar">
          <p class="hint">{{ team.name }} · {{ allowed.length ? tr('已按此 Key 的模型白名单筛选') : tr('当前团队的对话模型') }}</p>
          <a v-if="clientGuide" class="btn btn-sm btn-ghost" :href="clientGuide" target="_blank" rel="noopener noreferrer">
            <BookOpen :size="15" aria-hidden="true" />{{ session.siteSettings.tenantGuideUrl ? tr('查看租户手册') : tr('查看手册') }}
            <ArrowUpRight :size="14" :aria-label="tr('新窗口')" />
          </a>
        </div>
        <p v-if="deadline && !teamUnavailable" class="hint">{{ deadline }}</p>
        <ElAlert :closable="false" show-icon type="warning" v-if="teamUnavailable" role="alert">{{ deadline }}</ElAlert>
        <p v-else-if="loading || keyLoading || session.modelBaseStatus === 'loading'" class="loading-note" role="status">{{ tr('正在读取模型与接入地址…') }}</p>
        <ElAlert :closable="false" show-icon type="error" v-else-if="error" role="alert">
          {{ error }} <ElButton class="btn btn-sm" @click="refresh">{{ tr('重试') }}</ElButton>
        </ElAlert>
        <ElAlert :closable="false" show-icon type="warning" v-else-if="pinnedProblem" role="alert">
          {{ pinnedProblem }} <ElButton class="btn btn-sm" @click="emit('refresh')">{{ tr('重试') }}</ElButton>
        </ElAlert>
        <ElAlert :closable="false" show-icon type="info" v-else-if="!models.length" role="status">
          {{ selected ? tr('无法核对所选模型和协议，请重试或重新选择。') : tr('暂无可接入的对话模型，请联系管理员核对团队授权、Key 白名单和已发布协议。') }}
          <ElButton class="btn btn-sm" @click="refresh">{{ tr('重试') }}</ElButton>
        </ElAlert>
        <template v-else>
          <ElAlert :closable="false" show-icon type="warning"
            v-if="selected && !models.some(model => model.name === selected)" role="status">
            {{ tr('无法核对所选模型和协议，请重试或重新选择。') }}
            <ElButton class="btn btn-sm" @click="refresh">{{ tr('重试') }}</ElButton>
          </ElAlert>
          <div class="clients" role="group" :aria-label="tr('选择软件')">
            <ElButton v-for="item in clientOptions" :key="item.id" class="btn btn-sm"
              :class="{ 'btn-primary': client === item.id }" :aria-pressed="client === item.id" @click="choose(item.id)">{{ item.name }}</ElButton>
          </div>
          <div v-if="compatible.length && (current || !preferred)" class="field">
            <label :for="modelId">{{ tr('授权模型') }} <ElTag size="small" type="info">{{ protocol }}</ElTag></label>
            <output v-if="preferred" :id="modelId" class="mono selected-model"><strong>{{ selected }}</strong></output>
            <PortalEntitySelect v-else :id="modelId" :model-value="selected" @update:model-value="chooseModel" class="mono"
              :items="options" :label="tr('选择授权模型')" :hint="tr('搜索公开模型名或渠道别名')" />
          </div>
          <ElAlert :closable="false" show-icon type="warning" v-else-if="models.some(m => protocolFor(client, m))">
            {{ team.allowProtocolConversion ? tr('此 Key 尚未开启协议转换。') : tr('团队尚未开启协议转换。') }}
            <ElButton v-if="!team.allowProtocolConversion && team.teamAdmin" class="btn btn-sm"
              @click="emit('navigate', 'settings')">
              {{ tr('管理团队协议') }}<ArrowUpRight :size="14" aria-hidden="true" />
            </ElButton>
            <span v-else-if="!team.allowProtocolConversion">{{ team.internalUse ? tr('请联系部门管理员。') : tr('请联系团队管理员。') }}</span>
          </ElAlert>
          <ElAlert :closable="false" show-icon type="info" v-else> {{ tr('当前授权模型没有提供 {0} 协议，请切换软件或联系管理员。', [clientOptions.find(c => c.id === client)?.protocols.join(tr(' 或 '))]) }} </ElAlert>
          <div v-if="agyProtocols.length > 1 || (agyProtocols.length && !current)" class="clients" role="group" :aria-label="tr('选择 agy 协议')">
            <ElButton v-for="id in agyProtocols" :key="id" class="btn btn-sm"
              :class="{ 'btn-primary': protocol === id }" :aria-pressed="protocol === id" @click="chooseProtocol(id)">{{ agyWires[id] === 'openai' ? 'OpenAI Chat' : 'Gemini Native' }}</ElButton>
          </div>
          <div v-if="current && !config.message" class="key-choice">
            <ElAlert :closable="false" show-icon type="warning" v-if="keyError" role="alert">
              {{ tr('无法核对模型或 Key，请刷新后重试。') }} <ElButton class="btn btn-sm" @click="emit('refresh')">{{ tr('重试') }}</ElButton>
            </ElAlert>
            <template v-else>
              <div class="copy-bar">
                <strong>{{ tr('个人 Key') }}</strong>
                <ElButton v-if="!pinnedId" ref="createButton" class="btn btn-sm btn-soft" @click="createForModel">
                  <KeyRound :size="13" />{{ tr('为此模型新建 Key') }}
                </ElButton>
              </div>
              <PortalEntitySelect v-if="!pinnedId && (matches.length > 1 || (matches.length && !selectedKey))"
                class="key-picker" :model-value="selectedKey?.id" :items="keyOptions"
                @update:model-value="chosenId = $event" :label="tr('选择 API Key')" :hint="tr('搜索名称、ID、标签或密钥前缀')" />
              <strong v-else-if="selectedKey">{{ keyOption(selectedKey).label }}</strong>
              <KeySummary v-if="selectedKey" :record="selectedKey" :internal-use="team.internalUse" :now="now" />
              <p v-else-if="!matches.length" class="hint" role="status">
                {{ problems }} {{ tr('此模型暂无可用的个人 Key。可先预览配置，接入软件前请创建 Key。') }}
              </p>
              <p v-if="needsConversion" class="hint">{{ tr('此协议需要团队和 Key 同时开启协议转换。') }}</p>
            </template>
          </div>
          <ElAlert :closable="false" show-icon type="error" v-if="config.message" role="alert">{{ config.message }}</ElAlert>
          <p v-if="config.blocks.length" class="hint">{{ tr('将') }} <code>{{ keyPlaceholder(client) }}</code> {{ tr('替换成你保存的完整 Key。复制配置不会调用模型。') }}</p>
          <p v-if="config.blocks.length && client === 'agy'" class="hint">{{ tr('这些变量仅在当前终端生效。请勿将真实 Key 写入命令历史。若配置未生效，请退出已有的 agy 会话后重试。') }}</p>
          <ElAlert :closable="false" show-icon type="warning" v-if="copyError" role="alert">{{ copyError }}</ElAlert>
          <div v-for="block in config.blocks" :key="block.label" class="config-snippet">
            <div class="copy-bar">
              <strong>{{ block.label }}</strong>
              <ElButton class="btn btn-sm" @click="copy(block)">
                <Check v-if="copied === block.label" :size="13" /><Copy v-else :size="13" />
                <span aria-live="polite">{{ copied === block.label ? tr('已复制') : tr('复制配置') }}</span>
              </ElButton>
            </div>
            <pre class="code-block" tabindex="0"><code>{{ block.text }}</code></pre>
          </div>
          <ElDisclosure v-if="config.blocks.length" class="access-check">
            <template #title>{{ config.check.label }}</template>
            <p class="hint">{{ tr('在终端运行并输入完整 Key。新 Key 若返回 401，请稍后重查。返回 200 且列表包含「{0}」表示有模型权限。余额和上游可用性仍需另行确认。', [selected]) }}</p>
            <pre class="code-block" tabindex="0"><code>{{ config.check.text }}</code></pre>
            <ElButton class="btn btn-sm" @click="copy(config.check)">
              <Copy :size="13" />{{ copied === config.check.label ? tr('已复制') : tr('复制检查命令') }}
            </ElButton>
          </ElDisclosure>
        </template>
      </div>
    </div>
</template>

<style scoped>
.setup-panel { min-height: min(420px, 65dvh); }
.setup-panel .modal-body { min-height: 0; overflow: auto; }
.setup-panel h3, .copy-bar, .clients { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; }
.copy-bar { justify-content: space-between; font-size: var(--font-size-13); margin-bottom: var(--space-3); }
.copy-bar strong, .selected-model { overflow-wrap: anywhere; }
.setup-panel p, .setup-panel pre { margin: 0; }
.setup-panel pre { white-space: pre-wrap; overflow-wrap: anywhere; font-size: var(--font-size-12); }
.setup-panel .field { min-width: 0; }
.setup-panel select { max-width: 100%; }
.setup-panel .modal-body { overflow-wrap: anywhere; }
.setup-panel .modal-body > * { flex-shrink: 0; }
.key-choice { padding: var(--space-4); background: var(--surface-subtle); border-radius: var(--radius-md); font-size: var(--font-size-13); }
.key-choice :deep(.key-summary), .key-choice .hint { margin-top: var(--space-3); }
.access-check { font-size: var(--font-size-13); }
.access-check > * + * { margin-top: var(--space-3); }
</style>
