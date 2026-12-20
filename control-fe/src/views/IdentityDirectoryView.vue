<script setup>
import { locale, tr } from '../i18n/index.js'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import {
  AlertTriangle,
  Building2,
  CheckCircle2,
  Copy,
  History,
  KeyRound,
  Play,
  Plus,
  RefreshCw,
  Settings2,
  ShieldAlert,
  SlidersHorizontal,
  TestTube2,
} from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { useControlPage } from '../api/useControlPage.js'
import PaginationBar from '../components/PaginationBar.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import HistoryFilter from '../components/catalog/HistoryFilter.vue'
import { teamPage } from '../components/catalog/routingChoices.js'
import {
  buildIdentityCredentialPatch,
  evaluateRunForceConfirm,
  formatIdentityPreset,
  isSocialOAuthPreset,
} from '../utils/format.js'

const emit = defineEmits(['toast'])

const ZERO_UUID = '00000000-0000-0000-0000-000000000000'

const activeTab = ref('providers')
const loading = ref(false)
const sources = ref([])
const providerPage = ref(1)
const providerSize = ref(20)
const providerFilter = ref('')
const providerQuery = ref('')
const { items: providers, total: providerTotal, loading: providerLoading, load: loadProviders } = useControlPage(
  () => controlApi.listIdentityProviders(providerPage.value, providerSize.value, providerQuery.value),
  error => emit('toast', error.message || tr('加载企业身份与目录配置失败'), 'danger'),
)
watch([providerPage, providerSize], loadProviders)

function searchProviders() {
  providerQuery.value = providerFilter.value.trim()
  if (providerPage.value === 1) return loadProviders()
  providerPage.value = 1
}

async function identityPage({ page, size, q }) {
  if (!hasPerm('security')) return { items: [], total: 0 }
  const result = await controlApi.listIdentityProviders(page, size, q)
  return { ...result, items: result.items.map(({ id, name, kind, preset }) => ({
    id, name: name + ' · ' + formatIdentityPreset(kind, preset),
  })) }
}

// Selected directory source run history
const activeSourceId = ref('')
const runs = ref([])
const runsLoading = ref(false)
const runsHasMore = ref(false)
const runActionBusy = ref('')

// Modal refs
const metaDlg = ref(null)
const cfgDlg = ref(null)
const srcDlg = ref(null)
const runDlg = ref(null)

// Provider metadata form
const metaEdit = ref(false)
const metaSaving = ref(false)
const metaForm = reactive({
  id: '',
  name: '',
  kind: 'oauth2',
  preset: 'feishu',
  enabled: false,
  portalEnabled: true,
  adminEnabled: false,
})

// Provider configuration form
const cfgSaving = ref(false)
const cfgTestingId = ref('')
const cfgProvider = ref(null)
const cfgForm = reactive({
  credAction: 'keep', // 'keep' | 'managed' | 'env' | 'clear'
  clientSecret: '',
  secretEnv: '',
  currentCredentialMode: 'none',
  currentCredentialMask: '',
  currentCredentialVersion: '',
  jitProvision: false,
  defaultTeamId: '',
  originalDefaultTeamId: '',
  // OIDC & Social OAuth2
  issuer: '',
  clientId: '',
  minTrustLevel: 0,
  // Corporate OAuth2 presets
  appId: '',
  tenantKey: '',
  corpId: '',
  agentId: '',
  // Shared redirect URIs (one per line)
  portalRedirectUrisText: '',
  adminRedirectUrisText: '',
  // LDAP
  url: '',
  bindDn: '',
  baseDn: '',
  loginAttribute: 'uid',
  subjectAttribute: 'entryUUID',
})

const isMetaSocial = computed(() => isSocialOAuthPreset(metaForm.kind, metaForm.preset))
const isCfgSocial = computed(() => isSocialOAuthPreset(cfgProvider.value?.kind, cfgProvider.value?.preset))

watch(isMetaSocial, (social) => {
  if (social) metaForm.adminEnabled = false
})

// Directory source form
const srcEdit = ref(false)
const srcSaving = ref(false)
const srcForm = reactive({
  id: '',
  name: '',
  kind: 'feishu',
  identityProviderId: '',
  enabled: false,
  authoritativeForDisable: false,
  scheduleIntervalMinutes: 60,
  maxDisableRatio: '0.2',
  maxDisableMinCount: 10,
  secretEnv: '',
  // Kind-specific config
  baseDn: '',
  pageSize: 200,
  appId: '',
  corpId: '',
  agentId: '',
  rootDepartmentId: '0',
  readDismissions: false,
  mappedMode: 'all', // 'all' | 'custom' | 'none'
  mappedDepartmentIdsText: '',
})

// Run detail & forceConfirm state
const runDetail = ref(null)
const runDetailLoading = ref(false)
const confirmChecked = ref(false)
const confirmBusy = ref(false)

const activeSource = computed(() => sources.value.find(s => s.id === activeSourceId.value) || null)

const scimEndpointUrl = computed(() => scimUrlFor(srcForm.id || '<sourceId>'))

function scimUrlFor(sourceId) {
  const origin = typeof window !== 'undefined' ? window.location.origin : ''
  const id = String(sourceId || '<sourceId>').trim()
  return `${origin}/admin/v1/api/scim/v2/${id}`
}

const confirmEval = computed(() => evaluateRunForceConfirm(runDetail.value))
const canForceConfirm = computed(() => confirmEval.value.canConfirm)
const needsPreviewBeforeConfirm = computed(() => confirmEval.value.needsPreviewFirst)
const previewFromDetailBusy = ref(false)

function splitLines(text) {
  return String(text || '')
    .split('\n')
    .flatMap(line => line.split(','))
    .map(s => s.trim())
    .filter(Boolean)
}

function kindBadgeLabel(kind) {
  const map = { ldap: 'LDAP / AD', scim: 'SCIM 2.0', feishu: tr('飞书通讯录'), dingtalk: tr('钉钉通讯录'), wecom: tr('企业微信通讯录') }
  return map[kind] || kind
}

function runStatusMeta(status) {
  if (status === 'succeeded') return { label: tr('已完成'), cls: 'badge-ok' }
  if (status === 'tripped_guardrail') return { label: tr('触发护栏待核'), cls: 'badge-warn' }
  if (status === 'failed') return { label: tr('运行失败'), cls: 'badge-danger' }
  if (status === 'running') return { label: tr('同步中'), cls: 'badge-info' }
  return { label: status || tr('未知'), cls: '' }
}

function runModeLabel(mode) {
  if (mode === 'dry_run') return tr('差异预览')
  if (mode === 'manual') return tr('手动同步')
  if (mode === 'scheduled') return tr('定时同步')
  return mode || '—'
}

async function copyText(text, label = tr('已复制')) {
  try {
    await navigator.clipboard.writeText(text)
    emit('toast', label)
  } catch {
    emit('toast', tr('复制失败，请手动选中复制'), 'warn')
  }
}

async function loadAll() {
  loading.value = true
  try {
    const [, srcRes] = await Promise.all([
      loadProviders(),
      controlApi.listDirectorySources(1, 100),
    ])
    sources.value = Array.isArray(srcRes?.items) ? srcRes.items : (Array.isArray(srcRes) ? srcRes : [])

    if (!activeSourceId.value) {
      const firstPull = sources.value.find(s => s.kind !== 'scim') || sources.value[0]
      if (firstPull) activeSourceId.value = firstPull.id
    }
    if (activeSourceId.value) {
      await loadRuns(activeSourceId.value, false)
    }
  } catch (e) {
    emit('toast', e.message || tr('加载企业身份与目录配置失败'), 'danger')
  } finally {
    loading.value = false
  }
}

async function loadRuns(sourceId, append = false) {
  if (!sourceId) return
  activeSourceId.value = sourceId
  runsLoading.value = true
  try {
    const before = append && runs.value.length ? runs.value[runs.value.length - 1].runId : undefined
    const language = locale.value
    const list = await controlApi.listDirectoryRuns(sourceId, { size: 20, before })
    if (sourceId !== activeSourceId.value) return
    if (language !== locale.value) return await loadRuns(sourceId, append)
    const rows = Array.isArray(list) ? list : []
    runs.value = append ? [...runs.value, ...rows] : rows
    runsHasMore.value = rows.length >= 20
  } catch (e) {
    emit('toast', e.message || tr('加载运行记录失败'), 'danger')
  } finally {
    runsLoading.value = false
  }
}

// --- Identity Provider Metadata ---
function openCreateProvider() {
  metaEdit.value = false
  Object.assign(metaForm, {
    id: '',
    name: '',
    kind: 'oauth2',
    preset: 'feishu',
    enabled: false,
    portalEnabled: true,
    adminEnabled: false,
  })
  metaDlg.value?.showModal()
}

function openEditProviderMeta(p) {
  metaEdit.value = true
  Object.assign(metaForm, {
    id: p.id,
    name: p.name,
    kind: p.kind,
    preset: p.preset || '',
    enabled: !!p.enabled,
    portalEnabled: !!p.portalEnabled,
    adminEnabled: !!p.adminEnabled,
  })
  metaDlg.value?.showModal()
}

async function submitProviderMeta() {
  const id = metaForm.id.trim()
  if (!id || !metaForm.name.trim()) {
    emit('toast', tr('请填写来源 ID 与显示名称'), 'warn')
    return
  }
  metaSaving.value = true
  try {
    const social = isSocialOAuthPreset(metaForm.kind, metaForm.preset)
    const body = {
      name: metaForm.name.trim(),
      kind: metaForm.kind,
      preset: metaForm.kind === 'oauth2' ? metaForm.preset : '',
      enabled: metaForm.enabled,
      portalEnabled: metaForm.portalEnabled,
      adminEnabled: social ? false : metaForm.adminEnabled,
    }
    await controlApi.saveIdentityProvider(id, body)
    metaDlg.value?.close()
    emit('toast', metaEdit.value ? tr('身份源 {0} 元数据已保存', id) : tr('已登记身份源 {0}，请继续完成参数配置', id))
    await loadAll()
  } catch (e) {
    emit('toast', e.message || tr('保存身份源失败'), 'danger')
  } finally {
    metaSaving.value = false
  }
}

function closeCfgModal() {
  cfgForm.clientSecret = ''
  cfgDlg.value?.close()
}

// --- Identity Provider Configuration & Test ---
async function openConfigureProvider(p) {
  try {
    const detail = await controlApi.getIdentityProvider(p.id)
    cfgProvider.value = detail
    const c = detail.config || {}
    const mode = detail.credentialMode || (detail.clientSecretMask ? 'managed' : (detail.secretEnv ? 'environment' : 'none'))
    Object.assign(cfgForm, {
      credAction: 'keep',
      clientSecret: '',
      secretEnv: detail.secretEnv || '',
      currentCredentialMode: mode,
      currentCredentialMask: detail.clientSecretMask || '',
      currentCredentialVersion: detail.credentialVersion || '',
      jitProvision: !!detail.jitProvision,
      defaultTeamId: detail.defaultTeamId || '',
      originalDefaultTeamId: detail.defaultTeamId || '',
      issuer: c.issuer || '',
      clientId: c.clientId || '',
      minTrustLevel: Number.isInteger(Number(c.minTrustLevel)) ? Number(c.minTrustLevel) : 0,
      appId: c.appId || '',
      tenantKey: c.tenantKey || '',
      corpId: c.corpId || '',
      agentId: c.agentId || '',
      portalRedirectUrisText: Array.isArray(c.portalRedirectUris) ? c.portalRedirectUris.join('\n') : '',
      adminRedirectUrisText: Array.isArray(c.adminRedirectUris) ? c.adminRedirectUris.join('\n') : '',
      url: c.url || '',
      bindDn: c.bindDn || '',
      baseDn: c.baseDn || '',
      loginAttribute: c.loginAttribute || 'uid',
      subjectAttribute: c.subjectAttribute || 'entryUUID',
    })
    cfgDlg.value?.showModal()
  } catch (e) {
    emit('toast', e.message || tr('读取身份源详情失败'), 'danger')
  }
}

function appendCurrentPortalRedirect() {
  if (typeof window === 'undefined') return
  const current = `${window.location.origin}${window.location.pathname}`
  const existing = splitLines(cfgForm.portalRedirectUrisText)
  if (!existing.includes(current)) existing.push(current)
  cfgForm.portalRedirectUrisText = existing.join('\n')
}

function appendCurrentAdminRedirect() {
  if (typeof window === 'undefined') return
  const current = `${window.location.origin}${window.location.pathname}`
  const existing = splitLines(cfgForm.adminRedirectUrisText)
  if (!existing.includes(current)) existing.push(current)
  cfgForm.adminRedirectUrisText = existing.join('\n')
}

async function submitProviderConfig() {
  const p = cfgProvider.value
  if (!p) return
  let credPatch = {}
  try {
    credPatch = buildIdentityCredentialPatch({
      kind: p.kind,
      credAction: cfgForm.credAction,
      clientSecret: cfgForm.clientSecret,
      secretEnv: cfgForm.secretEnv,
      currentMode: cfgForm.currentCredentialMode,
    })
  } catch (e) {
    emit('toast', e.message, 'warn')
    return
  }
  cfgSaving.value = true
  try {
    const config = {}
    if (p.kind === 'oidc') {
      config.issuer = cfgForm.issuer.trim()
      config.clientId = cfgForm.clientId.trim()
      config.portalRedirectUris = splitLines(cfgForm.portalRedirectUrisText)
      config.adminRedirectUris = splitLines(cfgForm.adminRedirectUrisText)
    } else if (p.kind === 'oauth2') {
      config.portalRedirectUris = splitLines(cfgForm.portalRedirectUrisText)
      if (p.preset === 'github' || p.preset === 'linuxdo') {
        config.clientId = cfgForm.clientId.trim()
        if (p.preset === 'linuxdo') {
          const level = Number(cfgForm.minTrustLevel)
          config.minTrustLevel = Number.isInteger(level) ? Math.max(0, Math.min(4, level)) : 0
        }
      } else {
        config.adminRedirectUris = splitLines(cfgForm.adminRedirectUrisText)
        if (p.preset === 'feishu') {
          config.appId = cfgForm.appId.trim()
          if (cfgForm.tenantKey.trim()) config.tenantKey = cfgForm.tenantKey.trim()
        } else if (p.preset === 'dingtalk') {
          config.appId = cfgForm.appId.trim()
          if (cfgForm.corpId.trim()) config.corpId = cfgForm.corpId.trim()
        } else if (p.preset === 'wecom') {
          config.corpId = cfgForm.corpId.trim()
          config.agentId = cfgForm.agentId.trim()
        }
      }
    } else if (p.kind === 'ldap') {
      config.url = cfgForm.url.trim()
      config.bindDn = cfgForm.bindDn.trim()
      config.baseDn = cfgForm.baseDn.trim()
      config.loginAttribute = cfgForm.loginAttribute
      config.subjectAttribute = cfgForm.subjectAttribute
    }

    const payload = {
      jitProvision: cfgForm.jitProvision,
      config,
      ...credPatch,
    }
    if (cfgForm.defaultTeamId) {
      payload.defaultTeamId = cfgForm.defaultTeamId
    } else if (cfgForm.originalDefaultTeamId) {
      payload.defaultTeamId = ZERO_UUID
    }

    await controlApi.configureIdentityProvider(p.id, payload)
    closeCfgModal()
    emit('toast', tr('身份源 {0} 参数已更新', p.id))
    await loadAll()
  } catch (e) {
    emit('toast', e.message || tr('保存身份源参数失败'), 'danger')
  } finally {
    cfgSaving.value = false
  }
}

async function runProviderTest(p) {
  cfgTestingId.value = p.id
  try {
    await controlApi.testIdentityProvider(p.id)
    emit('toast', tr('身份源 {0} 连通性测试通过', p.name))
  } catch (e) {
    emit('toast', e.message || tr('身份源 {0} 测试失败', p.name), 'danger')
  } finally {
    cfgTestingId.value = ''
  }
}

// --- Directory Sources ---
function applyDefaultRootDept(kind) {
  if (kind === 'feishu') srcForm.rootDepartmentId = '0'
  else if (kind === 'dingtalk' || kind === 'wecom') srcForm.rootDepartmentId = '1'
  else srcForm.rootDepartmentId = ''
}

function openCreateSource() {
  srcEdit.value = false
  Object.assign(srcForm, {
    id: '',
    name: '',
    kind: 'feishu',
    identityProviderId: '',
    enabled: false,
    authoritativeForDisable: false,
    scheduleIntervalMinutes: 60,
    maxDisableRatio: '0.2',
    maxDisableMinCount: 10,
    secretEnv: '',
    baseDn: '',
    pageSize: 200,
    appId: '',
    corpId: '',
    agentId: '',
    rootDepartmentId: '0',
    readDismissions: false,
    mappedMode: 'all',
    mappedDepartmentIdsText: '',
  })
  srcDlg.value?.showModal()
}

async function openEditSource(s) {
  try {
    const detail = await controlApi.getDirectorySource(s.id)
    srcEdit.value = true
    const c = detail.config || {}
    let mappedMode = 'all'
    let mappedText = ''
    if (Array.isArray(c.mappedDepartmentIds)) {
      mappedMode = c.mappedDepartmentIds.length ? 'custom' : 'none'
      mappedText = c.mappedDepartmentIds.join('\n')
    }
    Object.assign(srcForm, {
      id: detail.id,
      name: detail.name || '',
      kind: detail.kind,
      identityProviderId: detail.identityProviderId || '',
      enabled: !!detail.enabled,
      authoritativeForDisable: !!detail.authoritativeForDisable,
      scheduleIntervalMinutes: detail.scheduleIntervalMinutes ?? 60,
      maxDisableRatio: String(detail.maxDisableRatio ?? '0.2'),
      maxDisableMinCount: detail.maxDisableMinCount ?? 10,
      secretEnv: detail.secretEnv || '',
      baseDn: c.baseDn || '',
      pageSize: c.pageSize ?? 200,
      appId: c.appId || '',
      corpId: c.corpId || '',
      agentId: c.agentId || '',
      rootDepartmentId: c.rootDepartmentId ?? (detail.kind === 'feishu' ? '0' : '1'),
      readDismissions: !!c.readDismissions,
      mappedMode,
      mappedDepartmentIdsText: mappedText,
    })
    srcDlg.value?.showModal()
  } catch (e) {
    emit('toast', e.message || tr('读取目录同步源失败'), 'danger')
  }
}

async function submitDirectorySource() {
  const id = srcForm.id.trim()
  if (!id || !srcForm.name.trim() || !srcForm.identityProviderId.trim()) {
    emit('toast', tr('请填写同步源 ID、名称与关联身份源 ID'), 'warn')
    return
  }
  srcSaving.value = true
  try {
    const config = {}
    if (srcForm.kind !== 'scim') {
      if (srcForm.mappedMode === 'all') config.mappedDepartmentIds = 'all'
      else if (srcForm.mappedMode === 'none') config.mappedDepartmentIds = []
      else config.mappedDepartmentIds = splitLines(srcForm.mappedDepartmentIdsText)
    }
    if (srcForm.kind === 'ldap') {
      if (srcForm.baseDn.trim()) config.baseDn = srcForm.baseDn.trim()
      config.pageSize = Number(srcForm.pageSize) || 200
    } else if (srcForm.kind === 'feishu') {
      config.appId = srcForm.appId.trim()
      config.rootDepartmentId = srcForm.rootDepartmentId.trim() || '0'
    } else if (srcForm.kind === 'dingtalk') {
      config.appId = srcForm.appId.trim()
      config.rootDepartmentId = srcForm.rootDepartmentId.trim() || '1'
      config.readDismissions = !!srcForm.readDismissions
    } else if (srcForm.kind === 'wecom') {
      config.corpId = srcForm.corpId.trim()
      config.agentId = srcForm.agentId.trim()
      config.rootDepartmentId = srcForm.rootDepartmentId.trim() || '1'
    }

    const payload = {
      kind: srcForm.kind,
      identityProviderId: srcForm.identityProviderId.trim(),
      name: srcForm.name.trim(),
      enabled: srcForm.enabled,
      authoritativeForDisable: srcForm.authoritativeForDisable,
      config,
    }
    if (srcForm.kind !== 'scim') {
      payload.scheduleIntervalMinutes = Number(srcForm.scheduleIntervalMinutes) || 60
      payload.maxDisableRatio = String(srcForm.maxDisableRatio || '0.2').trim()
      payload.maxDisableMinCount = Number(srcForm.maxDisableMinCount) || 10
    }
    if (srcForm.secretEnv.trim()) payload.secretEnv = srcForm.secretEnv.trim()

    await controlApi.saveDirectorySource(id, payload)
    srcDlg.value?.close()
    emit('toast', tr('目录同步源 {0} 已保存', id))
    await loadAll()
  } catch (e) {
    emit('toast', e.message || tr('保存目录同步源失败'), 'danger')
  } finally {
    srcSaving.value = false
  }
}

async function triggerSync(source, dryRun) {
  runActionBusy.value = `${source.id}:${dryRun ? 'dry' : 'apply'}`
  try {
    const res = await controlApi.triggerDirectoryRun(source.id, { dryRun })
    await loadRuns(source.id, false)
    emit('toast', dryRun ? tr('差异预览已完成（{0}）', runStatusMeta(res.status).label) : tr('目录同步已执行（{0}）', runStatusMeta(res.status).label), res.status === 'tripped_guardrail' ? 'warn' : 'ok')
    await openRunDetail(source.id, res.runId)
  } catch (e) {
    emit('toast', e.message || tr('触发目录同步失败'), 'danger')
  } finally {
    runActionBusy.value = ''
  }
}

async function openRunDetail(sourceId, runId) {
  runDetailLoading.value = true
  confirmChecked.value = false
  try {
    const language = locale.value
    const detail = await controlApi.getDirectoryRunDetail(sourceId, runId)
    runDetail.value = language === locale.value ? detail : await controlApi.getDirectoryRunDetail(sourceId, runId)
    if (!runDlg.value?.open) runDlg.value?.showModal()
  } catch (e) {
    emit('toast', e.message || tr('读取运行明细失败'), 'danger')
  } finally {
    runDetailLoading.value = false
  }
}

async function runPreviewFromDetail() {
  const r = runDetail.value
  if (!r?.sourceId) return
  previewFromDetailBusy.value = true
  try {
    const preview = await controlApi.triggerDirectoryRun(r.sourceId, { dryRun: true })
    await loadRuns(r.sourceId, false)
    runDetail.value = preview
    confirmChecked.value = false
    emit('toast', tr('已生成新差异预览 {0}，核对后可执行确认应用', preview.runId.slice(-8)))
  } catch (e) {
    emit('toast', e.message || tr('生成差异预览失败'), 'danger')
  } finally {
    previewFromDetailBusy.value = false
  }
}

async function submitForceConfirm() {
  const r = runDetail.value
  if (!r || !confirmChecked.value) return
  confirmBusy.value = true
  try {
    const next = await controlApi.triggerDirectoryRun(r.sourceId, {
      dryRun: false,
      forceConfirm: {
        runId: r.runId,
        configVersion: r.configVersion,
        diffDigest: r.diffDigest,
      },
    })
    emit('toast', tr('已按预览快照 {0} 完成确认应用', r.runId.slice(-8)))
    await loadRuns(r.sourceId, false)
    runDetail.value = next
    confirmChecked.value = false
  } catch (e) {
    emit('toast', e.message || tr('确认应用失败（若目录或配置已变化请重新预览）'), 'danger')
  } finally {
    confirmBusy.value = false
  }
}

function formatMissingCandidate(item) {
  if (typeof item === 'string') return item
  if (!item || typeof item !== 'object') return '—'
  const parts = []
  if (item.subject) parts.push(tr('主体 {0}', item.subject))
  else if (item.login || item.externalId || item.userId) parts.push(item.login || item.externalId || item.userId)
  if (item.scope) parts.push(tr('范围 {0}', item.scope))
  if (item.reason) parts.push(item.reason)
  return parts.length ? parts.join(' · ') : JSON.stringify(item)
}

function formatMembershipCandidate(item) {
  if (typeof item === 'string') return item
  if (!item || typeof item !== 'object') return '—'
  const parts = []
  if (item.subject) parts.push(tr('主体 {0}', item.subject))
  else if (item.login || item.externalId) parts.push(item.login || item.externalId)
  if (item.department) parts.push(tr('部门 {0}', item.department))
  else if (item.teamName || item.departmentId) parts.push(tr('部门 {0}', item.teamName || item.departmentId))
  if (item.reason) parts.push(item.reason)
  return parts.length ? parts.join(' · ') : JSON.stringify(item)
}

function summarizeStats(stats) {
  if (!stats) return '—'
  const parts = []
  if (stats.usersCreated || stats.usersChanged) parts.push(tr('人员 +{0}/改{1}', stats.usersCreated || 0, stats.usersChanged || 0))
  if (stats.explicitDisabled) parts.push(tr('停用 {0}', stats.explicitDisabled))
  if (stats.missingCandidates) parts.push(tr('缺席 {0}', stats.missingCandidates))
  if (stats.membershipCandidates) parts.push(tr('关系待核 {0}', stats.membershipCandidates))
  if (stats.missingScopes || stats.removedGrants) parts.push(tr('范围收缩 {0}', (stats.missingScopes || 0) + (stats.removedGrants || 0)))
  return parts.length ? parts.join(' · ') : tr('基线 {0} 人，无变更', stats.previousActive ?? 0)
}

// Refresh only the failure text. Keep pagination, acknowledgement and any open editor intact.
async function refreshRunSummaries(language) {
  if (adminSession.mode === 'demo') return loadAll()
  const source = activeSourceId.value
  const current = runs.value
  const detail = runDetail.value
  try {
    if (runDlg.value?.open && detail?.errorSummary) {
      const fresh = await controlApi.getDirectoryRunDetail(detail.sourceId, detail.runId)
      if (language === locale.value && detail === runDetail.value) detail.errorSummary = fresh.errorSummary
    }
    for (let i = 0; i < current.length; i += 20) {
      const page = current.slice(i, i + 20)
      if (!page.some(row => row.errorSummary)) continue
      const batch = await controlApi.listDirectoryRuns(source, { size: 20, before: current[i - 1]?.runId })
      if (language !== locale.value || source !== activeSourceId.value || current !== runs.value) return
      const summaries = new Map(batch.map(row => [row.runId, row.errorSummary]))
      for (const row of page) {
        if (row.errorSummary && summaries.has(row.runId)) row.errorSummary = summaries.get(row.runId)
      }
    }
  } catch (error) {
    if (language === locale.value) emit('toast', error.message || tr('加载运行记录失败'), 'danger')
  }
}

onMounted(loadAll)
watch(locale, refreshRunSummaries)
</script>

<template>
  <div class="view-stack">
    <div class="page-head">
      <div>
        <h1>{{ tr('企业身份与目录同步') }}</h1>
        <p class="sub">
          {{ tr('管理企业单点登录（OIDC / LDAPS / 飞书·钉钉·企业微信扫码）与通讯录同步、SCIM 2.0 推送及护栏确认；需要') }} <code class="mono">security</code> {{ tr('权限。') }}
        </p>
      </div>
      <div class="filter-bar">
        <button class="btn" type="button" :disabled="loading" @click="loadAll">
          <RefreshCw :size="14" /> {{ tr('刷新') }}
        </button>
        <button v-if="activeTab === 'providers'" class="btn btn-primary" type="button" @click="openCreateProvider">
          <Plus :size="14" /> {{ tr('登记身份源') }}
        </button>
        <button v-else class="btn btn-primary" type="button" @click="openCreateSource">
          <Plus :size="14" /> {{ tr('新建同步源') }}
        </button>
      </div>
    </div>

    <div class="tabs">
      <button type="button" class="tab-btn" :class="{ active: activeTab === 'providers' }" @click="activeTab = 'providers'">
        <KeyRound :size="14" /> {{ tr('统一登录身份源 ({0})', providerTotal) }}
      </button>
      <button type="button" class="tab-btn" :class="{ active: activeTab === 'directory' }" @click="activeTab = 'directory'">
        <Building2 :size="14" /> {{ tr('目录同步与 SCIM ({0})', sources.length) }}
      </button>
    </div>

    <!-- Tab 1: Identity Providers -->
    <section v-if="activeTab === 'providers'" class="card">
      <div class="card-header">
        <div>
          <h2>{{ tr('已登记的身份源') }}</h2>
          <p class="sub">{{ tr('支持托管加密密钥（写专用）或环境变量引用（') }}<code class="mono">ZOOWAY_IDP_SECRET_*</code>{{ tr('）。GitHub / Linux.do 仅允许门户登录；运营后台始终要求安全管理员显式批准身份绑定。') }}</p>
        </div>
        <div class="provider-search">
          <HistoryFilter v-model="providerFilter" :label="tr('搜索 ID 或名称')" @submit="searchProviders" />
          <button class="btn" type="button" @click="searchProviders">{{ tr('查询') }}</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>{{ tr('来源 ID / 名称') }}</th>
              <th>{{ tr('协议与预设') }}</th>
              <th>{{ tr('启用状态') }}</th>
              <th>{{ tr('适用受众') }}</th>
              <th style="text-align: right">{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-if="!providers.length">
              <td colspan="5" style="text-align: center; color: var(--text-muted); padding: 28px">
                {{ providerLoading ? tr('加载中…') : providerQuery ? tr('没有匹配项') : tr('暂无身份源，点击右上角「登记身份源」接入 OIDC、LDAP 或飞书/钉钉/企业微信扫码。') }}
              </td>
            </tr>
            <tr v-for="p in providers" :key="p.id">
              <td>
                <div style="font-weight: 600">{{ p.name }}</div>
                <div class="mono sub">{{ p.id }}</div>
              </td>
              <td>
                <span class="badge badge-brand">{{ formatIdentityPreset(p.kind, p.preset) }}</span>
                <span class="mono sub" style="margin-left: 6px">{{ p.kind }}{{ p.preset ? `/${p.preset}` : '' }}</span>
              </td>
              <td>
                <span class="badge" :class="p.enabled ? 'badge-ok' : ''">{{ p.enabled ? tr('已启用') : tr('未启用') }}</span>
              </td>
              <td>
                <div style="display: flex; gap: 6px; flex-wrap: wrap">
                  <span v-if="p.portalEnabled" class="badge badge-info">{{ tr('门户可用') }}</span>
                  <span v-if="p.adminEnabled" class="badge badge-warn">{{ tr('后台可用') }}</span>
                  <span v-if="!p.portalEnabled && !p.adminEnabled" class="sub">{{ tr('未开放受众') }}</span>
                </div>
              </td>
              <td style="text-align: right; white-space: nowrap">
                <div style="display: inline-flex; gap: 6px">
                  <button class="btn btn-sm" type="button" @click="openEditProviderMeta(p)">
                    <Settings2 :size="13" /> {{ tr('元数据') }}
                  </button>
                  <button class="btn btn-sm btn-soft" type="button" @click="openConfigureProvider(p)">
                    <SlidersHorizontal :size="13" /> {{ tr('参数配置') }}
                  </button>
                  <button class="btn btn-sm" type="button" :disabled="cfgTestingId === p.id" @click="runProviderTest(p)">
                    <TestTube2 :size="13" /> {{ cfgTestingId === p.id ? tr('测试中…') : tr('测试连通') }}
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="providerPage" v-model:page-size="providerSize" :total="providerTotal" />
    </section>

    <!-- Tab 2: Directory Sync & SCIM -->
    <template v-else>
      <section class="card">
        <div class="card-header">
          <div>
            <h2>{{ tr('目录同步源与 SCIM 2.0 接入') }}</h2>
            <p class="sub">
              {{ tr('飞书 / 钉钉 / 企业微信 / LDAP 支持差异预览（') }}<code class="mono">dryRun</code>{{ tr('）、熔断与授权范围收缩护栏（') }}<code class="mono">forceConfirm</code>{{ tr('）；SCIM 源通过机器凭据实时推送，每源上限 20,000 对象。') }}
            </p>
          </div>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>{{ tr('同步源 ID / 名称') }}</th>
                <th>{{ tr('类型') }}</th>
                <th>{{ tr('关联身份源') }}</th>
                <th>{{ tr('运行策略') }}</th>
                <th style="text-align: right">{{ tr('操作') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-if="!sources.length">
                <td colspan="5" style="text-align: center; color: var(--text-muted); padding: 28px">
                  {{ tr('暂无目录同步源，点击右上角「新建同步源」配置通讯录同步或 SCIM 2.0。') }}
                </td>
              </tr>
              <tr v-for="s in sources" :key="s.id" :class="{ 'row-selected': s.id === activeSourceId }">
                <td>
                  <div style="font-weight: 600">{{ s.name }}</div>
                  <div class="mono sub">{{ s.id }} · v{{ s.configVersion || 1 }}</div>
                </td>
                <td><span class="badge badge-brand">{{ kindBadgeLabel(s.kind) }}</span></td>
                <td class="mono">{{ s.identityProviderId }}</td>
                <td>
                  <div style="display: flex; gap: 6px; flex-wrap: wrap">
                    <span class="badge" :class="s.enabled ? 'badge-ok' : ''">{{ s.enabled ? tr('已启用') : tr('未启用') }}</span>
                    <span v-if="s.authoritativeForDisable" class="badge badge-warn">{{ tr('权威停用') }}</span>
                    <span v-else class="badge">{{ tr('仅待核停用') }}</span>
                  </div>
                </td>
                <td style="text-align: right; white-space: nowrap">
                  <div style="display: inline-flex; gap: 6px">
                    <button class="btn btn-sm" type="button" @click="openEditSource(s)">
                      <SlidersHorizontal :size="13" /> {{ tr('配置') }}
                    </button>
                    <template v-if="s.kind === 'scim'">
                      <button
                        class="btn btn-sm btn-soft"
                        type="button"
                        @click="copyText(scimUrlFor(s.id), tr('SCIM 2.0 基址已复制'))"
                      >
                        <Copy :size="13" /> {{ tr('复制 SCIM 基址') }}
                      </button>
                    </template>
                    <template v-else>
                      <button
                        class="btn btn-sm btn-soft"
                        type="button"
                        :disabled="runActionBusy === `${s.id}:dry`"
                        @click="triggerSync(s, true)"
                      >
                        <Play :size="13" /> {{ runActionBusy === `${s.id}:dry` ? tr('预览中…') : tr('预览差异') }}
                      </button>
                      <button
                        class="btn btn-sm"
                        type="button"
                        :disabled="runActionBusy === `${s.id}:apply`"
                        @click="triggerSync(s, false)"
                      >
                        {{ runActionBusy === `${s.id}:apply` ? tr('执行中…') : tr('立即同步') }}
                      </button>
                    </template>
                    <button class="btn btn-sm btn-ghost" type="button" @click="loadRuns(s.id, false)">
                      <History :size="13" /> {{ tr('运行历史') }}
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <!-- Run History Table -->
      <section v-if="activeSource" class="card">
        <div class="card-header">
          <div>
            <h2>
              <History :size="15" /> {{ tr('运行历史 · {0}', activeSource.name) }}
              <span class="mono sub">({{ activeSource.id }})</span>
            </h2>
            <p class="sub">{{ tr('运行明细保留 12 个 UTC 自然月；触发护栏或预览发现缺席/范围收缩时，点击「详情与确认」核对后执行') }} <code class="mono">forceConfirm</code>{{ tr('。') }}</p>
          </div>
          <button class="btn btn-sm" type="button" :disabled="runsLoading" @click="loadRuns(activeSource.id, false)">
            <RefreshCw :size="13" /> {{ tr('刷新记录') }}
          </button>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>{{ tr('时间') }}</th>
                <th>{{ tr('运行 ID / 版本') }}</th>
                <th>{{ tr('模式') }}</th>
                <th>{{ tr('状态') }}</th>
                <th>{{ tr('变更与待核摘要') }}</th>
                <th style="text-align: right">{{ tr('操作') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-if="!runs.length">
                <td colspan="6" style="text-align: center; color: var(--text-muted); padding: 24px">
                  {{ activeSource.kind === 'scim' ? tr('SCIM 为推送型同步源，请通过 SCIM 端点推送并查看操作审计。') : tr('暂无同步运行记录，可先点击上方「预览差异」。') }}
                </td>
              </tr>
              <tr v-for="r in runs" :key="r.runId">
                <td class="mono">{{ fmtTime(r.createTime) }}</td>
                <td>
                  <div class="mono">…{{ r.runId.slice(-12) }}</div>
                  <div class="sub">{{ tr('配置 v{0}', r.configVersion) }}</div>
                </td>
                <td><span class="badge">{{ runModeLabel(r.mode) }}</span></td>
                <td>
                  <span class="badge" :class="runStatusMeta(r.status).cls">{{ runStatusMeta(r.status).label }}</span>
                  <span v-if="r.details?.confirmedBy" class="badge badge-ok" style="margin-left: 4px">{{ tr('已确认应用') }}</span>
                </td>
                <td>
                  <div>{{ summarizeStats(r.stats) }}</div>
                  <div v-if="r.errorSummary" class="sub" style="color: var(--danger)">{{ r.errorSummary }}</div>
                </td>
                <td style="text-align: right">
                  <button class="btn btn-sm btn-soft" type="button" @click="openRunDetail(r.sourceId || activeSource.id, r.runId)">
                    {{ r.mode === 'dry_run' && r.status === 'tripped_guardrail' && !r.details?.confirmedBy ? tr('核对并确认') : (r.status === 'tripped_guardrail' ? tr('查看护栏') : tr('查看详情')) }}
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="runsHasMore" class="card-pad" style="border-top: 1px solid var(--border-subtle); text-align: center">
          <button class="btn btn-sm" type="button" :disabled="runsLoading" @click="loadRuns(activeSource.id, true)">
            {{ tr('加载更早记录') }}
          </button>
        </div>
      </section>
    </template>

    <!-- Modal 1A: Provider Metadata -->
    <dialog ref="metaDlg" class="modal">
      <form class="modal-inner" @submit.prevent="submitProviderMeta">
        <div class="modal-header">
          <h3>{{ metaEdit ? tr('编辑身份源元数据 · {0}', metaForm.id) : tr('登记新身份源') }}</h3>
          <button class="btn btn-ghost btn-sm" type="button" @click="metaDlg?.close()">{{ tr('关闭') }}</button>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field">
              <label>{{ tr('来源 ID（英文短标识）') }}</label>
              <input v-model="metaForm.id" class="input mono" placeholder="feishu-corp / corp-oidc / ad-ldaps" :disabled="metaEdit" required />
            </div>
            <div class="field">
              <label>{{ tr('显示名称（登录按钮文案）') }}</label>
              <input v-model="metaForm.name" class="input" :placeholder="tr('企业飞书扫码 / 公司单点登录')" required />
            </div>
            <div class="field">
              <label>{{ tr('协议类型') }}</label>
              <select v-model="metaForm.kind" class="select" :disabled="metaEdit">
                <option value="oauth2">{{ tr('OAuth2 预设（社交 / 企业扫码）') }}</option>
                <option value="oidc">{{ tr('通用 OIDC（Authorization Code + PKCE）') }}</option>
                <option value="ldap">{{ tr('LDAP / LDAPS 域账号') }}</option>
              </select>
            </div>
            <div v-if="metaForm.kind === 'oauth2'" class="field">
              <label>{{ tr('OAuth2 预设') }}</label>
              <select v-model="metaForm.preset" class="select" :disabled="metaEdit">
                <option value="github">{{ tr('GitHub（社交登录 · 仅门户）') }}</option>
                <option value="linuxdo">{{ tr('Linux.do（社区登录 · 仅门户）') }}</option>
                <option value="feishu">{{ tr('飞书（Feishu 企业扫码）') }}</option>
                <option value="dingtalk">{{ tr('钉钉（DingTalk 企业扫码）') }}</option>
                <option value="wecom">{{ tr('企业微信（WeCom 企业扫码）') }}</option>
              </select>
            </div>
          </div>
          <div class="switch-list">
            <label class="switch-row">
              <span><strong>{{ tr('启用此身份源') }}</strong>{{ tr('（完成参数配置和测试连通后再打开）') }}</span>
              <input v-model="metaForm.enabled" type="checkbox" class="switch" />
            </label>
            <label class="switch-row">
              <span><strong>{{ tr('开放给门户用户（portalEnabled）') }}</strong></span>
              <input v-model="metaForm.portalEnabled" type="checkbox" class="switch" />
            </label>
            <label class="switch-row" :style="{ opacity: isMetaSocial ? 0.65 : 1 }">
              <span>
                <strong>{{ tr('开放给运营后台（adminEnabled）') }}</strong>
                <template v-if="isMetaSocial">{{ tr('（仅允许门户登录，GitHub / Linux.do 强制关闭后台登录）') }}</template>
                <template v-else>{{ tr('（仅已由安全管理员批准绑定的运营员可登录）') }}</template>
              </span>
              <input v-model="metaForm.adminEnabled" type="checkbox" class="switch" :disabled="isMetaSocial" />
            </label>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="metaDlg?.close()">{{ tr('取消') }}</button>
          <button class="btn btn-primary" type="submit" :disabled="metaSaving">{{ metaSaving ? tr('保存中…') : tr('保存元数据') }}</button>
        </div>
      </form>
    </dialog>

    <!-- Modal 1B: Provider Configuration -->
    <dialog ref="cfgDlg" class="modal modal-lg" @click.self="closeCfgModal" @cancel.prevent="closeCfgModal">
      <form v-if="cfgProvider" class="modal-inner" @submit.prevent="submitProviderConfig">
        <div class="modal-header">
          <h3>{{ tr('配置身份源参数 · {0} ({1})', cfgProvider.name, cfgProvider.id) }}</h3>
          <button class="btn btn-ghost btn-sm" type="button" @click="closeCfgModal">{{ tr('关闭') }}</button>
        </div>
        <div class="modal-body">
          <div class="alert alert-info">
            {{ tr('当前类型：') }}<strong>{{ formatIdentityPreset(cfgProvider.kind, cfgProvider.preset) }}</strong>{{ tr('。修改回调 URI 或应用参数后，未完成的浏览器登录需重新发起。') }}
            <template v-if="isCfgSocial"> {{ tr('社交身份源仅开放门户登录，禁止用于运营后台。') }}</template>
          </div>

          <div v-if="cfgProvider.kind !== 'ldap'" class="sub-box">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap; margin-bottom: 10px">
              <div style="font-size: 12.5px; font-weight: 600; color: var(--text-secondary)">{{ tr('应用密钥（托管加密密钥或环境变量）') }}</div>
              <div style="display: inline-flex; align-items: center; gap: 6px; flex-wrap: wrap">
                <span class="badge" :class="cfgForm.currentCredentialMode === 'managed' ? 'badge-ok' : cfgForm.currentCredentialMode === 'environment' ? 'badge-brand' : ''">
                  {{ cfgForm.currentCredentialMode === 'managed' ? tr('托管加密密钥') : cfgForm.currentCredentialMode === 'environment' ? tr('环境变量') : tr('未配置密钥') }}
                </span>
                <span v-if="cfgForm.currentCredentialMode === 'managed'" class="mono sub">
                  {{ cfgForm.currentCredentialMask || '****' }}{{ cfgForm.currentCredentialVersion ? ` (${cfgForm.currentCredentialVersion})` : '' }}
                </span>
                <span v-else-if="cfgForm.currentCredentialMode === 'environment'" class="mono sub">{{ cfgForm.secretEnv }}</span>
              </div>
            </div>
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('密钥配置方式') }}</label>
                <select v-model="cfgForm.credAction" class="select">
                  <option value="keep">{{ tr('保留当前密钥（不改动）') }}</option>
                  <option value="managed">{{ cfgForm.currentCredentialMode === 'managed' ? tr('轮换托管加密密钥 (clientSecret)') : tr('设置托管加密密钥 (clientSecret)') }}</option>
                  <option value="env">{{ tr('使用环境变量 (secretEnv)') }}</option>
                  <option v-if="cfgForm.currentCredentialMode !== 'none'" value="clear">
                    {{ cfgForm.currentCredentialMode === 'managed' ? tr('清除托管密钥 (clearClientSecret: true)') : tr('清除环境变量引用') }}
                  </option>
                </select>
              </div>
              <div v-if="cfgForm.credAction === 'managed'" class="field">
                <label>{{ tr('托管密钥明文（写专用，保存或关闭后立即清空）') }}</label>
                <input
                  v-model="cfgForm.clientSecret"
                  class="input mono"
                  type="password"
                  autocomplete="new-password"
                  :placeholder="tr('粘贴 OAuth2 / OIDC Client Secret')"
                  required
                />
              </div>
              <div v-else-if="cfgForm.credAction === 'env'" class="field">
                <label>{{ tr('环境变量名（须以 ZOOWAY_IDP_SECRET_ 开头）') }}</label>
                <input v-model="cfgForm.secretEnv" class="input mono" placeholder="ZOOWAY_IDP_SECRET_GITHUB" required />
              </div>
              <div v-else-if="cfgForm.credAction === 'clear'" class="field" style="justify-content: center">
                <div class="sub">
                  {{ cfgForm.currentCredentialMode === 'managed'
                    ? tr('保存后将提交 clearClientSecret: true 清除数据库托管密文。')
                    : tr('保存后将提交空字符串清除环境变量引用（OIDC 将切为 PKCE 公共客户端）。') }}
                </div>
              </div>
            </div>
          </div>

          <div class="form-grid">
            <div v-if="cfgProvider.kind === 'ldap'" class="field">
              <label>{{ tr('凭据环境变量名（secretEnv）') }}</label>
              <input v-model="cfgForm.secretEnv" class="input mono" placeholder="ZOOWAY_IDP_SECRET_AD_BIND" required />
            </div>
            <div class="field" :style="{ gridColumn: cfgProvider.kind === 'ldap' ? 'auto' : '1 / -1' }">
              <label>{{ tr('门户首次登录默认团队（可选）') }}</label>
              <CatalogPicker v-if="hasPerm('accounts')" v-model="cfgForm.defaultTeamId" name-first
                :label="tr('门户首次登录默认团队（可选）')" :load-page="teamPage" :empty-label="tr('不分配默认团队')" />
              <template v-else>
                <select v-model="cfgForm.defaultTeamId" class="select" :disabled="!cfgForm.originalDefaultTeamId">
                  <option value="">{{ tr('不分配默认团队') }}</option>
                  <option v-if="cfgForm.originalDefaultTeamId" :value="cfgForm.originalDefaultTeamId">{{ cfgForm.originalDefaultTeamId }}</option>
                </select>
                <div class="sub">{{ tr('更换默认团队需要账号管理权限。') }}</div>
              </template>
              <div class="sub" style="margin-top: 4px">{{ tr('开启') }} <code class="mono">jitProvision</code> {{ tr('且留空默认团队时，首次社交登录自动创建个人预付团队与个人钱包。') }}</div>
            </div>
          </div>

          <label class="switch-row">
            <span><strong>{{ tr('门户自动建号（jitProvision）') }}</strong> {{ tr('— 未绑定用户首次登录时按稳定身份自动建号；运营后台永不自动建号') }}</span>
            <input v-model="cfgForm.jitProvision" type="checkbox" class="switch" />
          </label>

          <!-- OIDC fields -->
          <template v-if="cfgProvider.kind === 'oidc'">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('Issuer URL（HTTPS）') }}</label>
                <input v-model="cfgForm.issuer" class="input mono" placeholder="https://idp.example.com" required />
              </div>
              <div class="field">
                <label>Client ID</label>
                <input v-model="cfgForm.clientId" class="input mono" placeholder="llmgw-portal" required />
              </div>
            </div>
          </template>

          <!-- GitHub / Linux.do Social OAuth2 fields -->
          <template v-if="isCfgSocial">
            <div class="form-grid">
              <div class="field">
                <label>{{ cfgProvider.preset === 'github' ? 'GitHub OAuth App Client ID' : 'Linux.do Connect Client ID' }}</label>
                <input v-model="cfgForm.clientId" class="input mono" :placeholder="cfgProvider.preset === 'github' ? 'Ov23li...' : 'linuxdo-client-id'" required />
              </div>
              <div v-if="cfgProvider.preset === 'linuxdo'" class="field">
                <label>{{ tr('最低信任等级（config.minTrustLevel，0–4）') }}</label>
                <select v-model.number="cfgForm.minTrustLevel" class="select">
                  <option :value="0">{{ tr('0 级 · 所有已激活且未禁言用户') }}</option>
                  <option :value="1">{{ tr('1 级 · 基本成员 (TL1+)') }}</option>
                  <option :value="2">{{ tr('2 级 · 正式成员 (TL2+)') }}</option>
                  <option :value="3">{{ tr('3 级 · 核心成员 (TL3+)') }}</option>
                  <option :value="4">{{ tr('4 级 · 领袖成员 (TL4)') }}</option>
                </select>
              </div>
            </div>
          </template>

          <!-- Feishu / DingTalk / WeCom OAuth2 fields -->
          <template v-if="cfgProvider.kind === 'oauth2' && cfgProvider.preset === 'feishu'">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('飞书 App ID') }}</label>
                <input v-model="cfgForm.appId" class="input mono" placeholder="cli_..." required />
              </div>
              <div class="field">
                <label>{{ tr('Tenant Key（可选，配置后拒绝跨租户登录）') }}</label>
                <input v-model="cfgForm.tenantKey" class="input mono" :placeholder="tr('留空不限租户')" />
              </div>
            </div>
          </template>

          <template v-if="cfgProvider.kind === 'oauth2' && cfgProvider.preset === 'dingtalk'">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('钉钉企业内部应用 AppKey（appId）') }}</label>
                <input v-model="cfgForm.appId" class="input mono" placeholder="ding..." required />
              </div>
              <div class="field">
                <label>{{ tr('企业 CorpID（可选，配置后校验企业与内部员工）') }}</label>
                <input v-model="cfgForm.corpId" class="input mono" placeholder="dingcorp..." />
              </div>
            </div>
          </template>

          <template v-if="cfgProvider.kind === 'oauth2' && cfgProvider.preset === 'wecom'">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('企业微信 CorpID') }}</label>
                <input v-model="cfgForm.corpId" class="input mono" placeholder="ww..." required />
              </div>
              <div class="field">
                <label>{{ tr('自建应用 AgentId（正整数字符串）') }}</label>
                <input v-model="cfgForm.agentId" class="input mono" placeholder="1000002" required />
              </div>
            </div>
          </template>

          <!-- Redirect URIs for OIDC & OAuth2 -->
          <div v-if="cfgProvider.kind === 'oidc' || cfgProvider.kind === 'oauth2'" class="form-grid">
            <div class="field" :style="{ gridColumn: isCfgSocial ? '1 / -1' : 'auto' }">
              <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px">
                <label>{{ tr('门户回调 URI 白名单（每行一条精确 HTTPS URI，最多 8 条）') }}</label>
                <button class="btn btn-sm btn-ghost" type="button" @click="appendCurrentPortalRedirect">{{ tr('填入当前回调') }}</button>
              </div>
              <textarea v-model="cfgForm.portalRedirectUrisText" class="textarea mono" rows="3" placeholder="https://portal.example.com/" />
            </div>
            <div v-if="!isCfgSocial" class="field">
              <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px">
                <label>{{ tr('运营后台回调 URI 白名单（每行一条，最多 8 条）') }}</label>
                <button class="btn btn-sm btn-ghost" type="button" @click="appendCurrentAdminRedirect">{{ tr('填入当前后台页') }}</button>
              </div>
              <textarea v-model="cfgForm.adminRedirectUrisText" class="textarea mono" rows="3" placeholder="https://admin.example.com/" />
            </div>
          </div>

          <!-- LDAP fields -->
          <template v-if="cfgProvider.kind === 'ldap'">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('LDAPS 地址') }}</label>
                <input v-model="cfgForm.url" class="input mono" placeholder="ldaps://ldap.corp.local:636" required />
              </div>
              <div class="field">
                <label>{{ tr('服务账号 Bind DN') }}</label>
                <input v-model="cfgForm.bindDn" class="input mono" placeholder="cn=svc-llmgw,dc=corp,dc=local" required />
              </div>
              <div class="field" style="grid-column: 1 / -1">
                <label>{{ tr('用户检索 Base DN（AD 建议收窄至用户 OU 或使用 3269 全局编录）') }}</label>
                <input v-model="cfgForm.baseDn" class="input mono" placeholder="ou=people,dc=corp,dc=local" required />
              </div>
              <div class="field">
                <label>{{ tr('登录名属性（loginAttribute）') }}</label>
                <select v-model="cfgForm.loginAttribute" class="select">
                  <option value="uid">{{ tr('uid（OpenLDAP 默认）') }}</option>
                  <option value="sAMAccountName">{{ tr('sAMAccountName（AD 登录名）') }}</option>
                  <option value="userPrincipalName">{{ tr('userPrincipalName（AD UPN）') }}</option>
                </select>
              </div>
              <div class="field">
                <label>{{ tr('稳定主体属性（subjectAttribute）') }}</label>
                <select v-model="cfgForm.subjectAttribute" class="select">
                  <option value="entryUUID">{{ tr('entryUUID（OpenLDAP 默认）') }}</option>
                  <option value="objectGUID">{{ tr('objectGUID（Microsoft AD）') }}</option>
                </select>
              </div>
            </div>
          </template>
        </div>

        <div class="modal-footer">
          <button class="btn" type="button" @click="closeCfgModal">{{ tr('取消') }}</button>
          <button class="btn btn-primary" type="submit" :disabled="cfgSaving">{{ cfgSaving ? tr('保存中…') : tr('保存参数') }}</button>
        </div>
      </form>
    </dialog>

    <!-- Modal 2A: Directory Source Create / Edit -->
    <dialog ref="srcDlg" class="modal modal-lg">
      <form class="modal-inner" @submit.prevent="submitDirectorySource">
        <div class="modal-header">
          <h3>{{ srcEdit ? tr('配置目录同步源 · {0}', srcForm.id) : tr('新建目录同步源') }}</h3>
          <button class="btn btn-ghost btn-sm" type="button" @click="srcDlg?.close()">{{ tr('关闭') }}</button>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field">
              <label>{{ tr('同步源 ID') }}</label>
              <input v-model="srcForm.id" class="input mono" placeholder="feishu-hr / wecom-sync / ad-scim" :disabled="srcEdit" required />
            </div>
            <div class="field">
              <label>{{ tr('名称') }}</label>
              <input v-model="srcForm.name" class="input" :placeholder="tr('飞书全员通讯录')" required />
            </div>
            <div class="field">
              <label>{{ tr('同步源类型') }}</label>
              <select v-model="srcForm.kind" class="select" :disabled="srcEdit" @change="applyDefaultRootDept(srcForm.kind)">
                <option value="feishu">{{ tr('飞书通讯录（feishu）') }}</option>
                <option value="dingtalk">{{ tr('钉钉通讯录（dingtalk）') }}</option>
                <option value="wecom">{{ tr('企业微信通讯录（wecom）') }}</option>
                <option value="ldap">{{ tr('LDAP / AD 定时同步（ldap）') }}</option>
                <option value="scim">{{ tr('SCIM 2.0 实时推送（scim）') }}</option>
              </select>
            </div>
            <div class="field">
              <label>{{ tr('关联登录身份源') }}</label>
              <CatalogPicker v-model="srcForm.identityProviderId" name-first :disabled="srcEdit" :items="providers"
                :label="tr('关联登录身份源')" :load-page="identityPage" />
              <div v-if="!srcEdit && !providerQuery && !providerTotal" class="sub">{{ tr('先在左侧标签登记身份源') }}</div>
            </div>
            <div class="field">
              <label>{{ tr('凭据环境变量名（secretEnv）') }}</label>
              <input
                v-model="srcForm.secretEnv"
                class="input mono"
                :placeholder="srcForm.kind === 'scim' ? 'SCIM_BEARER_TOKEN' : (srcForm.kind === 'ldap' ? tr('留空复用登录身份源密码') : 'FEISHU_APP_SECRET')"
              />
            </div>
            <div v-if="srcForm.kind !== 'scim'" class="field">
              <label>{{ tr('定时同步周期（分钟）') }}</label>
              <input v-model.number="srcForm.scheduleIntervalMinutes" class="input num" type="number" min="5" max="10080" />
            </div>
          </div>

          <div v-if="srcForm.kind === 'scim'" class="alert alert-info">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap">
              <div>
                <strong>{{ tr('SCIM 2.0 机器接口基址：') }}</strong>
                <code class="mono">{{ scimEndpointUrl }}</code>
                <div class="sub">{{ tr('使用此源独立 Bearer 凭据与') }} <code class="mono">application/scim+json</code>{{ tr('；每源上限 20,000 个未删除用户与群组。') }}</div>
              </div>
              <button class="btn btn-sm" type="button" @click="copyText(scimEndpointUrl, tr('SCIM 2.0 基址已复制'))">
                <Copy :size="13" /> {{ tr('复制地址') }}
              </button>
            </div>
          </div>

          <div class="switch-list">
            <label class="switch-row">
              <span><strong>{{ tr('启用同步源') }}</strong></span>
              <input v-model="srcForm.enabled" type="checkbox" class="switch" />
            </label>
            <label class="switch-row">
              <span><strong>{{ tr('权威离职源（authoritativeForDisable）') }}</strong> {{ tr('— 收到明确禁用/离职证据时自动停用账号并撤销 API Key（缺席员工仍进入待核）') }}</span>
              <input v-model="srcForm.authoritativeForDisable" type="checkbox" class="switch" />
            </label>
          </div>

          <!-- Guardrail thresholds & kind-specific config -->
          <template v-if="srcForm.kind !== 'scim'">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('批量停用熔断比例（maxDisableRatio，如 0.2）') }}</label>
                <input v-model="srcForm.maxDisableRatio" class="input mono" placeholder="0.2" />
              </div>
              <div class="field">
                <label>{{ tr('熔断最小人数门槛（maxDisableMinCount）') }}</label>
                <input v-model.number="srcForm.maxDisableMinCount" class="input num" type="number" min="1" max="10000" />
              </div>

              <template v-if="srcForm.kind === 'ldap'">
                <div class="field">
                  <label>{{ tr('子树 Base DN（可选，限定本源管理范围）') }}</label>
                  <input v-model="srcForm.baseDn" class="input mono" :placeholder="tr('留空沿用身份源 Base DN')" />
                </div>
                <div class="field">
                  <label>{{ tr('分页大小（1～1000）') }}</label>
                  <input v-model.number="srcForm.pageSize" class="input num" type="number" min="1" max="1000" />
                </div>
              </template>

              <template v-if="srcForm.kind === 'feishu' || srcForm.kind === 'dingtalk'">
                <div class="field">
                  <label>{{ srcForm.kind === 'feishu' ? tr('飞书 App ID') : tr('钉钉应用 AppKey（appId）') }}</label>
                  <input v-model="srcForm.appId" class="input mono" required />
                </div>
                <div class="field">
                  <label>{{ tr('根部门 ID（rootDepartmentId）') }}</label>
                  <input v-model="srcForm.rootDepartmentId" class="input mono" :placeholder="srcForm.kind === 'feishu' ? '0' : '1'" />
                </div>
              </template>

              <template v-if="srcForm.kind === 'wecom'">
                <div class="field">
                  <label>{{ tr('企业微信 CorpID') }}</label>
                  <input v-model="srcForm.corpId" class="input mono" required />
                </div>
                <div class="field">
                  <label>{{ tr('自建应用 AgentId') }}</label>
                  <input v-model="srcForm.agentId" class="input mono" required />
                </div>
                <div class="field">
                  <label>{{ tr('根部门 ID（正整数字符串）') }}</label>
                  <input v-model="srcForm.rootDepartmentId" class="input mono" placeholder="1" />
                </div>
              </template>
            </div>

            <label v-if="srcForm.kind === 'dingtalk'" class="switch-row">
              <span><strong>{{ tr('读取智能人事离职名单（readDismissions）') }}</strong> {{ tr('— 作为钉钉明确离职撤权证据') }}</span>
              <input v-model="srcForm.readDismissions" type="checkbox" class="switch" />
            </label>

            <div class="field">
              <label>{{ tr('计费团队映射范围（mappedDepartmentIds）') }}</label>
              <select v-model="srcForm.mappedMode" class="select">
                <option value="all">{{ tr('映射全部可见部门（"all"）') }}</option>
                <option value="custom">{{ tr('仅映射指定部门 ID') }}</option>
                <option value="none">{{ tr('不映射团队（空数组，仅同步人员与归属）') }}</option>
              </select>
              <textarea
                v-if="srcForm.mappedMode === 'custom'"
                v-model="srcForm.mappedDepartmentIdsText"
                class="textarea mono"
                rows="3"
                style="margin-top: 8px"
                :placeholder="tr('每行或逗号分隔实际部门 ID / OU UUID')"
              />
            </div>
          </template>
        </div>

        <div class="modal-footer">
          <button class="btn" type="button" @click="srcDlg?.close()">{{ tr('取消') }}</button>
          <button class="btn btn-primary" type="submit" :disabled="srcSaving">{{ srcSaving ? tr('保存中…') : tr('保存同步源') }}</button>
        </div>
      </form>
    </dialog>

    <!-- Modal 2B: Run Detail & forceConfirm -->
    <dialog ref="runDlg" class="modal modal-lg">
      <div class="modal-inner">
        <div class="modal-header">
          <h3>{{ tr('同步运行详情与护栏确认') }}</h3>
          <button class="btn btn-ghost btn-sm" type="button" @click="runDlg?.close()">{{ tr('关闭') }}</button>
        </div>
        <div v-if="runDetailLoading" class="modal-body" style="text-align: center; padding: 32px; color: var(--text-muted)">
          {{ tr('正在加载运行详情…') }}
        </div>
        <div v-else-if="runDetail" class="modal-body">
          <div class="run-meta-grid">
            <div><span class="sub">{{ tr('运行 ID') }}</span><div class="mono">{{ runDetail.runId }}</div></div>
            <div><span class="sub">{{ tr('时间') }}</span><div class="mono">{{ fmtTime(runDetail.createTime) }}</div></div>
            <div>
              <span class="sub">{{ tr('模式 / 状态') }}</span>
              <div style="display: flex; gap: 6px; margin-top: 2px">
                <span class="badge">{{ runModeLabel(runDetail.mode) }}</span>
                <span class="badge" :class="runStatusMeta(runDetail.status).cls">{{ runStatusMeta(runDetail.status).label }}</span>
              </div>
            </div>
            <div><span class="sub">{{ tr('配置版本 / 差异摘要') }}</span><div class="mono">v{{ runDetail.configVersion }} · {{ (runDetail.diffDigest || '—').slice(0, 18) }}</div></div>
          </div>

          <div v-if="runDetail.errorSummary" class="alert alert-danger">
            {{ runDetail.errorSummary }}
          </div>
          <div v-if="runDetail.details?.confirmedBy" class="alert alert-ok" style="display: flex; align-items: center; gap: 8px">
            <CheckCircle2 :size="15" />
            <span>{{ tr('该预览已由运行') }} <code class="mono">{{ runDetail.details.confirmedBy }}</code> {{ tr('确认应用，不可重复使用。') }}</span>
          </div>
          <div v-if="runDetail.details?.confirmedPreview" class="alert alert-info">
            {{ tr('本次运行依据预览快照') }} <code class="mono">{{ runDetail.details.confirmedPreview }}</code> {{ tr('执行了人工确认应用。') }}
          </div>

          <!-- Stats grid -->
          <div v-if="runDetail.stats" class="kpi-mini-grid">
            <div class="kpi-mini"><span>{{ tr('基线在职') }}</span><strong class="num">{{ runDetail.stats.previousActive ?? 0 }}</strong></div>
            <div class="kpi-mini"><span>{{ tr('新增 / 变更人员') }}</span><strong class="num">{{ runDetail.stats.usersCreated ?? 0 }} / {{ runDetail.stats.usersChanged ?? 0 }}</strong></div>
            <div class="kpi-mini"><span>{{ tr('明确停用撤权') }}</span><strong class="num">{{ runDetail.stats.explicitDisabled ?? 0 }}</strong></div>
            <div class="kpi-mini"><span>{{ tr('未激活保留') }}</span><strong class="num">{{ runDetail.stats.unactivated ?? 0 }}</strong></div>
            <div class="kpi-mini"><span>{{ tr('快照缺席待核') }}</span><strong class="num">{{ runDetail.stats.missingCandidates ?? 0 }}</strong></div>
            <div class="kpi-mini"><span>{{ tr('关系待核') }}</span><strong class="num">{{ runDetail.stats.membershipCandidates ?? 0 }}</strong></div>
            <div class="kpi-mini"><span>{{ tr('失联部门范围') }}</span><strong class="num">{{ runDetail.stats.missingScopes ?? 0 }}</strong></div>
            <div class="kpi-mini"><span>{{ tr('撤回授权标识') }}</span><strong class="num">{{ runDetail.stats.removedGrants ?? 0 }}</strong></div>
          </div>

          <!-- Candidate lists -->
          <div class="cand-stack">
            <div v-if="runDetail.details?.missing_scopes?.length" class="cand-box cand-warn">
              <h4><ShieldAlert :size="14" /> {{ tr('本次未找到的部门范围（{0}）', runDetail.details.missing_scopes.length) }}</h4>
              <div class="chip-list">
                <span v-for="id in runDetail.details.missing_scopes" :key="id" class="badge badge-warn mono">{{ id }}</span>
              </div>
            </div>

            <div v-if="runDetail.details?.removed_grants?.length" class="cand-box cand-warn">
              <h4><ShieldAlert :size="14" /> {{ tr('待核实的授权（{0}）', runDetail.details.removed_grants.length) }}</h4>
              <div class="chip-list">
                <span v-for="g in runDetail.details.removed_grants" :key="g" class="badge badge-warn mono">{{ g }}</span>
              </div>
            </div>

            <div v-if="runDetail.details?.missing_candidates?.length" class="cand-box">
              <h4>{{ tr('本次未匹配的员工（{0}）', runDetail.details.missing_candidates.length) }}</h4>
              <div class="sub">{{ tr('请先核对员工是否仍在本次同步范围内。') }}</div>
              <ul class="cand-list">
                <li v-for="(item, idx) in runDetail.details.missing_candidates" :key="idx" class="mono">
                  {{ formatMissingCandidate(item) }}
                </li>
              </ul>
            </div>

            <div v-if="runDetail.details?.unowned_disable_candidates?.length" class="cand-box">
              <h4>{{ tr('待核实的停用建议（{0}）', runDetail.details.unowned_disable_candidates.length) }}</h4>
              <div class="sub">{{ tr('这些账号不由当前同步源管理。停用前请先核实归属。') }}</div>
              <ul class="cand-list">
                <li v-for="(item, idx) in runDetail.details.unowned_disable_candidates" :key="idx" class="mono">
                  {{ formatMissingCandidate(item) }}
                </li>
              </ul>
            </div>

            <div v-if="runDetail.details?.membership_candidates?.length" class="cand-box">
              <h4>{{ tr('待核实的成员关系（{0}）', runDetail.details.membership_candidates.length) }}</h4>
              <ul class="cand-list">
                <li v-for="(item, idx) in runDetail.details.membership_candidates" :key="idx" class="mono">
                  {{ formatMembershipCandidate(item) }}
                </li>
              </ul>
            </div>
          </div>

          <!-- Guidance for non-dry_run guardrail/review runs -->
          <div v-if="needsPreviewBeforeConfirm" class="confirm-box">
            <div style="display: flex; align-items: flex-start; gap: 8px">
              <AlertTriangle :size="16" style="color: var(--warn); flex-shrink: 0; margin-top: 2px" />
              <div style="font-size: 12.5px">
                <strong>{{ tr('需先生成差异预览后再确认') }}</strong>{{ tr('：当前记录属于') }} <code class="mono">{{ tr('{0}（{1}）', runModeLabel(runDetail.mode), runDetail.mode) }}</code>{{ tr('，服务端仅允许确认模式为') }} <code class="mono">dry_run</code> {{ tr('的最新预览快照（直接确认非预览运行会返回 409）。请点击下方「运行差异预览」生成最新预览，再勾选核对并提交') }} <code class="mono">forceConfirm</code>{{ tr('。') }}
              </div>
            </div>
          </div>

          <!-- forceConfirm confirmation checkbox (strictly dry_run) -->
          <div v-if="canForceConfirm" class="confirm-box">
            <div style="display: flex; align-items: flex-start; gap: 8px; margin-bottom: 10px">
              <AlertTriangle :size="16" style="color: var(--warn); flex-shrink: 0; margin-top: 2px" />
              <div style="font-size: 12.5px">
                <strong>{{ tr('二次确认应用（forceConfirm）') }}</strong>{{ tr('：后端将重读实时目录并核对') }} <code class="mono">runId + configVersion + diffDigest</code>{{ tr('，一并应用本预览中的成员关系、部门范围与授权变更；同一预览只能成功确认一次。') }}
              </div>
            </div>
            <label style="display: flex; align-items: center; gap: 8px; font-size: 12.5px; cursor: pointer">
              <input v-model="confirmChecked" type="checkbox" />
              <span>{{ tr('我已逐项核对上述变更与范围收缩清单，确认按此快照提交变更') }}</span>
            </label>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="runDlg?.close()">{{ tr('关闭') }}</button>
          <button
            v-if="needsPreviewBeforeConfirm"
            class="btn btn-primary"
            type="button"
            :disabled="previewFromDetailBusy"
            @click="runPreviewFromDetail"
          >
            <Play :size="13" /> {{ previewFromDetailBusy ? tr('生成预览中…') : tr('运行差异预览') }}
          </button>
          <button
            v-if="canForceConfirm"
            class="btn btn-primary"
            type="button"
            :disabled="!confirmChecked || confirmBusy"
            @click="submitForceConfirm"
          >
            {{ confirmBusy ? tr('重读核对并应用中…') : tr('确认应用此预览（forceConfirm）') }}
          </button>
        </div>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.provider-search { display: flex; gap: 6px; align-items: center; min-width: 0; flex: 0 1 300px; }
.form-grid > .field { min-width: 0; }
.view-stack { display: flex; flex-direction: column; gap: 16px; }
.page-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 16px; flex-wrap: wrap; }
.page-head h1 { margin: 0; font-size: 20px; font-weight: 650; letter-spacing: -0.02em; }
.row-selected td { background: var(--accent-soft); }

.sub-box {
  padding: 12px 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border);
  background: var(--surface-subtle);
}
.switch-list { display: flex; flex-direction: column; gap: 8px; }
.switch-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  font-size: 12.5px;
  cursor: pointer;
}

.run-meta-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 16px;
  padding: 12px;
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
.kpi-mini-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
.kpi-mini {
  padding: 8px 10px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  background: var(--surface);
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.kpi-mini span { font-size: 11px; color: var(--text-muted); }
.kpi-mini strong { font-size: 14px; font-weight: 650; }

.cand-stack { display: flex; flex-direction: column; gap: 10px; }
.cand-box {
  padding: 10px 12px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--border);
  background: var(--surface-subtle);
}
.cand-warn {
  border-color: rgba(255, 149, 0, 0.35);
  background: rgba(255, 149, 0, 0.06);
}
.cand-box h4 {
  margin: 0 0 8px;
  font-size: 12.5px;
  font-weight: 600;
  display: flex;
  align-items: center;
  gap: 6px;
}
.chip-list { display: flex; flex-wrap: wrap; gap: 6px; }
.cand-list { margin: 0; padding-left: 18px; display: flex; flex-direction: column; gap: 4px; font-size: 12px; }

.confirm-box {
  padding: 12px 14px;
  border-radius: var(--radius-sm);
  border: 1px solid rgba(255, 149, 0, 0.4);
  background: rgba(255, 149, 0, 0.07);
}

@media (max-width: 720px) {
  .run-meta-grid { grid-template-columns: 1fr; }
  .kpi-mini-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
