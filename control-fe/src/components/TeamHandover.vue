<script setup>
import { tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ChevronLeft, Copy, RefreshCw } from 'lucide-vue-next'
import { adminSession, controlApi, hasAnyPerm, hasPerm } from '../api/client.js'
import { creditChange, deliveryText, publicAddress } from '../utils/teamOps.js'
import { ElAlert, ElButton, ElInput } from '../utils/ui.js'

const props = defineProps({ teamId: { type: String, required: true } })
const emit = defineEmits(['back'])
const loading = ref(false)
const summary = ref(null)
const origin = ref('')
const error = ref('')
const notice = ref('')
const missing = ref([])
const base = computed(() => summary.value?.base)
const address = computed(() => publicAddress(base.value, origin.value))
const text = computed(() => summary.value ? deliveryText(summary.value, address.value, adminSession.timeZone) : '')
const previousCredit = computed(() => {
  const wallet = summary.value?.wallet
  if (wallet?.billingMode !== 'POSTPAID' || wallet.previousCreditLimit == null) return ''
  return creditChange(wallet.previousCreditLimit, wallet.creditLimit, wallet.creditCurrency)
})
let revision = 0

function reset() {
  ++revision
  summary.value = null
  loading.value = false
  missing.value = []
  error.value = notice.value = origin.value = ''
}

watch(() => [props.teamId, adminSession.mode, adminSession.userId, adminSession.permissions.join()], () => {
  reset()
  emit('back')
}, { flush: 'sync' })
onBeforeUnmount(reset)
onMounted(generate)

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
  if (loading.value || !hasPerm('accounts')) return
  ++revision
  error.value = notice.value = ''
  const id = props.teamId
  const current = revision
  loading.value = true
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
    if (team?.id !== id || (preview && preview.teamId !== id) ||
        (wallet && (team.billingMode !== wallet.billingMode || wallet.teamId && wallet.teamId !== id))) {
      throw new Error(tr('团队或结算信息已变化，请刷新后重新生成。'))
    }
    const members = await readMembers(team, current)
    if (current !== revision) return
    missing.value = []
    if (!wallet) missing.value.push(tr('钱包（财务或审计）'))
    if (!rates) missing.value.push(tr('限速（租户与团队）'))
    if (!limits) missing.value.push(tr('并发限制（需模型管理权限）'))
    if (!preview) missing.value.push(tr('生效授权与协议（定价或审计）'))
    if (!site?.baseUrl) missing.value.push(tr('模型 API 地址（运维）'))
    summary.value = { team, wallet, rates, limits, preview, members, base: site?.baseUrl }
  } catch (e) {
    if (current !== revision) return
    summary.value = null
    error.value = e.message
  } finally {
    if (current === revision) loading.value = false
  }
}

async function copy() {
  if (loading.value || !hasPerm('accounts') || !text.value || (base.value && !address.value)) return
  try {
    await navigator.clipboard.writeText(text.value)
    notice.value = tr('已复制交付单。')
  } catch {
    notice.value = tr('剪贴板不可用，请手动选择上方交付单复制。')
  }
}
</script>

<template>
      <div class="modal-inner delivery step-reveal" :aria-label="tr('客户交付单')">
        <header class="modal-header">
          <ElButton class="btn btn-ghost btn-sm modal-back" native-type="button" @click="emit('back')">
            <ChevronLeft :size="16" />{{ tr('返回团队') }}
          </ElButton>
          <h3>{{ tr('客户交付单') }}</h3>
        </header>
        <div class="modal-body" :aria-busy="loading">
          <p v-if="loading && !summary" role="status" class="loading-note">{{ tr('正在读取已保存的团队配置…') }}</p>
          <ElAlert v-if="error" type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
          <template v-if="summary">
            <p class="hint">{{ tr('基于已保存的配置生成。请核对收件人、金额和接入地址后再发送给客户。') }}</p>
            <ElAlert v-if="previousCredit" type="info" :closable="false" show-icon>
              <span class="num u-break-all">{{ tr('上次授信调整：{0}。交付单只复制当前额度。', previousCredit) }}</span>
            </ElAlert>
            <ElAlert v-if="missing.length" type="warning" :closable="false" show-icon>{{ tr('未读取 {0}。请核对权限或稍后重试，未读取项已标注待确认。', missing.join(tr('、'))) }}</ElAlert>
            <label v-if="base?.startsWith('/')" class="field">
              {{ tr('客户门户域名') }}
              <ElInput v-model.trim="origin" type="url" :placeholder="tr('如：{0}', 'https://portal.example.com')" @input="notice = ''" />
              <span class="field-focus-tip">{{ tr('含协议，如 https://portal.example.com') }}</span>
              <span class="hint">{{ tr('站点使用相对路径 {0}。请填写客户能访问的地址，仅用于本单。', base) }}</span>
            </label>
            <ElAlert v-if="base && !address" type="warning" :closable="false" show-icon>{{ tr('请核对公网接入地址。地址不能包含账号、密码、查询参数或片段。') }}</ElAlert>
            <pre class="paper" :inert="loading">{{ text }}</pre>
            <p v-if="notice" role="status">{{ notice }}</p>
          </template>
        </div>
        <footer class="modal-footer">
          <ElButton class="btn" native-type="button" :aria-busy="loading" :disabled="loading" @click="generate"><RefreshCw :size="14" />{{ tr('重新生成') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="button" :disabled="loading || !text || Boolean(base && !address)" @click="copy">
            <Copy :size="14" /> {{ tr('复制交付单') }}
          </ElButton>
        </footer>
      </div>
</template>

<style scoped>
.modal-footer { flex-wrap: wrap; }
.paper[inert] { opacity: 0.65; }
.modal-body > * { flex-shrink: 0; }
.paper {
  background: var(--surface-subtle); padding: var(--space-5); white-space: pre-wrap; overflow-wrap: anywhere;
  font: inherit; line-height: 1.9; border: 1px solid var(--border-subtle); border-radius: var(--radius-md); user-select: text;
}
p, pre { margin: 0; }
</style>
