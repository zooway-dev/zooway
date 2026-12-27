<script setup>
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { locale, tr } from '../i18n/index.js'
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import {
  AlertTriangle,
  BellRing,
  CheckCircle2,
  Edit3,
  Plus,
  RefreshCw,
  Send,
  ShieldAlert,
  Pencil,
  Webhook,
  X,
  XCircle,
} from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { alertContext } from '../utils/routeContext.js'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import ContextTip from '../../../common-fe/src/components/ContextTip.vue'
import { ElAlert, ElButton, ElCheckbox, ElInput, ElOption, ElSegmented, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({
  initialFilter: { type: Object, default: () => ({}) },
})
const emit = defineEmits(['toast', 'navigate'])
function normalizeAlertTab(tab) {
  return ['history', 'rules', 'channels'].includes(tab) ? tab : 'history'
}
const alertViewTab = ref(normalizeAlertTab(props.initialFilter?.tab))
watch(() => props.initialFilter?.tab, tab => {
  alertViewTab.value = normalizeAlertTab(tab)
})
const ruleSeverityFilter = ref('')
const historySeverityFilter = ref('')
const historyWindow = ref('24h')
const historyWindowOptions = computed(() => [
  { value: '24h', label: tr('近 24 小时') },
  { value: '7d', label: tr('近 7 天') },
  { value: 'all', label: tr('全部') },
])
const severityFilterOptions = computed(() => [
  { value: '', label: tr('全部') },
  { value: 'danger', label: tr('高危 P0') },
  { value: 'warn', label: tr('预警 P1') },
])
const historySeverityOptions = computed(() => [
  { value: '', label: tr('全部') },
  { value: 'danger', label: tr('高危') },
  { value: 'warn', label: tr('预警') },
])
const severityOptions = computed(() => [
  { value: 'danger', label: tr('高危 P0') },
  { value: 'warn', label: tr('预警 P1') },
])
const channelEnableOptions = computed(() => [
  { value: true, label: tr('启用') },
  { value: false, label: tr('停用') },
])
const filteredRules = computed(() => ruleSeverityFilter.value
  ? rules.value.filter(r => r.severity === ruleSeverityFilter.value)
  : rules.value)
function withinWindow(timeStr, windowKey) {
  if (windowKey === 'all') return true
  const ts = Date.parse(timeStr)
  if (!Number.isFinite(ts)) return true
  const ms = windowKey === '24h' ? 24 * 3600_000 : 7 * 24 * 3600_000
  return Date.now() - ts <= ms
}
const recent24hHistory = computed(() => history.value.filter(h => withinWindow(h.time, '24h')))
const filteredHistory = computed(() => history.value.filter(h =>
  withinWindow(h.time, historyWindow.value)
  && (!historySeverityFilter.value || h.severity === historySeverityFilter.value),
))
watch([historySeverityFilter, historyWindow], () => { histPage.value = 1 })

function ruleExplain(ruleId, ruleObj = null) {
  const known = {
    'rule-runway': tr('按近 7 日平均消耗估算，预付大客户可用余额预计不足设定天数时触发，提醒提前续费避免断流。'),
    'rule-margin': tr('某公开模型的实际对客收入低于上游采购成本（出现负毛利）时触发，提示及时核对合同净价或备站成本。'),
    'rule-5xx': tr('单个上游线路或全站近 5 分钟 HTTP 5xx 服务端错误率超过阈值时触发，用于及时发现上游故障。'),
    'rule-hold': tr('请求发起时预扣冻结的额度超过设定分钟仍未结算或释放时触发，排查卡死请求或异步任务。'),
    'rule-report': tr('网关节点本地落盘的账务日志长时间未能回传至 Control 时触发，排查网络或服务负载。'),
    'rule-netty': tr('网关节点堆外直接内存占用过高或事件队列排队过多时触发，防范延迟飙升或内存溢出。'),
  }
  if (known[ruleId]) return known[ruleId]
  const r = ruleObj || ruleById.value.get(ruleId)
  if (r?.metric || r?.threshold) return tr('监控指标：{0}（阈值：{1}）', r.metric || '—', r.threshold || '—')
  return ''
}

function muteTooltip(enabled) {
  return enabled
    ? tr('静音后将暂停该规则的定时巡检与通知推送，不影响已触发记录；随时可重新启用。')
    : tr('重新启用后将恢复每分钟定时巡检，并在命中阈值时推送通知。')
}

function resolveAlertAction({ ruleId }) {
  if (ruleId === 'rule-netty' || ruleId === 'rule-report') {
    return { route: 'cluster', label: tr('查节点监控') }
  }
  if (ruleId === 'rule-margin') {
    return { route: 'cost', label: tr('查成本/调价') }
  }
  if (ruleId === 'rule-runway' || ruleId === 'rule-hold') {
    return { route: 'billing', label: tr('查账务/冻结') }
  }
  if (ruleId?.startsWith('rule-provider-')) {
    return { route: 'catalog', label: tr('查渠道健康') }
  }
  return { route: 'analytics', label: tr('查流量分析') }
}

const loading = ref(false)
const unsupported = ref(false)
const channels = ref([])
const rules = ref([])
const history = ref([])
const testingId = ref('')
const histPage = ref(1)
const histSize = ref(10)
const editingRule = ref(false)
const addChannel = ref(null)
const channelName = ref(null)
const editorNotice = ref('')
const savingRule = ref(false)
const ruleDialog = ref(null)
const canManage = computed(() => hasPerm('operations'))
const addingToRule = ref(false)
const savingChannel = ref(false)
const channelLimit = 32

const channelModal = reactive({
  id: '',
  name: '',
  kind: 'feishu',
  target: '',
  enabled: true,
})

const ruleModal = reactive({
  id: '',
  name: '',
  metric: '',
  severity: 'warn',
  threshold: '',
  limit: '',
  secondaryLimit: '',
  hasSecondaryLimit: false,
  channelIds: [],
  enabled: true,
})

const kindMeta = {
  feishu: { get label() { return tr('飞书机器人') }, tagType: 'primary' },
  wecom: { get label() { return tr('企业微信') }, tagType: 'success' },
  dingtalk: { get label() { return tr('钉钉机器人') }, tagType: 'warning' },
  webhook: { get label() { return tr('通用 Webhook') }, tagType: 'info' },
}

const enabledRulesCount = computed(() => rules.value.filter(r => r.enabled).length)
const totalTriggers24h = computed(() => rules.value.reduce((s, r) => s + Number(r.triggered24h || 0), 0))
const dangerRulesCount = computed(() => rules.value.filter(r => r.enabled && r.severity === 'danger').length)
const dangerHistoryCount = computed(() => recent24hHistory.value.filter(h => h.severity === 'danger').length)
const failedDeliveryCount = computed(() => recent24hHistory.value.filter(h => deliveryBadge(h.delivery).kind === 'fail').length)
const ruleById = computed(() => new Map(rules.value.map(r => [r.id, r])))

const pagedHistory = computed(() => {
  const start = (histPage.value - 1) * histSize.value
  return filteredHistory.value.slice(start, start + histSize.value)
})

const pageMeta = computed(() => {
  if (alertViewTab.value === 'rules') {
    return {
      title: tr('告警规则'),
      subtitle: tr('管理巡检指标、告警级别、触发阈值与推送渠道绑定；每分钟由 Control 定时巡检评估。'),
    }
  }
  if (alertViewTab.value === 'channels') {
    return {
      title: tr('通知渠道'),
      subtitle: tr('配置飞书、企业微信、钉钉或通用 Webhook 推送通道；Webhook 密钥均在服务端加密存储并脱敏展示。'),
    }
  }
  return {
    title: tr('告警监控'),
    subtitle: tr('按触发时间倒序展示已触发并推送的历史告警记录，供值班排障与快速定位；如需调整阈值或绑定渠道，请前往「告警规则」。'),
  }
})

// The picker and selection chips never receive the webhook URL.
const channelOptions = computed(() => channels.value.map(({ id, name, enabled }) => ({
  id, name: enabled ? name : name + ' · ' + tr('已停用'),
})))
const channelNames = computed(() => new Map(channelOptions.value.map(item => [item.id, item.name])))

function deliveryBadge(delivery) {
  const d = String(delivery || '').toLowerCase()
  if (d === 'delivered' || d === 'ok' || d === 'sent') return { tagType: 'success', label: tr('已送达'), kind: 'ok' }
  if (d === 'failed' || d === 'error') return { tagType: 'danger', label: tr('投递失败'), kind: 'fail' }
  if (d === 'suppressed' || d === 'muted' || d === 'silenced') return { tagType: 'warning', label: tr('已抑制'), kind: 'warn' }
  return { tagType: 'info', label: delivery || tr('未知'), kind: 'warn' }
}

let revision = 0
async function load() {
  const current = ++revision
  loading.value = true
  try {
    const res = await controlApi.getAlertsData()
    if (current !== revision) return
    unsupported.value = !res.supported
    channels.value = res.channels || []
    rules.value = res.rules || []
    history.value = res.history || []
  } catch (e) {
    if (current === revision) emit('toast', tr('加载告警配置失败：{0}', e.message), 'danger')
  } finally {
    if (current === revision) loading.value = false
  }
}

function openChannelModal(existing = null, fromRule = false) {
  if (!canManage.value || savingChannel.value || savingRule.value || addingToRule.value ||
      (fromRule && (!editingRule.value || ruleModal.channelIds.length >= channelLimit))) return
  editingRule.value = addingToRule.value = fromRule
  editorNotice.value = ''
  Object.assign(channelModal, existing || { id: '', name: '', kind: 'feishu', target: '', enabled: !fromRule })
  if (!fromRule) ruleDialog.value?.showModal()
  nextTick(() => channelName.value?.focus())
}

function closeChannel() {
  if (savingChannel.value || savingRule.value) return
  channelModal.target = ''
  if (addingToRule.value) {
    addingToRule.value = false
    nextTick(() => addChannel.value?.$el?.focus())
  } else ruleDialog.value?.close()
}

let editorRevision = 0
function clearEditor() {
  editorRevision++
  channelModal.target = ''
  editingRule.value = addingToRule.value = false
  editorNotice.value = ''
  savingChannel.value = savingRule.value = false
}

async function saveChannel() {
  if (!canManage.value || savingChannel.value || (editingRule.value && !addingToRule.value)) return
  const current = editorRevision
  if (!channelModal.name.trim() || !channelModal.target.trim()) {
    editorNotice.value = tr('请填写渠道名称与 Webhook 地址')
    return
  }
  savingChannel.value = true
  try {
    const { id } = await controlApi.saveAlertChannel({
      id: channelModal.id || undefined,
      name: channelModal.name.trim(),
      kind: channelModal.kind,
      target: channelModal.target.trim(),
      enabled: !addingToRule.value && channelModal.enabled,
    })
    if (current !== editorRevision) return
    if (addingToRule.value && id && !ruleModal.channelIds.includes(id) && ruleModal.channelIds.length < channelLimit) ruleModal.channelIds.push(id)
    editorNotice.value = id ? '' : tr('保存响应缺少渠道 ID，请核对通知渠道列表。')
    if (!id) emit('toast', editorNotice.value, 'warn')
    else emit('toast', tr('通知渠道已保存'))
  } catch (e) {
    if (current === editorRevision) editorNotice.value = tr('保存失败：{0}', e.message)
    return
  } finally {
    if (current === editorRevision) savingChannel.value = false
  }
  closeChannel()
  await load()
}

async function testChannel(ch) {
  testingId.value = ch.id
  try {
    await controlApi.testAlertChannel(ch.id)
    await load()
    emit('toast', tr('已向「{0}」发送测试通知', ch.name))
  } catch (e) {
    emit('toast', tr('测试推送失败：{0}', e.message), 'danger')
  } finally {
    testingId.value = ''
  }
}

function openRuleModal(rule) {
  if (!canManage.value || savingChannel.value || savingRule.value) return
  editingRule.value = true
  ruleModal.id = rule.id
  ruleModal.name = rule.name || rule.id
  ruleModal.metric = rule.metric || ''
  ruleModal.severity = rule.severity || 'warn'
  ruleModal.threshold = rule.threshold || ''
  ruleModal.limit = rule.limit != null ? String(rule.limit) : ''
  ruleModal.hasSecondaryLimit = rule.id === 'rule-netty'
  ruleModal.secondaryLimit = ruleModal.hasSecondaryLimit && rule.secondaryLimit != null && Number(rule.secondaryLimit) >= 0
    ? String(rule.secondaryLimit) : ''
  ruleModal.channelIds = [...(rule.channelIds || [])]
  ruleModal.enabled = Boolean(rule.enabled)
  ruleDialog.value?.showModal()
}

function selectChannels(ids) {
  if (addingToRule.value || savingRule.value) return
  if (ids.length > channelLimit) {
    emit('toast', tr('每条规则最多绑定 {0} 个通知渠道。', channelLimit), 'warn')
    return
  }
  ruleModal.channelIds = ids
}

async function saveRuleModal() {
  if (!canManage.value || !editingRule.value || addingToRule.value || savingRule.value) return
  const current = editorRevision
  const existing = rules.value.find(r => r.id === ruleModal.id) || {}
  const payload = {
    ...existing,
    id: ruleModal.id,
    severity: ruleModal.severity,
    enabled: ruleModal.enabled,
    channelIds: [...ruleModal.channelIds],
  }
  if (String(ruleModal.limit).trim() !== '') {
    const n = Number(ruleModal.limit)
    payload.limit = Number.isFinite(n) ? n : ruleModal.limit.trim()
  }
  if (ruleModal.hasSecondaryLimit && String(ruleModal.secondaryLimit).trim() !== '') {
    const n2 = Number(ruleModal.secondaryLimit)
    payload.secondaryLimit = Number.isFinite(n2) ? n2 : ruleModal.secondaryLimit.trim()
  }
  if (ruleModal.threshold.trim()) payload.threshold = ruleModal.threshold.trim()
  savingRule.value = true
  try {
    await controlApi.updateAlertRule(payload)
    if (current !== editorRevision) return
    ruleDialog.value?.close()
    emit('toast', tr('规则「{0}」已更新', ruleModal.name))
    await load()
  } catch (e) {
    if (current === editorRevision) editorNotice.value = tr('更新规则失败：{0}', e.message)
  } finally {
    if (current === editorRevision) savingRule.value = false
  }
}

async function toggleRule(rule) {
  try {
    await controlApi.updateAlertRule({ ...rule, enabled: !rule.enabled })
    await load()
    emit('toast', tr('{0} 已{1}', rule.name, rule.enabled ? tr('停用') : tr('启用')))
  } catch (e) {
    emit('toast', tr('更新规则失败：{0}', e.message), 'danger')
  }
}

onMounted(load)
watch(locale, load)
watch([() => adminSession.mode, () => adminSession.userId, () => adminSession.signedIn, canManage], () => {
  clearEditor()
  ruleDialog.value?.close()
  if (adminSession.signedIn) load()
}, { flush: 'sync' })
onBeforeUnmount(() => { revision++; clearEditor() })
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ pageMeta.title }}</h1>
        <p>{{ pageMeta.subtitle }}</p>
      </div>
      <div style="display: flex; gap: 8px">
        <ElButton v-if="alertViewTab === 'history'" :loading="loading" @click="load">
          <RefreshCw :size="14" />
          <span>{{ tr('刷新') }}</span>
        </ElButton>
        <ElButton v-else-if="alertViewTab === 'channels' && canManage" type="primary" @click="openChannelModal()">
          <Plus :size="14" />
          <span>{{ tr('新增通知渠道') }}</span>
        </ElButton>
      </div>
    </div>

    <ElAlert v-if="unsupported" type="warning" :closable="false" show-icon style="margin-bottom: 16px">
      <span>{{ tr('当前实时后端尚未开放') }} <code class="mono">/admin/alerts/*</code> {{ tr('告警配置接口，详见 API 差异清单。') }}</span>
    </ElAlert>

    <!-- Monitoring Feed (Default: #/alerts) -->
    <template v-if="alertViewTab === 'history'">
      <section class="kpi-grid" style="margin-bottom: 18px">
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('近 24h 触发推送') }}</div>
          <div class="kpi-value num">{{ totalTriggers24h }}</div>
          <div class="kpi-sub">{{ tr('近 24 小时记录 {0} 条', recent24hHistory.length) }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('近 24h 高危告警') }}</div>
          <div class="kpi-value num" :style="{ color: dangerHistoryCount ? '#b91c1c' : 'var(--text)' }">{{ dangerHistoryCount }}</div>
          <div class="kpi-sub">{{ tr('需优先核查处置') }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('近 24h 投递失败') }}</div>
          <div class="kpi-value num" :style="{ color: failedDeliveryCount ? '#b91c1c' : 'var(--text)' }">{{ failedDeliveryCount }}</div>
          <div class="kpi-sub">{{ tr('通知触达异常') }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('运行中告警规则') }}</div>
          <div class="kpi-value num">{{ enabledRulesCount }} <span style="font-size: 14px; font-weight: 500; color: var(--text-muted)">/ {{ rules.length }}</span></div>
          <div class="kpi-sub">{{ tr('含 {0} 条高危 P0 策略', dangerRulesCount) }}</div>
        </div>
      </section>

      <section class="card" style="overflow: hidden">
        <div class="section-head-bar">
          <div class="section-head-left">
            <div class="section-head-title">
              <BellRing :size="15" />
              <span>{{ historyWindow === '24h' ? tr('近 24 小时告警记录') : historyWindow === '7d' ? tr('近 7 天告警记录') : tr('全部告警记录') }}</span>
            </div>
            <ElSegmented v-model="historyWindow" size="small" :options="historyWindowOptions" :aria-label="tr('时间窗口')" />
            <ElSegmented v-model="historySeverityFilter" size="small" :options="historySeverityOptions" :aria-label="tr('级别')" />
          </div>
          <span class="section-head-note">{{ tr('按触发时间倒序展示已触发并推送的告警') }}</span>
        </div>
        <div class="table-wrap">
          <ElTable :data="pagedHistory" class="alerts-history-table" style="width: 100%" :empty-text="tr('所选时间窗口内暂无告警触发记录')">
            <ElTableColumn :label="tr('时间')" width="155">
              <template #default="{ row: h }">
                <span class="num" style="white-space: nowrap">{{ fmtTime(h.time) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('规则')" min-width="195">
              <template #default="{ row: h }">
                <span class="rule-name-cell">
                  <span style="font-weight: 600">{{ h.ruleName }}</span>
                  <ContextTip v-if="ruleExplain(h.ruleId)" :title="h.ruleName" :summary="ruleExplain(h.ruleId)" :width="320" />
                </span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('级别')" width="86">
              <template #default="{ row: h }">
                <ElTag :type="h.severity === 'danger' ? 'danger' : h.severity === 'warn' ? 'warning' : 'primary'" effect="light" size="small">
                  {{ h.severity === 'danger' ? tr('高危') : h.severity === 'warn' ? tr('预警') : tr('测试') }}
                </ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('目标渠道')" min-width="150" prop="channelName" />
            <ElTableColumn :label="tr('推送摘要')" min-width="250" prop="summary" />
            <ElTableColumn :label="tr('投递状态')" width="108">
              <template #default="{ row: h }">
                <ElTag :type="deliveryBadge(h.delivery).tagType" effect="light" size="small">
                  <span class="tag-inline">
                    <CheckCircle2 v-if="deliveryBadge(h.delivery).kind === 'ok'" :size="11" />
                    <XCircle v-else-if="deliveryBadge(h.delivery).kind === 'fail'" :size="11" />
                    <AlertTriangle v-else :size="11" />
                    <span>{{ deliveryBadge(h.delivery).label }}</span>
                  </span>
                </ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')" width="220">
              <template #default="{ row: h }">
                <div class="alert-row-actions">
                  <ElButton v-if="alertContext(h).requestId" size="small" @click="emit('navigate', 'observability', alertContext(h))">{{ tr('查看请求') }}</ElButton>
                  <ElTooltip :content="tr('携带告警上下文，无明确时间范围时查看告警前一小时')">
                    <ElButton size="small" @click="emit('navigate', resolveAlertAction(h).route, alertContext(h))">
                      {{ resolveAlertAction(h).label }}
                    </ElButton>
                  </ElTooltip>
                  <ElTooltip
                    v-if="canManage && ruleById.get(h.ruleId)"
                    :content="muteTooltip(ruleById.get(h.ruleId).enabled)"
                  >
                    <ElButton
                      size="small"
                      @click="toggleRule(ruleById.get(h.ruleId))"
                    >
                      {{ ruleById.get(h.ruleId).enabled ? tr('静音规则') : tr('恢复规则') }}
                    </ElButton>
                  </ElTooltip>
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
        <PaginationBar v-model:page="histPage" v-model:page-size="histSize" :total="filteredHistory.length" />
      </section>
    </template>

    <!-- Rules Management (#/alerts?tab=rules) -->
    <section v-else-if="alertViewTab === 'rules'" class="card" style="overflow: hidden">
      <div class="section-head-bar">
        <div class="section-head-left">
          <div class="section-head-title">
            <ShieldAlert :size="15" />
            <span>{{ tr('告警规则矩阵') }}</span>
          </div>
          <ElSegmented v-model="ruleSeverityFilter" size="small" :options="severityFilterOptions" :aria-label="tr('级别')" />
        </div>
        <span class="section-head-note">{{ tr('每分钟由 Control 定时巡检评估') }}</span>
      </div>
      <div class="table-wrap">
        <ElTable :data="filteredRules" class="alerts-rules-table" style="width: 100%" :empty-text="tr('暂无告警规则')">
          <ElTableColumn :label="tr('规则名称')" min-width="210">
            <template #default="{ row: r }">
              <span class="rule-name-cell">
                <span style="font-weight: 600">{{ r.name }}</span>
                <ContextTip v-if="ruleExplain(r.id, r)" :title="r.name" :summary="ruleExplain(r.id, r)" :width="320" />
              </span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('级别')" width="96">
            <template #default="{ row: r }">
              <ElTag :type="r.severity === 'danger' ? 'danger' : 'warning'" effect="light" size="small">
                {{ r.severity === 'danger' ? tr('高危 P0') : tr('预警 P1') }}
              </ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('指标表达式与阈值')" min-width="215">
            <template #default="{ row: r }">
              <div class="mono alert-metric">{{ r.metric }}</div>
              <div class="sub alert-metric">
                {{ tr('阈值：{0}', r.threshold) }}
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('推送渠道')" min-width="180">
            <template #default="{ row: r }">
              <div style="display: flex; gap: 4px; flex-wrap: wrap">
                <ElTooltip v-for="id in r.channelIds" :key="id" :content="id" :disabled="!id">
                  <ElTag type="info" effect="light" size="small">{{ channelNames.get(id) || id }}</ElTag>
                </ElTooltip>
                <span v-if="!r.channelIds?.length" class="sub">{{ tr('未绑定') }}</span>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('近 24h 触发')" width="110">
            <template #default="{ row: r }">
              <span class="num" style="font-weight: 600; white-space: nowrap">{{ tr('{0} 次', r.triggered24h ?? 0) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('状态')" width="92">
            <template #default="{ row: r }">
              <ElTag :type="r.enabled ? 'success' : 'info'" effect="light" size="small">{{ r.enabled ? tr('运行中') : tr('已静音') }}</ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn v-if="canManage" :label="tr('操作')" width="165">
            <template #default="{ row: r }">
              <div class="alert-row-actions">
                <ElButton size="small" @click="openRuleModal(r)">
                  <Pencil :size="12" />
                  <span>{{ tr('编辑') }}</span>
                </ElButton>
                <ElTooltip :content="muteTooltip(r.enabled)">
                  <ElButton size="small" @click="toggleRule(r)">
                    {{ r.enabled ? tr('静音') : tr('启用') }}
                  </ElButton>
                </ElTooltip>
              </div>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
    </section>

    <!-- Notification Channels (#/alerts?tab=channels, under System Settings) -->
    <section v-else style="margin-bottom: 18px">
      <div v-if="channels.length" class="ch-grid">
        <article v-for="ch in channels" :key="ch.id" class="card ch-card">
          <div style="display: flex; align-items: flex-start; justify-content: space-between; gap: 8px">
            <div>
              <div style="display: flex; align-items: center; gap: 7px; flex-wrap: wrap">
                <span style="font-weight: 650; font-size: 14px; color: var(--text)">{{ ch.name }}</span>
                <ElTag :type="kindMeta[ch.kind]?.tagType || 'info'" effect="light" size="small">{{ kindMeta[ch.kind]?.label || ch.kind }}</ElTag>
              </div>
              <div class="mono" style="font-size: 11.5px; color: var(--text-muted); margin-top: 6px; word-break: break-all">{{ ch.target }}</div>
            </div>
            <ElTag :type="ch.enabled ? 'success' : 'info'" effect="light" size="small">{{ ch.enabled ? tr('已启用') : tr('已停用') }}</ElTag>
          </div>

          <div class="ch-foot">
            <span style="font-size: 11.5px; color: var(--text-muted)">
              {{ tr('最近推送：{0}', ch.lastSentAt ? fmtTime(ch.lastSentAt) : tr('尚未发送')) }}
            </span>
            <div v-if="canManage" class="alert-row-actions">
              <ElButton size="small" @click="openChannelModal(ch)">
                <Edit3 :size="12" />
                <span>{{ tr('编辑') }}</span>
              </ElButton>
              <ElButton size="small" :disabled="testingId === ch.id" @click="testChannel(ch)">
                <Send :size="12" />
                <span>{{ testingId === ch.id ? tr('发送中…') : tr('测试发送') }}</span>
              </ElButton>
            </div>
          </div>
        </article>
      </div>
      <div v-else class="card empty-state" style="padding: 28px 18px">
        <div style="font-size: 13px">{{ tr('尚未配置飞书 / 企微 / 钉钉 / Webhook 通知渠道，点击右上角「新增通知渠道」即可接入。') }}</div>
        <ElButton v-if="canManage" type="primary" size="small" style="margin-top: 12px" @click="openChannelModal()">
          <Plus :size="14" />
          <span>{{ tr('新增通知渠道') }}</span>
        </ElButton>
      </div>
    </section>

    <EditorDialog ref="ruleDialog" class="modal" aria-labelledby="alert-editor-title"
      @cancel="closeChannel" @close="clearEditor">
      <div class="modal-inner">
        <div class="modal-header">
          <div>
            <h3 id="alert-editor-title">{{ editingRule ? tr('编辑告警规则 · {0}', ruleModal.name) :
              channelModal.id ? tr('编辑通知渠道') : tr('新增通知渠道') }}</h3>
            <div v-if="editingRule" class="mono sub">{{ ruleModal.id }} · {{ ruleModal.metric }}</div>
          </div>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :disabled="savingChannel || savingRule"
            :aria-label="addingToRule ? tr('取消新增渠道') : tr('关闭')" @click="closeChannel"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <form v-if="editingRule" id="edit-alert-rule" class="alert-fields" @submit.prevent="saveRuleModal">
            <div class="form-grid">
              <div class="field">
                <label>{{ tr('级别') }}</label>
                <ElSegmented v-model="ruleModal.severity" :options="severityOptions" :aria-label="tr('级别')" />
              </div>
              <div class="field">
                <label>{{ tr('主阈值') }}</label>
                <ElInput v-model="ruleModal.limit" class="num" type="text" inputmode="decimal" :placeholder="tr('例如 3 或 5.0')" />
              </div>
              <div v-if="ruleModal.hasSecondaryLimit" class="field">
                <label>{{ tr('副阈值') }}</label>
                <ElInput v-model="ruleModal.secondaryLimit" class="num" type="text" inputmode="decimal" :placeholder="tr('例如 EventLoop 排队阈值')" />
              </div>
              <div class="field">
                <label>{{ tr('阈值描述') }}</label>
                <ElInput v-model="ruleModal.threshold" :placeholder="tr('规则展示用阈值说明')" />
              </div>
              <div class="field form-wide">
                <label>{{ tr('推送渠道') }}</label>
                <div class="rule-channel-row">
                  <CatalogPicker :model-value="ruleModal.channelIds" :items="channelOptions" :label="tr('推送渠道')"
                    :disabled="addingToRule || savingRule" @update:model-value="selectChannels" />
                  <ElButton v-if="canManage" ref="addChannel" class="btn" :aria-expanded="addingToRule" aria-controls="edit-alert-channel"
                    :disabled="addingToRule || savingRule || ruleModal.channelIds.length >= channelLimit"
                    @click="openChannelModal(null, true)"><Plus :size="14" />{{ tr('新增通知渠道') }}</ElButton>
                </div>
                <div class="rule-channel-row">
                  <ElTooltip v-for="id in ruleModal.channelIds" :key="id" :content="id" :disabled="!id">
                    <button class="channel-chip" type="button"
                      :disabled="addingToRule || savingRule" :aria-label="tr('移除 {0}', channelNames.get(id) || id)"
                      @click="ruleModal.channelIds = ruleModal.channelIds.filter(item => item !== id)">
                      <ElTag type="info" effect="light" size="small" class="channel-chip-tag">
                        <span class="tag-inline">{{ channelNames.get(id) || id }} <X :size="12" /></span>
                      </ElTag>
                    </button>
                  </ElTooltip>
                  <span v-if="!channels.length" class="sub">{{ tr('请先新增至少一个通知渠道') }}</span>
                </div>
              </div>
            </div>
            <ElCheckbox v-model="ruleModal.enabled">{{ tr('启用该告警规则') }}</ElCheckbox>
          </form>
          <form v-if="!editingRule || addingToRule" id="edit-alert-channel" class="form-stack" :class="{ 'linked-channel': addingToRule }"
            @submit.prevent="saveChannel">
            <template v-if="addingToRule">
              <strong>{{ tr('新增通知渠道') }}</strong>
              <p class="sub">{{ tr('渠道将独立保存并保持停用，返回后自动勾选。取消编辑规则不会删除渠道。') }}</p>
            </template>
            <div class="field">
              <label for="ch-name">{{ tr('渠道名称') }}</label>
              <ElInput ref="channelName" id="ch-name" v-model="channelModal.name" :placeholder="tr('如：飞书 · 网关核心值班群')" required />
            </div>
            <div class="field">
              <label for="ch-kind">{{ tr('通道类型') }}</label>
              <ElSelect
                id="ch-kind"
                v-model="channelModal.kind"
                :teleported="false"
                popper-class="zw-select-popper"
                :aria-label="tr('通道类型')"
              >
                <ElOption value="feishu" :label="tr('飞书自定义机器人 (Feishu)')" />
                <ElOption value="wecom" :label="tr('企业微信群机器人 (WeCom)')" />
                <ElOption value="dingtalk" :label="tr('钉钉群机器人 (DingTalk)')" />
                <ElOption value="webhook" :label="tr('通用 JSON Webhook')" />
              </ElSelect>
            </div>
            <div class="field">
              <label for="ch-url">Webhook URL</label>
              <ElInput id="ch-url" v-model="channelModal.target" class="mono" :placeholder="tr('如：{0}', 'https://open.feishu.cn/open-apis/bot/v2/hook/...')" required />
            </div>
            <div v-if="!addingToRule" class="field">
              <label>{{ tr('启用状态') }}</label>
              <ElSegmented v-model="channelModal.enabled" :options="channelEnableOptions" :aria-label="tr('启用状态')" />
              <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 4px">
                {{ channelModal.enabled ? tr('开启后，告警规则触发时会向该 Webhook 推送通知。') : tr('暂不接收真实告警推送；可先保存后在列表点击「测试推送」验证连通性，再手动开启。') }}
              </div>
            </div>
          </form>
          <ElAlert v-if="editorNotice" type="warning" :closable="false" show-icon role="alert">{{ editorNotice }}</ElAlert>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" :disabled="savingChannel || savingRule" @click="closeChannel">
            {{ addingToRule ? tr('取消新增渠道') : tr('取消') }}
          </ElButton>
          <ElButton v-if="editingRule && !addingToRule" class="btn btn-primary" native-type="submit" form="edit-alert-rule"
            :disabled="!canManage || savingRule">{{ savingRule ? tr('保存中…') : tr('保存规则') }}</ElButton>
          <ElButton v-else class="btn btn-primary" native-type="submit" form="edit-alert-channel" :disabled="!canManage || savingChannel">
            {{ savingChannel ? tr('保存中…') : channelModal.enabled ? tr('保存并启用') : tr('保存（暂不启用）') }}
          </ElButton>
        </div>
      </div>
    </EditorDialog>
  </div>
</template>

<style scoped>
.alert-fields { display: flex; flex-direction: column; gap: 14px; }
.linked-channel { padding: 14px; border-radius: 10px; background: var(--surface-subtle); border: 1px solid var(--border-subtle); }
.linked-channel .sub { margin: 0; }
.modal-footer { flex-wrap: wrap; }
.rule-channel-row { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.rule-channel-row .catalog-picker { flex: 1 1 160px; }
@media (min-width: 721px) {
  .alert-fields .el-segmented { width: 100%; }
  /* Use the same control track as severity and description, even with an add button. */
  .rule-channel-row:has(> .catalog-picker) {
    display: grid;
    grid-template-columns: subgrid;
    column-gap: 18px;
  }
  .rule-channel-row .catalog-picker { min-width: 0; width: 100%; }
  .rule-channel-row > .btn { grid-column: 2 / -1; justify-self: start; }
}
.channel-chip {
  padding: 0;
  border: 0;
  background: transparent;
  cursor: pointer;
  border-radius: 999px;
  max-width: 100%;
  text-align: left;
  color: var(--text-secondary);
  transition: color var(--dur-fast) var(--ease-apple);
}
.channel-chip:disabled { cursor: not-allowed; opacity: 0.6; }
.channel-chip:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
.channel-chip:enabled:hover { color: var(--danger); }
.channel-chip:enabled:hover :deep(.el-tag) {
  background: var(--danger-soft);
  color: var(--danger);
  border-color: rgba(198, 40, 40, 0.18);
}
.channel-chip-tag { max-width: 100%; height: auto; min-height: 22px; white-space: normal; overflow-wrap: anywhere; }
.tag-inline { display: inline-flex; align-items: center; gap: 4px; }
.channel-chip svg { flex-shrink: 0; }
.ch-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px;
}
.ch-card {
  padding: 15px 16px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  gap: 12px;
}
.ch-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 10px;
  border-top: 1px solid var(--border-subtle);
  flex-wrap: wrap;
}
@media (max-width: 900px) {
  .ch-grid { grid-template-columns: 1fr; }
}
.section-head-bar {
  padding: 14px 18px;
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.section-head-left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.section-head-title {
  display: flex;
  align-items: center;
  gap: 7px;
  font-weight: 650;
  font-size: 14px;
}
.section-head-note {
  font-size: 12px;
  color: var(--text-muted);
}
.alert-row-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: nowrap;
}
.alert-row-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}
.rule-name-cell {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
}
.alert-metric {
  font-size: 11.5px;
  white-space: normal;
  word-break: normal;
  overflow-wrap: anywhere;
  text-wrap: pretty;
}
</style>
