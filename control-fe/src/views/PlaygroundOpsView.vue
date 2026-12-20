<script setup>
import { editableDefault, locale, tr } from '../i18n/index.js'
import { computed, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import {
  Activity,
  AlertTriangle,
  CheckCircle2,
  Copy,
  Play,
  ShieldCheck,
  Terminal,
  Wrench,
} from 'lucide-vue-next'
import { adminSession, controlApi, DEMO_MODE_ENABLED, hasPerm, uuid } from '../api/client.js'
import { demoBuild } from '../api/http.js'
import ContextTip from '../components/ContextTip.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import { endpointChoice, endpointPage, publicationPage } from '../components/catalog/routingChoices.js'
import { parseOptionalPositiveInt } from '../utils/format.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['toast', 'inspect-trace', 'navigate'])

const selectedEndpoint = shallowRef(null)
const loadingCatalog = ref(false)
const probeReport = ref(null)
const loadingProbe = ref(false)
const running = ref(false)
const resultTab = ref('response')
const result = ref(null)
const resultModel = ref('')
const retryRequest = shallowRef(null)

const form = reactive({
  targetMode: props.initialFilter.model && !props.initialFilter.endpointId ? 'publication' : 'endpoint',
  endpointId: '',
  publicModel: '',
  endpointPublicModel: '', // optional publicModel override when targeting an endpoint
  protocol: 'openai-chat',
  stream: true,
  maxTokens: '',
  applyCompatTransform: false,
  prompt: editableDefault(() => tr('请用 2 句话说明 Zooway 在上游中转站字段不兼容时应如何自动剥离或降级。')),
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

const activeEndpoint = computed(() => form.targetMode === 'endpoint' && selectedEndpoint.value?.id === form.endpointId
  ? selectedEndpoint.value : null)
const target = computed(() => form.targetMode === 'endpoint' ? form.endpointId : form.publicModel)

const appliedCompat = computed(() => probeReport.value?.appliedCompat || { stripFields: [], rewriteRules: [] })

// Leave compatibility decisions to Protocol, including when an explicit limit requires a body.
function requestBody(limit) {
  // Gateway resolves a unique publication when no override is set. A supplier's model ID
  // in body.model would override that lookup and could point to a different publication.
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
    messages.push({
      role: 'developer',
      content: tr('你是严谨的网关架构师。'),
    })
  }
  messages.push({ role: 'user', content: promptText })

  const body = {
    model: modelName,
    stream: form.stream,
    messages,
  }

  if (form.quirkyFields.stream_options && form.stream) {
    body.stream_options = { include_usage: true }
  }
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
  if (form.quirkyFields.reasoning_effort) {
    body.reasoning_effort = 'medium'
  }
  return body
}

const diagnosticRequest = computed(() => {
  const target = form.targetMode === 'endpoint'
    ? { endpointId: form.endpointId, ...(form.endpointPublicModel.trim() ? { publicModel: form.endpointPublicModel.trim() } : {}) }
    : { publicModel: form.publicModel }
  const features = fieldDefs.filter(f => form.quirkyFields[f.key] && (f.key !== 'stream_options' || form.stream)).map(f => f.probeField)
  const request = {
    ...target,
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
    'Authorization': tr('Bearer ${{0}} (由 Protocol 注入)', ep?.apiKeyEnv || 'UPSTREAM_API_KEY'),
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
  const result = await controlApi.listCatalog(kind, { page: 1, size: 1, q: id || '' })
  const rows = Array.isArray(result) ? result : result.items
  if (!id) return rows[0]
  const key = kind === 'publications' ? 'publicModel' : 'id'
  const exact = rows.find(row => row[key] === id)
  // Substring ordering can put a different publication before a bookmarked alias.
  if (!exact && result.total > rows.length) return controlApi.catalogChoice(kind, id)
  return exact
}

async function loadCatalog() {
  const revision = ++catalogRevision
  loadingCatalog.value = true
  const { model, endpointId } = props.initialFilter || {}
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
    // A trace can outlive its publication while the original endpoint is still usable.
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
  // Demo reports are in-memory fixtures. Changing a live target never calls diagnostics.
  if (demoBuild && adminSession.mode === 'demo') loadProbe()
})

watch([() => form.targetMode, target, () => form.endpointPublicModel, () => form.protocol], () => {
  targetRevision++
  result.value = null
  resultModel.value = ''
}, { flush: 'sync' })

// Editing any input invalidates the retry, even if the original request is still in flight.
watch(form, () => { retryRequest.value = null }, { flush: 'sync' })

async function runSmokeTest(request = diagnosticRequest.value) {
  if (running.value) return
  const revision = targetRevision
  running.value = true
  retryRequest.value = request.applyCompatTransform ? null : request
  result.value = null
  resultModel.value = request.publicModel || ''
  resultTab.value = 'response'
  try {
    if (!demoBuild || adminSession.mode !== 'demo') {
      const response = await controlApi.invokePlayground(request)
      if (revision === targetRevision) result.value = response
      return
    }
    await new Promise(r => setTimeout(r, 320))
    if (adminSession.mode !== 'demo' || revision !== targetRevision) return
    const reqId = uuid()
    const cases = probeReport.value?.cases || []
    const blockedCases = []
    const transforms = []

    if (request.endpointId && cases.length) {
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
      const ttft = form.targetMode === 'endpoint' ? (probeReport.value?.latencyMs || 312) : 294
      const totalMs = ttft + (request.stream ? 640 : 410)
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
          estCost: '¥0.0008',
        },
        transforms,
      }
      emit('toast', tr('冒烟成功 (HTTP 200 · 首响 {0}ms)', ttft))
    }
    // A demo result must open its own trace, never a different sample. Do not retain the prompt.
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
  <div>
    <div class="page-head">
      <div>
        <h1>{{ tr('运营调试与字段复现台') }}</h1>
        <p>
            {{ tr('指定接入点或按公开模型选路，复现上游错误并验证兼容规则。切换目标不会发起调试。') }}
        </p>
      </div>
    </div>

    <div class="ops-pg-grid">
      <!-- Left: Target & Quirky Field Controls -->
      <section class="card ops-pg-panel">
        <div class="card-header ops-pg-head">
          <h2 class="ops-pg-title">
            <Terminal :size="15" />
            <span>{{ tr('调试目标与参数') }}</span>
          </h2>
          <div class="tabs ops-pg-tabs">
            <button type="button" class="tab-btn" :class="{ active: form.targetMode === 'endpoint' }" @click="form.targetMode = 'endpoint'">{{ tr('指定接入点') }}</button>
            <button type="button" class="tab-btn" :class="{ active: form.targetMode === 'publication' }" @click="form.targetMode = 'publication'">{{ tr('公开模型选路') }}</button>
          </div>
        </div>

        <div class="ops-pg-body">
          <div class="form-grid-2">
            <div v-if="form.targetMode === 'endpoint'" class="field" style="min-width: 0">
              <label class="ep-label-row">
                <span>{{ tr('目标接入点') }}</span>
                <span v-if="activeEndpoint?.providerId" class="mono ep-provider-tag" :title="activeEndpoint.providerId">{{ activeEndpoint.providerId }}</span>
              </label>
              <CatalogPicker :model-value="form.endpointId" :load-page="endpointPage" :label="tr('目标接入点')"
                :disabled="loadingCatalog" @select="chooseEndpoint" />
            </div>
            <div v-else class="field" style="min-width: 0">
              <label>{{ tr('公开模型（按路由池顺序）') }}</label>
              <CatalogPicker v-model="form.publicModel" :load-page="publicationPage" :label="tr('公开模型（按路由池顺序）')" :disabled="loadingCatalog" />
            </div>

            <div class="field" style="min-width: 0">
              <label for="ops-proto">{{ tr('协议入口') }}</label>
              <select id="ops-proto" v-model="form.protocol" class="select mono single-select">
                <option value="openai-chat">openai-chat · Chat</option>
                <option value="openai-responses">openai-responses · Responses</option>
                <option value="anthropic-messages">anthropic-messages · Messages</option>
                <option value="google-gemini">google-gemini · Gemini</option>
              </select>
            </div>

            <div v-if="form.targetMode === 'endpoint'" class="field" style="min-width: 0">
              <label>{{ tr('覆盖公开模型名（可选）') }}</label>
              <CatalogPicker :key="form.endpointId" v-model="form.endpointPublicModel" :load-page="publicationPage"
                :label="tr('覆盖公开模型名（可选）')" :empty-label="tr('自动匹配发布名')" :disabled="loadingCatalog || !form.endpointId" />
            </div>

            <div class="field" :class="{ 'field-span-2': form.targetMode !== 'endpoint' }" style="min-width: 0">
              <label for="ops-max-tokens">{{ tr('最大输出 Token (max_tokens)') }}</label>
              <input
                id="ops-max-tokens"
                v-model="form.maxTokens"
                class="input num"
                type="number"
                min="1"
                step="1"
                :placeholder="tr('留空不传（避免误发无上限）')"
              />
            </div>
          </div>

          <div class="compat-box">
            <div class="compat-box-head">
              <div style="min-width: 0">
                <div style="font-size: 13px; font-weight: 600; color: var(--text); display: inline-flex; align-items: center; gap: 5px">
                  <span>{{ tr('上游中转站争议字段复现勾选器') }}</span>
                  <ContextTip
                    :title="tr('争议字段勾选说明')"
                    :summary="tr('勾选 role: developer 等字段用于验证兼容转换或剥离。')"
                    :sections="[
                      {
                        heading: tr('常见 400 触发说明'),
                        items: [
                          tr('若所选上游不原生支持所勾字段（如 DeepSeek 不支持 role: developer），且未开启对应 Endpoint 兼容规则，本地 profile 校验会直接返回 400。'),
                          tr('日常连通冒烟保持默认勾选即可；需要复现兼容问题时再按需勾选对应争议字段。'),
                        ],
                      },
                    ]"
                  />
                </div>
                <div style="font-size: 12px; color: var(--text-muted)">{{ tr('调试台会按原样提交勾选的字段。开启兼容后，网关按接入点已保存的规则处理。') }}</div>
              </div>
              <label class="inline-check sse-toggle">
                <input v-model="form.stream" class="switch" type="checkbox" role="switch" />
                <span>{{ tr('流式 SSE') }}</span>
              </label>
            </div>

            <div class="quirk-grid">
              <label v-for="f in fieldDefs" :key="f.key" class="quirk-item" :class="{ checked: form.quirkyFields[f.key] }">
                <input v-model="form.quirkyFields[f.key]" type="checkbox" />
                <div style="min-width: 0; flex: 1">
                  <div class="mono quirk-code" :title="f.label">{{ f.label }}</div>
                  <div class="quirk-desc">{{ f.desc }}</div>
                </div>
              </label>
            </div>
          </div>

          <div class="compat-toggle-row">
            <label class="inline-check" style="font-weight: 600; color: var(--text); min-width: 0">
              <input v-model="form.applyCompatTransform" class="switch" type="checkbox" role="switch" />
              <ShieldCheck :size="15" style="color: var(--accent); flex-shrink: 0" />
              <span>{{ tr('本次调用使用已保存的兼容规则') }}</span>
            </label>
            <span v-if="form.targetMode === 'endpoint' && probeReport?.appliedCompat" class="badge" :class="(appliedCompat.stripFields.length + appliedCompat.rewriteRules.length) > 0 ? 'badge-info' : ''">
              {{ tr('{0} 剥离 · {1} 改写', appliedCompat.stripFields.length, appliedCompat.rewriteRules.length) }}
            </span>
            <button v-else-if="activeEndpoint && adminSession.mode !== 'demo'" type="button" class="btn btn-sm"
              :disabled="loadingProbe" @click="loadProbe">{{ loadingProbe ? tr('加载中…') : tr('查看已保存的规则数量') }}</button>
          </div>

          <div class="field ops-prompt-field">
            <label for="ops-prompt">{{ tr('测试提示词 (Prompt)') }}</label>
            <textarea id="ops-prompt" v-model="form.prompt" class="textarea ops-prompt-textarea" rows="2" />
          </div>
        </div>

        <div class="ops-pg-footer">
          <div class="ops-target-summary">
            <span class="sub mono ops-footer-target" :title="target">
              {{ loadingCatalog ? tr('加载中…') : form.targetMode === 'endpoint' ? tr('接入点：{0}', target || tr('未选择')) : tr('模型：{0}', target || tr('未选择')) }}
            </span>
            <span v-if="adminSession.mode !== 'demo'" class="sub">{{ tr('调用费用由运营测试团队承担。') }}</span>
          </div>
          <button class="btn btn-primary" type="button" :disabled="running || loadingCatalog || !target" @click="runSmokeTest()">
            <Play :size="14" />
            <span>{{ running ? tr('发送中…') : tr('立即发起冒烟测试') }}</span>
          </button>
        </div>
      </section>

      <!-- Right: Live Result, Payload Diff & Trace Jump -->
      <section class="card ops-pg-panel">
        <div class="card-header ops-pg-head">
          <h2 class="ops-pg-title">{{ tr('结果与出站报文') }}</h2>
          <div class="tabs ops-pg-tabs">
            <button type="button" class="tab-btn" :class="{ active: resultTab === 'response' }" @click="resultTab = 'response'">{{ tr('响应与诊断') }}</button>
            <button type="button" class="tab-btn" :class="{ active: resultTab === 'payload' }" @click="resultTab = 'payload'">{{ tr('出站请求体') }}</button>
            <button type="button" class="tab-btn" :class="{ active: resultTab === 'headers' }" @click="resultTab = 'headers'">{{ tr('出站请求头') }}</button>
          </div>
        </div>

        <div class="ops-pg-body">
          <template v-if="resultTab === 'response'">
            <div v-if="!result" class="empty-panel">
              <Terminal :size="24" style="color: var(--text-muted); margin-bottom: 8px" />
              <div style="font-weight: 600; color: var(--text)">{{ tr('尚未执行冒烟测试') }}</div>
              <div v-if="DEMO_MODE_ENABLED && adminSession.mode === 'demo'" style="font-size: 12.5px; color: var(--text-muted); margin-top: 4px; max-width: 380px">
                {{ adminSession.demo.playgroundDefaults?.hint }}
              </div>
              <div v-else style="font-size: 12.5px; color: var(--text-muted); margin-top: 4px; max-width: 380px">
                {{ tr('选择目标与协议入口后，点击「立即发起冒烟测试」调用真实模型。') }}
              </div>
            </div>

            <template v-else>
              <div class="res-banner" :class="result.ok ? 'res-ok' : 'res-err'">
                <div style="display: flex; align-items: center; gap: 8px; min-width: 0">
                  <CheckCircle2 v-if="result.ok" :size="17" style="flex-shrink: 0" />
                  <AlertTriangle v-else :size="17" style="flex-shrink: 0" />
                  <strong>HTTP {{ result.httpStatus }}</strong>
                  <span class="mono" style="font-size: 12px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap">{{ result.endpointId }} ({{ result.providerId }})</span>
                </div>
                <div class="res-metrics num">
                  <span>{{ tr('首响') }} <strong>{{ result.ttftMs == null || result.ttftMs < 0 ? tr('未知') : `${result.ttftMs}ms` }}</strong></span>
                  <span>{{ tr('总耗时') }} <strong>{{ result.durationMs == null || result.durationMs < 0 ? tr('未知') : `${result.durationMs}ms` }}</strong></span>
                  <button class="btn btn-sm" type="button" @click="copyText(result.requestId, 'Request ID')">
                    <Copy :size="12" />
                    <span class="mono">{{ result.requestId }}</span>
                  </button>
                  <button class="btn btn-sm btn-primary" type="button" @click="emit('inspect-trace', result.traceId || result.requestId, { teamId: result.teamId, model: result.publicModel || resultModel })">
                    <Activity :size="12" />
                    <span>{{ tr('查看全链路 Trace') }}</span>
                  </button>
                </div>
              </div>

              <div v-if="!result.ok" class="alert alert-warn" style="display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap">
                <div>
                  <div v-if="result.errorField" style="font-weight: 600">{{ tr('首个报错字段') }} <span class="mono">{{ result.errorField }}</span></div>
                  <div v-if="result.suggestion" style="font-size: 12px; margin-top: 2px">{{ result.suggestion.desc }}</div>
                  <div v-if="canRetry" style="font-size: 12px; margin-top: 2px">
                    {{ tr('重测仅使用已保存的规则，不会修改接入点配置。') }}<span v-if="adminSession.mode !== 'demo'">{{ tr('再次调用可能产生费用。') }}</span>
                  </div>
                  <div v-else>{{ tr('可在「模型与渠道」中调整兼容规则。') }}</div>
                </div>
                <div style="display: flex; gap: 6px; flex-wrap: wrap">
                  <button v-if="canRetry" class="btn btn-sm btn-primary" type="button" :disabled="running" @click="retryWithSavedRules">
                    <Wrench :size="13" />
                    <span>{{ tr('使用已保存规则重测') }}</span>
                  </button>
                  <button class="btn btn-sm" type="button" @click="emit('navigate', 'catalog', { requestId: result.traceId || result.requestId, model: result.publicModel || resultModel, endpointId: result.endpointId })">{{ tr('前往模型与渠道') }}</button>
                  <button class="btn btn-sm" type="button" @click="emit('navigate', 'outbound')">{{ tr('去出站策略') }}</button>
                </div>
              </div>

              <div v-if="result.transforms && result.transforms.length" class="alert alert-info">
                <span><strong>{{ tr('模拟处理的字段') }}</strong> {{ result.transforms.join(' · ') }}</span>
              </div>

              <div v-if="result.usage" class="usage-strip num">
                <div><span class="u-k">{{ tr('输入 Token') }}</span><strong>{{ result.usage.promptTokens }}</strong></div>
                <div><span class="u-k">{{ tr('缓存命中') }}</span><strong>{{ result.usage.cachedTokens }}</strong></div>
                <div><span class="u-k">{{ tr('输出 Token') }}</span><strong>{{ result.usage.completionTokens }}</strong></div>
                <div><span class="u-k">{{ tr('估算成本') }}</span><strong>{{ result.usage.estCost }}</strong></div>
              </div>

              <div class="ops-code-wrap">
                <div class="ops-code-label">
                  {{ result.ok ? tr('模型返回摘要') : tr('上游原生报错正文') }}
                </div>
                <pre class="code-block ops-code-fill">{{ result.bodyText }}</pre>
              </div>
            </template>
          </template>

          <template v-else-if="resultTab === 'payload'">
            <div v-if="result?.outboundBody" class="sub">{{ tr('上次调用实际发往上游的请求体，由网关返回。') }}</div>
            <div v-else class="sub">{{ tr('暂无实际出站报文。下方预览调试台将提交给网关的原始参数。') }}</div>
            <pre class="code-block ops-code-fill">{{ JSON.stringify(result?.outboundBody ?? diagnosticRequest, null, 2) }}</pre>
          </template>

          <template v-else>
            <div class="sub">
              {{ tr('Protocol 每次外发都会重建干净的出站 Header，彻底隔离内部网关头与客户端原始凭据：') }}
            </div>
            <pre class="code-block ops-code-fill">{{ JSON.stringify(result?.outboundHeaders ?? outboundHeadersPreview, null, 2) }}</pre>
          </template>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.ops-pg-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 16px;
  align-items: stretch;
  height: clamp(580px, calc(100dvh - 166px), 760px);
}
.ops-pg-panel {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  min-width: 0;
  overflow: hidden;
}
.ops-pg-head {
  min-height: 54px;
  padding: 10px 16px;
  flex-shrink: 0;
  flex-wrap: wrap;
  gap: 8px;
}
.ops-pg-title {
  margin: 0;
  font-size: 14px;
  font-weight: 650;
  white-space: nowrap;
  flex-shrink: 0;
}
.ops-pg-tabs {
  margin: 0;
  flex-shrink: 1;
  flex-wrap: wrap;
}
.ops-pg-tabs .tab-btn {
  padding: 0 10px;
  font-size: 12px;
}
.ops-pg-body {
  flex: 1;
  min-height: 0;
  padding: 14px 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}
.ops-pg-footer {
  flex-shrink: 0;
  padding: 11px 16px;
  border-top: 1px solid var(--border-subtle);
  background: var(--surface-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.ops-target-summary { display: grid; min-width: 0; flex: 1 1 140px; gap: 3px; }
.ops-footer-target {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.form-grid-2 {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 10px 12px;
  align-items: start;
}
.field-span-2 {
  grid-column: 1 / -1;
}
.ep-label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  min-width: 0;
}
.ep-provider-tag {
  font-size: 11px;
  color: var(--text-muted);
  max-width: 135px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.single-select {
  width: 100%;
  min-width: 0;
  height: 34px;
  padding-right: 34px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.compat-box {
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  border-radius: 10px;
  padding: 11px 12px;
}
.compat-box-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 9px;
}
.quirk-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 8px;
}
.quirk-item {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  min-width: 0;
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--surface);
  cursor: pointer;
  transition: border-color 150ms var(--ease-apple), background-color 150ms var(--ease-apple);
}
.quirk-code {
  font-size: 11px;
  font-weight: 600;
  color: var(--text);
  overflow-wrap: anywhere;
  line-height: 1.35;
}
.quirk-desc {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-top: 2px;
  line-height: 1.4;
}
.quirk-item.checked {
  border-color: rgba(0, 113, 227, 0.45);
  background: rgba(0, 113, 227, 0.04);
}
.quirk-item input {
  margin-top: 2px;
  flex-shrink: 0;
}
.compat-toggle-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 9px 12px;
  border-radius: 9px;
  border: 1px solid var(--border);
  background: var(--surface);
  flex-wrap: wrap;
}
.inline-check {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  color: var(--text-secondary);
  cursor: pointer;
}
.sse-toggle {
  white-space: nowrap;
  flex-shrink: 0;
}
.ops-prompt-field {
  flex: 1 0 auto;
  display: flex;
  flex-direction: column;
}
.ops-prompt-textarea {
  width: 100%;
  field-sizing: content;
  height: auto;
  min-height: 68px;
  max-height: 144px;
  line-height: 1.5;
  resize: none;
  overflow-y: auto;
  overscroll-behavior: contain;
}
.empty-panel {
  flex: 1;
  min-height: 0;
  padding: 36px 20px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  border: 1px dashed var(--border);
  border-radius: 10px;
  background: var(--surface-subtle);
}
.ops-code-wrap {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}
.ops-code-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
  margin-bottom: 6px;
  flex-shrink: 0;
}
.ops-code-fill {
  flex: 1;
  min-height: 160px;
  overflow: auto;
  overscroll-behavior: contain;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.res-banner {
  flex-shrink: 0;
  padding: 11px 13px;
  border-radius: 10px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  border: 1px solid transparent;
}
.res-ok {
  background: rgba(52, 199, 89, 0.1);
  border-color: rgba(52, 199, 89, 0.28);
  color: #166534;
}
.res-err {
  background: rgba(255, 59, 48, 0.08);
  border-color: rgba(255, 59, 48, 0.28);
  color: #b91c1c;
}
.res-metrics {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  flex-wrap: wrap;
}
.usage-strip {
  flex-shrink: 0;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  border-radius: 9px;
  padding: 10px 12px;
}
.usage-strip > div {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.u-k {
  font-size: 11px;
  color: var(--text-muted);
}
@media (max-width: 1080px) {
  .ops-pg-grid { grid-template-columns: 1fr; height: auto; }
  .ops-pg-panel { height: auto; }
  .form-grid-2, .quirk-grid { grid-template-columns: 1fr; }
}
</style>
