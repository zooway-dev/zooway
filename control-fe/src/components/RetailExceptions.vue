<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { tr } from '../i18n/index.js'
import { adminSession, controlApi, fmtTime } from '../api/client.js'
import { contextRange, routeHash } from '../utils/routeContext.js'
import { formatChargeMoney, formatExactDecimal, formatRechargeChannel, formatRechargeStatus, resolveTimeRange } from '../utils/format.js'
import { retailIssues, reviewTarget } from '../utils/retailReview.js'
import { ElAlert, ElButton, ElSegmented, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['navigate'])
const initial = props.initialFilter
const issue = ref(retailIssues.includes(initial.retailIssue) ? initial.retailIssue : 'uncredited')
const range = ref(contextRange(initial, '24h', adminSession.timeZone))
const initialPage = Number(initial.issuePage)
const page = ref(Number.isInteger(initialPage) && initialPage > 0 && initialPage <= 2147483647 ? initialPage : 1)
const size = 5
const records = ref(null)
const error = ref('')
const loading = ref(false)
const choices = computed(() => [
  { value: 'uncredited', label: tr('未到账订单') },
  { value: 'failedCall', label: tr('充值后调用失败') },
  { value: 'loss', label: tr('渠道亏损') },
])
const note = computed(() => {
  if (issue.value === 'uncredited') return tr('按下单时间查未匹配充值流水的个人订单。待支付不代表已扣款，请先核对商户账单。')
  if (issue.value === 'failedCall') return tr('按请求时间查正式充值后，同一用户在该模型上的最后一次调用明确未交付的记录。')
  return tr('按请求时间和币种汇总个人订单。采购按每次尝试归属，对客收入只计入交付线路。')
})
let revision = 0
async function load() {
  const current = ++revision
  const { from, to } = resolveTimeRange(range.value, { timeZone: adminSession.timeZone })
  records.value = null
  error.value = ''
  loading.value = true
  try {
    const data = await controlApi.retailIssues({ issue: issue.value, from, to, page: page.value, size })
    if (current !== revision) return
    if (page.value > 1 && !data.items.length) {
      page.value = Math.max(1, Math.ceil(data.total / size))
      return
    }
    records.value = { ...data, from, to }
  } catch (e) {
    if (current === revision) error.value = e.message || tr('加载失败')
  } finally {
    if (current === revision) loading.value = false
  }
}

function inspect(row) {
  if (!records.value) return
  const { from, to } = records.value
  // Browser Back restores the exact interval that produced this row, even for a moving preset.
  const origin = { from, to, retailIssue: issue.value, issuePage: String(page.value) }
  window.history.replaceState(window.history.state, '', routeHash('dashboard', origin))
  emit('navigate', 'billing', reviewTarget(issue.value, row, origin))
}

watch([issue, range], () => { page.value = 1 })
watch([issue, range, page], load, { immediate: true })
onBeforeUnmount(() => { revision++ })
defineExpose({ load })
</script>

<template>
  <section class="card u-mt-5 retail-issues">
    <div class="card-header u-wrap u-gap-3">
      <h2>{{ tr('经营异常') }}</h2>
      <div class="u-actions-group">
        <ElSegmented v-model="issue" :options="choices" :aria-label="tr('经营异常')" />
        <TimeRangePicker v-model="range" :presets="['24h', '7d', '30d', 'today', 'yesterday']"
          :time-zone="adminSession.timeZone" :max-days="31" align="right" />
      </div>
    </div>
    <div class="u-inset-header">
      <ElAlert v-if="error" type="error" :closable="false" show-icon>{{ error }}</ElAlert>
      <ElAlert v-else type="info" :closable="false" show-icon>{{ note }}</ElAlert>
    </div>
    <div v-if="records?.items.length" class="table-wrap">
      <ElTable :key="issue" :data="records.items" class="zw-table" table-layout="auto">
        <ElTableColumn v-if="issue === 'uncredited'" :label="tr('订单号')">
          <template #default="{ row }"><span class="mono">{{ row.orderId }}</span></template>
        </ElTableColumn>
        <ElTableColumn v-else prop="publicModel" :label="tr('模型')" />
        <ElTableColumn v-if="issue === 'loss'" prop="endpointId" :label="tr('采购渠道')" />
        <ElTableColumn v-else :label="tr('支付渠道')">
          <template #default="{ row }">{{ formatRechargeChannel(row.channel) }}</template>
        </ElTableColumn>
        <ElTableColumn v-if="issue === 'uncredited'" :label="tr('订单状态')">
          <template #default="{ row }">
            <ElTag type="info" size="small">{{ row.status === 'paid' ? tr('已支付，待核入账') : formatRechargeStatus(row.status) }}</ElTag>
          </template>
        </ElTableColumn>
        <ElTableColumn v-if="issue !== 'loss'" :label="issue === 'uncredited' ? tr('下单时间') : tr('到账时间')">
          <template #default="{ row }">{{ fmtTime(row.createTime || row.creditedAt) }}</template>
        </ElTableColumn>
        <ElTableColumn v-if="issue === 'failedCall'" :label="tr('调用时间')">
          <template #default="{ row }">{{ fmtTime(row.acceptedAt) }}</template>
        </ElTableColumn>
        <ElTableColumn v-else :label="issue === 'loss' ? tr('亏损金额') : tr('订单金额')">
          <template #default="{ row }">
            <ElTooltip :content="formatExactDecimal(row.loss ?? row.amount, row.currency)">
              <span class="num">{{ formatChargeMoney(row.loss ?? row.amount, row.currency) }}</span>
            </ElTooltip>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('操作')">
          <template #default="{ row }">
            <ElButton link type="primary" @click="inspect(row)">
              {{ issue === 'uncredited' ? tr('核对订单') : issue === 'failedCall' ? tr('核对失败请求') : tr('查看相关账单') }}
            </ElButton>
          </template>
        </ElTableColumn>
      </ElTable>
    </div>
    <div v-else-if="!error" class="sub u-inset-header" role="status">
      {{ loading ? tr('加载中…') : tr('所选时段内暂无匹配记录。') }}
    </div>
    <PaginationBar v-if="records?.total > size" v-model:page="page" compact :page-size="size" :total="records.total" />
  </section>
</template>
