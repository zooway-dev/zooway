<script setup>
import { ElButton, ElConfigProvider, ElDisclosure, ElTag, ElTooltip, dismissDrawer, elEn, elZhCn } from '../../common-fe/src/utils/ui.js'
import { locale, tr } from './i18n/index.js'
import { computed, nextTick, onBeforeUnmount, onMounted, defineAsyncComponent, h, ref, watch } from 'vue'
import {
  ArrowLeft,
  ArrowUpRight,
  ExternalLink,
  BarChart3,
  Bell,
  CircleHelp,
  ChevronDown,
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
import { firstRequestGuide, manualLink } from './utils/firstRequest.js'
import AuthModal from './components/AuthModal.vue'
import LanguageSwitch from './components/LanguageSwitch.vue'
import SupportChannels from './components/SupportChannels.vue'
import PortalEntitySelect from './components/PortalEntitySelect.vue'
import { STATIC_DEMO, sanitizeSiteSettings } from './utils/format.js'

// A local boolean avoids Vue's unref(import) in templates so live builds can drop demo controls.
const demoEnabled = DEMO_MODE_ENABLED === true
// A local boolean lets Vue drop the static demo branch without an unref() call in live builds.
const staticDemo = STATIC_DEMO === true

// A refresh gets the current asset manifest while preserving the URL and its filters.
function lazyView(loader) {
  return defineAsyncComponent({
    loader,
    errorComponent: () => h('div', { class: 'card empty-state', role: 'alert' }, [
      h('p', tr('页面加载失败，可能是网络中断或版本已更新。请检查网络后刷新重试。')),
      h(ElButton, { class: 'btn', onClick: () => window.location.reload() }, () => tr('刷新页面')),
    ]),
  })
}

const OverviewView = lazyView(() => import('./views/OverviewView.vue'))
const MonitoringView = lazyView(() => import('./views/MonitoringView.vue'))
const PlaygroundView = lazyView(() => import('./views/PlaygroundView.vue'))
const ModelsView = lazyView(() => import('./views/ModelsView.vue'))
const KeysView = lazyView(() => import('./views/KeysView.vue'))
const ModelCheckout = lazyView(() => import('./components/billing/BillingOrdersTab.vue'))
const BillingView = lazyView(() => import('./views/BillingView.vue'))
const TasksView = lazyView(() => import('./views/TasksView.vue'))
const InferenceLogsView = lazyView(() => import('./views/InferenceLogsView.vue'))
const InboxView = lazyView(() => import('./views/InboxView.vue'))
const ChangelogView = lazyView(() => import('./views/ChangelogView.vue'))
const TeamAuditView = lazyView(() => import('./views/TeamAuditView.vue'))
const SettingsView = lazyView(() => import('./views/SettingsView.vue'))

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
const modelIntent = ref(null)
const modelReturn = ref(null)
const inferenceReturn = ref(null)
const rechargeReview = ref(null)
const checkout = ref(null)
const continueSoftware = ref(null)
const showOrders = ref(false)
watch(currentHash, () => {
  checkout.value = continueSoftware.value = null
  showOrders.value = false
}, { flush: 'sync' })

function openOrders() {
  navigate('billing')
  showOrders.value = true
}

function openModelCheckout(request) {
  if (checkout.value) {
    showToast(tr('请先核对原订单。'), 'info')
    return
  }
  if (!activeTeam.value || activeTeam.value.internalUse || activeTeam.value.billingMode !== 'PREPAID') return
  checkout.value = request
}

// Stay on the original page when it is still open. The prompt never leaves PlaygroundView.
function resumePaidModel(target) {
  checkout.value = null
  guide.value?.choose(target.action, target)
  if (target.action === 'personal') {
    navigate('overview')
    continueSoftware.value = target
  } else if (route.value === 'playground') playgroundIntent.value = target
  else openPlayground(target)
}

let playgroundReturn
function bindEmail(review) {
  if (!activeTeam.value || activeTeam.value.internalUse || activeTeam.value.billingMode !== 'PREPAID') return
  rechargeReview.value = review
  navigate('settings')
}
watch([() => session.mode, () => session.authRevision, () => session.user?.id, () => session.activeTeamId], () => {
  checkout.value = continueSoftware.value = null
  showOrders.value = false
  modelReturn.value = null
  modelIntent.value = null
  inferenceReturn.value = rechargeReview.value = playgroundReturn = null
}, { flush: 'sync' })

function resumeModel(intent) {
  navigate('models')
  modelIntent.value = intent
}

function openLogin(tab) {
  authModal.value?.openLogin(tab)
}

const siteBrand = computed(() => sanitizeSiteSettings(session.siteSettings))
const footerLinks = computed(() => [
  { url: siteBrand.value.termsUrl, label: tr('服务条款') },
  { url: siteBrand.value.privacyUrl, label: tr('隐私政策') },
  { url: siteBrand.value.supportUrl, label: tr('联系支持') },
].filter(item => item.url))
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
  if (document.documentElement) document.documentElement.lang = locale.value
  const titleName = site?.siteName || 'Zooway'
  document.title = tr('{0} · 租户门户', [titleName])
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
watch(locale, () => {
  clearTimeout(toastTimer)
  toast.value = null
  // Only the bundled demo site has localizable branding. Live site copy belongs to the operator.
  if (demoEnabled && session.mode === 'demo') portalApi.getSiteSettings()
  applySiteHeadMeta(siteBrand.value)
})

const isConsole = computed(() => consoleRoutes.has(route.value))

const activeTeam = computed(() => {
  const teams = session.user?.teams || []
  return teams.find(t => t.id === session.activeTeamId) || teams[0] || null
})
function teamBadge(team) {
  if (team.internalUse) return tr('内部部门')
  return team.billingMode === 'PREPAID' ? tr('预付钱包') : tr('授信后付')
}
const teamOptions = computed(() => (session.user?.teams || []).map(team => ({
  id: team.id, label: team.name, detail: team.id, badge: teamBadge(team),
})))
const guide = computed(() => firstRequestGuide(session.mode, session.user?.id, activeTeam.value?.id, activeTeam.value?.internalUse))
const helpPanel = ref(null)
const checkingTeams = ref(false)

async function refreshTeams() {
  if (checkingTeams.value) return
  checkingTeams.value = true
  const revision = session.authRevision
  try {
    const user = await portalApi.fetchMe()
    if (revision === session.authRevision && user && !user.teams?.length) showToast(tr('当前账号尚未加入任何门户团队'), 'info')
  } catch {
    if (revision === session.authRevision) showToast(tr('暂时无法刷新团队授权，请稍后重试。'), 'warn')
  } finally {
    checkingTeams.value = false
  }
}

const resumeHere = computed(() => ['keys', 'playground', 'billing', 'overview'].includes(route.value))

function showGuide(restart) {
  helpPanel.value?.hidePopover()
  if (!guide.value) return
  guide.value.resume(restart)
  // Resuming on a working page must not discard an unfinished request or billing filters.
  if ((!restart && resumeHere.value) || route.value === 'overview') {
    window.scrollTo({ top: 0 })
  } else if (guide.value.requestId) {
    navigate('billing', { requestId: guide.value.requestId })
  } else {
    navigate('overview')
  }
}

function selectTeam(id) {
  mobileNavOpen.value = false
  if (id === activeTeam.value?.id || !teamOptions.value.some(team => team.id === id)) return
  session.activeTeamId = id
  // A model, Key or request carried in the URL belongs to the previous team.
  if (isConsole.value) navigate(route.value)
}

const historyOpen = ref(false)
const historyItems = computed(() => [
  { id: 'monitoring', get label() { return tr('监控与统计') }, icon: BarChart3 },
  { id: 'tasks', get label() { return tr('异步任务') }, icon: Clock },
  { id: 'inference', get label() { return tr('推理与归档') }, icon: FileText },
].filter(item => item.id !== 'inference' || session.user?.showInferenceLogs))
const consoleNav = [
  { id: 'overview', get label() { return tr('工作台总览') }, icon: LayoutDashboard },
  { id: 'playground', get label() { return tr('在线体验') }, icon: Terminal },
  { id: 'keys', label: 'API Keys', icon: KeyRound },
  { id: 'billing', get label() { return activeTeam.value?.internalUse ? tr('用量明细') : tr('钱包与账单') }, icon: Wallet },
  { id: 'audit', get label() { return activeTeam.value?.internalUse ? tr('部门操作记录') : tr('团队审计') }, icon: ShieldCheck },
  { id: 'settings', get label() { return activeTeam.value?.teamAdmin && !activeTeam.value.personal ? tr('个人与团队设置') : tr('个人设置') }, icon: Settings },
]
const consoleNavItems = computed(() => consoleNav.filter(item => {
  const team = activeTeam.value
  if (!team) return item.id === 'settings'
  return item.id !== 'audit' || (team.teamAdmin && !team.personal)
}))
watch([route, () => activeTeam.value?.id], () => {
  historyOpen.value = historyItems.value.some(item => item.id === route.value)
}, { immediate: true })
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
const playgroundIntent = ref(null)
watch([() => session.mode, () => session.authRevision, () => session.user?.id, () => activeTeam.value?.id], () => {
  playgroundIntent.value = null
}, { flush: 'sync' })
const playgroundPreset = computed(() => ({
  publicModel: playgroundIntent.value?.draft?.publicModel || playgroundIntent.value?.publicModel || routeContext.value.model,
  draft: playgroundIntent.value?.draft,
  restore: !playgroundIntent.value && !!routeContext.value.model,
  protocol: playgroundIntent.value?.protocol,
  resumed: playgroundIntent.value?.action === 'playground',
  keyId: playgroundIntent.value?.keyId || '',
}))
const unreadInbox = ref(0)
const desktopCollapsed = ref(localStorage.getItem('portal.sidebarCollapsed') === '1')
const mobileNavOpen = ref(false)
const mobileNavButton = ref(null)
const mobileNavClose = ref(null)
const desktopNavButton = ref(null)
const narrowLayout = window.matchMedia?.('(width < 1200px)')
const narrow = ref(!!narrowLayout?.matches)
const sidebarCollapsed = computed(() => !narrow.value && desktopCollapsed.value)
async function layoutChanged(event) {
  // Keep focus on persistent content. Only hand off controls that disappear.
  const hiddenMenu = event.matches
    ? document.activeElement?.closest('.desktop-only, #portal-drawer')
    : mobileNavOpen.value || document.activeElement?.closest('.mobile-only, #public-drawer')
  narrow.value = event.matches
  if (!event.matches) mobileNavOpen.value = false
  if (!hiddenMenu) return
  await nextTick()
  const trigger = narrow.value ? mobileNavButton : desktopNavButton
  trigger.value?.ref?.focus({ preventScroll: true })
}
watch(mobileNavOpen, async open => {
  await nextTick()
  if (narrow.value && open === mobileNavOpen.value) (open ? mobileNavClose : mobileNavButton).value?.ref?.focus({ preventScroll: true })
})

function toggleSidebar() {
  desktopCollapsed.value = !desktopCollapsed.value
  try { localStorage.setItem('portal.sidebarCollapsed', desktopCollapsed.value ? '1' : '0') } catch {}
}

function rememberPlayground(draft) {
  playgroundReturn = { hash: currentHash.value, draft }
}

function rememberInference(detail) {
  inferenceReturn.value = { ...detail, hash: currentHash.value }
}

function navigate(next, context = {}) {
  if (next === 'models') modelReturn.value = null
  if (next === 'playground') playgroundReturn = null
  if (next === 'inference') inferenceReturn.value = null
  mobileNavOpen.value = false
  playgroundIntent.value = null
  const filters = consoleRoutes.has(next) ? { ...context, teamId: activeTeam.value?.id } : {}
  window.location.hash = routeHash(next, filters)
  currentHash.value = window.location.hash
  window.scrollTo({ top: 0 })
}

watch([currentHash, () => session.user?.teams], ([, teams]) => {
  if (!['settings', 'billing'].includes(route.value)) rechargeReview.value = null
  const teamId = routeContext.value.teamId
  if (!isConsole.value || !teams || !teamId) return
  if (teams.some(team => team.id === teamId)) session.activeTeamId = teamId
  else {
    navigate('overview')
    showToast(tr('当前账号不在链接所选的团队中，已返回工作台'), 'info')
  }
}, { immediate: true })

function openPlayground(preset = {}) {
  if (!session.user) {
    openLogin('login')
    return
  }
  navigate('playground', { model: preset.publicModel })
  playgroundIntent.value = { keyId: preset.keyId, protocol: preset.protocol }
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

watch([() => session.mode, () => session.token, () => session.mode === 'demo' && session.user?.id], ([mode], [previous]) => {
  if (mode === previous) {
    portalApi.getSiteSettings().catch(() => {})
    return
  }
  portalApi.getModelApiBase().catch(() => {})
  hydratePublicPlatformSettings()
})

async function switchMode(mode) {
  mobileNavOpen.value = false
  if (!DEMO_MODE_ENABLED && mode === 'demo') return
  const changed = session.mode !== mode
  setMode(mode)
  if (changed && isConsole.value) navigate(route.value)
  if (changed && mode === 'live' && session.token) {
    await portalApi.fetchMe().catch(() => {})
    if (session.mode !== mode) return
  }
  if (DEMO_MODE_ENABLED && session.mode === 'demo') {
    showToast(tr('已切换至本地演示模式（已登录示例团队）'), 'info')
  } else {
    showToast(tr('已切换至实时后端模式'), 'info')
    if (!session.user && isConsole.value) {
      navigate('models')
    }
  }
}

async function signOut() {
  mobileNavOpen.value = false
  await portalApi.logout()
  if (session.user) return
  navigate('models')
  showToast(tr('已退出登录，当前为游客浏览模式'), 'info')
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

function consumeLoginIntent() {
  const params = new URLSearchParams(window.location.search)
  if (params.get('login') !== '1') return false
  params.delete('login')
  const query = params.toString()
  window.history.replaceState(window.history.state, '', window.location.pathname + (query ? '?' + query : '') + window.location.hash)
  return true
}

function passwordChanged() {
  navigate('models')
  openLogin('login')
  showToast(tr('密码已重置，所有旧门户会话已失效，请使用新密码登录'), 'ok')
}

function onHashChange() {
  mobileNavOpen.value = false
  authModal.value?.syncInviteFromUrl()
  if (currentHash.value !== window.location.hash) {
    playgroundIntent.value = null
    if (readHash(window.location.hash) === 'playground' && playgroundReturn?.hash === window.location.hash) {
      const draft = playgroundReturn.draft
      playgroundIntent.value = { draft, protocol: draft.protocol, keyId: draft.keyId }
      playgroundReturn = null
    }
    if (readHash(window.location.hash) === 'models' && modelReturn.value?.hash === window.location.hash) {
      modelIntent.value = modelReturn.value.detail
      modelReturn.value = null
    }
  }
  currentHash.value = window.location.hash
}

onMounted(async () => {
  narrowLayout?.addEventListener('change', layoutChanged)
  window.addEventListener('hashchange', onHashChange)
  authModal.value?.syncInviteFromUrl()
  const loginRequested = consumeLoginIntent()
  const returnedFromRecharge = checkRechargeReturnParams()
  portalApi.getModelApiBase().catch(() => {})
  hydratePublicPlatformSettings()
  const handledCallback = !staticDemo && await authModal.value?.handlePortalExternalCallbackIfPresent()
  if (handledCallback) return
  if (DEMO_MODE_ENABLED && session.mode === 'demo') {
    setMode('demo')
  } else if (session.token) {
    await portalApi.fetchMe().catch(() => { if (session.mode === 'live' && !session.user) navigate('models') })
  } else if (isConsole.value) {
    navigate('models')
  }
  if (session.user && returnedFromRecharge) openOrders()
  if (loginRequested && !session.user) openLogin('login')
})

onBeforeUnmount(() => {
  narrowLayout?.removeEventListener('change', layoutChanged)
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
  <ElConfigProvider :locale="locale === 'en' ? elEn : elZhCn">
  <!-- 1. Public / Storefront Mode: Clean Cloud Top Navigation (NO Left App Sidebar) -->
  <div v-if="!isConsole" class="portal-shell" :class="{ narrow }">
    <header class="portal-nav" :inert="mobileNavOpen">
      <div class="portal-nav-inner">
        <div class="portal-nav-left">
          <ElButton link class="brand-btn" :aria-label="siteBrand.siteName" @click="navigate('models')">
            <span class="brand-glyph" aria-hidden="true">
              <img :src="siteLogo" alt="" class="brand-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
            </span>
            <span class="brand-name">{{ siteBrand.siteName }}</span>
          </ElButton>

          <nav class="top-links desktop-only" :aria-label="tr('门户导航')">
            <ElButton ref="desktopNavButton" link class="top-link" :class="{ active: route === 'models' }" @click="navigate('models')">
              <Compass :size="15" :stroke-width="1.8" />
              <span>{{ tr('模型广场') }}</span>
            </ElButton>
            <ElButton link class="top-link" :class="{ active: route === 'changelog' }" @click="navigate('changelog')">
              <History :size="15" :stroke-width="1.8" />
              <span>{{ tr('发布历史') }}</span>
            </ElButton>
          </nav>

          <ElTag size="small" type="warning" v-if="staticDemo" class="desktop-only">{{ tr('在线演示') }}</ElTag>
          <div v-else-if="demoEnabled" class="mode-pill desktop-only" role="group" :aria-label="tr('数据源模式')">
            <ElButton link :class="{ active: session.mode === 'demo' }" @click="switchMode('demo')">{{ tr('演示') }}</ElButton>
            <ElButton link :class="{ active: session.mode === 'live' }" @click="switchMode('live')">{{ tr('实时') }}</ElButton>
          </div>
        </div>

        <div class="portal-nav-right">
          <LanguageSwitch />
          <SupportChannels v-if="siteBrand.hasSupportChannels" :key="`support-${session.authRevision}`" />
          <template v-if="session.user">
            <PortalEntitySelect v-if="teamOptions.length > 1" class="top-team-select desktop-only" :items="teamOptions"
              :model-value="activeTeam.id" :label="tr('切换工作区团队')" :hint="tr('搜索团队名称或 ID')"
              @update:model-value="selectTeam" />
            <ElTag size="small" type="info" v-else-if="activeTeam" class="desktop-only">{{ activeTeam.name }}</ElTag>
            <ElTooltip v-else :content="tr('当前账号尚未加入任何门户团队')"><ElTag size="small" type="warning" class="desktop-only">{{ tr('未加入团队') }}</ElTag></ElTooltip>

            <ElTooltip :content="tr('站内信')">
              <ElButton class="btn btn-ghost btn-sm bell-btn desktop-only" :aria-label="tr('站内信')"
                @click="enterConsole('inbox')">
                <Bell :size="15" />
                <span v-if="unreadInbox > 0" class="bell-badge num">{{ unreadInbox }}</span>
              </ElButton>
            </ElTooltip>

            <ElButton class="btn btn-primary" @click="enterConsole('overview')">
              <LayoutDashboard :size="14" :stroke-width="1.85" />
              <span>{{ tr('控制台') }}</span>
            </ElButton>

            <div class="top-user desktop-only">
              <span class="avatar avatar-sm">{{ (session.user.login || 'U').slice(0, 1).toUpperCase() }}</span>
              <ElTooltip :content="`${session.user.login} (${session.user.email || ''})`"><span class="top-user-name">{{ session.user.login }}</span></ElTooltip>
              <ElButton v-if="!staticDemo" class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('退出登录')"
                @click="signOut">
                <LogOut :size="14" />
              </ElButton>
            </div>
          </template>

          <template v-else>
            <span class="guest-pill desktop-only">{{ tr('游客浏览模式') }}</span>
            <ElButton class="btn desktop-only" @click="openLogin('register')">{{ tr('注册') }}</ElButton>
            <ElButton class="btn btn-primary" @click="openLogin('login')">
              <LogIn :size="14" :stroke-width="1.85" />
              <span>{{ tr('登录') }}</span>
            </ElButton>
          </template>

          <ElButton
            class="btn btn-ghost btn-sm btn-icon mobile-only" :aria-label="tr('打开导航菜单')" ref="mobileNavButton"
            :aria-expanded="mobileNavOpen" aria-controls="public-drawer" @click="mobileNavOpen = true">
            <Menu :size="18" :stroke-width="1.8" />
          </ElButton>
        </div>
      </div>
    </header>

    <!-- Mobile Storefront Drawer -->
    <Transition name="scrim-fade">
      <div v-if="mobileNavOpen" class="mobile-scrim" @click="mobileNavOpen = false" />
    </Transition>
    <aside id="public-drawer" class="mobile-drawer" :class="{ open: mobileNavOpen }" :aria-label="tr('移动端门户菜单')"
      :inert="!mobileNavOpen" @keydown.esc.capture="dismissDrawer($event) && (mobileNavOpen = false)">
      <div class="drawer-head">
        <div class="brand-btn u-default-cursor">
          <span class="brand-glyph" aria-hidden="true">
            <img :src="siteLogo" alt="" class="brand-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
          </span>
          <span class="brand-name">{{ siteBrand.siteName }}</span>
        </div>
        <ElButton ref="mobileNavClose" class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭菜单')"
          @click="mobileNavOpen = false">
          <X :size="16" />
        </ElButton>
      </div>
      <div class="drawer-body">
        <div v-if="activeTeam" class="team-picker">
          <label v-if="teamOptions.length > 1" for="mobile-active-team">{{ tr('工作区团队') }}</label>
          <strong v-else class="current-team">{{ activeTeam.name }}</strong>
          <PortalEntitySelect v-if="teamOptions.length > 1" id="mobile-active-team" :items="teamOptions"
            :model-value="activeTeam.id" :label="tr('切换工作区团队')" :hint="tr('搜索团队名称或 ID')"
            @update:model-value="selectTeam" />
        </div>
        <nav class="nav">
          <ElButton link class="nav-item" :class="{ active: route === 'models' }" @click="navigate('models')">
            <Compass :size="16" :stroke-width="1.75" /><span>{{ tr('模型广场') }}</span>
          </ElButton>
          <ElButton link class="nav-item" :class="{ active: route === 'changelog' }" @click="navigate('changelog')">
            <History :size="16" :stroke-width="1.75" /><span>{{ tr('发布历史') }}</span>
          </ElButton>
          <ElButton link v-if="session.user" class="nav-item" @click="enterConsole('inbox')">
            <Bell :size="16" :stroke-width="1.75" />
            <span class="u-grow">{{ tr('站内信') }}</span>
            <span v-if="unreadInbox > 0" class="nav-unread num">{{ unreadInbox }}</span>
          </ElButton>
          <ElButton link v-if="session.user" class="nav-item" @click="enterConsole('overview')">
            <LayoutDashboard :size="16" :stroke-width="1.75" /><span>{{ tr('进入控制台') }}</span>
          </ElButton>
        </nav>
      </div>
      <div v-if="demoEnabled || session.user" class="sidebar-foot">
        <div v-if="demoEnabled && !staticDemo" class="mode-switch" role="group" :aria-label="tr('数据源模式')">
          <ElButton link :class="{ active: session.mode === 'demo' }" @click="switchMode('demo')">{{ tr('演示模式') }}</ElButton>
          <ElButton link :class="{ active: session.mode === 'live' }" @click="switchMode('live')">{{ tr('实时后端') }}</ElButton>
        </div>
        <div v-if="session.user" class="user-card">
          <div class="avatar">{{ (session.user.login || 'U').slice(0, 1).toUpperCase() }}</div>
          <div class="user-meta">
            <div class="user-name">{{ session.user.login }}</div>
            <div class="user-email">{{ session.user.email || tr('未绑定邮箱') }}</div>
          </div>
          <ElButton v-if="!staticDemo" class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('退出登录')"
            @click="mobileNavOpen = false; signOut()">
            <LogOut :size="15" />
          </ElButton>
        </div>
      </div>
    </aside>

    <main class="portal-main" :inert="mobileNavOpen">
      <Transition name="page-fade" mode="out-in">
        <ModelsView v-if="route === 'models'" key="models" :team="activeTeam" :narrow="narrow" :model-intent="modelIntent" @resume="modelIntent = null" @remember-model="modelReturn = { hash: currentHash, detail: $event }" @navigate="enterConsole" @open-playground="openPlayground" @toast="showToast" />
        <ChangelogView v-else-if="route === 'changelog'" key="changelog" @navigate="enterConsole" @open-playground="openPlayground" @toast="showToast" />
      </Transition>
    </main>

    <footer v-if="hasSiteFooter" class="site-footer" :inert="mobileNavOpen">
      <div class="site-footer-inner">
        <span class="site-footer-text">{{ siteBrand.footerText || siteBrand.siteName }}</span>
        <nav v-if="footerLinks.length" class="site-footer-links" :aria-label="tr('站点链接')">
          <a v-for="item in footerLinks" :key="item.label" :href="item.url"
            :target="item.url.startsWith('http') ? '_blank' : undefined" rel="noopener noreferrer">
            {{ item.label }}<ExternalLink v-if="item.url.startsWith('http')" :size="13" :aria-label="tr('新窗口')" />
          </a>
        </nav>
      </div>
    </footer>
  </div>

  <!-- 2. Developer Console Mode: Focused Sidebar + Workspace -->
  <div v-else class="console-shell" :class="{ narrow, 'sidebar-collapsed': sidebarCollapsed }">
    <Transition name="scrim-fade">
      <div v-if="mobileNavOpen" class="mobile-scrim" @click="mobileNavOpen = false" />
    </Transition>
    <aside id="portal-drawer" class="sidebar" :class="{ 'drawer-open': mobileNavOpen }" :inert="narrow && !mobileNavOpen"
      @keydown.esc.capture="dismissDrawer($event) && (mobileNavOpen = false)">
      <div class="brand-head">
        <div class="brand-glyph" aria-hidden="true">
          <img :src="siteLogo" alt="" class="brand-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
        </div>
        <div v-if="!sidebarCollapsed" class="u-grow u-min-w-zero">
          <div class="brand-title">{{ siteBrand.siteName }}</div>
          <div class="brand-sub">{{ siteBrand.siteSubtitle || tr('开发者控制台') }}</div>
        </div>
        <ElButton ref="mobileNavClose" class="btn btn-ghost btn-sm btn-icon mobile-only" :aria-label="tr('关闭导航')"
          @click="mobileNavOpen = false">
          <X :size="16" />
        </ElButton>
      </div>

      <div v-if="!sidebarCollapsed && activeTeam" class="team-picker">
        <label v-if="teamOptions.length > 1" for="active-team">{{ tr('工作区团队') }}</label>
        <strong v-else class="current-team">{{ activeTeam.name }}</strong>
        <PortalEntitySelect v-if="teamOptions.length > 1" id="active-team" :items="teamOptions"
          :model-value="activeTeam.id" :label="tr('切换工作区团队')" :hint="tr('搜索团队名称或 ID')" @update:model-value="selectTeam" />
      </div>

      <nav class="nav" :aria-label="tr('控制台导航')">
        <ElButton
          link v-for="item in consoleNavItems" :key="item.id" class="nav-item" :class="{ active: route === item.id }"
          :aria-label="item.label" @click="navigate(item.id)">
          <span class="nav-ic-wrap">
            <component :is="item.icon" :size="16" :stroke-width="1.75" aria-hidden="true" />
          </span>
          <span v-if="!sidebarCollapsed" class="u-grow">{{ item.label }}</span>
        </ElButton>
        <ElButton link v-if="activeTeam" class="nav-item" :aria-expanded="historyOpen" :aria-label="tr('记录与统计')"
          aria-controls="portal-history" @click="historyOpen = !historyOpen">
          <History :size="16" aria-hidden="true" />
          <span v-if="!sidebarCollapsed" class="u-grow">{{ tr('记录与统计') }}</span>
          <ChevronDown v-if="!sidebarCollapsed" :size="14" :class="{ 'history-open': historyOpen }" aria-hidden="true" />
        </ElButton>
        <div v-if="activeTeam && historyOpen" id="portal-history" class="u-contents">
          <ElButton link v-for="item in historyItems" :key="item.id" class="nav-item history-item"
            :class="{ active: route === item.id }" :aria-label="item.label" @click="navigate(item.id)">
            <component :is="item.icon" :size="16" :stroke-width="1.75" aria-hidden="true" />
            <span v-if="!sidebarCollapsed">{{ item.label }}</span>
          </ElButton>
        </div>

        <div class="nav-divider" />

        <ElButton link class="nav-item nav-back" :aria-label="tr('发布历史')" @click="navigate('changelog')">
          <History :size="15" :stroke-width="1.8" aria-hidden="true" />
          <span v-if="!sidebarCollapsed">{{ tr('发布历史') }}</span>
        </ElButton>

        <ElButton link class="nav-item nav-back" :aria-label="tr('返回模型广场')" @click="navigate('models')">
          <ArrowLeft :size="15" :stroke-width="1.8" aria-hidden="true" />
          <span v-if="!sidebarCollapsed">{{ tr('返回模型广场') }}</span>
        </ElButton>
      </nav>

      <div v-if="demoEnabled || session.user" class="sidebar-foot">
        <template v-if="demoEnabled && !staticDemo">
          <div v-if="!sidebarCollapsed" class="mode-switch" role="group" :aria-label="tr('数据源模式')">
            <ElButton link :class="{ active: session.mode === 'demo' }" @click="switchMode('demo')">{{ tr('演示模式') }}</ElButton>
            <ElButton link :class="{ active: session.mode === 'live' }" @click="switchMode('live')">{{ tr('实时后端') }}</ElButton>
          </div>
          <ElTooltip v-else :content="tr('当前：{0}（点击切换）', [session.mode === 'demo' ? tr('演示模式') : tr('实时后端')])">
            <ElButton class="btn btn-sm btn-ghost side-mode-mini"
            @click="switchMode(session.mode === 'demo' ? 'live' : 'demo')">
              {{ session.mode === 'demo' ? tr('演示') : tr('实时') }}
            </ElButton>
          </ElTooltip>
        </template>

        <div v-if="session.user" class="user-card">
          <ElTooltip :content="sidebarCollapsed ? `${session.user.login} (${session.user.email || ''})` : ''" :disabled="!sidebarCollapsed"><div class="avatar">{{ (session.user.login || 'U').slice(0, 1).toUpperCase() }}</div></ElTooltip>
          <template v-if="!sidebarCollapsed">
            <div class="user-meta">
              <div class="user-name">{{ session.user.login }}</div>
              <div class="user-email">{{ session.user.email || tr('未绑定邮箱') }}</div>
            </div>
          </template>
          <ElButton v-if="!staticDemo" class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('退出登录')" @click="signOut">
            <LogOut :size="15" />
          </ElButton>
        </div>
      </div>
    </aside>

    <div class="main-col" :inert="mobileNavOpen">
      <header class="topbar">
        <div class="topbar-status">
          <ElButton ref="desktopNavButton"
            class="btn btn-ghost btn-sm btn-icon desktop-only"
            :aria-label="sidebarCollapsed ? tr('展开左侧导航栏') : tr('收起左侧导航栏')" :aria-expanded="!sidebarCollapsed"
            aria-controls="portal-drawer" @click="toggleSidebar">
            <PanelLeftOpen v-if="sidebarCollapsed" :size="16" :stroke-width="1.8" />
            <PanelLeftClose v-else :size="16" :stroke-width="1.8" />
          </ElButton>
          <ElButton
            class="btn btn-ghost btn-sm btn-icon mobile-only" :aria-label="tr('打开导航菜单')" ref="mobileNavButton"
            :aria-expanded="mobileNavOpen" aria-controls="portal-drawer" @click="mobileNavOpen = true">
            <Menu :size="17" :stroke-width="1.8" />
          </ElButton>
          <template v-if="demoEnabled">
            <span class="status-dot" :class="session.mode === 'demo' ? 'dot-amber' : 'dot-green'" />
            <span v-if="narrow" class="status-label">
              {{ session.mode === 'demo' ? tr('演示') : tr('实时') }}
            </span>
            <span v-else class="status-label">
              {{ staticDemo ? tr('在线演示') : session.mode === 'demo' ? tr('本地演示环境') : tr('实时后端') }}
            </span>
          </template>
        </div>
        <div class="topbar-right">
          <template v-if="session.user">
            <ElTooltip :content="tr('站内信')">
              <ElButton class="btn btn-ghost btn-sm bell-btn" :aria-label="tr('站内信')"
              @click="navigate('inbox')">
                <Bell :size="16" aria-hidden="true" />
                <span v-if="unreadInbox > 0" class="nav-unread num">{{ unreadInbox }}</span>
              </ElButton>
            </ElTooltip>
            <ElTooltip :content="tr('帮助与首次使用')">
              <ElButton id="portal-help" class="btn btn-sm btn-ghost" popovertarget="portal-help-panel"
                :aria-label="tr('帮助与首次使用')">
                <CircleHelp :size="16" aria-hidden="true" /><span class="desktop-only">{{ tr('帮助') }}</span>
              </ElButton>
            </ElTooltip>
            <div id="portal-help-panel" ref="helpPanel" class="guide-help card" popover="auto">
              <strong>{{ tr('帮助与首次使用') }}</strong>
              <div v-if="guide" class="filter-bar">
                <ElButton class="btn btn-primary" @click="showGuide(false)">
                  {{ resumeHere ? tr('继续引导') : guide.requestId ? tr('继续查账') : tr('返回工作台') }}
                  <ArrowUpRight v-if="!resumeHere" :size="14" aria-hidden="true" />
                </ElButton>
                <ElButton class="btn" @click="showGuide(true)">
                  {{ route === 'overview' ? tr('从头重看') : tr('回到工作台从头重看') }}
                  <ArrowUpRight v-if="route !== 'overview'" :size="14" aria-hidden="true" />
                </ElButton>
              </div>
              <ElDisclosure class="guide-steps">
                <template #title>{{ tr('站内操作指南') }}</template>
                <ol>
                  <li v-if="activeTeam?.internalUse">{{ tr('选择部门和模型。在线体验无需个人 Key，接入软件需使用个人 Key。') }}</li>
                  <li v-else>{{ tr('在工作台选择团队和模型。在线体验无需个人 Key，接入软件需使用个人 Key。发送前请核对团队报价。') }}</li>
                  <li v-if="activeTeam?.internalUse">{{ tr('复制请求号，在用量明细中核对模型、协议和用量。') }}</li>
                  <li v-else>{{ tr('复制请求号，在账单明细中查询。先核对实际扣款和冻结释放情况，费用待核时请勿重复发送。') }}</li>
                  <li>{{ tr('需要协助时，复制账单或推理详情中的脱敏报障信息，发给站点支持人员。请勿附带密钥或对话正文。') }}</li>
                </ol>
              </ElDisclosure>
              <template v-if="!siteBrand.hideTenantGuide">
                <a v-if="siteBrand.tenantGuideUrl" :href="siteBrand.tenantGuideUrl" target="_blank" rel="noopener noreferrer">{{ tr('查看租户手册') }} <ExternalLink :size="14" :aria-label="tr('新窗口')" /></a>
                <template v-else>
                  <a :href="manualLink('first-request')" target="_blank" rel="noopener noreferrer">{{ tr('选择团队与首次调用') }} <ExternalLink :size="14" :aria-label="tr('新窗口')" /></a>
                  <a :href="manualLink('first-bill')" target="_blank" rel="noopener noreferrer">{{ activeTeam?.internalUse ? tr('核对用量') : tr('核对首笔账单') }} <ExternalLink :size="14" :aria-label="tr('新窗口')" /></a>
                  <a :href="manualLink('support')" target="_blank" rel="noopener noreferrer">{{ tr('脱敏报障模板') }} <ExternalLink :size="14" :aria-label="tr('新窗口')" /></a>
                </template>
              </template>
              <a v-if="siteBrand.supportUrl" :href="siteBrand.supportUrl" target="_blank" rel="noopener noreferrer">{{ tr('联系支持') }} <ExternalLink :size="14" :aria-label="tr('新窗口')" /></a>
            </div>
          </template>
          <LanguageSwitch />
          <SupportChannels v-if="siteBrand.hasSupportChannels" :key="`support-${session.authRevision}`" />
          <template v-if="activeTeam">
            <ElTag size="small" type="info" v-if="sidebarCollapsed" class="desktop-only">{{ activeTeam.name }}</ElTag>
            <ElTag size="small" :type="activeTeam.billingMode === 'PREPAID' ? 'primary' : 'info'">
              {{ teamBadge(activeTeam) }}
            </ElTag>
          </template>
          <ElButton class="btn btn-sm btn-ghost desktop-only" @click="navigate('models')">
            <Compass :size="14" :stroke-width="1.8" />
            <span>{{ tr('模型广场') }}</span>
          </ElButton>
        </div>
      </header>

      <main class="content">
        <div v-if="visibleAnnouncement" class="ann-banner">
          <Megaphone :size="14" class="u-accent u-fixed" />
          <span class="u-grow"><strong>{{ tr('{0}：', [visibleAnnouncement.title]) }}</strong> {{ visibleAnnouncement.content }}</span>
          <ElTooltip :content="tr('关闭并记住不再显示此公告')">
            <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('不再显示此公告')"
            @click="dismissAnnouncement(visibleAnnouncement)"><X :size="14" /></ElButton>
          </ElTooltip>
        </div>
        <ModelCheckout v-if="checkout && activeTeam" :team="activeTeam" :wallet-currency="checkout.currency"
          :initial-intent="checkout.intent" :reload-wallet="checkout.reloadWallet"
          @dismiss="checkout = null" @orders="openOrders" @bind-email="bindEmail" @resume="resumePaidModel" @toast="showToast" />
        <Transition :key="[session.mode, session.user?.id, currentHash].join(':')" name="page-fade" mode="out-in">
          <OverviewView v-if="route === 'overview' && activeTeam" key="overview" :team="activeTeam" :guide="guide" @recharge="openModelCheckout"
            :continue-software="continueSoftware" @handled="continueSoftware = null" @navigate="navigate" @open-playground="openPlayground" @toast="showToast" />
          <MonitoringView v-else-if="route === 'monitoring' && activeTeam" key="monitoring" @open-playground="openPlayground" :team="activeTeam" :initial-filter="routeContext" @navigate="navigate" @inspect-inference="inspectInference" @toast="showToast" />
          <PlaygroundView v-else-if="route === 'playground' && activeTeam" key="playground" :team="activeTeam" @recharge="openModelCheckout" @remember="rememberPlayground" :preset="playgroundPreset" :guide="guide" @navigate="navigate" @inspect-inference="inspectInference" @toast="showToast" />
          <KeysView v-else-if="route === 'keys' && activeTeam" key="keys" :team="activeTeam" :guide="guide" :initial-filter="routeContext" @navigate="navigate" @open-playground="openPlayground" @toast="showToast" />
          <BillingView v-else-if="route === 'billing' && activeTeam" key="billing" :team="activeTeam" :show-orders="showOrders" @resume="resumePaidModel"
            :recharge-review="rechargeReview" @bind-email="bindEmail" @reviewed="rechargeReview = null" :guide="guide" :initial-filter="routeContext" @navigate="navigate" @inspect-inference="inspectInference" @toast="showToast" />
          <TasksView v-else-if="route === 'tasks' && activeTeam" key="tasks" :team="activeTeam" :initial-filter="routeContext" @navigate="navigate" @inspect-inference="inspectInference" />
          <InferenceLogsView v-else-if="route === 'inference' && activeTeam" key="inference" :team="activeTeam"
            :return-to="inferenceReturn?.hash === currentHash ? inferenceReturn : null" @remember="rememberInference" @resumed="inferenceReturn = null" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <InboxView v-else-if="route === 'inbox' && session.user" key="inbox" @navigate="navigate" @toast="showToast" @unread-change="unreadInbox = $event" />
          <TeamAuditView v-else-if="route === 'audit' && activeTeam" key="audit" :team="activeTeam" @toast="showToast" />
          <SettingsView v-else-if="route === 'settings' && session.user" :key="`settings-${activeTeam?.id}-${activeTeam?.teamAdmin}`" :user="session.user"
            :return-to-recharge="!!rechargeReview" @return-recharge="navigate('billing')" :team="activeTeam" @navigate="navigate" @toast="showToast" @password-changed="passwordChanged" />
          <div v-else-if="session.user && !activeTeam" key="no-team" class="card empty-state u-limit-w-reading u-center-block">
            <div class="u-size-16 u-semibold u-text u-mb-2">{{ tr('当前账号尚未加入任何门户团队') }}</div>
            <p class="u-after-heading u-readable u-secondary"> {{ tr('已使用 {0} 登录。请联系管理员加入部门或团队，然后刷新授权。', [session.user.login]) }} </p>
            <div class="u-flex u-gap-3 u-center u-wrap">
              <ElButton class="btn btn-primary" :disabled="checkingTeams" @click="refreshTeams">{{ checkingTeams ? tr('刷新中…') : tr('刷新团队授权') }}</ElButton>
              <ElButton class="btn" @click="navigate('settings')">{{ tr('个人设置') }}</ElButton>
              <ElButton class="btn" @click="navigate('inbox')">{{ tr('查看站内信') }}</ElButton>
              <ElButton class="btn" @click="navigate('models')">{{ tr('返回模型广场') }}</ElButton>
              <ElButton v-if="demoEnabled" class="btn btn-ghost" @click="switchMode('demo')">{{ tr('切回演示模式') }}</ElButton>
            </div>
          </div>
          <div v-else key="gate" class="card empty-state">
            <p class="u-after-block">
              {{ demoEnabled ? tr('请登录团队账号访问控制台，或使用本地演示账号预览全部功能。') : tr('请登录团队账号访问开发者控制台。') }}
            </p>
            <div class="u-flex u-gap-3 u-center">
              <ElButton class="btn btn-primary" @click="openLogin('login')">{{ tr('登录账号') }}</ElButton>
              <ElButton class="btn" @click="openLogin('register')">{{ tr('邮箱注册') }}</ElButton>
              <ElButton v-if="demoEnabled" class="btn" @click="authModal?.loginWithDemoAccount()">{{ tr('使用演示账号') }}</ElButton>
            </div>
          </div>
        </Transition>
      </main>
      <footer v-if="hasSiteFooter" class="site-footer console-footer">
        <div class="site-footer-inner">
          <span class="site-footer-text">{{ siteBrand.footerText || siteBrand.siteName }}</span>
          <nav v-if="footerLinks.length" class="site-footer-links" :aria-label="tr('站点链接')">
            <a v-for="item in footerLinks" :key="item.label" :href="item.url"
              :target="item.url.startsWith('http') ? '_blank' : undefined" rel="noopener noreferrer">
              {{ item.label }}<ExternalLink v-if="item.url.startsWith('http')" :size="13" :aria-label="tr('新窗口')" />
            </a>
          </nav>
        </div>
      </footer>
    </div>
  </div>

  <AuthModal ref="authModal" :site-name="siteBrand.siteName" @resume-model="resumeModel" @navigate="navigate" @toast="showToast" />

  <Transition name="toast-pop">
    <div v-if="toast" class="toast" :class="`toast-${toast.kind}`" role="status" aria-live="polite">
      {{ toast.text }}
    </div>
  </Transition>
  </ElConfigProvider>
</template>

<style scoped src="./styles/shell.css"></style>
