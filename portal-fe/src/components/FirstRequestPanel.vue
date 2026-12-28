<script setup>
import { ElButton, ElDisclosure, ElInput, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowUpRight, BookOpen, Check, Copy, KeyRound, MessageSquare, Terminal } from 'lucide-vue-next'
import { portalApi, session } from '../api/client.js'
import { demoBuild } from '../api/http.js'
import { tr } from '../i18n/index.js'
import { authorizedModels, clientUrls, shellQuote } from '../utils/clientSetup.js'
import { deliveredReceipt, keyProblem, manualLink, reviewableReceipt, sameTarget, usableKeys } from '../utils/firstRequest.js'
import { keyOption, personalKey } from '../utils/modelKey.js'
import { knownRequestId } from '../utils/supportReport.js'
import { teamExpired, teamExpiryNotice, useKeyTime } from '../utils/keyExpiry.js'
import { emptyModelReason } from '../utils/format.js'
import ModelCost from './ModelCost.vue'
import ClientSetupDrawer from './ClientSetupDrawer.vue'
import PortalEntitySelect from './PortalEntitySelect.vue'

const props = defineProps({ team: { type: Object, required: true }, wallet: Object, guide: Object, continueSoftware: Object })
const emit = defineEmits(['navigate', 'open-playground', 'toast', 'key-count', 'recharge', 'handled'])
const demoEnabled = demoBuild === true
const clientSetup = ref(null)
const guiding = computed(() => props.guide && !props.guide.hidden)
const snippetModels = ref([])
const snippetOptions = computed(() => snippetModels.value.map(m => ({ id: m.name, detail: m.protocols.join(' · ') })))
const snippetTab = ref('curl')
const activeModel = ref('')
const snippetLoading = ref(true)
const snippetError = ref(false)
const keys = ref([])
const now = useKeyTime(keys, () => props.team)
const teamUnavailable = computed(() => teamExpired(props.team, now.value))
const deadline = computed(() => teamExpiryNotice(props.team, now.value, session.timeZone))
const keyLoading = ref(true)
const keyError = ref(false)
const receipts = ref({})
const lookupId = ref('')
const invalidLookup = computed(() => !!lookupId.value.trim() && !knownRequestId(lookupId.value.trim()))
const snippets = [
  { id: 'curl', label: 'Chat', protocol: 'openai-chat' },
  { id: 'responses', label: 'Responses', protocol: 'openai-responses' },
  { id: 'anthropic', label: 'Messages', protocol: 'anthropic-messages' },
  { id: 'gemini', label: 'Gemini', protocol: 'google-gemini' },
  { id: 'openai', label: 'OpenAI SDK', protocol: 'openai-chat' },
]
const currentModel = computed(() => snippetModels.value.find(m => m.name === activeModel.value))
const availableTabs = computed(() => snippets.filter(item => currentModel.value?.protocols.includes(item.protocol)))
const protocol = computed(() => availableTabs.value.find(item => item.id === snippetTab.value)?.protocol)
const needsConversion = computed(() => !!currentModel.value?.converted?.includes(protocol.value))
const target = computed(() => ({ publicModel: activeModel.value, protocol: protocol.value }))
function availableKeys(at) {
  return usableKeys(keys.value, session.user?.id, props.team, activeModel.value, {
    now: at, needsConversion: needsConversion.value,
  })
}
const matchingKeys = computed(() => availableKeys(now.value))
const selectedId = ref('')
const choiceUnavailable = ref(false)
const matchingOptions = computed(() => matchingKeys.value.map(keyOption))
watch([activeModel, protocol], () => {
  selectedId.value = ''
  choiceUnavailable.value = false
})
const keyProblems = computed(() => {
  if (matchingKeys.value.length) return ''
  const own = keys.value.filter(key => personalKey(key, session.user?.id, props.team.id))
  const issues = own.map(key => keyProblem(key, {
    team: props.team,
    model: activeModel.value, now: now.value, needsConversion: needsConversion.value,
  }))
  return [...new Set(issues.filter(Boolean))].join(' ')
})
const apiUrls = computed(() => {
  if (session.modelBaseStatus === 'loading' || session.modelBaseStatus === 'error') return null
  try { return clientUrls(session.modelApiBase) } catch { return null }
})
const exampleBase = computed(() => protocol.value === 'anthropic-messages' || protocol.value === 'google-gemini'
  ? apiUrls.value?.rootNoSlash : apiUrls.value?.v1)
const pathLinks = computed(() => {
  if (!guiding.value) return []
  const links = []
  for (const kind of ['playground', 'personal']) {
    const path = props.guide[kind]
    if (!path?.requestId) continue
    const receipt = receipts.value[kind]
    const delivered = !snippetLoading.value && !snippetError.value &&
      deliveredReceipt(receipt, props.team.id, path.requestId) && receipt.credentialKind === kind &&
      sameTarget(receipt, path) && sameTarget(receipt, target.value)
    const checked = delivered && path.checkedId === path.requestId &&
      reviewableReceipt(receipt, props.team.id, path.requestId, props.team.internalUse)
    links.push({
      kind, requestId: path.requestId, delivered, checked, publicModel: path.publicModel, protocol: path.protocol,
      collapsed: checked && props.guide.collapsed?.(kind, target.value),
      label: kind === 'playground' ? tr('在线体验') : tr('个人 Key'),
    })
  }
  return links
})
const onlineGuide = computed(() => guiding.value && !pathLinks.value.some(link => link.kind === 'playground' && link.collapsed))
const personalGuide = computed(() => guiding.value && !pathLinks.value.some(link => link.kind === 'personal' && link.collapsed))

function lookupBill() {
  const requestId = lookupId.value.trim()
  if (!knownRequestId(requestId)) return
  if (protocol.value && !sameTarget(props.guide?.selection, target.value)) props.guide?.select(target.value)
  props.guide?.remember(requestId)
  emit('navigate', 'billing', { requestId })
}

const copied = ref(false)
const snippetText = computed(() => {
  if (!protocol.value || !apiUrls.value) return ''
  const urls = apiUrls.value
  const model = JSON.stringify(activeModel.value)
  const shellModel = model.replaceAll("'", "'\\''")
  if (snippetTab.value === 'curl') {
    return `curl ${shellQuote(urls.chatCompletions)} \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": ${shellModel},
    "stream": true,
    "stream_options": { "include_usage": true },
    "messages": [{ "role": "user", "content": "Hello!" }]
  }'`
  }
  if (snippetTab.value === 'responses') {
    return `curl ${shellQuote(urls.responses)} \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": ${shellModel},
    "input": "Hello!",
    "stream": true
  }'`
  }
  if (snippetTab.value === 'openai') {
    return `import OpenAI from 'openai'

const client = new OpenAI({
  baseURL: ${JSON.stringify(urls.v1)},
  apiKey: process.env.ZOOWAY_API_KEY,
})

const res = await client.chat.completions.create({
  model: ${model},
  messages: [{ role: 'user', content: 'Hello!' }],
})`
  }
  if (snippetTab.value === 'gemini') {
    return `curl ${shellQuote(urls.geminiModels + '/' + encodeURIComponent(activeModel.value) + ':streamGenerateContent?alt=sse')} \\
  -H "x-goog-api-key: $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "contents": [{ "role": "user", "parts": [{ "text": "Hello!" }] }]
  }'`
  }
  return `curl ${shellQuote(urls.messages)} \\
  -H "x-api-key: $ZOOWAY_API_KEY" \\
  -H "anthropic-version: 2023-06-01" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": ${shellModel},
    "max_tokens": 1024,
    "messages": [{ "role": "user", "content": "Hello!" }]
  }'`
})

function selectExample(name, preferredProtocol = '', example = '') {
  activeModel.value = name
  const tabs = availableTabs.value
  const preferred = tabs.find(item => item.id === example && item.protocol === preferredProtocol) ||
    tabs.find(item => item.protocol === preferredProtocol)
  snippetTab.value = preferred?.id || tabs.find(item => item.id === snippetTab.value)?.id || tabs[0]?.id || ''
}

function chooseModel(name) {
  selectExample(name)
  props.guide?.select({ ...target.value, example: snippetTab.value })
}

function chooseTab(id) {
  snippetTab.value = id
  props.guide?.select({ ...target.value, example: id })
}

function openOnline() {
  if (!protocol.value || needsConversion.value || snippetLoading.value || snippetError.value || teamExpired(props.team)) return
  props.guide?.choose('playground', target.value)
  emit('open-playground', target.value)
}

function useModel() {
  if (!protocol.value || keyLoading.value || snippetLoading.value || snippetError.value || keyError.value || teamExpired(props.team)) return
  if (needsConversion.value && !props.team.allowProtocolConversion) return
  const selected = selectedId.value || (matchingKeys.value.length === 1 ? matchingKeys.value[0].id : '')
  const available = availableKeys(Date.now())
  if (selected && !available.some(key => key.id === selected)) {
    now.value = Date.now()
    choiceUnavailable.value = true
    return
  }
  if (!selected && available.length) return
  props.guide?.choose('personal', target.value)
  if (selected) emit('open-playground', { ...target.value, keyId: selected })
  else clientSetup.value?.openCreate({ ...target.value, client: snippetTab.value === 'openai' ? 'openai' : props.guide?.personal?.client })
}

function openSoftware() {
  if (!protocol.value || snippetLoading.value || snippetError.value) return
  const sdk = snippetTab.value === 'openai'
  props.guide?.choose('personal', sdk ? { ...target.value, client: 'openai', example: 'openai' } : target.value)
  clientSetup.value?.open([], activeModel.value, protocol.value, sdk ? 'openai' : props.guide?.personal?.client)
}

function chooseClient(selection) {
  if (selection.publicModel !== activeModel.value) return
  selectExample(selection.publicModel, selection.protocol, selection.client === 'openai' ? 'openai' : '')
  props.guide?.choose('personal', { ...selection, example: snippetTab.value })
}

function dismiss() {
  props.guide.skip()
  document.getElementById('portal-help')?.focus({ preventScroll: true })
}

let revision = 0
async function loadModels(ticket) {
  snippetLoading.value = true
  snippetError.value = false
  try {
    const choices = await authorizedModels(portalApi, props.team, [], () => ticket === revision)
    if (ticket !== revision) return
    const preferred = activeModel.value ? { ...target.value, example: snippetTab.value } : props.guide?.selection
    snippetModels.value = choices
    const model = choices.find(item => item.name === preferred?.publicModel)
    // A removed or no longer permitted model requires a fresh choice.
    const valid = model?.protocols.includes(preferred?.protocol)
    selectExample(preferred?.publicModel ? (valid ? model.name : '') : choices[0]?.name || '', preferred?.protocol, preferred?.example)
  } catch {
    if (ticket === revision) snippetError.value = true
  } finally {
    if (ticket === revision) snippetLoading.value = false
  }
}

let keyRevision = 0
async function loadKeys() {
  const ticket = ++keyRevision
  keyLoading.value = true
  keyError.value = false
  const teamId = props.team.id
  const result = await portalApi.listKeys({ teamId }).catch(() => null)
  if (ticket !== keyRevision) return
  keyError.value = !Array.isArray(result)
  keys.value = keyError.value ? [] : result.filter(key => key.teamId === teamId)
  keyLoading.value = false
  emit('key-count', keyError.value ? null : keys.value.length)
}

async function readReceipt(kind, ticket) {
  const id = props.guide?.[kind]?.requestId
  if (!id) return
  const receipt = await portalApi.getRequestBilling(props.team.id, id).catch(() => null)
  if (ticket === revision && id === props.guide?.[kind]?.requestId) receipts.value[kind] = receipt
}

function load() {
  const ticket = ++revision
  receipts.value = {}
  return Promise.all([loadModels(ticket), loadKeys(), readReceipt('playground', ticket), readReceipt('personal', ticket)])
}

let copyTimer
let copyRevision = 0
function clearCopy() {
  ++copyRevision
  clearTimeout(copyTimer)
  copied.value = false
}

async function copySnippet() {
  if (!snippetText.value || snippetError.value || snippetLoading.value) return
  clearCopy()
  const ticket = copyRevision
  try {
    await navigator.clipboard.writeText(snippetText.value)
    if (ticket !== copyRevision) return
    copied.value = true
    emit('toast', tr('调用代码已复制'))
    copyTimer = setTimeout(clearCopy, 1600)
  } catch {
    if (ticket === copyRevision) emit('toast', tr('复制失败，请手动选中复制'), 'warn')
  }
}

onMounted(load)
onBeforeUnmount(() => {
  revision++
  keyRevision++
  clearCopy()
})
watch(snippetText, clearCopy)
watch([() => props.continueSoftware, snippetLoading], ([next, loading]) => {
  if (!next || loading) return
  emit('handled')
  const item = snippetModels.value.find(row => row.name === next.publicModel)
  if (snippetError.value || !item?.protocols.includes(next.protocol) || teamExpired(props.team)) {
    emit('toast', tr('所选模型或协议已不可用，请重新选择。'), 'warn')
    return
  }
  selectExample(next.publicModel, next.protocol)
  openSoftware()
}, { flush: 'post' })
watch(() => props.guide?.selection?.publicModel, (next, previous) => {
  // Restarting on the overview keeps this component mounted.
  if (next || !previous) return
  snippetTab.value = 'curl'
  selectExample(snippetModels.value[0]?.name || '')
})
watch([() => props.team.models, () => props.team.allowProtocolConversion], load)
watch([() => props.team.id, () => session.mode, () => session.user?.id, () => session.authRevision], () => {
  selectedId.value = ''
  choiceUnavailable.value = false
  keys.value = []
  lookupId.value = ''
  snippetModels.value = []
  activeModel.value = ''
  snippetTab.value = 'curl'
  load()
})
defineExpose({ load })
</script>

<template>
  <ClientSetupDrawer ref="clientSetup" :team="team" @choice="chooseClient" @refresh="loadKeys"
    @navigate="emit('navigate', $event)" @toast="(...args) => emit('toast', ...args)" @open-playground="emit('open-playground', $event)" />
  <ElDisclosure open class="card first-request-panel" :class="{ 'first-request-tip': guiding }">
    <template #title>
      <span class="panel-title" role="heading" aria-level="2"><Terminal :size="16" aria-hidden="true" />{{ tr('快速接入') }}</span>
    </template>
      <div v-if="guiding" class="filter-bar panel-head">
        <a v-if="!session.siteSettings.hideTenantGuide" class="btn btn-ghost btn-sm"
           :href="manualLink('first-request', session.siteSettings)" target="_blank" rel="noopener noreferrer">
          <BookOpen :size="14" aria-hidden="true" />{{ tr('查看手册') }} <ArrowUpRight :size="14" :aria-label="tr('新窗口')" />
        </a>
        <ElButton class="btn btn-ghost btn-sm guide-skip" @click="dismiss">{{ tr('跳过引导') }}</ElButton>
      </div>
    <p v-if="!team.models?.length" role="status">{{ emptyModelReason(team) }}</p>
    <p v-else-if="snippetLoading" role="status">{{ tr('正在读取对话模型…') }}</p>
    <div v-else-if="snippetError" class="notice" role="alert">
      {{ tr('暂时无法加载对话模型，请重试。') }}
      <ElButton class="btn btn-sm" @click="load">{{ tr('重试') }}</ElButton>
    </div>
    <p v-else-if="!snippetModels.length" role="status">{{ tr('当前团队暂无已上架的对话模型，请联系管理员确认模型与协议授权。') }}</p>
    <template v-else>
      <div class="example-tools">
        <PortalEntitySelect id="guide-model" class="example-model mono" :model-value="activeModel"
          :items="snippetOptions" :label="tr('选择已授权的对话模型')" :hint="tr('搜索公开模型名或渠道别名')" :placeholder="tr('原模型不可用，请重新选择')"
          @update:model-value="chooseModel" />
        <div v-if="activeModel" class="tabs" role="group" :aria-label="tr('示例与协议')">
          <ElButton link v-for="item in availableTabs" :key="item.id" class="tab-btn"
            :class="{ active: snippetTab === item.id }" :aria-pressed="snippetTab === item.id"
            @click="chooseTab(item.id)">{{ item.label }}</ElButton>
        </div>
        <div class="example-actions">
          <ElButton class="btn btn-primary" :disabled="!protocol || teamUnavailable || needsConversion"
            @click="openOnline">
            <MessageSquare :size="15" aria-hidden="true" />{{ onlineGuide ? tr('先在线体验') : tr('在线体验') }}<ArrowUpRight :size="14" aria-hidden="true" />
          </ElButton>
          <ElButton class="btn" :disabled="!protocol" @click="openSoftware">
            <Terminal :size="15" aria-hidden="true" />{{ tr('接入我的软件') }}
          </ElButton>
        </div>
      </div>
      <ModelCost :team="team" :wallet="wallet" :model="currentModel" :intent="{ ...target, action: 'personal' }"
        :disabled="teamUnavailable" @recharge="emit('recharge', $event)" />
      <div v-if="activeModel" class="quickstart-split">
        <div class="quickstart-guide">
          <div v-if="apiUrls" class="guide-item">
            <div class="guide-label">{{ tr('统一网关 Base URL') }}</div>
            <div class="guide-value mono">{{ exampleBase }}</div>
          </div>
          <p v-if="deadline" :class="teamUnavailable ? 'notice' : 'sub'" role="status">{{ deadline }}</p>
          <p v-if="!teamUnavailable && needsConversion" class="sub" role="status">
            {{ team.allowProtocolConversion ? tr('此协议仅支持转换。请用已开启协议转换的个人 Key 试调，或切换到原生协议在线体验。') : tr('此协议需要团队和 Key 同时开启协议转换。') }}
          </p>
          <p v-else-if="onlineGuide && !teamUnavailable" class="sub">
            {{ tr('在线体验无需个人 Key。查看授权和复制配置免费。') }}
            <template v-if="demoEnabled && session.mode === 'demo'">{{ tr('演示数据，不实际扣费') }}</template>
            <template v-else-if="team.internalUse">{{ tr('用量计入部门，不向成员收费。') }}</template>
            <template v-else>{{ tr('发送前请确认费用由「{0}」承担。', [team.name]) }}</template>
          </p>
          <span v-if="keyLoading" class="sub" role="status">{{ tr('正在核对团队授权与个人 Key…') }}</span>
          <div v-else-if="keyError" class="notice" role="alert">
            {{ tr('个人 Key 暂时无法读取，仍可在线体验。') }}
            <ElButton class="btn btn-sm" @click="load">{{ tr('重试') }}</ElButton>
          </div>
          <div v-else-if="!teamUnavailable && (!needsConversion || team.allowProtocolConversion)" class="key-action">
            <span v-if="keyProblems" role="status" class="sub">{{ keyProblems }}</span>
            <span v-else-if="team.internalUse && personalGuide && matchingKeys.length" class="sub">{{ tr('有 {0} 把个人 Key 匹配此模型。请核对限速和 IP 限制。', [matchingKeys.length]) }}</span>
            <span v-else-if="personalGuide || !matchingKeys.length" class="sub">{{ matchingKeys.length
              ? tr('有 {0} 把个人 Key 匹配此模型。请核对预算和 IP 限制。', [matchingKeys.length])
              : tr('此模型暂无可用的个人 Key。可先预览配置，接入软件前请创建 Key。') }}</span>
            <PortalEntitySelect v-if="matchingKeys.length > 1 || selectedId" class="key-picker" :items="matchingOptions"
              :model-value="selectedId" :label="tr('选择 API Key')" :placeholder="tr('选择 API Key')"
              :hint="tr('搜索名称、ID、标签或密钥前缀')" @update:model-value="selectedId = $event; choiceUnavailable = false" />
            <span v-if="choiceUnavailable || (selectedId && !matchingKeys.some(key => key.id === selectedId))" class="sub" role="alert">
              {{ tr('所选 Key 已不可用，请重新选择。') }}
              <ElButton class="btn btn-sm" @click="selectedId = ''; choiceUnavailable = false; loadKeys()">{{ tr('刷新') }}</ElButton>
            </span>
            <ElButton v-else-if="matchingKeys.length" class="btn btn-soft guide-next"
              :disabled="matchingKeys.length > 1 && !selectedId" @click="useModel">
              {{ tr('用我的 Key 试调') }}<ArrowUpRight :size="14" aria-hidden="true" />
            </ElButton>
            <ElButton v-else class="btn btn-soft guide-next" @click="useModel">
              <KeyRound :size="14" aria-hidden="true" />{{ tr('前往创建 API Key') }}
            </ElButton>
            <ElButton v-if="keyProblems" class="btn btn-sm" @click="emit('navigate', 'keys', { model: activeModel })">
              {{ tr('管理 API Keys') }}<ArrowUpRight :size="14" aria-hidden="true" />
            </ElButton>
          </div>
        </div>
        <div class="quickstart-guide">
            <div v-if="snippetText" class="sample example-instructions">
              <div class="sample-head">
                <span>{{ tr('调用示例') }} · <span class="mono">{{ protocol }}</span></span>
                <ElButton class="btn btn-sm" @click="copySnippet">
                  <Check v-if="copied" :size="14" aria-hidden="true" />
                  <Copy v-else :size="14" aria-hidden="true" />
                  <span aria-live="polite">{{ copied ? tr('已复制') : tr('复制代码') }}</span>
                </ElButton>
              </div>
              <pre class="code-block" tabindex="0"><code>{{ snippetText }}</code></pre>
            </div>
          <p v-else-if="session.modelBaseStatus === 'loading'" role="status">{{ tr('正在读取模型与接入地址…') }}</p>
          <p v-else class="notice" role="alert">{{ tr('模型 API 地址无效，请联系管理员核对。') }}</p>
          <ElDisclosure>
            <template #title>{{ tr('业务选路与请求追踪') }}</template>
            <div class="guide-item">
              <div class="guide-label">{{ tr('业务选路头（可选）') }}</div>
              <div class="guide-desc">{{ tr('携带') }} <code class="mono">X-Business-Id</code> {{ tr('可命中团队专属业务候选池（可在「个人与团队设置」查看业务池权重）。') }}</div>
            </div>
            <div class="guide-item">
              <div class="guide-label">{{ tr('全链路排查凭证') }}</div>
              <div class="guide-desc">
                {{ tr('每次响应均返回') }} <code class="mono">X-Request-Id</code>{{ tr('，可直接在') }}
                <template v-if="session.user?.showInferenceLogs">
                  <ElButton link class="link-btn" @click="emit('navigate', 'inference')">{{ tr('推理与归档') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton> {{ tr('或') }}
                </template>
                <ElButton link class="link-btn" @click="emit('navigate', 'billing')">{{ team.internalUse ? tr('用量明细') : tr('钱包与账单') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                {{ tr('中一键定位详情。') }}
              </div>
            </div>
          </ElDisclosure>
        </div>
      </div>
    </template>
    <div class="receipts">
      <form class="filter-bar quick-lookup" @submit.prevent="lookupBill">
        <label for="guide-request-id">{{ tr('本人请求号') }}</label>
        <ElInput id="guide-request-id" v-model="lookupId" class="mono" placeholder="X-Request-Id" autocomplete="off"
          spellcheck="false" :aria-invalid="invalidLookup"
          :aria-describedby="invalidLookup ? 'guide-lookup-hint' : undefined" />
        <ElButton native-type="submit" class="btn btn-sm" :disabled="!lookupId.trim() || invalidLookup">{{ team.internalUse ? tr('核对用量') : tr('查询本次费用') }}</ElButton>
        <span v-if="invalidLookup" id="guide-lookup-hint" class="notice" role="status">{{ tr('请填写完整的请求号，勿粘贴密钥或请求正文。') }}</span>
      </form>
      <div v-for="link in pathLinks" :key="link.kind" class="filter-bar">
        <strong>{{ link.label }}</strong>
        <span v-if="!link.collapsed" class="mono">{{ link.publicModel }} · {{ link.protocol }}</span>
        <ElTag size="small" type="success" v-if="link.checked">{{ team.internalUse ? tr('已核对用量') : tr('已核对账单') }}</ElTag>
        <ElTag size="small" type="success" v-else-if="link.delivered">{{ tr('已交付') }}</ElTag>
        <ElTooltip :content="link.requestId">
          <ElButton class="btn btn-sm"
          @click="emit('navigate', 'billing', { requestId: link.requestId })">
            {{ team.internalUse ? tr('用量明细') : link.checked ? tr('查看账单') : tr('核对上次账单') }}<ArrowUpRight :size="14" aria-hidden="true" />
          </ElButton>
        </ElTooltip>
      </div>
      <ElButton v-if="guide?.previous" class="btn btn-sm"
        @click="emit('navigate', 'billing', { requestId: guide.previous })">
        {{ team.internalUse ? tr('查原请求用量 {0}', [guide.previous]) : tr('查原请求账单 {0}', [guide.previous]) }}<ArrowUpRight :size="14" aria-hidden="true" />
      </ElButton>
    </div>
  </ElDisclosure>
</template>

<style scoped>
.first-request-panel {
  container-type: inline-size;
  margin-bottom: var(--space-5);
  overflow-wrap: anywhere;
}
.first-request-panel :deep(> .el-collapse-item > .el-collapse-item__wrap > .el-collapse-item__content) {
  display: grid;
  grid-template-columns: minmax(0, 1fr);
  gap: var(--space-5);
}
.first-request-panel p { margin: 0; }
.panel-head, .sample-head, .example-tools, .example-actions, .key-action, .receipts {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-3);
}
.sample-head { justify-content: space-between; }
.panel-title { display: flex; gap: var(--space-3); align-items: center; font-size: var(--font-size-16); }
.panel-title svg { color: var(--accent-soft-text); }
.panel-head { gap: var(--space-2); justify-content: flex-end; }
.panel-head .btn { padding-inline: var(--space-2); }
.panel-head a { color: var(--accent-soft-text); }
.example-tools :deep(.example-model) { flex: 1 1 200px; min-width: 0; }
@container (min-width: 840px) {
  .example-tools :deep(.example-model) { max-width: 280px; }
}
.example-tools .tabs { flex-wrap: wrap; }
.example-tools .tab-btn { padding-inline: var(--space-3); }
.example-actions { margin-left: auto; }
.quickstart-split {
  display: grid;
  grid-template-columns: minmax(0, 3fr) minmax(0, 5fr);
  gap: var(--space-6);
  border-top: 1px solid var(--border);
  padding-top: var(--space-5);
}
.quickstart-guide { min-width: 0; display: flex; flex-direction: column; gap: var(--space-5); }
.quickstart-guide .sub { font-size: var(--font-size-13); line-height: 1.6; color: var(--text-secondary); }
.key-action { align-items: flex-start; flex-direction: column; }
.guide-label { font-size: var(--font-size-12); font-weight: var(--weight-semibold); color: var(--text-muted); }
.guide-value { overflow-wrap: anywhere; color: var(--accent-soft-text); margin-top: var(--space-1); }
.guide-item + .guide-item { margin-top: var(--space-3); }
.sample { min-width: 0; background: var(--surface-subtle); border: 1px solid var(--border); border-radius: var(--radius-md); }
.sample-head { padding: var(--space-2) var(--space-4); border-bottom: 1px solid var(--border); }
.sample-head .mono { font-weight: var(--weight-semibold); }
.sample pre { border: 0; background: transparent; padding: var(--space-3) var(--space-5); white-space: pre-wrap; overflow-wrap: anywhere; }
.notice { color: var(--danger); }
.receipts { border-top: 1px solid var(--border); padding-top: var(--space-4); gap: var(--space-4) var(--space-6); font-size: var(--font-size-13); }
.receipts .filter-bar { max-width: 100%; min-width: 0; }
.receipts > .btn { max-width: 100%; height: auto; white-space: normal; overflow-wrap: anywhere; }
.quick-lookup { flex: 1 1 500px; }
.quick-lookup .el-input { flex: 1 1 240px; min-width: 0; max-width: 390px; }
.quick-lookup .notice { flex-basis: 100%; }
@container (width < 840px) {
  .example-actions { margin-left: 0; }
  .example-tools :deep(.example-model) { flex-basis: 100%; }
  .quickstart-split { grid-template-columns: minmax(0, 1fr); gap: var(--space-5); }
}
@container (width < 600px) {
  .example-actions { width: 100%; display: grid; grid-template-columns: 1fr 1fr; }
  .btn { height: auto; min-height: var(--touch-control-height); padding-inline: var(--space-3); white-space: normal; }
  .example-tools .tab-btn { height: 38px; padding-inline: var(--space-3); }
  .example-tools :deep(.example-model) { min-height: var(--touch-control-height); }
  .quick-lookup { --form-control-height: var(--touch-control-height); }
  .quick-lookup label { flex-basis: 100%; }
  .quick-lookup .el-input { flex-basis: 120px; }
  .receipts .btn { max-width: 100%; }
}
</style>
