<script setup>
import { tr } from '../../i18n/index.js'
import { ArrowUpRight } from 'lucide-vue-next'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { controlApi, fmtTime, hasPerm } from '../../api/client.js'
import { ElTable, ElTableColumn, ElButton, ElAlert, ElDisclosure, ElInput, ElTag, ElTooltip } from '../../utils/ui.js'
import ContextTip from '../../../../common-fe/src/components/ContextTip.vue'

import CatalogPicker from './CatalogPicker.vue'
import { canSearchTeams, endpointPage, publicationPage, teamPage } from './routingChoices.js'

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

function healthStateLabel(state) {
  if (state === 'CLOSED' || state === 'HEALTHY') return tr('正常服务')
  if (state === 'OPEN') return tr('已熔断（冷却中）')
  if (state === 'HALF_OPEN') return tr('试探恢复中')
  if (state === 'CREDENTIAL_DISABLED') return tr('凭据失效（已摘除）')
  return state || '—'
}

function healthStateType(state) {
  if (state === 'CLOSED' || state === 'HEALTHY') return 'success'
  if (state === 'HALF_OPEN') return 'warning'
  return 'danger'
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
    emit('toast', tr('请填写团队、公开模型和 Batch 接入点 ID'), 'warn')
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
            :title="tr('渠道运行状态与恢复说明')"
            :sections="[
              {
                heading: tr('常见状态含义'),
                items: [
                  tr('正常服务（CLOSED / HEALTHY）：通道健康，正常参与选路。'),
                  tr('试探恢复中（HALF_OPEN）：冷却到期后仅放行少量探活请求，成功即自动恢复。'),
                  tr('已熔断（冷却中）（OPEN）：连续失败达到阈值，冷却期内暂时跳过该通道。'),
                  tr('凭据失效（已摘除）（CREDENTIAL_DISABLED）：上游返回 401/403 凭据失效，已自动摘除选路；更换新 API Key 后点击「标记凭据已轮换」恢复。'),
                ],
              },
              {
                heading: tr('如何手动恢复？'),
                items: [tr('更换有效 API Key 后点击「标记凭据已轮换」，系统将重置冷却状态并递增内部轮次以防并发覆盖。')],
              },
            ]"
          />
        </h3>
        <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">{{ tr('查看各接入模型的健康状态、连续失败与冷却截止时间；轮换凭据后可一键复位并去调试台验证恢复。') }}</div>
      </div>
    </div>
    <div class="table-wrap">
      <ElTable class="zw-table" table-layout="auto" :data="healthRows" row-key="endpointId"
        :empty-text="healthLoading ? tr('加载中…') : tr('当前无异常冷却中的渠道。')">
        <ElTableColumn :label="tr('接入点 ID')">
          <template #default="{ row: h }"><div class="mono" style="font-weight: 600">{{ h.endpointId }}</div></template>
        </ElTableColumn>
        <ElTableColumn :label="tr('运行状态')">
          <template #default="{ row: h }">
            <div style="white-space: nowrap">
              <ElTooltip :content="tr('内部状态：{0} · 轮次 {1}', h.state || '—', h.epoch ?? 0)">
                <ElTag :type="healthStateType(h.state)" effect="light" size="small">
                  {{ healthStateLabel(h.state) }}
                </ElTag>
              </ElTooltip>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('连续失败')">
          <template #default="{ row: h }"><div class="num">{{ h.consecutiveFailures ?? 0 }}</div></template>
        </ElTableColumn>
        <ElTableColumn :label="tr('冷却截止')">
          <template #default="{ row: h }">
            <div class="num" style="white-space: nowrap">{{ h.cooldownUntil ? fmtTime(h.cooldownUntil) : '—' }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('最近错误 / 原因')" class-name="health-reason">
          <template #default="{ row: h }">
            <div class="mono" style="word-break: break-word">{{ h.lastError || h.reason || '—' }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('恢复操作')">
          <template #default="{ row: h }">
            <div style="white-space: nowrap">
              <ElButton v-if="h.state === 'CREDENTIAL_DISABLED' && hasPerm('catalog')" class="btn btn-sm" style="margin-right: 4px"
                @click="emit('navigate', 'outbound')">{{ tr('管理出站策略') }}<ArrowUpRight :size="14" /></ElButton>
              <ElButton v-if="hasPerm('catalog')" class="btn btn-sm" style="margin-right: 4px"
                @click="emit('navigate', 'playground')">{{ tr('去试调') }}<ArrowUpRight :size="14" /></ElButton>
              <ElButton class="btn btn-sm btn-primary" :disabled="!hasPerm('catalog') || rotating.has(h.endpointId)" @click="markRotated(h)">{{ tr('标记凭据已轮换') }}</ElButton>
            </div>
          </template>
        </ElTableColumn>
      </ElTable>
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
      <div class="form-grid-3" style="--field-label-max: 144px">
        <div class="field">
          <label>{{ tr('目标团队') }}</label>
          <CatalogPicker v-if="canSearchTeams()" :model-value="pbForm.teamId" :label="tr('目标团队')"
            :disabled="pbBusy" name-first :load-page="teamPage" @update:model-value="chooseTeam" />
          <ElInput v-else :disabled="pbBusy" :model-value="pbForm.teamId" class="mono" :placeholder="tr('团队 UUID')"
            @update:model-value="chooseTeam" />
        </div>
        <div class="field">
          <label>{{ tr('公开模型') }}</label>
          <CatalogPicker :key="pbForm.teamId" :model-value="pbForm.publicModel" :label="tr('公开模型')"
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
        <ElButton class="btn" :disabled="pbBusy || incomplete" @click="prepaidBatch('check')">{{ tr('查询准入状态') }}</ElButton>
        <ElButton class="btn btn-primary" :disabled="pbBusy || incomplete || !hasPerm('catalog')" @click="prepaidBatch('enable')">{{ tr('启用预付 Batch') }}</ElButton>
        <ElButton class="btn btn-danger" :disabled="pbBusy || incomplete || !hasPerm('catalog')" @click="prepaidBatch('disable')">{{ tr('停用授权') }}</ElButton>
      </div>
      <div v-if="pbResult" class="sub-box">
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center; margin-bottom: 8px">
          <ElTag :type="pbResult.enabled ? 'success' : 'warning'" effect="light" size="small">{{ pbResult.enabled ? tr('已启用') : tr('未启用') }}</ElTag>
          <ElTag v-if="pbResult.ready !== undefined" :type="pbResult.ready ? 'success' : 'danger'" effect="light" size="small">{{ pbResult.ready ? tr('前置条件就绪') : tr('存在前置缺项') }}</ElTag>
        </div>
        <ElAlert v-if="(pbResult.missingFields || []).length" type="warning" :closable="false" show-icon style="margin-bottom: 8px">{{ tr('缺项：{0}', pbResult.missingFields.join(tr('、'))) }}</ElAlert>
        <ElAlert v-for="(detail, field) in pbResult.reasons" :key="field" type="error" :closable="false" show-icon style="margin-bottom: 8px">
          <code>{{ field }}</code> {{ Object.hasOwn(batchReasons, field) ? batchReasons[field] : detail }}
        </ElAlert>
        <ElDisclosure :title="tr('查看原始准入结果')">
          <pre class="mono" style="margin: 0; font-size: 12px; white-space: pre-wrap; overflow-wrap: anywhere">{{ JSON.stringify(pbResult, null, 2) }}</pre>
        </ElDisclosure>
      </div>
    </div>
  </div>
</template>

<style scoped src="./catalog.css"></style>
