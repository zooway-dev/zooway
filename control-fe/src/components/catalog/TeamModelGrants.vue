<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Save } from 'lucide-vue-next'
import { tr } from '../../i18n/index.js'
import { adminSession, controlApi, hasAnyPerm, hasPerm } from '../../api/client.js'
import { ordinaryTeam } from '../../utils/firstSteps.js'
import { compareDecimalStrings, formatExactDecimal } from '../../utils/format.js'
import { chargeText } from '../../utils/guideReceipt.js'
import { routeHash } from '../../utils/routeContext.js'
import { usableQuote } from '../../utils/storefront.js'
import { explicitDiagnostics } from '../../utils/teamLabel.js'
import { ElAlert, ElButton, ElCheckbox, ElInput, ElPopconfirm, ElTag } from '../../utils/ui.js'
import { useWorkspace } from '../../utils/workspace.js'
import CatalogPicker from './CatalogPicker.vue'
import { containsModelSecret } from './catalogOptions.js'
import { publicationPage } from './routingChoices.js'

const props = defineProps({ team: { type: Object, required: true }, addModel: String, previewProtocol: String })
const emit = defineEmits(['updated', 'toast', 'busy', 'verified', 'cancel'])
const packages = useWorkspace()
const showContracts = computed(() => adminSession.sitePreset === 'b2b' || packages.value.contracts)
const canBrowse = computed(() => hasAnyPerm(['catalog', 'audit']))
const vendorId = ref('')
const onlySelected = ref(false)
const original = ref([...(props.team.models || [])])
const explicit = ref([...original.value])
const clearing = ref(false)
const saveDisabled = computed(() => busy.value || !!conflict.value || !hasPerm('accounts') || !!text.value.trim())
const clearMessage = computed(() => props.team.diagnostic
  ? tr('将清空诊断团队的 {0} 项授权。恢复授权前，管理员将无法体检或试调模型。', original.value.length)
  : tr('将清空团队「{0}」的 {1} 项单独授权。其他来源授予的权限可能仍然有效。', props.team.name || props.team.id, original.value.length))
const conflict = ref(null)
const selectedItems = computed(() => explicit.value.map(id => ({ id })))
const effective = computed(() => props.team.effectiveModels)
const pasteOpen = ref(false)
const text = ref('')
const unmatched = ref([])
const busy = ref(false)
const error = ref('')
let disposed = false
onBeforeUnmount(() => { disposed = true })
watch([explicit, text], () => { clearing.value = false }, { deep: true, flush: 'sync' })

// This view is hypothetical. Never copy the preview into current authorizations.
const proposed = computed(() => !!props.addModel && (adminSession.sitePreset === 'b2b' || props.previewProtocol !== undefined))
const canPrice = computed(() => hasPerm('accounts') && hasAnyPerm(['pricing', 'audit']))
const preview = ref(null)
const reading = ref(false)
const plan = computed(() => proposed.value && canPrice.value && props.previewProtocol &&
  ordinaryTeam(props.team, { teamId: props.team.id }, Date.now(), 'b2b')
  ? { targetMode: 'proposed_team_grant', teamId: props.team.id, publicModel: props.addModel, api: props.previewProtocol } : null)
const proposedModel = computed(() => preview.value?.models?.find(row => row.publicModel === props.addModel))
const proposedRoute = computed(() => proposedModel.value?.apis?.find(row => row.api === props.previewProtocol))
const previewIssue = computed(() => proposedModel.value?.reasons?.[0] || proposedRoute.value?.reasons?.[0] ||
  proposedRoute.value?.endpoints?.find(row => row.admissionIssues?.length)?.admissionIssues[0])
const grantReady = computed(() => plan.value && typeof preview.value?.grantRevision === 'string' &&
  preview.value.grantRevision.trim() && !previewIssue.value && proposedModel.value?.authorized === true &&
  proposedModel.value.ruleId && proposedRoute.value?.endpoints?.length && proposedRoute.value.endpoints.every(row =>
    usableQuote(row, preview.value.settlementCurrency) && compareDecimalStrings(row.saleAmount, '0') >= 0 &&
    compareDecimalStrings(row.purchaseAmount, '0') >= 0))

function saleRate(row, key) {
  const value = row.saleUnitRates?.[key]
  return row.currency && compareDecimalStrings(value, '0') >= 0 ? formatExactDecimal(value, row.currency) : tr('未确认')
}

let reviewRevision = 0
async function reviewPrice() {
  const request = ++reviewRevision
  const input = plan.value
  preview.value = null
  reading.value = Boolean(input)
  error.value = ''
  if (!input) return
  try {
    const result = await controlApi.pricingPreview(input)
    if (disposed || request !== reviewRevision) return
    if (result?.targetMode !== input.targetMode || result.teamId !== input.teamId) throw new Error(tr('团队信息待确认。'))
    preview.value = result
  } catch (e) {
    if (!disposed && request === reviewRevision) error.value = e.message
  } finally {
    if (request === reviewRevision) reading.value = false
  }
}
watch(plan, reviewPrice, { immediate: true })

function restoreGrants() {
  if (!conflict.value || busy.value) return
  explicit.value = [...conflict.value]
  original.value = [...conflict.value]
  conflict.value = null
  error.value = ''
}

function vendors(params) {
  return controlApi.listCatalog('vendors', params)
}

function publications(params) {
  return publicationPage(vendorId.value ? { ...params, vendorId: vendorId.value } : params)
}

function removeGrant(id) {
  explicit.value = explicit.value.filter(name => name !== id)
}

function parseNames(input) {
  return [...new Set(input.replaceAll('，', ',').replaceAll('\n', ',').replaceAll('\r', ',')
    .split(',').map(name => name.trim()).filter(Boolean))]
}

async function checkNames() {
  if (busy.value || !hasPerm('accounts')) return
  const existing = new Set(explicit.value)
  const names = parseNames(text.value).filter(name => !existing.has(name))
  if (names.some(containsModelSecret)) {
    text.value = names.filter(name => !containsModelSecret(name)).join('\n')
    error.value = tr('请勿输入完整 API Key。')
    unmatched.value = []
    return
  }
  error.value = ''
  busy.value = true
  try {
    const missing = []
    // Check exact publication names, including aliases. Bound simultaneous requests for large pastes.
    for (let i = 0; i < names.length; i += 6) {
      if (disposed || !hasPerm('accounts')) return
      const batch = names.slice(i, i + 6)
      const matches = await Promise.all(batch.map(name => {
        if (name.length > 256 || name.split('/').some(s => !s || s === '.' || s === '..')) return null
        return canBrowse.value ? controlApi.catalogChoice('publications', name) : { publicModel: name }
      }))
      matches.forEach((entry, index) => {
        if (entry) existing.add(entry.publicModel)
        else missing.push(batch[index])
      })
    }
    if (disposed) return
    explicit.value = [...existing]
    unmatched.value = missing
    text.value = missing.join('\n')
    pasteOpen.value = missing.length > 0
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}

async function saveModels(confirmClear = false) {
  if (props.team.diagnostic && (!explicitDiagnostics(props.team) || props.addModel)) return
  if (disposed || busy.value || conflict.value || !hasPerm('accounts') || text.value.trim()) return
  const id = props.team.id
  const addition = props.addModel
  if (proposed.value && (!grantReady.value || reading.value)) return
  const allowed = ordinaryTeam(props.team, { teamId: id }, Date.now())
  if (addition && (!hasPerm('catalog') || !allowed ||
    !Array.isArray(props.team.models) || !Array.isArray(effective.value) ||
    original.value.includes(addition) || effective.value.includes(addition))) return
  // Quick delivery reviews exactly one addition. Never copy effective grants into the explicit list.
  const models = addition ? [...original.value, addition] : [...explicit.value]
  if (!models.length && original.value.length && !(clearing.value && confirmClear === true)) {
    clearing.value = true
    return
  }
  clearing.value = false
  busy.value = true
  if (addition) emit('busy', true)
  error.value = ''
  let saved = false
  try {
    const options = { expectedModels: original.value }
    if (proposed.value) {
      const input = plan.value
      const revision = preview.value.grantRevision
      await reviewPrice()
      if (disposed || !grantReady.value || !hasPerm('catalog') || input.teamId !== props.team.id ||
          input.publicModel !== props.addModel || input.api !== props.previewProtocol) return
      if (revision !== preview.value.grantRevision) {
        error.value = tr('报价或授权条件已变化，请核对新预览后再确认。')
        return
      }
      options.grantPreview = { publicModel: addition, api: input.api, revision }
    }
    await controlApi.setTeamModels(id, models, options)
    saved = true
    if (disposed || !hasPerm('accounts')) return
    const detail = await controlApi.getTeam(id)
    if (disposed || !hasPerm('accounts')) return
    if (detail?.id !== id || !Array.isArray(detail.models) || !Array.isArray(detail.effectiveModels)) {
      throw new Error(tr('暂时无法取得生效清单。'))
    }
    if (addition) {
      emit('verified', detail)
      return
    }
    original.value = [...detail.models]
    explicit.value = [...detail.models]
    emit('updated', id, detail.models, detail.effectiveModels)
    emit('toast', tr('团队显式模型授权已更新'))
  } catch (e) {
    if (disposed) return
    if (addition) {
      emit('verified', null, saved ? tr('授权变更已提交，回读失败，请重新查询准入状态。{0}', e.message) : e.message)
      return
    }
    if (saved) {
      original.value = [...models]
      emit('updated', id, models, undefined)
    } else if (e.status === 409 && hasPerm('accounts')) {
      const latest = await controlApi.getTeam(id).catch(() => null)
      if (disposed || !hasPerm('accounts') || latest?.id !== id || !Array.isArray(latest.models)) {
        error.value = tr('团队或模型授权已变化，请刷新后重新核对。')
        return
      }
      conflict.value = [...latest.models]
      emit('updated', id, latest.models, latest.effectiveModels)
    }
    error.value = saved ? tr('授权变更已提交，回读失败，请重新查询准入状态。{0}', e.message) : e.message
  } finally {
    busy.value = false
    if (addition) emit('busy', false)
  }
}
</script>

<template>
  <div v-if="addModel" class="grant-editor">
    <div class="grant-list">
      <ElTag type="primary" effect="light" size="small" class="mono">+ {{ addModel }}</ElTag>
      <span class="sub">{{ tr('保留原有 {0} 项单独授权。仅添加此调用名，保存后核对实际生效范围。', original.length) }}</span>
    </div>
    <template v-if="proposed">
      <strong>{{ tr('授权后报价预览 · 尚未授权') }} · {{ previewProtocol }}</strong>
      <span v-if="!canPrice" class="sub">{{ tr('请联系{0}管理员。', tr('价目与定价')) }}</span>
      <span v-else-if="reading" class="sub" role="status">{{ tr('正在核对…') }}</span>
      <template v-else>
        <span class="sub">{{ tr('报价按 1,000 输入和 500 输出 Token 试算，最终以实际准入为准。') }}</span>
        <div v-for="(row, index) in proposedRoute?.endpoints" :key="row.endpointId" class="sub">
          <strong>{{ packages.routing ? row.endpointId : tr('候选线路 {0}', index + 1) }}</strong> · {{ tr('每百万 Token 对客价 · 输入 {0} · 输出 {1}', saleRate(row, 'cacheMiss'), saleRate(row, 'output')) }}
          · {{ tr('试算采购 {0} · 对客 {1}', chargeText(row.priceSource === 'DEFAULT_ZERO' ? 'missing_card' : 'priced', row.purchaseAmount, row.purchaseCurrency), chargeText('priced', row.saleAmount, row.currency)) }}
        </div>
        <ElAlert v-if="error || !grantReady" type="warning" :closable="false" show-icon>
          {{ error || previewIssue || tr('检查目标授权、候选线路、价格及准入限制。') }}
        </ElAlert>
      </template>
    </template>
    <div class="grant-controls">
      <ElButton type="primary" size="small" native-type="button" :disabled="busy || !hasPerm('accounts') || proposed && !grantReady" @click="saveModels">
        <Save :size="14" />{{ tr('保存授权') }}
      </ElButton>
      <template v-if="proposed && canPrice">
        <ElButton size="small" native-type="button" :disabled="busy || reading" @click="reviewPrice">{{ tr('重新检查') }}</ElButton>
        <a class="btn btn-sm" target="_blank" rel="opener"
          :href="routeHash('pricing', { tab: 'models', model: addModel, teamId: team.id })">{{ tr('打开完整定价') }}</a>
      </template>
      <ElButton size="small" native-type="button" :disabled="busy" @click="emit('cancel')">{{ tr('取消') }}</ElButton>
    </div>
  </div>
  <div v-else class="card-body grant-editor">
    <div class="grant-controls">
      <CatalogPicker v-if="canBrowse" v-model="vendorId" :label="tr('模型厂商')" :empty-label="tr('全部厂商')"
        :disabled="busy || onlySelected" :load-page="vendors" />
      <CatalogPicker :key="onlySelected ? 'selected' : vendorId" v-model="explicit" :label="tr('选择授权模型')"
        :items="selectedItems" :load-page="canBrowse && !onlySelected ? publications : undefined" :disabled="busy" />
      <ElCheckbox v-if="canBrowse" v-model="onlySelected" class="inline-check" :disabled="busy">
        {{ tr('仅看已选') }}
      </ElCheckbox>
      <ElButton native-type="button" :disabled="busy" :aria-expanded="pasteOpen || !!text.trim()" :aria-controls="'paste-models-' + team.id" @click="pasteOpen = !pasteOpen">{{ tr('批量粘贴') }}</ElButton>
      <ElPopconfirm v-if="!explicit.length && original.length" :key="team.id" :title="clearMessage"
        :disabled="saveDisabled" :confirm-button-text="tr('确认清空授权')" :cancel-button-text="tr('取消')"
        @before-show="saveModels()" @confirm="saveModels(true)" @hide="clearing = false">
        <template #reference>
          <ElButton type="primary" :disabled="saveDisabled">
            <Save :size="14" :stroke-width="1.8" />{{ tr('保存授权') }}
          </ElButton>
        </template>
      </ElPopconfirm>
      <ElButton v-else type="primary" :disabled="saveDisabled" @click="saveModels()">
        <Save :size="14" :stroke-width="1.8" />{{ tr('保存授权') }}
      </ElButton>
    </div>
    <ElAlert v-if="conflict" type="warning" :closable="false" show-icon>
      {{ tr('已保存的授权发生变化。最新清单为 {0}。', conflict.join(tr('、')) || tr('无')) }}
      <ElButton size="small" native-type="button" @click="restoreGrants">{{ tr('放弃草稿并载入最新授权') }}</ElButton>
    </ElAlert>
    <div v-if="!canBrowse" class="sub">{{ tr('无模型浏览权限。请粘贴准确的公开模型名，保存前无法核对发布状态。') }}</div>
    <div v-if="pasteOpen || text.trim()" :id="'paste-models-' + team.id" class="paste-models">
      <ElInput v-model="text" type="textarea" :rows="3" class="mono" :disabled="busy" :aria-label="tr('批量粘贴')"
        :placeholder="tr('每行一个公开模型名，也可用逗号分隔。')" @input="unmatched = []" />
      <div class="grant-controls">
        <ElButton native-type="button" size="small" :disabled="busy || !text.trim()" @click="checkNames">{{ tr('加入已选') }}</ElButton>
        <ElButton native-type="button" size="small" :disabled="busy" @click="text = ''; unmatched = []; pasteOpen = false">{{ tr('取消') }}</ElButton>
        <span v-if="unmatched.length" class="sub" role="alert">{{ tr('有 {0} 项未匹配，已保留在输入框中。其余项已选中。', unmatched.length) }}</span>
      </div>
    </div>
    <ElAlert v-if="error" type="warning" :closable="false" show-icon>{{ error }}</ElAlert>
    <div v-if="explicit.length" class="grant-list">
      <ElTag v-for="name in explicit" :key="name" type="info" effect="light" size="small" class="mono grant-chip" :closable="!busy"
        :aria-label="tr('移除 {0}', name)" @close="removeGrant(name)">{{ name }}</ElTag>
    </div>
    <div class="grant-effective">
      <strong>{{ tr('当前生效的模型') }}</strong>
      <ElTag v-if="effective" type="info" effect="light" size="small" class="num">{{ effective.length }}</ElTag>
      <ElTag v-if="team.pricingGroup || team.groupId" type="info" effect="light" size="small">{{ showContracts ? team.pricingGroup || team.groupId : tr('已分组') }}</ElTag>
      <p v-if="team.diagnostic" class="sub">{{ tr('诊断团队只能使用单独授权且符合访问限制的模型。向全部团队开放不会增加诊断权限。') }}</p>
      <p v-else-if="showContracts" class="sub">{{ tr('含单独授权和向全部团队开放的模型。仍须符合客户组或合同标签限制，且至少有一个可用接入点。') }}</p>
      <p v-else class="sub">{{ tr('含单独授权和向全部团队开放的模型。保存授权不会解除已有访问限制，仍需至少一条可用线路。') }}</p>
      <div v-if="effective?.length" class="grant-list">
        <ElTag v-for="name in effective" :key="name" type="success" effect="light" size="small" class="mono">{{ name }}</ElTag>
      </div>
      <span v-else-if="!effective" class="sub">{{ tr('暂时无法取得生效清单。') }}</span>
    </div>
  </div>
</template>

<style scoped>
.grant-editor, .paste-models { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); }
.grant-controls, .grant-list { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); }
.grant-controls > :deep(.catalog-picker) { flex: 1 1 162px; min-width: 0; }
.grant-controls .el-button, .inline-check { flex: none; white-space: nowrap; }
.grant-list { gap: var(--space-2); max-height: 150px; overflow-y: auto; }
.grant-list .el-tag { max-width: 100%; height: auto; white-space: normal; overflow-wrap: anywhere; text-align: left; }
.grant-effective { border-top: 1px solid var(--border); padding-top: var(--space-3); font-size: var(--font-size-13); }
.grant-effective .el-tag { margin-left: var(--space-2); }
.grant-effective .sub { margin: var(--space-2) 0; }
</style>
