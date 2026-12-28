<script setup>
import { ElAlert, ElButton, ElCheckbox, ElDisclosure, ElInput, ElOption, ElSelect, ElSwitch, ElTag } from '../../../common-fe/src/utils/ui.js'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { ArrowUpRight, ChevronLeft, Copy, KeyRound, Shield, Terminal, X } from 'lucide-vue-next'
import { portalApi, session } from '../api/client.js'
import { tr, useMessage } from '../i18n/index.js'
import { keyOption, keyPrefix, personalKey, validKeyTag } from '../utils/modelKey.js'
import { keyProblem } from '../utils/firstRequest.js'
import { clientDestination, clientOptions, clientUrls, protocolOrder, writeOpenCodeConfig } from '../utils/clientSetup.js'
import { exactExpiry, keyExpiryFields, teamExpired, teamExpiryNotice, useKeyTime } from '../utils/keyExpiry.js'
import { budgetFields, guardrailDefaults, modelRestrictionError, parseIpListScan, useKeyTarget } from '../utils/keyGuardrails.js'
import ClientSetupPanel from './ClientSetupPanel.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import KeyLimitFields from './KeyLimitFields.vue'
import KeyExpiryField from './KeyExpiryField.vue'
import KeySummary from './KeySummary.vue'
import LanguageSwitch from './LanguageSwitch.vue'
import ModelAllowlist from './ModelAllowlist.vue'
import PortalEntitySelect from './PortalEntitySelect.vue'

const props = defineProps({ team: { type: Object, required: true } })
const emit = defineEmits(['close', 'refresh', 'choice', 'toast', 'open-playground', 'navigate'])
const setup = ref(null)
const inSetup = ref(false)
const startedInSetup = ref(false)
const nameInput = ref(null)
const resultHeading = ref(null)
const copyNotice = ref(null)
const confirmBack = ref(null)
const confirmAction = ref('')
const issueError = useMessage()
const unconfirmed = ref(false)
const loading = ref(false)
const loadError = ref(false)
const keys = ref([])
const now = useKeyTime(keys, () => props.team)
const teamUnavailable = computed(() => teamExpired(props.team, now.value))
const deadline = computed(() => teamExpiryNotice(props.team, now.value, session.timeZone))
const teamModels = computed(() => props.team?.models || [])
const grantedNames = computed(() => new Set(teamModels.value))
const ownsKey = key => personalKey(key, session.user?.id, props.team.id)
const issuedSecret = ref(null)
const issueTarget = ref(null)
const issuedFor = ref(null)
const issuing = ref(false)
const copying = ref(false)
const copyFailed = ref(false)
const approvedConfig = shallowRef(null)
const writingConfig = shallowRef(null)
const configCopied = ref('')
const clipboardDenied = ref(false)
const copyBusy = computed(() => copying.value || !!writingConfig.value)

const newKeyDefaults = {
  ...guardrailDefaults, name: '', keyTag: '', retryEnabled: true, affinityEnabled: true,
  allowProtocolConversion: true, expirePreset: 'never',
}
const form = reactive({ ...newKeyDefaults, allowedModels: [] })

const invalidTag = computed(() => !!form.keyTag && !validKeyTag(form.keyTag))
const createExpiry = computed(() => keyExpiryFields(form, session.timeZone, false, now.value))
const createDeadline = computed(() => teamExpiryNotice(props.team, now.value, session.timeZone, createExpiry.value?.expiresAt))
const createModelError = computed(() => modelRestrictionError(form, grantedNames.value))
const limitsOpen = ref(false)
const limitProblem = computed(() => {
  if (createModelError.value) return createModelError.value
  if (invalidTag.value) return tr('请检查业务标签。')
  return createExpiry.value ? '' : tr('请选择未来的到期时间。')
})
const scopeSummary = computed(() => {
  const names = form.allowedModels
  const parts = [!form.restrictModels ? tr('全部授权模型')
    : names.length === 1 ? names[0] : tr('已选 {0} 个模型', [names.length])]
  if (createExpiry.value) {
    const expiry = createExpiry.value.expiresAt
    parts.push(expiry ? tr('到期时间 {0}', [exactExpiry(expiry, session.timeZone)]) : tr('Key 无固定到期日'))
  }
  if (!props.team.internalUse) {
    const period = form.budgetPeriod === 'daily' ? tr('每日') : tr('每月')
    parts.push(form.budgetLimit.trim() ? tr('{0}预算 {1} {2}', [period, form.budgetLimit, form.budgetCurrency]) : tr('未设 Key 预算'))
  }
  if (form.rpmLimit) parts.push(tr('RPM：{0}', [form.rpmLimit]))
  if (form.tpmLimit) parts.push(tr('TPM：{0}', [form.tpmLimit]))
  const sources = parseIpListScan(form.allowedIpsText)
  if (sources.length) parts.push(tr('IP 白名单 {0}', [sources.length]))
  if (form.keyTag) parts.push(form.keyTag)
  if (!form.retryEnabled) parts.push(tr('重试已关闭'))
  parts.push(form.affinityEnabled ? tr('已开启渠道亲和') : tr('已关闭渠道亲和'))
  if (!form.allowProtocolConversion) parts.push(tr('协议转换已关闭'))
  return parts.join(' · ')
})
const { checkedModel, targetLoading, targetError, needsConversion, checkTarget } = useKeyTarget(() => props.team, issueTarget)
const unconfirmedKeys = computed(() => keys.value.filter(key => ownsKey(key) && key.name === form.name.trim()).map(keyOption))
const clientDestinations = clientOptions.filter(option => option.address)
const resultModel = ref('')
const resultModels = computed(() => {
  const names = issuedRecord.value?.allowedModels
  return teamModels.value.filter(name => !names?.length || names.includes(name)).map(id => ({ id }))
})
const canConfigure = computed(() => {
  if (!issueTarget.value) return true
  if (issueTarget.value.protocol) return protocolOrder.includes(issueTarget.value.protocol)
  return !!checkedModel.value?.protocols.some(protocol => protocolOrder.includes(protocol))
})
const canTry = computed(() => canConfigure.value && !loading.value && !issuedProblem.value && !targetLoading.value && !targetError.value)
const apiUrls = computed(() => {
  if (session.modelBaseStatus === 'error' || session.modelBaseStatus === 'loading') return null
  try { return clientUrls(session.modelApiBase) } catch { return null }
})
const issuedRecord = computed(() => keys.value.find(k => k.id === issuedSecret.value?.id && ownsKey(k)))
const issuedDeadline = computed(() => teamExpiryNotice(props.team, now.value, session.timeZone, issuedRecord.value?.expiresAt))
const issuedProblem = computed(() => {
  if (teamUnavailable.value) return deadline.value
  if (!issuedRecord.value) return tr('无法核对此 Key，请刷新后重试。')
  return keyProblem(issuedRecord.value, {
    team: props.team,
    model: issueTarget.value?.publicModel, needsConversion: !!issueTarget.value && needsConversion.value, now: now.value,
  })
})
const destination = computed(() => {
  const choice = issueTarget.value
  if (!issuedSecret.value || !choice || loading.value || issuedProblem.value || targetLoading.value || targetError.value) return null
  if (!grantedNames.value.has(choice.publicModel) || (needsConversion.value && !props.team.allowProtocolConversion)) return null
  if (session.modelBaseStatus !== 'ready') return null
  return clientDestination(choice, session.modelApiBase)
})
const setupFields = computed(() => {
  if (!destination.value) return []
  const { option, address, publicModel } = destination.value
  const rows = [{ id: 'address', name: option.field?.() || 'Base URL', value: address }]
  if (option.path) rows.push({ id: 'path', name: 'API Path', value: option.path })
  rows.push({ id: 'publicModel', name: tr('模型 ID'), value: publicModel })
  return rows
})
// Approval belongs to this exact destination, even when the user switches away and back.
watch(destination, () => {
  approvedConfig.value = writingConfig.value = null
  configCopied.value = ''
}, { flush: 'sync' })

function secureClipboard() {
  try { return window.isSecureContext === true && typeof navigator.clipboard?.writeText === 'function' }
  catch { return false }
}

async function copySetting(part) {
  now.value = Date.now()
  const current = destination.value
  if (!current || copyBusy.value || clipboardDenied.value || confirmAction.value) return
  const includeKey = part === 'config'
  if (includeKey) {
    if (current.option.id !== 'opencode' || approvedConfig.value !== current || !current.secure) return
    approvedConfig.value = null
  }
  const field = setupFields.value.find(row => row.id === part)
  if (!includeKey && (!current.option.field || !field)) return
  writingConfig.value = current
  configCopied.value = ''
  copyFailed.value = false
  try {
    if (!secureClipboard()) {
      clipboardDenied.value = true
      return
    }
    if (includeKey) await writeOpenCodeConfig(current, issuedSecret.value.apiKey)
    else await navigator.clipboard.writeText(field.value)
    if (current === destination.value) configCopied.value = part
  } catch {
    if (current === destination.value) clipboardDenied.value = true
  } finally {
    if (writingConfig.value === current) writingConfig.value = null
  }
  // Requiring fresh consent disables the copy button. Keep keyboard focus on its receipt.
  await nextTick()
  const receipt = copyNotice.value
  if (includeKey && receipt && receipt.ownerDocument.activeElement === receipt.ownerDocument.body) {
    receipt.focus({ preventScroll: true })
    receipt.scrollIntoView({ block: 'nearest' })
  }
}

function chooseResultModel(name) {
  if (issuedFor.value || copyBusy.value || confirmAction.value || !resultModels.value.some(item => item.id === name)) return
  if (resultModel.value === name) return
  resultModel.value = name
  issueTarget.value = null
}

function chooseClient(selection) {
  if (!issuedSecret.value || confirmAction.value || !grantedNames.value.has(selection.publicModel)) return
  const origin = issuedFor.value
  if (origin && (origin.publicModel !== selection.publicModel || (origin.protocol && origin.protocol !== selection.protocol))) return
  if (issuedRecord.value?.allowedModels?.length && !issuedRecord.value.allowedModels.includes(selection.publicModel)) return
  issueTarget.value = { publicModel: selection.publicModel, protocol: selection.protocol, client: selection.client }
  emit('choice', issueTarget.value)
}

function chooseDestination(client) {
  if (!resultModel.value || !clientDestinations.some(option => option.id === client)) return
  chooseClient({ client, publicModel: resultModel.value, protocol: 'openai-chat' })
}

const issueProblem = computed(() => {
  if (teamUnavailable.value) return deadline.value
  if (!issueTarget.value) return ''
  if (targetLoading.value) return tr('正在核对团队授权与个人 Key…')
  if (targetError.value || !grantedNames.value.has(issueTarget.value.publicModel)) return tr('无法核对所选模型和协议，请重试或重新选择。')
  if (!form.restrictModels || !form.allowedModels.includes(issueTarget.value.publicModel)) return tr('请将目标模型加入白名单，或取消此次签发。')
  if (needsConversion.value && !props.team.allowProtocolConversion) return tr('团队尚未开启协议转换。')
  if (needsConversion.value && !form.allowProtocolConversion) return tr('此 Key 尚未开启协议转换。')
  return ''
})

watch(() => form.retryEnabled, (val) => {
  if (!val) form.affinityEnabled = false
})

let issueRevision = 0
let keyListRevision = 0
let previousFocus
function clearIssue() {
  issueRevision++
  if (issuedSecret.value) issuedSecret.value.apiKey = ''
  issuedSecret.value = null
  issueTarget.value = issuedFor.value = null
  confirmAction.value = resultModel.value = issueError.value = ''
  unconfirmed.value = issuing.value = copying.value = copyFailed.value = clipboardDenied.value = false
  approvedConfig.value = writingConfig.value = previousFocus = null
  configCopied.value = ''
  limitsOpen.value = false
  Object.assign(form, newKeyDefaults, { allowedModels: [] })
}

function reset() {
  clearIssue()
  keyListRevision++
  keys.value = []
  loading.value = loadError.value = inSetup.value = startedInSetup.value = false
}

function dismissIssue() {
  reset()
  emit('close')
}

async function load() {
  const revision = ++keyListRevision
  loading.value = true
  loadError.value = false
  try {
    const result = await portalApi.listKeys({ teamId: props.team.id, scope: 'own' })
    if (revision !== keyListRevision) return
    keys.value = (result || []).filter(ownsKey)
    loadError.value = !Array.isArray(result)
  } catch {
    if (revision === keyListRevision) {
      keys.value = []
      loadError.value = true
    }
  } finally {
    if (revision === keyListRevision) loading.value = false
  }
}

async function open(...args) {
  reset()
  startedInSetup.value = inSetup.value = true
  const revision = issueRevision
  await nextTick()
  if (revision === issueRevision) await setup.value?.open(...args)
}

function openCreate(selection = null) {
  if (issuing.value || issuedSecret.value || !session.user || teamExpired(props.team)) return false
  if (selection && !grantedNames.value.has(selection.publicModel)) return false
  const resume = inSetup.value && issueTarget.value && selection &&
    ['publicModel', 'protocol', 'client'].every(key => issueTarget.value[key] === selection[key])
  if (!resume) {
    clearIssue()
    issueTarget.value = selection && { publicModel: selection.publicModel, protocol: selection.protocol, client: selection.client }
    const client = clientOptions.find(c => c.id === selection?.client)?.name
    const name = selection ? [client, selection.publicModel].filter(Boolean).join(' · ') : ''
    Object.assign(form, {
      name: name.length <= 120 ? name : client || '',
      restrictModels: !!selection,
      allowedModels: selection ? [selection.publicModel] : [],
    })
  }
  now.value = Date.now()
  inSetup.value = false
  if (selection) emit('choice', issueTarget.value)
  nextTick(() => nameInput.value?.focus({ preventScroll: true }))
  return true
}

async function submitCreate() {
  if (inSetup.value || unconfirmed.value || issuing.value || issuedSecret.value || invalidTag.value || !form.name.trim()) return
  now.value = Date.now()
  if (createModelError.value || !createExpiry.value || issueProblem.value) return
  const payload = {
    ...createExpiry.value,
    teamId: props.team.id,
    name: form.name.trim(),
    retryEnabled: form.retryEnabled,
    affinityEnabled: form.affinityEnabled,
    allowProtocolConversion: form.allowProtocolConversion,
    ...budgetFields(props.team, form),
    allowedModels: form.restrictModels ? [...form.allowedModels] : [],
  }
  if (form.keyTag) payload.keyTag = form.keyTag
  const rpmStr = String(form.rpmLimit || '').trim()
  if (rpmStr) payload.rpmLimit = Number.parseInt(rpmStr, 10)
  const tpmStr = String(form.tpmLimit || '').trim()
  if (tpmStr) payload.tpmLimit = Number.parseInt(tpmStr, 10)
  const ips = parseIpListScan(form.allowedIpsText)
  if (ips.length > 256) {
    issueError.value = () => tr('IP 白名单最多配置 256 条')
    return
  }
  if (ips.length) payload.allowedIps = ips

  // A refresh clears checkedModel while re-reading the publication. Keep the grant required at submit.
  issuedFor.value = issueTarget.value && { ...issueTarget.value, needsConversion: needsConversion.value }
  issuing.value = true
  issueError.value = ''
  const revision = issueRevision
  try {
    const res = await portalApi.createKey(payload)
    if (revision !== issueRevision) return
    if (!res?.id || !res.apiKey) throw new Error()
    issuedSecret.value = { id: res.id, apiKey: res.apiKey }
    resultModel.value = issueTarget.value?.publicModel || ''
    nextTick(() => resultHeading.value?.focus({ preventScroll: true }))
  } catch (e) {
    if (revision !== issueRevision) return
    if (e.status >= 400 && e.status < 500 && e.status !== 408) {
      issueError.value = e.message
      return
    }
    // A lost response can still mean a live Key exists. A matching name cannot prove which one.
    unconfirmed.value = true
  } finally {
    if (revision === issueRevision) issuing.value = false
  }
  emit('refresh')
  await load()
}

function review(action) {
  if (confirmAction.value || !issuedSecret.value) return
  previousFocus = resultHeading.value?.ownerDocument?.activeElement
  approvedConfig.value = null
  confirmAction.value = action
  nextTick(() => confirmBack.value?.ref?.focus({ preventScroll: true }))
}

function returnToResult() {
  confirmAction.value = ''
  const focus = previousFocus
  previousFocus = null
  nextTick(() => (focus?.isConnected ? focus : resultHeading.value)?.focus({ preventScroll: true }))
}

function confirmLeave() {
  if (!confirmAction.value || !issuedSecret.value) return
  if (confirmAction.value === 'setup') {
    if (!canTry.value || copyBusy.value) return
    const key = issuedRecord.value
    const target = issueTarget.value
    // Only public IDs and the guardrails go to the ordinary, template-only configuration.
    return open(key.allowedModels || [], target?.publicModel || resultModel.value, target?.protocol, target?.client, key.id)
  }
  dismissIssue()
}

function closeCreate() {
  if (issuing.value) return
  if (confirmAction.value) return returnToResult()
  if (issuedSecret.value) return review('close')
  if (!inSetup.value && startedInSetup.value) {
    inSetup.value = true
    nextTick(() => setup.value?.focusCreate())
    return
  }
  dismissIssue()
}

async function copyIssued(tryNow) {
  now.value = Date.now()
  if (!issuedSecret.value || copyBusy.value || confirmAction.value || (tryNow && !canTry.value)) return
  copying.value = true
  copyFailed.value = false
  configCopied.value = ''
  approvedConfig.value = null
  const keyId = issuedSecret.value.id
  const selection = issueTarget.value
  const revision = issueRevision
  try {
    await navigator.clipboard.writeText(issuedSecret.value.apiKey)
  } catch {
    if (revision === issueRevision) copyFailed.value = clipboardDenied.value = true
    return
  } finally {
    if (revision === issueRevision) copying.value = false
  }
  if (revision !== issueRevision || issuedSecret.value?.id !== keyId || selection !== issueTarget.value) return
  if (!tryNow) {
    emit('toast', tr('已复制 API Key，请妥善保存'))
    return
  }
  now.value = Date.now()
  if (!canTry.value || confirmAction.value) return
  dismissIssue()
  if (selection) emit('open-playground', { keyId, publicModel: selection.publicModel, protocol: selection.protocol })
  else emit('open-playground', { keyId })
}

function goTo(page) {
  if (page === 'settings' && !props.team.teamAdmin) return
  if (issuedSecret.value || issuing.value) return
  dismissIssue()
  emit('navigate', page)
}

onMounted(() => window.addEventListener('pagehide', dismissIssue))
onBeforeUnmount(() => {
  window.removeEventListener('pagehide', dismissIssue)
  reset()
})
watch([() => session.authRevision, () => session.activeTeamId, () => props.team.id, () => props.team.teamAdmin,
  () => props.team.internalUse, () => session.mode, () => session.user?.id], dismissIssue, { flush: 'sync' })
watch([teamUnavailable, grantedNames, () => props.team.allowProtocolConversion], () => {
  if (!issuedSecret.value && !issuing.value) return
  if (teamUnavailable.value || (issueTarget.value && !grantedNames.value.has(issueTarget.value.publicModel)) ||
      form.allowedModels.some(name => !grantedNames.value.has(name)) ||
      (issuedFor.value?.needsConversion && !props.team.allowProtocolConversion)) dismissIssue()
}, { flush: 'sync' })
// A failed read is inconclusive. Only discard the one-time result on a confirmed loss of access.
watch(() => {
  const key = issuedRecord.value
  if (!key) return false
  const model = issuedFor.value?.publicModel
  return key.enabled === false || key.deleted || key.revoked ||
    (!!key.expiresAt && !(Date.parse(key.expiresAt) > now.value)) ||
    (!!model && !!key.allowedModels?.length && !key.allowedModels.includes(model))
}, revoked => { if (revoked) dismissIssue() })

defineExpose({ open, openCreate, closeCreate, reset })
</script>

<template>
  <ClientSetupPanel v-if="startedInSetup" v-show="inSetup" ref="setup" :team="team" :keys="keys"
    :now="now" :key-loading="loading" :key-error="loadError" @close="closeCreate" @refresh="inSetup && load()"
    @create="openCreate" @choice="emit('choice', $event)" @navigate="goTo" />
  <form v-if="!inSetup" class="modal-inner issue-panel step-reveal" @submit.prevent="submitCreate">
    <div class="modal-header">
      <ElButton v-if="startedInSetup && !issuedSecret" class="btn btn-ghost btn-sm modal-back" :disabled="issuing"
        @click="closeCreate">
        <ChevronLeft :size="16" />{{ tr('返回接入配置') }}
      </ElButton>
      <h3 ref="resultHeading" tabindex="-1"><KeyRound :size="16" class="u-align-icon u-mr-2 u-accent" />{{ issuedSecret ? tr('API Key 签发成功 · 一键接入') : tr('新建 API Key 与安全护栏') }}</h3>
      <LanguageSwitch />
      <ElButton v-if="!startedInSetup || issuedSecret" class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')"
        :disabled="issuing" @click="closeCreate"><X :size="16" /></ElButton>
    </div>

    <div v-if="issuedSecret" class="modal-body issued-result step-reveal" :inert="!!confirmAction">
      <ElAlert :closable="false" show-icon type="warning" v-if="canConfigure" class="u-m-0"> {{ tr('请先妥善保存 API Key，关闭后无法再次查看。复制并去试调会关闭此窗口，请在下一页手动粘贴。') }} </ElAlert>
      <ElAlert :closable="false" show-icon type="warning" v-else>{{ tr('请先妥善保存 API Key，关闭后无法再次查看。') }}</ElAlert>
      <ElAlert :closable="false" show-icon type="error" v-if="copyFailed" role="alert">{{ tr('复制失败，请选中下方完整密钥手动复制并保存。') }}</ElAlert>
      <div class="secret-box">
        <code class="mono u-break-all">{{ issuedSecret.apiKey }}</code>
        <ElButton class="btn btn-sm btn-primary" :disabled="copyBusy" @click="copyIssued(false)">
          <Copy :size="13" /> {{ tr('复制 Key') }} </ElButton>
      </div>
      <p v-if="loading" role="status" class="loading-note">{{ tr('正在核对团队授权与个人 Key…') }}</p>
      <ElAlert :closable="false" show-icon type="warning" v-else-if="issuedProblem" role="alert">
        {{ issuedProblem }} <ElButton class="btn btn-sm" @click="load">{{ tr('重试') }}</ElButton>
      </ElAlert>
      <KeySummary v-else :record="issuedRecord" :internal-use="team.internalUse" :now="now" />
      <small v-if="!issuedProblem && issuedDeadline" class="deadline">{{ issuedDeadline }}</small>
      <p v-if="!issuedProblem" class="hint">{{ tr('新 Key 需要短暂同步。若首次返回 401，请稍后在「接入我的软件」中免费检查授权。') }}</p>
      <div v-if="canConfigure" class="issued-setup">
        <div v-if="!loading && issuedRecord" class="setup-head">
          <PortalEntitySelect v-if="!issuedFor" class="mono" :items="resultModels" :model-value="resultModel"
            :label="tr('选择授权模型')" :hint="tr('搜索公开模型名或渠道别名')" @update:model-value="chooseResultModel" />
          <strong v-else class="mono">{{ issueTarget.publicModel }} · {{ issueTarget.protocol }}</strong>
          <ElSelect :empty-values="[null, undefined]"
            v-if="!issuedFor || (issuedFor.protocol ? issuedFor.protocol === 'openai-chat' : checkedModel?.protocols.includes('openai-chat'))"
            :disabled="!resultModel || copyBusy || !!confirmAction" :aria-label="tr('选择软件')"
            :model-value="clientDestinations.some(c => c.id === issueTarget?.client) ? issueTarget.client : ''"
            @change="chooseDestination($event)">
            <ElOption disabled value="" :label="tr('选择软件')" />
            <ElOption v-for="item in clientDestinations" :key="item.id" :value="item.id" :label="item.name" />
          </ElSelect>
          <ElButton class="btn btn-sm" :disabled="copyBusy || !canTry || !!confirmAction" @click="review('setup')">
            <ChevronLeft v-if="startedInSetup" :size="15" aria-hidden="true" /><Terminal v-else :size="14" aria-hidden="true" />
            {{ startedInSetup ? tr('返回接入配置') : tr('接入我的软件') }}
          </ElButton>
        </div>
        <p v-if="issueTarget && targetError" class="hint" role="status">
          {{ tr('无法核对所选模型和协议，请重试或重新选择。') }}
          <ElButton class="btn btn-sm" @click="checkTarget">{{ tr('重试') }}</ElButton>
        </p>
        <p v-else-if="session.modelBaseStatus === 'error' || !apiUrls && session.modelBaseStatus === 'ready'" class="hint" role="status">
          {{ tr('模型 API 地址无效，请联系管理员核对。') }}
        </p>
        <p v-else-if="!destination" class="hint">{{ tr('选择支持的客户端可核对地址。查看常规配置时会清除完整密钥，命令和 SDK 示例只使用占位符。') }}</p>
        <template v-else>
          <strong>{{ destination.option.setup() }}</strong>
          <div v-for="row in setupFields" :key="row.id" class="setup-field">
            <span>{{ row.name }}</span>
            <code :id="'issued-' + row.id" class="mono" dir="ltr">{{ row.value }}</code>
            <ElButton v-if="destination.option.field && secureClipboard() && !clipboardDenied" class="btn btn-sm"
              :disabled="copyBusy" :aria-label="tr('复制{0}', [row.name])" @click="copySetting(row.id)">
              <Copy :size="13" aria-hidden="true" />{{ configCopied === row.id ? tr('已复制') : tr('复制') }}
            </ElButton>
          </div>
          <p v-if="destination.external" class="deadline">{{ tr('API 地址与门户不同源，请核对域名和端口。') }}</p>
          <p v-if="destination.option.field" class="hint" role="status">
            {{ tr('请在 {0} 中逐项填写。API Key 请用上方的「复制 Key」单独复制。', [destination.option.name]) }}
            <span v-if="clipboardDenied || !secureClipboard()">{{ tr('剪贴板不可用，请选中各项内容手动复制。') }}</span>
          </p>
          <p v-else-if="!destination.secure" class="hint">{{ tr('此地址仅提供占位符模板。含 Key 的配置需使用 HTTPS 或同源本机回环地址。') }}</p>
          <p v-else-if="clipboardDenied || !secureClipboard()" class="hint" role="status">{{ tr('无法复制含新 Key 的配置，请使用占位符模板。') }}</p>
          <template v-else>
            <ElCheckbox class="confirm-config"
              aria-describedby="issued-address issued-publicModel" :model-value="approvedConfig === destination" :disabled="copyBusy" @change="approvedConfig = $event ? destination : null">
              <span>{{ tr('我确认 OpenCode 使用上方地址。剪贴板可能保存或同步完整 Key，关闭窗口不会清空剪贴板。') }}</span>
            </ElCheckbox>
            <div class="setup-head">
              <ElButton class="btn btn-soft" :disabled="approvedConfig !== destination || copyBusy"
                @click="copySetting('config')">
                <Copy :size="14" aria-hidden="true" />{{ writingConfig ? tr('复制中…') : tr('复制含新 Key 的配置') }}
              </ElButton>
              <span v-if="configCopied === 'config'" ref="copyNotice" role="status" tabindex="-1">{{ tr('已复制。仅合入本机私有配置文件，请勿提交到代码仓库。') }}</span>
            </div>
          </template>
        </template>
      </div>
    </div>

    <div v-else class="modal-body create-body" :inert="issuing || unconfirmed">
      <p v-if="!issueTarget" class="hint">{{ tr('所属团队：{0}', [team.name]) }}</p>
      <div v-if="issueTarget" class="target-line">
        <strong>{{ team.name }}</strong>
        <span class="mono">{{ issueTarget.publicModel }}</span>
        <ElTag size="small" type="info" v-if="issueTarget.protocol">{{ issueTarget.protocol }}</ElTag>
      </div>
      <div class="field">
        <label for="new-key-name">{{ tr('Key 名称') }}</label>
        <ElInput ref="nameInput" id="new-key-name" v-model="form.name" :placeholder="tr('如：生产客服系统 / 临时评测 Key')"
          maxlength="120" required />
      </div>
      <div class="scope-summary">
        <span>{{ scopeSummary }}</span>
        <small v-if="createDeadline && !(teamUnavailable && issueTarget)" class="deadline" role="status">{{ createDeadline }}</small>
        <small v-if="limitProblem" class="deadline" role="alert">{{ limitProblem }}</small>
      </div>
      <label v-if="issueTarget && needsConversion" class="scope-toggle">
        <ElSwitch v-model="form.allowProtocolConversion" />
        <span>{{ tr('允许协议转换（团队级：{0}）', [team.allowProtocolConversion ? tr('已开') : tr('未开')]) }}</span>
      </label>
      <ElAlert :closable="false" show-icon type="warning" v-if="issueProblem" role="status">
        {{ issueProblem }}
        <template v-if="needsConversion && !team.allowProtocolConversion">
          <ElButton v-if="team.teamAdmin" class="btn btn-sm" @click="goTo('settings')">
            {{ tr('管理团队协议') }}<ArrowUpRight :size="14" aria-hidden="true" />
          </ElButton>
          <span v-else>{{ team.internalUse ? tr('请联系部门管理员。') : tr('请联系团队管理员。') }}</span>
        </template>
        <ElButton v-if="targetError" class="btn btn-sm" @click="checkTarget">{{ tr('重试') }}</ElButton>
      </ElAlert>
      <ElDisclosure v-model:open="limitsOpen" class="key-limits settings-block advanced-settings">
        <template #title>{{ tr('高级设置') }}</template>
        <KeyExpiryField v-model:preset="form.expirePreset" v-model:local="form.expireLocal" :time-zone="session.timeZone"
          :invalid="!!form.expireLocal && !createExpiry" />
        <div class="field">
          <label v-if="!issueTarget" class="scope-toggle">
            <ElSwitch v-model="form.restrictModels" aria-describedby="new-key-scope" />
            <span><Shield :size="13" /> {{ tr('限制可用模型') }}</span>
          </label>
          <small v-if="!issueTarget" id="new-key-scope" class="hint">{{ tr('关闭后，这把 Key 可使用团队授权的全部模型。') }}</small>
          <label v-else>{{ tr('调整模型范围') }}</label>
          <ModelAllowlist v-if="form.restrictModels" v-model="form.allowedModels" :models="teamModels" :error="createModelError" />
        </div>
        <KeyLimitFields :internal="team.internalUse" v-model:period="form.budgetPeriod"
          v-model:currency="form.budgetCurrency" v-model:budget="form.budgetLimit"
          v-model:rpm="form.rpmLimit" v-model:tpm="form.tpmLimit" v-model:ips="form.allowedIpsText" />
        <div class="field">
          <label for="new-key-tag">{{ tr('业务标签') }}</label>
          <ElInput id="new-key-tag" v-model="form.keyTag" class="mono" :placeholder="tr('如：{0}', ['userapi-dev'])"
            autocomplete="off" autocapitalize="none" spellcheck="false" :aria-invalid="invalidTag"
            aria-describedby="key-tag-hint" />
          <small id="key-tag-hint" class="hint" :style="invalidTag ? { color: 'var(--danger)' } : null">{{ tr('只允许 1～16 位小写字母、数字和连字符，首尾不能是连字符。') }}</small>
          <small v-if="!invalidTag" class="hint">{{ tr('格式预览') }} <code class="mono">{{ tr('{0}<43 位随机串>', [keyPrefix(form.keyTag)]) }}</code></small>
        </div>
        <div class="u-actions u-gap-5 u-pt-2">
          <label class="switch-label"><ElSwitch v-model="form.retryEnabled" /><span>{{ tr('开启有序故障重试') }}</span></label>
          <label class="switch-label" :style="{ opacity: form.retryEnabled ? 1 : 0.48 }">
            <ElSwitch v-model="form.affinityEnabled" :disabled="!form.retryEnabled" /><span>{{ tr('开启渠道亲和') }}</span>
          </label>
          <ContextTip
            :title="tr('故障重试与渠道亲和怎么选？')"
            :sections="[
              {
                heading: tr('推荐策略'),
                items: [
                  tr('有序故障重试（推荐开启）：当主渠道触发 429/5xx 且尚未返回首帧时，网关自动切换到备用渠道提升可用性。'),
                  tr('渠道亲和（长上下文 / 多轮对话推荐）：在保证故障切换的前提下，同一 Key 优先路由到同一上游站，大幅提高 Prompt Cache 缓存命中率。'),
                ],
              },
            ]"
          />
          <label v-if="!issueTarget || !needsConversion" class="scope-toggle">
            <ElSwitch v-model="form.allowProtocolConversion" />
            <span>{{ tr('允许协议转换（团队级：{0}）', [team.allowProtocolConversion ? tr('已开') : tr('未开')]) }}</span>
          </label>
        </div>
      </ElDisclosure>
    </div>

    <div v-if="unconfirmed" class="issue-warning" role="alert">
      <strong>{{ tr('签发结果未知，请先核对个人 Key 列表，避免重复签发。') }}</strong>
      <p v-if="loading">{{ tr('正在核对团队授权与个人 Key…') }}</p>
      <p v-else-if="loadError">{{ tr('无法核对此 Key，请刷新后重试。') }}</p>
      <template v-else>
        <p>{{ tr('同名记录不能证明本次签发成功。') }}</p>
        <p v-for="key in unconfirmedKeys" :key="key.id">{{ key.label }} · {{ key.detail }}</p>
      </template>
      <ElButton class="btn btn-sm" :disabled="loading" @click="load">{{ tr('重新检查') }}</ElButton>
      <ElButton class="btn btn-sm" @click="goTo('keys')">
        {{ tr('管理 API Keys') }}<ArrowUpRight :size="14" aria-hidden="true" />
      </ElButton>
    </div>
    <p v-else-if="issueError" class="issue-warning" role="alert">{{ issueError }}</p>
    <div v-if="confirmAction" class="modal-footer issue-confirm" role="group" :aria-label="tr('关闭后无法再次查看完整密钥。')">
      <strong role="alert">{{ tr('关闭后无法再次查看完整密钥。') }}</strong>
      <ElButton ref="confirmBack" class="btn" @click="returnToResult">{{ tr('返回查看') }}</ElButton>
      <ElButton class="btn btn-primary" :disabled="confirmAction === 'setup' && (copyBusy || !canTry)"
        @click="confirmLeave">
        {{ confirmAction === 'setup' ? tr('已保存，查看接入配置') : tr('已妥善保存并关闭') }}
      </ElButton>
    </div>
    <div v-else class="modal-footer">
      <template v-if="issuedSecret">
        <ElButton class="btn" :disabled="issuing" @click="closeCreate">{{ tr('稍后使用') }}</ElButton>
        <ElButton v-if="canConfigure" class="btn btn-primary" :disabled="copyBusy || !canTry" @click="copyIssued(true)">
          {{ tr('复制并去试调') }}<ArrowUpRight :size="14" aria-hidden="true" /></ElButton>
      </template>
      <template v-else>
        <ElButton class="btn" :disabled="issuing" @click="closeCreate">{{ tr('取消') }}</ElButton>
        <ElButton v-if="!unconfirmed" class="btn btn-primary" native-type="submit"
          :disabled="issuing || invalidTag || !!createModelError || !createExpiry || !!issueProblem">{{ issuing ? tr('签发中…') : tr('签发 API Key') }}</ElButton>
      </template>
    </div>
  </form>
</template>

<style scoped>
.switch-label { display: inline-flex; align-items: center; gap: var(--space-2); font-size: var(--font-size-12); cursor: pointer; white-space: nowrap; }
.switch-label > span { white-space: nowrap; }
.deadline { color: var(--warn); }
.modal-body > * { flex-shrink: 0; }
.issued-result > p { margin: 0; }
.secret-box .btn { flex: none; white-space: nowrap; }
.issued-setup { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); padding-top: var(--space-4); border-top: 1px solid var(--border); font-size: var(--font-size-13); overflow-wrap: anywhere; }
.issued-setup p { margin: 0; }
.setup-head, .setup-field, .confirm-config { display: flex; align-items: center; gap: var(--space-3); }
.setup-head { flex-wrap: wrap; justify-content: space-between; }
.setup-head > .mono { flex: 1 1 180px; }
.setup-head > .btn { flex: none; }
.setup-field span { color: var(--text-secondary); }
.setup-field code { flex: 1; min-width: 0; text-align: start; }
.confirm-config { cursor: pointer; }
.target-line, .scope-toggle { display: flex; align-items: center; gap: var(--space-3); font-size: var(--font-size-13); }
.target-line { flex-wrap: wrap; overflow-wrap: anywhere; color: var(--accent-soft-text); }
.scope-toggle { cursor: pointer; }
.scope-toggle .el-switch { flex-shrink: 0; }
.settings-block { font-size: var(--font-size-13); }
.settings-block :deep(.el-collapse-item__content) { display: grid; gap: var(--space-4); grid-template-columns: minmax(0, 1fr); }
.scope-summary { display: grid; gap: var(--space-2); color: var(--text-secondary); font-size: var(--font-size-13); overflow-wrap: anywhere; }
.advanced-settings small { font-size: var(--font-size-12); overflow-wrap: anywhere; }
@media (width < 840px) {
  .issued-result { gap: var(--space-3); padding: var(--space-5); }
  .modal-footer .btn { height: auto; min-height: var(--touch-control-height); white-space: normal; }
  .issued-setup .btn { height: auto; min-height: var(--touch-control-height); white-space: normal; }
  .setup-field { flex-wrap: wrap; }
  .setup-field span { width: 100%; }
}
.secret-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-4);
  padding: var(--space-4) var(--space-5);
  border-radius: var(--radius-md);
  background: var(--bg);
  border: 1px solid var(--border);
}
.issue-panel { overflow-wrap: anywhere; }
.issue-panel h3:focus { outline: none; }
.issue-panel .create-body > p { margin: 0; }
.issue-warning { flex: none; margin: 0; padding: var(--space-3) var(--space-6); max-height: 28dvh; overflow: auto; font-size: var(--font-size-13); color: var(--warn); }
.issue-confirm strong { flex: 1 0 100%; color: var(--warn); font-size: var(--font-size-13); }
.setup-head .el-select { max-width: 100%; width: auto; }
.setup-head > * { min-width: 0; }
@media (width < 600px) {
  .modal-header, .modal-body, .modal-footer { padding: var(--space-4) var(--space-5); }
  .modal-header h3 { font-size: var(--font-size-14); }
  .modal-footer { gap: var(--space-2); }
  .secret-box { flex-wrap: wrap; gap: var(--space-3); }
  .issue-confirm .btn { flex: 1 1 auto; }
}
</style>
