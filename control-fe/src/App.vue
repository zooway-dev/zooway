<script setup>
import { locale, tr } from './i18n/index.js'
import { ElAlert, ElButton, ElConfigProvider, ElInput, ElOption, ElSelect, ElTag, ElTooltip, dismissDrawer, elEn, elZhCn } from './utils/ui.js'
import LanguageSwitch from './i18n/LanguageSwitch.vue'
import AllFeatures from './components/navigation/AllFeatures.vue'
import { searchShortcut } from './utils/featureSearch.js'
import OperatorAccountMenu from './components/OperatorAccountMenu.vue'
import { passwordIssue } from './utils/password.js'
import { computed, defineAsyncComponent, h, nextTick, onMounted, onUnmounted, provide, reactive, ref, watch } from 'vue'
import {
  Activity,
  AlertTriangle,
  ArrowLeft,
  ArrowRightLeft,
  BarChart3,
  BellRing,
  BookOpen,
  Box,
  Building2,
  CalendarCheck,
  ChevronDown,
  CircleDollarSign,
  ClipboardCheck,
  Coins,
  Cpu,
  CreditCard,
  Database,
  Factory,
  FileText,
  Film,
  Fingerprint,
  FolderUp,
  Gauge,
  Gift,
  GitBranch,
  Globe,
  HeartPulse,
  KeyRound,
  Layers,
  LayoutDashboard,
  ListChecks,
  LogOut,
  Mail,
  Menu,
  Palette,
  PanelLeftClose,
  PanelLeftOpen,
  Percent,
  Plug,
  QrCode,
  ReceiptText,
  RefreshCw,
  Scale,
  ScrollText,
  Search,
  Server,
  Share2,
  ShieldAlert,
  ShieldCheck,
  ShoppingBag,
  SlidersHorizontal,
  Sparkles,
  Tag,
  Terminal,
  Upload,
  UserCheck,
  UserCog,
  Users,
  Wallet,
  Webhook,
  X,
} from 'lucide-vue-next'
import { ALL_ADMIN_SCOPES, DEMO_MODE_ENABLED, adminSession, controlApi, hasAnyPerm, hasPerm, logoutAdmin, refreshAdminSession, setAdminMode, setAdminTokens } from './api/client.js'
import { STATIC_DEMO, formatIdentityPreset, formatMqBanner, parseExternalAuthCallback, sanitizeSiteSettings } from './utils/format.js'
import { readContext, routeHash } from './utils/routeContext.js'
import { NON_HIDEABLE_NAV_ITEMS, defaultSiteNavigation, effectiveNavigation, internalPresetNote, operatorGuide, orderNavigation, pinnedItems, sitePresetChange, sitePresets } from './utils/navigation.js'
import EditorDialog from '../../common-fe/src/components/EditorDialog.vue'
import { useNavigation } from './utils/useNavigation.js'
import { enabledPackages, focusedPreset, packageIds, workspaceKey, workspaceLayout } from './utils/workspace.js'
import { pageHint, readGuideTarget, saveGuideTarget } from './utils/firstSteps.js'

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

const DashboardView = lazyView(() => import('./views/DashboardView.vue'))
const FirstConnection = lazyView(() => import('./components/navigation/FirstConnection.vue'))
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
const OperatorGuide = lazyView(() => import('./components/navigation/OperatorGuide.vue'))
const QuickConnectDialog = lazyView(() => import('./components/catalog/QuickConnectDialog.vue'))

// Keep this a plain boolean so Vue can compile out the mode switch in live builds.
const demoEnabled = DEMO_MODE_ENABLED === true
// A local boolean lets Vue drop the static demo branch without an unref() call in live builds.
const staticDemo = STATIC_DEMO === true
const currentHash = ref(window.location.hash)
const route = computed(() => readHash(currentHash.value))
const routeContext = computed(() => readContext(currentHash.value))
const elLocale = computed(() => locale.value === 'en' ? elEn : elZhCn)

const STORAGE_SSO_PENDING = 'llm_control_sso_pending'

// Gate auth tabs: 'login' | 'bootstrap' | 'token'
const gateTab = ref('login')
const authBusy = ref(false)
const authError = ref('')
const forcePasswordChange = ref(false)
const loginForm = reactive({ login: '', password: '' })
const changePwdForm = reactive({ newPassword: '', confirmPassword: '' })
const bootstrapForm = reactive({ bootstrapToken: '', login: 'admin', password: '' })
const recovery = ref('')
const recoveryMessage = computed(() => {
  if (recovery.value === 'created') return tr('管理员已创建，自动登录中断。请用刚设置的运维密码登录，无需再次初始化。')
  if (recovery.value === 'existing') return tr('站点已初始化，请使用已有运维账号登录。')
  if (recovery.value === 'unknown') return tr('未能确认是否已创建账号。请先尝试登录，核实结果前不要再次初始化。')
  if (recovery.value === 'changed') return tr('密码已更新，自动登录中断。请用新密码登录。')
  if (recovery.value === 'changing') return tr('未能确认密码是否已更新。请先用新密码登录，若未生效再用初始密码。')
  return ''
})
const adminIssue = computed(() => passwordIssue(bootstrapForm.password))
const newIssue = computed(() => passwordIssue(changePwdForm.newPassword) ||
  (changePwdForm.newPassword === loginForm.password ? tr('新密码必须与初始密码不同。') : ''))
const confirmationIssue = computed(() => changePwdForm.confirmPassword !== changePwdForm.newPassword ? tr('两次输入的新密码不一致') : '')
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
const { preferenceKey, siteNavKey, preferences, siteNavDefaults, navSync, legacy, saveNavigation, readLatest,
  discardNavigation } = useNavigation(adminSession, controlApi, window.location, showToast)
const effectiveNav = computed(() => effectiveNavigation(preferences.value, siteNavDefaults.value))
const packages = computed(() => enabledPackages(adminSession.sitePreset, siteNavDefaults.value, preferences.value))
provide(workspaceKey, packages)
const trialRequested = ref(false)
const lastTrial = ref(null)
const selectionDismissed = ref(false)
const firstRun = computed(() => !adminSession.sitePreset && !preferences.value.later && hasPerm('catalog') && controlApi.canEditSiteNavigation())
const trying = computed(() => route.value === 'dashboard' && hasPerm('catalog') && (firstRun.value || trialRequested.value))
const onboardingShell = computed(() => trying.value && !adminSession.sitePreset)
function finishTrial(target, verified) {
  if (target && hasPerm('catalog')) {
    selectGuideTarget(target)
    lastTrial.value = verified && { ...verified, providerId: target.providerId, model: target.upstreamModel }
  }
  trialRequested.value = false
  preferences.value.later = true
}
const desktop = window.matchMedia?.('(min-width: 901px)')
const narrow = ref(desktop?.matches === false)
const sidebarCollapsed = computed(() => !narrow.value && preferences.value.collapsed)
const showGuide = ref(false)
const guideTarget = ref(readGuideTarget(preferenceKey.value))
const selectedUpstream = computed(() => hasPerm('catalog') && guideTarget.value.providerId && guideTarget.value.upstreamModel)
const canContinueSetup = computed(() => Boolean(selectedUpstream.value && !selectionDismissed.value && focusedPreset(adminSession.sitePreset)))
const guideTeam = ref(null)
const catalogView = ref(null)
const connection = ref(null)
const traceOrigin = ref(null)

function openQuickConnect(target, initialSection) {
  if (!hasPerm('catalog') || showGuide.value) return
  catalogView.value?.cancelPendingEditor()
  connection.value = { target, initialSection }
}

function closeQuickConnect() {
  connection.value = null
  catalogView.value?.loadAll()
}

watch([currentHash, () => hasPerm('catalog'), preferenceKey, () => adminSession.signedIn], () => {
  connection.value = null
  lastTrial.value = null
}, { flush: 'sync' })
watch(currentHash, () => {
  trialRequested.value = false
  showGuide.value = false
  if (currentHash.value !== traceOrigin.value?.destination) traceOrigin.value = null
}, { flush: 'sync' })

function selectGuideTarget(target) {
  guideTarget.value = saveGuideTarget(preferenceKey.value, target)
  if (lastTrial.value?.providerId !== guideTarget.value.providerId || lastTrial.value?.model !== guideTarget.value.upstreamModel) lastTrial.value = null
  selectionDismissed.value = false
}
// Share just the selected team's caption between the dashboard and dialog. Never persist it.
function rememberGuideTeam({ id, name }) {
  if (hasPerm('accounts') && id === guideTarget.value.teamId) guideTeam.value = name ? { id, name } : null
}
watch([() => guideTarget.value.teamId, () => hasPerm('accounts')], () => { guideTeam.value = null }, { flush: 'sync' })
watch([preferenceKey, siteNavKey, () => adminSession.signedIn], ([key]) => {
  trialRequested.value = false
  showGuide.value = false
  closeRail()
  traceOrigin.value = null
  guideTeam.value = null
  selectionDismissed.value = false
  guideTarget.value = readGuideTarget(key)
}, { flush: 'sync' })
const mobileRailOpen = ref(false)
const railClose = ref(null)
const railToggle = ref(null)
function closeRail() {
  mobileRailOpen.value = false
}
watch(mobileRailOpen, async open => {
  await nextTick()
  if (narrow.value && open === mobileRailOpen.value) (open ? railClose : railToggle).value?.ref?.focus({ preventScroll: true })
})
const siteBrand = computed(() => sanitizeSiteSettings(adminSession.siteSettings))
const defaultSiteIcon = import.meta.env.BASE_URL + 'favicon.svg'
const logoLoadFailed = ref(false)
const siteLogo = computed(() => (!logoLoadFailed.value && siteBrand.value.logoUrl) || defaultSiteIcon)

function applyAdminSiteHeadMeta(site) {
  if (typeof document === 'undefined') return
  if (document.documentElement) document.documentElement.lang = locale.value
  const titleName = site?.siteName || 'Zooway'
  document.title = tr('{0} · 运营后台', titleName)
  document.querySelector('link[rel="icon"]')?.setAttribute('href', site?.faviconUrl || defaultSiteIcon)
}

watch(siteBrand, (next) => {
  logoLoadFailed.value = false
  applyAdminSiteHeadMeta(next)
}, { immediate: true, deep: true })

watch(locale, () => {
  applyAdminSiteHeadMeta(siteBrand.value)
  toast.value = null
  authError.value = ''
})

function toggleSidebar() {
  preferences.value.collapsed = !sidebarCollapsed.value
}

const scopeLabels = {
  get catalog() { return tr('模型与路由') },
  get accounts() { return tr('租户与团队') },
  get security() { return tr('运维与安全') },
  get pricing() { return tr('价目与定价') },
  get finance() { return tr('账务与钱包') },
  get audit() { return tr('审计与观测') },
  get operations() { return tr('告警与存储运维') },
}

const permissionTip = computed(() => {
  const permissions = adminSession.permissions || []
  if (!permissions.length || ALL_ADMIN_SCOPES.every(scope => permissions.includes(scope))) return ''
  return tr('已授权：{0}', permissions.map(scope => scopeLabels[scope] || scope).join(' · '))
})

const rawNavGroups = [
  {
    id: 'monitor',
    get title() { return tr('监控中心') },
    items: [
      { id: 'dashboard', get label() { return tr('总览与告警') }, icon: LayoutDashboard, perms: ['audit', 'operations', 'finance', 'catalog', 'accounts', 'pricing', 'security'] },
      { id: 'analytics', get label() { return tr('流量与性能分析') }, icon: BarChart3, perms: ['audit'] },
      { id: 'observability', get label() { return tr('全链路诊断') }, icon: Activity, perms: ['audit'] },
      { id: 'cluster', get label() { return tr('节点与 JVM 监控') }, icon: Cpu, perms: ['audit'] },
      { id: 'alerts', route: 'alerts', tab: 'history', matchTabs: ['history'], get label() { return tr('告警监控') }, icon: BellRing, perms: ['operations', 'audit'] },
      { id: 'alerts.rules', route: 'alerts', tab: 'rules', matchTabs: ['rules'], get label() { return tr('告警规则') }, icon: ShieldAlert, perms: ['operations', 'audit'] },
    ],
  },
  {
    id: 'cost_center',
    get title() { return tr('成本中心') },
    items: [
      { id: 'cost', get label() { return tr('成本与大客户分析') }, get internalLabel() { return tr('部门成本分摊') }, get soloLabel() { return tr('用量与成本') }, icon: CircleDollarSign, perms: ['audit'] },
      { id: 'billing.requests', route: 'billing', tab: 'requests', matchTabs: ['requests', 'pending'], get label() { return tr('全部账单') }, icon: FileText, perms: ['finance', 'audit'] },
      { id: 'billing.holds', route: 'billing', tab: 'alerts', matchTabs: ['alerts', 'holds'], get label() { return tr('超时冻结') }, icon: AlertTriangle, perms: ['finance', 'audit'] },
      { id: 'billing.supplier', route: 'billing', tab: 'reconcile', matchTabs: ['reconcile'], get label() { return tr('供应商对账') }, icon: ClipboardCheck, perms: ['finance', 'audit'] },
      { id: 'billing.nativeUsage', route: 'billing', tab: 'nativeUsage', matchTabs: ['nativeUsage'], get label() { return tr('原生用量') }, icon: Layers, perms: ['finance', 'audit'] },
      { id: 'billing.tasks', route: 'billing', tab: 'tasks', matchTabs: ['tasks'], get label() { return tr('异步任务') }, icon: ListChecks, perms: ['finance', 'audit', 'operations'] },
      { id: 'billing.batches', route: 'billing', tab: 'batches', matchTabs: ['batches'], get label() { return tr('Batch 详情与补查') }, icon: Layers, perms: ['finance', 'audit'] },
    ],
  },
  {
    id: 'model_access',
    get title() { return tr('模型接入管理') },
    items: [
      { id: 'catalog.publications', route: 'catalog', tab: 'publications', get label() { return tr('模型发布') }, icon: Globe, perms: ['catalog', 'audit'] },
      { id: 'catalog.endpoints', route: 'catalog', tab: 'endpoints', get label() { return tr('接入模型') }, icon: Plug, perms: ['catalog', 'audit'] },
      { id: 'catalog.models', route: 'catalog', tab: 'models', get label() { return tr('模型型号') }, icon: Box, perms: ['catalog', 'audit'] },
      { id: 'catalog.providers', route: 'catalog', tab: 'providers', get label() { return tr('供应商') }, icon: Server, perms: ['catalog', 'audit'] },
      { id: 'catalog.vendors', route: 'catalog', tab: 'vendors', get label() { return tr('模型厂商') }, icon: Factory, perms: ['catalog', 'audit'] },
    ],
  },
  {
    id: 'model_governance',
    get title() { return tr('模型治理') },
    items: [
      { id: 'routing', route: 'routing', tab: 'pools', matchTabs: ['pools'], get label() { return tr('业务候选池') }, icon: GitBranch, perms: ['catalog'] },
      { id: 'routing.failover', route: 'routing', tab: 'failover', matchTabs: ['failover'], get label() { return tr('对话故障切换') }, icon: ArrowRightLeft, perms: ['catalog'] },
      { id: 'routing.retry', route: 'routing', tab: 'retry', matchTabs: ['retry'], get label() { return tr('异步任务补偿') }, icon: RefreshCw, perms: ['catalog'] },
      { id: 'catalog.health', route: 'catalog', tab: 'health', get label() { return tr('渠道健康与冷却') }, icon: HeartPulse, perms: ['catalog', 'audit'] },
      { id: 'concurrency', route: 'concurrency', tab: 'provider', matchTabs: ['provider'], get label() { return tr('供应商共享并发') }, icon: Gauge, perms: ['catalog'] },
      { id: 'concurrency.customer', route: 'concurrency', tab: 'customer', matchTabs: ['customer'], get label() { return tr('客户并发限额') }, icon: Users, perms: ['catalog'] },
      { id: 'outbound', route: 'outbound', tab: 'endpoints', matchTabs: ['endpoints'], get label() { return tr('接入点出站配置') }, icon: ShieldCheck, perms: ['catalog'] },
      { id: 'outbound.providers', route: 'outbound', tab: 'providers', matchTabs: ['providers'], get label() { return tr('供应商出站默认') }, icon: Server, perms: ['catalog'] },
      { id: 'outbound.isolation', route: 'outbound', tab: 'isolation', matchTabs: ['isolation'], get label() { return tr('双向信息隔离') }, icon: ShieldAlert, perms: ['catalog'] },
      { id: 'outbound.export', route: 'outbound', tab: 'export', matchTabs: ['export'], get label() { return tr('出站配置导出') }, icon: FileText, perms: ['catalog'] },
      { id: 'playground', get label() { return tr('运营调试台') }, icon: Terminal, perms: ['catalog'] },
      { id: 'catalog.import', route: 'catalog', tab: 'import', get label() { return tr('批量导入') }, icon: Upload, perms: ['catalog', 'audit'] },
      { id: 'catalog.prepaidBatch', route: 'catalog', tab: 'prepaidBatch', get label() { return tr('Kimi 预付 Batch') }, icon: Layers, perms: ['catalog', 'audit'] },
    ],
  },
  {
    id: 'pricing',
    get title() { return tr('价目与定价') },
    items: [
      { id: 'pricing.cards', route: 'pricing', tab: 'cards', get label() { return tr('价目卡') }, icon: CreditCard, perms: ['pricing', 'audit'] },
      { id: 'pricing.endpoints', route: 'pricing', tab: 'endpoints', get label() { return tr('采购与对客定价') }, get internalLabel() { return tr('接入点采购价') }, icon: Scale, perms: ['pricing', 'audit'] },
      { id: 'pricing.models', route: 'pricing', tab: 'models', get label() { return tr('模型发布报价') }, icon: Tag, perms: ['pricing', 'audit'] },
      { id: 'pricing.groups', route: 'pricing', tab: 'groups', get label() { return tr('客户组折扣') }, icon: Percent, perms: ['pricing', 'audit'] },
      { id: 'pricing.teams', route: 'pricing', tab: 'teams', get label() { return tr('团队合同条款') }, icon: FileText, perms: ['pricing', 'audit'] },
      { id: 'pricing.prepaidMedia', route: 'pricing', tab: 'prepaidMedia', get label() { return tr('媒体预扣上界') }, icon: Film, perms: ['pricing', 'audit'] },
      { id: 'pricing.sync', route: 'pricing', tab: 'sync', get label() { return tr('上游盯价同步') }, icon: ArrowRightLeft, perms: ['pricing'] },
    ],
  },
  {
    id: 'accounts',
    get title() { return tr('组织与账号') },
    items: [
      { id: 'accounts.teams', route: 'accounts', tab: 'teams', get label() { return tr('团队与组织') }, get internalLabel() { return tr('部门与团队') }, icon: Users, perms: ['accounts'] },
      { id: 'accounts.users', route: 'accounts', tab: 'users', get label() { return tr('门户用户') }, icon: UserCheck, perms: ['accounts'] },
      { id: 'accounts.personalModels', route: 'accounts', tab: 'personalModels', get label() { return tr('注册默认模型') }, icon: Sparkles, perms: ['accounts'] },
      { id: 'accounts.orgImport', route: 'accounts', tab: 'orgImport', get label() { return tr('组织批量导入') }, icon: FolderUp, perms: ['accounts'] },
      { id: 'accounts.keyLookup', route: 'accounts', tab: 'keyLookup', get label() { return tr('Key 归属与速率排查') }, icon: KeyRound, perms: ['accounts'] },
    ],
  },
  {
    id: 'billing_commerce',
    get title() { return tr('收款与充值') },
    items: [
      { id: 'billing.rechargeChannels', route: 'billing', tab: 'rechargeChannels', get label() { return tr('支付设置') }, icon: Wallet, perms: ['finance'] },
      { id: 'billing.rechargeOffers', route: 'billing', tab: 'rechargeOffers', get label() { return tr('充值档位') }, icon: Coins, perms: ['finance'] },
      { id: 'billing.rechargeOrders', route: 'billing', tab: 'rechargeOrders', get label() { return tr('充值订单') }, icon: ShoppingBag, perms: ['finance'] },
    ],
  },
  {
    id: 'growth_ops',
    get title() { return tr('增长与运营') },
    items: [
      { id: 'billing.referrals', route: 'billing', tab: 'referrals', get label() { return tr('邀请返佣') }, icon: Share2, perms: ['finance'] },
      { id: 'billing.checkinPolicy', route: 'billing', tab: 'checkinPolicy', get label() { return tr('签到赠金') }, icon: CalendarCheck, perms: ['finance'] },
      { id: 'growth', route: 'growth', tab: 'inbox', matchTabs: ['inbox'], get label() { return tr('站内信推送') }, icon: Mail, perms: ['operations'] },
      { id: 'growth.changelog', route: 'growth', tab: 'changelog', matchTabs: ['changelog'], get label() { return tr('发布历史') }, icon: ScrollText, perms: ['operations'] },
      { id: 'growth.announcements', route: 'growth', tab: 'announcements', matchTabs: ['announcements'], get label() { return tr('平台公告') }, icon: BellRing, perms: ['operations'] },
      { id: 'growth.redemptions', route: 'growth', tab: 'redemptions', matchTabs: ['redemptions'], get label() { return tr('兑换码管理') }, icon: Gift, perms: ['finance'] },
    ],
  },
  {
    id: 'identity_security',
    get title() { return tr('身份与安全') },
    items: [
      { id: 'identity.providers', route: 'identity', tab: 'providers', get label() { return tr('统一登录身份源') }, icon: Fingerprint, perms: ['security'] },
      { id: 'identity.directory', route: 'identity', tab: 'directory', get label() { return tr('目录同步与 SCIM') }, icon: Building2, perms: ['security'] },
      { id: 'settings.operators', route: 'settings', tab: 'operators', get label() { return tr('运维账号与权限') }, icon: UserCog, perms: ['security'] },
      { id: 'settings.audit', route: 'settings', tab: 'audit', get label() { return tr('操作审计日志') }, icon: ScrollText, perms: ['audit'] },
    ],
  },
  {
    id: 'system_settings',
    get title() { return tr('系统设置') },
    items: [
      { id: 'settings.site', route: 'settings', tab: 'site', matchTabs: ['site'], get label() { return tr('站点白标') }, icon: Palette, perms: ['operations'] },
      { id: 'settings.navigation', route: 'settings', tab: 'navigation', matchTabs: ['navigation'], get label() { return tr('导航与功能') }, icon: SlidersHorizontal, perms: ALL_ADMIN_SCOPES },
      { id: 'alerts.channels', route: 'alerts', tab: 'channels', matchTabs: ['channels'], get label() { return tr('通知渠道') }, icon: Webhook, perms: ['operations', 'audit'] },
      { id: 'settings.mail', route: 'settings', tab: 'mail', matchTabs: ['mail'], get label() { return tr('邮件服务') }, icon: Mail, perms: ['security', 'accounts'] },
      { id: 'settings.turnstile', route: 'settings', tab: 'turnstile', matchTabs: ['turnstile'], get label() { return tr('人机验证') }, icon: ShieldCheck, perms: ['security'] },
      { id: 'settings.gateway', route: 'settings', tab: 'headers', matchTabs: ['headers'], get label() { return tr('认证头策略') }, icon: KeyRound, perms: ['security'] },
      { id: 'settings.baseUrl', route: 'settings', tab: 'baseUrl', matchTabs: ['baseUrl'], get label() { return tr('对外 API 基址') }, icon: Globe, perms: ['operations'] },
      { id: 'settings.prefixes', route: 'settings', tab: 'prefixes', matchTabs: ['prefixes'], get label() { return tr('系统提示词前缀') }, icon: Sparkles, perms: ['catalog'] },
      { id: 'storage', route: 'storage', tab: 'partitions', matchTabs: ['partitions'], get label() { return tr('日分区与 ES 清理') }, icon: Database, perms: ['operations'] },
      { id: 'storage.financial', route: 'storage', tab: 'financial', matchTabs: ['financial'], get label() { return tr('财务周分区归档') }, icon: Layers, perms: ['operations'] },
      { id: 'storage.repack', route: 'storage', tab: 'repack', matchTabs: ['repack'], get label() { return tr('表空间重组') }, icon: Cpu, perms: ['operations'] },
    ],
  },
]

const allowedGroups = computed(() =>
  rawNavGroups
    .map(g => ({ ...g, items: g.items.filter(item => hasAnyPerm(item.perms)) }))
    .filter(g => g.items.length > 0),
)

const permittedRouteIds = computed(() => new Set(allowedGroups.value.flatMap(g => g.items.map(i => i.route || i.id))))
const permittedItemIds = computed(() => new Set(allowedGroups.value.flatMap(g => g.items.map(i => i.id))))
const layoutGroups = computed(() => orderNavigation(allowedGroups.value, adminSession.sitePreset))
const siteLayoutGroups = computed(() => {
  if (!controlApi.canEditSiteNavigation()) return []
  return orderNavigation(rawNavGroups, adminSession.sitePreset).map(group => ({
    ...group, items: group.items.map(item => ({ ...item, unavailable: !permittedItemIds.value.has(item.id) })),
  }))
})
const visibleLayout = computed(() =>
  workspaceLayout(layoutGroups.value, adminSession.sitePreset, packages.value, effectiveNav.value.hidden))
const navGroups = computed(() => {
  const allItems = visibleLayout.value.flatMap(group => group.items)
  const home = allItems.find(item => item.id === 'dashboard')
  const pins = pinnedItems(visibleLayout.value, effectiveNav.value.pins)
  const liftedIds = new Set(pins.map(item => item.id))
  if (home) liftedIds.add(home.id)
  const groups = visibleLayout.value.map(group => ({
    ...group,
    items: group.items.filter(item => !liftedIds.has(item.id)),
  })).filter(group => group.items.length)
  if (focusedPreset(adminSession.sitePreset)) {
    const settings = allItems.find(item => item.id === 'settings.navigation') || allItems.find(item => item.id === 'settings.site')
    const topItems = [home && { ...home, label: tr('总览') }, ...pins.filter(item => item !== settings)].filter(Boolean)
    const result = topItems.length ? [{ id: 'home', title: '', items: topItems }] : []
    const primaryGroup = groups.find(group => group.id === 'home')
    const coreItems = (primaryGroup?.items || []).filter(item => item !== settings)
    const focusedBuckets = [
      { id: 'monitor', title: tr('监控中心'), ids: ['alerts', 'alerts.rules', 'analytics'] },
      { id: 'billing_commerce', title: tr('收款与充值'), ids: ['billing.rechargeChannels', 'billing.rechargeOffers', 'billing.rechargeOrders'] },
      { id: 'cost_center', title: tr('成本中心'), ids: ['cost', 'billing.requests', 'billing.holds', 'billing.supplier', 'billing.nativeUsage'] },
      { id: 'model_access', title: tr('模型接入管理'), ids: ['catalog.publications', 'catalog.endpoints', 'catalog.providers', 'catalog.models'] },
      { id: 'pricing', title: tr('价目与定价'), ids: ['pricing.endpoints', 'pricing.cards', 'pricing.models', 'pricing.groups', 'pricing.teams'] },
      { id: 'accounts', title: tr('组织与账号'), ids: ['accounts.teams', 'accounts.users', 'accounts.personalModels'] },
      { id: 'identity_security', title: tr('身份与安全'), ids: ['identity.providers'] },
    ]
    const used = new Set()
    for (const bucket of focusedBuckets) {
      const items = bucket.ids.map(id => coreItems.find(item => item.id === id)).filter(Boolean)
      for (const item of items) used.add(item.id)
      if (items.length) result.push({ id: bucket.id, title: bucket.title, items })
    }
    const systemCore = ['settings.mail', 'alerts.channels'].map(id => coreItems.find(item => item.id === id)).filter(Boolean)
    for (const item of systemCore) used.add(item.id)
    const leftovers = coreItems.filter(item => !used.has(item.id))
    if (leftovers.length) {
      if (result[0]?.id === 'home') result[0].items.push(...leftovers)
      else result.unshift({ id: 'home', title: '', items: leftovers })
    }
    let sysExtra = []
    for (const group of groups) {
      if (group.id === 'home') continue
      if (group.id === 'system_settings') sysExtra = [...sysExtra, ...group.items]
      else {
        const existing = result.find(item => item.id === group.id)
        if (existing) existing.items.push(...group.items)
        else result.push(group)
      }
    }
    const sysItems = [...systemCore, ...sysExtra]
    if (settings) sysItems.push({ ...settings, label: tr('扩展能力'), tab: 'navigation' })
    if (sysItems.length) result.push({ id: 'system_settings', title: tr('系统设置'), items: sysItems })
    return result
  }
  if (home) groups.unshift({ id: 'home', title: '', items: [home, ...pins] })
  return groups
})

function effectiveTabForRoute(currentRoute, ctx = {}) {
  if (currentRoute === 'alerts') {
    const valid = ['history', 'rules', 'channels']
    return valid.includes(ctx.tab) ? ctx.tab : 'history'
  }
  if (currentRoute === 'catalog') {
    const valid = ['publications', 'endpoints', 'models', 'providers', 'vendors', 'health', 'import', 'prepaidBatch']
    if (valid.includes(ctx.tab)) return ctx.tab
    return ctx.endpointId ? 'endpoints' : 'publications'
  }
  if (currentRoute === 'accounts') {
    const valid = ['teams', 'users', 'personalModels', 'orgImport', 'keyLookup']
    return valid.includes(ctx.tab) ? ctx.tab : 'teams'
  }
  if (currentRoute === 'pricing') {
    const valid = ['cards', 'endpoints', 'models', 'groups', 'teams', 'prepaidMedia']
    if (hasPerm('pricing')) valid.push('sync')
    if (valid.includes(ctx.tab)) return ctx.tab
    return ctx.model ? 'models' : ctx.teamId ? 'teams' : ctx.endpointId ? 'endpoints' : 'cards'
  }
  if (currentRoute === 'billing') {
    if (!hasAnyPerm(['finance', 'audit']) && hasPerm('operations')) return 'tasks'
    if (ctx.tab === 'holds') return 'alerts'
    if (ctx.tab === 'pending') return 'requests'
    const shared = ['requests', 'alerts', 'reconcile', 'nativeUsage', 'tasks', 'batches']
    if (shared.includes(ctx.tab)) return ctx.tab
    const financeOnly = ['rechargeChannels', 'rechargeOffers', 'rechargeOrders', 'referrals', 'checkinPolicy']
    if (hasPerm('finance') && financeOnly.includes(ctx.tab)) return ctx.tab
    return 'requests'
  }
  if (currentRoute === 'routing') {
    const valid = ['pools', 'failover', 'retry']
    return valid.includes(ctx.tab) ? ctx.tab : 'pools'
  }
  if (currentRoute === 'concurrency') {
    const valid = ['provider', 'customer']
    return valid.includes(ctx.tab) ? ctx.tab : 'provider'
  }
  if (currentRoute === 'outbound') {
    const valid = ['endpoints', 'providers', 'isolation', 'export']
    return valid.includes(ctx.tab) ? ctx.tab : 'endpoints'
  }
  if (currentRoute === 'growth') {
    const permitted = []
    if (hasPerm('operations')) permitted.push('inbox', 'changelog', 'announcements')
    if (hasPerm('finance')) permitted.push('redemptions')
    return permitted.includes(ctx.tab) ? ctx.tab : (permitted[0] || 'inbox')
  }
  if (currentRoute === 'storage') {
    const valid = ['partitions', 'financial', 'repack']
    return valid.includes(ctx.tab) ? ctx.tab : 'partitions'
  }
  if (currentRoute === 'identity') {
    return ctx.tab === 'directory' ? 'directory' : 'providers'
  }
  if (currentRoute === 'settings') {
    const permitted = []
    if (hasPerm('security')) permitted.push('operators')
    if (hasPerm('audit')) permitted.push('audit')
    if (hasPerm('operations')) permitted.push('site')
    permitted.push('navigation')
    if (hasAnyPerm(['security', 'accounts'])) permitted.push('mail')
    if (hasPerm('security')) permitted.push('turnstile')
    if (hasPerm('security')) permitted.push('headers')
    if (hasPerm('operations')) permitted.push('baseUrl')
    if (hasPerm('catalog')) permitted.push('prefixes')
    return permitted.includes(ctx.tab) ? ctx.tab : (permitted[0] || 'navigation')
  }
  return ''
}

function isNavActive(item) {
  const itemRoute = item.route || item.id
  if (route.value !== itemRoute) return false
  if (!item.tab && !item.matchTabs) return true
  const activeTab = effectiveTabForRoute(itemRoute, routeContext.value)
  return item.matchTabs ? item.matchTabs.includes(activeTab) : activeTab === item.tab
}

function navigateItem(item) {
  navigate(item.route || item.id, item.tab ? { tab: item.tab } : undefined)
}

const featuresOpen = ref(false)
const features = ref(null)
const traceSearch = ref(0)
const shortcutHint = window.navigator?.platform?.startsWith('Mac') ? '⌘K' : 'Ctrl+K'
let searchTrigger
let focusTarget

function openFeatures(event) {
  if (featuresOpen.value) {
    features.value?.focusSearch()
    return
  }
  if (!adminSession.signedIn || trying.value || showGuide.value || connection.value) return
  // Element Plus keeps empty overlay containers mounted between openings.
  if ([...document.querySelectorAll('dialog[open], [aria-modal="true"]')].some(el => el.getClientRects().length)) return
  searchTrigger = event?.currentTarget || document.activeElement
  featuresOpen.value = true
}

function featureKeydown(event) {
  if (!searchShortcut(event, featuresOpen.value)) return
  openFeatures()
  if (featuresOpen.value) event.preventDefault()
}

watch([() => adminSession.mode, () => adminSession.userId, () => adminSession.signedIn, currentHash], () => {
  featuresOpen.value = false
  searchTrigger = focusTarget = null
}, { flush: 'sync' })

// Lazy pages transition in, while switching a tab can keep the existing view mounted.
function focusDestination() {
  if (focusTarget !== currentHash.value) return
  const heading = document.querySelector('main h1')
  if (!heading || heading.closest('.page-fade-leave-active')) return
  heading.tabIndex = -1
  heading.focus({ preventScroll: true })
  focusTarget = null
}

function closeFeatures(selection) {
  if (!featuresOpen.value) return
  featuresOpen.value = false
  const trigger = searchTrigger
  searchTrigger = null
  if (!selection) {
    nextTick(() => trigger?.focus({ preventScroll: true }))
    return
  }
  const item = layoutGroups.value.flatMap(group => group.items).find(entry => entry.id === selection.id)
  if (!item || !adminSession.signedIn || (selection.requestId && !permittedRouteIds.value.has('observability'))) {
    showToast(tr('当前账号无权访问此页面'), 'warn')
    return
  }
  if (selection.requestId) {
    traceOrigin.value = null
    traceSearch.value++
    inspectTrace(selection.requestId)
  } else navigateItem(item)
  focusTarget = currentHash.value
  nextTick(focusDestination)
}

const tracePage = computed(() => {
  const origin = traceOrigin.value
  if (!origin) return null
  const items = layoutGroups.value.flatMap(g => g.items)
  const originTab = effectiveTabForRoute(origin.page, origin.filters || {})
  return items.find(item => {
    if ((item.route || item.id) !== origin.page) return false
    if (!item.tab && !item.matchTabs) return true
    return item.matchTabs ? item.matchTabs.includes(originTab) : item.tab === originTab
  }) || items.find(item => (item.route || item.id) === origin.page) || null
})

const sitePresetOptions = computed(sitePresets)
const canSwitchPreset = computed(() => controlApi.canEditSiteNavigation() && !trying.value && !sidebarCollapsed.value)
const currentSitePreset = computed(() => adminSession.sitePreset || 'full')
const presetSwitching = ref(false)
const presetDialog = ref(null)
const proposedPreset = ref('')

function switchSitePreset(val) {
  if (!controlApi.canEditSiteNavigation() || presetSwitching.value || val === currentSitePreset.value ||
      !sitePresetOptions.value.some(option => option.id === val)) return
  proposedPreset.value = val
  presetDialog.value?.showModal()
}

function clearPresetChange() {
  proposedPreset.value = ''
  presetDialog.value?.close()
}

watch([currentSitePreset, currentHash, preferenceKey, () => controlApi.canEditSiteNavigation()], clearPresetChange, { flush: 'sync' })

async function applySitePreset() {
  const val = proposedPreset.value
  if (!controlApi.canEditSiteNavigation() || presetSwitching.value || !val || val === currentSitePreset.value) return
  presetSwitching.value = true
  try {
    if (await controlApi.saveSitePreset(val)) {
      const label = sitePresetOptions.value.find(p => p.id === val)?.label || val
      showToast(val === 'internal' ? tr('已切换至{0}。{1}', label, internalPresetNote()) : tr('已切换至{0}', label))
    }
  } catch (e) {
    showToast(e.message || tr('未能确认站点场景，请刷新后核对。'), 'warn')
  } finally {
    presetSwitching.value = false
    clearPresetChange()
  }
}

function folded(group) {
  return group.title && (effectiveNav.value.folds[group.id] ?? group.folded ?? false)
}

function toggleGroup(group) {
  preferences.value.folds[group.id] = !folded(group)
  return saveNavigation('personal')
}

function togglePin(id) {
  if (!permittedItemIds.value.has(id) || id === 'dashboard') return
  const current = [...effectiveNav.value.pins]
  preferences.value.customPins = true
  preferences.value.pins = current.includes(id) ? current.filter(item => item !== id) : [...current, id]
  return saveNavigation('personal')
}

function toggleHide(id) {
  if (!permittedItemIds.value.has(id) || NON_HIDEABLE_NAV_ITEMS.has(id)) return
  const current = [...effectiveNav.value.hidden]
  const nextHidden = current.includes(id) ? current.filter(item => item !== id) : [...current, id]
  preferences.value.customHidden = true
  preferences.value.hidden = nextHidden
  if (nextHidden.includes(id)) preferences.value.pins = preferences.value.pins.filter(item => item !== id)
  return saveNavigation('personal')
}

function importNavigation() {
  if (!legacy.value || !navSync.value.personal.confirmed) return
  const local = legacy.value
  const mine = preferences.value
  const pins = local.pins?.filter(id => permittedItemIds.value.has(id) && id !== 'dashboard')
  if (pins?.length || local.pins?.length === 0) {
    mine.customPins = true
    mine.pins = pins
  }
  const hidden = local.hidden?.filter(id => permittedItemIds.value.has(id))
  if (hidden?.length || local.hidden?.length === 0) {
    mine.customHidden = true
    mine.hidden = hidden
  }
  const groups = new Set(sitePresets().flatMap(preset =>
    orderNavigation(allowedGroups.value, preset.id).filter(g => g.title).map(g => g.id)))
  for (const [id, value] of Object.entries(local.folds || {})) {
    if (groups.has(id)) mine.folds[id] = value
  }
  navSync.value.personal.importing = true
  return saveNavigation('personal')
}

function handleNavAction({ scope, type, id, group, enabled }) {
  if (scope === 'site' && !controlApi.canEditSiteNavigation()) return
  if (type === 'retry') return saveNavigation(scope, true)
  if (type === 'reload') {
    if (!adminSession.navigationDefaults) return refreshAdminSession().catch(e => showToast(e.message, 'warn'))
    return readLatest(scope)
  }
  if (type === 'discard') return discardNavigation(scope)
  if (type === 'package') {
    if (!packageIds.includes(id) || typeof enabled !== 'boolean') return
    const draft = scope === 'site' ? siteNavDefaults.value : preferences.value
    draft.packages = { ...draft.packages, [id]: enabled }
    return saveNavigation(scope)
  }
  if (scope === 'site') {
    if (id && !siteLayoutGroups.value.some(g => g.items.some(item => item.id === id))) return
    if (type === 'pin') {
      if (id === 'dashboard') return
      const pins = siteNavDefaults.value.pins
      siteNavDefaults.value.pins = pins.includes(id) ? pins.filter(item => item !== id) : [...pins, id]
    } else if (type === 'hide') {
      if (NON_HIDEABLE_NAV_ITEMS.has(id)) return
      const hidden = siteNavDefaults.value.hidden
      const next = hidden.includes(id) ? hidden.filter(item => item !== id) : [...hidden, id]
      siteNavDefaults.value.hidden = next
      if (next.includes(id)) siteNavDefaults.value.pins = siteNavDefaults.value.pins.filter(item => item !== id)
    } else if (type === 'fold' && group?.title) {
      const current = siteNavDefaults.value.folds[group.id] ?? group.folded ?? false
      siteNavDefaults.value.folds[group.id] = !current
    } else if (type === 'restore') {
      siteNavDefaults.value = defaultSiteNavigation()
    }
    return saveNavigation('site')
  }
  if (type === 'pin') return togglePin(id)
  if (type === 'hide') return toggleHide(id)
  if (type === 'fold' && group) return toggleGroup(group)
  if (type === 'import') return importNavigation()
  if (type === 'restore') {
    Object.assign(preferences.value, defaultSiteNavigation(), { customPins: false, customHidden: false, customFolds: false, packages: undefined })
  } else if (type === 'inherit' && id === 'packages') {
    preferences.value.packages = undefined
  } else if (type === 'inherit' && id === 'pins') {
    Object.assign(preferences.value, { pins: [], customPins: false })
  } else if (type === 'inherit' && id === 'hidden') {
    Object.assign(preferences.value, { hidden: [], customHidden: false })
  } else if (type === 'inherit' && id === 'folds') {
    Object.assign(preferences.value, { folds: {}, customFolds: false })
  }
  return saveNavigation('personal')
}

const hintId = computed(() => adminSession.sitePreset + '/' + route.value)
const hint = ref('')
watch([hintId, preferenceKey, () => preferences.value.paused], () => {
  const { paused, seen } = preferences.value
  hint.value = ''
  if (!adminSession.signedIn || paused || seen.includes(hintId.value) || !permittedRouteIds.value.has(route.value)) return
  if (pageHint(adminSession.sitePreset, route.value)) {
    hint.value = hintId.value
    seen.push(hintId.value)
  }
}, { immediate: true })

function pauseGuide() {
  preferences.value.paused = true
  showGuide.value = false
}

function openGuide() {
  if (connection.value) return
  catalogView.value?.cancelPendingEditor()
  hint.value = ''
  preferences.value.paused = false
  showGuide.value = true
}

watch([() => adminSession.signedIn, permittedRouteIds, route], ([signedIn, ids]) => {
  if (signedIn && ids.size && !ids.has(route.value)) {
    const first = allowedGroups.value[0]?.items[0]
    if (first) navigate(first.route || first.id, first.tab ? { tab: first.tab } : undefined)
  }
}, { immediate: true })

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
  if (adminSession.signedIn && !permittedRouteIds.value.has(next)) {
    showToast(tr('当前账号无权访问此页面'), 'warn')
    return
  }
  mobileRailOpen.value = false
  if (trialRequested.value) {
    trialRequested.value = false
    if (next === 'dashboard' && !context && route.value === 'dashboard') {
      window.scrollTo({ top: 0 })
      return
    }
  }
  if (showGuide.value) {
    showGuide.value = false
    if (next === route.value && !context) return
  }
  window.location.hash = routeHash(next, context)
  currentHash.value = window.location.hash
  window.scrollTo({ top: 0 })
}

function drilldownAnalytics(filter) {
  navigate('analytics', filter)
}

function inspectTrace(requestId, context, backFilter) {
  if (backFilter && permittedRouteIds.value.has('observability')) {
    // Keep only supported return filters, scoped to this one trace and signed-in user.
    const page = route.value
    const filters = readContext(routeHash(page, backFilter))
    traceOrigin.value = { page, filters, destination: routeHash('observability', { ...context, requestId }) }
  }
  navigate('observability', { ...context, requestId })
}

function showToast(text, kind = 'ok') {
  toast.value = { text, kind }
  clearTimeout(toastTimer)
  toastTimer = setTimeout(() => { toast.value = null }, 3200)
}

function clearGateSecrets() {
  authError.value = recovery.value = ''
  loginForm.password = ''
  changePwdForm.newPassword = changePwdForm.confirmPassword = ''
  bootstrapForm.bootstrapToken = bootstrapForm.password = ''
  tokenForm.catalogToken = tokenForm.accountsToken = ''
  ldapForm.password = ''
  showLdapForm.value = false
  forcePasswordChange.value = false
}

function resumeLogin(reason) {
  clearGateSecrets()
  gateTab.value = 'login'
  recovery.value = reason
}

function rejectedWrite(error) {
  return error.httpStatus === 200 && error.status >= 400 && error.status < 500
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
      recovery.value = ''
      forcePasswordChange.value = true
      changePwdForm.newPassword = ''
      changePwdForm.confirmPassword = ''
      return
    }
    if (!res?.sessionToken) throw new Error(tr('登录未返回会话令牌'))
    if (!await setAdminTokens('', res.sessionToken)) return
    loginForm.password = ''
    forcePasswordChange.value = false
    showToast(tr('欢迎回来，{0}', adminSession.login || loginForm.login))
  } catch (e) {
    authError.value = e.message || tr('登录失败')
  } finally {
    authBusy.value = false
  }
}

async function submitChangePassword() {
  if (authBusy.value) return
  authError.value = ''
  if (newIssue.value || confirmationIssue.value) return
  authBusy.value = true
  let changed = false
  try {
    await controlApi.changeOperatorPassword(loginForm.login.trim(), loginForm.password, changePwdForm.newPassword)
    changed = true
    const res = await controlApi.loginOperator(loginForm.login.trim(), changePwdForm.newPassword)
    if (!res?.sessionToken || !await setAdminTokens('', res.sessionToken)) return resumeLogin('changed')
    clearGateSecrets()
    showToast(tr('密码已更新并进入运营控制台'))
  } catch (e) {
    if (changed || !rejectedWrite(e)) resumeLogin(changed ? 'changed' : 'changing')
    else authError.value = e.message || tr('修改密码失败')
  } finally {
    authBusy.value = false
  }
}

async function submitBootstrap() {
  if (authBusy.value) return
  authError.value = ''
  if (!bootstrapForm.bootstrapToken.trim()) { authError.value = tr('请填写启动引导令牌'); return }
  if (adminIssue.value) return
  authBusy.value = true
  const login = bootstrapForm.login.trim() || 'admin'
  loginForm.login = login
  let created = false
  try {
    adminSession.mode = 'live'
    localStorage.setItem('llm_control_mode', 'live')
    const res = await controlApi.bootstrapOperator(bootstrapForm.bootstrapToken.trim(), {
      login,
      password: bootstrapForm.password,
    })
    if (!res?.userId) return resumeLogin('unknown')
    created = true
    const password = bootstrapForm.password
    clearGateSecrets()
    const loginRes = await controlApi.loginOperator(login, password)
    gateTab.value = 'login'
    if (loginRes?.passwordChangeRequired) {
      loginForm.password = password
      forcePasswordChange.value = true
      return
    }
    if (!loginRes?.sessionToken || !await setAdminTokens('', loginRes.sessionToken)) return resumeLogin('created')
    showToast(tr('已初始化首个管理员 {0} 并登录', login))
  } catch (e) {
    if (created) resumeLogin('created')
    else if (!rejectedWrite(e)) resumeLogin('unknown')
    else if (e.status === 409) resumeLogin('existing')
    else authError.value = e.message || tr('初始化引导失败')
  } finally {
    authBusy.value = false
  }
}

async function enterLiveTokens() {
  if (authBusy.value) return
  authError.value = ''
  if (!tokenForm.catalogToken.trim() && !tokenForm.accountsToken.trim()) {
    authError.value = tr('请至少填写一枚会话令牌')
    return
  }
  authBusy.value = true
  try {
    adminSession.mode = 'live'
    localStorage.setItem('llm_control_mode', 'live')
    if (!await setAdminTokens(tokenForm.catalogToken, tokenForm.accountsToken)) return
    tokenForm.catalogToken = ''
    tokenForm.accountsToken = ''
    showToast(tr('已接入实时运营后台'))
  } catch (e) {
    authError.value = e.message || tr('令牌校验失败')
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
    showToast(tr('演示模式：已模拟通过 {0} 登录运营控制台', provider.name))
    return
  }
  authBusy.value = true
  try {
    adminSession.mode = 'live'
    localStorage.setItem('llm_control_mode', 'live')
    const redirectUri = `${window.location.origin}${window.location.pathname}`
    const res = await controlApi.startExternalLogin(provider.kind, provider.id, redirectUri)
    if (!res?.authorizationUrl) throw new Error(tr('服务端未返回企业登录跳转地址'))
    sessionStorage.setItem(STORAGE_SSO_PENDING, JSON.stringify({
      providerId: provider.id,
      kind: provider.kind,
      name: provider.name,
    }))
    window.location.assign(res.authorizationUrl)
  } catch (e) {
    authError.value = e.message || tr('发起企业统一登录失败')
    authBusy.value = false
  }
}

async function submitAdminLdapLogin() {
  if (authBusy.value) return
  authError.value = ''
  if (!ldapForm.providerId || !ldapForm.username.trim() || !ldapForm.password) {
    authError.value = tr('请选择 LDAP 目录并输入域账号与密码')
    return
  }
  if (demoEnabled && adminSession.mode === 'demo') {
    await setAdminMode('demo')
    ldapForm.password = ''
    showLdapForm.value = false
    showToast(tr('演示模式：已模拟通过 LDAP 账号 {0} 登录', ldapForm.username.trim()))
    return
  }
  authBusy.value = true
  try {
    adminSession.mode = 'live'
    localStorage.setItem('llm_control_mode', 'live')
    const res = await controlApi.loginLdap(ldapForm.providerId, ldapForm.username.trim(), ldapForm.password)
    if (!res?.sessionToken) throw new Error(tr('LDAP 登录未返回会话令牌'))
    await setAdminTokens('', res.sessionToken)
    ldapForm.password = ''
    showLdapForm.value = false
    showToast(tr('LDAP 登录成功，欢迎 {0}', adminSession.login || ldapForm.username))
  } catch (e) {
    authError.value = e.message || tr('LDAP 登录失败')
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
    authError.value = cb.errorDescription || tr('企业登录已取消或拒绝（{0}）', cb.error)
    return true
  }
  if (!pending?.providerId) {
    adminSession.signedIn = false
    authError.value = tr('登录回调上下文已失效，请在同一浏览器窗口重新发起企业登录。')
    return true
  }
  authBusy.value = true
  authError.value = ''
  try {
    const res = await controlApi.completeExternalLogin(pending.kind || 'oidc', pending.providerId, cb.state, cb.code)
    if (!res?.sessionToken) throw new Error(tr('回调未返回运营会话令牌'))
    await setAdminTokens('', res.sessionToken)
    showToast(tr('已通过 {0} 登录运营控制台', pending.name || pending.providerId))
  } catch (e) {
    adminSession.signedIn = false
    authError.value = e.message || tr('企业统一登录回调校验失败')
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
    showToast(e.message || tr('刷新 MQ 健康状态失败'), 'warn')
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
  mobileRailOpen.value = false
  try { await setAdminMode(mode) } catch (e) { showToast(e.message, 'warn'); return }
  if (adminSession.mode !== mode) return
  controlApi.getPublicSiteSettings().catch(() => {})
  showToast(demoEnabled && adminSession.mode === 'demo' ? tr('已切换至本地演示模式') : tr('已切换至实时后端模式'), 'info')
}

async function signOut() {
  stopMqPolling()
  try { await logoutAdmin() } catch (e) { showToast(e.message, 'warn'); return }
  forcePasswordChange.value = false
  showToast(tr('已退出登录并注销服务端会话'), 'info')
}

function onHashChange() {
  closeRail()
  currentHash.value = window.location.hash
}

async function leaveMobile(event) {
  // The topbar toggle stays mounted at both widths. Only restore focus if
  // the focused drawer or the separate desktop search trigger disappears.
  const hiddenMenu = event.matches
    ? mobileRailOpen.value
    : document.activeElement?.closest('.feature-entry, #ops-rail')
  narrow.value = !event.matches
  if (event.matches) closeRail()
  if (!hiddenMenu) return
  await nextTick()
  railToggle.value?.ref?.focus({ preventScroll: true })
}

onMounted(async () => {
  watch(() => adminSession.signedIn && !trying.value, (active, _, cleanup) => {
    if (!active) return
    window.addEventListener('keydown', featureKeydown)
    cleanup(() => window.removeEventListener('keydown', featureKeydown))
  }, { immediate: true })
  desktop?.addEventListener('change', leaveMobile)
  window.addEventListener('hashchange', onHashChange)
  const handledCallback = !staticDemo && await handleExternalAuthCallbackIfPresent()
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
  desktop?.removeEventListener('change', leaveMobile)
  stopMqPolling()
  clearTimeout(toastTimer)
  window.removeEventListener('hashchange', onHashChange)
})
</script>

<template>
  <ElConfigProvider :locale="elLocale">
  <div v-if="!adminSession.signedIn" class="gate-screen">
    <div class="card gate-card">
      <div class="u-row u-gap-4 u-mb-5">
        <div class="rail-logo">
          <img :src="siteLogo" alt="" class="rail-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
        </div>
        <div>
          <h1 class="u-m-0 u-size-18 u-semibold u-tight">{{ siteBrand.siteName }} Control</h1>
          <div class="u-caption">{{ siteBrand.siteSubtitle || tr('运营后台') }}</div>
        </div>
        <LanguageSwitch class="gate-language" />
      </div>

      <div class="tabs u-mb-4 u-width-full">
        <button type="button" class="tab-btn u-grow" :class="{ active: gateTab === 'login' }" :disabled="authBusy" @click="selectGateTab('login')">{{ tr('账号登录') }}</button>
        <button type="button" class="tab-btn u-grow" :class="{ active: gateTab === 'bootstrap' }" :disabled="authBusy" @click="selectGateTab('bootstrap')">{{ tr('首次初始化') }}</button>
        <button type="button" class="tab-btn u-grow" :class="{ active: gateTab === 'token' }" :disabled="authBusy" @click="selectGateTab('token')">{{ tr('会话令牌') }}</button>
      </div>

      <!-- Tab 1: Named Operator Login + Forced Password Change -->
      <form v-if="gateTab === 'login' && !forcePasswordChange" class="form-stack" @submit.prevent="submitOperatorLogin">
        <ElAlert v-if="recoveryMessage" type="warning" :closable="false" show-icon role="status" :data-recovery="recovery">{{ recoveryMessage }}</ElAlert>
        <ElAlert v-else type="info" :closable="false" show-icon>
          {{ tr('使用运维账号登录。刚安装好站点，请先选择「首次初始化」。') }}
        </ElAlert>
        <div class="field">
          <label for="op-login">{{ tr('运维账号') }}</label>
          <ElInput id="op-login" v-model="loginForm.login" autocomplete="username" :readonly="authBusy" :placeholder="tr('输入运维用户名')" required />
        </div>
        <div class="field">
          <label for="op-pwd">{{ tr('密码') }}</label>
          <ElInput id="op-pwd" v-model="loginForm.password" type="password" show-password autocomplete="current-password" :readonly="authBusy" required />
        </div>
        <ElAlert v-if="authError" type="error" :closable="false" show-icon role="alert">{{ authError }}</ElAlert>
        <div class="u-flex u-gap-3 u-mt-2" :style="{ justifyContent: demoEnabled ? 'space-between' : 'flex-end' }">
          <ElButton v-if="demoEnabled" class="btn" native-type="button" :disabled="authBusy" @click="switchMode('demo')">{{ tr('进入本地演示') }}</ElButton>
          <ElButton type="primary" class="btn btn-primary" native-type="submit" :disabled="authBusy">{{ authBusy ? tr('登录中…') : tr('登录控制台') }}</ElButton>
        </div>

        <template v-if="ssoProviders.length || ldapProviders.length">
          <div class="sso-divider"><span>{{ tr('或使用企业统一身份登录') }}</span></div>
          <div v-if="ssoProviders.length" class="sso-btn-list">
            <ElButton
              v-for="p in ssoProviders"
              :key="p.id"
              native-type="button"
              class="btn sso-btn"
              :disabled="authBusy"
              @click="startAdminExternalLogin(p)"
            >
              <QrCode v-if="p.kind === 'oauth2'" :size="15" />
              <KeyRound v-else :size="15" />
              <span>{{ p.name }}</span>
              <ElTag type="info" effect="light" size="small">{{ formatIdentityPreset(p.kind, p.preset) }}</ElTag>
            </ElButton>
          </div>

          <div v-if="ldapProviders.length" class="ldap-panel">
            <ElButton size="small" text
              native-type="button"
              class="btn btn-ghost btn-sm u-width-full u-center"
              :aria-expanded="showLdapForm" aria-controls="ldap-fields" @click="showLdapForm = !showLdapForm"
            >
              {{ showLdapForm ? tr('收起 LDAP 域账号登录') : tr('使用 LDAP / AD 域账号登录') }}
            </ElButton>
            <div v-if="showLdapForm" id="ldap-fields" class="ldap-fields">
              <div v-if="ldapProviders.length > 1" class="field">
                <label>{{ tr('选择 LDAP 目录') }}</label>
                <ElSelect v-model="ldapForm.providerId" popper-class="zw-select-popper" :aria-label="tr('选择 LDAP 目录')" :disabled="authBusy">
                  <ElOption v-for="lp in ldapProviders" :key="lp.id" :value="lp.id" :label="lp.name" />
                </ElSelect>
              </div>
              <div class="field">
                <label>{{ tr('域账号用户名') }}</label>
                <ElInput v-model="ldapForm.username" autocomplete="username" placeholder="uid / sAMAccountName / UPN" />
              </div>
              <div class="field">
                <label>{{ tr('域账号密码') }}</label>
                <ElInput v-model="ldapForm.password" type="password" show-password autocomplete="current-password" />
              </div>
              <ElButton class="btn btn-soft" native-type="button" :disabled="authBusy" @click="submitAdminLdapLogin">
                {{ authBusy ? tr('校验中…') : tr('LDAP 域账号登录') }}
              </ElButton>
            </div>
          </div>
        </template>
      </form>

      <form v-else-if="gateTab === 'login' && forcePasswordChange" class="form-stack" @submit.prevent="submitChangePassword">
        <ElAlert type="warning" :closable="false" show-icon>
          {{ tr('账号') }} <strong class="mono">{{ loginForm.login }}</strong> {{ tr('首次登录须先修改初始密码（至少 12 个字符）。') }}
        </ElAlert>
        <div class="field">
          <label for="new-password">{{ tr('新密码') }}</label>
          <ElInput id="new-password" v-model="changePwdForm.newPassword" type="password" show-password autocomplete="new-password" :readonly="authBusy"
            :aria-invalid="Boolean(changePwdForm.newPassword && newIssue)" aria-describedby="new-issue" required />
          <span class="field-focus-tip">{{ tr('至少 12 个字符，且不能与初始密码相同') }}</span>
          <span id="new-issue" class="password-issue" aria-live="polite">{{ changePwdForm.newPassword && newIssue }}</span>
        </div>
        <div class="field">
          <label for="confirm-password">{{ tr('确认新密码') }}</label>
          <ElInput id="confirm-password" v-model="changePwdForm.confirmPassword" type="password" show-password autocomplete="new-password" :readonly="authBusy"
            :aria-invalid="Boolean(changePwdForm.confirmPassword && confirmationIssue)" aria-describedby="confirm-issue" required />
          <span id="confirm-issue" class="password-issue" aria-live="polite">{{ changePwdForm.confirmPassword && confirmationIssue }}</span>
        </div>
        <ElAlert v-if="authError" type="error" :closable="false" show-icon role="alert">{{ authError }}</ElAlert>
        <div class="u-flex u-between u-gap-3">
          <ElButton class="btn" native-type="button" :disabled="authBusy" @click="clearGateSecrets">{{ tr('返回登录') }}</ElButton>
          <ElButton type="primary" class="btn btn-primary" native-type="submit" :disabled="authBusy || !!newIssue || !!confirmationIssue">{{ authBusy ? tr('提交中…') : tr('修改密码并登录') }}</ElButton>
        </div>
      </form>

      <!-- Tab 2: First-Time Bootstrap -->
      <form v-else-if="gateTab === 'bootstrap'" class="form-stack" @submit.prevent="submitBootstrap">
        <ElAlert type="info" :closable="false" show-icon>
          {{ tr('创建首个管理员并登录。首次点击「去门户」时可设置独立密码。') }}
        </ElAlert>
        <div class="field">
          <label for="bootstrap-token">{{ tr('启动引导令牌') }}</label>
          <ElInput id="bootstrap-token" v-model="bootstrapForm.bootstrapToken" class="mono" type="password" show-password autocomplete="off" :readonly="authBusy" required />
          <span class="field-focus-tip">{{ tr('取自后端环境变量 CONTROL_ACCOUNTS_ADMIN_TOKEN') }}</span>
        </div>
        <div class="field">
          <label for="bootstrap-login">{{ tr('初始运维用户名') }}</label>
          <ElInput id="bootstrap-login" v-model="bootstrapForm.login" class="mono" autocomplete="username" :placeholder="tr('如：{0}', 'admin')" :readonly="authBusy" />
        </div>
        <div class="field">
          <label for="bootstrap-password">{{ tr('运维控制台密码') }}</label>
          <ElInput id="bootstrap-password" v-model="bootstrapForm.password" type="password" show-password autocomplete="new-password" :readonly="authBusy"
            :aria-invalid="Boolean(bootstrapForm.password && adminIssue)" aria-describedby="admin-issue" required />
          <span class="field-focus-tip">{{ tr('至少 12 个字符') }}</span>
          <span id="admin-issue" class="password-issue" aria-live="polite">{{ bootstrapForm.password && adminIssue }}</span>
        </div>
        <ElAlert v-if="authError" type="error" :closable="false" show-icon role="alert">{{ authError }}</ElAlert>
        <div class="u-flex u-gap-3" :style="{ justifyContent: demoEnabled ? 'space-between' : 'flex-end' }">
          <ElButton v-if="demoEnabled" class="btn" native-type="button" :disabled="authBusy" @click="switchMode('demo')">{{ tr('进入本地演示') }}</ElButton>
          <ElButton type="primary" class="btn btn-primary" native-type="submit" :disabled="authBusy || !!adminIssue">{{ authBusy ? tr('引导中…') : tr('完成初始化') }}</ElButton>
        </div>
      </form>

      <!-- Tab 3: Direct Session Token -->
      <form v-else class="form-stack" @submit.prevent="enterLiveTokens">
        <ElAlert type="info" :closable="false" show-icon>
          {{ tr('可直接粘贴已签发的个人会话令牌（') }}<code class="mono">lgo_…</code>{{ tr('），或测试环境双域令牌接入。') }}
        </ElAlert>
        <div class="field">
          <label for="tok-accounts">{{ tr('会话令牌') }}</label>
          <ElInput id="tok-accounts" v-model="tokenForm.accountsToken" class="mono" type="password" show-password autocomplete="off" :placeholder="tr('如：{0}', 'lgo_...')" />
        </div>
        <div class="field">
          <label for="tok-catalog">{{ tr('模型管理令牌') }}</label>
          <ElInput id="tok-catalog" v-model="tokenForm.catalogToken" class="mono" type="password" show-password autocomplete="off" :placeholder="tr('留空自动复用')" />
          <span class="field-focus-tip">{{ tr('可选，留空则自动复用上方会话令牌') }}</span>
        </div>
        <ElAlert v-if="authError" type="error" :closable="false" show-icon role="alert">{{ authError }}</ElAlert>
        <div class="u-flex u-gap-3" :style="{ justifyContent: demoEnabled ? 'space-between' : 'flex-end' }">
          <ElButton v-if="demoEnabled" class="btn" native-type="button" :disabled="authBusy" @click="switchMode('demo')">{{ tr('进入本地演示') }}</ElButton>
          <ElButton type="primary" class="btn btn-primary" native-type="submit" :disabled="authBusy">{{ authBusy ? tr('校验中…') : tr('接入控制台') }}</ElButton>
        </div>
      </form>
    </div>
  </div>

  <div v-else class="ops-shell" :class="{ 'rail-collapsed': sidebarCollapsed, 'onboarding-shell': onboardingShell }">
    <Transition name="scrim-fade">
      <div v-if="!onboardingShell && mobileRailOpen" class="mobile-scrim" @click="closeRail" />
    </Transition>
    <aside v-if="!onboardingShell" id="ops-rail" class="rail" :inert="narrow && !mobileRailOpen" :class="{ 'drawer-open': mobileRailOpen }"
      @keydown.esc.capture="dismissDrawer($event) && closeRail()">
      <div class="rail-head">
        <div class="rail-logo" aria-hidden="true">
          <img :src="siteLogo" alt="" class="rail-logo-img" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
        </div>
        <div v-if="!sidebarCollapsed" class="u-grow u-min-w-zero">
          <div class="rail-title">{{ siteBrand.siteName }}</div>
          <div class="rail-sub">{{ siteBrand.siteSubtitle || tr('运营后台') }}</div>
        </div>
        <ElButton size="small" text ref="railClose" class="btn btn-ghost btn-sm btn-icon mobile-only" native-type="button" :aria-label="tr('关闭导航')" @click="mobileRailOpen = false">
          <X :size="16" />
        </ElButton>
      </div>

      <ElButton v-if="!trying" class="mobile-only feature-entry" size="small" aria-haspopup="dialog" @click="openFeatures">
        <Search :size="14" aria-hidden="true" />{{ tr('全部功能') }}
      </ElButton>
      <nav class="rail-nav" :aria-label="tr('运营导航')">
        <div v-for="group in navGroups" :key="group.id" class="rail-group">
          <button v-if="group.title && !sidebarCollapsed" class="rail-group-title" type="button"
            :aria-expanded="!folded(group)" :aria-controls="'rail-group-' + group.id" @click="toggleGroup(group)">
            {{ group.title }}
            <ChevronDown :size="13" :class="{ folded: folded(group) }" />
          </button>
          <div v-if="sidebarCollapsed" class="rail-group-sep" />
          <div :id="'rail-group-' + group.id" class="rail-group-items">
            <button
              v-for="item in group.items"
              v-show="sidebarCollapsed || !folded(group)"
              :key="item.id"
              type="button"
              class="rail-item"
              :class="{ active: isNavActive(item) }"
              :aria-label="item.label"
              @click="navigateItem(item)"
            >
              <component :is="item.icon" :size="16" :stroke-width="1.75" aria-hidden="true" />
              <span v-if="!sidebarCollapsed">{{ item.label }}</span>
            </button>
          </div>
        </div>
      </nav>

      <div v-if="canSwitchPreset || (demoEnabled && !staticDemo)" class="rail-foot">
        <ElSelect
          v-if="canSwitchPreset"
          :model-value="currentSitePreset"
          size="small"
          class="rail-preset-select"
          popper-class="zw-select-popper"
          :aria-label="tr('经营场景')"
          :disabled="presetSwitching"
          @change="switchSitePreset"
        >
          <ElOption v-if="currentSitePreset === 'solo'" value="solo" :label="tr('个人自用')" disabled />
          <ElOption v-for="preset in sitePresetOptions" :key="preset.id" :value="preset.id" :label="preset.label" />
          <template #footer><div class="site-preset-note">{{ tr('切换后将更新全站默认导航。') }}</div></template>
        </ElSelect>
        <div v-if="demoEnabled && !staticDemo && !sidebarCollapsed" class="rail-mode" role="group" :aria-label="tr('数据源模式')">
          <button type="button" :class="{ active: adminSession.mode === 'demo' }" @click="switchMode('demo')">{{ tr('演示模式') }}</button>
          <button type="button" :class="{ active: adminSession.mode === 'live' }" @click="switchMode('live')">{{ tr('实时后端') }}</button>
        </div>
        <ElTooltip
          v-else-if="demoEnabled && !staticDemo"
          :content="tr('当前：{0}（点击切换）', adminSession.mode === 'demo' ? tr('演示模式') : tr('实时后端'))"
          :disabled="!tr('当前：{0}（点击切换）', adminSession.mode === 'demo' ? tr('演示模式') : tr('实时后端'))"
        >
          <ElButton size="small" text
            native-type="button"
            class="btn btn-sm btn-ghost rail-mode-mini"
            @click="switchMode(adminSession.mode === 'demo' ? 'live' : 'demo')"
          >
            {{ adminSession.mode === 'demo' ? tr('演示') : tr('实时') }}
          </ElButton>
        </ElTooltip>
      </div>
    </aside>

    <div class="workspace" :inert="mobileRailOpen">
      <header class="ops-topbar">
        <div class="topbar-status">
          <div v-if="onboardingShell" class="topbar-brand">
            <img :src="siteLogo" alt="" class="topbar-brand-logo" :class="{ custom: siteLogo !== defaultSiteIcon }" @error="logoLoadFailed = true" />
            <span class="topbar-brand-name">{{ siteBrand.siteName }}</span>
          </div>
          <template v-else>
            <ElButton size="small" text ref="railToggle"
              native-type="button"
              class="btn btn-ghost btn-sm btn-icon rail-toggle"
              :class="narrow ? 'mobile-only' : 'desktop-only'"
              :aria-label="narrow ? tr('打开导航菜单') : sidebarCollapsed ? tr('展开左侧导航栏') : tr('收起左侧导航栏')"
              :aria-expanded="narrow ? mobileRailOpen : !sidebarCollapsed" aria-controls="ops-rail"
              @click="narrow ? mobileRailOpen = true : toggleSidebar()"
            >
              <Menu v-if="narrow" :size="17" :stroke-width="1.8" />
              <PanelLeftOpen v-else-if="sidebarCollapsed" :size="16" :stroke-width="1.8" />
              <PanelLeftClose v-else :size="16" :stroke-width="1.8" />
            </ElButton>
            <ElButton v-if="!trying" class="desktop-only feature-entry" size="small" aria-haspopup="dialog"
              aria-keyshortcuts="Control+K Meta+K" :aria-label="tr('全部功能')" @click="openFeatures">
              <Search :size="14" aria-hidden="true" /><span>{{ tr('全部功能') }}</span><kbd>{{ shortcutHint }}</kbd>
            </ElButton>
          </template>
          <template v-if="demoEnabled">
            <span class="status-dot" :class="adminSession.mode === 'demo' ? 'dot-amber' : 'dot-green'" />
            <span class="status-label">
              {{ staticDemo ? tr('在线演示') : adminSession.mode === 'demo' ? tr('本地演示环境') : tr('实时后端') }}
            </span>
            <div v-if="onboardingShell && !staticDemo" class="topbar-mode" role="group" :aria-label="tr('数据源模式')">
              <button type="button" :class="{ active: adminSession.mode === 'demo' }" @click="switchMode('demo')">{{ tr('演示模式') }}</button>
              <button type="button" :class="{ active: adminSession.mode === 'live' }" @click="switchMode('live')">{{ tr('实时后端') }}</button>
            </div>
          </template>
        </div>
        <div class="topbar-right">
          <LanguageSwitch />
          <a id="operator-help" class="btn btn-ghost btn-sm btn-icon" target="_blank" rel="noopener noreferrer"
            :href="operatorGuide(locale, adminSession.sitePreset)"
            :aria-label="tr('使用手册')">
            <BookOpen :size="16" aria-hidden="true" />
          </a>
          <span class="topbar-env mono desktop-only">{{ adminSession.timeZone }}</span>
          <template v-if="adminSession.mode === 'live'">
            <div class="topbar-user">
              <OperatorAccountMenu :key="adminSession.userId">
                <span class="topbar-avatar">{{ (adminSession.login || 'A').slice(0, 1).toUpperCase() }}</span>
                <ElTooltip :content="permissionTip" :disabled="!permissionTip" placement="bottom-end">
                  <span class="topbar-login" :tabindex="permissionTip ? 0 : undefined">{{ adminSession.login || 'admin' }}</span>
                </ElTooltip>
              </OperatorAccountMenu>
              <ElTooltip v-if="!staticDemo" :content="tr('退出登录并注销服务端会话')" :disabled="!tr('退出登录并注销服务端会话')">
                <ElButton size="small" text
                  class="btn btn-ghost btn-sm btn-icon"
                  native-type="button"
                  :aria-label="tr('退出登录')"
                  @click="signOut"
                >
                  <LogOut :size="14" :stroke-width="1.8" />
                </ElButton>
              </ElTooltip>
            </div>
          </template>
          <span v-else class="topbar-env mono desktop-only">· {{ tr('控制平面') }}</span>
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
          <button v-if="permittedRouteIds.has('alerts')" type="button" class="mq-banner-link" @click="navigate('alerts')">{{ tr('查看告警') }}</button>
          <button v-if="permittedRouteIds.has('cluster')" type="button" class="mq-banner-link" @click="navigate('cluster')">{{ tr('节点监控') }}</button>
          <button
            v-if="adminSession.mode === 'live'"
            type="button"
            class="mq-banner-link"
            :disabled="mqRefreshing"
            :aria-label="tr('刷新 MQ 健康状态')"
            @click="manualRefreshMqStatus"
          >
            <RefreshCw :size="12" :class="{ spin: mqRefreshing }" />
          </button>
        </div>
      </div>

      <main v-if="permittedRouteIds.has(route)" class="ops-content" :class="{ 'ops-content-fluid': route === 'observability', 'ops-content-onboarding': onboardingShell }">
        <ElButton size="small" v-if="tracePage" class="btn btn-sm trace-return"
          native-type="button" @click="navigate(traceOrigin.page, traceOrigin.filters)">
          <ArrowLeft :size="14" />{{ tr('返回{0}', tracePage.label) }}
        </ElButton>
        <div v-if="!trying && hint === hintId" class="next-step">
          <span>{{ pageHint(adminSession.sitePreset, route) }}</span>
          <button type="button" class="link-btn" @click="openGuide">{{ tr('查看指引') }}</button>
          <ElButton size="small" text native-type="button" class="btn btn-ghost btn-icon btn-sm" :aria-label="tr('跳过本提示')" @click="hint = ''"><X :size="14" /></ElButton>
        </div>
        <Transition :key="`${adminSession.mode}:${adminSession.userId}:${route}`" name="page-fade" mode="out-in" @after-enter="focusDestination">
          <FirstConnection v-if="trying" key="first-model" @choosing="trialRequested = true" @finish="finishTrial" @toast="showToast" />
          <DashboardView v-else-if="route === 'dashboard'" key="dashboard" :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast"
            :public-model="selectedUpstream ? guideTarget.publicModel : ''"
            :can-continue-setup="canContinueSetup"
            @trial="trialRequested = true">
            <div v-if="canContinueSetup" class="card recent-trial">
              <span v-if="lastTrial">{{ tr('已试通 {0} · {1}', lastTrial.provider, lastTrial.model) }}</span>
              <span v-else>{{ tr('已选择 {0} · {1}', guideTarget.providerId, guideTarget.upstreamModel) }}</span>
              <ElTag v-if="lastTrial?.costStatus === 'missing_price'" type="warning" effect="light" size="small">{{ tr('成本待补') }}</ElTag>
              <ElButton size="small" native-type="button" class="btn btn-sm btn-primary" data-guide="connect"
                @click="openQuickConnect(guideTarget)">{{ guideTarget.publicModel ? tr('继续交付') : guideTarget.endpointId ? tr('继续准备发布') : tr('继续接入') }}</ElButton>
              <ElButton size="small" text native-type="button" class="btn btn-sm btn-icon btn-ghost" :aria-label="tr('关闭')" @click="selectionDismissed = true"><X :size="14" /></ElButton>
            </div>
            <OperatorGuide v-else-if="!preferences.paused && !showGuide && !focusedPreset(adminSession.sitePreset)"
              :target="guideTarget" :team="guideTeam" @update:target="selectGuideTarget" @team="rememberGuideTeam"
              @navigate="navigate" @pause="pauseGuide" @connect="openQuickConnect" />
          </DashboardView>
          <AnalyticsView v-else-if="route === 'analytics'" key="analytics" :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <CostAnalyticsView v-else-if="route === 'cost'" key="cost" :initial-filter="routeContext" @navigate="navigate" @drilldown-analytics="drilldownAnalytics" @toast="showToast" />
          <ClusterMonitorView v-else-if="route === 'cluster'" key="cluster" @navigate="navigate" @toast="showToast" />
          <AlertsView v-else-if="route === 'alerts'" key="alerts" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <CatalogView v-else-if="route === 'catalog'" ref="catalogView" key="catalog" :initial-filter="routeContext"
            @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" @connect="openQuickConnect" />
          <RoutingPolicyView v-else-if="route === 'routing'" key="routing" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <ConcurrencyView v-else-if="route === 'concurrency'" key="concurrency" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <OutboundPolicyView v-else-if="route === 'outbound'" key="outbound" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <PlaygroundOpsView v-else-if="route === 'playground'" key="playground" :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <AccountsView v-else-if="route === 'accounts'" key="accounts" :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <PricingView v-else-if="route === 'pricing'" key="pricing" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <BillingOpsView v-else-if="route === 'billing'" :key="['billing', adminSession.mode, adminSession.userId, hasPerm('finance'), hasPerm('audit'), hasPerm('operations')].join('/')"
            :initial-filter="routeContext" @inspect-trace="inspectTrace" @navigate="navigate" @toast="showToast" />
          <OperationsGrowthView v-else-if="route === 'growth'" key="growth" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <ObservabilityView v-else-if="route === 'observability'" :key="'observability-' + traceSearch" :initial-filter="routeContext" @navigate="navigate" @toast="showToast" />
          <IdentityDirectoryView v-else-if="route === 'identity'" key="identity" :initial-filter="routeContext" @toast="showToast" />
          <PlatformSettingsView v-else-if="route === 'settings'" key="settings" :initial-filter="routeContext"
            :nav-groups="layoutGroups" :nav-preferences="preferences" :site-nav-defaults="siteNavDefaults"
            :site-nav-groups="siteLayoutGroups" :nav-sync="navSync" :legacy-navigation="legacy"
            @toast="showToast" @navigate="navigate" @nav-action="handleNavAction" />
          <StorageOpsView v-else-if="route === 'storage'" key="storage" :initial-filter="routeContext" @toast="showToast" />
        </Transition>
      </main>
      <div v-else class="ops-content">{{ tr('当前账号无权访问此页面') }}</div>
    </div>

    <EditorDialog ref="presetDialog" class="modal" aria-labelledby="preset-title" @cancel="!presetSwitching && clearPresetChange()">
      <div v-if="proposedPreset" class="modal-inner">
        <div class="modal-header">
          <h3 id="preset-title">{{ tr('更改全站经营场景') }}</h3>
          <ElButton class="btn btn-ghost btn-icon btn-sm" :aria-label="tr('关闭')" :disabled="presetSwitching" @click="clearPresetChange"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <p>{{ sitePresetChange(adminSession.sitePreset, proposedPreset) }}</p>
          <p class="sub">{{ tr('只有企业内部自建场景可新建内部部门。既有团队的结算方式不变。') }}</p>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" :disabled="presetSwitching" @click="clearPresetChange">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" :disabled="presetSwitching" @click="applySitePreset">{{ tr('确认切换') }}</ElButton>
        </div>
      </div>
    </EditorDialog>
    <AllFeatures v-if="featuresOpen" ref="features" :groups="layoutGroups" :preferences="preferences"
      :site-defaults="siteNavDefaults" :preset="adminSession.sitePreset"
      :sync-state="adminSession.mode === 'live' ? navSync : null"
      :can-configure="permittedItemIds.has('settings.navigation')" :can-trace="permittedRouteIds.has('observability')"
      :traces="demoEnabled && adminSession.mode === 'demo' ? adminSession.demo?.traces : undefined"
      @pin="togglePin" @hide="toggleHide" @fold="toggleGroup"
      @restore="handleNavAction({ scope: 'personal', type: 'restore' })" @close="closeFeatures" />
    <OperatorGuide v-if="showGuide" modal :target="guideTarget" :team="guideTeam"
      @update:target="selectGuideTarget" @team="rememberGuideTeam" @navigate="navigate" @pause="pauseGuide" @close="showGuide = false"
      @refresh="catalogView?.loadAll()" />
    <QuickConnectDialog v-if="connection && hasPerm('catalog')" :initial-target="connection.target || guideTarget"
      :start-delivery="!!connection.target" :initial-section="connection.initialSection"
      @target="selectGuideTarget" @navigate="navigate" @close="closeQuickConnect" />
    <Transition name="toast-pop">
      <div v-if="toast" class="toast" :class="`toast-${toast.kind}`" role="status" aria-live="polite">
        {{ toast.text }}
      </div>
    </Transition>
  </div>
  </ElConfigProvider>
</template>

<style scoped>
.trace-return { margin-bottom: var(--space-3); }
.topbar-status .el-button + .el-button, .gate-card .el-button + .el-button { margin-left: 0; }
.feature-entry { color: var(--text-secondary); border-color: var(--border); }
.feature-entry kbd { font: var(--font-size-12) var(--font-sans); color: var(--text-muted); margin-left: var(--space-2); }
@media (min-width: 901px) and (width < 1200px) {
  .feature-entry :deep(span > span) { display: none; }
}
.gate-screen {
  min-height: 100vh;
  display: grid;
  place-items: center;
  padding: var(--space-6);
  background: radial-gradient(circle at 20% 10%, var(--accent-soft), transparent 45%), var(--bg);
}
.gate-card {
  width: min(510px, 100%);
  min-width: 0;
  overflow-wrap: anywhere;
  padding: var(--space-6);
}
.gate-card :deep(.gate-language) { margin-inline-start: auto; }
.password-issue { font-size: var(--font-size-12); color: var(--danger); }
.password-issue:empty { display: none; }
.sso-divider {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  font-size: var(--font-size-12);
  color: var(--text-muted);
  margin-top: var(--space-2);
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
  gap: var(--space-3);
}
.sso-btn {
  width: 100%;
  justify-content: center;
}
.ldap-panel {
  border-top: 1px solid var(--border-subtle);
  padding-top: var(--space-3);
}
.ldap-fields {
  margin-top: var(--space-3);
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  padding: var(--space-4);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border);
}

.mq-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  padding: var(--space-3) var(--space-6);
  font-size: var(--font-size-12);
  border-bottom: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}
.mq-banner-info {
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  border-bottom-color: color-mix(in srgb, var(--accent) 24%, transparent);
}
.mq-banner-warn {
  background: var(--warn-soft);
  color: var(--warn);
  border-bottom-color: color-mix(in srgb, var(--warn) 24%, transparent);
}
.mq-banner-danger {
  background: var(--danger-soft);
  color: var(--danger);
  border-bottom-color: color-mix(in srgb, var(--danger) 40%, transparent);
}
.mq-banner-main {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  min-width: 0;
  flex-wrap: wrap;
}
.mq-banner-icon { flex-shrink: 0; }
.mq-banner-title { font-weight: var(--weight-semibold); white-space: nowrap; }
.mq-banner-detail { opacity: 0.92; }
.mq-banner-actions {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
  flex-shrink: 0;
}
.mq-banner-link {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  padding: 0;
  border: 0;
  background: transparent;
  color: inherit;
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  text-decoration: underline;
  text-underline-offset: 2px;
  cursor: pointer;
}
.mq-banner-link:disabled { opacity: 0.5; cursor: not-allowed; }

.ops-shell {
  min-height: 100vh;
  display: grid;
  grid-template-columns: 236px minmax(0, 1fr);
  transition: grid-template-columns var(--dur-fast) var(--ease-out-expo);
}
.ops-shell.rail-collapsed {
  grid-template-columns: 64px minmax(0, 1fr);
}
.ops-shell.onboarding-shell {
  grid-template-columns: minmax(0, 1fr);
  background: radial-gradient(circle at 50% 0%, var(--accent-soft), transparent 52%), var(--bg);
}
.topbar-brand {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
  padding-right: var(--space-3);
  margin-right: var(--space-2);
  border-right: 1px solid var(--border);
}
.topbar-brand-logo {
  width: 24px;
  height: 24px;
  object-fit: contain;
  display: block;
}
.topbar-brand-logo.custom {
  border-radius: var(--radius-sm);
  object-fit: cover;
}
.topbar-brand-name {
  font-size: var(--font-size-14);
  font-weight: var(--weight-semibold);
  letter-spacing: -0.015em;
  color: var(--text);
}
.topbar-mode {
  display: inline-grid;
  grid-template-columns: 1fr 1fr;
  background: var(--segment-bg);
  border-radius: var(--radius-sm);
  padding: var(--space-1);
  margin-left: var(--space-2);
}
.topbar-mode button {
  border: 0;
  background: transparent;
  color: var(--text-secondary);
  padding: var(--space-1) var(--space-3);
  font-size: var(--font-size-12);
  font-weight: var(--weight-medium);
  border-radius: var(--radius-xs);
  cursor: pointer;
  white-space: nowrap;
  transition: background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple), box-shadow var(--dur-fast) var(--ease-apple);
}
.topbar-mode button.active {
  background: var(--surface);
  color: var(--text);
  font-weight: var(--weight-semibold);
  box-shadow: var(--shadow-segment);
}
.ops-content-onboarding {
  max-width: 100%;
  padding-top: var(--space-6);
  padding-bottom: var(--space-8);
}
.rail-collapsed .rail {
  padding: var(--space-5) var(--space-3) var(--space-5);
  align-items: center;
}
.rail-collapsed .rail-head {
  padding: var(--space-1) 0;
  justify-content: center;
}
.rail-collapsed .rail-nav {
  width: 100%;
  gap: var(--space-3);
}
.rail-collapsed .rail-item {
  justify-content: center;
  padding: var(--space-3) 0;
  width: 100%;
}
.rail-group-sep {
  height: 1px;
  background: var(--border-subtle);
  margin: var(--space-2) var(--space-2) var(--space-2);
}
.rail-group:first-child .rail-group-sep { display: none; }
.rail-mode-mini {
  width: 100%;
  padding: 0;
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  background: var(--segment-bg);
}

.rail {
  background: var(--rail-glass);
  backdrop-filter: saturate(180%) blur(24px);
  border-right: 1px solid var(--border);
  padding: var(--space-5) var(--space-4) var(--space-4);
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  position: sticky;
  top: 0;
  height: 100dvh;
  overflow: hidden;
}
.rail-head {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: var(--space-3);
  padding: var(--space-1) var(--space-3);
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
  border-radius: var(--radius-sm);
  object-fit: cover;
  background: linear-gradient(180deg, var(--text) 0%, var(--text-secondary) 100%);
  box-shadow: var(--shadow-segment);
}
.rail-title { color: var(--text); font-weight: var(--weight-semibold); font-size: var(--font-size-14); letter-spacing: -0.015em; line-height: 1.2; }
.rail-sub { color: var(--text-muted); font-size: var(--font-size-12); }
.rail-title, .rail-sub, .toast { overflow-wrap: anywhere; }

.rail-nav {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  padding-right: var(--space-1);
}
.rail-group, .rail-group-items { display: flex; flex-direction: column; gap: var(--space-1); }
.rail-group-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
  text-align: left;
  border: 0;
  background: transparent;
  cursor: pointer;
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  color: var(--text-muted);
  letter-spacing: 0.02em;
  padding: 0 var(--space-3) var(--space-2);
}
.rail-group-title svg { transition: transform var(--dur-fast) var(--ease-apple); }
.rail-group-title .folded { transform: rotate(-90deg); }
.rail-group-title:hover { color: var(--accent-soft-text); }
.next-step { display: flex; align-items: center; gap: var(--space-3); padding: var(--space-3) var(--space-4); margin-bottom: var(--space-4); border-radius: var(--radius-sm); background: var(--accent-soft); font-size: var(--font-size-13); }
.next-step span { flex: 1; }
.rail-item {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  text-align: left;
  padding: var(--space-2) var(--space-3);
  border: 0;
  border-radius: var(--radius-sm);
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
  font-size: var(--font-size-13);
  font-weight: var(--weight-medium);
  white-space: nowrap;
  overflow: hidden;
  transition: background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.rail-item:hover { background: var(--border-subtle); color: var(--text); }
.rail-item span { white-space: normal; line-height: 1.35; }
.rail-item svg { flex-shrink: 0; }
.rail-item.active {
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  font-weight: var(--weight-semibold);
}

.rail-foot {
  flex-shrink: 0;
  border-top: 1px solid var(--border);
  padding-top: var(--space-3);
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}
.rail-mode {
  display: grid;
  grid-template-columns: 1fr 1fr;
  background: var(--segment-bg);
  border-radius: var(--radius-sm);
  padding: var(--space-1);
}
.rail-mode button {
  border: 0;
  background: transparent;
  color: var(--text-secondary);
  padding: var(--space-2);
  font-size: var(--font-size-12);
  font-weight: var(--weight-medium);
  border-radius: var(--radius-sm);
  cursor: pointer;
  transition: background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple), box-shadow var(--dur-fast) var(--ease-apple);
}
.rail-mode button.active {
  background: var(--surface);
  color: var(--text);
  font-weight: var(--weight-semibold);
  box-shadow: var(--shadow-segment);
}

.workspace { display: flex; flex-direction: column; min-width: 0; }
.recent-trial { margin-bottom: var(--space-5); padding: var(--space-5); display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-4); }
.recent-trial span { margin-right: auto; overflow-wrap: anywhere; font-weight: var(--weight-semibold); }
.ops-topbar {
  position: sticky;
  top: 0;
  z-index: var(--z-header);
  height: 48px;
  padding: 0 var(--space-6);
  background: var(--topbar-glass);
  backdrop-filter: saturate(180%) blur(20px);
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
}
.topbar-status { display: flex; align-items: center; gap: var(--space-3); min-width: 0; }
.status-dot { width: 7px; height: 7px; border-radius: var(--radius-full); flex-shrink: 0; }
.dot-green { background: var(--ok); outline: 3px solid var(--ok-soft); }
.dot-amber { background: var(--warn); outline: 3px solid var(--warn-soft); }
.status-label { font-size: var(--font-size-12); font-weight: var(--weight-medium); color: var(--text-secondary); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.rail-preset-select { width: 100%; }
.site-preset-note { max-width: 210px; white-space: normal; font-size: var(--font-size-12); line-height: 1.55; color: var(--text-secondary); }
.rail-preset-select :deep(.el-select__wrapper) {
  min-height: var(--compact-control-height);
  padding: 0 var(--space-3);
  font-size: var(--font-size-12);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  box-shadow: var(--ring-border);
}
.rail-preset-select :deep(.el-select__wrapper:hover) {
  box-shadow: var(--ring-border);
}
.rail-preset-select :deep(.el-select__wrapper.is-focused) {
  background: var(--surface);
  box-shadow: var(--ring-selected);
}
.topbar-right { display: flex; align-items: center; gap: var(--space-3); flex-shrink: 0; }
.topbar-env { font-size: var(--font-size-12); color: var(--text-muted); white-space: nowrap; }
.topbar-user {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  min-width: 0;
}
.topbar-avatar {
  width: 22px;
  height: 22px;
  border-radius: var(--radius-full);
  background: var(--accent-soft);
  color: var(--accent-soft-text);
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  display: grid;
  place-items: center;
}
.topbar-login {
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  color: var(--text);
  max-width: 110px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mobile-only:where(:not(.rail-toggle)) { display: none; }
.mobile-scrim {
  display: none;
  position: fixed;
  inset: 0;
  z-index: var(--z-overlay);
  background: var(--scrim);
  backdrop-filter: blur(4px);
}
.scrim-fade-enter-active, .scrim-fade-leave-active { transition: opacity var(--dur-mid) var(--ease-out-expo); }
.scrim-fade-enter-from, .scrim-fade-leave-to { opacity: 0; }

.ops-content {
  padding: var(--space-6) var(--space-6) var(--space-7);
  width: 100%;
  max-width: 1680px;
  margin: 0 auto;
}
.ops-content-fluid {
  max-width: none;
  padding: var(--space-5) var(--space-6) var(--space-6);
}

.toast {
  position: fixed;
  left: 50%;
  transform: translateX(-50%);
  bottom: 24px;
  padding: var(--space-3) var(--space-5);
  border-radius: var(--radius-full);
  background: var(--text);
  backdrop-filter: blur(12px);
  color: var(--surface);
  box-shadow: var(--shadow-popover);
  font-size: var(--font-size-13);
  font-weight: var(--weight-medium);
  z-index: var(--z-overlay);
}
.toast-danger { background: var(--danger); }
.toast-warn { background: var(--warn); }

@media (width < 901px) {
  .desktop-only:not(.rail-toggle) { display: none !important; }
  .mobile-only { display: inline-flex; }
  .mobile-scrim { display: block; }
  .ops-shell, .ops-shell.rail-collapsed { grid-template-columns: 1fr; }
  .rail {
    position: fixed;
    inset: 0 auto 0 0;
    width: min(272px, 84vw);
    height: 100dvh;
    z-index: var(--z-overlay);
    background: var(--surface);
    overflow-y: auto;
    transform: translateX(-100%);
    transition: transform var(--dur-mid) var(--ease-out-expo);
  }
  .rail.drawer-open { transform: translateX(0); box-shadow: var(--shadow-modal); }
  .ops-topbar, .ops-content, .ops-content-fluid { padding-left: var(--space-5); padding-right: var(--space-5); }
}
@media (width < 600px) {
  .topbar-right, .topbar-user { gap: var(--space-2); }
  .topbar-avatar { display: none; }
  .topbar-login { max-width: 74px; }
  .gate-screen { padding: var(--space-4); }
  .gate-card { padding: var(--space-5); }
  .gate-card .tab-btn { padding-inline: var(--space-2); }
}
</style>
