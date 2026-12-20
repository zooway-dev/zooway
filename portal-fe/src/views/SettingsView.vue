<script setup>
import { tr, useMessage } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { AlertTriangle, Eye, Gauge, Layers, MailCheck, RotateCcw, Route, Save, Shuffle, User } from 'lucide-vue-next'
import ContextTip from '../components/ContextTip.vue'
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
  team: { type: Object, default: null },
})
const emit = defineEmits(['toast'])

const saving = ref(false)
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

async function loadPools() {
  if (!props.team?.teamAdmin) {
    pools.value = []
    poolsError.value = ''
    return
  }
  poolsLoading.value = true
  poolsError.value = ''
  try {
    const list = await portalApi.listTeamBusinessPools(props.team.id)
    pools.value = list || []
    hydratePoolDrafts(pools.value)
  } catch (e) {
    pools.value = []
    poolsError.value = e.message || (() => tr('加载业务池配置失败'))
  } finally {
    poolsLoading.value = false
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
    await portalApi.updateContacts(emailArg, nextPhone, codeArg)
    form.emailCode = ''
    emailCodeNotice.value = ''
    emit('toast', tr('联系方式已更新'))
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
    emit('toast', tr('已更新业务池 {0} 的成员选路权重', [pool.businessId || pool.id]))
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
    emit('toast', tr('已恢复业务池 {0} 为平台默认权重', [pool.businessId || pool.id]))
    await loadPools()
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    poolSavingId.value = ''
  }
}

onMounted(() => {
  syncForm()
  loadConcurrency()
  loadPools()
})
onBeforeUnmount(() => clearInterval(emailCodeTimer))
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
        <h1>{{ tr('个人与团队设置') }}</h1>
        <p>{{ tr('维护个人联系信息与推理可见性，配置团队协议转换、业务池选路权重并查看模型授权与并发配额。') }}</p>
      </div>
    </div>

    <div class="settings-grid">
      <section class="card settings-contact-card">
        <div class="card-header">
          <h2 style="display: inline-flex; align-items: center; gap: 6px"><User :size="15" :stroke-width="1.8" /><span>{{ tr('个人联系方式') }}</span></h2>
        </div>
        <form class="card-body settings-contact-form" @submit.prevent="saveContacts">
          <div class="field">
            <label>{{ tr('登录账号') }}</label>
            <input class="input mono" :value="user.login" disabled />
          </div>
          <div class="field">
            <label for="u-email">{{ tr('邮箱（留空并保存可清空绑定）') }}</label>
            <div style="display: flex; gap: 8px">
              <input id="u-email" v-model="form.email" class="input" type="email" placeholder="name@company.com" />
              <button
                v-if="needsEmailVerification"
                type="button"
                class="btn"
                style="white-space: nowrap"
                :disabled="emailCodeSending || emailCodeCooldown > 0"
                @click="sendContactEmailCode"
              >
                <MailCheck :size="14" :stroke-width="1.8" />
                <span>{{ emailCodeSending ? tr('发送中…') : emailCodeCooldown > 0 ? tr('{0}s 后重发', [emailCodeCooldown]) : tr('发送验证码') }}</span>
              </button>
            </div>
            <span class="hint">
              {{ needsEmailVerification ? tr('修改为新邮箱须验证新地址所有权；仅改手机号或清空邮箱可直接保存。') : tr('用于账单通知、安全找回与 Creem 收银台账单收据。') }}
            </span>
          </div>
          <div v-if="needsEmailVerification" class="field">
            <label for="u-email-code">{{ tr('新邮箱验证码') }}</label>
            <input id="u-email-code" v-model="form.emailCode" class="input mono" autocomplete="one-time-code" :placeholder="tr('输入发往新邮箱的验证码')" required />
            <span v-if="emailCodeNotice" class="hint" style="color: var(--accent)">{{ emailCodeNotice }}</span>
          </div>
          <div class="field">
            <label for="u-phone">{{ tr('手机号（国际格式，留空并保存可清空）') }}</label>
            <input id="u-phone" v-model="form.phone" class="input mono" placeholder="+8613800138000" />
            <span class="hint">{{ tr('后端校验以 + 开头的国际号码（3-16 位），例如 +8613800138000。') }}</span>
          </div>
          <div class="settings-contact-foot">
            <span class="hint">{{ tr('用于账单通知与安全找回') }}</span>
            <button class="btn btn-primary" type="submit" :disabled="saving">
              <Save :size="14" :stroke-width="1.8" />
              <span>{{ saving ? tr('保存中…') : tr('保存联系方式') }}</span>
            </button>
          </div>
        </form>
      </section>

      <div style="display: flex; flex-direction: column; gap: 16px">
        <section class="card">
          <div class="card-header">
            <h2 style="display: inline-flex; align-items: center; gap: 6px"><Eye :size="15" :stroke-width="1.8" /><span>{{ tr('个人推理记录与团队开关') }}</span></h2>
          </div>
          <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
            <div class="toggle-row">
              <div>
                <div style="font-weight: 600; font-size: 13.5px">{{ tr('显示个人推理记录与归档原件') }}</div>
                <div class="hint">{{ tr('关闭后门户将隐藏您的推理日志并禁止下载原件归档（平台运营审计不受影响）。') }}</div>
              </div>
              <input
                type="checkbox"
                class="switch"
                role="switch"
                :checked="!!user.showInferenceLogs"
                :disabled="visibilityBusy"
                @change="toggleInferenceVisibility($event.target.checked)"
              />
            </div>

            <div v-if="team" class="toggle-row" style="padding-top: 12px; border-top: 1px solid var(--border-subtle)">
              <div>
                <div style="font-weight: 600; font-size: 13.5px; display: inline-flex; align-items: center; gap: 6px">
                  <Shuffle :size="14" style="color: var(--accent)" />
                  <span>{{ tr('团队允许协议转换') }}</span>
                  <span v-if="!team.teamAdmin" class="badge">{{ tr('仅团队管理员可改') }}</span>
                </div>
                <div class="hint">{{ tr('需同时开启「团队开关」与单个「API Key 协议转换开关」，方可启用跨协议转换通道。') }}</div>
              </div>
              <input
                type="checkbox"
                class="switch"
                role="switch"
                :checked="!!team.allowProtocolConversion"
                :disabled="convBusy || !team.teamAdmin"
                @change="toggleTeamProtocolConversion($event.target.checked)"
              />
            </div>
          </div>
        </section>

        <section v-if="team" class="card">
          <div class="card-header">
            <h2 style="display: inline-flex; align-items: center; gap: 6px"><Gauge :size="15" :stroke-width="1.8" /><span>{{ tr('团队并发配额') }}</span></h2>
          </div>
          <div class="card-body">
            <div v-if="!concurrency.supported" class="alert alert-info"> {{ tr('当前后端尚未向门户开放团队并发限额查询。') }} </div>
            <div v-else-if="concurrency.items.length" style="display: flex; flex-direction: column; gap: 10px">
              <div v-for="(c, idx) in concurrency.items" :key="idx" class="quota-item">
                <div>
                  <span class="badge badge-brand" :title="c.scope">{{ scopeLabelMap[c.scope] || c.scope }}</span>
                  <span class="mono" style="margin-left: 8px">{{ c.target || team.name }}</span>
                  <div v-if="c.sampledAt" style="font-size: 11px; color: var(--text-muted); margin-top: 2px"> {{ tr('采样时间：{0}', [formatTime(c.sampledAt)]) }}
                  </div>
                </div>
                <div class="num">
                  <strong>{{ formatCount(c.currentInFlight, tr('未知')) }}</strong> {{ tr('/ {0} 并发', [formatCount(c.maxConcurrent, tr('无限制'))]) }} </div>
              </div>
            </div>
            <div v-else class="empty-state">{{ tr('当前团队未配置额外客户并发限制（受上游供应商总容量约束）。') }}</div>
          </div>
        </section>
      </div>
    </div>

    <!-- Team Business Pools Routing Preferences (teamAdmin only) -->
    <section v-if="team" class="card" style="margin-top: 16px">
      <div class="card-header">
        <h2 style="display: inline-flex; align-items: center; gap: 6px">
          <Route :size="15" :stroke-width="1.8" />
          <span>{{ tr('团队路由池偏好') }}</span>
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
        </h2>
        <span class="badge" :class="team.teamAdmin ? 'badge-brand' : ''">{{ team.teamAdmin ? tr('团队管理员可调') : tr('仅团队管理员可见') }}</span>
      </div>
      <div class="card-body">
        <div v-if="!team.teamAdmin" class="hint">{{ tr('您当前不是「{0}」的团队管理员，无法查看或调整业务池选路权重。', [team.name]) }}</div>
        <div v-else-if="poolsLoading" class="hint">{{ tr('正在加载业务池配置…') }}</div>
        <div v-else-if="poolsError" class="alert alert-danger" style="margin: 0">{{ poolsError }}</div>
        <div v-else-if="!pools.length" class="empty-state">{{ tr('当前团队暂未分配可自定义的业务池。') }}</div>
        <div v-else style="display: flex; flex-direction: column; gap: 14px">
          <div v-for="pool in pools" :key="pool.id" class="pool-card">
            <div class="pool-head">
              <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                <strong class="mono">{{ pool.businessId || pool.id }}</strong>
                <span class="badge mono">{{ pool.publicModel }}</span>
                <span class="badge badge-info mono">{{ pool.api }}</span>
                <span v-if="pool.cacheAffinityRisk" class="badge badge-warn" style="display: inline-flex; align-items: center; gap: 4px">
                  <AlertTriangle :size="11" /> {{ tr('缓存亲和风险（多端点切换可能降低 Prompt 缓存命中）') }} </span>
              </div>
              <div style="display: flex; gap: 6px">
                <button type="button" class="btn btn-sm" :disabled="poolSavingId === pool.id" @click="resetPoolMembers(pool)">
                  <RotateCcw :size="12" /> {{ tr('恢复默认') }} </button>
                <button type="button" class="btn btn-sm btn-primary" :disabled="poolSavingId === pool.id" @click="savePoolMembers(pool)">
                  <Save :size="12" /> {{ poolSavingId === pool.id ? tr('保存中…') : tr('保存权重') }}
                </button>
              </div>
            </div>
            <div v-if="(poolDrafts[pool.id] || []).length" class="table-wrap" style="margin-top: 10px">
              <table class="data-table">
                <thead>
                  <tr>
                    <th>{{ tr('候选 Endpoint') }}</th>
                    <th style="width: 160px">{{ tr('优先级（0～1000）') }}</th>
                    <th style="width: 180px">{{ tr('权重（0.001～1000）') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in poolDrafts[pool.id]" :key="row.endpointId">
                    <td class="mono">{{ row.endpointId }}</td>
                    <td><input v-model.number="row.priority" type="number" min="0" max="1000" step="1" class="input num" style="height: 28px" /></td>
                    <td><input v-model.number="row.weight" type="number" min="0.001" max="1000" step="0.1" class="input num" style="height: 28px" /></td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div v-else class="hint" style="margin-top: 8px">{{ tr('当前采用平台默认选路顺序与权重。') }}</div>
          </div>
        </div>
      </div>
    </section>

    <section v-if="team" class="card" style="margin-top: 16px">
      <div class="card-header">
        <h2 style="display: inline-flex; align-items: center; gap: 6px"><Layers :size="15" :stroke-width="1.8" /><span>{{ tr('团队已授权公开模型（{0}）', [(team.models || []).length]) }}</span></h2>
      </div>
      <div class="card-body" style="display: flex; flex-wrap: wrap; gap: 8px">
        <span v-for="m in team.models || []" :key="m" class="badge badge-brand mono">{{ m }}</span>
        <span v-if="!(team.models || []).length" class="hint">{{ tr('暂无授权模型，请联系平台管理员在运营后台分配。') }}</span>
      </div>
    </section>
  </div>
</template>

<style scoped>
.settings-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 16px;
  align-items: stretch;
}
.settings-contact-card {
  display: flex;
  flex-direction: column;
}
.settings-contact-form {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.settings-contact-foot {
  margin-top: auto;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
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
.pool-head .badge { white-space: normal; overflow-wrap: anywhere; }
@media (max-width: 820px) {
  .settings-grid { grid-template-columns: 1fr; }
}
</style>
