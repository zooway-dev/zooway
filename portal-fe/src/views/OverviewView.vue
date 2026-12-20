<script setup>
import { tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  ArrowRight,
  BarChart3,
  Check,
  Copy,
  Cpu,
  KeyRound,
  RefreshCw,
  Terminal,
  TrendingUp,
  Wallet,
  Zap,
} from 'lucide-vue-next'
import { formatInt, portalApi, session } from '../api/client.js'
import {
  buildDayWindow, defaultDayRange, emptyModelReason, formatChargeMoney, formatDateInput, formatDiscountLabel,
  formatExactDecimal, formatSummaryMoney, isExactZero, isUnknownSentinel, resolveModelApiUrls,
} from '../utils/format.js'
import ClientSetupDrawer from '../components/ClientSetupDrawer.vue'
import FirstRequestTip from '../components/FirstRequestTip.vue'
import SearchPicker from '../components/SearchPicker.vue'
import { authorizedModels } from '../utils/clientSetup.js'
import { usableKeys } from '../utils/firstRequest.js'

const clientSetup = ref(null)
const props = defineProps({
  team: { type: Object, required: true },
  guide: Object,
})
const emit = defineEmits(['navigate', 'open-playground', 'toast'])

const loading = ref(false)
const wallet = ref(null)
const statement = ref(null)
const keys = ref([])
const keyError = ref(false)
const snippetTab = ref('curl')
const snippetModels = ref([])
const snippetLoading = ref(false)
const snippetError = ref(false)
const activeModel = ref('')
const snippetOptions = computed(() => snippetModels.value.map(m => ({ id: m.name, detail: m.protocols.join(' · ') })))
const snippets = [
  { id: 'curl', label: 'Chat', protocol: 'openai-chat' },
  { id: 'responses', label: 'Responses', protocol: 'openai-responses' },
  { id: 'anthropic', label: 'Messages', protocol: 'anthropic-messages' },
  { id: 'gemini', label: 'Gemini', protocol: 'google-gemini' },
  { id: 'openai', label: 'OpenAI SDK', protocol: 'openai-chat' },
]
const availableTabs = computed(() => {
  const model = snippetModels.value.find(m => m.name === activeModel.value)
  return snippets.filter(item => model?.protocols.includes(item.protocol))
})
const copied = ref(false)
const hoveredDay = ref(null)
const apiUrls = computed(() => resolveModelApiUrls(session.modelApiBase))

const teamKeys = computed(() => keys.value.filter(k => k.teamId === props.team.id))
const matchingKeys = computed(() => usableKeys(teamKeys.value, session.user?.id, props.team, activeModel.value))
function useModel() {
  if (!activeModel.value || loading.value || snippetLoading.value || snippetError.value || keyError.value) return
  if (matchingKeys.value.length === 1) {
    emit('open-playground', { publicModel: activeModel.value, keyId: matchingKeys.value[0].id })
    return
  }
  emit('navigate', 'keys', { model: activeModel.value })
}
const primaryTotal = computed(() => statement.value?.totals?.find(t => t.currency === wallet.value?.currency) || statement.value?.totals?.[0] || null)
const totalRequests = computed(() => (statement.value?.statuses || []).reduce((s, r) => s + Number(r.requests || 0), 0))
const periodAmount = computed(() => primaryTotal.value ? primaryTotal.value.exact : statement.value ? '0' : null)
const walletCurrency = computed(() => wallet.value?.currency || 'CNY')
const creditCurrency = computed(() => wallet.value?.creditCurrency || 'CNY')
const trendCurrency = computed(() => primaryTotal.value?.currency || wallet.value?.currency || 'CNY')
const trend = computed(() => (statement.value?.dailyTrend || []).filter(d => d.currency === trendCurrency.value || session.mode === 'demo'))
const topModels = computed(() => (statement.value?.topModels || []).filter(m => m.currency === trendCurrency.value || session.mode === 'demo'))
const maxTrendAmount = computed(() => Math.max(1, ...trend.value.map(d => Number(d.amount || 0))))

function trendDay(day) {
  if (!day) return '—'
  // 日期或演示数据中的月日已经是日历标签，仅时间戳需要按会话时区换日。
  if (day.length === 5 || day.length === 10) return day.slice(-5)
  const date = new Date(day)
  return Number.isFinite(date.getTime()) ? formatDateInput(date, session.timeZone || 'Asia/Shanghai').slice(-5) : '—'
}

const avgCacheHit = computed(() => {
  if (!trend.value.length) return null
  if (session.mode !== 'demo') {
    const samples = (statement.value?.dailyTrend || []).filter(
      d => d.inputTokens != null && d.cacheHitTokens != null && Number(d.inputTokens) >= 0 && Number(d.cacheHitTokens) >= 0,
    )
    const inputs = samples.reduce((sum, d) => sum + Number(d.inputTokens), 0)
    return inputs > 0 ? `${(100 * samples.reduce((sum, d) => sum + Number(d.cacheHitTokens), 0) / inputs).toFixed(1)}%` : null
  }
  const valid = trend.value.filter(d => d.cacheHitRate != null && Number(d.cacheHitRate) >= 0)
  if (!valid.length) return null
  const avg = valid.reduce((s, d) => s + Number(d.cacheHitRate || 0), 0) / valid.length
  return `${(avg * 100).toFixed(1)}%`
})

const snippetText = computed(() => {
  if (!availableTabs.value.some(item => item.id === snippetTab.value)) return ''
  const urls = apiUrls.value
  const model = JSON.stringify(activeModel.value)
  const shellModel = model.replaceAll("'", "'\\''")
  if (snippetTab.value === 'curl') {
    return `curl ${urls.chatCompletions} \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -H "X-Business-Id: support-chat" \\
  -d '{
    "model": ${shellModel},
    "stream": true,
    "stream_options": { "include_usage": true },
    "messages": [{ "role": "user", "content": "Hello!" }]
  }'`
  }
  if (snippetTab.value === 'responses') {
    return `curl ${urls.responses} \\
  -H "Authorization: Bearer $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -H "X-Business-Id: support-chat" \\
  -d '{
    "model": ${shellModel},
    "input": "Hello!",
    "stream": true
  }'`
  }
  if (snippetTab.value === 'openai') {
    return `import OpenAI from 'openai'

const client = new OpenAI({
  baseURL: '${urls.v1}',
  apiKey: process.env.ZOOWAY_API_KEY,
  defaultHeaders: { 'X-Business-Id': 'support-chat' },
})

const res = await client.chat.completions.create({
  model: ${model},
  messages: [{ role: 'user', content: 'Hello!' }],
})`
  }
  if (snippetTab.value === 'gemini') {
    return `curl "${urls.v1beta}/models/${encodeURIComponent(activeModel.value)}:streamGenerateContent?alt=sse" \\
  -H "x-goog-api-key: $ZOOWAY_API_KEY" \\
  -H "Content-Type: application/json" \\
  -d '{
    "contents": [{ "role": "user", "parts": [{ "text": "Hello!" }] }]
  }'`
  }
  return `curl ${urls.messages} \\
  -H "x-api-key: $ZOOWAY_API_KEY" \\
  -H "anthropic-version: 2023-06-01" \\
  -H "Content-Type: application/json" \\
  -d '{
    "model": ${shellModel},
    "max_tokens": 1024,
    "messages": [{ "role": "user", "content": "Hello!" }]
  }'`
})

function selectExample(name) {
  activeModel.value = name
  if (!availableTabs.value.some(item => item.id === snippetTab.value)) {
    snippetTab.value = availableTabs.value[0]?.id || ''
  }
}

let modelRevision = 0
async function loadSnippetModels() {
  const revision = ++modelRevision
  snippetLoading.value = true
  snippetError.value = false
  try {
    const choices = await authorizedModels(portalApi, props.team, [], () => revision === modelRevision)
    if (revision !== modelRevision) return
    snippetModels.value = choices
    selectExample(choices.find(m => m.name === activeModel.value)?.name || choices[0]?.name || '')
  } catch {
    if (revision === modelRevision) snippetError.value = true
  } finally {
    if (revision === modelRevision) snippetLoading.value = false
  }
}

let loadRevision = 0
async function load() {
  const revision = ++loadRevision
  loadSnippetModels()
  hoveredDay.value = null
  keyError.value = false
  loading.value = true
  try {
    const tz = session.timeZone || 'Asia/Shanghai'
    const range = defaultDayRange(7, tz)
    const win = buildDayWindow(range.startDate, range.endDate, tz)
    const [w, st, ks] = await Promise.all([
      portalApi.getWallet(props.team.id).catch(() => null),
      portalApi.getBillingStatement(props.team.id, win.from, win.to).catch(() => null),
      portalApi.listKeys({ teamId: props.team.id }).catch(() => null),
    ])
    if (revision !== loadRevision) return
    wallet.value = w
    statement.value = st
    keyError.value = !Array.isArray(ks)
    keys.value = ks || []
  } finally {
    if (revision === loadRevision) loading.value = false
  }
}

async function copySnippet() {
  if (!snippetText.value || snippetError.value || snippetLoading.value) return
  try {
    await navigator.clipboard.writeText(snippetText.value)
    copied.value = true
    emit('toast', tr('调用代码已复制'))
    setTimeout(() => { copied.value = false }, 1600)
  } catch {
    emit('toast', tr('复制失败，请手动选中复制'), 'warn')
  }
}

onMounted(load)
onBeforeUnmount(() => { modelRevision++ })
watch([activeModel, snippetTab], () => { copied.value = false })
watch([() => props.team.id, () => session.mode], () => {
  statement.value = null
  wallet.value = null
  keys.value = []
  snippetModels.value = []
  activeModel.value = ''
  snippetTab.value = 'curl'
  load()
})
</script>

<template>
  <div>
    <ClientSetupDrawer ref="clientSetup" :team="team" />
    <div class="page-head">
      <div>
        <h1>{{ team.name }}</h1>
        <p style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
          <span class="badge" :class="team.billingMode === 'PREPAID' ? 'badge-brand' : 'badge-info'">
            {{ team.billingMode === 'PREPAID' ? tr('预付钱包 · PREPAID') : tr('授信后付 · POSTPAID') }}
          </span>
          <span v-if="team.pricingGroup" class="badge"> {{ tr('客户组 {0}', [team.pricingGroup]) }}<template v-if="formatDiscountLabel(team.discount)"> {{ tr('· {0} 折', [formatDiscountLabel(team.discount)]) }}</template>
          </span>
        </p>
      </div>
      <div style="display: flex; flex-wrap: wrap; gap: 8px">
        <button class="btn" type="button" @click="load" :disabled="loading">
          <RefreshCw :size="14" />
          <span>{{ loading ? tr('刷新中…') : tr('刷新') }}</span>
        </button>
        <button class="btn" type="button" @click="clientSetup?.open([], activeModel)">
          <Terminal :size="14" /> {{ tr('接入我的软件') }} </button>
        <button class="btn" type="button" @click="emit('navigate', 'keys')">
          <KeyRound :size="14" />
          <span>{{ tr('管理 API Keys') }}</span>
        </button>
        <button v-if="team.models?.length" class="btn btn-primary" type="button" @click="emit('open-playground')">
          <Terminal :size="14" /> {{ tr('在线体验') }} </button>
      </div>
    </div>

    <FirstRequestTip v-if="guide?.requestId" :guide="guide" :title="tr('核对首笔账单')" chapter="first-bill">
      {{ tr('用上次调用的请求号查看本人用量和费用。') }}
      <template #actions>
        <button type="button" class="btn btn-primary guide-next" @click="emit('navigate', 'billing', { requestId: guide.requestId })">
          {{ tr('核对上次请求') }}
        </button>
      </template>
    </FirstRequestTip>
    <FirstRequestTip v-else :guide="guide" :title="tr('选择已授权的对话模型')">
      <span v-if="!team.models?.length" role="status">{{ emptyModelReason(team) }}</span>
      <span v-else-if="snippetLoading || loading" role="status">{{ tr('正在核对团队授权与个人 Key…') }}</span>
      <span v-else-if="snippetError || keyError" role="alert">{{ tr('无法核对模型或 Key，请刷新后重试。') }}</span>
      <span v-else-if="!activeModel">{{ tr('当前团队暂无已上架的对话模型，请联系管理员确认模型与协议授权。') }}</span>
      <span v-else>{{ tr('确认使用「{0}」。查看授权免费，发送请求后才可能产生费用。', [team.name]) }}</span>
      <template #actions>
        <button v-if="snippetError || keyError" type="button" class="btn guide-next" :disabled="loading || snippetLoading" @click="load">{{ tr('重试') }}</button>
        <template v-else-if="activeModel">
          <SearchPicker id="guide-model" :model-value="activeModel" :items="snippetOptions"
            :disabled="snippetLoading" :label="tr('选择已授权的对话模型')" :hint="tr('搜索公开模型名或渠道别名')"
            @update:model-value="selectExample" />
          <button type="button" class="btn btn-primary guide-next" :disabled="loading || snippetLoading" @click="useModel">
            {{ matchingKeys.length === 1 ? tr('用我的 Key 试调') : matchingKeys.length ? tr('选择 API Key') : tr('前往创建 API Key') }}
          </button>
        </template>
      </template>
    </FirstRequestTip>
    <div v-if="!team.models?.length && (!guide || guide.hidden || guide.requestId)" class="alert alert-info" role="status">{{ emptyModelReason(team) }}</div>
    <div class="kpi-grid">
      <div class="kpi-card">
        <div class="kpi-label">
          <span>{{ team.billingMode === 'PREPAID' ? tr('可用余额') : tr('授信额度') }}</span>
          <Wallet :size="15" style="color: var(--accent)" />
        </div>
        <template v-if="team.billingMode === 'PREPAID'">
          <div class="kpi-value num" :title="formatExactDecimal(wallet?.available, walletCurrency)">
            {{ formatSummaryMoney(wallet?.available, walletCurrency) }}
          </div>
          <div class="kpi-sub num"> {{ tr('总余额') }} <span :title="formatExactDecimal(wallet?.balance, walletCurrency)">{{ formatSummaryMoney(wallet?.balance, walletCurrency) }}</span> {{ tr('· 临时冻结') }} <span :title="formatExactDecimal(wallet?.reserved, walletCurrency)">{{ formatSummaryMoney(wallet?.reserved, walletCurrency) }}</span>
          </div>
        </template>
        <template v-else>
          <div class="kpi-value num" :title="isUnknownSentinel(wallet?.creditLimit) ? tr('无限制') : formatExactDecimal(wallet.creditLimit, creditCurrency)">
            {{ isUnknownSentinel(wallet?.creditLimit) ? tr('无限制') : formatSummaryMoney(wallet.creditLimit, creditCurrency) }}
          </div>
          <div class="kpi-sub num" :title="formatExactDecimal(wallet?.creditUsed, creditCurrency)">{{ tr('已用授信 {0}', [formatSummaryMoney(wallet?.creditUsed, creditCurrency)]) }}</div>
        </template>
      </div>

      <div class="kpi-card">
        <div class="kpi-label">
          <span>{{ tr('近 7 日消费') }}</span>
          <TrendingUp :size="15" style="color: var(--ok)" />
        </div>
        <div class="kpi-value num" :title="formatExactDecimal(periodAmount, trendCurrency)">{{ formatSummaryMoney(periodAmount, trendCurrency, { sentinelUnknown: false }) }}</div>
        <div class="kpi-sub num">
          {{ tr('{0} 笔', [formatInt(totalRequests)]) }} <template v-if="primaryTotal && !isExactZero(primaryTotal.adjustments)"> {{ tr('· 调账') }} <span :title="formatExactDecimal(primaryTotal.adjustments, trendCurrency)">{{ formatSummaryMoney(primaryTotal.adjustments, trendCurrency, { sentinelUnknown: false }) }}</span>
          </template>
        </div>
      </div>

      <div class="kpi-card">
        <div class="kpi-label">
          <span>{{ tr('已授权模型 / Keys') }}</span>
          <Cpu :size="15" style="color: var(--info)" />
        </div>
        <div class="kpi-value num">{{ (team.models || []).length }} / {{ teamKeys.length }}</div>
        <div class="kpi-sub">
          <a href="#/models" style="display: inline-flex; align-items: center; gap: 4px" @click.prevent="emit('navigate', 'models')">
            <span>{{ tr('查看签约报价') }}</span>
            <ArrowRight :size="13" />
          </a>
        </div>
      </div>

      <div class="kpi-card">
        <div class="kpi-label">
          <span>{{ tr('平均缓存命中率') }}</span>
          <Zap :size="15" style="color: var(--warn)" />
        </div>
        <div class="kpi-value num">{{ avgCacheHit || '—' }}</div>
        <div class="kpi-sub">{{ avgCacheHit ? tr('近 7 日文本请求加权') : tr('待后端趋势接口就绪') }}</div>
      </div>
    </div>

    <div class="overview-grid">
      <section class="card">
        <div class="card-header">
          <h2><BarChart3 :size="15" style="color: var(--accent)" /> {{ tr('近 7 日消费趋势') }}</h2>
          <span v-if="hoveredDay" class="badge badge-brand num" :title="formatExactDecimal(hoveredDay.amount, trendCurrency)">
            {{ trendDay(hoveredDay.day) }} · {{ formatSummaryMoney(hoveredDay.amount, trendCurrency, { sentinelUnknown: false }) }}<template v-if="hoveredDay.requests"> {{ tr('· {0} 次', [formatInt(hoveredDay.requests)]) }}</template>
          </span>
        </div>
        <div class="card-body">
          <div v-if="trend.length" class="css-bars" role="img" :aria-label="tr('近 7 日消费柱状图')" @mouseleave="hoveredDay = null">
            <div
              v-for="item in trend"
              :key="item.day"
              class="cb-col"
              :title="formatExactDecimal(item.amount, trendCurrency)"
              :class="{ active: hoveredDay?.day === item.day, dimmed: hoveredDay && hoveredDay.day !== item.day }"
              @mouseenter="hoveredDay = item"
            >
              <div class="cb-val num" :title="formatExactDecimal(item.amount, trendCurrency)">{{ formatSummaryMoney(item.amount, trendCurrency, { sentinelUnknown: false }) }}</div>
              <div class="cb-track">
                <div
                  class="cb-bar"
                  :style="{ height: Math.max(8, Math.round((item.amount / maxTrendAmount) * 100)) + '%' }"
                />
              </div>
              <div class="cb-day num">{{ trendDay(item.day) }}</div>
            </div>
          </div>
          <div v-else class="empty-state"> {{ tr('当前实时后端 `billing/statement` 仅返回周期汇总；待补充按日聚合后自动展示趋势图。') }} </div>
        </div>
      </section>

      <section class="card">
        <div class="card-header">
          <h2>{{ tr('模型消费分布') }}</h2>
          <button class="btn btn-sm btn-ghost" type="button" @click="emit('navigate', 'billing')">
            <span>{{ tr('全部明细') }}</span>
            <ArrowRight :size="13" />
          </button>
        </div>
        <div class="card-body">
          <div v-if="topModels.length" class="rank-list">
            <div v-for="m in topModels" :key="m.publicModel" class="rank-row">
              <div class="rank-meta">
                <span class="mono" style="font-weight: 500">{{ m.publicModel }}</span>
                <span class="num" style="color: var(--text-secondary)" :title="formatExactDecimal(m.amount, trendCurrency)">{{ tr('{0} · {1} 次', [formatChargeMoney(m.amount, trendCurrency, { sentinelUnknown: false }), formatInt(m.requests)]) }}</span>
              </div>
              <div class="progress-track">
                <div
                  class="progress-fill"
                  :style="{ width: Math.max(6, Math.round((m.amount / (topModels[0].amount || 1)) * 100)) + '%' }"
                />
              </div>
            </div>
          </div>
          <div v-else class="empty-state">{{ tr('暂无分模型排行数据。') }}</div>
        </div>
      </section>
    </div>

    <section v-if="team.models?.length" class="card" style="margin-top: 20px">
      <div class="card-header">
        <h2><Terminal :size="15" style="color: var(--accent)" /> {{ tr('快速接入') }}</h2>
        <span v-if="snippetLoading" role="status">{{ tr('正在读取对话模型…') }}</span>
        <div v-else-if="snippetError" role="alert">
          {{ tr('暂时无法加载对话模型，请重试。') }}
          <button type="button" class="btn btn-sm" @click="loadSnippetModels">{{ tr('重试') }}</button>
        </div>
        <span v-else-if="!activeModel" class="hint">{{ tr('当前团队暂无已上架的对话模型，请联系管理员确认模型与协议授权。') }}</span>
        <div v-else class="example-tools">
          <div class="example-choices">
            <SearchPicker class="example-model mono" :model-value="activeModel" :items="snippetOptions"
              :label="tr('选择示例模型')" :hint="tr('搜索公开模型名或渠道别名')" @update:model-value="selectExample" />
            <div class="tabs">
              <button v-for="item in availableTabs" :key="item.id" class="tab-btn" :class="{ active: snippetTab === item.id }"
                type="button" :aria-pressed="snippetTab === item.id" @click="snippetTab = item.id">{{ item.label }}</button>
            </div>
          </div>
          <div class="example-actions">
            <button class="btn" type="button" @click="copySnippet">
              <Check v-if="copied" :size="14" />
              <Copy v-else :size="14" />
              <span>{{ copied ? tr('已复制') : tr('复制代码') }}</span>
            </button>
            <button class="btn btn-primary" type="button" @click="emit('open-playground', { publicModel: activeModel })">
              <span>{{ tr('在线体验') }}</span>
              <ArrowRight :size="14" />
            </button>
          </div>
        </div>
      </div>
      <div v-if="!snippetLoading && !snippetError && activeModel" class="card-body quickstart-split">
        <div class="quickstart-guide">
          <div class="guide-item">
            <div class="guide-label">{{ tr('统一网关 Base URL') }}</div>
            <div class="guide-value mono">{{ apiUrls.v1 }}</div>
          </div>
          <div class="guide-item">
            <div class="guide-label">{{ tr('业务选路头（可选）') }}</div>
            <div class="guide-desc">{{ tr('携带') }} <code class="mono">X-Business-Id</code> {{ tr('可命中团队专属业务候选池（可在「个人与团队设置」查看业务池权重）。') }}</div>
          </div>
          <div class="guide-item">
            <div class="guide-label">{{ tr('全链路排查凭证') }}</div>
            <div class="guide-desc"> {{ tr('每次响应均返回') }} <code class="mono">X-Request-Id</code>{{ tr('，可直接在') }} <button class="link-btn" type="button" @click="emit('navigate', 'inference')">{{ tr('推理与归档') }}</button> {{ tr('或') }} <button class="link-btn" type="button" @click="emit('navigate', 'billing')">{{ tr('钱包与账单') }}</button> {{ tr('中一键定位详情。') }} </div>
          </div>
        </div>
        <pre class="code-block"><code>{{ snippetText }}</code></pre>
      </div>
    </section>
  </div>
</template>

<style scoped>
:deep(#guide-model) { width: min(265px, 100%); }
.kpi-card { min-width: 0; overflow-wrap: anywhere; }
.overview-grid {
  display: grid;
  grid-template-columns: 1.35fr 1fr;
  gap: 16px;
}
.css-bars {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(42px, 1fr));
  gap: 10px;
  height: 196px;
  align-items: end;
  padding-top: 8px;
}
.cb-col {
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
}
.cb-val { font-size: 11px; font-weight: 550; color: var(--text-secondary); white-space: nowrap; }
.cb-track {
  flex: 1;
  width: 100%;
  display: flex;
  align-items: flex-end;
  justify-content: center;
  border-bottom: 1px solid var(--border);
  padding-bottom: 1px;
}
.cb-bar {
  width: min(36px, 72%);
  border-radius: 7px 7px 2px 2px;
  background: linear-gradient(180deg, #0071e3 0%, #4da3ff 100%);
  transition: height 220ms var(--ease-out-expo), opacity 140ms ease, transform 160ms var(--ease-out-expo);
}
.cb-col { cursor: pointer; transition: opacity 140ms ease; }
.cb-col.dimmed { opacity: 0.45; }
.cb-col.active .cb-bar { transform: scaleY(1.03); transform-origin: bottom; }
.cb-col.active .cb-val { color: var(--accent); font-weight: 650; }
.cb-day { font-size: 12px; color: var(--text-muted); white-space: nowrap; }
.rank-list { display: flex; flex-direction: column; gap: 16px; }
.rank-meta { display: flex; justify-content: space-between; gap: 8px; font-size: 13px; margin-bottom: 6px; }
.progress-track { height: 6px; border-radius: 999px; background: rgba(118, 118, 128, 0.14); overflow: hidden; }
.progress-fill { height: 100%; border-radius: 999px; background: var(--accent); }
.example-tools, .example-choices, .example-actions {
  display: flex; flex-wrap: wrap; align-items: center; gap: 8px; min-width: 0; max-width: 100%;
}
.example-tools .tabs { flex-wrap: wrap; max-width: 100%; }
.example-tools :deep(.example-model) { width: 220px; max-width: 100%; }
.quickstart-split {
  display: grid;
  grid-template-columns: 300px minmax(0, 1fr);
  gap: 18px;
  align-items: stretch;
}
.quickstart-guide {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 14px 16px;
  border-radius: 10px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
.guide-item { display: flex; flex-direction: column; gap: 3px; }
.guide-label { font-size: 11.5px; font-weight: 600; color: var(--text-muted); }
.guide-value { font-size: 12.5px; font-weight: 600; color: var(--accent-soft-text); word-break: break-all; }
.guide-desc { font-size: 12px; color: var(--text-secondary); line-height: 1.5; }
@media (max-width: 920px) {
  .overview-grid, .quickstart-split { grid-template-columns: minmax(0, 1fr); }
}
</style>
