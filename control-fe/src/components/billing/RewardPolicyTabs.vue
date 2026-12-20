<script setup>
import { tr } from '../../i18n/index.js'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { CalendarCheck2, Save, Share2 } from 'lucide-vue-next'
import PaginationBar from '../PaginationBar.vue'
import { controlApi, fmtTime } from '../../api/client.js'
import {
  SUPPORTED_PAYMENT_CURRENCIES, buildCheckinPolicyPayload, buildReferralPolicyPayload,
  formatChargeMoney, formatExactDecimal, formatReferralSkipReason, isUnknownSentinel,
} from '../../utils/format.js'

const props = defineProps({ tab: String, canManageFinance: Boolean })
const emit = defineEmits(['toast'])

// Daily Check-in Policy (finance)
const checkinPolicyLoading = ref(false)
const checkinPolicySaving = ref(false)
const checkinPolicyError = ref('')
const checkinPolicyForm = reactive({
  enabled: false,
  currency: 'CNY',
  minAmount: '1.00',
  maxAmount: '1.00',
})

// B2C Commerce: Referral Policy & Records (finance)
const referralLoading = ref(false)
const referralSaving = ref(false)
const referralPolicyForm = reactive({
  enabled: false,
  mode: 'first_recharge',
  rate: '0',
  perOrderUnlimited: true,
  perOrderCap: '',
  lifetimeUnlimited: true,
  lifetimeCap: '',
})
const referralRecords = ref({ items: [], total: 0 })
const referralRecordsLoading = ref(false)
const referralInviterFilter = ref('')
const referralPage = ref(1)
const referralPageSize = ref(20)

let active = true
let policyRevision = 0
let recordsRevision = 0
let checkinRevision = 0
onBeforeUnmount(() => { active = false })

async function loadReferralPolicyAndRecords() {
  if (!active || !props.canManageFinance) return
  const revision = ++policyRevision
  const records = ++recordsRevision
  referralRecordsLoading.value = false
  referralLoading.value = true
  try {
    const [pol, recs] = await Promise.all([
      controlApi.getReferralPolicy(),
      controlApi.listReferralRecords({
        inviterId: referralInviterFilter.value.trim(),
        page: referralPage.value,
        size: referralPageSize.value,
      }),
    ])
    if (revision !== policyRevision) return
    if (pol) {
      const perUnl = isUnknownSentinel(pol.perOrderCap)
      const lifeUnl = isUnknownSentinel(pol.lifetimeCap)
      Object.assign(referralPolicyForm, {
        enabled: Boolean(pol.enabled),
        mode: pol.mode || 'first_recharge',
        rate: String(pol.rate ?? '0'),
        perOrderUnlimited: perUnl,
        perOrderCap: perUnl ? '' : String(pol.perOrderCap ?? ''),
        lifetimeUnlimited: lifeUnl,
        lifetimeCap: lifeUnl ? '' : String(pol.lifetimeCap ?? ''),
      })
    }
    if (records === recordsRevision) referralRecords.value = recs || { items: [], total: 0 }
  } catch (e) {
    if (revision === policyRevision) emit('toast', e.message || tr('加载返佣配置失败'), 'danger')
  } finally {
    if (revision === policyRevision) referralLoading.value = false
  }
}

async function loadReferralRecordsOnly() {
  if (!active || !props.canManageFinance) return
  const revision = ++recordsRevision
  referralRecordsLoading.value = true
  try {
    const rows = await controlApi.listReferralRecords({
      inviterId: referralInviterFilter.value.trim(),
      page: referralPage.value,
      size: referralPageSize.value,
    })
    if (revision === recordsRevision) referralRecords.value = rows
  } catch (e) {
    if (revision !== recordsRevision) return
    referralRecords.value = { items: [], total: 0 }
    emit('toast', e.message || tr('加载返佣明细失败'), 'danger')
  } finally {
    if (revision === recordsRevision) referralRecordsLoading.value = false
  }
}

async function saveReferralPolicy() {
  if (!props.canManageFinance || referralSaving.value || referralLoading.value) return
  let payload
  try {
    payload = buildReferralPolicyPayload(referralPolicyForm)
  } catch (e) {
    emit('toast', e.message, 'warn')
    return
  }
  referralSaving.value = true
  try {
    await controlApi.saveReferralPolicy(payload)
    emit('toast', tr('邀请返佣策略已保存'))
    if (props.tab === 'referrals') await loadReferralPolicyAndRecords()
  } catch (e) {
    emit('toast', e.message || tr('保存返佣策略失败'), 'danger')
  } finally {
    referralSaving.value = false
  }
}

async function loadCheckinPolicy() {
  if (!active || !props.canManageFinance) return
  const revision = ++checkinRevision
  checkinPolicyLoading.value = true
  checkinPolicyError.value = ''
  try {
    const pol = await controlApi.getCheckinPolicy()
    if (revision !== checkinRevision) return
    if (pol) {
      checkinPolicyForm.enabled = Boolean(pol.enabled)
      checkinPolicyForm.currency = pol.currency || 'CNY'
      checkinPolicyForm.minAmount = String(pol.minAmount ?? '1.00')
      checkinPolicyForm.maxAmount = String(pol.maxAmount ?? '1.00')
    }
  } catch (e) {
    if (revision === checkinRevision) checkinPolicyError.value = e.message || tr('加载签到赠金策略失败')
  } finally {
    if (revision === checkinRevision) checkinPolicyLoading.value = false
  }
}

async function saveCheckinPolicy() {
  if (!props.canManageFinance || checkinPolicySaving.value || checkinPolicyLoading.value) return
  checkinPolicyError.value = ''
  let payload
  try {
    payload = buildCheckinPolicyPayload(checkinPolicyForm)
  } catch (e) {
    checkinPolicyError.value = e.message
    return
  }
  checkinPolicySaving.value = true
  try {
    await controlApi.saveCheckinPolicy(payload)
    emit('toast', tr('每日签到赠金策略已保存'))
    if (props.tab === 'checkinPolicy') await loadCheckinPolicy()
  } catch (e) {
    checkinPolicyError.value = e.message || tr('保存签到赠金策略失败')
  } finally {
    checkinPolicySaving.value = false
  }
}

watch([referralPage, referralPageSize], () => { if (props.tab === 'referrals') loadReferralRecordsOnly() })

const loading = computed(() => referralLoading.value || checkinPolicyLoading.value)

defineExpose({ loadReferralPolicyAndRecords, loadCheckinPolicy, loading })
</script>

<template>
  <!-- 11. B2C Referral Policy & Records Tab (finance) -->
  <div v-if="tab === 'referrals' && canManageFinance" style="display: flex; flex-direction: column; gap: 16px">
    <form class="card" @submit.prevent="saveReferralPolicy">
      <div class="card-header">
        <div>
          <h2 style="display: inline-flex; align-items: center; gap: 6px"><Share2 :size="15" style="color: var(--accent)" /><span>{{ tr('邀请返佣全局策略') }}</span></h2>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ tr('返佣比例与金额上限按十进制字符串存储；勾选「不限」时向后端传') }} <code class="mono">-1</code> {{ tr('哨兵。') }}</div>
        </div>
        <button class="btn btn-sm btn-primary" type="submit" :disabled="referralSaving || referralLoading">
          <Save :size="13" /><span>{{ referralSaving ? tr('保存中…') : tr('保存返佣策略') }}</span>
        </button>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
        <label class="switch-row-inline">
          <span><strong>{{ tr('启用邀请返佣') }}</strong>{{ tr('（关闭后新充值订单不再发放邀请返佣）') }}</span>
          <input v-model="referralPolicyForm.enabled" type="checkbox" class="switch" />
        </label>
        <div class="form-grid">
          <div class="field">
            <label>{{ tr('返佣触发模式 (mode)') }}</label>
            <select v-model="referralPolicyForm.mode" class="select">
              <option value="first_recharge">{{ tr('仅被邀请人首笔充值') }}</option>
              <option value="every_recharge">{{ tr('被邀请人每笔充值') }}</option>
            </select>
          </div>
          <div class="field">
            <label>{{ tr('返佣比例 (rate，0 ～ 1 十进制小数，如 0.10 代表 10%)') }}</label>
            <input v-model="referralPolicyForm.rate" class="input mono num" inputmode="decimal" placeholder="0.10" required />
          </div>
          <div class="field">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px">
              <label>{{ tr('单笔返佣上限 (perOrderCap)') }}</label>
              <label style="display: inline-flex; align-items: center; gap: 5px; font-size: 12px; cursor: pointer">
                <input v-model="referralPolicyForm.perOrderUnlimited" type="checkbox" /> {{ tr('不限 (-1)') }}
              </label>
            </div>
            <input
              v-model="referralPolicyForm.perOrderCap"
              class="input mono num"
              inputmode="decimal"
              :disabled="referralPolicyForm.perOrderUnlimited"
              :placeholder="referralPolicyForm.perOrderUnlimited ? tr('不限 (-1)') : tr('例如 50.00')"
            />
          </div>
          <div class="field">
            <div style="display: flex; justify-content: space-between; align-items: center; gap: 8px">
              <label>{{ tr('邀请人累计上限 (lifetimeCap，按币种累计)') }}</label>
              <label style="display: inline-flex; align-items: center; gap: 5px; font-size: 12px; cursor: pointer">
                <input v-model="referralPolicyForm.lifetimeUnlimited" type="checkbox" /> {{ tr('不限 (-1)') }}
              </label>
            </div>
            <input
              v-model="referralPolicyForm.lifetimeCap"
              class="input mono num"
              inputmode="decimal"
              :disabled="referralPolicyForm.lifetimeUnlimited"
              :placeholder="referralPolicyForm.lifetimeUnlimited ? tr('不限 (-1)') : tr('例如 1000.00')"
            />
          </div>
        </div>
      </div>
    </form>

    <div class="card">
      <div class="card-header" style="flex-wrap: wrap; gap: 8px">
        <h2>{{ tr('邀请返佣发放与跳过明细') }}</h2>
        <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
          <input v-model="referralInviterFilter" class="input mono inviter-filter" style="width: 240px" :aria-label="tr('邀请人 UUID（可选）')" :placeholder="tr('邀请人 UUID（可选）')" @keydown.enter="referralPage === 1 ? loadReferralRecordsOnly() : referralPage = 1" />
          <button class="btn btn-primary btn-sm" type="button" :disabled="referralRecordsLoading" @click="referralPage === 1 ? loadReferralRecordsOnly() : referralPage = 1">{{ tr('检索') }}</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="data-table commerce-table">
          <thead>
            <tr>
              <th>{{ tr('来源订单号') }}</th>
              <th>{{ tr('邀请人 ID') }}</th>
              <th>{{ tr('被邀请人 ID') }}</th>
              <th>{{ tr('入账团队') }}</th>
              <th style="text-align: right">{{ tr('返佣金额') }}</th>
              <th>{{ tr('状态') }}</th>
              <th>{{ tr('跳过原因') }}</th>
              <th>{{ tr('时间') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in referralRecords.items" :key="`${r.orderId}-${r.createTime}`">
              <td class="mono"><span class="id-ellipsis order-id-ell" :title="r.orderId">{{ r.orderId }}</span></td>
              <td class="mono"><span class="id-ellipsis team-id-ell" :title="r.inviterId">{{ r.inviterId }}</span></td>
              <td class="mono"><span class="id-ellipsis team-id-ell" :title="r.inviteeId">{{ r.inviteeId }}</span></td>
              <td class="mono"><span class="id-ellipsis team-id-ell" :title="r.teamId">{{ r.teamId }}</span></td>
              <td class="num" style="text-align: right; white-space: nowrap; font-weight: 600" :title="formatExactDecimal(r.amount, r.currency)">{{ formatChargeMoney(r.amount, r.currency) }}</td>
              <td style="white-space: nowrap">
                <span class="badge" :class="r.status === 'credited' ? 'badge-ok' : 'badge-warn'">{{ r.status === 'credited' ? tr('已入账') : r.status === 'skipped' ? tr('已跳过') : r.status }}</span>
              </td>
              <td style="font-size: 12px" :title="r.reason || ''">{{ r.status === 'skipped' ? formatReferralSkipReason(r.reason) : '—' }}</td>
              <td class="num" style="white-space: nowrap">{{ fmtTime(r.createTime) }}</td>
            </tr>
            <tr v-if="!referralRecords.items.length && !referralRecordsLoading">
              <td colspan="8" class="empty-state">{{ tr('暂无邀请返佣记录。') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="referralPage" v-model:page-size="referralPageSize" :total="referralRecords.total" />
    </div>
  </div>

  <!-- 12. Daily Check-in Bonus Policy Tab (finance) -->
  <div v-else-if="tab === 'checkinPolicy' && canManageFinance">
    <form class="card" @submit.prevent="saveCheckinPolicy">
      <div class="card-header">
        <div>
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <CalendarCheck2 :size="15" style="color: var(--accent)" />
            <span>{{ tr('个人钱包每日签到赠金策略') }}</span>
          </h2>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">
            {{ tr('按部署时区自然日防重，赠金直接入账至用户同币种个人预付钱包并写入') }} <code class="mono">checkin_bonus</code> {{ tr('流水；可配合 Turnstile 防刷。') }}
          </div>
        </div>
        <button class="btn btn-sm btn-primary" type="submit" :disabled="checkinPolicySaving || checkinPolicyLoading">
          <Save :size="13" />
          <span>{{ checkinPolicySaving ? tr('保存中…') : tr('保存签到策略') }}</span>
        </button>
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 14px; max-width: 760px">
        <label class="switch-row-inline">
          <span><strong>{{ tr('启用每日签到送赠金') }}</strong>{{ tr('（关闭后门户将禁止新的签到领取，历史签到记录保留）') }}</span>
          <input v-model="checkinPolicyForm.enabled" type="checkbox" class="switch" />
        </label>
        <div class="form-grid checkin-fields">
          <div class="field">
            <label>{{ tr('赠金币种 (ISO 3 位)') }}</label>
            <select v-model="checkinPolicyForm.currency" class="select">
              <option v-for="c in SUPPORTED_PAYMENT_CURRENCIES" :key="c" :value="c">{{ c }}</option>
            </select>
          </div>
          <div class="field">
            <label>{{ tr('单日下限 (minAmount)') }}</label>
            <input v-model="checkinPolicyForm.minAmount" class="input num" type="text" inputmode="decimal" :placeholder="tr('如 1.00')" required />
          </div>
          <div class="field">
            <label>{{ tr('单日上限 (maxAmount)') }}</label>
            <input v-model="checkinPolicyForm.maxAmount" class="input num" type="text" inputmode="decimal" :placeholder="tr('与下限相同即固定赠金')" required />
          </div>
        </div>
        <div class="alert alert-info" style="margin: 0">
          {{ tr('当下限等于上限时每日固定发放该金额；下限小于上限时在闭区间内按币种最小单位随机抽取。JPY / KRW / VND 仅支持整数金额，其他币种最多 2 位小数。') }}
        </div>
        <p v-if="checkinPolicyError" class="alert alert-danger" style="margin: 0">{{ checkinPolicyError }}</p>
      </div>
    </form>
  </div>
</template>

<style scoped>
@media (min-width: 961px) {
  .checkin-fields { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
</style>
