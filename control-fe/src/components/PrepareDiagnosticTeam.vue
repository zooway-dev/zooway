<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, toRef, watch } from 'vue'
import { ArrowUpRight, RefreshCw } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm } from '../api/client.js'
import { tr } from '../i18n/index.js'
import { compareDecimalStrings, formatExactDecimal } from '../utils/format.js'
import { samePreparation } from '../utils/deliveryPreparation.js'
import { entryKey, forgetEntry, loadEntry, postEntry, reviewEntry } from '../utils/walletEntry.js'
import { routeHash } from '../utils/routeContext.js'
import { teamLabel } from '../utils/teamLabel.js'
import { ElButton, ElAlert, ElInput, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ target: { type: Object, required: true }, visible: Boolean, inputs: { type: Object, default: () => ({}) } })
const emit = defineEmits(['complete', 'updated', 'busy', 'loaded'])
const target = props.target
const id = target.diagnosticTeamId
const entries = adminSession.pendingWalletEntries
const active = computed(() => adminSession.signedIn && hasPerm('catalog') && hasPerm('accounts') &&
  entries === adminSession.pendingWalletEntries)
const facts = ref(null)
const team = ref(null)
const wallet = ref(null)
const entry = toRef(props.inputs, 'entry', null)
const review = ref('')
const error = ref('')
const notice = ref('')
const loading = ref(false)
const checked = ref(false)
const refreshButton = ref(null)
const confirmation = ref(null)
const receipt = ref(null)
const amount = ref(null)
const busy = computed(() => loading.value || entry.value?.busy)
const ready = computed(() => active.value && facts.value?.authorized && facts.value.fundsAvailable && !entry.value?.reference)
let disposed = false
onBeforeUnmount(() => { disposed = true })

async function focusResult() {
  await nextTick()
  if (disposed || !props.visible || !active.value) return
  const domEl = node => node?.input || node?.$el || node
  const result = domEl(confirmation.value) || domEl(receipt.value) || (error.value ? domEl(refreshButton.value) : domEl(amount.value)) || domEl(refreshButton.value)
  if (!result) return
  const doc = result.ownerDocument
  if (doc.activeElement !== doc.body && doc.activeElement !== result.closest('dialog, .el-dialog, .el-drawer')) return
  result.focus({ preventScroll: true })
  result.scrollIntoView({ block: 'center' })
}

async function readiness() {
  const info = await controlApi.probeReadiness(target.endpointId, target.protocol, target.publicModel)
  if (!id || !samePreparation(info, target) || !info.keyAvailable || !active.value) {
    throw new Error(tr('诊断团队或线路已变化，请返回发布与交付重新核对。'))
  }
  return info
}

async function load(message = '') {
  if (!active.value || loading.value) return
  loading.value = true
  error.value = notice.value = review.value = ''
  checked.value = false
  try {
    const info = await readiness()
    if (disposed) return
    const [detail, balance] = await Promise.all([
      controlApi.getTeam(id),
      hasPerm('finance') ? controlApi.getTeamWallet(id) : null,
    ])
    if (disposed || !active.value) return
    if (detail?.id !== id || !detail.diagnostic || detail.expired !== false ||
        !Array.isArray(detail.models) || !Array.isArray(detail.effectiveModels) ||
        balance && (balance.billingMode !== info.billingMode || balance.billingMode === 'PREPAID' && balance.currency !== info.currency)) {
      throw new Error(tr('诊断团队或线路已变化，请返回发布与交付重新核对。'))
    }
    team.value = detail
    const form = balance?.billingMode === 'PREPAID' ? loadEntry(id, balance) : null
    // Rechecking a draft is read-only. A pending reference always wins over unsent text.
    if (form && !form.reference && !entry.value?.reference && entry.value?.currency === balance.currency) {
      form.amount = entry.value.amount
      form.reason = entry.value.reason
    }
    wallet.value = balance
    entry.value = form
    facts.value = info
    notice.value = message
    const pending = !!entry.value?.reference
    if (pending) await checkReference()
    if (!disposed && active.value && pending && !entry.value) emit('updated', true)
  } catch (e) {
    facts.value = null
    error.value = e.message
  } finally { loading.value = false }
  if (!disposed && active.value) emit('loaded')
}

async function recheck() {
  if (busy.value || !active.value) return
  const pending = !!entry.value?.reference
  await load()
  if (disposed || !active.value) return
  if (!pending && facts.value && !entry.value?.reference) emit('updated')
  await focusResult()
}

async function checkReference() {
  const form = entry.value
  const result = await controlApi.listAdminWalletEntries(id, { reference: form.reference, page: 1, size: 2 })
  if (disposed || !active.value || entry.value !== form) return
  const rows = Array.isArray(result) ? result : result?.items
  if (!Array.isArray(rows)) throw new Error(tr('请先核对流水。'))
  const found = rows.find(row => row.kind === 'funding' && row.reference === form.reference)
  if (found) {
    notice.value = tr('已查到原流水 {0}，金额 {1}，无需再次入账。', form.reference, formatExactDecimal(found.amount, found.currency))
    forgetEntry(entryKey(id, wallet.value), entries)
    entry.value = null
  } else {
    checked.value = true
    notice.value = tr('在线账本未找到流水 {0}，请核对原记录和归档。重试沿用原流水号。', form.reference)
  }
}

const canFund = computed(() => active.value && hasPerm('finance') && entry.value && facts.value?.authorized &&
  (entry.value.reference ? checked.value : facts.value.saleReady && !facts.value.fundsAvailable))

async function fund(confirmed = false) {
  if (busy.value || !canFund.value || disposed) return
  const form = entry.value
  error.value = ''
  try {
    const { payload, verify } = reviewEntry(team.value, form)
    if (compareDecimalStrings(payload.amount, '0') <= 0) throw new Error(tr('请填写大于零的入账金额。'))
    if (!confirmed || verify !== review.value) {
      review.value = verify
      return
    }
    form.busy = true
    review.value = ''
    const latest = await readiness()
    if (disposed || !canFund.value) return
    if (!latest.authorized || latest.billingMode !== 'PREPAID' || latest.currency !== payload.currency ||
        (!form.reference && (!latest.saleReady || latest.fundsAvailable))) {
      await load(tr('授权、报价或可用额度已变化，请重新核对。'))
      return
    }
    if (!await postEntry(team.value, wallet.value, form, payload) || disposed) return
    await load(tr('诊断团队已入账'))
    if (ready.value && !disposed) emit('complete')
    else if (!disposed && active.value) emit('updated')
  } catch (e) {
    error.value = e.message || tr('提交失败，请核对流水。')
    if (form.reference) checked.value = false
  } finally {
    form.busy = false
    await focusResult()
  }
}

onMounted(() => load())
watch(() => props.visible, shown => {
  review.value = ''
  if (shown) load()
})
watch(() => !!entry.value?.busy, value => emit('busy', value), { flush: 'sync' })
</script>

<template>
  <div class="diagnostic-setup prepare-diagnostic" :aria-busy="busy">
      <header>
        <div v-if="facts && active" class="row">
          <ElTooltip :content="id || ''" :disabled="!id">
            <strong tabindex="0">{{ teamLabel(team) }}</strong>
          </ElTooltip>
          <ElTag type="info" effect="light" size="small">{{ tr('内置') }}</ElTag>
          <ElTag type="info" effect="light" size="small">{{ facts.billingMode === 'PREPAID' ? tr('预付') : tr('后付') }}</ElTag>
          <ElTag type="success" effect="light" size="small">{{ tr('诊断 Key 可用') }}</ElTag>
        </div>
        <strong v-else>{{ tr('系统诊断团队') }}</strong>
        <ElButton v-if="error || entry?.reference" ref="refreshButton" class="btn btn-sm" :aria-busy="loading" :disabled="busy" @click="recheck">
          <RefreshCw :size="14" :class="{ spin: loading }" />{{ tr('重新检查') }}
        </ElButton>
      </header>
      <div class="diagnostic-body">
        <p class="sub">{{ tr('管理员共用此团队做体检和试调。这里的授权和额度不影响客户团队。') }}</p>
        <ElAlert v-if="error" type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
        <ElAlert v-if="notice" ref="receipt" tabindex="-1" type="info" :closable="false" show-icon role="status">{{ notice }}</ElAlert>
        <p v-if="loading" role="status" class="loading-note">{{ tr('正在核对…') }}</p>
        <template v-if="facts && active">
          <ElAlert v-if="!facts.authorized" type="warning" :closable="false" show-icon>
            {{ target.publicModel }} · {{ tr('诊断团队当前无权使用此调用名，请核对模型授权与访问范围。') }}
            <a :href="routeHash('accounts', { teamId: id })" class="btn btn-sm" target="_blank" rel="opener">
              {{ tr('管理诊断团队') }}<ArrowUpRight :size="14" />
            </a>
          </ElAlert>
          <p v-if="!facts.fundsAvailable && compareDecimalStrings(facts.visionHold, '0') > 0" class="sub">
            {{ tr('图像检查需临时预留 {0}，请另留前几项的费用。', formatExactDecimal(facts.visionHold, facts.currency)) }}
          </p>
          <div v-if="wallet?.billingMode === 'PREPAID' && hasPerm('finance') && (!facts.fundsAvailable || entry?.reference)" class="funds">
            <div class="row">
              <strong>{{ tr('预付钱包') }}</strong>
              <span>{{ tr('可用：') }}{{ formatExactDecimal(wallet.available, wallet.currency) }}</span>
              <span>{{ tr('冻结：') }}{{ formatExactDecimal(wallet.reserved, wallet.currency) }}</span>
            </div>
            <p v-if="entry?.reference" class="sub">{{ tr('请先核对流水 {0}。重试会复用此流水号和原始内容。', entry.reference) }}</p>
            <form v-if="canFund" :inert="busy" @submit.prevent="fund()">
              <p class="sub">{{ tr('请按已核实的实际资金入账。确认入账不会发起体检。') }}</p>
              <div v-if="review" ref="confirmation" tabindex="-1" class="confirm-entry">
                <p>{{ review }}</p>
                <div class="row">
                  <ElButton class="btn" @click="review = ''; focusResult()">{{ tr('取消') }}</ElButton>
                  <ElButton class="btn btn-primary" @click="fund(true)">{{ entry.reference ? tr('原号重试') : tr('确认入账') }}</ElButton>
                </div>
              </div>
              <div v-else class="row">
                <label class="field">{{ tr('充值金额') }} · {{ entry.currency }}
                  <ElInput ref="amount" v-model="entry.amount" class="num" inputmode="decimal" :maxlength="68" required
                    :disabled="busy || !!entry.reference && !entry.reenter" :placeholder="tr('输入金额')" />
                </label>
                <label class="field reason">{{ tr('原因') }}
                  <ElInput v-model="entry.reason" :maxlength="1000" required
                    :disabled="busy || !!entry.reference && !entry.reenter" :placeholder="tr('入账说明或银行流水号')" />
                </label>
                <ElButton native-type="submit" class="btn btn-primary" :disabled="busy">{{ tr('核对入账') }}</ElButton>
              </div>
            </form>
            <p v-else-if="!facts.saleReady" class="sub">{{ tr('先核对诊断团队适用的报价，再决定是否需要入账。') }}</p>
          </div>
          <p v-else-if="!facts.fundsAvailable" class="sub">{{ tr('请联系财务管理员核对余额或授信。') }}</p>
          <p v-else-if="facts.billingMode === 'POSTPAID' && !facts.needsHold" class="sub">{{ tr('无需充值。体检和试调产生的费用记入诊断团队账单。') }}</p>
        </template>
      </div>
  </div>
</template>

<style scoped>
.diagnostic-setup, .diagnostic-body, .funds, form, .confirm-entry { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-4); }
header { display: flex; align-items: center; flex-wrap: wrap; justify-content: space-between; gap: var(--space-3); }
.diagnostic-body p { margin: 0; }
.row { display: flex; flex-wrap: wrap; gap: var(--space-3); align-items: center; }
.funds { border-top: 1px solid var(--border-subtle); padding-top: var(--space-5); }
form .row { align-items: flex-end; }
.field { min-width: 0; margin: 0; }
.reason { flex: 1 1 240px; }
.confirm-entry { padding: var(--space-5); background: var(--surface-subtle); border-radius: var(--radius-md); white-space: pre-wrap; }
</style>
