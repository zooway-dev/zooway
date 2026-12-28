<script setup>
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import RewriteEditor from '../components/outbound/RewriteEditor.vue'
import { effectiveRewriteCount, managedReservedHeaders, rewriteChanged, rewriteDraft, rewritePatch } from '../components/outbound/rewrite.js'
import { locale, tr } from '../i18n/index.js'
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import {
  Check,
  Clock,
  Copy,
  FileCode2,
  Globe,
  KeyRound,
  Lock,
  Pencil,
  Plus,
  RefreshCw,
  Save,
  Search,
  ShieldAlert,
  ShieldCheck,
  Trash2,
  X,
} from 'lucide-vue-next'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import { adminSession, controlApi } from '../api/client.js'
import { ElTable, ElTableColumn, ElButton, ElAlert, ElCheckbox, ElDisclosure, ElInput, ElOption, ElSelect, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['toast'])

const OUTBOUND_TABS = ['endpoints', 'providers', 'isolation', 'export']
const resolveOutboundTab = raw => OUTBOUND_TABS.includes(raw) ? raw : 'endpoints'
const tab = ref(resolveOutboundTab(props.initialFilter?.tab)) // 'endpoints' | 'providers' | 'isolation' | 'export'
watch(() => props.initialFilter?.tab, next => { tab.value = resolveOutboundTab(next) })
const outboundPageMeta = computed(() => ({
  endpoints: {
    title: tr('接入点出站配置'),
    subtitle: tr('查看与覆盖供应商默认的对话改写、代理及请求头，核对用量格式。'),
  },
  providers: {
    title: tr('供应商出站默认'),
    subtitle: tr('设置对话改写、代理及请求头。未单独配置的接入模型将沿用供应商默认值。'),
  },
  isolation: {
    title: tr('双向信息隔离策略'),
    subtitle: tr('配置发往上游前的默认 User-Agent、洁净请求头重建以及返回给客户端的错误与头信息脱敏规则。'),
  },
  export: {
    title: tr('出站配置导出'),
    subtitle: tr('导出供应商和接入模型的静态出站配置片段，供离线核对。'),
  },
}[tab.value]))
const loading = ref(false)
const providers = ref([])
const endpoints = ref([])
const epPage = ref(1)
const epPageSize = ref(10)
const epQuery = ref('')
const provPage = ref(1)
const provPageSize = ref(10)
const securitySupported = ref(true)
const copiedExport = ref(false)

const managedSet = new Set(managedReservedHeaders)

const usageFormatOptions = [
  { value: '', get label() { return tr('缺省（跟随协议名）') } },
  { value: 'openai', label: 'openai' },
  { value: 'openai-chat', label: 'openai-chat' },
  { value: 'openai-responses', label: 'openai-responses' },
  { value: 'anthropic', label: 'anthropic' },
  { value: 'deepseek', label: 'deepseek' },
  { value: 'gemini', label: 'gemini' },
  { value: 'kimi', label: 'kimi' },
  { value: 'bailian', label: 'bailian' },
  { value: 'ark', label: 'ark' },
  { value: 'bedrock', label: 'bedrock' },
  { value: 'cohere', label: 'cohere' },
  { value: 'openai-embeddings', label: 'openai-embeddings' },
  { value: 'openai-audio', label: 'openai-audio' },
  { value: 'passthrough', label: 'passthrough' },
]

const forbiddenCauses = [
  { value: 'CREDENTIAL', get label() { return tr('CREDENTIAL（凭据失效/吊销）') } },
  { value: 'BILLING', get label() { return tr('BILLING（上游欠费/余额不足）') } },
  { value: 'PERMISSION', get label() { return tr('PERMISSION（无模型/接口权限）') } },
  { value: 'CONTENT', get label() { return tr('CONTENT（内容审核拒绝）') } },
  { value: 'UNKNOWN_FORBIDDEN', get label() { return tr('UNKNOWN_FORBIDDEN（未分类 403）') } },
]

const security = reactive({
  defaultUserAgent: 'ai-gateway-enterprise/1.0',
  rebuildCleanHeaders: true,
  stripInternalBusinessHeaders: true,
  passthroughAnthropicBeta: true,
  rewriteResponseModelToPublic: true,
  hideProviderInErrors: true,
  extraBlockedText: '',
})

const editorDialog = ref(null)
const editorKind = ref('endpoints') // 'providers' | 'endpoints'
const editorTargetId = ref('')
const editorProviderId = ref('')
const editorError = ref('')
const saving = ref(false)
const opening = ref(false)
const discard = ref(false)
const keepEditing = ref(null)
const rewriteEditor = ref(null)
const draft = ref(null)
const checkRules = ref(false)
const editorProvider = ref(null)
let revision
let editorVersion = 0

const editorForm = reactive({
  proxyMode: 'inherit', // 'inherit' | 'direct' | 'http' | 'socks5'
  proxyHost: '',
  proxyPort: '',
  proxyUsernameEnv: '',
  proxyPasswordEnv: '',
  usageFormat: '',
  headerRows: [], // { name, kind: 'fixed' | 'env' | 'generator', value }
  forbiddenRules: [], // { cause, code, messagePrefix }
})
const initialForm = ref({})
const dirty = computed(() => rewriteChanged(draft.value) || JSON.stringify(initialForm.value) !== JSON.stringify(editorForm))
const changed = key => JSON.stringify(initialForm.value[key]) !== JSON.stringify(editorForm[key])

const providerById = computed(() => {
  const map = new Map()
  for (const p of providers.value) map.set(p.id, p)
  return map
})

const filteredEndpoints = computed(() => {
  const q = epQuery.value.trim().toLowerCase()
  if (!q) return endpoints.value
  return endpoints.value.filter(ep => {
    const px = effectiveProxyForEndpoint(ep)
    return [ep.id, ep.providerId, ep.apiKeyEnv, px?.host, px?.type].some(v => String(v || '').toLowerCase().includes(q))
  })
})
watch(epQuery, () => { epPage.value = 1 })

const pagedEndpoints = computed(() =>
  filteredEndpoints.value.slice((epPage.value - 1) * epPageSize.value, epPage.value * epPageSize.value),
)
const pagedProviders = computed(() =>
  providers.value.slice((provPage.value - 1) * provPageSize.value, provPage.value * provPageSize.value),
)

function effectiveProxyForEndpoint(ep) {
  const prov = providerById.value.get(ep.providerId)
  if (ep.proxy && ep.proxy.type) {
    return { ...ep.proxy, source: 'override' }
  }
  if (prov?.proxy && prov.proxy.type && prov.proxy.type !== 'direct') {
    return { ...prov.proxy, source: 'inherited' }
  }
  return { type: 'direct', host: '', port: null, source: 'default' }
}

function effectiveHeadersForEndpoint(ep) {
  const prov = providerById.value.get(ep.providerId)
  const merged = new Map() // lowercase -> { name, display, kind, source }

  const putAll = (fixedMap, genMap, source) => {
    for (const [k, v] of Object.entries(fixedMap || {})) {
      const isEnv = String(v).startsWith('${') && String(v).endsWith('}')
      merged.set(k.toLowerCase(), { name: k, display: String(v), kind: isEnv ? 'env' : 'fixed', source })
    }
    for (const [k, g] of Object.entries(genMap || {})) {
      merged.set(k.toLowerCase(), { name: k, display: g, kind: 'generator', source })
    }
  }

  putAll(prov?.upstreamHeaders, prov?.upstreamHeaderGenerators, 'inherited')
  putAll(ep.upstreamHeaders, ep.upstreamHeaderGenerators, 'override')
  return Array.from(merged.values())
}

function headersListForProvider(prov) {
  const list = []
  for (const [k, v] of Object.entries(prov.upstreamHeaders || {})) {
    const isEnv = String(v).startsWith('${') && String(v).endsWith('}')
    list.push({ name: k, display: String(v), kind: isEnv ? 'env' : 'fixed', source: 'default' })
  }
  for (const [k, g] of Object.entries(prov.upstreamHeaderGenerators || {})) {
    list.push({ name: k, display: g, kind: 'generator', source: 'default' })
  }
  return list
}

function proxyLabel(p) {
  if (!p || !p.type || p.type === 'direct') return tr('直连 (direct)')
  const auth = p.usernameEnv ? tr(' · 环境变量鉴权') : ''
  return `${p.type.toUpperCase()} ${p.host}:${p.port}${auth}`
}

function mapToHeaderRows(fixedMap, genMap) {
  const rows = []
  for (const [name, value] of Object.entries(fixedMap || {})) {
    const str = String(value)
    if (str.startsWith('${') && str.endsWith('}')) {
      rows.push({ name, kind: 'env', value: str.slice(2, -1) })
    } else {
      rows.push({ name, kind: 'fixed', value: str })
    }
  }
  for (const [name, gen] of Object.entries(genMap || {})) {
    rows.push({ name, kind: 'generator', value: gen })
  }
  return rows
}

async function openEditor(kind, row) {
  const version = ++editorVersion
  opening.value = true
  try {
    // Preview and save the same snapshot. List rows do not carry a revision.
    const [item, provider] = await Promise.all([
      controlApi.catalogDetail(kind, row.id),
      kind === 'endpoints' ? controlApi.catalogDetail('providers', row.providerId) : null,
    ])
    if (version !== editorVersion) return
    if (!item || kind === 'endpoints' && (!provider || item.providerId !== provider.id || item.catalogRevision !== provider.catalogRevision)) {
      emit('toast', tr('配置已变化，请刷新后重新确认。'), 'warn')
      return
    }
    revision = item.catalogRevision
    editorProvider.value = provider ?? item
    draft.value = rewriteDraft(item, provider)
    discard.value = checkRules.value = false
    fillEditor(kind, item)
  } catch (error) {
    if (version === editorVersion) emit('toast', error.message, 'warn')
  } finally {
    if (version === editorVersion) opening.value = false
  }
}

function fillEditor(kind, item) {
  editorKind.value = kind
  editorTargetId.value = item.id
  editorProviderId.value = kind === 'endpoints' ? item.providerId : item.id
  editorError.value = ''

  if (kind === 'providers') {
    const px = item.proxy || { type: 'direct' }
    editorForm.proxyMode = px.type || 'direct'
    editorForm.proxyHost = px.host || ''
    editorForm.proxyPort = px.port != null ? String(px.port) : ''
    editorForm.proxyUsernameEnv = px.usernameEnv || ''
    editorForm.proxyPasswordEnv = px.passwordEnv || ''
    editorForm.usageFormat = ''
  } else {
    if (item.proxy && item.proxy.type) {
      editorForm.proxyMode = item.proxy.type
      editorForm.proxyHost = item.proxy.host || ''
      editorForm.proxyPort = item.proxy.port != null ? String(item.proxy.port) : ''
      editorForm.proxyUsernameEnv = item.proxy.usernameEnv || ''
      editorForm.proxyPasswordEnv = item.proxy.passwordEnv || ''
    } else {
      editorForm.proxyMode = 'inherit'
      editorForm.proxyHost = ''
      editorForm.proxyPort = ''
      editorForm.proxyUsernameEnv = ''
      editorForm.proxyPasswordEnv = ''
    }
    editorForm.usageFormat = item.usageFormat || ''
  }
  editorForm.headerRows = mapToHeaderRows(item.upstreamHeaders, item.upstreamHeaderGenerators)
  editorForm.forbiddenRules = (item.forbiddenRules || []).map(r => ({
    cause: r.cause || 'UNKNOWN_FORBIDDEN',
    code: r.code || '',
    messagePrefix: r.messagePrefix || '',
  }))
  initialForm.value = JSON.parse(JSON.stringify(editorForm))
  editorDialog.value?.showModal()
}

function closeEditor() {
  if (saving.value) return
  if (discard.value) discard.value = false
  else if (dirty.value) {
    discard.value = true
    nextTick(() => keepEditing.value?.$el?.focus())
  } else editorDialog.value?.close()
}

const inheritedHeadersForEditor = computed(() => {
  if (editorKind.value !== 'endpoints') return []
  const prov = editorProvider.value
  return prov ? headersListForProvider(prov) : []
})

const liveEffectiveHeadersPreview = computed(() => {
  const merged = new Map()
  if (editorKind.value === 'endpoints') {
    for (const h of inheritedHeadersForEditor.value) {
      merged.set(h.name.toLowerCase(), { ...h, source: 'inherited' })
    }
  }
  for (const r of editorForm.headerRows) {
    const k = r.name.trim()
    if (!k) continue
    const val = r.kind === 'env' ? `\${${r.value.trim() || 'ENV_NAME'}}` : r.value.trim()
    merged.set(k.toLowerCase(), {
      name: k,
      display: val || '—',
      kind: r.kind,
      source: editorKind.value === 'endpoints' ? 'override' : 'default',
    })
  }
  return Array.from(merged.values())
})

function extraBlockedSet() {
  return new Set(
    security.extraBlockedText
      .split(',')
      .map(s => s.trim().toLowerCase())
      .filter(Boolean),
  )
}

const rewriteResult = computed(() => {
  const blocked = extraBlockedSet()
  for (const header of liveEffectiveHeadersPreview.value) blocked.add(header.name.toLowerCase())
  const auth = editorProvider.value?.providerAuth?.header
  if (auth) blocked.add(auth.toLowerCase())
  return rewritePatch(draft.value, blocked)
})

function headerValidationError(name) {
  const clean = name.trim().toLowerCase()
  if (!clean) return ''
  if (managedSet.has(clean) || clean.startsWith('x-gateway-rewrite-')) return tr('受协议引擎托管的保留头，禁止手工覆盖')
  if (extraBlockedSet().has(clean)) return tr('已命中企业出站禁止头黑名单')
  if (editorProviderId.value === 'volcengine-ark-beijing' && clean === 'ark-beta-systemone-api') {
    return tr('方舟系统保留头，由协议适配器自动注入')
  }
  return ''
}

async function saveOutboundEdit() {
  if (saving.value || discard.value || !dirty.value) return
  editorError.value = ''
  checkRules.value = true
  if (rewriteResult.value.issue) {
    await nextTick()
    rewriteEditor.value?.focusIssue()
    return
  }
  const patch = { ...rewriteResult.value }
  const upstreamHeaders = {}
  const upstreamHeaderGenerators = {}
  const seen = new Set()

  for (const row of changed('headerRows') ? editorForm.headerRows : []) {
    const name = row.name.trim()
    const val = row.value.trim()
    if (!name && !val) continue
    if (!name) { editorError.value = tr('请填写请求头名称'); return }
    const err = headerValidationError(name)
    if (err) { editorError.value = tr('{0}：{1}', name, err); return }
    const lower = name.toLowerCase()
    if (seen.has(lower)) { editorError.value = tr('同一层存在重复的请求头名（忽略大小写）：{0}', name); return }
    seen.add(lower)
    if (!val) { editorError.value = tr('请填写请求头 {0} 的值或环境变量名', name); return }

    if (row.kind === 'generator') upstreamHeaderGenerators[name] = val
    else if (row.kind === 'env') upstreamHeaders[name] = `\${${val}}`
    else upstreamHeaders[name] = val
  }

  if (changed('headerRows')) Object.assign(patch, { upstreamHeaders, upstreamHeaderGenerators })
  if (['proxyMode', 'proxyHost', 'proxyPort', 'proxyUsernameEnv', 'proxyPasswordEnv'].some(changed)) {
    const mode = editorForm.proxyMode
    if (mode === 'direct' || mode === 'inherit') {
      patch.proxy = { type: mode }
    } else {
      if (!editorForm.proxyHost.trim() || !Number(editorForm.proxyPort)) {
        editorError.value = tr('启用 HTTP / SOCKS5 代理时须填写有效主机与端口')
        return
      }
      patch.proxy = {
        type: mode,
        host: editorForm.proxyHost.trim(),
        port: Number(editorForm.proxyPort),
        usernameEnv: editorForm.proxyUsernameEnv.trim(),
        passwordEnv: editorForm.proxyPasswordEnv.trim(),
      }
    }
  }

  if (changed('forbiddenRules')) patch.forbiddenRules = editorForm.forbiddenRules
    .filter(r => r && r.cause)
    .map(r => {
      const rule = { cause: r.cause }
      if (String(r.code || '').trim()) rule.code = String(r.code).trim()
      if (String(r.messagePrefix || '').trim()) rule.messagePrefix = String(r.messagePrefix).trim()
      return rule
    })

  if (changed('usageFormat')) patch.usageFormat = editorForm.usageFormat.trim()

  saving.value = true
  try {
    const res = await controlApi.saveOutboundTarget(editorKind.value, editorTargetId.value, patch, revision)
    if (!res.supported) {
      editorError.value = tr('未找到此配置或当前服务不支持保存，修改仍保留。')
      return
    }
    editorDialog.value?.close()
    await loadAll()
    emit('toast', tr('出站配置已保存'))
  } catch (e) {
    editorError.value = e.message
  } finally {
    saving.value = false
  }
}

async function saveSecurityPolicy() {
  try {
    const extraBlockedUpstreamHeaders = security.extraBlockedText
      .split(',')
      .map(s => s.trim())
      .filter(Boolean)
    await controlApi.saveOutboundSecurity({
      defaultUserAgent: security.defaultUserAgent.trim(),
      rebuildCleanHeaders: security.rebuildCleanHeaders,
      stripInternalBusinessHeaders: security.stripInternalBusinessHeaders,
      passthroughAnthropicBeta: security.passthroughAnthropicBeta,
      rewriteResponseModelToPublic: security.rewriteResponseModelToPublic,
      hideProviderInErrors: security.hideProviderInErrors,
      extraBlockedUpstreamHeaders,
    })
    emit('toast', tr('企业出站与信息隔离策略已保存'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

const exportedProperties = computed(() => {
  const lines = [
    tr('# 由 Zooway 运营后台自动生成的 Protocol 出站配置片段'),
    tr('# 可直接合并到 protocol.properties；敏感值均通过 ${ENV_NAME} 环境变量引用'),
    '',
  ]
  providers.value.forEach((p, pIdx) => {
    const pEndpoints = endpoints.value.filter(e => e.providerId === p.id)
    const hasProvCfg = (p.proxy && p.proxy.type && p.proxy.type !== 'direct') ||
      Object.keys(p.upstreamHeaders || {}).length > 0 ||
      Object.keys(p.upstreamHeaderGenerators || {}).length > 0
    const hasEpCfg = pEndpoints.some(e =>
      (e.proxy && e.proxy.type) ||
      Object.keys(e.upstreamHeaders || {}).length > 0 ||
      Object.keys(e.upstreamHeaderGenerators || {}).length > 0 ||
      e.usageFormat)

    if (!hasProvCfg && !hasEpCfg) return
    lines.push(`# --- Provider: ${p.id} (${p.name}) ---`)
    lines.push(`protocol.providers[${pIdx}].id=${p.id}`)
    if (p.proxy && p.proxy.type && p.proxy.type !== 'direct') {
      lines.push(`protocol.providers[${pIdx}].proxy.type=${p.proxy.type}`)
      lines.push(`protocol.providers[${pIdx}].proxy.host=${p.proxy.host}`)
      lines.push(`protocol.providers[${pIdx}].proxy.port=${p.proxy.port}`)
      if (p.proxy.usernameEnv) lines.push(`protocol.providers[${pIdx}].proxy.username-env=${p.proxy.usernameEnv}`)
      if (p.proxy.passwordEnv) lines.push(`protocol.providers[${pIdx}].proxy.password-env=${p.proxy.passwordEnv}`)
    }
    for (const [k, v] of Object.entries(p.upstreamHeaders || {})) {
      lines.push(`protocol.providers[${pIdx}].upstream-headers[${k}]=${v}`)
    }
    for (const [k, g] of Object.entries(p.upstreamHeaderGenerators || {})) {
      lines.push(`protocol.providers[${pIdx}].upstream-header-generators[${k}]=${g}`)
    }
    pEndpoints.forEach((ep, eIdx) => {
      const epCustom = (ep.proxy && ep.proxy.type) ||
        Object.keys(ep.upstreamHeaders || {}).length > 0 ||
        Object.keys(ep.upstreamHeaderGenerators || {}).length > 0 ||
        ep.usageFormat
      if (!epCustom) return
      lines.push(`protocol.providers[${pIdx}].endpoints[${eIdx}].id=${ep.id}`)
      if (ep.usageFormat) lines.push(`protocol.providers[${pIdx}].endpoints[${eIdx}].usage-format=${ep.usageFormat}`)
      if (ep.proxy && ep.proxy.type) {
        lines.push(`protocol.providers[${pIdx}].endpoints[${eIdx}].proxy.type=${ep.proxy.type}`)
        if (ep.proxy.type !== 'direct') {
          lines.push(`protocol.providers[${pIdx}].endpoints[${eIdx}].proxy.host=${ep.proxy.host}`)
          lines.push(`protocol.providers[${pIdx}].endpoints[${eIdx}].proxy.port=${ep.proxy.port}`)
          if (ep.proxy.usernameEnv) lines.push(`protocol.providers[${pIdx}].endpoints[${eIdx}].proxy.username-env=${ep.proxy.usernameEnv}`)
          if (ep.proxy.passwordEnv) lines.push(`protocol.providers[${pIdx}].endpoints[${eIdx}].proxy.password-env=${ep.proxy.passwordEnv}`)
        }
      }
      for (const [k, v] of Object.entries(ep.upstreamHeaders || {})) {
        lines.push(`protocol.providers[${pIdx}].endpoints[${eIdx}].upstream-headers[${k}]=${v}`)
      }
      for (const [k, g] of Object.entries(ep.upstreamHeaderGenerators || {})) {
        lines.push(`protocol.providers[${pIdx}].endpoints[${eIdx}].upstream-header-generators[${k}]=${g}`)
      }
    })
    lines.push('')
  })
  return lines.join('\n')
})

async function copyExport() {
  try {
    await navigator.clipboard.writeText(exportedProperties.value)
    copiedExport.value = true
    emit('toast', tr('Protocol 出站配置片段已复制'))
    setTimeout(() => { copiedExport.value = false }, 1600)
  } catch {
    emit('toast', tr('复制失败'), 'warn')
  }
}

let providerLoad = 0
async function loadProviders() {
  const version = ++providerLoad
  const rows = await controlApi.listCatalog('providers').catch(() => [])
  if (version === providerLoad) providers.value = rows || []
}

async function loadAll() {
  loading.value = true
  try {
    const [, eps, sec] = await Promise.all([
      loadProviders(),
      controlApi.listCatalog('endpoints').catch(() => []),
      controlApi.getOutboundSecurity().catch(() => ({ supported: false, data: null })),
    ])
    endpoints.value = eps || []
    securitySupported.value = sec.supported
    if (sec.data) {
      security.defaultUserAgent = sec.data.defaultUserAgent || ''
      security.rebuildCleanHeaders = Boolean(sec.data.rebuildCleanHeaders)
      security.stripInternalBusinessHeaders = Boolean(sec.data.stripInternalBusinessHeaders)
      security.passthroughAnthropicBeta = Boolean(sec.data.passthroughAnthropicBeta)
      security.rewriteResponseModelToPublic = Boolean(sec.data.rewriteResponseModelToPublic)
      security.hideProviderInErrors = Boolean(sec.data.hideProviderInErrors)
      security.extraBlockedText = (sec.data.extraBlockedUpstreamHeaders || []).join(', ')
    }
  } finally {
    loading.value = false
  }
}

onMounted(loadAll)
watch(() => adminSession.mode, loadAll)
watch([tab, () => adminSession.mode, () => adminSession.userId], () => {
  editorVersion++
  opening.value = false
  editorDialog.value?.close()
})
// Language changes must not replace unsaved security settings.
watch(locale, loadProviders)
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ outboundPageMeta.title }}</h1>
        <p>{{ outboundPageMeta.subtitle }}</p>
      </div>
      <div class="u-flex u-gap-3">
        <ElButton class="btn" @click="loadAll" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>
    </div>

    <!-- Tab 1: Endpoint Effective Outbound Overview -->
    <div v-if="tab === 'endpoints'" class="card">
      <div class="card-header">
        <div><h2>{{ tr('接入点出站配置') }}</h2><div class="sub">{{ tr('接入点自定义值优先，未设置的项继承供应商默认值。') }}</div></div>
      </div>
      <div class="filter-bar table-filters">
        <ElInput v-model="epQuery" clearable :placeholder="tr('按接入点 / 供应商 / 代理筛选…')" :aria-label="tr('按接入点 / 供应商 / 代理筛选…')">
          <template #prefix><Search :size="13" aria-hidden="true" /></template>
        </ElInput>
      </div>
      <div class="table-wrap filtered-table">
        <ElTable class="zw-table outbound-table" table-layout="auto" :data="pagedEndpoints" row-key="id"
          :empty-text="tr('暂无接入模型记录。')">
          <ElTableColumn :label="tr('接入点 / 供应商')">
            <template #default="{ row: ep }">
              <div class="u-nowrap">
                <div class="mono u-semibold">{{ ep.id }}</div>
                <div class="mono u-caption">{{ ep.providerId }}</div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('最终出站代理')">
            <template #default="{ row: ep }">
              <div class="u-nowrap">
                <template v-if="effectiveProxyForEndpoint(ep).type && effectiveProxyForEndpoint(ep).type !== 'direct'">
                  <div class="u-actions u-gap-2">
                    <ElTag type="primary" effect="light" size="small" class="mono">{{ effectiveProxyForEndpoint(ep).type.toUpperCase() }}</ElTag>
                    <ElTag v-if="effectiveProxyForEndpoint(ep).source === 'override'" type="primary" effect="light" size="small">{{ tr('覆写') }}</ElTag>
                    <ElTag v-else-if="effectiveProxyForEndpoint(ep).source === 'inherited'" type="info" effect="light" size="small">{{ tr('继承') }}</ElTag>
                    <ElTag v-if="effectiveProxyForEndpoint(ep).usernameEnv" type="info" effect="light" size="small">{{ tr('鉴权') }}</ElTag>
                  </div>
                  <div class="mono u-caption u-mt-1">
                    {{ effectiveProxyForEndpoint(ep).host }}:{{ effectiveProxyForEndpoint(ep).port }}
                  </div>
                </template>
                <div v-else class="u-inline-row-group u-secondary">
                  <Globe :size="13" class="u-muted" />
                  <span class="mono">{{ tr('直连') }}</span>
                  <ElTag v-if="effectiveProxyForEndpoint(ep).source === 'override'" type="primary" effect="light" size="small">{{ tr('覆写') }}</ElTag>
                </div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('生效出站头与改写')">
            <template #default="{ row: ep }">
              <div v-if="effectiveHeadersForEndpoint(ep).length" class="hdr-list">
                <ElTooltip v-for="h in effectiveHeadersForEndpoint(ep)" :key="h.name" :content="`${h.name}: ${h.display}`">
                  <span class="hdr-chip mono" :class="h.source === 'override' ? 'hdr-override' : ''">
                    <Clock v-if="h.kind === 'generator'" :size="11" class="u-fixed" />
                    <KeyRound v-else-if="h.kind === 'env'" :size="11" class="u-fixed" />
                    <span class="u-ellipsis u-limit-w-field"><strong>{{ h.name }}</strong>: {{ h.display }}</span>
                    <span class="hdr-src">{{ h.source === 'override' ? tr('覆写') : tr('继承') }}</span>
                  </span>
                </ElTooltip>
              </div>
              <span v-if="effectiveRewriteCount(ep, providerById.get(ep.providerId))" class="u-caption u-accent">
                {{ tr('{0} 条改写', effectiveRewriteCount(ep, providerById.get(ep.providerId))) }}
              </span>
              <span v-else-if="!effectiveHeadersForEndpoint(ep).length" class="u-caption">{{ tr('仅协议标准头') }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('凭据 / 格式')">
            <template #default="{ row: ep }">
              <ElTooltip :content="ep.apiKeyEnv || tr('继承 provider')">
                <div class="mono u-ellipsis u-size-12">{{ ep.apiKeyEnv || tr('继承 provider') }}</div>
              </ElTooltip>
              <div v-if="ep.usageFormat" class="u-caption u-nowrap"><span class="mono">{{ ep.usageFormat }}</span></div>
            </template>
          </ElTableColumn>
          <ElTableColumn class-name="col-act" :label="tr('操作')">
            <template #default="{ row: ep }">
              <ElTooltip :content="tr('配置出站策略')">
                <ElButton class="btn btn-sm" :disabled="opening" @click="openEditor('endpoints', ep)">
                  <Pencil :size="13" :stroke-width="1.8" />
                  <span>{{ tr('配置') }}</span>
                </ElButton>
              </ElTooltip>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
      <PaginationBar v-model:page="epPage" v-model:page-size="epPageSize" :total="filteredEndpoints.length" />
    </div>

    <!-- Tab 2: Provider Default Outbound Templates -->
    <div v-else-if="tab === 'providers'" class="card">
      <div class="card-header">
        <div><h2>{{ tr('供应商出站默认值') }}</h2><div class="sub">{{ tr('同一供应商下未单独配置的接入点继承这些设置。') }}</div></div>
      </div>
      <div class="table-wrap">
        <ElTable class="zw-table outbound-table" table-layout="auto" :data="pagedProviders" row-key="id">
          <ElTableColumn :label="tr('供应商')">
            <template #default="{ row: p }">
              <div class="u-nowrap">
                <div class="u-semibold">{{ p.localized?.name ?? p.name }}</div>
                <div class="mono u-caption">{{ p.id }}</div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('默认出口代理')">
            <template #default="{ row: p }">
              <div class="mono u-nowrap">{{ proxyLabel(p.proxy) }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('默认出站头与改写')">
            <template #default="{ row: p }">
              <div v-if="headersListForProvider(p).length" class="hdr-list">
                <span v-for="h in headersListForProvider(p)" :key="h.name" class="hdr-chip mono">
                  <Clock v-if="h.kind === 'generator'" :size="11" />
                  <KeyRound v-else-if="h.kind === 'env'" :size="11" />
                  <strong>{{ h.name }}</strong>: {{ h.display }}
                </span>
              </div>
              <span v-if="effectiveRewriteCount(p)" class="u-caption u-accent">{{ tr('{0} 条改写', effectiveRewriteCount(p)) }}</span>
              <span v-else-if="!headersListForProvider(p).length" class="u-caption">{{ tr('无自定义头') }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn class-name="col-act" :label="tr('操作')">
            <template #default="{ row: p }">
              <ElButton class="btn btn-sm" :disabled="opening" @click="openEditor('providers', p)">
                <Pencil :size="13" :stroke-width="1.8" />
                <span>{{ tr('编辑默认模板') }}</span>
              </ElButton>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
      <PaginationBar v-model:page="provPage" v-model:page-size="provPageSize" :total="providers.length" />
    </div>

    <!-- Tab 3: Enterprise Bi-directional Information Isolation Policy -->
    <div v-else-if="tab === 'isolation'" class="iso-grid">
      <form class="card" @submit.prevent="saveSecurityPolicy">
        <div class="card-header">
          <div><h2><ShieldCheck :size="15" class="u-accent" /> {{ tr('上游请求隔离') }}</h2><div class="sub">{{ tr('移除内部标识，避免把客户端指纹传给上游。') }}</div></div>
        </div>
        <div class="card-body form-stack u-row-gap-4">
          <div class="field">
            <label>{{ tr('默认脱敏 User-Agent') }}</label>
            <ElInput v-model="security.defaultUserAgent" class="mono" :placeholder="tr('如：{0}', 'ai-gateway-enterprise/1.0')" />
            <span class="field-focus-tip">{{ tr('未单独配置时覆盖底层 HTTP 客户端指纹') }}</span>
          </div>

          <ElCheckbox v-model="security.rebuildCleanHeaders" class="policy-toggle" disabled>
            <div class="policy-toggle-copy">
              <strong>{{ tr('重新构建上游 POST 请求头（始终启用）') }}</strong>
              <div class="hint">{{ tr('仅透传协议允许或按名称、受控前缀指定的请求头，拦截 Cookie、代理头与客户端 IP。') }}</div>
            </div>
          </ElCheckbox>

          <ElCheckbox v-model="security.stripInternalBusinessHeaders" class="policy-toggle" disabled>
            <div class="policy-toggle-copy">
              <strong>{{ tr('移除内部调度与业务标识头（始终启用）') }}</strong>
              <div class="hint">{{ tr('强制拦截') }} <code class="mono">X-Business-Id</code>{{ tr('、') }}<code class="mono">X-Request-Id</code>{{ tr('、') }}<code class="mono">X-Attempt-Id</code> {{ tr('与全部') }} <code class="mono">X-Gateway-*</code>{{ tr('，防止租户/业务池名称泄露给外部号池商。') }}</div>
            </div>
          </ElCheckbox>

          <ElCheckbox v-model="security.passthroughAnthropicBeta" class="policy-toggle">
            <div class="policy-toggle-copy">
              <strong>{{ tr('允许 Messages 协议透传调用方的') }} <code class="mono">anthropic-beta</code> {{ tr('头') }}</strong>
              <div class="hint">{{ tr('关闭后仅按通道级自定义头发送，避免客户端误传实验性特性标识触发上游号池拒绝。') }}</div>
            </div>
          </ElCheckbox>

          <div class="field">
            <label>{{ tr('敏感头黑名单') }}</label>
            <ElInput v-model="security.extraBlockedText" class="mono" :placeholder="tr('如：{0}', 'X-Internal-Tenant, X-Employee-Id')" />
            <span class="field-focus-tip">{{ tr('多个请求头用逗号分隔，禁止发往上游以防误配') }}</span>
          </div>

          <div>
            <ElButton class="btn btn-primary" native-type="submit">
              <Save :size="14" :stroke-width="1.8" />
              <span>{{ tr('保存隔离策略') }}</span>
            </ElButton>
          </div>
        </div>
      </form>

      <div class="u-stack u-gap-5">
        <section class="card">
          <div class="card-header">
            <div><h2><Lock :size="15" class="u-ok" /> {{ tr('客户响应隔离') }}</h2><div class="sub">{{ tr('隐藏上游渠道和账号信息。') }}</div></div>
          </div>
          <div class="card-body u-stack u-gap-4">
            <ElCheckbox v-model="security.rewriteResponseModelToPublic" class="policy-toggle" disabled>
              <div class="policy-toggle-copy">
                <strong>{{ tr('在 JSON 和 SSE 响应中还原公开模型名（始终启用）') }}</strong>
                <div class="hint">{{ tr('自动将上游返回的真实型号或方舟接入点 ID（如') }} <code class="mono">ep-xxxx</code>{{ tr('）校准为对外') }} <code class="mono">publicModel</code>{{ tr('，不暴露底层供应商与切换链路。') }}</div>
              </div>
            </ElCheckbox>

            <ElCheckbox v-model="security.hideProviderInErrors" class="policy-toggle">
              <div class="policy-toggle-copy">
                <strong>{{ tr('对客透传上游非 2xx 错误时脱敏供应商内部域名与账号片段') }}</strong>
                <div class="hint">{{ tr('默认保留上游状态码与') }} <code class="mono">Retry-After</code>{{ tr('，同时避免错误正文意外暴露中转站地址或号池节点名。') }}</div>
              </div>
            </ElCheckbox>
          </div>
        </section>

        <ElDisclosure class="reserved-details">
          <template #title>
            <span class="reserved-title">
              <ShieldAlert :size="15" class="u-warn" />
              <span>{{ tr('系统保留的请求头（{0}）', managedReservedHeaders.length) }}</span>
            </span>
          </template>
          <p class="u-after-row u-size-12 u-secondary">
            {{ tr('以下请求头由 Protocol 传输层与鉴权层独占维护，任何供应商或接入模型的自定义头若尝试覆盖将在配置校验与启动时直接拒绝：') }}
          </p>
          <div class="reserved-grid">
            <ElTag v-for="h in managedReservedHeaders" :key="h" type="info" effect="light" size="small" class="mono">{{ h }}</ElTag>
          </div>
        </ElDisclosure>
      </div>
    </div>

    <!-- Tab 4: Export Protocol Properties -->
    <div v-else class="card">
      <div class="card-header">
        <div>
          <h2>{{ tr('导出出站配置') }}</h2>
        </div>
        <ElButton class="btn btn-primary btn-sm" @click="copyExport">
          <Check v-if="copiedExport" :size="13" />
          <Copy v-else :size="13" />
          <span>{{ copiedExport ? tr('已复制') : tr('一键复制配置') }}</span>
        </ElButton>
      </div>
      <div class="card-body u-stack u-gap-4">
        <ElAlert type="info" :closable="false" show-icon>
          {{ tr('下方静态配置仅含代理、自定义请求头、时间生成器与用量格式。对话改写在出站编辑器中管理，不随此片段导出。') }}
        </ElAlert>
        <pre class="code-block"><code>{{ exportedProperties }}</code></pre>
      </div>
    </div>

    <EditorDialog ref="editorDialog" class="modal" drawer size="lg" aria-labelledby="outbound-editor-title"
      @cancel="closeEditor" @close="draft = null">
      <form class="modal-inner" @submit.prevent="saveOutboundEdit">
        <div class="modal-header">
          <div>
            <h3 id="outbound-editor-title">{{ tr('配置 {0} 出站策略', editorKind === 'providers' ? tr('供应商默认') : tr('接入模型覆盖')) }}</h3>
            <div class="mono u-muted u-mt-1">{{ editorTargetId }}</div>
          </div>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" :disabled="saving" @click="closeEditor">
            <X :size="16" :stroke-width="1.8" />
          </ElButton>
        </div>

        <div class="modal-body" :inert="saving || discard">
          <RewriteEditor v-if="draft" ref="rewriteEditor" :draft="draft" :issue="checkRules ? rewriteResult.issue : null" />
          <!-- Proxy Section -->
          <div class="sub-box">
            <div class="sub-box-title">{{ tr('出站代理') }}</div>
            <div :class="editorKind === 'endpoints' ? 'form-grid' : 'form-stack'">
              <div class="field">
                <label>{{ tr('代理模式') }}</label>
                <ElSelect
                  v-model="editorForm.proxyMode"
                  :teleported="false"
                  popper-class="zw-select-popper"
                  :aria-label="tr('代理模式')"
                >
                  <ElOption v-if="editorKind === 'endpoints'" value="inherit" :label="tr('沿用供应商默认代理')" />
                  <ElOption value="direct" :label="tr('直连 (direct)')" />
                  <ElOption value="http" :label="tr('HTTP CONNECT 代理 (http)')" />
                  <ElOption value="socks5" :label="tr('SOCKS5 代理 (socks5)')" />
                </ElSelect>
              </div>
              <div v-if="editorKind === 'endpoints'" class="field">
                <label>{{ tr('用量核算格式') }}</label>
                <ElSelect
                  v-model="editorForm.usageFormat"
                  class="mono"
                  :empty-values="[null, undefined]"
                  :placeholder="usageFormatOptions[0].label"
                  :teleported="false"
                  popper-class="zw-select-popper"
                  :aria-label="tr('用量核算格式')"
                >
                  <ElOption v-for="opt in usageFormatOptions" :key="opt.value" :value="opt.value" :label="opt.label" />
                </ElSelect>
                <span class="field-focus-tip">{{ tr('可选，留空时跟随协议名解析用量') }}</span>
              </div>
            </div>
            <div v-if="editorForm.proxyMode === 'http' || editorForm.proxyMode === 'socks5'" class="form-grid u-mt-4">
              <div class="field"><label>{{ tr('代理主机') }}</label><ElInput v-model="editorForm.proxyHost" class="mono" required :placeholder="tr('如：{0}', 'egress-proxy.corp.internal')" /></div>
              <div class="field"><label>{{ tr('代理端口') }}</label><ElInput v-model="editorForm.proxyPort" class="num" type="number" min="1" max="65535" required :placeholder="tr('如：{0}', tr('3128 或 1080'))" /></div>
              <div class="field"><label>{{ tr('账号环境变量名') }}</label><ElInput v-model="editorForm.proxyUsernameEnv" class="mono" :placeholder="tr('如：{0}', tr('PROXY_USER'))" /><span class="field-focus-tip">{{ tr('可选，仅存环境变量名，不落明文凭据') }}</span></div>
              <div class="field"><label>{{ tr('密码环境变量名') }}</label><ElInput v-model="editorForm.proxyPasswordEnv" class="mono" :placeholder="tr('如：{0}', 'PROXY_PASS')" /><span class="field-focus-tip">{{ tr('可选，仅存环境变量名，不落明文凭据') }}</span></div>
            </div>
          </div>

          <!-- 403 Forbidden Classification Rules -->
          <div class="sub-box">
            <div class="u-row u-between u-mb-3">
              <div class="sub-box-title u-m-0">{{ tr('上游 HTTP 403 分类规则') }}</div>
              <ElButton class="btn btn-sm" @click="editorForm.forbiddenRules.push({ cause: 'CREDENTIAL', code: '', messagePrefix: '' })">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('添加 403 规则') }}</span>
              </ElButton>
            </div>
            <div v-for="(rule, rIdx) in editorForm.forbiddenRules" :key="rIdx" class="hdr-editor-row u-mb-3">
              <ElSelect
                v-model="rule.cause"
                class="mono"
                :teleported="false"
                popper-class="zw-select-popper"
                :aria-label="tr('上游 HTTP 403 分类规则')"
              >
                <ElOption v-for="c in forbiddenCauses" :key="c.value" :value="c.value" :label="c.label" />
              </ElSelect>
              <ElInput v-model="rule.code" class="mono" :placeholder="tr('错误码，可选')" />
              <ElInput v-model="rule.messagePrefix" :placeholder="tr('消息前缀，可选')" />
              <ElButton class="btn btn-sm btn-danger btn-icon" :aria-label="tr('移除')" @click="editorForm.forbiddenRules.splice(rIdx, 1)">
                <Trash2 :size="13" :stroke-width="1.8" />
              </ElButton>
            </div>
            <div v-if="!editorForm.forbiddenRules.length" class="hint">{{ tr('未配置自定义 403 分类规则，按平台默认规则识别凭据、欠费与内容拒绝。') }}</div>
          </div>

          <!-- Custom Outbound Headers & Generators -->
          <div class="sub-box">
            <div class="u-row u-between u-mb-3">
              <div class="sub-box-title u-m-0">{{ tr('自定义出站请求头与动态时间生成器') }}</div>
              <ElButton class="btn btn-sm" @click="editorForm.headerRows.push({ name: '', kind: 'fixed', value: '' })">
                <Plus :size="13" :stroke-width="2" />
                <span>{{ tr('添加请求头') }}</span>
              </ElButton>
            </div>

            <div v-for="(row, idx) in editorForm.headerRows" :key="idx" class="hdr-editor-block">
              <div class="hdr-editor-row">
                <ElInput v-model="row.name" class="mono" :placeholder="tr('如 X-Partner-Token')" />
                <ElSelect
                  v-model="row.kind"
                  :teleported="false"
                  popper-class="zw-select-popper"
                  :aria-label="tr('自定义出站请求头与动态时间生成器')"
                  @change="val => { row.value = val === 'generator' ? 'unix-millis' : '' }"
                >
                  <ElOption value="fixed" :label="tr('固定文本值')" />
                  <ElOption value="env" :label="tr('环境变量 ${ENV}')" />
                  <ElOption value="generator" :label="tr('动态时间生成器')" />
                </ElSelect>
                <ElSelect
                  v-if="row.kind === 'generator'"
                  v-model="row.value"
                  class="mono"
                  :teleported="false"
                  popper-class="zw-select-popper"
                  :aria-label="tr('动态时间生成器')"
                >
                  <ElOption value="http-date" :label="tr('http-date（RFC 9110 GMT）')" />
                  <ElOption value="unix-seconds" :label="tr('unix-seconds（UTC 秒）')" />
                  <ElOption value="unix-millis" :label="tr('unix-millis（UTC 毫秒）')" />
                </ElSelect>
                <ElInput
                  v-else
                  v-model="row.value"
                  class="mono"
                  :placeholder="row.kind === 'env' ? tr('如 PARTNER_TOKEN') : tr('固定 Header 值')"
                />
                <ElButton class="btn btn-sm btn-danger btn-icon" :aria-label="tr('移除')" @click="editorForm.headerRows.splice(idx, 1)">
                  <Trash2 :size="13" :stroke-width="1.8" />
                </ElButton>
              </div>
              <div v-if="headerValidationError(row.name)" class="hdr-err">{{ headerValidationError(row.name) }}</div>
            </div>
            <div v-if="!editorForm.headerRows.length" class="hint">{{ tr('尚未添加本层自定义请求头。接入模型的同名头（忽略大小写）会自动覆盖 供应商默认值。') }}</div>
          </div>

          <!-- Effective Merged Preview -->
          <div class="sub-box u-surface">
            <div class="sub-box-title">{{ tr('自定义头与时间生成器预览') }}</div>
            <div class="sub">{{ tr('预览合并了供应商默认值与当前编辑内容，尚未保存。') }}</div>
            <div v-if="liveEffectiveHeadersPreview.length" class="hdr-list">
              <span
                v-for="h in liveEffectiveHeadersPreview"
                :key="h.name"
                class="hdr-chip mono"
                :class="h.source === 'override' ? 'hdr-override' : ''"
              >
                <strong>{{ h.name }}</strong>: {{ h.display }}
                <span class="hdr-src">{{ h.source === 'override' ? tr('当前覆写') : h.source === 'inherited' ? tr('继承') : tr('默认') }}</span>
              </span>
            </div>
            <div v-else class="hint">{{ tr('无自定义头') }}</div>
          </div>

        </div>

        <div v-if="discard" class="modal-footer" role="alert">
          <span class="sub u-grow">{{ tr('离开后会丢弃本次未保存的出站配置。') }}</span>
          <ElButton ref="keepEditing" class="btn" @click="discard = false">{{ tr('继续编辑') }}</ElButton>
          <ElButton class="btn btn-danger" @click="editorDialog?.close()">{{ tr('放弃并离开') }}</ElButton>
        </div>
        <div v-else class="modal-footer">
          <span v-if="editorError" role="alert" class="u-danger u-anywhere u-grow">{{ editorError }}</span>
          <div v-else-if="rewriteChanged(draft)" class="sub u-grow">{{ tr('目录同步后，所有使用该配置的新对话请求都会应用本次改写。') }}</div>
          <div v-else-if="changed('forbiddenRules')" class="sub u-grow">{{ tr('保存将替换该对象的全部 HTTP 403 分类规则，留空会清除现有规则。') }}</div>
          <ElButton class="btn" :disabled="saving" @click="closeEditor">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit" :disabled="saving || !dirty">{{ saving ? tr('保存中…') : tr('保存出站配置') }}</ElButton>
        </div>
      </form>
    </EditorDialog>
  </div>
</template>

<style scoped>
.hdr-list { display: flex; flex-wrap: wrap; gap: var(--space-2); }
.hdr-chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-1) var(--space-3);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border);
  font-size: var(--font-size-12);
  color: var(--text-secondary);
  max-width: 100%;
  white-space: normal;
  line-height: 1.4;
}
.reserved-details { width: 100%; }
.reserved-title { display: inline-flex; align-items: center; gap: var(--space-3); font-size: var(--font-size-14); font-weight: var(--weight-semibold); color: var(--text); }
.hdr-override {
  background: var(--accent-soft);
  border-color: color-mix(in srgb, var(--accent) 24%, transparent);
  color: var(--accent-soft-text);
}
.hdr-src {
  font-family: var(--font-sans);
  font-size: var(--font-size-12);
  padding: var(--space-hairline) var(--space-2);
  border-radius: var(--radius-xs);
  background: var(--border-subtle);
  white-space: nowrap;
  flex-shrink: 0;
}

.iso-grid {
  display: grid;
  grid-template-columns: 1.15fr 1fr;
  gap: var(--space-5);
  align-items: start;
}
.policy-toggle {
  width: 100%;
  display: flex;
  align-items: flex-start;
  gap: var(--space-3);
  padding: var(--space-4) var(--space-5);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  cursor: pointer;
}
.policy-toggle :deep(.el-checkbox__input) {
  margin-top: var(--space-1);
  flex-shrink: 0;
}
.policy-toggle :deep(.el-checkbox__label) {
  flex: 1;
  min-width: 0;
  padding-left: 0;
}
.policy-toggle-copy strong { display: block; font-size: var(--font-size-13); color: var(--text); font-weight: var(--weight-semibold); }
.policy-toggle-copy .hint { margin-top: var(--space-1); font-size: var(--font-size-12); color: var(--text-muted); line-height: 1.5; font-weight: var(--weight-regular); }

.reserved-grid { display: flex; flex-wrap: wrap; gap: var(--space-2); }

.sub-box {
  padding: var(--space-5);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
.sub-box-title {
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  color: var(--text-secondary);
  margin-bottom: var(--space-3);
}
.hdr-editor-block { margin-bottom: var(--space-3); }
.hdr-editor-row {
  display: grid;
  grid-template-columns: 1.1fr 185px 1.2fr auto;
  gap: var(--space-3);
  align-items: center;
}
.hdr-err {
  margin-top: var(--space-2);
  font-size: var(--font-size-12);
  color: var(--danger);
}

.outbound-table :deep(:is(th, td).el-table__cell) {
  padding: var(--space-3) var(--space-4);
}
.outbound-table :deep(.col-act) {
  width: 1%;
  white-space: nowrap;
  text-align: left;
}
@media (width < 901px) {
  .iso-grid { grid-template-columns: 1fr; }
  .hdr-editor-row { grid-template-columns: 1fr; }
}
</style>
