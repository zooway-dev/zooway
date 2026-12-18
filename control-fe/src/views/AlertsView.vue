<script setup>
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
import { adminSession, controlApi, fmtTime } from '../api/client.js'
import { alertContext } from '../utils/routeContext.js'
import PaginationBar from '../components/PaginationBar.vue'

const emit = defineEmits(['toast', 'navigate'])

function resolveAlertAction(h) {
  const txt = `${h.ruleName || ''} ${h.summary || ''}`.toLowerCase()
  if (txt.includes('pod') || txt.includes('netty') || txt.includes('direct') || txt.includes('缓冲') || txt.includes('上报')) {
    return { route: 'cluster', label: '查节点监控' }
  }
  if (txt.includes('毛利') || txt.includes('倒挂') || txt.includes('成本')) {
    return { route: 'cost', label: '查成本/调价' }
  }
  if (txt.includes('余额') || txt.includes('跑道') || txt.includes('钱包') || txt.includes('冻结')) {
    return { route: 'billing', label: '查账务/冻结' }
  }
  if (txt.includes('渠道') || txt.includes('熔断') || txt.includes('凭据')) {
    return { route: 'catalog', label: '查渠道健康' }
  }
  return { route: 'analytics', label: '查流量分析' }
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
  feishu: { label: '飞书机器人', cls: 'badge-info' },
  wecom: { label: '企业微信', cls: 'badge-ok' },
  dingtalk: { label: '钉钉机器人', cls: 'badge-warn' },
  webhook: { label: '通用 Webhook', cls: '' },
}

const enabledChannelsCount = computed(() => channels.value.filter(c => c.enabled).length)
const enabledRulesCount = computed(() => rules.value.filter(r => r.enabled).length)
const totalTriggers24h = computed(() => rules.value.reduce((s, r) => s + Number(r.triggered24h || 0), 0))
const dangerRulesCount = computed(() => rules.value.filter(r => r.enabled && r.severity === 'danger').length)

const pagedHistory = computed(() => {
  const start = (histPage.value - 1) * histSize.value
  return history.value.slice(start, start + histSize.value)
})

function channelNames(ids) {
  return (ids || []).map(id => channels.value.find(c => c.id === id)?.name || id)
}

function deliveryBadge(delivery) {
  const d = String(delivery || '').toLowerCase()
  if (d === 'delivered' || d === 'ok' || d === 'sent') return { cls: 'badge-ok', label: '已送达', kind: 'ok' }
  if (d === 'failed' || d === 'error') return { cls: 'badge-danger', label: '投递失败', kind: 'fail' }
  if (d === 'suppressed' || d === 'muted' || d === 'silenced') return { cls: 'badge-warn', label: '已抑制', kind: 'warn' }
  return { cls: '', label: delivery || '未知', kind: 'warn' }
}

async function load() {
  loading.value = true
  try {
    const res = await controlApi.getAlertsData()
    unsupported.value = !res.supported
    channels.value = res.channels || []
    rules.value = res.rules || []
    history.value = res.history || []
  } catch (e) {
    emit('toast', `加载告警配置失败：${e.message}`, 'danger')
  } finally {
    loading.value = false
  }
}

function openChannelModal(existing = null) {
  if (existing) {
    Object.assign(channelModal, { ...existing })
  } else {
    Object.assign(channelModal, { id: '', name: '', kind: 'feishu', target: '', enabled: true })
  }
  channelDialog.value?.showModal()
}

async function saveChannel() {
  if (!channelModal.name.trim() || !channelModal.target.trim()) {
    emit('toast', '请填写渠道名称与 Webhook 地址', 'warn')
    return
  }
  try {
    await controlApi.saveAlertChannel({
      id: channelModal.id || undefined,
      name: channelModal.name.trim(),
      kind: channelModal.kind,
      target: channelModal.target.trim(),
      enabled: channelModal.enabled,
    })
    channelDialog.value?.close()
    await load()
    emit('toast', '通知渠道已保存')
  } catch (e) {
    emit('toast', `保存失败：${e.message}`, 'danger')
  }
}

async function testChannel(ch) {
  testingId.value = ch.id
  try {
    await controlApi.testAlertChannel(ch.id)
    await load()
    emit('toast', `已向「${ch.name}」发送测试通知`)
  } catch (e) {
    emit('toast', `测试推送失败：${e.message}`, 'danger')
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

function toggleRuleChannel(chId) {
  const idx = ruleModal.channelIds.indexOf(chId)
  if (idx >= 0) ruleModal.channelIds.splice(idx, 1)
  else ruleModal.channelIds.push(chId)
}

async function saveRuleModal() {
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
    emit('toast', `规则「${ruleModal.name}」已更新`)
  } catch (e) {
    emit('toast', `更新规则失败：${e.message}`, 'danger')
  }
}

async function toggleRule(rule) {
  try {
    await controlApi.updateAlertRule({ ...rule, enabled: !rule.enabled })
    await load()
    emit('toast', `${rule.name} 已${rule.enabled ? '停用' : '启用'}`)
  } catch (e) {
    emit('toast', `更新规则失败：${e.message}`, 'danger')
  }
}

onMounted(load)
watch(() => adminSession.mode, load)
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>告警规则与通知渠道</h1>
        <p>
          串联 KA 余额跑道、模型负毛利倒挂、5xx 飙升、预扣冻结、多 Pod 日志积压与 Netty 堆外泄漏告警，自动推送至飞书、企微、钉钉或 Webhook。
        </p>
      </div>
      <div style="display: flex; gap: 8px">
        <button class="btn btn-primary" type="button" @click="openChannelModal()">
          <Plus :size="14" />
          <span>新增通知渠道</span>
        </button>
      </div>
    </div>

    <div v-if="unsupported" class="alert alert-warn" style="margin-bottom: 16px">
      <span>当前实时后端尚未开放 <code class="mono">/admin/alerts/*</code> 告警配置接口，详见 API 差异清单。</span>
    </div>

    <section class="kpi-grid" style="margin-bottom: 18px">
      <div class="kpi-card">
        <div class="kpi-label">活跃通知渠道</div>
        <div class="kpi-value num">{{ enabledChannelsCount }} <span style="font-size: 14px; font-weight: 500; color: var(--text-muted)">/ {{ channels.length }}</span></div>
        <div class="kpi-sub">飞书 · 企微 · 钉钉 · Webhook</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">运行中告警规则</div>
        <div class="kpi-value num">{{ enabledRulesCount }} <span style="font-size: 14px; font-weight: 500; color: var(--text-muted)">/ {{ rules.length }}</span></div>
        <div class="kpi-sub">覆盖财务、流量与 JVM/Netty</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">高危 (P0) 策略数</div>
        <div class="kpi-value num" style="color: #b91c1c">{{ dangerRulesCount }}</div>
        <div class="kpi-sub">命中后实时强推送</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label">近 24h 触发推送</div>
        <div class="kpi-value num">{{ totalTriggers24h }}</div>
        <div class="kpi-sub">累计记录 {{ history.length }} 条推送历史</div>
      </div>
    </section>

    <!-- Channels Grid -->
    <section style="margin-bottom: 18px">
      <div style="display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px">
        <div style="display: flex; align-items: center; gap: 7px; font-size: 14px; font-weight: 650">
          <Webhook :size="15" />
          <span>通知渠道配置</span>
        </div>
        <span style="font-size: 12px; color: var(--text-muted)">Webhook 密钥均在服务端加密存储并脱敏展示</span>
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
            <span class="badge" :class="ch.enabled ? 'badge-ok' : ''">{{ ch.enabled ? '已启用' : '已停用' }}</span>
          </div>

          <div class="ch-foot">
            <span style="font-size: 11.5px; color: var(--text-muted)">
              最近推送：{{ ch.lastSentAt ? fmtTime(ch.lastSentAt) : '尚未发送' }}
            </span>
            <div style="display: flex; gap: 6px">
              <button class="btn btn-sm" type="button" @click="openChannelModal(ch)">
                <Edit3 :size="12" />
                <span>编辑</span>
              </button>
              <button class="btn btn-sm" type="button" :disabled="testingId === ch.id" @click="testChannel(ch)">
                <Send :size="12" />
                <span>{{ testingId === ch.id ? '发送中…' : '测试发送' }}</span>
              </button>
            </div>
          </div>
        </article>
      </div>
      <div v-else class="card empty-state" style="padding: 28px 18px">
        <div style="font-size: 13px">尚未配置飞书 / 企微 / 钉钉 / Webhook 通知渠道，点击右上角「新增通知渠道」即可接入。</div>
      </div>
    </section>

    <!-- Rules Table -->
    <section class="card" style="margin-bottom: 18px; overflow: hidden">
      <div style="padding: 14px 18px; border-bottom: 1px solid var(--border-subtle); display: flex; align-items: center; justify-content: space-between">
        <div style="display: flex; align-items: center; gap: 7px; font-weight: 650; font-size: 14px">
          <ShieldAlert :size="15" />
          <span>告警规则矩阵</span>
        </div>
        <span style="font-size: 12px; color: var(--text-muted)">每分钟由 Control 定时巡检评估</span>
      </div>
      <div class="table-wrap">
        <table class="data-table alerts-rules-table">
          <thead>
            <tr>
              <th>规则名称</th>
              <th>级别</th>
              <th>指标表达式与阈值</th>
              <th>推送渠道</th>
              <th style="text-align: right">近 24h 触发</th>
              <th>状态</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in rules" :key="r.id">
              <td style="font-weight: 600">{{ r.name }}</td>
              <td>
                <span class="badge" :class="r.severity === 'danger' ? 'badge-danger' : 'badge-warn'">
                  {{ r.severity === 'danger' ? '高危 P0' : '预警 P1' }}
                </span>
              </td>
              <td>
                <div class="mono alert-metric-ell" :title="r.metric">{{ r.metric }}</div>
                <div style="font-size: 11.5px; color: var(--text-muted); white-space: nowrap">
                  阈值：{{ r.threshold }}
                </div>
              </td>
              <td>
                <div style="display: flex; gap: 4px; flex-wrap: wrap">
                  <span v-for="name in channelNames(r.channelIds)" :key="name" class="badge">{{ name }}</span>
                  <span v-if="!channelNames(r.channelIds).length" class="sub">未绑定</span>
                </div>
              </td>
              <td class="num" style="text-align: right; font-weight: 600; white-space: nowrap">{{ r.triggered24h ?? 0 }} 次</td>
              <td style="white-space: nowrap">
                <span class="badge" :class="r.enabled ? 'badge-ok' : ''">{{ r.enabled ? '运行中' : '已静音' }}</span>
              </td>
              <td style="text-align: right; white-space: nowrap">
                <button class="btn btn-sm" type="button" style="margin-right: 4px" @click="openRuleModal(r)">
                  <SlidersHorizontal :size="12" />
                  <span>编辑</span>
                </button>
                <button class="btn btn-sm" type="button" @click="toggleRule(r)">
                  {{ r.enabled ? '静音' : '启用' }}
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
        <span>近期告警推送流水</span>
      </div>
      <div class="table-wrap">
        <table class="data-table alerts-rules-table">
          <thead>
            <tr>
              <th>时间</th>
              <th>规则</th>
              <th>级别</th>
              <th>目标渠道</th>
              <th>推送摘要</th>
              <th>投递状态</th>
              <th style="text-align: right">快速处置</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="h in pagedHistory" :key="h.id">
              <td class="num" style="white-space: nowrap">{{ fmtTime(h.time) }}</td>
              <td style="font-weight: 600">{{ h.ruleName }}</td>
              <td>
                <span class="badge" :class="h.severity === 'danger' ? 'badge-danger' : h.severity === 'warn' ? 'badge-warn' : 'badge-info'">
                  {{ h.severity === 'danger' ? '高危' : h.severity === 'warn' ? '预警' : '测试' }}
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
                <button v-if="alertContext(h).requestId" class="btn btn-sm" type="button" @click="emit('navigate', 'observability', alertContext(h))">查看请求</button>
                <button class="btn btn-sm" type="button" title="携带告警上下文，无明确时间范围时查看告警前一小时" @click="emit('navigate', resolveAlertAction(h).route, alertContext(h))">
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
    <dialog ref="channelDialog" class="modal" @click.self="channelDialog?.close()">
      <form class="modal-inner" @submit.prevent="saveChannel">
        <div class="modal-header">
          <h3>{{ channelModal.id ? '编辑通知渠道' : '新增通知渠道' }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="channelDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="field">
            <label for="ch-name">渠道名称</label>
            <input id="ch-name" v-model="channelModal.name" class="input" placeholder="如：飞书 · 网关核心值班群" required />
          </div>
          <div class="field">
            <label for="ch-kind">通道类型</label>
            <select id="ch-kind" v-model="channelModal.kind" class="select">
              <option value="feishu">飞书自定义机器人 (Feishu)</option>
              <option value="wecom">企业微信群机器人 (WeCom)</option>
              <option value="dingtalk">钉钉群机器人 (DingTalk)</option>
              <option value="webhook">通用 JSON Webhook</option>
            </select>
          </div>
          <div class="field">
            <label for="ch-url">Webhook URL</label>
            <input id="ch-url" v-model="channelModal.target" class="input mono" placeholder="https://open.feishu.cn/open-apis/bot/v2/hook/..." required />
          </div>
          <div class="field">
            <label>启用状态</label>
            <div class="tabs" style="margin: 0; width: fit-content">
              <button type="button" class="tab-btn" :class="{ active: channelModal.enabled }" @click="channelModal.enabled = true">保存并启用</button>
              <button type="button" class="tab-btn" :class="{ active: !channelModal.enabled }" @click="channelModal.enabled = false">暂存停用</button>
            </div>
            <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 4px">
              {{ channelModal.enabled ? '开启后，告警规则触发时会向该 Webhook 推送通知。' : '暂不接收真实告警推送；可先保存后在列表点击「测试推送」验证连通性，再手动开启。' }}
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="channelDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit">{{ channelModal.enabled ? '保存并启用' : '保存（暂不启用）' }}</button>
        </div>
      </form>
    </dialog>

    <!-- Edit Alert Rule Modal -->
    <dialog ref="ruleDialog" class="modal" @click.self="ruleDialog?.close()">
      <form class="modal-inner" @submit.prevent="saveRuleModal">
        <div class="modal-header">
          <div>
            <h3>编辑告警规则 · {{ ruleModal.name }}</h3>
            <div class="mono" style="font-size: 12px; color: var(--text-muted)">{{ ruleModal.id }} · {{ ruleModal.metric }}</div>
          </div>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="ruleDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field">
              <label>严重级别 (severity)</label>
              <select v-model="ruleModal.severity" class="select">
                <option value="danger">高危 P0 (danger)</option>
                <option value="warn">预警 P1 (warn)</option>
              </select>
            </div>
            <div class="field">
              <label>主阈值 (limit)</label>
              <input v-model="ruleModal.limit" class="input num" type="text" inputmode="decimal" placeholder="例如 3 或 5.0" />
            </div>
            <div v-if="ruleModal.hasSecondaryLimit" class="field">
              <label>副阈值 (secondaryLimit)</label>
              <input v-model="ruleModal.secondaryLimit" class="input num" type="text" inputmode="decimal" placeholder="例如 EventLoop 排队阈值" />
            </div>
            <div class="field">
              <label>阈值描述 (threshold)</label>
              <input v-model="ruleModal.threshold" class="input" placeholder="规则展示用阈值说明" />
            </div>
          </div>
          <div class="field">
            <label>绑定的推送渠道 (channelIds)</label>
            <div style="display: flex; flex-wrap: wrap; gap: 8px; padding-top: 4px">
              <label v-for="ch in channels" :key="ch.id" class="badge" style="cursor: pointer; padding: 5px 10px; display: inline-flex; align-items: center; gap: 5px">
                <input type="checkbox" :checked="ruleModal.channelIds.includes(ch.id)" @change="toggleRuleChannel(ch.id)" />
                <span>{{ ch.name }}</span>
              </label>
              <span v-if="!channels.length" style="font-size: 12px; color: var(--text-muted)">请先新增至少一个通知渠道</span>
            </div>
          </div>
          <label style="display: inline-flex; align-items: center; gap: 8px; font-size: 13px; cursor: pointer">
            <input v-model="ruleModal.enabled" type="checkbox" />
            <span>启用该告警规则</span>
          </label>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="ruleDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit">保存规则</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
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
