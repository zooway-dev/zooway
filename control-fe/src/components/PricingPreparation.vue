<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, toRef, watch } from 'vue'
import { ArrowUpRight, CheckCircle2, RefreshCw } from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { tr } from '../i18n/index.js'
import { samePreparation } from '../utils/deliveryPreparation.js'
import { routeHash } from '../utils/routeContext.js'
import { teamLabel } from '../utils/teamLabel.js'
import { checkedCurrency, formatExactDecimal, formatNativeMetric, isUnknownSentinel } from '../utils/format.js'
import { cardVersion, hasTextRates } from '../utils/pricingCard.js'
import { purchaseReference } from '../utils/purchaseReference.js'
import { useWorkspace } from '../utils/workspace.js'
import HistoryFilter from './catalog/HistoryFilter.vue'
import PricingCardFields from './PricingCardFields.vue'
import { ElAlert, ElButton, ElOption, ElSelect, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ target: { type: Object, required: true }, visible: Boolean, inputs: { type: Object, default: () => ({}) }, checking: Boolean })
const emit = defineEmits(['complete', 'updated', 'recheck', 'busy', 'loaded'])
// QuickDelivery invalidates this instance whenever the operator or verified target changes.
const target = { ...props.target }
const packages = useWorkspace()
const { userId, mode } = adminSession
const allowed = computed(() => adminSession.signedIn && hasPerm('catalog') && hasPerm('pricing'))
const step = ref(target.step)
const purchase = computed(() => step.value === 'purchase')
const defaultCardId = computed(() => {
  const id = purchase.value ? 'buy-' + target.endpointId : 'diagnostic-' + target.publicModel
  return id.length <= 256 ? id : ''
})
const busy = ref(false)
const error = ref('')
const status = ref(null)
const cards = ref([])
const cost = ref(null)
const referencePrice = ref(null)
const purchaseOnly = computed(() => adminSession.sitePreset === 'internal' && !status.value?.needsHold)
const terms = ref(null)
const draft = toRef(props.inputs, 'draft', null)
const selectedId = toRef(props.inputs, 'selectedId', '')
const creating = toRef(props.inputs, 'creating', false)
const current = ref(null)
const nextVersion = ref(null)
const summary = ref(null)
const cardForm = ref(null)
const heading = ref(null)
const warning = ref(null)
let disposed = false
let pending = null

const needsTiers = computed(() => step.value === 'sale' && status.value?.providerId === 'volcengine-ark-beijing')
const saleCurrency = computed(() => purchase.value ? '' : status.value?.currency || '')
const canBind = computed(() => !!step.value && !needsTiers.value && current.value?.versionId && hasTextRates(current.value) &&
  (purchase.value || !saleCurrency.value || current.value.currency === saleCurrency.value))
const tokenRates = computed(() => {
  const rates = current.value?.rates || current.value || {}
  return [
    [tr('输入(未命中)'), rates.cacheMiss], [tr('缓存命中'), rates.cacheHit], [tr('输出'), rates.output],
    [tr('缓存写5m'), rates.cacheWrite], [tr('缓存写1h'), rates.cacheWrite1h],
  ]
})

function active() {
  return !disposed && allowed.value && adminSession.userId === userId && adminSession.mode === mode
}

function changed() {
  return new Error(tr('配置已变化，请刷新后重新确认。'))
}

// Publishing replaces the submit button. Binding replaces the entire step.
// Keep Tab moving from the new evidence, without taking focus back from another task.
async function focusPricing() {
  await nextTick()
  if (!active() || !props.visible) return
  const next = (warning.value?.$el || warning.value) || summary.value || cardForm.value?.querySelector('input:enabled') || heading.value
  if (!next) return
  const doc = next.ownerDocument
  if (doc.activeElement !== doc.body && doc.activeElement !== next.closest('dialog, .el-dialog, .el-drawer')) return
  next.focus({ preventScroll: true })
  next.scrollIntoView({ block: 'start' })
}

async function readiness() {
  const result = await controlApi.probeReadiness(target.endpointId, target.protocol, target.publicModel)
  if (!samePreparation(result, target) ||
      typeof result.purchaseReady !== 'boolean' || typeof result.saleReady !== 'boolean') {
    throw new Error(tr('线路或调用名已变化，请返回发布与交付重新检查。'))
  }
  return result
}

async function diagnosticTerms() {
  const history = await controlApi.listPricingHistory('teams', target.diagnosticTeamId)
  if (history.some(row => row.teamId !== target.diagnosticTeamId || !row.versionId ||
      typeof row.started !== 'boolean' || !Array.isArray(row.tags))) throw changed()
  return history.find(row => row.started)
}

function textRate(value) {
  return value != null && value !== '' && !isUnknownSentinel(value) ? String(value) : ''
}

function newDraft() {
  const price = purchase.value ? purchaseReference(target.modelId, cost.value.purchaseReference) : null
  referencePrice.value = price
  return {
    step: step.value,
    id: defaultCardId.value,
    currency: purchase.value ? price?.currency || 'CNY' : saleCurrency.value || cost.value.currency || '',
    multiplier: '1',
    cacheMiss: textRate(price?.cacheMiss),
    cacheHit: textRate(price?.cacheHit),
    output: textRate(price?.output),
    cacheWrite: textRate(price?.cacheWrite),
    cacheWrite1h: textRate(price?.cacheWrite1h),
  }
}

async function readCard(id) {
  current.value = null
  nextVersion.value = null
  selectedId.value = id
  if (!id) return
  const versions = await controlApi.listPricingHistory('cards', id)
  if (!active()) return
  if (!versions.length || versions.some(v => v.cardId !== id || !v.versionId || typeof v.started !== 'boolean')) throw changed()
  // The server orders by effective time and evaluates started against its own clock.
  current.value = versions.find(v => v.started)
  nextVersion.value = versions.findLast(v => !v.started)
}

async function chooseCard(id) {
  if (!active() || busy.value || !draft.value) return
  const next = id || ''
  creating.value = !next
  busy.value = true
  error.value = ''
  try {
    await readCard(next)
  } catch (e) {
    if (active()) error.value = e.message
  } finally {
    busy.value = false
    focusPricing()
  }
}

async function readPricing() {
  const [result, endpoints, diagnostics, choices, costs] = await Promise.all([
    readiness(), controlApi.listPricingHistory('endpoints', target.endpointId),
    controlApi.listPricingHistory('diagnostics', target.publicModel), controlApi.listPricingHistory('cards'),
    controlApi.getEndpointCosts(null, target.endpointId),
  ])
  if (!active()) return
  const endpoint = costs.find(row => row.endpointId === target.endpointId)
  if (!Array.isArray(endpoint?.publicModels) || endpoints.some(row => row.endpointId !== target.endpointId) ||
      diagnostics.some(row => row.publicModel !== target.publicModel || row.teamId !== target.diagnosticTeamId)) throw changed()
  const purchases = endpoints.filter(row => row.purpose === 'PURCHASE')
  const missingPurchase = !result.purchaseReady && !purchases.length
  status.value = result
  // Only the server knows whether a commercial rule actually matches this diagnostic payer.
  const missingSale = !purchaseOnly.value && !result.saleReady && result.saleRuleMatched === false &&
    result.authorized === true && !diagnostics.length
  if (!missingSale) step.value = missingPurchase ? 'purchase' : ''
  else if (!missingPurchase || !step.value) step.value = 'sale'
  cost.value = endpoint
  cards.value = choices
  const write = pending
  if (write && write.resource !== 'cards') {
    const history = write.resource === 'endpoints' ? purchases : diagnostics
    if (write.versionId && !history.length) throw new Error(tr('未读到绑定结果，请重新检查。'))
    pending = null
    if (write.versionId && history[0].versionId !== write.versionId) throw changed()
    if (write.versionId && result.purchaseReady && (result.saleReady || purchaseOnly.value)) {
      emit('complete')
      return
    }
  }
  if (!step.value || needsTiers.value) {
    draft.value = null
    pending = null
    return
  }
  if (!purchase.value) {
    if (!result.teamId || result.needsHold && !result.currency) throw new Error(tr('诊断团队或结算币种待核对，请返回发布与交付。'))
    terms.value = await diagnosticTerms()
    if (!active()) return
  }
  if (draft.value?.step !== step.value) {
    draft.value = newDraft()
    selectedId.value = ''
    creating.value = true
  } else if (saleCurrency.value) {
    draft.value.currency = saleCurrency.value
  }
  const created = write?.resource === 'cards' && write.step === step.value
  // An unanswered POST may not have reached Control. An empty, successful
  // read allows a manual create-only retry. A stamped version must be found.
  const id = created ? write.id : selectedId.value || draft.value.id.trim()
  const exists = choices.some(card => card.id === id)
  await readCard(exists || created && write.versionId ? id : '')
  if (!active()) return
  if (selectedId.value) creating.value = false
  pending = null
  if (created && write.versionId && current.value?.versionId !== write.versionId) throw changed()
}

async function reload() {
  try {
    await readPricing()
  } catch (e) {
    status.value = null
    if (active()) error.value = e.message
  }
  if (active()) emit('loaded')
}

async function refresh() {
  if (!active() || busy.value) return
  busy.value = true
  error.value = ''
  try {
    await reload()
  } finally {
    busy.value = false
  }
}

// Do not send another write to recover a lost response. Reopen the actual
// version and require a separate review of the card and scope before binding.
async function save(action) {
  busy.value = true
  emit('busy', true)
  try {
    await action()
  } finally {
    busy.value = false
    if (active()) emit('busy', false)
    focusPricing()
  }
}

async function publish(resource, params, payload, afterCreate = false) {
  error.value = ''
  try {
    const [check, latest] = await Promise.all([readiness(), purchase.value ? null : diagnosticTerms()])
    if (!active()) return
    if (purchase.value ? check.purchaseReady : check.saleReady || check.saleRuleMatched !== false || !check.authorized ||
        check.currency !== status.value.currency || latest?.versionId !== terms.value?.versionId) throw changed()
    pending = { resource, id: params.id, step: step.value }
    const stamp = await controlApi.publishPricing(resource, { ...params, createOnly: true }, payload)
    if (!stamp?.versionId) throw changed()
    pending.versionId = stamp.versionId
  } catch (e) {
    if (!active()) return
    if (!pending) status.value = null
    if (!pending || e.status >= 400 && e.status < 500) {
      pending = null
      if (e.status === 409) status.value = null
      if (afterCreate && e.status !== 401 && e.status !== 403) {
        await reload()
        if (active()) error.value = [tr('价格已保存，但未能绑定。请核对当前配置后再确认。'), e.message, error.value].filter(Boolean).join(' ')
        return
      }
      error.value = e.message
      return
    }
    error.value = tr('提交结果待确认，已重新查询现有版本。{0}', e.message)
  }
  if (!active()) return
  const warning = error.value
  error.value = ''
  await reload()
  if (active() && resource !== 'cards') emit('updated')
  if (warning) error.value = [warning, error.value].filter(Boolean).join(' ')
}

async function createCard(apply) {
  if (!active() || !status.value || !draft.value || !creating.value || needsTiers.value || selectedId.value || busy.value || pending) return
  try {
    const id = draft.value.id.trim()
    if (!id) throw new Error(tr('请填写价格方案编号'))
    if (cards.value.some(card => card.id === id)) return chooseCard(id)
    const payload = cardVersion(draft.value)
    checkedCurrency(payload.currency)
    if (!hasTextRates(payload)) throw new Error(tr('请填写两种输入和输出单价。免费请填 0，缓存写入可选。'))
    if (saleCurrency.value && payload.currency !== saleCurrency.value) throw new Error(tr('请使用诊断团队的结算币种 {0}。', saleCurrency.value))
    const approvedStep = step.value
    const termsVersion = terms.value?.versionId
    await save(async () => {
      await publish('cards', { id }, payload)
      if (!apply || !active() || error.value) return
      // Stop after a partial write if the payer, card, price or target changed.
      if (step.value !== approvedStep || current.value?.cardId !== id || nextVersion.value ||
          !canBind.value || termsVersion !== terms.value?.versionId) {
        error.value = tr('价格已保存，适用范围有变。尚未应用报价，请重新确认。')
        return
      }
      await bindCurrent(true)
    })
  } catch (e) {
    error.value = e.message
  }
}

function publishCard() {
  return createCard(false)
}

function saveAndBind() {
  return createCard(true)
}

async function bind() {
  if (!active() || !status.value || !draft.value || busy.value || pending || !canBind.value) return
  await save(bindCurrent)
}

function bindCurrent(afterCreate = false) {
  const params = { expectedCatalogRevision: target.catalogRevision, expectedCardVersionId: current.value.versionId }
  const cardId = current.value.cardId
  if (purchase.value) {
    return publish('endpoints', { id: target.endpointId, purpose: 'PURCHASE', ...params }, { mode: 'CARD', cardId }, afterCreate)
  }
  return publish('diagnostics', { id: target.publicModel, ...params }, {
    teamId: target.diagnosticTeamId, cardId, expectedTermsVersionId: terms.value?.versionId || null,
  }, afterCreate)
}

const fullPricing = computed(() => {
  const endpoint = purchase.value || !step.value && !status.value?.purchaseReady
  return routeHash('pricing', endpoint ? { tab: 'endpoints', endpointId: target.endpointId } :
    { tab: 'models', model: target.publicModel, teamId: target.diagnosticTeamId })
})

onMounted(refresh)
watch(() => props.visible, shown => { if (shown) refresh() })
onBeforeUnmount(() => { disposed = true })
</script>

<template>
  <div class="pricing-preparation" :aria-busy="busy">
    <ElAlert v-if="!allowed" type="warning" :closable="false" show-icon>{{ tr('请联系{0}管理员。', tr('价目与定价')) }}</ElAlert>
    <section v-else>
      <header>
        <div class="row">
          <ElTag :type="status?.purchaseReady ? 'success' : purchase ? 'primary' : 'info'" effect="light" size="small">
            <span class="tag-inline"><CheckCircle2 v-if="status?.purchaseReady" :size="13" />{{ tr('接入点采购价') }}</span>
          </ElTag>
          <ElTag v-if="!purchaseOnly" :type="status?.saleReady ? 'success' : step === 'sale' ? 'primary' : 'info'" effect="light" size="small">
            <span class="tag-inline"><CheckCircle2 v-if="status?.saleReady" :size="13" />{{ tr('诊断报价') }}</span>
          </ElTag>
        </div>
        <div class="row">
          <ElButton class="btn btn-sm" native-type="button" :disabled="busy || checking" :aria-busy="busy || checking" @click="emit('recheck')">
            <RefreshCw :size="14" :class="{ spin: busy || checking }" />{{ tr('刷新状态') }}
          </ElButton>
          <a v-if="packages.contracts || purchase" class="btn btn-sm" :href="fullPricing" target="_blank" rel="opener">{{ tr('打开完整定价') }}<ArrowUpRight :size="14" /></a>
        </div>
      </header>
      <div class="pricing-body">
        <ElAlert v-if="error" ref="warning" tabindex="-1" type="warning" :closable="false" show-icon role="alert">
          <div class="row">
            <span>{{ error }}</span>
            <ElButton v-if="!status || pending" class="btn btn-sm" native-type="button" :disabled="busy || checking" :aria-busy="busy || checking"
              @click="pending ? refresh() : emit('recheck')">
              <RefreshCw :size="14" />{{ tr('重新检查') }}
            </ElButton>
          </div>
        </ElAlert>
        <p v-if="busy" role="status" class="loading-note">{{ tr('正在核对…') }}</p>
        <template v-if="status">
          <ElAlert v-if="!status.purchaseReady && step !== 'purchase'" type="warning" :closable="false" show-icon>
            {{ tr('该接入点已有采购绑定或预约，未作更改。请在接入点采购价中核对。') }}
          </ElAlert>
          <ElAlert v-if="!purchaseOnly && !status.saleReady && !step" type="warning" :closable="false" show-icon>
            {{ !status.authorized ? tr('请先核对诊断团队的调用权限。') : tr('已有适用报价或预约，未作更改。请核对币种、单价和折扣。') }}
          </ElAlert>
          <p v-if="purchaseOnly" class="sub">{{ tr('内部部门只统计用量和采购成本，无需对客报价。') }}</p>
          <p v-else-if="status.purchaseReady && status.saleReady" role="status">{{ tr('采购价和诊断团队适用的报价已就绪。') }}</p>
          <ElAlert v-if="needsTiers" type="warning" :closable="false" show-icon>{{ tr('方舟对客报价需要分级单价，请打开完整定价核对价目卡和报价策略。') }}</ElAlert>
          <template v-else-if="step && draft?.step === step">
            <div>
              <h2 ref="heading" tabindex="-1">{{ purchase ? tr('采购成本') : tr('诊断报价') }} · <span class="mono">{{ purchase ? (packages.routing ? target.endpointId : target.upstreamModel) : target.publicModel }}</span></h2>
              <p v-if="purchase" class="sub">
                {{ tr('生效后，此线路的新请求按该单价核算采购成本。涉及调用名：{0}。', cost.publicModels.join(tr('、')) || target.publicModel) }}
                <strong v-if="cost.saleMode === 'COST_PLUS'">{{ tr('该接入点的采购加成报价也会随之变化。') }}</strong>
              </p>
              <p v-else class="sub">
                <ElTooltip :content="status.teamId || ''" :disabled="!status.teamId">
                  <span tabindex="0">{{ teamLabel({ name: status.teamName, diagnostic: true }) }}</span>
                </ElTooltip>
                <ElTag type="info" effect="light" size="small">{{ tr('内置') }}</ElTag>
                <span v-if="saleCurrency"> · {{ tr('结算币种 {0}', saleCurrency) }}</span>
                <br />{{ tr('只为此诊断团队补价，沿用已有折扣。客户、游客报价和授权不变。') }}
                {{ tr('如有适用的常规报价，将优先使用。') }}
              </p>
            </div>
            <ElAlert v-if="adminSession.sitePreset === 'internal' && step === 'sale'" type="info" :closable="false" show-icon>
              {{ tr('诊断团队需要预留资金，请单独核对它的报价。内部部门仍不收费。') }}
            </ElAlert>
            <div v-if="cards.length" class="field">
              <label for="preparation-card">{{ tr('复用已有价格') }}</label>
              <div class="row">
                <ElSelect
                  id="preparation-card"
                  class="prep-select"
                  clearable
                  :model-value="selectedId"
                  :disabled="busy"
                  :placeholder="tr('可选，留空则在下方新建价格')"
                  :aria-label="tr('复用已有价格')"
                  popper-class="zw-select-popper"
                  :teleported="false"
                  @change="chooseCard"
                  @clear="chooseCard('')"
                >
                  <ElOption v-for="card in cards" :key="card.id" :value="card.id" :label="card.id" />
                </ElSelect>
                <ElButton v-if="selectedId" class="btn btn-sm" native-type="button" :disabled="busy" @click="chooseCard('')">{{ tr('新建价格') }}</ElButton>
              </div>
            </div>
            <form v-if="creating && !selectedId" ref="cardForm" :inert="busy" @submit.prevent="saveAndBind">
              <p v-if="purchase && referencePrice" class="sub" role="status">
                {{ tr('已预填{0}，请按供货合同核对后保存。', referencePrice.basis()) }}
              </p>
              <PricingCardFields :key="step" :card-form="draft" require-text :fixed-currency="saleCurrency"
                :default-id="defaultCardId" :error="error">
                <div class="field">
                  <label for="preparation-id">{{ tr('价格方案编号') }}</label>
                  <HistoryFilter v-model="draft.id" input-id="preparation-id" :label="tr('价格方案编号')" required />
                </div>
              </PricingCardFields>
              <div class="row">
                <ElButton class="btn btn-primary" native-type="submit" :disabled="busy">
                  {{ cards.some(card => card.id === draft.id.trim())
                    ? tr('查看已有价格')
                    : purchase
                      ? tr('保存并应用采购价')
                      : tr('保存并应用诊断报价') }}
                </ElButton>
              </div>
            </form>
            <template v-else-if="current">
              <div ref="summary" class="summary" tabindex="-1">
                <div class="row">
                  <strong class="mono">{{ current.cardId }}</strong>
                  <ElTag type="info" effect="light" size="small">{{ current.currency }} ×{{ current.multiplier }}</ElTag>
                  <ElTooltip :content="current.effectiveAt || ''" :disabled="!current.effectiveAt">
                    <span class="sub" tabindex="0">{{ tr('生效时间') }} {{ fmtTime(current.effectiveAt) }}</span>
                  </ElTooltip>
                  <ElTooltip v-if="packages.contracts" :content="current.versionId || ''" :disabled="!current.versionId">
                    <span class="sub mono" tabindex="0">{{ tr('版本 {0}', current.versionId.slice(-8)) }}</span>
                  </ElTooltip>
                </div>
                <span class="sub">{{ tr('文本单价（每百万 Token）') }}</span>
                <div class="row">
                  <span v-for="[label, value] in tokenRates" :key="label">
                    {{ label }} <strong class="num">{{ isUnknownSentinel(value) ? tr('未配置') : formatExactDecimal(value) }}</strong>
                  </span>
                </div>
                <span v-for="(value, key) in current.rates?.native || current.nativeRates" :key="key">
                  {{ formatNativeMetric(key) }} <strong class="num">{{ formatExactDecimal(value) }}</strong>
                </span>
                <p class="sub">{{ tr('生效后将跟随该价格方案的后续更新。') }}
                  <strong v-if="nextVersion">{{ tr('下个版本将于 {0} 生效。', fmtTime(nextVersion.effectiveAt)) }}</strong>
                </p>
              </div>
              <ElAlert v-if="!hasTextRates(current)" type="warning" :closable="false" show-icon>{{ tr('该价格缺少文本单价，请换选或新建价格。') }}</ElAlert>
              <ElAlert v-else-if="saleCurrency && current.currency !== saleCurrency" type="warning" :closable="false" show-icon>
                {{ tr('请使用诊断团队的结算币种 {0}。', saleCurrency) }}
              </ElAlert>
              <div class="row">
                <ElButton class="btn btn-primary" native-type="button" :disabled="busy || !canBind" @click="bind">
                  {{ purchase ? tr('确认绑定采购价') : tr('确认绑定诊断报价') }}
                </ElButton>
              </div>
            </template>
            <ElAlert v-else-if="selectedId && !busy && !error" type="warning" :closable="false" show-icon>{{ tr('所选价格尚未生效，请换选或新建价格。') }}</ElAlert>
          </template>
        </template>
      </div>
    </section>
  </div>
</template>

<style scoped>
header, .row { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); }
.tag-inline { display: inline-flex; align-items: center; gap: var(--space-2); }
header { justify-content: space-between; }
a { text-decoration: none; }
section, .pricing-body, form, .summary { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-4); }
.pricing-body p { margin: 0; }
.pricing-body h2 { margin: 0 0 var(--space-2); font-size: var(--font-size-14); }
.row .prep-select { flex: 1 1 200px; width: min(360px, 100%); max-width: 100%; }
.field .btn { align-self: flex-start; }
.row .btn-primary { margin-left: auto; }
.summary { padding: var(--space-5); gap: var(--space-3); background: var(--surface-subtle); border-radius: var(--radius-md); }
.summary .row { column-gap: var(--space-5); }
</style>
