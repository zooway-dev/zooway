<script setup>
import { tr } from '../../i18n/index.js'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { controlApi, fmtTime, hasPerm } from '../../api/client.js'
import ContextTip from '../ContextTip.vue'

import CatalogPicker from './CatalogPicker.vue'
import { endpointPage, publicationPage, teamPage } from './routingChoices.js'

const { tab } = defineProps({ tab: String })
const emit = defineEmits(['toast', 'navigate'])

// Channel Health tab
const healthRows = ref([])
const healthLoading = ref(false)
const rotating = reactive(new Set())
let healthRevision = 0
let batchRevision = 0
let disposed = false

// Kimi Prepaid Batch tab
const pbForm = reactive({ teamId: '', publicModel: '', endpointId: '' })
const batchModel = ref('')
const incomplete = computed(() => !pbForm.teamId.trim() || !pbForm.publicModel || !pbForm.endpointId)
const pbResult = ref(null)
const pbBusy = ref(false)

// The API keys each issue by the field that needs attention. Keep those keys
// and the original response intact, including explanations for newer fields.
const batchReasons = {
  get 'publication.active'() { return tr('请启用此公开模型。') },
  get 'publication.endpoints'() { return tr('请将此 Batch 接入点关联到公开模型。') },
  get 'publication.apiEndpoints.openai-batch'() { return tr('请将此接入点加入 Batch 路由。') },
  get 'endpoint.enabled'() { return tr('请启用此 Batch 接入点。') },
  get 'endpoint.approvedProtocols'() { return tr('请等待 Protocol 完成 openai-batch 校验。') },
  get 'team.modelAccess'() { return tr('请向该团队开放公开模型及对应受众权限。') },
  get 'team.wallet'() { return tr('请配置团队预付钱包。') },
  get 'model.contextWindow'() { return tr('请设置模型上下文窗口。') },
  get 'model.maxOutputTokens'() { return tr('请设置模型最大输出 Token 数。') },
  get 'sale.rule'() { return tr('请发布匹配该团队和公开模型的对客定价规则。') },
  get 'sale.price'() { return tr('请为此 Batch 路由发布生效的对客价格。') },
  get 'sale.rates.cacheHit'() { return tr('请设置缓存命中输入单价。') },
  get 'sale.rates.cacheMiss'() { return tr('请设置缓存未命中输入单价。') },
  get 'sale.rates.output'() { return tr('请设置输出单价。') },
  get 'sale.discount'() { return tr('请为该团队所属客户组发布折扣。') },
  get 'sale.currency'() { return tr('团队对客价与预付钱包必须使用相同币种。') },
}

async function loadHealth() {
  const current = ++healthRevision
  healthLoading.value = true
  try {
    const res = await controlApi.listChannelHealth()
    if (current !== healthRevision) return
    healthRows.value = Array.isArray(res) ? res : (res?.items || [])
  } catch (e) {
    if (current !== healthRevision) return
    healthRows.value = []
    emit('toast', e.message, 'danger')
  } finally {
    if (current === healthRevision) healthLoading.value = false
  }
}

async function markRotated(row) {
  if (!hasPerm('catalog') || rotating.has(row.endpointId)) return
  rotating.add(row.endpointId)
  try {
    await controlApi.markChannelCredentialRotated(row.endpointId, row.epoch ?? 0)
    if (disposed) return
    if (tab === 'health') await loadHealth()
    emit('toast', tr('已标记 {0} 凭据轮换，进入半开恢复/重置冷却', row.endpointId))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    rotating.delete(row.endpointId)
  }
}

function chooseTeam(id) {
  if (id === pbForm.teamId) return
  pbForm.teamId = id
  choosePublication({ id: '', modelId: '' })
}

function choosePublication({ id, modelId }) {
  if (id === pbForm.publicModel && modelId === batchModel.value) return
  pbForm.publicModel = id
  batchModel.value = modelId
  chooseEndpoint('')
}

function chooseEndpoint(id) {
  batchRevision++
  pbResult.value = null
  pbForm.endpointId = id
}

function batchEndpointPage(filters) {
  if (!batchModel.value) return { items: [], total: 0 }
  return endpointPage({ ...filters, kimiBatchModelId: batchModel.value })
}

// Pickers fetch a fresh page when opened. Refresh the inspection only for an existing selection.
async function loadPrepaidBatchOptions() {
  if (pbBusy.value || !pbForm.publicModel) return
  const current = ++batchRevision
  try {
    const item = await controlApi.catalogChoice('publications', pbForm.publicModel)
    if (current !== batchRevision) return
    choosePublication({ id: item?.publicModel || '', modelId: item?.modelId || '' })
    if (!incomplete.value) await prepaidBatch('check')
  } catch (e) {
    if (current === batchRevision) emit('toast', e.message, 'danger')
  }
}

watch(() => tab, (_, previous) => {
  if (previous === 'health') {
    healthRevision++
    healthLoading.value = false
  }
  if (previous === 'prepaidBatch') batchRevision++
})

onBeforeUnmount(() => {
  disposed = true
  healthRevision++
  batchRevision++
})

async function prepaidBatch(action) {
  if (pbBusy.value || (action !== 'check' && !hasPerm('catalog'))) return
  const target = [pbForm.teamId.trim(), pbForm.publicModel.trim(), pbForm.endpointId.trim()]
  if (target.includes('')) {
    emit('toast', tr('请填写团队、公开模型和 Batch Endpoint ID'), 'warn')
    return
  }
  const current = ++batchRevision
  pbBusy.value = true
  let saved = false
  try {
    if (action === 'enable' || action === 'disable') {
      if (action === 'enable') await controlApi.savePrepaidBatch(...target)
      else await controlApi.deletePrepaidBatch(...target)
      if (current !== batchRevision) return
      saved = true
      pbResult.value = null
    }
    const result = await controlApi.getPrepaidBatch(...target)
    if (current !== batchRevision) return
    pbResult.value = result
    if (action === 'enable') emit('toast', tr('Kimi 预付 Batch 授权已开启'))
    if (action === 'disable') emit('toast', tr('Kimi 预付 Batch 授权已停用'))
  } catch (e) {
    if (current !== batchRevision) return
    if (saved) emit('toast', tr('授权变更已提交，回读失败，请重新查询准入状态。{0}', e.message), 'warn')
    else emit('toast', e.message, 'danger')
  } finally {
    pbBusy.value = false
  }
}

defineExpose({ loadHealth, healthLoading, loadPrepaidBatchOptions })
</script>

<template>
  <!-- Channel Health & Cooldown Tab -->
  <div v-if="tab === 'health'" class="card">
    <div class="card-header">
      <div>
        <h3 style="display: inline-flex; align-items: center; gap: 6px">
          <span>{{ tr('渠道熔断与凭据冷却状态') }}</span>
          <ContextTip
            :title="tr('熔断态、冷却期与 Epoch 说明')"
            :sections="[
              {
                heading: tr('常见状态含义'),
                items: [
                  tr('CLOSED / HEALTHY：通道健康，正常参与选路。'),
                  tr('HALF_OPEN（半开探测）：冷却到期后由唯一租约放行少量探活请求，成功即自动恢复。'),
                  tr('CREDENTIAL_DISABLED：上游返回 401/403 凭据失效，自动踢出选路；需先到「出站与信息隔离」或环境变量更换新 API Key，再点击「标记凭据已轮换」解除禁用。'),
                ],
              },
              {
                heading: tr('什么是 Epoch？'),
                items: [tr('每次凭据轮换或人工复位会递增 epoch 乐观锁版本，防止并发误覆盖。')],
              },
            ]"
          />
        </h3>
        <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ tr('查看各 Endpoint 健康态、连续失败与冷却截止时间；轮换凭据后可一键复位并去调试台验证恢复。') }}</div>
      </div>
    </div>
    <div class="table-wrap">
      <table class="data-table">
        <thead>
          <tr>
            <th>Endpoint ID</th>
            <th>{{ tr('状态 / Epoch') }}</th>
            <th>{{ tr('连续失败') }}</th>
            <th>{{ tr('冷却截止') }}</th>
            <th>{{ tr('最近错误 / 原因') }}</th>
            <th style="text-align: right">{{ tr('恢复操作') }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="h in healthRows" :key="h.endpointId">
            <td class="mono" style="font-weight: 600">{{ h.endpointId }}</td>
            <td style="white-space: nowrap">
              <span class="badge" :class="h.state === 'CLOSED' || h.state === 'HEALTHY' ? 'badge-ok' : h.state === 'HALF_OPEN' ? 'badge-warn' : 'badge-danger'">{{ h.state }}</span>
              <span class="badge mono" style="margin-left: 5px">epoch {{ h.epoch ?? 0 }}</span>
            </td>
            <td class="num">{{ h.consecutiveFailures ?? 0 }}</td>
            <td class="num" style="white-space: nowrap">{{ h.cooldownUntil ? fmtTime(h.cooldownUntil) : '—' }}</td>
            <td class="mono" style="font-size: 12px; max-width: 280px; word-break: break-word">{{ h.lastError || h.reason || '—' }}</td>
            <td style="text-align: right; white-space: nowrap">
              <button v-if="h.state === 'CREDENTIAL_DISABLED'" class="btn btn-sm" style="margin-right: 4px" type="button" @click="emit('navigate', 'outbound')">{{ tr('去改出站凭据') }}</button>
              <button class="btn btn-sm" style="margin-right: 4px" type="button" @click="emit('navigate', 'playground')">{{ tr('去冒烟') }}</button>
              <button class="btn btn-sm btn-primary" type="button" :disabled="!hasPerm('catalog') || rotating.has(h.endpointId)" @click="markRotated(h)">{{ tr('标记凭据已轮换') }}</button>
            </td>
          </tr>
          <tr v-if="!healthRows.length && !healthLoading"><td colspan="6" class="empty-state">{{ tr('当前无异常冷却中的渠道。') }}</td></tr>
        </tbody>
      </table>
    </div>
  </div>

  <!-- Kimi Prepaid Batch Tab -->
  <div v-else-if="tab === 'prepaidBatch'" class="card">
    <div class="card-header">
      <div>
        <h3>{{ tr('Kimi 预付 Batch 授权') }}</h3>
        <div class="sub">{{ tr('仅预付团队使用 Kimi 官方 Batch 渠道时需要额外授权。请按团队、公开模型和接入点分别开通。后付团队沿用原有预算和授信。') }}</div>
      </div>
    </div>
    <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
      <div class="form-grid" style="grid-template-columns: repeat(auto-fit, minmax(min(100%, 180px), 1fr))">
        <div class="field">
          <label>{{ tr('目标团队 (teamId)') }}</label>
          <CatalogPicker v-if="hasPerm('accounts')" :model-value="pbForm.teamId" :label="tr('目标团队 (teamId)')"
            :disabled="pbBusy" name-first :load-page="teamPage" @update:model-value="chooseTeam" />
          <input v-else :disabled="pbBusy" :value="pbForm.teamId" class="input mono" :placeholder="tr('团队 UUID')"
            @input="chooseTeam($event.target.value)" />
        </div>
        <div class="field">
          <label>{{ tr('公开模型 (publicModel)') }}</label>
          <CatalogPicker :key="pbForm.teamId" :model-value="pbForm.publicModel" :label="tr('公开模型 (publicModel)')"
            :disabled="pbBusy || !pbForm.teamId.trim()" :load-page="publicationPage" @select="choosePublication" />
        </div>
        <div class="field">
          <label>{{ tr('Kimi 官方 Batch 接入点') }}</label>
          <CatalogPicker :key="pbForm.publicModel" :model-value="pbForm.endpointId" @update:model-value="chooseEndpoint" :label="tr('Kimi 官方 Batch 接入点')"
            :disabled="pbBusy || !batchModel" :load-page="batchEndpointPage" />
        </div>
      </div>
      <div class="sub">{{ tr('仅列出同一型号的 Kimi 官方原生 Batch 接入点。停用或未关联的渠道也可查询原因。') }}</div>
      <div style="display: flex; gap: 8px; flex-wrap: wrap">
        <button class="btn" type="button" :disabled="pbBusy || incomplete" @click="prepaidBatch('check')">{{ tr('查询准入状态') }}</button>
        <button class="btn btn-primary" type="button" :disabled="pbBusy || incomplete || !hasPerm('catalog')" @click="prepaidBatch('enable')">{{ tr('启用预付 Batch') }}</button>
        <button class="btn btn-danger" type="button" :disabled="pbBusy || incomplete || !hasPerm('catalog')" @click="prepaidBatch('disable')">{{ tr('停用授权') }}</button>
      </div>
      <div v-if="pbResult" class="sub-box">
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center; margin-bottom: 8px">
          <span class="badge" :class="pbResult.enabled ? 'badge-ok' : 'badge-warn'">{{ pbResult.enabled ? tr('已启用') : tr('未启用') }}</span>
          <span v-if="pbResult.ready !== undefined" class="badge" :class="pbResult.ready ? 'badge-ok' : 'badge-danger'">{{ pbResult.ready ? tr('前置条件就绪') : tr('存在前置缺项') }}</span>
        </div>
        <div v-if="(pbResult.missingFields || []).length" class="alert alert-warn" style="margin-bottom: 8px">{{ tr('缺项：{0}', pbResult.missingFields.join(tr('、'))) }}</div>
        <div v-for="(detail, field) in pbResult.reasons" :key="field" class="alert alert-danger" style="margin-bottom: 8px; overflow-wrap: anywhere">
          <code>{{ field }}</code> {{ Object.hasOwn(batchReasons, field) ? batchReasons[field] : detail }}
        </div>
        <details>
          <summary>{{ tr('查看原始准入结果') }}</summary>
          <pre class="mono" style="margin: 0; font-size: 12px; white-space: pre-wrap; overflow-wrap: anywhere">{{ JSON.stringify(pbResult, null, 2) }}</pre>
        </details>
      </div>
    </div>
  </div>
</template>

<style scoped src="./catalog.css"></style>
