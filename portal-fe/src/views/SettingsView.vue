<script setup>
import { ElAlert, ElButton, ElDisclosure, ElInput, ElSwitch, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import { tr, useMessage } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { AlertTriangle, ArrowUpRight, Eye, Gauge, Layers, MailCheck, RotateCcw, Route, Save, Shuffle, User, X } from 'lucide-vue-next'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { DEMO_MODE_ENABLED, formatTime, portalApi, session } from '../api/client.js'
import { formatCount } from '../utils/format.js'

const scopeLabelMap = {
  get team() { return tr('团队总配额') },
  get public_model() { return tr('单模型配额') },
  get api_key() { return tr('单 Key 配额') },
  get endpoint() { return tr('单接入点配额') },
}

const props = defineProps({
  user: { type: Object, required: true },
  returnToRecharge: Boolean,
  team: { type: Object, default: null },
})
const emit = defineEmits(['toast', 'return-recharge', 'password-changed', 'navigate'])

const saving = ref(false)
const accountDialog = ref(null)
const editor = ref('')
const password = reactive({ current: '', next: '', confirm: '' })
const passwordSessionHint = computed(() => DEMO_MODE_ENABLED && session.mode === 'demo'
  ? tr('演示模式仅模拟修改密码，不保存任何密码。')
  : tr('修改后所有设备的门户会话都会退出，请使用新密码重新登录。'))
const form = reactive({ email: '', phone: '', emailCode: '' })
const emailCodeSending = ref(false)
const emailCodeCooldown = ref(0)
const emailCodeNotice = useMessage()
let emailCodeTimer = null
const currentEmailNorm = computed(() => String(props.user?.email || '').trim().toLowerCase())
const draftEmailNorm = computed(() => String(form.email || '').trim().toLowerCase())
const needsEmailVerification = computed(() => Boolean(draftEmailNorm.value) && draftEmailNorm.value !== currentEmailNorm.value)
const concurrency = ref({ supported: true, items: [] })
const visibilityBusy = ref(false)
const convBusy = ref(false)

const poolsLoading = ref(false)
const poolsError = useMessage()
const pools = ref([])
const poolDrafts = reactive({})
const poolSavingId = ref('')

function syncForm() {
  form.email = props.user.email || ''
  form.phone = props.user.phone || ''
  form.emailCode = ''
  emailCodeNotice.value = ''
}

function startEmailCodeCooldown(sec = 60) {
  emailCodeCooldown.value = sec
  clearInterval(emailCodeTimer)
  emailCodeTimer = setInterval(() => {
    if (emailCodeCooldown.value <= 1) {
      emailCodeCooldown.value = 0
      clearInterval(emailCodeTimer)
    } else {
      emailCodeCooldown.value -= 1
    }
  }, 1000)
}

async function sendContactEmailCode() {
  const email = draftEmailNorm.value
  if (!email || !email.includes('@')) {
    emit('toast', tr('请先输入有效的新邮箱地址'), 'warn')
    return
  }
  emailCodeSending.value = true
  emailCodeNotice.value = ''
  try {
    const res = await portalApi.requestContactEmailVerification(email)
    if (editor.value !== 'contacts' || draftEmailNorm.value !== email) return
    startEmailCodeCooldown(60)
    if (DEMO_MODE_ENABLED && session.mode === 'demo' && res?.demoCode) {
      emailCodeNotice.value = () => tr('演示模式验证码：{0}（10 分钟内有效）', [res.demoCode])
    } else {
      emailCodeNotice.value = () => tr('验证码已发送至新邮箱，10 分钟内有效，请查收并填写下方验证码后保存。')
    }
  } catch (e) {
    emit('toast', e.message || tr('发送邮箱验证码失败'), 'danger')
  } finally {
    emailCodeSending.value = false
  }
}

async function loadConcurrency() {
  if (!props.team?.id) {
    concurrency.value = { supported: true, items: [] }
    return
  }
  concurrency.value = await portalApi.listTeamConcurrency(props.team.id)
}

function hydratePoolDrafts(list) {
  for (const key of Object.keys(poolDrafts)) delete poolDrafts[key]
  for (const pool of list) {
    const rows = Object.entries(pool.members || {}).map(([endpointId, cfg]) => ({
      endpointId,
      priority: Number(cfg?.priority ?? 100),
      weight: Number(cfg?.weight ?? 100),
    }))
    poolDrafts[pool.id] = rows
  }
}

let poolRequest = 0
async function loadPools() {
  const request = ++poolRequest
  poolsError.value = ''
  pools.value = []
  poolsLoading.value = Boolean(props.team?.teamAdmin)
  if (!poolsLoading.value) return
  try {
    const list = await portalApi.listTeamBusinessPools(props.team.id)
    if (request !== poolRequest) return
    pools.value = list || []
    hydratePoolDrafts(pools.value)
  } catch (e) {
    if (request === poolRequest) poolsError.value = e.message || (() => tr('加载业务池配置失败'))
  } finally {
    if (request === poolRequest) poolsLoading.value = false
  }
}

async function saveContacts() {
  const nextEmail = draftEmailNorm.value
  const nextPhone = form.phone.trim()
  if (needsEmailVerification.value && !form.emailCode.trim()) {
    emit('toast', tr('绑定或修改为新邮箱时，请先获取并填写发往新地址的验证码'), 'warn')
    return
  }
  saving.value = true
  try {
    // Omitted email preserves current value (so phone-only edit never triggers email code check);
    // explicit "" clears email directly; non-empty new email requires code.
    const emailArg = nextEmail === currentEmailNorm.value ? undefined : nextEmail
    const codeArg = needsEmailVerification.value ? form.emailCode.trim() : ''
    const phoneArg = nextPhone === (props.user.phone || '') ? undefined : nextPhone
    await portalApi.updateContacts(emailArg, phoneArg, codeArg)
    closeEditor()
    emit('toast', tr('联系方式已更新'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    saving.value = false
  }
}

function openEditor(kind) {
  if (saving.value) return
  editor.value = kind
  accountDialog.value?.showModal()
}

function closeEditor() {
  password.current = password.next = password.confirm = ''
  form.emailCode = ''
  emailCodeNotice.value = ''
  accountDialog.value?.close()
}

async function savePassword() {
  if (saving.value || !props.user.canChangePassword) return
  if (password.next.length < 12) return emit('toast', tr('新密码长度至少 12 个字符'), 'warn')
  if (new TextEncoder().encode(password.next).length > 72) return emit('toast', tr('新密码 UTF-8 字节数不能超过 72 字节'), 'warn')
  if (password.next !== password.confirm) return emit('toast', tr('两次输入的新密码不一致'), 'warn')
  if (password.current === password.next) return emit('toast', tr('新密码不能与当前密码相同'), 'warn')
  saving.value = true
  try {
    if (!await portalApi.changePassword(password.current, password.next)) return
    closeEditor()
    if (DEMO_MODE_ENABLED && session.mode === 'demo') {
      emit('toast', passwordSessionHint.value, 'info')
      return
    }
    portalApi.logout({ revoked: true })
    emit('password-changed')
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    saving.value = false
  }
}

async function toggleInferenceVisibility(visible) {
  visibilityBusy.value = true
  try {
    await portalApi.setInferenceVisibility(visible)
    emit('toast', visible ? tr('已开启个人推理记录展示') : tr('已关闭个人推理记录展示'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    visibilityBusy.value = false
  }
}

async function toggleTeamProtocolConversion(allow) {
  if (!props.team?.teamAdmin || convBusy.value) return
  convBusy.value = true
  try {
    await portalApi.setTeamProtocolConversion(props.team.id, allow)
    emit('toast', allow ? tr('已开启团队级协议转换开关') : tr('已关闭团队级协议转换开关'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    convBusy.value = false
  }
}

async function savePoolMembers(pool) {
  if (!props.team?.teamAdmin) return
  const rows = poolDrafts[pool.id] || []
  const members = {}
  for (const r of rows) {
    const p = Math.round(Number(r.priority))
    const w = Number(r.weight)
    if (!Number.isFinite(p) || p < 0 || p > 1000) {
      emit('toast', tr('{0} 的 priority 需在 0～1000 之间', [r.endpointId]), 'danger')
      return
    }
    if (!Number.isFinite(w) || w < 0.001 || w > 1000) {
      emit('toast', tr('{0} 的 weight 需在 0.001～1000 之间', [r.endpointId]), 'danger')
      return
    }
    members[r.endpointId] = { priority: p, weight: w }
  }
  poolSavingId.value = pool.id
  try {
    await portalApi.updateTeamBusinessPoolMembers(props.team.id, pool.id, members)
    emit('toast', tr('已更新业务池 {0} 的成员选路权重', [pool.businessId || tr('默认路由池')]))
    await loadPools()
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    poolSavingId.value = ''
  }
}

async function resetPoolMembers(pool) {
  poolSavingId.value = pool.id
  try {
    await portalApi.updateTeamBusinessPoolMembers(props.team.id, pool.id, {})
    emit('toast', tr('已恢复业务池 {0} 为平台默认权重', [pool.businessId || tr('默认路由池')]))
    await loadPools()
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    poolSavingId.value = ''
  }
}

onMounted(() => {
  syncForm()
  if (props.returnToRecharge && !currentEmailNorm.value) openEditor('contacts')
  loadConcurrency()
  loadPools()
})
onBeforeUnmount(() => {
  clearInterval(emailCodeTimer)
  closeEditor()
})
watch([() => props.user.id, () => props.user.canChangePassword, () => session.authRevision], closeEditor)
// A team name can change with the locale. Only resync the fields this form edits.
watch([() => props.user.id, () => props.user.email, () => props.user.phone], syncForm)
watch(() => [props.team?.id, props.team?.teamAdmin, session.mode], () => {
  loadConcurrency()
  loadPools()
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ team?.teamAdmin && !team.personal ? tr('个人与团队设置') : tr('个人设置') }}</h1>
        <p v-if="team?.teamAdmin && !team.personal">{{ tr('{0}可查看本组 Key 清单和操作记录，管理业务池偏好和协议转换。增删成员或调整角色请联系平台管理员。', [team.internalUse ? tr('部门管理员') : tr('团队管理员')]) }}</p>
        <p v-else>{{ tr('维护个人联系方式和推理记录偏好，查看可用模型和并发配额。') }}</p>
      </div>
    </div>

    <ElAlert :closable="false" show-icon type="info" v-if="returnToRecharge" role="status">
      {{ currentEmailNorm ? tr('邮箱已绑定，返回后请再次核对充值档位。') : tr('保存并验证邮箱后，可返回核对充值档位。') }}
      <ElButton class="btn btn-sm" :disabled="!currentEmailNorm || saving" @click="emit('return-recharge')">
        {{ tr('返回钱包核对充值') }}<ArrowUpRight :size="14" aria-hidden="true" />
      </ElButton>
    </ElAlert>
    <EditorDialog ref="accountDialog" class="modal" aria-labelledby="account-editor-title"
      @open-auto-focus="accountDialog.querySelector('#u-email, #current-password')?.focus()"
      @cancel="!saving && closeEditor()" @close="editor = ''">
      <div v-if="editor" class="modal-inner">
        <div class="modal-header">
          <h3 id="account-editor-title">{{ editor === 'password' ? tr('修改登录密码') : tr('修改联系方式') }}</h3>
          <ElButton class="btn btn-ghost btn-icon btn-sm" :aria-label="tr('关闭')" :disabled="saving" @click="closeEditor">
            <X :size="16" />
          </ElButton>
        </div>
        <form v-if="editor === 'password'" id="portal-password" class="modal-body" @submit.prevent="savePassword">
          <ElInput hidden type="hidden" autocomplete="username" :model-value="user.login" />
          <div class="form-stack">
            <div class="field">
              <label for="current-password">{{ tr('当前门户密码') }}</label>
              <ElInput id="current-password" v-model="password.current" type="password"
                autocomplete="current-password" required />
            </div>
            <div class="field">
              <label for="new-password">{{ tr('新密码') }}</label>
              <ElInput id="new-password" v-model="password.next" aria-describedby="password-length" type="password"
                autocomplete="new-password" required />
              <span class="hint" id="password-length">{{ tr('至少 12 个字符，最多 72 个 UTF-8 字节。') }}</span>
            </div>
            <div class="field">
              <label for="confirm-password">{{ tr('确认新密码') }}</label>
              <ElInput id="confirm-password" v-model="password.confirm" type="password" autocomplete="new-password"
                required />
            </div>
          </div>
          <div class="settings-contact-foot">
            <span class="hint">{{ passwordSessionHint }}</span>
            <ElButton class="btn btn-primary" native-type="submit" :disabled="saving">{{ saving ? tr('保存中…') : tr('保存新密码') }}</ElButton>
          </div>
        </form>
        <form v-else class="modal-body" @submit.prevent="saveContacts">
          <div class="form-stack">
            <div class="field">
              <label for="u-email">{{ tr('邮箱') }}</label>
              <div class="field-action">
                <ElInput id="u-email" v-model="form.email" aria-describedby="email-note" type="email"
                  :placeholder="tr('如：{0}', ['name@company.com'])" />
                <ElButton
                  v-if="needsEmailVerification" class="btn" style="white-space: nowrap"
                  :disabled="emailCodeSending || emailCodeCooldown > 0" @click="sendContactEmailCode">
                  <MailCheck :size="14" :stroke-width="1.8" />
                  <span>{{ emailCodeSending ? tr('发送中…') : emailCodeCooldown > 0 ? tr('{0}s 后重发', [emailCodeCooldown]) : tr('发送验证码') }}</span>
                </ElButton>
              </div>
              <span class="hint" id="email-note">
                {{ needsEmailVerification ? tr('修改邮箱须验证新地址。') : returnToRecharge ? tr('用于接收 Creem 账单收据。') : tr('用于账单通知与安全找回') }}
                <template v-if="currentEmailNorm">{{ tr('清空并保存将解绑邮箱。') }}</template>
              </span>
            </div>
            <div v-if="needsEmailVerification" class="field">
              <label for="u-email-code">{{ tr('新邮箱验证码') }}</label>
              <ElInput id="u-email-code" v-model="form.emailCode" class="mono" autocomplete="one-time-code"
                :placeholder="tr('输入发往新邮箱的验证码')" required />
              <span v-if="emailCodeNotice" class="hint" style="color: var(--accent)">{{ emailCodeNotice }}</span>
            </div>
            <div class="field">
              <label for="u-phone">{{ tr('手机号') }}</label>
              <ElInput id="u-phone" v-model="form.phone" aria-describedby="phone-note" class="mono"
                :placeholder="tr('如：{0}', ['+8613800138000'])" />
              <span class="hint" id="phone-note">
                {{ tr('使用国际格式，+ 后跟 3 至 16 位数字。') }}
                <template v-if="user.phone">{{ tr('清空并保存将解绑手机号。') }}</template>
              </span>
            </div>
          </div>
          <div class="settings-contact-foot">
            <span class="hint">{{ tr('仅保存修改过的联系方式。') }}</span>
            <ElButton class="btn btn-primary" native-type="submit" :disabled="saving">
              <Save :size="14" :stroke-width="1.8" />
              <span>{{ saving ? tr('保存中…') : tr('保存联系方式') }}</span>
            </ElButton>
          </div>
        </form>
      </div>
    </EditorDialog>

    <div class="settings-grid">
      <section class="card settings-contact-card">
        <div class="card-header">
          <h2 style="display: inline-flex; align-items: center; gap: 6px"><User :size="15" :stroke-width="1.8" /><span>{{ tr('账号安全') }}</span></h2>
          <ElButton v-if="team?.teamAdmin" class="btn btn-sm" @click="emit('navigate', 'audit')">
            {{ team.internalUse ? tr('部门操作记录') : tr('团队操作审计') }}<ArrowUpRight :size="14" aria-hidden="true" />
          </ElButton>
        </div>
        <dl class="account-identity">
          <dt>{{ tr('登录账号：') }}</dt><dd class="mono">{{ user.login }}</dd>
          <dt>{{ tr('邮箱：') }}</dt><dd>{{ user.email || tr('未绑定') }}</dd>
          <dt>{{ tr('手机号：') }}</dt><dd>{{ user.phone || tr('未绑定') }}</dd>
        </dl>
        <div class="account-actions">
          <ElButton class="btn" aria-haspopup="dialog" :disabled="saving" @click="openEditor('contacts')">
            {{ tr('修改联系方式') }}
          </ElButton>
          <ElButton v-if="user.canChangePassword" class="btn btn-primary" aria-haspopup="dialog"
            :disabled="saving" @click="openEditor('password')">{{ tr('修改登录密码') }}</ElButton>
          <span v-else class="hint">{{ tr('此账号不支持在门户修改密码。') }}</span>
        </div>
      </section>
      <section class="card team-options">
        <header class="card-header"><h2>
          <Eye :size="15" :stroke-width="1.8" />
          {{ team?.teamAdmin ? tr('个人推理记录与团队开关') : tr('个人推理记录') }}
        </h2></header>
        <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
          <div class="toggle-row">
            <div>
              <div style="font-weight: 600; font-size: 13.5px">{{ tr('显示个人推理记录与归档原件') }}</div>
              <div class="hint">{{ tr('关闭后门户将隐藏您的推理日志并禁止下载原件归档（平台运营审计不受影响）。') }}</div>
            </div>
            <ElSwitch
              :aria-label="tr('显示个人推理记录与归档原件')" :model-value="!!user.showInferenceLogs" :disabled="visibilityBusy"
              @change="toggleInferenceVisibility($event)" />
          </div>

          <div v-if="team?.teamAdmin" class="toggle-row" style="padding-top: 12px; border-top: 1px solid var(--border-subtle)">
            <div>
              <div style="font-weight: 600; font-size: 13.5px; display: inline-flex; align-items: center; gap: 6px">
                <Shuffle :size="14" style="color: var(--accent)" />
                <span>{{ team.internalUse ? tr('部门允许协议转换') : tr('团队允许协议转换') }}</span>
              </div>
              <div class="hint">{{ tr('本组允许协议转换后，仍需 Key 持有人为对应 Key 开启转换。') }}</div>
            </div>
            <ElSwitch
              :aria-label="team.internalUse ? tr('部门允许协议转换') : tr('团队允许协议转换')"
              :model-value="!!team.allowProtocolConversion" :disabled="convBusy || !team.teamAdmin"
              @change="toggleTeamProtocolConversion($event)" />
          </div>
        </div>
      </section>
    </div>

    <ElDisclosure v-if="team && concurrency.items?.length" class="card team-options team-quotas">
      <template #title>
        <span class="disclosure-heading"><Gauge :size="15" :stroke-width="1.8" /> {{ tr('团队并发配额') }}</span>
      </template>
      <div class="card-body">
        <div style="display: flex; flex-direction: column; gap: 10px">
          <div v-for="(c, idx) in concurrency.items" :key="idx" class="quota-item">
            <div>
              <ElTooltip :content="c.scope"><ElTag size="small" type="primary">{{ scopeLabelMap[c.scope] || c.scope }}</ElTag></ElTooltip>
              <span class="mono" style="margin-left: 8px">{{ c.target || team.name }}</span>
              <div v-if="c.sampledAt" style="font-size: 11px; color: var(--text-muted); margin-top: 2px"> {{ tr('采样时间：{0}', [formatTime(c.sampledAt)]) }}
              </div>
            </div>
            <div class="num">
              <strong>{{ formatCount(c.currentInFlight, tr('未知')) }}</strong> {{ tr('/ {0} 并发', [formatCount(c.maxConcurrent, tr('无限制'))]) }} </div>
          </div>
        </div>
      </div>
    </ElDisclosure>

    <section v-if="team" class="card team-models">
      <div class="card-header">
        <h2 style="display: inline-flex; align-items: center; gap: 6px"><Layers :size="15" :stroke-width="1.8" /><span>{{ tr('团队已授权公开模型（{0}）', [(team.models || []).length]) }}</span></h2>
      </div>
      <div class="card-body" style="display: flex; flex-wrap: wrap; gap: 8px">
        <ElTag size="small" type="primary" v-for="m in team.models || []" :key="m" class="mono">{{ m }}</ElTag>
        <span v-if="!(team.models || []).length" class="hint">{{ tr('暂无授权模型，请联系平台管理员在运营后台分配。') }}</span>
      </div>
    </section>

    <div v-if="poolsLoading" class="hint" role="status">{{ tr('正在加载业务池配置…') }}</div>
    <ElAlert v-else-if="poolsError" :closable="false" show-icon type="error">{{ poolsError }}</ElAlert>
    <section v-else-if="team?.teamAdmin && pools.length" class="card pool-options">
      <header class="card-header">
        <h2>
          <Route :size="15" :stroke-width="1.8" />
          <span>{{ team.internalUse ? tr('部门业务池偏好') : tr('团队路由池偏好') }}</span>
          <ContextTip
            :title="tr('Priority 与 Weight 选路规则说明')"
            :sections="[
              {
                heading: tr('如何调度'),
                items: [
                  tr('Priority（优先级 0～1000）：数字越小越优先（例如 0 优先于 10）；备用站仅在更高优先级全部满额或冷却时启用。'),
                  tr('Weight（权重 0.001～1000）：在同一优先级内，按权重比例抽样分流；若多个端点频繁切换可能降低 Prompt 缓存命中率（见「缓存亲和风险」提示）。'),
                ],
              },
            ]"
          />
          <ElTag size="small" type="primary">{{ tr('可调整') }}</ElTag>
        </h2>
      </header>
      <div class="card-body pool-list">
        <div v-for="pool in pools" :key="pool.id" class="pool-card">
          <div class="pool-head">
            <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
              <ElTooltip :content="pool.id">
                <strong :class="{ mono: pool.businessId }" tabindex="0">{{ pool.businessId || tr('默认路由池') }}</strong>
              </ElTooltip>
              <ElTag size="small" type="info" class="mono">{{ pool.publicModel }}</ElTag>
              <ElTag size="small" type="info" class="mono">{{ pool.api }}</ElTag>
              <ElTag size="small" type="warning" v-if="pool.cacheAffinityRisk"
                style="display: inline-flex; align-items: center; gap: 4px">
                <AlertTriangle :size="11" /> {{ tr('缓存亲和风险（多端点切换可能降低 Prompt 缓存命中）') }} </ElTag>
            </div>
            <div style="display: flex; gap: 6px">
              <ElButton class="btn btn-sm" :disabled="poolSavingId === pool.id" @click="resetPoolMembers(pool)">
                <RotateCcw :size="12" /> {{ tr('恢复默认') }} </ElButton>
              <ElButton class="btn btn-sm btn-primary" :disabled="poolSavingId === pool.id"
                @click="savePoolMembers(pool)">
                <Save :size="12" /> {{ poolSavingId === pool.id ? tr('保存中…') : tr('保存权重') }}
              </ElButton>
            </div>
          </div>
          <div v-if="(poolDrafts[pool.id] || []).length" class="table-wrap" style="margin-top: 10px">
            <ElTable class="zw-table" table-layout="auto" :data="poolDrafts[pool.id]" row-key="endpointId">
              <ElTableColumn :label="tr('候选接入模型')">
                <template #default="{ row }"><div class="mono">{{ row.endpointId }}</div></template>
              </ElTableColumn>
              <ElTableColumn width="160" :label="tr('优先级（0～1000）')">
                <template #default="{ row }">
                  <ElInput v-model.number="row.priority" type="number" min="0" max="1000" step="1" class="num" />
                </template>
              </ElTableColumn>
              <ElTableColumn width="180" :label="tr('权重（0.001～1000）')">
                <template #default="{ row }">
                  <ElInput v-model.number="row.weight" type="number" min="0.001" max="1000" step="0.1" class="num" />
                </template>
              </ElTableColumn>
            </ElTable>
          </div>
          <div v-else class="hint" style="margin-top: 8px">{{ tr('当前采用平台默认选路顺序与权重。') }}</div>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.settings-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
  align-items: stretch;
}
.settings-contact-card {
  display: flex;
  flex-direction: column;
}
.account-identity {
  display: grid;
  grid-template-columns: max-content minmax(0, 1fr);
  gap: 8px 12px;
  margin: 0;
  padding: 16px 18px;
}
.account-identity dt { color: var(--text-secondary); }
.account-identity dd { margin: 0; overflow-wrap: anywhere; }
.account-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: auto;
  padding: 0 18px 16px;
}
.team-quotas, .team-models, .pool-options { margin-top: 16px; }
.pool-list { display: flex; flex-direction: column; gap: 14px; }
.team-options.zw-collapse .card-body { padding: 0; }
.settings-contact-foot {
  margin-top: auto;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
}
.settings-contact-foot .hint { flex: 1 1 160px; }
.settings-contact-foot > .btn { flex: none; }
.toggle-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
}
.quota-item {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 10px 12px;
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
}
.pool-card {
  border: 1px solid var(--border);
  border-radius: var(--radius-sm);
  padding: 12px 14px;
  background: var(--surface-subtle);
}
.pool-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.pool-head > div { min-width: 0; flex-wrap: wrap; }
.pool-head .el-tag { white-space: normal; overflow-wrap: anywhere; }
@media (max-width: 820px) {
  .settings-grid { grid-template-columns: 1fr; }
}
</style>
