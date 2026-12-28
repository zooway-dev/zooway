<script setup>
import EditorDialog from '../../../../common-fe/src/components/EditorDialog.vue'
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue'
import { ArrowUpRight, BookOpen, CheckCircle2, ChevronDown, Plug, RefreshCw, X } from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasAnyPerm, hasPerm } from '../../api/client.js'
import { locale, tr } from '../../i18n/index.js'
import { chooseTarget, credentials, deliveryText, firstSteps, guideProtocols, memberReceipt, nextGuideExpiry, readFirstSteps, selection, validEndpoint } from '../../utils/firstSteps.js'
import { chargeText, usageText } from '../../utils/guideReceipt.js'
import { operatorGuide, sitePresetLabel, sitePresets } from '../../utils/navigation.js'
import CatalogPicker from '../catalog/CatalogPicker.vue'
import { customerTeamPage } from '../catalog/routingChoices.js'
import { outboundModel } from '../catalog/quickConnect.js'
import { ElAlert, ElButton, ElOption, ElSelect, ElTag, ElTooltip } from '../../utils/ui.js'

const progressId = useId()
const scenarioId = useId()
const protocolId = useId()
const auditId = useId()
const QuickConnectDialog = defineAsyncComponent(() => import('../catalog/QuickConnectDialog.vue'))

const props = defineProps({ modal: Boolean, target: { type: Object, required: true }, team: Object })
const emit = defineEmits(['close', 'pause', 'navigate', 'update:target', 'team', 'connect', 'refresh'])
const root = ref(null)
const expanded = ref(Boolean(props.modal))
const wizard = ref(null)
const connector = ref(null)
const loading = ref(false)
const data = ref(null)
const checkedAt = ref(Date.now())
const preset = computed(() => adminSession.sitePreset)
const full = computed(() => !preset.value || preset.value === 'full')
function readScenario() {
  try {
    const saved = sessionStorage.getItem('zw_guide_scenario')
    if (['internal', 'b2b', 'b2c'].includes(saved)) return saved
  } catch { /* Optional browser storage. */ }
  return 'internal'
}
const scenario = ref(readScenario())
watch(scenario, value => {
  try { sessionStorage.setItem('zw_guide_scenario', value) } catch { /* Keep in-memory scenario. */ }
})
const path = computed(() => full.value ? scenario.value : preset.value)
const catalog = computed(() => hasAnyPerm(['catalog', 'audit']))
const accounts = computed(() => hasPerm('accounts'))
const identity = computed(() => JSON.stringify([adminSession.mode, adminSession.userId, adminSession.signedIn, adminSession.permissions]))
const steps = computed(() => data.value ? firstSteps(path.value, data.value, adminSession.permissions, checkedAt.value) : [])
const stepById = computed(() => Object.fromEntries(steps.value.map(step => [step.id, step])))
const receipt = computed(() => memberReceipt(data.value, adminSession.permissions, checkedAt.value))
const bill = computed(() => receipt.value?.bill)
const fields = computed(() => [
  { key: 'modelId', label: tr('型号'), read: catalog.value, load: modelPage },
  { key: 'publicModel', label: tr('调用名'), read: catalog.value, load: publicationPage },
  { key: 'endpointId', label: tr('接入点'), read: catalog.value, load: endpointPage },
  { key: 'protocol', label: tr('协议'), read: catalog.value },
  { key: 'teamId', label: preset.value === 'internal' ? tr('内部部门') : tr('团队'), read: accounts.value && path.value !== 'b2c',
    load: filters => customerTeamPage({ ...filters, internalOnly: path.value === 'internal', commercialOnly: path.value === 'b2b' }) },
])
const team = computed(() => accounts.value && props.team?.id === props.target.teamId ? props.team : null)
const summary = computed(() => fields.value.filter(field => field.read).map(({ key, label }) => {
  const value = props.target[key]
  const name = key === 'teamId' && team.value?.name
  const title = [label, name, value || tr('未选择')].filter(Boolean).join(' · ')
  return { key, value, title, caption: name || value || label }
}))
const visibleTarget = computed(() => ({
  ...Object.fromEntries(summary.value.map(({ key, value }) => [key, value])),
  ...(accounts.value && path.value === 'internal' && props.target.memberId ? { memberId: props.target.memberId } : {}),
}))
const selectedUpstream = computed(() => hasPerm('catalog') && props.target.providerId && props.target.upstreamModel)
const hasTarget = computed(() => Boolean(selectedUpstream.value || summary.value.some(field => field.value)))
const checkingActive = computed(() => expanded.value && (!props.modal || hasTarget.value))
const canResumeDelivery = computed(() => Boolean(hasPerm('catalog') && data.value && validEndpoint(data.value) && credentials(data.value)))
const journeySteps = computed(() => {
  const p = path.value
  const map = stepById.value
  const conn = map.connection
  const pub = map.publication
  const probe = map.probe
  const step1Done = Boolean(hasTarget.value && conn?.ok)
  const step2Done = Boolean(step1Done && pub?.ok)
  const stage3Ids = p === 'b2c' ? ['product', 'registration', 'defaults', 'checkout', 'signup'] : ['grants', 'member', 'quote', 'funds']
  const stage3Sub = stage3Ids.map(id => map[id]).filter(Boolean)
  const step3Done = Boolean(step2Done && stage3Sub.length && stage3Sub.every(s => s.ok))
  const stage4Ids = p === 'b2b' ? ['usage', 'settlement'] : p === 'b2c' ? ['payment', 'debit'] : ['usage']
  const stage4Sub = stage4Ids.map(id => map[id]).filter(Boolean)
  const step4Done = Boolean(step2Done && step3Done && stage4Sub.length && stage4Sub.every(s => s.ok))
  const ep = props.target.endpointId
  const alias = props.target.publicModel

  const step1Desc = step1Done
    ? tr('已接入 {0} · {1}', ep || props.target.modelId, conn.evidence)
    : hasTarget.value && conn?.status === 'action'
      ? conn.evidence
      : tr('配置上游地址与 API Key，选择或新建供应商和对话模型，生成第一条可用接入点。')

  let step2Desc
  if (step2Done) step2Desc = probe?.ok
    ? tr('{0} 已上架并通过基础对话体检。', alias || ep) : tr('{0} 已上架，可按需进行完整体检。', alias || ep)
  else step2Desc = tr('核对调用名并确认上架。完整体检可稍后手动进行。')

  const step3Desc = step3Done
      ? p === 'b2c' ? tr('配置可营业') : data.value?.team?.internalUse ? tr('部门已获授权，已有启用的成员。') : tr('团队授权、成员、报价与可用资金均已就绪。')
      : p === 'b2b'
        ? tr('选择客户团队，预览合同价后确认授权，核对成员和预付余额或授信。')
        : p === 'b2c'
          ? tr('先核对个人钱包报价和注册默认模型，再检查在线充值并开放注册。')
          : tr('选择部门，开通模型权限并确认成员。内部部门无需充值或授信。')

  const step4Desc = step4Done
    ? p === 'b2c' ? tr('已核对同一用户个人团队的首笔到账与实扣。') : tr('已核对近 7 天的真实调用记录与账单。')
    : p === 'b2b'
      ? tr('客户成员发起测试调用，按请求号核对对客应收与每次上游尝试的采购成本。')
      : p === 'b2c'
        ? tr('确认正式充值订单与钱包入账流水一致，并核对首笔调用的精确扣款。')
        : tr('部门成员通过在线体验或个人 Key 发起请求，再核对用量和每次尝试的采购成本。')

  return [
    {
      num: 1,
      id: 'connect',
      done: step1Done,
      active: !step1Done,
      title: tr('接入上游供应商与模型'),
      desc: step1Desc,
      subSteps: [],
    },
    {
      num: 2,
      id: 'publish',
      done: step2Done,
      active: step1Done && !step2Done,
      needsPublish: step1Done && !pub?.ok,
      title: tr('发布模型'),
      desc: step2Desc,
      subSteps: step1Done ? [pub, probe].filter(Boolean) : [],
    },
    {
      num: 3,
      id: 'grant',
      done: step3Done,
      active: step2Done && !step3Done,
      title: p === 'b2b'
          ? tr('为客户团队授权并配置资金')
          : p === 'b2c'
            ? tr('配置个人注册与在线充值')
            : tr('授权部门并确认成员'),
      desc: step3Desc,
      subSteps: step2Done ? stage3Sub : [],
    },
    {
      num: 4,
      id: 'verify',
      done: step4Done,
      active: step2Done && step3Done && !step4Done,
      title: p === 'b2b'
        ? tr('首笔客户调用与购销核账')
        : p === 'b2c'
          ? tr('核对充值到账与首笔实扣')
          : tr('发起首笔调用并核对用量'),
      desc: step4Desc,
      subSteps: step3Done || p === 'b2c' && step2Done ? stage4Sub : [],
    },
  ]
})
const hasPrimaryJourneyAction = computed(() => {
  if (!hasPerm('catalog')) return false
  return journeySteps.value.some(item => item.active && ['connect', 'publish', 'grant'].includes(item.id))
})
const status = computed(() => ({
  done: tr('已完成'), pending: tr('待完成'), action: tr('需处理'), unknown: tr('待确认'), help: tr('需协助'),
}))

async function modelPage(filters) {
  return controlApi.listCatalog('models', filters)
}

async function publicationPage(filters) {
  const result = await controlApi.listCatalog('publications', { ...filters, q: filters.q || props.target.modelId })
  return { ...result, items: result.items.map(({ publicModel, modelId, endpoints, allowMixedModels }) =>
    ({ id: publicModel, name: modelId, modelId, endpoints, allowMixedModels })) }
}

async function endpointPage(filters) {
  const result = await controlApi.listCatalog('endpoints', { ...filters, q: filters.q || props.target.modelId })
  return { ...result, items: result.items.map(({ id, modelId, providerId, protocols }) => ({ id, name: providerId, modelId, protocols })) }
}

function select(key, item) {
  const next = chooseTarget(visibleTarget.value, key, item)
  const pub = data.value?.publication
  if (key === 'endpointId' && pub?.allowMixedModels && pub.publicModel === visibleTarget.value.publicModel &&
      pub.endpoints.some(link => link.endpointId === item.id && link.modelId === item.modelId)) {
    next.publicModel = pub.publicModel
    const common = item.protocols.filter(api => pub.apiEndpoints?.[api]?.includes(item.id))
    if (!common.includes(next.protocol)) next.protocol = common[0] || ''
  }
  emit('update:target', next)
  if (key === 'teamId') emit('team', { id: item.id, name: item.name })
}

function clearTarget() {
  emit('update:target', selection())
}

let revision = 0
let expiryTimer
function updateClock() {
  checkedAt.value = Date.now()
  const expiry = nextGuideExpiry(data.value, checkedAt.value)
  if (Number.isFinite(expiry)) expiryTimer = setTimeout(updateClock, Math.min(expiry - checkedAt.value, 2147483647))
}

async function check() {
  const request = ++revision
  const current = () => request === revision
  clearTimeout(expiryTimer)
  data.value = null
  loading.value = false
  if (wizard.value || !checkingActive.value || !adminSession.signedIn) return
  loading.value = true
  // An identity change clears the parent selection in the same render cycle.
  await nextTick()
  if (!current()) return
  const session = { permissions: [...adminSession.permissions], sitePreset: path.value, timeZone: adminSession.timeZone }
  const result = await readFirstSteps(controlApi, session, visibleTarget.value, current)
  if (!current()) return
  if (result.team) emit('team', { id: result.team.id, name: result.team.name })
  data.value = result
  loading.value = false
  updateClock()
}

onMounted(() => {
  if (props.modal) {
    root.value.showModal()
    if (checkingActive.value) check()
  }
})
watch([checkingActive, preset, scenario, identity, locale, () => props.target], check, { flush: 'sync' })
watch(identity, () => { wizard.value = null }, { flush: 'sync' })
onBeforeUnmount(() => {
  ++revision
  clearTimeout(expiryTimer)
})

// The overview opens the first dialog. The header guide already owns one.
function connect(event, target, initialSection) {
  if (!hasPerm('catalog') || wizard.value) return
  if (!props.modal) return emit('connect', target, initialSection)
  // Refreshing the roadmap can replace its buttons while the wizard is open.
  const { guide, step } = event.currentTarget.dataset
  const returnTo = guide ? `button[data-guide="${guide}"]` : `button[data-step="${step}"]`
  wizard.value = { target, initialSection, returnTo }
}

function continueDelivery(event, initialSection = '') {
  if (!canResumeDelivery.value) return connect(event)
  const { endpoint, model, target } = data.value
  connect(event, { ...selection(target), providerId: endpoint.providerId, upstreamModel: outboundModel(endpoint, model) }, initialSection)
}

function quickStep(step) {
  if (!step.link || !hasPerm('catalog')) return false
  if (step.id === 'connection') return !step.ok
  if (!data.value || !validEndpoint(data.value) || !credentials(data.value)) return false
  if (step.id === 'publication' || step.id === 'probe') return true
  if (step.id === 'usage' && data.value.team?.internalUse && !data.value.target.memberId) return hasPerm('accounts')
  return (step.id === 'grants' || step.id === 'member') && hasPerm('accounts') &&
    !!data.value.target.publicModel && !!data.value.target.teamId && data.value.team?.diagnostic === false
}

function openStep(step, event) {
  if (!step.link || !steps.value.includes(step)) return
  if (!quickStep(step)) return emit('navigate', ...step.link)
  if (step.id === 'connection') return connect(event)
  const { endpoint, model, target } = data.value
  const section = { grants: 'grant', member: 'member', probe: 'probe' }[step.id]
  connect(event, { ...selection(target), providerId: endpoint.providerId, upstreamModel: outboundModel(endpoint, model) }, section)
}

function cancel() {
  if (!props.modal) return
  if (wizard.value) connector.value?.cancel()
  else emit('close')
}

async function finish() {
  const returnTo = wizard.value?.returnTo
  wizard.value = null
  emit('refresh')
  await check()
  await nextTick()
  if (!returnTo || wizard.value) return
  const button = root.value?.querySelector(returnTo) || root.value?.querySelector('[data-guide="connect"], [data-guide="check"]')
  button?.focus({ preventScroll: true })
  button?.scrollIntoView({ block: 'nearest' })
}
</script>

<template>
  <component :is="modal ? EditorDialog : 'section'" ref="root" :class="modal ? 'modal modal-lg guide-dialog' : 'card guide-strip'"
    :aria-label="wizard ? tr('快速接入') : tr('首次使用指引')" @close="emit('close')" @cancel="cancel">
    <QuickConnectDialog v-if="wizard" ref="connector" embedded :initial-target="wizard.target || target"
      :start-delivery="!!wizard.target" :initial-section="wizard.initialSection" @target="emit('update:target', $event)"
      @navigate="(page, filter) => emit('navigate', page, filter)" @close="finish" />
    <div v-show="!wizard" :class="{ 'modal-inner': modal }">
      <header class="guide-head" :class="{ 'has-target': hasTarget && !modal }">
        <strong class="guide-title">{{ tr('首次使用指引') }}</strong>
        <div v-if="!modal && hasTarget" class="guide-summary" data-guide="summary">
          <span v-if="selectedUpstream && !target.modelId" class="mono">{{ tr('已选择 {0} · {1}', target.providerId, target.upstreamModel) }}</span>
          <span v-for="item in summary" :key="item.key" :data-summary="item.key" :title="item.title"
            :aria-label="item.title" class="mono" :class="{ empty: !item.value }">
            {{ item.caption }}
          </span>
        </div>
        <ElButton v-else-if="!modal && hasPerm('catalog')" native-type="button" class="btn btn-primary" data-guide="connect"
          @click="connect($event)">
          <Plug :size="15" />{{ tr('快速接入第一个上游') }}
        </ElButton>
        <span v-else-if="!modal" class="sub">{{ tr('接入上游请联系模型与路由管理员。') }}</span>
        <ElButton v-if="!modal" native-type="button" class="btn btn-sm" data-guide="target" :aria-expanded="expanded" :aria-controls="progressId" @click="expanded = !expanded">
          {{ expanded ? tr('收起') : hasTarget ? tr('查看进度') : catalog || accounts ? tr('选择已有目标') : tr('查看指引') }}
          <ChevronDown :size="14" :class="{ folded: expanded }" />
        </ElButton>
        <ElButton v-if="modal" native-type="button" class="btn btn-icon btn-ghost" :aria-label="tr('关闭')" @click="emit('close')"><X :size="16" /></ElButton>
        <ElButton v-else size="small" text native-type="button" @click="emit('pause')">{{ tr('跳过指引') }}</ElButton>
      </header>

      <div v-if="expanded" :id="progressId" :class="modal ? 'modal-body' : 'guide-body'" :aria-busy="loading">
        <div class="tools">
          <div v-if="full" class="scope">
            <label :for="scenarioId">{{ tr('检查场景') }}</label>
            <ElSelect
              :id="scenarioId"
              v-model="scenario"
              class="scope-select"
              :aria-label="tr('检查场景')"
              :teleported="false"
              popper-class="zw-select-popper"
            >
              <ElOption v-for="option in sitePresets().slice(0, 3)" :key="option.id" :value="option.id" :label="option.label" />
            </ElSelect>
          </div>
          <span v-else class="sub">{{ sitePresetLabel(preset) }}</span>
          <a :href="operatorGuide(locale, path)" target="_blank" rel="noopener noreferrer" class="link-btn">
            <BookOpen :size="14" />{{ tr('使用手册') }} <ArrowUpRight :size="13" aria-hidden="true" />
          </a>
          <ElButton v-if="!modal && hasTarget && hasPerm('catalog')" size="small" native-type="button" data-guide="connect" @click="connect($event)">
            <Plug :size="14" /><span>{{ tr('快速接入') }}</span>
          </ElButton>
          <ElButton v-if="!modal || hasTarget" native-type="button" class="btn btn-sm" data-guide="check" :disabled="loading" @click="check">
            <RefreshCw :size="14" :class="{ spin: loading }" />{{ loading ? tr('正在核对…') : tr('重新检查') }}
          </ElButton>
        </div>

        <template v-if="modal">
          <div v-if="hasTarget" class="active-route" data-guide="summary">
            <span class="active-route-label">{{ tr('当前线路') }}</span>
            <div class="active-route-pills">
              <ElTag v-for="item in summary.filter(s => s.value)" :key="item.key" :data-summary="item.key"
                :title="item.title" :aria-label="item.title" type="info" effect="light" size="small" class="mono">{{ item.caption }}</ElTag>
              <ElTag v-if="!target.publicModel" type="info" effect="light" size="small">{{ tr('未上架') }}</ElTag>
            </div>
            <ElButton native-type="button" class="btn btn-sm btn-ghost active-route-clear" @click="clearTarget">{{ tr('清空重选') }}</ElButton>
          </div>
          <p v-else class="sub journey-intro">{{ tr('按以下 4 步完成首次接入与上线；每一步都可从这里或对应菜单继续。') }}</p>
          <ElAlert v-if="data?.incomplete" type="warning" :closable="false" show-icon role="status">{{ tr('部分数据暂时无法读取，请检查权限或重试。') }}</ElAlert>
          <ElAlert v-if="data?.team?.diagnostic" type="warning" :closable="false" show-icon role="status">{{ tr('这是诊断团队。管理员试调不代表租户已调用，请选择普通团队。') }}</ElAlert>

          <ol class="guide-journey" data-guide="journey">
            <li v-for="item in journeySteps" :key="item.id" class="journey-step"
              :class="{ 'is-active': item.active, 'is-done': item.done }" :data-journey-step="item.id">
              <span class="journey-num" aria-hidden="true">
                <CheckCircle2 v-if="item.done" :size="15" />
                <template v-else>{{ item.num }}</template>
              </span>
              <div class="journey-main">
                <div class="journey-head">
                  <strong>{{ item.title }}</strong>
                  <ElTag v-if="item.done" type="success" effect="light" size="small">{{ tr('已完成') }}</ElTag>
                  <ElTag v-else-if="item.active" type="primary" effect="light" size="small">{{ tr('下一步') }}</ElTag>
                  <span v-else class="journey-pending">{{ tr('待完成') }}</span>
                </div>
                <p class="sub">{{ item.desc }}</p>

                <div v-if="item.id === 'connect'" class="journey-actions">
                  <template v-if="hasPerm('catalog')">
                    <ElButton v-if="item.active" native-type="button" class="btn btn-primary" data-guide="connect" @click="connect($event)">
                      <Plug :size="15" />{{ tr('快速接入第一个上游') }}
                    </ElButton>
                    <ElButton v-else native-type="button" class="btn btn-sm" data-guide="connect" @click="connect($event)">
                      <Plug :size="14" />{{ tr('更换或新增上游') }}
                    </ElButton>
                    <ElButton v-if="item.active" native-type="button" class="btn btn-sm" @click="emit('navigate', 'catalog', { tab: 'providers' })">
                      {{ tr('管理供应商') }} <ArrowUpRight :size="13" aria-hidden="true" />
                    </ElButton>
                    <ElButton v-if="item.active" native-type="button" class="btn btn-sm" @click="emit('navigate', 'catalog', { tab: 'models' })">
                      {{ tr('管理模型库') }} <ArrowUpRight :size="13" aria-hidden="true" />
                    </ElButton>
                  </template>
                  <span v-else-if="item.active" class="sub">{{ tr('接入上游请联系模型与路由管理员。') }}</span>
                </div>

                <div v-else-if="item.id === 'publish' && item.active" class="journey-actions">
                  <ElButton v-if="canResumeDelivery" native-type="button" class="btn btn-primary" data-guide="continue-delivery"
                    @click="continueDelivery($event, item.needsPublish ? '' : 'probe')">
                    <Plug :size="15" />{{ tr('继续准备发布') }}
                  </ElButton>
                  <span v-else-if="!hasPerm('catalog')" class="sub">{{ tr('请联系{0}管理员。', tr('模型与路由')) }}</span>
                </div>

                <div v-else-if="item.id === 'grant' && item.active && canResumeDelivery" class="journey-actions">
                  <ElButton native-type="button" class="btn btn-primary" data-guide="continue-delivery" @click="continueDelivery($event)">
                    <Plug :size="15" />{{ path === 'b2b' ? tr('继续核对客户与报价') : tr('继续交付') }}
                  </ElButton>
                </div>

                <div v-if="item.subSteps.length" class="journey-substeps">
                  <component
                    v-for="sub in item.subSteps"
                    :key="sub.id"
                    :is="sub.link ? 'button' : 'div'"
                    :type="sub.link ? 'button' : undefined"
                    class="substep-chip"
                    :data-status="sub.status"
                    :data-step="sub.id"
                    @click="openStep(sub, $event)"
                  >
                    <span class="substep-top">
                      <CheckCircle2 v-if="sub.ok" :size="13" />
                      <span>{{ sub.label }}</span>
                      <ArrowUpRight v-if="sub.link && !quickStep(sub)" aria-hidden="true" :size="12" />
                      <span class="result">{{ status[sub.status] }}</span>
                    </span>
                    <span class="sub">{{ sub.evidence }}</span>
                  </component>
                </div>

                <section v-if="item.id === 'verify' && receipt" class="guide-receipt" data-guide="receipt" :aria-label="tr('成员请求核账')">
                  <div class="receipt-head">
                    <strong>{{ tr('成员请求核账') }}</strong>
                    <ElTooltip :content="tr('查看账单')" :disabled="!tr('查看账单')">
                      <button type="button" class="link-btn mono" :aria-label="tr('查看账单') + ' ' + bill.requestId"
                        @click="emit('navigate', 'billing', { teamId: bill.teamId, ...data.window, requestId: bill.requestId })">
                        {{ bill.requestId }} <ArrowUpRight :size="14" aria-hidden="true" />
                      </button>
                    </ElTooltip>
                    <span class="sub">{{ bill.credentialKind === 'playground' ? tr('在线体验') : tr('个人 Key') }} · {{ fmtTime(bill.acceptedAt) }}</span>
                  </div>
                  <div>{{ deliveryText(receipt, target.endpointId) }}</div>
                  <template v-if="!receipt.conflict">
                    <div v-if="receipt.usage" class="sub">{{ tr('交付用量（Token）') }} · {{ usageText(receipt.usage) }}</div>
                    <div class="charge-row">
                      <strong>{{ tr('客户费用') }}</strong>
                      <span class="num">{{ chargeText(bill.saleStatus, bill.saleAmount, bill.saleCurrency) }}</span>
                    </div>
                    <ol v-if="receipt.attempts.length" class="attempts" :aria-label="tr('各次上游采购')">
                      <li v-for="(row, index) in receipt.attempts" :key="row.id" class="charge-row">
                        <span>{{ tr('采购 {0}', index + 1) }}</span>
                        <span class="mono">{{ row.endpointId || tr('未知') }}</span>
                        <span class="sub mono">{{ row.id }}</span>
                        <ElTag v-if="row.delivered" type="success" effect="light" size="small">{{ tr('已交付') }}</ElTag>
                        <span v-else-if="bill.delivered" class="sub">{{ tr('未交付') }}</span>
                        <span class="num">{{ chargeText(row.state, row.amount, row.currency) }}</span>
                      </li>
                    </ol>
                    <div v-if="receipt.adjusted" class="sub">{{ tr('此处为原账金额，请在账单中核对调整流水。') }}</div>
                    <div v-if="receipt.held" class="sub">{{ tr('冻结尚未处理完，请按原请求核对钱包。') }}</div>
                    <div v-if="receipt.unavailable || receipt.incomplete" class="sub">{{ tr('尝试凭证不完整，请稍后重新检查原账单。') }}</div>
                  </template>
                </section>
              </div>
            </li>
          </ol>
        </template>

        <div v-else :id="auditId" class="audit-panel">
          <div :key="identity" class="targets form-grid-3">
            <div v-for="field in fields" :key="field.key" class="field target">
              <label :for="field.key === 'protocol' ? protocolId : undefined">{{ field.label }}</label>
              <span v-if="!field.read" class="sub">{{ tr('需相应权限') }}</span>
              <CatalogPicker v-else-if="field.load" :key="field.key === 'teamId' ? field.key : target.modelId"
                :data-field="field.key" :model-value="target[field.key]" :load-page="field.load" :name-first="field.key === 'teamId'"
                :items="field.key === 'teamId' && team ? [team] : undefined"
                :label="field.label" :empty-label="target[field.key] ? tr('清除选择') : undefined" @select="select(field.key, $event)" />
              <ElSelect
                v-else
                :id="protocolId"
                class="mono"
                data-field="protocol"
                :model-value="target.protocol"
                :placeholder="tr('请选择')"
                :aria-label="field.label"
                :teleported="false"
                popper-class="zw-select-popper"
                @update:model-value="select('protocol', { id: $event ?? '' })"
              >
                <ElOption value="" :label="tr('请选择')" />
                <ElOption v-for="protocol in guideProtocols" :key="protocol" :value="protocol" :label="protocol" />
              </ElSelect>
            </div>
          </div>
          <ElAlert v-if="data?.incomplete" type="warning" :closable="false" show-icon role="status">{{ tr('部分数据暂时无法读取，请检查权限或重试。') }}</ElAlert>
          <ElAlert v-if="data?.team?.diagnostic" type="warning" :closable="false" show-icon role="status">{{ tr('这是诊断团队。管理员试调不代表租户已调用，请选择普通团队。') }}</ElAlert>
          <ol class="steps">
            <li v-for="step in steps" :key="step.id" :data-status="step.status" :data-step="step.id">
              <component :is="step.link ? 'button' : 'div'" :type="step.link ? 'button' : undefined" class="step"
                @click="openStep(step, $event)">
                <span class="step-label">
                  <CheckCircle2 v-if="step.ok" :size="15" />
                  <span>{{ step.label }}</span>
                  <ArrowUpRight v-if="step.link && !quickStep(step)" aria-hidden="true" :size="13" />
                  <span class="result">{{ status[step.status] }}</span>
                </span>
                <span class="sub">{{ step.evidence }}</span>
              </component>
            </li>
          </ol>
          <section v-if="receipt" class="guide-receipt" data-guide="receipt" :aria-label="tr('成员请求核账')">
            <div class="receipt-head">
              <strong>{{ tr('成员请求核账') }}</strong>
              <ElTooltip :content="tr('查看账单')" :disabled="!tr('查看账单')">
                <button type="button" class="link-btn mono" :aria-label="tr('查看账单') + ' ' + bill.requestId"
                  @click="emit('navigate', 'billing', { teamId: bill.teamId, ...data.window, requestId: bill.requestId })">
                  {{ bill.requestId }} <ArrowUpRight :size="14" aria-hidden="true" />
                </button>
              </ElTooltip>
              <span class="sub">{{ bill.credentialKind === 'playground' ? tr('在线体验') : tr('个人 Key') }} · {{ fmtTime(bill.acceptedAt) }}</span>
            </div>
            <div>{{ deliveryText(receipt, target.endpointId) }}</div>
            <template v-if="!receipt.conflict">
              <div v-if="receipt.usage" class="sub">{{ tr('交付用量（Token）') }} · {{ usageText(receipt.usage) }}</div>
              <div class="charge-row">
                <strong>{{ tr('客户费用') }}</strong>
                <span class="num">{{ chargeText(bill.saleStatus, bill.saleAmount, bill.saleCurrency) }}</span>
              </div>
              <ol v-if="receipt.attempts.length" class="attempts" :aria-label="tr('各次上游采购')">
                <li v-for="(row, index) in receipt.attempts" :key="row.id" class="charge-row">
                  <span>{{ tr('采购 {0}', index + 1) }}</span>
                  <span class="mono">{{ row.endpointId || tr('未知') }}</span>
                  <span class="sub mono">{{ row.id }}</span>
                  <ElTag v-if="row.delivered" type="success" effect="light" size="small">{{ tr('已交付') }}</ElTag>
                  <span v-else-if="bill.delivered" class="sub">{{ tr('未交付') }}</span>
                  <span class="num">{{ chargeText(row.state, row.amount, row.currency) }}</span>
                </li>
              </ol>
              <div v-if="receipt.adjusted" class="sub">{{ tr('此处为原账金额，请在账单中核对调整流水。') }}</div>
              <div v-if="receipt.held" class="sub">{{ tr('冻结尚未处理完，请按原请求核对钱包。') }}</div>
              <div v-if="receipt.unavailable || receipt.incomplete" class="sub">{{ tr('尝试凭证不完整，请稍后重新检查原账单。') }}</div>
            </template>
          </section>
          <div class="guide-notes">
            <div class="sub">{{ path === 'b2c' ? tr('首笔付费按此调用名核对全部可查记录。检查不会调用模型、发邮件或付款。')
              : tr('只读检查当前配置和近 7 天的近期记录。未查到时请按原单核对，不会自动调模型、发邮件或付款。') }}</div>
            <div v-if="!data?.team?.internalUse && path !== 'internal'" class="sub">{{ tr('报价按 1,000 输入和 500 输出 Token 试算，最终以实际准入为准。') }}</div>
          </div>
        </div>
      </div>
      <footer v-if="modal" class="modal-footer">
        <ElButton v-if="hasPerm('operations')" class="btn" native-type="button" @click="emit('navigate', 'settings', { tab: 'navigation' })">{{ tr('导航管理') }} <ArrowUpRight :size="14" /></ElButton>
        <ElButton native-type="button" class="btn btn-ghost" @click="emit('pause')">{{ tr('跳过指引') }}</ElButton>
        <ElButton native-type="button" class="btn" :class="{ 'btn-primary': !hasPrimaryJourneyAction }" @click="emit('close')">{{ tr('关闭') }}</ElButton>
      </footer>
    </div>
  </component>
</template>

<style scoped>
.guide-dialog .guide-head { border-bottom: 1px solid var(--border-subtle); }
.guide-strip { margin-bottom: var(--space-5); }
.guide-head, .tools, .step-label, .scope, .tools a { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-3); }
.guide-head { padding: var(--space-5); gap: var(--space-3); }
.guide-title { font-size: var(--font-size-14); margin-right: var(--space-2); }
.guide-head > .btn-ghost, .tools a { margin-left: auto; }
.guide-head .folded, .audit-toggle .folded { transform: rotate(180deg); }
.journey-intro, .audit-intro { margin: 0; }
.guide-journey { list-style: none; margin: 0; padding: 0; display: grid; gap: var(--space-3); }
.journey-step {
  display: flex;
  align-items: flex-start;
  gap: var(--space-4);
  padding: var(--space-4) var(--space-5);
  border-radius: var(--radius-md);
  border: 1px solid var(--border-subtle);
  background: var(--surface-subtle);
}
.journey-step.is-active {
  border-color: color-mix(in srgb, var(--accent) 40%, transparent);
  background: linear-gradient(180deg, var(--accent-soft), color-mix(in srgb, var(--accent) 4%, transparent));
}
.journey-step.is-done {
  border-color: color-mix(in srgb, var(--ok) 24%, transparent);
  background: color-mix(in srgb, var(--ok) 4%, transparent);
}
.journey-num {
  width: 24px;
  height: 24px;
  border-radius: var(--radius-full);
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  background: var(--surface);
  border: 1px solid var(--border);
  color: var(--text-secondary);
  margin-top: var(--space-hairline);
}
.journey-step.is-active .journey-num {
  background: var(--accent);
  border-color: var(--accent);
  color: var(--surface);
}
.journey-step.is-done .journey-num {
  background: var(--ok-soft);
  border-color: color-mix(in srgb, var(--ok) 40%, transparent);
  color: var(--ok);
}
.journey-main { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: var(--space-2); }
.journey-head { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; }
.journey-head strong { font-size: var(--font-size-13); color: var(--text); }
.journey-pending { font-size: var(--font-size-12); color: var(--text-muted); margin-left: auto; }
.journey-head .el-tag { margin-left: auto; }
.journey-main p { margin: 0; line-height: 1.5; }
.journey-actions { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-3); margin-top: var(--space-2); }
.journey-substeps {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 210px), 1fr));
  gap: var(--space-3);
  margin-top: var(--space-2);
}
.substep-chip {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  padding: var(--space-3);
  border-radius: var(--radius-sm);
  border: 1px solid var(--border-subtle);
  background: var(--surface);
  text-align: left;
  color: inherit;
}
button.substep-chip { cursor: pointer; }
button.substep-chip:hover, button.substep-chip:focus-visible { border-color: var(--accent); color: var(--accent-soft-text); }
.substep-top { display: flex; align-items: center; gap: var(--space-2); font-size: var(--font-size-12); font-weight: var(--weight-semibold); }
.substep-top svg { flex-shrink: 0; }
.substep-chip[data-status="done"] .substep-top > svg:first-child { color: var(--ok); }
.active-route {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--space-3);
  padding: var(--space-3) var(--space-4);
  border-radius: var(--radius-md);
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
}
.active-route-label { font-size: var(--font-size-12); font-weight: var(--weight-semibold); color: var(--text-secondary); white-space: nowrap; }
.active-route-pills { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-2); min-width: 0; flex: 1; }
.active-route-clear { margin-left: auto; }
.audit-divider { border-top: 1px solid var(--border-subtle); padding-top: var(--space-3); }
.audit-toggle {
  width: 100%;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-3);
  padding: var(--space-3);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-sm);
  background: var(--surface-subtle);
  color: var(--text-secondary);
  font-size: var(--font-size-12);
  font-weight: var(--weight-semibold);
  cursor: pointer;
  text-align: left;
  transition: border-color var(--dur-fast) ease, color var(--dur-fast) ease, background-color var(--dur-fast) ease;
}
.audit-toggle:hover, .audit-toggle:focus-visible {
  border-color: var(--border-strong);
  color: var(--text);
  background: var(--surface);
}
.audit-toggle svg { flex-shrink: 0; transition: transform var(--dur-fast) ease; }
.audit-panel { display: flex; flex-direction: column; gap: var(--space-5); }
.audit-head { display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); flex-wrap: wrap; }
.guide-summary { flex: 1; min-width: 0; display: flex; }
.guide-summary span { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; padding: 0 var(--space-3); font-size: var(--font-size-12); }
.guide-summary span + span { border-left: 1px solid var(--border); }
.guide-summary .empty { color: var(--text-muted); }
.guide-body { padding: var(--space-5); border-top: 1px solid var(--border-subtle); display: flex; flex-direction: column; gap: var(--space-5); }
.scope { font-size: var(--font-size-13); }
.scope label { font-size: var(--font-size-12); font-weight: var(--weight-medium); color: var(--text-secondary); white-space: nowrap; }
.scope-select { width: 220px; max-width: 100%; }
.targets { min-width: 0; }
.target .el-select, .target :deep(.select) { font-size: var(--font-size-12); width: 100%; }
.steps { display: grid; gap: var(--space-3); list-style: none; padding: 0; margin: 0; grid-template-columns: repeat(auto-fit, minmax(min(100%, 232px), 1fr)); }
.guide-notes { display: flex; flex-direction: column; gap: var(--space-2); }
.step { display: flex; flex-direction: column; width: 100%; height: 100%; padding: var(--space-4); border-radius: var(--radius-md); background: var(--surface-subtle); border: 1px solid var(--border-subtle); text-align: left; color: inherit; }
button.step { cursor: pointer; }
button.step:hover, button.step:focus-visible { border-color: var(--accent); color: var(--accent-soft-text); }
.step-label { width: 100%; flex-wrap: nowrap; gap: var(--space-2); font-weight: var(--weight-semibold); font-size: var(--font-size-13); line-height: 1.5; margin-bottom: var(--space-2); }
.step-label svg { flex-shrink: 0; }
.step .sub { overflow-wrap: anywhere; }
.guide-receipt { display: grid; gap: var(--space-3); grid-template-columns: minmax(0, 1fr); border-block: 1px solid var(--border-subtle); padding: var(--space-5) 0; margin-bottom: var(--space-4); font-size: var(--font-size-13); line-height: 1.5; overflow-wrap: anywhere; }
.receipt-head, .charge-row { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2) var(--space-4); }
.receipt-head .link-btn { display: flex; align-items: center; gap: var(--space-2); min-height: 26px; min-width: 0; white-space: normal; text-align: left; }
.receipt-head svg { flex-shrink: 0; }
.attempts { display: grid; gap: var(--space-2); list-style: none; margin: 0; padding: 0; }
.charge-row .num { margin-left: auto; white-space: normal; text-align: right; }
.charge-row .mono { min-width: 0; }
.result { margin-left: auto; white-space: nowrap; font-size: var(--font-size-12); font-weight: var(--weight-medium); color: var(--text-secondary); }
[data-status="done"] .result, [data-status="done"] .step-label > svg:first-child { color: var(--ok); }
[data-status="action"] .result { color: var(--warn); }
.guide-dialog .modal-footer { flex-wrap: wrap; }
@media (width < 901px) and (min-width: 840px) {
  .targets.form-grid-3 {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (width < 840px) {
  .guide-head { padding: var(--space-4); gap: var(--space-3); }
  .guide-head .guide-title { flex: 1; }
  .guide-head > .btn-ghost { order: 1; }
  .guide-head > .btn-primary, .guide-head > .sub { order: 2; flex-basis: 100%; }
  .guide-head > [data-guide="target"] { order: 3; flex: 1; }
  .guide-head.has-target { display: grid; grid-template-columns: minmax(0, 1fr) auto; }
  .guide-head.has-target > .btn-ghost { grid-area: 1 / 2; }
  .guide-summary { grid-area: 2 / 1; overflow-x: auto; scrollbar-width: thin; padding-block: var(--space-2); }
  .guide-summary span { flex: none; padding: 0 var(--space-2); border-left: 1px solid var(--border); }
  .guide-summary [data-summary="publicModel"] { order: -2; border: 0; padding-left: 0; }
  .guide-summary [data-summary="teamId"] { order: -1; }
  .guide-summary span:only-child { border: 0; padding-left: 0; }
  .scope { width: 100%; }
  .tools a { margin-left: 0; margin-right: auto; }
}
@media (width < 600px) {
  .guide-body { padding: var(--space-4); }
  .scope-select { width: 100%; }
}
</style>
