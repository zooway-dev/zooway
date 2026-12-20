<script setup>
import { tr } from '../i18n/index.js'
import { computed, ref, watch } from 'vue'
import { Copy, FileText, X } from 'lucide-vue-next'
import { adminSession, controlApi, hasAnyPerm, hasPerm } from '../api/client.js'
import { deliveryText, publicAddress } from '../utils/teamOps.js'

const props = defineProps({ teamId: { type: String, required: true } })
const dialog = ref(null)
const loading = ref(false)
const summary = ref(null)
const origin = ref('')
const error = ref('')
const notice = ref('')
const missing = ref([])
const base = computed(() => summary.value?.base)
const address = computed(() => publicAddress(base.value, origin.value))
const text = computed(() => summary.value ? deliveryText(summary.value, address.value, adminSession.timeZone) : '')
let revision = 0

function reset() {
  ++revision
  summary.value = null
  loading.value = false
  missing.value = []
  error.value = notice.value = origin.value = ''
}

watch(() => [props.teamId, adminSession.mode, adminSession.userId], () => {
  reset()
  dialog.value?.close()
}, { flush: 'sync' })

async function readMembers(team, current) {
  if (!team.membersTruncated) return team.members || []
  // Read unfiltered pages. The active member search may exclude every administrator.
  const members = []
  for (let page = 1; current === revision; page++) {
    const result = await controlApi.listTeamMembers(team.id, { page, size: 200 })
    members.push(...result.items)
    if (members.length >= result.total) return members
    if (!result.items.length) throw new Error(tr('成员列表已变化，请重新生成交付单。'))
  }
}

async function generate() {
  if (loading.value) return
  reset()
  const id = props.teamId
  const current = revision
  loading.value = true
  dialog.value?.showModal()
  try {
    // Read saved values only. Keep unavailable sections explicit when the operator has fewer permissions.
    const [team, wallet, rates, limits, preview, site] = await Promise.all([
      controlApi.getTeam(id),
      hasAnyPerm(['finance', 'audit']) ? controlApi.getTeamWallet(id).catch(() => null) : null,
      controlApi.getTeamRateLimits(id).catch(() => null),
      hasPerm('catalog') ? controlApi.listCustomerConcurrency().catch(() => null) : null,
      hasAnyPerm(['pricing', 'audit']) ? controlApi.pricingPreview({ teamId: id }).catch(() => null) : null,
      hasPerm('operations') ? controlApi.getModelApiBase().catch(() => null) : null,
    ])
    if (current !== revision) return
    if (team?.id !== id || (preview && preview.teamId !== id) || (wallet && team.billingMode !== wallet.billingMode)) {
      throw new Error(tr('团队或结算信息已变化，请刷新后重新生成。'))
    }
    const members = await readMembers(team, current)
    if (current !== revision) return
    if (!wallet) missing.value.push(tr('钱包（财务或审计）'))
    if (!rates) missing.value.push(tr('限速（租户与团队）'))
    if (!limits) missing.value.push(tr('并发限制（需模型管理权限）'))
    if (!preview) missing.value.push(tr('生效授权与协议（定价或审计）'))
    if (!site?.baseUrl) missing.value.push(tr('模型 API 地址（运维）'))
    summary.value = { team, wallet, rates, limits, preview, members, base: site?.baseUrl }
  } catch (e) {
    if (current === revision) error.value = e.message
  } finally {
    if (current === revision) loading.value = false
  }
}

async function copy() {
  if (!text.value || (base.value && !address.value)) return
  try {
    await navigator.clipboard.writeText(text.value)
    notice.value = tr('已复制交付单。')
  } catch {
    notice.value = tr('剪贴板不可用，请手动选择上方交付单复制。')
  }
}
</script>

<template>
  <button type="button" class="btn btn-soft btn-sm" @click="generate"><FileText :size="14" /> {{ tr('生成客户交付单') }}</button>
  <dialog ref="dialog" class="modal delivery" :aria-label="tr('客户交付单')" @close="reset" @click.self="dialog.close()">
    <div class="modal-inner">
      <header class="modal-header">
        <h3>{{ tr('客户交付单') }}</h3>
        <button class="btn btn-ghost btn-icon" type="button" :aria-label="tr('关闭客户交付单')" @click="dialog.close()"><X :size="16" /></button>
      </header>
      <div class="modal-body">
        <p v-if="loading" role="status">{{ tr('正在读取已保存的团队配置…') }}</p>
        <p v-if="error" class="alert alert-danger" role="alert">{{ error }}</p>
        <template v-if="summary">
          <p class="hint">{{ tr('基于已保存的配置生成。请核对收件人、金额和接入地址后再发送给客户。') }}</p>
          <p v-if="missing.length" class="alert alert-warn">{{ tr('未读取 {0}。请核对权限或稍后重试，未读取项已标注待确认。', missing.join(tr('、'))) }}</p>
          <label v-if="base?.startsWith('/')" class="field">
            {{ tr('客户门户域名（含协议）') }}
            <input v-model.trim="origin" type="url" class="input" placeholder="https://portal.example.com" @input="notice = ''" />
            <span class="hint">{{ tr('站点使用相对路径 {0}。请填写客户能访问的地址，仅用于本单。', base) }}</span>
          </label>
          <p v-if="base && !address" class="alert alert-warn">{{ tr('请核对公网接入地址。地址不能包含账号、密码、查询参数或片段。') }}</p>
          <pre class="paper">{{ text }}</pre>
          <p v-if="notice" role="status">{{ notice }}</p>
        </template>
      </div>
      <footer class="modal-footer">
        <button class="btn" type="button" @click="dialog.close()">{{ tr('关闭') }}</button>
        <button class="btn btn-primary" type="button" :disabled="!text || Boolean(base && !address)" @click="copy">
          <Copy :size="14" /> {{ tr('复制交付单') }}
        </button>
      </footer>
    </div>
  </dialog>
</template>

<style scoped>
dialog.delivery {
  margin: auto 0 auto auto; height: 100dvh; max-height: 100dvh; width: min(580px, 100vw);
  border-radius: var(--radius-lg) 0 0 var(--radius-lg);
}
.paper {
  background: var(--surface-subtle); padding: 18px; white-space: pre-wrap; overflow-wrap: anywhere;
  font: inherit; line-height: 1.9; border: 1px solid var(--border-subtle); border-radius: 10px; user-select: text;
}
p, pre { margin: 0; }
</style>
