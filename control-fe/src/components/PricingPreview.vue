<script setup>
import { computed, reactive, ref, useId, watch } from 'vue'
import { Calculator, X } from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import { formatExactDecimal, formatNativeMetric, parseDecimalString } from '../utils/format.js'

const props = defineProps({
  initialTeamId: { type: String, default: '' },
  initialModel: { type: String, default: '' },
  teams: { type: Array, default: () => [] },
  models: { type: Array, default: () => [] },
  personal: Boolean,
})
const uid = useId()
const dialog = ref(null)
const modes = { team: '单团队预览', compare: '双团队对比', new_personal_user: '新注册个人用户预览' }
const rules = { FIXED_LIST: '统一价目卡', CONTRACT_NET: '合同净价', ENDPOINT_LIST: '跟随渠道报价' }
const units = { imageOutput: '输出图片 · 张', 'imageOutput.qima_output_1k': '千问 1K 输出图片 · 张',
  'videoSecond.720p': '720P 视频 · 秒', 'videoSecond.1080p': '1080P 视频 · 秒',
  'videoOutputTokens.withoutVideo': '无视频输入 · 输出 Token', transcriptionSecond: '转写 · 秒', speechCharacter: '语音 · 字符',
  inferenceCall: '推理 · 次', textInput: '未命中缓存的输入 Token', cachedTextInput: '命中缓存的输入 Token', rerankSearchUnit: '重排 · 检索单元' }
for (const key of ['audioInput', 'cachedAudioInput', 'textOutput', 'audioOutput', 'videoOutputTokens.withVideo', 'videoInputImage', 'searchCall']) {
  units[key] = formatNativeMetric(key)
}
const form = reactive({
  mode: 'team', teamA: '', teamB: '', publicModel: '', api: '', businessId: '', at: '',
  meter: 'text', inputTokens: '1000', cacheHitTokens: '0', outputTokens: '500', unit: 'imageOutput', quantity: '1',
})
const results = ref([])
const error = ref('')
const pending = ref(false)
const extraTeams = ref([])
const teams = computed(() => new Map([...extraTeams.value, ...props.teams].map(t => [t.id, t.name])))
const columns = computed(() => form.mode === 'compare' ? ['teamA', 'teamB'] : form.mode === 'team' ? ['teamA'] : [])
const rows = computed(() => {
  const names = new Set(results.value.flatMap(result => result.models.map(m => m.publicModel)))
  const maps = results.value.map(result => new Map(result.models.map(model => [model.publicModel, model])))
  return [...names].map(name => ({ name, models: maps.map(items => items.get(name)) }))
})
let revision = 0
function invalidate() {
  ++revision
  pending.value = false
  error.value = ''
  results.value = []
}
watch(form, invalidate, { flush: 'sync' })
watch(() => [adminSession.mode, adminSession.userId], () => { invalidate(); extraTeams.value = []; dialog.value?.close() })

function open() {
  invalidate()
  form.mode = props.personal ? 'new_personal_user' : 'team'
  form.teamA = props.initialTeamId || props.teams[0]?.id || ''
  form.teamB = props.teams.find(t => t.id !== form.teamA)?.id || ''
  form.publicModel = props.initialModel
  dialog.value?.showModal()
  if (form.mode === 'new_personal_user' || form.teamA) simulate()
}

async function switchMode(mode) {
  if (form.mode === mode) return
  invalidate()
  form.mode = mode
  if (mode === 'compare' && hasPerm('accounts') && !extraTeams.value.length) {
    const current = revision
    const options = await controlApi.listTeams().catch(() => [])
    if (current !== revision) return
    extraTeams.value = options
    if (!form.teamB) form.teamB = options.find(t => t.id !== form.teamA)?.id || ''
  }
  if (columns.value.every(key => form[key])) await simulate()
}

function example() {
  if (form.meter === 'access') return {}
  if (form.meter === 'native') {
    const quantity = parseDecimalString(form.quantity)
    if (!form.unit || !quantity || quantity.negative || form.quantity === '.') throw new Error('请填写原生费项和非负用量。')
    return { unit: form.unit, quantity: form.quantity }
  }
  const counts = [form.inputTokens, form.cacheHitTokens, form.outputTokens]
  if (counts.some(value => !value || value.length > 19 || [...value].some(c => c < '0' || c > '9')))
    throw new Error('Token 用量请填写非负整数。')
  if (BigInt(form.cacheHitTokens) > BigInt(form.inputTokens)) throw new Error('缓存命中不得超过输入 Token。')
  if (BigInt(form.inputTokens) + BigInt(form.outputTokens) > 9223372036854775807n) throw new Error('Token 合计超过支持范围。')
  return { inputTokens: form.inputTokens, cacheHitTokens: form.cacheHitTokens, outputTokens: form.outputTokens }
}

async function simulate() {
  if (pending.value) return
  invalidate()
  const current = revision
  pending.value = true
  try {
    const targets = columns.value.map(key => ({ teamId: form[key] }))
    if (targets.some(t => !t.teamId)) throw new Error('请选择或填写团队 ID。')
    if (targets.length === 2 && form.teamA === form.teamB) throw new Error('请选择两个不同的团队。')
    if (!targets.length) targets.push({ targetMode: 'new_personal_user' })
    const params = { publicModel: form.publicModel, api: form.api, businessId: form.businessId,
      at: form.at ? new Date(form.at).toISOString() : new Date().toISOString(), ...example() }
    const quotes = await Promise.all(targets.map(target => controlApi.pricingPreview({ ...params, ...target })))
    if (current === revision) results.value = quotes
  } catch (e) {
    if (current === revision) error.value = e.message
  } finally {
    if (current === revision) pending.value = false
  }
}

function money(value, currency) {
  return value == null ? '未计算' : formatExactDecimal(value) + ' ' + currency
}
function rankLabel(endpoints, index) {
  const { priority } = endpoints[index]
  if (priority == null) return index === 0 ? '首选' : '备选 ' + index
  return (priority === endpoints[0].priority ? '首选组' : '备选组') + ' · 优先级 ' + priority
}
function caption(result, index) {
  if (result.targetMode === 'new_personal_user') return '新个人团队'
  const prefix = results.value.length === 1 ? '' : index ? '乙 · ' : '甲 · '
  return prefix + (teams.value.get(result.teamId) || result.teamId)
}
</script>

<template>
  <button v-if="hasAnyPerm(['pricing', 'audit'])" type="button" class="btn btn-soft" @click="open">
    <Calculator aria-hidden="true" :size="15" />生效权限与报价试算
  </button>
  <dialog ref="dialog" class="modal quote-modal" :aria-labelledby="uid" @close="invalidate" @click.self="dialog.close()">
    <div class="modal-inner">
      <header class="modal-header">
        <h3 :id="uid">生效权限与报价试算</h3>
        <button class="btn btn-icon btn-ghost" aria-label="关闭试算" type="button" @click="dialog.close()"><X :size="16" /></button>
      </header>
      <div class="modal-body">
        <form @submit.prevent="simulate">
          <div class="tabs" role="group" aria-label="试算对象">
            <button v-for="(name, key) in modes" :key="key" class="tab-btn" type="button" :aria-pressed="form.mode === key"
                    :class="{ active: form.mode === key }" @click="switchMode(key)">{{ name }}</button>
          </div>
          <div class="quote-grid">
            <label v-for="key in columns" :key="key" class="field">
              {{ key === 'teamB' ? '乙方团队' : columns.length === 1 ? '签约团队' : '甲方团队' }}
              <select v-if="teams.size && teams.has(form[key])" v-model="form[key]" class="input">
                <option v-for="[id, name] of teams" :key="id" :value="id">{{ name }} · {{ id }}</option>
                <option value="">手动填写其他团队 ID</option>
              </select>
              <input v-else v-model.trim="form[key]" class="input" :list="uid + '-teams'" placeholder="输入团队 ID" required />
            </label>
            <datalist :id="uid + '-teams'"><option v-for="[id, name] of teams" :key="id" :value="id">{{ name }}</option></datalist>
            <label class="field">公开模型<input v-model.trim="form.publicModel" :list="uid + '-models'" class="input" placeholder="全部授权模型" /></label>
            <datalist :id="uid + '-models'"><option v-for="model in models" :key="model" :value="model" /></datalist>
            <label class="field">协议<input v-model.trim="form.api" class="input" placeholder="全部已发布协议" :list="uid + '-apis'" /></label>
            <datalist :id="uid + '-apis'">
              <option v-for="api in ['openai-chat', 'openai-responses', 'anthropic-messages', 'openai-images', 'dashscope-video', 'ark-video',
                'openai-embeddings', 'cohere-rerank', 'openai-audio-speech', 'openai-audio-transcriptions', 'openai-audio-translations']" :key="api" :value="api" />
            </datalist>
            <label class="field">业务 ID<input v-model.trim="form.businessId" class="input" maxlength="128" placeholder="模拟未传业务 ID" /></label>
            <label class="field">合同与价卡生效时间（本机时区）<input v-model="form.at" type="datetime-local" class="input" /></label>
            <label class="field">示例用量
              <select v-model="form.meter" class="input">
                <option value="text">文本 Token</option><option value="native">媒体等原生费项</option><option value="access">仅检查授权与价格配置</option>
              </select>
            </label>
            <template v-if="form.meter === 'text'">
              <label class="field">输入 Token<input v-model.trim="form.inputTokens" inputmode="numeric" class="input" required /></label>
              <label class="field">其中缓存命中<input v-model.trim="form.cacheHitTokens" inputmode="numeric" class="input" required /></label>
              <label class="field">输出 Token<input v-model.trim="form.outputTokens" inputmode="numeric" class="input" required /></label>
            </template>
            <template v-else-if="form.meter === 'native'">
              <label class="field">价卡费项<input v-model.trim="form.unit" class="input" :list="uid + '-units'" required /></label>
              <datalist :id="uid + '-units'"><option v-for="(name, key) in units" :key="key" :value="key">{{ name }}</option></datalist>
              <label class="field">单项计费数量<input v-model.trim="form.quantity" inputmode="decimal" class="input" required /></label>
            </template>
            <button type="submit" class="btn btn-primary" :disabled="pending">{{ pending ? '试算中…' : '开始试算' }}</button>
          </div>
        </form>
        <div v-if="form.meter === 'native'" class="sub">按单项用量试算，其他费项未计入。向量、重排、语音若配置了按次价，优先按一次调用计算。选择 inferenceCall 时使用填写的次数。</div>
        <div class="sub">按当前已保存的授权、上架和业务池配置试算。时间留空取当前值，仅合同与价格随时间变化。实际调用还受 Key、余额和动态调度限制。此处不会调用模型或扣费。</div>
        <div v-if="error" role="alert" class="alert alert-danger">{{ error }}</div>
        <section v-if="results.length" class="quote-results" :class="{ compare: results.length > 1 }" aria-live="polite">
          <div v-if="results[0].demoNote" class="alert alert-info">{{ results[0].demoNote }}</div>
          <div class="sub">试算时点 {{ fmtTime(results[0].at) }} · {{ rows.length }} 个模型</div>
          <div class="quote-pair">
            <div v-for="(item, i) in results" :key="i" class="quote-head">
              <strong>{{ caption(item, i) }}</strong>
              <div class="sub">客户组 {{ item.groupId || '未分组' }} · 合同标签 {{ item.tags?.join('、') || '无' }}</div>
              <div v-if="item.settlementCurrency" class="sub">结算币种 {{ item.settlementCurrency }}</div>
            </div>
          </div>
          <div v-if="!rows.length" class="empty-state">{{ form.mode === 'new_personal_user' ? '尚未设置新用户默认模型。' : '尚未授权任何模型。' }}</div>
          <article v-for="row in rows" :key="row.name">
            <h4>{{ row.name }}</h4>
            <div class="quote-pair">
              <div v-for="(model, i) in row.models" :key="i" class="quote-model">
                <strong v-if="results.length > 1">{{ caption(results[i], i) }}</strong>
                <span class="badge" :class="model?.authorized ? 'badge-ok' : 'badge-warn'">{{ model?.authorized ? '已授权' : '未授权' }}</span>
                <span v-if="model?.ruleId"> {{ rules[model.mode] }} · {{ model.ruleId }}
                  <template v-if="model.matchedTag"> · 标签 {{ model.matchedTag }}</template>
                  <template v-else-if="model.matchedGroup"> · 客户组 {{ model.matchedGroup }}</template>
                  <template v-else> · 默认规则</template>
                  <template v-if="model.mode === 'CONTRACT_NET'"> · 不再打折</template>
                  <template v-else-if="model.discount != null"> · 折扣系数 {{ model.discount }}</template>
                </span>
                <div v-for="reason in model?.reasons" :key="reason" class="problem">{{ reason }}</div>
                <div v-for="protocol in model?.apis" :key="protocol.api" class="quote-api">
                  <b>{{ protocol.api }}</b><span v-if="protocol.poolId" class="sub"> · 业务池 {{ protocol.poolId }}</span>
                  <div v-for="reason in protocol.reasons" :key="reason" class="problem">{{ reason }}</div>
                  <div v-for="(endpoint, rank) in protocol.endpoints" :key="endpoint.endpointId" class="quote-endpoint">
                    <div>
                      <span class="badge">{{ rankLabel(protocol.endpoints, rank) }}</span>
                      <code>{{ endpoint.endpointId }}</code>
                      <span v-if="endpoint.conversion" class="badge badge-info">需 Key 开启协议转换</span>
                    </div>
                    <div class="sub">
                      采购 {{ endpoint.priceSource === 'DEFAULT_ZERO' ? '缺卡 · DEFAULT_ZERO' : endpoint.purchaseCardId }}
                      · 对客 {{ endpoint.saleMode === 'COST_PLUS' ? '成本加价' : endpoint.saleCardId || '未配置' }}
                    </div>
                    <dl v-if="form.meter !== 'access'">
                      <div><dt>采购成本</dt><dd>{{ money(endpoint.purchaseAmount, endpoint.purchaseCurrency) }}</dd></div>
                      <div><dt>对客应付</dt><dd>{{ money(endpoint.saleAmount, endpoint.currency) }}</dd></div>
                      <div><dt>预计毛利</dt><dd>{{ money(endpoint.grossProfit, endpoint.currency) }}</dd></div>
                    </dl>
                    <div v-if="endpoint.admissionIssues?.length" class="problem">
                      <strong>无法预授权</strong> · {{ endpoint.admissionIssues.join('、') }}
                    </div>
                    <div v-for="reason in endpoint.reasons.filter(item => !endpoint.admissionIssues?.includes(item))" :key="reason" class="problem">{{ reason }}</div>
                  </div>
                </div>
              </div>
            </div>
          </article>
        </section>
      </div>
    </div>
  </dialog>
</template>

<style scoped>
dialog.quote-modal { width: min(1060px, calc(100vw - 28px)); }
.quote-modal .modal-body > * { flex: none; }
.quote-modal .tabs { margin-bottom: 12px; flex-wrap: wrap; }
.quote-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 198px), 1fr)); gap: 12px; align-items: end; }
.quote-grid .field { min-width: 0; font-size: 12px; color: var(--text-secondary); }
.quote-grid .input { width: 100%; min-width: 0; }
.quote-results, .quote-pair { display: grid; gap: 12px; grid-template-columns: minmax(0, 1fr); overflow-wrap: anywhere; }
.compare .quote-pair { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.quote-head, .quote-endpoint { padding: 12px; background: var(--surface-subtle); border-radius: 10px; }
.quote-model { font-size: 13px; line-height: 1.65; }
.quote-model > strong { display: block; }
h4 { font-size: 15px; margin: 0 0 8px; border-top: 1px solid var(--border-subtle); padding-top: 14px; }
.quote-api { margin-top: 10px; }
.quote-endpoint { margin-top: 6px; }
.quote-endpoint code { margin-inline-start: 6px; }
dl { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; margin: 8px 0 0; }
dt { font-size: 12px; color: var(--text-secondary); }
dd { margin: 0; font-weight: 600; font-variant-numeric: tabular-nums; }
.problem { color: var(--warn); margin-top: 4px; }
@media (max-width: 720px) {
  .compare .quote-pair, dl { grid-template-columns: minmax(0, 1fr); }
  dl > div { display: flex; justify-content: space-between; gap: 12px; }
}
</style>
