<script setup>
import { locale, tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { ArrowUpRight, CheckCircle2, CircleAlert, RefreshCw } from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { paidUsage, readinessRows, retailReadinessRows } from '../utils/storefront.js'
import { chargeText } from '../utils/guideReceipt.js'
import { ElButton, ElTag } from '../utils/ui.js'

const props = defineProps({ publicModel: String, embedded: Boolean })
const emit = defineEmits(['navigate'])
const panelId = useId()
const open = ref(props.embedded)
const busy = ref(false)
const checks = ref(null)
const retail = computed(() => props.embedded || adminSession.sitePreset === 'b2c')
const rows = computed(() => {
  if (!checks.value) return []
  return retail.value ? retailReadinessRows(checks.value, props.publicModel)
    : readinessRows(checks.value.site, checks.value.preview)
})
const ready = computed(() => rows.value.filter(r => r.ok).length)
const proof = computed(() => hasPerm('finance') && paidUsage(checks.value?.firstPaid, props.publicModel))
let revision = 0

function allowed(scope) {
  if (scope === 'mail') return hasPerm('security') || hasPerm('accounts')
  return hasPerm(scope) || (scope === 'pricing' || scope === 'catalog') && hasPerm('audit')
}

async function check() {
  if (busy.value) return
  busy.value = true
  const current = ++revision
  const publicModel = props.publicModel
  try {
    const [site, preview, product, defaults, firstPaid] = await Promise.allSettled([
      hasPerm('audit') ? controlApi.getStorefrontReadiness() : null,
      allowed('pricing') ? controlApi.pricingPreview({ targetMode: 'new_personal_user', publicModel }) : null,
      retail.value && publicModel && allowed('pricing') ? controlApi.pricingPreview({ targetMode: 'personal_product', publicModel }) : null,
      retail.value && hasPerm('accounts') ? controlApi.getDefaultPersonalModels() : null,
      publicModel && hasPerm('finance') ? controlApi.firstPaidUsage(publicModel) : null,
    ])
    if (current === revision) checks.value = {
      site: site.value, preview: preview.value, product: product.value, defaults: defaults.value, firstPaid: firstPaid.value,
    }
  } finally {
    if (current === revision) busy.value = false
  }
}

function toggle() {
  open.value = !open.value
  if (open.value) check()
}

watch(() => JSON.stringify([adminSession.mode, adminSession.userId, adminSession.signedIn, adminSession.permissions,
  retail.value, props.publicModel, locale.value]), () => {
  ++revision
  busy.value = false
  checks.value = null
  if (open.value && adminSession.signedIn) check()
}, { flush: 'sync' })
onMounted(() => { if (open.value) check() })
onBeforeUnmount(() => { ++revision })
</script>

<template>
  <section class="card readiness">
    <button class="summary disclosure" :aria-expanded="open" :aria-controls="panelId" type="button" @click="toggle">
      <strong>{{ tr('站点开售就绪检查') }}</strong>
      <span v-if="publicModel" class="mono">{{ publicModel }}</span>
      <ElTag :type="ready < rows.length ? 'warning' : 'info'" effect="light" size="small" aria-live="polite">
        {{ busy ? tr('读取中…') : retail && rows.length && ready === rows.length ? tr('配置可营业')
          : rows.length ? tr('{0} / {1} 项配置满足', ready, rows.length) : tr('展开检查 {0} 项', retail ? 5 : 4) }}
      </ElTag>
    </button>
    <div v-show="open" class="step-reveal" :id="panelId">
      <div class="hint">
        <span>{{ tr('仅核对现有配置和记录，不发邮件、不调用模型、不扣款。已保存的登录和支付配置仍需自行验证。') }}</span>
        <ElButton native-type="button" class="btn btn-sm" :disabled="busy" @click="check">
          <RefreshCw :size="13" :class="{ spin: busy }" /> {{ tr('重新检查') }}
        </ElButton>
      </div>
      <div class="items">
        <div class="item" v-for="row in rows" :key="row.name">
          <div class="title">
            <CheckCircle2 v-if="row.ok" :size="15" class="u-ok" />
            <CircleAlert v-else :size="15" class="u-warn" />
            <strong>{{ row.name }}</strong>
            <ElTag :type="row.ok ? 'info' : 'warning'" effect="light" size="small">{{ row.status }}</ElTag>
          </div>
          <div class="note">{{ row.note }}</div>
          <div class="actions">
            <template v-for="[label, page, filter, scope] in row.links" :key="label">
              <button v-if="allowed(scope)" type="button" class="link-btn"
                @click="emit('navigate', page, filter)">{{ label }}<ArrowUpRight v-if="embedded" :size="13" aria-hidden="true" /></button>
              <span v-else>{{ tr('{0}需相应权限', label) }}</span>
            </template>
          </div>
        </div>
      </div>
      <div v-if="retail && checks" class="item first-paid" role="status">
        <div class="title">
          <strong>{{ tr('首笔真实付费') }}</strong>
          <ElTag :type="proof ? 'success' : 'info'" effect="light" size="small">{{ proof ? tr('已确认') : tr('未确认') }}</ElTag>
        </div>
        <template v-if="proof">
          <div class="note">
            {{ tr('用户 {0} · 个人团队 {1}', proof.payerId, proof.teamId) }}
          </div>
          <div class="actions">
            <span class="mono">{{ tr('订单 {0}', proof.orderId) }}</span>
            <span>{{ tr('到账 {0}', chargeText('priced', proof.amount, proof.currency)) }} · {{ fmtTime(proof.creditedAt) }}</span>
            <button type="button" class="link-btn" @click="emit('navigate', 'billing', { tab: 'rechargeOrders', teamId: proof.teamId, orderId: proof.orderId })">
              {{ tr('查看充值订单') }}<ArrowUpRight v-if="embedded" :size="13" aria-hidden="true" />
            </button>
          </div>
          <div class="actions">
            <button type="button" class="link-btn mono" @click="emit('navigate', 'billing', { tab: 'requests', teamId: proof.teamId, requestId: proof.requestId })">
              {{ tr('请求 {0}', proof.requestId) }}<ArrowUpRight v-if="embedded" :size="13" aria-hidden="true" />
            </button>
            <span>{{ tr('实扣 {0}', chargeText('priced', proof.saleAmount, proof.currency)) }} · {{ fmtTime(proof.debitedAt) }}</span>
          </div>
        </template>
        <div v-else class="note">
          {{ !hasPerm('finance') ? tr('请联系{0}管理员。', tr('账务与钱包')) : !publicModel ? tr('请先核对目标调用名及线路。')
            : !checks.firstPaid ? tr('读取失败，请检查当前权限或刷新。') : tr('同一用户的个人团队需先有正式订单到账，再成功调用此模型并实扣正金额。') }}
        </div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.readiness { margin-bottom: var(--space-5); padding: 0; }
.summary, .hint, .title, .actions { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-3); }
.summary { width: 100%; padding: var(--space-5) var(--space-8) var(--space-5) var(--space-5); min-height: 48px; border: none; background: transparent; color: inherit; font: inherit; cursor: pointer; }
.summary .el-tag { margin-left: auto; }
.summary .mono, .first-paid .mono { white-space: normal; overflow-wrap: anywhere; text-align: left; }
.hint { justify-content: space-between; padding: 0 var(--space-5) var(--space-4); margin: 0; }
.items { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 255px), 1fr)); }
.item { display: flex; flex-direction: column; padding: var(--space-5); border-top: 1px solid var(--border); }
.note, .actions { font-size: var(--font-size-12); line-height: 1.6; color: var(--text-muted); }
.note { padding: var(--space-3) 0; overflow-wrap: anywhere; }
.actions { margin-top: auto; gap: var(--space-5); }
.actions button { min-height: 28px; }
</style>
