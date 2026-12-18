<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { CheckCircle2, Globe, KeyRound, MessageSquarePlus, Palette, Plus, RefreshCw, Save, Shield, ShieldCheck, Trash2, Upload, UserCheck, X } from 'lucide-vue-next'
import { ALL_ADMIN_SCOPES, adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import MailDeliveryTest from '../components/MailDeliveryTest.vue'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import ContextTip from '../components/ContextTip.vue'
import PaginationBar from '../components/PaginationBar.vue'
import { buildSiteSettingsPayload, buildTurnstilePayload, createRelativeRange, resolveTimeRange } from '../utils/format.js'

const emit = defineEmits(['toast'])

const scopeLabels = {
  catalog: '目录/路由/出站',
  accounts: '租户/团队',
  security: '运维账号/安全',
  pricing: '定价策略',
  finance: '账务/钱包',
  audit: '审计/可观测',
  operations: '运维/存储/集群',
}

const availableTabs = computed(() => {
  const list = []
  if (hasPerm('security')) list.push({ id: 'operators', label: '运维账号与权限' })
  if (hasPerm('audit')) list.push({ id: 'audit', label: '操作审计日志' })
  if (hasPerm('operations')) list.push({ id: 'site', label: '站点白标' })
  if (hasAnyPerm(['security', 'accounts'])) list.push({ id: 'mail', label: '邮件试发' })
  if (hasPerm('security')) list.push({ id: 'turnstile', label: '人机验证 (Turnstile)' })
  if (hasPerm('security')) list.push({ id: 'headers', label: 'Model Key 认证头' })
  if (hasPerm('operations')) list.push({ id: 'baseUrl', label: '公开模型 API 地址' })
  if (hasPerm('catalog')) list.push({ id: 'prefixes', label: '系统提示词前缀' })
  return list
})

const tab = ref('operators')
watch(availableTabs, (list) => {
  if (list.length && !list.some(t => t.id === tab.value)) tab.value = list[0].id
}, { immediate: true })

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

// 1B. Bulk Operator Import
const importOpDialog = ref(null)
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

function loadOpSample(fmt) {
  opImportFormat.value = fmt
  opImportText.value = fmt === 'csv' ? OP_SAMPLE_CSV : OP_SAMPLE_JSON
  opImportResult.value = null
}

function onOpFileSelected(event) {
  const file = event.target?.files?.[0]
  if (!file) return
  if (file.size > 1024 * 1024) {
    emit('toast', '单批导入文件不能超过 1 MiB', 'warn')
    return
  }
  if (file.name.toLowerCase().endsWith('.csv')) opImportFormat.value = 'csv'
  else if (file.name.toLowerCase().endsWith('.json')) opImportFormat.value = 'json'
  file.text().then(text => {
    opImportText.value = text
    opImportResult.value = null
  }).catch(() => emit('toast', '读取文件失败', 'danger'))
}

async function runOperatorImport(dryRun) {
  const raw = opImportText.value.trim()
  if (!raw) { emit('toast', '请先粘贴或上传运营员导入数据', 'warn'); return }
  let payload = raw
  if (opImportFormat.value === 'json') {
    try { payload = JSON.parse(raw) } catch { emit('toast', 'JSON 格式错误，请检查语法', 'danger'); return }
  }
  opImportBusy.value = true
  try {
    const res = await controlApi.importOperators(payload, { dryRun, format: opImportFormat.value })
    opImportResult.value = res
    emit('toast', dryRun ? `预检通过（共 ${res.rowCount} 条），确认后可提交` : `运营账号批量导入完成（${res.rowCount} 条）`)
    if (!dryRun) await loadOperators()
  } catch (e) {
    emit('toast', e.message || '运营账号批量导入失败（整批已回滚）', 'danger')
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
    emit('toast', '已创建命名运维账号并关联门户身份')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function toggleOpScope(op, scope, enabled) {
  try {
    await controlApi.setOperatorScope(op.userId, scope, enabled)
    await loadOperators()
    emit('toast', `已${enabled ? '授予' : '收回'} ${op.login} 的 ${scope} 权限`)
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function toggleOpStatus(op, enabled) {
  try {
    await controlApi.setOperatorStatus(op.userId, enabled)
    await loadOperators()
    emit('toast', `已${enabled ? '启用' : '停用'}运维账号 ${op.login}`)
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
const auditWindow = computed(() => resolveTimeRange(auditRange.value, { timeZone: tz.value }))
const auditMaxDays = computed(() => (auditFilter.q.trim() ? 7 : 93))
const auditValid = computed(() => auditWindow.value.durationMs > 0 && auditWindow.value.days <= auditMaxDays.value)
const auditRows = ref([])
const auditLoading = ref(false)
const auditHasMore = ref(false)

function actorTypeBadge(actorType) {
  if (actorType === 'operator') return { label: '运营员', cls: 'badge-brand' }
  if (actorType === 'portal_user') return { label: '门户用户', cls: 'badge-info' }
  if (actorType === 'sync_job') return { label: '目录同步', cls: 'badge-warn' }
  if (actorType === 'system') return { label: '系统', cls: '' }
  return { label: actorType || '运营员', cls: '' }
}

function auditStatusBadge(status) {
  const n = Number(status)
  if (n === -1) return { label: '进行中 / 中断', cls: 'badge-warn' }
  if (n >= 200 && n < 300) return { label: String(n), cls: 'badge-ok' }
  if (n >= 400) return { label: String(n), cls: 'badge-danger' }
  return { label: status == null ? '—' : String(status), cls: '' }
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
  if (!hasPerm('audit')) return
  if (!auditValid.value) {
    emit('toast', auditFilter.q.trim() ? '带关键字搜索时时间跨度不能超过 7 天，请缩小时间窗' : '查询时间窗不能超过 93 天', 'warn')
    return
  }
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
    auditRows.value = reset ? list : [...auditRows.value, ...list]
    auditHasMore.value = list.length >= 50
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    auditLoading.value = false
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
    emit('toast', '每组认证头最多配置 16 项', 'danger')
    return
  }
  headersSaving.value = true
  try {
    await controlApi.saveModelKeyHeaders({ requiredHeaders, additionalHeaders })
    emit('toast', 'Model Key 认证头策略已保存（留空传 [] 即清除）')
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
    emit('toast', '公开模型 API 基址已保存')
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
    emit('toast', '非全局作用域须填写目标 ID', 'danger')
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
    emit('toast', '系统提示词前缀已保存')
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
    emit('toast', '已删除该作用域前缀')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

// 6. Site White-Label Settings (operations)
const siteLoading = ref(false)
const siteSaving = ref(false)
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
})

async function loadSiteSettings() {
  if (!hasPerm('operations')) return
  siteLoading.value = true
  siteError.value = ''
  try {
    const res = await controlApi.getSiteSettings()
    Object.assign(siteForm, {
      siteName: res?.siteName || 'Zooway',
      siteSubtitle: res?.siteSubtitle || '',
      logoUrl: res?.logoUrl || '',
      faviconUrl: res?.faviconUrl || '',
      footerText: res?.footerText || '',
      termsUrl: res?.termsUrl || '',
      privacyUrl: res?.privacyUrl || '',
      supportUrl: res?.supportUrl || '',
    })
  } catch (e) {
    siteError.value = e.message || '加载站点白标设置失败'
  } finally {
    siteLoading.value = false
  }
}

async function saveSiteSettings() {
  siteError.value = ''
  let payload
  try {
    payload = buildSiteSettingsPayload(siteForm)
  } catch (e) {
    siteError.value = e.message
    return
  }
  siteSaving.value = true
  try {
    const saved = await controlApi.saveSiteSettings(payload)
    Object.assign(siteForm, saved)
    emit('toast', '站点白标配置已保存并立即生效')
  } catch (e) {
    siteError.value = e.message || '保存站点白标配置失败'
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
    turnstileError.value = e.message || '加载人机验证配置失败'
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
    emit('toast', 'Cloudflare Turnstile 配置已保存')
  } catch (e) {
    turnstileError.value = e.message || '保存 Turnstile 配置失败'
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
watch([opPage, opPageSize], () => { if (tab.value === 'operators') loadOperators() })
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>系统设置、运维账号与操作审计</h1>
        <p>管理 7 域命名运维账号与权限、查阅操作审计、配置入口 Model Key 认证头、公开模型 API 地址及系统提示词前缀。</p>
      </div>
      <div class="tabs" style="margin: 0">
        <button v-for="t in availableTabs" :key="t.id" type="button" class="tab-btn" :class="{ active: tab === t.id }" @click="tab = t.id">
          {{ t.label }}
        </button>
      </div>
    </div>

    <MailDeliveryTest v-if="tab === 'mail' && hasAnyPerm(['security', 'accounts'])" :key="adminSession.mode + adminSession.userId" />

    <!-- 1. Operators -->
    <section v-if="tab === 'operators'" class="card">
      <div class="card-header">
        <div>
          <h2><UserCheck :size="15" style="color: var(--accent)" /> 命名运维账号与 7 域权限</h2>
          <div class="sub">每次后台操作实时校验当前权限；新建运维账号同事务关联门户用户与专属测试 Key。</div>
        </div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <button type="button" class="btn btn-sm" :disabled="opLoading" @click="loadOperators"><RefreshCw :size="13" /> 刷新</button>
          <button type="button" class="btn btn-sm btn-soft" @click="opImportResult = null; importOpDialog?.showModal()"><Upload :size="13" /> 批量导入运营员</button>
          <button type="button" class="btn btn-sm btn-primary" @click="createOpDialog?.showModal()"><Plus :size="13" /> 新建运维账号</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>运维登录名 / User ID</th>
              <th>账号状态</th>
              <th v-for="s in ALL_ADMIN_SCOPES" :key="s" style="text-align: center">{{ scopeLabels[s] }}<div class="mono" style="font-size: 10.5px; font-weight: 400">{{ s }}</div></th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="op in operators" :key="op.userId">
              <td>
                <div style="font-weight: 600">{{ op.login }}</div>
                <div
                  class="mono"
                  style="font-size: 11px; color: var(--text-muted); max-width: 175px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap"
                  :title="op.userId"
                >
                  {{ op.userId }}
                </div>
              </td>
              <td style="white-space: nowrap">
                <label class="switch-label" style="white-space: nowrap">
                  <input type="checkbox" class="switch" :checked="op.enabled !== false" @change="toggleOpStatus(op, $event.target.checked)" />
                  <span>{{ op.enabled !== false ? '启用' : '已停用' }}</span>
                </label>
              </td>
              <td v-for="s in ALL_ADMIN_SCOPES" :key="s" style="text-align: center">
                <input
                  type="checkbox"
                  :checked="(op.permissions || []).includes(s)"
                  @change="toggleOpScope(op, s, $event.target.checked)"
                />
              </td>
            </tr>
            <tr v-if="!operators.length">
              <td colspan="9" class="empty-state">暂无运维账号记录</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-if="opTotal > opPageSize || opPage > 1" v-model:page="opPage" v-model:page-size="opPageSize" :total="opTotal" />
    </section>

    <!-- 2. Unified Operation Audit (1A) -->
    <section v-else-if="tab === 'audit'" class="card">
      <div class="card-header">
        <div>
          <h2><Shield :size="15" style="color: var(--accent)" /> 统一操作审计日志（永久按月分区）</h2>
          <div class="sub">覆盖运营员、门户关键操作与目录同步；常规筛选最长 93 天，带关键字 <code class="mono">q</code> 时最长 7 天，按 <code class="mono">before</code> 游标增量翻页。</div>
        </div>
        <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <TimeRangePicker
            v-model="auditRange"
            align="left"
            :presets="auditPresets"
            :time-zone="tz"
            :max-days="93"
          />
          <button type="button" class="btn btn-sm btn-primary" :disabled="auditLoading || !auditValid" @click="loadAudit(true)">查询</button>
        </div>
      </div>
      <div class="card-pad" style="border-bottom: 1px solid var(--border-subtle); display: flex; flex-direction: column; gap: 10px">
        <div class="audit-filter-grid">
          <select v-model="auditFilter.actorType" class="select">
            <option value="">全部操作者类型</option>
            <option value="operator">运营员 (operator)</option>
            <option value="portal_user">门户用户 (portal_user)</option>
            <option value="sync_job">目录同步 (sync_job)</option>
            <option value="system">系统 (system)</option>
          </select>
          <input v-model="auditFilter.action" class="input mono" placeholder="动作，如 user.disabled / api_key.created" />
          <input v-model="auditFilter.teamId" class="input mono" placeholder="团队 UUID（可选）" />
          <input v-model="auditFilter.userId" class="input mono" placeholder="操作人 userId（可选）" />
          <input v-model="auditFilter.targetType" class="input mono" placeholder="目标类型，如 user / team / api_key" />
          <input v-model="auditFilter.targetId" class="input mono" placeholder="目标 ID（可选）" />
          <input v-model="auditFilter.q" class="input" placeholder="关键字搜索 q（最长 7 天）" style="grid-column: span 2" />
        </div>
        <div v-if="!auditValid && auditFilter.q.trim()" class="alert alert-warn" style="margin: 0">
          带关键字 <code class="mono">q</code> 查询最多跨越 <strong>7 天</strong>（当前已选 {{ auditWindow.days }} 天），请缩小右上角时间窗后查询。
        </div>
      </div>
      <div class="table-wrap">
        <table class="data-table audit-table">
          <thead>
            <tr>
              <th>ID / 时间</th>
              <th>操作人 / 来源 IP</th>
              <th>动作与结果</th>
              <th>目标 / 团队</th>
              <th>变更摘要 / Request ID</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in auditRows" :key="row.id">
              <td style="white-space: nowrap">
                <div class="mono num" style="font-weight: 600">#{{ row.id }}</div>
                <div class="num sub">{{ fmtTime(row.createdAt || row.time) }}</div>
              </td>
              <td>
                <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap">
                  <span class="badge" :class="actorTypeBadge(row.actorType).cls">{{ actorTypeBadge(row.actorType).label }}</span>
                  <span style="font-weight: 500; word-break: break-word">{{ row.login || row.operatorLogin || '—' }}</span>
                </div>
                <div class="mono sub" style="word-break: break-all">
                  {{ row.sourceIp || '' }}
                </div>
              </td>
              <td style="word-break: break-word">
                <div style="display: flex; align-items: center; gap: 5px; flex-wrap: wrap">
                  <span class="mono" style="font-weight: 600; font-size: 11.5px">{{ row.action || '—' }}</span>
                  <span v-if="row.status != null" class="badge" :class="auditStatusBadge(row.status).cls">{{ auditStatusBadge(row.status).label }}</span>
                </div>
                <div v-if="row.method || row.route" class="mono sub" style="word-break: break-all">{{ row.method }} {{ row.route }}</div>
              </td>
              <td style="word-break: break-all">
                <div class="mono" style="font-size: 11.5px">
                  <span v-if="row.targetType" class="badge" style="margin-right: 4px">{{ row.targetType }}</span>
                  <span>{{ row.targetId || row.resource || row.target || '—' }}</span>
                </div>
                <div v-if="row.teamId" class="mono sub">团队：…{{ String(row.teamId).slice(-12) }}</div>
              </td>
              <td style="font-size: 11.5px; min-width: 170px">
                <div v-if="formatAuditSummary(row).length" class="summary-chips">
                  <span v-for="(kv, idx) in formatAuditSummary(row)" :key="idx" class="summary-chip mono">
                    <template v-if="kv.k"><strong>{{ kv.k }}:</strong> </template>{{ kv.v }}
                  </span>
                </div>
                <span v-else class="sub">—</span>
                <div v-if="row.requestId" class="mono sub" style="margin-top: 3px; word-break: break-all">{{ row.requestId }}</div>
              </td>
            </tr>
            <tr v-if="!auditRows.length">
              <td colspan="5" class="empty-state">选定区间内暂无审计记录</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="auditHasMore" style="padding: 12px 16px; border-top: 1px solid var(--border-subtle); text-align: center">
        <button type="button" class="btn btn-sm" :disabled="auditLoading" @click="loadAudit(false)">加载更早记录</button>
      </div>
    </section>

    <!-- 2B. Site White-Label Branding (operations) -->
    <section v-else-if="tab === 'site'" class="card">
      <form @submit.prevent="saveSiteSettings">
        <div class="card-header">
          <div>
            <h2 style="display: inline-flex; align-items: center; gap: 6px">
              <Palette :size="15" style="color: var(--accent)" />
              <span>站点白标与品牌配置</span>
            </h2>
            <div class="sub">门户与运营控制台启动时自动水合站名、Logo、Favicon 及页脚条款链接；可选字段留空保存即清除。</div>
          </div>
          <div style="display: flex; gap: 8px">
            <button type="button" class="btn btn-sm" :disabled="siteLoading" @click="loadSiteSettings"><RefreshCw :size="13" /> 刷新</button>
            <button type="submit" class="btn btn-sm btn-primary" :disabled="siteSaving || siteLoading">
              <Save :size="13" /> {{ siteSaving ? '保存中…' : '保存白标设置' }}
            </button>
          </div>
        </div>
        <div class="card-body" style="display: flex; flex-direction: column; gap: 14px; max-width: 820px">
          <div class="brand-preview-bar">
            <div class="brand-preview-icon">
              <img v-if="siteForm.logoUrl && (siteForm.logoUrl.startsWith('http://') || siteForm.logoUrl.startsWith('https://') || (siteForm.logoUrl.startsWith('/') && !siteForm.logoUrl.startsWith('//')))" :src="siteForm.logoUrl" alt="Logo 预览" />
              <Shield v-else :size="16" />
            </div>
            <div style="min-width: 0">
              <div style="font-weight: 650; font-size: 14.5px">{{ siteForm.siteName || 'Zooway' }}</div>
              <div class="sub">{{ siteForm.siteSubtitle || 'Developer Console / Operations Console' }}</div>
            </div>
          </div>

          <div class="grid-2">
            <div class="field">
              <label for="site-name">站点名称 (siteName，必填)</label>
              <input id="site-name" v-model="siteForm.siteName" class="input" maxlength="120" placeholder="Zooway" required />
            </div>
            <div class="field">
              <label for="site-sub">站点副标题 (siteSubtitle，可选)</label>
              <input id="site-sub" v-model="siteForm.siteSubtitle" class="input" maxlength="240" placeholder="Enterprise Token Hub" />
            </div>
          </div>

          <div class="grid-2">
            <div class="field">
              <label for="site-logo">Logo 地址 (logoUrl，留空恢复默认图标)</label>
              <input id="site-logo" v-model="siteForm.logoUrl" class="input mono" placeholder="https://cdn.example.com/logo.svg 或 /assets/logo.svg" />
            </div>
            <div class="field">
              <label for="site-favicon">Favicon 地址 (faviconUrl，可选)</label>
              <input id="site-favicon" v-model="siteForm.faviconUrl" class="input mono" placeholder="/favicon.ico 或 https://cdn.example.com/favicon.png" />
            </div>
          </div>

          <div class="field">
            <label for="site-footer">页脚版权与备案文案 (footerText，留空隐藏)</label>
            <input id="site-footer" v-model="siteForm.footerText" class="input" maxlength="1000" placeholder="© 2026 Acme AI · 沪ICP备XXXXXXXX号" />
          </div>

          <div class="grid-3-site">
            <div class="field">
              <label for="site-terms">服务条款链接 (termsUrl)</label>
              <input id="site-terms" v-model="siteForm.termsUrl" class="input mono" placeholder="/terms 或 https://..." />
            </div>
            <div class="field">
              <label for="site-privacy">隐私政策链接 (privacyUrl)</label>
              <input id="site-privacy" v-model="siteForm.privacyUrl" class="input mono" placeholder="/privacy 或 https://..." />
            </div>
            <div class="field">
              <label for="site-support">帮助支持链接 (supportUrl)</label>
              <input id="site-support" v-model="siteForm.supportUrl" class="input mono" placeholder="/support 或 https://..." />
            </div>
          </div>

          <div class="hint">链接字段仅接受 <code class="mono">http://</code>、<code class="mono">https://</code> 或单斜杠 <code class="mono">/</code> 开头的站内路径，传空串清除。</div>
          <p v-if="siteError" class="alert alert-danger" style="margin: 0">{{ siteError }}</p>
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
              <span>Cloudflare Turnstile 人机验证</span>
            </h2>
            <div class="sub">按业务场景开关人机验证；关闭时门户零外部脚本加载。验证密钥加密托管存储，页面仅展示掩码与版本。</div>
          </div>
          <div style="display: flex; gap: 8px">
            <button type="button" class="btn btn-sm" :disabled="turnstileLoading" @click="loadTurnstileSettings"><RefreshCw :size="13" /> 刷新</button>
            <button type="submit" class="btn btn-sm btn-primary" :disabled="turnstileSaving || turnstileLoading">
              <Save :size="13" /> {{ turnstileSaving ? '保存中…' : '保存验证配置' }}
            </button>
          </div>
        </div>
        <div class="card-body" style="display: flex; flex-direction: column; gap: 14px; max-width: 820px">
          <label class="switch-row-box">
            <span><strong>启用 Turnstile 人机验证</strong>（启用前须先配置 Site Key 与 Secret Key）</span>
            <input v-model="turnstileForm.enabled" type="checkbox" class="switch" role="switch" />
          </label>

          <div class="grid-2">
            <div class="field">
              <label for="ts-site-key">Site Key（公开站点密钥）</label>
              <input id="ts-site-key" v-model="turnstileForm.siteKey" class="input mono" maxlength="256" placeholder="0x4AAAAAA..." />
            </div>
            <div class="field">
              <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px">
                <label for="ts-secret-key" style="margin: 0">Secret Key（写专用，留空保留原值）</label>
                <span class="badge" :class="turnstileMeta.secretKeyConfigured ? 'badge-ok' : ''">
                  {{ turnstileMeta.secretKeyConfigured ? `已配置 ${turnstileMeta.secretKeyMask || '****'}${turnstileMeta.secretKeyVersion ? ` (${turnstileMeta.secretKeyVersion})` : ''}` : '未配置' }}
                </span>
              </div>
              <input
                id="ts-secret-key"
                v-model="turnstileForm.secretKey"
                class="input mono"
                type="password"
                autocomplete="new-password"
                :disabled="turnstileForm.clearSecretKey"
                placeholder="输入新 Secret Key 覆盖，留空保留"
              />
              <label v-if="turnstileMeta.secretKeyConfigured" class="switch-label" style="margin-top: 4px">
                <input v-model="turnstileForm.clearSecretKey" type="checkbox" @change="turnstileForm.clearSecretKey && (turnstileForm.secretKey = '')" />
                <span>清除已托管的 Secret Key</span>
              </label>
            </div>
          </div>

          <div class="field">
            <label>保护场景开关</label>
            <div style="display: flex; gap: 18px; flex-wrap: wrap; padding: 10px 12px; border-radius: 8px; background: var(--surface-subtle); border: 1px solid var(--border-subtle)">
              <label class="switch-label">
                <input v-model="turnstileForm.protectSignup" type="checkbox" class="switch" role="switch" />
                <span>邮箱注册发码 (<code class="mono">protectSignup</code>)</span>
              </label>
              <label class="switch-label">
                <input v-model="turnstileForm.protectPasswordReset" type="checkbox" class="switch" role="switch" />
                <span>找回密码发码 (<code class="mono">protectPasswordReset</code>)</span>
              </label>
              <label class="switch-label">
                <input v-model="turnstileForm.protectCheckin" type="checkbox" class="switch" role="switch" />
                <span>每日签到领取 (<code class="mono">protectCheckin</code>)</span>
              </label>
            </div>
          </div>

          <div class="field">
            <label for="ts-hosts">允许主机名白名单 (allowedHostnames，每行或逗号分隔，最多 64 个)</label>
            <textarea id="ts-hosts" v-model="turnstileForm.allowedHostnamesText" class="textarea mono" rows="3" placeholder="portal.example.com&#10;ai.example.com" />
            <span class="hint">仅填完整 ASCII 域名，勿包含协议、端口或路径；用于校验 Cloudflare 回执中的 hostname 防跨站重放。</span>
          </div>

          <p v-if="turnstileError" class="alert alert-danger" style="margin: 0">{{ turnstileError }}</p>
        </div>
      </form>
    </section>

    <!-- 3. Model Key Headers -->
    <section v-else-if="tab === 'headers'" class="card">
      <div class="card-header">
        <div>
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <KeyRound :size="15" style="color: var(--accent)" />
            <span>公开入口 Model Key 认证头配置</span>
            <ContextTip
              title="requiredHeaders 与 additionalHeaders 区别"
              :sections="[
                {
                  heading: '两项策略如何生效',
                  items: [
                    'requiredHeaders（必须携带）：留空时默认放行标准 Authorization: Bearer；一旦填写，调用方必须使用清单内指定的头名传 Key，否则直接拒绝。',
                    'additionalHeaders（额外放行）：保留标准认证头的同时，额外允许客户端通过自定义头（如 x-api-key、x-goog-api-key）传递同一 Model Key。',
                  ],
                },
              ]"
            />
          </h2>
          <div class="sub">控制 Gateway 公开前缀 <code class="mono">/v1/**</code>、<code class="mono">/v1beta/**</code> 等接受的凭据头名称（每组最多 16 个，清空即传空数组清除）。</div>
        </div>
        <button type="button" class="btn btn-sm btn-primary" :disabled="headersSaving" @click="saveKeyHeaders">
          <Save :size="13" /> {{ headersSaving ? '保存中…' : '保存配置' }}
        </button>
      </div>
      <div class="card-body grid-2">
        <div class="field">
          <label>必须携带的认证头 (requiredHeaders，每行一个)</label>
          <textarea v-model="headersForm.requiredText" class="textarea mono" rows="5" placeholder="留空表示不强制限定特定头（默认接受 Authorization: Bearer）" />
        </div>
        <div class="field">
          <label>额外放行的自定义认证头 (additionalHeaders，每行一个)</label>
          <textarea v-model="headersForm.additionalText" class="textarea mono" rows="5" placeholder="x-api-key&#10;x-goog-api-key&#10;X-Custom-Gateway-Key" />
        </div>
      </div>
    </section>

    <!-- 4. Global Model API Base URL -->
    <section v-else-if="tab === 'baseUrl'" class="card">
      <div class="card-header">
        <div>
          <h2><Globe :size="15" style="color: var(--accent)" /> 公开模型 API 展示基址</h2>
          <div class="sub">用于门户模型广场、API Keys 接入向导及总览快速接入代码片段（后台与门户 Playground 自身调用仍固定同源）。</div>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 14px; max-width: 720px">
        <div class="field">
          <label>模型 API Base URL（相对路径如 <code class="mono">/gateway/</code> 或完整 URL 如 <code class="mono">https://api.example.com/</code>）</label>
          <div style="display: flex; gap: 8px">
            <input v-model="baseUrlForm.baseUrl" class="input mono" placeholder="/gateway/" />
            <button type="button" class="btn btn-primary" :disabled="baseUrlSaving" @click="saveBaseUrl">
              <Save :size="14" /> {{ baseUrlSaving ? '保存中…' : '保存地址' }}
            </button>
          </div>
        </div>
        <div class="field">
          <label>连通性自检 Origin（可选，默认使用服务端/当前源）</label>
          <div style="display: flex; gap: 8px">
            <input v-model="baseUrlForm.origin" class="input mono" placeholder="https://gateway.example.com（可留空）" />
            <button type="button" class="btn" :disabled="baseUrlChecking" @click="checkBaseUrl">
              <CheckCircle2 :size="14" /> {{ baseUrlChecking ? '探测中…' : '发起连通检查' }}
            </button>
          </div>
        </div>
        <div v-if="baseUrlCheckResult" class="alert" :class="baseUrlCheckResult.ok ? 'alert-ok' : 'alert-danger'" style="margin: 0">
          <strong>{{ baseUrlCheckResult.ok ? '探测通过' : '探测失败' }}</strong>
          （code: <code class="mono">{{ baseUrlCheckResult.code }}</code>，HTTP {{ baseUrlCheckResult.httpStatus }}）—
          <code class="mono">{{ baseUrlCheckResult.checkedUrl }}</code>
        </div>
      </div>
    </section>

    <!-- 5. System Prompt Prefixes -->
    <section v-else-if="tab === 'prefixes'" class="card">
      <div class="card-header">
        <div>
          <h2><MessageSquarePlus :size="15" style="color: var(--accent)" /> 出站系统提示词前缀注入</h2>
          <div class="sub">支持按 <code class="mono">global</code> / <code class="mono">team</code> / <code class="mono">user</code> / <code class="mono">public_model</code> / <code class="mono">endpoint</code> 分层注入系统提示词前缀。</div>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 16px">
        <form class="prefix-editor" @submit.prevent="savePrefix">
          <div class="grid-2">
            <div class="field">
              <label>作用域 (scope)</label>
              <select v-model="prefixForm.scope" class="select">
                <option value="global">global（全站默认）</option>
                <option value="team">team（团队 ID）</option>
                <option value="user">user（用户 ID）</option>
                <option value="public_model">public_model（公开模型名）</option>
                <option value="endpoint">endpoint（渠道 Endpoint ID）</option>
              </select>
            </div>
            <div class="field">
              <label>目标标识 (target{{ prefixForm.scope === 'global' ? '，全局留空' : '，必填' }})</label>
              <input v-model="prefixForm.target" class="input mono" :disabled="prefixForm.scope === 'global'" placeholder="团队 ID / 模型名 / Endpoint ID" />
            </div>
          </div>
          <div class="field">
            <label>前置系统提示词内容</label>
            <textarea v-model="prefixForm.prefix" class="textarea" rows="3" placeholder="输入要注入在 system prompt 最前方的内容…" required />
          </div>
          <div>
            <button type="submit" class="btn btn-primary btn-sm" :disabled="prefixSaving">
              <Save :size="13" /> {{ prefixSaving ? '保存中…' : '保存 / 覆盖前缀' }}
            </button>
          </div>
        </form>

        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>作用域</th>
                <th>目标</th>
                <th>前置内容</th>
                <th style="text-align: right">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in prefixes" :key="`${row.scope}:${row.target || ''}`">
                <td><span class="badge badge-brand mono">{{ row.scope }}</span></td>
                <td class="mono">{{ row.target || '（全局）' }}</td>
                <td style="font-size: 12.5px; max-width: 520px; white-space: pre-wrap">{{ row.prefix }}</td>
                <td style="text-align: right">
                  <button type="button" class="btn btn-sm btn-ghost" style="color: var(--danger)" @click="removePrefix(row)">
                    <Trash2 :size="13" /> 删除
                  </button>
                </td>
              </tr>
              <tr v-if="!prefixes.length">
                <td colspan="4" class="empty-state">暂未配置任何系统提示词前缀</td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </section>

    <!-- Bulk Import Operators Modal (1B) -->
    <dialog ref="importOpDialog" class="modal modal-lg" @click.self="importOpDialog?.close()">
      <div class="modal-inner">
        <div class="modal-header">
          <h3>批量导入运营账号（支持 SSO 批准绑定）</h3>
          <button type="button" class="btn btn-ghost btn-sm btn-icon" @click="importOpDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="alert alert-info" style="margin: 0">
            单批 1～200 行、≤ 1 MiB。CSV 多项权限用 <code class="mono">|</code> 分隔；免后台本地密码时传 <code class="mono">localPasswordEnabled=false</code> + <code class="mono">providerId,externalSubject,adminLoginApproved=true</code>。先预检再提交，单行出错整批回滚。
          </div>
          <div class="filter-bar">
            <div class="tabs" style="margin: 0">
              <button type="button" class="tab-btn" :class="{ active: opImportFormat === 'json' }" @click="opImportFormat = 'json'">JSON</button>
              <button type="button" class="tab-btn" :class="{ active: opImportFormat === 'csv' }" @click="opImportFormat = 'csv'">CSV</button>
            </div>
            <button type="button" class="btn btn-sm" @click="loadOpSample('json')">载入 SSO JSON 示例</button>
            <button type="button" class="btn btn-sm" @click="loadOpSample('csv')">载入 SSO CSV 示例</button>
            <label class="btn btn-sm" style="cursor: pointer">
              选择文件
              <input type="file" accept=".json,.csv,application/json,text/csv" style="display: none" @change="onOpFileSelected" />
            </label>
          </div>
          <textarea
            v-model="opImportText"
            class="textarea mono"
            rows="9"
            :placeholder="opImportFormat === 'json' ? '输入 JSON 数组或 { &quot;items&quot;: [...] }' : 'login,permissions,localPasswordEnabled,providerId,externalSubject,adminLoginApproved'"
          />
          <div v-if="opImportResult" style="display: flex; flex-direction: column; gap: 8px">
            <div class="alert" :class="opImportResult.dryRun ? 'alert-info' : 'alert-ok'" style="margin: 0">
              <strong>{{ opImportResult.dryRun ? '预检通过（未落库）' : '批量导入成功' }}</strong> · 共 {{ opImportResult.rowCount }} 条
            </div>
            <div class="table-wrap">
              <table class="data-table">
                <thead><tr><th>行号</th><th>类型</th><th>User ID</th><th>状态</th></tr></thead>
                <tbody>
                  <tr v-for="it in opImportResult.items || []" :key="`${it.index}-${it.id}`">
                    <td class="num">{{ it.index }}</td>
                    <td class="mono">{{ it.type }}</td>
                    <td class="mono">{{ it.id }}</td>
                    <td><span class="badge" :class="it.changed ? 'badge-brand' : ''">{{ it.changed ? '新建/更新' : '重放无变更' }}</span></td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <button type="button" class="btn" @click="importOpDialog?.close()">关闭</button>
          <button type="button" class="btn" :disabled="opImportBusy || !opImportText.trim()" @click="runOperatorImport(true)">
            {{ opImportBusy ? '预检中…' : '1. 预检（dryRun=true）' }}
          </button>
          <button type="button" class="btn btn-primary" :disabled="opImportBusy || !opImportText.trim()" @click="runOperatorImport(false)">
            {{ opImportBusy ? '提交中…' : '2. 确认整批提交' }}
          </button>
        </div>
      </div>
    </dialog>

    <!-- Create Operator Modal -->
    <dialog ref="createOpDialog" class="modal" @click.self="createOpDialog?.close()">
      <form class="modal-inner" @submit.prevent="submitCreateOperator">
        <div class="modal-header">
          <h3>新建命名运维账号</h3>
          <button type="button" class="btn btn-ghost btn-sm btn-icon" @click="createOpDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="field">
            <label>运维登录名 (login)</label>
            <input v-model="opForm.login" class="input mono" required placeholder="如 ops.alice" />
          </div>
          <div class="field">
            <label>后台登录密码（至少 12 字符）</label>
            <input v-model="opForm.password" class="input" type="password" minlength="12" required />
          </div>
          <div class="field">
            <label>关联门户账号方式</label>
            <div class="tabs" style="margin: 0">
              <button type="button" class="tab-btn" :class="{ active: opForm.portalMode === 'new' }" @click="opForm.portalMode = 'new'">同时新建门户用户</button>
              <button type="button" class="tab-btn" :class="{ active: opForm.portalMode === 'existing' }" @click="opForm.portalMode = 'existing'">绑定已有门户 User ID</button>
            </div>
          </div>
          <div v-if="opForm.portalMode === 'new'" class="field">
            <label>新建门户登录密码（至少 12 字符）</label>
            <input v-model="opForm.portalPassword" class="input" type="password" minlength="12" required />
          </div>
          <div v-else class="field">
            <label>已有门户用户 UUID (userId)</label>
            <input v-model="opForm.userId" class="input mono" required placeholder="xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx" />
          </div>
          <div class="field">
            <label>初始权限域</label>
            <div style="display: flex; flex-wrap: wrap; gap: 8px">
              <label v-for="s in ALL_ADMIN_SCOPES" :key="s" class="perm-chip" :class="{ active: opForm.permissions.includes(s) }">
                <input type="checkbox" :checked="opForm.permissions.includes(s)" @change="toggleFormPerm(s)" />
                <span>{{ scopeLabels[s] }} ({{ s }})</span>
              </label>
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <button type="button" class="btn" @click="createOpDialog?.close()">取消</button>
          <button type="submit" class="btn btn-primary" :disabled="!opForm.permissions.length">创建运维账号</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.grid-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; }
.grid-3-site { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; }
@media (max-width: 820px) { .grid-2, .grid-3-site { grid-template-columns: 1fr; } }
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
  cursor: pointer;
}
.switch-label { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; cursor: pointer; }
.prefix-editor { padding: 14px; border-radius: 10px; background: var(--surface-subtle); border: 1px solid var(--border-subtle); display: flex; flex-direction: column; gap: 10px; }
.perm-chip { display: inline-flex; align-items: center; gap: 5px; padding: 5px 10px; border-radius: 8px; border: 1px solid var(--border); background: var(--surface-subtle); font-size: 12px; cursor: pointer; }
.perm-chip.active { background: var(--accent-soft); border-color: var(--accent); color: var(--accent); font-weight: 600; }
.audit-table th,
.audit-table td {
  padding: 9px 10px;
}
.audit-filter-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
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
@media (max-width: 960px) {
  .audit-table th,
.audit-table td {
  padding: 9px 10px;
}
.audit-filter-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 560px) {
  .audit-table th,
.audit-table td {
  padding: 9px 10px;
}
.audit-filter-grid { grid-template-columns: 1fr; }
}
</style>
