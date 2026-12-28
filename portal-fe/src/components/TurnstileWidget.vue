<script setup>
import { ElCheckbox } from '../../../common-fe/src/utils/ui.js'
import { locale, tr, useMessage } from '../i18n/index.js'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ShieldCheck } from 'lucide-vue-next'
import { DEMO_MODE_ENABLED, session } from '../api/client.js'
import { isTurnstileSceneActive } from '../utils/format.js'

const props = defineProps({
  config: { type: Object, default: () => ({}) },
  scene: { type: String, required: true }, // 'signup' | 'password_reset' | 'checkin'
  modelValue: { type: String, default: '' },
})
const emit = defineEmits(['update:modelValue', 'error'])

const containerRef = ref(null)
const widgetId = ref(null)
const loadError = useMessage()
const demoChecked = ref(false)

const active = computed(() => isTurnstileSceneActive(props.config, props.scene))
const demoEnabled = DEMO_MODE_ENABLED === true
const isDemo = computed(() => demoEnabled && session.mode === 'demo')

let turnstileScriptPromise = null
let widgetRevision = 0

function loadTurnstileScript() {
  if (typeof window === 'undefined' || typeof document === 'undefined') return Promise.resolve(null)
  if (window.turnstile) return Promise.resolve(window.turnstile)
  if (turnstileScriptPromise) return turnstileScriptPromise
  turnstileScriptPromise = new Promise((resolve, reject) => {
    const existing = document.querySelector('script[data-llmgw-turnstile="1"]')
    if (existing) {
      existing.addEventListener('load', () => resolve(window.turnstile || null), { once: true })
      existing.addEventListener('error', () => {
        turnstileScriptPromise = null
        reject(new Error(tr('无法加载人机验证组件')))
      }, { once: true })
      return
    }
    const script = document.createElement('script')
    script.src = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit'
    script.async = true
    script.defer = true
    script.dataset.llmgwTurnstile = '1'
    script.onload = () => resolve(window.turnstile || null)
    script.onerror = () => {
      script.remove()
      turnstileScriptPromise = null
      reject(new Error(tr('无法加载 Cloudflare Turnstile 脚本，请检查网络连接')))
    }
    document.head.appendChild(script)
  })
  return turnstileScriptPromise
}

function cleanupWidget() {
  ++widgetRevision
  if (widgetId.value !== null && typeof window !== 'undefined' && window.turnstile) {
    try { window.turnstile.remove(widgetId.value) } catch {}
  }
  widgetId.value = null
  if (containerRef.value) containerRef.value.innerHTML = ''
}

async function mountWidget() {
  loadError.value = ''
  emit('update:modelValue', '')
  demoChecked.value = false
  cleanupWidget()
  if (!active.value || isDemo.value) return
  const revision = widgetRevision
  try {
    const api = await loadTurnstileScript()
    if (revision !== widgetRevision || !api || !containerRef.value || !active.value || isDemo.value) return
    widgetId.value = api.render(containerRef.value, {
      sitekey: String(props.config.siteKey || '').trim(),
      language: locale.value,
      theme: 'light',
      callback: token => {
        if (revision !== widgetRevision) return
        loadError.value = ''
        emit('update:modelValue', String(token || ''))
      },
      'expired-callback': () => {
        if (revision !== widgetRevision) return
        emit('update:modelValue', '')
      },
      'error-callback': () => {
        if (revision !== widgetRevision) return
        emit('update:modelValue', '')
        loadError.value = () => tr('人机验证未通过，请重试')
        emit('error', loadError.value)
      },
    })
  } catch (e) {
    if (revision !== widgetRevision) return
    loadError.value = e.message || (() => tr('人机验证加载失败'))
    emit('error', loadError.value)
  }
}

function toggleDemoCheck(checked) {
  demoChecked.value = checked
  emit('update:modelValue', checked ? `demo-turnstile-${props.scene}` : '')
}

function reset() {
  demoChecked.value = false
  emit('update:modelValue', '')
  if (widgetId.value !== null && typeof window !== 'undefined' && window.turnstile) {
    try { window.turnstile.reset(widgetId.value) } catch {}
  }
}

watch(
  [active, isDemo, () => props.config?.siteKey, containerRef],
  () => {
    if (active.value && !isDemo.value && containerRef.value) mountWidget()
    else {
      cleanupWidget()
      demoChecked.value = false
      emit('update:modelValue', '')
    }
  },
  { flush: 'post', immediate: true },
)

onBeforeUnmount(cleanupWidget)

defineExpose({ reset, active })
</script>

<template>
  <div v-if="active" class="turnstile-box">
    <div v-if="demoEnabled && isDemo" class="turnstile-demo">
      <ElCheckbox class="turnstile-demo-label" :model-value="demoChecked" @change="toggleDemoCheck($event)">
        <ShieldCheck :size="15" class="u-accent" />
        <span>{{ tr('演示模式 · 模拟通过 Cloudflare Turnstile 人机校验') }}</span>
      </ElCheckbox>
    </div>
    <div v-else ref="containerRef" class="turnstile-mount" />
    <div v-if="loadError" class="turnstile-err" role="alert">{{ loadError }}</div>
  </div>
</template>

<style scoped>
.turnstile-box {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}
.turnstile-mount {
  min-height: 65px;
}
.turnstile-demo {
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-sm);
  border: 1px solid var(--border);
  background: var(--surface-subtle);
}
.turnstile-demo-label {
  display: inline-flex;
  align-items: center;
  gap: var(--space-3);
  font-size: var(--font-size-12);
  color: var(--text);
  cursor: pointer;
}
.turnstile-err {
  font-size: var(--font-size-12);
  color: var(--danger);
}
</style>
