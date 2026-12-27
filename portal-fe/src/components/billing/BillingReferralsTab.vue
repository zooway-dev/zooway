<script setup>
import { ElButton, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../../../common-fe/src/utils/ui.js'
import { tr } from '../../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Copy, Link2, RefreshCw, Share2, Users } from 'lucide-vue-next'
import PaginationBar from '../../../../common-fe/src/components/PaginationBar.vue'
import { formatInt, formatTime, portalApi } from '../../api/client.js'
import { formatChargeMoney, formatExactDecimal, formatReferralSkipReason, formatSummaryMoney } from '../../utils/format.js'

const props = defineProps({
  active: Boolean,
})
const emit = defineEmits(['toast', 'copy'])

const referralData = ref(null)
const referralLoading = ref(false)
const refPage = ref(1)
const refPageSize = ref(50)

const inviteShareUrl = computed(() => {
  const code = referralData.value?.inviteCode
  if (!code || typeof window === 'undefined') return ''
  return `${window.location.origin}${window.location.pathname}?ref=${encodeURIComponent(code)}#/models`
})

let revision = 0
async function loadReferrals() {
  const version = ++revision
  referralLoading.value = true
  try {
    const data = await portalApi.getReferralCenter({ page: refPage.value, size: refPageSize.value })
    if (version === revision) referralData.value = data
  } catch (e) {
    if (version !== revision) return
    referralData.value = null
    if (e.status !== 404) emit('toast', e.message || tr('加载邀请返佣数据失败'), 'danger')
  } finally {
    if (version === revision) referralLoading.value = false
  }
}

onMounted(() => { if (props.active) loadReferrals() })
onBeforeUnmount(() => { revision++ })
watch([() => props.active, refPage, refPageSize], () => {
  if (props.active) loadReferrals()
  else {
    revision++
    referralLoading.value = false
  }
})
</script>

<template>
  <template v-if="active">
    <div class="kpi-grid-3" style="margin-bottom: 16px">
      <div class="kpi-card">
        <div class="kpi-label">
          <span style="display: inline-flex; align-items: center; gap: 5px"><Share2 :size="14" :stroke-width="1.8" /><span>{{ tr('我的专属邀请码') }}</span></span>
        </div>
        <ElTooltip :content="referralData?.inviteCode || ''"><div class="kpi-value mono invite-code-val">{{ referralData?.inviteCode || '—' }}</div></ElTooltip>
        <div style="display: flex; gap: 6px; flex-wrap: wrap; margin-top: 8px">
          <ElButton class="btn btn-sm" :disabled="!referralData?.inviteCode"
            @click="emit('copy', referralData.inviteCode, tr('邀请码'))">
            <Copy :size="12" />
            <span>{{ tr('复制邀请码') }}</span>
          </ElButton>
          <ElButton class="btn btn-sm btn-primary" :disabled="!inviteShareUrl"
            @click="emit('copy', inviteShareUrl, tr('邀请链接'))">
            <Link2 :size="12" />
            <span>{{ tr('复制邀请链接') }}</span>
          </ElButton>
        </div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">
          <span style="display: inline-flex; align-items: center; gap: 5px"><Users :size="14" :stroke-width="1.8" /><span>{{ tr('累计邀请人数') }}</span></span>
        </div>
        <div class="kpi-value num">{{ formatInt(referralData?.invitedCount ?? 0) }}</div>
        <div class="kpi-sub">{{ tr('好友通过邀请链接用邮箱或社交账号注册后，系统会自动关联邀请关系。') }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label"><span>{{ tr('分币种累计返佣') }}</span></div>
        <div v-if="(referralData?.creditedByCurrency || []).length" class="ref-currency-list">
          <div v-for="item in referralData.creditedByCurrency" :key="item.currency" class="ref-currency-chip">
            <ElTag size="small" type="primary">{{ item.currency }}</ElTag>
            <ElTooltip :content="formatExactDecimal(item.amount, item.currency)"><strong class="num">{{ formatSummaryMoney(item.amount, item.currency) }}</strong></ElTooltip>
          </div>
        </div>
        <div v-else class="kpi-value num" style="font-size: 20px; color: var(--text-muted)">{{ tr('暂无返佣') }}</div>
        <div class="kpi-sub">{{ tr('返佣自动入账至已登记的同币种个人预付钱包') }}</div>
      </div>
    </div>

    <div class="card">
      <div class="card-header">
        <div>
          <h2>{{ tr('邀请返佣明细') }}</h2>
          <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ tr('展示被邀请好友充值触发的返佣入账与跳过记录。') }}</div>
        </div>
        <ElButton class="btn btn-sm" :disabled="referralLoading" @click="loadReferrals">
          <RefreshCw :size="13" :class="{ spin: referralLoading }" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>
      <div class="table-wrap">
        <ElTable class="zw-table ref-table" table-layout="auto" :data="referralData?.records?.items || []" :row-key="r => `${r.orderId}-${r.createTime}`">
          <ElTableColumn :label="tr('来源订单号')">
            <template #default="{ row: r }"><div class="mono"><ElTooltip :content="r.orderId"><span class="id-ellipsis order-id-ell">{{ r.orderId }}</span></ElTooltip></div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('被邀请人 ID')">
            <template #default="{ row: r }"><div class="mono"><ElTooltip :content="r.inviteeId"><span class="id-ellipsis team-id-ell">{{ r.inviteeId }}</span></ElTooltip></div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('入账团队')">
            <template #default="{ row: r }"><div class="mono"><ElTooltip :content="r.teamId"><span class="id-ellipsis team-id-ell">{{ r.teamId }}</span></ElTooltip></div></template>
          </ElTableColumn>
          <ElTableColumn :label="tr('返佣金额')">
            <template #default="{ row: r }">
              <ElTooltip :content="formatExactDecimal(r.amount, r.currency)">
                <div class="num" style="white-space: nowrap; font-weight: 600">
                  {{ formatChargeMoney(r.amount, r.currency) }}
                </div>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('状态')">
            <template #default="{ row: r }">
              <div style="white-space: nowrap">
                <ElTag size="small" :type="r.status === 'credited' ? 'success' : 'warning'">
                  {{ r.status === 'credited' ? tr('已入账') : r.status === 'skipped' ? tr('已跳过') : r.status }}
                </ElTag>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('说明 / 跳过原因')">
            <template #default="{ row: r }">
              <div style="font-size: 12.5px">
                <ElTooltip v-if="r.status === 'skipped'" :content="r.reason"><span>{{ formatReferralSkipReason(r.reason) }}</span></ElTooltip>
                <span v-else style="color: var(--text-muted)">{{ tr('已自动计入个人预付钱包') }}</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('时间')">
            <template #default="{ row: r }"><div class="num" style="white-space: nowrap">{{ formatTime(r.createTime) }}</div></template>
          </ElTableColumn>
          <template #empty><span v-if="!referralLoading">{{ tr('暂无邀请返佣明细，分享上方邀请链接给好友即可开始获得返佣。') }}</span></template>
        </ElTable>
      </div>
      <PaginationBar v-model:page="refPage" v-model:page-size="refPageSize" :total="referralData?.records?.total || 0" />
    </div>
  </template>
</template>

<style scoped>
.kpi-card { min-width: 0; overflow-wrap: anywhere; }
.id-ellipsis {
  display: block;
  max-width: 200px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  text-align: left;
}
.order-id-ell { max-width: 150px; }
.team-id-ell { max-width: 128px; }
.invite-code-val {
  font-size: 14.5px;
  line-height: 1.45;
  letter-spacing: 0.02em;
  white-space: normal;
  overflow-wrap: anywhere;
  word-break: break-all;
}
.ref-currency-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin: 8px 0 4px;
}
.ref-currency-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border-radius: 8px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: 14px;
}
</style>
