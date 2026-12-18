<script setup>
import { computed, ref, watch } from 'vue'
import { Check, Copy, Terminal, X } from 'lucide-vue-next'
import { portalApi, session } from '../api/client.js'
import { authorizedModels, clientConfig, clientOptions, keyPlaceholder, protocolFor } from '../utils/clientSetup.js'

const props = defineProps({ team: { type: Object, required: true } })
const dialog = ref(null)
const loading = ref(false)
const error = ref('')
const models = ref([])
const client = ref('curl')
const selected = ref('')
const copied = ref('')
const copyError = ref('')
const allowed = ref([])
const compatible = computed(() => models.value.filter(m => protocolFor(client.value, m)))
const current = computed(() => compatible.value.find(m => m.name === selected.value))
const config = computed(() => {
  try {
    return { blocks: clientConfig(client.value, current.value, session.modelApiBase) }
  } catch {
    return { blocks: [], message: '模型 API 地址无效，请联系管理员核对。' }
  }
})

let revision = 0
function reset() {
  revision++
  models.value = []
  allowed.value = []
  selected.value = ''
  copied.value = copyError.value = error.value = ''
  loading.value = false
}

async function open(restrictions = [], preferred = '') {
  reset()
  const ticket = revision
  const team = props.team
  allowed.value = [...restrictions]
  loading.value = true
  if (!dialog.value?.open) dialog.value?.showModal()
  try {
    const [, choices] = await Promise.all([
      portalApi.getModelApiBase(),
      authorizedModels(portalApi, team, restrictions, () => ticket === revision),
    ])
    if (ticket !== revision) return
    models.value = choices
    selected.value = choices.find(m => m.name === preferred)?.name || choices[0]?.name || ''
    client.value = 'curl'
  } catch {
    if (ticket === revision) error.value = '暂时无法获取接入地址或授权模型，请重试。'
  } finally {
    if (ticket === revision) loading.value = false
  }
}

function choose(id) {
  client.value = id
  if (!current.value) selected.value = compatible.value[0]?.name || ''
}

async function copy(block) {
  const ticket = revision
  copied.value = copyError.value = ''
  try {
    await navigator.clipboard.writeText(block.text)
    if (ticket === revision && config.value.blocks.includes(block)) copied.value = block.label
  } catch {
    if (ticket === revision) copyError.value = '无法写入剪贴板，请选中下方配置手动复制。'
  }
}

watch([client, selected], () => { copied.value = copyError.value = '' })
watch(() => [props.team.id, props.team.models, session.mode], () => {
  dialog.value?.close()
  reset()
})
defineExpose({ open })
</script>

<template>
  <dialog ref="dialog" class="modal client-drawer" aria-label="接入我的软件" @close="reset" @click.self="dialog?.close()">
    <div class="modal-inner">
      <div class="modal-header">
        <h3><Terminal :size="16" /> 接入我的软件</h3>
        <button class="btn btn-ghost btn-icon btn-sm" type="button" aria-label="关闭" @click="dialog?.close()"><X :size="16" /></button>
      </div>
      <div class="modal-body">
        <p class="hint">{{ team.name }} · {{ allowed.length ? '已按此 Key 的模型白名单筛选' : '当前团队的对话模型' }}</p>
        <p v-if="loading" role="status">正在读取模型与接入地址…</p>
        <div v-else-if="error" class="alert alert-danger" role="alert">
          {{ error }} <button class="btn btn-sm" type="button" @click="open(allowed)">重试</button>
        </div>
        <p v-else-if="!models.length" class="alert alert-info">暂无可接入的对话模型，请联系管理员核对团队授权、Key 白名单和已发布协议。</p>
        <template v-else>
          <div class="clients" role="group" aria-label="选择软件">
            <button v-for="item in clientOptions" :key="item.id" class="btn btn-sm" :class="{ 'btn-primary': client === item.id }"
              type="button" :aria-pressed="client === item.id" @click="choose(item.id)">{{ item.name }}</button>
          </div>
          <label v-if="compatible.length" class="field">
            <span>授权模型 <span class="badge">{{ protocolFor(client, current) }}</span></span>
            <select v-model="selected" class="select" aria-label="选择授权模型">
              <option v-for="entry in compatible" :key="entry.name" :value="entry.name">{{ entry.name }}</option>
            </select>
          </label>
          <p v-else class="alert alert-info">
            当前授权模型没有提供 {{ clientOptions.find(c => c.id === client)?.protocols.join(' 或 ') }} 协议，请切换软件或联系管理员。
          </p>
          <p v-if="config.message" class="alert alert-danger" role="alert">{{ config.message }}</p>
          <p v-if="config.blocks.length" class="hint">将 <code>{{ keyPlaceholder(client) }}</code> 替换成你保存的完整 Key。复制配置不会调用模型。</p>
          <p v-if="copyError" class="alert alert-warn" role="alert">{{ copyError }}</p>
          <div v-for="block in config.blocks" :key="block.label" class="config-snippet">
            <div class="copy-bar">
              <strong>{{ block.label }}</strong>
              <button type="button" class="btn btn-sm" @click="copy(block)">
                <Check v-if="copied === block.label" :size="13" /><Copy v-else :size="13" />
                <span aria-live="polite">{{ copied === block.label ? '已复制' : '复制配置' }}</span>
              </button>
            </div>
            <pre class="code-block" tabindex="0"><code>{{ block.text }}</code></pre>
          </div>
        </template>
      </div>
    </div>
  </dialog>
</template>

<style scoped>
dialog.client-drawer {
  inset: 0 0 0 auto;
  margin: 0;
  width: min(610px, 100vw);
  max-width: 100vw;
  height: 100dvh;
  max-height: 100dvh;
  border-radius: var(--radius-lg) 0 0 var(--radius-lg);
}
.client-drawer .modal-inner { height: 100%; min-height: 0; max-height: none; }
.client-drawer .modal-body { min-height: 0; overflow: auto; }
.client-drawer h3, .copy-bar, .clients { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.copy-bar { justify-content: space-between; font-size: 13px; margin-bottom: 8px; }
.copy-bar strong { overflow-wrap: anywhere; }
.client-drawer p, .client-drawer pre { margin: 0; }
.client-drawer pre { white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; }
.client-drawer .field { min-width: 0; }
.client-drawer select { max-width: 100%; }
</style>
