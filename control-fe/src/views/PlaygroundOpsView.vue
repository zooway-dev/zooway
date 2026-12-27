<script setup>
import { editableDefault, locale, tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import {
  Activity,
  AlertTriangle,
  ArrowLeft,
  CheckCircle2,
  Copy,
  MessageSquare,
  Send,
  ShieldCheck,
  SlidersHorizontal,
  Wrench,
  X,
} from 'lucide-vue-next'
import { adminSession, controlApi, DEMO_MODE_ENABLED, hasPerm, uuid } from '../api/client.js'
import { demoBuild } from '../api/http.js'
import { guideProtocols } from '../utils/firstSteps.js'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import { endpointChoice, endpointPage, publicationPage } from '../components/catalog/routingChoices.js'
import TokenLimitInput from '../../../common-fe/src/components/TokenLimitInput.vue'
import { formatChargeMoney, parseOptionalPositiveInt } from '../utils/format.js'
import { ElButton, ElAlert, ElCheckbox, ElInput, ElOption, ElSegmented, ElSelect, ElSwitch, ElTag } from '../utils/ui.js'

const props = defineProps({
  initialFilter: { type: Object, default: () => ({}) },
  fromSetup: Boolean,
})
const emit = defineEmits(['toast', 'inspect-trace', 'navigate', 'returnToSetup'])

const PROTOCOL_OPTIONS = [
  { value: 'openai-chat', label: 'OpenAI Chat' },
  { value: 'openai-responses', label: 'Responses' },
  { value: 'anthropic-messages', label: 'Messages' },
  { value: 'google-gemini', label: 'Gemini Native' },
]
const protocolLabels = Object.fromEntries(PROTOCOL_OPTIONS.map(o => [o.value, o.label]))

const selectedEndpoint = shallowRef(null)
const loadingCatalog = ref(false)
const probeReport = ref(null)
const loadingProbe = ref(false)
const running = ref(false)
const advancedOpen = ref(!props.fromSetup && !props.initialFilter?.endpointId && !props.initialFilter?.model)
const inspectorTab = ref('params')
const resultTab = ref('payload')
const result = ref(null)
const resultModel = ref('')
const lastSentPrompt = ref('')
const retryRequest = shallowRef(null)

const form = reactive({
  targetMode: props.initialFilter.model && !props.initialFilter.endpointId ? 'publication' : 'endpoint',
  endpointId: '',
  publicModel: '',
  endpointPublicModel: '',
  protocol: 'openai-chat',
  stream: true,
  maxTokens: '',
  applyCompatTransform: false,
  prompt: editableDefault(() => tr('你好，请用一句话介绍一下你自己。')),
  quirkyFields: {
    stream_options: true,
    tools: false,
    json_schema: false,
    max_completion_tokens: false,
    role_developer: false,
    reasoning_effort: false,
  },
})

const fieldDefs = [
  { key: 'stream_options', probeField: 'stream_options.include_usage', label: 'stream_options.include_usage', get desc() { return tr('流式末帧回传 usage（老中转常报 400）') } },
  { key: 'tools', probeField: 'tools / tool_choice', label: 'tools / tool_choice', get desc() { return tr('函数调用工具定义与自动触发') } },
  { key: 'json_schema', probeField: 'response_format.json_schema', label: 'response_format (json_schema)', get desc() { return tr('严格 JSON Schema 结构化输出') } },
  { key: 'max_completion_tokens', probeField: 'max_completion_tokens', label: 'max_completion_tokens', get desc() { return tr('OpenAI 新版上限字段（老接口仅认 max_tokens）') } },
  { key: 'role_developer', probeField: 'role: developer', label: 'role: developer', get desc() { return tr('OpenAI 新版系统角色（部分上游仅认 system）') } },
  { key: 'reasoning_effort', probeField: 'reasoning_effort', label: 'reasoning_effort', get desc() { return tr('推理深度参数（可能报 400 或被静默忽略）') } },
]

const targetModeOptions = computed(() => [
  { value: 'endpoint', label: tr('指定接入点') },
  { value: 'publication', label: tr('公开模型选路') },
])
const inspectorTabOptions = computed(() => [
  { value: 'params', label: tr('调试参数') },
  { value: 'outbound', label: tr('出站报文') },
])
const outboundViewOptions = computed(() => [
  { value: 'payload', label: tr('出站请求体') },
  { value: 'headers', label: tr('出站请求头') },
])

const isDemo = computed(() => demoBuild && adminSession.mode === 'demo')
const activeEndpoint = computed(() => form.targetMode === 'endpoint' && selectedEndpoint.value?.id === form.endpointId
  ? selectedEndpoint.value : null)
const target = computed(() => form.targetMode === 'endpoint' ? form.endpointId : form.publicModel)
const displayModelName = computed(() =>
  form.targetMode === 'endpoint'
    ? (form.endpointPublicModel || activeEndpoint.value?.modelId || form.endpointId || '—')
    : (form.publicModel || '—'))
const displayProviderName = computed(() => {
  const pid = activeEndpoint.value?.providerId
  if (!pid) return ''
  if (demoBuild && adminSession.mode === 'demo') {
    const prov = adminSession.demo?.providers?.find(p => p.id === pid)
    if (prov) return (locale.value === 'en' && prov.localized?.name) || prov.name || pid
  }
  return pid
})
const displayProtocol = computed(() => protocolLabels[form.protocol] || form.protocol)
const appliedCompat = computed(() => probeReport.value?.appliedCompat || { stripFields: [], rewriteRules: [] })

function requestBody(limit) {
  const modelName = form.targetMode === 'endpoint' ? form.endpointPublicModel.trim() || undefined : form.publicModel
  const promptText = form.prompt.trim() || 'ping'
  if (form.protocol === 'google-gemini') {
    return { contents: [{ role: 'user', parts: [{ text: promptText }] }], generationConfig: { maxOutputTokens: limit } }
  }
  if (form.protocol === 'openai-responses') {
    return { model: modelName, stream: form.stream, input: promptText, max_output_tokens: limit }
  }
  if (form.protocol === 'anthropic-messages') {
    return { model: modelName, stream: form.stream, messages: [{ role: 'user', content: promptText }], max_tokens: limit }
  }
  const messages = []
  if (form.quirkyFields.role_developer) {
    messages.push({ role: 'developer', content: tr('你是严谨的网关架构师。') })
  }
  messages.push({ role: 'user', content: promptText })
  const body = { model: modelName, stream: form.stream, messages }
  if (form.quirkyFields.stream_options && form.stream) body.stream_options = { include_usage: true }
  body[form.quirkyFields.max_completion_tokens ? 'max_completion_tokens' : 'max_tokens'] = limit
  if (form.quirkyFields.json_schema) {
    body.response_format = {
      type: 'json_schema',
      json_schema: { name: 'smoke_check', schema: { type: 'object', properties: { ok: { type: 'boolean' } }, required: ['ok'] } },
    }
  }
  if (form.quirkyFields.tools) {
    body.tools = [{ type: 'function', function: { name: 'get_gateway_health', parameters: { type: 'object', properties: {} } } }]
    body.tool_choice = 'auto'
  }
  if (form.quirkyFields.reasoning_effort) body.reasoning_effort = 'medium'
  return body
}

const diagnosticRequest = computed(() => {
  const targetObj = form.targetMode === 'endpoint'
    ? { endpointId: form.endpointId, ...(form.endpointPublicModel.trim() ? { publicModel: form.endpointPublicModel.trim() } : {}) }
    : { publicModel: form.publicModel }
  const features = fieldDefs
    .filter(f => form.quirkyFields[f.key] && (f.key !== 'stream_options' || form.stream))
    .map(f => f.probeField)
  const request = {
    ...targetObj,
    protocol: form.protocol,
    prompt: form.prompt,
    stream: form.stream,
    applyCompatTransform: form.applyCompatTransform,
    features,
  }
  const limit = parseOptionalPositiveInt(form.maxTokens)
  if (limit != null) request.body = requestBody(limit)
  return request
})

const outboundHeadersPreview = computed(() => {
  const ep = activeEndpoint.value
  return {
    Authorization: tr('Bearer ${{0}} (由 Protocol 注入)', ep?.apiKeyEnv || 'UPSTREAM_API_KEY'),
    'Content-Type': 'application/json',
    'User-Agent': 'Zooway/1.0',
    'X-Gateway-Endpoint-Id': form.targetMode === 'endpoint' ? tr('{0} (仅私网委派，发往上游前已剥离)', form.endpointId) : tr('自动路由选站 (发往上游前已剥离)'),
    'X-Request-Id': result.value?.requestId || 'req_smoke_preview',
  }
})

let catalogRevision = 0
let probeRevision = 0
let targetRevision = 0
const overrides = new Map()

function chooseEndpoint(item) {
  if (item.id !== form.endpointId) {
    if (form.endpointId) overrides.set(form.endpointId, form.endpointPublicModel)
    form.endpointPublicModel = overrides.get(item.id) || ''
  }
  selectedEndpoint.value = endpointChoice(item)
  form.endpointId = item.id
}

async function initialItem(kind, id) {
  const res = await controlApi.listCatalog(kind, { page: 1, size: 1, q: id || '' })
  const rows = Array.isArray(res) ? res : res.items
  if (!id) return rows[0]
  const key = kind === 'publications' ? 'publicModel' : 'id'
  const exact = rows.find(row => row[key] === id)
  if (!exact && res.total > rows.length) return controlApi.catalogChoice(kind, id)
  return exact
}

async function loadCatalog() {
  const revision = ++catalogRevision
  loadingCatalog.value = true
  const { model, endpointId, protocol } = props.initialFilter || {}
  advancedOpen.value = !props.fromSetup && !endpointId && !model
  if (guideProtocols.includes(protocol)) form.protocol = protocol
  const defaults = DEMO_MODE_ENABLED && adminSession.mode === 'demo' ? adminSession.demo.playgroundDefaults : null
  overrides.clear()
  form.targetMode = model && !endpointId ? 'publication' : 'endpoint'
  form.publicModel = ''
  form.endpointId = ''
  form.endpointPublicModel = ''
  selectedEndpoint.value = null
  try {
    if (!hasPerm('catalog')) return
    const [ep, pub] = await Promise.all([
      initialItem('endpoints', endpointId || defaults?.endpointId),
      initialItem('publications', model || defaults?.publicModel),
    ])
    if (revision !== catalogRevision) return
    if (model && (!pub || pub.active === false)) {
      emit('toast', tr('原模型已不可用，请重新选择后再发起检测'), 'warn')
      if (!endpointId) return
    } else {
      form.publicModel = pub?.publicModel || ''
    }
    if (endpointId && (!ep || ep.enabled === false)) {
      emit('toast', tr('原接入点已不可用，请重新选择后再发起检测'), 'warn')
      return
    }
    if (ep) chooseEndpoint(ep)
    if (endpointId && model) form.endpointPublicModel = form.publicModel
  } catch (e) {
    if (revision !== catalogRevision) return
    emit('toast', tr('加载模型和接入点失败：{0}', e.message), 'danger')
  } finally {
    if (revision === catalogRevision) loadingCatalog.value = false
  }
}

async function loadProbe() {
  if (!activeEndpoint.value) return
  const revision = ++probeRevision
  loadingProbe.value = true
  try {
    const res = await controlApi.getEndpointProbe(form.endpointId)
    if (revision !== probeRevision) return
    probeReport.value = res.data
    if (!res.data?.appliedCompat && adminSession.mode !== 'demo') emit('toast', tr('未读取到兼容配置。请刷新接入点后查看。'), 'warn')
  } catch {
    if (revision === probeRevision) emit('toast', tr('未读取到兼容配置。请刷新接入点后查看。'), 'warn')
  } finally {
    if (revision === probeRevision) loadingProbe.value = false
  }
}

watch([activeEndpoint, locale], () => {
  probeRevision++
  probeReport.value = null
  loadingProbe.value = false
  if (demoBuild && adminSession.mode === 'demo') loadProbe()
})

watch([() => form.targetMode, target, () => form.endpointPublicModel, () => form.protocol], () => {
  targetRevision++
  result.value = null
  resultModel.value = ''
}, { flush: 'sync' })

watch(form, () => { retryRequest.value = null }, { flush: 'sync' })

function onComposerKeydown(event) {
  if (event.isComposing || event.shiftKey || event.key !== 'Enter') return
  event.preventDefault()
  if (!running.value && !loadingCatalog.value && target.value && form.prompt.trim()) runSmokeTest()
}

async function runSmokeTest(request = diagnosticRequest.value) {
  if (running.value || form.maxTokens === null) return
  const revision = targetRevision
  running.value = true
  lastSentPrompt.value = form.prompt.trim()
  retryRequest.value = request.applyCompatTransform ? null : request
  result.value = null
  resultModel.value = request.publicModel || displayModelName.value || ''
  try {
    if (!demoBuild || adminSession.mode !== 'demo') {
      const response = await controlApi.invokePlayground(request)
      if (revision === targetRevision) result.value = response
      return
    }
    await new Promise(r => setTimeout(r, 300))
    if (adminSession.mode !== 'demo' || revision !== targetRevision) return
    const reqId = uuid()
    const cases = probeReport.value?.cases || []
    const blockedCases = []
    const transforms = []

    if (request.endpointId && cases.length && request.features.length) {
      for (const def of fieldDefs) {
        if (!request.features.includes(def.probeField)) continue
        const matched = cases.find(c => c.field === def.probeField)
        if (!matched || matched.status !== 'fail') continue
        const mitigated = request.applyCompatTransform && (
          appliedCompat.value.stripFields.some(s => def.probeField.includes(s) || def.key.includes(s)) ||
          appliedCompat.value.rewriteRules.some(r =>
            r.includes(def.key) ||
            (def.key === 'role_developer' && r.includes('developer')) ||
            (def.key === 'json_schema' && r.includes('response_format'))
          )
        )
        if (mitigated) transforms.push(def.label)
        else blockedCases.push(matched)
      }
    }

    if (blockedCases.length > 0) {
      const first = blockedCases[0]
      result.value = {
        ok: false,
        httpStatus: 400,
        requestId: reqId,
        traceId: reqId,
        endpointId: form.endpointId,
        providerId: activeEndpoint.value?.providerId || 'unknown',
        ttftMs: first.latencyMs || 148,
        durationMs: (first.latencyMs || 148) + 12,
        errorField: first.field,
        errorDetail: first.detail,
        suggestion: first.suggestion,
        failedCount: blockedCases.length,
        bodyText: JSON.stringify({
          error: {
            type: 'invalid_request_error',
            code: 'upstream_relay_unsupported_field',
            message: first.detail,
            param: first.field,
          },
        }, null, 2),
        usage: null,
        transforms,
      }
      emit('toast', tr('已复现上游中转 HTTP 400：字段 {0} 不兼容', first.field), 'warn')
    } else {
      const ttft = form.targetMode === 'endpoint' ? (probeReport.value?.latencyMs || 286) : 264
      const totalMs = ttft + (request.stream ? 540 : 380)
      result.value = {
        ok: true,
        httpStatus: 200,
        requestId: reqId,
        traceId: reqId,
        endpointId: form.targetMode === 'endpoint' ? form.endpointId : adminSession.demo.playgroundDefaults?.routedEndpointId || '',
        providerId: form.targetMode === 'endpoint' ? (activeEndpoint.value?.providerId || 'deepseek-official') : 'deepseek-official',
        ttftMs: ttft,
        durationMs: totalMs,
        errorField: '',
        errorDetail: '',
        suggestion: null,
        failedCount: 0,
        bodyText: transforms.length
          ? tr('演示请求通过，已模拟处理 {0} 个字段。', transforms.length)
          : tr('冒烟通过！当前通道响应正常，Protocol 已剥离所有内部网关头并将响应 model 字段校准回公开模型名。'),
        usage: {
          promptTokens: 64,
          cachedTokens: 32,
          completionTokens: 48,
          estCost: formatChargeMoney('0.0005', 'CNY'),
        },
        transforms,
      }
      emit('toast', tr('冒烟成功 (HTTP 200 · 首响 {0}ms)', ttft))
    }
    adminSession.demo.traces.unshift({
      requestId: reqId, service: 'gateway', event: 'gateway_request_finished', timestamp: new Date().toISOString(),
      api: 'operator-invoke', httpMethod: 'POST', requestPath: '/diagnostics/playground/invoke',
      publicModel: resultModel.value, endpointId: result.value.endpointId, httpStatus: result.value.httpStatus,
      durationMs: result.value.durationMs, streaming: request.stream,
    })
  } catch (error) {
    if (revision === targetRevision) emit('toast', error.message, 'danger')
  } finally {
    running.value = false
  }
}

const canRetry = computed(() => result.value?.ok === false && retryRequest.value != null)
function retryWithSavedRules() {
  if (!canRetry.value) return
  return runSmokeTest({ ...retryRequest.value, applyCompatTransform: true })
}
async function copyText(text, label) {
  try {
    await navigator.clipboard.writeText(text)
    emit('toast', tr('已复制 {0}', label))
  } catch {
    emit('toast', tr('复制失败'), 'warn')
  }
}

onMounted(loadCatalog)
watch([() => adminSession.mode, () => props.initialFilter], loadCatalog)
</script>

<template>
  <div class="quick-playground">
    <div class="page-head pg-head">
      <div class="pg-head-left">
        <h1>{{ tr('运营调试与字段复现台') }}</h1>
        <p>{{ tr('指定接入点或按公开模型选路，复现上游错误并验证兼容规则。切换目标不会发起调试。') }}</p>
      </div>
      <div class="pg-head-actions">
        <ElButton v-if="fromSetup" class="btn btn-sm back-to-setup" @click="emit('returnToSetup')">
          <ArrowLeft :size="14" aria-hidden="true" />
          <span>{{ tr('返回接入结果') }}</span>
        </ElButton>
        <ElButton class="btn btn-sm inspector-toggle" :class="{ active: advancedOpen }"
          :aria-expanded="advancedOpen" aria-controls="advanced-debug-panel" @click="advancedOpen = !advancedOpen">
          <SlidersHorizontal :size="14" aria-hidden="true" />
          <span>{{ advancedOpen ? tr('收起高级调试') : tr('高级调试参数') }}</span>
        </ElButton>
      </div>
    </div>

    <div class="pg-workspace" :class="{ 'with-inspector': advancedOpen }">
      <section class="card quick-chat-card">
        <div class="card-header quick-chat-head">
          <div class="quick-target-bar">
            <template v-if="!advancedOpen">
              <div class="quick-inline-picker">
                <CatalogPicker v-if="form.targetMode === 'endpoint'" :model-value="form.endpointId" :load-page="endpointPage"
                  :label="tr('目标接入点')" :disabled="loadingCatalog" @select="chooseEndpoint" />
                <CatalogPicker v-else v-model="form.publicModel" :load-page="publicationPage"
                  :label="tr('公开模型')" :disabled="loadingCatalog" />
              </div>
              <span v-if="form.targetMode === 'endpoint' && displayProviderName && displayProviderName !== form.endpointId" class="sub quick-route-label">
                {{ displayProviderName }}
              </span>
            </template>
            <template v-else>
              <span class="quick-target-pill">
                <MessageSquare :size="14" aria-hidden="true" />
                <strong class="mono">{{ displayModelName }}</strong>
              </span>
              <span v-if="displayProviderName || form.endpointId" class="sub quick-route-label">
                {{ displayProviderName || form.endpointId }}
                <span v-if="form.endpointId && displayProviderName !== form.endpointId" class="mono">({{ form.endpointId }})</span>
              </span>
            </template>
            <ElTag type="info" effect="light" size="small">{{ displayProtocol }}</ElTag>
          </div>
          <span class="sub">
            {{ isDemo ? demoHints.playgroundNoCharge : tr('计入管理员诊断，不扣客户费用') }}
          </span>
        </div>

        <div class="quick-chat-body">
          <div v-if="!result && !running" class="quick-empty">
            <MessageSquare :size="20" aria-hidden="true" />
            <span>{{ tr('输入测试消息后点击「发送」，验证当前模型与协议连通性。') }}</span>
          </div>

          <div v-else class="chat-thread">
            <div class="chat-msg user-msg">
              <span class="msg-meta">{{ tr('刚刚发送') }}</span>
              <div class="msg-bubble">{{ lastSentPrompt || form.prompt }}</div>
            </div>

            <div v-if="running" class="chat-msg assistant-msg">
              <span class="msg-meta">{{ displayModelName }}</span>
              <div class="msg-bubble muted">{{ tr('发送中…') }}</div>
            </div>

            <template v-else-if="result">
              <div class="chat-msg assistant-msg" :class="{ 'is-error': !result.ok }">
                <div class="msg-head">
                  <span class="msg-meta">
                    <CheckCircle2 v-if="result.ok" :size="14" class="ok-ic" aria-hidden="true" />
                    <AlertTriangle v-else :size="14" class="err-ic" aria-hidden="true" />
                    <span>{{ displayModelName }}</span>
                    <span>·</span>
                    <span>HTTP</span>
                    <span>{{ result.httpStatus }}</span>
                  </span>
                  <div class="msg-actions">
                    <ElButton v-if="result.requestId" class="btn btn-sm btn-ghost" @click="copyText(result.requestId, 'Request ID')">
                      <Copy :size="12" /><span class="mono">{{ result.requestId.slice(0, 12) }}</span>
                    </ElButton>
                    <ElButton v-if="result.traceId || result.requestId" class="btn btn-sm btn-ghost" @click="emit('inspect-trace', result.traceId || result.requestId, { teamId: result.teamId, model: result.publicModel || resultModel })">
                      <Activity :size="12" /><span>{{ tr('查看全链路 Trace') }}</span>
                    </ElButton>
                  </div>
                </div>
                <div v-if="result.ok" class="msg-bubble">{{ result.bodyText }}</div>
                <pre v-else class="code-block error-pre">{{ result.bodyText }}</pre>

                <div v-if="result.usage" class="quick-usage-meta num">
                  <span>{{ tr('输入 {0} · 输出 {1} Token', result.usage.promptTokens, result.usage.completionTokens) }}</span>
                  <span class="meta-dot" aria-hidden="true">·</span>
                  <span>{{ tr('首响') }} {{ result.ttftMs }} ms</span>
                  <span class="meta-dot" aria-hidden="true">·</span>
                  <span class="cost-inline">{{ tr('实扣 {0}（管理员诊断）', result.usage.estCost) }}</span>
                </div>

                <ElAlert v-if="!result.ok" type="warning" :closable="false" show-icon>
                  <div class="error-followup">
                    <div>
                      <div v-if="result.errorField"><strong>{{ tr('首个报错字段') }}</strong> <span class="mono">{{ result.errorField }}</span></div>
                      <div v-if="result.suggestion" class="sub">{{ result.suggestion.desc }}</div>
                    </div>
                    <div class="error-followup-actions">
                      <ElButton v-if="canRetry" class="btn btn-sm btn-primary" :disabled="running" @click="retryWithSavedRules">
                        <Wrench :size="13" /><span>{{ tr('使用已保存规则重测') }}</span>
                      </ElButton>
                      <ElButton class="btn btn-sm" @click="emit('navigate', 'catalog', { requestId: result.traceId || result.requestId, model: result.publicModel || resultModel, endpointId: result.endpointId })">{{ tr('前往模型与渠道') }}</ElButton>
                    </div>
                  </div>
                </ElAlert>
              </div>
            </template>
          </div>

          <form class="quick-composer" @submit.prevent="runSmokeTest()">
            <ElInput id="quick-prompt" v-model="form.prompt" type="textarea" :rows="1" class="quick-prompt-input"
              :aria-label="tr('测试提示词 (Prompt)')" :placeholder="tr('输入测试消息，按 Enter 发送…')"
              @keydown="onComposerKeydown" />
            <ElButton class="btn btn-primary quick-send-btn" native-type="submit" :disabled="running || loadingCatalog || form.maxTokens === null || !target || !form.prompt.trim()">
              <Send :size="14" aria-hidden="true" />
              <span>{{ running ? tr('发送中…') : tr('发送') }}</span>
            </ElButton>
          </form>
        </div>
      </section>

      <aside v-show="advancedOpen" id="advanced-debug-panel" class="card inspector-card" :aria-label="tr('高级调试参数')">
        <div class="card-header inspector-head">
          <ElSegmented v-model="inspectorTab" size="small" :options="inspectorTabOptions" />
          <ElButton class="btn btn-icon btn-ghost btn-sm" :aria-label="tr('收起高级调试')" @click="advancedOpen = false">
            <X :size="15" aria-hidden="true" />
          </ElButton>
        </div>

        <div v-show="inspectorTab === 'params'" class="inspector-body">
          <div class="ops-pg-head-inline">
            <span class="inspector-label">{{ tr('调试目标与参数') }}</span>
            <ElSegmented v-model="form.targetMode" size="small" :options="targetModeOptions" />
          </div>

          <div class="inspector-fields form-stack">
            <div v-if="form.targetMode === 'endpoint'" class="field">
              <label>{{ tr('目标接入点') }}</label>
              <CatalogPicker :model-value="form.endpointId" :load-page="endpointPage" :label="tr('目标接入点')"
                :disabled="loadingCatalog" @select="chooseEndpoint" />
              <span v-if="activeEndpoint?.providerId" class="mono ep-provider-tag">{{ activeEndpoint.providerId }}</span>
            </div>
            <div v-else class="field">
              <label>{{ tr('公开模型') }}</label>
              <CatalogPicker v-model="form.publicModel" :load-page="publicationPage" :label="tr('公开模型')" :disabled="loadingCatalog" />
              <span class="field-focus-tip">{{ tr('按当前路由池顺序选站') }}</span>
            </div>

            <div class="field">
              <label for="ops-proto">{{ tr('协议入口') }}</label>
              <ElSelect id="ops-proto" v-model="form.protocol" popper-class="zw-select-popper" :aria-label="tr('协议入口')">
                <ElOption v-for="opt in PROTOCOL_OPTIONS" :key="opt.value" :value="opt.value" :label="opt.label" />
              </ElSelect>
            </div>
            <div class="field">
              <label for="ops-max-tokens">{{ tr('最大输出 Token') }}</label>
              <TokenLimitInput id="ops-max-tokens" v-model="form.maxTokens"
                :placeholder="tr('留空默认 128')" />
            </div>

            <div v-if="form.targetMode === 'endpoint'" class="field">
              <label class="ep-label-row">
                <span>{{ tr('覆盖公开模型名') }}</span>
                <button v-if="form.endpointPublicModel" type="button" class="link-btn" style="font-size: 11.5px" @click="form.endpointPublicModel = ''">{{ tr('清空') }}</button>
              </label>
              <CatalogPicker :key="form.endpointId" v-model="form.endpointPublicModel" :load-page="publicationPage"
                :label="tr('覆盖公开模型名')" :empty-label="tr('自动匹配发布名')" :disabled="loadingCatalog || !form.endpointId" />
              <span class="field-focus-tip">{{ tr('可选，留空自动匹配发布名') }}</span>
            </div>
          </div>

          <div class="compat-box">
            <div class="compat-box-head">
              <div style="font-size: 12.5px; font-weight: 600; display: inline-flex; align-items: center; gap: 5px">
                <span>{{ tr('上游中转站争议字段复现勾选器') }}</span>
                <ContextTip
                  :title="tr('争议字段勾选说明')"
                  :summary="tr('勾选 role: developer 等字段用于验证兼容转换或剥离。')"
                  :sections="[{ heading: tr('常见 400 触发说明'), items: [
                    tr('若所选上游不原生支持所勾字段（如 DeepSeek 不支持 role: developer），且未开启对应接入模型的兼容规则，本地 profile 校验会直接返回 400。'),
                    tr('日常连通冒烟保持默认勾选即可；需要复现兼容问题时再按需勾选对应争议字段。'),
                  ] }]"
                />
              </div>
              <div class="inline-check sse-toggle">
                <label for="ops-stream" style="cursor: pointer">{{ tr('流式 SSE') }}</label>
                <ElSwitch id="ops-stream" v-model="form.stream" :aria-label="tr('流式 SSE')" />
              </div>
            </div>
            <div class="quirk-list">
              <ElCheckbox v-for="f in fieldDefs" :key="f.key" v-model="form.quirkyFields[f.key]" class="quirk-item" :class="{ checked: form.quirkyFields[f.key] }">
                <div class="quirk-copy">
                  <div class="mono quirk-code">{{ f.label }}</div>
                  <div class="quirk-desc">{{ f.desc }}</div>
                </div>
              </ElCheckbox>
            </div>
          </div>

          <div class="compat-toggle-row">
            <div class="inline-check" style="font-weight: 550; color: var(--text)">
              <label for="ops-compat" style="display: inline-flex; align-items: center; gap: 6px; cursor: pointer">
                <ShieldCheck :size="14" style="color: var(--accent)" />
                <span>{{ tr('本次调用使用已保存的兼容规则') }}</span>
              </label>
              <ElSwitch id="ops-compat" v-model="form.applyCompatTransform" :aria-label="tr('本次调用使用已保存的兼容规则')" />
            </div>
            <button v-if="form.targetMode === 'endpoint' && !probeReport?.appliedCompat && !loadingProbe"
              type="button" class="link-btn" style="font-size: 11.5px" @click="loadProbe">
              {{ tr('查看已保存的规则数量') }}
            </button>
            <ElTag v-else-if="form.targetMode === 'endpoint' && probeReport?.appliedCompat" type="info" effect="light" size="small">
              {{ tr('{0} 剥离 · {1} 改写', appliedCompat.stripFields.length, appliedCompat.rewriteRules.length) }}
            </ElTag>
          </div>
        </div>

        <div v-show="inspectorTab === 'outbound'" class="inspector-body">
          <div class="ops-pg-head-inline">
            <span class="inspector-label">{{ tr('结果与出站报文') }}</span>
            <ElSegmented v-model="resultTab" size="small" :options="outboundViewOptions" />
          </div>
          <template v-if="resultTab === 'headers'">
            <div class="sub">{{ tr('Protocol 每次外发都会重建干净的出站 Header，彻底隔离内部网关头与客户端原始凭据：') }}</div>
            <pre class="code-block ops-code-fill">{{ JSON.stringify(result?.outboundHeaders ?? outboundHeadersPreview, null, 2) }}</pre>
          </template>
          <template v-else>
            <div class="sub">{{ result?.outboundBody ? tr('上次调用实际发往上游的请求体，由网关返回。') : tr('暂无实际出站报文。下方预览调试台将提交给网关的原始参数。') }}</div>
            <pre class="code-block ops-code-fill">{{ JSON.stringify(result?.outboundBody ?? diagnosticRequest, null, 2) }}</pre>
          </template>
        </div>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.quick-playground { display: grid; gap: 14px; }
.pg-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px 16px; flex-wrap: wrap; }
.pg-head-left { min-width: 0; flex: 1 1 320px; }
.pg-head-actions { display: flex; align-items: center; gap: 8px; flex: none; padding-top: 2px; }
.back-to-setup { color: var(--accent-soft-text); border-color: rgba(0, 113, 227, 0.25); background: var(--accent-soft); }
.inspector-toggle { color: var(--text-secondary); }
.inspector-toggle.active { color: var(--accent-soft-text); border-color: rgba(0, 113, 227, 0.35); background: var(--accent-soft); }
.pg-workspace { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; align-items: stretch; }
.pg-workspace.with-inspector { grid-template-columns: minmax(0, 1fr) 440px; }
.quick-chat-card { display: flex; flex-direction: column; height: 100%; min-height: 0; overflow: hidden; }
.quick-chat-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; flex: none; }
.quick-target-bar { display: flex; align-items: center; gap: 8px 10px; flex-wrap: wrap; min-width: 0; }
.quick-target-pill {
  display: inline-flex; align-items: center; gap: 6px; padding: 4px 10px; border-radius: 999px;
  background: var(--accent-soft); color: var(--accent-soft-text); font-size: 13px;
}
.quick-inline-picker { width: 230px; max-width: 100%; }
.quick-route-label { overflow-wrap: anywhere; }
.quick-chat-body { flex: 1; padding: 18px; display: flex; flex-direction: column; gap: 16px; min-height: 380px; }
.quick-empty {
  flex: 1; min-height: 0; padding: 36px 18px; border-radius: 10px; border: 1px dashed var(--border); background: var(--surface-subtle);
  display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 8px;
  text-align: center; color: var(--text-secondary); font-size: 13px;
}
.quick-empty svg { color: var(--text-muted); }
.chat-thread { flex: 1; min-height: 0; overflow-y: auto; display: grid; align-content: start; gap: 14px; }
.chat-msg { display: grid; gap: 5px; }
.user-msg { justify-items: end; }
.user-msg .msg-bubble { background: var(--accent-soft); color: var(--text); border-color: rgba(0, 113, 227, 0.16); max-width: min(680px, 100%); }
.assistant-msg .msg-bubble { background: var(--surface-subtle); border-color: var(--border); max-width: 100%; }
.msg-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.msg-meta { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; color: var(--text-muted); font-weight: 500; }
.msg-actions { display: flex; align-items: center; gap: 4px; flex-wrap: wrap; }
.ok-ic { color: var(--ok); }
.err-ic { color: var(--danger); }
.msg-bubble {
  padding: 11px 14px; border-radius: 12px; border: 1px solid var(--border-subtle);
  font-size: 13.5px; line-height: 1.6; white-space: pre-wrap; overflow-wrap: anywhere;
}
.msg-bubble.muted { color: var(--text-muted); }
.error-pre { margin: 0; max-height: 220px; overflow: auto; }
.quick-usage-meta {
  display: flex; align-items: center; flex-wrap: wrap; gap: 4px 7px;
  padding: 1px 4px 0; font-size: 12px; line-height: 1.4; color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}
.quick-usage-meta .meta-dot { opacity: 0.5; }
.quick-usage-meta .cost-inline { color: var(--text-secondary); font-weight: 500; }
.error-followup { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; margin: 0; }
.error-followup-actions { display: flex; gap: 6px; flex-wrap: wrap; }
.quick-composer { display: flex; align-items: flex-end; gap: 10px; margin-top: auto; flex: none; }
.quick-prompt-input { flex: 1; min-width: 0; }
.quick-prompt-input :deep(.el-textarea__inner) { min-height: 40px; height: 40px; max-height: 140px; padding: 9px 12px; resize: vertical; line-height: 20px; }
.quick-composer .btn.quick-send-btn { flex: none; min-height: 40px; height: 40px; padding-inline: 18px; white-space: nowrap; }
.inspector-card { display: flex; flex-direction: column; height: 100%; min-height: 0; overflow: hidden; }
.inspector-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 10px 14px; flex: none; }
.inspector-body { flex: 1; min-height: 0; overflow-y: auto; padding: 12px 14px; display: flex; flex-direction: column; gap: 10px; }
.inspector-label { font-size: 12.5px; font-weight: 600; color: var(--text-secondary); }
.inspector-fields { row-gap: 9px; }
.ops-pg-head-inline { display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.ep-label-row { display: flex; align-items: center; justify-content: space-between; gap: 6px; }
.ep-provider-tag { font-size: 11px; color: var(--text-muted); overflow-wrap: anywhere; }
.compat-box { background: var(--surface-subtle); border: 1px solid var(--border-subtle); border-radius: 10px; padding: 9px 10px; }
.compat-box-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 7px; flex-wrap: wrap; }
.quirk-list { display: grid; gap: 5px; }
.quirk-item {
  width: 100%; display: flex; align-items: flex-start; gap: 7px; padding: 5px 8px; border-radius: 7px;
  border: 1px solid var(--border-subtle); background: var(--surface); cursor: pointer;
}
.quirk-item :deep(.el-checkbox__input) { margin-top: 2px; }
.quirk-item :deep(.el-checkbox__label) { flex: 1; min-width: 0; padding-left: 0; }
.quirk-copy { min-width: 0; flex: 1; }
.quirk-item.checked { border-color: rgba(0, 113, 227, 0.45); background: rgba(0, 113, 227, 0.04); }
.quirk-code { font-size: 11px; font-weight: 600; line-height: 1.3; overflow-wrap: anywhere; }
.quirk-desc { font-size: 11px; color: var(--text-muted); margin-top: 1px; line-height: 1.3; }
.compat-toggle-row {
  display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 7px 10px;
  border-radius: 9px; border: 1px solid var(--border); background: var(--surface); flex-wrap: wrap; margin-top: auto; flex: none;
}
.inline-check { display: inline-flex; align-items: center; gap: 7px; font-size: 12.5px; cursor: pointer; }
.ops-code-fill { flex: 1; min-height: 260px; max-height: 460px; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; margin: 0; }
@media (min-width: 1101px) {
  .pg-workspace {
    height: clamp(560px, calc(100vh - 196px), 760px);
    grid-template-rows: minmax(0, 1fr);
  }
  .quick-chat-body { min-height: 0; }
  .ops-code-fill { min-height: 220px; max-height: none; }
}
@media (max-width: 1100px) {
  .pg-workspace.with-inspector { grid-template-columns: minmax(0, 1fr); }
}
</style>
