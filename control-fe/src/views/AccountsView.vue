<script setup>
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { locale, tr } from '../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch, watchEffect } from 'vue'
import { Activity, ArrowUpRight, Building2, Calculator, Copy, FileText, Gauge, GitFork, KeyRound, List, Plus, RefreshCw, Save, Search, Shield, SlidersHorizontal, Upload, UserCog, UserPlus, Wallet, X } from 'lucide-vue-next'
import PostpaidSummary from '../components/PostpaidSummary.vue'
import PersonalModelDefaults from '../components/PersonalModelDefaults.vue'
import PricingPreview from '../components/PricingPreview.vue'
import KeyImpactDialog from '../components/KeyImpactDialog.vue'
import TeamHandover from '../components/TeamHandover.vue'
import NewPortalUser from '../components/NewPortalUser.vue'
import { availableMembers } from '../components/catalog/routingChoices.js'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import TeamModelGrants from '../components/catalog/TeamModelGrants.vue'
import DiagnosticModelAccess from '../components/catalog/DiagnosticModelAccess.vue'
import { explicitDiagnostics, internalDepartmentLimits, teamLabel } from '../utils/teamLabel.js'
import { useWorkspace } from '../utils/workspace.js'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import MultiSeriesChart from '../../../common-fe/src/components/MultiSeriesChart.vue'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import { freshEntry, entryKey, forgetEntry, loadEntry, postEntry, reviewEntry } from '../utils/walletEntry.js'
import { useControlPage } from '../api/useControlPage.js'
import { contextRange } from '../utils/routeContext.js'
import {
  buildOrgTreeRows, createRelativeRange, formatChargeMoney, formatDateTimeLocal, formatExactDecimal, formatSummaryMoney,
  checkedAmount, checkedCurrency, compareDecimalStrings, isHigherPrecision, isUnknownSentinel, resolveTimeRange,
} from '../utils/format.js'
import TeamDetailSections from '../components/TeamDetailSections.vue'
import NewTeamTerms from '../components/NewTeamTerms.vue'
import { expiredTeam, expiresLabel, expiryPayload, newTeamDraft, newTeamPayload, teamModeOptions } from '../utils/teamOps.js'
import { ElTable, ElTableColumn, withDetailRows, detailRowSpan, CURRENCY_OPTIONS, ElAlert, ElButton, ElCheckbox, ElDatePicker, ElDisclosure, ElInput, ElOption, ElSegmented, ElSelect, ElSwitch, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['toast', 'navigate', 'inspect-trace'])
const packages = useWorkspace()
const showContracts = computed(() => adminSession.sitePreset === 'b2b' || packages.value.contracts)

function openOwnedTeamModal() {
  if (keyOwner.value?.teamId) openTeam(keyOwner.value.teamId, 'limits')
}

const ACCOUNT_TABS = ['teams', 'users', 'personalModels', 'orgImport', 'keyLookup']

function resolveAccountsTab(filter = props.initialFilter) {
  const next = filter?.tab
  if (next === 'personalModels') return hasPerm('accounts') ? 'personalModels' : 'teams'
  if (ACCOUNT_TABS.includes(next)) return next
  return 'teams'
}

const tab = ref(resolveAccountsTab())
const personalModels = ref(null)
const teamViewMode = ref('list') // list | tree
const orgTeams = ref([])
const orgTreeTruncated = ref(false)
const orgTreeTotal = ref(0)
const orgTreeLoading = ref(false)
const orgTreeRows = computed(() => buildOrgTreeRows(orgTeams.value))
const memberOptions = ref([])
const teamPage = ref(1)
const teamPageSize = ref(10)
const teamQuery = ref('')
const userPage = ref(1)
const userPageSize = ref(10)

const onLoadError = error => emit('toast', error.message, 'danger')
const teamList = useControlPage(() => controlApi.getAccountPage('teams', teamPage.value, teamPageSize.value, teamQuery.value.trim(), '', { excludeDiagnostic: true }), onLoadError)
const builtInList = useControlPage(() => controlApi.getAccountPage('teams', 1, 1, '', '', { diagnosticOnly: true }), onLoadError)
const diagnosticTeam = computed(() => builtInList.items.value.find(team => team.diagnostic))
const userList = useControlPage(() => controlApi.getAccountPage('users', userPage.value, userPageSize.value), onLoadError)
const { items: teams, total: teamTotal } = teamList
const { items: users, total: userTotal } = userList
const loading = computed(() => teamList.loading.value || userList.loading.value)

const selectedTeam = ref(null)
const memberAdminRole = computed(() => selectedTeam.value?.internalUse ? tr('部门管理员') : tr('团队管理员'))
const selectedWallet = ref(null)
const accountDialog = ref(null)
const accountTask = ref('')
const detailPanel = ref('')
const accountLoading = ref('')
const accountError = ref('')
const impactMember = ref('')
const impactBusy = ref(false)
const canReadWallet = computed(() => hasAnyPerm(['finance', 'audit']))
const walletLoading = ref(false)
const summaryLoading = ref(false)
const walletReview = ref(null)
const expiryReview = ref(null)
const entryNotice = ref('')
const entryLookup = ref(false)
const checkingWallet = ref(false)
const holdReview = ref(null)
const walletTrace = ref(null)
const quoteOpen = ref(false)
const quoteTrigger = ref(null)
const walletBusy = computed(() => checkingWallet.value || entryLookup.value || entryForm.value?.busy || walletLoading.value)
let accountRevision = 0
let walletRevision = 0
let historyRevision = 0
let memberRevision = 0
let rateRevision = 0
let summaryRevision = 0
let previousFocus
let detailScroll = 0
let memberTableScroll = 0
const addMemberUserId = ref('')
const addMemberIsAdmin = ref(false)
// B11: Paginated single-team members inside Team Modal
const teamMembers = ref([])
const memberTotal = ref(0)
const memberPage = ref(1)
const memberPageSize = ref(20)
const memberQuery = ref('')
const membersLoading = ref(false)
const memberError = ref('')
const grantRevision = ref(0)
const reserveModeForm = ref('inherit')
const creditForm = reactive({ action: 'keep', creditLimit: '', creditCurrency: 'CNY' })
const postpaidSummary = ref([])
const postpaidCreditTipSections = computed(() => [
  {
    heading: tr('后付额度与调用规则'),
    ordered: true,
    items: [
      tr('保持原额度不会改变授信。只有明确选择「取消授信上限」并确认后，才会提交 "-1"。'),
      tr('设置授信上限的后付团队会启用预付同级的严格参数校验与预算冻结。'),
      tr('接入 Claude Code / Codex CLI / OpenCode / WorkBuddy 等客户端时，请在调试台检查参数兼容性。'),
    ],
  },
])

// 失败或结果未知时，切去核对流水再回到团队详情，仍按团队和入账类型原号重试。
const entryForm = ref(null)
// Drafts belong to one open team and can never cross the funding / receipt boundary.
let otherModeDraft = null

// Admin wallet ledger & reservations inside team modal
const walletHistTab = ref('entries') // entries | reservations
const walletRange = ref(contextRange(props.initialFilter, '30d', adminSession.timeZone))
const walletPresets = ['24h', '7d', '30d', '90d', 'today', 'yesterday']
const walletFilter = reactive({ state: '' })
const walletEntries = ref([])
const walletReservations = ref([])
const walletHistLoading = ref(false)
const walletHistOpen = ref(false)
const walletPages = reactive({ entries: { page: 1, total: 0, size: 20 }, reservations: { page: 1, total: 0, size: 20 } })
const walletPage = computed(() => walletPages[walletHistTab.value])
const walletHistError = ref('')
let postedRange = null

// Team & Member rate limits
const teamRateForm = reactive({ rpmLimit: '', tpmLimit: '' })
const expandDepartmentPolicy = ref(false)
const teamRatesKnown = ref(false)
const departmentPolicyTitle = computed(() => [
  tr('有效期与限速'), teamRateForm.rpmLimit && 'RPM ' + teamRateForm.rpmLimit,
  teamRateForm.tpmLimit && 'TPM ' + teamRateForm.tpmLimit,
].filter(Boolean).join(' · '))
const rateNotice = ref('')
const editingMemberRateId = ref('')
const memberRateLoading = ref(false)
const memberRateForm = reactive({ rpmLimit: '', tpmLimit: '' })
const memberRows = computed(() => withDetailRows(teamMembers.value, m => m.id,
  m => impactMember.value === m.id || editingMemberRateId.value === m.id))
const reservationRows = computed(() => withDetailRows(walletReservations.value, rs => rs.requestId,
  rs => holdReview.value?.requestId === rs.requestId && hasPerm('finance')))
function requestRowClass({ row }) {
  const requestId = (row.item || row).requestId
  return !row.detail && requestId && requestId === props.initialFilter.requestId ? 'returned-request' : ''
}

// Key Owner & 10s Rate Lookup tab
const lookupKeyId = ref('')
const keyOwner = ref(null)
const keyOwnerLoading = ref(false)
const rateRange = ref(createRelativeRange('30m', adminSession.timeZone))
const ratePresets = ['15m', '30m', '1h', '6h', '24h', '3d', 'today', 'yesterday']
const rateHistory = ref(null)
const rateHistoryLoading = ref(false)

const initialTeam = newTeamDraft()
const newTeam = reactive({ ...initialTeam })
const creatingTeam = ref(false)
const expiryForm = reactive({ neverExpires: true, until: '' })
const savingExpiry = ref(false)
const now = ref(Date.now())

// Refresh the badge at the next visible deadline without polling Control.
onMounted(() => watchEffect(onCleanup => {
  const visible = teamViewMode.value === 'tree' ? orgTeams.value : teams.value
  const deadlines = [...visible, selectedTeam.value].map(team => Date.parse(team?.expiresAt)).filter(at => at > now.value)
  if (!deadlines.length) return
  const delay = Math.min(2_147_483_647, Math.min(...deadlines) - Date.now())
  const timer = setTimeout(() => { now.value = Date.now() }, Math.max(1, delay))
  onCleanup(() => clearTimeout(timer))
}))

const newUser = reactive({ login: '', password: '', email: '', phone: '' })

// User lifecycle modal (1A)
const userDetail = ref(null)
const userBusy = ref(false)
const userProfileForm = reactive({ displayName: '', externalId: '', email: '', phone: '' })
const disableReason = ref('')

function resetAccount() {
  ++accountRevision
  ++walletRevision
  ++historyRevision
  ++memberRevision
  ++rateRevision
  ++summaryRevision
  accountTask.value = detailPanel.value = accountLoading.value = accountError.value = ''
  walletReview.value = holdReview.value = walletTrace.value = expiryReview.value = null
  quoteOpen.value = false
  selectedTeam.value = selectedWallet.value = entryForm.value = userDetail.value = null
  otherModeDraft = null
  entryNotice.value = newMemberTarget.value = newUser.password = disableReason.value = impactMember.value = ''
  entryLookup.value = checkingWallet.value = summaryLoading.value = walletLoading.value = false
  membersLoading.value = memberRateLoading.value = walletHistLoading.value = impactBusy.value = userBusy.value = false
  previousFocus = null
}

function beginAccount(task, target = '') {
  resetAccount()
  accountTask.value = task
  accountLoading.value = target
  if (!accountDialog.value?.open) accountDialog.value?.showModal()
  return accountRevision
}

function closeAccount() {
  resetAccount()
  accountDialog.value?.close()
}

function openPanel(panel, event) {
  if (impactBusy.value) return
  previousFocus = event.currentTarget
  detailScroll = previousFocus.closest('.modal-inner')?.querySelector('.modal-body')?.scrollTop || 0
  detailPanel.value = panel
  nextTick(() => accountDialog.value?.querySelector('.account-panel .modal-header button')?.focus())
}

function toggleQuote() {
  if (!quoteOpen.value && !hasAnyPerm(['pricing', 'audit'])) return
  quoteOpen.value = !quoteOpen.value
  nextTick(() => {
    if (!quoteOpen.value) quoteTrigger.value?.$el?.focus()
    else accountDialog.value?.querySelector?.('.quote-modal .modal-header button')?.focus()
  })
}

function backFromPanel() {
  detailPanel.value = ''
  impactMember.value = ''
  const focus = previousFocus
  previousFocus = null
  nextTick(() => {
    if (!focus?.isConnected) return
    const body = focus.closest('.modal-inner')?.querySelector('.modal-body')
    if (body) body.scrollTop = detailScroll
    const table = focus.closest('.table-wrap')
    if (table) table.scrollLeft = memberTableScroll
    focus.focus({ preventScroll: true })
  })
}

function inspectMember(member, event) {
  if (impactBusy.value) return
  if (member.id === impactMember.value) return backFromPanel()
  previousFocus = event.currentTarget
  detailScroll = previousFocus.closest('.modal-body')?.scrollTop || 0
  const table = previousFocus.closest('.table-wrap')
  memberTableScroll = table.scrollLeft
  table.scrollLeft = 0
  impactMember.value = member.id
  nextTick(() => {
    const review = accountDialog.value?.querySelector('.member-impact')
    review?.scrollIntoView({ block: 'start', inline: 'nearest' })
    review?.querySelector('.modal-header button')?.focus({ preventScroll: true })
  })
}

function dismissAccount() {
  if (impactBusy.value || creatingUser.value || creatingTeam.value) return
  if (detailPanel.value || impactMember.value) return backFromPanel()
  if (newMemberTarget.value) return closeNewUser()
  if (walletTrace.value) walletTrace.value = null
  else if (walletReview.value) walletReview.value = null
  else if (holdReview.value) holdReview.value = null
  else if (expiryReview.value) expiryReview.value = null
  else if (quoteOpen.value) toggleQuote()
  else closeAccount()
}

// Organization bulk import (1B)
const orgImportFormat = ref('csv') // csv | json
const orgImportText = ref('')
const orgImportBusy = ref(false)
const orgImportResult = ref(null)
const internalSite = computed(() => adminSession.sitePreset === 'internal')
const orgImportReady = computed(() => !orgImportBusy.value && !!orgImportText.value.trim())
watch([orgImportText, orgImportFormat, () => adminSession.sitePreset], () => { orgImportResult.value = null }, { flush: 'sync' })

function orgSample(format) {
  const items = [
    { type: 'team', externalSourceId: 'hr', externalDeptId: 'engineering', name: tr('工程研发部'), costCenter: 'CC-ENG' },
    { type: 'team', externalSourceId: 'hr', externalDeptId: 'platform', parentExternalDeptId: 'engineering', name: tr('平台架构组'), costCenter: 'CC-ENG-PLAT' },
  ]
  const columns = ['type', 'externalSourceId', 'externalDeptId', 'parentExternalDeptId', 'name', 'costCenter']
  if (internalSite.value) {
    columns.push('internalUse')
    for (const item of items) item.internalUse = true
  }
  if (format === 'json') return JSON.stringify({ items }, null, 2)
  return [columns.join(','), ...items.map(item => columns.map(key => item[key]).join(','))].join('\n')
}

function importedType(item) {
  if (item.type === 'user') return tr('门户用户')
  if (item.type === 'member') return tr('团队成员')
  return teamSettlementLabel(item)
}

function teamSettlementLabel(item) {
  if (item.internalUse) return tr('内部部门')
  if (item.billingMode === 'PREPAID') return tr('预付钱包')
  if (item.billingMode === 'POSTPAID') return tr('后付授信')
  return item.type || tr('未确认')
}

function limitInputValue(v) {
  if (v === null || v === undefined || Number(v) < 0) return ''
  return String(v)
}

function parseLimitOrClear(raw) {
  const s = String(raw ?? '').trim()
  if (!s) return -1
  const n = Number(s)
  if (!Number.isInteger(n) || n < -1) throw new Error(tr('速率上限必须为非负整数，留空或填 -1 表示不限制'))
  return n
}

async function copyText(text, label = tr('已复制')) {
  try {
    await navigator.clipboard.writeText(String(text))
    emit('toast', label)
  } catch {
    emit('toast', String(text), 'info')
  }
}

async function loadOrgTree() {
  orgTreeLoading.value = true
  try {
    const list = await controlApi.listTeams({ excludeDiagnostic: true })
    const arr = Array.isArray(list) ? list : (list?.items || [])
    orgTeams.value = arr
    orgTreeTruncated.value = Boolean(list?.truncated)
    orgTreeTotal.value = Number(list?.total ?? arr.length)
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    orgTreeLoading.value = false
  }
}

async function load() {
  const tasks = [teamList.load(), builtInList.load(), userList.load()]
  if (teamViewMode.value === 'tree') tasks.push(loadOrgTree())
  await Promise.all(tasks)
}

async function setTeamView(mode) {
  teamViewMode.value = mode
  if (mode === 'tree') await loadOrgTree()
}

async function openUserLifecycle(userId) {
  if (!userId || !hasPerm('accounts')) return
  const current = beginAccount('user', userId)
  userBusy.value = true
  try {
    const detail = await controlApi.getUserDetail(userId)
    if (current !== accountRevision) return
    if (detail?.id !== userId) throw new Error(tr('读取用户详情失败'))
    userDetail.value = detail
    userProfileForm.displayName = detail.displayName || ''
    userProfileForm.externalId = detail.externalId || ''
    userProfileForm.email = detail.email || ''
    userProfileForm.phone = detail.phone || ''
    disableReason.value = ''
  } catch (e) {
    if (current === accountRevision) accountError.value = e.message || tr('读取用户详情失败')
  } finally {
    if (current === accountRevision) {
      userBusy.value = false
      accountLoading.value = ''
    }
  }
}

async function saveUserProfile() {
  if (!userDetail.value || userBusy.value || !hasPerm('accounts')) return
  const current = accountRevision
  const id = userDetail.value.id
  userBusy.value = true
  try {
    await controlApi.patchUserProfile(userDetail.value.id, {
      displayName: userProfileForm.displayName.trim(),
      externalId: userProfileForm.externalId.trim(),
      email: userProfileForm.email.trim(),
      phone: userProfileForm.phone.trim(),
    })
    if (current !== accountRevision) return
    emit('toast', tr('已更新用户 {0} 资料', userDetail.value.login))
    const detail = await controlApi.getUserDetail(id)
    if (current !== accountRevision || detail?.id !== id) return
    userDetail.value = detail
    await userList.load()
  } catch (e) {
    if (current === accountRevision) emit('toast', e.message || tr('保存用户资料失败'), 'danger')
  } finally {
    if (current === accountRevision) userBusy.value = false
  }
}

async function restoreUser() {
  if (!userDetail.value || userBusy.value || !hasPerm('accounts')) return
  const current = accountRevision
  const id = userDetail.value.id
  userBusy.value = true
  try {
    await controlApi.setUserStatus(userDetail.value.id, 'active')
    if (current !== accountRevision) return
    emit('toast', tr('已恢复门户账号 {0}', userDetail.value.login))
    const detail = await controlApi.getUserDetail(id)
    if (current !== accountRevision || detail?.id !== id) return
    userDetail.value = detail
    disableReason.value = ''
    await load()
  } catch (e) {
    if (current === accountRevision) emit('toast', e.message || tr('更新用户状态失败'), 'danger')
  } finally {
    if (current === accountRevision) userBusy.value = false
  }
}

function loadOrgSample(fmt) {
  if (orgImportBusy.value) return
  orgImportFormat.value = fmt
  orgImportText.value = orgSample(fmt)
  orgImportResult.value = null
}

function onOrgFileSelected(event) {
  if (orgImportBusy.value) return
  const file = event.target?.files?.[0]
  if (!file) return
  if (file.size > 1024 * 1024) {
    emit('toast', tr('单批导入文件不能超过 1 MiB'), 'warn')
    return
  }
  if (file.name.toLowerCase().endsWith('.json')) orgImportFormat.value = 'json'
  else if (file.name.toLowerCase().endsWith('.csv')) orgImportFormat.value = 'csv'
  orgImportBusy.value = true
  file.text().then(text => {
    orgImportText.value = text
    orgImportResult.value = null
  }).catch(() => emit('toast', tr('读取文件失败'), 'danger')).finally(() => { orgImportBusy.value = false })
}

async function runOrgImport(dryRun) {
  if (orgImportBusy.value || !dryRun && internalSite.value && !orgImportResult.value?.dryRun) return
  const preset = adminSession.sitePreset
  const raw = orgImportText.value.trim()
  if (!raw) {
    emit('toast', tr('请先粘贴或上传导入内容'), 'warn')
    return
  }
  let payload = raw
  if (orgImportFormat.value === 'json') {
    try {
      payload = JSON.parse(raw)
    } catch {
      emit('toast', tr('JSON 格式无法解析，请核对语法'), 'danger')
      return
    }
  }
  orgImportBusy.value = true
  orgImportResult.value = null
  try {
    const res = await controlApi.importOrganization(payload, { dryRun, format: orgImportFormat.value })
    if (!dryRun || preset === adminSession.sitePreset) orgImportResult.value = res
    else {
      emit('toast', tr('站点用途已变化，请重新预检。'), 'warn')
      return
    }
    emit('toast', dryRun
      ? tr('组织导入预检通过，共 {0} 行，确认后可提交', res.rowCount)
      : tr('组织导入已提交，共处理 {0} 行', res.rowCount))
    if (!dryRun) await load()
  } catch (e) {
    emit('toast', e.message || tr('组织批量导入失败（整批已回滚）'), 'danger')
  } finally {
    orgImportBusy.value = false
  }
}

function inspectWalletRequest(row, confirmed = false) {
  if (!row?.requestId || !selectedTeam.value || !hasPerm('audit')) return
  if (!confirmed || walletTrace.value !== row) {
    walletTrace.value = row
    nextTick(() => accountDialog.value?.querySelector?.('.wallet-trace button')?.focus())
    return
  }
  const { from, to } = postedRange || resolveTimeRange(walletRange.value, { timeZone: adminSession.timeZone })
  const teamId = selectedTeam.value.id
  const tab = walletHistTab.value === 'reservations' ? 'reservations' : 'entries'
  const back = { teamId, requestId: row.requestId, tab, from, to }
  if (walletPage.value.page > 1) back.walletPage = String(walletPage.value.page)
  if (walletPage.value.size !== 20) back.walletSize = String(walletPage.value.size)
  if (tab === 'reservations' && postedRange?.state) back.holdState = postedRange.state
  emit('inspect-trace', row.requestId, { teamId, model: row.publicModel, from, to },
    back)
}

async function loadWalletHistory(reset = false, paging = false) {
  const team = selectedTeam.value
  if (!team || team.internalUse || !canReadWallet.value) return
  // Page turns retain the original time bounds, including for a relative range such as "last 24 hours".
  const win = paging && postedRange ? postedRange : {
    ...resolveTimeRange(walletRange.value, { timeZone: adminSession.timeZone }), state: walletFilter.state,
  }
  if (win.durationMs <= 0 || win.days > 93) {
    emit('toast', tr('钱包明细查询窗口必须在 93 天以内'), 'warn')
    return
  }
  const current = ++historyRevision
  walletTrace.value = holdReview.value = null
  walletHistLoading.value = true
  walletHistError.value = ''
  if (reset) walletPages.entries.page = walletPages.reservations.page = 1
  const { from, to, state } = win
  const { entries: e, reservations: r } = walletPages
  try {
    const [entries, reservations] = await Promise.all([
      controlApi.listAdminWalletEntries(team.id, { from, to, page: e.page, size: e.size }),
      controlApi.listAdminWalletReservations(team.id, { from, to, state, page: r.page, size: r.size }),
    ])
    if (current !== historyRevision) return
    postedRange = win
    e.total = entries.total
    r.total = reservations.total
    if ((e.page > 1 && !entries.items.length) || (r.page > 1 && !reservations.items.length)) {
      return loadWalletHistory(true, true)
    }
    walletEntries.value = entries.items
    walletReservations.value = reservations.items
  } catch (e) {
    if (current !== historyRevision) return
    walletReservations.value = []
    walletEntries.value = []
    walletPages.entries.total = walletPages.reservations.total = 0
    walletHistError.value = e.message
    emit('toast', e.message, 'danger')
  } finally {
    if (current === historyRevision) walletHistLoading.value = false
  }
}

function changeWalletPage(page, size = walletPage.value.size) {
  if (walletHistLoading.value || walletBusy.value || holdReview.value) return
  if (page === walletPage.value.page && size === walletPage.value.size) return
  Object.assign(walletPage.value, { page, size })
  return loadWalletHistory(false, true)
}

async function loadTeamMembers(teamId = selectedTeam.value?.id) {
  if (!teamId || !hasPerm('accounts')) return
  const current = ++memberRevision
  impactMember.value = ''
  membersLoading.value = true
  memberError.value = ''
  try {
    const res = await controlApi.listTeamMembers(teamId, {
      page: memberPage.value,
      size: memberPageSize.value,
      q: memberQuery.value.trim(),
    })
    if (current !== memberRevision || teamId !== selectedTeam.value?.id) return
    teamMembers.value = Array.isArray(res?.items) ? res.items : []
    memberTotal.value = Number(res?.total ?? teamMembers.value.length)
  } catch (e) {
    if (current !== memberRevision) return
    memberError.value = e.message || tr('加载团队成员失败')
    if (e.status !== 400) emit('toast', memberError.value, 'danger')
  } finally {
    if (current === memberRevision) membersLoading.value = false
  }
}

function searchTeamMembers() {
  memberPage.value = 1
  loadTeamMembers()
}

async function refreshSummary() {
  const team = selectedTeam.value
  if (!team || !canReadWallet.value || selectedWallet.value?.billingMode !== 'POSTPAID') return
  const current = ++summaryRevision
  summaryLoading.value = true
  const rows = await controlApi.getPostpaidSummary(team.id).catch(() => null)
  if (current !== summaryRevision || team !== selectedTeam.value) return
  postpaidSummary.value = Array.isArray(rows) ? rows : null
  summaryLoading.value = false
}

function applyWallet(wallet, changed = '') {
  const team = selectedTeam.value
  selectedWallet.value = wallet
  if (!wallet) return
  const modeChanged = entryForm.value && entryForm.value.prepaid !== (wallet.billingMode === 'PREPAID')
  team.billingMode = wallet.billingMode
  if (!entryForm.value || modeChanged) {
    const initial = loadEntry(team.id, wallet)
    const previous = entryForm.value
    entryForm.value = !initial.reference && otherModeDraft?.prepaid === initial.prepaid &&
      otherModeDraft.currency === initial.currency ? otherModeDraft : initial
    otherModeDraft = previous?.reference ? null : previous
    entryNotice.value = ''
    walletReview.value = null
  }
  if (changed === 'open' || changed === 'mode' || changed === 'reserve') {
    reserveModeForm.value = wallet.prepaidReserveMode || 'inherit'
  }
  if (changed === 'open' || changed === 'mode' || changed === 'credit') {
    creditForm.action = 'keep'
    creditForm.creditLimit = ''
    creditForm.creditCurrency = wallet.creditCurrency || wallet.currency || 'CNY'
  }
}

async function refreshWallet(changed = '') {
  const team = selectedTeam.value
  if (!team || team.internalUse || !canReadWallet.value) return
  const current = ++walletRevision
  ++summaryRevision
  summaryLoading.value = false
  walletLoading.value = true
  const wallet = await controlApi.getTeamWallet(team.id).catch(() => null)
  if (current !== walletRevision || team !== selectedTeam.value) return
  const valid = ['POSTPAID', 'PREPAID'].includes(wallet?.billingMode) && (!wallet.teamId || wallet.teamId === team.id)
  applyWallet(valid ? wallet : null, changed)
  walletLoading.value = false
  if (!valid) return
  await refreshSummary()
}

async function openTeam(id, section = '') {
  if (!id || !hasPerm('accounts')) return
  const current = beginAccount('team', id)
  try {
    const [detail, teamRates, memberPageRes] = await Promise.all([
      controlApi.getTeam(id),
      controlApi.getTeamRateLimits(id).catch(() => null),
      controlApi.listTeamMembers(id, { page: 1, size: memberPageSize.value, q: '' }).catch(() => null),
    ])
    if (current !== accountRevision) return
    if (detail?.id !== id) throw new Error(tr('团队不存在'))
    memberPage.value = 1
    memberQuery.value = memberError.value = ''
    selectedTeam.value = detail
    expiryForm.neverExpires = !detail.expiresAt
    expiryForm.until = detail.expiresAt ? formatDateTimeLocal(detail.expiresAt, adminSession.timeZone, true) : ''
    teamMembers.value = memberPageRes?.items || detail.members || []
    memberTotal.value = Number(memberPageRes?.total ?? teamMembers.value.length)
    grantRevision.value++
    teamRatesKnown.value = Boolean(teamRates)
    expandDepartmentPolicy.value = ['contract', 'limits'].includes(section) || Boolean(detail.expiresAt) || !teamRates
    teamRateForm.rpmLimit = limitInputValue(teamRates?.rpmLimit)
    teamRateForm.tpmLimit = limitInputValue(teamRates?.tpmLimit)
    rateNotice.value = editingMemberRateId.value = ''
    memberOptions.value = []
    addMemberUserId.value = ''
    addMemberIsAdmin.value = false
    walletHistOpen.value = false
    walletHistTab.value = 'entries'
    walletFilter.state = ''
    postedRange = null
    walletHistError.value = ''
    for (const fields of Object.values(walletPages)) Object.assign(fields, { page: 1, size: 20, total: 0 })
    walletEntries.value = []
    walletReservations.value = []
    accountLoading.value = ''
    await refreshWallet('open')
    if (current !== accountRevision) return
    const returningToHistory = selectedWallet.value && ['entries', 'reservations'].includes(section)
    if (returningToHistory) {
      walletHistOpen.value = true
      walletHistTab.value = section
      const { walletPage: page, walletSize: size, holdState } = props.initialFilter
      if ([10,20,50,100].includes(Number(size))) walletPage.value.size = Number(size)
      if (Number.isInteger(Number(page)) && Number(page) > 0 && Number(page) <= 2147483647) walletPage.value.page = Number(page)
      if (['held','settled','released','review'].includes(holdState)) walletFilter.state = holdState
      await loadWalletHistory()
      section = 'wallet'
    }
    await nextTick()
    if (current !== accountRevision) return
    const block = ['wallet', 'limits', 'members', 'grants', 'contract'].includes(section) ? section : 'contract'
    const request = returningToHistory && accountDialog.value?.querySelector?.('.returned-request button')
    const target = request || accountDialog.value?.querySelector?.('[data-team-section="' + block + '"]')
    if (section && target) {
      target.focus({ preventScroll: true })
      target.scrollIntoView({ block: 'start' })
    } else if (!accountDialog.value?.querySelector?.(':focus')) accountDialog.value?.querySelector?.('.modal-header button')?.focus()
  } catch (e) {
    if (current !== accountRevision) return
    accountError.value = e.message
    accountLoading.value = ''
  }
}

function openNewTeam() {
  if (!hasPerm('accounts') || creatingTeam.value) return
  beginAccount('newTeam')
  Object.assign(newTeam, newTeamDraft(adminSession.sitePreset === 'internal'))
  nextTick(() => accountDialog.value?.querySelector?.('#new-team-name')?.focus())
}

function onNewTeamModeChange() {
  newTeam.unlimited = false
}

watch([newTeam, expiryForm], () => { expiryReview.value = null }, { flush: 'sync' })
function confirmExpiry(payload, teamId, confirmed) {
  if (!payload.expiresAt || Date.parse(payload.expiresAt) > Date.now()) return true
  const key = JSON.stringify([teamId, payload, adminSession.timeZone])
  if (confirmed === true && expiryReview.value?.key === key) {
    expiryReview.value = null
    return true
  }
  expiryReview.value = { key, teamId, at: payload.expiresAt }
  return false
}

async function saveExpiry(confirmed = false) {
  const team = selectedTeam.value
  if (!team || team.diagnostic || savingExpiry.value || !hasPerm('accounts')) return
  savingExpiry.value = true
  try {
    const payload = expiryPayload(expiryForm, adminSession.timeZone)
    if (!confirmExpiry(payload, team.id, confirmed)) return
    await controlApi.setTeamExpiry(team.id, payload)
    if (team !== selectedTeam.value) return
    team.expiresAt = payload.expiresAt || null
    team.expired = Boolean(team.expiresAt && Date.parse(team.expiresAt) <= Date.now())
    emit('toast', tr('已保存有效期，网关收到新配置后生效。'))
    await teamList.load()
    if (teamViewMode.value === 'tree') await loadOrgTree()
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    savingExpiry.value = false
  }
}

async function createTeam(confirmed = false) {
  if (creatingTeam.value || !hasPerm('accounts')) return
  const current = accountRevision
  creatingTeam.value = true
  try {
    const payload = newTeamPayload(newTeam, adminSession.timeZone, hasPerm('finance'))
    if (!confirmExpiry(payload, '', confirmed)) return
    await controlApi.createTeam(payload)
    if (current !== accountRevision) return
    closeAccount()
    Object.assign(newTeam, initialTeam)
    await load()
    emit('toast', payload.internalUse ? tr('内部部门已创建') : tr('团队创建成功'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    creatingTeam.value = false
  }
}

const newMemberTarget = ref('')
const newUserError = ref('')
const creatingUser = ref(false)
const addingMember = ref(false)

function memberPageOptions(filters) {
  return availableMembers(selectedTeam.value?.id, filters)
}

function openNewUser(forTeam = false) {
  if (!hasPerm('accounts') || creatingUser.value || forTeam && !selectedTeam.value) return
  if (!forTeam) beginAccount('newUser')
  newMemberTarget.value = forTeam ? selectedTeam.value.id : ''
  newUserError.value = ''
  Object.assign(newUser, { login: '', password: '', phone: '', email: '' })
  nextTick(() => {
    const form = accountDialog.value?.querySelector?.('.new-portal-user')
    if (forTeam) form?.scrollIntoView({ block: 'start' })
    form?.querySelector('input')?.focus({ preventScroll: true })
  })
}

function closeNewUser() {
  if (creatingUser.value) return
  newUser.password = ''
  if (!newMemberTarget.value) return closeAccount()
  newMemberTarget.value = ''
  nextTick(() => accountDialog.value?.querySelector?.('.member-choice .picker-trigger')?.focus())
}

async function createUser() {
  if (creatingUser.value || !hasPerm('accounts')) return
  const target = newMemberTarget.value
  const login = newUser.login.trim()
  const current = accountRevision
  if (target && target !== selectedTeam.value?.id) return
  creatingUser.value = true
  newUserError.value = ''
  try {
    const { id } = await controlApi.createUser({
      login,
      password: newUser.password,
      email: newUser.email.trim() || null,
      phone: newUser.phone.trim() || null,
    })
    if (current !== accountRevision || !hasPerm('accounts')) return
    if (!id) throw new Error(tr('未能核实新用户，请先查询用户列表。'))
    if (target && target === selectedTeam.value?.id) {
      memberOptions.value = [{ id, name: login }]
      addMemberUserId.value = id
      addMemberIsAdmin.value = false
    }
    creatingUser.value = false
    closeNewUser()
    emit('toast', tr('用户开户成功'))
    await userList.load()
  } catch (e) {
    if (current === accountRevision) newUserError.value = e.message
  } finally {
    creatingUser.value = false
  }
}

async function addMember() {
  const team = selectedTeam.value
  if (!team || !addMemberUserId.value || addingMember.value || !hasPerm('accounts')) return
  addingMember.value = true
  try {
    // No explicit role on an ordinary add. A concurrent administrator grant must survive.
    await controlApi.addTeamMember(team.id, addMemberUserId.value, addMemberIsAdmin.value || undefined)
    if (team !== selectedTeam.value) return
    addMemberUserId.value = ''
    memberOptions.value = []
    addMemberIsAdmin.value = false
    await loadTeamMembers(team.id)
    emit('toast', team.internalUse ? tr('成员已加入部门') : tr('成员已加入团队'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    addingMember.value = false
  }
}

async function toggleTeamAdmin(member) {
  const team = selectedTeam.value
  try {
    const next = !member.teamAdmin
    await controlApi.addTeamMember(team.id, member.id, next)
    if (team !== selectedTeam.value) return
    member.teamAdmin = next
    emit('toast', next ? tr('已将「{0}」设为{1}', member.login, memberAdminRole.value) : tr('已将「{0}」设为普通成员', member.login))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function impactApplied({ teamId, userId, removed }) {
  if (teamId) {
    emit('toast', removed ? tr('已移出成员并撤销其在本组的 Key') : tr('已移除手工资格，其他来源仍有效'))
    if (selectedTeam.value?.id === teamId) {
      backFromPanel()
      await loadTeamMembers(teamId)
    }
    await teamList.load()
  } else {
    emit('toast', tr('已停用账号并撤权'))
    if (userDetail.value?.id === userId) closeAccount()
    await load()
  }
}

async function openMemberRate(member) {
  if (!selectedTeam.value || !hasPerm('accounts')) return
  const current = ++rateRevision
  if (editingMemberRateId.value === member.id) {
    editingMemberRateId.value = ''
    return
  }
  editingMemberRateId.value = member.id
  memberRateLoading.value = true
  try {
    const cur = await controlApi.getMemberRateLimits(selectedTeam.value.id, member.id)
    if (current !== rateRevision || editingMemberRateId.value !== member.id) return
    memberRateForm.rpmLimit = limitInputValue(cur?.rpmLimit)
    memberRateForm.tpmLimit = limitInputValue(cur?.tpmLimit)
  } catch (e) {
    if (current !== rateRevision || editingMemberRateId.value !== member.id) return
    editingMemberRateId.value = ''
    emit('toast', e.message, 'danger')
  } finally {
    if (current === rateRevision) memberRateLoading.value = false
  }
}

async function saveTeamRates() {
  if (!selectedTeam.value || !hasPerm('accounts') || !teamRatesKnown.value) return
  const current = accountRevision
  rateNotice.value = ''
  try {
    await controlApi.saveTeamRateLimits(selectedTeam.value.id, {
      rpmLimit: parseLimitOrClear(teamRateForm.rpmLimit),
      tpmLimit: parseLimitOrClear(teamRateForm.tpmLimit),
    })
    if (current === accountRevision) emit('toast', tr('本组 RPM / TPM 限速已保存'))
  } catch (e) {
    if (current !== accountRevision) return
    if (e.status === 409) {
      rateNotice.value = tr('当前网关未开启客户速率计量（HTTP 409），保存被服务端拒绝。')
    }
    emit('toast', e.message, 'danger')
  }
}

async function saveMemberRates(memberId) {
  if (!selectedTeam.value || !hasPerm('accounts') || memberRateLoading.value || editingMemberRateId.value !== memberId) return
  const current = rateRevision
  rateNotice.value = ''
  try {
    await controlApi.saveMemberRateLimits(selectedTeam.value.id, memberId, {
      rpmLimit: parseLimitOrClear(memberRateForm.rpmLimit),
      tpmLimit: parseLimitOrClear(memberRateForm.tpmLimit),
    })
    if (current !== rateRevision || editingMemberRateId.value !== memberId) return
    editingMemberRateId.value = ''
    emit('toast', tr('成员 RPM / TPM 限速已保存'))
  } catch (e) {
    if (current !== rateRevision) return
    if (e.status === 409) {
      rateNotice.value = tr('当前网关未开启客户速率计量（HTTP 409），保存被服务端拒绝。')
    }
    emit('toast', e.message, 'danger')
  }
}

function grantsUpdated(teamId, models, effectiveModels, deniedModels) {
  if (selectedTeam.value?.id !== teamId) return
  Object.assign(selectedTeam.value, { models, effectiveModels })
  if (deniedModels) selectedTeam.value.deniedModels = deniedModels
}

watch([creditForm, reserveModeForm], () => { walletReview.value = null }, { flush: 'sync' })
watch(() => [entryForm.value?.amount, entryForm.value?.currency, entryForm.value?.reason], () => {
  walletReview.value = null
}, { flush: 'sync' })

function walletTerms(wallet) {
  if (!wallet) return ''
  return JSON.stringify([wallet.billingMode, wallet.currency, wallet.creditCurrency, wallet.creditLimit, wallet.prepaidReserveMode])
}

function reviewed(kind, payload, message, confirmed) {
  const key = JSON.stringify([kind, selectedTeam.value.id, walletTerms(selectedWallet.value), entryForm.value?.reference, payload])
  if (confirmed === true && walletReview.value?.key === key) {
    walletReview.value = null
    return true
  }
  walletReview.value = { key, kind, message }
  return false
}

async function saveWalletTerms(terms, changed, success) {
  const team = selectedTeam.value
  const current = accountRevision
  const previous = walletTerms(selectedWallet.value)
  checkingWallet.value = true
  try {
    const latest = await controlApi.getTeamWallet(team.id)
    if (current !== accountRevision || !hasPerm('finance')) return
    if (walletTerms(latest) !== previous || latest?.teamId && latest.teamId !== team.id || entryForm.value?.reference) {
      throw new Error(tr('结算条件已变化，请核对最新钱包信息。'))
    }
    await controlApi.configureWallet(team.id, terms)
    if (current !== accountRevision) return
    emit('toast', success)
    await refreshWallet(changed)
    if (changed === 'mode' && current === accountRevision) await load()
  } catch (e) {
    if (current !== accountRevision) return
    emit('toast', e.message, 'danger')
    await refreshWallet()
  } finally {
    if (current === accountRevision) checkingWallet.value = false
  }
}

async function switchBillingMode(mode, confirmed = false) {
  const wallet = selectedWallet.value
  if (!wallet || wallet.billingMode === mode || entryForm.value?.reference || walletBusy.value || !hasPerm('finance')) return
  const terms = { billingMode: mode, currency: mode === 'PREPAID' ? wallet.currency || 'CNY' : creditForm.creditCurrency || 'CNY' }
  if (mode === 'POSTPAID') {
    const cap = wallet.creditLimit == null || isUnknownSentinel(wallet.creditLimit) ? tr('无限制')
      : formatExactDecimal(wallet.creditLimit, wallet.creditCurrency)
    const message = tr('团队「{0}」（{1}）将由预付切换到后付。授信上限为 {2}。未设上限时，后付调用不受额度限制。', selectedTeam.value.name, selectedTeam.value.id, cap)
    if (!reviewed('mode', terms, message, confirmed)) return
  }
  await saveWalletTerms(terms, 'mode', tr('已切换为 {0}', mode === 'POSTPAID' ? tr('后付') : tr('预付')))
}

async function savePrepaidReserveMode() {
  if (!hasPerm('finance') || walletBusy.value || entryForm.value?.reference || selectedWallet.value?.billingMode !== 'PREPAID') return
  const terms = { billingMode: 'PREPAID', currency: selectedWallet.value.currency || 'CNY', prepaidReserveMode: reserveModeForm.value }
  await saveWalletTerms(terms, 'reserve', tr('预付冻结策略已更新为 {0}', reserveModeForm.value))
}

async function savePostpaidCredit(confirmed = false) {
  if (!hasPerm('finance') || walletBusy.value || entryForm.value?.reference ||
      creditForm.action === 'keep' || selectedWallet.value?.billingMode !== 'POSTPAID') return
  const { id, name } = selectedTeam.value
  const remove = creditForm.action === 'remove'
  try {
    const terms = { billingMode: 'POSTPAID', creditLimit: remove ? '-1' : checkedAmount(creditForm.creditLimit, 'credit') }
    if (!remove) terms.currency = checkedCurrency(creditForm.creditCurrency)
    if (remove) {
      const previous = formatExactDecimal(selectedWallet.value.creditLimit, selectedWallet.value.creditCurrency)
      const message = tr('确认取消团队「{0}」（{1}）的授信上限？后续后付调用将不再受此额度限制。', name, id) + ' ' + tr('原授信上限为 {0}。', previous)
      if (!reviewed('credit', terms, message, confirmed)) return
    }
    await saveWalletTerms(terms, 'credit', remove ? tr('已取消授信上限') : tr('后付授信额度已更新'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function checkEntry() {
  const form = entryForm.value
  const team = selectedTeam.value
  if (!form?.reference || !team || walletBusy.value || !hasPerm('finance')) return false
  const reference = form.reference
  const current = accountRevision
  entryLookup.value = true
  entryNotice.value = ''
  try {
    const result = await controlApi.listAdminWalletEntries(team.id, { reference, page: 1, size: 2 })
    if (current !== accountRevision || entryForm.value !== form || form.reference !== reference) return false
    const rows = Array.isArray(result) ? result : result?.items
    if (!Array.isArray(rows)) throw new Error(tr('请先核对流水。'))
    const row = rows.find(r => r.kind === (form.prepaid ? 'funding' : 'receipt') && r.reference === reference)
    if (row) {
      if (row.teamId && row.teamId !== team.id || row.currency !== form.currency ||
          !form.reenter && (compareDecimalStrings(row.amount, form.amount) !== 0 || row.reason != null && row.reason !== form.reason.trim())) {
        walletReview.value = null
        entryNotice.value = tr('原流水 {0} 与输入内容不符，请核对账务记录。', reference)
        return false
      }
      entryNotice.value = tr('已查到原流水 {0}，金额 {1}，无需再次入账。', reference, formatExactDecimal(row.amount, row.currency))
      forgetEntry(entryKey(team.id, selectedWallet.value), adminSession.pendingWalletEntries)
      entryForm.value = freshEntry(selectedWallet.value)
      walletReview.value = null
      await refreshWallet()
      return false
    }
    entryNotice.value = form.prepaid
      ? tr('在线账本未找到流水 {0}，请核对原记录和归档。重试沿用原流水号。', reference)
      : tr('未查到回款 {0}。累计账款无法确认单笔回款，请核对银行凭证。重试沿用原流水号。', reference)
    return true
  } catch (e) {
    if (current === accountRevision) entryNotice.value = tr('查账失败，原流水仍待核对。{0}', e.message)
    return false
  } finally {
    if (current === accountRevision) entryLookup.value = false
  }
}

async function resetEntry(confirmed = false) {
  const form = entryForm.value
  if (!form || walletBusy.value || !hasPerm('finance')) return
  if (form.reference) {
    if (confirmed !== true && !await checkEntry()) return
    if (form !== entryForm.value || !form.reference || !hasPerm('finance')) return
    if (!reviewed('reset', form.reference, tr('请先核对原流水是否已入账。重置后下次操作会使用新流水号，可能重复入账。确认重置？'), confirmed)) return
    forgetEntry(entryKey(selectedTeam.value.id, selectedWallet.value), adminSession.pendingWalletEntries)
  }
  entryNotice.value = ''
  walletReview.value = null
  entryForm.value = freshEntry(selectedWallet.value)
}

async function bookEntry(confirmed = false) {
  const form = entryForm.value
  const team = selectedTeam.value
  const wallet = selectedWallet.value
  if (!form || !wallet || !team || walletBusy.value || !hasPerm('finance') || form.prepaid !== (wallet.billingMode === 'PREPAID')) return
  const current = accountRevision
  form.error = ''
  try {
    if (form.reference && confirmed !== true && !await checkEntry()) return
    if (current !== accountRevision || form !== entryForm.value || !hasPerm('finance')) return
    const { payload, direction, verify } = reviewEntry(team, form)
    if (!reviewed('entry', payload, verify, confirmed)) return
    form.busy = true
    if (!await postEntry(team, wallet, form, payload)) return
    if (current !== accountRevision || entryForm.value !== form) return
    entryNotice.value = ''
    emit('toast', tr('{0} · {1}已入账', teamLabel(team), direction))
    await refreshWallet()
    if (current === accountRevision && walletHistOpen.value) await loadWalletHistory()
  } catch (e) {
    form.error = e.message || tr('提交失败，请核对流水。')
  } finally {
    form.busy = false
  }
}

function reviewHold(row) {
  if (!hasPerm('finance') || walletBusy.value || !row?.requestId || row.state !== 'held' || walletHistLoading.value) return
  const currency = row.currency || selectedWallet.value?.currency
  if (!currency || !(compareDecimalStrings(row.amount, '0') > 0)) {
    emit('toast', tr('无法确认单笔冻结金额，请刷新后核对。'), 'warn')
    return
  }
  holdReview.value = { teamId: selectedTeam.value.id, requestId: row.requestId, amount: row.amount, currency, reason: '' }
  nextTick(() => accountDialog.value?.querySelector?.('.hold-review textarea')?.focus())
}

async function releaseHold() {
  const review = holdReview.value
  if (!review || !review.reason.trim() || !hasPerm('finance') || walletBusy.value || walletHistLoading.value ||
      selectedTeam.value?.id !== review.teamId) return
  const current = accountRevision
  const { teamId, requestId, amount, currency, reason } = review
  checkingWallet.value = true
  try {
    const result = await controlApi.listAdminWalletReservations(teamId, { requestId, state: 'held', page: 1, size: 1 })
    if (current !== accountRevision || holdReview.value !== review || reason !== review.reason || !hasPerm('finance')) return
    const row = (Array.isArray(result) ? result : result?.items)?.find(r => r.requestId === requestId)
    if (row?.state !== 'held' || compareDecimalStrings(row.amount, amount) !== 0 ||
        (row.currency || selectedWallet.value?.currency) !== currency) throw new Error(tr('冻结记录已变化，请重新核对。'))
    await controlApi.releaseWalletHold(teamId, requestId, reason.trim())
    if (current === accountRevision) emit('toast', tr('预付冻结已释放'))
  } catch (e) {
    if (current === accountRevision) emit('toast', e.message, 'danger')
  } finally {
    if (current === accountRevision) {
      await Promise.all([loadWalletHistory(), refreshWallet()])
      if (current === accountRevision) checkingWallet.value = false
    }
  }
}

async function toggleWalletHistory() {
  walletHistOpen.value = !walletHistOpen.value
  if (walletHistOpen.value) await loadWalletHistory()
}

// Key Lookup & 10s Rate History
let ownerRevision = 0
let chartRevision = 0
function clearKeyLookup() {
  ++ownerRevision
  ++chartRevision
  keyOwner.value = rateHistory.value = null
  keyOwnerLoading.value = rateHistoryLoading.value = false
}
watch(lookupKeyId, clearKeyLookup, { flush: 'sync' })

async function lookupOwner() {
  if (!hasPerm('accounts')) return
  const keyId = lookupKeyId.value.trim()
  if (!keyId) { emit('toast', tr('请输入 API Key ID'), 'warn'); return }
  const current = ++ownerRevision
  keyOwner.value = null
  keyOwnerLoading.value = true
  try {
    const owner = await controlApi.getKeyOwner(keyId)
    if (current === ownerRevision && (!owner?.keyId || owner.keyId.toLowerCase() === keyId.toLowerCase())) keyOwner.value = owner
  } catch (e) {
    if (current === ownerRevision) emit('toast', e.message, 'danger')
  } finally {
    if (current === ownerRevision) keyOwnerLoading.value = false
  }
}

async function queryKeyRateHistory() {
  if (!hasPerm('accounts')) return
  const keyId = lookupKeyId.value.trim()
  if (!keyId) { emit('toast', tr('请输入 API Key ID'), 'warn'); return }
  const win = resolveTimeRange(rateRange.value, { timeZone: adminSession.timeZone, alignSeconds: 10 })
  if (win.durationMs <= 0 || win.days > 3) {
    emit('toast', tr('Key 速率历史查询范围必须在 3 天以内'), 'warn')
    return
  }
  rateHistoryLoading.value = true
  const current = ++chartRevision
  try {
    const series = await controlApi.getCustomerRateHistory(keyId, { from: win.from, to: win.to })
    if (current === chartRevision) rateHistory.value = series
  } catch (e) {
    if (current !== chartRevision) return
    rateHistory.value = null
    emit('toast', e.message, 'danger')
  } finally {
    if (current === chartRevision) rateHistoryLoading.value = false
  }
}

const rateChartLabels = computed(() => (rateHistory.value?.items || []).map(b => {
  const t = fmtTime(b.bucketStart)
  const sp = t.indexOf(' ')
  return sp >= 0 ? t.slice(sp + 1) : t
}))

const rateChartSeries = computed(() => {
  const items = rateHistory.value?.items || []
  if (!items.length) return []
  return [
    { name: tr('RPM (折算/分)'), color: '#0071e3', values: items.map(b => b.rpm ?? b.requests ?? null) },
    { name: tr('TPM (千 tokens)'), color: '#34c759', values: items.map(b => b.tpm != null && b.tpm >= 0 ? Number((b.tpm / 1000).toFixed(2)) : null) },
    { name: tr('限流拒绝数'), color: '#ff3b30', values: items.map(b => (b.rejectedRpm ?? 0) + (b.rejectedTpm ?? 0)) },
  ]
})

onMounted(() => {
  load()
  if (props.initialFilter.teamId) openTeam(props.initialFilter.teamId, props.initialFilter.tab)
})
onBeforeUnmount(() => {
  resetAccount()
  clearKeyLookup()
})
const accountsPageMeta = computed(() => {
  const internal = adminSession.sitePreset === 'internal'
  const meta = {
    teams: {
      title: internal ? tr('部门与团队') : tr('签约团队与组织'),
      subtitle: internal
        ? tr('按组织层级管理部门、成员角色、RPM/TPM 限速和模型授权。')
        : tr('管理签约团队与部门组织架构、成员权限、RPM/TPM 限速、预付/后付钱包与模型授权。'),
      count: teamTotal.value,
    },
    users: {
      title: tr('门户用户'),
      subtitle: tr('创建门户账号、维护展示姓名与外部工号，并在账号停用时同步撤销会话与 API Key。'),
      count: userTotal.value,
    },
    personalModels: {
      title: tr('注册默认模型'),
      subtitle: tr('配置新注册个人用户或首次社交登录自动建团时默认授权的公开模型与报价预览。'),
      count: null,
    },
    orgImport: {
      title: tr('组织批量导入'),
      subtitle: tr('通过 CSV 或 JSON 批量导入部门层级、用户与成员归属，先预检再整批原子提交。'),
      count: null,
    },
    keyLookup: {
      title: tr('Key 归属与速率排查'),
      subtitle: tr('按 API Key ID 反查归属用户与团队，并追踪最近 3 天按 10 秒对齐的 RPM / TPM 速率与限流曲线。'),
      count: null,
    },
  }
  return meta[tab.value] || meta.teams
})

watch(() => props.initialFilter, (filter) => {
  const nextTab = resolveAccountsTab(filter)
  if (nextTab !== tab.value) tab.value = nextTab
  if (filter?.teamId) openTeam(filter.teamId, filter.tab)
  else closeAccount()
}, { deep: true })
watch([() => adminSession.pendingWalletEntries, () => adminSession.userId, () => adminSession.mode,
  () => adminSession.signedIn, () => hasPerm('accounts'), () => hasPerm('finance'), () => hasPerm('audit')], () => {
  closeAccount()
  clearKeyLookup()
  if (hasPerm('accounts')) load()
}, { flush: 'sync' })
const newTeamModeOptions = computed(() => teamModeOptions(adminSession.sitePreset === 'internal', hasPerm('finance')))
const creditActionOptions = computed(() => [
  { value: 'keep', label: tr('保持原额度') },
  { value: 'set', label: tr('设定新额度') },
  { value: 'remove', label: tr('取消上限'), disabled: isUnknownSentinel(selectedWallet.value?.creditLimit) },
])
function copyTeamId(id) {
  navigator.clipboard?.writeText(id).catch(() => {})
  emit('toast', tr('已复制 Team ID'), 'info')
}

watch(tab, closeAccount, { flush: 'sync' })
watch([teamPage, teamPageSize], teamList.load)
watch(teamQuery, () => {
  if (teamPage.value !== 1) teamPage.value = 1
  else teamList.load()
})
watch(locale, () => { if (adminSession.mode === 'demo') load() })
watch([userPage, userPageSize], userList.load)
watch([memberPage, memberPageSize], () => {
  if (selectedTeam.value?.id) loadTeamMembers(selectedTeam.value.id)
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ accountsPageMeta.title }}</h1>
        <p>{{ accountsPageMeta.subtitle }}</p>
      </div>
      <div v-if="tab === 'teams' || tab === 'users' || tab === 'personalModels'" style="display: flex; gap: 8px; flex-shrink: 0">
        <ElButton class="btn" @click="tab === 'personalModels' ? personalModels?.refresh() : load()" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
        <ElButton v-if="tab === 'users' && hasPerm('accounts')" class="btn btn-primary" @click="openNewUser()">
          <UserPlus :size="14" :stroke-width="1.8" />
          <span>{{ tr('开户（用户）') }}</span>
        </ElButton>
        <ElButton v-if="tab === 'teams' && hasPerm('accounts')" class="btn btn-primary" :disabled="creatingTeam" @click="openNewTeam">
          <Plus :size="15" :stroke-width="2" />
          <span>{{ adminSession.sitePreset === 'internal' ? tr('新建部门 / 团队') : tr('新建团队') }}</span>
        </ElButton>
      </div>
    </div>

    <div v-if="tab === 'teams'" class="card">
      <div class="card-header">
        <div>
          <h2><Building2 :size="15" /> {{ tr('团队与部门组织架构') }}</h2>
          <div class="sub">{{ tr('按上级部门查看组织层级与成本中心。内部部门只统计用量和采购成本，其他团队按各自的结算方式计费。') }}</div>
        </div>
        <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
          <div class="tabs" style="margin: 0">
            <button class="tab-btn" :class="{ active: teamViewMode === 'list' }" type="button" @click="setTeamView('list')">
              <List :size="13" /> {{ tr('分页列表') }}
            </button>
            <button class="tab-btn" :class="{ active: teamViewMode === 'tree' }" type="button" @click="setTeamView('tree')">
              <GitFork :size="13" /> {{ tr('组织树视图') }}
            </button>
          </div>
        </div>
      </div>

      <div v-if="teamViewMode === 'list'" class="filter-bar table-filters">
        <ElInput
          v-model="teamQuery"
          class="team-search-input"
          :placeholder="tr('搜索团队名称或 ID…')"
          :aria-label="tr('搜索团队名称或 ID…')"
          clearable
        >
          <template #prefix><Search :size="13" aria-hidden="true" /></template>
        </ElInput>
      </div>
      <div v-if="teamViewMode === 'list'" class="table-wrap filtered-table">
        <ElTable class="zw-table" table-layout="auto" :data="teams" row-key="id"
          :empty-text="adminSession.sitePreset === 'internal' ? tr('暂无部门或团队。') : tr('暂无签约团队。')">
          <ElTableColumn :label="tr('团队名称 / 组织信息')">
            <template #default="{ row: t }">
              <div style="font-weight: 600; display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                <span>{{ t.name }}</span>
                <ElTag :type="expiredTeam(t, now) ? 'danger' : t.expiresAt ? 'primary' : 'info'" effect="light" size="small">
                  {{ expiresLabel(t, adminSession.timeZone) }}
                </ElTag>
                <ElTag v-if="t.costCenter" type="info" effect="light" size="small" class="mono">{{ t.costCenter }}</ElTag>
                <ElTag v-if="t.orgDepth > 0" type="primary" effect="light" size="small">L{{ t.orgDepth }}</ElTag>
              </div>
              <div class="team-meta-row">
                <ElTooltip :content="t.id" :disabled="!t.id">
                  <button type="button" class="link-btn mono team-id-chip" :aria-label="tr('复制团队 ID')" @click="copyTeamId(t.id)">
                    <span>{{ t.id.slice(0, 8) }}…{{ t.id.slice(-4) }}</span>
                    <Copy :size="11" aria-hidden="true" />
                  </button>
                </ElTooltip>
                <span v-if="t.externalSourceId || t.externalDeptId" class="mono sub">
                  · {{ tr('目录映射：{0} / {1}', t.externalSourceId, t.externalDeptId) }}
                </span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="showContracts ? tr('客户组 / 成员') : tr('成员人数')">
            <template #default="{ row: t }">
              <ElTooltip
                v-if="t.pricingGroup || t.groupId"
                :content="showContracts ? '' : tr('原有分组和访问、定价规则仍然生效。')"
                :disabled="showContracts"
              >
                <ElTag type="primary" effect="light" size="small" style="margin-right: 6px">
                  {{ showContracts ? t.pricingGroup || t.groupId : tr('已分组') }}
                </ElTag>
              </ElTooltip>
              <ElTag v-if="t.memberCount != null || t.members" type="info" effect="light" size="small" class="num">{{ tr('{0} 成员', t.memberCount ?? t.members.length) }}</ElTag>
              <span v-if="!t.pricingGroup && !t.groupId && t.memberCount == null && !t.members" style="color: var(--text-muted)">—</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('结算方式')">
            <template #default="{ row: t }">
              <ElTag :type="t.billingMode === 'PREPAID' ? 'primary' : 'info'" effect="light" size="small">{{ teamSettlementLabel(t) }}</ElTag>
              <ElTag v-if="t.wallet?.currency" type="info" effect="light" size="small" class="mono" style="margin-left: 4px">{{ t.wallet.currency }}</ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('管理操作')">
            <template #default="{ row: t }">
              <ElButton class="btn btn-sm btn-primary" @click="openTeam(t.id)">
                <SlidersHorizontal :size="13" :stroke-width="1.8" />
                <span>{{ t.internalUse ? tr('成员 / 限速 / 授权') : tr('成员 / 限速 / 钱包') }}</span>
              </ElButton>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>

      <div v-else class="table-wrap">
        <ElAlert v-if="orgTreeTruncated" type="warning" :closable="false" show-icon style="margin: 12px 16px 0; width: auto">
          {{ tr('组织树视图最多加载前 {0} 个部门（当前共 {1} 个），其余部门请切换至「分页列表」查阅。', orgTeams.length, orgTreeTotal) }}
        </ElAlert>
        <ElTable class="zw-table" table-layout="auto" :data="orgTreeRows" row-key="team.id"
          :empty-text="orgTreeLoading ? tr('正在加载组织树…') : tr('暂无组织节点。')">
          <ElTableColumn :label="tr('组织层级 / 部门名称')">
            <template #default="{ row }">
              <div :style="{ paddingLeft: `${row.depth * 22}px`, display: 'flex', alignItems: 'center', gap: '6px', flexWrap: 'wrap' }">
                <span v-if="row.depth > 0" class="mono" style="color: var(--text-muted)">└─</span>
                <span style="font-weight: 600">{{ row.team.name }}</span>
                <ElTag :type="expiredTeam(row.team, now) ? 'danger' : 'info'" effect="light" size="small">{{ expiresLabel(row.team, adminSession.timeZone) }}</ElTag>
                <ElTag v-if="row.childCount > 0" type="info" effect="light" size="small" class="num">{{ tr('{0} 子部门', row.childCount) }}</ElTag>
                <ElTooltip :content="row.team.id" :disabled="!row.team.id">
                  <button type="button" class="link-btn mono team-id-chip" :aria-label="tr('复制团队 ID')" @click="copyTeamId(row.team.id)">
                    <span>{{ row.team.id.slice(0, 8) }}…</span>
                    <Copy :size="11" aria-hidden="true" />
                  </button>
                </ElTooltip>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('成本中心')">
            <template #default="{ row }"><div class="mono">{{ row.team.costCenter || '—' }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('结算方式')">
            <template #default="{ row }">
              <ElTag :type="row.team.billingMode === 'PREPAID' ? 'primary' : 'info'" effect="light" size="small">{{ teamSettlementLabel(row.team) }}</ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('管理操作')">
            <template #default="{ row }">
              <ElButton class="btn btn-sm btn-primary" @click="openTeam(row.team.id)">{{ tr('管理') }}</ElButton>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
      <PaginationBar v-if="teamViewMode === 'list'" v-model:page="teamPage" v-model:page-size="teamPageSize" :total="teamTotal" />
      <ElDisclosure
        v-if="diagnosticTeam"
        class="built-in-teams"
        :title="`${tr('内置团队（{0}）', 1)} · ${explicitDiagnostics(diagnosticTeam) ? tr('仅限单独授权的模型') : tr('默认对全部已上架模型开放')}`"
      >
        <div class="diagnostic-row">
          <strong>{{ teamLabel(diagnosticTeam) }}</strong>
          <ElTag type="primary" effect="light" size="small">{{ tr('内置') }}</ElTag>
          <ElButton size="small" native-type="button" @click="openTeam(diagnosticTeam.id, 'grants')">{{ tr('诊断模型权限') }}</ElButton>
          <ElButton v-if="canReadWallet" size="small" native-type="button" @click="openTeam(diagnosticTeam.id, 'wallet')">
            <Wallet :size="14" />{{ tr('查看额度') }}
          </ElButton>
        </div>
      </ElDisclosure>
    </div>

    <div v-else-if="tab === 'users'" class="card">
      <div class="table-wrap">
        <ElTable class="zw-table" table-layout="auto" :data="users" row-key="id"
          :empty-text="tr('暂无用户。')">
          <ElTableColumn :label="tr('登录名 / 姓名')">
            <template #default="{ row: u }">
              <div style="font-weight: 600">
                {{ u.login }}
                <span v-if="u.displayName" style="font-weight: 400; color: var(--text-secondary); margin-left: 6px">{{ u.displayName }}</span>
              </div>
              <div class="mono sub">{{ u.id }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('状态与凭据')">
            <template #default="{ row: u }">
              <div style="display: flex; gap: 6px; flex-wrap: wrap">
                <ElTag :type="u.status === 'disabled' ? 'danger' : 'success'" effect="light" size="small">
                  {{ u.status === 'disabled' ? tr('已停用') : tr('正常') }}
                </ElTag>
                <ElTag v-if="u.localPasswordEnabled === false" type="primary" effect="light" size="small">{{ tr('仅 SSO / 目录') }}</ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('外部工号')">
            <template #default="{ row: u }"><div class="mono">{{ u.externalId || '—' }}</div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('邮箱 / 手机')">
            <template #default="{ row: u }">
              <div>{{ u.email || '—' }}</div>
              <div v-if="u.phone" class="mono sub">{{ u.phone }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作')">
            <template #default="{ row: u }">
              <ElButton class="btn btn-sm btn-soft" @click="openUserLifecycle(u.id)">
                <UserCog :size="13" /> {{ tr('资料 / 启停') }}
              </ElButton>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
      <PaginationBar v-model:page="userPage" v-model:page-size="userPageSize" :total="userTotal" />
    </div>

    <!-- Bulk Org Import Tab -->
    <template v-else-if="tab === 'personalModels' && hasPerm('accounts')">
      <PricingPreview personal :initial-model="initialFilter.model" :teams="teams" />
      <PersonalModelDefaults ref="personalModels" :initial-model="initialFilter.model" @toast="message => emit('toast', message)" @navigate="emit('navigate', $event)" />
    </template>

    <div v-else-if="tab === 'orgImport'" class="card">
      <div class="card-header">
        <div>
          <h2><Upload :size="15" /> {{ tr('组织架构与成员批量导入（JSON / CSV）') }}</h2>
          <div class="sub">
            {{ tr('单批 1～200 行、原始正文 ≤ 1 MiB；支持') }} <code class="mono">team</code> / <code class="mono">user</code> / <code class="mono">member</code>{{ tr('，先预检（') }}<code class="mono">dryRun=true</code>{{ tr('）再正式提交，任一行错误整批回滚。') }}
          </div>
        </div>
        <div class="filter-bar">
          <div class="tabs" style="margin: 0">
            <button type="button" class="tab-btn" :disabled="orgImportBusy" :class="{ active: orgImportFormat === 'csv' }" @click="orgImportFormat = 'csv'">CSV</button>
            <button type="button" class="tab-btn" :disabled="orgImportBusy" :class="{ active: orgImportFormat === 'json' }" @click="orgImportFormat = 'json'">JSON</button>
          </div>
          <ElButton class="btn btn-sm" :disabled="orgImportBusy" @click="loadOrgSample('csv')">{{ tr('载入 CSV 示例') }}</ElButton>
          <ElButton class="btn btn-sm" :disabled="orgImportBusy" @click="loadOrgSample('json')">{{ tr('载入 JSON 示例') }}</ElButton>
          <label class="btn btn-sm" style="cursor: pointer">
            {{ tr('选择文件') }}
            <input type="file" accept=".csv,.json,text/csv,application/json" :disabled="orgImportBusy" style="display: none" @change="onOrgFileSelected" />
          </label>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
        <ElAlert v-if="internalSite" type="info" :closable="false" show-icon>
          {{ tr('新建内部部门时，在 team 行将 internalUse 设为 true。新部门只统计用量和采购成本，无需充值或设置售价。省略标记时新团队默认预付，既有团队保留原结算方式。') }}
        </ElAlert>
        <ElInput
          v-model="orgImportText"
          :disabled="orgImportBusy"
          :aria-label="tr('组织导入内容')"
          class="mono"
          type="textarea"
          :rows="9"
          :placeholder="orgImportFormat === 'csv' ? tr('首行写字段名，如 type,externalSourceId,externalDeptId,parentExternalDeptId,name,costCenter') : tr('输入 JSON 数组或 { &quot;items&quot;: [...] }')"
        />
        <ElAlert v-if="internalSite" type="warning" :closable="false" show-icon>
          {{ tr('请先预检并核对部门和成员。已向全部团队开放的模型也适用于符合条件的新部门，成员调用会产生采购成本。') }}
        </ElAlert>
        <div style="display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 8px">
          <ElButton native-type="button" :disabled="!orgImportReady" @click="runOrgImport(true)">
            {{ orgImportBusy ? tr('处理中…') : tr('预检') }}
          </ElButton>
          <ElButton type="primary" native-type="button" :disabled="!orgImportReady || (internalSite && !orgImportResult?.dryRun)" @click="runOrgImport(false)">
            {{ orgImportBusy ? tr('提交中…') : tr('正式整批提交') }}
          </ElButton>
        </div>
        <div v-if="orgImportResult" style="display: flex; flex-direction: column; gap: 10px">
          <ElAlert :type="orgImportResult.dryRun ? 'info' : 'success'" :closable="false" show-icon>
            <strong>{{ orgImportResult.dryRun ? tr('预检通过（尚未保存）') : tr('正式导入已提交') }}</strong> {{ tr('· 共 {0} 行', orgImportResult.rowCount) }}
          </ElAlert>
          <div class="table-wrap">
            <ElTable class="zw-table" table-layout="auto" :data="orgImportResult.items || []" :row-key="item => `${item.index}-${item.id}`">
              <ElTableColumn :label="tr('行号')">
                <template #default="{ row: item }"><div class="num">{{ item.index }}</div></template>
              </ElTableColumn>
              <ElTableColumn :label="tr('对象类型')">
                <template #default="{ row: item }">
                  <ElTag type="info" effect="light" size="small">{{ importedType(item) }}</ElTag>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('分配 / 匹配 ID')">
                <template #default="{ row: item }"><div class="mono">{{ item.id }}</div></template>
              </ElTableColumn>
              <ElTableColumn :label="tr('是否有变更')">
                <template #default="{ row: item }">
                  <ElTag :type="item.changed ? 'primary' : 'info'" effect="light" size="small">{{ item.changed ? tr('有变更') : tr('无变化') }}</ElTag>
                </template>
              </ElTableColumn>
            </ElTable>
          </div>
        </div>
      </div>
    </div>

    <!-- Key Owner & 10s Rate Lookup Tab -->
    <div v-else class="card">
      <div class="card-header">
        <div>
          <h3 style="display: inline-flex; align-items: center; gap: 6px"><KeyRound :size="15" /><span>{{ tr('API Key 归属反查与 10 秒窗口速率追踪') }}</span></h3>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ tr('用于线上报障或 429 限流排查：反查 Key 归属用户与团队，并查看最近 3 天内按 10 秒对齐的 RPM / TPM 曲线。') }}</div>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
          <ElInput v-model="lookupKeyId" class="mono" style="width: 280px" :placeholder="tr('输入 Key ID（如 key-uuid）')" autocomplete="off" />
          <TimeRangePicker
            v-model="rateRange"
            align="left"
            :presets="ratePresets"
            :time-zone="adminSession.timeZone"
            :max-days="3"
            :align-seconds="10"
          />
          <ElButton class="btn" :disabled="keyOwnerLoading" @click="lookupOwner">
            <Shield :size="13" /> <span>{{ tr('查 Key 归属') }}</span>
          </ElButton>
          <ElButton class="btn btn-primary" :disabled="rateHistoryLoading" @click="queryKeyRateHistory">
            <Activity :size="13" /> <span>{{ tr('查 10 秒速率') }}</span>
          </ElButton>
        </div>

        <ElAlert v-if="keyOwner" type="info" :closable="false" show-icon>
          <div class="key-owner-row">
            <div style="display: flex; flex-wrap: wrap; gap: 14px">
              <span><strong>{{ tr('Key ID：') }}</strong><code class="mono">{{ keyOwner.keyId || lookupKeyId }}</code></span>
              <span><strong>{{ tr('所属用户：') }}</strong>{{ keyOwner.login || '—' }} (<code class="mono">{{ keyOwner.userId || '—' }}</code>)</span>
              <span><strong>{{ tr('所属团队：') }}</strong>{{ keyOwner.diagnostic ? tr('系统诊断团队') : keyOwner.teamName || '—' }}
                <ElTag v-if="keyOwner.diagnostic" type="primary" effect="light" size="small">{{ tr('内置') }}</ElTag> (<code class="mono">{{ keyOwner.teamId || '—' }}</code>)</span>
              <span v-if="keyOwner.teamAllowsProtocolConversion != null && keyOwner.allowProtocolConversion != null">
                <strong>{{ tr('协议转换') }}</strong> ·
                {{ keyOwner.teamAllowsProtocolConversion ? tr('团队已允许') : tr('团队未允许') }} ·
                {{ keyOwner.allowProtocolConversion ? tr('Key 已允许') : tr('Key 未允许') }}
                <span class="sub">{{ keyOwner.revoked ? tr('此 Key 已撤销') : tr('仅双方都允许且模型已发布转换线路时才可转换。') }}</span>
              </span>
            </div>
            <div style="display: flex; gap: 6px; flex-wrap: wrap">
              <ElButton class="btn btn-sm" @click="openOwnedTeamModal">{{ tr('打开团队设置 / 调限速') }}</ElButton>
              <ElButton v-if="hasPerm('audit')" class="btn btn-sm" @click="hasPerm('audit') && emit('navigate', 'observability', { teamId: keyOwner.teamId, ...resolveTimeRange(rateRange, { timeZone: adminSession.timeZone }) })">{{ tr('去全链路排查') }} <ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
            </div>
          </div>
        </ElAlert>

        <div v-if="rateHistory" style="display: flex; flex-direction: column; gap: 12px">
          <div style="font-size: 12px; color: var(--text-muted)">
            {{ tr('统计窗口：') }}<span class="mono">{{ fmtTime(rateHistory.from) }}</span> ~ <span class="mono">{{ fmtTime(rateHistory.to) }}</span>
            {{ tr('· 粒度 {0} 秒 · 共 {1} 个桶', rateHistory.bucketSeconds || 10, (rateHistory.items || []).length) }}
          </div>
          <MultiSeriesChart
            v-if="rateChartSeries.length"
            :labels="rateChartLabels"
            :series="rateChartSeries"
            unit=""
            :height="200"
          />
          <div class="table-wrap">
            <ElTable class="zw-table" table-layout="auto" :data="(rateHistory.items || []).slice().reverse().slice(0, 30)"
              :empty-text="tr('该窗口内无速率记录。')">
              <ElTableColumn :label="tr('10 秒桶起点')">
                <template #default="{ row: b }"><div class="mono">{{ fmtTime(b.bucketStart) }}</div></template>
              </ElTableColumn>
              <ElTableColumn label="RPM">
                <template #default="{ row: b }"><div class="num">{{ b.rpm ?? b.requests ?? '—' }}</div></template>
              </ElTableColumn>
              <ElTableColumn label="TPM">
                <template #default="{ row: b }">
                  <div class="num">{{ b.tpm != null ? Number(b.tpm).toLocaleString(locale) : '—' }}</div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('RPM 拒收')">
                <template #default="{ row: b }"><div class="num">{{ b.rejectedRpm ?? 0 }}</div></template>
              </ElTableColumn>
              <ElTableColumn :label="tr('TPM 拒收')">
                <template #default="{ row: b }"><div class="num">{{ b.rejectedTpm ?? 0 }}</div></template>
              </ElTableColumn>
            </ElTable>
          </div>
        </div>
      </div>
    </div>

    <EditorDialog ref="accountDialog" class="modal account-dialog" :class="{ 'modal-lg': selectedTeam || detailPanel }"
      @cancel="dismissAccount" @close="!accountDialog?.open && resetAccount()">
      <div v-if="accountLoading || accountError" class="modal-inner">
        <div class="modal-header">
          <h3>{{ accountTask === 'user' ? tr('用户资料') : tr('团队详情') }}</h3>
          <ElButton class="btn btn-ghost btn-icon" :aria-label="tr('关闭')" @click="closeAccount"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <p v-if="accountLoading" role="status">{{ tr('正在读取 {0}…', accountLoading) }}</p>
          <ElAlert v-else type="error" :closable="false" show-icon role="alert">{{ accountError }}</ElAlert>
        </div>
      </div>
      <TeamHandover v-if="detailPanel === 'handover' && selectedTeam" class="account-panel" :team-id="selectedTeam.id" @back="backFromPanel" />
      <KeyImpactDialog v-if="detailPanel === 'disable' && userDetail" class="account-panel" :user="userDetail" :reason="disableReason"
        @applied="impactApplied" @back="backFromPanel" @busy="impactBusy = $event" />
      <div v-if="selectedTeam" v-show="!detailPanel" class="modal-inner">
        <div class="modal-header team-header">
          <div class="team-heading">
            <h3>{{ teamLabel(selectedTeam) }} <ElTag v-if="selectedTeam.diagnostic" type="primary" effect="light" size="small">{{ tr('内置') }}</ElTag></h3>
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-top: 2px">
              <span class="mono" style="color: var(--text-muted)">{{ selectedTeam.id }}</span>
              <ElTag :type="expiredTeam(selectedTeam, now) ? 'danger' : 'primary'" effect="light" size="small">{{ expiresLabel(selectedTeam, adminSession.timeZone) }}</ElTag>
              <ElTag v-if="selectedTeam.costCenter" type="info" effect="light" size="small" class="mono">{{ tr('成本中心 {0}', selectedTeam.costCenter) }}</ElTag>
              <ElTag v-if="selectedTeam.orgDepth > 0" type="primary" effect="light" size="small">{{ tr('层级 L{0}', selectedTeam.orgDepth) }}</ElTag>
              <ElTag v-if="selectedTeam.externalSourceId" type="info" effect="light" size="small" class="mono">{{ selectedTeam.externalSourceId }}:{{ selectedTeam.externalDeptId }}</ElTag>
            </div>
          </div>
          <div class="team-actions">
            <ElButton v-if="!selectedTeam.diagnostic && !selectedTeam.internalUse && hasPerm('accounts')" class="btn btn-soft btn-sm"
              :aria-label="tr('生成客户交付单')" @click="openPanel('handover', $event)">
              <FileText :size="14" /><span>{{ tr('生成客户交付单') }}</span>
            </ElButton>
            <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="dismissAccount">
              <X :size="16" :stroke-width="1.8" />
            </ElButton>
          </div>
        </div>
        <div class="modal-body">
          <TeamDetailSections :internal="selectedTeam.internalUse" :expand="expandDepartmentPolicy" :policy-title="departmentPolicyTitle">
          <template #contract>
          <section v-if="hasPerm('accounts')" class="card" data-team-section="contract" tabindex="-1">
            <div class="card-header"><h3>{{ selectedTeam.internalUse ? tr('部门有效期') : tr('团队有效期') }}</h3></div>
            <div class="card-body">
              <p v-if="selectedTeam.diagnostic" class="hint">{{ tr('系统诊断团队的有效期由系统维护。') }}</p>
              <form v-else class="expiry-fields" @submit.prevent="saveExpiry()">
                <ElCheckbox v-model="expiryForm.neverExpires" class="inline-check" :disabled="savingExpiry">{{ tr('永不过期') }}</ElCheckbox>
                <div v-if="!expiryForm.neverExpires" class="field">
                  <label for="team-expiry-until">{{ tr('到期时间') }}</label>
                  <ElDatePicker
                    id="team-expiry-until"
                    v-model="expiryForm.until"
                    type="datetime"
                    value-format="YYYY-MM-DDTHH:mm:ss"
                    format="YYYY-MM-DD HH:mm:ss"
                    value-on-clear=""
                    :placeholder="tr('选择日期')"
                    :aria-label="tr('到期时间（{0}）', adminSession.timeZone)"
                    :disabled="savingExpiry"
                    :teleported="false"
                    style="width: min(220px, 100%); --el-date-editor-width: min(220px, 100%)"
                  />
                  <span class="field-focus-tip">{{ tr('时区：{0}', adminSession.timeZone) }}</span>
                </div>
                <div class="expiry-actions">
                  <ElButton class="btn btn-primary btn-sm" native-type="submit" :disabled="savingExpiry || !!expiryReview">{{ tr('保存有效期') }}</ElButton>
                </div>
              </form>
              <ElAlert v-if="expiryReview" type="warning" :closable="false" show-icon role="alert" class="wallet-review-alert">
                <div class="wallet-review">
                  <span>{{ tr('截止时间 {0}（{1}）已过。配置生效后将拒绝新调用，仍可登录门户查账。', expiryForm.until, adminSession.timeZone) }}</span>
                  <ElButton class="btn btn-sm" @click="expiryReview = null">{{ tr('取消') }}</ElButton>
                  <ElButton class="btn btn-sm btn-danger" @click="saveExpiry(true)">{{ tr('仍按此时间保存') }}</ElButton>
                </div>
              </ElAlert>
              <p class="hint">{{ selectedTeam.internalUse ? tr('到期后停止新调用，仍可查看历史用量。') : tr('新设置在网关刷新授权后生效。到期仅停止新调用，保留门户查账、在途结算和回款，不改变计费方式。') }}</p>
            </div>
          </section>
          </template>
          <template #funding>
          <ElAlert v-if="selectedTeam.internalUse" type="info" :closable="false" show-icon>{{ internalDepartmentLimits() }}</ElAlert>
          <section v-else-if="canReadWallet" class="card" data-team-section="wallet" tabindex="-1">
            <div class="card-header">
              <h3 style="display: inline-flex; align-items: center; gap: 6px"><Wallet :size="15" :stroke-width="1.8" /><span>{{ tr('钱包与结算方式') }}</span></h3>
              <div v-if="hasPerm('finance') && selectedWallet" style="display: flex; gap: 6px">
                <ElButton v-for="mode in ['PREPAID', 'POSTPAID']" :key="mode" class="btn btn-sm" :class="{ 'btn-primary': selectedWallet.billingMode === mode }"
                  :disabled="!!entryForm?.reference || walletBusy" @click="switchBillingMode(mode)">{{ mode === 'PREPAID' ? tr('预付') : tr('后付') }}</ElButton>
              </div>
            </div>
            <div v-if="!selectedWallet && walletLoading" class="card-body" role="status">{{ tr('正在读取钱包…') }}</div>
            <div v-else-if="!selectedWallet" class="card-body">
              <ElAlert type="error" :closable="false" show-icon role="alert">
                <div class="wallet-review">
                  <span>{{ tr('暂时无法读取钱包，请重试。') }}</span>
                  <ElButton class="btn btn-sm" :disabled="walletBusy" @click="refreshWallet(entryForm ? '' : 'open')">{{ tr('重试') }}</ElButton>
                </div>
              </ElAlert>
            </div>
            <div v-else class="card-body" style="display: flex; flex-direction: column; gap: 12px">
              <ElAlert v-if="walletReview?.kind === 'mode'" type="warning" :closable="false" show-icon role="alert" class="wallet-review-alert">
                <div class="wallet-review">
                  <span>{{ walletReview.message }}</span>
                  <ElButton class="btn btn-sm" @click="walletReview = null">{{ tr('取消') }}</ElButton>
                  <ElButton class="btn btn-sm btn-danger" :disabled="walletBusy" @click="switchBillingMode('POSTPAID', true)">{{ tr('确认切换到后付') }}</ElButton>
                </div>
              </ElAlert>
              <template v-if="selectedWallet.billingMode === 'PREPAID'">
                <div class="num" style="display: flex; gap: 16px; flex-wrap: wrap">
                  <span>{{ tr('币种：') }}<strong>{{ selectedWallet.currency }}</strong></span>
                  <span :title="formatExactDecimal(selectedWallet.balance, selectedWallet.currency)">{{ tr('余额：') }}<strong>{{ formatSummaryMoney(selectedWallet.balance, selectedWallet.currency) }}</strong></span>
                  <span :title="formatExactDecimal(selectedWallet.reserved, selectedWallet.currency)">{{ tr('冻结：') }}<strong>{{ formatSummaryMoney(selectedWallet.reserved, selectedWallet.currency) }}</strong></span>
                  <span :title="formatExactDecimal(selectedWallet.available, selectedWallet.currency)">{{ tr('可用：') }}<strong style="color: var(--accent)">{{ formatSummaryMoney(selectedWallet.available, selectedWallet.currency) }}</strong></span>
                </div>
                <div v-if="hasPerm('finance')" class="wallet-fields">
                  <label for="wallet-reserve-mode" style="font-size: 12.5px; color: var(--text-secondary)">{{ tr('预付冻结模式：') }}</label>
                  <ElSelect
                    id="wallet-reserve-mode"
                    v-model="reserveModeForm"
                    class="wallet-select"
                    :disabled="walletBusy"
                    :aria-label="tr('预付冻结模式：')"
                    :teleported="false"
                    popper-class="zw-select-popper"
                  >
                    <ElOption value="inherit" :label="tr('inherit（跟随全局默认）')" />
                    <ElOption value="strict" :label="tr('strict（严格预扣）')" />
                  </ElSelect>
                  <ElButton class="btn" :disabled="walletBusy || !!entryForm?.reference" @click="savePrepaidReserveMode">{{ tr('保存冻结模式') }}</ElButton>
                </div>
              </template>
              <template v-else>
                <div class="wallet-fields num">
                  <ElTag type="primary" effect="light" size="small">{{ tr('授信后付') }}</ElTag>
                  <span>{{ tr('授信上限') }}　<strong v-if="isUnknownSentinel(selectedWallet.creditLimit)">{{ tr('无限制') }}</strong>
                    <strong v-else :title="formatExactDecimal(selectedWallet.creditLimit, selectedWallet.creditCurrency)">{{ formatSummaryMoney(selectedWallet.creditLimit, selectedWallet.creditCurrency) }}</strong>
                  </span>
                  <span v-if="!isUnknownSentinel(selectedWallet.creditLimit)">{{ tr('已用授信（含冻结）') }}　<strong :title="formatExactDecimal(selectedWallet.creditUsed, selectedWallet.creditCurrency)">{{ formatSummaryMoney(selectedWallet.creditUsed, selectedWallet.creditCurrency) }}</strong></span>
                </div>
                <div v-if="hasPerm('finance')" class="wallet-fields">
                  <ElSegmented v-model="creditForm.action" :options="creditActionOptions" :aria-label="tr('调整授信')" :disabled="walletBusy" />
                  <template v-if="creditForm.action === 'set'">
                    <ElInput v-model="creditForm.creditLimit" class="num" :aria-label="tr('新授信上限')" type="text" inputmode="decimal"
                      :disabled="walletBusy" :placeholder="tr('新额度，可填 0')" maxlength="68" />
                    <ElSegmented v-model="creditForm.creditCurrency" :options="CURRENCY_OPTIONS" :aria-label="tr('授信币种')"
                      :disabled="walletBusy || !!selectedWallet.creditCurrency" />
                  </template>
                  <ElButton class="btn" :disabled="walletBusy || !!entryForm?.reference || creditForm.action === 'keep' || (creditForm.action === 'set' && !creditForm.creditLimit.trim())" @click="savePostpaidCredit()">{{ tr('更新授信上限') }}</ElButton>
                  <ContextTip :title="tr('后付额度与调用规则')" :summary="tr('取消上限需再次确认。设定额度后将按可用授信做预算冻结。')" :sections="postpaidCreditTipSections" :width="420" />
                </div>

                <ElAlert v-if="walletReview?.kind === 'credit'" type="warning" :closable="false" show-icon role="alert" class="wallet-review-alert">
                  <div class="wallet-review">
                    <span>{{ walletReview.message }}</span>
                    <ElButton class="btn btn-sm" @click="walletReview = null">{{ tr('取消') }}</ElButton>
                    <ElButton class="btn btn-sm btn-danger" :disabled="walletBusy" @click="savePostpaidCredit(true)">{{ tr('确认取消授信上限') }}</ElButton>
                  </div>
                </ElAlert>
                <h4>{{ tr('后付账款 · 团队累计') }}</h4>
                <PostpaidSummary :rows="postpaidSummary" :loading="summaryLoading" @retry="refreshSummary" />
              </template>

              <form v-if="hasPerm('finance') && entryForm" class="wallet-entry" @submit.prevent="bookEntry()">
                <ElAlert v-if="entryNotice" type="info" :closable="false" show-icon role="status">{{ entryNotice }}</ElAlert>
                <ElAlert v-if="entryForm.reenter" type="warning" :closable="false" show-icon role="status">
                  {{ tr('上次提交结果未确认。请先核对流水 {0}，如需重试，请重新填写原金额、币种和原因。登记另一笔请先重置。', entryForm.reference) }}
                </ElAlert>
                <div class="wallet-fields">
                  <div class="field">
                    <label for="wallet-entry-amount">{{ entryForm.prepaid ? tr('充值金额') : tr('回款金额') }}</label>
                    <ElInput id="wallet-entry-amount" v-model="entryForm.amount" class="num" type="text" inputmode="decimal" maxlength="68"
                      :disabled="walletBusy || (!!entryForm.reference && !entryForm.reenter)" required :placeholder="tr('输入金额')" />
                    <span v-if="entryForm.prepaid" class="field-focus-tip">{{ tr('填写负数表示扣减余额') }}</span>
                  </div>
                  <div class="field"><label>{{ tr('币种') }}</label>
                    <ElSegmented v-model="entryForm.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('币种')"
                      :disabled="walletBusy || (!!entryForm.reference && !entryForm.reenter) || entryForm.prepaid || !!selectedWallet.creditCurrency" />
                  </div>
                  <div class="field reason">
                    <label for="wallet-entry-reason">{{ tr('原因') }}</label>
                    <ElInput id="wallet-entry-reason" v-model="entryForm.reason" required maxlength="1000" :disabled="walletBusy || (!!entryForm.reference && !entryForm.reenter)" :placeholder="tr('入账说明或银行流水号')" />
                  </div>
                  <ElButton class="btn btn-primary" native-type="submit" :disabled="walletBusy || walletReview?.kind === 'entry'">
                    {{ entryForm.busy ? tr('提交中…') : entryForm.reference ? tr('原号重试') : entryForm.prepaid ? tr('人工入账') : tr('登记回款') }}
                  </ElButton>
                  <ElButton v-if="entryForm.reference" class="btn" :disabled="walletBusy" @click="checkEntry">{{ tr('核对原流水') }}</ElButton>
                  <ElButton class="btn" :disabled="walletBusy" @click="resetEntry()">{{ tr('重置') }}</ElButton>
                </div>
                <ElAlert v-if="walletReview?.kind === 'entry' || walletReview?.kind === 'reset'" type="warning" :closable="false" show-icon role="alert" class="wallet-review-alert">
                  <div class="wallet-review">
                    <strong v-if="entryForm.reference">{{ tr('原流水号 {0}', entryForm.reference) }}</strong>
                    <span>{{ walletReview.message }}</span>
                    <ElButton class="btn btn-sm" @click="walletReview = null">{{ walletReview.kind === 'reset' ? tr('保留原号') : tr('返回修改') }}</ElButton>
                    <ElButton v-if="walletReview.kind === 'reset'" class="btn btn-sm btn-danger" :disabled="walletBusy" @click="resetEntry(true)">{{ tr('确认重置') }}</ElButton>
                    <ElButton v-else class="btn btn-sm btn-primary" :disabled="walletBusy" @click="bookEntry(true)">{{ entryForm.reference ? tr('确认按原号重试') : tr('确认入账') }}</ElButton>
                  </div>
                </ElAlert>
                <ElAlert v-if="entryForm.error" type="error" :closable="false" show-icon role="alert" class="wallet-review-alert">
                  {{ entryForm.error }}
                  <span v-if="entryForm.reference">{{ tr('请先核对流水 {0}。重试会复用此流水号和原始内容。', entryForm.reference) }}</span>
                </ElAlert>
              </form>

              <!-- Wallet Ledger & Reservations Toggle -->
              <div>
                <ElButton class="btn btn-sm" :aria-expanded="walletHistOpen" aria-controls="wallet-history" @click="toggleWalletHistory">
                  {{ walletHistOpen ? tr('收起钱包流水与冻结明细') : tr('查看钱包流水与预付冻结明细') }}
                </ElButton>
              </div>
              <div v-if="walletHistOpen" id="wallet-history" style="display: flex; flex-direction: column; gap: 10px; border-top: 1px solid var(--border-subtle); padding-top: 10px">
                <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
                  <button class="tab-btn" :class="{ active: walletHistTab === 'entries' }" type="button" :disabled="!!holdReview" @click="walletHistTab = 'entries'">{{ tr('资金流水 ({0})', walletPages.entries.total) }}</button>
                  <button class="tab-btn" :class="{ active: walletHistTab === 'reservations' }" type="button" @click="walletHistTab = 'reservations'">{{ tr('预扣冻结 ({0})', walletPages.reservations.total) }}</button>
                  <TimeRangePicker
                    v-model="walletRange"
                    align="left"
                    :presets="walletPresets"
                    :time-zone="adminSession.timeZone"
                    :max-days="93"
                  />
                  <ElSelect
                    v-if="walletHistTab === 'reservations'"
                    v-model="walletFilter.state"
                    class="wallet-state-select"
                    :empty-values="[null, undefined]"
                    :aria-label="tr('状态')"
                    :teleported="false"
                    popper-class="zw-select-popper"
                  >
                    <ElOption value="" :label="tr('全部状态')" />
                    <ElOption value="held" :label="tr('held (冻结中)')" />
                    <ElOption value="review" :label="tr('待核冻结')" />
                    <ElOption value="settled" :label="tr('settled (已核销)')" />
                    <ElOption value="released" :label="tr('released (已释放)')" />
                  </ElSelect>
                  <ElButton class="btn btn-sm" :disabled="walletBusy || walletHistLoading || !!holdReview" @click="loadWalletHistory(true)">{{ tr('查询') }}</ElButton>
                </div>
                <ElAlert v-if="walletTrace && hasPerm('audit')" type="warning" :closable="false" show-icon role="alert" class="wallet-review-alert wallet-trace">
                  <div class="wallet-review">
                    <span>{{ tr('前往全链路诊断查看 {0} 会离开团队详情，未保存的输入将丢失。', walletTrace.requestId) }}</span>
                    <ElButton class="btn btn-sm" @click="walletTrace = null">{{ tr('取消') }}</ElButton>
                    <ElButton class="btn btn-sm btn-primary" @click="inspectWalletRequest(walletTrace, true)">{{ tr('全链路诊断') }} <ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
                  </div>
                </ElAlert>
                <ElAlert v-if="walletHistError" type="error" :closable="false" show-icon role="alert">{{ walletHistError }}</ElAlert>
                <p v-else-if="walletHistLoading" class="sub" role="status">{{ tr('加载中…') }}</p>
                <div class="table-wrap" v-else-if="walletHistTab === 'entries'">
                  <ElTable class="zw-table" table-layout="auto" :data="walletEntries" :row-class-name="requestRowClass"
                    :empty-text="tr('该时间段内无流水记录。')">
                    <ElTableColumn :label="tr('类型')">
                      <template #default="{ row: en }">
                        <ElTag type="info" effect="light" size="small">{{ en.kind }}</ElTag>
                      </template>
                    </ElTableColumn>
                    <ElTableColumn :label="tr('关联单号 / 请求')">
                      <template #default="{ row: en }">
                        <div class="mono" style="font-size: 11.5px">
                          <button v-if="en.requestId && hasPerm('audit')" class="link-btn mono" type="button" @click="inspectWalletRequest(en)">{{ tr('全链路诊断 · {0}', en.requestId) }} <ArrowUpRight :size="14" aria-hidden="true" /></button>
                          <ElTooltip v-else-if="en.requestId" :content="tr('复制请求号')">
                            <button class="link-btn mono" type="button" @click="copyText(en.requestId)">{{ en.requestId }} <Copy :size="13" /></button>
                          </ElTooltip>
                          <span v-else>{{ en.reference || '—' }}</span>
                        </div>
                      </template>
                    </ElTableColumn>
                    <ElTableColumn :label="tr('金额')">
                      <template #default="{ row: en }">
                        <div class="num" style="white-space: nowrap">
                          <ElTooltip :content="formatExactDecimal(en.amount, en.currency || selectedWallet?.currency || 'CNY')">
                            <span>{{ formatChargeMoney(en.amount, en.currency || selectedWallet?.currency || 'CNY', { sentinelUnknown: false }) }}</span>
                          </ElTooltip>
                          <ElButton v-if="isHigherPrecision(en.amount)" class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('复制完整精度')" @click="copyText(en.amount, tr('已复制完整十进制金额'))">
                            <Copy :size="11" />
                          </ElButton>
                        </div>
                      </template>
                    </ElTableColumn>
                    <ElTableColumn :label="tr('原因')">
                      <template #default="{ row: en }"><div style="font-size: 12px">{{ en.reason || '—' }}</div></template>
                    </ElTableColumn>
                    <ElTableColumn :label="tr('时间')">
                      <template #default="{ row: en }">
                        <div class="num" style="white-space: nowrap">{{ fmtTime(en.createTime || en.createdAt) }}</div>
                      </template>
                    </ElTableColumn>
                  </ElTable>
                </div>
                <div class="table-wrap" v-else>
                  <ElTable class="zw-table" table-layout="auto" :data="reservationRows" row-key="key" :span-method="detailRowSpan(5)" :row-class-name="requestRowClass"
                    :empty-text="tr('该时间段内无预扣冻结记录。')">
                    <ElTableColumn :label="tr('请求 ID')">
                      <template #default="{ row: { item: rs, detail } }">
                        <template v-if="detail">
                          <ElAlert v-if="holdReview?.requestId === rs.requestId" type="warning" :closable="false" show-icon class="hold-review">
                            <form class="wallet-review" @submit.prevent="releaseHold">
                              <span>{{ tr('将释放团队「{0}」请求 {1} 的冻结金额 {2} {3}。额度将退回可用余额，迟到费用仍需核对。', teamLabel(selectedTeam), holdReview.requestId, holdReview.currency, holdReview.amount) }}</span>
                              <ElInput v-model="holdReview.reason" type="textarea" :rows="2" required maxlength="1000" :disabled="walletBusy" :aria-label="tr('释放原因')" :placeholder="tr('请填写核查结论与操作原因（将写入审计日志）')" />
                              <ElButton class="btn btn-sm" :disabled="walletBusy" @click="holdReview = null">{{ tr('取消') }}</ElButton>
                              <ElButton class="btn btn-sm btn-danger" native-type="submit" :disabled="walletBusy || !holdReview.reason.trim()">{{ tr('确认释放冻结额度') }}</ElButton>
                            </form>
                          </ElAlert>
                        </template>
                        <template v-else>
                          <div class="mono" style="font-size: 11.5px">
                            <button v-if="hasPerm('audit')" class="link-btn mono" type="button" @click="inspectWalletRequest(rs)">{{ tr('全链路诊断 · {0}', rs.requestId) }} <ArrowUpRight :size="14" aria-hidden="true" /></button>
                            <ElTooltip v-else :content="tr('复制请求号')">
                              <button class="link-btn mono" type="button" @click="copyText(rs.requestId)">{{ rs.requestId }} <Copy :size="13" /></button>
                            </ElTooltip>
                          </div>
                        </template>
                      </template>
                    </ElTableColumn>
                    <ElTableColumn :label="tr('状态')">
                      <template #default="{ row: { item: rs } }">
                        <ElTag :type="rs.state === 'held' ? 'warning' : rs.state === 'settled' ? 'success' : 'info'" effect="light" size="small">{{ rs.state }}</ElTag>
                      </template>
                    </ElTableColumn>
                    <ElTableColumn :label="tr('冻结金额')">
                      <template #default="{ row: { item: rs } }">
                        <ElTooltip :content="formatExactDecimal(rs.amount, rs.currency || selectedWallet?.currency || 'CNY')">
                          <span class="num">{{ formatChargeMoney(rs.amount, rs.currency || selectedWallet?.currency || 'CNY') }}</span>
                        </ElTooltip>
                      </template>
                    </ElTableColumn>
                    <ElTableColumn :label="tr('创建时间')">
                      <template #default="{ row: { item: rs } }">
                        <div class="num">{{ fmtTime(rs.createTime || rs.createdAt) }}</div>
                      </template>
                    </ElTableColumn>
                    <ElTableColumn :label="tr('操作')">
                      <template #default="{ row: { item: rs } }">
                        <ElButton v-if="rs.state === 'held' && hasPerm('finance')" class="btn btn-sm btn-danger" :disabled="walletBusy || walletHistLoading || !!holdReview" @click="reviewHold(rs)">{{ tr('释放冻结') }}</ElButton>
                        <span v-else style="color: var(--text-muted)">—</span>
                      </template>
                    </ElTableColumn>
                  </ElTable>
                </div>
                <PaginationBar v-if="!walletHistError && walletPage.total > 0" :inert="walletHistLoading || walletBusy || !!holdReview"
                  :page="walletPage.page" :page-size="walletPage.size" :total="walletPage.total" :page-size-options="[10,20,50,100]"
                  @update:page="changeWalletPage" @update:page-size="size => changeWalletPage(1, size)" />
              </div>
            </div>
          </section>

          </template>
          <template #limits>
          <section class="card" data-team-section="limits" tabindex="-1">
            <div class="card-header">
              <h3 style="display: inline-flex; align-items: center; gap: 6px"><Gauge :size="15" /><span>{{ selectedTeam.internalUse ? tr('部门限速') : tr('团队级 RPM / TPM 速率上限') }}</span></h3>
            </div>
            <div class="card-body" style="display: flex; flex-direction: column; gap: 8px">
              <ElAlert v-if="!teamRatesKnown" type="warning" :closable="false" show-icon>{{ tr('读取失败，请检查当前权限或刷新。') }}</ElAlert>
              <div v-else class="team-rates">
                <div class="field">
                  <label>{{ selectedTeam.internalUse ? tr('部门 RPM 上限') : tr('团队 RPM 上限') }}</label>
                  <ElInput v-model="teamRateForm.rpmLimit" class="num" type="number" min="-1" :placeholder="tr('留空表示不限')" />
                  <span class="field-focus-tip">{{ tr('留空表示不限') }}</span>
                </div>
                <div class="field">
                  <label>{{ selectedTeam.internalUse ? tr('部门 TPM 上限') : tr('团队 TPM 上限') }}</label>
                  <ElInput v-model="teamRateForm.tpmLimit" class="num" type="number" min="-1" :placeholder="tr('留空表示不限')" />
                  <span class="field-focus-tip">{{ tr('留空表示不限') }}</span>
                </div>
                <ElButton class="btn btn-primary" @click="saveTeamRates">
                  <Save :size="14" /> <span>{{ selectedTeam.internalUse ? tr('保存部门限速') : tr('保存团队限速') }}</span>
                </ElButton>
              </div>
              <ElAlert v-if="rateNotice" type="warning" :closable="false" show-icon>{{ rateNotice }}</ElAlert>
            </div>
          </section>

          </template>
          <template #access>
          <section v-if="!selectedTeam.diagnostic" class="card" data-team-section="members" tabindex="-1">
            <div class="card-header">
              <h3>{{ selectedTeam.internalUse ? tr('部门成员与权限 ({0})', memberTotal) : tr('团队成员与权限 ({0})', memberTotal) }}</h3>
            </div>
            <div class="card-body" style="display: flex; flex-direction: column; gap: 10px">
              <p class="sub">{{ tr('{0}可查看本组 Key 清单和操作记录，管理业务池偏好和协议转换。增删成员、变更角色仍由运营后台办理。', memberAdminRole) }}</p>
              <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
                <div class="member-choice">
                  <CatalogPicker :key="selectedTeam.id" v-model="addMemberUserId" :label="tr('选择门户用户')"
                    name-first :items="memberOptions" :load-page="memberPageOptions" :disabled="addingMember || !!newMemberTarget || !hasPerm('accounts')"
                    :create-kind="hasPerm('accounts') ? 'users' : undefined" @create="openNewUser(true)" />
                </div>
                <ElCheckbox v-model="addMemberIsAdmin" :disabled="addingMember">{{ tr('设为{0}', memberAdminRole) }}</ElCheckbox>
                <ElButton class="btn btn-primary" :disabled="addingMember || !!newMemberTarget || !addMemberUserId || !hasPerm('accounts')" @click="addMember">
                  <UserPlus :size="14" :stroke-width="1.8" />
                  <span>{{ tr('添加成员') }}</span>
                </ElButton>
              </div>
              <NewPortalUser v-if="newMemberTarget === selectedTeam.id" embedded :draft="newUser" :busy="creatingUser" :error="newUserError"
                @cancel="closeNewUser" @submit="createUser" />
              <ElAlert v-if="memberError" type="warning" :closable="false" show-icon role="alert">{{ memberError }}</ElAlert>
              <div class="filter-bar table-filters">
                <ElInput
                  v-model="memberQuery"
                  class="member-search-input"
                  size="small"
                  :aria-label="tr('按登录名 / 显示名 / UUID 搜索…')"
                  :placeholder="tr('登录名、显示名或 UUID')"
                  @keyup.enter="searchTeamMembers"
                >
                  <template #prefix><Search :size="13" /></template>
                </ElInput>
                <ElButton class="btn btn-sm" :disabled="membersLoading" @click="searchTeamMembers">{{ tr('查询') }}</ElButton>
                <ElButton v-if="memberQuery" class="btn btn-sm btn-ghost" @click="memberQuery = ''; searchTeamMembers()">{{ tr('清空') }}</ElButton>
              </div>
              <div class="table-wrap">
                <ElTable class="zw-table" table-layout="auto" :data="memberRows" row-key="key" :span-method="detailRowSpan(3)"
                  :empty-text="membersLoading ? tr('正在加载成员…') : tr('暂无匹配的成员。')">
                  <ElTableColumn :label="tr('成员登录名')">
                    <template #default="{ row: { item: m, detail } }">
                      <template v-if="detail">
                        <div v-if="impactMember === m.id" :id="'impact-' + m.id">
                          <KeyImpactDialog :team="selectedTeam" :user="m" @applied="impactApplied" @back="backFromPanel" @busy="impactBusy = $event" />
                        </div>
                        <div v-if="editingMemberRateId === m.id" :id="'member-rate-' + m.id" style="background: var(--surface-subtle)">
                          <span v-if="memberRateLoading" role="status">{{ tr('加载中…') }}</span>
                          <div v-else style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
                            <span style="font-size: 12px; font-weight: 600">{{ tr('{0} 限速：', m.login) }}</span>
                            <ElInput v-model="memberRateForm.rpmLimit" class="num" type="number" min="-1" style="width: 140px" :placeholder="tr('RPM (空=不限)')" />
                            <ElInput v-model="memberRateForm.tpmLimit" class="num" type="number" min="-1" style="width: 160px" :placeholder="tr('TPM (空=不限)')" />
                            <ElButton class="btn btn-sm btn-primary" @click="saveMemberRates(m.id)">{{ tr('保存') }}</ElButton>
                            <ElButton class="btn btn-sm" @click="editingMemberRateId = ''">{{ tr('取消') }}</ElButton>
                          </div>
                        </div>
                      </template>
                      <template v-else>
                        <div style="font-weight: 500">
                          <div>
                            {{ m.login }}
                            <span v-if="m.displayName" style="font-weight: 400; color: var(--text-secondary); margin-left: 4px">{{ m.displayName }}</span>
                            <ElTag v-if="m.status" :type="m.status === 'disabled' ? 'danger' : 'success'" effect="light" size="small" style="margin-left: 6px">{{ m.status === 'disabled' ? tr('已停用') : tr('正常') }}</ElTag>
                          </div>
                          <div class="mono" style="font-size: 11px; color: var(--text-muted)">{{ m.id }}</div>
                        </div>
                      </template>
                    </template>
                  </ElTableColumn>
                  <ElTableColumn :label="tr('成员角色')">
                    <template #default="{ row: { item: m } }">
                      <div class="member-admin-switch">
                        <ElSwitch
                          :id="`member-admin-${m.id}`"
                          :model-value="Boolean(m.teamAdmin)"
                          :aria-label="tr('「{0}」的{1}权限', m.login, memberAdminRole)"
                          @change="toggleTeamAdmin(m)"
                        />
                        <label :for="`member-admin-${m.id}`">{{ m.teamAdmin ? memberAdminRole : tr('普通成员') }}</label>
                      </div>
                    </template>
                  </ElTableColumn>
                  <ElTableColumn :label="tr('成员限速 / 移出')">
                    <template #default="{ row: { item: m } }">
                      <div style="white-space: nowrap">
                        <ElButton class="btn btn-sm" style="margin-right: 6px" :aria-expanded="editingMemberRateId === m.id" :aria-controls="'member-rate-' + m.id" @click="openMemberRate(m)">
                          <Gauge :size="12" /> <span>{{ tr('成员限速') }}</span>
                        </ElButton>
                        <ElButton v-if="hasPerm('accounts')" class="btn btn-sm btn-danger" :disabled="impactBusy || membersLoading" :aria-expanded="impactMember === m.id" :aria-controls="'impact-' + m.id" @click="inspectMember(m, $event)">{{ selectedTeam.internalUse ? tr('移出部门') : tr('移出团队') }}</ElButton>
                      </div>
                    </template>
                  </ElTableColumn>
                </ElTable>
              </div>
              <PaginationBar
                v-model:page="memberPage"
                v-model:page-size="memberPageSize"
                :total="memberTotal"
                :page-size-options="[10, 20, 50, 100]"
              />
            </div>
          </section>

          <section class="card" data-team-section="grants" tabindex="-1">
            <div class="card-header">
              <h3>{{ selectedTeam.diagnostic ? tr('诊断模型权限') : tr('单独授权的模型') }}</h3>
              <ElButton v-if="hasAnyPerm(['pricing', 'audit'])" ref="quoteTrigger" class="btn btn-soft" :aria-expanded="quoteOpen" aria-controls="team-quote" @click="toggleQuote">
                <Calculator :size="15" aria-hidden="true" /> {{ selectedTeam.internalUse ? tr('核对生效权限') : tr('生效权限与报价试算') }}
              </ElButton>
            </div>
            <p v-if="!selectedTeam.diagnostic && selectedTeam.allowProtocolConversion != null" class="sub team-conversion">
              {{ selectedTeam.allowProtocolConversion ? tr('本组已允许协议转换，仍需 Key 持有人开启并匹配模型的转换线路。') : tr('本组未允许协议转换。{0}可在门户调整。', memberAdminRole) }}
            </p>
            <PricingPreview v-if="quoteOpen && hasAnyPerm(['pricing', 'audit'])" id="team-quote" :key="selectedTeam.id" embedded
              :initial-team-id="selectedTeam.id" :initial-model="selectedTeam.id === initialFilter.teamId ? initialFilter.model : ''"
              :teams="[selectedTeam, ...teams]" :models="selectedTeam.effectiveModels || selectedTeam.models || []" @back="quoteOpen && toggleQuote()" />
            <DiagnosticModelAccess v-if="selectedTeam.diagnostic" :key="selectedTeam.id" :team="selectedTeam" @updated="grantsUpdated" />
            <TeamModelGrants v-else :key="selectedTeam.id + ':' + grantRevision" :team="selectedTeam"
              @updated="grantsUpdated" @toast="(msg, type) => emit('toast', msg, type)" />
          </section>
          </template>
          </TeamDetailSections>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="dismissAccount">{{ tr('关闭') }}</ElButton>
        </div>
      </div>
      <form v-if="accountTask === 'newTeam'" class="modal-inner" @submit.prevent="createTeam()">
        <div class="modal-header">
          <h3>{{ adminSession.sitePreset === 'internal' ? tr('新建部门 / 团队') : tr('新建签约团队') }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="dismissAccount">
            <X :size="16" :stroke-width="1.8" />
          </ElButton>
        </div>
        <div class="modal-body">
          <div class="form-stack">
            <div class="field"><label for="new-team-name">{{ newTeam.billingMode === 'INTERNAL' ? tr('部门名称') : tr('团队名称') }}</label><ElInput id="new-team-name" v-model="newTeam.name" required maxlength="120" /></div>
            <NewTeamTerms :new-team="newTeam" :new-team-mode-options="newTeamModeOptions" :time-zone="adminSession.timeZone"
              :disabled="creatingTeam" @mode-change="onNewTeamModeChange" />
          </div>
          <ElAlert v-if="expiryReview" type="warning" :closable="false" show-icon role="alert" class="wallet-review-alert">
            <div class="wallet-review">
              <span>{{ tr('截止时间 {0}（{1}）已过。配置生效后将拒绝新调用，仍可登录门户查账。', newTeam.until, adminSession.timeZone) }}</span>
              <ElButton class="btn btn-sm" @click="expiryReview = null">{{ tr('取消') }}</ElButton>
              <ElButton class="btn btn-sm btn-danger" @click="createTeam(true)">{{ tr('仍按此时间创建') }}</ElButton>
            </div>
          </ElAlert>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="dismissAccount">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit" :disabled="creatingTeam || !!expiryReview">{{ creatingTeam ? tr('正在创建…') : newTeam.billingMode === 'INTERNAL' ? tr('创建内部部门') : tr('创建团队') }}</ElButton>
        </div>
      </form>
      <div v-if="userDetail" v-show="!detailPanel" class="modal-inner">
        <div class="modal-header">
          <div>
            <h3>{{ tr('用户资料与生命周期 · {0}', userDetail.login) }}</h3>
            <div class="mono sub">{{ userDetail.id }}</div>
          </div>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="dismissAccount">
            <X :size="16" :stroke-width="1.8" />
          </ElButton>
        </div>
        <div class="modal-body">
          <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
            <ElTag :type="userDetail.status === 'disabled' ? 'danger' : 'success'" effect="light" size="small">
              {{ userDetail.status === 'disabled' ? tr('已停用') : tr('正常使用中') }}
            </ElTag>
            <ElTag v-if="userDetail.operatorLinked" type="warning" effect="light" size="small">{{ tr('关联运营账号（变更须具备 accounts + security）') }}</ElTag>
            <ElTag v-if="userDetail.localPasswordEnabled === false" type="primary" effect="light" size="small">{{ tr('未设本地密码') }}</ElTag>
          </div>

          <ElAlert v-if="userDetail.status === 'disabled'" type="error" :closable="false" show-icon>
            {{ tr('停用原因：') }}<strong>{{ userDetail.disabledReason || tr('未填') }}</strong>
            <span v-if="userDetail.disabledAt && !String(userDetail.disabledAt).startsWith('1970-')"> {{ tr('· 停用时间 {0}', fmtTime(userDetail.disabledAt)) }}</span>
          </ElAlert>

          <form style="display: flex; flex-direction: column; gap: 10px" @submit.prevent="saveUserProfile">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('展示姓名') }}</label>
                <ElInput v-model="userProfileForm.displayName" maxlength="120" :placeholder="tr('留空则清除')" />
              </div>
              <div class="field">
                <label>{{ tr('外部工号') }}</label>
                <ElInput v-model="userProfileForm.externalId" class="mono" maxlength="128" :placeholder="tr('如 EMP-1001')" />
                <span class="field-focus-tip">{{ tr('留空则清除') }}</span>
              </div>
              <div class="field">
                <label>{{ tr('邮箱') }}</label>
                <ElInput v-model="userProfileForm.email" type="email" :placeholder="tr('留空清除')" />
              </div>
              <div class="field">
                <label>{{ tr('手机号') }}</label>
                <ElInput v-model="userProfileForm.phone" class="mono" :placeholder="tr('如：{0}', '+8613800138000')" />
              </div>
            </div>
            <div style="display: flex; justify-content: flex-end">
              <ElButton class="btn btn-primary btn-sm" native-type="submit" :disabled="userBusy">
                <Save :size="13" /> {{ userBusy ? tr('保存中…') : tr('保存资料') }}
              </ElButton>
            </div>
          </form>

          <div style="border-top: 1px solid var(--border-subtle); padding-top: 12px; display: flex; flex-direction: column; gap: 8px">
            <template v-if="userDetail.status !== 'disabled'">
              <ElAlert type="warning" :closable="false" show-icon>
                {{ tr('停用账号将在同一事务内撤销该用户的门户与运营会话、普通与诊断 API Key 及路由亲和记录，并停用关联运营资格。') }}
              </ElAlert>
              <div class="disable-account">
                <div class="disable-reason">
                  <label for="disable-account-reason">{{ tr('停用原因') }}</label>
                  <ElInput id="disable-account-reason" v-model="disableReason" :placeholder="tr('如：员工离职 / 安全风险')" />
                </div>
                <ElButton v-if="hasPerm('accounts')" class="btn btn-danger" :disabled="userBusy" @click="openPanel('disable', $event)">
                  {{ tr('停用账号并撤权') }}
                </ElButton>
              </div>
            </template>
            <template v-else>
              <ElAlert type="info" :closable="false" show-icon>
                {{ tr('恢复门户账号后，先前已撤销的会话与 API Key 仍保持失效；{0}', userDetail.operatorLinked ? tr('该用户关联的运营资格不会自动恢复，须由安全管理员单独恢复。') : tr('用户重新登录后可签发新 Key。')) }}
              </ElAlert>
              <div style="display: flex; justify-content: flex-end">
                <ElButton class="btn btn-primary" :disabled="userBusy" @click="restoreUser">
                  {{ tr('恢复门户账号') }}
                </ElButton>
              </div>
            </template>
          </div>
        </div>
      </div>
      <NewPortalUser v-if="accountTask === 'newUser'" :draft="newUser" :busy="creatingUser" :error="newUserError"
        @cancel="closeNewUser" @submit="createUser" />
    </EditorDialog>
  </div>
</template>

<style scoped>
.team-conversion { margin: 10px 16px 0; }
.modal-body > .card { flex-shrink: 0; }
.modal-header { flex-wrap: wrap; gap: 8px; }
.modal-header > div { min-width: 0; overflow-wrap: anywhere; }
.team-header { flex-wrap: nowrap; align-items: flex-start; }
.team-heading { flex: 1 1 auto; min-width: 0; }
.team-heading :is(.mono, .el-tag) { white-space: normal; overflow-wrap: anywhere; }
.team-actions { display: flex; flex: none; align-items: center; gap: 8px; }
.built-in-teams { margin: 12px 16px; width: auto; }
.diagnostic-row { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.diagnostic-row :deep(.el-tag) { margin-right: auto; }
.key-owner-row { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; }
@media (max-width: 540px) {
  .team-actions .btn span { display: none; }
}
.expiry-fields { display: flex; flex-direction: column; align-items: flex-start; gap: 10px; }
.expiry-fields .field { width: 100%; margin: 0; }
.expiry-fields input { max-width: 100%; }
.expiry-actions { display: flex; align-items: center; gap: 8px; }
.wallet-fields { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.team-search-input { width: 220px; }
.member-search-input { width: 220px; }
.team-meta-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-top: 3px; }
.team-id-chip { display: inline-flex; align-items: center; gap: 4px; font-size: 11.5px; color: var(--text-muted); padding: 0; }
.team-id-chip:hover { color: var(--accent); }
.wallet-fields .num { width: 168px; }
.wallet-fields .wallet-select { width: min(210px, 100%); }
.wallet-state-select { width: min(170px, 100%); }
.member-admin-switch { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; }
.member-admin-switch label { cursor: pointer; }
.wallet-fields .currency { width: 80px; }
.wallet-fields .reason { flex: 1 1 180px; }
.wallet-review-alert { margin-top: 8px; }
.wallet-review { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; white-space: normal; overflow-wrap: anywhere; }
.wallet-review > span, .wallet-review > strong { flex: 1 0 100%; white-space: pre-line; }
.wallet-review .btn, .wallet-fields .btn { white-space: normal; }
.hold-review, .account-dialog :deep(.member-impact) {
  position: sticky;
  left: 0;
  width: min(680px, 100vw - 156px);
  white-space: normal;
}
.zw-table :deep(.returned-request td) { background: var(--surface-subtle); }
.account-dialog .card-header, .account-dialog .modal-footer { flex-wrap: wrap; gap: 8px; }
.member-choice { flex: 1 1 228px; min-width: 0; }
.team-rates { display: flex; flex-wrap: wrap; align-items: flex-end; gap: 8px; }
.team-rates .field { flex: 1 1 150px; }
.team-rates .btn { margin-inline-start: auto; }
.disable-account { display: flex; flex-wrap: wrap; align-items: flex-end; justify-content: flex-start; gap: 8px; }
.disable-reason { display: grid; flex: 1 1 288px; min-width: 0; gap: 4px; color: var(--text-secondary); font-size: 12px; }
form .wallet-fields { align-items: flex-end; }
.wallet-fields label { font-size: 12px; color: var(--text-secondary); }
@media (max-width: 520px) {
  .wallet-fields .field:has(input[inputmode="decimal"]), .wallet-fields .el-input.num { width: 100%; }
}
</style>
