<script setup>
import { tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { RefreshCw, ShieldCheck } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm, uuid } from '../api/client.js'
import { chatRules, compatRequest, compatSettings, localProbe, probeLabel, probeState, verifiedCompat } from '../utils/probe.js'

const props = defineProps({
  endpointId: { type: String, required: true },
  protocol: { type: String, required: true },
  report: { type: Object, required: true },
  busy: Boolean,
})
const emit = defineEmits(['saved', 'editing'])
const saved = computed(() => compatSettings(props.report.appliedCompat))
const draft = ref(compatSettings(props.report.appliedCompat))
const changed = computed(() => JSON.stringify(saved.value) !== JSON.stringify(draft.value))
const evidence = ref({})
const running = ref('')
const error = ref('')
const notice = ref('')
const chat = computed(() => props.protocol === 'openai-chat')
const enabled = computed(() => !props.busy && !running.value && hasPerm('catalog') && chat.value)
const rows = computed(() => props.report.protocol === props.protocol ? (props.report.cases || []).map(row => ({
  ...row, state: probeState(row, chat.value ? saved.value : null, evidence.value[row.field]?.ok),
})) : [])
const extras = computed(() => saved.value.stripFields.filter(field => !chatRules.some(r => r.strip && r.value === field)))
const conflict = computed(() => draft.value.stripFields.includes('response_format') && draft.value.rewriteRules.includes('response_format'))
let revision = 0

// A fresh native report or a rule change invalidates only the local recheck. Never write a native verdict.
watch(() => [props.report, props.endpointId, props.protocol], () => {
  ++revision
  draft.value = compatSettings(props.report.appliedCompat)
  evidence.value = {}
  running.value = error.value = notice.value = ''
}, { flush: 'sync' })
watch(() => changed.value || !!running.value, busy => emit('editing', busy), { flush: 'sync' })
onBeforeUnmount(() => { ++revision; emit('editing', false) })

async function checkLatest(retesting) {
  const { supported, data } = await controlApi.getEndpointProbe(props.endpointId)
  if (!supported || JSON.stringify(compatSettings(data?.appliedCompat)) !== JSON.stringify(saved.value) ||
      (retesting && (data?.probedAt !== props.report.probedAt || data?.requestId !== props.report.requestId))) {
    throw new Error(tr('保存的规则或原生报告已变化。请关闭弹窗，刷新接入点后再操作。'))
  }
}

async function save() {
  if (!enabled.value || !changed.value || conflict.value) return
  const current = revision
  const id = props.endpointId
  const selection = compatSettings(draft.value)
  running.value = 'save'
  error.value = notice.value = ''
  try {
    await checkLatest(false)
    if (current !== revision) return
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

async function retest(field) {
  if (!enabled.value || changed.value || !rows.value.some(r => r.field === field && r.state.retry)) return
  const request = compatRequest(props.endpointId, field, props.report.estimate?.publicModel)
  const demo = adminSession.mode === 'demo'
  const warning = demo ? demoHints.probeWarning : tr('将使用诊断团队额度发起 1 次模型调用，最多输出 128 Token，可能产生费用。')
  const target = [request.endpointId, request.publicModel, field].filter(Boolean).join(' · ')
  if (!window.confirm(tr('{0}\n按接入点已保存的规则复测，原生报告保持不变。{1}', target, warning))) return
  const current = revision
  running.value = field
  delete evidence.value[field]
  error.value = notice.value = ''
  try {
    await checkLatest(true)
    if (current !== revision) return
    const result = demo ? { requestId: uuid() } : await controlApi.invokePlayground(request)
    if (current !== revision) return
    const ok = demo || verifiedCompat(request, result)
    evidence.value[field] = { ok, id: result?.requestId }
    if (ok) notice.value = tr('本次复测已通过。适配仅表示转换后能取得有效回复，不保证语义完全一致。')
    else error.value = tr('未确认实际转换或未收到有效回复。请核对请求记录和已生效规则，避免重复调用。')
  } catch (e) {
    if (current === revision) error.value = e.message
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
      <table class="data-table">
        <thead><tr><th>{{ tr('测试项 / 原生耗时') }}</th><th>{{ tr('实测结论') }}</th><th>{{ tr('原生详情与建议') }}</th></tr></thead>
        <tbody>
          <tr v-for="row in rows" :key="row.field">
            <td>
              <strong>{{ probeLabel(row) }}</strong>
              <div class="mono sub">{{ row.latencyMs }} ms</div>
            </td>
            <td>
              <span class="badge" :class="row.state.badge">{{ row.state.label }}</span>
              <button v-if="row.state.retry && hasPerm('catalog')" type="button" class="btn btn-sm"
                :disabled="!enabled || changed" @click="retest(row.field)">
                <RefreshCw :size="12" :class="{ spin: running === row.field }" />
                {{ running === row.field ? tr('复测中…') : tr('按已保存规则复测') }}
              </button>
              <div v-if="evidence[row.field]?.id" class="mono sub">{{ tr('复测 ID {0}', evidence[row.field].id) }}</div>
            </td>
            <td>
              <strong v-if="localProbe(row)">{{ tr('上游未验证 · {0}', row.localProfile === 'prepaid-single-text-generation' ? tr('预授权仅允许单次文本生成') : row.localProfile) }}</strong>
              <div>{{ row.detail }}</div>
              <div v-if="row.suggestion && !localProbe(row)" class="hint">{{ tr('建议 {0}', row.suggestion.desc || row.suggestion.field) }}</div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <template v-if="chat">
      <fieldset class="sub-box" :disabled="!enabled">
        <legend>{{ tr('Chat 兼容规则') }}</legend>
        <p class="hint">{{ tr('只保存手工选择，原生体检不会开启或关闭任何规则。关闭转换会按原字段发送。') }}</p>
        <div class="options">
          <label v-for="rule in chatRules" :key="rule.value">
            <input v-if="rule.strip" type="checkbox" v-model="draft.stripFields" :value="rule.value" />
            <input v-else type="checkbox" v-model="draft.rewriteRules" :value="rule.value" />
            {{ rule.label }}
          </label>
          <label v-for="field in extras" :key="field">
            <input type="checkbox" v-model="draft.stripFields" :value="field" /> {{ tr('移除 {0}', field) }}
          </label>
          <label><input v-model="draft.hideUnrequestedUsageFrame" type="checkbox" /> {{ tr('隐藏客户端未请求的末尾 usage 帧') }}</label>
        </div>
      </fieldset>
      <div v-if="changed" class="actions">
        <span class="hint">{{ conflict ? tr('response_format 不能同时移除和改写。') : tr('有未保存的更改，保存或撤销后再检测。') }}</span>
        <button class="btn btn-sm" type="button" :disabled="!enabled" @click="draft = compatSettings(saved)">{{ tr('撤销选择') }}</button>
        <button class="btn btn-primary btn-sm" type="button" :disabled="!enabled || conflict" @click="save">
          <ShieldCheck :size="14" /> {{ tr('保存兼容改写配置') }}
        </button>
      </div>
    </template>
    <p v-if="error" class="alert alert-warn" role="alert">{{ error }}</p>
    <p v-if="notice" class="alert alert-ok" role="status">{{ notice }}</p>
  </div>
</template>

<style scoped>
.compat { display: grid; grid-template-columns: minmax(0, 1fr); gap: 10px; min-width: 0; flex-shrink: 0; }
p { margin: 0; }
.table-wrap { border: 1px solid var(--border); border-radius: 10px; }
td { white-space: normal; overflow-wrap: anywhere; font-size: 12px; }
td:nth-child(2) { min-width: 175px; width: 24%; }
td button { display: flex; margin-top: 6px; }
fieldset { margin: 0; min-width: 0; }
legend { font-weight: 600; }
.options { margin-top: 10px; display: grid; grid-template-columns: repeat(auto-fit, minmax(min(295px, 100%), 1fr)); gap: 10px; }
label { display: flex; align-items: flex-start; gap: 6px; font-size: 13px; }
.actions { display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: 8px; }
</style>
