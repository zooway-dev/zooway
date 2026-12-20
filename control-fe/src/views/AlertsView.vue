<script setup>
import { locale, tr } from '../i18n/index.js'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import {
  AlertTriangle,
  BellRing,
  CheckCircle2,
  Edit3,
  Plus,
  Send,
  ShieldAlert,
  SlidersHorizontal,
  Webhook,
  X,
  XCircle,
} from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { alertContext } from '../utils/routeContext.js'
import PaginationBar from '../components/PaginationBar.vue'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'

const emit = defineEmits(['toast', 'navigate'])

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
const channelDialog = ref(null)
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
  feishu: { get label() { return tr('飞书机器人') }, cls: 'badge-info' },
  wecom: { get label() { return tr('企业微信') }, cls: 'badge-ok' },
  dingtalk: { get label() { return tr('钉钉机器人') }, cls: 'badge-warn' },
  webhook: { get label() { return tr('通用 Webhook') }, cls: '' },
}

const enabledChannelsCount = computed(() => channels.value.filter(c => c.enabled).length)
const enabledRulesCount = computed(() => rules.value.filter(r => r.enabled).length)
const totalTriggers24h = computed(() => rules.value.reduce((s, r) => s + Number(r.triggered24h || 0), 0))
const dangerRulesCount = computed(() => rules.value.filter(r => r.enabled && r.severity === 'danger').length)

const pagedHistory = computed(() => {
  const start = (histPage.value - 1) * histSize.value
  return history.value.slice(start, start + histSize.value)
})

// The picker and selection chips never receive the webhook URL.
const channelOptions = computed(() => channels.value.map(({ id, name, enabled }) => ({
  id, name: enabled ? name : name + ' · ' + tr('已停用'),
})))
const channelNames = computed(() => new Map(channelOptions.value.map(item => [item.id, item.name])))

function deliveryBadge(delivery) {
  const d = String(delivery || '').toLowerCase()
  if (d === 'delivered' || d === 'ok' || d === 'sent') return { cls: 'badge-ok', label: tr('已送达'), kind: 'ok' }
  if (d === 'failed' || d === 'error') return { cls: 'badge-danger', label: tr('投递失败'), kind: 'fail' }
  if (d === 'suppressed' || d === 'muted' || d === 'silenced') return { cls: 'badge-warn', label: tr('已抑制'), kind: 'warn' }
  return { cls: '', label: delivery || tr('未知'), kind: 'warn' }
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
  if (!canManage.value || savingChannel.value || (fromRule && ruleModal.channelIds.length >= channelLimit)) return
  addingToRule.value = fromRule
  Object.assign(channelModal, existing || { id: '', name: '', kind: 'feishu', target: '', enabled: !fromRule })
  channelDialog.value?.showModal()
}

function closeChannel() {
  if (savingChannel.value) return
  channelModal.target = ''
  addingToRule.value = false
  channelDialog.value?.close()
}

async function saveChannel() {
  if (!canManage.value || savingChannel.value) return
  if (!channelModal.name.trim() || !channelModal.target.trim()) {
    emit('toast', tr('请填写渠道名称与 Webhook 地址'), 'warn')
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
    if (addingToRule.value && id && !ruleModal.channelIds.includes(id)) ruleModal.channelIds.push(id)
    if (!id) emit('toast', tr('保存响应缺少渠道 ID，请核对通知渠道列表。'), 'warn')
    else emit('toast', tr('通知渠道已保存'))
  } catch (e) {
    emit('toast', tr('保存失败：{0}', e.message), 'danger')
    return
  } finally {
    savingChannel.value = false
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
  ruleModal.id = rule.id
  ruleModal.name = rule.name || rule.id
  ruleModal.metric = rule.metric || ''
  ruleModal.severity = rule.severity || 'warn'
  ruleModal.threshold = rule.threshold || ''
  ruleModal.limit = rule.limit != null ? String(rule.limit) : ''
  ruleModal.secondaryLimit = rule.secondaryLimit != null ? String(rule.secondaryLimit) : ''
  ruleModal.hasSecondaryLimit = rule.id === 'rule-netty' || rule.secondaryLimit != null
  ruleModal.channelIds = [...(rule.channelIds || [])]
  ruleModal.enabled = Boolean(rule.enabled)
  ruleDialog.value?.showModal()
}

function selectChannels(ids) {
  if (ids.length > channelLimit) {
    emit('toast', tr('每条规则最多绑定 {0} 个通知渠道。', channelLimit), 'warn')
    return
  }
  ruleModal.channelIds = ids
}

async function saveRuleModal() {
  if (!canManage.value || addingToRule.value) return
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
  try {
    await controlApi.updateAlertRule(payload)
    ruleDialog.value?.close()
    await load()
    emit('toast', tr('规则「{0}」已更新', ruleModal.name))
  } catch (e) {
    emit('toast', tr('更新规则失败：{0}', e.message), 'danger')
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
watch([() => adminSession.mode, () => adminSession.userId, canManage], () => {
  channelModal.target = ''
  addingToRule.value = false
  channelDialog.value?.close()
  ruleDialog.value?.close()
  load()
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ tr('告警规则与通知渠道') }}</h1>
        <p>
          {{ tr('串联 KA 余额跑道、模型负毛利倒挂、5xx 飙升、预扣冻结、多 Pod 日志积压与 Netty 堆外泄漏告警，自动推送至飞书、企微、钉钉或 Webhook。') }}
        </p>
      </div>
      <div style="display: flex; gap: 8px">
        <button v-if="canManage" class="btn btn-primary" type="button" @click="openChannelModal()">
          <Plus :size="14" />
          <span>{{ tr('新增通知渠道') }}</span>
        </button>
      </div>
    </div>

    <div v-if="unsupported" class="alert alert-warn" style="margin-bottom: 16px">
      <span>{{ tr('当前实时后端尚未开放') }} <code class="mono">/admin/alerts/*</code> {{ tr('告警配置接口，详见 API 差异清单。') }}</span>
    </div>

    <section class="kpi-grid" style="margin-bottom: 18px">
      <div class="kpi-card">
        <div class="kpi-label">{{ tr('活跃通知渠道') }}</div>
        <div class="kpi-value num">{{ enabledChannelsCount }} <span style="font-size: 14px; font-weight: 500; color: var(--text-muted)">/ {{ channels.length }}</span></div>
        <div class="kpi-sub">{{ tr('飞书 · 企微 · 钉钉 · Webhook') }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">{{ tr('运行中告警规则') }}</div>
        <div class="kpi-value num">{{ enabledRulesCount }} <span style="font-size: 14px; font-weight: 500; color: var(--text-muted)">/ {{ rules.length }}</span></div>
        <div class="kpi-sub">{{ tr('覆盖财务、流量与 JVM/Netty') }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">{{ tr('高危 (P0) 策略数') }}</div>
        <div class="kpi-value num" style="color: #b91c1c">{{ dangerRulesCount }}</div>
        <div class="kpi-sub">{{ tr('命中后实时强推送') }}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">{{ tr('近 24h 触发推送') }}</div>
        <div class="kpi-value num">{{ totalTriggers24h }}</div>
        <div class="kpi-sub">{{ tr('累计记录 {0} 条推送历史', history.length) }}</div>
      </div>
    </section>

    <!-- Channels Grid -->
    <section style="margin-bottom: 18px">
      <div style="display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px">
        <div style="display: flex; align-items: center; gap: 7px; font-size: 14px; font-weight: 650">
          <Webhook :size="15" />
          <span>{{ tr('通知渠道配置') }}</span>
        </div>
        <span style="font-size: 12px; color: var(--text-muted)">{{ tr('Webhook 密钥均在服务端加密存储并脱敏展示') }}</span>
      </div>

      <div v-if="channels.length" class="ch-grid">
        <article v-for="ch in channels" :key="ch.id" class="card ch-card">
          <div style="display: flex; align-items: flex-start; justify-content: space-between; gap: 8px">
            <div>
              <div style="display: flex; align-items: center; gap: 7px; flex-wrap: wrap">
                <span style="font-weight: 650; font-size: 14px; color: var(--text)">{{ ch.name }}</span>
                <span class="badge" :class="kindMeta[ch.kind]?.cls || ''">{{ kindMeta[ch.kind]?.label || ch.kind }}</span>
              </div>
              <div class="mono" style="font-size: 11.5px; color: var(--text-muted); margin-top: 6px; word-break: break-all">{{ ch.target }}</div>
            </div>
            <span class="badge" :class="ch.enabled ? 'badge-ok' : ''">{{ ch.enabled ? tr('已启用') : tr('已停用') }}</span>
          </div>

          <div class="ch-foot">
            <span style="font-size: 11.5px; color: var(--text-muted)">
              {{ tr('最近推送：{0}', ch.lastSentAt ? fmtTime(ch.lastSentAt) : tr('尚未发送')) }}
            </span>
            <div v-if="canManage" style="display: flex; gap: 6px">
              <button class="btn btn-sm" type="button" @click="openChannelModal(ch)">
                <Edit3 :size="12" />
                <span>{{ tr('编辑') }}</span>
              </button>
              <button class="btn btn-sm" type="button" :disabled="testingId === ch.id" @click="testChannel(ch)">
                <Send :size="12" />
                <span>{{ testingId === ch.id ? tr('发送中…') : tr('测试发送') }}</span>
              </button>
            </div>
          </div>
        </article>
      </div>
      <div v-else class="card empty-state" style="padding: 28px 18px">
        <div style="font-size: 13px">{{ tr('尚未配置飞书 / 企微 / 钉钉 / Webhook 通知渠道，点击右上角「新增通知渠道」即可接入。') }}</div>
      </div>
    </section>

    <!-- Rules Table -->
    <section class="card" style="margin-bottom: 18px; overflow: hidden">
      <div style="padding: 14px 18px; border-bottom: 1px solid var(--border-subtle); display: flex; align-items: center; justify-content: space-between">
        <div style="display: flex; align-items: center; gap: 7px; font-weight: 650; font-size: 14px">
          <ShieldAlert :size="15" />
          <span>{{ tr('告警规则矩阵') }}</span>
        </div>
        <span style="font-size: 12px; color: var(--text-muted)">{{ tr('每分钟由 Control 定时巡检评估') }}</span>
      </div>
      <div class="table-wrap">
        <table class="data-table alerts-rules-table">
          <thead>
            <tr>
              <th>{{ tr('规则名称') }}</th>
              <th>{{ tr('级别') }}</th>
              <th>{{ tr('指标表达式与阈值') }}</th>
              <th>{{ tr('推送渠道') }}</th>
              <th style="text-align: right">{{ tr('近 24h 触发') }}</th>
              <th>{{ tr('状态') }}</th>
              <th v-if="canManage" style="text-align: right">{{ tr('操作') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in rules" :key="r.id">
              <td style="font-weight: 600">{{ r.name }}</td>
              <td>
                <span class="badge" :class="r.severity === 'danger' ? 'badge-danger' : 'badge-warn'">
                  {{ r.severity === 'danger' ? tr('高危 P0') : tr('预警 P1') }}
                </span>
              </td>
              <td>
                <div class="mono alert-metric-ell" :title="r.metric">{{ r.metric }}</div>
                <div style="font-size: 11.5px; color: var(--text-muted); white-space: nowrap">
                  {{ tr('阈值：{0}', r.threshold) }}
                </div>
              </td>
              <td>
                <div style="display: flex; gap: 4px; flex-wrap: wrap">
                  <span v-for="id in r.channelIds" :key="id" :title="id" class="badge">{{ channelNames.get(id) || id }}</span>
                  <span v-if="!r.channelIds?.length" class="sub">{{ tr('未绑定') }}</span>
                </div>
              </td>
              <td class="num" style="text-align: right; font-weight: 600; white-space: nowrap">{{ tr('{0} 次', r.triggered24h ?? 0) }}</td>
              <td style="white-space: nowrap">
                <span class="badge" :class="r.enabled ? 'badge-ok' : ''">{{ r.enabled ? tr('运行中') : tr('已静音') }}</span>
              </td>
              <td v-if="canManage" style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" style="margin-right: 4px" @click="openRuleModal(r)">
                  <SlidersHorizontal :size="12" />
                  <span>{{ tr('编辑') }}</span>
                </button>
                <button class="btn btn-sm" type="button" @click="toggleRule(r)">
                  {{ r.enabled ? tr('静音') : tr('启用') }}
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>

    <!-- Delivery History -->
    <section class="card" style="overflow: hidden">
      <div style="padding: 14px 18px; border-bottom: 1px solid var(--border-subtle); display: flex; align-items: center; gap: 7px; font-weight: 650; font-size: 14px">
        <BellRing :size="15" />
        <span>{{ tr('近期告警推送流水') }}</span>
      </div>
      <div class="table-wrap">
        <table class="data-table alerts-rules-table">
          <thead>
            <tr>
              <th>{{ tr('时间') }}</th>
              <th>{{ tr('规则') }}</th>
              <th>{{ tr('级别') }}</th>
              <th>{{ tr('目标渠道') }}</th>
              <th>{{ tr('推送摘要') }}</th>
              <th>{{ tr('投递状态') }}</th>
              <th style="text-align: right">{{ tr('快速处置') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="h in pagedHistory" :key="h.id">
              <td class="num" style="white-space: nowrap">{{ fmtTime(h.time) }}</td>
              <td style="font-weight: 600">{{ h.ruleName }}</td>
              <td>
                <span class="badge" :class="h.severity === 'danger' ? 'badge-danger' : h.severity === 'warn' ? 'badge-warn' : 'badge-info'">
                  {{ h.severity === 'danger' ? tr('高危') : h.severity === 'warn' ? tr('预警') : tr('测试') }}
                </span>
              </td>
              <td>{{ h.channelName }}</td>
              <td style="max-width: 380px">{{ h.summary }}</td>
              <td style="white-space: nowrap">
                <span class="badge" :class="deliveryBadge(h.delivery).cls" style="display: inline-flex; align-items: center; gap: 4px">
                  <CheckCircle2 v-if="deliveryBadge(h.delivery).kind === 'ok'" :size="11" />
                  <XCircle v-else-if="deliveryBadge(h.delivery).kind === 'fail'" :size="11" />
                  <AlertTriangle v-else :size="11" />
                  <span>{{ deliveryBadge(h.delivery).label }}</span>
                </span>
              </td>
              <td style="text-align: right; white-space: nowrap">
                <button v-if="alertContext(h).requestId" class="btn btn-sm" type="button" @click="emit('navigate', 'observability', alertContext(h))">{{ tr('查看请求') }}</button>
                <button class="btn btn-sm" type="button" :title="tr('携带告警上下文，无明确时间范围时查看告警前一小时')" @click="emit('navigate', resolveAlertAction(h).route, alertContext(h))">
                  {{ resolveAlertAction(h).label }}
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="histPage" v-model:page-size="histSize" :total="history.length" />
    </section>

    <!-- Add/Edit Channel Modal -->
    <dialog ref="channelDialog" class="modal" @click.self="closeChannel" @cancel.prevent="closeChannel">
      <form class="modal-inner" @submit.prevent="saveChannel">
        <div class="modal-header">
          <h3>{{ channelModal.id ? tr('编辑通知渠道') : tr('新增通知渠道') }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" :disabled="savingChannel" @click="closeChannel"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="field">
            <label for="ch-name">{{ tr('渠道名称') }}</label>
            <input id="ch-name" v-model="channelModal.name" class="input" :placeholder="tr('如：飞书 · 网关核心值班群')" required />
          </div>
          <div class="field">
            <label for="ch-kind">{{ tr('通道类型') }}</label>
            <select id="ch-kind" v-model="channelModal.kind" class="select">
              <option value="feishu">{{ tr('飞书自定义机器人 (Feishu)') }}</option>
              <option value="wecom">{{ tr('企业微信群机器人 (WeCom)') }}</option>
              <option value="dingtalk">{{ tr('钉钉群机器人 (DingTalk)') }}</option>
              <option value="webhook">{{ tr('通用 JSON Webhook') }}</option>
            </select>
          </div>
          <div class="field">
            <label for="ch-url">Webhook URL</label>
            <input id="ch-url" v-model="channelModal.target" class="input mono" placeholder="https://open.feishu.cn/open-apis/bot/v2/hook/..." required />
          </div>
          <p v-if="addingToRule" class="sub">{{ tr('渠道将独立保存并保持停用，返回后自动勾选。取消编辑规则不会删除渠道。') }}</p>
          <div v-else class="field">
            <label>{{ tr('启用状态') }}</label>
            <div class="tabs" style="margin: 0; width: fit-content">
              <button type="button" class="tab-btn" :class="{ active: channelModal.enabled }" @click="channelModal.enabled = true">{{ tr('保存并启用') }}</button>
              <button type="button" class="tab-btn" :class="{ active: !channelModal.enabled }" @click="channelModal.enabled = false">{{ tr('暂存停用') }}</button>
            </div>
            <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 4px">
              {{ channelModal.enabled ? tr('开启后，告警规则触发时会向该 Webhook 推送通知。') : tr('暂不接收真实告警推送；可先保存后在列表点击「测试推送」验证连通性，再手动开启。') }}
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" :disabled="savingChannel" @click="closeChannel">{{ tr('取消') }}</button>
          <button class="btn btn-primary" type="submit" :disabled="!canManage || savingChannel">{{ savingChannel ? tr('保存中…') : channelModal.enabled ? tr('保存并启用') : tr('保存（暂不启用）') }}</button>
        </div>
      </form>
    </dialog>

    <!-- Edit Alert Rule Modal -->
    <dialog ref="ruleDialog" class="modal" @click.self="ruleDialog?.close()">
      <form class="modal-inner" @submit.prevent="saveRuleModal">
        <div class="modal-header">
          <div>
            <h3>{{ tr('编辑告警规则 · {0}', ruleModal.name) }}</h3>
            <div class="mono" style="font-size: 12px; color: var(--text-muted)">{{ ruleModal.id }} · {{ ruleModal.metric }}</div>
          </div>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" :aria-label="tr('关闭')" @click="ruleDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field">
              <label>{{ tr('级别') }}</label>
              <select v-model="ruleModal.severity" class="select">
                <option value="danger">{{ tr('高危 P0') }}</option>
                <option value="warn">{{ tr('预警 P1') }}</option>
              </select>
            </div>
            <div class="field">
              <label>{{ tr('主阈值') }}</label>
              <input v-model="ruleModal.limit" class="input num" type="text" inputmode="decimal" :placeholder="tr('例如 3 或 5.0')" />
            </div>
            <div v-if="ruleModal.hasSecondaryLimit" class="field">
              <label>{{ tr('副阈值') }}</label>
              <input v-model="ruleModal.secondaryLimit" class="input num" type="text" inputmode="decimal" :placeholder="tr('例如 EventLoop 排队阈值')" />
            </div>
            <div class="field">
              <label>{{ tr('阈值描述') }}</label>
              <input v-model="ruleModal.threshold" class="input" :placeholder="tr('规则展示用阈值说明')" />
            </div>
          </div>
          <div class="field">
            <label>{{ tr('推送渠道') }}</label>
            <div class="rule-channel-row">
              <CatalogPicker :model-value="ruleModal.channelIds" :items="channelOptions" :label="tr('推送渠道')"
                @update:model-value="selectChannels" />
              <button v-if="canManage" class="btn" type="button" :disabled="ruleModal.channelIds.length >= channelLimit"
                @click="openChannelModal(null, true)"><Plus :size="14" />{{ tr('新增通知渠道') }}</button>
            </div>
            <div class="rule-channel-row">
              <button v-for="id in ruleModal.channelIds" :key="id" class="badge badge-remove channel-chip" type="button"
                :title="id" :aria-label="tr('移除 {0}', channelNames.get(id) || id)"
                @click="ruleModal.channelIds = ruleModal.channelIds.filter(item => item !== id)">
                {{ channelNames.get(id) || id }} <X :size="12" />
              </button>
              <span v-if="!channels.length" class="sub">{{ tr('请先新增至少一个通知渠道') }}</span>
            </div>
          </div>
          <label style="display: inline-flex; align-items: center; gap: 8px; font-size: 13px; cursor: pointer">
            <input v-model="ruleModal.enabled" type="checkbox" />
            <span>{{ tr('启用该告警规则') }}</span>
          </label>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="ruleDialog?.close()">{{ tr('取消') }}</button>
          <button class="btn btn-primary" type="submit" :disabled="!canManage || addingToRule">{{ tr('保存规则') }}</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.rule-channel-row { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.rule-channel-row .catalog-picker { flex: 1 1 160px; }
.channel-chip { max-width: 100%; white-space: normal; overflow-wrap: anywhere; text-align: left; }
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
.alerts-rules-table th,
.alerts-rules-table td {
  padding: 9px 10px;
}
.alert-metric-ell {
  font-size: 11.5px;
  max-width: 195px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
