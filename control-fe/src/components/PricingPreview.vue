<script setup>
import { locale, tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, reactive, ref, useId, watch } from 'vue'
import { Calculator, ChevronLeft, X } from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import { formatExactDecimal, formatNativeMetric, parseDecimalString } from '../utils/format.js'
import { missingRateNames, quoteModes } from '../utils/pricingCard.js'
import { routeLabel } from './catalog/catalogOptions.js'
import HistoryFilter from './catalog/HistoryFilter.vue'
import { canSearchTeams, publicationPage, teamPage } from './catalog/routingChoices.js'
import { teamLabel as displayTeam } from '../utils/teamLabel.js'
import { useWorkspace } from '../utils/workspace.js'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { ElAlert, ElButton, ElDatePicker, ElInput, ElOption, ElSelect, ElTag } from '../utils/ui.js'

const props = defineProps({
  initialTeamId: { type: String, default: '' },
  initialModel: { type: String, default: '' },
  teams: { type: Array, default: () => [] },
  models: { type: Array, default: () => [] },
  personal: Boolean,
  embedded: Boolean,
})
const emit = defineEmits(['back'])
const packages = useWorkspace()
const canPreview = computed(() => hasAnyPerm(['pricing', 'audit']))
const simple = ref(props.embedded)
const uid = useId()
const dialog = ref(null)
const modes = {
  get team() { return tr('单团队预览') },
  get compare() { return tr('双团队对比') },
  get new_personal_user() { return tr('新注册个人用户预览') },
}
const nativeUnits = ['audioInput', 'cachedAudioInput', 'textOutput', 'audioOutput', 'videoOutputTokens.withVideo', 'videoInputImage', 'searchCall']
const units = computed(() => ({
  imageOutput: tr('输出图片 · 张'),
  'imageOutput.qima_output_1k': tr('千问 1K 输出图片 · 张'),
  'videoSecond.720p': tr('720P 视频 · 秒'),
  'videoSecond.1080p': tr('1080P 视频 · 秒'),
  'videoOutputTokens.withoutVideo': tr('无视频输入 · 输出 Token'),
  transcriptionSecond: tr('转写 · 秒'),
  speechCharacter: tr('语音 · 字符'),
  inferenceCall: tr('推理 · 次'),
  textInput: tr('未命中缓存的输入 Token'),
  cachedTextInput: tr('命中缓存的输入 Token'),
  rerankSearchUnit: tr('重排 · 检索单元'),
  ...Object.fromEntries(nativeUnits.map(key => [key, formatNativeMetric(key)])),
}))
const form = reactive({
  mode: 'team', teamA: '', teamB: '', publicModel: '', api: '', businessId: '', at: '',
  meter: 'text', inputTokens: '1000', cacheHitTokens: '0', outputTokens: '500', unit: 'imageOutput', quantity: '1',
})
const results = ref([])
const error = ref('')
const pending = ref(false)
const selectedTeams = reactive(new Map())
const remembered = computed(() => [...props.teams, ...selectedTeams.values()])
const teams = computed(() => new Map(remembered.value.map(team => [team.id, displayTeam(team)])))
const builtIn = computed(() => remembered.value.find(team => team.diagnostic)?.id)
const modelChoices = computed(() => hasAnyPerm(['catalog', 'audit'])
  ? { loadPage: publicationPage } : props.models.length ? { items: props.models.map(id => ({ id })) } : {})
function rememberTeam(team) {
  if (team?.name && canSearchTeams()) selectedTeams.set(team.id, team)
}
function teamLabel(key) {
  if (key === 'teamB') return tr('乙方团队')
  return columns.value.length === 1 ? tr('签约团队') : tr('甲方团队')
}
const columns = computed(() => form.mode === 'compare' ? ['teamA', 'teamB'] : form.mode === 'team' ? ['teamA'] : [])
const rows = computed(() => {
  const names = new Set(results.value.flatMap(result => result.models.map(m => m.publicModel)))
  const maps = results.value.map(result => new Map(result.models.map(model => [model.publicModel, model])))
  return [...names].map(name => ({ name, models: maps.map(items => items.get(name)) }))
})
let revision = 0
let requestedAt = ''
function invalidate() {
  ++revision
  requestedAt = ''
  pending.value = false
  error.value = ''
  results.value = []
}
watch(form, invalidate, { flush: 'sync' })
watch([() => adminSession.mode, () => adminSession.userId, () => hasPerm('accounts'), canPreview], () => {
  selectedTeams.clear()
  closePreview()
}, { flush: 'sync' })
onBeforeUnmount(invalidate)
onMounted(() => { if (props.embedded) open() })

function closePreview() {
  invalidate()
  if (props.embedded) emit('back')
  else dialog.value?.close()
}
watch(locale, refreshQuoteLanguage)

function refreshQuoteLanguage() {
  // Re-read the explanations for the same effective pricing instant.
  if (!requestedAt || (!results.value.length && !pending.value)) return
  const at = requestedAt
  pending.value = false
  return simulate(at)
}

function open() {
  if (!canPreview.value) return
  invalidate()
  form.mode = props.personal ? 'new_personal_user' : 'team'
  form.teamA = props.initialTeamId || props.teams[0]?.id || ''
  form.teamB = props.teams.find(t => t.id !== form.teamA)?.id || ''
  form.publicModel = props.initialModel || (simple.value && props.models[0]) || ''
  if (!props.embedded) dialog.value?.showModal()
  if (simple.value && !form.publicModel) return
  if (form.mode === 'new_personal_user' || form.teamA) simulate()
}

async function switchMode(mode) {
  if (form.mode === mode) return
  invalidate()
  form.mode = mode
  if (mode === 'compare' && hasPerm('accounts') && !form.teamB) {
    const current = revision
    const options = await teamPage({ q: '', page: 1, size: 2 }).catch(() => null)
    if (current !== revision) return
    const second = options?.items.find(t => t.id !== form.teamA)
    if (second) {
      rememberTeam(second)
      form.teamB = second.id
    }
  }
  if (columns.value.every(key => form[key])) await simulate()
}

function example() {
  if (form.meter === 'access') return {}
  if (form.meter === 'native') {
    const quantity = parseDecimalString(form.quantity)
    if (!form.unit || !quantity || quantity.negative || form.quantity === '.') throw new Error(tr('请填写原生费项和非负用量。'))
    return { unit: form.unit, quantity: form.quantity }
  }
  const counts = [form.inputTokens, form.cacheHitTokens, form.outputTokens]
  if (counts.some(value => !value || value.length > 19 || [...value].some(c => c < '0' || c > '9')))
    throw new Error(tr('Token 用量请填写非负整数。'))
  if (BigInt(form.cacheHitTokens) > BigInt(form.inputTokens)) throw new Error(tr('缓存命中不得超过输入 Token。'))
  if (BigInt(form.inputTokens) + BigInt(form.outputTokens) > 9223372036854775807n) throw new Error(tr('Token 合计超过支持范围。'))
  return { inputTokens: form.inputTokens, cacheHitTokens: form.cacheHitTokens, outputTokens: form.outputTokens }
}

async function simulate(at = '') {
  if (pending.value || !canPreview.value) return
  // Editing the quote or changing teams still invalidates results immediately.
  const current = ++revision
  error.value = ''
  pending.value = true
  try {
    const targets = columns.value.map(key => ({ teamId: form[key] }))
    if (targets.some(t => !t.teamId)) throw new Error(tr('请选择或填写团队 ID。'))
    if (targets.length === 2 && form.teamA === form.teamB) throw new Error(tr('请选择两个不同的团队。'))
    if (!targets.length) targets.push({ targetMode: 'new_personal_user' })
    requestedAt = at || (form.at ? new Date(form.at) : new Date()).toISOString()
    const params = { publicModel: form.publicModel, api: form.api, businessId: form.businessId, at: requestedAt, ...example() }
    const quotes = await Promise.all(targets.map(target => controlApi.pricingPreview({ ...params, ...target })))
    if (current !== revision) return
    if (quotes.some((quote, i) => !Array.isArray(quote?.models) || targets[i].teamId && quote.teamId !== targets[i].teamId)) {
      throw new Error(tr('试算结果与所选团队不符，请重试。'))
    }
    results.value = quotes
  } catch (e) {
    if (current !== revision) return
    results.value = []
    error.value = e.message
  } finally {
    if (current === revision) pending.value = false
  }
}

function money(value, currency) {
  return value == null ? tr('未计算') : formatExactDecimal(value) + ' ' + currency
}
function rankLabel(endpoints, index) {
  const { priority } = endpoints[index]
  if (priority == null) return index === 0 ? tr('首选') : tr('备选 ') + index
  return (priority === endpoints[0].priority ? tr('首选组') : tr('备选组')) + tr(' · 优先级 ') + priority
}
function caption(result, index) {
  if (result.targetMode === 'new_personal_user') return tr('新个人团队')
  const prefix = results.value.length === 1 ? '' : index ? tr('乙 · ') : tr('甲 · ')
  return prefix + (teams.value.get(result.teamId) || result.teamId)
}
</script>

<template>
  <ElButton v-if="canPreview && !embedded" class="btn btn-soft" @click="open">
    <Calculator aria-hidden="true" :size="15" />{{ tr('生效权限与报价试算') }}
  </ElButton>
  <component :is="embedded ? 'section' : EditorDialog" ref="dialog" class="quote-modal" :class="embedded ? 'quote-inline' : 'modal modal-lg'" :aria-labelledby="uid" @close="invalidate" @cancel="closePreview">
    <div class="step-reveal" :class="{ 'modal-inner': !embedded }">
      <header class="modal-header">
        <ElButton v-if="embedded" class="btn btn-ghost btn-sm modal-back" @click="closePreview">
          <ChevronLeft :size="16" />{{ tr('返回团队') }}
        </ElButton>
        <h3 :id="uid">{{ simple ? tr('单团队预览') + ' · ' + (teams.get(form.teamA) || form.teamA) : tr('生效权限与报价试算') }}
          <ElTag v-if="simple && builtIn && form.teamA === builtIn" type="primary" effect="light" size="small">{{ tr('内置') }}</ElTag>
        </h3>
        <ElButton v-if="!embedded" class="btn btn-icon btn-ghost" :aria-label="tr('关闭试算')" @click="closePreview"><X :size="16" /></ElButton>
      </header>
      <div class="modal-body">
        <form @submit.prevent="simulate()">
          <div v-if="!simple" class="tabs" role="group" :aria-label="tr('试算对象')">
            <button v-for="(name, key) in modes" :key="key" class="tab-btn" type="button" :aria-pressed="form.mode === key"
                    :class="{ active: form.mode === key }" @click="switchMode(key)">{{ name }}</button>
          </div>
          <div class="quote-grid" :class="simple ? 'form-stack' : 'form-grid-3'">
            <div v-for="key in simple ? [] : columns" :key="key" class="field">
              <label :for="uid + '-' + key">{{ teamLabel(key) }}</label>
              <HistoryFilter :input-id="uid + '-' + key" v-model="form[key]" :label="teamLabel(key)" :placeholder="tr('输入团队 ID')" required
                :items="canSearchTeams() ? remembered : undefined"
                :load-page="canSearchTeams() ? teamPage : undefined" @select="rememberTeam" />
            </div>
            <div class="field">
              <label :for="uid + '-model'">{{ tr('公开模型') }}</label>
              <HistoryFilter :input-id="uid + '-model'" v-model="form.publicModel" :label="tr('公开模型')" :placeholder="tr('全部授权模型')" v-bind="modelChoices" />
            </div>
            <template v-if="!simple">
            <label class="field">{{ tr('协议') }}<ElInput v-model.trim="form.api" :placeholder="tr('全部已发布协议')" :list="uid + '-apis'" /></label>
            <datalist :id="uid + '-apis'">
              <option v-for="api in ['openai-chat', 'openai-responses', 'anthropic-messages', 'openai-images', 'dashscope-video', 'ark-video',
                'openai-embeddings', 'cohere-rerank', 'openai-audio-speech', 'openai-audio-transcriptions', 'openai-audio-translations']" :key="api" :value="api" />
            </datalist>
            <label class="field">{{ tr('业务 ID') }}<ElInput v-model.trim="form.businessId" :maxlength="128" :placeholder="tr('模拟未传业务 ID')" /></label>
            <div class="field">
              <label :for="uid + '-at'">{{ tr('生效时间') }}</label>
              <ElDatePicker
                :id="uid + '-at'"
                v-model="form.at"
                type="datetime"
                value-format="YYYY-MM-DDTHH:mm"
                format="YYYY-MM-DD HH:mm"
                value-on-clear=""
                :placeholder="tr('选择日期')"
                :aria-label="tr('生效时间')"
                :teleported="false"
              />
              <span class="field-focus-tip">{{ tr('合同与价卡生效时间，按本机时区解析') }}</span>
            </div>
            <div class="field">
              <label :for="uid + '-meter'">{{ tr('示例用量') }}</label>
              <ElSelect :id="uid + '-meter'" v-model="form.meter" popper-class="zw-select-popper" :aria-label="tr('示例用量')" :teleported="false">
                <ElOption value="text" :label="tr('文本 Token')" />
                <ElOption value="native" :label="tr('媒体等原生费项')" />
                <ElOption value="access" :label="tr('仅检查授权与价格配置')" />
              </ElSelect>
            </div>
            <template v-if="form.meter === 'text'">
              <label class="field">{{ tr('输入 Token') }}<ElInput v-model.trim="form.inputTokens" inputmode="numeric" required /></label>
              <label class="field">{{ tr('其中缓存命中') }}<ElInput v-model.trim="form.cacheHitTokens" inputmode="numeric" required /></label>
              <label class="field">{{ tr('输出 Token') }}<ElInput v-model.trim="form.outputTokens" inputmode="numeric" required /></label>
            </template>
            <template v-else-if="form.meter === 'native'">
              <label class="field">{{ tr('价卡费项') }}<ElInput v-model.trim="form.unit" :list="uid + '-units'" required /></label>
              <datalist :id="uid + '-units'"><option v-for="(name, key) in units" :key="key" :value="key">{{ name }}</option></datalist>
              <label class="field">{{ tr('单项计费数量') }}<ElInput v-model.trim="form.quantity" inputmode="decimal" required /></label>
            </template>
            </template>
          </div>
          <div class="quote-actions">
            <ElButton native-type="submit" class="btn btn-primary" :class="{ 'loading-note': pending }" :disabled="pending || simple && !form.publicModel">{{ pending ? tr('试算中…') : tr('开始试算') }}</ElButton>
            <ElButton v-if="simple" class="btn" @click="simple = false">{{ tr('详细试算与对比') }}</ElButton>
          </div>
        </form>
        <div v-if="simple" class="sub">{{ tr('示例用量为输入 {0}、输出 {1} Token，缓存未命中。', form.inputTokens, form.outputTokens) }}</div>
        <div v-if="form.meter === 'native'" class="sub">{{ tr('按单项用量试算，其他费项未计入。向量、重排、语音若配置了按次价，优先按一次调用计算。选择 inferenceCall 时使用填写的次数。') }}</div>
        <div class="sub">{{ tr('按当前已保存的授权、上架和业务池配置试算。时间留空取当前值，仅合同与价格随时间变化。实际调用还受 Key、余额和动态调度限制。此处不会调用模型或扣费。') }}</div>
        <ElAlert v-if="error" type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
        <section v-if="results.length" class="quote-results" :class="{ compare: results.length > 1 }" :aria-busy="pending" aria-live="polite">
          <ElAlert v-if="results[0].demoNote" type="info" :closable="false" show-icon>{{ results[0].demoNote }}</ElAlert>
          <div class="sub">{{ tr('试算时点 {0} · {1} 个模型', fmtTime(results[0].at), rows.length) }}</div>
          <div v-if="!simple" class="quote-pair">
            <div v-for="(item, i) in results" :key="i" class="quote-head">
              <strong>{{ caption(item, i) }}</strong>
              <div v-if="packages.contracts" class="sub">{{ tr('客户组 {0} · 合同标签 {1}', item.groupId || tr('未分组'), item.tags?.join(tr('、')) || tr('无')) }}</div>
              <div v-else-if="item.groupId || item.tags?.length" class="sub">{{ tr('试算已考虑本组的访问和定价条件。') }}</div>
              <div v-if="item.settlementCurrency" class="sub">{{ tr('结算币种 {0}', item.settlementCurrency) }}</div>
            </div>
          </div>
          <div v-if="!rows.length" class="empty-state">{{ form.mode === 'new_personal_user' ? tr('尚未设置新用户默认模型。') : tr('尚未授权任何模型。') }}</div>
          <article v-for="row in rows" :key="row.name">
            <h4>{{ row.name }}</h4>
            <div class="quote-pair">
              <div v-for="(model, i) in row.models" :key="i" class="quote-model">
                <strong v-if="results.length > 1">{{ caption(results[i], i) }}</strong>
                <ElTag :type="model?.authorized ? 'success' : 'warning'" effect="light" size="small">{{ model?.authorized ? tr('已授权') : tr('未授权') }}</ElTag>
                <span v-if="model?.mode === 'INTERNAL'" class="sub">{{ tr('内部部门只统计用量和采购成本，无需对客报价。') }}</span>
                <span v-else-if="model?.ruleId"> {{ quoteModes[model.mode] }}
                  <template v-if="packages.contracts"> · {{ model.ruleId }}</template>
                  <template v-if="!packages.contracts && (model.matchedTag || model.matchedGroup)"> {{ tr('· 已应用专属价格') }}</template>
                  <template v-else-if="model.matchedTag"> {{ tr('· 标签 {0}', model.matchedTag) }}</template>
                  <template v-else-if="model.matchedGroup"> {{ tr('· 客户组 {0}', model.matchedGroup) }}</template>
                  <template v-else> {{ tr('· 默认规则') }}</template>
                  <template v-if="model.mode === 'CONTRACT_NET'"> {{ tr('· 不再打折') }}</template>
                  <template v-else-if="model.discount != null"> {{ tr('· 折扣系数 {0}', model.discount) }}</template>
                </span>
                <div v-for="reason in model?.reasons" :key="reason" class="problem">{{ reason }}</div>
                <div v-for="protocol in model?.apis" :key="protocol.api" class="quote-api">
                  <b>{{ protocol.api }}</b><span v-if="protocol.poolId" class="sub"> {{ packages.routing ? tr('· 业务池 {0}', protocol.poolId) : tr('· 已选择业务池') }}</span>
                  <div v-for="reason in protocol.reasons" :key="reason" class="problem">{{ reason }}</div>
                  <div v-for="(endpoint, rank) in protocol.endpoints" :key="endpoint.endpointId" class="quote-endpoint">
                    <div class="u-inline-row-group u-wrap">
                      <ElTag type="info" effect="light" size="small">{{ rankLabel(protocol.endpoints, rank) }}</ElTag>
                      <code v-if="packages.routing">{{ endpoint.endpointId }}</code>
                      <span v-if="endpoint.missingPurchaseRates?.length">{{ routeLabel(endpoint) }}</span>
                      <ElTag v-if="endpoint.conversion" type="primary" effect="light" size="small">{{ tr('需 Key 开启协议转换') }}</ElTag>
                    </div>
                    <div v-if="packages.contracts && !simple && model.mode !== 'INTERNAL'" class="sub">
                      {{ tr('采购 {0} · 对客 {1}', endpoint.priceSource === 'DEFAULT_ZERO' ? tr('缺卡 · DEFAULT_ZERO') : endpoint.purchaseCardId, endpoint.saleMode === 'COST_PLUS' ? tr('成本加价') : endpoint.saleCardId || tr('未配置')) }}
                    </div>
                    <template v-else-if="!packages.contracts">
                      <div v-if="endpoint.priceSource === 'DEFAULT_ZERO' && form.meter === 'access'" class="sub">{{ tr('采购成本待补') }}</div>
                      <div v-if="model.mode !== 'INTERNAL' && endpoint.saleMode !== 'COST_PLUS' && !endpoint.saleCardId" class="sub">{{ tr('对客价格待补') }}</div>
                    </template>
                    <div v-if="endpoint.missingPurchaseRates?.length" class="problem">
                      {{ tr('缺少采购单价 · {0}', missingRateNames(endpoint.missingPurchaseRates)) }}
                    </div>
                    <dl v-if="form.meter !== 'access'">
                      <div><dt>{{ tr('采购成本') }}</dt><dd>{{ endpoint.priceSource === 'DEFAULT_ZERO' || endpoint.purchaseReady === false ? tr('成本未知') : money(endpoint.purchaseAmount, endpoint.purchaseCurrency) }}</dd></div>
                      <div v-if="model.mode !== 'INTERNAL'"><dt>{{ tr('对客应付') }}</dt><dd>{{ money(endpoint.saleAmount, endpoint.currency) }}</dd></div>
                      <div v-if="model.mode !== 'INTERNAL'"><dt>{{ tr('预计毛利') }}</dt><dd>{{ money(endpoint.grossProfit, endpoint.currency) }}</dd></div>
                    </dl>
                    <div v-if="endpoint.admissionIssues?.length" class="problem">
                      <strong>{{ tr('无法预授权') }}</strong> · {{ endpoint.admissionIssues.join(tr('、')) }}
                    </div>
                    <div v-for="reason in endpoint.reasons.filter(item => !endpoint.admissionIssues?.includes(item) && item !== endpoint.purchaseRateReason)" :key="reason" class="problem">{{ reason }}</div>
                  </div>
                </div>
              </div>
            </div>
          </article>
        </section>
      </div>
    </div>
  </component>
</template>

<style scoped>
.quote-inline { flex-shrink: 0; border-bottom: 1px solid var(--border-subtle); }
.quote-inline .modal-body { overflow: visible; }
.quote-results[aria-busy="true"] { opacity: 0.65; }
.quote-inline .modal-header { gap: var(--space-3); overflow-wrap: anywhere; }
.quote-modal .modal-body > * { flex: none; }
.quote-modal .tabs { margin-bottom: var(--space-4); flex-wrap: wrap; }
.quote-grid { min-width: 0; }
.quote-grid .field { min-width: 0; font-size: var(--font-size-12); color: var(--text-secondary); }
.quote-grid .el-input { width: 100%; min-width: 0; }
.quote-actions { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); margin-top: var(--space-4); }
.quote-results, .quote-pair { display: grid; gap: var(--space-4); grid-template-columns: minmax(0, 1fr); overflow-wrap: anywhere; }
.compare .quote-pair { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.quote-head, .quote-endpoint { padding: var(--space-4); background: var(--surface-subtle); border-radius: var(--radius-md); }
.quote-model { font-size: var(--font-size-13); line-height: 1.65; }
.quote-model > strong { display: block; }
h4 { font-size: var(--font-size-16); margin: 0 0 var(--space-3); border-top: 1px solid var(--border-subtle); padding-top: var(--space-5); }
.quote-api { margin-top: var(--space-3); }
.quote-endpoint { margin-top: var(--space-2); }
dl { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: var(--space-3); margin: var(--space-3) 0 0; }
dt { font-size: var(--font-size-12); color: var(--text-secondary); }
dd { margin: 0; font-weight: var(--weight-semibold); font-variant-numeric: tabular-nums; }
.problem { color: var(--warn); margin-top: var(--space-2); }
@media (width < 840px) {
  .compare .quote-pair, dl { grid-template-columns: minmax(0, 1fr); }
  dl > div { display: flex; justify-content: space-between; gap: var(--space-4); }
}
</style>
