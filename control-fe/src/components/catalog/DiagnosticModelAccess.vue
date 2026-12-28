<script setup>
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { RefreshCw } from 'lucide-vue-next'
import { controlApi, hasPerm } from '../../api/client.js'
import { tr } from '../../i18n/index.js'
import { explicitDiagnostics } from '../../utils/teamLabel.js'
import { ElAlert, ElButton, ElInput, ElTag } from '../../utils/ui.js'
import TeamModelGrants from './TeamModelGrants.vue'

const props = defineProps({ team: { type: Object, required: true } })
const emit = defineEmits(['updated'])
const search = ref('')
const pending = ref('')
const busy = ref(false)
const warning = ref('')
const result = ref('')
const needsRead = ref(false)
const feedback = ref(null)
let disposed = false
onBeforeUnmount(() => { disposed = true })
const denied = computed(() => new Set(props.team.deniedModels))
const names = computed(() => {
  const term = search.value.trim().toLowerCase()
  return [...new Set([...denied.value, ...(props.team.effectiveModels || [])])]
    .filter(name => name.toLowerCase().includes(term))
})

async function review(name, button) {
  result.value = ''
  pending.value = pending.value === name ? '' : name
  await nextTick()
  button.closest('.diagnostic-model')?.scrollIntoView({ block: 'nearest' })
}

async function apply(name) {
  const { id, diagnostic, deniedModels } = props.team
  if (!diagnostic || explicitDiagnostics(props.team) || busy.value || !hasPerm('accounts') || !Array.isArray(deniedModels)) return
  if (name && (name !== pending.value || needsRead.value)) return
  busy.value = true
  warning.value = result.value = pending.value = ''
  const prior = [...deniedModels]
  const close = !denied.value.has(name)
  if (name) {
    const next = close ? [...prior, name] : prior.filter(item => item !== name)
    try {
      await controlApi.setDiagnosticExclusions(id, next, prior)
    } catch (error) {
      warning.value = error.message
    }
  }
  try {
    if (disposed) return
    const saved = await controlApi.getTeam(id)
    if (disposed || id !== props.team.id) return
    if (saved?.id !== id || !saved.diagnostic || !Array.isArray(saved.deniedModels) || !Array.isArray(saved.effectiveModels)) {
      throw new Error(tr('未能核对最新诊断权限。请重新检查。'))
    }
    emit('updated', id, saved.models, saved.effectiveModels, saved.deniedModels)
    needsRead.value = false
    if (!name || saved.deniedModels.includes(name) === close) {
      warning.value = ''
      result.value = tr('已核对诊断权限，网关刷新后生效。')
    } else if (!warning.value) {
      warning.value = tr('团队或模型授权已变化，请刷新后重新核对。')
    }
  } catch {
    needsRead.value = true
    warning.value = tr('未能核对最新诊断权限。请重新检查。')
  } finally {
    busy.value = false
    await nextTick()
    if (!disposed && document.activeElement === document.body) feedback.value?.focus()
  }
}
</script>

<template>
  <template v-if="explicitDiagnostics(team) && hasPerm('accounts')">
    <TeamModelGrants :team="team" @updated="(...args) => emit('updated', ...args)" @toast="message => result = message" />
    <p v-if="result" class="hint" role="status">{{ result }}</p>
  </template>
  <div v-else-if="team.diagnostic && hasPerm('accounts')" class="card-body diagnostic-grants" :aria-busy="busy">
    <p class="hint">{{ tr('新上架且有可用接入点的模型默认可体检和试调。关闭仅影响系统诊断团队，不改变客户授权。') }}</p>
    <ElInput v-model="search" type="search" :placeholder="tr('搜索对外调用名')" :aria-label="tr('搜索对外调用名')"
      @input="pending = ''" />
    <div v-if="warning" ref="feedback" tabindex="-1">
      <ElAlert type="warning" :closable="false" show-icon>
        {{ warning }}
        <ElButton v-if="needsRead" size="small" native-type="button" :disabled="busy" @click="apply()">
          <RefreshCw :size="14" :class="{ 'animate-spin': busy }" />{{ tr('重新检查') }}
        </ElButton>
      </ElAlert>
    </div>
    <p v-else-if="result" ref="feedback" class="hint" role="status" tabindex="-1">{{ result }}</p>
    <p v-if="!names.length" class="hint">{{ tr('没有匹配的模型。') }}</p>
    <div v-for="(name, index) of names" :key="name" class="diagnostic-model">
      <code class="mono">{{ name }}</code>
      <ElTag v-if="denied.has(name)" type="warning" effect="light" size="small">{{ tr('已关闭诊断') }}</ElTag>
      <ElButton size="small" native-type="button" :disabled="busy || needsRead"
        :aria-expanded="pending === name" :aria-controls="'diagnostic-action-' + index" @click="review(name, $event.currentTarget)">
        {{ pending === name ? tr('取消') : denied.has(name) ? tr('恢复诊断') : tr('关闭诊断') }}
      </ElButton>
      <div v-if="pending === name" :id="'diagnostic-action-' + index" class="diagnostic-action">
        <p>{{ denied.has(name) ? tr('恢复后，管理员可再次发起付费体检和试调。') : tr('关闭后，管理员将无法使用此调用名体检和试调。') }}</p>
        <ElButton size="small" type="primary" native-type="button" @click="apply(name)">
          {{ denied.has(name) ? tr('确认恢复') : tr('确认关闭') }}
        </ElButton>
      </div>
    </div>
  </div>
</template>

<style scoped>
.diagnostic-grants { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); }
.diagnostic-model { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); border-top: 1px solid var(--border); padding-top: var(--space-3); }
.diagnostic-model code { flex: 1 1 160px; min-width: 0; white-space: normal; overflow-wrap: anywhere; }
.diagnostic-action { flex-basis: 100%; display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); }
.diagnostic-action p { flex: 1 1 200px; margin: 0; }
</style>
