<script setup>
import { tr } from '../../i18n/index.js'
import { computed, onBeforeUnmount, reactive, ref, useId, watch } from 'vue'
import { CreditCard, Gift, Pencil, Plus, RefreshCw, SlidersHorizontal, X } from 'lucide-vue-next'
import { controlApi, fmtTime } from '../../api/client.js'
import { channelStage } from '../../utils/retailReview.js'
import {
  buildPaymentChannelPayload, buildRechargeOfferPayload,
  formatExactDecimal, formatRechargeChannel, formatSummaryMoney, isExactZero,
} from '../../utils/format.js'
import EditorDialog from '../../../../common-fe/src/components/EditorDialog.vue'
import { CURRENCY_CODES, CURRENCY_OPTIONS, ElAlert, ElButton, ElCheckbox, ElInput, ElSegmented, ElSwitch, ElTable, ElTableColumn, ElTag } from '../../utils/ui.js'

const props = defineProps({ tab: String, canManageFinance: Boolean })
const emit = defineEmits(['toast', 'navigate'])
const switchId = useId()
const offerModeOptions = computed(() => [
  { value: 'fixed', label: tr('固定档') },
  { value: 'custom', label: tr('自定义区间') },
])

// B2C Commerce: Payment Channels (finance)
const payChannels = ref([])
const channelCards = computed(() => payChannels.value.map(ch => ({ ch, stage: channelStage(ch) })))
const payChannelsLoading = ref(false)
const channelDialog = ref(null)
const channelSaving = ref(false)
const channelError = ref('')
const channelEditing = ref(null)
const channelForm = reactive({
  channel: 'epay',
  enabled: false,
  publicBaseUrl: '',
  allowedRedirectOriginsText: '',
  currencies: ['CNY'],
  gatewayUrl: '',
  pid: '',
  payTypesText: 'alipay, wxpay',
  testMode: false,
  merchantKey: '',
  secretKey: '',
  webhookSecret: '',
  apiKey: '',
  clearCredentials: [],
})

// B2C Commerce: Recharge Offers (finance)
const offers = ref([])
const offersLoading = ref(false)
const offerDialog = ref(null)
const offerEditId = ref('')
const offerPrevCreemProductId = ref('')
const offerSaving = ref(false)
const offerError = ref('')
const offerForm = reactive({
  name: '',
  currency: 'CNY',
  mode: 'fixed',
  amount: '',
  maxAmount: '',
  bonusThreshold: '',
  bonusAmount: '0',
  sortOrder: 10,
  enabled: false,
  creemProductId: '',
})

function clearChannelSecretInputs() {
  channelForm.merchantKey = ''
  channelForm.secretKey = ''
  channelForm.webhookSecret = ''
  channelForm.apiKey = ''
  channelForm.clearCredentials = []
}

function closeChannelModal() {
  clearChannelSecretInputs()
  channelEditing.value = null
  channelError.value = ''
  channelDialog.value?.close()
}

let channelRevision = 0
let offerRevision = 0
let active = true

async function loadPaymentChannels() {
  if (!active || !props.canManageFinance) return
  const revision = ++channelRevision
  payChannelsLoading.value = true
  try {
    const res = await controlApi.listRechargeChannels()
    if (revision !== channelRevision) return
    payChannels.value = Array.isArray(res) ? res : []
  } catch (e) {
    if (revision !== channelRevision) return
    payChannels.value = []
    emit('toast', e.message || tr('加载支付渠道失败'), 'danger')
  } finally {
    if (revision === channelRevision) payChannelsLoading.value = false
  }
}

function openChannelEditor(ch) {
  if (!props.canManageFinance || channelSaving.value) return
  channelEditing.value = ch
  channelError.value = ''
  Object.assign(channelForm, {
    channel: ch.channel,
    enabled: Boolean(ch.enabled),
    publicBaseUrl: ch.publicBaseUrl || '',
    allowedRedirectOriginsText: Array.isArray(ch.allowedRedirectOrigins) ? ch.allowedRedirectOrigins.join('\n') : '',
    currencies: ch.channel === 'epay' ? ['CNY'] : (Array.isArray(ch.currencies) && ch.currencies.length ? [...ch.currencies] : ['CNY']),
    gatewayUrl: ch.gatewayUrl || '',
    pid: ch.pid || '',
    payTypesText: Array.isArray(ch.payTypes) ? ch.payTypes.join(', ') : '',
    testMode: Boolean(ch.testMode),
    merchantKey: '',
    secretKey: '',
    webhookSecret: '',
    apiKey: '',
    clearCredentials: [],
  })
  channelDialog.value?.showModal()
}

function toggleChannelCurrency(code) {
  if (channelForm.channel === 'epay') {
    channelForm.currencies = ['CNY']
    return
  }
  const idx = channelForm.currencies.indexOf(code)
  if (idx >= 0) channelForm.currencies.splice(idx, 1)
  else channelForm.currencies.push(code)
}

function toggleClearChannelCred(field) {
  const idx = channelForm.clearCredentials.indexOf(field)
  if (idx >= 0) {
    channelForm.clearCredentials.splice(idx, 1)
  } else {
    channelForm.clearCredentials.push(field)
    channelForm[field] = ''
  }
}

function channelSecretFields(channel) {
  if (channel === 'epay') return [{ key: 'merchantKey', label: tr('商户密钥') }]
  if (channel === 'creem') {
    return [
      { key: 'apiKey', label: tr('Creem API 密钥') },
      { key: 'webhookSecret', label: tr('Webhook 签名密钥') },
    ]
  }
  return [
    { key: 'secretKey', label: tr('Stripe 密钥') },
    { key: 'webhookSecret', label: tr('Webhook 签名密钥') },
  ]
}

async function submitChannelEdit() {
  if (!props.canManageFinance || channelSaving.value) return
  if (!channelEditing.value) return
  channelError.value = ''
  let payload
  try {
    payload = buildPaymentChannelPayload(channelForm.channel, channelForm)
  } catch (e) {
    channelError.value = e.message
    return
  }
  channelSaving.value = true
  try {
    await controlApi.saveRechargeChannel(channelForm.channel, payload)
    closeChannelModal()
    emit('toast', tr('支付渠道 {0} 已保存', formatRechargeChannel(channelForm.channel)))
    await loadPaymentChannels()
  } catch (e) {
    if (channelDialog.value?.open) channelError.value = e.message || tr('保存支付渠道失败')
    else emit('toast', e.message || tr('保存支付渠道失败'), 'danger')
  } finally {
    channelSaving.value = false
  }
}

async function loadRechargeOffers() {
  if (!active || !props.canManageFinance) return
  const revision = ++offerRevision
  offersLoading.value = true
  try {
    const res = await controlApi.listRechargeOffers()
    if (revision !== offerRevision) return
    offers.value = Array.isArray(res) ? res : []
  } catch (e) {
    if (revision !== offerRevision) return
    offers.value = []
    emit('toast', e.message || tr('加载充值档位失败'), 'danger')
  } finally {
    if (revision === offerRevision) offersLoading.value = false
  }
}

function openCreateOffer() {
  if (!props.canManageFinance || offerSaving.value) return
  offerEditId.value = ''
  offerPrevCreemProductId.value = ''
  offerError.value = ''
  Object.assign(offerForm, {
    name: '',
    currency: 'CNY',
    mode: 'fixed',
    amount: '',
    maxAmount: '',
    bonusThreshold: '',
    bonusAmount: '0',
    sortOrder: 10,
    enabled: false,
    creemProductId: '',
  })
  offerDialog.value?.showModal()
}

function openEditOffer(o) {
  if (!props.canManageFinance || offerSaving.value) return
  offerEditId.value = o.id
  offerPrevCreemProductId.value = o.creemProductId || ''
  offerError.value = ''
  Object.assign(offerForm, {
    name: o.name || '',
    currency: o.currency || 'CNY',
    mode: o.mode || 'fixed',
    amount: String(o.amount ?? ''),
    maxAmount: String(o.maxAmount ?? ''),
    bonusThreshold: String(o.bonusThreshold ?? ''),
    bonusAmount: String(o.bonusAmount ?? '0'),
    sortOrder: o.sortOrder ?? 0,
    enabled: Boolean(o.enabled),
    creemProductId: o.creemProductId || '',
  })
  offerDialog.value?.showModal()
}

async function submitOfferForm() {
  if (!props.canManageFinance || offerSaving.value) return
  offerError.value = ''
  let payload
  try {
    payload = buildRechargeOfferPayload(offerForm, {
      isEdit: Boolean(offerEditId.value),
      previousCreemProductId: offerPrevCreemProductId.value,
    })
  } catch (e) {
    offerError.value = e.message
    return
  }
  offerSaving.value = true
  try {
    if (offerEditId.value) {
      await controlApi.updateRechargeOffer(offerEditId.value, payload)
      emit('toast', tr('充值档位「{0}」已更新', payload.name))
    } else {
      await controlApi.createRechargeOffer(payload)
      emit('toast', tr('充值档位「{0}」已创建', payload.name))
    }
    offerDialog.value?.close()
    await loadRechargeOffers()
  } catch (e) {
    if (offerDialog.value?.open) offerError.value = e.message || tr('保存充值档位失败')
    else emit('toast', e.message || tr('保存充值档位失败'), 'danger')
  } finally {
    offerSaving.value = false
  }
}

async function toggleOfferEnabled(o) {
  if (!props.canManageFinance || offerSaving.value) return
  offerSaving.value = true
  try {
    await controlApi.updateRechargeOffer(o.id, { enabled: !o.enabled })
    emit('toast', tr('档位「{0}」已{1}', o.name, o.enabled ? tr('下架') : tr('上架')))
    await loadRechargeOffers()
  } catch (e) {
    emit('toast', e.message || tr('更新档位状态失败'), 'danger')
  } finally {
    offerSaving.value = false
  }
}

watch([() => props.tab, () => props.canManageFinance], () => {
  closeChannelModal()
  offerDialog.value?.close()
})
onBeforeUnmount(() => {
  active = false
  clearChannelSecretInputs()
})

const loading = computed(() => payChannelsLoading.value || offersLoading.value)

defineExpose({ loadPaymentChannels, loadRechargeOffers, loading })
</script>

<template>
  <!-- 8. B2C Payment Channels Tab (finance) -->
  <div v-if="tab === 'rechargeChannels' && canManageFinance" class="u-stack u-gap-5">
    <div class="card">
      <div class="card-header">
        <div>
          <h2 class="u-inline-row-group"><CreditCard :size="15" class="u-accent" /><span>{{ tr('在线充值支付渠道配置') }}</span></h2>
          <div class="u-caption u-mt-1">
            {{ tr('管理易支付（EPay）、Stripe Checkout 与 Creem 收银台配置；所有商户密钥均为写专用加密托管，修改时留空即保留原值。') }}
          </div>
        </div>
        <ElButton class="btn btn-sm" :disabled="payChannelsLoading" @click="loadPaymentChannels">
          <RefreshCw :size="13" :class="{ spin: payChannelsLoading }" /><span>{{ tr('刷新') }}</span>
        </ElButton>
      </div>
      <div class="card-body">
        <div class="pay-channel-grid">
          <div v-for="{ ch, stage } in channelCards" :key="ch.channel" class="pay-channel-card">
            <div class="pay-ch-head">
              <div>
                <div class="u-size-14 u-semibold">{{ formatRechargeChannel(ch.channel) }}</div>
                <div class="mono u-caption">{{ ch.channel }} · v{{ ch.version ?? 0 }}</div>
              </div>
              <div class="u-flex u-gap-2 u-wrap u-end">
                <ElTag :type="ch.enabled ? 'success' : 'info'" effect="light" size="small">{{ ch.enabled ? tr('已启用') : tr('未启用') }}</ElTag>
                <ElTag v-if="ch.channel === 'creem' && ch.testMode" type="warning" effect="light" size="small">testMode</ElTag>
              </div>
            </div>
            <div class="channel-stage">
              <ElTag size="small" :type="stage.proof ? 'success' : ch.readiness?.canOrder ? 'primary' : 'info'">{{ stage.title }}</ElTag>
              <p class="sub">{{ stage.reason }}</p>
              <template v-if="stage.proof">
                <span class="sub">{{ fmtTime(stage.proof.creditedAt) }}</span>
                <ElButton link type="primary" @click="emit('navigate', 'billing', {
                  tab: 'rechargeOrders', teamId: stage.proof.teamId, orderId: stage.proof.orderId, orderChannel: ch.channel, orderStatus: 'paid',
                })">{{ tr('核对订单') }}</ElButton>
              </template>
            </div>
            <div class="pay-ch-meta">
              <div class="pay-ch-row">
                <span class="pay-ch-k">{{ tr('回调基址') }}</span>
                <span class="mono pay-ch-v" :title="ch.publicBaseUrl">{{ ch.publicBaseUrl || tr('未配置') }}</span>
              </div>
              <div class="pay-ch-row">
                <span class="pay-ch-k">{{ tr('支持币种') }}</span>
                <span class="pay-ch-v">
                  <ElTag v-for="cur in ch.currencies || []" :key="cur" type="primary" effect="light" size="small" class="u-mr-2">{{ cur }}</ElTag>
                  <span v-if="!(ch.currencies || []).length" class="u-muted">{{ tr('未配置') }}</span>
                </span>
              </div>
              <div class="pay-ch-row">
                <span class="pay-ch-k">{{ tr('跳转来源') }}</span>
                <span class="num pay-ch-v">{{ tr('{0} 个白名单来源', (ch.allowedRedirectOrigins || []).length) }}</span>
              </div>
              <template v-if="ch.channel === 'epay'">
                <div class="pay-ch-row">
                  <span class="pay-ch-k">{{ tr('商户 PID') }}</span>
                  <span class="mono pay-ch-v">{{ ch.pid || tr('未配置') }}</span>
                </div>
                <div class="pay-ch-row">
                  <span class="pay-ch-k">{{ tr('支付方式') }}</span>
                  <span class="mono pay-ch-v">{{ (ch.payTypes || []).join(', ') || tr('未配置') }}</span>
                </div>
              </template>
              <div class="pay-ch-creds">
                <div v-for="sf in channelSecretFields(ch.channel)" :key="sf.key" class="pay-ch-cred-row">
                  <span class="mono u-size-12">{{ sf.key }}</span>
                  <ElTag v-if="ch.credentials?.[sf.key]?.configured" type="success" effect="light" size="small" class="mono">
                    {{ ch.credentials[sf.key].mask || '****' }} ({{ ch.credentials[sf.key].version || 'v1' }})
                  </ElTag>
                  <ElTag v-else type="info" effect="light" size="small">{{ tr('未配置') }}</ElTag>
                </div>
              </div>
            </div>
            <div class="pay-ch-foot">
              <ElButton class="btn btn-sm btn-soft u-width-full u-center" :disabled="channelSaving" @click="openChannelEditor(ch)">
                <SlidersHorizontal :size="13" /><span>{{ tr('配置参数与密钥') }}</span>
              </ElButton>
            </div>
          </div>
        </div>
        <div v-if="!payChannels.length && !payChannelsLoading" class="empty-state">{{ tr('暂无支付渠道数据。') }}</div>
      </div>
    </div>
  </div>

  <!-- 9. B2C Recharge Offers Tab (finance) -->
  <div v-else-if="tab === 'rechargeOffers' && canManageFinance" class="card">
    <div class="card-header">
      <div>
        <h2 class="u-inline-row-group"><Gift :size="15" class="u-accent" /><span>{{ tr('充值档位与满赠配置') }}</span></h2>
        <div class="u-caption u-mt-1">{{ tr('所有金额使用精确十进制字符串保存；Creem 仅支持绑定') }} <code class="mono">creemProductId</code> {{ tr('的固定档位。') }}</div>
      </div>
      <div class="u-flex u-gap-3">
        <ElButton class="btn btn-sm" :disabled="offersLoading" :aria-busy="offersLoading" @click="loadRechargeOffers"><RefreshCw :size="13" /><span>{{ tr('刷新') }}</span></ElButton>
        <ElButton class="btn btn-sm btn-primary" :disabled="offerSaving" @click="openCreateOffer"><Plus :size="13" /><span>{{ tr('新增充值档位') }}</span></ElButton>
      </div>
    </div>
    <div class="table-wrap">
      <ElTable class="zw-table commerce-table" table-layout="auto" :data="offers" row-key="id"
        :empty-text="offersLoading ? tr('加载中…') : tr('暂无充值档位，点击右上角「新增充值档位」创建。')">
        <ElTableColumn :label="tr('排序')">
          <template #default="{ row: o }">
            <span class="num">{{ o.sortOrder ?? 0 }}</span>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('档位名称')">
          <template #default="{ row: o }">
            <div class="u-semibold">{{ o.name }}</div>
            <div class="mono id-ellipsis team-id-ell id-sub" :title="o.id">{{ o.id }}</div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('币种 / 模式')">
          <template #default="{ row: o }">
            <div class="u-nowrap">
              <ElTag type="primary" effect="light" size="small">{{ o.currency }}</ElTag>
              <ElTag type="info" effect="light" size="small" class="u-ml-2">{{ o.mode === 'custom' ? tr('自定义') : tr('固定档') }}</ElTag>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('充值本金 / 区间')">
          <template #default="{ row: o }">
            <div class="num u-nowrap">
              <span :title="formatExactDecimal(o.amount, o.currency)">{{ formatSummaryMoney(o.amount, o.currency) }}</span>
              <template v-if="o.mode !== 'fixed'"> ～ <span :title="formatExactDecimal(o.maxAmount, o.currency)">{{ formatSummaryMoney(o.maxAmount, o.currency) }}</span></template>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('满赠规则')">
          <template #default="{ row: o }">
            <div class="num u-nowrap">
              <template v-if="o.bonusAmount && !isExactZero(o.bonusAmount)">
                <span v-if="o.mode !== 'fixed'" :title="formatExactDecimal(o.bonusThreshold, o.currency)">{{ tr('满 {0}', formatSummaryMoney(o.bonusThreshold, o.currency)) }} </span>
                <strong class="u-ok" :title="formatExactDecimal(o.bonusAmount, o.currency)">{{ tr('赠 {0}', formatSummaryMoney(o.bonusAmount, o.currency)) }}</strong>
              </template>
              <span v-else class="u-muted">{{ tr('无赠金') }}</span>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('Creem 商品映射')">
          <template #default="{ row: o }">
            <div class="mono u-size-12">
              <ElTag v-if="o.creemProductId" type="primary" effect="light" size="small" class="mono">
                <span class="id-ellipsis endpoint-ell" :title="o.creemProductId">{{ o.creemProductId }}</span>
              </ElTag>
              <span v-else class="u-muted">—</span>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('状态')">
          <template #default="{ row: o }">
            <div class="u-nowrap">
              <ElTag :type="o.enabled ? 'success' : 'info'" effect="light" size="small">{{ o.enabled ? tr('已上架') : tr('已下架') }}</ElTag>
            </div>
          </template>
        </ElTableColumn>
        <ElTableColumn :label="tr('操作')">
          <template #default="{ row: o }">
            <div class="u-nowrap">
              <div class="row-actions">
                <ElButton class="btn btn-sm" :disabled="offerSaving" @click="toggleOfferEnabled(o)">{{ o.enabled ? tr('下架') : tr('上架') }}</ElButton>
                <ElButton class="btn btn-sm btn-soft" :disabled="offerSaving" @click="openEditOffer(o)"><Pencil :size="12" /><span>{{ tr('编辑') }}</span></ElButton>
              </div>
            </div>
          </template>
        </ElTableColumn>
      </ElTable>
    </div>
  </div>

  <!-- Payment Channel Config Modal -->
  <EditorDialog ref="channelDialog" class="modal modal-lg" @cancel="closeChannelModal">
    <form v-if="channelEditing" class="modal-inner" @submit.prevent="submitChannelEdit">
      <div class="modal-header">
        <div>
          <h3>{{ tr('配置支付渠道 · {0}', formatRechargeChannel(channelForm.channel)) }}</h3>
          <div class="mono u-caption u-mt-1">{{ tr('当前配置版本 v{0}', channelEditing.version ?? 0) }}</div>
        </div>
        <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="closeChannelModal"><X :size="16" /></ElButton>
      </div>
      <div class="modal-body">
        <div class="switch-row-inline">
          <div class="u-grow">
            <label :for="`${switchId}-ch-enabled`" class="u-clickable"><strong>{{ tr('启用此支付渠道') }}</strong></label>
            <div class="sub">{{ tr('启用前需填齐回调基址、支持币种与渠道全部必填密钥') }}</div>
          </div>
          <ElSwitch :id="`${switchId}-ch-enabled`" v-model="channelForm.enabled" :aria-label="tr('启用此支付渠道')" />
        </div>

        <div v-if="channelForm.channel === 'creem'" class="switch-row-inline">
          <div class="u-grow">
            <label :for="`${switchId}-ch-test`" class="u-clickable"><strong>{{ tr('Creem 测试模式') }}</strong></label>
            <div class="sub">{{ tr('测试款仅在显式配置测试结算变量的独立测试库入账') }}</div>
          </div>
          <ElSwitch :id="`${switchId}-ch-test`" v-model="channelForm.testMode" :aria-label="tr('Creem 测试模式')" />
        </div>

        <div class="form-stack">
          <div class="field">
            <label>{{ tr('公开回调基址') }}</label>
            <ElInput v-model="channelForm.publicBaseUrl" class="mono" :placeholder="tr('如：{0}', 'https://api.example.com')" />
            <span class="field-focus-tip">{{ tr('填写完整 HTTPS 来源，不含路径或查询参数') }}</span>
          </div>
          <div class="field">
            <label>{{ tr('可信跳转来源白名单') }}</label>
            <ElInput v-model="channelForm.allowedRedirectOriginsText" class="mono" type="textarea" :rows="2" :placeholder="tr('如：{0}', 'https://portal.example.com')" />
            <span class="field-focus-tip">{{ tr('每行一个 HTTPS 来源，最多 32 个') }}</span>
          </div>
        </div>

        <div class="field">
          <label>{{ tr('支持币种') }}</label>
          <div class="chip-grid">
            <button
              v-for="cur in (channelForm.channel === 'epay' ? ['CNY'] : CURRENCY_CODES)"
              :key="`ch-cur-${cur}`"
              type="button"
              class="chip-toggle mono"
              :class="{ active: channelForm.currencies.includes(cur) }"
              @click="toggleChannelCurrency(cur)"
            >
              {{ cur }}
            </button>
          </div>
          <span v-if="channelForm.channel === 'epay'" class="field-focus-tip">{{ tr('易支付 v1 固定为 CNY') }}</span>
        </div>

        <template v-if="channelForm.channel === 'epay'">
          <div class="form-stack">
            <div class="field">
              <label>{{ tr('易支付网关地址') }}</label>
              <ElInput v-model="channelForm.gatewayUrl" class="mono" :placeholder="tr('如：{0}', 'https://pay.example.com/submit.php')" />
              <span class="field-focus-tip">{{ tr('需为 HTTPS 地址，自动补全 /submit.php') }}</span>
            </div>
            <div class="field">
              <label>{{ tr('商户号') }}</label>
              <ElInput v-model="channelForm.pid" class="mono" :placeholder="tr('如：{0}', '10086')" />
              <span class="field-focus-tip">{{ tr('填写纯数字商户 PID') }}</span>
            </div>
            <div class="field">
              <label>{{ tr('支付方式标识') }}</label>
              <ElInput v-model="channelForm.payTypesText" class="mono" :placeholder="tr('如：{0}', 'alipay, wxpay')" />
              <span class="field-focus-tip">{{ tr('逗号分隔的小写支付方式标识，如 alipay, wxpay') }}</span>
            </div>
          </div>
        </template>

        <div class="sub-box u-stack u-gap-3">
          <div class="u-size-12 u-semibold u-secondary">{{ tr('支付渠道密钥') }}</div>
          <div class="sub">{{ tr('密钥只写入，不回显。编辑时留空保留原值，勾选清除后保存可删除密钥。保存成功或关闭弹窗会清空输入框。') }}</div>
          <div v-for="sf in channelSecretFields(channelForm.channel)" :key="sf.key" class="field">
            <div class="u-actions-group u-between">
              <label :for="`ch-secret-${sf.key}`">{{ sf.label }}</label>
              <div class="u-inline-row u-gap-3">
                <ElTag v-if="channelEditing.credentials?.[sf.key]?.configured" type="success" effect="light" size="small" class="mono">
                  {{ tr('已配置 {0} ({1})', channelEditing.credentials[sf.key].mask || '****', channelEditing.credentials[sf.key].version || 'v1') }}
                </ElTag>
                <ElTag v-else type="info" effect="light" size="small">{{ tr('未配置') }}</ElTag>
                <ElCheckbox
                  v-if="channelEditing.credentials?.[sf.key]?.configured"
                  :model-value="channelForm.clearCredentials.includes(sf.key)"
                  @change="toggleClearChannelCred(sf.key)"
                >{{ tr('清除该密钥') }}</ElCheckbox>
              </div>
            </div>
            <ElInput
              :id="`ch-secret-${sf.key}`"
              v-model="channelForm[sf.key]"
              class="mono"
              type="password"
              show-password
              autocomplete="new-password"
              :disabled="channelForm.clearCredentials.includes(sf.key)"
              :placeholder="channelForm.clearCredentials.includes(sf.key) ? tr('保存后移除该密钥') : tr('留空保留原值，输入新值覆盖')"
            />
          </div>
        </div>

        <ElAlert v-if="channelError" type="error" :closable="false" show-icon role="alert">{{ channelError }}</ElAlert>
      </div>
      <div class="modal-footer">
        <ElButton class="btn" @click="closeChannelModal">{{ tr('取消') }}</ElButton>
        <ElButton class="btn btn-primary" native-type="submit" :disabled="channelSaving">{{ channelSaving ? tr('保存中…') : tr('保存渠道配置') }}</ElButton>
      </div>
    </form>
  </EditorDialog>

  <!-- Recharge Offer Create / Edit Modal -->
  <EditorDialog ref="offerDialog" class="modal">
    <form class="modal-inner" @submit.prevent="submitOfferForm">
      <div class="modal-header">
        <h3>{{ offerEditId ? tr('编辑充值档位') : tr('新增充值档位') }}</h3>
        <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="offerDialog?.close()"><X :size="16" /></ElButton>
      </div>
      <div class="modal-body">
        <div class="form-grid">
          <div class="field form-wide">
            <label>{{ tr('档位名称') }}</label>
            <ElInput v-model="offerForm.name" :placeholder="tr('如：标准入门档 ¥100')" required />
          </div>
          <div class="field">
            <label>{{ tr('币种') }}</label>
            <ElSegmented v-model="offerForm.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('币种')" />
          </div>
          <div class="field">
            <label>{{ tr('档位模式') }}</label>
            <ElSegmented v-model="offerForm.mode" :options="offerModeOptions" :aria-label="tr('档位模式')" />
          </div>
          <div class="field">
            <label>{{ offerForm.mode === 'fixed' ? tr('充值本金') : tr('最低充值金额') }}</label>
            <ElInput v-model="offerForm.amount" class="mono num" inputmode="decimal" :placeholder="tr('如：{0}', '100.00')" required />
            <span class="field-focus-tip">{{ tr('精确十进制金额') }}</span>
          </div>
          <div v-if="offerForm.mode === 'custom'" class="field">
            <label>{{ tr('最高充值金额') }}</label>
            <ElInput v-model="offerForm.maxAmount" class="mono num" inputmode="decimal" :placeholder="tr('如：{0}', '5000.00')" required />
            <span class="field-focus-tip">{{ tr('精确十进制金额') }}</span>
          </div>
          <div v-if="offerForm.mode === 'custom'" class="field">
            <label>{{ tr('满赠门槛') }}</label>
            <ElInput v-model="offerForm.bonusThreshold" class="mono num" inputmode="decimal" :placeholder="tr('可选')" />
            <span class="field-focus-tip">{{ tr('留空默认等于最低金额') }}</span>
          </div>
          <div class="field">
            <label>{{ tr('满赠金额') }}</label>
            <ElInput v-model="offerForm.bonusAmount" class="mono num" inputmode="decimal" :placeholder="tr('如：{0}', '0')" required />
            <span class="field-focus-tip">{{ tr('无赠金填 0') }}</span>
          </div>
          <div class="field form-wide">
            <label>{{ tr('展示排序') }}</label>
            <ElInput v-model.number="offerForm.sortOrder" class="num" type="number" />
            <span class="field-focus-tip">{{ tr('数字越小越靠前') }}</span>
          </div>
          <div v-if="offerForm.mode === 'fixed'" class="field form-wide">
            <label>{{ tr('Creem 商品 ID') }}</label>
            <div class="u-row u-gap-3">
              <ElInput v-model="offerForm.creemProductId" class="mono u-grow" :placeholder="tr('如 prod_...')" />
              <ElButton v-if="offerForm.creemProductId" class="btn btn-sm btn-ghost" @click="offerForm.creemProductId = ''">{{ tr('清空映射') }}</ElButton>
            </div>
            <span class="field-focus-tip">{{ tr('可选，以 prod_ 开头；留空不开放给 Creem，编辑时清空可解除映射') }}</span>
          </div>
        </div>
        <div class="switch-row-inline">
          <div class="u-grow">
            <label :for="`${switchId}-offer-enabled`" class="u-clickable"><strong>{{ tr('上架展示') }}</strong></label>
            <div class="sub">{{ tr('新建默认关闭，核对无误后再上架') }}</div>
          </div>
          <ElSwitch :id="`${switchId}-offer-enabled`" v-model="offerForm.enabled" :aria-label="tr('上架展示')" />
        </div>
        <ElAlert v-if="offerError" type="error" :closable="false" show-icon role="alert">{{ offerError }}</ElAlert>
      </div>
      <div class="modal-footer">
        <ElButton class="btn" @click="offerDialog?.close()">{{ tr('取消') }}</ElButton>
        <ElButton class="btn btn-primary" native-type="submit" :disabled="offerSaving">{{ offerSaving ? tr('保存中…') : tr('保存档位') }}</ElButton>
      </div>
    </form>
  </EditorDialog>
</template>

<style scoped>
.pay-channel-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-5);
  align-items: stretch;
}
.pay-channel-card {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  padding: var(--space-5);
  border-radius: var(--radius-md);
  border: 1px solid var(--border);
  background: var(--surface);
}
.pay-ch-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-3);
}
.channel-stage {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2) var(--space-3);
}
.channel-stage p { flex-basis: 100%; margin: 0; }
.pay-ch-meta {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
  flex: 1;
  font-size: var(--font-size-12);
}
.pay-ch-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: var(--space-3);
}
.pay-ch-k {
  color: var(--text-muted);
  white-space: nowrap;
}
.pay-ch-v {
  text-align: right;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 220px;
}
.pay-ch-creds {
  margin-top: var(--space-2);
  padding-top: var(--space-3);
  border-top: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}
.pay-ch-cred-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: var(--space-3);
}
.pay-ch-foot {
  padding-top: var(--space-2);
}
.chip-grid {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
.chip-toggle {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  padding: var(--space-2) var(--space-4);
  border-radius: var(--radius-full);
  border: 1px solid var(--border-strong);
  background: var(--surface);
  color: var(--text-secondary);
  font-size: var(--font-size-12);
  cursor: pointer;
}
.chip-toggle:hover {
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
  color: var(--text);
}
.chip-toggle.active {
  background: var(--accent-soft);
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
  color: var(--accent-soft-text);
  font-weight: var(--weight-semibold);
}
@media (width < 1200px) {
  .pay-channel-grid { grid-template-columns: 1fr; }
}
</style>
