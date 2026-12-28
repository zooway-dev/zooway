<script setup>
import { onBeforeUnmount, onMounted, ref, toRef } from 'vue'
import { RefreshCw } from 'lucide-vue-next'
import { controlApi, hasPerm } from '../../api/client.js'
import { tr } from '../../i18n/index.js'
import { samePreparation } from '../../utils/deliveryPreparation.js'
import TokenLimitInput from '../../../../common-fe/src/components/TokenLimitInput.vue'
import { ElButton, ElAlert } from '../../utils/ui.js'

const props = defineProps({ target: { type: Object, required: true }, inputs: { type: Object, default: () => ({}) }, checking: Boolean })
const emit = defineEmits(['complete', 'busy', 'loaded', 'recheck'])
const model = ref(null)
const context = toRef(props.inputs, 'context', '')
const output = toRef(props.inputs, 'output', '')
const error = ref('')
const saving = ref(false)
const recheck = ref(false)
let disposed = false

onBeforeUnmount(() => { disposed = true })
onMounted(load)

async function load() {
  const target = props.target
  try {
    const [info, row] = await Promise.all([
      controlApi.probeReadiness(target.endpointId, target.protocol, target.publicModel),
      controlApi.catalogDetail('models', target.modelId),
    ])
    if (disposed) return
    if (!samePreparation(info, target) || row?.id !== target.modelId || !hasPerm('catalog')) {
      throw new Error(tr('模型与渠道配置已变化或无法核实。请重新检查后再预览。'))
    }
    model.value = row
    if (row.contextWindow > 0) context.value = String(row.contextWindow)
    if (row.maxOutputTokens > 0) output.value = String(row.maxOutputTokens)
  } catch (e) {
    recheck.value = true
    error.value = e.message
  }
  if (!disposed) emit('loaded')
}

async function save() {
  if (!model.value || disposed || saving.value || recheck.value || !hasPerm('catalog')) return
  const missing = {}
  if (!(model.value.contextWindow > 0)) missing.contextWindow = Number(context.value)
  if (!(model.value.maxOutputTokens > 0)) missing.maxOutputTokens = Number(output.value)
  if (!Object.keys(missing).length) return
  if (Object.values(missing).some(n => !Number.isSafeInteger(n) || n < 1)) {
    error.value = tr('请输入已确认的正整数上限。')
    return
  }
  saving.value = true
  emit('busy', true)
  try {
    await controlApi.saveCatalog('models', props.target.modelId, missing, { expectedRevision: Number(props.target.catalogRevision) })
  } catch (e) {
    error.value = e.message
    recheck.value = e.status === 409 || !(e.status >= 400 && e.status < 500)
    return
  } finally {
    saving.value = false
    if (!disposed) emit('busy', false)
  }
  if (!disposed && hasPerm('catalog')) emit('complete')
}
</script>

<template>
  <div class="prepare-limits" :aria-busy="saving">
    <form @submit.prevent="save">
      <strong>{{ tr('模型型号') }} · <span class="mono">{{ target.modelId }}</span></strong>
      <p class="sub">{{ tr('这些上限会影响该型号下所有接入点的预付准入。请按各渠道都支持的规格填写，已设置的值保持不变。') }}</p>
      <div v-if="model" class="limits">
        <label v-if="!(model.contextWindow > 0)" class="field">{{ tr('上下文窗口') }}
          <TokenLimitInput required v-model="context" :disabled="saving" />
        </label>
        <label v-if="!(model.maxOutputTokens > 0)" class="field">{{ tr('最大输出 Token') }}
          <TokenLimitInput required v-model="output" :disabled="saving" />
        </label>
      </div>
      <p v-else-if="!error" class="loading-note" role="status">{{ tr('正在核对…') }}</p>
      <ElAlert v-if="error" type="warning" :closable="false" show-icon>
        {{ error }}
        <ElButton v-if="recheck" class="btn btn-sm" :disabled="checking" :aria-busy="checking" @click="emit('recheck')">
          <RefreshCw :size="14" />{{ tr('重新检查') }}
        </ElButton>
      </ElAlert>
      <ElButton v-if="model && !(model.contextWindow > 0 && model.maxOutputTokens > 0)" native-type="submit" class="btn btn-primary" :disabled="saving || recheck">
        {{ tr('保存规格') }}
      </ElButton>
    </form>
  </div>
</template>

<style scoped>
form { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); }
p { margin: 0; }
.limits { display: flex; flex-wrap: wrap; gap: var(--space-4); }
.limits label { flex: 1 1 200px; min-width: 0; }
.btn-primary { justify-self: end; }
</style>
