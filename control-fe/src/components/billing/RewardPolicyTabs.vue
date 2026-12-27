<script setup>
import { tr } from '../../i18n/index.js'
import { computed, onBeforeUnmount, reactive, ref, useId, watch } from 'vue'
import { CalendarCheck2, Save, Share2 } from 'lucide-vue-next'
import PaginationBar from '../../../../common-fe/src/components/PaginationBar.vue'
import { controlApi, fmtTime } from '../../api/client.js'
import {
  buildCheckinPolicyPayload, buildReferralPolicyPayload,
  formatChargeMoney, formatExactDecimal, formatReferralSkipReason, isUnknownSentinel,
} from '../../utils/format.js'
import { CURRENCY_OPTIONS, ElAlert, ElButton, ElCheckbox, ElInput, ElOption, ElSegmented, ElSelect, ElSwitch, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../utils/ui.js'

const props = defineProps({ tab: String, canManageFinance: Boolean })
const emit = defineEmits(['toast'])
const switchId = useId()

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
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
        <div class="switch-row-inline">
          <div style="flex: 1">
            <label :for="`${switchId}-ref-enabled`" style="cursor: pointer"><strong>{{ tr('启用邀请返佣') }}</strong></label>
            <div class="sub">{{ tr('关闭后新充值订单不再发放邀请返佣') }}</div>
          </div>
          <ElSwitch :id="`${switchId}-ref-enabled`" v-model="referralPolicyForm.enabled" :aria-label="tr('启用邀请返佣')" />
        </div>
        <div class="form-grid">
          <div class="field">
            <label>{{ tr('返佣触发模式') }}</label>
            <ElSelect
              v-model="referralPolicyForm.mode"
              :aria-label="tr('返佣触发模式')"
              popper-class="zw-select-popper"
            >
              <ElOption value="first_recharge" :label="tr('仅被邀请人首笔充值')" />
              <ElOption value="every_recharge" :label="tr('被邀请人每笔充值')" />
            </ElSelect>
          </div>
          <div class="field">
            <label>{{ tr('返佣比例') }}</label>
            <ElInput v-model="referralPolicyForm.rate" class="mono num" inputmode="decimal" :placeholder="tr('如：{0}', '0.10')" required />
            <span class="field-focus-tip">{{ tr('0 ～ 1 十进制小数，如 0.10 代表 10%') }}</span>
          </div>
          <div class="field">
            <label>{{ tr('单笔返佣上限') }}</label>
            <div style="display: flex; align-items: center; gap: 10px">
              <ElInput
                v-model="referralPolicyForm.perOrderCap"
                class="mono num"
                style="flex: 1"
                inputmode="decimal"
                :disabled="referralPolicyForm.perOrderUnlimited"
                :placeholder="referralPolicyForm.perOrderUnlimited ? tr('不限') : tr('例如 50.00')"
              />
              <ElCheckbox v-model="referralPolicyForm.perOrderUnlimited" class="inline-check" style="white-space: nowrap; flex-shrink: 0">{{ tr('不限') }}</ElCheckbox>
            </div>
          </div>
          <div class="field">
            <label>{{ tr('邀请人累计上限') }}</label>
            <div style="display: flex; align-items: center; gap: 10px">
              <ElInput
                v-model="referralPolicyForm.lifetimeCap"
                class="mono num"
                style="flex: 1"
                inputmode="decimal"
                :disabled="referralPolicyForm.lifetimeUnlimited"
                :placeholder="referralPolicyForm.lifetimeUnlimited ? tr('不限') : tr('例如 1000.00')"
              />
              <ElCheckbox v-model="referralPolicyForm.lifetimeUnlimited" class="inline-check" style="white-space: nowrap; flex-shrink: 0">{{ tr('不限') }}</ElCheckbox>
            </div>
            <span class="field-focus-tip">{{ tr('按币种分别累计') }}</span>
          </div>
        </div>
        <div class="card-form-footer">
          <ElButton class="btn btn-primary" native-type="submit" :disabled="referralSaving || referralLoading">
            <Save :size="14" /><span>{{ referralSaving ? tr('保存中…') : tr('保存返佣策略') }}</span>
          </ElButton>
        </div>
      </div>
    </form>

    <div class="card">
      <div class="card-header" style="flex-wrap: wrap; gap: 8px">
        <h2>{{ tr('邀请返佣发放与跳过明细') }}</h2>
        <div style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap">
          <ElInput v-model="referralInviterFilter" class="mono inviter-filter" style="width: 240px" :aria-label="tr('邀请人 UUID')" :placeholder="tr('邀请人 UUID')" @keydown.enter="referralPage === 1 ? loadReferralRecordsOnly() : referralPage = 1" />
          <ElButton class="btn btn-primary btn-sm" :disabled="referralRecordsLoading" @click="referralPage === 1 ? loadReferralRecordsOnly() : referralPage = 1">{{ tr('检索') }}</ElButton>
        </div>
      </div>
      <div class="table-wrap">
        <ElTable class="zw-table commerce-table" table-layout="auto" :data="referralRecords.items" :row-key="r => `${r.orderId}-${r.createTime}`"
          :empty-text="referralRecordsLoading ? tr('加载中…') : tr('暂无邀请返佣记录。')">
          <ElTableColumn :label="tr('来源订单号')">
            <template #default="{ row: r }">
              <span class="mono"><span class="id-ellipsis order-id-ell" :title="r.orderId">{{ r.orderId }}</span></span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('邀请人 ID')">
            <template #default="{ row: r }">
              <span class="mono"><span class="id-ellipsis team-id-ell" :title="r.inviterId">{{ r.inviterId }}</span></span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('被邀请人 ID')">
            <template #default="{ row: r }">
              <span class="mono"><span class="id-ellipsis team-id-ell" :title="r.inviteeId">{{ r.inviteeId }}</span></span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('入账团队')">
            <template #default="{ row: r }">
              <span class="mono"><span class="id-ellipsis team-id-ell" :title="r.teamId">{{ r.teamId }}</span></span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('返佣金额')">
            <template #default="{ row: r }">
              <ElTooltip :content="formatExactDecimal(r.amount, r.currency)">
                <span class="num" style="white-space: nowrap; font-weight: 600">{{ formatChargeMoney(r.amount, r.currency) }}</span>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('状态')">
            <template #default="{ row: r }">
              <div style="white-space: nowrap">
                <ElTag :type="r.status === 'credited' ? 'success' : 'warning'" effect="light" size="small">{{ r.status === 'credited' ? tr('已入账') : r.status === 'skipped' ? tr('已跳过') : r.status }}</ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('跳过原因')">
            <template #default="{ row: r }">
              <ElTooltip :content="r.reason || ''" :disabled="!r.reason">
                <div style="font-size: 12px">{{ r.status === 'skipped' ? formatReferralSkipReason(r.reason) : '—' }}</div>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('时间')">
            <template #default="{ row: r }">
              <span class="num" style="white-space: nowrap">{{ fmtTime(r.createTime) }}</span>
            </template>
          </ElTableColumn>
        </ElTable>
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
      </div>
      <div class="card-body" style="display: flex; flex-direction: column; gap: 14px; max-width: 920px">
        <div class="switch-row-inline">
          <div style="flex: 1">
            <label :for="`${switchId}-checkin-enabled`" style="cursor: pointer"><strong>{{ tr('启用每日签到送赠金') }}</strong></label>
            <div class="sub">{{ tr('关闭后门户将禁止新的签到领取，历史签到记录保留') }}</div>
          </div>
          <ElSwitch :id="`${switchId}-checkin-enabled`" v-model="checkinPolicyForm.enabled" :aria-label="tr('启用每日签到送赠金')" />
        </div>
        <div class="form-grid-3">
          <div class="field">
            <label>{{ tr('赠金币种') }}</label>
            <ElSegmented v-model="checkinPolicyForm.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('赠金币种')" />
          </div>
          <div class="field">
            <label>{{ tr('单日下限') }}</label>
            <ElInput v-model="checkinPolicyForm.minAmount" class="num" type="text" inputmode="decimal" :placeholder="tr('如 1.00')" required />
          </div>
          <div class="field">
            <label>{{ tr('单日上限') }}</label>
            <ElInput v-model="checkinPolicyForm.maxAmount" class="num" type="text" inputmode="decimal" :placeholder="tr('如 1.00')" required />
            <span class="field-focus-tip">{{ tr('与下限相同即固定赠金') }}</span>
          </div>
        </div>
        <ElAlert type="info" :closable="false" show-icon>
          {{ tr('当下限等于上限时每日固定发放该金额；下限小于上限时在闭区间内按币种最小单位随机抽取，最多 2 位小数。') }}
        </ElAlert>
        <ElAlert v-if="checkinPolicyError" type="error" :closable="false" show-icon role="alert">{{ checkinPolicyError }}</ElAlert>
        <div class="card-form-footer">
          <ElButton class="btn btn-primary" native-type="submit" :disabled="checkinPolicySaving || checkinPolicyLoading">
            <Save :size="14" />
            <span>{{ checkinPolicySaving ? tr('保存中…') : tr('保存签到策略') }}</span>
          </ElButton>
        </div>
      </div>
    </form>
  </div>
</template>

<style scoped>
.card-form-footer { display: flex; justify-content: flex-end; gap: 8px; padding-top: 6px; border-top: 1px solid var(--border-subtle); }
</style>
