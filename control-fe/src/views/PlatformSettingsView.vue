<script setup>
import RowDelete from '../components/RowDelete.vue'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { locale, tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { CheckCircle2, Globe, KeyRound, MessageSquarePlus, Palette, Plus, RefreshCw, Save, Shield, ShieldCheck, Upload, UserCheck, X } from 'lucide-vue-next'
import { ALL_ADMIN_SCOPES, adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import MailDeliveryTest from '../components/MailDeliveryTest.vue'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import HistoryFilter from '../components/catalog/HistoryFilter.vue'
import EntityFilterGroup from '../components/reports/EntityFilterGroup.vue'
import { containsModelSecret } from '../components/catalog/catalogOptions.js'
import { endpointChoices, keyChoices, modelChoices, teamChoices, userChoices } from '../components/reports/reportChoices.js'
import SitePresetChooser from '../components/navigation/SitePresetChooser.vue'
import AllFeatures from '../components/navigation/AllFeatures.vue'
import SupportChannelsEditor from '../components/site/SupportChannelsEditor.vue'
import { supportChanges } from '../utils/supportChannels.js'
import { buildSiteSettingsPayload, buildTurnstilePayload, createRelativeRange, resolveTimeRange } from '../utils/format.js'
import { ElAlert, ElButton, ElCheckbox, ElDialog, ElInput, ElOption, ElSegmented, ElSelect, ElSwitch, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({
  initialFilter: { type: Object, default: () => ({}) },
  navGroups: { type: Array, default: () => [] },
  navPreferences: { type: Object, default: null },
  siteNavDefaults: { type: Object, default: null },
  siteNavGroups: { type: Array, default: () => [] },
  navSync: { type: Object, default: null },
  legacyNavigation: { type: Object, default: null },
})
const emit = defineEmits(['toast', 'navigate', 'nav-action'])
const guideModeOptions = computed(() => [
  { value: 'official', label: tr('官方手册') },
  { value: 'custom', label: tr('自定义手册') },
  { value: 'hidden', label: tr('仅站内指南') },
])

const scopeLabels = {
  get catalog() { return tr('模型/路由/出站') },
  get accounts() { return tr('租户/团队') },
  get security() { return tr('运维账号/安全') },
  get pricing() { return tr('定价策略') },
  get finance() { return tr('账务/钱包') },
  get audit() { return tr('审计/可观测') },
  get operations() { return tr('运维/存储/集群') },
}

const availableTabs = computed(() => {
  const list = []
  if (hasPerm('security')) list.push({ id: 'operators', label: tr('运维账号与权限') })
  if (hasPerm('audit')) list.push({ id: 'audit', label: tr('操作审计日志') })
  if (hasPerm('operations')) list.push({ id: 'site', label: tr('站点白标') })
  list.push({ id: 'navigation', label: tr('导航管理') })
  if (hasAnyPerm(['security', 'accounts'])) list.push({ id: 'mail', label: tr('邮件试发') })
  if (hasPerm('security')) list.push({ id: 'turnstile', label: tr('人机验证 (Turnstile)') })
  if (hasPerm('security')) list.push({ id: 'headers', label: tr('Model Key 认证头') })
  if (hasPerm('operations')) list.push({ id: 'baseUrl', label: tr('公开模型 API 地址') })
  if (hasPerm('catalog')) list.push({ id: 'prefixes', label: tr('系统提示词前缀') })
  return list
})

const SETTINGS_GROUPS = [
  ['operators'],
  ['audit'],
  ['site', 'navigation'],
  ['mail', 'turnstile'],
  ['headers', 'baseUrl', 'prefixes'],
]

function resolveSettingsTab(requested) {
  const allowed = availableTabs.value
  if (!allowed.length) return requested || 'navigation'
  if (allowed.some(t => t.id === requested)) return requested
  const group = SETTINGS_GROUPS.find(ids => ids.includes(requested))
  if (group) {
    const fallbackInGroup = group.find(id => allowed.some(t => t.id === id))
    if (fallbackInGroup) return fallbackInGroup
  }
  return allowed[0].id
}

const tab = ref(resolveSettingsTab(props.initialFilter?.tab))
watch(() => props.initialFilter, (filter) => {
  if (filter?.tab) tab.value = resolveSettingsTab(filter.tab)
}, { deep: true })
watch(availableTabs, (list) => {
  if (list.length && !list.some(t => t.id === tab.value)) tab.value = resolveSettingsTab(tab.value)
}, { immediate: true })

const settingsPageMeta = computed(() => ({
  operators: {
    title: tr('运维账号与权限'),
    subtitle: tr('管理 7 域命名运维账号与实时权限，支持单条创建或批量导入并批准 SSO 绑定。'),
  },
  audit: {
    title: tr('操作审计日志'),
    subtitle: tr('永久留存运营操作、门户关键事件与目录同步记录，按操作人、目标对象与时间窗检索。'),
  },
  site: {
    title: tr('站点白标'),
    subtitle: tr('定制站点名称、Logo、页脚、租户手册与支持渠道。'),
  },
  navigation: {
    title: tr('导航与功能'),
    subtitle: tr('选择站点默认业务场景、开关扩展能力包，并管理站点默认与个人侧栏置顶、隐藏与折叠偏好。'),
  },
  mail: {
    title: tr('邮件服务'),
    subtitle: tr('验证站点 SMTP 发信配置与收件可达性，排查注册验证码与告警通知投递。'),
  },
  turnstile: {
    title: tr('人机验证'),
    subtitle: tr('按注册、重置密码与签到场景配置 Cloudflare Turnstile 人机验证与托管密钥。'),
  },
  headers: {
    title: tr('认证头策略'),
    subtitle: tr('配置公开入口 Model Key 额外允许的认证请求头，固定官方认证头保持只读生效。'),
  },
  baseUrl: {
    title: tr('对外 API 基址'),
    subtitle: tr('配置面向门户客户展示与一键复制的模型 API 示例基址，支持连通检测与恢复默认。'),
  },
  prefixes: {
    title: tr('系统提示词前缀'),
    subtitle: tr('按全局、团队、门户用户、公开模型或接入点分层注入对话系统提示词前缀。'),
  },
}[tab.value] || {
  title: tr('导航与功能'),
  subtitle: tr('选择站点默认业务场景、开关扩展能力包，并管理站点默认与个人侧栏置顶、隐藏与折叠偏好。'),
}))

// 1. Operators (bounded paginated fetch, default page=1&size=200)
const operators = ref([])
const opPage = ref(1)
const opPageSize = ref(200)
const opTotal = ref(0)
const opLoading = ref(false)
const createOpDialog = ref(null)
const opForm = reactive({
  login: '',
  password: '',
  portalMode: 'new', // 'new' | 'existing'
  portalPassword: '',
  userId: '',
  permissions: ['catalog', 'audit'],
})
const portalUsers = computed(() => userChoices())

function scopePage(scope) {
  if (scope === 'team') return teamChoices()
  if (scope === 'user' || scope === 'operator') return portalUsers.value
  if (scope === 'public_model') return modelChoices()
  if (scope === 'endpoint') return endpointChoices()
}

// 1B. Bulk Operator Import
const importOpOpen = ref(false)
const importOpDialog = {
  showModal() { importOpOpen.value = true },
  close() { importOpOpen.value = false },
}
const opImportFormat = ref('json')
const opImportText = ref('')
const opImportBusy = ref(false)
const opImportResult = ref(null)

const OP_SAMPLE_JSON = JSON.stringify({
  items: [
    {
      login: 'ops.sso.finance',
      permissions: ['finance', 'audit'],
      localPasswordEnabled: false,
      providerId: 'feishu-corp',
      externalSubject: 'ou_demo_finance_01',
      adminLoginApproved: true,
    },
  ],
}, null, 2)

const OP_SAMPLE_CSV = `login,permissions,localPasswordEnabled,providerId,externalSubject,adminLoginApproved
ops.sso.finance,finance|audit,false,feishu-corp,ou_demo_finance_01,true`

const proposedImport = ref(null)
let importVersion = 0
function invalidateImport() {
  importVersion++
  opImportResult.value = null
  proposedImport.value = null
}
watch([opImportText, opImportFormat], invalidateImport, { flush: 'sync' })
watch([() => adminSession.userId, () => adminSession.mode, () => adminSession.signedIn, () => hasPerm('security')], () => {
  invalidateImport()
  opImportText.value = ''
  importOpOpen.value = false
}, { flush: 'sync' })

function closeImport() {
  if (proposedImport.value) { proposedImport.value = null; return }
  invalidateImport()
  importOpOpen.value = false
}
function handleImportBeforeClose(done) {
  if (proposedImport.value) { proposedImport.value = null; return }
  invalidateImport()
  done()
}
function replaceImport(data) {
  invalidateImport()
  opImportFormat.value = data.format
  opImportText.value = data.text
}
function proposeImport(format, text, name) {
  const data = { format, text, name }
  if (!opImportText.value.trim()) replaceImport(data)
  else proposedImport.value = data
}
function loadOpSample(fmt) {
  invalidateImport()
  proposeImport(fmt, fmt === 'csv' ? OP_SAMPLE_CSV : OP_SAMPLE_JSON, 'SSO ' + fmt.toUpperCase())
}

async function onOpFileSelected(event) {
  const file = event.target?.files?.[0]
  if (!file) return
  event.target.value = ''
  invalidateImport()
  if (file.size > 1024 * 1024) {
    emit('toast', tr('单批导入文件不能超过 1 MiB'), 'warn')
    return
  }
  const name = file.name.toLowerCase()
  const format = name.endsWith('.csv') ? 'csv' : name.endsWith('.json') ? 'json' : opImportFormat.value
  const revision = importVersion
  try {
    const text = await file.text()
    if (revision === importVersion) proposeImport(format, text, file.name)
  } catch {
    if (revision === importVersion) emit('toast', tr('读取文件失败'), 'danger')
  }
}

async function runOperatorImport(dryRun) {
  if (!hasPerm('security') || opImportBusy.value || proposedImport.value || (!dryRun && !opImportResult.value?.dryRun)) return
  const raw = opImportText.value.trim()
  if (!raw) { emit('toast', tr('请先粘贴或上传运营员导入数据'), 'warn'); return }
  let payload = raw
  if (opImportFormat.value === 'json') {
    try { payload = JSON.parse(raw) } catch { emit('toast', tr('JSON 格式错误，请检查语法'), 'danger'); return }
  }
  const revision = ++importVersion
  opImportResult.value = null
  opImportBusy.value = true
  try {
    const res = await controlApi.importOperators(payload, { dryRun, format: opImportFormat.value })
    if (revision !== importVersion) return
    opImportResult.value = res
    emit('toast', dryRun ? tr('预检通过（共 {0} 条），确认后可提交', res.rowCount) : tr('运营账号批量导入完成（{0} 条）', res.rowCount))
    if (!dryRun) await loadOperators()
  } catch (e) {
    if (revision === importVersion) emit('toast', e.message || tr('运营账号批量导入失败（整批已回滚）'), 'danger')
  } finally {
    opImportBusy.value = false
  }
}

async function loadOperators() {
  if (!hasPerm('security')) return
  opLoading.value = true
  try {
    const list = await controlApi.listOperators({ page: opPage.value, size: opPageSize.value }) || []
    operators.value = list
    opTotal.value = Number.isFinite(Number(list.total)) ? Number(list.total) : list.length
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    opLoading.value = false
  }
}

function toggleFormPerm(scope) {
  const idx = opForm.permissions.indexOf(scope)
  if (idx >= 0) opForm.permissions.splice(idx, 1)
  else opForm.permissions.push(scope)
}

async function submitCreateOperator() {
  if (opForm.portalMode === 'existing' && (!opForm.userId.trim() || containsModelSecret(opForm.userId))) {
    emit('toast', tr('请选择或填写门户用户 ID。'), 'warn')
    return
  }
  const payload = {
    login: opForm.login.trim(),
    password: opForm.password,
    permissions: [...opForm.permissions],
  }
  if (opForm.portalMode === 'existing') payload.userId = opForm.userId.trim()
  else payload.portalPassword = opForm.portalPassword
  try {
    await controlApi.createOperator(payload)
    createOpDialog.value?.close()
    Object.assign(opForm, { login: '', password: '', portalPassword: '', userId: '', permissions: ['catalog', 'audit'] })
    await loadOperators()
    emit('toast', tr('已创建命名运维账号并关联门户身份'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function toggleOpScope(op, scope, enabled) {
  try {
    await controlApi.setOperatorScope(op.userId, scope, enabled)
    await loadOperators()
    emit('toast', tr('已{0} {1} 的 {2} 权限', enabled ? tr('授予') : tr('收回'), op.login, scope))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function toggleOpStatus(op, enabled) {
  try {
    await controlApi.setOperatorStatus(op.userId, enabled)
    await loadOperators()
    emit('toast', tr('已{0}运维账号 {1}', enabled ? tr('启用') : tr('停用'), op.login))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

// 2. Unified Operation Audit (1A)
const tz = computed(() => adminSession.timeZone || 'Asia/Shanghai')
const auditRange = ref(createRelativeRange('7d', tz.value))
const auditPresets = ['24h', '7d', '30d', '90d', 'today', 'yesterday']
const auditFilter = reactive({
  userId: '',
  actorType: '',
  teamId: '',
  action: '',
  targetType: '',
  targetId: '',
  q: '',
})
const AUDIT_TARGET_KINDS = {
  team: 'team',
  user: 'user',
  operator: 'user',
  api_key: 'key',
  endpoint: 'endpoint',
  public_model: 'model',
}
const auditTargetKind = computed(() => AUDIT_TARGET_KINDS[auditFilter.targetType.trim()] || 'request')
const auditEntityOverrides = computed(() => ({
  team: { label: tr('所属团队') },
  user: { label: tr('操作人'), placeholder: tr('全部操作人') },
}))
const targetPage = computed(() => auditFilter.targetType === 'api_key'
  ? keyChoices(auditFilter.teamId.trim()) : scopePage(auditFilter.targetType.trim()))
function changeTargetType(value) {
  if (value !== auditFilter.targetType) auditFilter.targetId = ''
  auditFilter.targetType = value
}
function changeAuditTeam(value) {
  if (auditFilter.targetType === 'api_key' && value !== auditFilter.teamId) auditFilter.targetId = ''
  auditFilter.teamId = value
}
function onAuditEntityChange({ kind, value, previous }) {
  if (kind === 'team' && auditFilter.targetType === 'api_key' && value !== previous) auditFilter.targetId = ''
}
const auditWindow = computed(() => resolveTimeRange(auditRange.value, { timeZone: tz.value }))
const auditMaxDays = computed(() => (auditFilter.q.trim() ? 7 : 93))
const auditValid = computed(() => auditWindow.value.durationMs > 0 && auditWindow.value.days <= auditMaxDays.value)
const auditRows = ref([])
const auditLoading = ref(false)
const auditHasMore = ref(false)
let auditRevision = 0
watch([auditFilter, auditRange], () => {
  // Earlier pages and their cursor only belong to the same filter and time window.
  ++auditRevision
  auditLoading.value = auditHasMore.value = false
  auditRows.value = []
}, { deep: true, flush: 'sync' })

function actorTypeBadge(actorType) {
  if (actorType === 'operator') return { label: tr('运营员'), tagType: 'primary' }
  if (actorType === 'portal_user') return { label: tr('门户用户'), tagType: 'info' }
  if (actorType === 'sync_job') return { label: tr('目录同步'), tagType: 'warning' }
  if (actorType === 'system') return { label: tr('系统'), tagType: 'info' }
  return { label: actorType || tr('运营员'), tagType: 'info' }
}

function auditStatusBadge(status) {
  const n = Number(status)
  if (n === -1) return { label: tr('进行中 / 中断'), tagType: 'warning' }
  if (n >= 200 && n < 300) return { label: String(n), tagType: 'success' }
  if (n >= 400) return { label: String(n), tagType: 'danger' }
  return { label: status == null ? '—' : String(status), tagType: 'info' }
}

function formatAuditSummary(row) {
  const s = row.summary ?? row.detail
  if (s == null || s === '') return []
  if (typeof s === 'string') return [{ k: '', v: s }]
  if (typeof s === 'object') {
    return Object.entries(s).map(([k, v]) => ({
      k,
      v: typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v),
    }))
  }
  return [{ k: '', v: String(s) }]
}

async function loadAudit(reset = true) {
  if (!hasPerm('audit') || (!reset && (!auditHasMore.value || auditLoading.value))) return
  if (Object.values(auditFilter).some(value => containsModelSecret(value))) {
    emit('toast', tr('请勿输入完整 API Key。'), 'warn')
    return
  }
  if (!auditValid.value) {
    emit('toast', auditFilter.q.trim() ? tr('带关键字搜索时时间跨度不能超过 7 天，请缩小时间窗') : tr('查询时间窗不能超过 93 天'), 'warn')
    return
  }
  const revision = ++auditRevision
  auditLoading.value = true
  try {
    const before = reset || !auditRows.value.length ? undefined : Math.min(...auditRows.value.map(r => Number(r.id)).filter(Number.isFinite))
    const list = await controlApi.listOperatorAudit({
      userId: auditFilter.userId.trim() || undefined,
      actorType: auditFilter.actorType || undefined,
      teamId: auditFilter.teamId.trim() || undefined,
      action: auditFilter.action.trim() || undefined,
      targetType: auditFilter.targetType.trim() || undefined,
      targetId: auditFilter.targetId.trim() || undefined,
      q: auditFilter.q.trim() || undefined,
      from: auditWindow.value.from,
      to: auditWindow.value.to,
      before,
      limit: 50,
    }) || []
    if (revision !== auditRevision || !hasPerm('audit')) return
    auditRows.value = reset ? list : [...auditRows.value, ...list]
    auditHasMore.value = list.length >= 50
  } catch (e) {
    if (revision === auditRevision) emit('toast', e.message, 'danger')
  } finally {
    if (revision === auditRevision) auditLoading.value = false
  }
}

// 3. Model Key Headers
const headersForm = reactive({ requiredText: '', additionalText: '' })
const headersSaving = ref(false)

function parseLines(raw) {
  const s = String(raw || '')
  const out = []
  let cur = ''
  for (let i = 0; i < s.length; i++) {
    const ch = s[i]
    if (ch === ',' || ch === '\n' || ch === '\r') {
      const t = cur.trim()
      if (t) out.push(t)
      cur = ''
    } else cur += ch
  }
  const last = cur.trim()
  if (last) out.push(last)
  return Array.from(new Set(out))
}

async function loadKeyHeaders() {
  if (!hasPerm('security')) return
  try {
    const res = await controlApi.getModelKeyHeaders()
    headersForm.requiredText = (res?.requiredHeaders || []).join('\n')
    headersForm.additionalText = (res?.additionalHeaders || []).join('\n')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function saveKeyHeaders() {
  const requiredHeaders = parseLines(headersForm.requiredText)
  const additionalHeaders = parseLines(headersForm.additionalText)
  if (requiredHeaders.length > 16 || additionalHeaders.length > 16) {
    emit('toast', tr('每组认证头最多配置 16 项'), 'danger')
    return
  }
  headersSaving.value = true
  try {
    await controlApi.saveModelKeyHeaders({ requiredHeaders, additionalHeaders })
    emit('toast', tr('Model Key 认证头策略已保存（留空传 [] 即清除）'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    headersSaving.value = false
  }
}

// 4. Model API Base URL
const baseUrlForm = reactive({ baseUrl: '/gateway/', origin: '' })
const baseUrlSaving = ref(false)
const baseUrlChecking = ref(false)
const baseUrlCheckResult = ref(null)

async function loadBaseUrl() {
  if (!hasPerm('operations')) return
  try {
    const res = await controlApi.getModelApiBase()
    baseUrlForm.baseUrl = res?.baseUrl || '/gateway/'
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function saveBaseUrl() {
  baseUrlSaving.value = true
  try {
    const res = await controlApi.saveModelApiBase(baseUrlForm.baseUrl.trim())
    if (res?.baseUrl) baseUrlForm.baseUrl = res.baseUrl
    emit('toast', tr('公开模型 API 基址已保存'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    baseUrlSaving.value = false
  }
}

async function checkBaseUrl() {
  baseUrlChecking.value = true
  baseUrlCheckResult.value = null
  try {
    baseUrlCheckResult.value = await controlApi.checkModelApiBase(baseUrlForm.origin.trim())
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    baseUrlChecking.value = false
  }
}

// 5. System Prompt Prefixes
const prefixes = ref([])
const prefixForm = reactive({ scope: 'global', target: '', prefix: '' })
const prefixSaving = ref(false)
const prefixPage = computed(() => scopePage(prefixForm.scope))
watch(() => prefixForm.scope, () => { prefixForm.target = '' }, { flush: 'sync' })

async function loadPrefixes() {
  if (!hasPerm('catalog')) return
  try {
    prefixes.value = await controlApi.listSystemPromptPrefixes() || []
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function savePrefix() {
  if (prefixForm.scope !== 'global' && !prefixForm.target.trim()) {
    emit('toast', tr('非全局作用域须填写目标 ID'), 'danger')
    return
  }
  prefixSaving.value = true
  try {
    await controlApi.saveSystemPromptPrefix(
      prefixForm.scope,
      prefixForm.scope === 'global' ? '' : prefixForm.target.trim(),
      prefixForm.prefix,
    )
    await loadPrefixes()
    emit('toast', tr('系统提示词前缀已保存'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    prefixSaving.value = false
  }
}

async function removePrefix(row) {
  try {
    await controlApi.deleteSystemPromptPrefix(row.scope, row.target || '')
    await loadPrefixes()
    emit('toast', tr('已删除该作用域前缀'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

// 6. Site White-Label Settings (operations)
const siteLoading = ref(false)
const siteSaving = ref(false)
const resizingImage = ref(false)
const siteError = ref('')
const siteForm = reactive({
  siteName: 'Zooway',
  siteSubtitle: '',
  logoUrl: '',
  faviconUrl: '',
  footerText: '',
  termsUrl: '',
  privacyUrl: '',
  supportUrl: '',
  supportChannels: [],
  tenantGuideUrl: '',
  guideMode: 'official',
})
const savedSite = ref(null)

function showSiteSettings(site) {
  savedSite.value = site
  Object.assign(siteForm, site, {
    supportChannels: site.supportChannels.map(channel => ({ ...channel, key: Symbol() })),
    guideMode: site.hideTenantGuide ? 'hidden' : site.tenantGuideUrl ? 'custom' : 'official',
  })
}

async function loadSiteSettings() {
  if (!hasPerm('operations')) return
  siteLoading.value = true
  savedSite.value = null
  siteError.value = ''
  try {
    showSiteSettings(await controlApi.getSiteSettings())
  } catch (e) {
    siteError.value = e.message || tr('加载站点白标设置失败')
  } finally {
    siteLoading.value = false
  }
}

async function saveSiteSettings() {
  if (!savedSite.value || siteSaving.value || siteLoading.value || resizingImage.value) return
  siteError.value = ''
  let payload
  try {
    payload = buildSiteSettingsPayload(siteForm, savedSite.value)
    Object.assign(payload, supportChanges(siteForm.supportChannels, savedSite.value.supportChannels))
    if (!Object.keys(payload).length) return
  } catch (e) {
    siteError.value = e.message
    return
  }
  siteSaving.value = true
  try {
    const saved = await controlApi.saveSiteSettings(payload)
    showSiteSettings(saved)
    emit('toast', tr('站点白标配置已保存并立即生效'))
  } catch (e) {
    siteError.value = e.message || tr('保存站点白标配置失败')
  } finally {
    siteSaving.value = false
  }
}

// 7. Cloudflare Turnstile Settings (security)
const turnstileLoading = ref(false)
const turnstileSaving = ref(false)
const turnstileError = ref('')
const turnstileMeta = ref({
  secretKeyConfigured: false,
  secretKeyMask: '',
  secretKeyVersion: '',
})
const turnstileForm = reactive({
  enabled: false,
  siteKey: '',
  secretKey: '',
  clearSecretKey: false,
  allowedHostnamesText: '',
  protectSignup: true,
  protectPasswordReset: true,
  protectCheckin: false,
})

function clearTurnstileSecretInput() {
  turnstileForm.secretKey = ''
  turnstileForm.clearSecretKey = false
}

async function loadTurnstileSettings() {
  if (!hasPerm('security')) return
  turnstileLoading.value = true
  turnstileError.value = ''
  try {
    const res = await controlApi.getTurnstileSettings()
    turnstileForm.enabled = Boolean(res?.enabled)
    turnstileForm.siteKey = res?.siteKey || ''
    turnstileForm.allowedHostnamesText = Array.isArray(res?.allowedHostnames) ? res.allowedHostnames.join('\n') : ''
    turnstileForm.protectSignup = Boolean(res?.protectSignup)
    turnstileForm.protectPasswordReset = Boolean(res?.protectPasswordReset)
    turnstileForm.protectCheckin = Boolean(res?.protectCheckin)
    turnstileMeta.value = {
      secretKeyConfigured: Boolean(res?.secretKeyConfigured),
      secretKeyMask: res?.secretKeyMask || '',
      secretKeyVersion: res?.secretKeyVersion || '',
    }
    clearTurnstileSecretInput()
  } catch (e) {
    turnstileError.value = e.message || tr('加载人机验证配置失败')
  } finally {
    turnstileLoading.value = false
  }
}

async function saveTurnstileSettings() {
  turnstileError.value = ''
  let payload
  try {
    payload = buildTurnstilePayload(turnstileForm, { secretKeyConfigured: turnstileMeta.value.secretKeyConfigured })
  } catch (e) {
    turnstileError.value = e.message
    return
  }
  turnstileSaving.value = true
  try {
    const saved = await controlApi.saveTurnstileSettings(payload)
    turnstileMeta.value = {
      secretKeyConfigured: Boolean(saved?.secretKeyConfigured),
      secretKeyMask: saved?.secretKeyMask || '',
      secretKeyVersion: saved?.secretKeyVersion || '',
    }
    turnstileForm.allowedHostnamesText = Array.isArray(saved?.allowedHostnames) ? saved.allowedHostnames.join('\n') : ''
    clearTurnstileSecretInput()
    emit('toast', tr('Cloudflare Turnstile 配置已保存'))
  } catch (e) {
    turnstileError.value = e.message || tr('保存 Turnstile 配置失败')
  } finally {
    turnstileSaving.value = false
  }
}

function loadActiveTab() {
  if (tab.value !== 'turnstile') clearTurnstileSecretInput()
  if (tab.value === 'operators') loadOperators()
  else if (tab.value === 'audit') loadAudit(true)
  else if (tab.value === 'site') loadSiteSettings()
  else if (tab.value === 'turnstile') loadTurnstileSettings()
  else if (tab.value === 'headers') loadKeyHeaders()
  else if (tab.value === 'baseUrl') loadBaseUrl()
  else if (tab.value === 'prefixes') loadPrefixes()
}

onMounted(loadActiveTab)
onBeforeUnmount(clearTurnstileSecretInput)
watch([tab, () => adminSession.mode], loadActiveTab)
watch(locale, () => {
  if (adminSession.mode === 'demo' && tab.value === 'prefixes') loadPrefixes()
})
watch([opPage, opPageSize], () => { if (tab.value === 'operators') loadOperators() })
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ settingsPageMeta.title }}</h1>
        <p>{{ settingsPageMeta.subtitle }}</p>
      </div>
    </div>

    <MailDeliveryTest v-if="tab === 'mail' && hasAnyPerm(['security', 'accounts'])" :key="adminSession.mode + adminSession.userId" />
    <template v-if="tab === 'navigation'">
      <AllFeatures
        v-if="navGroups.length && navPreferences"
        inline
        :preset="adminSession.sitePreset"
        :groups="navGroups"
        :preferences="navPreferences"
        :site-defaults="siteNavDefaults"
        :site-groups="siteNavGroups"
        :sync-state="adminSession.mode === 'live' ? navSync : null"
        :legacy-navigation="legacyNavigation"
        :can-configure-site="controlApi.canEditSiteNavigation()"
        @sync="action => emit('nav-action', action)"
        @navigate="(route, filter) => emit('navigate', route, filter)"
        @pin="id => emit('nav-action', { scope: 'personal', type: 'pin', id })"
        @hide="id => emit('nav-action', { scope: 'personal', type: 'hide', id })"
        @fold="group => emit('nav-action', { scope: 'personal', type: 'fold', group })"
        @restore="emit('nav-action', { scope: 'personal', type: 'restore' })"
        @site-pin="id => emit('nav-action', { scope: 'site', type: 'pin', id })"
        @site-hide="id => emit('nav-action', { scope: 'site', type: 'hide', id })"
        @site-fold="group => emit('nav-action', { scope: 'site', type: 'fold', group })"
        @site-restore="emit('nav-action', { scope: 'site', type: 'restore' })"
      />
      <SitePresetChooser v-if="controlApi.canEditSiteNavigation()" class="site-scenario"
        @toast="(...args) => emit('toast', ...args)" />
    </template>

    <!-- 1. Operators -->
    <section v-if="tab === 'operators'" class="card">
      <div class="card-header">
        <div>
          <h2><UserCheck :size="15" style="color: var(--accent)" /> {{ tr('命名运维账号与 7 域权限') }}</h2>
          <div class="sub">{{ tr('每次后台操作实时校验当前权限；新建运维账号同事务关联门户用户与专属测试 Key。') }}</div>
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <ElButton class="btn btn-sm" :aria-busy="opLoading" :disabled="opLoading" @click="loadOperators"><RefreshCw :size="13" /> {{ tr('刷新') }}</ElButton>
          <ElButton size="small" type="primary" plain native-type="button" @click="invalidateImport(); importOpOpen = true"><Upload :size="13" /><span>{{ tr('批量导入运营账号') }}</span></ElButton>
          <ElButton class="btn btn-sm btn-primary" @click="createOpDialog?.showModal()"><Plus :size="13" /> {{ tr('新建运维账号') }}</ElButton>
        </div>
      </div>
      <div class="table-wrap">
        <ElTable class="zw-table operators-table" table-layout="auto" :data="operators" row-key="userId"
          :empty-text="tr('暂无运维账号记录')">
          <ElTableColumn :label="tr('运维登录名 / User ID')">
            <template #default="{ row: op }">
              <div style="font-weight: 600">{{ op.login }}</div>
              <div
                class="mono"
                style="font-size: 11px; color: var(--text-muted); max-width: 145px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap"
                :title="op.userId"
              >
                {{ op.userId }}
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('账号状态')">
            <template #default="{ row: op }">
              <div style="white-space: nowrap">
                <div class="switch-label" style="white-space: nowrap">
                  <ElSwitch
                    :id="`op-status-${op.userId}`"
                    :model-value="op.enabled !== false"
                    :aria-label="tr('账号状态')"
                    @change="toggleOpStatus(op, $event)"
                  />
                  <label :for="`op-status-${op.userId}`">{{ op.enabled !== false ? tr('启用') : tr('已停用') }}</label>
                </div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn v-for="s in ALL_ADMIN_SCOPES" :key="s" class-name="scope-col">
            <template #header><ElTooltip :content="s"><span>{{ scopeLabels[s] }}</span></ElTooltip></template>
            <template #default="{ row: op }">
              <ElCheckbox
                :model-value="(op.permissions || []).includes(s)"
                :aria-label="`${op.login} ${s}`"
                @update:model-value="checked => toggleOpScope(op, s, checked)"
              />
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
      <PaginationBar v-if="opTotal > opPageSize || opPage > 1" v-model:page="opPage" v-model:page-size="opPageSize" :total="opTotal" />
    </section>

    <!-- 2. Unified Operation Audit (1A) -->
    <section v-else-if="tab === 'audit'" class="card">
      <div class="card-header">
        <div>
          <h2><Shield :size="15" style="color: var(--accent)" /> {{ tr('操作审计日志') }}</h2>
          <div class="sub">{{ tr('永久保留运营操作、门户关键操作和目录同步记录。每次可查 93 天，含关键词时可查 7 天。') }}</div>
        </div>
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <TimeRangePicker
            v-model="auditRange"
            align="left"
            :presets="auditPresets"
            :time-zone="tz"
            :max-days="93"
          />
        </div>
      </div>
      <form class="card-pad audit-filter-panel" @submit.prevent="loadAudit(true)">
        <div class="audit-filter-grid form-grid-3">
          <div class="field af-sm">
            <label for="audit-actor-type">{{ tr('操作者类型') }}</label>
            <ElSelect
              id="audit-actor-type"
              v-model="auditFilter.actorType"
              :empty-values="[null, undefined]"
              :aria-label="tr('操作者类型')"
              popper-class="zw-select-popper"
            >
              <ElOption value="" :label="tr('全部操作者类型')" />
              <ElOption value="operator" :label="tr('运营员 (operator)')" />
              <ElOption value="portal_user" :label="tr('门户用户 (portal_user)')" />
              <ElOption value="sync_job" :label="tr('目录同步 (sync_job)')" />
              <ElOption value="system" :label="tr('系统 (system)')" />
            </ElSelect>
          </div>
          <div class="field af-md">
            <label>{{ tr('动作') }}</label>
            <ElInput v-model="auditFilter.action" class="mono" :placeholder="tr('如 user.disabled')" />
          </div>
          <EntityFilterGroup
            inline
            :model="auditFilter"
            :fields="['team', 'user']"
            :cascade="false"
            :overrides="auditEntityOverrides"
            :loaders="{ user: portalUsers }"
            @change="onAuditEntityChange"
            @submit="loadAudit(true)"
          />
          <div class="field af-sm">
            <label>{{ tr('目标类型') }}</label>
            <ElInput :model-value="auditFilter.targetType" list="audit-object-types" class="mono" :placeholder="tr('如 user / team')"
              @update:model-value="changeTargetType" />
            <datalist id="audit-object-types">
              <option v-for="key in ['user', 'team', 'operator', 'api_key', 'endpoint', 'public_model']" :key="key" :value="key" />
            </datalist>
          </div>
          <div class="field">
            <label>{{ tr('目标对象') }}</label>
            <HistoryFilter :kind="auditTargetKind" v-model="auditFilter.targetId" :label="tr('目标对象')" :placeholder="tr('目标 ID 或名称')" :load-page="targetPage" @submit="loadAudit(true)" />
          </div>
          <div class="field af-lg">
            <label>{{ tr('关键字') }}</label>
            <ElInput v-model="auditFilter.q" :placeholder="tr('搜索动作或摘要')" />
            <span class="field-focus-tip">{{ tr('带关键字查询最长跨越 7 天') }}</span>
          </div>
          <div class="audit-actions">
            <ElButton native-type="submit" class="btn btn-primary" :disabled="auditLoading || !auditValid">{{ tr('查询') }}</ElButton>
          </div>
        </div>
        <div class="sub">{{ tr('按目标类型搜索当前对象，查 Key 时先选团队。历史对象可直接输入 ID。') }}</div>
        <ElAlert v-if="!auditValid && auditFilter.q.trim()" type="warning" :closable="false" show-icon>
          {{ tr('带关键字') }} <code class="mono">q</code> {{ tr('查询最多跨越') }} <strong>{{ tr('7 天') }}</strong>{{ tr('（当前已选 {0} 天），请缩小右上角时间窗后查询。', auditWindow.days) }}
        </ElAlert>
      </form>
      <div class="table-wrap">
        <ElTable class="zw-table audit-table" table-layout="auto" :data="auditRows" row-key="id"
          :empty-text="tr('选定区间内暂无审计记录')">
          <ElTableColumn :label="tr('ID / 时间')">
            <template #default="{ row }">
              <div style="white-space: nowrap">
                <div class="mono num" style="font-weight: 600">#{{ row.id }}</div>
                <div class="num sub">{{ fmtTime(row.createdAt || row.time) }}</div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作人 / 来源 IP')">
            <template #default="{ row }">
              <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap">
                <ElTag :type="actorTypeBadge(row.actorType).tagType" effect="light" size="small">{{ actorTypeBadge(row.actorType).label }}</ElTag>
                <span style="font-weight: 500; word-break: break-word">{{ row.login || row.operatorLogin || '—' }}</span>
              </div>
              <div class="mono sub" style="word-break: break-all">
                {{ row.sourceIp || '' }}
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('动作与结果')" min-width="220">
            <template #default="{ row }">
              <div style="word-break: break-word">
                <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap">
                  <span class="mono" style="font-weight: 600; font-size: 11.5px">{{ row.action || '—' }}</span>
                  <ElTag v-if="row.status != null" :type="auditStatusBadge(row.status).tagType" effect="light" size="small">{{ auditStatusBadge(row.status).label }}</ElTag>
                </div>
                <div v-if="row.method || row.route" class="mono sub audit-route">{{ row.method }} {{ row.route }}</div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('目标 / 团队')">
            <template #default="{ row }">
              <div style="word-break: break-all">
                <div class="mono" style="font-size: 11.5px">
                  <ElTag v-if="row.targetType" type="info" effect="light" size="small" style="margin-right: 4px">{{ row.targetType }}</ElTag>
                  <span>{{ row.targetId || row.resource || row.target || '—' }}</span>
                </div>
                <div v-if="row.teamId" class="mono sub">{{ tr('团队：…{0}', String(row.teamId).slice(-12)) }}</div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('变更摘要 / Request ID')">
            <template #default="{ row }">
              <div style="font-size: 11.5px; min-width: 170px">
                <div v-if="formatAuditSummary(row).length" class="summary-chips">
                  <span v-for="(kv, idx) in formatAuditSummary(row)" :key="idx" class="summary-chip mono">
                    <template v-if="kv.k"><strong>{{ kv.k }}:</strong> </template>{{ kv.v }}
                  </span>
                </div>
                <span v-else class="sub">—</span>
                <div v-if="row.requestId" class="mono sub" style="margin-top: 3px; word-break: break-all">{{ row.requestId }}</div>
              </div>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
      <div v-if="auditHasMore" style="padding: 12px 16px; border-top: 1px solid var(--border-subtle); text-align: center">
        <ElButton class="btn btn-sm" :disabled="auditLoading" @click="loadAudit(false)">{{ tr('加载更早记录') }}</ElButton>
      </div>
    </section>

    <!-- 2B. Site White-Label Branding (operations) -->
    <section v-else-if="tab === 'site'" class="card">
      <form @submit.prevent="saveSiteSettings">
        <div class="card-header">
          <div>
            <h2 style="display: inline-flex; align-items: center; gap: 6px">
              <Palette :size="15" style="color: var(--accent)" />
              <span>{{ tr('站点白标与品牌配置') }}</span>
            </h2>
            <div class="sub">{{ tr('站名和品牌在两端生效。租户手册仅影响门户，管理员手册保持不变。') }}</div>
          </div>
          <div style="display: flex; gap: 8px">
            <ElButton class="btn btn-sm" :aria-busy="siteLoading" :disabled="siteLoading || siteSaving || resizingImage" @click="loadSiteSettings"><RefreshCw :size="13" /> {{ tr('刷新') }}</ElButton>
          </div>
        </div>
        <div class="card-body" style="display: flex; flex-direction: column; gap: 14px; max-width: 820px">
          <div class="brand-preview-bar">
            <div class="brand-preview-icon">
              <img v-if="siteForm.logoUrl && (siteForm.logoUrl.startsWith('http://') || siteForm.logoUrl.startsWith('https://') || (siteForm.logoUrl.startsWith('/') && !siteForm.logoUrl.startsWith('//')))" :src="siteForm.logoUrl" :alt="tr('Logo 预览')" />
              <Shield v-else :size="16" />
            </div>
            <div style="min-width: 0">
              <div style="font-weight: 650; font-size: 14.5px">{{ siteForm.siteName || 'Zooway' }}</div>
              <div class="sub">{{ siteForm.siteSubtitle || tr('开发者控制台 / 运营后台') }}</div>
            </div>
          </div>

          <div class="form-grid">
            <div class="field">
              <label for="site-name">{{ tr('站点名称') }}</label>
              <ElInput id="site-name" v-model="siteForm.siteName" maxlength="120" :placeholder="tr('如：{0}', 'Zooway')" required />
              <span class="field-focus-tip">{{ tr('必填，展示在浏览器标签与站点顶栏') }}</span>
            </div>
            <div class="field">
              <label for="site-sub">{{ tr('站点副标题') }}</label>
              <ElInput id="site-sub" v-model="siteForm.siteSubtitle" maxlength="240" :placeholder="tr('如：{0}', 'Enterprise Token Hub')" />
              <span class="field-focus-tip">{{ tr('可选，展示在站点名称下方') }}</span>
            </div>
            <div class="field form-wide">
              <label for="site-logo">{{ tr('Logo 地址') }}</label>
              <ElInput id="site-logo" v-model="siteForm.logoUrl" class="mono" :placeholder="tr('如：{0}', 'https://cdn.example.com/logo.svg')" />
              <span class="field-focus-tip">{{ tr('可选，支持 http(s):// 或站内 / 路径，留空恢复默认图标') }}</span>
            </div>
            <div class="field form-wide">
              <label for="site-favicon">{{ tr('Favicon 地址') }}</label>
              <ElInput id="site-favicon" v-model="siteForm.faviconUrl" class="mono" :placeholder="tr('如：{0}', 'https://cdn.example.com/favicon.png')" />
              <span class="field-focus-tip">{{ tr('可选，留空恢复默认标签图标') }}</span>
            </div>
            <div class="field form-wide">
              <label for="site-footer">{{ tr('页脚版权与备案') }}</label>
              <ElInput id="site-footer" v-model="siteForm.footerText" maxlength="1000" :placeholder="tr('如：{0}', tr('© 2026 Acme AI · 沪ICP备XXXXXXXX号'))" />
              <span class="field-focus-tip">{{ tr('可选，留空则隐藏页脚文案') }}</span>
            </div>
            <div class="field form-wide">
              <label for="site-terms">{{ tr('服务条款链接') }}</label>
              <ElInput id="site-terms" v-model="siteForm.termsUrl" class="mono" :placeholder="tr('如：{0}', tr('/terms 或 https://...'))" />
            </div>
            <div class="field form-wide">
              <label for="site-privacy">{{ tr('隐私政策链接') }}</label>
              <ElInput id="site-privacy" v-model="siteForm.privacyUrl" class="mono" :placeholder="tr('如：{0}', tr('/privacy 或 https://...'))" />
            </div>
            <div class="field form-wide">
              <label for="site-support">{{ tr('联系支持链接') }}</label>
              <ElInput id="site-support" v-model="siteForm.supportUrl" class="mono" :placeholder="tr('如：{0}', tr('/support 或 https://...'))" />
            </div>
            <div class="field">
              <label for="tenant-guide-mode">{{ tr('租户手册') }}</label>
              <ElSegmented id="tenant-guide-mode" v-model="siteForm.guideMode" :options="guideModeOptions" :aria-label="tr('租户手册')" />
            </div>
            <div v-if="siteForm.guideMode === 'custom'" class="field">
              <label for="tenant-guide-url">{{ tr('租户手册链接') }}</label>
              <ElInput id="tenant-guide-url" v-model="siteForm.tenantGuideUrl" class="mono" required maxlength="2048" :placeholder="tr('如：{0}', tr('/help 或 https://...'))" />
            </div>
          </div>
          <div class="hint">{{ tr('站内指南始终可用。自定义手册链接对访客公开，请勿填写含凭据的地址。联系支持单独设置。') }}</div>
          <div class="hint">{{ tr('链接字段仅接受') }} <code class="mono">http://</code>{{ tr('、') }}<code class="mono">https://</code> {{ tr('或单斜杠') }} <code class="mono">/</code> {{ tr('开头的站内路径，传空串清除。') }}</div>
          <SupportChannelsEditor v-if="savedSite" v-model="siteForm.supportChannels" v-model:busy="resizingImage" :disabled="siteSaving" />
          <ElAlert v-if="siteError" type="error" :closable="false" show-icon role="alert">{{ siteError }}</ElAlert>
          <div class="card-form-footer">
            <ElButton native-type="submit" class="btn btn-primary" :disabled="!savedSite || siteSaving || siteLoading || resizingImage">
              <Save :size="14" /> {{ siteSaving ? tr('保存中…') : tr('保存白标设置') }}
            </ElButton>
          </div>
        </div>
      </form>
    </section>

    <!-- 2C. Cloudflare Turnstile Settings (security) -->
    <section v-else-if="tab === 'turnstile'" class="card">
      <form @submit.prevent="saveTurnstileSettings">
        <div class="card-header">
          <div>
            <h2 style="display: inline-flex; align-items: center; gap: 6px">
              <ShieldCheck :size="15" style="color: var(--accent)" />
              <span>{{ tr('Cloudflare Turnstile 人机验证') }}</span>
            </h2>
            <div class="sub">{{ tr('按业务场景开关人机验证；关闭时门户零外部脚本加载。验证密钥加密托管存储，页面仅展示掩码与版本。') }}</div>
          </div>
          <div style="display: flex; gap: 8px">
            <ElButton class="btn btn-sm" :aria-busy="turnstileLoading" :disabled="turnstileLoading" @click="loadTurnstileSettings"><RefreshCw :size="13" /> {{ tr('刷新') }}</ElButton>
          </div>
        </div>
        <div class="card-body form-grid" style="row-gap: 14px; max-width: 820px">
          <div class="switch-row-box form-wide">
            <label for="ts-enabled" class="switch-row-label"><strong>{{ tr('启用 Turnstile 人机验证') }}</strong>{{ tr('（启用前须先配置 Site Key 与 Secret Key）') }}</label>
            <ElSwitch id="ts-enabled" v-model="turnstileForm.enabled" :aria-label="tr('启用 Turnstile 人机验证')" />
          </div>

          <div class="field">
            <label for="ts-site-key">{{ tr('Site Key') }}</label>
            <ElInput id="ts-site-key" v-model="turnstileForm.siteKey" class="mono" maxlength="256" :placeholder="tr('如：{0}', '0x4AAAAAA...')" />
            <span class="field-focus-tip">{{ tr('Cloudflare 公开站点密钥') }}</span>
          </div>
          <div class="field">
            <label for="ts-secret-key">{{ tr('Secret Key') }}</label>
            <ElInput
              id="ts-secret-key"
              v-model="turnstileForm.secretKey"
              class="mono"
              type="password"
              show-password
              autocomplete="new-password"
              :disabled="turnstileForm.clearSecretKey"
              :placeholder="tr('输入新密钥覆盖，留空保留')"
            />
            <span class="field-focus-tip">{{ tr('仅用于写入，不回显明文；留空保留原值') }}</span>
            <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: 2px">
              <ElTag :type="turnstileMeta.secretKeyConfigured ? 'success' : 'info'" effect="light" size="small">
                {{ turnstileMeta.secretKeyConfigured ? tr('已配置 {0}{1}', turnstileMeta.secretKeyMask || '****', turnstileMeta.secretKeyVersion ? ` (${turnstileMeta.secretKeyVersion})` : '') : tr('未配置') }}
              </ElTag>
              <ElCheckbox
                v-if="turnstileMeta.secretKeyConfigured"
                v-model="turnstileForm.clearSecretKey"
                class="switch-label"
                @change="checked => { if (checked) turnstileForm.secretKey = '' }"
              >
                {{ tr('清除已托管的 Secret Key') }}
              </ElCheckbox>
            </div>
          </div>

          <fieldset class="form-wide protected-actions">
            <legend>{{ tr('保护场景开关') }}</legend>
            <div class="switch-row-box">
              <div class="field switch-label">
                <label for="ts-protect-signup">{{ tr('邮箱注册发码') }}</label>
                <ElSwitch id="ts-protect-signup" v-model="turnstileForm.protectSignup" />
              </div>
              <div class="field switch-label">
                <label for="ts-protect-reset">{{ tr('找回密码发码') }}</label>
                <ElSwitch id="ts-protect-reset" v-model="turnstileForm.protectPasswordReset" />
              </div>
              <div class="field switch-label">
                <label for="ts-protect-checkin">{{ tr('每日签到领取') }}</label>
                <ElSwitch id="ts-protect-checkin" v-model="turnstileForm.protectCheckin" />
              </div>
            </div>
          </fieldset>

          <div class="field form-wide">
            <label for="ts-hosts">{{ tr('允许主机名白名单') }}</label>
            <ElInput id="ts-hosts" v-model="turnstileForm.allowedHostnamesText" class="mono" type="textarea" :rows="3" :placeholder="tr('如：{0}', 'portal.example.com\nai.example.com')" />
            <span class="field-focus-tip">{{ tr('每行或逗号分隔，最多 64 个域名') }}</span>
            <span class="hint">{{ tr('仅填完整 ASCII 域名，勿包含协议、端口或路径；用于校验 Cloudflare 回执中的 hostname 防跨站重放。') }}</span>
          </div>

          <ElAlert class="form-wide" v-if="turnstileError" type="error" :closable="false" show-icon role="alert">{{ turnstileError }}</ElAlert>
          <div class="card-form-footer form-wide">
            <ElButton native-type="submit" class="btn btn-primary" :disabled="turnstileSaving || turnstileLoading">
              <Save :size="14" /> {{ turnstileSaving ? tr('保存中…') : tr('保存验证配置') }}
            </ElButton>
          </div>
        </div>
      </form>
    </section>

    <!-- 3. Model Key Headers -->
    <section v-else-if="tab === 'headers'" class="card">
      <div class="card-header">
        <div>
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <KeyRound :size="15" style="color: var(--accent)" />
            <span>{{ tr('公开入口 Model Key 认证头配置') }}</span>
            <ContextTip
              :title="tr('requiredHeaders 与 additionalHeaders 区别')"
              :sections="[
                {
                  heading: tr('两项策略如何生效'),
                  items: [
                    tr('requiredHeaders（必须携带）：留空时默认放行标准 Authorization: Bearer；一旦填写，调用方必须使用清单内指定的头名传 Key，否则直接拒绝。'),
                    tr('additionalHeaders（额外放行）：保留标准认证头的同时，额外允许客户端通过自定义头（如 x-api-key、x-goog-api-key）传递同一 Model Key。'),
                  ],
                },
              ]"
            />
          </h2>
          <div class="sub">{{ tr('控制 Gateway 公开前缀') }} <code class="mono">/v1/**</code>{{ tr('、') }}<code class="mono">/v1beta/**</code> {{ tr('等接受的凭据头名称（每组最多 16 个，清空即传空数组清除）。') }}</div>
        </div>
        <ElButton class="btn btn-sm btn-primary" :disabled="headersSaving" @click="saveKeyHeaders">
          <Save :size="13" /> {{ headersSaving ? tr('保存中…') : tr('保存配置') }}
        </ElButton>
      </div>
      <div class="card-body grid-2">
        <div class="field">
          <label>{{ tr('必须携带的认证头') }}</label>
          <ElInput v-model="headersForm.requiredText" class="mono" type="textarea" :rows="5" :placeholder="tr('每行一个，留空则不限定')" />
          <span class="field-focus-tip">{{ tr('每行一个，最多 16 项；留空默认接受 Authorization: Bearer') }}</span>
        </div>
        <div class="field">
          <label>{{ tr('额外放行的认证头') }}</label>
          <ElInput v-model="headersForm.additionalText" class="mono" type="textarea" :rows="5" :placeholder="tr('如：{0}', 'x-api-key\nx-goog-api-key\nX-Custom-Gateway-Key')" />
          <span class="field-focus-tip">{{ tr('每行一个，最多 16 项') }}</span>
        </div>
      </div>
    </section>

    <!-- 4. Global Model API Base URL -->
    <section v-else-if="tab === 'baseUrl'" class="card">
      <div class="card-header">
        <div>
          <h2><Globe :size="15" style="color: var(--accent)" /> {{ tr('公开模型 API 展示基址') }}</h2>
          <div class="sub">{{ tr('用于门户模型广场、API Keys 接入向导及总览快速接入代码片段（后台与门户 Playground 自身调用仍固定同源）。') }}</div>
        </div>
      </div>
      <div class="card-body form-stack" style="row-gap: 14px; max-width: 720px">
        <div class="field">
          <label>{{ tr('模型 API 地址') }}</label>
          <div class="field-action">
            <ElInput v-model="baseUrlForm.baseUrl" class="mono" :placeholder="tr('如：{0}', '/gateway/')" />
            <ElButton class="btn btn-primary" :disabled="baseUrlSaving" @click="saveBaseUrl">
              <Save :size="14" /> {{ baseUrlSaving ? tr('保存中…') : tr('保存地址') }}
            </ElButton>
          </div>
          <span class="field-focus-tip">{{ tr('支持相对路径（如 /gateway/）或完整地址（如 https://api.example.com/）') }}</span>
        </div>
        <div class="field">
          <label>{{ tr('连通性自检源站') }}</label>
          <div class="field-action">
            <ElInput v-model="baseUrlForm.origin" class="mono" :placeholder="tr('如：{0}', 'https://gateway.example.com')" />
            <ElButton class="btn" :disabled="baseUrlChecking" @click="checkBaseUrl">
              <CheckCircle2 :size="14" /> {{ baseUrlChecking ? tr('探测中…') : tr('发起连通检查') }}
            </ElButton>
          </div>
          <span class="field-focus-tip">{{ tr('可选，留空默认使用服务端或当前源站') }}</span>
        </div>
        <ElAlert v-if="baseUrlCheckResult" :type="baseUrlCheckResult.ok ? 'success' : 'error'" :closable="false" show-icon>
          <strong>{{ baseUrlCheckResult.ok ? tr('探测通过') : tr('探测失败') }}</strong>
          {{ tr('（code:') }} <code class="mono">{{ baseUrlCheckResult.code }}</code>{{ tr('，HTTP {0}）—', baseUrlCheckResult.httpStatus) }}
          <code class="mono">{{ baseUrlCheckResult.checkedUrl }}</code>
        </ElAlert>
      </div>
    </section>

    <!-- 5. System Prompt Prefixes -->
    <section v-else-if="tab === 'prefixes'" class="card">
      <div class="card-header">
        <div>
          <h2><MessageSquarePlus :size="15" style="color: var(--accent)" /> {{ tr('出站系统提示词前缀注入') }}</h2>
          <div class="sub">{{ tr('支持按') }} <code class="mono">global</code> / <code class="mono">team</code> / <code class="mono">user</code> / <code class="mono">public_model</code> / <code class="mono">endpoint</code> {{ tr('分层注入系统提示词前缀。') }}</div>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 16px">
        <form class="prefix-editor form-grid" @submit.prevent="savePrefix">
          <div class="field">
            <label for="prefix-scope">{{ tr('作用域') }}</label>
            <ElSelect
              id="prefix-scope"
              v-model="prefixForm.scope"
              :aria-label="tr('作用域')"
              popper-class="zw-select-popper"
            >
              <ElOption value="global" :label="tr('global（全站默认）')" />
              <ElOption value="team" :label="tr('team（团队 ID）')" />
              <ElOption value="user" :label="tr('user（用户 ID）')" />
              <ElOption value="public_model" :label="tr('public_model（公开模型名）')" />
              <ElOption value="endpoint" :label="tr('接入点 ID（endpoint）')" />
            </ElSelect>
          </div>
          <div class="field">
            <label>{{ tr('作用目标') }}</label>
            <CatalogPicker v-if="prefixPage" :key="prefixForm.scope" v-model="prefixForm.target" :label="tr('选择作用对象')" :load-page="prefixPage" name-first />
            <HistoryFilter v-else v-model="prefixForm.target" :label="tr('目标 ID')" :disabled="prefixForm.scope === 'global'"
              :placeholder="prefixForm.scope === 'global' ? tr('全站默认') : tr('请输入目标 ID')" />
            <span class="field-focus-tip">{{ prefixForm.scope === 'global' ? tr('全局作用域无需填写目标') : tr('非全局作用域必填') }}</span>
          </div>
          <div class="field form-wide">
            <label>{{ tr('前置系统提示词内容') }}</label>
            <ElInput v-model="prefixForm.prefix" type="textarea" :rows="3" :placeholder="tr('输入要注入在 system prompt 最前方的内容…')" required />
          </div>
          <div class="form-wide">
            <ElButton native-type="submit" class="btn btn-primary btn-sm" :disabled="prefixSaving || (prefixForm.scope !== 'global' && !prefixForm.target.trim())">
              <Save :size="13" /> {{ prefixSaving ? tr('保存中…') : tr('保存 / 覆盖前缀') }}
            </ElButton>
          </div>
        </form>

        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="prefixes" :row-key="row => `${row.scope}:${row.target || ''}`"
            :empty-text="tr('暂未配置任何系统提示词前缀')">
            <ElTableColumn :label="tr('作用域')">
              <template #default="{ row }">
                <ElTag type="primary" effect="light" size="small" class="mono">{{ row.scope }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('目标')">
              <template #default="{ row }"><div class="mono">{{ row.target || tr('（全局）') }}</div></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('前置内容')">
              <template #default="{ row }">
                <div style="font-size: 12.5px; max-width: 520px; white-space: pre-wrap">{{ row.prefix }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')">
              <template #default="{ row }">
                <RowDelete :disabled="prefixSaving" :message="tr('确认删除「{0}」的系统提示词前缀？', row.target || tr('（全局）'))"
                  @confirm="removePrefix(row)" />
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </div>
    </section>

    <!-- Bulk Import Operators Modal (1B) -->
    <ElDialog
      v-model="importOpOpen"
      :title="tr('批量导入运营账号')"
      width="720px"
      class="zw-dialog"
      :before-close="handleImportBeforeClose"
      append-to-body
    >
      <div class="modal-body" style="padding: 0">
        <ElAlert type="info" :closable="false" show-icon>
          {{ tr('支持同时批准 SSO 绑定。') }} {{ tr('单批 1～200 行、≤ 1 MiB。CSV 多项权限用') }} <code class="mono">|</code> {{ tr('分隔；免后台本地密码时传') }} <code class="mono">localPasswordEnabled=false</code> + <code class="mono">providerId,externalSubject,adminLoginApproved=true</code>{{ tr('。先预检再提交，单行出错整批回滚。') }}
        </ElAlert>
        <div class="filter-bar">
          <ElSegmented v-model="opImportFormat" size="small" :options="[{ value: 'json', label: 'JSON' }, { value: 'csv', label: 'CSV' }]" :aria-label="tr('类型')" />
          <ElButton size="small" native-type="button" @click="loadOpSample('json')">{{ tr('载入 SSO JSON 示例') }}</ElButton>
          <ElButton size="small" native-type="button" @click="loadOpSample('csv')">{{ tr('载入 SSO CSV 示例') }}</ElButton>
          <label class="el-button el-button--small" style="cursor: pointer; margin: 0">
            {{ tr('选择文件') }}
            <input type="file" accept=".json,.csv,application/json,text/csv" style="display: none" @change="onOpFileSelected" />
          </label>
        </div>
        <ElAlert v-if="proposedImport" type="warning" :closable="false" show-icon role="group">
          <div class="import-confirm">
            <span style="overflow-wrap:anywhere">{{ tr('用「{0}」替换当前导入草稿？', proposedImport.name) }}</span>
            <ElButton size="small" native-type="button" @click="proposedImport = null">{{ tr('取消') }}</ElButton>
            <ElButton size="small" type="primary" native-type="button" @click="replaceImport(proposedImport)">{{ tr('替换草稿') }}</ElButton>
          </div>
        </ElAlert>
        <ElInput
          v-model="opImportText"
          class="mono"
          type="textarea"
          :rows="9"
          :placeholder="opImportFormat === 'json' ? tr('输入 JSON 数组或 { &quot;items&quot;: [...] }') : 'login,permissions,localPasswordEnabled,providerId,externalSubject,adminLoginApproved'"
        />
        <div v-if="opImportResult" style="display: flex; flex-direction: column; gap: 8px">
          <ElAlert :type="opImportResult.dryRun ? 'info' : 'success'" :closable="false" show-icon>
            <strong>{{ opImportResult.dryRun ? tr('预检通过（尚未保存）') : tr('批量导入成功') }}</strong> {{ tr('· 共 {0} 条', opImportResult.rowCount) }}
          </ElAlert>
          <div class="table-wrap">
            <ElTable :data="opImportResult.items || []" class="zw-table">
              <ElTableColumn :label="tr('行号')" prop="index" width="76" class-name="num" />
              <ElTableColumn :label="tr('类型')" prop="type" min-width="110" class-name="mono" />
              <ElTableColumn label="User ID" prop="id" min-width="180" class-name="mono" />
              <ElTableColumn :label="tr('状态')" min-width="110">
                <template #default="{ row: it }">
                  <ElTag :type="it.changed ? 'primary' : 'info'" effect="light" size="small">{{ it.changed ? tr('新建/更新') : tr('重放无变更') }}</ElTag>
                </template>
              </ElTableColumn>
            </ElTable>
          </div>
        </div>
      </div>
      <template #footer>
        <ElButton native-type="button" @click="closeImport">{{ tr('关闭') }}</ElButton>
        <ElButton native-type="button" :disabled="opImportBusy || !!proposedImport || !opImportText.trim()" @click="runOperatorImport(true)">
          {{ opImportBusy ? tr('预检中…') : tr('预检') }}
        </ElButton>
        <ElButton type="primary" native-type="button" :disabled="opImportBusy || !!proposedImport || !opImportResult?.dryRun" @click="runOperatorImport(false)">
          {{ opImportBusy ? tr('提交中…') : tr('确认整批提交') }}
        </ElButton>
      </template>
    </ElDialog>

    <!-- Create Operator Modal -->
    <EditorDialog ref="createOpDialog" class="modal">
      <form class="modal-inner" @submit.prevent="submitCreateOperator">
        <div class="modal-header">
          <h3>{{ tr('新建命名运维账号') }}</h3>
          <ElButton :aria-label="tr('关闭')" class="btn btn-ghost btn-sm btn-icon" @click="createOpDialog?.close()"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <div class="field">
            <label>{{ tr('运维登录名') }}</label>
            <ElInput v-model="opForm.login" class="mono" required :placeholder="tr('如 ops.alice')" />
          </div>
          <div class="field">
            <label>{{ tr('后台登录密码') }}</label>
            <ElInput v-model="opForm.password" type="password" show-password minlength="12" required />
            <span class="field-focus-tip">{{ tr('至少 12 个字符') }}</span>
          </div>
          <div class="field">
            <label>{{ tr('关联门户账号方式') }}</label>
            <div class="tabs" style="margin: 0">
              <button type="button" class="tab-btn" :class="{ active: opForm.portalMode === 'new' }" @click="opForm.portalMode = 'new'">{{ tr('同时新建门户用户') }}</button>
              <button type="button" class="tab-btn" :class="{ active: opForm.portalMode === 'existing' }" @click="opForm.portalMode = 'existing'">{{ tr('绑定已有门户用户') }}</button>
            </div>
          </div>
          <div v-if="opForm.portalMode === 'new'" class="field">
            <label>{{ tr('新建门户登录密码') }}</label>
            <ElInput v-model="opForm.portalPassword" type="password" show-password minlength="12" required />
            <span class="field-focus-tip">{{ tr('至少 12 个字符') }}</span>
          </div>
          <div v-else class="field">
            <label>{{ tr('门户用户 ID') }}</label>
            <CatalogPicker v-if="portalUsers" v-model="opForm.userId" :label="tr('选择门户用户')" :load-page="portalUsers" name-first />
            <HistoryFilter v-else v-model="opForm.userId" :label="tr('门户用户 ID')" required />
          </div>
          <div class="field">
            <label>{{ tr('初始权限域') }}</label>
            <div style="display: flex; flex-wrap: wrap; gap: 8px">
              <ElCheckbox
                v-for="s in ALL_ADMIN_SCOPES"
                :key="s"
                class="perm-chip"
                :class="{ active: opForm.permissions.includes(s) }"
                :model-value="opForm.permissions.includes(s)"
                @update:model-value="toggleFormPerm(s)"
              >
                {{ scopeLabels[s] }} ({{ s }})
              </ElCheckbox>
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="createOpDialog?.close()">{{ tr('取消') }}</ElButton>
          <ElButton native-type="submit" class="btn btn-primary" :disabled="!opForm.permissions.length || (opForm.portalMode === 'existing' && !opForm.userId.trim())">{{ tr('创建运维账号') }}</ElButton>
        </div>
      </form>
    </EditorDialog>
  </div>
</template>

<style scoped>
.site-scenario { margin-top: 16px; }
.import-confirm { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.settings-sub-tabs { display: inline-flex; flex-wrap: wrap; align-self: flex-start; max-width: 100%; margin-bottom: 14px; }
.operators-table :deep(:is(th, td).el-table__cell) { padding: 8px 6px; font-size: 12px; }
.operators-table :deep(.scope-col .cell) { white-space: nowrap; }
.grid-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; }
@media (max-width: 820px) { .grid-2 { grid-template-columns: 1fr; } }
.brand-preview-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 14px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--surface-subtle);
}
.brand-preview-icon {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  background: linear-gradient(180deg, #1d1d1f 0%, #3a3a3c 100%);
  color: #fff;
  display: grid;
  place-items: center;
  overflow: hidden;
  flex-shrink: 0;
}
.brand-preview-icon img {
  width: 100%;
  height: 100%;
  object-fit: cover;
  display: block;
}
.switch-row-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 14px;
  border-radius: 10px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: 13px;
}
.switch-row-label {
  flex: 1;
  min-width: 0;
  cursor: pointer;
}
.switch-label { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; cursor: pointer; }
.switch-label > label { cursor: pointer; }
.protected-actions { min-width: 0; margin: 0; padding: 0; border: 0; }
.protected-actions legend { padding: 0; margin-bottom: 5px; color: var(--text-secondary); font-size: 12px; font-weight: 500; }
.protected-actions .switch-row-box { justify-content: flex-start; gap: 8px 18px; flex-wrap: wrap; }
.protected-actions .switch-label { flex-direction: row; }
.prefix-editor { padding: 14px; border-radius: 10px; background: var(--surface-subtle); border: 1px solid var(--border-subtle); row-gap: 10px; }
.perm-chip { display: inline-flex; align-items: center; gap: 5px; padding: 5px 10px; border-radius: 8px; border: 1px solid var(--border); background: var(--surface-subtle); font-size: 12px; cursor: pointer; }
.perm-chip.active { background: var(--accent-soft); border-color: var(--accent); color: var(--accent); font-weight: 600; }
.audit-route { word-break: normal; overflow-wrap: anywhere; text-wrap: pretty; }
.audit-table :deep(:is(th, td).el-table__cell) {
  padding: 9px 10px;
}
.audit-filter-panel {
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.audit-filter-grid .field { flex: 0 0 auto; min-width: 0; margin: 0; }
.audit-filter-grid .af-sm :deep(.el-select),
.audit-filter-grid .af-sm :deep(.el-input) { width: 152px; }
.audit-filter-grid .af-md :deep(.el-input) { width: 176px; }
.audit-filter-grid .af-lg :deep(.el-input) { width: 210px; }
.audit-actions { display: flex; align-items: center; gap: 8px; margin-left: auto; flex-shrink: 0; }
.card-form-footer { display: flex; justify-content: flex-end; gap: 8px; padding-top: 6px; border-top: 1px solid var(--border-subtle); }
.summary-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.summary-chip {
  display: inline-block;
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: 11px;
  word-break: break-all;
}
@media (max-width: 720px) {
  .audit-filter-grid .af-sm,
  .audit-filter-grid .af-md,
  .audit-filter-grid .af-lg { flex: 1 1 100%; width: 100%; }
  .audit-filter-grid .af-sm :deep(.el-select),
  .audit-filter-grid .af-sm :deep(.el-input),
  .audit-filter-grid .af-md :deep(.el-input),
  .audit-filter-grid .af-lg :deep(.el-input) { width: 100%; }
}
</style>
