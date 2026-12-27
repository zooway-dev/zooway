<script setup>
import { computed, ref } from 'vue'
import { ArrowLeft, ArrowRight, Check } from 'lucide-vue-next'
import { adminSession, controlApi } from '../../api/client.js'
import { tr } from '../../i18n/index.js'
import { ElButton } from '../../utils/ui.js'
import FirstModel from '../FirstModel.vue'
import SitePresetChooser from './SitePresetChooser.vue'

const emit = defineEmits(['finish', 'toast', 'choosing'])
const model = ref(null)
const stage = ref('provider') // 'provider' | 'configure' | 'model' | 'audience'
const needsConfigure = ref(false)
const result = ref(null)
const busy = ref(false)
const canChooseAudience = computed(() => controlApi.canEditSiteNavigation())

const steps = computed(() => {
  const list = [{ id: 'provider', label: tr('选择供应商') }]
  if (needsConfigure.value) list.push({ id: 'configure', label: tr('配置供应商') })
  list.push({ id: 'model', label: tr('选择模型') })
  if (canChooseAudience.value) list.push({ id: 'audience', label: tr('选择使用方式') })
  return list
})

const currentIndex = computed(() => {
  const idx = steps.value.findIndex(item => item.id === stage.value)
  return idx >= 0 ? idx : 0
})

function receive(trial) {
  result.value = trial?.ok && trial.reply?.trim() ? trial : null
}

function finish() {
  const target = model.value?.selectedTarget()
  const trial = result.value
  const verified = target && trial && trial.providerId === target.providerId && trial.upstreamModel === target.upstreamModel
  emit('finish', target, verified ? { provider: trial.providerName, costStatus: trial.costStatus } : null)
}

function advanceFromModel() {
  if (!canChooseAudience.value) return finish()
  // Saving the preset ends firstRun before the save promise resolves.
  emit('choosing')
  stage.value = 'audience'
}

function jumpStep(targetId, idx) {
  if (busy.value || idx >= currentIndex.value) return
  stage.value = targetId
}
</script>

<template>
  <div class="first-connection">
    <nav class="setup-stepper" :aria-label="tr('初始化步骤')">
      <template v-for="(item, idx) in steps" :key="item.id">
        <span v-if="idx > 0" class="step-line" :class="{ done: currentIndex >= idx }" aria-hidden="true" />
        <button
          type="button"
          class="step-pill"
          :class="{ active: currentIndex === idx, done: currentIndex > idx }"
          :disabled="busy || idx >= currentIndex"
          :aria-current="currentIndex === idx ? 'step' : undefined"
          @click="jumpStep(item.id, idx)"
        >
          <span class="step-num">
            <Check v-if="currentIndex > idx" :size="12" :stroke-width="2.6" aria-hidden="true" />
            <template v-else>{{ idx + 1 }}</template>
          </span>
          <span>{{ item.label }}</span>
        </button>
      </template>
    </nav>

    <header class="page-head">
      <div class="head-copy">
        <h1>{{ tr('初始化引导') }}</h1>
        <p class="head-sub">{{ tr('依次选定模型供应商、对话模型与使用方式，几步即可完成准备。') }}</p>
      </div>
      <ElButton text size="small" class="skip-btn" :disabled="busy" @click="finish">
        <ArrowLeft v-if="adminSession.sitePreset" :size="14" aria-hidden="true" />
        <span>{{ adminSession.sitePreset ? tr('返回总览') : tr('跳过，进入工作台') }}</span>
        <ArrowRight v-if="!adminSession.sitePreset" :size="14" aria-hidden="true" />
      </ElButton>
    </header>

    <FirstModel
      ref="model"
      v-show="stage !== 'audience'"
      v-model:stage="stage"
      v-model:needs-configure="needsConfigure"
      :has-next-step="canChooseAudience"
      @success="receive"
      @busy="busy = $event"
      @next="advanceFromModel"
    />

    <SitePresetChooser
      v-if="stage === 'audience' && canChooseAudience"
      welcome
      show-back
      class="step-reveal"
      @back="stage = 'model'"
      @applied="finish"
      @later="finish"
      @toast="(...args) => emit('toast', ...args)"
    />
  </div>
</template>

<style scoped>
.first-connection {
  --wizard-card-height: 400px;
  margin: clamp(4px, 2.5vh, 26px) auto 24px;
  max-width: 1120px;
}

.setup-stepper {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 18px;
}
.step-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
  padding: 0;
  border: 0;
  background: transparent;
  font: inherit;
  font-size: 13px;
  font-weight: 500;
  color: var(--text-muted);
  cursor: default;
  white-space: nowrap;
  transition: color var(--dur-fast) var(--ease-apple);
}
.step-pill.done {
  color: var(--ok);
  font-weight: 600;
  cursor: pointer;
}
.step-pill.done:hover:not(:disabled) {
  color: var(--text);
}
.step-pill.active {
  color: var(--text);
  font-weight: 600;
}
.step-num {
  width: 22px;
  height: 22px;
  border-radius: 999px;
  display: inline-grid;
  place-items: center;
  font-size: 11.5px;
  font-weight: 650;
  background: var(--segment-bg);
  color: var(--text-secondary);
  transition: background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple);
}
.step-pill.active .step-num {
  background: var(--accent);
  color: #ffffff;
}
.step-pill.done .step-num {
  background: var(--ok-soft);
  color: var(--ok);
}
.step-line {
  flex: 1 1 0;
  min-width: 20px;
  height: 1.5px;
  border-radius: 999px;
  background: var(--border-strong);
  transition: background-color var(--dur-mid) var(--ease-apple);
}
.step-line.done {
  background: var(--ok);
}

.first-connection .page-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px 16px;
  margin-bottom: 16px;
}
.head-copy {
  min-width: 0;
  flex: 1 1 320px;
}
.head-copy h1 {
  margin: 0;
  font-size: 22px;
  font-weight: 700;
  letter-spacing: -0.025em;
  line-height: 1.25;
}
.head-sub {
  margin: 4px 0 0;
  font-size: 13.5px;
  color: var(--text-secondary);
  line-height: 1.5;
}
.skip-btn {
  margin-top: 2px;
  color: var(--text-secondary);
}
.skip-btn:hover {
  color: var(--text);
}

@media (max-width: 680px) {
  .setup-stepper {
    flex-wrap: wrap;
    gap: 8px 10px;
  }
  .step-line {
    min-width: 14px;
  }
}
</style>
