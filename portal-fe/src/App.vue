<script setup>
import { computed, onBeforeUnmount, onMounted, defineAsyncComponent, h, ref, watch } from 'vue'
import {
  ArrowLeft,
  BarChart3,
  Bell,
  Clock,
  Compass,
  FileText,
  History,
  KeyRound,
  LayoutDashboard,
  LogIn,
  LogOut,
  Megaphone,
  Menu,
  PanelLeftClose,
  PanelLeftOpen,
  Settings,
  ShieldCheck,
  Terminal,
  Wallet,
  X,
} from 'lucide-vue-next'
import { DEMO_MODE_ENABLED, portalApi, session, setMode } from './api/client.js'
import { readContext, routeHash } from './utils/routeContext.js'
import AuthModal from './components/AuthModal.vue'
import { sanitizeSiteSettings } from './utils/format.js'

// A local boolean avoids Vue's unref(import) in templates so live builds can drop demo controls.
const demoEnabled = DEMO_MODE_ENABLED === true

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

const OverviewView = lazyView(() => import('./views/OverviewView.vue'))
const MonitoringView = lazyView(() => import('./views/MonitoringView.vue'))
const PlaygroundView = lazyView(() => import('./views/PlaygroundView.vue'))
const ModelsView = lazyView(() => import('./views/ModelsView.vue'))
const KeysView = lazyView(() => import('./views/KeysView.vue'))
const BillingView = lazyView(() => import('./views/BillingView.vue'))
const TasksView = lazyView(() => import('./views/TasksView.vue'))
const InferenceLogsView = lazyView(() => import('./views/InferenceLogsView.vue'))
const InboxView = lazyView(() => import('./views/InboxView.vue'))
const ChangelogView = lazyView(() => import('./views/ChangelogView.vue'))
const TeamAuditView = lazyView(() => import('./views/TeamAuditView.vue'))
const SettingsView = lazyView(() => import('./views/SettingsView.vue'))

const STORAGE_PORTAL_PENDING_RECHARGE = 'llm_portal_pending_recharge_order'
const consoleRoutes = new Set(['overview', 'monitoring', 'playground', 'keys', 'billing', 'tasks', 'inference', 'inbox', 'audit', 'settings'])
const publicRoutes = new Set(['models', 'changelog'])

function readHash(hash) {
  let clean = hash || '#/models'
  if (clean.startsWith('#')) clean = clean.slice(1)
  const qIdx = clean.indexOf('?')
  if (qIdx >= 0) clean = clean.slice(0, qIdx)
  if (clean.startsWith('/')) clean = clean.slice(1)
  if (publicRoutes.has(clean) || consoleRoutes.has(clean)) return clean
  return 'models'
}

const currentHash = ref(window.location.hash)
const route = computed(() => readHash(currentHash.value))
const routeContext = computed(() => readContext(currentHash.value))
const authModal = ref(null)

function openLogin(tab) {
  authModal.value?.openLogin(tab)
}

const siteBrand = computed(() => sanitizeSiteSettings(session.siteSettings))
const defaultSiteIcon = import.meta.env.BASE_URL + 'favicon.svg'
const logoLoadFailed = ref(false)
const siteLogo = computed(() => (!logoLoadFailed.value && siteBrand.value.logoUrl) || defaultSiteIcon)
const hasSiteFooter = computed(() => Boolean(
  siteBrand.value.footerText
  || siteBrand.value.termsUrl
  || siteBrand.value.privacyUrl
  || siteBrand.value.supportUrl,
))

function applySiteHeadMeta(site) {
  if (typeof document === 'undefined') return
  const titleName = site?.siteName || 'Zooway'
  document.title = `${titleName} · 租户门户`
  document.querySelector('link[rel="icon"]')?.setAttribute('href', site?.faviconUrl || defaultSiteIcon)
}

async function hydratePublicPlatformSettings() {
  logoLoadFailed.value = false
  await Promise.all([
    portalApi.getSiteSettings().catch(() => {}),
    portalApi.getPublicSettings().catch(() => {}),
  ])
  applySiteHeadMeta(siteBrand.value)
}

watch(siteBrand, (next) => {
  logoLoadFailed.value = false
  applySiteHeadMeta(next)
}, { immediate: true, deep: true })

const toast = ref(null)
let toastTimer = null

const isConsole = computed(() => consoleRoutes.has(route.value))

const activeTeam = computed(() => {
  const teams = session.user?.teams || []
  return teams.find(t => t.id === session.activeTeamId) || teams[0] || null
})

const consoleNavItems = [
  { id: 'overview', label: '工作台总览', icon: LayoutDashboard },
  { id: 'monitoring', label: '监控与统计', icon: BarChart3 },
  { id: 'playground', label: '在线体验', icon: Terminal },
  { id: 'keys', label: 'API Keys', icon: KeyRound },
  { id: 'billing', label: '钱包与账单', icon: Wallet },
  { id: 'tasks', label: '异步任务', icon: Clock },
  { id: 'inference', label: '推理与归档', icon: FileText },
  { id: 'inbox', label: '站内信', icon: Bell, badge: true },
  { id: 'audit', label: '团队审计', icon: ShieldCheck },
  { id: 'settings', label: '个人与团队设置', icon: Settings },
]
const announcements = ref([])
const DISMISSED_ANN_KEY = 'lgw.portal.dismissedAnnIds'
function loadDismissedAnnIds() {
  try {
    const raw = JSON.parse(localStorage.getItem(DISMISSED_ANN_KEY) || '[]')
    return new Set(Array.isArray(raw) ? raw : [])
  } catch {
    return new Set()
  }
}
const dismissedAnnIds = ref(loadDismissedAnnIds())
const visibleAnnouncement = computed(() =>
  announcements.value.find(a => !dismissedAnnIds.value.has(a.id || a.title)) || null,
)
function dismissAnnouncement(ann) {
  if (!ann) return
  const key = ann.id || ann.title
  const next = new Set(dismissedAnnIds.value)
  next.add(key)
  dismissedAnnIds.value = next
  try { localStorage.setItem(DISMISSED_ANN_KEY, JSON.stringify(Array.from(next))) } catch {}
}

// An explicitly selected debug Key stays in memory and is never restored by a link.
const debugKeyId = ref('')
const playgroundPreset = computed(() => ({ publicModel: routeContext.value.model, keyId: debugKeyId.value }))
const unreadInbox = ref(0)
const sidebarCollapsed = ref(localStorage.getItem('portal.sidebarCollapsed') === '1')
const mobileNavOpen = ref(false)

function toggleSidebar() {
  sidebarCollapsed.value = !sidebarCollapsed.value
  try { localStorage.setItem('portal.sidebarCollapsed', sidebarCollapsed.value ? '1' : '0') } catch {}
}

function navigate(next, context = {}) {
  mobileNavOpen.value = false
  debugKeyId.value = ''
  const filters = consoleRoutes.has(next) ? { ...context, teamId: activeTeam.value?.id } : {}
  window.location.hash = routeHash(next, filters)
  currentHash.value = window.location.hash
  window.scrollTo({ top: 0 })
}

watch([currentHash, () => session.user?.teams], ([, teams]) => {
  const teamId = routeContext.value.teamId
  if (!isConsole.value || !teams || !teamId) return
  if (teams.some(team => team.id === teamId)) session.activeTeamId = teamId
  else {
    navigate('overview')
    showToast('当前账号不在链接所选的团队中，已返回工作台', 'info')
  }
}, { immediate: true })

function openPlayground(preset = {}) {
  if (!session.user) {
    openLogin('login')
    return
  }
  navigate('playground', { model: preset.publicModel })
  debugKeyId.value = preset.keyId || ''
}

function inspectInference(requestId, context) {
  if (!requestId) return
  if (!session.user) {
    openLogin('login')
    return
  }
  navigate('inference', { ...context, requestId })
}

function enterConsole(target = 'overview') {
  if (!session.user) {
    openLogin()
    return
  }
  navigate(target)
}

function showToast(text, kind = 'ok') {
  toast.value = { text, kind }
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => { toast.value = null }, 3200)
}

watch(() => session.mode, () => {
  portalApi.getModelApiBase().catch(() => {})
  hydratePublicPlatformSettings()
})

async function switchMode(mode) {
  if (!DEMO_MODE_ENABLED && mode === 'demo') return
  const changed = session.mode !== mode
  setMode(mode)
  if (changed && mode === 'live' && session.token) {
    await portalApi.fetchMe().catch(() => {})
    if (session.mode !== mode) return
  }
  if (DEMO_MODE_ENABLED && session.mode === 'demo') {
    showToast('已切换至本地演示模式（已登录示例团队）', 'info')
  } else {
    showToast('已切换至实时后端模式', 'info')
    if (!session.user && isConsole.value) {
      navigate('models')
    }
  }
}

async function signOut() {
  await portalApi.logout()
  if (session.user) return
  navigate('models')
  showToast('已退出登录，当前为游客浏览模式', 'info')
}

function checkRechargeReturnParams() {
  const searchParams = new URLSearchParams(window.location.search || '')
  const ret = searchParams.get('rechargeReturn')
  if (!ret) return false
  searchParams.delete('rechargeReturn')
  const qs = searchParams.toString()
  window.history.replaceState({}, document.title, `${window.location.pathname}${qs ? `?${qs}` : ''}${window.location.hash || '#/billing'}`)
  return true
}

function onHashChange() {
  mobileNavOpen.value = false
  authModal.value?.syncInviteFromUrl()
  if (currentHash.value !== window.location.hash) debugKeyId.value = ''
  currentHash.value = window.location.hash
}

onMounted(async () => {
  window.addEventListener('hashchange', onHashChange)
  authModal.value?.syncInviteFromUrl()
  const returnedFromRecharge = checkRechargeReturnParams()
  portalApi.getModelApiBase().catch(() => {})
  hydratePublicPlatformSettings()
  const handledCallback = await authModal.value?.handlePortalExternalCallbackIfPresent()
  if (handledCallback) return
  if (DEMO_MODE_ENABLED && session.mode === 'demo') {
    setMode('demo')
  } else if (session.token) {
    await portalApi.fetchMe().catch(() => { if (session.mode === 'live' && !session.user) navigate('models') })
  } else if (isConsole.value) {
    navigate('models')
  }
  if (session.user && (returnedFromRecharge || sessionStorage.getItem(STORAGE_PORTAL_PENDING_RECHARGE))) {
    if (returnedFromRecharge) navigate('billing')
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('hashchange', onHashChange)
  clearTimeout(toastTimer)
})

watch(() => [session.mode, session.token, session.user?.id], async (_, __, onCleanup) => {
  let active = true
  onCleanup(() => { active = false })
  announcements.value = []
  unreadInbox.value = 0
  const [banners, unread] = await Promise.all([
    portalApi.listAnnouncements().catch(() => []),
    portalApi.unreadInboxCount().catch(() => 0),
  ])
  if (active) {
    announcements.value = banners
    unreadInbox.value = unread
  }
}, { immediate: true })
</script>

<template>
  <!-- 1. Public / Storefront Mode: Clean Cloud Top Navigation (NO Left App Sidebar) -->
  <div v-if="!isConsole" class="portal-shell">
    <header class="portal-nav">
      <div class="portal-nav-inner">
        <div class="portal-nav-left">
          <button type="button" class="brand-btn" @click="navigate('models')">
            <span class="brand-glyph" aria-hidden="true">
              <img :src="siteLogo" alt="" class="brand-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
            </span>
            <span class="brand-name">{{ siteBrand.siteName }}</span>
          </button>

          <nav class="top-links desktop-only" aria-label="门户导航">
            <button type="button" class="top-link" :class="{ active: route === 'models' }" @click="navigate('models')">
              <Compass :size="15" :stroke-width="1.8" />
              <span>模型广场</span>
            </button>
            <button type="button" class="top-link" :class="{ active: route === 'changelog' }" @click="navigate('changelog')">
              <History :size="15" :stroke-width="1.8" />
              <span>发布历史</span>
            </button>
          </nav>

          <div v-if="demoEnabled" class="mode-pill desktop-only" role="group" aria-label="数据源模式">
            <button type="button" :class="{ active: session.mode === 'demo' }" @click="switchMode('demo')">演示</button>
            <button type="button" :class="{ active: session.mode === 'live' }" @click="switchMode('live')">实时</button>
          </div>
        </div>

        <div class="portal-nav-right">
          <template v-if="session.user">
            <select
              v-if="session.user.teams?.length > 1"
              v-model="session.activeTeamId"
              class="select top-team-select desktop-only"
              aria-label="切换工作区团队"
            >
              <option v-for="t in session.user.teams" :key="t.id" :value="t.id">{{ t.name }}</option>
            </select>
            <span v-else-if="activeTeam" class="badge desktop-only">{{ activeTeam.name }}</span>
            <span v-else class="badge badge-warn desktop-only" title="当前账号尚未加入任何门户团队">未加入团队</span>

            <button class="btn btn-ghost btn-sm bell-btn desktop-only" type="button" title="站内信" aria-label="站内信" @click="enterConsole('inbox')">
              <Bell :size="15" />
              <span v-if="unreadInbox > 0" class="bell-badge num">{{ unreadInbox }}</span>
            </button>

            <button class="btn btn-primary" type="button" @click="enterConsole('overview')">
              <LayoutDashboard :size="14" :stroke-width="1.85" />
              <span>控制台</span>
            </button>

            <div class="top-user desktop-only" :title="`${session.user.login} (${session.user.email || ''})`">
              <span class="avatar avatar-sm">{{ (session.user.login || 'U').slice(0, 1).toUpperCase() }}</span>
              <span class="top-user-name">{{ session.user.login }}</span>
              <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="退出登录" title="退出登录" @click="signOut">
                <LogOut :size="14" />
              </button>
            </div>
          </template>

          <template v-else>
            <span class="guest-pill desktop-only">游客浏览模式</span>
            <button class="btn desktop-only" type="button" @click="openLogin('register')">注册</button>
            <button class="btn btn-primary" type="button" @click="openLogin('login')">
              <LogIn :size="14" :stroke-width="1.85" />
              <span>登录</span>
            </button>
          </template>

          <button
            class="btn btn-ghost btn-sm btn-icon mobile-only"
            type="button"
            aria-label="打开导航菜单"
            :aria-expanded="mobileNavOpen"
            @click="mobileNavOpen = true"
          >
            <Menu :size="18" :stroke-width="1.8" />
          </button>
        </div>
      </div>
    </header>

    <!-- Mobile Storefront Drawer -->
    <Transition name="scrim-fade">
      <div v-if="mobileNavOpen" class="mobile-scrim" @click="mobileNavOpen = false" />
    </Transition>
    <aside class="mobile-drawer" :class="{ open: mobileNavOpen }" aria-label="移动端门户菜单">
      <div class="drawer-head">
        <div class="brand-btn" style="cursor: default">
          <span class="brand-glyph" aria-hidden="true">
            <img :src="siteLogo" alt="" class="brand-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
          </span>
          <span class="brand-name">{{ siteBrand.siteName }}</span>
        </div>
        <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭菜单" @click="mobileNavOpen = false">
          <X :size="16" />
        </button>
      </div>
      <div class="drawer-body">
        <div v-if="session.user && session.user.teams?.length" class="team-picker">
          <label for="mobile-active-team">工作区团队</label>
          <select id="mobile-active-team" v-model="session.activeTeamId" class="select">
            <option v-for="t in session.user.teams" :key="t.id" :value="t.id">{{ t.name }}</option>
          </select>
        </div>
        <nav class="nav">
          <button type="button" class="nav-item" :class="{ active: route === 'models' }" @click="navigate('models')">
            <Compass :size="16" :stroke-width="1.75" /><span>模型广场</span>
          </button>
          <button type="button" class="nav-item" :class="{ active: route === 'changelog' }" @click="navigate('changelog')">
            <History :size="16" :stroke-width="1.75" /><span>发布历史</span>
          </button>
          <button v-if="session.user" type="button" class="nav-item" @click="enterConsole('inbox')">
            <Bell :size="16" :stroke-width="1.75" />
            <span style="flex: 1">站内信</span>
            <span v-if="unreadInbox > 0" class="nav-unread num">{{ unreadInbox }}</span>
          </button>
          <button v-if="session.user" type="button" class="nav-item" @click="enterConsole('overview')">
            <LayoutDashboard :size="16" :stroke-width="1.75" /><span>进入控制台</span>
          </button>
        </nav>
      </div>
      <div v-if="demoEnabled || session.user" class="sidebar-foot">
        <div v-if="demoEnabled" class="mode-switch" role="group" aria-label="数据源模式">
          <button type="button" :class="{ active: session.mode === 'demo' }" @click="switchMode('demo')">演示模式</button>
          <button type="button" :class="{ active: session.mode === 'live' }" @click="switchMode('live')">实时后端</button>
        </div>
        <div v-if="session.user" class="user-card">
          <div class="avatar">{{ (session.user.login || 'U').slice(0, 1).toUpperCase() }}</div>
          <div class="user-meta">
            <div class="user-name">{{ session.user.login }}</div>
            <div class="user-email">{{ session.user.email || '未绑定邮箱' }}</div>
          </div>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="退出登录" @click="mobileNavOpen = false; signOut()">
            <LogOut :size="15" />
          </button>
        </div>
      </div>
    </aside>

    <main class="portal-main">
      <Transition name="page-fade" mode="out-in">
        <ModelsView v-if="route === 'models'" key="models" :team="activeTeam" @login="openLogin" @navigate="enterConsole" @open-playground="openPlayground" @toast="showToast" />
        <ChangelogView v-else-if="route === 'changelog'" key="changelog" @navigate="enterConsole" @open-playground="openPlayground" @toast="showToast" />
      </Transition>
    </main>

    <footer v-if="hasSiteFooter" class="site-footer">
      <div class="site-footer-inner">
        <span class="site-footer-text">{{ siteBrand.footerText || siteBrand.siteName }}</span>
        <nav v-if="siteBrand.termsUrl || siteBrand.privacyUrl || siteBrand.supportUrl" class="site-footer-links" aria-label="站点链接">
          <a v-if="siteBrand.termsUrl" :href="siteBrand.termsUrl" :target="siteBrand.termsUrl.startsWith('http') ? '_blank' : undefined" rel="noopener noreferrer">服务条款</a>
          <a v-if="siteBrand.privacyUrl" :href="siteBrand.privacyUrl" :target="siteBrand.privacyUrl.startsWith('http') ? '_blank' : undefined" rel="noopener noreferrer">隐私政策</a>
          <a v-if="siteBrand.supportUrl" :href="siteBrand.supportUrl" :target="siteBrand.supportUrl.startsWith('http') ? '_blank' : undefined" rel="noopener noreferrer">帮助支持</a>
        </nav>
      </div>
    </footer>
  </div>

  <!-- 2. Developer Console Mode: Focused Sidebar + Workspace -->
  <div v-else class="console-shell" :class="{ 'sidebar-collapsed': sidebarCollapsed }">
    <Transition name="scrim-fade">
      <div v-if="mobileNavOpen" class="mobile-scrim" @click="mobileNavOpen = false" />
    </Transition>
    <aside class="sidebar" :class="{ 'drawer-open': mobileNavOpen }">
      <div class="brand-head">
        <div class="brand-glyph" aria-hidden="true">
          <img :src="siteLogo" alt="" class="brand-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
        </div>
        <div v-if="!sidebarCollapsed" style="flex: 1; min-width: 0">
          <div class="brand-title">{{ siteBrand.siteName }}</div>
          <div class="brand-sub">{{ siteBrand.siteSubtitle || 'Developer Console' }}</div>
        </div>
        <button class="btn btn-ghost btn-sm btn-icon mobile-only" type="button" aria-label="关闭导航" @click="mobileNavOpen = false">
          <X :size="16" />
        </button>
      </div>

      <div v-if="!sidebarCollapsed && session.user && session.user.teams?.length" class="team-picker">
        <label for="active-team">工作区团队</label>
        <select id="active-team" v-model="session.activeTeamId" class="select" @change="navigate(route)">
          <option v-for="t in session.user.teams" :key="t.id" :value="t.id">
            {{ t.name }}
          </option>
        </select>
      </div>

      <nav class="nav" aria-label="控制台导航">
        <button
          v-for="item in consoleNavItems"
          :key="item.id"
          type="button"
          class="nav-item"
          :class="{ active: route === item.id }"
          :title="sidebarCollapsed ? item.label : ''"
          :aria-label="item.label"
          @click="navigate(item.id)"
        >
          <span class="nav-ic-wrap">
            <component :is="item.icon" :size="16" :stroke-width="1.75" aria-hidden="true" />
            <span v-if="sidebarCollapsed && item.badge && unreadInbox > 0" class="nav-dot" />
          </span>
          <span v-if="!sidebarCollapsed" style="flex: 1">{{ item.label }}</span>
          <span v-if="!sidebarCollapsed && item.badge && unreadInbox > 0" class="nav-unread num">{{ unreadInbox }}</span>
        </button>

        <div class="nav-divider" />

        <button type="button" class="nav-item nav-back" :title="sidebarCollapsed ? '发布历史' : ''" @click="navigate('changelog')">
          <History :size="15" :stroke-width="1.8" aria-hidden="true" />
          <span v-if="!sidebarCollapsed">发布历史</span>
        </button>

        <button type="button" class="nav-item nav-back" :title="sidebarCollapsed ? '返回模型广场' : ''" @click="navigate('models')">
          <ArrowLeft :size="15" :stroke-width="1.8" aria-hidden="true" />
          <span v-if="!sidebarCollapsed">返回模型广场</span>
        </button>
      </nav>

      <div v-if="demoEnabled || session.user" class="sidebar-foot">
        <template v-if="demoEnabled">
          <div v-if="!sidebarCollapsed" class="mode-switch" role="group" aria-label="数据源模式">
            <button type="button" :class="{ active: session.mode === 'demo' }" @click="switchMode('demo')">演示模式</button>
            <button type="button" :class="{ active: session.mode === 'live' }" @click="switchMode('live')">实时后端</button>
          </div>
          <button
            v-else
            type="button"
            class="btn btn-sm btn-ghost side-mode-mini"
            :title="`当前：${session.mode === 'demo' ? '演示模式' : '实时后端'}（点击切换）`"
            @click="switchMode(session.mode === 'demo' ? 'live' : 'demo')"
          >
            {{ session.mode === 'demo' ? '演示' : '实时' }}
          </button>
        </template>

        <div v-if="session.user" class="user-card" :title="sidebarCollapsed ? `${session.user.login} (${session.user.email || ''})` : ''">
          <div class="avatar">{{ (session.user.login || 'U').slice(0, 1).toUpperCase() }}</div>
          <template v-if="!sidebarCollapsed">
            <div class="user-meta">
              <div class="user-name">{{ session.user.login }}</div>
              <div class="user-email">{{ session.user.email || '未绑定邮箱' }}</div>
            </div>
          </template>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="退出登录" title="退出登录" @click="signOut">
            <LogOut :size="15" />
          </button>
        </div>
      </div>
    </aside>

    <div class="main-col">
      <header class="topbar">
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
            :aria-expanded="mobileNavOpen"
            @click="mobileNavOpen = true"
          >
            <Menu :size="17" :stroke-width="1.8" />
          </button>
          <template v-if="demoEnabled">
            <span class="status-dot" :class="session.mode === 'demo' ? 'dot-amber' : 'dot-green'" />
            <span class="status-label">
              {{ session.mode === 'demo' ? '本地演示环境' : '实时后端' }}
            </span>
          </template>
        </div>
        <div class="topbar-right">
          <template v-if="activeTeam">
            <span v-if="sidebarCollapsed" class="badge desktop-only">{{ activeTeam.name }}</span>
            <span class="badge" :class="activeTeam.billingMode === 'PREPAID' ? 'badge-brand' : 'badge-info'">
              {{ activeTeam.billingMode === 'PREPAID' ? '预付钱包' : '授信后付' }}
            </span>
          </template>
          <button class="btn btn-sm btn-ghost desktop-only" type="button" @click="navigate('models')">
            <Compass :size="14" :stroke-width="1.8" />
            <span>模型广场</span>
          </button>
        </div>
      </header>

      <main class="content">
        <div v-if="visibleAnnouncement" class="ann-banner">
          <Megaphone :size="14" style="color: var(--accent); flex-shrink: 0" />
          <span style="flex: 1"><strong>{{ visibleAnnouncement.title }}：</strong>{{ visibleAnnouncement.content }}</span>
          <button type="button" class="btn btn-ghost btn-sm btn-icon" aria-label="不再显示此公告" title="关闭并记住不再显示此公告" @click="dismissAnnouncement(visibleAnnouncement)"><X :size="14" /></button>
        </div>
        <Transition :key="currentHash" name="page-fade" mode="out-in">
          <OverviewView v-if="route === 'overview' && activeTeam" key="overview" :team="activeTeam" @navigate="navigate" @open-playground="openPlayground" @toast="showToast" />
          <MonitoringView v-else-if="route === 'monitoring' && activeTeam" key="monitoring" :team="activeTeam" :initial-filter="routeContext" @navigate="navigate" @inspect-inference="inspectInference" @toast="showToast" />
          <PlaygroundView v-else-if="route === 'playground' && activeTeam" key="playground" :team="activeTeam" :preset="playgroundPreset" @navigate="navigate" @inspect-inference="inspectInference" @toast="showToast" />
          <KeysView v-else-if="route === 'keys' && activeTeam" key="keys" :team="activeTeam" @open-playground="openPlayground" @toast="showToast" />
          <BillingView v-else-if="route === 'billing' && activeTeam" key="billing" :team="activeTeam" :initial-filter="routeContext" @navigate="navigate" @inspect-inference="inspectInference" @toast="showToast" />
          <TasksView v-else-if="route === 'tasks' && activeTeam" key="tasks" :team="activeTeam" :initial-filter="routeContext" @navigate="navigate" @inspect-inference="inspectInference" />
          <InferenceLogsView v-else-if="route === 'inference' && activeTeam" key="inference" :team="activeTeam" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <InboxView v-else-if="route === 'inbox' && session.user" key="inbox" @navigate="navigate" @toast="showToast" @unread-change="unreadInbox = $event" />
          <TeamAuditView v-else-if="route === 'audit' && activeTeam" key="audit" :team="activeTeam" @toast="showToast" />
          <SettingsView v-else-if="route === 'settings' && session.user" key="settings" :user="session.user" :team="activeTeam" @toast="showToast" />
          <div v-else-if="session.user && !activeTeam" key="no-team" class="card empty-state" style="max-width: 560px; margin: 28px auto">
            <div style="font-size: 16px; font-weight: 650; color: var(--text); margin-bottom: 6px">当前账号尚未加入任何门户团队</div>
            <p style="margin: 0 0 16px; line-height: 1.65; color: var(--text-secondary)">
              您已使用 <strong class="mono">{{ session.user.login }}</strong> 成功登录实时后端，但名下暂无可访问的门户团队（平台管理员自带的专属诊断团队仅用于后台调试，默认不对门户开放）。请联系管理员在运营后台「租户与团队」中创建团队并将该账号加入成员。
            </p>
            <div style="display: flex; gap: 10px; justify-content: center; flex-wrap: wrap">
              <button class="btn btn-primary" type="button" @click="navigate('settings')">个人设置</button>
              <button class="btn" type="button" @click="navigate('inbox')">查看站内信</button>
              <button class="btn" type="button" @click="navigate('models')">返回模型广场</button>
              <button v-if="demoEnabled" class="btn btn-ghost" type="button" @click="switchMode('demo')">切回演示模式</button>
            </div>
          </div>
          <div v-else key="gate" class="card empty-state">
            <p style="margin: 0 0 14px">
              {{ demoEnabled ? '请登录团队账号访问控制台，或使用本地演示账号预览全部功能。' : '请登录团队账号访问开发者控制台。' }}
            </p>
            <div style="display: flex; gap: 10px; justify-content: center">
              <button class="btn btn-primary" type="button" @click="openLogin('login')">登录账号</button>
              <button class="btn" type="button" @click="openLogin('register')">邮箱注册</button>
              <button v-if="demoEnabled" class="btn" type="button" @click="authModal?.loginWithDemoAccount()">使用演示账号</button>
            </div>
          </div>
        </Transition>
      </main>
      <footer v-if="hasSiteFooter" class="site-footer console-footer">
        <div class="site-footer-inner">
          <span class="site-footer-text">{{ siteBrand.footerText || siteBrand.siteName }}</span>
          <nav v-if="siteBrand.termsUrl || siteBrand.privacyUrl || siteBrand.supportUrl" class="site-footer-links" aria-label="站点链接">
            <a v-if="siteBrand.termsUrl" :href="siteBrand.termsUrl" :target="siteBrand.termsUrl.startsWith('http') ? '_blank' : undefined" rel="noopener noreferrer">服务条款</a>
            <a v-if="siteBrand.privacyUrl" :href="siteBrand.privacyUrl" :target="siteBrand.privacyUrl.startsWith('http') ? '_blank' : undefined" rel="noopener noreferrer">隐私政策</a>
            <a v-if="siteBrand.supportUrl" :href="siteBrand.supportUrl" :target="siteBrand.supportUrl.startsWith('http') ? '_blank' : undefined" rel="noopener noreferrer">帮助支持</a>
          </nav>
        </div>
      </footer>
    </div>
  </div>

  <AuthModal ref="authModal" :site-name="siteBrand.siteName" @navigate="navigate" @toast="showToast" />

  <Transition name="toast-pop">
    <div v-if="toast" class="toast" :class="`toast-${toast.kind}`" role="status" aria-live="polite">
      {{ toast.text }}
    </div>
  </Transition>
</template>

<style scoped src="./styles/shell.css"></style>
