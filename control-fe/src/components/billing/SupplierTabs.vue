<script setup>
import { tr } from '../../i18n/index.js'
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { Copy, Plus, Save, Scale, Trash2 } from 'lucide-vue-next'
import HistoryFilter from '../catalog/HistoryFilter.vue'
import EntityFilterGroup from '../reports/EntityFilterGroup.vue'
import { endpointChoices } from '../reports/reportChoices.js'
import TimeRangePicker from '../../../../common-fe/src/components/TimeRangePicker.vue'
import { adminSession, controlApi, fmtTime, hasPerm } from '../../api/client.js'
import {
  createRelativeRange, formatBillingStatus, formatChargeMoney, formatExactDecimal, formatNativeMetric,
  formatSummaryMoney, isExactZero, isUnknownSentinel, resolveTimeRange,
} from '../../utils/format.js'
import { CURRENCY_OPTIONS, ElButton, ElInput, ElOption, ElSegmented, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../utils/ui.js'

const props = defineProps({ tab: String, billingPresets: Array })
const emit = defineEmits(['toast', 'copy'])

// Native Usage tab
const nativeRange = ref(createRelativeRange('7d', adminSession.timeZone))
const nativeFilter = reactive({ requestId: '', endpointId: '' })
const nativePage = ref(1)
const nativePageSize = ref(10)
const nativeRows = ref([])
// Finance-only operators may reuse observed endpoints without reading the live catalog.
const nativeEndpoints = computed(() => {
  const ids = new Set(nativeRows.value.map(row => row.endpointId).filter(Boolean))
  return ids.size ? Array.from(ids, id => ({ id })) : undefined
})
const nativeFilterOverrides = computed(() => ({
  request: { placeholder: 'Request ID' },
  endpoint: { placeholder: tr('接入点 ID') },
}))
const nativeHasMore = ref(false)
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
const comparisonLabels = {
  get matched() { return tr('完全一致') },
  get mismatch() { return tr('存在差异') },
  get pending() { return tr('待核对') },
  get no_records() { return tr('未找到对账记录') },
}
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
let comparisonRevision = 0
const reconciling = ref(false)
const savingStatement = ref(false)
onBeforeUnmount(() => { active = false })

async function loadNativeUsage() {
  const win = resolveTimeRange(nativeRange.value, { timeZone: adminSession.timeZone })
  if (win.durationMs <= 0 || win.days > 93) {
    emit('toast', tr('原生用量查询范围必须在 93 天以内'), 'warn')
    return
  }
  const revision = ++nativeRevision
  nativeLoading.value = true
  try {
    const res = await controlApi.listNativeUsage({
      requestId: nativeFilter.requestId.trim() || undefined,
      endpointId: nativeFilter.endpointId.trim() || undefined,
      from: win.from,
      to: win.to,
      page: nativePage.value,
      size: nativePageSize.value,
    })
    if (revision !== nativeRevision) return
    nativeRows.value = res?.items || []
    nativeHasMore.value = res.hasMore ?? nativePage.value * nativePageSize.value < res.total
  } catch (e) {
    if (revision !== nativeRevision) return
    nativeRows.value = []
    nativeHasMore.value = false
    emit('toast', e.message, 'danger')
  } finally {
    if (revision === nativeRevision) nativeLoading.value = false
  }
}

watch(statementKey, () => {
  snapshot.value = null
  snapshotError.value = ''
})

watch([reconForm, reconRange], () => {
  comparisonRevision++
  reconResult.value = null
}, { deep: true, flush: 'sync' })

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
    if (!res) snapshotError.value = tr('未找到该接入点和凭证号的账单快照。')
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
  if (amount && !reconForm.currency.trim()) throw new Error(tr('填写账单金额时请同时填写币种。'))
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
    if (raw && (!Number.isSafeInteger(value) || value < 0)) throw new Error(tr('Token 数请填写非负整数，最大为 9,007,199,254,740,991。'))
    payload[field] = value
  }
  if (Object.keys(nativeUsage).length) payload.nativeUsage = nativeUsage
  return payload
}

async function runReconcile() {
  if (!hasPerm('finance') || !canCompare.value || reconciling.value) return
  reconciling.value = true
  const revision = ++comparisonRevision
  try {
    const result = await controlApi.reconcileSupplier(buildReconcilePayload())
    if (!active || revision !== comparisonRevision) return
    reconResult.value = result
    emit('toast', tr('供应商账单比对完成'))
  } catch (e) {
    if (active && revision === comparisonRevision) emit('toast', e.message, 'danger')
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
    emit('toast', tr('供应商账单快照已留存'))
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    savingStatement.value = false
  }
}

function diffItems(res) {
  const diff = res?.difference || {}
  return [
    { label: tr('缓存命中输入 (Tokens)'), val: diff.cacheHitTokens },
    { label: tr('未命中输入 (Tokens)'), val: diff.cacheMissTokens },
    { label: tr('缓存写入 5m (Tokens)'), val: diff.cacheWriteTokens },
    { label: tr('缓存写入 1h (Tokens)'), val: diff.cacheWrite1hTokens },
    { label: tr('输出生成 (Tokens)'), val: diff.outputTokens },
    { label: tr('采购金额差额'), val: diff.amount },
  ].filter(d => d.val !== undefined)
}

watch([nativePage, nativePageSize], () => { if (props.tab === 'nativeUsage') loadNativeUsage() })

defineExpose({ loadNativeUsage, loadSupplierStatements, loading: nativeLoading })
</script>

<template>
  <!-- 4. Reconciliation & Saved Supplier Statements -->
  <div v-if="tab === 'reconcile'" style="display: flex; flex-direction: column; gap: 16px">
    <div class="card">
      <div class="card-header"><h2>{{ tr('供应商账单核对') }}</h2></div>
      <form class="card-body reconcile-form" style="display: flex; flex-direction: column; gap: 14px" @submit.prevent="runReconcile">
        <div class="form-grid">
          <div class="field">
            <label for="supplier-endpoint">{{ tr('接入点') }}</label>
            <HistoryFilter kind="endpoint" input-id="supplier-endpoint" v-model="reconForm.endpointId" :label="tr('接入点')"
              :load-page="endpointChoices()" :items="nativeEndpoints" :placeholder="tr('接入点 ID')" required />
          </div>
          <div class="field">
            <label>{{ tr('币种 / 账单金额') }}</label>
            <div style="display: flex; gap: 8px; align-items: center"><ElSegmented v-model="reconForm.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('账单币种')" /><ElInput v-model="reconForm.amount" :aria-label="tr('供应商账单金额')" class="num" style="flex: 1" type="text" inputmode="decimal" :placeholder="tr('如 3.26')" /></div>
            <span class="field-focus-tip">{{ tr('按供应商账单填写精确十进制原文') }}</span>
          </div>
          <div class="field" style="grid-column: 1 / -1">
            <label>{{ tr('对账时间范围') }}</label>
            <div>
              <TimeRangePicker
                v-model="reconRange"
                align="left"
                :presets="billingPresets"
                :time-zone="adminSession.timeZone"
                :max-days="93"
              />
            </div>
            <span class="field-focus-tip">{{ tr('支持绝对或相对区间，采用半开区间 [from, to)') }}</span>
          </div>
          <div class="field"><label for="supplier-hit">{{ tr('缓存命中输入 Tokens') }}</label><ElInput id="supplier-hit" v-model="reconForm.cacheHitTokens" class="num" inputmode="numeric" :placeholder="tr('如 1200000')" /></div>
          <div class="field"><label for="supplier-miss">{{ tr('未命中输入 Tokens') }}</label><ElInput id="supplier-miss" v-model="reconForm.cacheMissTokens" class="num" inputmode="numeric" :placeholder="tr('如 350000')" /></div>
          <div class="field"><label for="supplier-write">{{ tr('缓存写入 5m Tokens') }}</label><ElInput id="supplier-write" v-model="reconForm.cacheWriteTokens" class="num" inputmode="numeric" :placeholder="tr('可选')" /></div>
          <div class="field"><label for="supplier-write-1h">{{ tr('缓存写入 1h Tokens') }}</label><ElInput id="supplier-write-1h" v-model="reconForm.cacheWrite1hTokens" class="num" inputmode="numeric" :placeholder="tr('可选')" /></div>
          <div class="field"><label for="supplier-output">{{ tr('输出 Tokens') }}</label><ElInput id="supplier-output" v-model="reconForm.outputTokens" class="num" inputmode="numeric" :placeholder="tr('如 420000')" /></div>
          <div class="field"><label for="supplier-reference">{{ tr('供应商凭证号') }}</label><ElInput id="supplier-reference" v-model="statementReference" class="mono" maxlength="256" :placeholder="tr('如 INV-2026-01')" /><span class="field-focus-tip">{{ tr('留存或查询快照时必填') }}</span></div>
        </div>

        <div class="sub-box">
          <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px">
            <div style="font-size: 12.5px; font-weight: 600; color: var(--text-secondary)">{{ tr('原生用量明细') }}</div>
            <ElButton class="btn btn-sm" @click="reconForm.nativeRows.push({ key: '', value: '' })">
              <Plus :size="13" /> <span>{{ tr('添加原生分项') }}</span>
            </ElButton>
          </div>
          <div class="sub">{{ tr('可选。按供应商账单填写 nativeUsage 中的计费项，例如图片张数或视频秒数。') }}</div>
          <div v-for="(nr, idx) in reconForm.nativeRows" :key="idx" style="display: grid; grid-template-columns: 1.5fr 1fr auto; gap: 8px; margin-bottom: 6px">
            <ElInput v-model="nr.key" class="mono" :placeholder="tr('如 outputImages / videoSeconds')" />
            <ElInput v-model="nr.value" class="num" type="text" inputmode="decimal" :placeholder="tr('十进制数量')" />
            <ElButton :aria-label="tr('移除')" class="btn btn-sm btn-danger btn-icon" @click="reconForm.nativeRows.splice(idx, 1)"><Trash2 :size="13" /></ElButton>
          </div>
        </div>

        <div class="hint">{{ tr('按接入点核对账单，请填写接入点 ID 和至少一项金额或用量。留空的项目不参与比对，实际为零时填 0。仅比对不会留存快照。') }}</div>
        <div style="display: flex; gap: 8px; flex-wrap: wrap">
          <ElButton class="btn btn-primary" native-type="submit" :disabled="!hasPerm('finance') || !canCompare || reconciling">
            <Scale :size="14" :stroke-width="1.8" />
            <span>{{ tr('执行比对') }}</span>
          </ElButton>
          <ElButton class="btn" :disabled="!hasPerm('finance') || !canCompare || !statementKey || savingStatement || statementsLoading" @click="saveStatement">
            <Save :size="14" :stroke-width="1.8" />
            <span>{{ tr('留存供应商账单快照') }}</span>
          </ElButton>
        </div>

        <div v-if="reconResult" class="card" style="background: var(--surface-subtle)">
          <div class="card-header">
            <div style="display: flex; align-items: center; gap: 8px">
              <h3>{{ tr('比对结论') }}</h3>
              <ElTag :type="reconResult.status === 'matched' ? 'success' : 'warning'" effect="light" size="small">{{ comparisonLabels[reconResult.status] || reconResult.status }}</ElTag>
            </div>
            <div class="num" style="font-size: 12.5px; color: var(--text-secondary)">
              {{ tr('已确认尝试：') }}<strong>{{ reconResult.confirmedAttempts ?? 0 }}</strong> {{ tr('· 待核尝试：') }}<strong>{{ reconResult.pendingAttempts ?? 0 }}</strong>
            </div>
          </div>
          <div class="table-wrap">
            <ElTable class="zw-table" table-layout="auto" :data="diffItems(reconResult)" row-key="label">
              <ElTableColumn :label="tr('核对维度')">
                <template #default="{ row: item }">{{ item.label }}</template>
              </ElTableColumn>
              <ElTableColumn :label="tr('差额（本地已确认 − 供应商账单）')">
                <template #default="{ row: item }">
                  <span class="num" style="font-weight: 600">{{ item.val ?? '—' }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('结论')">
                <template #default="{ row: item }">
                  <ElTag v-if="item.val != null" :type="isExactZero(item.val) ? 'success' : 'danger'" effect="light" size="small">
                    {{ isExactZero(item.val) ? tr('完全一致') : tr('存在差异') }}
                  </ElTag>
                  <span v-else>—</span>
                </template>
              </ElTableColumn>
            </ElTable>
          </div>
          <div v-if="reconResult.nativeComparison && Object.keys(reconResult.nativeComparison).length" style="padding: 12px 16px; border-top: 1px solid var(--border-subtle)">
            <div style="font-size: 12px; font-weight: 600; margin-bottom: 6px">{{ tr('原生计费单位核对') }}</div>
            <ElTable class="zw-table" table-layout="auto" :data="Object.entries(reconResult.nativeComparison)" :row-key="entry => entry[0]">
              <ElTableColumn :label="tr('原生分项')">
                <template #default="{ row: [key] }">
                  <span class="mono">{{ key }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('对账单上报')">
                <template #default="{ row: [, nc] }">
                  <span class="num">{{ nc.supplier ?? nc.reported ?? '—' }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('本地统计')">
                <template #default="{ row: [, nc] }">
                  <span class="num">{{ nc.observed ?? '—' }}</span>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('差额')">
                <template #default="{ row: [, nc] }">
                  <span class="num" style="font-weight: 600">{{ nc.delta ?? '—' }}</span>
                </template>
              </ElTableColumn>
            </ElTable>
          </div>
        </div>
      </form>
    </div>

    <div class="card">
      <div class="card-header">
        <h3>{{ tr('已留存供应商账单快照') }}</h3>
        <ElButton class="btn btn-sm" :disabled="!statementKey || statementsLoading || savingStatement" @click="loadSupplierStatements">{{ tr('查询快照') }}</ElButton>
      </div>
      <div class="table-wrap">
        <ElTable class="zw-table" table-layout="auto" :data="snapshot ? [snapshot] : []">
          <template #empty><span role="status">{{ snapshotError || (statementsLoading ? tr('正在查询…') : tr('按上方接入点 ID 和供应商凭证号查询单笔快照。')) }}</span></template>
          <ElTableColumn :label="tr('接入模型')">
            <template #default="{ row: snapshot }">
              <span class="mono" style="font-weight: 600">{{ snapshot.statement.endpointId }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('供应商凭证号')">
            <template #default="{ row: snapshot }">
              <span class="mono" style="overflow-wrap: anywhere">{{ snapshot.reference }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('账期区间')">
            <template #default="{ row: snapshot }">
              <span class="mono" style="font-size: 12px">{{ fmtTime(snapshot.statement.from) }} ~ {{ fmtTime(snapshot.statement.to) }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('账单金额')">
            <template #default="{ row: snapshot }">
              <ElTooltip :content="formatExactDecimal(snapshot.statement.amount, snapshot.statement.currency)">
                <span class="num">{{ formatSummaryMoney(snapshot.statement.amount, snapshot.statement.currency) }}</span>
              </ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('留存时间')">
            <template #default="{ row: snapshot }">
              <span class="num">{{ fmtTime(snapshot.receivedAt) }}</span>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>
    </div>
  </div>

  <!-- 5. Native Usage Tab -->
  <div v-else-if="tab === 'nativeUsage'" class="card">
    <div class="card-header" style="flex-wrap: wrap; gap: 8px">
      <h2>{{ tr('厂商原生多模态用量明细') }}</h2>
      <div style="display: flex; gap: 8px; flex-wrap: wrap; align-items: center">
        <TimeRangePicker
          v-model="nativeRange"
          align="left"
          :presets="billingPresets"
          :time-zone="adminSession.timeZone"
          :max-days="93"
        />
        <EntityFilterGroup
          inline
          :show-labels="false"
          :model="nativeFilter"
          :fields="['request', 'endpoint']"
          :overrides="nativeFilterOverrides"
          :items="{ endpoint: nativeEndpoints }"
          @submit="nativePage === 1 ? loadNativeUsage() : nativePage = 1"
        />
        <ElButton class="btn btn-primary btn-sm" :disabled="nativeLoading" @click="nativePage === 1 ? loadNativeUsage() : nativePage = 1">{{ tr('查询') }}</ElButton>
      </div>
    </div>
    <div class="table-wrap">
      <ElTable class="zw-table native-table" table-layout="auto" :data="nativeRows"
        :empty-text="nativeLoading ? tr('加载中…') : tr('暂无原生用量记录。')">
        <ElTableColumn :label="tr('Request ID / 账单 ID')">
          <template #default="{ row: u }">
            <div class="id-row">
              <span class="mono id-ellipsis native-id-ell" style="font-weight: 600" :title="u.requestId">{{ u.requestId }}</span>
            </div>
            <div class="mono id-ellipsis native-id-ell id-sub" :title="u.billingId || u.attemptId || '—'">{{ u.billingId || u.attemptId || '—' }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('接入点 / 模型')">
          <template #default="{ row: u }">
            <div class="mono id-ellipsis endpoint-ell" :title="u.endpointId || '—'">{{ u.endpointId || '—' }}</div>
            <div v-if="u.publicModel" class="mono id-ellipsis endpoint-ell id-sub" :title="u.publicModel">{{ u.publicModel }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('接口 / 状态')">
          <template #default="{ row: u }">
            <div style="white-space: nowrap">
              <ElTag type="info" effect="light" size="small" class="mono" :title="u.unit || u.metric || u.key">{{ formatNativeMetric(u.unit || u.metric || u.key) }}</ElTag>
              <ElTag v-if="u.status" :type="u.status === 'priced' ? 'success' : 'warning'" effect="light" size="small" style="margin-left: 4px">{{ formatBillingStatus(u.status) }}</ElTag>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('数量 / 应收')">
          <template #default="{ row: u }">
            <div class="num">
              <div class="native-qty mono" :title="String(u.usageSummary || (u.quantity ?? u.value ?? '—'))">{{ u.quantity ?? u.value ?? '—' }}</div>
              <div v-if="u.saleAmount != null" style="font-size: 11.5px; color: var(--text-muted)">
                <span :title="isUnknownSentinel(u.saleAmount) ? tr('未知 / 不计费') : formatExactDecimal(u.saleAmount, u.saleCurrency || 'CNY')">
                  {{ formatChargeMoney(u.saleAmount, u.saleCurrency || 'CNY') }}
                </span>
                <ElButton v-if="!isUnknownSentinel(u.saleAmount)" class="btn btn-ghost btn-sm btn-icon copy-inline-btn"
                  :aria-label="tr('复制完整精确值 ') + u.saleAmount" @click="emit('copy', u.saleAmount)">
                  <Copy :size="11" />
                </ElButton>
              </div>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('时间')">
          <template #default="{ row: u }">
            <span class="num" style="white-space: nowrap">{{ fmtTime(u.recordedAt || u.eventTime || u.createdAt) }}</span>
          </template>
        </ElTableColumn>
      </ElTable>
    </div>
    <div class="card-body" style="display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: 8px">
      <ElSelect
        v-model="nativePageSize"
        style="width: 96px"
        popper-class="zw-select-popper"
        :disabled="nativeLoading"
        :aria-label="tr('每页显示条数')"
        @change="nativePage = 1"
      >
        <ElOption v-for="size in [10, 20, 50]" :key="size" :value="size" :label="tr('{0} 条', size)" />
      </ElSelect>
      <ElButton class="btn btn-sm" :disabled="nativeLoading || nativePage === 1" @click="nativePage--">{{ tr('上一页') }}</ElButton>
      <span class="num">{{ nativePage }}</span>
      <ElButton class="btn btn-sm" :disabled="nativeLoading || !nativeHasMore" @click="nativePage++">{{ tr('下一页') }}</ElButton>
    </div>
  </div>
</template>

<style scoped>
.reconcile-form {
  max-width: 860px;
}
.reconcile-form .form-grid {
  --field-label-w: 124px;
  --field-label-wrap: nowrap;
}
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
