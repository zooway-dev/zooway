<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowUpRight, BookOpen, CheckCircle2, ChevronDown, RefreshCw, X } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm } from '../../api/client.js'
import { locale, tr } from '../../i18n/index.js'
import { firstSteps, readFirstSteps } from '../../utils/firstSteps.js'
import { operatorGuide } from '../../utils/navigation.js'
import CatalogPicker from '../catalog/CatalogPicker.vue'
import { teamPage } from '../catalog/routingChoices.js'

const props = defineProps({ modal: Boolean, team: { type: String, default: '' } })
const emit = defineEmits(['close', 'pause', 'navigate', 'update:team'])
const root = ref(null)
const expanded = ref(true)
const loading = ref(false)
const data = ref({})
const preset = computed(() => adminSession.sitePreset)
const steps = computed(() => firstSteps(preset.value, data.value, adminSession.permissions))
const next = computed(() => steps.value.find(step => !step.ok && step.link))
let revision = 0

async function check() {
  const current = ++revision
  loading.value = true
  data.value = {}
  const result = await readFirstSteps(controlApi, adminSession, props.team, () => current === revision)
  if (current !== revision) return
  data.value = result
  loading.value = false
}

onMounted(() => {
  if (props.modal) root.value.showModal()
  check()
})
watch([preset, () => props.team, () => adminSession.permissions.join(',')], check)
onBeforeUnmount(() => { ++revision })

function navigate(link) {
  if (props.modal) emit('close')
  emit('navigate', ...link)
}
</script>

<template>
  <component :is="modal ? 'dialog' : 'section'" ref="root" :class="modal ? 'modal guide-dialog' : 'card guide-strip'"
    :aria-label="tr('首次使用指引')" @close="emit('close')" @click.self="modal && emit('close')">
    <div :class="{ 'modal-inner': modal }">
      <header :class="modal ? 'modal-header' : 'card-header'">
        <h3 v-if="modal">{{ tr('首次使用指引') }}</h3>
        <button v-else class="guide-title" type="button" :aria-expanded="expanded" @click="expanded = !expanded">
          <ChevronDown :size="16" :class="{ folded: !expanded }" />
          <strong>{{ tr('首次使用指引') }}</strong>
          <span v-if="!expanded && next" class="sub">{{ tr('下一步：{0}', next.label) }}</span>
        </button>
        <div class="actions">
          <a :href="operatorGuide(locale, preset)" target="_blank" rel="noopener noreferrer" class="link-btn">
            <BookOpen :size="14" />{{ tr('站长手册') }}
          </a>
          <button v-if="modal" type="button" class="btn btn-icon btn-ghost" :aria-label="tr('关闭')" @click="emit('close')"><X :size="16" /></button>
          <button v-else type="button" class="btn btn-sm btn-ghost" :title="tr('可通过顶部问号重新打开')" @click="emit('pause')">{{ tr('跳过指引') }}</button>
        </div>
      </header>
      <div v-if="expanded" :class="modal ? 'modal-body' : 'card-pad'" :aria-busy="loading">
        <div class="filters">
          <CatalogPicker v-if="hasPerm('accounts')" :model-value="team" :load-page="teamPage" name-first
            :label="tr('选择核对团队')" :empty-label="tr('选择核对团队')" @update:model-value="emit('update:team', $event)" />
          <button type="button" class="btn btn-sm" :disabled="loading" @click="check">
            <RefreshCw :size="14" :class="{ spin: loading }" />{{ loading ? tr('正在核对…') : tr('重新检查') }}
          </button>
        </div>
        <p v-if="data.incomplete" class="alert alert-warn" role="status">{{ tr('部分数据暂时无法读取，请检查权限或重试。') }}</p>
        <p v-if="data.team?.diagnostic" class="alert alert-warn" role="status">{{ tr('这是诊断团队。管理员试调不代表租户已调用，请选择普通团队。') }}</p>
        <ol class="steps">
          <li v-for="(step, index) in steps" :key="step.label">
            <component :is="step.link ? 'button' : 'div'" :type="step.link ? 'button' : undefined"
              class="step" :disabled="step.link ? loading : undefined" @click="step.link && navigate(step.link)">
              <span class="step-label">
                <CheckCircle2 v-if="step.ok" :size="16" style="color: var(--ok)" />
                <span v-else class="step-number">{{ index + 1 }}</span>
                <span>{{ step.label }}</span>
                <ArrowUpRight v-if="step.link" :size="13" />
              </span>
              <span class="sub">{{ loading ? '…' : step.link ? step.evidence : tr('需相应权限') }}</span>
            </component>
          </li>
        </ol>
        <div class="sub">{{ tr('只读检查当前配置和近 7 天的近期记录。未查到时请按原单核对，不会自动调模型、发邮件或付款。') }}</div>
        <div v-if="preset === 'b2c'" class="sub">{{ tr('到账未明时查原充值订单，避免重复付款或补单。') }}</div>
        <div v-else class="sub">{{ tr('管理员试调使用诊断团队，无法验证租户授权和扣款。') }}</div>
      </div>
      <footer v-if="modal" class="modal-footer">
        <button v-if="hasPerm('operations')" class="btn" type="button" @click="navigate(['settings', { tab: 'navigation' }])">{{ tr('导航管理') }}</button>
        <button type="button" class="btn btn-ghost" @click="emit('pause')">{{ tr('跳过指引') }}</button>
        <button type="button" class="btn btn-primary" @click="emit('close')">{{ tr('关闭') }}</button>
      </footer>
    </div>
  </component>
</template>

<style scoped>
.guide-dialog { width: min(760px, 94vw); }
.guide-strip { margin-bottom: 16px; }
.guide-title, .actions, .filters, .step-label { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.actions a { display: inline-flex; align-items: center; gap: 5px; }
.guide-title { background: transparent; border: 0; color: inherit; padding: 0; font-size: 14px; cursor: pointer; }
.guide-title .folded { transform: rotate(-90deg); }
.filters > :first-child { max-width: min(100%, 340px); }
.steps { list-style: none; padding: 0; margin: 12px 0; display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; }
.step { display: flex; flex-direction: column; justify-content: space-between; width: 100%; height: 100%; padding: 12px; border-radius: 10px; background: var(--surface-subtle); border: 1px solid var(--border-subtle); text-align: left; color: inherit; }
button.step { cursor: pointer; }
button.step:hover, button.step:focus-visible { border-color: var(--accent); color: var(--accent); }
.step-label { flex-wrap: nowrap; gap: 5px; font-weight: 600; font-size: 13px; line-height: 1.5; margin-bottom: 5px; }
.step-label svg { flex-shrink: 0; }
.step-number { font-size: 11px; padding: 0 5px; border-radius: 5px; color: var(--accent); background: var(--accent-soft); }
.guide-dialog .steps { grid-template-columns: repeat(2, minmax(0, 1fr)); }
.guide-dialog .modal-footer { flex-wrap: wrap; }
@media (max-width: 1160px) { .steps { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 560px) { .steps, .guide-dialog .steps { grid-template-columns: 1fr; } }
</style>
