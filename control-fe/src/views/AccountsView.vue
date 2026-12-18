<script setup>
import { computed, onMounted, reactive, ref, watch, watchEffect } from 'vue'
import { Activity, Building2, Copy, Gauge, GitFork, KeyRound, List, Plus, RefreshCw, Save, Search, Shield, SlidersHorizontal, Upload, UserCog, UserPlus, Wallet, X } from 'lucide-vue-next'
import PostpaidSummary from '../components/PostpaidSummary.vue'
import PersonalModelDefaults from '../components/PersonalModelDefaults.vue'
import PricingPreview from '../components/PricingPreview.vue'
import KeyImpactDialog from '../components/KeyImpactDialog.vue'
import TeamHandover from '../components/TeamHandover.vue'
import PaginationBar from '../components/PaginationBar.vue'
import MultiSeriesChart from '../components/MultiSeriesChart.vue'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import ContextTip from '../components/ContextTip.vue'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm, uuid } from '../api/client.js'
import { useControlPage } from '../api/useControlPage.js'
import { contextRange } from '../utils/routeContext.js'
import {
  buildOrgTreeRows, createRelativeRange, formatChargeMoney, formatDateTimeLocal, formatExactDecimal, formatSummaryMoney,
  isExactZero, isHigherPrecision, isUnknownSentinel, parseDecimalString, resolveTimeRange,
} from '../utils/format.js'
import { expiredTeam, expiresLabel, expiryPayload } from '../utils/teamOps.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['toast', 'navigate', 'inspect-trace'])

function openOwnedTeamModal() {
  if (!keyOwner.value?.teamId) return
  const matched = teams.value.find(t => t.id === keyOwner.value.teamId)
  if (matched) {
    openTeam(matched.id)
  } else {
    emit('toast', `未在当前页找到团队 ${keyOwner.value.teamName || keyOwner.value.teamId}，请切至「签约团队」查找`, 'info')
  }
}

const tab = ref(props.initialFilter.tab === 'personalModels' && hasPerm('accounts') ? 'personalModels' : 'teams')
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
const userPage = ref(1)
const userPageSize = ref(10)

const onLoadError = error => emit('toast', error.message, 'danger')
const teamList = useControlPage(() => controlApi.getAccountPage('teams', teamPage.value, teamPageSize.value), onLoadError)
const userList = useControlPage(() => controlApi.getAccountPage('users', userPage.value, userPageSize.value), onLoadError)
const { items: teams, total: teamTotal } = teamList
const { items: users, total: userTotal } = userList
const loading = computed(() => teamList.loading.value || userList.loading.value)

const selectedTeam = ref(null)
const selectedWallet = ref(null)
const teamDialog = ref(null)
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
const modelsText = ref('')
const reserveModeForm = ref('inherit')
const creditForm = reactive({ action: 'keep', creditLimit: '', creditCurrency: 'CNY' })
const savingCredit = ref(false)
const postpaidSummary = ref([])
const postpaidCreditTipSections = [
  {
    heading: '后付额度与调用规则',
    ordered: true,
    items: [
      '保持原额度不会改变授信。只有明确选择「取消授信上限」并确认后，才会提交 "-1"。',
      '设置授信上限的后付团队会启用预付同级的严格参数校验与预算冻结。',
      '接入 Claude Code / Codex CLI / OpenCode / WorkBuddy 等客户端时，请在调试台检查参数兼容性。',
    ],
  },
]

// 失败或结果未知时，切去核对流水再回到团队详情，仍按团队和入账类型原号重试。
const entryForm = ref(null)

function freshEntry(wallet) {
  const prepaid = wallet.billingMode === 'PREPAID'
  const currency = prepaid ? wallet.currency : wallet.creditCurrency
  return { prepaid, currency: currency || 'CNY', amount: '', reason: '', reference: '', reenter: false, busy: false, error: '' }
}

function entryKey(teamId, wallet) {
  return `llm_control_entry/${adminSession.mode}/${adminSession.userId}/${teamId}/${wallet.billingMode}`
}

function loadEntry(id, wallet) {
  const key = entryKey(id, wallet)
  const pending = adminSession.pendingWalletEntries.get(key)
  if (pending) return pending
  const form = freshEntry(wallet)
  // Only the idempotency reference survives reload. Bank details and amounts stay in memory.
  if (adminSession.mode === 'live' && adminSession.userId) {
    form.reference = sessionStorage.getItem(key) || ''
    form.reenter = !!form.reference
  }
  return form
}

function forgetEntry(key, entries) {
  entries.delete(key)
  sessionStorage.removeItem(key)
}

// Admin wallet ledger & reservations inside team modal
const walletHistTab = ref('entries') // entries | reservations
const walletRange = ref(contextRange(props.initialFilter, '30d', adminSession.timeZone))
const walletPresets = ['24h', '7d', '30d', '90d', 'today', 'yesterday']
const walletFilter = reactive({ state: '' })
const walletEntries = ref([])
const walletReservations = ref([])
const walletHistLoading = ref(false)
const walletHistOpen = ref(false)

// Team & Member rate limits
const teamRateForm = reactive({ rpmLimit: '', tpmLimit: '' })
const rateNotice = ref('')
const editingMemberRateId = ref('')
const memberRateForm = reactive({ rpmLimit: '', tpmLimit: '' })

// Key Owner & 10s Rate Lookup tab
const lookupKeyId = ref('')
const keyOwner = ref(null)
const keyOwnerLoading = ref(false)
const rateRange = ref(createRelativeRange('30m', adminSession.timeZone))
const ratePresets = ['15m', '30m', '1h', '6h', '24h', '3d', 'today', 'yesterday']
const rateHistory = ref(null)
const rateHistoryLoading = ref(false)

const newTeamDialog = ref(null)
const initialTeam = { name: '', billingMode: 'PREPAID', currency: 'CNY', creditLimit: '', unlimited: false, neverExpires: true, until: '' }
const newTeam = reactive({ ...initialTeam })
const creatingTeam = ref(false)
const expiryForm = reactive({ neverExpires: true, until: '' })
const savingExpiry = ref(false)
const now = ref(Date.now())
const impactDialog = ref(null)

// Refresh the badge at the next visible deadline without polling Control.
onMounted(() => watchEffect(onCleanup => {
  const visible = teamViewMode.value === 'tree' ? orgTeams.value : teams.value
  const deadlines = [...visible, selectedTeam.value].map(team => Date.parse(team?.expiresAt)).filter(at => at > now.value)
  if (!deadlines.length) return
  const delay = Math.min(2_147_483_647, Math.min(...deadlines) - Date.now())
  const timer = setTimeout(() => { now.value = Date.now() }, Math.max(1, delay))
  onCleanup(() => clearTimeout(timer))
}))

const newUserDialog = ref(null)
const newUser = reactive({ login: '', password: '', email: '', phone: '' })

// User lifecycle modal (1A)
const userDialog = ref(null)
const userDetail = ref(null)
const userBusy = ref(false)
const userProfileForm = reactive({ displayName: '', externalId: '', email: '', phone: '' })
const disableReason = ref('')

// Organization bulk import (1B)
const orgImportFormat = ref('csv') // csv | json
const orgImportText = ref('')
const orgImportBusy = ref(false)
const orgImportResult = ref(null)

const ORG_SAMPLE_CSV = `type,externalSourceId,externalDeptId,parentExternalDeptId,name,costCenter
team,hr,engineering,,工程研发部,CC-ENG
team,hr,platform,engineering,平台架构组,CC-ENG-PLAT`

const ORG_SAMPLE_JSON = JSON.stringify({
  items: [
    { type: 'team', externalSourceId: 'hr', externalDeptId: 'engineering', name: '工程研发部', costCenter: 'CC-ENG' },
    { type: 'team', externalSourceId: 'hr', externalDeptId: 'platform', parentExternalDeptId: 'engineering', name: '平台架构组', costCenter: 'CC-ENG-PLAT' },
  ],
}, null, 2)

function limitInputValue(v) {
  if (v === null || v === undefined || Number(v) < 0) return ''
  return String(v)
}

function parseLimitOrClear(raw) {
  const s = String(raw ?? '').trim()
  if (!s) return -1
  const n = Number(s)
  if (!Number.isInteger(n) || n < -1) throw new Error('速率上限必须为非负整数，留空或填 -1 表示不限制')
  return n
}

async function copyText(text, label = '已复制') {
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
    const list = await controlApi.listTeams()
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
  const tasks = [teamList.load(), userList.load()]
  if (teamViewMode.value === 'tree') tasks.push(loadOrgTree())
  await Promise.all(tasks)
}

async function setTeamView(mode) {
  teamViewMode.value = mode
  if (mode === 'tree') await loadOrgTree()
}

async function openUserLifecycle(userId) {
  userBusy.value = true
  try {
    const detail = await controlApi.getUserDetail(userId)
    userDetail.value = detail
    userProfileForm.displayName = detail.displayName || ''
    userProfileForm.externalId = detail.externalId || ''
    userProfileForm.email = detail.email || ''
    userProfileForm.phone = detail.phone || ''
    disableReason.value = ''
    userDialog.value?.showModal()
  } catch (e) {
    emit('toast', e.message || '读取用户详情失败', 'danger')
  } finally {
    userBusy.value = false
  }
}

async function saveUserProfile() {
  if (!userDetail.value) return
  userBusy.value = true
  try {
    await controlApi.patchUserProfile(userDetail.value.id, {
      displayName: userProfileForm.displayName.trim(),
      externalId: userProfileForm.externalId.trim(),
      email: userProfileForm.email.trim(),
      phone: userProfileForm.phone.trim(),
    })
    emit('toast', `已更新用户 ${userDetail.value.login} 资料`)
    userDetail.value = await controlApi.getUserDetail(userDetail.value.id)
    await userList.load()
  } catch (e) {
    emit('toast', e.message || '保存用户资料失败', 'danger')
  } finally {
    userBusy.value = false
  }
}

async function restoreUser() {
  if (!userDetail.value) return
  userBusy.value = true
  try {
    await controlApi.setUserStatus(userDetail.value.id, 'active')
    emit('toast', `已恢复门户账号 ${userDetail.value.login}`)
    userDetail.value = await controlApi.getUserDetail(userDetail.value.id)
    disableReason.value = ''
    await load()
  } catch (e) {
    emit('toast', e.message || '更新用户状态失败', 'danger')
  } finally {
    userBusy.value = false
  }
}

function loadOrgSample(fmt) {
  orgImportFormat.value = fmt
  orgImportText.value = fmt === 'csv' ? ORG_SAMPLE_CSV : ORG_SAMPLE_JSON
  orgImportResult.value = null
}

function onOrgFileSelected(event) {
  const file = event.target?.files?.[0]
  if (!file) return
  if (file.size > 1024 * 1024) {
    emit('toast', '单批导入文件不能超过 1 MiB', 'warn')
    return
  }
  if (file.name.toLowerCase().endsWith('.json')) orgImportFormat.value = 'json'
  else if (file.name.toLowerCase().endsWith('.csv')) orgImportFormat.value = 'csv'
  file.text().then(text => {
    orgImportText.value = text
    orgImportResult.value = null
  }).catch(() => emit('toast', '读取文件失败', 'danger'))
}

async function runOrgImport(dryRun) {
  const raw = orgImportText.value.trim()
  if (!raw) {
    emit('toast', '请先粘贴或上传导入内容', 'warn')
    return
  }
  let payload = raw
  if (orgImportFormat.value === 'json') {
    try {
      payload = JSON.parse(raw)
    } catch {
      emit('toast', 'JSON 格式无法解析，请核对语法', 'danger')
      return
    }
  }
  orgImportBusy.value = true
  try {
    const res = await controlApi.importOrganization(payload, { dryRun, format: orgImportFormat.value })
    orgImportResult.value = res
    emit('toast', dryRun
      ? `组织导入预检通过，共 ${res.rowCount} 行，确认后可提交`
      : `组织导入已提交，共处理 ${res.rowCount} 行`)
    if (!dryRun) await load()
  } catch (e) {
    emit('toast', e.message || '组织批量导入失败（整批已回滚）', 'danger')
  } finally {
    orgImportBusy.value = false
  }
}

function inspectWalletRequest(row) {
  const { from, to } = resolveTimeRange(walletRange.value, { timeZone: adminSession.timeZone })
  emit('inspect-trace', row.requestId, { teamId: selectedTeam.value.id, model: row.publicModel, from, to })
}

async function loadWalletHistory() {
  if (!selectedTeam.value) return
  const win = resolveTimeRange(walletRange.value, { timeZone: adminSession.timeZone })
  if (win.durationMs <= 0 || win.days > 93) {
    emit('toast', '钱包明细查询窗口必须在 93 天以内', 'warn')
    return
  }
  walletHistLoading.value = true
  try {
    const [entries, reservations] = await Promise.all([
      controlApi.listAdminWalletEntries(selectedTeam.value.id, { from: win.from, to: win.to, limit: 100, offset: 0 }).catch(() => []),
      controlApi.listAdminWalletReservations(selectedTeam.value.id, { state: walletFilter.state, from: win.from, to: win.to, limit: 100, offset: 0 }).catch(() => []),
    ])
    walletEntries.value = Array.isArray(entries) ? entries : (entries?.items || [])
    walletReservations.value = Array.isArray(reservations) ? reservations : (reservations?.items || [])
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    walletHistLoading.value = false
  }
}

async function loadTeamMembers(teamId = selectedTeam.value?.id) {
  if (!teamId) return
  membersLoading.value = true
  memberError.value = ''
  try {
    const res = await controlApi.listTeamMembers(teamId, {
      page: memberPage.value,
      size: memberPageSize.value,
      q: memberQuery.value.trim(),
    })
    teamMembers.value = Array.isArray(res?.items) ? res.items : []
    memberTotal.value = Number(res?.total ?? teamMembers.value.length)
  } catch (e) {
    memberError.value = e.message || '加载团队成员失败'
    if (e.status !== 400) emit('toast', memberError.value, 'danger')
  } finally {
    membersLoading.value = false
  }
}

function searchTeamMembers() {
  memberPage.value = 1
  loadTeamMembers()
}

let teamLoad = 0
async function openTeam(id) {
  const loadId = ++teamLoad
  const canReadWallet = hasAnyPerm(['finance', 'audit'])
  try {
    memberPage.value = 1
    memberQuery.value = ''
    memberError.value = ''
    const [detail, wallet, options, teamRates, memberPageRes] = await Promise.all([
      controlApi.getTeam(id),
      canReadWallet ? controlApi.getTeamWallet(id).catch(() => null) : null,
      controlApi.listUsers().catch(() => []),
      controlApi.getTeamRateLimits(id).catch(() => null),
      controlApi.listTeamMembers(id, { page: 1, size: memberPageSize.value, q: '' }).catch(() => null),
    ])
    const summary = wallet?.billingMode === 'POSTPAID'
      ? await controlApi.getPostpaidSummary(id).catch(() => null) : []
    if (loadId !== teamLoad) return
    selectedTeam.value = detail
    expiryForm.neverExpires = !detail.expiresAt
    expiryForm.until = detail.expiresAt ? formatDateTimeLocal(detail.expiresAt, adminSession.timeZone, true) : ''
    selectedWallet.value = wallet
    postpaidSummary.value = summary
    entryForm.value = wallet ? loadEntry(id, wallet) : null
    if (memberPageRes) {
      teamMembers.value = Array.isArray(memberPageRes.items) ? memberPageRes.items : []
      memberTotal.value = Number(memberPageRes.total ?? teamMembers.value.length)
    } else {
      teamMembers.value = detail.members || []
      memberTotal.value = teamMembers.value.length
    }
    modelsText.value = (detail.models || []).join(', ')
    reserveModeForm.value = wallet?.prepaidReserveMode || 'inherit'
    creditForm.action = 'keep'
    creditForm.creditLimit = ''
    creditForm.creditCurrency = wallet?.creditCurrency || wallet?.currency || 'CNY'
    teamRateForm.rpmLimit = limitInputValue(teamRates?.rpmLimit)
    teamRateForm.tpmLimit = limitInputValue(teamRates?.tpmLimit)
    rateNotice.value = ''
    editingMemberRateId.value = ''
    memberOptions.value = Array.isArray(options) ? options : (options?.items || [])
    addMemberUserId.value = memberOptions.value[0]?.id || ''
    addMemberIsAdmin.value = false
    walletHistOpen.value = false
    walletEntries.value = []
    walletReservations.value = []
    teamDialog.value?.showModal()
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

function checkedCurrency(raw) {
  const code = raw.trim().toUpperCase()
  if (code.length !== 3 || [...code].some(c => c < 'A' || c > 'Z')) throw new Error('币种请填写三个英文字母。')
  return code
}

function checkedAmount(value, kind) {
  const text = String(value ?? '').trim()
  const parsed = parseDecimalString(text)
  if (!parsed || text === '.' || text === '+.' || text === '-.' || parsed.intPart.length > 30 || parsed.fracPart.length > 36) {
    throw new Error('请填写有效金额，最多 30 位整数和 36 位小数。')
  }
  if (kind === 'credit' && parsed.negative) throw new Error('授信上限不能为负数。')
  if (kind === 'receipt' && (parsed.negative || isExactZero(text))) throw new Error('回款金额须大于 0。')
  if (kind === 'funding' && isExactZero(text)) throw new Error('充值或扣减金额不能为 0。')
  return text
}

function openNewTeam() {
  Object.assign(newTeam, initialTeam)
  newTeamDialog.value?.showModal()
}

function confirmExpiry(payload) {
  return !payload.expiresAt || Date.parse(payload.expiresAt) > Date.now() ||
    window.confirm('截止时间已过。网关收到本次设置后会拒绝新模型调用，仍可登录门户查账。确认保存？')
}

async function saveExpiry() {
  const team = selectedTeam.value
  if (!team || team.diagnostic || savingExpiry.value || !hasPerm('accounts')) return
  savingExpiry.value = true
  try {
    const payload = expiryPayload(expiryForm, adminSession.timeZone)
    if (!confirmExpiry(payload)) return
    await controlApi.setTeamExpiry(team.id, payload)
    if (team !== selectedTeam.value) return
    team.expiresAt = payload.expiresAt || null
    team.expired = Boolean(team.expiresAt && Date.parse(team.expiresAt) <= Date.now())
    emit('toast', '已保存团队有效期，网关收到新配置后生效。')
    await teamList.load()
    if (teamViewMode.value === 'tree') await loadOrgTree()
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    savingExpiry.value = false
  }
}

async function createTeam() {
  if (creatingTeam.value) return
  creatingTeam.value = true
  try {
    const postpaid = newTeam.billingMode === 'POSTPAID'
    if (postpaid && !hasPerm('finance')) throw new Error('创建后付团队需要财务权限。')
    const payload = { name: newTeam.name.trim(), billingMode: newTeam.billingMode }
    if (!postpaid || !newTeam.unlimited) payload.currency = checkedCurrency(newTeam.currency)
    if (postpaid) payload.creditLimit = newTeam.unlimited ? '-1' : checkedAmount(newTeam.creditLimit, 'credit')
    Object.assign(payload, expiryPayload(newTeam, adminSession.timeZone, true))
    if (!confirmExpiry(payload)) return
    await controlApi.createTeam(payload)
    newTeamDialog.value?.close()
    Object.assign(newTeam, initialTeam)
    await load()
    emit('toast', '团队创建成功')
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    creatingTeam.value = false
  }
}

async function createUser() {
  try {
    await controlApi.createUser({
      login: newUser.login.trim(),
      password: newUser.password,
      email: newUser.email.trim() || null,
      phone: newUser.phone.trim() || null,
    })
    newUserDialog.value?.close()
    newUser.login = ''
    newUser.password = ''
    newUser.email = ''
    newUser.phone = ''
    await load()
    emit('toast', '用户开户成功')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function addMember() {
  if (!selectedTeam.value || !addMemberUserId.value) return
  try {
    await controlApi.addTeamMember(selectedTeam.value.id, addMemberUserId.value, addMemberIsAdmin.value)
    await loadTeamMembers(selectedTeam.value.id)
    emit('toast', '成员已加入团队')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function toggleTeamAdmin(member) {
  try {
    const next = !member.teamAdmin
    await controlApi.addTeamMember(selectedTeam.value.id, member.id, next)
    member.teamAdmin = next
    emit('toast', next ? `已授予 ${member.login} 团队管理员权限` : `已取消 ${member.login} 团队管理员权限`)
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function impactApplied({ teamId, userId, removed }) {
  if (teamId) {
    emit('toast', removed ? '已移出团队并撤销该成员在本团队的 Key' : '已移除手工资格，其他来源仍有效')
    if (selectedTeam.value?.id === teamId) await loadTeamMembers(teamId)
    await teamList.load()
  } else {
    emit('toast', '已停用账号并撤权')
    if (userDetail.value?.id === userId) userDialog.value?.close()
    await load()
  }
}

async function openMemberRate(member) {
  if (editingMemberRateId.value === member.id) {
    editingMemberRateId.value = ''
    return
  }
  editingMemberRateId.value = member.id
  try {
    const cur = await controlApi.getMemberRateLimits(selectedTeam.value.id, member.id)
    memberRateForm.rpmLimit = limitInputValue(cur?.rpmLimit)
    memberRateForm.tpmLimit = limitInputValue(cur?.tpmLimit)
  } catch (e) {
    memberRateForm.rpmLimit = ''
    memberRateForm.tpmLimit = ''
    emit('toast', e.message, 'danger')
  }
}

async function saveTeamRates() {
  rateNotice.value = ''
  try {
    await controlApi.saveTeamRateLimits(selectedTeam.value.id, {
      rpmLimit: parseLimitOrClear(teamRateForm.rpmLimit),
      tpmLimit: parseLimitOrClear(teamRateForm.tpmLimit),
    })
    emit('toast', '团队 RPM / TPM 限速已保存')
  } catch (e) {
    if (e.status === 409) {
      rateNotice.value = '当前网关未开启客户速率计量（HTTP 409），保存被服务端拒绝。'
    }
    emit('toast', e.message, 'danger')
  }
}

async function saveMemberRates(memberId) {
  rateNotice.value = ''
  try {
    await controlApi.saveMemberRateLimits(selectedTeam.value.id, memberId, {
      rpmLimit: parseLimitOrClear(memberRateForm.rpmLimit),
      tpmLimit: parseLimitOrClear(memberRateForm.tpmLimit),
    })
    editingMemberRateId.value = ''
    emit('toast', '成员 RPM / TPM 限速已保存')
  } catch (e) {
    if (e.status === 409) {
      rateNotice.value = '当前网关未开启客户速率计量（HTTP 409），保存被服务端拒绝。'
    }
    emit('toast', e.message, 'danger')
  }
}

async function saveModels() {
  const models = modelsText.value.split(',').map(s => s.trim()).filter(Boolean)
  try {
    await controlApi.setTeamModels(selectedTeam.value.id, models)
    await openTeam(selectedTeam.value.id)
    emit('toast', '团队显式模型授权已更新')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function switchBillingMode(mode) {
  if (selectedWallet.value?.billingMode === mode || entryForm.value?.reference) return
  if (mode === 'POSTPAID' && !window.confirm(`确认将团队「${selectedTeam.value.name}」切换到后付？未设置授信上限时将允许无限制后付。`)) return
  try {
    const cur = mode === 'PREPAID' ? (selectedWallet.value?.currency || 'CNY') : (creditForm.creditCurrency || 'CNY')
    await controlApi.configureWallet(selectedTeam.value.id, mode, cur)
    await openTeam(selectedTeam.value.id)
    await load()
    emit('toast', `已切换为 ${mode}`)
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function savePrepaidReserveMode() {
  try {
    await controlApi.configureWallet(selectedTeam.value.id, 'PREPAID', selectedWallet.value?.currency || 'CNY', {
      prepaidReserveMode: reserveModeForm.value,
    })
    await openTeam(selectedTeam.value.id)
    emit('toast', `预付冻结策略已更新为 ${reserveModeForm.value}`)
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function savePostpaidCredit() {
  if (creditForm.action === 'keep' || savingCredit.value) return
  const { id, name } = selectedTeam.value
  const remove = creditForm.action === 'remove'
  if (remove && !window.confirm(`确认取消团队「${name}」（${id}）的授信上限？后续后付调用将不再受此额度限制。`)) return
  savingCredit.value = true
  try {
    const terms = { billingMode: 'POSTPAID', creditLimit: remove ? '-1' : checkedAmount(creditForm.creditLimit, 'credit') }
    if (!remove) terms.currency = checkedCurrency(creditForm.creditCurrency)
    await controlApi.configureWallet(id, terms)
    if (selectedTeam.value.id === id && teamDialog.value?.open) await openTeam(id)
    emit('toast', remove ? '已取消授信上限' : '后付授信额度已更新')
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    savingCredit.value = false
  }
}

function resetEntry() {
  const form = entryForm.value
  if (form.busy) return
  if (form.reference && !window.confirm('请先核对原流水是否已入账。重置后下次操作会使用新流水号，可能重复入账。确认重置？')) return
  forgetEntry(entryKey(selectedTeam.value.id, selectedWallet.value), adminSession.pendingWalletEntries)
  entryForm.value = freshEntry(selectedWallet.value)
}

async function bookEntry() {
  const form = entryForm.value
  if (!form || form.busy) return
  const team = selectedTeam.value
  const wallet = selectedWallet.value
  const key = entryKey(team.id, wallet)
  const pendingEntries = adminSession.pendingWalletEntries
  form.error = ''
  try {
    const currency = checkedCurrency(form.currency)
    const amount = checkedAmount(form.amount, form.prepaid ? 'funding' : 'receipt')
    const reason = form.reason.trim()
    if (!reason) throw new Error('请填写入账原因或银行流水号。')
    const direction = form.prepaid ? (amount.startsWith('-') ? '预付扣减' : '预付充值') : '后付回款'
    const verify = `团队　${team.name}（${team.id}）\n方向　${direction}\n金额　${currency} ${amount}\n原因　${reason}`
    if (!window.confirm(`${form.reference ? '确认按原流水号重试？' : '确认入账？'}\n\n${verify}`)) return
    form.busy = true
    form.reference ||= uuid()
    pendingEntries.set(key, form)
    if (adminSession.mode === 'live' && adminSession.userId) sessionStorage.setItem(key, form.reference)
    form.reenter = false
    const payload = { currency, amount, reason }
    if (form.prepaid) await controlApi.fundWallet(team.id, form.reference, payload)
    else await controlApi.recordPostpaidReceipt(team.id, form.reference, payload)
    forgetEntry(key, pendingEntries)
    Object.assign(form, freshEntry(wallet))
    if (pendingEntries !== adminSession.pendingWalletEntries) return
    if (entryForm.value === form && teamDialog.value?.open) await openTeam(team.id)
    emit('toast', `${team.name} · ${direction}已入账`)
  } catch (e) {
    form.error = e.message || '提交失败，请核对流水。'
  } finally {
    form.busy = false
  }
}

async function releaseHold(resRow) {
  const reason = window.prompt(`释放请求 ${resRow.requestId} 的预付冻结金额，请填写审计原因：`, '运维核实请求已终止，人工释放冻结')
  if (reason === null) return
  try {
    await controlApi.releaseWalletHold(selectedTeam.value.id, resRow.requestId, reason.trim() || 'manual release')
    await loadWalletHistory()
    selectedWallet.value = await controlApi.getTeamWallet(selectedTeam.value.id).catch(() => selectedWallet.value)
    emit('toast', '预付冻结已释放')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function toggleWalletHistory() {
  walletHistOpen.value = !walletHistOpen.value
  if (walletHistOpen.value) await loadWalletHistory()
}

// Key Lookup & 10s Rate History
async function lookupOwner() {
  const keyId = lookupKeyId.value.trim()
  if (!keyId) { emit('toast', '请输入 API Key ID', 'warn'); return }
  keyOwnerLoading.value = true
  try {
    keyOwner.value = await controlApi.getKeyOwner(keyId)
  } catch (e) {
    keyOwner.value = null
    emit('toast', e.message, 'danger')
  } finally {
    keyOwnerLoading.value = false
  }
}

async function queryKeyRateHistory() {
  const keyId = lookupKeyId.value.trim()
  if (!keyId) { emit('toast', '请输入 API Key ID', 'warn'); return }
  const win = resolveTimeRange(rateRange.value, { timeZone: adminSession.timeZone, alignSeconds: 10 })
  if (win.durationMs <= 0 || win.days > 3) {
    emit('toast', 'Key 速率历史查询范围必须在 3 天以内', 'warn')
    return
  }
  rateHistoryLoading.value = true
  try {
    rateHistory.value = await controlApi.getCustomerRateHistory(keyId, { from: win.from, to: win.to })
  } catch (e) {
    rateHistory.value = null
    emit('toast', e.message, 'danger')
  } finally {
    rateHistoryLoading.value = false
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
    { name: 'RPM (折算/分)', color: '#0071e3', values: items.map(b => b.rpm ?? b.requests ?? null) },
    { name: 'TPM (千 tokens)', color: '#34c759', values: items.map(b => b.tpm != null && b.tpm >= 0 ? Number((b.tpm / 1000).toFixed(2)) : null) },
    { name: '限流拒绝数', color: '#ff3b30', values: items.map(b => (b.rejectedRpm ?? 0) + (b.rejectedTpm ?? 0)) },
  ]
})

onMounted(() => {
  load()
  if (props.initialFilter.teamId) openTeam(props.initialFilter.teamId)
})
watch(() => props.initialFilter.teamId, id => {
  if (id) openTeam(id)
  else { ++teamLoad; teamDialog.value?.close() }
})
watch(() => adminSession.pendingWalletEntries, () => {
  ++teamLoad
  teamDialog.value?.close()
  selectedTeam.value = null
  entryForm.value = null
  load()
})
watch([teamPage, teamPageSize], teamList.load)
watch([userPage, userPageSize], userList.load)
watch([memberPage, memberPageSize], () => {
  if (selectedTeam.value?.id) loadTeamMembers(selectedTeam.value.id)
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>租户与团队管理</h1>
        <p>开户、团队成员与团队管理员权限、RPM/TPM 限速、预付/后付授信钱包流水、模型授权与 Key 归属速率排查。</p>
      </div>
      <div style="display: flex; gap: 8px">
        <button class="btn" type="button" @click="tab === 'personalModels' ? personalModels?.refresh() : load()" :disabled="loading">
          <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
          <span>刷新</span>
        </button>
        <button class="btn" type="button" @click="newUserDialog?.showModal()">
          <UserPlus :size="14" :stroke-width="1.8" />
          <span>开户（用户）</span>
        </button>
        <button v-if="hasPerm('accounts')" class="btn btn-primary" type="button" :disabled="creatingTeam" @click="openNewTeam">
          <Plus :size="15" :stroke-width="2" />
          <span>新建团队</span>
        </button>
      </div>
    </div>

    <div class="tabs">
      <button class="tab-btn" :class="{ active: tab === 'teams' }" type="button" @click="tab = 'teams'">签约团队与组织 ({{ teamTotal }})</button>
      <button class="tab-btn" :class="{ active: tab === 'users' }" type="button" @click="tab = 'users'">门户用户 ({{ userTotal }})</button>
      <button v-if="hasPerm('accounts')" class="tab-btn" :class="{ active: tab === 'personalModels' }" type="button" @click="tab = 'personalModels'">注册默认模型</button>
      <button class="tab-btn" :class="{ active: tab === 'orgImport' }" type="button" @click="tab = 'orgImport'">
        <Upload :size="13" /> 组织批量导入
      </button>
      <button class="tab-btn" :class="{ active: tab === 'keyLookup' }" type="button" @click="tab = 'keyLookup'">Key 归属与 10 秒速率排查</button>
    </div>

    <div v-if="tab === 'teams'" class="card">
      <div class="card-header">
        <div>
          <h2><Building2 :size="15" /> 团队与部门组织架构</h2>
          <div class="sub">团队计费继续按独立钱包结算；支持按父部门展示组织层级与成本中心，并在「成本与大客户分析」按整棵部门子树聚合成本。</div>
        </div>
        <div class="tabs" style="margin: 0">
          <button class="tab-btn" :class="{ active: teamViewMode === 'list' }" type="button" @click="setTeamView('list')">
            <List :size="13" /> 分页列表
          </button>
          <button class="tab-btn" :class="{ active: teamViewMode === 'tree' }" type="button" @click="setTeamView('tree')">
            <GitFork :size="13" /> 组织树视图
          </button>
        </div>
      </div>

      <div v-if="teamViewMode === 'list'" class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>团队名称 / 组织信息</th>
              <th>Team UUID</th>
              <th>客户组 / 成员</th>
              <th>结算方式</th>
              <th style="text-align: right">管理操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="t in teams" :key="t.id">
              <td>
                <div style="font-weight: 600; display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                  <span>{{ t.name }}</span>
                  <span class="badge" :class="expiredTeam(t, now) ? 'badge-danger' : t.expiresAt ? 'badge-info' : ''">
                    {{ expiresLabel(t, adminSession.timeZone) }}
                  </span>
                  <span v-if="t.costCenter" class="badge mono">{{ t.costCenter }}</span>
                  <span v-if="t.orgDepth > 0" class="badge badge-info">L{{ t.orgDepth }}</span>
                </div>
                <div v-if="t.externalSourceId || t.externalDeptId" class="mono sub">
                  目录映射：{{ t.externalSourceId }} / {{ t.externalDeptId }}
                </div>
              </td>
              <td class="mono" style="color: var(--text-muted)">{{ t.id }}</td>
              <td>
                <span v-if="t.pricingGroup || t.groupId" class="badge badge-brand" style="margin-right: 6px">{{ t.pricingGroup || t.groupId }}</span>
                <span v-if="t.memberCount != null || t.members" class="badge num">{{ t.memberCount ?? t.members.length }} 成员</span>
                <span v-if="!t.pricingGroup && !t.groupId && t.memberCount == null && !t.members" style="color: var(--text-muted)">—</span>
              </td>
              <td>
                <span class="badge" :class="t.billingMode === 'PREPAID' ? 'badge-brand' : 'badge-info'">{{ t.billingMode }}</span>
                <span v-if="t.wallet?.currency" class="badge mono" style="margin-left: 4px">{{ t.wallet.currency }}</span>
              </td>
              <td style="text-align: right">
                <button class="btn btn-sm btn-primary" type="button" @click="openTeam(t.id)">
                  <SlidersHorizontal :size="13" :stroke-width="1.8" />
                  <span>成员 / 限速 / 钱包</span>
                </button>
              </td>
            </tr>
            <tr v-if="!teams.length">
              <td colspan="5" class="empty-state">暂无签约团队。</td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-else class="table-wrap">
        <div v-if="orgTreeTruncated" class="alert alert-warn" style="margin: 12px 16px 0">
          组织树视图最多加载前 {{ orgTeams.length }} 个部门（当前共 {{ orgTreeTotal }} 个），其余部门请切换至「分页列表」查阅。
        </div>
        <table class="data-table">
          <thead>
            <tr>
              <th>组织层级 / 部门名称</th>
              <th>成本中心</th>
              <th>结算方式</th>
              <th>Team UUID</th>
              <th style="text-align: right">管理操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in orgTreeRows" :key="row.team.id">
              <td>
                <div :style="{ paddingLeft: `${row.depth * 22}px`, display: 'flex', alignItems: 'center', gap: '6px' }">
                  <span v-if="row.depth > 0" class="mono" style="color: var(--text-muted)">└─</span>
                  <span style="font-weight: 600">{{ row.team.name }}</span>
                  <span class="badge" :class="expiredTeam(row.team, now) ? 'badge-danger' : ''">{{ expiresLabel(row.team, adminSession.timeZone) }}</span>
                  <span v-if="row.childCount > 0" class="badge num">{{ row.childCount }} 子部门</span>
                </div>
              </td>
              <td class="mono">{{ row.team.costCenter || '—' }}</td>
              <td><span class="badge" :class="row.team.billingMode === 'PREPAID' ? 'badge-brand' : 'badge-info'">{{ row.team.billingMode }}</span></td>
              <td class="mono" style="color: var(--text-muted)">{{ row.team.id }}</td>
              <td style="text-align: right">
                <button class="btn btn-sm btn-primary" type="button" @click="openTeam(row.team.id)">管理</button>
              </td>
            </tr>
            <tr v-if="!orgTreeRows.length">
              <td colspan="5" class="empty-state">{{ orgTreeLoading ? '正在加载组织树…' : '暂无组织节点。' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-if="teamViewMode === 'list'" v-model:page="teamPage" v-model:page-size="teamPageSize" :total="teamTotal" />
    </div>

    <div v-else-if="tab === 'users'" class="card">
      <div class="table-wrap">
        <table class="data-table">
          <thead>
            <tr>
              <th>登录名 / 姓名</th>
              <th>状态与凭据</th>
              <th>外部工号</th>
              <th>邮箱 / 手机</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="u in users" :key="u.id">
              <td>
                <div style="font-weight: 600">
                  {{ u.login }}
                  <span v-if="u.displayName" style="font-weight: 400; color: var(--text-secondary); margin-left: 6px">{{ u.displayName }}</span>
                </div>
                <div class="mono sub">{{ u.id }}</div>
              </td>
              <td>
                <div style="display: flex; gap: 6px; flex-wrap: wrap">
                  <span class="badge" :class="u.status === 'disabled' ? 'badge-danger' : 'badge-ok'">
                    {{ u.status === 'disabled' ? '已停用' : '正常' }}
                  </span>
                  <span v-if="u.localPasswordEnabled === false" class="badge badge-info">仅 SSO / 目录</span>
                </div>
              </td>
              <td class="mono">{{ u.externalId || '—' }}</td>
              <td>
                <div>{{ u.email || '—' }}</div>
                <div v-if="u.phone" class="mono sub">{{ u.phone }}</div>
              </td>
              <td style="text-align: right">
                <button class="btn btn-sm btn-soft" type="button" @click="openUserLifecycle(u.id)">
                  <UserCog :size="13" /> 资料 / 启停
                </button>
              </td>
            </tr>
            <tr v-if="!users.length">
              <td colspan="5" class="empty-state">暂无用户。</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="userPage" v-model:page-size="userPageSize" :total="userTotal" />
    </div>

    <!-- Bulk Org Import Tab -->
    <template v-else-if="tab === 'personalModels' && hasPerm('accounts')">
      <PricingPreview personal :initial-model="initialFilter.model" :teams="teams" />
      <PersonalModelDefaults ref="personalModels" @toast="message => emit('toast', message)" />
    </template>

    <div v-else-if="tab === 'orgImport'" class="card">
      <div class="card-header">
        <div>
          <h2><Upload :size="15" /> 组织架构与成员批量导入（JSON / CSV）</h2>
          <div class="sub">
            单批 1～200 行、原始正文 ≤ 1 MiB；支持 <code class="mono">team</code> / <code class="mono">user</code> / <code class="mono">member</code>，先预检（<code class="mono">dryRun=true</code>）再正式提交，任一行错误整批回滚。
          </div>
        </div>
        <div class="filter-bar">
          <div class="tabs" style="margin: 0">
            <button type="button" class="tab-btn" :class="{ active: orgImportFormat === 'csv' }" @click="orgImportFormat = 'csv'">CSV</button>
            <button type="button" class="tab-btn" :class="{ active: orgImportFormat === 'json' }" @click="orgImportFormat = 'json'">JSON</button>
          </div>
          <button type="button" class="btn btn-sm" @click="loadOrgSample('csv')">载入 CSV 示例</button>
          <button type="button" class="btn btn-sm" @click="loadOrgSample('json')">载入 JSON 示例</button>
          <label class="btn btn-sm" style="cursor: pointer">
            选择文件
            <input type="file" accept=".csv,.json,text/csv,application/json" style="display: none" @change="onOrgFileSelected" />
          </label>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 12px">
        <textarea
          v-model="orgImportText"
          class="textarea mono"
          rows="9"
          :placeholder="orgImportFormat === 'csv' ? '首行写字段名，如 type,externalSourceId,externalDeptId,parentExternalDeptId,name,costCenter' : '输入 JSON 数组或 { &quot;items&quot;: [...] }'"
        />
        <div style="display: flex; justify-content: flex-end; gap: 8px">
          <button class="btn" type="button" :disabled="orgImportBusy || !orgImportText.trim()" @click="runOrgImport(true)">
            {{ orgImportBusy ? '处理中…' : '1. 预检（dryRun=true）' }}
          </button>
          <button class="btn btn-primary" type="button" :disabled="orgImportBusy || !orgImportText.trim()" @click="runOrgImport(false)">
            {{ orgImportBusy ? '提交中…' : '2. 正式整批提交（dryRun=false）' }}
          </button>
        </div>
        <div v-if="orgImportResult" style="display: flex; flex-direction: column; gap: 10px">
          <div class="alert" :class="orgImportResult.dryRun ? 'alert-info' : 'alert-ok'" style="margin: 0">
            <strong>{{ orgImportResult.dryRun ? '预检通过（未落库）' : '正式导入已提交' }}</strong> · 共 {{ orgImportResult.rowCount }} 行
          </div>
          <div class="table-wrap">
            <table class="data-table">
              <thead>
                <tr><th>行号</th><th>对象类型</th><th>分配 / 匹配 ID</th><th>是否有变更</th></tr>
              </thead>
              <tbody>
                <tr v-for="item in orgImportResult.items || []" :key="`${item.index}-${item.id}`">
                  <td class="num">{{ item.index }}</td>
                  <td><span class="badge mono">{{ item.type }}</span></td>
                  <td class="mono">{{ item.id }}</td>
                  <td><span class="badge" :class="item.changed ? 'badge-brand' : ''">{{ item.changed ? '有变更' : '无变化' }}</span></td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </div>

    <!-- Key Owner & 10s Rate Lookup Tab -->
    <div v-else class="card">
      <div class="card-header">
        <div>
          <h3 style="display: inline-flex; align-items: center; gap: 6px"><KeyRound :size="15" /><span>API Key 归属反查与 10 秒窗口速率追踪</span></h3>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">用于线上报障或 429 限流排查：反查 Key 归属用户与团队，并查看最近 3 天内按 10 秒对齐的 RPM / TPM 曲线。</div>
        </div>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
          <input v-model="lookupKeyId" class="input mono" style="width: 280px" placeholder="输入 Key ID（如 key-uuid 或 demo-key-01）" />
          <TimeRangePicker
            v-model="rateRange"
            align="left"
            :presets="ratePresets"
            :time-zone="adminSession.timeZone"
            :max-days="3"
            :align-seconds="10"
          />
          <button class="btn" type="button" :disabled="keyOwnerLoading" @click="lookupOwner">
            <Shield :size="13" /> <span>查 Key 归属</span>
          </button>
          <button class="btn btn-primary" type="button" :disabled="rateHistoryLoading" @click="queryKeyRateHistory">
            <Activity :size="13" /> <span>查 10 秒速率</span>
          </button>
        </div>

        <div v-if="keyOwner" class="alert alert-info" style="margin: 0; display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px">
          <div style="display: flex; flex-wrap: wrap; gap: 14px">
            <span><strong>Key ID：</strong><code class="mono">{{ keyOwner.keyId || lookupKeyId }}</code></span>
            <span><strong>所属用户：</strong>{{ keyOwner.login || '—' }} (<code class="mono">{{ keyOwner.userId || '—' }}</code>)</span>
            <span><strong>所属团队：</strong>{{ keyOwner.teamName || '—' }} (<code class="mono">{{ keyOwner.teamId || '—' }}</code>)</span>
          </div>
          <div style="display: flex; gap: 6px; flex-wrap: wrap">
            <button class="btn btn-sm" type="button" @click="openOwnedTeamModal">打开团队设置 / 调限速</button>
            <button class="btn btn-sm" type="button" @click="emit('navigate', 'observability', { teamId: keyOwner.teamId, ...resolveTimeRange(rateRange, { timeZone: adminSession.timeZone }) })">去全链路排查</button>
          </div>
        </div>

        <div v-if="rateHistory" style="display: flex; flex-direction: column; gap: 12px">
          <div style="font-size: 12px; color: var(--text-muted)">
            统计窗口：<span class="mono">{{ fmtTime(rateHistory.from) }}</span> ~ <span class="mono">{{ fmtTime(rateHistory.to) }}</span>
            · 粒度 {{ rateHistory.bucketSeconds || 10 }} 秒 · 共 {{ (rateHistory.items || []).length }} 个桶
          </div>
          <MultiSeriesChart
            v-if="rateChartSeries.length"
            :labels="rateChartLabels"
            :series="rateChartSeries"
            unit=""
            :height="200"
          />
          <div class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>10 秒桶起点</th>
                  <th style="text-align: right">RPM</th>
                  <th style="text-align: right">TPM</th>
                  <th style="text-align: right">RPM 拒收</th>
                  <th style="text-align: right">TPM 拒收</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(b, idx) in (rateHistory.items || []).slice().reverse().slice(0, 30)" :key="idx">
                  <td class="mono">{{ fmtTime(b.bucketStart) }}</td>
                  <td class="num" style="text-align: right">{{ b.rpm ?? b.requests ?? '—' }}</td>
                  <td class="num" style="text-align: right">{{ b.tpm != null ? Number(b.tpm).toLocaleString('zh-CN') : '—' }}</td>
                  <td class="num" style="text-align: right">{{ b.rejectedRpm ?? 0 }}</td>
                  <td class="num" style="text-align: right">{{ b.rejectedTpm ?? 0 }}</td>
                </tr>
                <tr v-if="!(rateHistory.items || []).length"><td colspan="5" class="empty-state">该窗口内无速率记录。</td></tr>
              </tbody>
            </table>
          </div>
        </div>
      </div>
    </div>

    <!-- Team Management Dialog -->
    <dialog ref="teamDialog" class="modal modal-lg" @click.self="teamDialog?.close()">
      <div v-if="selectedTeam" class="modal-inner">
        <div class="modal-header">
          <div>
            <h3>{{ selectedTeam.name }}</h3>
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-top: 2px">
              <span class="mono" style="color: var(--text-muted)">{{ selectedTeam.id }}</span>
              <span class="badge" :class="expiredTeam(selectedTeam, now) ? 'badge-danger' : 'badge-info'">{{ expiresLabel(selectedTeam, adminSession.timeZone) }}</span>
              <span v-if="selectedTeam.costCenter" class="badge mono">成本中心 {{ selectedTeam.costCenter }}</span>
              <span v-if="selectedTeam.orgDepth > 0" class="badge badge-info">层级 L{{ selectedTeam.orgDepth }}</span>
              <span v-if="selectedTeam.externalSourceId" class="badge mono">{{ selectedTeam.externalSourceId }}:{{ selectedTeam.externalDeptId }}</span>
            </div>
          </div>
          <TeamHandover v-if="hasPerm('accounts')" :team-id="selectedTeam.id" />
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="teamDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>
        <div class="modal-body">
          <section v-if="hasPerm('accounts')" class="card">
            <div class="card-header"><h3>团队有效期</h3></div>
            <div class="card-body">
              <p v-if="selectedTeam.diagnostic" class="hint">系统诊断团队的有效期由系统维护。</p>
              <form v-else class="expiry-fields" @submit.prevent="saveExpiry">
                <label><input type="checkbox" v-model="expiryForm.neverExpires" :disabled="savingExpiry" /> 永不过期</label>
                <label v-if="!expiryForm.neverExpires" class="field">到期时间（{{ adminSession.timeZone }}）
                  <input class="input" type="datetime-local" step="1" v-model="expiryForm.until" required :disabled="savingExpiry" />
                </label>
                <button class="btn btn-primary btn-sm" type="submit" :disabled="savingExpiry">保存有效期</button>
              </form>
              <p class="hint">新设置在网关刷新授权后生效。到期仅停止新调用，保留门户查账、在途结算和回款，不改变计费方式。</p>
            </div>
          </section>
          <!-- Wallet Section -->
          <section v-if="hasAnyPerm(['finance', 'audit'])" class="card">
            <div class="card-header">
              <h3 style="display: inline-flex; align-items: center; gap: 6px"><Wallet :size="15" :stroke-width="1.8" /><span>钱包与结算方式</span></h3>
              <div v-if="hasPerm('finance') && selectedWallet" style="display: flex; gap: 6px">
                <button v-for="mode in ['PREPAID', 'POSTPAID']" :key="mode" class="btn btn-sm" :class="{ 'btn-primary': selectedWallet.billingMode === mode }"
                  type="button" :disabled="!!entryForm?.reference || savingCredit" @click="switchBillingMode(mode)">{{ mode === 'PREPAID' ? '预付' : '后付' }}</button>
              </div>
            </div>
            <div v-if="!selectedWallet" class="alert alert-danger" role="alert">钱包加载失败，请重新打开团队详情。</div>
            <div v-else class="card-body" style="display: flex; flex-direction: column; gap: 12px">
              <template v-if="selectedWallet.billingMode === 'PREPAID'">
                <div class="num" style="display: flex; gap: 16px; flex-wrap: wrap">
                  <span>币种：<strong>{{ selectedWallet.currency }}</strong></span>
                  <span :title="formatExactDecimal(selectedWallet.balance, selectedWallet.currency)">余额：<strong>{{ formatSummaryMoney(selectedWallet.balance, selectedWallet.currency) }}</strong></span>
                  <span :title="formatExactDecimal(selectedWallet.reserved, selectedWallet.currency)">冻结：<strong>{{ formatSummaryMoney(selectedWallet.reserved, selectedWallet.currency) }}</strong></span>
                  <span :title="formatExactDecimal(selectedWallet.available, selectedWallet.currency)">可用：<strong style="color: var(--accent)">{{ formatSummaryMoney(selectedWallet.available, selectedWallet.currency) }}</strong></span>
                </div>
                <div v-if="hasPerm('finance')" class="wallet-fields">
                  <label style="font-size: 12.5px; color: var(--text-secondary)">预付冻结模式：</label>
                  <select v-model="reserveModeForm" class="select" style="width: auto">
                    <option value="inherit">inherit（跟随全局默认）</option>
                    <option value="strict">strict（严格预扣）</option>
                  </select>
                  <button class="btn" type="button" @click="savePrepaidReserveMode">保存冻结模式</button>
                </div>
              </template>
              <template v-else>
                <div class="wallet-fields num">
                  <span class="badge badge-info">授信后付</span>
                  <span>授信上限　<strong v-if="isUnknownSentinel(selectedWallet.creditLimit)">无限制</strong>
                    <strong v-else :title="formatExactDecimal(selectedWallet.creditLimit, selectedWallet.creditCurrency)">{{ formatSummaryMoney(selectedWallet.creditLimit, selectedWallet.creditCurrency) }}</strong>
                  </span>
                  <span v-if="!isUnknownSentinel(selectedWallet.creditLimit)">已用授信（含冻结）　<strong :title="formatExactDecimal(selectedWallet.creditUsed, selectedWallet.creditCurrency)">{{ formatSummaryMoney(selectedWallet.creditUsed, selectedWallet.creditCurrency) }}</strong></span>
                </div>
                <div v-if="hasPerm('finance')" class="wallet-fields">
                  <select v-model="creditForm.action" class="select" aria-label="调整授信" :disabled="savingCredit">
                    <option value="keep">保持原额度</option>
                    <option value="set">设定新额度</option>
                    <option value="remove" :disabled="isUnknownSentinel(selectedWallet.creditLimit)">取消授信上限</option>
                  </select>
                  <template v-if="creditForm.action === 'set'">
                    <input v-model="creditForm.creditLimit" class="input num" aria-label="新授信上限" type="text" inputmode="decimal"
                      :disabled="savingCredit" placeholder="新额度，可填 0" maxlength="68" />
                    <input v-model="creditForm.creditCurrency" class="input mono currency" aria-label="授信币种" maxlength="3"
                      :disabled="savingCredit || !!selectedWallet.creditCurrency" />
                  </template>
                  <button class="btn" type="button" :disabled="savingCredit || creditForm.action === 'keep' || (creditForm.action === 'set' && !creditForm.creditLimit.trim())" @click="savePostpaidCredit">更新授信上限</button>
                  <ContextTip title="后付额度与调用规则" summary="取消上限需再次确认。设定额度后将按可用授信做预算冻结。" :sections="postpaidCreditTipSections" :width="420" />
                </div>

                <h4>后付账款 · 团队累计</h4>
                <PostpaidSummary :rows="postpaidSummary" />
              </template>

              <form v-if="hasPerm('finance') && entryForm" @submit.prevent="bookEntry">
                <div v-if="entryForm.reenter" class="alert alert-warning" role="status">
                  上次提交结果未确认。请先核对流水 {{ entryForm.reference }}，如需重试，请重新填写原金额、币种和原因。登记另一笔请先重置。
                </div>
                <div class="wallet-fields">
                  <label class="field">{{ entryForm.prepaid ? '充值金额（负数为扣减）' : '回款金额' }}
                    <input v-model="entryForm.amount" class="input num" type="text" inputmode="decimal" maxlength="68"
                      :disabled="!!entryForm.reference && !entryForm.reenter" required placeholder="输入金额" />
                  </label>
                  <label class="field">币种
                    <input v-model="entryForm.currency" class="input mono currency" required maxlength="3"
                      :disabled="(!!entryForm.reference && !entryForm.reenter) || entryForm.prepaid || !!selectedWallet.creditCurrency" />
                  </label>
                  <label class="field reason">原因
                    <input v-model="entryForm.reason" class="input" required maxlength="1000" :disabled="!!entryForm.reference && !entryForm.reenter" placeholder="入账说明或银行流水号" />
                  </label>
                  <button class="btn btn-primary" type="submit" :disabled="entryForm.busy">
                    {{ entryForm.busy ? '提交中…' : entryForm.reference ? '原号重试' : entryForm.prepaid ? '人工入账' : '登记回款' }}
                  </button>
                  <button class="btn" type="button" :disabled="entryForm.busy" @click="resetEntry">重置</button>
                </div>
                <div v-if="entryForm.error" class="alert alert-danger" role="alert">
                  {{ entryForm.error }}
                  <span v-if="entryForm.reference">请先核对流水 {{ entryForm.reference }}。重试会复用此流水号和原始内容。</span>
                </div>
              </form>

              <!-- Wallet Ledger & Reservations Toggle -->
              <div>
                <button class="btn btn-sm" type="button" @click="toggleWalletHistory">
                  {{ walletHistOpen ? '收起钱包流水与冻结明细' : '查看钱包流水与预付冻结明细' }}
                </button>
              </div>
              <div v-if="walletHistOpen" style="display: flex; flex-direction: column; gap: 10px; border-top: 1px solid var(--border-subtle); padding-top: 10px">
                <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
                  <button class="tab-btn" :class="{ active: walletHistTab === 'entries' }" type="button" @click="walletHistTab = 'entries'">资金流水 ({{ walletEntries.length }})</button>
                  <button class="tab-btn" :class="{ active: walletHistTab === 'reservations' }" type="button" @click="walletHistTab = 'reservations'">预扣冻结 ({{ walletReservations.length }})</button>
                  <TimeRangePicker
                    v-model="walletRange"
                    align="left"
                    :presets="walletPresets"
                    :time-zone="adminSession.timeZone"
                    :max-days="93"
                  />
                  <select v-if="walletHistTab === 'reservations'" v-model="walletFilter.state" class="select" style="width: auto">
                    <option value="">全部状态</option>
                    <option value="held">held (冻结中)</option>
                    <option value="settled">settled (已核销)</option>
                    <option value="released">released (已释放)</option>
                  </select>
                  <button class="btn btn-sm" type="button" :disabled="walletHistLoading" @click="loadWalletHistory">查询</button>
                </div>
                <div class="table-wrap" v-if="walletHistTab === 'entries'">
                  <table class="data-table">
                    <thead><tr><th>类型</th><th>关联单号 / 请求</th><th style="text-align: right">金额</th><th>原因</th><th>时间</th></tr></thead>
                    <tbody>
                      <tr v-for="(en, idx) in walletEntries" :key="idx">
                        <td><span class="badge">{{ en.kind }}</span></td>
                        <td class="mono" style="font-size: 11.5px">
                          <button v-if="en.requestId" class="link-btn mono" type="button" @click="inspectWalletRequest(en)">{{ en.requestId }}</button>
                          <span v-else>{{ en.reference || '—' }}</span>
                        </td>
                        <td class="num" style="text-align: right; white-space: nowrap" :title="formatExactDecimal(en.amount, en.currency || selectedWallet?.currency || 'CNY')">
                          {{ formatChargeMoney(en.amount, en.currency || selectedWallet?.currency || 'CNY', { sentinelUnknown: false }) }}
                          <button v-if="isHigherPrecision(en.amount)" class="btn btn-ghost btn-sm btn-icon" type="button" title="复制完整精度" @click="copyText(en.amount, '已复制完整十进制金额')">
                            <Copy :size="11" />
                          </button>
                        </td>
                        <td style="font-size: 12px">{{ en.reason || '—' }}</td>
                        <td class="num" style="white-space: nowrap">{{ fmtTime(en.createdAt) }}</td>
                      </tr>
                      <tr v-if="!walletEntries.length"><td colspan="5" class="empty-state">该时间段内无流水记录。</td></tr>
                    </tbody>
                  </table>
                </div>
                <div class="table-wrap" v-else>
                  <table class="data-table">
                    <thead><tr><th>请求 ID</th><th>状态</th><th style="text-align: right">冻结金额</th><th>创建时间</th><th style="text-align: right">操作</th></tr></thead>
                    <tbody>
                      <tr v-for="(rs, idx) in walletReservations" :key="idx">
                        <td class="mono" style="font-size: 11.5px"><button class="link-btn mono" type="button" @click="inspectWalletRequest(rs)">{{ rs.requestId }}</button></td>
                        <td><span class="badge" :class="rs.state === 'held' ? 'badge-warn' : rs.state === 'settled' ? 'badge-ok' : ''">{{ rs.state }}</span></td>
                        <td class="num" style="text-align: right" :title="formatExactDecimal(rs.amount, rs.currency || selectedWallet?.currency || 'CNY')">{{ formatChargeMoney(rs.amount, rs.currency || selectedWallet?.currency || 'CNY') }}</td>
                        <td class="num">{{ fmtTime(rs.createdAt) }}</td>
                        <td style="text-align: right">
                          <button v-if="rs.state === 'held' && hasPerm('finance')" class="btn btn-sm btn-danger" type="button" @click="releaseHold(rs)">释放冻结</button>
                          <span v-else style="color: var(--text-muted)">—</span>
                        </td>
                      </tr>
                      <tr v-if="!walletReservations.length"><td colspan="5" class="empty-state">该时间段内无预扣冻结记录。</td></tr>
                    </tbody>
                  </table>
                </div>
              </div>
            </div>
          </section>

          <!-- Team Rate Limits -->
          <section class="card">
            <div class="card-header">
              <h3 style="display: inline-flex; align-items: center; gap: 6px"><Gauge :size="15" /><span>团队级 RPM / TPM 速率上限</span></h3>
            </div>
            <div class="card-body" style="display: flex; flex-direction: column; gap: 8px">
              <div style="display: grid; grid-template-columns: 1fr 1fr auto; gap: 8px; align-items: end">
                <div class="field">
                  <label>团队 RPM 上限（留空表示不限）</label>
                  <input v-model="teamRateForm.rpmLimit" class="input num" type="number" min="-1" placeholder="留空表示不限" />
                </div>
                <div class="field">
                  <label>团队 TPM 上限（留空表示不限）</label>
                  <input v-model="teamRateForm.tpmLimit" class="input num" type="number" min="-1" placeholder="留空表示不限" />
                </div>
                <button class="btn btn-primary" type="button" @click="saveTeamRates">
                  <Save :size="14" /> <span>保存团队限速</span>
                </button>
              </div>
              <div v-if="rateNotice" class="alert alert-warn" style="margin: 0">{{ rateNotice }}</div>
            </div>
          </section>

          <!-- Team Members Section (B11 paginated search) -->
          <section class="card">
            <div class="card-header">
              <h3>团队成员与权限 ({{ memberTotal }})</h3>
              <div style="display: flex; gap: 6px; align-items: center; flex-wrap: wrap">
                <div class="search-field">
                  <Search :size="13" class="search-icon" />
                  <input
                    v-model="memberQuery"
                    class="input search-input"
                    style="width: 220px; height: 30px"
                    placeholder="按登录名 / 显示名 / UUID 搜索…"
                    @keyup.enter="searchTeamMembers"
                  />
                </div>
                <button class="btn btn-sm" type="button" :disabled="membersLoading" @click="searchTeamMembers">查询</button>
                <button v-if="memberQuery" class="btn btn-sm btn-ghost" type="button" @click="memberQuery = ''; searchTeamMembers()">清空</button>
              </div>
            </div>
            <div class="card-body" style="display: flex; flex-direction: column; gap: 10px">
              <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
                <select v-model="addMemberUserId" class="select" style="flex: 1; min-width: 200px">
                  <option v-for="u in memberOptions" :key="u.id" :value="u.id">{{ u.login }} ({{ u.email || u.id.slice(-8) }})</option>
                </select>
                <label style="display: inline-flex; align-items: center; gap: 5px; font-size: 12.5px">
                  <input v-model="addMemberIsAdmin" type="checkbox" /> <span>设为团队管理员</span>
                </label>
                <button class="btn btn-primary" type="button" @click="addMember">
                  <UserPlus :size="14" :stroke-width="1.8" />
                  <span>添加成员</span>
                </button>
              </div>
              <div v-if="memberError" class="alert alert-warn" role="alert" style="margin: 0">{{ memberError }}</div>
              <div class="table-wrap">
                <table class="data-table">
                  <thead>
                    <tr>
                      <th>成员登录名</th>
                      <th>团队管理员 (teamAdmin)</th>
                      <th style="text-align: right">成员限速 / 移出</th>
                    </tr>
                  </thead>
                  <tbody>
                    <template v-for="m in teamMembers" :key="m.id">
                      <tr>
                        <td style="font-weight: 500">
                          <div>
                            {{ m.login }}
                            <span v-if="m.displayName" style="font-weight: 400; color: var(--text-secondary); margin-left: 4px">{{ m.displayName }}</span>
                            <span v-if="m.status" class="badge" :class="m.status === 'disabled' ? 'badge-danger' : 'badge-ok'" style="margin-left: 6px">{{ m.status === 'disabled' ? '已停用' : '正常' }}</span>
                          </div>
                          <div class="mono" style="font-size: 11px; color: var(--text-muted)">{{ m.id }}</div>
                        </td>
                        <td>
                          <label style="display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; cursor: pointer">
                            <input type="checkbox" class="switch" role="switch" :checked="Boolean(m.teamAdmin)" @change="toggleTeamAdmin(m)" />
                            <span>{{ m.teamAdmin ? '团队管理员' : '普通成员' }}</span>
                          </label>
                        </td>
                        <td style="text-align: right; white-space: nowrap">
                          <button class="btn btn-sm" type="button" style="margin-right: 6px" @click="openMemberRate(m)">
                            <Gauge :size="12" /> <span>成员限速</span>
                          </button>
                          <button v-if="hasPerm('accounts')" class="btn btn-sm btn-danger" type="button" @click="impactDialog.open(m, selectedTeam)">移出团队</button>
                        </td>
                      </tr>
                      <tr v-if="editingMemberRateId === m.id">
                        <td colspan="3" style="background: var(--surface-subtle)">
                          <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
                            <span style="font-size: 12px; font-weight: 600">{{ m.login }} 限速：</span>
                            <input v-model="memberRateForm.rpmLimit" class="input num" type="number" min="-1" style="width: 140px" placeholder="RPM (空=不限)" />
                            <input v-model="memberRateForm.tpmLimit" class="input num" type="number" min="-1" style="width: 160px" placeholder="TPM (空=不限)" />
                            <button class="btn btn-sm btn-primary" type="button" @click="saveMemberRates(m.id)">保存</button>
                            <button class="btn btn-sm" type="button" @click="editingMemberRateId = ''">取消</button>
                          </div>
                        </td>
                      </tr>
                    </template>
                    <tr v-if="!teamMembers.length"><td colspan="3" class="empty-state">{{ membersLoading ? '正在加载成员…' : '暂无匹配的团队成员。' }}</td></tr>
                  </tbody>
                </table>
              </div>
              <PaginationBar
                v-model:page="memberPage"
                v-model:page-size="memberPageSize"
                :total="memberTotal"
                :page-size-options="[10, 20, 50, 100]"
              />
            </div>
          </section>

          <section class="card">
            <div class="card-header">
              <h3>显式模型授权（逗号分隔公开模型名）</h3>
              <PricingPreview :initial-team-id="selectedTeam.id" :initial-model="initialFilter.model"
                              :teams="[selectedTeam, ...teams]" :models="selectedTeam.models || []" />
            </div>
            <div class="card-body" style="display: flex; gap: 8px; align-items: center">
              <input v-model="modelsText" class="input mono" placeholder="deepseek-v4-pro, qwen4-max" />
              <button class="btn btn-primary" type="button" @click="saveModels">
                <Save :size="14" :stroke-width="1.8" />
                <span>保存授权</span>
              </button>
            </div>
          </section>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="teamDialog?.close()">关闭</button>
        </div>
      </div>
    </dialog>

    <KeyImpactDialog ref="impactDialog" @applied="impactApplied" />

    <dialog ref="newTeamDialog" class="modal" @click.self="newTeamDialog?.close()">
      <form class="modal-inner" @submit.prevent="createTeam">
        <div class="modal-header">
          <h3>新建签约团队</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="newTeamDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>
        <div class="modal-body">
          <div class="field"><label for="new-team-name">团队名称</label><input id="new-team-name" v-model="newTeam.name" class="input" required maxlength="120" /></div>
          <div class="expiry-fields">
            <label><input type="checkbox" v-model="newTeam.neverExpires" /> 永不过期</label>
            <label v-if="!newTeam.neverExpires" class="field">到期时间（{{ adminSession.timeZone }}）
              <input class="input" type="datetime-local" step="1" v-model="newTeam.until" required />
            </label>
          </div>
          <p v-if="!newTeam.neverExpires" class="hint">到期停止新调用，仍可登录查账。</p>
          <div class="form-grid">
            <div class="field">
              <label for="new-team-mode">结算方式</label>
              <select id="new-team-mode" v-model="newTeam.billingMode" class="select" @change="newTeam.unlimited = false">
                <option value="PREPAID">预付（默认零余额钱包）</option>
                <option value="POSTPAID" :disabled="!hasPerm('finance')">后付{{ hasPerm('finance') ? '（授信）' : '（需要财务权限）' }}</option>
              </select>
            </div>
            <div v-if="newTeam.billingMode === 'PREPAID' || !newTeam.unlimited" class="field">
              <label for="new-team-currency">{{ newTeam.billingMode === 'PREPAID' ? '钱包币种' : '授信币种' }}（3 个英文字母）</label>
              <input id="new-team-currency" v-model="newTeam.currency" class="input mono" maxlength="3" required />
            </div>
          </div>
          <div v-if="newTeam.billingMode === 'POSTPAID'" class="field">
            <label for="new-team-credit">授信上限</label>
            <input id="new-team-credit" v-model="newTeam.creditLimit" class="input num" type="text" inputmode="decimal"
              placeholder="输入额度，可填 0" maxlength="68" :disabled="newTeam.unlimited" :required="!newTeam.unlimited" />
            <label><input v-model="newTeam.unlimited" type="checkbox" /> 无限制</label>
            <div v-if="newTeam.unlimited" class="alert alert-warn" role="status">此团队可持续后付，系统不会按授信上限拦截调用。</div>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="newTeamDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit" :disabled="creatingTeam">{{ creatingTeam ? '正在创建…' : '创建团队' }}</button>
        </div>
      </form>
    </dialog>

    <dialog ref="userDialog" class="modal" @click.self="userDialog?.close()">
      <div v-if="userDetail" class="modal-inner">
        <div class="modal-header">
          <div>
            <h3>用户资料与生命周期 · {{ userDetail.login }}</h3>
            <div class="mono sub">{{ userDetail.id }}</div>
          </div>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="userDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>
        <div class="modal-body">
          <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
            <span class="badge" :class="userDetail.status === 'disabled' ? 'badge-danger' : 'badge-ok'">
              {{ userDetail.status === 'disabled' ? '已停用' : '正常使用中' }}
            </span>
            <span v-if="userDetail.operatorLinked" class="badge badge-warn">关联运营账号（变更须具备 accounts + security）</span>
            <span v-if="userDetail.localPasswordEnabled === false" class="badge badge-info">未设本地密码</span>
          </div>

          <div v-if="userDetail.status === 'disabled'" class="alert alert-danger" style="margin: 0">
            停用原因：<strong>{{ userDetail.disabledReason || '未填' }}</strong>
            <span v-if="userDetail.disabledAt && !String(userDetail.disabledAt).startsWith('1970-')"> · 停用时间 {{ fmtTime(userDetail.disabledAt) }}</span>
          </div>

          <form style="display: flex; flex-direction: column; gap: 10px" @submit.prevent="saveUserProfile">
            <div class="form-grid">
              <div class="field">
                <label>展示姓名（displayName）</label>
                <input v-model="userProfileForm.displayName" class="input" maxlength="120" placeholder="留空则清除" />
              </div>
              <div class="field">
                <label>外部工号（externalId）</label>
                <input v-model="userProfileForm.externalId" class="input mono" maxlength="128" placeholder="EMP-1001（留空清除）" />
              </div>
              <div class="field">
                <label>邮箱</label>
                <input v-model="userProfileForm.email" class="input" type="email" placeholder="留空清除" />
              </div>
              <div class="field">
                <label>手机号</label>
                <input v-model="userProfileForm.phone" class="input mono" placeholder="+8613800138000" />
              </div>
            </div>
            <div style="display: flex; justify-content: flex-end">
              <button class="btn btn-primary btn-sm" type="submit" :disabled="userBusy">
                <Save :size="13" /> {{ userBusy ? '保存中…' : '保存资料' }}
              </button>
            </div>
          </form>

          <div style="border-top: 1px solid var(--border-subtle); padding-top: 12px; display: flex; flex-direction: column; gap: 8px">
            <template v-if="userDetail.status !== 'disabled'">
              <div class="alert alert-warn" style="margin: 0">
                停用账号将在同一事务内撤销该用户的门户与运营会话、普通与诊断 API Key 及路由亲和记录，并停用关联运营资格。
              </div>
              <div style="display: flex; gap: 8px; flex-wrap: wrap">
                <input v-model="disableReason" class="input" style="flex: 1" placeholder="填写停用原因（如：员工离职 / 安全风险）" />
                <button v-if="hasPerm('accounts')" class="btn btn-danger" type="button" :disabled="userBusy" @click="impactDialog.open(userDetail, null, disableReason)">
                  停用账号并撤权
                </button>
              </div>
            </template>
            <template v-else>
              <div class="alert alert-info" style="margin: 0">
                恢复门户账号后，先前已撤销的会话与 API Key 仍保持失效；{{ userDetail.operatorLinked ? '该用户关联的运营资格不会自动恢复，须由 security 管理员单独恢复。' : '用户重新登录后可签发新 Key。' }}
              </div>
              <div style="display: flex; justify-content: flex-end">
                <button class="btn btn-primary" type="button" :disabled="userBusy" @click="restoreUser">
                  恢复门户账号
                </button>
              </div>
            </template>
          </div>
        </div>
      </div>
    </dialog>

    <dialog ref="newUserDialog" class="modal" @click.self="newUserDialog?.close()">
      <form class="modal-inner" @submit.prevent="createUser">
        <div class="modal-header">
          <h3>创建门户用户</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="newUserDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field"><label>登录名 (login)</label><input v-model="newUser.login" class="input" required maxlength="80" /></div>
            <div class="field"><label>初始密码（至少 12 位）</label><input v-model="newUser.password" class="input" type="password" required minlength="12" /></div>
            <div class="field"><label>邮箱（可选）</label><input v-model="newUser.email" class="input" type="email" /></div>
            <div class="field"><label>手机号（可选，+开头）</label><input v-model="newUser.phone" class="input mono" placeholder="+8613800138000" /></div>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="newUserDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit">开户</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.modal-body > .card { flex-shrink: 0; }
.modal-header { flex-wrap: wrap; gap: 8px; }
.modal-header > div { min-width: 0; overflow-wrap: anywhere; }
.expiry-fields { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.expiry-fields .field { flex: 1 1 230px; margin: 0; }
.expiry-fields input { max-width: 100%; }
.wallet-fields { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.wallet-fields .select, .wallet-fields .num { width: 168px; }
.wallet-fields .currency { width: 80px; }
.wallet-fields .reason { flex: 1 1 180px; }
form .wallet-fields { align-items: flex-end; }
.wallet-fields label { font-size: 12px; color: var(--text-secondary); }
</style>
