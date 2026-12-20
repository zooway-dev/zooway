<script setup>
import { tr, useMessage } from '../../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { BellRing, CalendarCheck2, Save, Send } from 'lucide-vue-next'
import TurnstileWidget from '../TurnstileWidget.vue'
import { formatMoney, formatTime, portalApi, session } from '../../api/client.js'
import { buildLowBalanceAlertPayload, formatChargeMoney, formatExactDecimal, formatSummaryMoney, isTurnstileSceneActive } from '../../utils/format.js'

const props = defineProps({
  team: { type: Object, required: true },
  active: Boolean,
  tz: String,
  walletCurrency: String,
  reloadWallet: { type: Function, required: true },
})
const emit = defineEmits(['toast'])
let disposed = false

// Daily Check-in Bonus
const checkinData = ref(null)
const checkinLoading = ref(false)
const checkinClaiming = ref(false)
const checkinError = useMessage()
const checkinTurnstileToken = ref('')
const checkinTurnstileRef = ref(null)
const showCheckinHistory = ref(false)

// Prepaid Team Low-Balance Alert (teamAdmin)
const canManageLowBalance = computed(() => props.team?.billingMode !== 'POSTPAID' && Boolean(props.team?.teamAdmin))
const alertLoading = ref(false)
const alertSaving = ref(false)
const alertTesting = ref(false)
const alertError = useMessage()
const alertMeta = ref(null)
const alertTestResult = ref(null)
const alertForm = reactive({
  enabled: false,
  threshold: '0',
  cooldownMinutes: '1440',
  notifyEmail: true,
  emailRecipientsText: '',
  webhookUrl: '',
  clearWebhook: false,
})

const publicTurnstile = computed(() => session.publicTurnstile || {
  enabled: false,
  siteKey: '',
  protectSignup: false,
  protectPasswordReset: false,
  protectCheckin: false,
})

async function loadCheckinStatus() {
  checkinLoading.value = true
  checkinError.value = ''
  try {
    const data = await portalApi.getCheckinStatus()
    if (!disposed) checkinData.value = data
  } catch (e) {
    checkinData.value = null
    if (e.status !== 404) checkinError.value = e.message || (() => tr('加载签到状态失败'))
  } finally {
    checkinLoading.value = false
  }
}

async function submitClaimCheckin() {
  if (!props.active || checkinLoading.value || checkinClaiming.value) return
  if (!checkinData.value?.enabled || checkinData.value.signedToday || !checkinData.value.currencyMatches) return
  checkinError.value = ''
  if (isTurnstileSceneActive(publicTurnstile.value, 'checkin') && !checkinTurnstileToken.value) {
    checkinError.value = () => tr('请先完成人机验证后再领取每日签到赠金')
    return
  }
  checkinClaiming.value = true
  try {
    const res = await portalApi.claimCheckin(checkinTurnstileToken.value)
    if (disposed) return
    checkinTurnstileRef.value?.reset()
    emit('toast', tr('签到成功！已领取 {0}（连续第 {1} 天）', [formatMoney(res.amount, res.currency), res.streak]), 'ok')
    await Promise.all([loadCheckinStatus(), props.reloadWallet()])
  } catch (e) {
    if (disposed) return
    checkinTurnstileRef.value?.reset()
    checkinError.value = e.message || (() => tr('领取每日签到赠金失败'))
    emit('toast', checkinError.value, 'danger')
  } finally {
    checkinClaiming.value = false
  }
}

function clearAlertWebhookInput() {
  alertForm.webhookUrl = ''
  alertForm.clearWebhook = false
}

async function loadLowBalanceAlert() {
  if (!canManageLowBalance.value || !props.team?.id) {
    alertMeta.value = null
    clearAlertWebhookInput()
    return
  }
  alertLoading.value = true
  alertError.value = ''
  try {
    const data = await portalApi.getLowBalanceAlert(props.team.id)
    if (disposed || !canManageLowBalance.value) return
    alertMeta.value = data
    alertForm.enabled = Boolean(data?.enabled)
    alertForm.threshold = String(data?.threshold ?? '0')
    alertForm.cooldownMinutes = String(data?.cooldownMinutes ?? 1440)
    alertForm.notifyEmail = Boolean(data?.notifyEmail)
    alertForm.emailRecipientsText = Array.isArray(data?.emailRecipients) ? data.emailRecipients.join(', ') : ''
    clearAlertWebhookInput()
  } catch (e) {
    alertMeta.value = null
    if (e.status !== 404 && e.status !== 403) alertError.value = e.message || (() => tr('加载低余额预警配置失败'))
  } finally {
    alertLoading.value = false
  }
}

const alertBusy = computed(() => alertLoading.value || alertSaving.value || alertTesting.value)

async function saveLowBalanceAlert() {
  if (!props.active || !canManageLowBalance.value || alertBusy.value) return
  alertError.value = ''
  let payload
  try {
    payload = buildLowBalanceAlertPayload(alertForm, { webhookConfigured: Boolean(alertMeta.value?.webhookConfigured) })
  } catch (e) {
    if (disposed || !canManageLowBalance.value) return
    alertError.value = e.message
    return
  }
  alertSaving.value = true
  try {
    const saved = await portalApi.saveLowBalanceAlert(props.team.id, payload)
    if (disposed || !canManageLowBalance.value) return
    alertMeta.value = saved
    clearAlertWebhookInput()
    emit('toast', tr('预付低余额预警配置已保存'))
  } catch (e) {
    if (disposed || !canManageLowBalance.value) return
    alertError.value = e.message || (() => tr('保存低余额预警失败'))
  } finally {
    alertSaving.value = false
  }
}

async function sendLowBalanceTest() {
  if (!props.active || !canManageLowBalance.value || alertBusy.value) return
  alertError.value = ''
  alertTestResult.value = null
  alertTesting.value = true
  try {
    const res = await portalApi.testLowBalanceAlert(props.team.id)
    if (disposed || !canManageLowBalance.value) return
    alertTestResult.value = res
    emit('toast', res?.status === 'delivered' ? tr('测试预警已送达') : tr('测试预警完成（状态：{0}）', [res?.status || 'unknown']), res?.status === 'delivered' ? 'ok' : 'warn')
    await loadLowBalanceAlert()
  } catch (e) {
    if (disposed || !canManageLowBalance.value) return
    alertError.value = e.message || (() => tr('发送测试预警失败'))
  } finally {
    alertTesting.value = false
  }
}

function deliveryStatusBadge(status) {
  if (status === 'delivered') return { label: tr('已送达'), cls: 'badge-ok' }
  if (status === 'partial') return { label: tr('部分送达'), cls: 'badge-warn' }
  if (status === 'failed') return { label: tr('发送失败'), cls: 'badge-danger' }
  return { label: status || tr('尚未触发'), cls: '' }
}

onMounted(() => {
  loadCheckinStatus()
  loadLowBalanceAlert()
})
function clearPrivateInputs() {
  checkinTurnstileToken.value = ''
  clearAlertWebhookInput()
}

onBeforeUnmount(() => {
  disposed = true
  clearPrivateInputs()
})
watch(() => props.active, active => {
  if (!active) clearPrivateInputs()
})
</script>

<template>
  <div v-if="active" class="wallet-tools-grid" :class="{ 'wallet-tools-single': !canManageLowBalance }" style="margin-bottom: 16px">
    <!-- Daily Check-in Bonus Card -->
    <section class="card wallet-tool-card">
      <div class="card-header">
        <h2 style="display: inline-flex; align-items: center; gap: 6px">
          <CalendarCheck2 :size="15" style="color: var(--accent)" />
          <span>{{ tr('每日签到送赠金') }}</span>
        </h2>
        <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
          <span v-if="checkinData" class="badge" :class="checkinData.enabled ? 'badge-brand' : ''">
            <template v-if="checkinData.enabled">
              <span :title="formatExactDecimal(checkinData.minAmount, checkinData.currency)">{{ formatSummaryMoney(checkinData.minAmount, checkinData.currency) }}</span>
              <template v-if="checkinData.minAmount !== checkinData.maxAmount">
                ～ <span :title="formatExactDecimal(checkinData.maxAmount, checkinData.currency)">{{ formatSummaryMoney(checkinData.maxAmount, checkinData.currency) }}</span>
              </template> {{ tr('/ 日') }} </template>
            <template v-else>{{ tr('暂未开启') }}</template>
          </span>
          <span v-if="checkinData" class="badge badge-info num">{{ tr('连续 {0} 天', [checkinData.streak ?? 0]) }}</span>
        </div>
      </div>
      <div class="card-body wallet-tool-body">
        <div v-if="checkinLoading && !checkinData" class="hint">{{ tr('正在读取签到状态…') }}</div>
        <template v-else-if="checkinData">
          <div class="checkin-status-row">
            <div style="display: flex; flex-direction: column; gap: 4px; min-width: 0">
              <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                <span class="badge" :class="checkinData.signedToday ? 'badge-ok' : (checkinData.enabled && checkinData.currencyMatches ? 'badge-brand' : '')">
                  {{ checkinData.signedToday ? tr('今日已签到') : checkinData.enabled ? tr('今日待领取') : tr('活动未开启') }}
                </span>
                <span class="badge" :class="checkinData.currencyMatches ? 'badge-ok' : 'badge-warn'">
                  {{ checkinData.walletCurrency ? tr('个人钱包 {0}{1}', [checkinData.walletCurrency, checkinData.currencyMatches ? tr(' · 币种匹配') : tr(' · 币种不符')]) : tr('未登记个人预付钱包') }}
                </span>
              </div>
              <div class="hint">
                <template v-if="!checkinData.enabled">{{ tr('运营端尚未开启每日签到赠金策略。') }}</template>
                <template v-else-if="!checkinData.walletCurrency">{{ tr('签到赠金仅入账至个人预付钱包（通过邮箱注册或社交首次开户自动创建）。') }}</template>
                <template v-else-if="!checkinData.currencyMatches">{{ tr('当前签到策略币种为 {0}，与您的个人预付钱包币种（{1}）不一致。', [checkinData.currency, checkinData.walletCurrency]) }}</template>
                <template v-else-if="checkinData.signedToday">{{ tr('今日（{0}）已完成签到，明日零点（{1}）后可继续领取。', [checkinData.today, tz]) }}</template>
                <template v-else>{{ tr('每日可领取一次签到赠金，直接入账至您的个人预付钱包并记入资金流水。') }}</template>
              </div>
            </div>
            <button
              class="btn btn-primary"
              type="button"
              style="white-space: nowrap; flex-shrink: 0"
              :disabled="!checkinData.enabled || checkinData.signedToday || !checkinData.currencyMatches || checkinClaiming"
              @click="submitClaimCheckin"
            >
              <CalendarCheck2 :size="14" />
              <span>{{ checkinClaiming ? tr('领取中…') : checkinData.signedToday ? tr('今日已领取') : tr('今日签到领取') }}</span>
            </button>
          </div>

          <TurnstileWidget
            v-if="checkinData.enabled && !checkinData.signedToday && checkinData.currencyMatches"
            ref="checkinTurnstileRef"
            v-model="checkinTurnstileToken"
            :config="publicTurnstile"
            scene="checkin"
            @error="checkinError = $event"
          />

          <p v-if="checkinError" class="alert alert-danger" style="margin: 0">{{ checkinError }}</p>

          <div v-if="(checkinData.records || []).length" class="checkin-history">
            <div class="checkin-history-head">
              <span style="font-size: 12px; font-weight: 600; color: var(--text-secondary)">{{ tr('近 30 天签到记录（{0} 条）', [checkinData.records.length]) }}</span>
              <button v-if="checkinData.records.length > 4" type="button" class="link-btn" style="font-size: 12px" @click="showCheckinHistory = !showCheckinHistory">
                {{ showCheckinHistory ? tr('收起') : tr('展开全部') }}
              </button>
            </div>
            <div class="checkin-pills">
              <div v-for="rec in (showCheckinHistory ? checkinData.records : checkinData.records.slice(0, 4))" :key="rec.day" class="checkin-pill">
                <span class="mono">{{ rec.day }}</span>
                <strong class="num" style="color: var(--ok)" :title="formatExactDecimal(rec.amount, rec.currency)">+{{ formatChargeMoney(rec.amount, rec.currency) }}</strong>
                <span class="hint">{{ tr('连签 {0}d', [rec.streak]) }}</span>
              </div>
            </div>
          </div>
        </template>
        <div v-else class="hint">{{ checkinError || tr('暂未获取到签到信息。') }}</div>
      </div>
    </section>

    <!-- Low-Balance Alert Card (Prepaid Team Admin Only) -->
    <section v-if="canManageLowBalance" class="card wallet-tool-card">
      <div class="card-header">
        <h2 style="display: inline-flex; align-items: center; gap: 6px">
          <BellRing :size="15" style="color: var(--accent)" />
          <span>{{ tr('低余额预警') }}</span>
        </h2>
        <span v-if="alertMeta" class="badge" :class="deliveryStatusBadge(alertMeta.lastDeliveryStatus).cls">
          {{ deliveryStatusBadge(alertMeta.lastDeliveryStatus).label }}
        </span>
      </div>
      <form class="card-body wallet-tool-body" @submit.prevent="saveLowBalanceAlert">
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap">
          <label class="switch-inline-row">
            <input v-model="alertForm.enabled" type="checkbox" class="switch" role="switch" />
            <span><strong>{{ tr('启用可用余额预警') }}</strong> {{ tr('（可用额 ≤ 阈值触发）') }}</span>
          </label>
          <label class="switch-inline-row">
            <input v-model="alertForm.notifyEmail" type="checkbox" class="switch" role="switch" />
            <span>{{ tr('邮件通知') }}</span>
          </label>
        </div>

        <div class="alert-grid-2">
          <div class="field">
            <label>{{ tr('预警阈值（{0}，十进制）', [walletCurrency]) }}</label>
            <input v-model="alertForm.threshold" class="input num" type="text" inputmode="decimal" :placeholder="tr('如 100.00')" required />
          </div>
          <div class="field">
            <label>{{ tr('通知冷却（60～43200 分钟）') }}</label>
            <input v-model="alertForm.cooldownMinutes" class="input num" type="number" min="60" max="43200" step="1" required />
          </div>
        </div>

        <div class="field">
          <label>{{ tr('收件邮箱（逗号或换行分隔，留空通知有效团队管理员）') }}</label>
          <input v-model="alertForm.emailRecipientsText" class="input" placeholder="finance@company.com, ops@company.com" />
        </div>

        <div class="field">
          <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
            <label style="margin: 0">{{ tr('Webhook 地址（写专用，留空保留原值）') }}</label>
            <span class="badge" :class="alertMeta?.webhookConfigured ? 'badge-ok' : ''">
              {{ alertMeta?.webhookConfigured ? tr('已配置 ({0})', [alertMeta.webhookMask || '****']) : tr('未配置') }}
            </span>
          </div>
          <input
            v-model="alertForm.webhookUrl"
            class="input mono"
            type="password"
            autocomplete="new-password"
            :disabled="alertForm.clearWebhook"
            :placeholder="tr('https://hooks.example.com/wallet-alert（留空保留）')"
          />
          <label v-if="alertMeta?.webhookConfigured" class="clear-check">
            <input v-model="alertForm.clearWebhook" type="checkbox" @change="alertForm.clearWebhook && (alertForm.webhookUrl = '')" />
            <span>{{ tr('清除已保存的 Webhook 地址') }}</span>
          </label>
        </div>

        <div v-if="alertMeta && (alertMeta.lastNotifiedAt || alertMeta.lastTestAt || alertMeta.lastDeliveryError)" class="alert-meta-strip">
          <span v-if="alertMeta.lastNotifiedAt">{{ tr('最近预警：{0}', [formatTime(alertMeta.lastNotifiedAt)]) }}</span>
          <span v-if="alertMeta.lastTestAt">{{ tr('最近测试：{0}', [formatTime(alertMeta.lastTestAt)]) }}</span>
          <span v-if="alertMeta.lastDeliveryError" style="color: var(--danger)">{{ tr('错误：{0}', [alertMeta.lastDeliveryError]) }}</span>
        </div>

        <div v-if="alertTestResult" class="alert" :class="alertTestResult.status === 'delivered' ? 'alert-ok' : 'alert-warn'" style="margin: 0"> {{ tr('测试预警已执行 · 状态') }} <strong>{{ alertTestResult.status }}</strong> · eventId <code class="mono">{{ alertTestResult.eventId }}</code>
          <template v-if="alertTestResult.error"> {{ tr('· 错误：') }} <code class="mono">{{ alertTestResult.error }}</code></template>
        </div>
        <p v-if="alertError" class="alert alert-danger" style="margin: 0">{{ alertError }}</p>

        <div class="wallet-tool-foot">
          <button type="button" class="btn btn-sm" :disabled="alertBusy" @click="sendLowBalanceTest">
            <Send :size="13" />
            <span>{{ alertTesting ? tr('发送中…') : tr('发送测试预警') }}</span>
          </button>
          <button type="submit" class="btn btn-sm btn-primary" :disabled="alertBusy">
            <Save :size="13" />
            <span>{{ alertSaving ? tr('保存中…') : tr('保存预警配置') }}</span>
          </button>
        </div>
      </form>
    </section>
  </div>
</template>

<style scoped>
.wallet-tools-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
  align-items: stretch;
}
.wallet-tools-single {
  grid-template-columns: 1fr;
}
.wallet-tool-card {
  display: flex;
  flex-direction: column;
}
.wallet-tool-body {
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.wallet-tool-foot {
  margin-top: auto;
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  flex-wrap: wrap;
}
.checkin-status-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.checkin-history {
  margin-top: auto;
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.checkin-history-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.checkin-pills {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
}
.checkin-pill {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 6px 9px;
  border-radius: 7px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: 12px;
}
.alert-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}
.switch-inline-row {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  cursor: pointer;
}
.clear-check {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--text-secondary);
  margin-top: 4px;
  cursor: pointer;
}
.alert-meta-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 14px;
  font-size: 11.5px;
  color: var(--text-muted);
}
@media (max-width: 1040px) {
  .wallet-tools-grid {
    grid-template-columns: 1fr;
  }
}
@media (max-width: 640px) {
  .checkin-pills,
  .alert-grid-2 {
    grid-template-columns: 1fr;
  }
}
</style>
