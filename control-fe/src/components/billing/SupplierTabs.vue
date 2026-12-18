<script setup>
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { Copy, Plus, Save, Scale, Trash2 } from 'lucide-vue-next'
import PaginationBar from '../PaginationBar.vue'
import TimeRangePicker from '../TimeRangePicker.vue'
import { adminSession, controlApi, fmtTime, hasPerm } from '../../api/client.js'
import {
  createRelativeRange, formatBillingStatus, formatChargeMoney, formatExactDecimal, formatNativeMetric,
  formatSummaryMoney, isExactZero, isUnknownSentinel, resolveTimeRange,
} from '../../utils/format.js'

const props = defineProps({ tab: String, billingPresets: Array })
const emit = defineEmits(['toast', 'copy'])

// Native Usage tab
const nativeRange = ref(createRelativeRange('7d', adminSession.timeZone))
const nativeFilter = reactive({ requestId: '', teamId: '', endpointId: '' })
const nativePage = ref(1)
const nativePageSize = ref(10)
const nativeRows = ref([])
const nativeTotal = ref(0)
const nativeLoading = ref(false)

// Reconciliation + saved supplier statements
const reconRange = ref(createRelativeRange('24h', adminSession.timeZone))
const reconForm = reactive({
  endpointId: '',
  cacheHitTokens: '',
  cacheMissTokens: '',
  cacheWriteTokens: '',
  cacheWrite1hTokens: '',
  outputTokens: '',
  currency: 'CNY',
  amount: '',
  nativeRows: [],
})
const reconResult = ref(null)
const statementReference = ref('')
const statementKey = computed(() => {
  const endpointId = reconForm.endpointId.trim()
  const reference = statementReference.value.trim()
  return endpointId && reference ? { endpointId, reference } : null
})
const snapshot = ref(null)
const snapshotError = ref('')
const statementsLoading = ref(false)

let active = true
let nativeRevision = 0
const reconciling = ref(false)
const savingStatement = ref(false)
onBeforeUnmount(() => { active = false })

async function loadNativeUsage() {
  const win = resolveTimeRange(nativeRange.value, { timeZone: adminSession.timeZone })
  if (win.durationMs <= 0 || win.days > 93) {
    emit('toast', '原生用量查询范围必须在 93 天以内', 'warn')
    return
  }
  const revision = ++nativeRevision
  nativeLoading.value = true
  try {
    const res = await controlApi.listNativeUsage({
      requestId: nativeFilter.requestId.trim() || undefined,
      teamId: nativeFilter.teamId.trim() || undefined,
      endpointId: nativeFilter.endpointId.trim() || undefined,
      from: win.from,
      to: win.to,
      page: nativePage.value,
      size: nativePageSize.value,
    })
    if (revision !== nativeRevision) return
    nativeRows.value = res?.items || []
    nativeTotal.value = res?.total ?? nativeRows.value.length
  } catch (e) {
    if (revision !== nativeRevision) return
    nativeRows.value = []
    nativeTotal.value = 0
    emit('toast', e.message, 'danger')
  } finally {
    if (revision === nativeRevision) nativeLoading.value = false
  }
}

watch(statementKey, () => {
  snapshot.value = null
  snapshotError.value = ''
})

function currentStatement(key) {
  const current = statementKey.value
  return active && current?.endpointId === key.endpointId && current.reference === key.reference
}

async function loadSupplierStatements() {
  const key = statementKey.value
  if (!key || statementsLoading.value) return
  snapshot.value = null
  snapshotError.value = ''
  statementsLoading.value = true
  try {
    const res = await controlApi.getSupplierStatement(key.endpointId, key.reference)
    if (!currentStatement(key)) return
    snapshot.value = res
    if (!res) snapshotError.value = '未找到该接入点和凭证号的账单快照。'
  } catch (e) {
    if (currentStatement(key)) snapshotError.value = e.message
  } finally {
    statementsLoading.value = false
  }
}

const tokenFields = ['cacheHitTokens', 'cacheMissTokens', 'cacheWriteTokens', 'cacheWrite1hTokens', 'outputTokens']
const canCompare = computed(() => Boolean(reconForm.endpointId.trim() && (reconForm.amount.trim()
  || tokenFields.some(k => reconForm[k].trim())
  || reconForm.nativeRows.some(r => r.key.trim() && r.value.trim()))))

function buildReconcilePayload() {
  const win = resolveTimeRange(reconRange.value, { timeZone: adminSession.timeZone })
  const nativeUsage = {}
  for (const r of reconForm.nativeRows) {
    const k = r.key.trim()
    const v = String(r.value ?? '').trim()
    if (k && v) nativeUsage[k] = v
  }
  const amount = reconForm.amount.trim()
  if (amount && !reconForm.currency.trim()) throw new Error('填写账单金额时请同时填写币种。')
  const payload = {
    endpointId: reconForm.endpointId.trim(),
    from: win.from,
    to: win.to,
    currency: amount ? reconForm.currency.trim() : null,
    amount: amount || null,
  }
  for (const field of tokenFields) {
    const raw = reconForm[field].trim()
    const value = raw ? Number(raw) : null
    if (raw && (!Number.isSafeInteger(value) || value < 0)) throw new Error('Token 数请填写非负整数，最大为 9,007,199,254,740,991。')
    payload[field] = value
  }
  if (Object.keys(nativeUsage).length) payload.nativeUsage = nativeUsage
  return payload
}

async function runReconcile() {
  if (!hasPerm('finance') || !canCompare.value || reconciling.value) return
  reconciling.value = true
  try {
    reconResult.value = await controlApi.reconcileSupplier(buildReconcilePayload())
    emit('toast', '供应商账单比对完成')
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    reconciling.value = false
  }
}

async function saveStatement() {
  const key = statementKey.value
  if (!hasPerm('finance') || !key || !canCompare.value || savingStatement.value || statementsLoading.value) return
  savingStatement.value = true
  try {
    await controlApi.saveSupplierStatement(buildReconcilePayload(), key.reference)
    if (currentStatement(key)) await loadSupplierStatements()
    emit('toast', '供应商账单快照已留存')
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    savingStatement.value = false
  }
}

function diffItems(res) {
  const diff = res?.difference || {}
  return [
    { label: '缓存命中输入 (Tokens)', val: diff.cacheHitTokens },
    { label: '未命中输入 (Tokens)', val: diff.cacheMissTokens },
    { label: '缓存写入 5m (Tokens)', val: diff.cacheWriteTokens },
    { label: '缓存写入 1h (Tokens)', val: diff.cacheWrite1hTokens },
    { label: '输出生成 (Tokens)', val: diff.outputTokens },
    { label: '采购金额差额', val: diff.amount },
  ].filter(d => d.val !== undefined)
}

watch([nativePage, nativePageSize], () => { if (props.tab === 'nativeUsage') loadNativeUsage() })

defineExpose({ loadNativeUsage, loadSupplierStatements, loading: nativeLoading })
</script>

<template>
  <!-- 4. Reconciliation & Saved Supplier Statements -->
  <div v-if="tab === 'reconcile'" style="display: flex; flex-direction: column; gap: 16px">
    <div class="card">
      <div class="card-header"><h2>按 Endpoint 比对与留存供应商账单</h2></div>
      <form class="card-body" style="display: flex; flex-direction: column; gap: 14px" @submit.prevent="runReconcile">
        <div class="form-grid">
          <div class="field"><label for="supplier-endpoint">Endpoint ID</label><input id="supplier-endpoint" v-model="reconForm.endpointId" class="input mono" placeholder="填写账单对应的接入点 ID" required /></div>
          <div class="field"><label>币种 / 供应商账单金额（十进制原文）</label><div style="display: flex; gap: 6px"><input v-model="reconForm.currency" aria-label="账单币种" class="input mono" style="width: 80px" /><input v-model="reconForm.amount" aria-label="供应商账单金额" class="input num" type="text" inputmode="decimal" placeholder="如 3.26" /></div></div>
          <div class="field" style="grid-column: 1 / -1">
            <label>对账时间范围（绝对/相对区间，半开 [from, to)）</label>
            <div>
              <TimeRangePicker
                v-model="reconRange"
                align="left"
                :presets="billingPresets"
                :time-zone="adminSession.timeZone"
                :max-days="93"
              />
            </div>
          </div>
          <div class="field"><label for="supplier-hit">缓存命中输入 Tokens</label><input id="supplier-hit" v-model="reconForm.cacheHitTokens" class="input num" inputmode="numeric" placeholder="如 1200000" /></div>
          <div class="field"><label for="supplier-miss">未命中输入 Tokens</label><input id="supplier-miss" v-model="reconForm.cacheMissTokens" class="input num" inputmode="numeric" placeholder="如 350000" /></div>
          <div class="field"><label for="supplier-write">缓存写入 5m Tokens</label><input id="supplier-write" v-model="reconForm.cacheWriteTokens" class="input num" inputmode="numeric" placeholder="可选" /></div>
          <div class="field"><label for="supplier-write-1h">缓存写入 1h Tokens</label><input id="supplier-write-1h" v-model="reconForm.cacheWrite1hTokens" class="input num" inputmode="numeric" placeholder="可选" /></div>
          <div class="field"><label for="supplier-output">输出 Tokens</label><input id="supplier-output" v-model="reconForm.outputTokens" class="input num" inputmode="numeric" placeholder="如 420000" /></div>
          <div class="field"><label for="supplier-reference">供应商凭证号</label><input id="supplier-reference" v-model="statementReference" class="input mono" maxlength="256" placeholder="留存或查询快照时必填" /></div>
        </div>

        <div class="sub-box">
          <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
            <div style="font-size: 12.5px; font-weight: 600; color: var(--text-secondary)">厂商原生计费分项 (nativeUsage，可选)</div>
            <button class="btn btn-sm" type="button" @click="reconForm.nativeRows.push({ key: '', value: '' })">
              <Plus :size="13" /> <span>添加原生分项</span>
            </button>
          </div>
          <div v-for="(nr, idx) in reconForm.nativeRows" :key="idx" style="display: grid; grid-template-columns: 1.5fr 1fr auto; gap: 8px; margin-bottom: 6px">
            <input v-model="nr.key" class="input mono" placeholder="如 outputImages / videoSeconds" />
            <input v-model="nr.value" class="input num" type="text" inputmode="decimal" placeholder="数量（十进制）" />
            <button class="btn btn-sm btn-danger btn-icon" type="button" @click="reconForm.nativeRows.splice(idx, 1)"><Trash2 :size="13" /></button>
          </div>
        </div>

        <div class="hint">请填写接入点 ID 和至少一项金额或用量。留空的项目不参与比对，实际为零时填 0。</div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <button class="btn btn-primary" type="submit" :disabled="!hasPerm('finance') || !canCompare || reconciling">
            <Scale :size="14" :stroke-width="1.8" />
            <span>执行比对</span>
          </button>
          <button class="btn" type="button" :disabled="!hasPerm('finance') || !canCompare || !statementKey || savingStatement || statementsLoading" @click="saveStatement">
            <Save :size="14" :stroke-width="1.8" />
            <span>留存供应商账单快照</span>
          </button>
        </div>

        <div v-if="reconResult" class="card" style="background: var(--surface-subtle)">
          <div class="card-header">
            <div style="display: flex; align-items: center; gap: 8px">
              <h3>比对结论</h3>
              <span class="badge" :class="reconResult.status === 'matched' ? 'badge-ok' : 'badge-warn'">{{ reconResult.status }}</span>
            </div>
            <div class="num" style="font-size: 12.5px; color: var(--text-secondary)">
              已确认尝试：<strong>{{ reconResult.confirmedAttempts ?? 0 }}</strong> · 待核尝试：<strong>{{ reconResult.pendingAttempts ?? 0 }}</strong>
            </div>
          </div>
          <div class="table-wrap">
            <table class="data-table">
              <thead>
                <tr>
                  <th>核对维度</th>
                  <th>差额（本地已确认 − 供应商账单）</th>
                  <th>结论</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="item in diffItems(reconResult)" :key="item.label">
                  <td>{{ item.label }}</td>
                  <td class="num" style="font-weight: 600">{{ item.val ?? '—' }}</td>
                  <td>
                    <span v-if="item.val != null" class="badge" :class="isExactZero(item.val) ? 'badge-ok' : 'badge-danger'">
                      {{ isExactZero(item.val) ? '完全一致' : '存在差异' }}
                    </span>
                    <span v-else>—</span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <div v-if="reconResult.nativeComparison && Object.keys(reconResult.nativeComparison).length" style="padding: 12px 16px; border-top: 1px solid var(--border-subtle)">
            <div style="font-size: 12px; font-weight: 600; margin-bottom: 6px">原生计费单位比对 (nativeComparison)</div>
            <table class="data-table">
              <thead><tr><th>原生分项</th><th style="text-align: right">对账单上报</th><th style="text-align: right">本地统计</th><th style="text-align: right">差额</th></tr></thead>
              <tbody>
                <tr v-for="(nc, key) in reconResult.nativeComparison" :key="key">
                  <td class="mono">{{ key }}</td>
                  <td class="num" style="text-align: right">{{ nc.supplier ?? nc.reported ?? '—' }}</td>
                  <td class="num" style="text-align: right">{{ nc.observed ?? '—' }}</td>
                  <td class="num" style="text-align: right; font-weight: 600">{{ nc.delta ?? '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </form>
    </div>

    <div class="card">
      <div class="card-header">
        <h3>已留存供应商账单快照</h3>
        <button class="btn btn-sm" type="button" :disabled="!statementKey || statementsLoading || savingStatement" @click="loadSupplierStatements">查询快照</button>
      </div>
      <div class="table-wrap">
        <table class="data-table">
          <thead><tr><th>Endpoint</th><th>供应商凭证号</th><th>账期区间</th><th style="text-align: right">账单金额</th><th>留存时间</th></tr></thead>
          <tbody>
            <tr v-if="snapshot">
              <td class="mono" style="font-weight: 600">{{ snapshot.statement.endpointId }}</td>
              <td class="mono" style="overflow-wrap: anywhere">{{ snapshot.reference }}</td>
              <td class="mono" style="font-size: 12px">{{ fmtTime(snapshot.statement.from) }} ~ {{ fmtTime(snapshot.statement.to) }}</td>
              <td class="num" style="text-align: right" :title="formatExactDecimal(snapshot.statement.amount, snapshot.statement.currency)">
                {{ formatSummaryMoney(snapshot.statement.amount, snapshot.statement.currency) }}
              </td>
              <td class="num">{{ fmtTime(snapshot.receivedAt) }}</td>
            </tr>
            <tr v-else><td colspan="5" class="empty-state" role="status">{{ snapshotError || (statementsLoading ? '正在查询…' : '按上方接入点 ID 和供应商凭证号查询单笔快照。') }}</td></tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>

  <!-- 5. Native Usage Tab -->
  <div v-else-if="tab === 'nativeUsage'" class="card">
    <div class="card-header" style="flex-wrap: wrap; gap: 8px">
      <h2>厂商原生多模态用量明细</h2>
      <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
        <TimeRangePicker
          v-model="nativeRange"
          align="left"
          :presets="billingPresets"
          :time-zone="adminSession.timeZone"
          :max-days="93"
        />
        <input v-model="nativeFilter.requestId" class="input mono" style="width: 180px" placeholder="Request ID" @keydown.enter="nativePage === 1 ? loadNativeUsage() : nativePage = 1" />
        <input v-model="nativeFilter.endpointId" class="input mono" style="width: 160px" placeholder="Endpoint ID" @keydown.enter="nativePage === 1 ? loadNativeUsage() : nativePage = 1" />
        <button class="btn btn-primary btn-sm" type="button" :disabled="nativeLoading" @click="nativePage === 1 ? loadNativeUsage() : nativePage = 1">查询</button>
      </div>
    </div>
    <div class="table-wrap">
      <table class="data-table native-table">
        <thead>
          <tr>
            <th>Request ID / 账单 ID</th>
            <th>Endpoint / 模型</th>
            <th>接口 / 状态</th>
            <th style="text-align: right">数量 / 应收</th>
            <th>时间</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(u, idx) in nativeRows" :key="idx">
            <td>
              <div class="id-row">
                <span class="mono id-ellipsis native-id-ell" style="font-weight: 600" :title="u.requestId">{{ u.requestId }}</span>
              </div>
              <div class="mono id-ellipsis native-id-ell id-sub" :title="u.billingId || u.attemptId || '—'">{{ u.billingId || u.attemptId || '—' }}</div>
            </td>
            <td>
              <div class="mono id-ellipsis endpoint-ell" :title="u.endpointId || '—'">{{ u.endpointId || '—' }}</div>
              <div v-if="u.publicModel" class="mono id-ellipsis endpoint-ell id-sub" :title="u.publicModel">{{ u.publicModel }}</div>
            </td>
            <td style="white-space: nowrap">
              <span class="badge mono" :title="u.unit || u.metric || u.key">{{ formatNativeMetric(u.unit || u.metric || u.key) }}</span>
              <span v-if="u.status" class="badge" :class="u.status === 'priced' ? 'badge-ok' : 'badge-warn'" style="margin-left: 4px">{{ formatBillingStatus(u.status) }}</span>
            </td>
            <td class="num" style="text-align: right">
              <div class="native-qty mono" :title="String(u.usageSummary || (u.quantity ?? u.value ?? '—'))">{{ u.quantity ?? u.value ?? '—' }}</div>
              <div v-if="u.saleAmount != null" style="font-size: 11.5px; color: var(--text-muted)"
                :title="isUnknownSentinel(u.saleAmount) ? '未知 / 不计费' : formatExactDecimal(u.saleAmount, u.saleCurrency || 'CNY')">
                {{ formatChargeMoney(u.saleAmount, u.saleCurrency || 'CNY') }}
                <button v-if="!isUnknownSentinel(u.saleAmount)" class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                  type="button" :title="'复制完整精确值 ' + u.saleAmount" @click="emit('copy', u.saleAmount)">
                  <Copy :size="11" />
                </button>
              </div>
            </td>
            <td class="num" style="white-space: nowrap">{{ fmtTime(u.recordedAt || u.eventTime || u.createdAt) }}</td>
          </tr>
          <tr v-if="!nativeRows.length && !nativeLoading"><td colspan="5" class="empty-state">暂无原生用量记录。</td></tr>
        </tbody>
      </table>
    </div>
    <PaginationBar v-model:page="nativePage" v-model:page-size="nativePageSize" :total="nativeTotal" />
  </div>
</template>

<style scoped>
.id-ellipsis.native-id-ell { max-width: 195px; }
.native-qty {
  display: inline-block;
  max-width: 280px;
  font-size: 12px;
  font-weight: 600;
  line-height: 1.4;
  text-align: right;
  white-space: normal;
  overflow-wrap: anywhere;
}
</style>
