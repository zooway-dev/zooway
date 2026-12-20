<script setup>
import LanguageSwitch from './LanguageSwitch.vue'
import { tr, useMessage } from '../i18n/index.js'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { Github, Globe, KeyRound, QrCode, X } from 'lucide-vue-next'
import { DEMO_MODE_ENABLED, portalApi, session, setMode } from '../api/client.js'
import TurnstileWidget from './TurnstileWidget.vue'
import {
  formatIdentityPreset,
  isSocialIdentityProvider,
  isTurnstileSceneActive,
  parseExternalAuthCallback,
  parseInviteCodeFromUrl,
} from '../utils/format.js'

const demoEnabled = DEMO_MODE_ENABLED === true

defineProps({ siteName: String })
const emit = defineEmits(['toast', 'navigate'])

const STORAGE_PORTAL_SSO_PENDING = 'llm_portal_sso_pending'
const STORAGE_PORTAL_INVITE_CODE = 'llm_portal_invite_code'

function loadCapturedInviteCode() {
  const fromUrl = parseInviteCodeFromUrl(window.location.search, window.location.hash)
  if (fromUrl) {
    try { sessionStorage.setItem(STORAGE_PORTAL_INVITE_CODE, fromUrl) } catch {}
    return fromUrl
  }
  try { return sessionStorage.getItem(STORAGE_PORTAL_INVITE_CODE) || '' } catch { return '' }
}

const loginDialog = ref(null)
const authTab = ref('login') // 'login' | 'register' | 'reset'
const loginBusy = ref(false)
const loginError = useMessage()
const loginForm = reactive({ login: '', password: '' })
const identityProviders = ref([])
const showLdapForm = ref(false)
const ldapForm = reactive({ providerId: '', username: '', password: '' })
const socialProviders = computed(() => identityProviders.value.filter(isSocialIdentityProvider))
const enterpriseSsoProviders = computed(() =>
  identityProviders.value.filter(p => (p.kind === 'oidc' || p.kind === 'oauth2') && !isSocialIdentityProvider(p)),
)
const ldapProviders = computed(() => identityProviders.value.filter(p => p.kind === 'ldap'))
const regBusy = ref(false)
const regSending = ref(false)
const regNotice = useMessage()
const regError = useMessage()
const regTurnstileToken = ref('')
const regTurnstileRef = ref(null)
const initialInvite = loadCapturedInviteCode()
const regForm = reactive({ email: '', code: '', password: '', confirmPassword: '', inviteCode: initialInvite })
const socialInviteCode = ref(initialInvite)

// Password reset flow
const resetBusy = ref(false)
const resetSending = ref(false)
const resetNotice = useMessage()
const resetError = useMessage()
const resetTurnstileToken = ref('')
const resetTurnstileRef = ref(null)
const resetForm = reactive({ email: '', code: '', newPassword: '', confirmPassword: '' })

const publicTurnstile = computed(() => session.publicTurnstile || {
  enabled: false,
  siteKey: '',
  protectSignup: false,
  protectPasswordReset: false,
  protectCheckin: false,
})

const visible = ref(false)
let formRevision = 0
let providersRevision = 0

// Preserve the resend deadline across tabs without polling while the form is hidden.
function useResendCooldown(tab) {
  const deadline = ref(0)
  const remaining = ref(0)
  watch([visible, authTab, deadline], ([open, active, until], _, onCleanup) => {
    if (!open || active !== tab) return
    const update = () => { remaining.value = Math.max(0, Math.ceil((until - Date.now()) / 1000)) }
    update()
    if (!remaining.value) return
    const timer = setInterval(() => {
      update()
      if (!remaining.value) clearInterval(timer)
    }, 1000)
    onCleanup(() => clearInterval(timer))
  })
  return [remaining, () => { deadline.value = Date.now() + 60_000 }]
}

const [regCooldown, startRegCooldown] = useResendCooldown('register')
const [resetCooldown, startResetCooldown] = useResendCooldown('reset')

function clearSecrets() {
  ++formRevision
  if (!session.user && (loginBusy.value || regBusy.value)) ++session.authRevision
  loginForm.password = ''
  ldapForm.password = ''
  regForm.code = regForm.password = regForm.confirmPassword = ''
  resetForm.code = resetForm.newPassword = resetForm.confirmPassword = ''
  regTurnstileToken.value = resetTurnstileToken.value = ''
  regNotice.value = resetNotice.value = ''
}

function closeLogin() {
  visible.value = false
  ++providersRevision
  clearSecrets()
  loginDialog.value?.close()
}

watch(authTab, clearSecrets, { flush: 'sync' })
watch(showLdapForm, shown => { if (!shown) ldapForm.password = '' })
watch(() => session.mode, () => {
  clearSecrets()
  if (visible.value) {
    loadPortalIdentityProviders()
  }
}, { flush: 'sync' })

async function loadPortalIdentityProviders() {
  const revision = ++providersRevision
  identityProviders.value = []
  try {
    const list = await portalApi.discoverIdentityProviders()
    if (revision !== providersRevision) return
    identityProviders.value = Array.isArray(list) ? list : []
    const firstLdap = identityProviders.value.find(p => p.kind === 'ldap')
    if (!ldapProviders.value.some(p => p.id === ldapForm.providerId)) ldapForm.providerId = firstLdap?.id || ''
  } catch {
    if (revision === providersRevision) identityProviders.value = []
  }
}

function openLogin(tab = 'login', { preserveError = false } = {}) {
  authTab.value = tab === 'register' ? 'register' : tab === 'reset' ? 'reset' : 'login'
  if (!preserveError) loginError.value = ''
  regError.value = ''
  regNotice.value = ''
  resetError.value = ''
  resetNotice.value = ''
  showLdapForm.value = false
  visible.value = true
  loadPortalIdentityProviders()
  portalApi.getPublicSettings().catch(() => {})
  loginDialog.value?.showModal()
}

function socialProviderLabel(p) {
  const name = String(p?.name || '').trim()
  if (p?.preset === 'github') return name.toLowerCase().includes('github') ? name : (name ? `GitHub · ${name}` : tr('GitHub 登录'))
  if (p?.preset === 'linuxdo') return name.toLowerCase().includes('linux') ? name : (name ? `Linux.do · ${name}` : tr('Linux.do 登录'))
  return name || formatIdentityPreset(p?.kind, p?.preset)
}

async function startPortalExternalLogin(provider) {
  if (loginBusy.value) return
  const revision = formRevision
  loginError.value = ''
  const isSocial = isSocialIdentityProvider(provider)
  const inviteCode = isSocial ? socialInviteCode.value.trim() : ''
  if (DEMO_MODE_ENABLED && session.mode === 'demo') {
    setMode('demo')
    closeLogin()
    const suffix = inviteCode ? tr('（携带邀请码 {0}）', [inviteCode]) : ''
    emit('toast', tr('演示模式：已模拟通过 {0} 登录{1}', [provider.name, suffix]), 'ok')
    return
  }
  loginBusy.value = true
  try {
    const redirectUri = `${window.location.origin}${window.location.pathname}`
    const res = await portalApi.startExternalLogin(provider.kind, provider.id, redirectUri, inviteCode)
    if (revision !== formRevision) return
    if (!res?.authorizationUrl) throw new Error(tr('服务端未返回外部登录跳转地址'))
    sessionStorage.setItem(STORAGE_PORTAL_SSO_PENDING, JSON.stringify({
      providerId: provider.id,
      kind: provider.kind,
      name: provider.name,
    }))
    window.location.assign(res.authorizationUrl)
  } catch (e) {
    if (revision === formRevision) loginError.value = e.message || (() => tr('发起外部统一登录失败'))
  } finally {
    if (revision !== formRevision || loginError.value) loginBusy.value = false
  }
}

async function submitPortalLdapLogin() {
  if (loginBusy.value) return
  const revision = formRevision
  loginError.value = ''
  if (!ldapForm.providerId || !ldapForm.username.trim() || !ldapForm.password) {
    loginError.value = () => tr('请选择 LDAP 目录并输入域账号与密码')
    return
  }
  loginBusy.value = true
  try {
    if (session.mode !== 'demo') setMode('live')
    const user = await portalApi.loginLdap(ldapForm.providerId, ldapForm.username.trim(), ldapForm.password)
    if (!user || revision !== formRevision) return
    ldapForm.password = ''
    showLdapForm.value = false
    closeLogin()
    emit('toast', tr('LDAP 登录成功，欢迎 {0}', [session.user?.login || ldapForm.username]))
  } catch (e) {
    if (revision !== formRevision) return
    loginError.value = e.message || (() => tr('LDAP 登录失败'))
  } finally {
    loginBusy.value = false
  }
}

async function handlePortalExternalCallbackIfPresent() {
  const cb = parseExternalAuthCallback(window.location.search)
  if (!cb) return false
  window.history.replaceState({}, document.title, `${window.location.pathname}${window.location.hash}`)
  let pending = null
  try {
    const raw = sessionStorage.getItem(STORAGE_PORTAL_SSO_PENDING)
    if (raw) pending = JSON.parse(raw)
  } catch {}
  sessionStorage.removeItem(STORAGE_PORTAL_SSO_PENDING)

  setMode('live')
  if (!cb.ok) {
    loginError.value = cb.errorDescription || (() => tr('企业登录已取消或拒绝（{0}）', [cb.error]))
    openLogin('login', { preserveError: true })
    return true
  }
  if (!pending?.providerId) {
    loginError.value = () => tr('登录回调上下文已失效，请在同一浏览器窗口重新发起企业登录。')
    openLogin('login', { preserveError: true })
    return true
  }
  const revision = formRevision
  loginBusy.value = true
  try {
    const user = await portalApi.completeExternalLogin(pending.kind || 'oidc', pending.providerId, cb.state, cb.code)
    if (!user || revision !== formRevision) return true
    try { sessionStorage.removeItem(STORAGE_PORTAL_INVITE_CODE) } catch {}
    emit('navigate', 'overview')
    emit('toast', tr('已通过 {0} 完成登录', [pending.name || pending.providerId]))
  } catch (e) {
    if (revision !== formRevision) return true
    loginError.value = e.message || (() => tr('企业统一登录回调校验失败'))
    openLogin('login', { preserveError: true })
  } finally {
    loginBusy.value = false
  }
  return true
}

function loginWithDemoAccount() {
  if (!DEMO_MODE_ENABLED) return
  setMode('demo')
  closeLogin()
  emit('toast', tr('已使用演示账号 alex.chen 登录'), 'ok')
}

async function submitLogin() {
  if (loginBusy.value) return
  const password = loginForm.password
  setMode('live')
  const revision = formRevision
  loginBusy.value = true
  loginError.value = ''
  try {
    const user = await portalApi.login(loginForm.login.trim(), password)
    if (!user || revision !== formRevision) return
    closeLogin()
    emit('toast', tr('欢迎回来，可点击右上角进入控制台'))
  } catch (e) {
    if (revision !== formRevision) return
    loginError.value = e.message || (() => tr('登录失败，请检查账号和密码'))
  } finally {
    loginBusy.value = false
  }
}

function utf8ByteLength(str) {
  return new TextEncoder().encode(str || '').length
}

async function sendRegCode() {
  if (regSending.value || regCooldown.value > 0) return
  const revision = formRevision
  const email = regForm.email.trim()
  if (!email || !email.includes('@')) {
    regError.value = () => tr('请输入有效的邮箱地址')
    return
  }
  if (isTurnstileSceneActive(publicTurnstile.value, 'signup') && !regTurnstileToken.value) {
    regError.value = () => tr('请先完成人机验证后再发送验证码')
    return
  }
  regSending.value = true
  regError.value = ''
  regNotice.value = ''
  try {
    const res = await portalApi.requestRegistrationEmail(email, regTurnstileToken.value)
    if (revision !== formRevision || email !== regForm.email.trim()) return
    regTurnstileRef.value?.reset()
    startRegCooldown()
    if (DEMO_MODE_ENABLED && session.mode === 'demo' && res?.demoCode) {
      regNotice.value = () => tr('演示模式验证码已生成：{0}（10 分钟内有效）', [res.demoCode])
    } else {
      regNotice.value = () => tr('如果邮箱有效且未冷却，验证码已发送（10 分钟内有效，60 秒后可重发）。')
    }
  } catch (e) {
    if (revision !== formRevision) return
    regTurnstileRef.value?.reset()
    regError.value = e.message || (() => tr('发送验证码失败'))
  } finally {
    regSending.value = false
  }
}

async function sendResetCode() {
  if (resetSending.value || resetCooldown.value > 0) return
  const revision = formRevision
  const email = resetForm.email.trim()
  if (!email || !email.includes('@')) {
    resetError.value = () => tr('请输入有效的已登记邮箱地址')
    return
  }
  if (isTurnstileSceneActive(publicTurnstile.value, 'password_reset') && !resetTurnstileToken.value) {
    resetError.value = () => tr('请先完成人机验证后再发送找回验证码')
    return
  }
  resetSending.value = true
  resetError.value = ''
  resetNotice.value = ''
  try {
    const res = await portalApi.requestPasswordResetEmail(email, resetTurnstileToken.value)
    if (revision !== formRevision || email !== resetForm.email.trim()) return
    resetTurnstileRef.value?.reset()
    startResetCooldown()
    if (DEMO_MODE_ENABLED && session.mode === 'demo' && res?.demoCode) {
      resetNotice.value = () => tr('演示模式重置验证码：{0}（10 分钟内有效）', [res.demoCode])
    } else {
      resetNotice.value = () => tr('如果该邮箱对应已启用本地密码的活跃门户账号，重置验证码已发往收件箱（10 分钟内有效），请查收邮件。')
    }
  } catch (e) {
    if (revision !== formRevision) return
    resetTurnstileRef.value?.reset()
    resetError.value = e.message || (() => tr('发送找回密码验证码失败'))
  } finally {
    resetSending.value = false
  }
}

async function submitPasswordReset() {
  if (resetBusy.value) return
  const revision = formRevision
  const email = resetForm.email.trim()
  const code = resetForm.code.trim()
  const newPassword = resetForm.newPassword
  resetError.value = ''
  if (!email || !email.includes('@')) { resetError.value = () => tr('请输入有效的邮箱地址'); return }
  if (!code) { resetError.value = () => tr('请输入邮件收到的验证码'); return }
  if (newPassword.length < 12) { resetError.value = () => tr('新密码长度至少 12 个字符'); return }
  if (utf8ByteLength(newPassword) > 72) { resetError.value = () => tr('新密码 UTF-8 字节数不能超过 72 字节'); return }
  if (newPassword !== resetForm.confirmPassword) { resetError.value = () => tr('两次输入的新密码不一致'); return }
  resetBusy.value = true
  try {
    await portalApi.confirmPasswordReset({ email, code, newPassword })
    if (revision !== formRevision) return
    loginForm.login = email
    loginForm.password = ''
    loginError.value = ''
    authTab.value = 'login'
    emit('toast', tr('密码已重置，所有旧门户会话已失效，请使用新密码登录'), 'ok')
  } catch (e) {
    if (revision !== formRevision) return
    resetError.value = e.message || (() => tr('重置密码失败，请检查验证码或账号状态'))
  } finally {
    resetBusy.value = false
  }
}

async function submitRegister() {
  if (regBusy.value) return
  const revision = formRevision
  const email = regForm.email.trim()
  const code = regForm.code.trim()
  const pwd = regForm.password
  regError.value = ''
  if (!email || !email.includes('@')) { regError.value = () => tr('请输入有效邮箱'); return }
  if (!code) { regError.value = () => tr('请输入邮箱验证码'); return }
  if (pwd.length < 12) { regError.value = () => tr('密码长度至少 12 个字符'); return }
  if (utf8ByteLength(pwd) > 72) { regError.value = () => tr('密码 UTF-8 字节数不能超过 72 字节'); return }
  if (pwd !== regForm.confirmPassword) { regError.value = () => tr('两次输入的密码不一致'); return }
  regBusy.value = true
  try {
    const inviteCode = regForm.inviteCode.trim()
    await portalApi.confirmRegistration({ email, code, password: pwd, inviteCode })
    if (revision !== formRevision) return
    if (session.mode === 'live' || !DEMO_MODE_ENABLED) {
      const user = await portalApi.login(email, pwd)
      if (!user || revision !== formRevision) return
    } else {
      setMode('demo')
    }
    regForm.inviteCode = ''
    socialInviteCode.value = ''
    try { sessionStorage.removeItem(STORAGE_PORTAL_INVITE_CODE) } catch {}
    closeLogin()
    emit('toast', tr('注册成功并已自动登录'), 'ok')
  } catch (e) {
    if (revision !== formRevision) return
    regError.value = e.message || (() => tr('注册失败，请检查验证码或邮箱状态'))
  } finally {
    regBusy.value = false
  }
}

function syncInviteFromUrl() {
  const captured = parseInviteCodeFromUrl(window.location.search, window.location.hash)
  if (!captured) return
  try { sessionStorage.setItem(STORAGE_PORTAL_INVITE_CODE, captured) } catch {}
  if (!regForm.inviteCode) regForm.inviteCode = captured
  if (!socialInviteCode.value) socialInviteCode.value = captured
}

onBeforeUnmount(() => {
  ++providersRevision
  clearSecrets()
})

defineExpose({ openLogin, loginWithDemoAccount, syncInviteFromUrl, handlePortalExternalCallbackIfPresent })
</script>

<template>
  <dialog ref="loginDialog" class="modal" @cancel.prevent="closeLogin" @click.self="closeLogin">
    <div class="modal-inner">
      <div class="modal-header">
        <h3>{{ authTab === 'login' ? tr('登录 {0}', [siteName]) : authTab === 'register' ? tr('邮箱自助注册') : tr('找回门户密码') }}</h3>
        <LanguageSwitch />
        <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="closeLogin()">
          <X :size="16" :stroke-width="1.8" />
        </button>
      </div>
      <div style="padding: 12px 20px 0">
        <div class="tabs" style="width: 100%; display: flex" role="tablist">
          <button type="button" class="tab-btn" role="tab" style="flex: 1; justify-content: center" :aria-selected="authTab === 'login'" :class="{ active: authTab === 'login' }" @click="authTab = 'login'"> {{ tr('账号登录') }} </button>
          <button type="button" class="tab-btn" role="tab" style="flex: 1; justify-content: center" :aria-selected="authTab === 'register'" :class="{ active: authTab === 'register' }" @click="authTab = 'register'"> {{ tr('邮箱注册') }} </button>
          <button type="button" class="tab-btn" role="tab" style="flex: 1; justify-content: center" :aria-selected="authTab === 'reset'" :class="{ active: authTab === 'reset' }" @click="authTab = 'reset'"> {{ tr('忘记密码') }} </button>
        </div>
      </div>

      <form v-if="authTab === 'login'" class="modal-form" @submit.prevent="submitLogin">
        <div class="modal-body">
          <div class="alert alert-info" style="margin: 0"> {{ tr('登录后可查看团队签约折扣与合同净价，并进入「控制台」管理 API Keys、预付钱包与异步任务。') }} </div>
          <div class="field">
            <label for="login-name">{{ tr('账号 / 邮箱') }}</label>
            <input id="login-name" v-model="loginForm.login" class="input" autocomplete="username" :placeholder="tr('输入用户名或注册邮箱')" required />
          </div>
          <div class="field">
            <div style="display: flex; align-items: center; justify-content: space-between">
              <label for="login-pwd">{{ tr('密码') }}</label>
              <button type="button" class="link-btn" style="font-size: 12px" @click="authTab = 'reset'; resetForm.email = loginForm.login.includes('@') ? loginForm.login.trim() : resetForm.email"> {{ tr('忘记密码？') }} </button>
            </div>
            <input id="login-pwd" v-model="loginForm.password" class="input" type="password" autocomplete="current-password" required />
          </div>
          <p v-if="loginError" class="alert alert-danger" role="alert" style="margin: 0">{{ loginError }}</p>

          <template v-if="socialProviders.length">
            <div class="sso-divider"><span>{{ tr('社交账号一键登录 / 注册') }}</span></div>
            <div class="sso-grid" :class="{ 'sso-grid-single': socialProviders.length === 1 }">
              <button
                v-for="p in socialProviders"
                :key="p.id"
                type="button"
                class="btn sso-btn social-btn"
                :class="`social-btn-${p.preset}`"
                :title="`${p.name} (${formatIdentityPreset(p.kind, p.preset)})`"
                :disabled="loginBusy"
                @click="startPortalExternalLogin(p)"
              >
                <Github v-if="p.preset === 'github'" :size="15" style="flex-shrink: 0" />
                <Globe v-else :size="15" style="flex-shrink: 0" />
                <span class="sso-btn-label">{{ socialProviderLabel(p) }}</span>
              </button>
            </div>
            <div class="field" style="margin-top: 2px">
              <label for="social-invite-code" style="font-size: 11.5px; color: var(--text-muted)">{{ tr('邀请码（可选，仅首次社交注册绑定，支持修改或清空）') }}</label>
              <input
                id="social-invite-code"
                v-model="socialInviteCode"
                class="input mono"
                style="height: 32px; font-size: 12.5px"
                maxlength="64"
                :placeholder="tr('来自邀请链接 ?ref= 或手动填写，留空跳过')"
              />
            </div>
          </template>

          <template v-if="enterpriseSsoProviders.length || ldapProviders.length">
            <div class="sso-divider"><span>{{ tr('或使用企业统一身份登录') }}</span></div>
            <div v-if="enterpriseSsoProviders.length" class="sso-grid" :class="{ 'sso-grid-single': enterpriseSsoProviders.length === 1 }">
              <button
                v-for="p in enterpriseSsoProviders"
                :key="p.id"
                type="button"
                class="btn sso-btn"
                :title="`${p.name} (${formatIdentityPreset(p.kind, p.preset)})`"
                :disabled="loginBusy"
                @click="startPortalExternalLogin(p)"
              >
                <QrCode v-if="p.kind === 'oauth2'" :size="14" style="flex-shrink: 0" />
                <KeyRound v-else :size="14" style="flex-shrink: 0" />
                <span class="sso-btn-label">{{ p.name }}</span>
              </button>
            </div>
            <div v-if="ldapProviders.length" class="ldap-box">
              <button
                type="button"
                class="btn btn-ghost btn-sm"
                style="width: 100%; justify-content: center"
                @click="showLdapForm = !showLdapForm"
              >
                {{ showLdapForm ? tr('收起 LDAP 域账号登录') : tr('使用公司 LDAP / AD 域账号登录') }}
              </button>
              <div v-if="showLdapForm" class="ldap-fields">
                <div v-if="ldapProviders.length > 1" class="field">
                  <label>{{ tr('LDAP 目录') }}</label>
                  <select v-model="ldapForm.providerId" class="select">
                    <option v-for="lp in ldapProviders" :key="lp.id" :value="lp.id">{{ lp.name }}</option>
                  </select>
                </div>
                <div class="field">
                  <label>{{ tr('域账号用户名') }}</label>
                  <input v-model="ldapForm.username" class="input" autocomplete="username" placeholder="uid / sAMAccountName / UPN" />
                </div>
                <div class="field">
                  <label>{{ tr('域账号密码') }}</label>
                  <input v-model="ldapForm.password" class="input" type="password" autocomplete="current-password" />
                </div>
                <button class="btn btn-soft" type="button" :disabled="loginBusy" @click="submitPortalLdapLogin">
                  {{ loginBusy ? tr('校验中…') : tr('LDAP 域账号登录') }}
                </button>
              </div>
            </div>
          </template>
        </div>
        <div class="modal-footer" :style="{ justifyContent: demoEnabled ? 'space-between' : 'flex-end' }">
          <button v-if="demoEnabled" class="btn btn-ghost" type="button" @click="loginWithDemoAccount">{{ tr('使用演示账号登录') }}</button>
          <div style="display: flex; gap: 8px">
            <button class="btn" type="button" @click="closeLogin()">{{ tr('取消') }}</button>
            <button class="btn btn-primary" type="submit" :disabled="loginBusy">{{ loginBusy ? tr('登录中…') : tr('登录') }}</button>
          </div>
        </div>
      </form>

      <form v-else-if="authTab === 'register'" class="modal-form" @submit.prevent="submitRegister">
        <div class="modal-body">
          <div class="alert alert-info" style="margin: 0"> {{ tr('输入邮箱获取 10 分钟有效验证码；完成确认后将自动创建个人默认团队并直接登录。密码需满足 12 个字符至 72 UTF-8 字节。') }} </div>
          <div class="field">
            <label for="reg-email">{{ tr('邮箱地址') }}</label>
            <div style="display: flex; gap: 8px">
              <input id="reg-email" v-model="regForm.email" class="input" type="email" autocomplete="email" placeholder="you@company.com" required />
              <button class="btn" type="button" style="white-space: nowrap" :disabled="regSending || regCooldown > 0" @click="sendRegCode">
                {{ regSending ? tr('发送中…') : regCooldown > 0 ? tr('{0}s 后重发', [regCooldown]) : tr('发送验证码') }}
              </button>
            </div>
          </div>
          <TurnstileWidget
            v-if="visible"
            ref="regTurnstileRef"
            v-model="regTurnstileToken"
            :config="publicTurnstile"
            scene="signup"
            @error="regError = $event"
          />
          <div class="field">
            <label for="reg-code">{{ tr('邮箱验证码') }}</label>
            <input id="reg-code" v-model="regForm.code" class="input mono" autocomplete="one-time-code" :placeholder="tr('输入收到的验证码')" required />
          </div>
          <div class="field">
            <label for="reg-pwd">{{ tr('设置密码（12 字符～72 字节）') }}</label>
            <input id="reg-pwd" v-model="regForm.password" class="input" type="password" autocomplete="new-password" minlength="12" required />
          </div>
          <div class="field">
            <label for="reg-pwd2">{{ tr('确认密码') }}</label>
            <input id="reg-pwd2" v-model="regForm.confirmPassword" class="input" type="password" autocomplete="new-password" minlength="12" required />
          </div>
          <div class="field">
            <label for="reg-invite">{{ tr('邀请码（可选，仅开户时绑定）') }}</label>
            <input id="reg-invite" v-model="regForm.inviteCode" class="input mono" maxlength="64" :placeholder="tr('如有好友邀请码可填写，留空跳过')" />
          </div>
          <p v-if="regNotice" class="alert alert-info" style="margin: 0">{{ regNotice }}</p>
          <p v-if="regError" class="alert alert-danger" role="alert" style="margin: 0">{{ regError }}</p>
        </div>
        <div class="modal-footer" style="justify-content: space-between">
          <button class="btn btn-ghost" type="button" @click="authTab = 'login'">{{ tr('已有账号？去登录') }}</button>
          <div style="display: flex; gap: 8px">
            <button class="btn" type="button" @click="closeLogin()">{{ tr('取消') }}</button>
            <button class="btn btn-primary" type="submit" :disabled="regBusy">{{ regBusy ? tr('注册中…') : tr('确认注册并登录') }}</button>
          </div>
        </div>
      </form>

      <form v-else class="modal-form" @submit.prevent="submitPasswordReset">
        <div class="modal-body">
          <div class="alert alert-info" style="margin: 0"> {{ tr('仅支持已启用本地密码的活跃门户账号通过登记邮箱找回；重置成功后所有旧门户会话将立即失效（关联运营密码独立）。') }} </div>
          <div class="field">
            <label for="reset-email">{{ tr('已登记邮箱地址') }}</label>
            <div style="display: flex; gap: 8px">
              <input id="reset-email" v-model="resetForm.email" class="input" type="email" autocomplete="email" placeholder="you@company.com" required />
              <button class="btn" type="button" style="white-space: nowrap" :disabled="resetSending || resetCooldown > 0" @click="sendResetCode">
                {{ resetSending ? tr('发送中…') : resetCooldown > 0 ? tr('{0}s 后重发', [resetCooldown]) : tr('发送验证码') }}
              </button>
            </div>
          </div>
          <TurnstileWidget
            v-if="visible"
            ref="resetTurnstileRef"
            v-model="resetTurnstileToken"
            :config="publicTurnstile"
            scene="password_reset"
            @error="resetError = $event"
          />
          <div class="field">
            <label for="reset-code">{{ tr('邮件验证码') }}</label>
            <input id="reset-code" v-model="resetForm.code" class="input mono" autocomplete="one-time-code" :placeholder="tr('输入收件箱中的重置验证码')" required />
          </div>
          <div class="field">
            <label for="reset-pwd">{{ tr('新密码（12 字符～72 字节）') }}</label>
            <input id="reset-pwd" v-model="resetForm.newPassword" class="input" type="password" autocomplete="new-password" minlength="12" required />
          </div>
          <div class="field">
            <label for="reset-pwd2">{{ tr('确认新密码') }}</label>
            <input id="reset-pwd2" v-model="resetForm.confirmPassword" class="input" type="password" autocomplete="new-password" minlength="12" required />
          </div>
          <p v-if="resetNotice" class="alert alert-info" style="margin: 0">{{ resetNotice }}</p>
          <p v-if="resetError" class="alert alert-danger" role="alert" style="margin: 0">{{ resetError }}</p>
        </div>
        <div class="modal-footer" style="justify-content: space-between">
          <button class="btn btn-ghost" type="button" @click="authTab = 'login'">{{ tr('返回账号登录') }}</button>
          <div style="display: flex; gap: 8px">
            <button class="btn" type="button" @click="closeLogin()">{{ tr('取消') }}</button>
            <button class="btn btn-primary" type="submit" :disabled="resetBusy">{{ resetBusy ? tr('重置中…') : tr('确认重置密码') }}</button>
          </div>
        </div>
      </form>
    </div>
  </dialog>
</template>

<style scoped>
.sso-divider {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 11.5px;
  color: var(--text-muted);
  margin-top: 2px;
}
.sso-divider::before,
.sso-divider::after {
  content: '';
  flex: 1;
  height: 1px;
  background: var(--border);
}
.modal-form {
  display: flex;
  flex-direction: column;
  min-height: 0;
  flex: 1;
  overflow: hidden;
}
.sso-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}
.sso-grid-single {
  grid-template-columns: 1fr;
}
.sso-btn {
  width: 100%;
  justify-content: center;
  min-width: 0;
  padding: 0 10px;
}
.sso-btn-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.social-btn-github {
  border-color: rgba(29, 29, 31, 0.24);
  font-weight: 550;
}
.social-btn-linuxdo {
  border-color: rgba(0, 113, 227, 0.3);
  color: var(--accent);
  font-weight: 550;
}
@media (max-width: 480px) {
  .sso-grid { grid-template-columns: 1fr; }
}
.ldap-box {
  border-top: 1px solid var(--border-subtle);
  padding-top: 6px;
}
.ldap-fields {
  margin-top: 8px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px;
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  border: 1px solid var(--border);
}
</style>
