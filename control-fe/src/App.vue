<script setup>
import { computed, defineAsyncComponent, h, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import {
  Activity,
  AlertTriangle,
  BarChart3,
  BellRing,
  Box,
  Building2,
  CircleDollarSign,
  Cpu,
  Database,
  Gauge,
  Gift,
  GitBranch,
  KeyRound,
  LayoutDashboard,
  LogOut,
  Menu,
  PanelLeftClose,
  PanelLeftOpen,
  QrCode,
  ReceiptText,
  RefreshCw,
  Settings,
  ShieldCheck,
  Tags,
  Terminal,
  Users,
  X,
} from 'lucide-vue-next'
import { ALL_ADMIN_SCOPES, DEMO_MODE_ENABLED, adminSession, controlApi, hasAnyPerm, logoutAdmin, refreshAdminSession, setAdminMode, setAdminTokens } from './api/client.js'
import { formatIdentityPreset, formatMqBanner, parseExternalAuthCallback, sanitizeSiteSettings } from './utils/format.js'
import { readContext, routeHash } from './utils/routeContext.js'
import ContextTip from './components/ContextTip.vue'

// A refresh gets the current asset manifest while preserving the URL and its filters.
function lazyView(loader) {
  return defineAsyncComponent({
    loader,
    errorComponent: () => h('div', { class: 'card empty-state', role: 'alert' }, [
      h('p', '页面加载失败，可能是网络中断或版本已更新。请检查网络后刷新重试。'),
      h('button', { type: 'button', class: 'btn', onClick: () => window.location.reload() }, '刷新页面'),
    ]),
  })
}

const DashboardView = lazyView(() => import('./views/DashboardView.vue'))
const AnalyticsView = lazyView(() => import('./views/AnalyticsView.vue'))
const CostAnalyticsView = lazyView(() => import('./views/CostAnalyticsView.vue'))
const ClusterMonitorView = lazyView(() => import('./views/ClusterMonitorView.vue'))
const AlertsView = lazyView(() => import('./views/AlertsView.vue'))
const CatalogView = lazyView(() => import('./views/CatalogView.vue'))
const RoutingPolicyView = lazyView(() => import('./views/RoutingPolicyView.vue'))
const ConcurrencyView = lazyView(() => import('./views/ConcurrencyView.vue'))
const OutboundPolicyView = lazyView(() => import('./views/OutboundPolicyView.vue'))
const PlaygroundOpsView = lazyView(() => import('./views/PlaygroundOpsView.vue'))
const AccountsView = lazyView(() => import('./views/AccountsView.vue'))
const PricingView = lazyView(() => import('./views/PricingView.vue'))
const BillingOpsView = lazyView(() => import('./views/BillingOpsView.vue'))
const OperationsGrowthView = lazyView(() => import('./views/OperationsGrowthView.vue'))
const ObservabilityView = lazyView(() => import('./views/ObservabilityView.vue'))
const IdentityDirectoryView = lazyView(() => import('./views/IdentityDirectoryView.vue'))
const PlatformSettingsView = lazyView(() => import('./views/PlatformSettingsView.vue'))
const StorageOpsView = lazyView(() => import('./views/StorageOpsView.vue'))

// Keep this a plain boolean so Vue can compile out the mode switch in live builds.
const demoEnabled = DEMO_MODE_ENABLED === true
const currentHash = ref(window.location.hash)
const route = computed(() => readHash(currentHash.value))
const routeContext = computed(() => readContext(currentHash.value))

const STORAGE_SSO_PENDING = 'llm_control_sso_pending'

// Gate auth tabs: 'login' | 'bootstrap' | 'token'
const gateTab = ref('login')
const authBusy = ref(false)
const authError = ref('')
const forcePasswordChange = ref(false)
const loginForm = reactive({ login: '', password: '' })
const changePwdForm = reactive({ newPassword: '', confirmPassword: '' })
const bootstrapForm = reactive({ bootstrapToken: '', login: 'admin', password: '', portalPassword: '' })
const tokenForm = reactive({ catalogToken: '', accountsToken: '' })
const identityProviders = ref([])
const showLdapForm = ref(false)
const ldapForm = reactive({ providerId: '', username: '', password: '' })

const ssoProviders = computed(() => identityProviders.value.filter(p => p.kind === 'oidc' || p.kind === 'oauth2'))
const ldapProviders = computed(() => identityProviders.value.filter(p => p.kind === 'ldap'))
const mqBanner = computed(() => formatMqBanner(adminSession.mqStatus))
const mqRefreshing = ref(false)
let mqPollTimer = null

const toast = ref(null)
let toastTimer = null
const sidebarCollapsed = ref(localStorage.getItem('control.sidebarCollapsed') === '1')
const mobileRailOpen = ref(false)
const siteBrand = computed(() => sanitizeSiteSettings(adminSession.siteSettings))
const defaultSiteIcon = import.meta.env.BASE_URL + 'favicon.svg'
const logoLoadFailed = ref(false)
const siteLogo = computed(() => (!logoLoadFailed.value && siteBrand.value.logoUrl) || defaultSiteIcon)

function applyAdminSiteHeadMeta(site) {
  if (typeof document === 'undefined') return
  const titleName = site?.siteName || 'Zooway'
  document.title = `${titleName} · 运营后台`
  document.querySelector('link[rel="icon"]')?.setAttribute('href', site?.faviconUrl || defaultSiteIcon)
}

watch(siteBrand, (next) => {
  logoLoadFailed.value = false
  applyAdminSiteHeadMeta(next)
}, { immediate: true, deep: true })

function toggleSidebar() {
  sidebarCollapsed.value = !sidebarCollapsed.value
  try { localStorage.setItem('control.sidebarCollapsed', sidebarCollapsed.value ? '1' : '0') } catch {}
}

const scopeLabels = {
  catalog: '目录与路由',
  accounts: '租户与团队',
  security: '运维与安全',
  pricing: '价目与定价',
  finance: '账务与钱包',
  audit: '审计与观测',
  operations: '告警与存储运维',
}

const permissionSummary = computed(() => {
  const perms = adminSession.permissions || []
  if (!perms.length) return ''
  if (perms.length >= ALL_ADMIN_SCOPES.length) return `全部 ${ALL_ADMIN_SCOPES.length} 域权限`
  if (perms.length <= 2) return perms.map(p => scopeLabels[p] || p).join(' · ')
  return `${perms.length} 域权限`
})

const permissionTipItems = computed(() =>
  (adminSession.permissions || []).map(p => `${scopeLabels[p] || p} (${p})`),
)

const rawNavGroups = [
  {
    title: '平台态势',
    items: [
      { id: 'dashboard', label: '总览与告警', icon: LayoutDashboard, perms: ['audit', 'operations', 'finance', 'catalog', 'accounts', 'pricing', 'security'] },
      { id: 'analytics', label: '流量与性能分析', icon: BarChart3, perms: ['audit', 'operations'] },
      { id: 'cost', label: '成本与大客户分析', icon: CircleDollarSign, perms: ['finance', 'audit'] },
      { id: 'cluster', label: '节点与 JVM 监控', icon: Cpu, perms: ['operations', 'audit'] },
      { id: 'observability', label: '全链路诊断', icon: Activity, perms: ['audit'] },
      { id: 'alerts', label: '告警与通知', icon: BellRing, perms: ['operations', 'audit'] },
    ],
  },
  {
    title: '模型与流量治理',
    items: [
      { id: 'catalog', label: '模型目录与发布', icon: Box, perms: ['catalog', 'audit'] },
      { id: 'routing', label: '路由池与容错', icon: GitBranch, perms: ['catalog'] },
      { id: 'concurrency', label: '并发调度', icon: Gauge, perms: ['catalog', 'operations'] },
      { id: 'outbound', label: '出站与信息隔离', icon: ShieldCheck, perms: ['catalog'] },
      { id: 'playground', label: '运营调试台', icon: Terminal, perms: ['catalog'] },
    ],
  },
  {
    title: '商业化与账务',
    items: [
      { id: 'accounts', label: '租户与团队', icon: Users, perms: ['accounts', 'finance'] },
      { id: 'pricing', label: '价目与定价', icon: Tags, perms: ['pricing', 'audit'] },
      { id: 'billing', label: '账务与任务运维', icon: ReceiptText, perms: ['finance', 'audit', 'operations'] },
      { id: 'growth', label: '通知与发布中心', icon: Gift, perms: ['operations', 'finance'] },
    ],
  },
  {
    title: '平台安全与存储运维',
    items: [
      { id: 'identity', label: '企业身份与目录同步', icon: Building2, perms: ['security'] },
      { id: 'settings', label: '系统设置与审计', icon: Settings, perms: ['security', 'accounts', 'audit', 'operations', 'catalog'] },
      { id: 'storage', label: '存储盘点与清理', icon: Database, perms: ['operations', 'finance'] },
    ],
  },
]

const navGroups = computed(() =>
  rawNavGroups
    .map(g => ({ ...g, items: g.items.filter(item => hasAnyPerm(item.perms)) }))
    .filter(g => g.items.length > 0),
)

const permittedRouteIds = computed(() => new Set(navGroups.value.flatMap(g => g.items.map(i => i.id))))

watch([() => adminSession.signedIn, permittedRouteIds, route], ([signedIn, ids]) => {
  if (signedIn && ids.size && !ids.has(route.value)) {
    const first = navGroups.value[0]?.items[0]?.id
    if (first) navigate(first)
  }
})

function readHash(hash) {
  const validRoutes = new Set([
    'dashboard', 'analytics', 'cost', 'cluster', 'observability', 'alerts',
    'catalog', 'routing', 'concurrency', 'outbound', 'playground',
    'accounts', 'pricing', 'billing', 'growth', 'identity', 'settings', 'storage',
  ])
  let clean = hash.split('?', 1)[0] || '#/dashboard'
  if (clean.startsWith('#')) clean = clean.slice(1)
  if (clean.startsWith('/')) clean = clean.slice(1)
  if (clean === 'billing-ops') return 'billing'
  return validRoutes.has(clean) ? clean : 'dashboard'
}

function navigate(next, context) {
  mobileRailOpen.value = false
  if (adminSession.signedIn && !permittedRouteIds.value.has(next)) {
    showToast('当前账号无权访问此页面', 'warn')
    return
  }
  window.location.hash = routeHash(next, context)
  currentHash.value = window.location.hash
  window.scrollTo({ top: 0 })
}

function drilldownAnalytics(filter) {
  navigate('analytics', filter)
}

function inspectTrace(requestId, context) {
  navigate('observability', { ...context, requestId })
}

function showToast(text, kind = 'ok') {
  toast.value = { text, kind }
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => { toast.value = null }, 3200)
}

function clearGateSecrets() {
  loginForm.password = ''
  changePwdForm.newPassword = changePwdForm.confirmPassword = ''
  bootstrapForm.bootstrapToken = bootstrapForm.password = bootstrapForm.portalPassword = ''
  tokenForm.catalogToken = tokenForm.accountsToken = ''
  ldapForm.password = ''
  showLdapForm.value = false
  forcePasswordChange.value = false
}

function selectGateTab(next) {
  if (authBusy.value) return
  if (gateTab.value !== next) clearGateSecrets()
  authError.value = ''
  gateTab.value = next
}

async function submitOperatorLogin() {
  if (authBusy.value) return
  authError.value = ''
  authBusy.value = true
  try {
    adminSession.mode = 'live'
    localStorage.setItem('llm_control_mode', 'live')
    const res = await controlApi.loginOperator(loginForm.login.trim(), loginForm.password)
    if (res?.passwordChangeRequired) {
      forcePasswordChange.value = true
      changePwdForm.newPassword = ''
      changePwdForm.confirmPassword = ''
      return
    }
    if (!res?.sessionToken) throw new Error('登录未返回会话令牌')
    await setAdminTokens('', res.sessionToken)
    loginForm.password = ''
    forcePasswordChange.value = false
    showToast(`欢迎回来，${adminSession.login || loginForm.login}`)
  } catch (e) {
    authError.value = e.message || '登录失败'
  } finally {
    authBusy.value = false
  }
}

async function submitChangePassword() {
  if (authBusy.value) return
  authError.value = ''
  if (changePwdForm.newPassword.length < 12) {
    authError.value = '新密码长度至少 12 个字符'
    return
  }
  if (changePwdForm.newPassword !== changePwdForm.confirmPassword) {
    authError.value = '两次输入的新密码不一致'
    return
  }
  authBusy.value = true
  try {
    await controlApi.changeOperatorPassword(loginForm.login.trim(), loginForm.password, changePwdForm.newPassword)
    const res = await controlApi.loginOperator(loginForm.login.trim(), changePwdForm.newPassword)
    if (!res?.sessionToken) throw new Error('改密后登录失败')
    await setAdminTokens('', res.sessionToken)
    loginForm.password = ''
    changePwdForm.newPassword = ''
    changePwdForm.confirmPassword = ''
    forcePasswordChange.value = false
    showToast('密码已更新并进入运营控制台')
  } catch (e) {
    authError.value = e.message || '修改密码失败'
  } finally {
    authBusy.value = false
  }
}

async function submitBootstrap() {
  if (authBusy.value) return
  authError.value = ''
  if (!bootstrapForm.bootstrapToken.trim()) { authError.value = '请填写启动引导令牌'; return }
  if (bootstrapForm.password.length < 12 || bootstrapForm.portalPassword.length < 12) {
    authError.value = '运维密码与关联门户密码均至少 12 个字符'
    return
  }
  authBusy.value = true
  try {
    adminSession.mode = 'live'
    localStorage.setItem('llm_control_mode', 'live')
    const res = await controlApi.bootstrapOperator(bootstrapForm.bootstrapToken.trim(), {
      login: bootstrapForm.login.trim() || undefined,
      password: bootstrapForm.password,
      portalPassword: bootstrapForm.portalPassword,
    })
    const loginName = res?.login || bootstrapForm.login.trim() || 'admin'
    const loginRes = await controlApi.loginOperator(loginName, bootstrapForm.password)
    if (loginRes?.sessionToken) {
      await setAdminTokens('', loginRes.sessionToken)
      showToast(`已初始化首个管理员 ${loginName} 并登录`)
    } else if (loginRes?.passwordChangeRequired) {
      gateTab.value = 'login'
      loginForm.login = loginName
      loginForm.password = bootstrapForm.password
      forcePasswordChange.value = true
      showToast('初始化成功，请先完成首次改密以启用后台会话', 'info')
    } else {
      gateTab.value = 'login'
      loginForm.login = loginName
      showToast('初始化成功，请使用新账号登录')
    }
    bootstrapForm.bootstrapToken = ''
    bootstrapForm.password = ''
    bootstrapForm.portalPassword = ''
  } catch (e) {
    authError.value = e.message || '初始化引导失败'
  } finally {
    authBusy.value = false
  }
}

async function enterLiveTokens() {
  if (authBusy.value) return
  authError.value = ''
  if (!tokenForm.catalogToken.trim() && !tokenForm.accountsToken.trim()) {
    authError.value = '请至少填写一枚会话令牌'
    return
  }
  authBusy.value = true
  try {
    adminSession.mode = 'live'
    localStorage.setItem('llm_control_mode', 'live')
    if (!await setAdminTokens(tokenForm.catalogToken, tokenForm.accountsToken)) return
    tokenForm.catalogToken = ''
    tokenForm.accountsToken = ''
    showToast('已接入实时运营后台')
  } catch (e) {
    authError.value = e.message || '令牌校验失败'
  } finally {
    authBusy.value = false
  }
}

let providersRevision = 0
async function loadGateIdentityProviders() {
  const revision = ++providersRevision
  if (adminSession.signedIn) return
  try {
    const list = await controlApi.discoverIdentityProviders()
    if (revision !== providersRevision || adminSession.signedIn) return
    identityProviders.value = Array.isArray(list) ? list : []
    const firstLdap = identityProviders.value.find(p => p.kind === 'ldap')
    if (!ldapProviders.value.some(p => p.id === ldapForm.providerId)) ldapForm.providerId = firstLdap?.id || ''
  } catch {
    if (revision === providersRevision) identityProviders.value = []
  }
}

async function startAdminExternalLogin(provider) {
  if (authBusy.value) return
  authError.value = ''
  if (demoEnabled && adminSession.mode === 'demo') {
    await setAdminMode('demo')
    showToast(`演示模式：已模拟通过 ${provider.name} 登录运营控制台`)
    return
  }
  authBusy.value = true
  try {
    adminSession.mode = 'live'
    localStorage.setItem('llm_control_mode', 'live')
    const redirectUri = `${window.location.origin}${window.location.pathname}`
    const res = await controlApi.startExternalLogin(provider.kind, provider.id, redirectUri)
    if (!res?.authorizationUrl) throw new Error('服务端未返回企业登录跳转地址')
    sessionStorage.setItem(STORAGE_SSO_PENDING, JSON.stringify({
      providerId: provider.id,
      kind: provider.kind,
      name: provider.name,
    }))
    window.location.assign(res.authorizationUrl)
  } catch (e) {
    authError.value = e.message || '发起企业统一登录失败'
    authBusy.value = false
  }
}

async function submitAdminLdapLogin() {
  if (authBusy.value) return
  authError.value = ''
  if (!ldapForm.providerId || !ldapForm.username.trim() || !ldapForm.password) {
    authError.value = '请选择 LDAP 目录并输入域账号与密码'
    return
  }
  if (demoEnabled && adminSession.mode === 'demo') {
    await setAdminMode('demo')
    ldapForm.password = ''
    showLdapForm.value = false
    showToast(`演示模式：已模拟通过 LDAP 账号 ${ldapForm.username.trim()} 登录`)
    return
  }
  authBusy.value = true
  try {
    adminSession.mode = 'live'
    localStorage.setItem('llm_control_mode', 'live')
    const res = await controlApi.loginLdap(ldapForm.providerId, ldapForm.username.trim(), ldapForm.password)
    if (!res?.sessionToken) throw new Error('LDAP 登录未返回会话令牌')
    await setAdminTokens('', res.sessionToken)
    ldapForm.password = ''
    showLdapForm.value = false
    showToast(`LDAP 登录成功，欢迎 ${adminSession.login || ldapForm.username}`)
  } catch (e) {
    authError.value = e.message || 'LDAP 登录失败'
  } finally {
    authBusy.value = false
  }
}

async function handleExternalAuthCallbackIfPresent() {
  const cb = parseExternalAuthCallback(window.location.search)
  if (!cb) return false
  window.history.replaceState({}, document.title, `${window.location.pathname}${window.location.hash}`)
  let pending = null
  try {
    const raw = sessionStorage.getItem(STORAGE_SSO_PENDING)
    if (raw) pending = JSON.parse(raw)
  } catch {}
  sessionStorage.removeItem(STORAGE_SSO_PENDING)

  adminSession.mode = 'live'
  localStorage.setItem('llm_control_mode', 'live')
  if (!cb.ok) {
    adminSession.signedIn = false
    authError.value = cb.errorDescription || `企业登录已取消或拒绝（${cb.error}）`
    return true
  }
  if (!pending?.providerId) {
    adminSession.signedIn = false
    authError.value = '登录回调上下文已失效，请在同一浏览器窗口重新发起企业登录。'
    return true
  }
  authBusy.value = true
  authError.value = ''
  try {
    const res = await controlApi.completeExternalLogin(pending.kind || 'oidc', pending.providerId, cb.state, cb.code)
    if (!res?.sessionToken) throw new Error('回调未返回运营会话令牌')
    await setAdminTokens('', res.sessionToken)
    showToast(`已通过 ${pending.name || pending.providerId} 登录运营控制台`)
  } catch (e) {
    adminSession.signedIn = false
    authError.value = e.message || '企业统一登录回调校验失败'
  } finally {
    authBusy.value = false
  }
  return true
}

function stopMqPolling() {
  if (mqPollTimer) {
    clearInterval(mqPollTimer)
    mqPollTimer = null
  }
}

function startMqPolling() {
  stopMqPolling()
  if (!adminSession.signedIn || adminSession.mode !== 'live') return
  mqPollTimer = setInterval(() => {
    refreshAdminSession().catch(() => {})
  }, 30_000)
}

async function manualRefreshMqStatus() {
  mqRefreshing.value = true
  try {
    await refreshAdminSession()
  } catch (e) {
    showToast(e.message || '刷新 MQ 健康状态失败', 'warn')
  } finally {
    mqRefreshing.value = false
  }
}

watch(showLdapForm, shown => { if (!shown) ldapForm.password = '' })

watch(
  [() => adminSession.signedIn, () => adminSession.mode],
  ([signedIn, mode]) => {
    if (signedIn && mode === 'live') startMqPolling()
    else stopMqPolling()
    if (signedIn) {
      ++providersRevision
      clearGateSecrets()
    } else loadGateIdentityProviders()
  },
)

async function switchMode(mode) {
  if (authBusy.value) return
  if (!DEMO_MODE_ENABLED && mode === 'demo') return
  try { await setAdminMode(mode) } catch (e) { showToast(e.message, 'warn'); return }
  if (adminSession.mode !== mode) return
  controlApi.getPublicSiteSettings().catch(() => {})
  showToast(demoEnabled && adminSession.mode === 'demo' ? '已切换至本地演示模式' : '已切换至实时后端模式', 'info')
}

async function signOut() {
  stopMqPolling()
  try { await logoutAdmin() } catch (e) { showToast(e.message, 'warn'); return }
  forcePasswordChange.value = false
  showToast('已退出登录并注销服务端会话', 'info')
}

function onHashChange() {
  mobileRailOpen.value = false
  currentHash.value = window.location.hash
}

onMounted(async () => {
  window.addEventListener('hashchange', onHashChange)
  const handledCallback = await handleExternalAuthCallbackIfPresent()
  if (!handledCallback && adminSession.mode === 'live') {
    authBusy.value = true
    try { await setAdminMode('live') } catch (e) { showToast(e.message, 'warn') }
    finally { authBusy.value = false }
  }
  if (DEMO_MODE_ENABLED && adminSession.mode === 'demo') {
    adminSession.mqStatus = adminSession.demo?.mqStatus || null
  }
  controlApi.getPublicSiteSettings().catch(() => {})
  if (adminSession.signedIn && adminSession.mode === 'live') startMqPolling()
  if (!adminSession.signedIn) loadGateIdentityProviders()
})

onUnmounted(() => {
  stopMqPolling()
  clearTimeout(toastTimer)
  window.removeEventListener('hashchange', onHashChange)
})
</script>

<template>
  <div v-if="!adminSession.signedIn" class="gate-screen">
    <div class="card gate-card">
      <div style="display: flex; align-items: center; gap: 12px; margin-bottom: 16px">
        <div class="rail-logo">
          <img :src="siteLogo" alt="" class="rail-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
        </div>
        <div>
          <h1 style="margin: 0; font-size: 19px; font-weight: 650; letter-spacing: -0.02em">{{ siteBrand.siteName }} Control</h1>
          <div style="font-size: 12.5px; color: var(--text-muted)">{{ siteBrand.siteSubtitle || 'Control Plane & Operations Console' }}</div>
        </div>
      </div>

      <div class="tabs" style="margin-bottom: 14px; width: 100%">
        <button type="button" class="tab-btn" style="flex: 1" :class="{ active: gateTab === 'login' }" :disabled="authBusy" @click="selectGateTab('login')">账号登录</button>
        <button type="button" class="tab-btn" style="flex: 1" :class="{ active: gateTab === 'bootstrap' }" :disabled="authBusy" @click="selectGateTab('bootstrap')">首次初始化</button>
        <button type="button" class="tab-btn" style="flex: 1" :class="{ active: gateTab === 'token' }" :disabled="authBusy" @click="selectGateTab('token')">会话令牌</button>
      </div>

      <!-- Tab 1: Named Operator Login + Forced Password Change -->
      <form v-if="gateTab === 'login' && !forcePasswordChange" style="display: flex; flex-direction: column; gap: 13px" @submit.prevent="submitOperatorLogin">
        <div class="alert alert-info" style="margin: 0">
          使用命名运维账号登录，后台将按账号拥有的 7 域权限（catalog / accounts / security / pricing / finance / audit / operations）动态呈现菜单。
        </div>
        <div class="field">
          <label for="op-login">运维账号 (login)</label>
          <input id="op-login" v-model="loginForm.login" class="input" autocomplete="username" placeholder="输入运维用户名" required />
        </div>
        <div class="field">
          <label for="op-pwd">密码</label>
          <input id="op-pwd" v-model="loginForm.password" class="input" type="password" autocomplete="current-password" required />
        </div>
        <p v-if="authError" class="alert alert-danger" style="margin: 0">{{ authError }}</p>
        <div style="display: flex; gap: 8px; margin-top: 4px" :style="{ justifyContent: demoEnabled ? 'space-between' : 'flex-end' }">
          <button v-if="demoEnabled" class="btn" type="button" :disabled="authBusy" @click="switchMode('demo')">进入本地演示</button>
          <button class="btn btn-primary" type="submit" :disabled="authBusy">{{ authBusy ? '登录中…' : '登录控制台' }}</button>
        </div>

        <template v-if="ssoProviders.length || ldapProviders.length">
          <div class="sso-divider"><span>或使用企业统一身份登录</span></div>
          <div v-if="ssoProviders.length" class="sso-btn-list">
            <button
              v-for="p in ssoProviders"
              :key="p.id"
              type="button"
              class="btn sso-btn"
              :disabled="authBusy"
              @click="startAdminExternalLogin(p)"
            >
              <QrCode v-if="p.kind === 'oauth2'" :size="15" />
              <KeyRound v-else :size="15" />
              <span>{{ p.name }}</span>
              <span class="badge">{{ formatIdentityPreset(p.kind, p.preset) }}</span>
            </button>
          </div>

          <div v-if="ldapProviders.length" class="ldap-panel">
            <button
              type="button"
              class="btn btn-ghost btn-sm"
              style="width: 100%; justify-content: center"
              @click="showLdapForm = !showLdapForm"
            >
              {{ showLdapForm ? '收起 LDAP 域账号登录' : '使用 LDAP / AD 域账号登录' }}
            </button>
            <div v-if="showLdapForm" class="ldap-fields">
              <div v-if="ldapProviders.length > 1" class="field">
                <label>选择 LDAP 目录</label>
                <select v-model="ldapForm.providerId" class="select">
                  <option v-for="lp in ldapProviders" :key="lp.id" :value="lp.id">{{ lp.name }}</option>
                </select>
              </div>
              <div class="field">
                <label>域账号用户名</label>
                <input v-model="ldapForm.username" class="input" autocomplete="username" placeholder="uid / sAMAccountName / UPN" />
              </div>
              <div class="field">
                <label>域账号密码</label>
                <input v-model="ldapForm.password" class="input" type="password" autocomplete="current-password" />
              </div>
              <button class="btn btn-soft" type="button" :disabled="authBusy" @click="submitAdminLdapLogin">
                {{ authBusy ? '校验中…' : 'LDAP 域账号登录' }}
              </button>
            </div>
          </div>
        </template>
      </form>

      <form v-else-if="gateTab === 'login' && forcePasswordChange" style="display: flex; flex-direction: column; gap: 13px" @submit.prevent="submitChangePassword">
        <div class="alert alert-warn" style="margin: 0">
          账号 <strong class="mono">{{ loginForm.login }}</strong> 首次登录须先修改初始密码（至少 12 个字符）。
        </div>
        <div class="field">
          <label>新密码（至少 12 字符）</label>
          <input v-model="changePwdForm.newPassword" class="input" type="password" minlength="12" required />
        </div>
        <div class="field">
          <label>确认新密码</label>
          <input v-model="changePwdForm.confirmPassword" class="input" type="password" minlength="12" required />
        </div>
        <p v-if="authError" class="alert alert-danger" style="margin: 0">{{ authError }}</p>
        <div style="display: flex; justify-content: space-between; gap: 8px">
          <button class="btn" type="button" :disabled="authBusy" @click="clearGateSecrets">返回登录</button>
          <button class="btn btn-primary" type="submit" :disabled="authBusy">{{ authBusy ? '提交中…' : '修改密码并登录' }}</button>
        </div>
      </form>

      <!-- Tab 2: First-Time Bootstrap -->
      <form v-else-if="gateTab === 'bootstrap'" style="display: flex; flex-direction: column; gap: 12px" @submit.prevent="submitBootstrap">
        <div class="alert alert-info" style="margin: 0">
          全新实例首次启动时，使用服务端引导令牌调用 <code class="mono">POST /auth/bootstrap</code> 创建首个超级运维账号及关联门户账号。
        </div>
        <div class="field">
          <label>启动引导令牌（后端环境变量 <code class="mono">CONTROL_ACCOUNTS_ADMIN_TOKEN</code>）</label>
          <input v-model="bootstrapForm.bootstrapToken" class="input mono" type="password" autocomplete="off" required />
        </div>
        <div class="field">
          <label>初始运维用户名</label>
          <input v-model="bootstrapForm.login" class="input mono" placeholder="admin" />
        </div>
        <div class="field">
          <label>运维控制台密码（至少 12 字符）</label>
          <input v-model="bootstrapForm.password" class="input" type="password" minlength="12" required />
        </div>
        <div class="field">
          <label>关联门户账号密码（至少 12 字符，须与运维密码不同）</label>
          <input v-model="bootstrapForm.portalPassword" class="input" type="password" minlength="12" required />
        </div>
        <p v-if="authError" class="alert alert-danger" style="margin: 0">{{ authError }}</p>
        <div style="display: flex; gap: 8px" :style="{ justifyContent: demoEnabled ? 'space-between' : 'flex-end' }">
          <button v-if="demoEnabled" class="btn" type="button" :disabled="authBusy" @click="switchMode('demo')">进入本地演示</button>
          <button class="btn btn-primary" type="submit" :disabled="authBusy">{{ authBusy ? '引导中…' : '完成初始化' }}</button>
        </div>
      </form>

      <!-- Tab 3: Direct Session Token -->
      <form v-else style="display: flex; flex-direction: column; gap: 13px" @submit.prevent="enterLiveTokens">
        <div class="alert alert-info" style="margin: 0">
          可直接粘贴已签发的个人会话令牌（<code class="mono">lgo_…</code>），或测试环境双域令牌接入。
        </div>
        <div class="field">
          <label for="tok-accounts">会话令牌 (Operator Session Token)</label>
          <input id="tok-accounts" v-model="tokenForm.accountsToken" class="input mono" type="password" autocomplete="off" placeholder="lgo_..." />
        </div>
        <div class="field">
          <label for="tok-catalog">目录独立令牌（可选，留空自动复用上方令牌）</label>
          <input id="tok-catalog" v-model="tokenForm.catalogToken" class="input mono" type="password" autocomplete="off" placeholder="留空自动复用" />
        </div>
        <p v-if="authError" class="alert alert-danger" style="margin: 0">{{ authError }}</p>
        <div style="display: flex; gap: 8px" :style="{ justifyContent: demoEnabled ? 'space-between' : 'flex-end' }">
          <button v-if="demoEnabled" class="btn" type="button" :disabled="authBusy" @click="switchMode('demo')">进入本地演示</button>
          <button class="btn btn-primary" type="submit" :disabled="authBusy">{{ authBusy ? '校验中…' : '接入控制台' }}</button>
        </div>
      </form>
    </div>
  </div>

  <div v-else class="ops-shell" :class="{ 'rail-collapsed': sidebarCollapsed }">
    <Transition name="scrim-fade">
      <div v-if="mobileRailOpen" class="mobile-scrim" @click="mobileRailOpen = false" />
    </Transition>
    <aside class="rail" :class="{ 'drawer-open': mobileRailOpen }">
      <div class="rail-head">
        <div class="rail-logo" aria-hidden="true">
          <img :src="siteLogo" alt="" class="rail-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
        </div>
        <div v-if="!sidebarCollapsed" style="flex: 1; min-width: 0">
          <div class="rail-title">{{ siteBrand.siteName }}</div>
          <div class="rail-sub">{{ siteBrand.siteSubtitle || 'Operations Console' }}</div>
        </div>
        <button class="btn btn-ghost btn-sm btn-icon mobile-only" type="button" aria-label="关闭导航" @click="mobileRailOpen = false">
          <X :size="16" />
        </button>
      </div>

      <nav class="rail-nav" aria-label="运营导航">
        <div v-for="group in navGroups" :key="group.title" class="rail-group">
          <div v-if="!sidebarCollapsed" class="rail-group-title">{{ group.title }}</div>
          <div v-else class="rail-group-sep" />
          <button
            v-for="item in group.items"
            :key="item.id"
            type="button"
            class="rail-item"
            :class="{ active: route === item.id }"
            :title="sidebarCollapsed ? item.label : ''"
            :aria-label="item.label"
            @click="navigate(item.id)"
          >
            <component :is="item.icon" :size="16" :stroke-width="1.75" aria-hidden="true" />
            <span v-if="!sidebarCollapsed">{{ item.label }}</span>
          </button>
        </div>
      </nav>

      <div v-if="demoEnabled" class="rail-foot">
        <div v-if="!sidebarCollapsed" class="rail-mode" role="group" aria-label="数据源模式">
          <button type="button" :class="{ active: adminSession.mode === 'demo' }" @click="switchMode('demo')">演示模式</button>
          <button type="button" :class="{ active: adminSession.mode === 'live' }" @click="switchMode('live')">实时后端</button>
        </div>
        <button
          v-else
          type="button"
          class="btn btn-sm btn-ghost rail-mode-mini"
          :title="`当前：${adminSession.mode === 'demo' ? '演示模式' : '实时后端'}（点击切换）`"
          @click="switchMode(adminSession.mode === 'demo' ? 'live' : 'demo')"
        >
          {{ adminSession.mode === 'demo' ? '演示' : '实时' }}
        </button>
      </div>
    </aside>

    <div class="workspace">
      <header class="ops-topbar">
        <div class="topbar-status">
          <button
            type="button"
            class="btn btn-ghost btn-sm btn-icon desktop-only"
            :title="sidebarCollapsed ? '展开左侧导航栏' : '收起左侧导航栏'"
            :aria-label="sidebarCollapsed ? '展开左侧导航栏' : '收起左侧导航栏'"
            @click="toggleSidebar"
          >
            <PanelLeftOpen v-if="sidebarCollapsed" :size="16" :stroke-width="1.8" />
            <PanelLeftClose v-else :size="16" :stroke-width="1.8" />
          </button>
          <button
            type="button"
            class="btn btn-ghost btn-sm btn-icon mobile-only"
            aria-label="打开导航菜单"
            :aria-expanded="mobileRailOpen"
            @click="mobileRailOpen = true"
          >
            <Menu :size="17" :stroke-width="1.8" />
          </button>
          <template v-if="demoEnabled">
            <span class="status-dot" :class="adminSession.mode === 'demo' ? 'dot-amber' : 'dot-green'" />
            <span class="status-label">
              {{ adminSession.mode === 'demo' ? '本地演示环境' : '实时后端' }}
            </span>
          </template>
        </div>
        <div class="topbar-right">
          <span class="topbar-env mono desktop-only">{{ adminSession.timeZone }}</span>
          <template v-if="adminSession.mode === 'live'">
            <span v-if="permissionSummary" class="topbar-perm desktop-only">
              <span class="badge badge-brand">{{ permissionSummary }}</span>
              <ContextTip
                title="当前运维账号已授权权限域"
                :sections="[{ heading: '有效权限清单', items: permissionTipItems }]"
              />
            </span>
            <div class="topbar-user">
              <span class="topbar-avatar">{{ (adminSession.login || 'A').slice(0, 1).toUpperCase() }}</span>
              <span class="topbar-login">{{ adminSession.login || 'admin' }}</span>
              <button
                class="btn btn-ghost btn-sm btn-icon"
                type="button"
                aria-label="退出登录"
                title="退出登录并注销服务端会话"
                @click="signOut"
              >
                <LogOut :size="14" :stroke-width="1.8" />
              </button>
            </div>
          </template>
          <span v-else class="topbar-env mono desktop-only">· Control Plane</span>
        </div>
      </header>

      <div
        v-if="mqBanner"
        class="mq-banner"
        :class="`mq-banner-${mqBanner.tone}`"
        :role="mqBanner.role"
        :aria-live="mqBanner.role === 'alert' ? 'assertive' : 'polite'"
      >
        <div class="mq-banner-main">
          <AlertTriangle :size="14" :stroke-width="2" class="mq-banner-icon" aria-hidden="true" />
          <strong class="mq-banner-title">{{ mqBanner.title }}</strong>
          <span v-if="mqBanner.detail" class="mq-banner-detail">{{ mqBanner.detail }}</span>
        </div>
        <div class="mq-banner-actions">
          <button v-if="permittedRouteIds.has('alerts')" type="button" class="mq-banner-link" @click="navigate('alerts')">查看告警</button>
          <button v-if="permittedRouteIds.has('cluster')" type="button" class="mq-banner-link" @click="navigate('cluster')">节点监控</button>
          <button
            v-if="adminSession.mode === 'live'"
            type="button"
            class="mq-banner-link"
            :disabled="mqRefreshing"
            aria-label="刷新 MQ 健康状态"
            @click="manualRefreshMqStatus"
          >
            <RefreshCw :size="12" :class="{ spin: mqRefreshing }" />
          </button>
        </div>
      </div>

      <main class="ops-content" :class="{ 'ops-content-fluid': route === 'observability' }">
        <Transition :key="`${adminSession.mode}:${adminSession.userId}:${currentHash}`" name="page-fade" mode="out-in">
          <DashboardView v-if="route === 'dashboard'" key="dashboard" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <AnalyticsView v-else-if="route === 'analytics'" key="analytics" :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <CostAnalyticsView v-else-if="route === 'cost'" key="cost" :initial-filter="routeContext" @navigate="navigate" @drilldown-analytics="drilldownAnalytics" @toast="showToast" />
          <ClusterMonitorView v-else-if="route === 'cluster'" key="cluster" @navigate="navigate" @toast="showToast" />
          <AlertsView v-else-if="route === 'alerts'" key="alerts" @navigate="navigate" @toast="showToast" />
          <CatalogView v-else-if="route === 'catalog'" key="catalog" :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <RoutingPolicyView v-else-if="route === 'routing'" key="routing" @navigate="navigate" @toast="showToast" />
          <ConcurrencyView v-else-if="route === 'concurrency'" key="concurrency" @navigate="navigate" @toast="showToast" />
          <OutboundPolicyView v-else-if="route === 'outbound'" key="outbound" @navigate="navigate" @toast="showToast" />
          <PlaygroundOpsView v-else-if="route === 'playground'" key="playground" :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <AccountsView v-else-if="route === 'accounts'" key="accounts" :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <PricingView v-else-if="route === 'pricing'" key="pricing" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <BillingOpsView v-else-if="route === 'billing'" key="billing" :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <OperationsGrowthView v-else-if="route === 'growth'" key="growth" @navigate="navigate" @toast="showToast" />
          <ObservabilityView v-else-if="route === 'observability'" key="observability" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <IdentityDirectoryView v-else-if="route === 'identity'" key="identity" @toast="showToast" />
          <PlatformSettingsView v-else-if="route === 'settings'" key="settings" @toast="showToast" />
          <StorageOpsView v-else-if="route === 'storage'" key="storage" @toast="showToast" />
        </Transition>
      </main>
    </div>

    <Transition name="toast-pop">
      <div v-if="toast" class="toast" :class="`toast-${toast.kind}`" role="status" aria-live="polite">
        {{ toast.text }}
      </div>
    </Transition>
  </div>
</template>

<style scoped>
.gate-screen {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: 24px;
  background: radial-gradient(circle at 20% 10%, rgba(0, 113, 227, 0.08), transparent 45%), var(--bg);
}
.gate-card {
  width: min(510px, 100%);
  padding: 28px;
}
.sso-divider {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 11.5px;
  color: var(--text-muted);
  margin-top: 4px;
}
.sso-divider::before,
.sso-divider::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--border);
}
.sso-btn-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.sso-btn {
  width: 100%;
  justify-content: center;
}
.ldap-panel {
  border-top: 1px solid var(--border-subtle);
  padding-top: 8px;
}
.ldap-fields {
  margin-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border);
}

.mq-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 7px 28px;
  font-size: 12.5px;
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}
.mq-banner-info {
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  border-bottom-color: rgba(0, 113, 227, 0.2);
}
.mq-banner-warn {
  background: var(--warn-soft);
  color: var(--warn);
  border-bottom-color: rgba(255, 149, 0, 0.28);
}
.mq-banner-danger {
  background: var(--danger-soft);
  color: var(--danger);
  border-bottom-color: rgba(255, 59, 48, 0.3);
}
.mq-banner-main {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex-wrap: wrap;
}
.mq-banner-icon { flex-shrink: 0; }
.mq-banner-title { font-weight: 600; white-space: nowrap; }
.mq-banner-detail { opacity: 0.92; }
.mq-banner-actions {
  display: inline-flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}
.mq-banner-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 0;
  border: 0;
  background: transparent;
  color: inherit;
  font-size: 12px;
  font-weight: 600;
  text-decoration: underline;
  text-underline-offset: 2px;
  cursor: pointer;
}
.mq-banner-link:disabled { opacity: 0.5; cursor: not-allowed; }

.ops-shell {
  min-height: 100vh;
  display: grid;
  grid-template-columns: 236px minmax(0, 1fr);
  transition: grid-template-columns 160ms var(--ease-out-expo);
}
.ops-shell.rail-collapsed {
  grid-template-columns: 64px minmax(0, 1fr);
}
.rail-collapsed .rail {
  padding: 18px 8px 14px;
  align-items: center;
}
.rail-collapsed .rail-head {
  padding: 2px 0;
  justify-content: center;
}
.rail-collapsed .rail-nav {
  width: 100%;
  gap: 8px;
}
.rail-collapsed .rail-item {
  justify-content: center;
  padding: 9px 0;
  width: 100%;
}
.rail-group-sep {
  height: 1px;
  background: var(--border-subtle);
  margin: 4px 6px 6px;
}
.rail-group:first-child .rail-group-sep { display: none; }
.rail-mode-mini {
  width: 100%;
  padding: 0;
  font-size: 11px;
  font-weight: 600;
  background: var(--segment-bg);
}

.rail {
  background: var(--rail-glass);
  backdrop-filter: saturate(180%) blur(24px);
  border-right: 1px solid var(--border);
  padding: 14px 12px 12px;
  display: flex;
  flex-direction: column;
  gap: 12px;
  position: sticky;
  top: 0;
  height: 100dvh;
  overflow: hidden;
}
.rail-head {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 2px 8px;
}
.rail-logo {
  width: 30px;
  height: 30px;
  flex-shrink: 0;
}
.rail-logo-img {
  width: 100%;
  height: 100%;
  object-fit: contain;
  display: block;
}
.rail-logo-img.custom {
  border-radius: 8px;
  object-fit: cover;
  background: linear-gradient(180deg, #1d1d1f 0%, #3a3a3c 100%);
  box-shadow: 0 2px 6px rgba(0, 0, 0, 0.14);
}
.rail-title { color: var(--text); font-weight: 650; font-size: 14.5px; letter-spacing: -0.015em; line-height: 1.2; }
.rail-sub { color: var(--text-muted); font-size: 11px; }

.rail-nav {
  display: flex;
  flex-direction: column;
  gap: 12px;
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding-right: 2px;
}
.rail-group { display: flex; flex-direction: column; gap: 2px; }
.rail-group-title {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-muted);
  letter-spacing: 0.02em;
  padding: 0 10px 4px;
}
.rail-item {
  display: flex;
  align-items: center;
  gap: 9px;
  text-align: left;
  padding: 7px 10px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
  font-size: 13px;
  font-weight: 500;
  white-space: nowrap;
  overflow: hidden;
  transition: background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.rail-item:hover { background: rgba(0, 0, 0, 0.045); color: var(--text); }
.rail-item.active {
  background: var(--accent-soft);
  color: var(--accent);
  font-weight: 600;
}

.rail-foot {
  flex-shrink: 0;
  border-top: 1px solid var(--border);
  padding-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.rail-mode {
  display: grid;
  grid-template-columns: 1fr 1fr;
  background: var(--segment-bg);
  border-radius: 8px;
  padding: 2.5px;
}
.rail-mode button {
  border: 0;
  background: transparent;
  color: var(--text-secondary);
  padding: 5px;
  font-size: 12px;
  font-weight: 500;
  border-radius: 6px;
  cursor: pointer;
  transition: background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple), box-shadow var(--dur-fast) var(--ease-apple);
}
.rail-mode button.active {
  background: var(--surface);
  color: var(--text);
  font-weight: 600;
  box-shadow: var(--shadow-segment);
}

.workspace { display: flex; flex-direction: column; min-width: 0; }
.ops-topbar {
  position: sticky;
  top: 0;
  z-index: 20;
  height: 48px;
  padding: 0 28px;
  background: var(--topbar-glass);
  backdrop-filter: saturate(180%) blur(20px);
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.topbar-status { display: flex; align-items: center; gap: 8px; min-width: 0; }
.status-dot { width: 7px; height: 7px; border-radius: 999px; flex-shrink: 0; }
.dot-green { background: #34c759; box-shadow: 0 0 0 3px rgba(52, 199, 89, 0.16); }
.dot-amber { background: #ff9500; box-shadow: 0 0 0 3px rgba(255, 149, 0, 0.16); }
.status-label { font-size: 12.5px; font-weight: 500; color: var(--text-secondary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.topbar-right { display: flex; align-items: center; gap: 10px; flex-shrink: 0; }
.topbar-env { font-size: 12px; color: var(--text-muted); white-space: nowrap; }
.topbar-perm { display: inline-flex; align-items: center; gap: 4px; }
.topbar-user {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 3px 2px 5px;
  border-radius: 999px;
  background: var(--surface);
  border: 1px solid var(--border);
}
.topbar-avatar {
  width: 22px;
  height: 22px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  font-size: 11.5px;
  font-weight: 650;
  display: grid;
  place-items: center;
}
.topbar-login {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text);
  max-width: 110px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mobile-only { display: none; }
.mobile-scrim {
  display: none;
  position: fixed;
  inset: 0;
  z-index: 55;
  background: rgba(0, 0, 0, 0.28);
  backdrop-filter: blur(4px);
}
.scrim-fade-enter-active, .scrim-fade-leave-active { transition: opacity 180ms var(--ease-out-expo); }
.scrim-fade-enter-from, .scrim-fade-leave-to { opacity: 0; }

.ops-content {
  padding: 22px 28px 40px;
  width: 100%;
  max-width: 1680px;
  margin: 0 auto;
}
.ops-content-fluid {
  max-width: none;
  padding: 16px 24px 24px;
}

.toast {
  position: fixed;
  left: 50%;
  transform: translateX(-50%);
  bottom: 24px;
  padding: 10px 18px;
  border-radius: 999px;
  background: rgba(29, 29, 31, 0.92);
  backdrop-filter: blur(12px);
  color: #ffffff;
  box-shadow: 0 8px 28px rgba(0, 0, 0, 0.2);
  font-size: 13px;
  font-weight: 500;
  z-index: 999;
}
.toast-danger { background: rgba(198, 40, 40, 0.94); }
.toast-warn { background: rgba(161, 82, 6, 0.94); }

@media (max-width: 900px) {
  .desktop-only { display: none !important; }
  .mobile-only { display: inline-flex; }
  .mobile-scrim { display: block; }
  .ops-shell, .ops-shell.rail-collapsed { grid-template-columns: 1fr; }
  .rail {
    position: fixed;
    inset: 0 auto 0 0;
    width: min(272px, 84vw);
    height: 100dvh;
    z-index: 60;
    background: var(--surface);
    box-shadow: var(--shadow-modal);
    overflow-y: auto;
    transform: translateX(-100%);
    transition: transform 220ms var(--ease-out-expo);
  }
  .rail.drawer-open { transform: translateX(0); }
  .ops-topbar, .ops-content, .ops-content-fluid { padding-left: 16px; padding-right: 16px; }
}
</style>
