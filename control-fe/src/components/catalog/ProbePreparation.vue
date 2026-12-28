<script setup>
import { computed, ref, onBeforeUnmount, onMounted, watch } from 'vue'
import { AlertTriangle, ArrowUpRight, ChevronDown, RefreshCw } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm } from '../../api/client.js'
import { tr } from '../../i18n/index.js'
import { sameProbeTarget } from '../../utils/deliveryPreparation.js'
import { routeHash } from '../../utils/routeContext.js'
import { teamLabel } from '../../utils/teamLabel.js'
import { ElAlert, ElButton, ElTag, ElTooltip } from '../../utils/ui.js'

const props = defineProps({ route: { type: Object, required: true }, disabled: Boolean, current: String,
  prepaidLimits: Boolean, panelId: String })
const emit = defineEmits(['prepare', 'loaded', 'recheck'])
const facts = ref(null)
const error = ref('')
const loading = ref(false)
let revision = 0

async function load() {
  const request = ++revision
  const route = props.route
  error.value = ''
  loading.value = true
  if (!sameProbeTarget(route, facts.value)) facts.value = null
  const { endpointId, protocol, publicModel, modelId } = route.target
  try {
    const value = await controlApi.probeReadiness(endpointId, protocol, publicModel)
    if (request !== revision || route !== props.route) return
    if (!sameProbeTarget(route, value) || value.modelId !== modelId) throw new Error(tr('预估与当前接入点不一致，请重新读取。'))
    facts.value = value
  } catch (e) {
    if (request === revision) {
      facts.value = null
      error.value = e.message || tr('暂时无法核对体检条件，请重新检查。')
    }
  }
  if (request === revision && route === props.route) {
    loading.value = false
    emit('loaded')
  }
}

const missingLimits = computed(() => facts.value?.needsHold && !facts.value.specsReady)
const requiresSale = computed(() => adminSession.sitePreset !== 'internal' || facts.value?.needsHold)
const pricingOpen = computed(() => ['purchase', 'sale'].includes(props.current))
const pending = computed(() => {
  const info = facts.value
  if (!info) return []
  const rows = []
  if (missingLimits.value || props.prepaidLimits) rows.push({
    step: 'specs', label: tr('补齐模型规格'), allowed: hasPerm('catalog'),
  })
  if (!info.purchaseReady || requiresSale.value && !info.saleReady) rows.push({
    step: info.purchaseReady ? 'sale' : 'purchase', allowed: hasPerm('pricing'),
    label: info.purchaseReady ? tr('配置诊断报价') : !requiresSale.value || info.saleReady ? tr('配置采购价') : tr('配置采购价与诊断报价'),
  })
  if (info.keyAvailable && info.authorized && !info.fundsAvailable) rows.push({
    step: 'diagnostic', allowed: hasPerm('accounts') && hasPerm('finance'),
    label: tr('核对诊断团队额度'),
  })
  return rows
})

watch(() => props.route, load)
onMounted(load)
onBeforeUnmount(() => { revision++ })
defineExpose({ facts, load, loading })
</script>

<template>
  <div class="probe-setup" :aria-busy="loading">
    <div class="steps">
      <strong>{{ tr('完整体检') }}</strong>
      <ElTooltip :content="facts?.teamId || ''" :disabled="!facts?.teamId">
        <span class="steps sub" :tabindex="facts?.teamId ? 0 : undefined">
          {{ tr('由{0}结算', facts?.teamName ? teamLabel({ name: facts.teamName, diagnostic: true }) : tr('系统诊断团队')) }}
          <ElTag type="info" effect="light" size="small">{{ tr('内置') }}</ElTag>
        </span>
      </ElTooltip>
      <span v-if="loading || !facts && !error" class="loading-note" role="status">{{ tr('正在核对…') }}</span>
    </div>
    <ElAlert v-if="prepaidLimits && !facts" type="warning" :closable="false" show-icon class="missing-items">
      <span class="steps"><span class="missing-chip">{{ tr('预付调用缺少模型上限。') }}</span></span>
    </ElAlert>
    <ElAlert v-if="error" type="warning" :closable="false" show-icon>
      {{ error }}
      <ElButton class="btn btn-sm" :disabled="disabled" :aria-busy="disabled" @click="emit('recheck')">
        <RefreshCw :size="14" />{{ tr('重新检查') }}
      </ElButton>
    </ElAlert>
    <template v-else-if="facts">
      <ElAlert v-if="!facts.keyAvailable" type="warning" :closable="false" show-icon>{{ tr('诊断 Key 不可用，请联系管理员。') }}</ElAlert>
      <ElAlert v-else-if="!facts.authorized" type="warning" :closable="false" show-icon>
        <span class="steps">
          <span>{{ tr('诊断团队当前无权使用此调用名，请核对模型授权与访问范围。') }}</span>
          <a v-if="hasPerm('accounts') && facts.teamId" :href="routeHash('accounts', { teamId: facts.teamId })" target="_blank" rel="opener" class="btn btn-sm">
            {{ tr('管理诊断团队') }}<ArrowUpRight :size="14" />
          </a>
          <span v-else>{{ tr('请联系{0}管理员。', tr('租户与团队')) }}</span>
        </span>
      </ElAlert>
      <div v-if="pending.length" class="pending-bar">
        <div class="steps">
          <template v-for="row in pending" :key="row.step">
            <ElButton v-if="row.allowed" size="small" :type="row === pending[0] ? 'primary' : 'default'" native-type="button" :data-prepare="row.step"
              :disabled="disabled || loading" :aria-controls="panelId" :aria-expanded="current === row.step || pricingOpen && ['purchase', 'sale'].includes(row.step)"
              @click="emit('prepare', row.step, facts, $event.currentTarget)">
              <span>{{ row.label }}</span>
              <ChevronDown :size="13" />
            </ElButton>
            <span v-else class="sub">{{ tr('请联系有权限的管理员{0}。', row.label) }}</span>
          </template>
        </div>
        <div class="missing-inline" role="status">
          <AlertTriangle :size="13" class="missing-icon" aria-hidden="true" />
          <span v-if="prepaidLimits" class="missing-chip">{{ tr('预付调用缺少模型上限。') }}</span>
          <span v-else-if="missingLimits" class="missing-chip">{{ tr('缺少模型规格') }}</span>
          <span v-if="!facts.purchaseReady" class="missing-chip">{{ tr('缺少采购价') }}</span>
          <span v-if="requiresSale && !facts.saleReady" class="missing-chip">{{ tr('缺少诊断报价') }}</span>
          <span v-if="!facts.fundsAvailable" class="missing-chip">{{ tr('需核对可用额度') }}</span>
        </div>
      </div>
    </template>
    <slot name="preparation" />
    <slot :ready="!!facts?.keyAvailable && facts.authorized && !pending.some(row => row.step !== 'specs' || missingLimits)"
      :blocked="loading || !facts?.authorized || !facts.keyAvailable" />
  </div>
</template>

<style scoped>
.probe-setup { display: grid; gap: var(--space-3); overflow-wrap: anywhere; }
.probe-setup p { margin: 0; }
.steps { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); }
.pending-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3) var(--space-4);
}
.missing-inline {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  width: fit-content;
  margin-left: auto;
  padding: var(--space-2) var(--space-3);
  border-radius: var(--radius-full);
  background: var(--warn-soft, var(--warn-soft));
  border: 1px solid color-mix(in srgb, var(--warn) 24%, transparent);
}
.missing-icon { color: var(--warn); flex-shrink: 0; }
.missing-chip {
  display: inline-flex;
  align-items: center;
  padding: var(--space-hairline) var(--space-2);
  border-radius: var(--radius-full);
  background: var(--topbar-glass);
  color: var(--warn);
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  line-height: 1.4;
}
.steps a { text-decoration: none; }
.steps [aria-expanded="true"] { background: var(--accent-soft); color: var(--accent-soft-text); }
.steps [aria-expanded="true"] svg { transform: rotate(180deg); }
@media (prefers-reduced-motion: no-preference) {
  .steps [aria-expanded] svg { transition: transform var(--dur-fast) ease; }
}
</style>
