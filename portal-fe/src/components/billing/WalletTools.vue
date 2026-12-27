<script setup>
import { ElAlert, ElButton, ElCheckbox, ElDisclosure, ElInput, ElSwitch, ElTag, ElTooltip } from '../../../../common-fe/src/utils/ui.js'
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
const showCheckin = computed(() => props.team.personal && (checkinData.value?.enabled || checkinData.value?.records?.length))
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
  if (status === 'delivered') return { label: tr('已送达'), cls: 'success' }
  if (status === 'partial') return { label: tr('部分送达'), cls: 'warning' }
  if (status === 'failed') return { label: tr('发送失败'), cls: 'danger' }
  return { label: status || tr('尚未触发'), cls: 'info' }
}

onMounted(() => {
  if (props.team.personal) loadCheckinStatus()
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
  <div v-if="active && (showCheckin || canManageLowBalance)" class="wallet-tools-grid"
    :class="{ 'wallet-tools-single': !canManageLowBalance || !showCheckin }" style="margin-bottom: 16px">
    <!-- Daily Check-in Bonus Card -->
    <section v-if="showCheckin" class="card wallet-tool-card">
      <div class="card-header">
        <h2 style="display: inline-flex; align-items: center; gap: 6px">
          <CalendarCheck2 :size="15" style="color: var(--accent)" />
          <span>{{ tr('每日签到送赠金') }}</span>
        </h2>
        <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
          <ElTag size="small" v-if="checkinData" :type="checkinData.enabled ? 'primary' : 'info'">
            <template v-if="checkinData.enabled">
              <ElTooltip :content="formatExactDecimal(checkinData.minAmount, checkinData.currency)"><span>{{ formatSummaryMoney(checkinData.minAmount, checkinData.currency) }}</span></ElTooltip>
              <template v-if="checkinData.minAmount !== checkinData.maxAmount">
                ～ <ElTooltip :content="formatExactDecimal(checkinData.maxAmount, checkinData.currency)"><span>{{ formatSummaryMoney(checkinData.maxAmount, checkinData.currency) }}</span></ElTooltip>
              </template> {{ tr('/ 日') }} </template>
            <template v-else>{{ tr('暂未开启') }}</template>
          </ElTag>
          <ElTag size="small" type="info" v-if="checkinData" class="num">{{ tr('连续 {0} 天', [checkinData.streak ?? 0]) }}</ElTag>
        </div>
      </div>
      <div class="card-body wallet-tool-body">
        <div v-if="checkinLoading && !checkinData" class="hint">{{ tr('正在读取签到状态…') }}</div>
        <template v-else-if="checkinData">
          <div class="checkin-status-row">
            <div style="display: flex; flex-direction: column; gap: 4px; min-width: 0">
              <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
                <ElTag size="small"
                  :type="checkinData.signedToday ? 'success' : (checkinData.enabled && checkinData.currencyMatches ? 'primary' : 'info')">
                  {{ checkinData.signedToday ? tr('今日已签到') : checkinData.enabled ? tr('今日待领取') : tr('活动未开启') }}
                </ElTag>
                <ElTag size="small" :type="checkinData.currencyMatches ? 'success' : 'warning'">
                  {{ checkinData.walletCurrency ? tr('个人钱包 {0}{1}', [checkinData.walletCurrency, checkinData.currencyMatches ? tr(' · 币种匹配') : tr(' · 币种不符')]) : tr('未登记个人预付钱包') }}
                </ElTag>
              </div>
              <div class="hint">
                <template v-if="!checkinData.enabled">{{ tr('运营端尚未开启每日签到赠金策略。') }}</template>
                <template v-else-if="!checkinData.walletCurrency">{{ tr('签到赠金仅入账至个人预付钱包（通过邮箱注册或社交首次开户自动创建）。') }}</template>
                <template v-else-if="!checkinData.currencyMatches">{{ tr('当前签到策略币种为 {0}，与您的个人预付钱包币种（{1}）不一致。', [checkinData.currency, checkinData.walletCurrency]) }}</template>
                <template v-else-if="checkinData.signedToday">{{ tr('今日（{0}）已完成签到，明日零点（{1}）后可继续领取。', [checkinData.today, tz]) }}</template>
                <template v-else>{{ tr('每日可领取一次签到赠金，直接入账至您的个人预付钱包并记入资金流水。') }}</template>
              </div>
            </div>
            <ElButton
              class="btn btn-primary" style="white-space: nowrap; flex-shrink: 0"
              :disabled="!checkinData.enabled || checkinData.signedToday || !checkinData.currencyMatches || checkinClaiming"
              @click="submitClaimCheckin">
              <CalendarCheck2 :size="14" />
              <span>{{ checkinClaiming ? tr('领取中…') : checkinData.signedToday ? tr('今日已领取') : tr('今日签到领取') }}</span>
            </ElButton>
          </div>

          <TurnstileWidget
            v-if="checkinData.enabled && !checkinData.signedToday && checkinData.currencyMatches"
            ref="checkinTurnstileRef"
            v-model="checkinTurnstileToken"
            :config="publicTurnstile"
            scene="checkin"
            @error="checkinError = $event"
          />

          <ElAlert :closable="false" show-icon type="error" v-if="checkinError" style="margin: 0">{{ checkinError }}</ElAlert>

          <div v-if="(checkinData.records || []).length" class="checkin-history">
            <div class="checkin-history-head">
              <span style="font-size: 12px; font-weight: 600; color: var(--text-secondary)">{{ tr('近 30 天签到记录（{0} 条）', [checkinData.records.length]) }}</span>
              <ElButton link v-if="checkinData.records.length > 4" class="link-btn" style="font-size: 12px"
                :aria-expanded="showCheckinHistory" aria-controls="checkin-history"
                @click="showCheckinHistory = !showCheckinHistory">
                {{ showCheckinHistory ? tr('收起') : tr('展开全部') }}
              </ElButton>
            </div>
            <div class="checkin-pills" id="checkin-history">
              <div v-for="rec in (showCheckinHistory ? checkinData.records : checkinData.records.slice(0, 4))" :key="rec.day" class="checkin-pill">
                <span class="mono">{{ rec.day }}</span>
                <ElTooltip :content="formatExactDecimal(rec.amount, rec.currency)"><strong class="num" style="color: var(--ok)">+{{ formatChargeMoney(rec.amount, rec.currency) }}</strong></ElTooltip>
                <span class="hint">{{ tr('连签 {0}d', [rec.streak]) }}</span>
              </div>
            </div>
          </div>
        </template>
        <div v-else class="hint">{{ checkinError || tr('暂未获取到签到信息。') }}</div>
      </div>
    </section>

    <!-- Low-Balance Alert Card (Prepaid Team Admin Only) -->
    <ElDisclosure v-if="canManageLowBalance" class="card wallet-tool-card alert-settings">
      <template #title>
        <span style="display: inline-flex; align-items: center; gap: 6px">
          <BellRing :size="15" style="color: var(--accent)" />
          <span>{{ tr('低余额预警') }}</span>
          <span v-if="alertMeta">{{ alertMeta.enabled ? tr('已开启') : tr('未开启') }}</span>
        </span>
        <ElTag size="small" v-if="alertMeta" :type="deliveryStatusBadge(alertMeta.lastDeliveryStatus).cls">
          {{ deliveryStatusBadge(alertMeta.lastDeliveryStatus).label }}
        </ElTag>
      </template>
      <form class="card-body wallet-tool-body" @submit.prevent="saveLowBalanceAlert">
        <div style="display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap">
          <label class="switch-inline-row">
            <ElSwitch v-model="alertForm.enabled" aria-describedby="balance-alert-help" />
            <span><strong>{{ tr('启用可用余额预警') }}</strong></span>
          </label>
          <label class="switch-inline-row">
            <ElSwitch v-model="alertForm.notifyEmail" />
            <span>{{ tr('邮件通知') }}</span>
          </label>
        </div>

        <small id="balance-alert-help" class="hint">{{ tr('可用余额低于或等于阈值时发送通知。') }}</small>
        <div class="alert-grid-2">
          <div class="field">
            <label for="balance-threshold">{{ tr('预警阈值') }} · {{ walletCurrency }}</label>
            <ElInput id="balance-threshold" v-model="alertForm.threshold" class="num" type="text" inputmode="decimal"
              :placeholder="tr('如：{0}', ['100.00'])" required />
          </div>
          <div class="field">
            <label for="balance-cooldown">{{ tr('通知间隔') }}</label>
            <ElInput id="balance-cooldown" v-model="alertForm.cooldownMinutes" class="num" type="number"
              aria-describedby="balance-cooldown-help" min="60" max="43200" step="1" required />
            <small id="balance-cooldown-help" class="hint">{{ tr('60 至 43200 分钟') }}</small>
          </div>
        </div>

        <div class="field">
          <label for="balance-emails">{{ tr('收件邮箱') }}</label>
          <ElInput id="balance-emails" v-model="alertForm.emailRecipientsText" aria-describedby="balance-emails-help"
            :placeholder="tr('如：{0}', ['finance@company.com, ops@company.com'])" />
          <small id="balance-emails-help" class="hint">{{ tr('用逗号或换行分隔，留空通知有效团队管理员。') }}</small>
        </div>

        <div class="field">
          <div style="display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap">
            <label for="balance-webhook" style="margin: 0">{{ tr('Webhook 地址') }}</label>
            <ElTag size="small" :type="alertMeta?.webhookConfigured ? 'success' : 'info'">
              {{ alertMeta?.webhookConfigured ? tr('已配置 ({0})', [alertMeta.webhookMask || '****']) : tr('未配置') }}
            </ElTag>
          </div>
          <ElInput
            id="balance-webhook" aria-describedby="balance-webhook-help" v-model="alertForm.webhookUrl" class="mono"
            type="password" autocomplete="new-password" :disabled="alertForm.clearWebhook"
            :placeholder="tr('如：{0}', ['https://hooks.example.com/wallet-alert'])" />
          <small id="balance-webhook-help" class="hint">{{ tr('已保存的地址不会完整显示，留空保留原值。') }}</small>
          <ElCheckbox v-if="alertMeta?.webhookConfigured" class="clear-check"
            v-model="alertForm.clearWebhook" @change="alertForm.clearWebhook && (alertForm.webhookUrl = '')">
            <span>{{ tr('清除已保存的 Webhook 地址') }}</span>
          </ElCheckbox>
        </div>

        <div v-if="alertMeta && (alertMeta.lastNotifiedAt || alertMeta.lastTestAt || alertMeta.lastDeliveryError)" class="alert-meta-strip">
          <span v-if="alertMeta.lastNotifiedAt">{{ tr('最近预警：{0}', [formatTime(alertMeta.lastNotifiedAt)]) }}</span>
          <span v-if="alertMeta.lastTestAt">{{ tr('最近测试：{0}', [formatTime(alertMeta.lastTestAt)]) }}</span>
          <span v-if="alertMeta.lastDeliveryError" style="color: var(--danger)">{{ tr('错误：{0}', [alertMeta.lastDeliveryError]) }}</span>
        </div>

        <ElAlert :closable="false" show-icon v-if="alertTestResult"
          :type="alertTestResult.status === 'delivered' ? 'success' : 'warning'" style="margin: 0"> {{ tr('测试预警已执行 · 状态') }} <strong>{{ alertTestResult.status }}</strong> · eventId <code class="mono">{{ alertTestResult.eventId }}</code>
          <template v-if="alertTestResult.error"> {{ tr('· 错误：') }} <code class="mono">{{ alertTestResult.error }}</code></template>
        </ElAlert>
        <ElAlert :closable="false" show-icon type="error" v-if="alertError" style="margin: 0">{{ alertError }}</ElAlert>

        <div class="wallet-tool-foot">
          <ElButton class="btn btn-sm" :disabled="alertBusy" @click="sendLowBalanceTest">
            <Send :size="13" />
            <span>{{ alertTesting ? tr('发送中…') : tr('发送测试预警') }}</span>
          </ElButton>
          <ElButton native-type="submit" class="btn btn-sm btn-primary" :disabled="alertBusy">
            <Save :size="13" />
            <span>{{ alertSaving ? tr('保存中…') : tr('保存预警配置') }}</span>
          </ElButton>
        </div>
      </form>
    </ElDisclosure>
  </div>
</template>

<style scoped>
.alert-settings :deep(.el-collapse-item__header) { padding-inline: 16px; }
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
