<script setup>
import { tr } from '../i18n/index.js'
import { computed, ref } from 'vue'
import { CheckCircle2, ChevronDown, CircleAlert, RefreshCw } from 'lucide-vue-next'
import { controlApi, hasPerm } from '../api/client.js'
import { readinessRows } from '../utils/storefront.js'

const emit = defineEmits(['navigate'])
const open = ref(false)
const busy = ref(false)
const checks = ref(null)
const rows = computed(() => checks.value ? readinessRows(checks.value.site, checks.value.preview) : [])
const ready = computed(() => rows.value.filter(r => r.ok).length)

async function check() {
  if (busy.value) return
  busy.value = true
  try {
    const [site, preview] = await Promise.allSettled([
      controlApi.getStorefrontReadiness(),
      controlApi.pricingPreview({ targetMode: 'new_personal_user' }),
    ])
    checks.value = { site: site.value, preview: preview.value }
  } finally {
    busy.value = false
  }
}

function toggle() {
  open.value = !open.value
  if (open.value) check()
}
</script>

<template>
  <section class="card readiness">
    <button class="summary" :aria-expanded="open" aria-controls="storefront-checks" type="button" @click="toggle">
      <ChevronDown :size="16" :class="{ folded: !open }" />
      <strong>{{ tr('站点开售就绪检查') }}</strong>
      <span class="badge" :class="{ 'badge-warn': rows.length && ready < 4 }" aria-live="polite">
        {{ busy ? tr('读取中…') : rows.length ? tr('{0} / 4 项配置满足', ready) : tr('展开检查 4 项') }}
      </span>
    </button>
    <div v-show="open" id="storefront-checks">
      <div class="hint">
        <span>{{ tr('仅核对现有配置和记录，不发邮件、不调用模型、不扣款。已保存的登录和支付配置仍需自行验证。') }}</span>
        <button type="button" class="btn btn-sm" :disabled="busy" @click="check">
          <RefreshCw :size="13" :class="{ spin: busy }" /> {{ tr('重新检查') }}
        </button>
      </div>
      <div class="items">
        <div class="item" v-for="row in rows" :key="row.name">
          <div class="title">
            <CheckCircle2 v-if="row.ok" :size="15" style="color: var(--ok)" />
            <CircleAlert v-else :size="15" style="color: var(--warn)" />
            <strong>{{ row.name }}</strong>
            <span class="badge" :class="row.ok ? 'badge-neutral' : 'badge-warn'">{{ row.status }}</span>
          </div>
          <div class="note">{{ row.note }}</div>
          <div class="actions">
            <template v-for="[label, page, filter, scope] in row.links" :key="label">
              <button v-if="hasPerm(scope) || scope === 'pricing' || scope === 'catalog'" type="button" class="link-btn"
                @click="emit('navigate', page, filter)">{{ label }}</button>
              <span v-else>{{ tr('{0}需相应权限', label) }}</span>
            </template>
          </div>
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.readiness { margin-bottom: 16px; padding: 0; }
.summary, .hint, .title, .actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.summary { width: 100%; padding: 14px 18px; min-height: 48px; border: none; background: transparent; color: inherit; font: inherit; cursor: pointer; }
.summary .badge { margin-left: auto; }
.folded { transform: rotate(-90deg); }
.hint { justify-content: space-between; padding: 0 18px 12px; margin: 0; }
.items { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 255px), 1fr)); }
.item { display: flex; flex-direction: column; padding: 14px 18px; border-top: 1px solid var(--border); }
.note, .actions { font-size: 12.5px; line-height: 1.6; color: var(--text-muted); }
.note { padding: 7px 0; overflow-wrap: anywhere; }
.actions { margin-top: auto; gap: 14px; }
.actions button { min-height: 28px; }
</style>
