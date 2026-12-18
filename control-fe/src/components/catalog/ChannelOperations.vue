<script setup>
import { onBeforeUnmount, reactive, ref, watch } from 'vue'
import { controlApi, fmtTime, hasPerm } from '../../api/client.js'
import ContextTip from '../ContextTip.vue'

const { tab, data } = defineProps({ tab: String, data: Object })
const emit = defineEmits(['toast', 'navigate'])

// Channel Health tab
const healthRows = ref([])
const healthLoading = ref(false)
const rotating = reactive(new Set())
let healthRevision = 0
let batchRevision = 0
let disposed = false

// Kimi Prepaid Batch tab
const pbForm = reactive({ teamId: '', publicModel: 'kimi-k3.1-pro', endpointId: 'kimi-k31-pro-batch' })
const pbTeams = ref([])
const pbResult = ref(null)
const pbBusy = ref(false)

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
    emit('toast', `已标记 ${row.endpointId} 凭据轮换，进入半开恢复/重置冷却`)
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    rotating.delete(row.endpointId)
  }
}

async function loadPrepaidBatchOptions() {
  const current = ++batchRevision
  const [teams, pubs, eps] = await Promise.all([
    controlApi.listTeams().catch(() => []),
    controlApi.listCatalog('publications').catch(() => []),
    controlApi.listCatalog('endpoints').catch(() => []),
  ])
  if (current !== batchRevision) return
  pbTeams.value = Array.isArray(teams) ? teams : (teams?.items || [])
  data.publications = Array.isArray(pubs) ? pubs : (pubs?.items || [])
  data.endpoints = Array.isArray(eps) ? eps : (eps?.items || [])
  if (!pbForm.teamId && pbTeams.value.length) pbForm.teamId = pbTeams.value[0].id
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

watch(pbForm, () => { pbResult.value = null })

async function prepaidBatch(action) {
  if (pbBusy.value || (action !== 'check' && !hasPerm('catalog'))) return
  const target = [pbForm.teamId.trim(), pbForm.publicModel.trim(), pbForm.endpointId.trim()]
  if (target.includes('')) {
    emit('toast', '请填写团队、公开模型和 Batch Endpoint ID', 'warn')
    return
  }
  pbBusy.value = true
  try {
    if (action === 'disable') {
      await controlApi.deletePrepaidBatch(...target)
      if (disposed) return
    }
    const result = action === 'enable'
      ? await controlApi.savePrepaidBatch(...target)
      : await controlApi.getPrepaidBatch(...target)
    if (disposed) return
    pbResult.value = result
    if (action === 'enable') emit('toast', 'Kimi 预付 Batch 授权已开启')
    if (action === 'disable') emit('toast', 'Kimi 预付 Batch 授权已停用')
  } catch (e) {
    emit('toast', e.message, 'danger')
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
          <span>渠道熔断与凭据冷却状态</span>
          <ContextTip
            title="熔断态、冷却期与 Epoch 说明"
            :sections="[
              {
                heading: '常见状态含义',
                items: [
                  'CLOSED / HEALTHY：通道健康，正常参与选路。',
                  'HALF_OPEN（半开探测）：冷却到期后由唯一租约放行少量探活请求，成功即自动恢复。',
                  'CREDENTIAL_DISABLED：上游返回 401/403 凭据失效，自动踢出选路；需先到「出站与信息隔离」或环境变量更换新 API Key，再点击「标记凭据已轮换」解除禁用。',
                ],
              },
              {
                heading: '什么是 Epoch？',
                items: ['每次凭据轮换或人工复位会递增 epoch 乐观锁版本，防止并发误覆盖。'],
              },
            ]"
          />
        </h3>
        <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">查看各 Endpoint 健康态、连续失败与冷却截止时间；轮换凭据后可一键复位并去调试台验证恢复。</div>
      </div>
    </div>
    <div class="table-wrap">
      <table class="data-table">
        <thead>
          <tr>
            <th>Endpoint ID</th>
            <th>状态 / Epoch</th>
            <th>连续失败</th>
            <th>冷却截止</th>
            <th>最近错误 / 原因</th>
            <th style="text-align: right">恢复操作</th>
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
              <button v-if="h.state === 'CREDENTIAL_DISABLED'" class="btn btn-sm" style="margin-right: 4px" type="button" @click="emit('navigate', 'outbound')">去改出站凭据</button>
              <button class="btn btn-sm" style="margin-right: 4px" type="button" @click="emit('navigate', 'playground')">去冒烟</button>
              <button class="btn btn-sm btn-primary" type="button" :disabled="!hasPerm('catalog') || rotating.has(h.endpointId)" @click="markRotated(h)">标记凭据已轮换</button>
            </td>
          </tr>
          <tr v-if="!healthRows.length && !healthLoading"><td colspan="6" class="empty-state">当前无异常冷却中的渠道。</td></tr>
        </tbody>
      </table>
    </div>
  </div>

  <!-- Kimi Prepaid Batch Tab -->
  <div v-else-if="tab === 'prepaidBatch'" class="card">
    <div class="card-header">
      <div>
        <h3>Kimi 预付 Batch 授权核查与开关</h3>
        <div style="font-size: 12px; color: var(--text-muted); margin-top: 2px">管理预付团队在指定公开模型与 Kimi Batch Endpoint 上的异步批处理准入。</div>
      </div>
    </div>
    <div class="card-body" style="display: flex; flex-direction: column; gap: 14px">
      <div class="form-grid" style="grid-template-columns: repeat(3, minmax(180px, 1fr))">
        <div class="field">
          <label>目标团队 (teamId)</label>
          <input :disabled="pbBusy" v-model="pbForm.teamId" list="pb-team-list" class="input mono" placeholder="团队 UUID" />
          <datalist id="pb-team-list"><option v-for="t in pbTeams" :key="t.id" :value="t.id">{{ t.name }}</option></datalist>
        </div>
        <div class="field">
          <label>公开模型 (publicModel)</label>
          <input :disabled="pbBusy" v-model="pbForm.publicModel" list="pb-pub-list" class="input mono" placeholder="例如 kimi-k3.1-pro" />
          <datalist id="pb-pub-list"><option v-for="p in data.publications" :key="p.publicModel" :value="p.publicModel" /></datalist>
        </div>
        <div class="field">
          <label>Batch Endpoint ID</label>
          <input :disabled="pbBusy" v-model="pbForm.endpointId" list="pb-ep-list" class="input mono" placeholder="例如 kimi-k31-pro-batch" />
          <datalist id="pb-ep-list"><option v-for="ep in data.endpoints" :key="ep.id" :value="ep.id" /></datalist>
        </div>
      </div>
      <div style="display: flex; gap: 8px; flex-wrap: wrap">
        <button class="btn" type="button" :disabled="pbBusy" @click="prepaidBatch('check')">查询准入状态</button>
        <button class="btn btn-primary" type="button" :disabled="pbBusy || !hasPerm('catalog')" @click="prepaidBatch('enable')">启用预付 Batch</button>
        <button class="btn btn-danger" type="button" :disabled="pbBusy || !hasPerm('catalog')" @click="prepaidBatch('disable')">停用授权</button>
      </div>
      <div v-if="pbResult" class="sub-box">
        <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center; margin-bottom: 8px">
          <span class="badge" :class="pbResult.enabled ? 'badge-ok' : 'badge-warn'">{{ pbResult.enabled ? '已启用' : '未启用' }}</span>
          <span v-if="pbResult.ready !== undefined" class="badge" :class="pbResult.ready ? 'badge-ok' : 'badge-danger'">{{ pbResult.ready ? '前置条件就绪' : '存在前置缺项' }}</span>
        </div>
        <div v-if="(pbResult.missingFields || []).length" class="alert alert-warn" style="margin-bottom: 8px">缺项：{{ pbResult.missingFields.join('、') }}</div>
        <div v-if="(pbResult.reasons || []).length" class="alert alert-danger" style="margin-bottom: 8px">{{ pbResult.reasons.join('；') }}</div>
        <pre class="mono" style="margin: 0; font-size: 12px; white-space: pre-wrap">{{ JSON.stringify(pbResult, null, 2) }}</pre>
      </div>
    </div>
  </div>
</template>

<style scoped src="./catalog.css"></style>
