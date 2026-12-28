<script setup>
import { tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { RefreshCw, ShieldCheck } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm, uuid } from '../api/client.js'
import { chatRules, compatRequest, compatSettings, localProbe, probeLabel, probeState, verifiedCompat } from '../utils/probe.js'
import { ElTable, ElTableColumn, withDetailRows, detailRowSpan, ElButton, ElAlert, ElCheckbox, ElTag } from '../utils/ui.js'

const props = defineProps({
  endpointId: { type: String, required: true },
  protocol: { type: String, required: true },
  report: { type: Object, required: true },
  busy: Boolean,
})
const emit = defineEmits(['saved', 'editing', 'refresh'])
const saved = computed(() => compatSettings(props.report.appliedCompat))
const draft = ref(compatSettings(props.report.appliedCompat))
const changed = computed(() => JSON.stringify(saved.value) !== JSON.stringify(draft.value))
const evidence = ref({})
const review = ref(null)
const latest = ref(null)
const conflictNotice = ref(null)
let trigger
const running = ref('')
const error = ref('')
const notice = ref('')
const chat = computed(() => props.protocol === 'openai-chat')
const enabled = computed(() => !props.busy && !running.value && !latest.value && hasPerm('catalog') && chat.value)
const rows = computed(() => props.report.protocol === props.protocol ? (props.report.cases || []).map(row => ({
  ...row, state: probeState(row, chat.value ? saved.value : null, evidence.value[row.field]?.ok),
})) : [])
const probeRows = computed(() => withDetailRows(rows.value, row => row.field, row => review.value?.field === row.field))
const extras = computed(() => saved.value.stripFields.filter(field => !chatRules.some(r => r.strip && r.value === field)))
const conflict = computed(() => draft.value.stripFields.includes('response_format') && draft.value.rewriteRules.includes('response_format'))
const tagTypes = { 'badge-ok': 'success', 'badge-warn': 'warning', 'badge-danger': 'danger', 'badge-info': 'primary', 'badge-brand': 'primary' }
const tagType = cls => tagTypes[cls] || 'info'
let revision = 0

function toggleListValue(list, value, checked) {
  return checked ? (list.includes(value) ? list : [...list, value]) : list.filter(v => v !== value)
}

function toggleRule(rule, checked) {
  if (rule.strip) draft.value.stripFields = toggleListValue(draft.value.stripFields, rule.value, checked)
  else draft.value.rewriteRules = toggleListValue(draft.value.rewriteRules, rule.value, checked)
}

// A fresh native report or a rule change invalidates only the local recheck. Never write a native verdict.
watch(() => [props.report, props.endpointId, props.protocol, adminSession.mode, adminSession.userId, hasPerm('catalog')], () => {
  ++revision
  review.value = latest.value = trigger = null
  draft.value = compatSettings(props.report.appliedCompat)
  evidence.value = {}
  running.value = error.value = notice.value = ''
}, { flush: 'sync' })
watch(() => changed.value || !!running.value || !!review.value || !!latest.value, busy => emit('editing', busy), { flush: 'sync' })
onBeforeUnmount(() => { ++revision; emit('editing', false) })

function rulesText(config) {
  const settings = compatSettings(config)
  const labels = [...settings.rewriteRules, ...settings.stripFields.map(field => tr('移除 {0}', field))]
  if (settings.hideUnrequestedUsageFrame) labels.push(tr('隐藏客户端未请求的末尾 usage 帧'))
  return labels.join(' · ') || tr('无')
}

async function checkLatest(retesting, current) {
  const id = props.endpointId
  const { supported, data } = await controlApi.getEndpointProbe(id)
  if (current !== revision || !hasPerm('catalog') || id !== props.endpointId) return
  if (!supported || data?.endpointId && data.endpointId !== id || data?.estimate?.endpointId && data.estimate.endpointId !== id) {
    throw new Error(tr('保存失败，请检查接入点是否存在。'))
  }
  if (JSON.stringify(compatSettings(data?.appliedCompat)) !== JSON.stringify(saved.value) ||
      retesting && (data?.probedAt !== props.report.probedAt || data?.requestId !== props.report.requestId ||
        data?.protocol !== props.protocol || data?.estimate?.publicModel !== props.report.estimate?.publicModel ||
        data?.estimate?.catalogRevision !== props.report.estimate?.catalogRevision)) {
    evidence.value = {}
    latest.value = data || {}
    nextTick(() => conflictNotice.value?.scrollIntoView({ block: 'nearest' }))
    throw new Error(tr('保存的规则或原生报告已变化。请核对本地选择后采用最新记录。'))
  }
}

function acceptLatest() {
  if (!latest.value || !hasPerm('catalog') || props.busy || running.value) return
  emit('refresh', props.endpointId, latest.value)
}

async function save() {
  if (!enabled.value || !changed.value || conflict.value || review.value) return
  const current = revision
  const id = props.endpointId
  const selection = compatSettings(draft.value)
  running.value = 'save'
  error.value = notice.value = ''
  try {
    await checkLatest(false, current)
    if (current !== revision || !hasPerm('catalog')) return
    const result = await controlApi.applyEndpointCompat(id, selection)
    if (current !== revision) return
    if (!result.supported) throw new Error(tr('保存失败，请检查接入点是否存在。'))
    evidence.value = {}
    emit('saved', id, selection)
  } catch (e) {
    if (current === revision) error.value = e.message
  } finally {
    if (current === revision) running.value = ''
  }
}

const retestWarning = computed(() => {
  if (!review.value) return ''
  const { request, field, demo } = review.value
  const warning = demo ? demoHints.probeWarning : tr('将使用诊断团队额度发起 1 次模型调用，最多输出 128 Token，可能产生费用。')
  const rule = chatRules.find(item => item.field === field)
  const target = [request.endpointId, request.publicModel, field, rule?.label].filter(Boolean).join(' · ')
  return tr('{0}\n按接入点已保存的规则复测，原生报告保持不变。{1}', target, warning)
})

function reviewRetest(field, button) {
  if (!enabled.value || changed.value || !rows.value.some(r => r.field === field && r.state.retry)) return
  const request = compatRequest(props.endpointId, field, props.report.estimate?.publicModel)
  trigger = button
  review.value = { field, request, demo: adminSession.mode === 'demo' }
  nextTick(() => button?.closest('tr')?.nextElementSibling?.scrollIntoView({ block: 'nearest' }))
}

function cancelRetest() {
  review.value = null
  trigger?.focus()
  trigger = null
}

async function retest() {
  if (!review.value || !enabled.value || changed.value) return
  const { request, field, demo } = review.value
  cancelRetest()
  if (!rows.value.some(row => row.field === field && row.state.retry) ||
      props.endpointId !== request.endpointId || demo !== (adminSession.mode === 'demo')) return
  const current = revision
  running.value = field
  delete evidence.value[field]
  error.value = notice.value = ''
  let sent = false
  try {
    await checkLatest(true, current)
    if (current !== revision || !hasPerm('catalog') || props.busy || changed.value) return
    sent = !demo
    const result = demo ? { requestId: uuid() } : await controlApi.invokePlayground(request)
    if (current !== revision) return
    const ok = demo || verifiedCompat(request, result)
    evidence.value[field] = { ok, id: result?.requestId }
    if (ok) notice.value = tr('本次复测已通过。适配仅表示转换后能取得有效回复，不保证语义完全一致。')
    else error.value = tr('未确认实际转换或未收到有效回复。请核对请求记录和已生效规则，避免重复调用。')
  } catch (e) {
    if (current === revision) error.value = sent ? tr('{0} 如请求已发出，请先核对原请求，避免重复计费。', e.message) : e.message
  } finally {
    if (current === revision) running.value = ''
  }
}
</script>

<template>
  <div class="compat">
    <p v-if="report.probedAt && report.protocol !== protocol" class="hint">{{ tr('上次报告为 {0}，不能用于判断当前协议。', report.protocol) }}</p>
    <p v-if="rows.length" class="hint">
      {{ tr('原生体检始终跳过兼容规则。复测只验证所选项，结果在本次查看期间有效，不覆盖原生体检结论。') }}
    </p>
    <div v-if="rows.length" class="table-wrap">
      <ElTable class="zw-table" table-layout="auto" :data="probeRows" row-key="key" :span-method="detailRowSpan(3)">
        <ElTableColumn :label="tr('测试项 / 原生耗时')">
          <template #default="{ row: { item: row, detail } }">
            <template v-if="detail">
              <div :id="'retest-' + row.field">
                <div class="retest-review">
                  <p>{{ retestWarning }}</p>
                  <div class="actions">
                    <ElButton class="btn btn-sm" @click="cancelRetest">{{ tr('取消') }}</ElButton>
                    <ElButton class="btn btn-sm btn-primary" :disabled="!enabled || changed" @click="retest">{{ tr('确认复测') }}</ElButton>
                  </div>
                </div>
              </div>
            </template>
            <template v-else>
              <strong>{{ probeLabel(row) }}</strong>
              <div class="mono sub">{{ row.latencyMs }} ms</div>
            </template>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('实测结论')">
          <template #default="{ row: { item: row } }">
            <ElTag :type="tagType(row.state.badge)" effect="light" size="small">{{ row.state.label }}</ElTag>
            <ElButton v-if="row.state.retry && hasPerm('catalog')" class="btn btn-sm"
              :disabled="!enabled || changed" :aria-expanded="review?.field === row.field" :aria-controls="'retest-' + row.field" @click="reviewRetest(row.field, $event.currentTarget)">
              <RefreshCw :size="12" :class="{ spin: running === row.field }" />
              {{ running === row.field ? tr('复测中…') : tr('按已保存规则复测') }}
            </ElButton>
            <div v-if="evidence[row.field]?.id" class="mono sub">{{ tr('复测 ID {0}', evidence[row.field].id) }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('原生详情与建议')">
          <template #default="{ row: { item: row } }">
            <strong v-if="localProbe(row)">{{ tr('上游未验证 · {0}', row.localProfile === 'prepaid-single-text-generation' ? tr('预授权仅允许单次文本生成') : row.localProfile) }}</strong>
            <div>{{ row.detail }}</div>
            <div v-if="row.suggestion && !localProbe(row)" class="hint">{{ tr('建议 {0}', row.suggestion.desc || row.suggestion.field) }}</div>
          </template>
        </ElTableColumn>
      </ElTable>
    </div>

    <template v-if="chat">
      <fieldset class="sub-box" :disabled="!enabled || !!review">
        <legend>{{ tr('Chat 兼容规则') }}</legend>
        <p class="hint">{{ tr('只保存手工选择，原生体检不会开启或关闭任何规则。关闭转换会按原字段发送。') }}</p>
        <div class="options">
          <ElCheckbox
            v-for="rule in chatRules"
            :key="rule.value"
            :model-value="rule.strip ? draft.stripFields.includes(rule.value) : draft.rewriteRules.includes(rule.value)"
            :disabled="!enabled || !!review"
            @update:model-value="toggleRule(rule, $event)"
          >{{ rule.label }}</ElCheckbox>
          <ElCheckbox
            v-for="field in extras"
            :key="field"
            :model-value="draft.stripFields.includes(field)"
            :disabled="!enabled || !!review"
            @update:model-value="draft.stripFields = toggleListValue(draft.stripFields, field, $event)"
          >{{ tr('移除 {0}', field) }}</ElCheckbox>
          <ElCheckbox v-model="draft.hideUnrequestedUsageFrame" :disabled="!enabled || !!review">
            {{ tr('隐藏客户端未请求的末尾 usage 帧') }}
          </ElCheckbox>
        </div>
      </fieldset>
      <div v-if="changed && !latest" class="actions">
        <span class="hint">{{ conflict ? tr('response_format 不能同时移除和改写。') : tr('有未保存的更改，保存或撤销后再检测。') }}</span>
        <ElButton class="btn btn-sm" :disabled="!enabled" @click="draft = compatSettings(saved)">{{ tr('撤销选择') }}</ElButton>
        <ElButton class="btn btn-primary btn-sm" :disabled="!enabled || conflict" @click="save">
          <ShieldCheck :size="14" /> {{ tr('保存兼容改写配置') }}
        </ElButton>
      </div>
    </template>
    <ElAlert v-if="error" type="warning" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
    <div v-if="latest" ref="conflictNotice" class="sub-box comparison">
      <p>{{ tr('本地选择') }} · {{ rulesText(draft) }}</p>
      <p>{{ tr('最新记录') }} · {{ rulesText(latest.appliedCompat) }}</p>
      <p v-if="latest.requestId" class="mono">{{ tr('请求 ID') }} · {{ latest.requestId }}</p>
      <ElButton class="btn btn-sm" :disabled="!!running || busy" @click="acceptLatest">{{ tr('采用最新记录') }}</ElButton>
    </div>
    <ElAlert v-if="notice" type="success" :closable="false" show-icon role="status">{{ notice }}</ElAlert>
  </div>
</template>

<style scoped>
.compat { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); min-width: 0; flex-shrink: 0; }
p { margin: 0; }
.table-wrap { border: 1px solid var(--border); border-radius: var(--radius-md); }
.zw-table :deep(td) { white-space: normal; overflow-wrap: anywhere; font-size: var(--font-size-12); }
.zw-table :deep(td:nth-child(2)) { min-width: 175px; width: 24%; }
.zw-table :deep(td button) { display: flex; margin-top: var(--space-2); }
fieldset { margin: 0; min-width: 0; }
legend { font-weight: var(--weight-semibold); }
.options { margin-top: var(--space-3); display: grid; grid-template-columns: repeat(auto-fit, minmax(min(295px, 100%), 1fr)); gap: var(--space-3); }
.options :deep(.el-checkbox) { align-items: flex-start; }
.options :deep(.el-checkbox__input) { margin-top: var(--space-1); }
.actions { display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: var(--space-3); }
.retest-review, .comparison { white-space: pre-line; overflow-wrap: anywhere; font-size: var(--font-size-13); }
.comparison { display: grid; justify-items: start; gap: var(--space-3); }
@media (width < 600px) {
  .zw-table :deep(:is(table, tbody, tr, td)) { display: block; width: 100%; }
  .zw-table :deep(thead) { display: none; }
  .zw-table :deep(td:nth-child(2)) { width: 100%; }
}
</style>
