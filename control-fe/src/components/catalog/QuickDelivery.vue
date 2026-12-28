<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, toRef, watch } from 'vue'
import { AlertTriangle, ArrowUpRight, ChevronLeft, ChevronUp, Copy, Plus, RefreshCw } from 'lucide-vue-next'
import { adminSession, controlApi, hasAnyPerm, hasPerm } from '../../api/client.js'
import { locale, tr } from '../../i18n/index.js'
import { configuredPreset, credentials, memberBills, ordinaryTeam, probeEvidence, published, quoteEvidence, selection, teamWithMember, tenantEvidence, validEndpoint } from '../../utils/firstSteps.js'
import { containsModelSecret, createRelativeRange, resolveTimeRange } from '../../utils/format.js'
import { expiresLabel, newTeamDraft, newTeamPayload, settlement, teamModeOptions } from '../../utils/teamOps.js'
import { deliveryProtocols, preparationTarget, samePreparation, sameProbeTarget } from '../../utils/deliveryPreparation.js'
import { routeHash } from '../../utils/routeContext.js'
import { internalDepartmentLimits } from '../../utils/teamLabel.js'
import { useWorkspace } from '../../utils/workspace.js'
import ProbePreparation from './ProbePreparation.vue'
import PrepareModelLimits from './PrepareModelLimits.vue'
import PricingPreparation from '../PricingPreparation.vue'
import PrepareDiagnosticTeam from '../PrepareDiagnosticTeam.vue'
import NewPortalUser from '../NewPortalUser.vue'
import NewTeamTerms from '../NewTeamTerms.vue'
import StorefrontReadiness from '../StorefrontReadiness.vue'
import ProbeConfirmation from '../ProbeConfirmation.vue'
import CatalogPicker from './CatalogPicker.vue'
import TeamModelGrants from './TeamModelGrants.vue'
import { publicationChange, verifyMixedPreview } from './publicationDraft.js'
import MixedRoutesPreview from './MixedRoutesPreview.vue'
import { availableMembers, publicationPage, customerTeamPage } from './routingChoices.js'
import { readEndpoint, searchCatalog, validating } from './quickConnect.js'
import { CURRENCY_OPTIONS, ElAlert, ElButton, ElInput, ElOption, ElSegmented, ElSelect, ElTag } from '../../utils/ui.js'

const packages = useWorkspace()
const props = defineProps({ initialTarget: { type: Object, required: true }, initialSection: String })
const emit = defineEmits(['target', 'navigate', 'busy', 'back', 'close'])
const session = computed(() => JSON.stringify([adminSession.mode, adminSession.userId, adminSession.signedIn, adminSession.permissions]))
const canManage = computed(() => adminSession.signedIn && hasPerm('catalog'))
const accounts = computed(() => hasPerm('accounts'))
const pricing = computed(() => hasAnyPerm(['pricing', 'audit']))
const route = ref(null)
const name = ref('')
const change = ref(null)
const checking = ref(false)
const recheck = ref(false)
const writing = ref('')
const error = ref('')
const probePlan = ref(null)
const estimating = ref(false)
const report = ref(null)
const issue = ref('')
const teamId = ref('')
const team = ref(null)
const teamError = ref('')
const editing = ref('')
const readiness = ref(null)
const setupPanel = ref(null)
const probePanel = ref(null)
const teamPanel = ref(null)
const inPrep = computed(() => ['specs', 'purchase', 'sale', 'diagnostic'].includes(editing.value))
const inProbe = computed(() => editing.value === 'probe')
const inSetup = computed(() => inPrep.value || inProbe.value)
const panel = computed(() => !leaving.value && inPrep.value ? setupPanel.value : !leaving.value && inProbe.value ? probePanel.value : teamPanel.value)
const statusHeading = ref(null)
const nextActions = ref(null)
const probeButton = ref(null)
const trialButton = ref(null)
const preparations = ref({})
const priceOpen = computed(() => ['purchase', 'sale'].includes(editing.value))
const dirty = ref(new Set())
const leaving = ref(null)
const selectedMember = ref(null)
const pendingMember = ref(null)
const memberMessage = ref('')
const memberNotice = ref(null)
const employee = ref(null)
const employeeError = ref('')
const employeeButton = ref(null)
const departmentRequest = ref('')
const memberId = ref('')
const backupDelivery = ref(false)
const departmentOnly = ref(false)
const readingUsage = ref(false)
const wallet = ref(null)
const createdId = ref('')
const awaitingTeamId = ref('')
const unresolvedProbe = ref(null)
let trigger
const terms = reactive(newTeamDraft())
const teamName = toRef(terms, 'name')
const currency = toRef(terms, 'currency')
const teamModes = computed(() => teamModeOptions(false, hasPerm('finance')))
const creatingUnknown = ref(false)
const quote = ref(null)
const readingTeam = ref(false)
const checkedAt = ref(Date.now())
const busy = computed(() => checking.value || !!writing.value)
const connected = computed(() => {
  const data = route.value
  return canManage.value && !!data && validEndpoint(data) && credentials(data)
})
const listed = computed(() => connected.value && published(route.value))
const publication = computed(() => listed.value ? route.value.publication : null)
const openToAll = computed(() => publication.value?.openToAllTeams === true)
const scopeReview = ref(null)
const restricted = computed(() => publication.value?.groupIds?.length || publication.value?.contractTags?.length)
const count = computed(() => publication.value?.authorizedTeamCount)
const canEditScope = computed(() => accounts.value && canManage.value && listed.value &&
  typeof publication.value.openToAllTeams === 'boolean' && !!publication.value.catalogRevision &&
  publication.value.catalogRevision === route.value.endpoint.catalogRevision)
const scopeLocked = computed(() => busy.value || !!unresolvedProbe.value || !!pendingMember.value ||
  creatingUnknown.value || !!awaitingTeamId.value)
const protocols = computed(() => listed.value ? deliveryProtocols(route.value) : [])
const modelName = computed(() => locale.value === 'en' && route.value?.model?.localized?.displayName || route.value?.model?.displayName ||
  props.initialTarget.modelName || props.initialTarget.modelId)
const providerName = computed(() => locale.value === 'en' && route.value?.provider?.localized?.name || route.value?.provider?.name ||
  props.initialTarget.providerName || props.initialTarget.providerId)
const tenant = computed(() => accounts.value && ordinaryTeam(team.value, { teamId: teamId.value }, checkedAt.value, adminSession.sitePreset))
const internalSite = computed(() => adminSession.sitePreset === 'internal')
const retailSite = computed(() => adminSession.sitePreset === 'b2c')
const businessSite = computed(() => adminSession.sitePreset === 'b2b')
const optionalCheckup = computed(() => internalSite.value || retailSite.value || businessSite.value)
const checkupOpen = ref(false)
const missingPrepaidLimits = computed(() => team.value?.billingMode === 'PREPAID' &&
  !(route.value?.model.contextWindow > 0 && route.value.model.maxOutputTokens > 0))
const publicModel = computed(() => listed.value ? route.value.target.publicModel : '')
const effective = computed(() => !!publicModel.value && tenant.value && Array.isArray(team.value.effectiveModels) &&
  team.value.effectiveModels.includes(publicModel.value))
const canReadUsage = computed(() => effective.value && team.value.internalUse && hasAnyPerm(['finance', 'audit']))
const members = computed(() => tenant.value ? team.value.members || [] : [])
const employees = computed(() => employeeOptions(members.value))
const canGrant = computed(() => tenant.value && listed.value && !openToAll.value && !effective.value && Array.isArray(team.value.effectiveModels) &&
  Array.isArray(team.value.models) && !team.value.models.includes(publicModel.value))
const grantTarget = computed(() => ({ teamId: teamId.value, model: publicModel.value }))
const panelTitle = computed(() => ({
  specs: tr('补齐模型规格'), purchase: tr('补齐购销定价'), sale: tr('补齐购销定价'),
  diagnostic: tr('准备诊断团队'), probe: tr('检测费用确认'), grant: businessSite.value ? tr('核对报价与授权') : tr('给团队授权'),
  team: internalSite.value ? tr('创建内部部门') : tr('新建团队'), member: tr('团队成员'), instructions: tr('成员接入说明'),
})[editing.value])
const copyState = ref('')
const instructions = computed(() => {
  if (!effective.value || !shareableName(team.value.name) || !shareableName(publicModel.value)) return ''
  // Never include the current page path, query, hash or the operator's session in the handoff.
  const origin = new URL(window.location.origin).origin
  const path = new URL('../portal/', new URL(import.meta.env.BASE_URL, origin)).pathname
  if (team.value.internalUse) {
    return tr('登录 {0}，选择部门「{1}」，在在线体验中选择「{2}」和 {3}。发送后保留请求号，便于核对用量。',
      origin + path, team.value.name, publicModel.value, route.value.target.protocol)
  }
  return tr('登录 {0}，选择团队「{1}」，打开在线体验，选择「{2}」和 {3}。核对费用后手动发送，保留请求号查账。',
    origin + path, team.value.name, publicModel.value, route.value.target.protocol)
})
const quoteResult = computed(() => quote.value && quoteEvidence({ ...quote.value, target: { ...route.value.target, teamId: teamId.value } }, false))
const probeResult = computed(() => report.value && probeEvidence({
  ...route.value, probe: report.value,
  // The guide uses an exclusive upper bound. Include a response received in this millisecond.
  window: { from: new Date(0).toISOString(), to: new Date(checkedAt.value + 1).toISOString() },
}, checkedAt.value))
const changeIssue = computed(() => {
  if (change.value?.issue === 'revision') return tr('模型与渠道配置已变化或无法核实。请重新检查后再预览。')
  if (change.value?.issue === 'scope') return tr('此变更可能新增协议或启用转换。请另取调用名，或到「模型与渠道」核对路由。')
  return tr('此调用名已下架或没有可用候选，请在模型与渠道中核对。')
})
let revision = 0
let teamRevision = 0
let usageRevision = 0
let estimateRevision = 0
let expiryTimer
let disposed = false
let checkedName = ''

function shareableName(value) {
  if (typeof value !== 'string' || !value.trim() || containsModelSecret(value)) return false
  const text = value.toLowerCase()
  return !['\n', '\r', '://', '?', '#', 'bearer ', 'token=', 'password=', 'api_key='].some(marker => text.includes(marker))
}

async function copyInstructions(button) {
  const text = instructions.value
  if (!text || busy.value || copyState.value === 'copying') return
  const currentTeam = teamRevision
  copyState.value = 'copying'
  try {
    await navigator.clipboard.writeText(text)
    if (currentTeam === teamRevision && text === instructions.value) copyState.value = 'copied'
  } catch {
    if (currentTeam !== teamRevision || text !== instructions.value) return
    copyState.value = 'manual'
    if (editing.value !== 'instructions') openPanel('instructions', button)
  }
}

function setWrite(action) {
  writing.value = action
  emit('busy', !!action)
}

function syncTarget() {
  if (!connected.value) return
  const employee = tenant.value && team.value.internalUse && memberId.value ? { memberId: memberId.value } : {}
  emit('target', { ...route.value.target, publicModel: publicModel.value, teamId: tenant.value ? teamId.value : '', ...employee })
}

function resetQuote() {
  ++estimateRevision
  probePlan.value = null
  estimating.value = false
  if (!unresolvedProbe.value) issue.value = ''
  if (editing.value === 'probe') editing.value = ''
}

function resetTeam() {
  ++teamRevision
  clearEmployee()
  departmentRequest.value = ''
  departmentOnly.value = backupDelivery.value = false
  readingUsage.value = false
  copyState.value = ''
  clearTimeout(expiryTimer)
  team.value = null
  wallet.value = null
  quote.value = null
  teamError.value = ''
  readingTeam.value = false
  if (['member', 'grant', 'instructions'].includes(editing.value)) editing.value = ''
}

function reset() {
  ++revision
  scopeReview.value = null
  teamId.value = name.value = checkedName = ''
  trigger = null
  leaving.value = null
  preparations.value = {}
  dirty.value.clear()
  editing.value = ''
  selectedMember.value = pendingMember.value = null
  memberMessage.value = ''
  createdId.value = awaitingTeamId.value = teamName.value = ''
  memberId.value = ''
  Object.assign(terms, newTeamDraft(internalSite.value))
  creatingUnknown.value = false
  unresolvedProbe.value = null
  route.value = null
  change.value = null
  recheck.value = false
  report.value = null
  checking.value = false
  error.value = ''
  resetTeam()
  resetQuote()
  if (writing.value) setWrite('')
}

async function start() {
  reset()
  checkupOpen.value = !optionalCheckup.value || props.initialSection === 'probe'
  const target = selection(props.initialTarget)
  name.value = target.publicModel || target.modelId
  teamId.value = accounts.value && !retailSite.value ? target.teamId : ''
  memberId.value = teamId.value && internalSite.value ? target.memberId || '' : ''
  const current = revision + 1
  await check(target.publicModel)
  if (current !== revision || !listed.value || editing.value) return
  if (props.initialSection === 'probe') return previewProbe()
  if (props.initialSection === 'grant' && canGrant.value) openPanel('grant')
  if (props.initialSection === 'member' && tenant.value) openPanel('member')
}

function publications(filters) {
  return publicationPage({ ...filters, q: filters.q || props.initialTarget.modelId })
}

function matchesSavedRoute({ target, model, endpoint }) {
  const { providerId, upstreamModel } = props.initialTarget
  return model?.id === target.modelId && endpoint?.id === target.endpointId && endpoint.modelId === target.modelId &&
    endpoint.providerId && (!providerId || providerId === endpoint.providerId) &&
    (!upstreamModel || upstreamModel === (endpoint.providerEndpointId || endpoint.upstreamModel || model.modelCode || model.id))
}

// The overview can jump straight to delivery without going through the provider
// picker. An empty target there does not mean this endpoint has no public names.
async function resolveBinding(data, current) {
  const { target, endpoint } = data
  if (published(data) || !validEndpoint(data)) return
  const rows = await searchCatalog(controlApi, 'publications', target.modelId, current)
  if (!current()) return
  const matches = rows.filter(row => deliveryProtocols(data, row).length)
  if (!matches.length) return
  const match = matches.find(row => row.publicModel === target.publicModel) ||
    (!target.publicModel && matches.length === 1 ? matches[0] : null)
  if (!match) throw new Error(tr('此接入点已有其他调用名，请返回上一步选择。'))
  const detail = await controlApi.catalogDetail('publications', match.publicModel)
  if (!current()) return
  const available = detail && deliveryProtocols(data, detail)
  if (!available?.length || detail.catalogRevision !== endpoint.catalogRevision) {
    throw new Error(tr('模型与渠道配置已变化或无法核实。请重新检查后再预览。'))
  }
  data.publication = detail
  target.publicModel = detail.publicModel
  if (!available.includes(target.protocol)) target.protocol = available[0]
}

// A fresh read is also the publication preview. An active matching route needs no write.
async function check(publicModel = checkedName, preview = false) {
  scopeReview.value = null
  if (disposed || !canManage.value || writing.value) return
  const protocol = route.value?.target.protocol || props.initialTarget.protocol
  if (publicModel !== checkedName) {
    preparations.value = {}
    dirty.value.clear()
    unresolvedProbe.value = null
    report.value = null
    editing.value = ''
  }
  resetQuote()
  change.value = null
  const request = ++revision
  const current = () => request === revision && canManage.value
  const target = selection({ ...props.initialTarget, protocol, publicModel, teamId: '' })
  if (!target.endpointId || !target.modelId || !target.protocol || publicModel !== target.publicModel) {
    error.value = tr('请先核对目标调用名及线路。')
    return
  }
  checkedName = publicModel
  checking.value = true
  try {
    const endpoint = await readEndpoint(controlApi, target.endpointId, current)
    if (!current()) return
    const [model, provider, publication] = await Promise.all([
      controlApi.catalogDetail('models', target.modelId),
      endpoint?.providerId ? controlApi.catalogDetail('providers', endpoint.providerId) : null,
      publicModel ? controlApi.catalogDetail('publications', publicModel) : null,
    ])
    if (!current()) return
    const presetKey = await configuredPreset(controlApi, provider)
    if (!current()) return
    const data = { model, endpoint, publication, target, provider, presetKey }
    if (!matchesSavedRoute(data)) throw new Error(tr('接入点或上游型号已变更，请返回重新选择。'))
    if (!preview || !publication || publication.modelId === target.modelId) await resolveBinding(data, current)
    if (!current()) return
    checkedName = target.publicModel
    if (published(data)) name.value = checkedName
    route.value = data
    recheck.value = false
    error.value = ''
    if (!listed.value) editing.value = ''
    if (connected.value && preview && !listed.value) {
      const protocols = props.initialTarget.protocols || [target.protocol]
      const next = await publicationChange({ ...data, protocols }, id => current() ? controlApi.catalogDetail('endpoints', id) : null)
      if (!current()) return
      if (next.payload?.allowMixedModels) {
        try {
          const checked = await controlApi.previewPublication(publicModel, next.payload)
          if (!current()) return
          next.preview = verifyMixedPreview(checked, next.payload, next.expectedRevision)
        } catch (failure) {
          if (current()) error.value = failure.message
          return
        }
      }
      change.value = { ...next, publicModel }
    }
    // Team pricing must not hold up an independent diagnostic estimate.
    checking.value = false
    if (listed.value && accounts.value && teamId.value) await selectTeam(teamId.value)
    else syncTarget()
  } catch (e) {
    if (current()) {
      route.value = null
      editing.value = ''
      recheck.value = true
      error.value = e.message || tr('请先核对目标调用名及线路。')
    }
  } finally {
    if (current()) checking.value = false
  }
}

function previewPublication() {
  if (busy.value || !connected.value) return
  const id = name.value.trim()
  if (containsModelSecret(id) || !id) {
    error.value = id ? tr('请勿输入完整 API Key。') : tr('请填写公开模型名')
    return
  }
  if (id.length > 256 || id.split('/').some(part => !part || part === '.' || part === '..')) {
    error.value = tr('此 ID 包含无效路径段')
    return
  }
  return check(id, true)
}

async function publish() {
  const plan = change.value
  if (busy.value || !connected.value || listed.value || !plan?.payload || plan.publicModel !== name.value.trim()) return
  if (plan.payload.allowMixedModels && !plan.preview) return
  const request = revision
  change.value = null
  setWrite('publish')
  let failure
  try {
    await controlApi.saveCatalog('publications', plan.publicModel, plan.payload,
      { createOnly: !!plan.createOnly, expectedRevision: plan.expectedRevision })
  } catch (e) {
    failure = e.message
  } finally {
    if (request === revision) setWrite('')
  }
  if (request !== revision) return
  // A lost acknowledgement cannot be retried as an update. Check the original name first.
  await check(plan.publicModel)
  if (!disposed && revision === request + 1 && (!listed.value || failure)) {
    recheck.value = true
    error.value = [failure, error.value, tr('请按原调用名核对发布结果，不会自动重试。')].filter(Boolean).join(' ')
  }
}

function changeProtocol(protocol) {
  if (busy.value || unresolvedProbe.value || !protocols.value.includes(protocol) || protocol === route.value.target.protocol) return
  clearPanel()
  report.value = null
  const data = route.value
  route.value = { ...data, target: { ...data.target, protocol } }
  if (teamId.value) return selectTeam(teamId.value, team.value)
  syncTarget()
}

async function setScope(next, confirmed = false) {
  if (!canEditScope.value || scopeLocked.value || typeof next !== 'boolean' || next === openToAll.value) return
  const plan = { publicModel: publicModel.value, revision: publication.value.catalogRevision, next }
  if (next && (!confirmed || plan.publicModel !== scopeReview.value?.publicModel || plan.revision !== scopeReview.value?.revision)) {
    scopeReview.value = plan
    return
  }
  scopeReview.value = null
  const request = revision
  clearPanel()
  setWrite('scope')
  let failure
  try {
    await controlApi.saveCatalog('publications', plan.publicModel, { openToAllTeams: plan.next }, { expectedRevision: plan.revision })
  } catch (e) {
    failure = e.message
  } finally {
    if (request === revision) setWrite('')
  }
  if (request !== revision) return
  // Check the original name even on a lost acknowledgement, never replay a grant.
  await check(plan.publicModel)
  if (!disposed && revision === request + 1 && (failure || publication.value?.openToAllTeams !== plan.next)) {
    recheck.value = true
    error.value = [failure, error.value, tr('请核对当前开放范围，不会自动重试。')].filter(Boolean).join(' ')
  }
}

function sameEstimate(estimate) {
  return listed.value && sameProbeTarget(route.value, estimate)
}

function scrollToPanel() {
  panel.value?.focus({ preventScroll: true })
  panel.value?.scrollIntoView({ block: 'start' })
}

async function reveal(key) {
  await nextTick()
  // Initial reads can grow the panel. Respect focus if the operator already moved on.
  if (!panel.value || panel.value.ownerDocument.activeElement !== panel.value || leaving.value) return
  if (key === 'pricing' ? priceOpen.value : editing.value === key) panel.value.scrollIntoView({ block: 'start' })
}

function markDraft(event) {
  if (event.target.closest('[popover]')) return
  if (priceOpen.value) dirty.value.add('pricing')
  else if (editing.value === 'specs' || editing.value === 'diagnostic') dirty.value.add(editing.value)
}

function openPanel(task, button) {
  if (busy.value || !listed.value || employee.value) return
  scopeReview.value = null
  if (editing.value === task && button && trigger === button) return collapse()
  resetQuote()
  leaving.value = null
  trigger = button
  editing.value = task
  nextTick(scrollToPanel)
}

function clearPanel() {
  clearEmployee()
  trigger = null
  resetQuote()
  editing.value = ''
  leaving.value = null
}

function restoreFocus(next) {
  if (disposed || busy.value || leaving.value || !next) return
  const doc = next.ownerDocument
  const focused = doc.activeElement
  // v-show hides the old form before the browser dispatches blur.
  if (focused && focused !== doc.body && focused !== next.closest('dialog, .el-dialog, .el-drawer') && focused.getClientRects().length && !focused.disabled) return
  next.focus({ preventScroll: true })
  next.scrollIntoView({ block: 'center' })
}

// A refresh can remove the very button that opened the task. Wait for the
// next verified action and only repair focus when the browser dropped it.
async function focusNextAction() {
  await nextTick()
  if (editing.value) return
  const next = nextActions.value?.querySelector('[data-prepare]:enabled') ||
    (report.value && !unresolvedProbe.value ? trialButton.value : probeButton.value)
  restoreFocus(next?.$el || next || statusHeading.value)
}

async function collapse() {
  if (writing.value) return
  const previous = trigger
  clearPanel()
  await nextTick()
  if (editing.value || disposed) return
  if (previous?.isConnected && !previous.disabled) previous.focus()
  else await focusNextAction()
}

function cancel() {
  if (writing.value) return
  if (leaving.value) leaving.value = null
  else if (scopeReview.value) scopeReview.value = null
  else if (employee.value) cancelEmployee()
  else if (editing.value) collapse()
  else leave('close')
}

function leave(action, page, params) {
  if (writing.value) return
  const editedName = !listed.value && name.value !== (props.initialTarget.publicModel || props.initialTarget.modelId)
  if (dirty.value.size || editedName || teamName.value.trim() || currency.value !== 'CNY' || terms.unlimited || terms.creditLimit || terms.until ||
      creatingUnknown.value || awaitingTeamId.value || pendingMember.value || unresolvedProbe.value || employee.value) {
    leaving.value = { action, page, params }
    nextTick(scrollToPanel)
    return
  }
  proceed({ action, page, params })
}

function proceed(next) {
  if (!next || writing.value || !canManage.value) return
  const { action, page, params } = next
  if (action === 'navigate') {
    if (!listed.value || page !== 'playground' && !(retailSite.value && ['accounts', 'billing', 'identity', 'pricing', 'settings'].includes(page))) return
    emit('navigate', page, params)
  } else emit(action)
}

function prepare(step, facts, button) {
  if (!listed.value || busy.value) return
  if (step === 'diagnostic' && (!accounts.value || !facts?.authorized || !hasPerm('finance'))) return
  const price = step === 'purchase' || step === 'sale'
  if (price && !hasPerm('pricing')) return
  const target = preparationTarget(step, route.value, facts, tenant.value ? teamId.value : '')
  if (!target) {
    issue.value = tr('预估与当前接入点不一致，请重新读取。')
    return
  }
  const key = price ? 'pricing' : step
  const previous = preparations.value[key]
  if (!samePreparation(facts, previous?.target)) {
    // A specification save advances the catalog revision for every task. Only the
    // same route and payer may keep input. Remount to drop old quotes and approvals.
    const sameTarget = previous && samePreparation(facts, {
      ...previous.target, protocol: target.protocol, catalogRevision: target.catalogRevision,
    })
    preparations.value[key] = { target, inputs: sameTarget ? previous.inputs : {}, key: Symbol(key) }
    if (!sameTarget) dirty.value.delete(key)
  }
  if (price && priceOpen.value) return collapse()
  openPanel(step, button)
}

function panelBusy(value) {
  setWrite(value ? 'preparation' : '')
}

function diagnosticUpdated(recorded) {
  if (recorded) dirty.value.delete('diagnostic')
  readiness.value?.load()
}

async function reloadPreparation() {
  if (busy.value) return
  const step = editing.value
  const key = priceOpen.value ? 'pricing' : step
  const form = preparations.value[key]
  const request = revision + 1
  await check()
  if (request !== revision || !listed.value || editing.value !== step) return
  if (form && form.target.catalogRevision === String(route.value.endpoint.catalogRevision)) {
    form.key = Symbol(key)
    return
  }
  clearPanel()
  await focusNextAction()
}

async function prepared(key) {
  if (!preparations.value[key] || disposed) return
  if (writing.value === 'preparation') setWrite('')
  dirty.value.delete(key)
  delete preparations.value[key]
  if (key === 'pricing' ? !priceOpen.value : editing.value !== key) return readiness.value?.load()
  clearPanel()
  await check()
  if (!listed.value) await focusNextAction()
}

async function previewProbe(button) {
  if (busy.value || estimating.value || !listed.value || unresolvedProbe.value) return
  if (editing.value === 'probe' && button) return collapse()
  openPanel('probe', button)
  const request = estimateRevision
  const { endpointId, protocol, publicModel } = route.value.target
  estimating.value = true
  try {
    const { estimate } = await controlApi.estimateEndpointProbe(endpointId, protocol, publicModel)
    if (request !== estimateRevision) return
    if (!sameEstimate(estimate)) throw new Error(tr('预估与当前接入点不一致，请重新读取。'))
    // Keep the confirmation pinned to this exact alias even if the endpoint serves others.
    probePlan.value = { estimate }
    nextTick(scrollToPanel)
  } catch (e) {
    if (request === estimateRevision) {
      editing.value = ''
      issue.value = e.message
    }
  } finally {
    if (request === estimateRevision) estimating.value = false
  }
}

async function readProbe() {
  const pending = unresolvedProbe.value
  if (!pending || busy.value || estimating.value || !sameEstimate(pending)) return
  const request = ++estimateRevision
  estimating.value = true
  try {
    const result = await controlApi.getEndpointProbe(pending.endpointId)
    if (request !== estimateRevision) return
    const latest = result?.data
    // The endpoint stores only the most recent report. It may be another operator's call.
    if (latest?.requestId && latest?.probedAt && sameEstimate(latest.estimate)) {
      report.value = result
      checkedAt.value = Date.now()
    }
    issue.value = tr('请核对最新报告与原请求号。查不到报告也可能已产生费用，请勿重复发起。')
  } catch (e) {
    if (request === estimateRevision) issue.value = e.message
  } finally {
    if (request === estimateRevision) estimating.value = false
  }
}

defineExpose({ cancel })

async function runProbe() {
  const estimate = probePlan.value?.estimate
  if (busy.value || editing.value !== 'probe' || !sameEstimate(estimate) || estimate.blocked || estimate.insufficientFunds || !(estimate.calls > 0)) return
  clearPanel()
  const request = revision
  report.value = null
  setWrite('probe')
  try {
    const result = await controlApi.runEndpointProbe(estimate.endpointId, estimate.protocol, estimate)
    if (request !== revision) return
    if (!result?.supported || !result.data?.probedAt) throw new Error(tr('未取得体检报告，请核对已上架的接入点和协议。'))
    if (!sameEstimate(result.data.estimate) || result.data.estimate.catalogRevision !== estimate.catalogRevision) {
      throw new Error(tr('体检报告与已确认的线路或配置不符。'))
    }
    checkedAt.value = Date.now()
    report.value = result
    if (result.data.reportNotSaved) issue.value = tr('本次结果未写入历史，请保留请求 ID，避免重复发起。')
  } catch (e) {
    if (request === revision) {
      if (!(e.status >= 400 && e.status < 500)) unresolvedProbe.value = estimate
      issue.value = tr('体检结果待确认，可能已产生费用。请先核对原请求。{0}', e.message)
    }
  } finally {
    if (request === revision) {
      setWrite('')
      await focusNextAction()
    }
  }
}

function refreshLanguage() {
  copyState.value = ''
  if (!estimating.value && !probePlan.value) return
  resetQuote()
  return previewProbe()
}

function updateExpiry() {
  // Keep the grant editor mounted until it returns the authoritative team record.
  if (writing.value === 'grant' && editing.value === 'grant') return
  checkedAt.value = Date.now()
  const delay = Date.parse(team.value?.expiresAt) - checkedAt.value
  if (delay > 0) expiryTimer = setTimeout(updateExpiry, Math.min(delay, 2147483647))
  else if (!tenant.value) {
    if (['member', 'grant', 'instructions'].includes(editing.value)) editing.value = ''
    quote.value = null
  }
  syncTarget()
}

async function selectTeam(id, verified) {
  if (disposed || !listed.value || !accounts.value || writing.value && writing.value !== 'grant') return
  scopeReview.value = null
  if (id !== teamId.value) {
    selectedMember.value = pendingMember.value = null
    memberId.value = ''
    memberMessage.value = ''
  }
  resetTeam()
  teamId.value = id
  if (!id) return syncTarget()
  const request = teamRevision
  const current = () => request === teamRevision && accounts.value && listed.value
  readingTeam.value = true
  try {
    const detail = verified || await controlApi.getTeam(id)
    if (!current()) return
    if (detail?.id !== id || typeof detail.diagnostic !== 'boolean' || typeof detail.expired !== 'boolean') {
      throw new Error(tr('团队信息待确认。'))
    }
    if (detail.diagnostic || internalSite.value && detail.internalUse !== true ||
        businessSite.value && (detail.internalUse || detail.personal !== false)) {
      teamId.value = ''
      memberId.value = ''
      teamError.value = internalSite.value ? tr('请选择内部部门。') : businessSite.value ? tr('请选择签约客户团队。') : tr('请选择普通团队。')
      return syncTarget()
    }
    team.value = detail
    if (detail.internalUse && !memberId.value && !detail.membersTruncated && employees.value.length === 1) {
      memberId.value = employees.value[0].id
    }
    if (id === awaitingTeamId.value) awaitingTeamId.value = ''
    if (tenant.value && creatingUnknown.value && detail.name === teamName.value.trim()) {
      creatingUnknown.value = false
      Object.assign(terms, newTeamDraft(internalSite.value))
      if (editing.value === 'team') collapse()
    }
    updateExpiry()
    if (detail.internalUse) return refreshUsage()
    if (tenant.value && hasAnyPerm(['finance', 'audit'])) {
      readWallet(id, detail.billingMode, current)
    }
    if (!effective.value || !pricing.value) return
    const at = new Date().toISOString()
    const result = await controlApi.pricingPreview({
      teamId: id, publicModel: publicModel.value, api: route.value.target.protocol,
      at, inputTokens: 1000, cacheHitTokens: 0, outputTokens: 500,
    })
    if (current() && tenant.value) quote.value = { window: { to: at }, quote: result }
  } catch (e) {
    if (current()) {
      teamError.value = e.message
      if (!team.value) syncTarget()
    }
  } finally {
    if (current()) readingTeam.value = false
  }
}

function employeeOptions(rows) {
  return rows.filter(row => row.id && row.status === 'active').map(row => ({ id: row.id, name: row.login || row.displayName || row.id }))
}

async function employeePage(filters) {
  if (!canReadUsage.value) return { total: 0, items: [] }
  const result = await controlApi.listTeamMembers(teamId.value, filters)
  return { ...result, items: employeeOptions(result.items) }
}

function chooseEmployee(id) {
  if (!team.value?.internalUse || !tenant.value || memberId.value === id) return
  memberId.value = id
  readingUsage.value = false
  syncTarget()
  refreshUsage()
}

async function refreshUsage() {
  if (!canReadUsage.value || readingUsage.value) return
  const current = teamRevision
  const request = ++usageRevision
  const target = { ...route.value.target, teamId: teamId.value, memberId: memberId.value }
  const timeZone = adminSession.timeZone
  const window = resolveTimeRange(createRelativeRange('7d', timeZone), { timeZone })
  readingUsage.value = true
  departmentRequest.value = ''
  departmentOnly.value = backupDelivery.value = false
  const [bills, department] = await Promise.all([
    memberBills(controlApi, target, team.value, window).catch(() => null),
    teamWithMember(controlApi, team.value, target.memberId).catch(() => null),
  ])
  if (current !== teamRevision || request !== usageRevision) return
  readingUsage.value = false
  if (canReadUsage.value && department) {
    team.value = department
    const evidence = tenantEvidence({ ...route.value, team: team.value, target, window, bills })
    departmentOnly.value = Boolean(evidence.departmentUsage)
    departmentRequest.value = evidence.usage?.requestId || evidence.departmentUsage?.requestId || ''
    backupDelivery.value = Boolean(evidence.usage && evidence.usage.deliveredEndpointId !== target.endpointId)
  }
}

async function readWallet(id, billingMode, current) {
  const balance = await controlApi.getTeamWallet(id).catch(() => null)
  if (current() && tenant.value && hasAnyPerm(['finance', 'audit']) && balance?.billingMode === billingMode &&
      (!balance?.teamId || balance.teamId === id)) wallet.value = balance
}

function verified(detail, message) {
  if (detail?.id === teamId.value) {
    refreshScopeCount()
    return selectTeam(teamId.value, detail)
  }
  resetTeam()
  teamError.value = message || tr('团队信息待确认。')
  syncTarget()
}

async function refreshScopeCount() {
  const current = route.value
  const publication = await controlApi.catalogDetail('publications', publicModel.value).catch(() => null)
  if (current !== route.value || !listed.value) return
  if (publication?.catalogRevision === current.endpoint.catalogRevision && published({ ...current, publication })) {
    current.publication = publication
  } else {
    current.publication = { ...current.publication, authorizedTeamCount: undefined }
    recheck.value = true
    error.value = tr('请核对当前开放范围，不会自动重试。')
  }
}

async function createTeam() {
  if (busy.value || !accounts.value || !listed.value || creatingUnknown.value || awaitingTeamId.value || !teamName.value.trim()) return
  const request = revision
  teamError.value = ''
  let sent = false
  try {
    const payload = newTeamPayload(terms, adminSession.timeZone, hasPerm('finance'))
    if (Date.parse(payload.expiresAt) <= Date.now()) throw new Error(tr('到期时间已过，请选择将来的时间。'))
    setWrite('team')
    sent = true
    const created = await controlApi.createTeam(payload)
    if (request !== revision || !accounts.value) return
    if (!created?.id) throw new Error(tr('团队信息待确认。'))
    createdId.value = awaitingTeamId.value = created.id
    Object.assign(terms, newTeamDraft(internalSite.value))
    setWrite('')
    await collapse()
    if (request === revision) await selectTeam(created.id)
  } catch (e) {
    if (request !== revision) return
    creatingUnknown.value = sent && !(e.status >= 400 && e.status < 500)
    teamError.value = creatingUnknown.value ? tr('创建结果待确认，请先按名称查找团队，避免重复创建。{0}', e.message) : e.message
  } finally {
    if (request === revision && writing.value === 'team') setWrite('')
  }
}

function memberPage(filters) {
  return availableMembers(teamId.value, filters)
}

function teamPage(filters) {
  return customerTeamPage({ ...filters, internalOnly: internalSite.value, commercialOnly: businessSite.value })
}

function clearEmployee() {
  if (employee.value) employee.value.password = ''
  employee.value = null
  employeeError.value = ''
}

function cancelEmployee() {
  if (writing.value) return
  clearEmployee()
  nextTick(() => employeeButton.value?.$el?.focus())
}

function openEmployee() {
  if (busy.value || pendingMember.value || !tenant.value || !team.value.internalUse) return
  employee.value = { login: '', password: '', email: '', phone: '' }
  memberMessage.value = ''
  nextTick(() => teamPanel.value?.querySelector('.new-portal-user input')?.focus())
}

async function createEmployee() {
  const draft = employee.value
  if (!draft || busy.value || !listed.value || !tenant.value || !team.value.internalUse || editing.value !== 'member') return
  const login = draft.login.trim()
  const current = teamRevision
  setWrite('employee')
  employeeError.value = ''
  try {
    const { id } = await controlApi.createUser({
      login, password: draft.password, email: draft.email.trim() || null, phone: draft.phone.trim() || null,
    })
    if (current !== teamRevision || !accounts.value || !listed.value) return
    if (!id) throw new Error(tr('未能核实新用户，请先查询用户列表。'))
    selectedMember.value = { id, name: login }
    clearEmployee()
    memberMessage.value = tr('员工账号已创建，点击「添加成员」加入本部门。')
  } catch (e) {
    if (current !== teamRevision) return
    if (e.status >= 400 && e.status < 500) employeeError.value = e.message
    else {
      clearEmployee()
      selectedMember.value = null
      memberMessage.value = tr('未能核实新用户，请先查询用户列表。')
    }
  } finally {
    if (current === teamRevision) {
      setWrite('')
      await nextTick()
      if (!employee.value && current === teamRevision) restoreFocus(memberNotice.value)
    }
  }
}

async function createdTeams(filters) {
  const name = teamName.value.trim()
  const result = await teamPage({ ...filters, q: filters.q || name })
  return { ...result, items: result.items.filter(row => row.name === name) }
}

async function addMember() {
  const member = pendingMember.value || selectedMember.value
  const id = teamId.value
  if (!member?.id || !tenant.value || !listed.value || busy.value || editing.value !== 'member' || employee.value) return
  const current = teamRevision
  const valid = () => current === teamRevision && listed.value && accounts.value && ordinaryTeam(team.value, { teamId: id }, Date.now())
  if (!valid()) return
  setWrite('member')
  memberMessage.value = ''
  try {
    if (!pendingMember.value) {
      pendingMember.value = member
      try {
        // An ordinary add must leave any concurrently granted administrator role intact.
        await controlApi.addTeamMember(id, member.id)
      } catch (e) {
        if (!valid()) return
        memberMessage.value = e.message
        if (e.status >= 400 && e.status < 500) pendingMember.value = null
      }
    }
    if (!valid()) return
    const result = await controlApi.listTeamMembers(id, { q: member.id })
    if (!valid()) return
    const row = result.items.find(item => item.id === member.id)
    if (!row) {
      if (!memberMessage.value) memberMessage.value = tr('尚未查到该成员，请按原账号核对。')
      return
    }
    team.value = { ...team.value, members: [row, ...members.value.filter(item => item.id !== row.id)] }
    if (team.value.internalUse && row.status === 'active') chooseEmployee(row.id)
    pendingMember.value = selectedMember.value = null
    memberMessage.value = tr('成员已加入团队')
  } catch (e) {
    if (valid()) memberMessage.value = e.message
  } finally {
    if (current === teamRevision) {
      setWrite('')
      await nextTick()
      if (valid() && editing.value === 'member') restoreFocus(memberNotice.value)
    }
  }
}

function tryModel() {
  if (!listed.value || busy.value) return
  const { publicModel: model, endpointId, protocol } = route.value.target
  leave('navigate', 'playground', { model, endpointId, protocol })
}

onMounted(start)
watch(() => JSON.stringify(props.initialTarget), start)
watch(() => adminSession.sitePreset, start)
watch(session, reset, { flush: 'sync' })
watch(locale, refreshLanguage, { flush: 'sync' })
onBeforeUnmount(() => {
  disposed = true
  reset()
})
</script>

<template>
  <section class="quick-delivery" :aria-busy="busy">
    <dl class="path" ref="statusHeading" tabindex="-1">
      <div><dt>{{ tr('模型') }}</dt><dd>{{ modelName }}</dd></div>
      <div><dt>{{ tr('供应商') }}</dt><dd>
        <span>{{ providerName }}</span>
        <ElTag v-if="initialTarget.reused" type="info" effect="light" size="small">{{ tr('已复用') }}</ElTag>
      </dd></div>
      <div><dt>{{ tr('协议') }}</dt><dd class="mono">{{ route?.target.protocol || initialTarget.protocol }}</dd></div>
    </dl>
    <p v-if="!canManage" class="sub">{{ tr('接入上游请联系模型与路由管理员。') }}</p>
    <p v-else-if="checking && !route && !error" class="loading-note" role="status">{{ tr('正在核对…') }}</p>
    <ElAlert v-else-if="error || route && !connected || change?.issue" type="warning" :closable="false" show-icon>
      <span class="row">
        <span v-if="error">{{ error }}</span>
        <span v-else-if="change?.issue">{{ changeIssue }}</span>
        <span v-else-if="validating(route.endpoint)">{{ tr('协议仍在校验中，请稍后点击「重新检查」。') }}</span>
        <span v-else>
          {{ !credentials(route) ? tr('请检查供应商凭据或接入点覆盖配置。') : tr('请核对型号、启用状态和协议校验结果。') }}
          {{ route.endpoint.validationError }}
        </span>
        <ElButton v-if="recheck || !connected || change?.issue === 'revision'" native-type="button" class="btn btn-sm"
          :disabled="busy" :aria-busy="checking" @click="check()">
          <RefreshCw :size="14" />{{ tr('重新检查') }}
        </ElButton>
        <a v-if="!connected" class="btn btn-sm" :href="routeHash('catalog', { tab: 'endpoints', endpointId: initialTarget.endpointId })"
          target="_blank" rel="opener">{{ tr('管理接入点') }}<ArrowUpRight :size="14" /></a>
      </span>
    </ElAlert>
    <div v-if="connected && !listed" class="step" :inert="!!leaving">
      <strong>{{ tr('发布模型') }}</strong>
      <p class="sub">{{ internalSite ? tr('设置调用名并上架，再核对采购成本、测试连通、向部门开放。')
        : tr('先确定给客户或内部调用的模型名称并上架；上架后即可在本页继续配置采购价、售价、测试连通并开放给团队。') }}</p>
      <div class="row">
        <label class="sub" for="delivery-name">{{ tr('调用名') }}</label>
        <ElInput id="delivery-name" v-model="name" :aria-label="tr('调用名')" class="mono" autocomplete="off" maxlength="256"
          :disabled="busy" :placeholder="tr('请填写公开模型名')" @input="change = null; error = ''" />
        <CatalogPicker class="lookup" :load-page="publications" search-only :disabled="busy" :label="tr('查找已有调用名')"
          @select="name = $event.id; previewPublication()" />
        <ElButton v-if="!change?.payload" class="btn btn-sm btn-primary" native-type="button" :disabled="busy || !name.trim()" @click="previewPublication">
          {{ tr('预览发布') }}
        </ElButton>
      </div>
      <template v-if="change?.payload">
        <div class="row"><strong>{{ tr('调用名') }}</strong><span class="mono">{{ change.publicModel }}</span></div>
        <div class="row"><strong>{{ tr('发布协议') }}</strong>
          <ElTag v-for="api in change.protocols" :key="api" type="info" effect="light" size="small" class="mono">{{ api }}</ElTag>
        </div>
        <MixedRoutesPreview v-if="change.preview" :preview="change.preview" :public-model="change.publicModel" />
        <div v-else-if="change.order.length > 1" class="row">
          <strong>{{ tr('故障切换顺序（主 → 备）') }}</strong>
          <ElTag v-for="(id, index) in change.order" :key="id" :type="id === initialTarget.endpointId ? 'primary' : 'info'" effect="light" size="small" class="mono">
            <span>{{ index + 1 }}.</span>{{ id }}
            <strong v-if="id === initialTarget.endpointId">({{ tr('当前') }})</strong>
          </ElTag>
        </div>
        <p v-if="change.createOnly" class="sub">{{ tr('仅上架此调用名和协议。游客不可见，隐藏报价，不调整售价或授权。') }}</p>
        <ElAlert v-else-if="!change.preview" type="warning" :closable="false" show-icon>{{ tr('在以上协议的候选末尾追加此接入点。已授权团队的请求可能转至新线路，费用可能不同。原顺序、定价设置和授权保持不变。') }}</ElAlert>
        <div class="row">
          <ElButton class="btn btn-sm btn-primary" native-type="button" :disabled="busy" @click="publish">
            {{ change.createOnly ? tr('确认发布') : change.preview ? tr('确认追加跨型号备选') : tr('确认追加候选') }}
          </ElButton>
          <ElButton class="btn btn-sm" native-type="button" :disabled="busy" @click="change = null">{{ tr('取消') }}</ElButton>
        </div>
      </template>
      <p v-else class="sub">{{ tr('填写新调用名或查找已有调用名。预览不写入配置，也不会调用模型。') }}</p>
    </div>
    <template v-if="listed">
      <div ref="nextActions" class="step" :inert="!!leaving || !!employee">
        <div class="row" role="status">
          <span class="sub">{{ tr('调用名') }}</span>
          <strong class="mono">{{ publicModel }}</strong>
          <ElTag v-if="openToAll && !restricted" type="success" effect="light" size="small">{{ tr('已对全部团队开放') }}</ElTag>
          <ElTag v-else-if="count > 0" type="success" effect="light" size="small">{{ tr('已对 {0} 个团队开放', count) }}</ElTag>
          <ElTag v-else-if="openToAll" type="info" effect="light" size="small">{{ tr('仅符合条件的团队可用') }}</ElTag>
          <ElTag v-else-if="count === 0" type="info" effect="light" size="small">
            {{ readiness?.facts?.authorized && readiness.facts.keyAvailable ? tr('仅诊断可用 · 未对团队开放') : tr('未对团队开放') }}
          </ElTag>
          <ElTag v-else type="info" effect="light" size="small">{{ tr('开放范围待核对') }}</ElTag>
          <span v-if="checking" class="loading-note" role="status">{{ tr('正在核对…') }}</span>
          <ElButton v-if="optionalCheckup" class="btn btn-sm disclosure end" native-type="button" data-action="show-checkup"
            :disabled="busy || inSetup || !!unresolvedProbe" :aria-expanded="checkupOpen" aria-controls="delivery-checkup"
            @click="checkupOpen = !checkupOpen">
            {{ tr('完整体检（可选）') }}
          </ElButton>
        </div>
        <ProbePreparation v-if="checkupOpen" id="delivery-checkup" ref="readiness" :route="route" :disabled="busy" :current="editing"
          :prepaid-limits="!!tenant && missingPrepaidLimits" panel-id="delivery-setup"
          @prepare="prepare" @loaded="focusNextAction" @recheck="reloadPreparation">
          <template #preparation>
            <section id="delivery-setup" ref="setupPanel" v-show="inPrep && !leaving" tabindex="-1" class="delivery-panel setup-panel" :aria-label="panelTitle" :inert="checking">
              <div class="panel-content" @input="markDraft">
                <header class="row">
                  <strong>{{ panelTitle }}</strong>
                  <ElButton native-type="button" class="btn btn-ghost btn-sm end" :disabled="busy" @click="collapse"><ChevronUp :size="14" />{{ tr('收起') }}</ElButton>
                </header>
                <PrepareModelLimits v-if="preparations.specs" v-show="editing === 'specs'" v-bind="preparations.specs" :checking="checking"
                  @busy="panelBusy" @loaded="reveal('specs')" @complete="prepared('specs')" @recheck="reloadPreparation" />
                <PricingPreparation v-if="preparations.pricing" v-show="priceOpen" :visible="priceOpen" v-bind="preparations.pricing" :checking="checking" @busy="panelBusy"
                  @loaded="reveal('pricing')" @complete="prepared('pricing')" @updated="readiness?.load()" @recheck="reloadPreparation" />
                <PrepareDiagnosticTeam v-if="preparations.diagnostic" v-show="editing === 'diagnostic'" :visible="editing === 'diagnostic'"
                  v-bind="preparations.diagnostic" @busy="panelBusy"
                  @loaded="reveal('diagnostic')" @complete="prepared('diagnostic')" @updated="diagnosticUpdated" />
              </div>
            </section>
          </template>
          <template #default="{ ready, blocked }">
            <div class="probe-bar">
              <div v-if="protocols.length > 1" class="row">
                <label class="sub" for="delivery-probe-protocol">{{ tr('本次体检协议') }}</label>
                <ElSelect
                  id="delivery-probe-protocol"
                  class="mono delivery-protocol-select"
                  :model-value="route.target.protocol"
                  :disabled="busy || !!unresolvedProbe"
                  :aria-label="tr('本次体检协议')"
                  :teleported="false"
                  popper-class="zw-select-popper"
                  @update:model-value="changeProtocol($event)"
                >
                  <ElOption v-for="protocol in protocols" :key="protocol" :value="protocol" :label="protocol" />
                </ElSelect>
              </div>
              <div class="row probe-actions">
                <ElButton v-if="!unresolvedProbe" ref="probeButton" native-type="button" class="btn btn-sm disclosure" :class="{ 'probe-ready': ready }"
                  :disabled="busy || estimating || blocked" :aria-expanded="editing === 'probe'" aria-controls="delivery-probe" @click="previewProbe($event.currentTarget)">
                  {{ writing === 'probe' ? tr('体检中…') : estimating ? tr('加载中…') : tr('完整体检 · 查看费用') }}
                </ElButton>
                <ElButton v-else ref="probeButton" native-type="button" class="btn btn-sm" :disabled="busy || estimating" @click="readProbe">{{ tr('核对体检报告') }}</ElButton>
                <ElButton ref="trialButton" native-type="button" class="btn btn-sm" :disabled="busy || blocked" @click="tryModel">{{ tr('去试调') }}<ArrowUpRight :size="14" /></ElButton>
              </div>
            </div>
          </template>
        </ProbePreparation>
        <section id="delivery-probe" ref="probePanel" v-show="inProbe && !leaving" tabindex="-1" class="delivery-panel setup-panel" :aria-label="panelTitle" :inert="checking">
          <div class="panel-content">
            <header class="row">
              <strong>{{ panelTitle }}</strong>
              <ElButton native-type="button" class="btn btn-ghost btn-sm end" :disabled="busy" @click="collapse"><ChevronUp :size="14" />{{ tr('收起') }}</ElButton>
            </header>
            <ProbeConfirmation v-if="probePlan" :plan="probePlan" :demo="adminSession.mode === 'demo'" @cancel="collapse" @confirm="runProbe" />
            <p v-else-if="estimating" role="status" class="loading-note">{{ tr('读取报价…') }}</p>
          </div>
        </section>
        <div v-if="probeResult" class="row" role="status">
          <ElTag :type="probeResult.status === 'done' ? 'success' : 'warning'" effect="light" size="small">{{ probeResult.text }}</ElTag>
          <span v-if="report.data.requestId" class="mono sub">{{ tr('请求 ID') }} {{ report.data.requestId }}</span>
        </div>
        <ElAlert v-if="issue" type="warning" :closable="false" show-icon>{{ issue }}</ElAlert>
      </div>
      <StorefrontReadiness v-if="retailSite" class="availability" embedded :public-model="publicModel" :inert="!!leaving || busy"
        @navigate="(page, params) => leave('navigate', page, params)" />
      <section v-else-if="!internalSite" class="step availability" :inert="!!leaving">
        <div class="row scope-row">
          <strong>{{ tr('开放范围') }}</strong>
          <div v-if="accounts && canEditScope" class="scope-options" role="group" :aria-label="tr('开放范围')">
            <button v-for="all in [false, true]" :key="String(all)" type="button"
              :aria-pressed="openToAll === all" :disabled="scopeLocked || !!scopeReview"
              @click="setScope(all)">
              {{ all ? tr('全部团队可用') : tr('仅指定团队可用') }}
            </button>
          </div>
          <div v-if="scopeReview && canEditScope" class="row" role="alert">
            <span class="scope-note scope-warn">{{ tr('确认将「{0}」开放给所有符合条件的现有和后续普通团队？', publicModel) }}</span>
            <ElButton class="btn btn-sm" native-type="button" @click="scopeReview = null">{{ tr('取消') }}</ElButton>
            <ElButton class="btn btn-sm btn-danger" native-type="button" :disabled="scopeLocked" data-action="confirm-all-teams"
              @click="setScope(true, true)">{{ tr('确认开放') }}</ElButton>
          </div>
          <span v-else-if="accounts && canEditScope" class="scope-note" :class="{ 'scope-warn': openToAll }" role="status">
            <AlertTriangle v-if="openToAll" :size="14" aria-hidden="true" />
            <span v-if="restricted">{{ openToAll ? tr('仅对满足下方条件的现有及后续团队开放。') : tr('选择全部团队后，现有授权限制仍然生效。') }}</span>
            <span v-else>{{ openToAll ? tr('已对所有现有和后续普通团队开放。') : tr('确认后将向所有现有及后续普通团队开放。') }}</span>
          </span>
          <ElButton v-else-if="accounts && !canEditScope" native-type="button" class="btn btn-sm" :disabled="busy" :aria-busy="checking" @click="check()">
            <RefreshCw :size="14" />{{ tr('重新检查') }}
          </ElButton>
        </div>
        <p v-if="restricted && !businessSite && !packages.contracts" class="sub">{{ tr('已有访问限制，开放范围只包括符合条件的团队。可在扩展能力中查看合同定价。') }}</p>
        <p class="sub" v-else-if="restricted">
          {{ tr('此调用名受客户组或合同标签限制。') }}
          <span v-if="publication.groupIds?.length">{{ tr('客户组') }} {{ publication.groupIds.join(tr('、')) }}</span>
          <span v-if="publication.contractTags?.length">{{ tr('合同标签') }} {{ publication.contractTags.join(tr('、')) }}</span>
        </p>
        <p v-if="!accounts" class="sub">{{ tr('请联系{0}管理员。', tr('租户与团队')) }}</p>
        <p v-else-if="!canEditScope" class="sub">{{ tr('开放范围待核对') }}</p>
      </section>
      <p v-else-if="!accounts" class="sub">{{ tr('请联系{0}管理员。', tr('租户与团队')) }}</p>
      <div v-if="accounts && !retailSite && (internalSite || businessSite || !openToAll || teamId || teamName)" class="delivery-team"
        :class="{ availability: internalSite }" :inert="!!leaving || !!employee">
        <div class="row">
          <strong>{{ internalSite ? tr('内部部门') : tr('交付团队') }}</strong>
          <span v-if="internalSite" class="sub">{{ tr('选择部门，开通模型权限并确认成员。内部部门无需充值或授信。') }}</span>
          <span v-else-if="businessSite" class="sub">{{ tr('选择客户团队，预览合同价后确认授权，核对成员和预付余额或授信。') }}</span>
          <span v-else class="sub">{{ tr('给成员开通时再选团队，自己体检或试调无需新建。') }}</span>
        </div>
        <div class="row">
          <CatalogPicker :model-value="teamId" :load-page="teamPage" name-first :items="team ? [team] : []"
            :disabled="busy || !!pendingMember" :label="internalSite ? tr('内部部门') : tr('团队')" :empty-label="teamId ? tr('清除选择') : undefined"
            @select="selectTeam($event.id)" />
          <ElButton v-if="awaitingTeamId" class="btn btn-sm" native-type="button" :aria-busy="readingTeam" :disabled="busy || readingTeam || !!pendingMember"
            @click="selectTeam(awaitingTeamId)"><RefreshCw :size="14" />{{ tr('核对新团队') }}</ElButton>
          <ElButton v-else-if="internalSite || businessSite || !openToAll || teamName" class="btn btn-sm" native-type="button" :disabled="busy || readingTeam || !!pendingMember" :aria-expanded="editing === 'team'" aria-controls="delivery-team"
            @click="openPanel('team', $event.currentTarget)">
            <Plus :size="14" />{{ creatingUnknown ? tr('核对新团队') : internalSite ? tr('创建内部部门') : tr('新建团队') }}
          </ElButton>
        </div>
        <ElAlert v-if="teamError && editing !== 'team'" type="warning" :closable="false" show-icon>
          {{ teamError }}
          <ElButton v-if="teamId && teamId !== awaitingTeamId" class="btn btn-sm" native-type="button" :disabled="busy || readingTeam"
            :aria-busy="readingTeam" @click="selectTeam(teamId)"><RefreshCw :size="14" />{{ tr('重新检查') }}</ElButton>
        </ElAlert>
        <p v-if="readingTeam" class="loading-note" role="status">{{ tr('正在核对…') }}</p>
        <p v-else-if="team && !tenant" class="sub">{{ tr('团队已过期，请更换或续期。') }}</p>
        <template v-else-if="tenant">
          <div class="row">
            <ElTag v-if="effective" type="success" effect="light" size="small">{{ tr('调用名已在团队有效范围内。') }}</ElTag>
            <ElButton v-else-if="canGrant" native-type="button" class="btn btn-sm" :class="{ 'btn-primary': !!report && !editing }"
              :disabled="busy" :aria-expanded="editing === 'grant'" aria-controls="delivery-team" @click="openPanel('grant', $event.currentTarget)">{{ businessSite ? tr('核对报价与授权') : tr('给团队授权') }}</ElButton>
            <span v-else class="sub">{{ businessSite || packages.contracts ? tr('调用名尚未生效，请核对单独授权、客户组与合同标签。') : tr('调用名尚未生效，请核对授权范围。') }}</span>
            <ElButton native-type="button" class="btn btn-sm" :disabled="busy" :aria-expanded="editing === 'member'" aria-controls="delivery-team"
              @click="openPanel('member', $event.currentTarget)">{{ members.length ? tr('查看成员') : tr('添加成员') }}</ElButton>
            <a class="btn btn-sm" target="_blank" rel="opener"
              :href="routeHash('accounts', { ...grantTarget, tab: 'members' })">{{ tr('管理团队') }}<ArrowUpRight :size="14" /></a>
          </div>
          <p v-if="team.internalUse" class="sub">{{ tr('内部部门只统计用量和采购成本，无需对客报价。') }}</p>
          <div v-else class="row">
            <span v-if="businessSite" class="sub">{{ expiresLabel(team, adminSession.timeZone) }}<template v-if="team.expiresAt"> · {{ adminSession.timeZone }}</template></span>
            <span v-if="wallet" class="sub">{{ settlement(team, wallet) }}</span>
            <span v-else-if="createdId === teamId && team.billingMode === 'PREPAID'" class="sub">{{ tr('新团队为预付，初始余额为零。') }}</span>
            <span v-else-if="businessSite" class="sub">{{ settlement(team, null) }}</span>
            <span v-else class="sub">{{ team.billingMode === 'POSTPAID' ? tr('后付') : tr('预付') }}</span>
            <a v-if="hasPerm('finance')" class="btn btn-sm" target="_blank" rel="opener"
              :href="routeHash('accounts', { ...grantTarget, tab: 'wallet' })">{{ tr('管理团队资金') }}<ArrowUpRight :size="14" /></a>
            <span v-else class="sub">{{ tr('请联系{0}管理员。', tr('账务与钱包')) }}</span>
          </div>
          <template v-if="effective">
            <p v-if="!team.internalUse && quoteResult" class="sub" role="status">
              {{ quoteResult.text }}
              · {{ tr('报价按 1,000 输入和 500 输出 Token 试算，最终以实际准入为准。') }}
            </p>
            <div class="row">
              <a v-if="!team.internalUse && pricing" class="btn btn-sm" target="_blank" rel="opener"
                :href="routeHash('pricing', { ...grantTarget, tab: 'models' })">{{ tr('打开完整定价') }}<ArrowUpRight :size="14" /></a>
              <span v-else-if="!team.internalUse" class="sub">{{ tr('请联系{0}管理员。', tr('价目与定价')) }}</span>
              <template v-if="instructions">
                <ElButton native-type="button" class="btn btn-sm" :disabled="busy" :aria-expanded="editing === 'instructions'" aria-controls="delivery-team"
                  @click="openPanel('instructions', $event.currentTarget)">{{ tr('成员接入说明') }}</ElButton>
                <ElButton class="btn btn-sm" native-type="button" :disabled="busy || copyState === 'copying'" @click="copyInstructions($event.currentTarget)">
                  <Copy :size="14" aria-hidden="true" />{{ tr('复制说明') }}
                </ElButton>
              </template>
              <span v-else class="sub">{{ tr('团队名称或调用名可能包含敏感内容，请核对后再分享。') }}</span>
            </div>
            <div v-if="team.internalUse" class="row" role="status">
              <span v-if="!canReadUsage" class="sub">{{ tr('请联系{0}管理员。', tr('审计与观测')) }}</span>
              <template v-else>
                <CatalogPicker v-if="members.length || team.membersTruncated" :key="teamId" :model-value="memberId" :load-page="employeePage"
                  name-first :items="employees" :disabled="busy" :label="tr('核对员工用量')" :empty-label="memberId ? tr('清除选择') : undefined"
                  @select="chooseEmployee($event.id)" />
                <span v-if="departmentOnly" class="sub">{{ tr('部门已有用量，请选择员工核对本人调用。') }}</span>
                <span v-else-if="backupDelivery" class="sub">{{ tr('所选员工已成功调用，由其他线路交付。') }}</span>
                <span v-else-if="departmentRequest" class="sub">{{ tr('已核对所选员工的调用用量，不向部门收费。') }}</span>
                <a v-if="departmentRequest" class="btn btn-sm" target="_blank" rel="opener"
                  :href="routeHash('billing', { teamId, requestId: departmentRequest })">
                  {{ tr('请求 {0}', departmentRequest) }}<ArrowUpRight :size="14" />
                </a>
                <span v-else class="sub">{{ readingUsage ? tr('正在核对…') : memberId ? tr('近 7 天尚未确认所选员工的成功调用。') : tr('请先选择要核对的员工。') }}</span>
                <ElButton native-type="button" class="btn btn-sm" :disabled="busy || readingUsage" @click="refreshUsage">
                  <RefreshCw :size="14" />{{ tr('重新检查') }}
                </ElButton>
                <a v-if="hasPerm('audit')" class="btn btn-sm" target="_blank" rel="opener"
                  :href="routeHash('analytics', grantTarget)">{{ tr('核对部门用量') }}<ArrowUpRight :size="14" /></a>
              </template>
            </div>
            <p v-if="copyState === 'copied' || copyState === 'manual'" class="sub" role="status">
              {{ copyState === 'copied' ? tr('已复制') : tr('复制失败，请手动选中复制') }}
            </p>
          </template>
        </template>
      </div>
    </template>
    <section id="delivery-team" v-show="editing && !inSetup || leaving" ref="teamPanel" tabindex="-1" class="delivery-panel"
      :aria-label="leaving ? undefined : panelTitle" :inert="checking">
      <div v-if="leaving" class="row">
        <p class="sub">{{ tr('离开将放弃未保存的输入。已提交的操作不会撤销，结果待确认时请先核对原记录。') }}</p>
        <ElButton native-type="button" class="btn btn-sm" @click="leaving = null">{{ tr('取消') }}</ElButton>
        <ElButton native-type="button" class="btn btn-sm btn-danger" @click="proceed(leaving)">
          {{ leaving.page === 'playground' ? tr('放弃并前往{0}', tr('运营调试台')) : tr('放弃并继续') }}<ArrowUpRight v-if="leaving.page" :size="14" />
        </ElButton>
      </div>
      <div v-show="!leaving && !!editing && !inSetup" class="panel-content" @input="markDraft">
        <header class="row">
          <strong>{{ panelTitle }}</strong>
          <span class="mono sub">{{ ['team', 'grant', 'member', 'instructions'].includes(editing) ? (editing === 'team' ? '' : team?.name) : publicModel }}</span>
          <ElButton native-type="button" class="btn btn-ghost btn-sm end" :disabled="busy" @click="collapse"><ChevronUp :size="14" />{{ tr('收起') }}</ElButton>
        </header>
        <template v-if="editing === 'team'">
          <p v-if="internalSite" class="sub">
            {{ tr('部门永不过期，成员与授权单独设置。') }} {{ internalDepartmentLimits() }} {{ tr('创建后不能改为收费团队。') }}
          </p>
          <p v-else-if="businessSite" class="sub">{{ tr('预付团队初始余额为零，后付团队按授信条件结算。成员和授权另行确认。') }}</p>
          <p v-else class="sub">{{ tr('新建永不过期的预付团队，初始余额为零。成员、授权和资金需单独设置。') }}</p>
          <div v-if="creatingUnknown" class="row">
            <strong>{{ teamName }}</strong>
            <CatalogPicker :load-page="createdTeams" name-first :label="tr('核对新团队')" :disabled="busy || readingTeam"
              @select="selectTeam($event.id)" />
          </div>
          <form v-else :class="businessSite ? 'form-stack' : 'row'" @submit.prevent="createTeam">
            <div v-if="businessSite" class="field">
              <label for="delivery-team-name">{{ tr('团队名称') }}</label>
              <ElInput id="delivery-team-name" v-model="teamName" maxlength="120" required :disabled="busy" />
            </div>
            <ElInput v-else v-model="teamName" maxlength="120" :disabled="busy" :placeholder="tr('团队名称')" :aria-label="tr('团队名称')" />
            <NewTeamTerms v-if="businessSite" :new-team="terms" :new-team-mode-options="teamModes" :disabled="busy"
              :time-zone="adminSession.timeZone" @mode-change="terms.unlimited = false" />
            <ElSegmented v-else-if="!internalSite" v-model="currency" :options="CURRENCY_OPTIONS" size="small" :disabled="busy" :aria-label="tr('钱包币种')" />
            <div class="row">
            <ElButton native-type="submit" class="btn btn-sm btn-primary" :disabled="busy || !teamName.trim()">{{ tr('创建并选中') }}</ElButton>
            <ElButton native-type="button" class="btn btn-sm" :disabled="busy" @click="collapse">{{ tr('取消') }}</ElButton>
            </div>
          </form>
          <ElAlert v-if="teamError" type="warning" :closable="false" show-icon>{{ teamError }}</ElAlert>
        </template>
        <TeamModelGrants v-else-if="editing === 'grant' && canGrant" :key="teamId + publicModel" :team="team" :add-model="publicModel"
          :preview-protocol="businessSite ? route.target.protocol : undefined"
          @busy="setWrite($event ? 'grant' : '')" @verified="verified" @cancel="collapse" />
        <template v-else-if="editing === 'member' && tenant">
          <div v-if="members.length" class="row">
            <ElTag v-for="user in members.slice(0, 10)" :key="user.id" type="info" effect="light" size="small">{{ user.login || user.id }}</ElTag>
            <span v-if="members.length > 10 || team.membersTruncated" class="sub">{{ tr('仅显示前 10 位成员。完整名单请打开团队管理。') }}</span>
          </div>
          <p v-if="!employee" class="sub">{{ tr('选择现有门户用户，按普通成员加入此团队。不会授予管理员权限。') }}</p>
          <NewPortalUser v-if="employee" embedded :draft="employee" :department="team.name" :busy="busy" :error="employeeError"
            @cancel="cancelEmployee" @submit="createEmployee" />
          <div v-else class="row">
            <CatalogPicker :key="teamId" :model-value="selectedMember?.id || ''" :load-page="memberPage" name-first
              :items="selectedMember ? [selectedMember] : []" :disabled="busy || !!pendingMember" :label="tr('选择门户用户')"
              @select="selectedMember = $event; memberMessage = ''" />
            <ElButton native-type="button" class="btn btn-sm btn-primary" :disabled="busy || !selectedMember?.id" @click="addMember">
              {{ pendingMember ? tr('核对成员') : tr('添加成员') }}
            </ElButton>
            <ElButton v-if="team.internalUse && !pendingMember" ref="employeeButton" native-type="button"
              class="btn btn-sm" :disabled="busy" @click="openEmployee"><Plus :size="14" />{{ tr('新建员工账号') }}</ElButton>
          </div>
          <p v-if="memberMessage" ref="memberNotice" tabindex="-1" role="status">{{ memberMessage }}</p>
        </template>
        <p v-else-if="editing === 'instructions'" class="instructions">{{ instructions }}</p>
      </div>
    </section>
    <footer class="actions row" :inert="!!leaving">
      <ElButton native-type="button" class="btn btn-sm btn-ghost" :disabled="!!writing" @click="leave('back')">
        <ChevronLeft :size="14" />{{ tr('上一步') }}
      </ElButton>
      <ElButton native-type="button" class="btn btn-sm end" :disabled="!!writing" @click="leave('close')">{{ listed ? tr('完成') : tr('稍后继续') }}</ElButton>
    </footer>
  </section>
</template>

<style scoped>
.quick-delivery, .step, .delivery-team { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); min-width: 0; overflow-wrap: anywhere; font-size: var(--font-size-13); }
.quick-delivery { min-height: 100%; align-content: start; }
.quick-delivery a { text-decoration: none; }
.quick-delivery p { margin: 0; }
.step { border-top: 1px solid var(--border-subtle); padding-top: var(--space-5); margin-top: var(--space-2); }
.row { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-3); }
.row > .el-input, .row > .catalog-picker { flex: 1 1 180px; min-width: 0; }
.row > .lookup { flex: none; }
.row > .currency { flex: 0 0 70px; }
.row .end { margin-left: auto; }
.path { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--space-4); margin: 0; }
.path dt { font-size: var(--font-size-12); color: var(--text-secondary); }
.path dd { margin: var(--space-1) 0 0; font-weight: var(--weight-medium); }
.path .el-tag { margin-left: var(--space-2); }
.delivery-protocol-select { width: 220px; max-width: 100%; }
.probe-bar { display: grid; gap: var(--space-3); padding-top: var(--space-3); border-top: 1px solid var(--border-subtle); }
.scope-note {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-sm);
  color: var(--text-secondary);
  font-size: var(--font-size-12);
  font-weight: var(--weight-medium);
}
.scope-warn { background: var(--warn-soft); color: var(--warn); }
.scope-warn svg { flex: none; }
.scope-options { display: flex; padding: var(--space-1); border-radius: var(--radius-md); background: var(--segment-bg); }
.scope-options button { border-radius: var(--radius-sm); padding: var(--space-2) var(--space-4); cursor: pointer; background: transparent; font-size: var(--font-size-13); color: var(--text-secondary); }
.scope-options button[aria-pressed=true] { background: var(--surface); color: var(--text); font-weight: var(--weight-semibold); box-shadow: var(--shadow-segment); }
.scope-options button:disabled { cursor: default; opacity: .65; }
.probe-ready { color: var(--accent-soft-text); }
.el-tag { height: auto; white-space: normal; }
.delivery-panel, .panel-content { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-4); }
.delivery-panel { border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--surface-subtle); padding: var(--space-5); scroll-margin-block: var(--space-8) var(--space-4); }
.delivery-panel:focus { outline: none; }
.delivery-panel :deep(.confirmation) { margin: 0; }
.delivery-panel :deep(.grant-list) { max-height: none; overflow: visible; }
.instructions { user-select: all; line-height: 1.6; }
[aria-expanded="true"].btn { color: var(--accent-soft-text); background: var(--accent-soft); }
@media (width < 600px) {
  .path { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .scope-options { width: 100%; }
  .scope-options button { flex: 1; padding: var(--space-3); }
  .probe-actions .btn { padding-inline: var(--space-3); min-height: 36px; }
  .delivery-panel { padding: var(--space-3); }
  .btn { max-width: 100%; white-space: normal; height: auto; min-height: var(--form-control-height); }
}
</style>
