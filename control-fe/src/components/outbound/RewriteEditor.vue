<script setup>
import { computed, nextTick, ref, useId } from 'vue'
import { Plus, Trash2 } from 'lucide-vue-next'
import TokenLimitInput from '../../../../common-fe/src/components/TokenLimitInput.vue'
import { tr } from '../../i18n/index.js'
import { ElAlert, ElButton, ElDisclosure, ElInput, ElOption, ElSegmented, ElSelect, ElTag } from '../../utils/ui.js'
import { generators, ruleDraft } from './rewrite.js'

const props = defineProps({ draft: { type: Object, required: true }, issue: Object })
const uid = useId()
const open = ref(false)
const selected = ref(props.draft.groups.find(g => g.rows.length || g.mode === 'off')?.key ?? props.draft.groups[0].key)
const group = computed(() => props.draft.groups.find(g => g.key === selected.value))
const currentIssue = computed(() => props.issue?.key === selected.value ? props.issue : null)
const response = computed(() => selected.value === 'responseHeaders')
const names = computed(() => ({
  'openai-chat': 'OpenAI Chat', 'openai-responses': 'OpenAI Responses',
  'anthropic-messages': 'Anthropic Messages', 'google-gemini': 'Google Gemini',
  requestHeaders: tr('请求头 → 上游'), responseHeaders: tr('响应头 → 客户端'),
}))
const modes = computed(() => [
  { value: 'inherit', label: tr('沿用供应商') },
  { value: 'custom', label: tr('自定义') },
  { value: 'off', label: tr('关闭本组') },
])
const operations = computed(() => group.value.body ? {
  set: tr('强制设置'), default: tr('缺失时补齐'), delete: tr('移除字段'), capOutput: tr('最多输出'),
} : { from: tr('透传'), set: tr('写入') })
const kinds = computed(() => ({
  ...(group.value.body ? { number: tr('数字'), boolean: tr('布尔值') } : {}),
  string: tr('文本'), generator: tr('动态值'), template: tr('文本模板'),
}))
const generated = computed(() => ({
  'unix-millis': tr('Unix 毫秒'), 'unix-seconds': tr('Unix 秒'), 'iso-8601-utc': 'ISO 8601 UTC',
  'http-date': 'HTTP Date', 'uuid-v4': 'UUID v4', 'uuid-v7': 'UUID v7', 'uuid-hex': 'UUID hex',
  'public-model': tr('公开模型名'), 'request-id': tr('请求号'), 'attempt-id': tr('尝试号'),
}))
const sources = computed(() => generators.filter(name => !response.value || name !== 'attempt-id'))
const examples = computed(() => [...sources.value.map(name => name.replaceAll('-', '_')), 'random_hex:16', 'time:Asia/Shanghai:yyyyMMddHHmmss']
  .map(name => '${' + name + '}').join(' '))
const writesValue = row => row.op === 'set' || row.op === 'default'
const showTemplateHelp = computed(() => group.value.rows.some(r => writesValue(r) && r.kind === 'template'))
const summary = computed(() => {
  let count = 0
  let disabled = 0
  for (const current of props.draft.groups) {
    if (current.mode === 'off') disabled++
    else count += current.mode === 'inherit' ? current.inherited.length : current.rows.length
  }
  return [count ? tr('{0} 条改写', count) : '', disabled ? tr('关闭 {0} 组', disabled) : ''].filter(Boolean).join(' · ')
})
function targetLabel(item) {
  const target = item.body ? tr('{0} 请求体', names.value[item.key]) : names.value[item.key]
  if (item.mode === 'off') return target + ' · ' + tr('已关闭')
  const count = item.mode === 'inherit' ? item.inherited.length : item.rows.length
  return count ? target + ' · ' + count : target
}
function valueLabel(row) {
  return row.kind === 'template' ? tr('文本模板') : tr('写入值')
}
function example(row) {
  if (row.kind === 'template') return 'req_${request_id}'
  return row.kind === 'number' ? '0.7' : 'agent'
}
function inheritedLabel(rule) {
  if (group.value.body) return operations.value[rule.op]
  return rule.value == null && !rule.template && !rule.generator ? tr('透传') : tr('写入')
}
async function focusIssue() {
  selected.value = props.issue.key
  open.value = true
  await nextTick()
  const notice = document.getElementById(uid + '-issue')
  if (!notice) return
  notice.focus({ preventScroll: true })
  // ElCollapse sets its expanded height on the next frame. Scrolling sooner can leave the row clipped.
  await new Promise(requestAnimationFrame)
  const panel = notice.closest('.el-collapse-item__wrap')
  if (panel) await Promise.allSettled(panel.getAnimations().map(animation => animation.finished))
  if (document.activeElement === notice) notice.scrollIntoView({ block: 'center' })
}
defineExpose({ focusIssue })
</script>

<template>
  <ElDisclosure v-model:open="open" class="rewrite-editor">
    <template #title>
      <span>{{ tr('对话改写') }}</span>
      <span v-if="summary" class="u-accent">{{ summary }}</span>
      <span v-else class="u-caption">{{ tr('按协议改参、透传请求头与响应头') }}</span>
    </template>
    <div class="u-stack u-gap-4">
      <ElAlert type="info" show-icon :closable="false">{{ tr('已知计费与保留字段会直接拒绝保存；未登记的厂商扩展会按规则发往上游，请勿注入触发额外计费的参数。') }}</ElAlert>
      <div class="form-grid">
        <div class="field" :class="{ 'form-wide': !draft.endpoint }">
          <label :for="uid + '-target'">{{ tr('改写对象') }}</label>
          <ElSelect :id="uid + '-target'" v-model="selected" :aria-label="tr('改写对象')">
            <ElOption v-for="item in draft.groups" :key="item.key" :value="item.key" :label="targetLabel(item)" />
          </ElSelect>
        </div>
        <div v-if="draft.endpoint" class="field">
          <label :for="uid + '-mode'">{{ tr('本组规则') }}</label>
          <ElSegmented :id="uid + '-mode'" v-model="group.mode" :options="modes" :aria-label="tr('本组规则')" />
        </div>
      </div>

      <template v-if="group.mode === 'inherit'">
        <div class="sub">{{ group.inherited.length ? tr('以下规则来自供应商，选择自定义后可独立修改。') : tr('供应商尚未设置本组规则。') }}</div>
        <div v-for="(r, i) in group.inherited" :key="i" class="u-actions-group u-anywhere">
          <ElTag type="info" size="small">{{ inheritedLabel(r) }}</ElTag>
          <code class="mono">{{ r.path || r.name }}</code>
          <span v-if="r.op !== 'delete'" class="mono">{{ r.from ?? r.template ?? r.generator ?? JSON.stringify(r.value) }}</span>
        </div>
      </template>
      <div v-else-if="group.mode === 'off'" class="sub">{{ tr('此接入模型将跳过本组改写，即使供应商后续新增规则。') }}</div>
      <template v-else>
        <div class="sub">
          {{ draft.endpoint ? tr('本组将替换供应商同组规则。') : tr('适用于沿用该组默认值的接入模型。') }}
          {{ group.body ? tr('按实际出站协议先移除字段，再校验剩余来参，最后写入参数并核对输出上限。')
            : response ? tr('仅在成功响应中向客户公开指定头，请先确认可披露。')
            : tr('只向上游发送指定头，请勿填写密钥或透传敏感数据。') }}
        </div>

        <div v-for="(row, i) in group.rows" :key="group.key + '-' + i" class="rewrite-row rule-builder-row">
          <div class="field">
            <label :for="uid + '-op-' + i">{{ tr('操作') }}</label>
            <ElSelect :id="uid + '-op-' + i" v-model="row.op" :aria-label="tr('操作')">
              <ElOption v-for="(label, value) in operations" :key="value" :value="value" :label="label" />
            </ElSelect>
          </div>
          <div class="field">
            <label :for="uid + '-name-' + i">{{ group.body ? tr('参数路径') : tr('目标头名') }}</label>
            <ElInput v-if="row.op === 'capOutput'" :id="uid + '-name-' + i" :model-value="row.limitPath" class="mono" readonly />
            <ElInput v-else :id="uid + '-name-' + i" v-model="row.path" class="mono"
              :placeholder="tr('如：{0}', group.body ? 'metadata.tag' : response ? 'X-Upstream-Request-Id' : 'X-Partner-Trace')" />
          </div>
          <div v-if="row.op === 'capOutput'" class="field rewrite-value">
            <label :for="uid + '-limit-' + i">{{ tr('输出上限，只能收紧') }}</label>
            <TokenLimitInput :id="uid + '-limit-' + i" v-model="row.limit" :placeholder="tr('如：{0}', '4096')" />
          </div>
          <div v-else-if="row.op === 'from'" class="field rewrite-value">
            <label :for="uid + '-value-' + i">{{ response ? tr('上游响应头') : tr('客户端请求头') }}</label>
            <ElInput :id="uid + '-value-' + i" v-model="row.from" class="mono" :placeholder="tr('留空同名透传')" />
          </div>
          <template v-else-if="writesValue(row)">
            <div class="field">
              <label :for="uid + '-kind-' + i">{{ tr('取值方式') }}</label>
              <ElSelect :id="uid + '-kind-' + i" v-model="row.kind" :aria-label="tr('取值方式')">
                <ElOption v-for="(label, value) in kinds" :key="value" :value="value" :label="label" />
              </ElSelect>
            </div>
            <div class="field rewrite-value">
              <label :for="uid + '-value-' + i">{{ valueLabel(row) }}</label>
              <ElSelect v-if="row.kind === 'generator'" :id="uid + '-value-' + i" v-model="row.generator" :aria-label="valueLabel(row)">
                <ElOption v-for="name in sources" :key="name" :value="name" :label="generated[name]" />
                <ElOption v-if="!sources.includes(row.generator)" :value="row.generator" :label="row.generator.split(':')[0]" />
              </ElSelect>
              <ElSelect v-else-if="row.kind === 'boolean'" :id="uid + '-value-' + i" v-model="row.boolean" :aria-label="valueLabel(row)">
                <ElOption :value="true" :label="tr('是 · true')" />
                <ElOption :value="false" :label="tr('否 · false')" />
              </ElSelect>
              <ElInput v-else :id="uid + '-value-' + i" v-model="row[row.kind]" class="mono"
                :inputmode="row.kind === 'number' ? 'decimal' : 'text'"
                :placeholder="tr('如：{0}', example(row))" />
            </div>
          </template>
          <ElButton class="btn btn-icon btn-danger" native-type="button" :aria-label="tr('移除')" @click="group.rows.splice(i, 1)">
            <Trash2 :size="14" />
          </ElButton>
          <code v-if="writesValue(row) && row.kind === 'generator' && row.generator.includes(':')"
            class="mono form-wide u-anywhere">{{ row.generator }}</code>
          <div v-if="currentIssue?.index === i" :id="uid + '-issue'" class="form-wide u-danger u-anywhere" tabindex="-1" role="alert">
            {{ tr('第 {0} 条规则：{1}', i + 1, currentIssue.error) }}
          </div>
        </div>

        <div v-if="showTemplateHelp" class="sub u-anywhere">
          {{ tr('模板输出文本，最多 16 个占位符。可用示例') }}
          <code class="mono">{{ examples }}</code>
        </div>
        <div class="u-actions-group">
          <ElButton native-type="button" size="small" :disabled="group.rows.length >= 32" @click="group.rows.push(ruleDraft(group.key))">
            <Plus :size="13" /><span>{{ tr('添加规则') }}</span>
          </ElButton>
          <span class="sub">{{ group.body ? tr('缺失时补齐会保留 0、false 和空字符串。') : tr('可单独指定头名。x-stainless-* 等前缀仅支持同名透传。') }}</span>
        </div>
      </template>
      <div v-if="currentIssue && currentIssue.index == null" :id="uid + '-issue'" class="u-danger" tabindex="-1" role="alert">
        {{ currentIssue.error }}
      </div>
    </div>
  </ElDisclosure>
</template>

<style scoped>
.rewrite-row {
  display: grid;
  grid-template-columns: 160px minmax(0, 1fr) var(--form-control-height);
  gap: var(--space-4) var(--space-5);
  padding: var(--space-5);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
}
.rewrite-value { grid-column: 2 / -1; }
.rewrite-row > .btn-icon {
  grid-area: 1 / 3;
  align-self: end;
  height: var(--form-control-height);
}
@media (width < 840px) {
  .rewrite-row { grid-template-columns: minmax(0, 1fr) var(--form-control-height); }
  .rewrite-row > .btn-icon { grid-column: 2; }
  .rewrite-row > .field:not(:first-child) { grid-column: 1 / -1; }
}
</style>
