<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { ArrowRight, ArrowUpRight, Check, Compass, Plus, RefreshCw, Search } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm } from '../../api/client.js'
import { locale, tr } from '../../i18n/index.js'
import { useWorkspace } from '../../utils/workspace.js'
import { configuredPreset, guideProtocols } from '../../utils/firstSteps.js'
import { containsModelSecret, formatCredentialSummary, isValidManagedApiKey } from '../../utils/format.js'
import { routeHash } from '../../utils/routeContext.js'
import { ElAlert, ElButton, ElDisclosure, ElInput, ElOption, ElSelect, ElTag } from '../../utils/ui.js'
import CatalogEditor from './CatalogEditor.vue'
import CatalogPicker from './CatalogPicker.vue'
import { azureDeployment, azureProtocols, azureSummary } from './azure.js'
import { importReport } from './importReport.js'
import {
  chatEndpoint, chatProtocols, matchesImport, matchingModels, outboundModel, readProviderConnection,
  routePreview, safeId, searchCatalog, suggestedId, suggestedProtocols, upstreamChoices,
} from './quickConnect.js'

const packages = useWorkspace()
const props = defineProps({ initialTarget: { type: Object, default: () => ({}) }, initialFilter: Object })
const emit = defineEmits(['ready', 'busy', 'close', 'editing', 'loaded'])
const canManage = computed(() => adminSession.signedIn && hasPerm('catalog'))
const editor = ref(null)
const editing = ref(false)
const editorChoices = reactive({})
const query = ref(props.initialFilter?.q || '')
const providers = ref([])
const providerPage = ref(props.initialFilter?.page || 1)
const providerTotal = ref(0)
const pageSize = 10
const provider = ref(null)
const azure = computed(() => provider.value?.providerAuth?.azure)
const pastedDeployment = ref('')
const endpoints = ref([])
const chatOptions = computed(() => endpoints.value.filter(chatEndpoint))
const inherited = computed(() => endpoints.value.filter(row => row.credentialMode === 'inherit'))
const keyInput = ref(null)
const keyDraft = ref('')
const keyFilled = ref(false)
const discovered = ref(null)
const modelFilter = ref('')
const upstream = ref('')
const pinned = ref(false)
const addingEndpoint = ref(false)
const manualProtocols = ref(null)
const leaving = ref('')
const stayButton = ref(null)
const model = ref(null)
const candidates = ref([])
const modelEndpoints = ref([])
const publications = ref([])
const endpointId = ref('')
const newId = ref('')
const publicName = ref('')
const preview = shallowRef(null)
const pending = ref(null)
const reading = ref('')
const busy = ref(false)
const locked = computed(() => busy.value || !!preview.value || !!pending.value || !!leaving.value)
const notice = ref('')
const editorWarning = ref('')
const failure = ref('')
const detail = ref('')
let revision = 0
let timer
let disposed = false

const presetKey = ref(false)
const credential = computed(() => presetKey.value && provider.value?.credentialMode === 'none' && !provider.value.baseUrl
  ? { mode: 'preset', badgeLabel: tr('站点预置密钥') } : formatCredentialSummary(provider.value))
const needsKey = computed(() => credential.value.mode === 'none')
const destination = computed(() => {
  if (!provider.value?.baseUrl) return tr('使用部署配置的地址')
  try { return new URL(provider.value.baseUrl).origin } catch { return tr('请检查供应商地址。') }
})
const matching = computed(() => model.value ? chatOptions.value.filter(row => row.modelId === model.value.id &&
  outboundModel(row, model.value) === upstream.value) : [])
const creating = computed(() => addingEndpoint.value || !matching.value.length)
const selected = computed(() => matching.value.find(row => row.id === endpointId.value))
const needsRouteChoice = computed(() => !packages.value.routing && matching.value.length > 1 && !selected.value)
const override = computed(() => selected.value && ['managed', 'env'].includes(selected.value.credentialMode))
const options = computed(() => azure.value ? azureProtocols(azure.value) : chatProtocols(provider.value?.id || ''))
const protocols = computed(() => {
  if (!creating.value) return guideProtocols.filter(api => selected.value?.protocols?.includes(api))
  return manualProtocols.value ?? (azure.value ? ['openai-chat'] : suggestedProtocols(provider.value?.id || '', model.value, endpoints.value))
})
const deploymentError = computed(() => {
  if (!azure.value || !upstream.value) return ''
  if (!azureDeployment(upstream.value)) return tr('请填写有效的 Azure 部署名。')
  return pastedDeployment.value && pastedDeployment.value !== upstream.value
    ? tr('部署名与粘贴的地址不一致。要接入其他部署，请重新选择此供应商。') : ''
})
const routes = computed(() => model.value ? routePreview(publications.value, modelEndpoints.value, model.value.id, protocols.value) : [])
const selectedRoutes = computed(() => selected.value ? routes.value.filter(row => row.order.includes(selected.value.id)) : [])
const published = computed(() => selectedRoutes.value.filter(row => row.active))
const aliases = computed(() => [...new Set(published.value.map(row => row.name))])
const publicModel = computed(() => aliases.value.includes(publicName.value) ? publicName.value :
  (aliases.value.length === 1 ? aliases.value[0] : ''))
const protocol = computed(() => {
  const valid = publicModel.value ? protocols.value.filter(api =>
    published.value.some(row => row.name === publicModel.value && row.protocols.includes(api))) : protocols.value
  const initial = props.initialTarget
  return initial.endpointId === selected.value?.id && valid.includes(initial.protocol) ? initial.protocol : valid[0]
})
const reuse = computed(() => selected.value?.enabled === true && (!published.value.length || !!publicModel.value))
const validRevision = computed(() => Number.isSafeInteger(provider.value?.catalogRevision))
const maySave = computed(() => validRevision.value && needsKey.value && !override.value && keyFilled.value)
const validNewId = computed(() => safeId(newId.value) && newId.value.split('/').every(part => part && part !== '.' && part !== '..'))
const idInUse = computed(() => endpoints.value.some(row => row.id === newId.value) || modelEndpoints.value.some(row => row.id === newId.value))
const mayImport = computed(() => validRevision.value && !deploymentError.value && !!model.value && safeId(upstream.value) && creating.value &&
  protocols.value.length > 0 && !needsKey.value && validNewId.value && !idInUse.value)
const providerName = computed(() => locale.value === 'en' && provider.value?.localized?.name || provider.value?.name || provider.value?.id)
const target = computed(() => ({
  providerId: provider.value.id, modelId: model.value.id, publicModel: publicModel.value,
  endpointId: selected.value?.id || newId.value.trim(), protocol: protocol.value,
  upstreamModel: upstream.value, teamId: props.initialTarget.teamId || '',
  providerName: providerName.value, modelName: locale.value === 'en' && model.value.localized?.displayName || model.value.displayName || model.value.id,
  protocols: [...protocols.value], reused: !!selected.value,
}))
const choices = computed(() => upstreamChoices(endpoints.value, discovered.value))
const filteredModels = computed(() => {
  const term = modelFilter.value.trim().toLowerCase()
  return choices.value.filter(choice => choice.id.toLowerCase().includes(term) ||
    choice.lines.some(row => row.id.toLowerCase().includes(term)))
})
const checking = computed(() => ['pending', 'rechecking'].includes(selected.value?.validationStatus))
const validation = computed(() => {
  if (['passed', 'valid'].includes(selected.value?.validationStatus)) return tr('校验通过')
  if (selected.value?.validationStatus === 'failed') return tr('校验失败')
  return checking.value ? tr('校验中…') : tr('尚未校验')
})
const blocked = computed(() => !!deploymentError.value || !!reading.value || needsRouteChoice.value || ['models', 'provider', 'changed', 'chat'].includes(failure.value))
const findModels = filters => controlApi.listCatalog('models', filters)

function keyElement() {
  return keyInput.value?.input || keyInput.value
}

function readKeyDraft() {
  return keyElement()?.value || keyDraft.value
}

function clearKey() {
  keyDraft.value = ''
  const el = keyElement()
  if (el) el.value = ''
  keyFilled.value = false
}

function cancelReads() {
  ++revision
  editor.value?.cancelPending?.()
  clearTimeout(timer)
  reading.value = failure.value = detail.value = ''
}

function close() {
  disposed = true
  cancelReads()
  clearKey()
  emit('close')
}

function leave(action) {
  if (busy.value) return
  if (!pending.value && (keyFilled.value || (upstream.value && !selected.value))) {
    leaving.value = action
    nextTick(() => stayButton.value?.$el?.focus())
  } else if (action === 'close') close()
  else changeProvider()
}

function cancel() {
  if (leaving.value) leaving.value = ''
  else leave('close')
}

function discard() {
  const action = leaving.value
  leaving.value = ''
  if (action === 'close') close()
  else changeProvider()
}

// A newer search, a different operator or a closed dialog invalidates all
// follow-up requests. Only submissions block the host dialog while in flight.
async function run(kind, work, write = false) {
  if (disposed || !canManage.value || busy.value) return
  cancelReads()
  const request = revision
  const current = () => !disposed && request === revision && canManage.value
  reading.value = kind
  if (write) {
    busy.value = true
    emit('busy', true)
  }
  let delivery
  try {
    delivery = await work(current)
  } catch {
    if (current()) failure.value = pending.value ? 'unknown' : kind
  } finally {
    if (current()) reading.value = ''
    if (write) {
      busy.value = false
      emit('busy', false)
    }
  }
  // The parent unmounts this step on ready. Release its close/ESC guard first.
  if (write && delivery && current()) emit('ready', delivery)
}

function searchProviders(page = 1) {
  if (locked.value || containsModelSecret(query.value)) return
  return run('providers', async current => {
    const result = await controlApi.listCatalog('providers', { q: query.value.trim(), page, size: pageSize })
    if (!current()) return
    if (!Array.isArray(result?.items) || !Number.isInteger(result.total)) throw new Error()
    providers.value = result.items
    providerTotal.value = result.total
    providerPage.value = page
  })
}

function filterProviders() {
  cancelReads()
  if (containsModelSecret(query.value)) failure.value = 'sensitive'
  else {
    reading.value = 'providers'
    timer = setTimeout(searchProviders, 180)
  }
}

function clearMatch() {
  model.value = null
  pinned.value = addingEndpoint.value = false
  manualProtocols.value = null
  editorWarning.value = ''
  publications.value = modelEndpoints.value = candidates.value = []
  endpointId.value = publicName.value = ''
  preview.value = null
}

function changeProvider() {
  if (locked.value) return
  clearKey()
  clearMatch()
  provider.value = discovered.value = null
  pastedDeployment.value = ''
  endpoints.value = []
  upstream.value = newId.value = notice.value = modelFilter.value = ''
  return searchProviders(providerPage.value)
}

async function readProvider(id, current) {
  const connection = await readProviderConnection(controlApi, id, current)
  if (!current()) return
  const preset = await configuredPreset(controlApi, connection.provider)
  if (!current()) return
  presetKey.value = preset
  provider.value = connection.provider
  endpoints.value = connection.endpoints
}

function selectProvider(id, initial = {}, fetchModels = false) {
  if (locked.value || !safeId(id)) return
  clearKey()
  clearMatch()
  const previous = initial.endpointId && props.initialFilter?.providerId === id ? props.initialFilter : null
  pastedDeployment.value = initial.deployment || ''
  discovered.value = previous?.discovered || null
  modelFilter.value = previous?.modelFilter || ''
  upstream.value = newId.value = notice.value = ''
  return run('provider', async current => {
    await readProvider(id, current)
    if (!current()) return
    if (azure.value && pastedDeployment.value) return matchModel(pastedDeployment.value)
    if (fetchModels) return discover()
    const entry = chatOptions.value.find(row => row.id === initial.endpointId)
    if (!initial.endpointId && safeId(initial.upstreamModel)) return matchModel(initial.upstreamModel)
    if (entry && (!initial.modelId || initial.modelId === entry.modelId) &&
        (!initial.upstreamModel || initial.upstreamModel === outboundModel(entry))) {
      await loadModel(current, entry.modelId, entry, true)
      if (current()) publicName.value = initial.publicModel || ''
    } else if (initial.endpointId) failure.value = 'changed'
  })
}

async function initialize() {
  const initial = props.initialTarget
  if (initial.providerId) return selectProvider(initial.providerId, initial)
  if (!safeId(initial.endpointId)) return searchProviders()
  return run('provider', async current => {
    const entry = await controlApi.catalogDetail('endpoints', initial.endpointId)
    if (!current()) return
    if (!entry?.providerId) return changeProvider()
    await selectProvider(entry.providerId, initial)
  })
}

function chooseRoute(id) {
  addingEndpoint.value = false
  endpointId.value = id || (matching.value.length === 1 ? matching.value[0].id : '')
  publicName.value = ''
  if (override.value) clearKey()
}

function selectRoute(id) {
  pinned.value = true
  chooseRoute(id)
}

function nextUnusedId(base) {
  if (!base) return ''
  const used = new Set([...endpoints.value, ...modelEndpoints.value].map(row => row.id))
  if (!used.has(base)) return base
  for (let i = 2; i < 100; i++) {
    const candidate = `${base}-${i}`
    if (!used.has(candidate)) return candidate
  }
  return base
}

function newEndpoint() {
  if (locked.value || blocked.value) return
  addingEndpoint.value = true
  endpointId.value = publicName.value = ''
  if (provider.value && safeId(upstream.value)) {
    const base = suggestedId(provider.value.id, upstream.value)
    if (!newId.value || newId.value === base) newId.value = nextUnusedId(base)
  }
}

function toggleProtocol(api) {
  if (!creating.value || locked.value || !options.value.includes(api)) return
  const next = new Set(protocols.value)
  if (next.has(api)) next.delete(api)
  else next.add(api)
  manualProtocols.value = options.value.filter(value => next.has(value))
}

async function loadModel(current, id, entry, explicit = false) {
  const row = await controlApi.catalogDetail('models', id)
  if (!current()) return
  if (row?.id !== id || row.category !== 'chat') {
    clearMatch()
    failure.value = 'chat'
    return
  }
  if (entry) upstream.value = outboundModel(entry, row)
  if (!safeId(upstream.value)) throw new Error()
  const [names, lines] = await Promise.all([
    searchCatalog(controlApi, 'publications', id, current), searchCatalog(controlApi, 'endpoints', id, current),
  ])
  if (!current()) return
  publications.value = names
  modelEndpoints.value = lines
  model.value = row
  pinned.value = explicit
  newId.value ||= nextUnusedId(suggestedId(provider.value.id, upstream.value))
  chooseRoute(entry?.id)
}

function matchModel(value, id, entry) {
  // A scheduled read from typing may complete while the discard prompt is
  // visible. Otherwise "Keep editing" could strand the form in a loading state.
  if (busy.value || preview.value || pending.value) return
  const text = value.trim()
  if (text !== upstream.value || (id && id !== model.value?.id)) clearMatch()
  if (text !== upstream.value || entry) newId.value = ''
  upstream.value = text
  if (deploymentError.value) {
    cancelReads()
    clearMatch()
    return
  }
  if (!entry && !safeId(text)) {
    cancelReads()
    clearMatch()
    if (text) failure.value = 'sensitive'
    return
  }
  return run('models', async current => {
    if (id) return loadModel(current, id, entry, true)
    const ids = await matchingModels(controlApi, endpoints.value, text, current)
    if (!current()) return
    if (ids.length === 1) await loadModel(current, ids[0])
    else {
      clearMatch()
      candidates.value = ids
    }
  })
}

function pickUpstream(choice) {
  if (!packages.value.routing && selected.value && choice.id === upstream.value) return
  const entry = choice.lines.length === 1 ? choice.lines[0] : null
  const models = new Set(choice.lines.map(row => row.modelId))
  return matchModel(choice.id, models.size === 1 ? choice.lines[0].modelId : '', entry)
}

function clearModel() {
  if (locked.value) return
  cancelReads()
  clearMatch()
}

function typeUpstream(value) {
  if (locked.value) return
  if (!packages.value.routing && selected.value && value.trim() === upstream.value) return
  cancelReads()
  const text = value.trim()
  upstream.value = text
  newId.value = safeId(text) ? nextUnusedId(suggestedId(provider.value.id, text)) : ''
  if (!pinned.value) clearMatch()
  if (pinned.value) chooseRoute()
  if (containsModelSecret(text)) failure.value = 'sensitive'
  else if (text && !pinned.value && !deploymentError.value) {
    reading.value = 'models'
    timer = setTimeout(() => matchModel(text), 240)
  }
}

function discover() {
  if (locked.value || !provider.value || keyFilled.value || azure.value) return
  const id = provider.value.id
  return run('discovery', async current => {
    const response = await controlApi.discoverProviderModels(id)
    if (!current()) return
    if (response?.providerId !== id || response.ok !== true || !Array.isArray(response.models)) {
      failure.value = 'discovery'
      if (Number.isInteger(response?.httpStatus)) detail.value = 'HTTP ' + response.httpStatus
      return
    }
    discovered.value = [...new Set(response.models.map(row => row.id).filter(safeId))]
  })
}

function createChoice(kind) {
  if (locked.value || !canManage.value) return
  cancelReads()
  const scope = revision
  return editor.value.openCreate(kind, false, choice => {
    if (disposed || scope !== revision || !canManage.value) return
    if (kind === 'providers') return selectProvider(choice.id, choice)
    return refresh(choice.id, true)
  })
}

function showEditor(open) {
  editing.value = open
  emit('editing', open)
}

function editorNotice(message, tone) {
  if (tone === 'danger') failure.value = 'editor'
  if (tone === 'warn') editorWarning.value = message
}

// Related creation advances the catalog revision. Re-read the provider and
// routes before enabling a write, without resetting the upstream draft.
function refresh(id = model.value?.id, explicit = pinned.value) {
  const { id: supplier, baseUrl } = provider.value
  const prior = selected.value?.id
  const name = publicModel.value
  const adding = addingEndpoint.value
  return run('provider', async current => {
    await readProvider(supplier, current)
    if (!current()) return
    if (!needsKey.value || baseUrl !== provider.value.baseUrl) clearKey()
    if (!upstream.value) return
    if (!id) return matchModel(upstream.value)
    await loadModel(current, id, undefined, explicit)
    if (!current()) return
    if (matching.value.some(row => row.id === prior)) chooseRoute(prior)
    else if (!packages.value.routing && prior) {
      clearMatch()
      failure.value = 'changed'
      return
    }
    else if (adding && matching.value.length) {
      addingEndpoint.value = true
      endpointId.value = ''
    }
    publicName.value = name
  })
}

function proceed() {
  if (!canManage.value || locked.value || blocked.value || !reuse.value || (needsKey.value && !override.value)) return
  clearKey()
  emit('ready', target.value)
}

function saveKey(skipAdvance = false) {
  if (locked.value || blocked.value || !maySave.value) return
  const managedApiKey = readKeyDraft()
  if (!isValidManagedApiKey(managedApiKey)) {
    failure.value = 'key'
    return
  }
  const { id, catalogRevision: expectedRevision } = provider.value
  const next = !skipAdvance && reuse.value ? target.value : null
  clearKey()
  return run('key', async current => {
    pending.value = { providerId: id, expectedRevision }
    try {
      await controlApi.saveCatalog('providers', id, { managedApiKey }, { onlyIfUnconfigured: true, expectedRevision })
    } catch (error) {
      if (!current()) return
      await reconcile(current, error.status === 409)
      return
    }
    if (!current()) return
    notice.value = 'saved'
    pending.value.confirmed = true
    await readProvider(id, current)
    if (!current()) return
    pending.value = null
    if (credential.value.mode !== 'managed') failure.value = 'changed'
    else if (next && reuse.value && selected.value.id === next.endpointId && !override.value) return next
  }, true)
}

async function discoverWithKey() {
  if (locked.value || !provider.value) return
  if (needsKey.value && !override.value && keyFilled.value) {
    await saveKey(true)
    if (disposed || failure.value || needsKey.value || keyFilled.value) return
  }
  return discover()
}

async function reconcile(current, conflict = false) {
  const { providerId, item, expectedRevision, confirmed } = pending.value
  const original = item ? await controlApi.catalogDetail('endpoints', item.id) : null
  if (!current()) return
  await readProvider(providerId, current)
  if (!current()) return
  pending.value = null
  if (confirmed && credential.value.mode === 'managed') return
  if (conflict) failure.value = needsKey.value && provider.value.catalogRevision === expectedRevision ? 'keyConfig' : 'changed'
  else if (!item) failure.value = needsKey.value ? 'keyMissing' : 'keyUnknown'
  else if (!original) failure.value = 'absent'
  else if (!matchesImport(original, item)) failure.value = 'conflict'
  else {
    chooseRoute(original.id)
    notice.value = 'found'
  }
}

function submit(dryRun) {
  if (busy.value || blocked.value || pending.value || !mayImport.value || dryRun === !!preview.value) return
  const { providerId, modelId, endpointId: id, upstreamModel, protocols } = target.value
  const plan = preview.value || {
    expectedRevision: provider.value.catalogRevision,
    item: { kind: 'endpoint', id, config: { providerId, modelId, upstreamModel, protocols, enabled: true } },
  }
  return run('precheck', async current => {
    const items = [plan.item]
    if (!dryRun) {
      preview.value = null
      pending.value = { providerId, item: plan.item }
    }
    let result
    try {
      result = await controlApi.importChannels({ dryRun, items, expectedRevision: plan.expectedRevision })
    } catch (error) {
      if (!current()) return
      if (error.status === 409) {
        pending.value = null
        failure.value = 'changed'
      } else if (dryRun) failure.value = 'precheck'
      else await reconcile(current)
      return
    }
    if (!current()) return
    const report = importReport(dryRun, items, result)
    if (report.state === 'unconfirmed') {
      if (dryRun) failure.value = 'precheck'
      else await reconcile(current)
      return
    }
    pending.value = null
    if (report.state === 'failed') {
      failure.value = 'rejected'
      detail.value = report.items[0].error
    } else if (dryRun) preview.value = plan
    else return target.value
  }, true)
}

async function createAndContinue() {
  if (busy.value || blocked.value || pending.value || !mayImport.value) return
  if (!preview.value) {
    await submit(true)
    if (disposed || !preview.value || failure.value) return
  }
  await submit(false)
}

onMounted(async () => {
  await initialize()
  await nextTick()
  if (!disposed && !reading.value && !editing.value) emit('loaded')
})
defineExpose({
  canBack: computed(() => !!provider.value),
  backLocked: locked,
  backToProviders: () => leave('providers'),
  cancel,
  closeEditor: () => editor.value?.closeEditor(),
  providerFilter: () => ({
    q: containsModelSecret(query.value) ? '' : query.value, page: providerPage.value, providerId: provider.value?.id,
    discovered: discovered.value, modelFilter: containsModelSecret(modelFilter.value) ? '' : modelFilter.value,
  }),
})
watch(locale, () => { if (!provider.value && !locked.value && reading.value !== 'provider') filterProviders() })
watch([() => adminSession.mode, () => adminSession.userId, () => adminSession.signedIn, canManage], close, { flush: 'sync' })
onBeforeUnmount(() => {
  disposed = true
  cancelReads()
  clearKey()
})

const errorText = computed(() => ({
  providers: tr('无法加载选项'),
  provider: tr('无法确认供应商或线路，请重新加载。'),
  models: tr('无法核对型号和现有线路，请重新检查。'),
  chat: tr('请选择已登记的对话型号。'),
  sensitive: tr('请勿输入完整 API Key。'),
  discovery: needsKey.value
    ? tr('无法获取模型。若供应商需要 Key，请先保存凭据再重试。也可手填上游型号。')
    : tr('供应商配置已保留。未能获取模型，请重试或手填上游型号。'),
  key: tr('托管 API Key 必须为 1～8192 个可见 ASCII 字符且不含空格'),
  changed: tr('配置已变化，请刷新后重新确认。'),
  keyConfig: tr('未能保存凭据，请检查服务端托管密钥配置。'),
  keyMissing: tr('尚未查到托管凭据。请核对供应商后再填写。'),
  keyUnknown: tr('已查到供应商凭据，无法确认是否来自本次提交。请核对后继续。'),
  precheck: tr('无法确认预检结果，请重新预检。'),
  rejected: tr('接入点未保存，请检查以下冲突。'),
  unknown: packages.value.routing ? tr('保存结果待确认，请按原 ID 查询。') : tr('保存结果待确认，请查询后再继续。'),
  absent: packages.value.routing ? tr('原 ID 暂未查到接入点。请核对后重新预检。') : tr('暂未查到这条线路，请核对后重新预检。'),
  conflict: packages.value.routing ? tr('原 ID 已被其他配置占用，请核对接入点或更换 ID。') : tr('线路配置不一致，请在路由治理中核对。'),
  editor: tr('无法加载选项'),
})[failure.value])
</script>

<template>
  <div v-show="!editing" class="quick-connect" :aria-busy="!!reading">
    <ElAlert v-if="!canManage" type="warning" :closable="false" show-icon>{{ tr('请联系{0}管理员。', tr('模型与路由')) }}</ElAlert>
    <div v-else-if="!provider" class="connect-form step-reveal">
      <div class="row">
        <div class="search-field">
          <ElInput v-model="query" type="search" clearable :placeholder="tr('搜索 ID 或名称')"
            :aria-label="tr('选择供应商')" autocomplete="off" maxlength="256" @input="filterProviders">
            <template #prefix><Search :size="15" aria-hidden="true" /></template>
          </ElInput>
        </div>
        <ElButton native-type="button" class="btn" @click="createChoice('providers')">
          <Plus :size="15" />{{ tr('新增供应商') }}
        </ElButton>
      </div>
      <div class="provider-grid" :inert="reading === 'providers' || !!failure">
        <div v-for="row in providers" :key="row.id" class="provider-group">
          <button type="button" class="provider-option" @click="selectProvider(row.id)">
            <strong>{{ locale === 'en' && row.localized?.name || row.name || row.id }}</strong>
            <span v-if="packages.routing" class="mono">{{ row.id }}</span>
          </button>
          <ElButton v-if="!row.providerAuth?.azure && formatCredentialSummary(row).mode !== 'none'" native-type="button" text circle
            :aria-label="tr('获取 {0} 的模型清单', row.id)" @click="selectProvider(row.id, {}, true)">
            <Compass :size="16" />
          </ElButton>
        </div>
      </div>
      <p v-if="!providers.length && !reading && !failure" class="hint">{{ tr('没有匹配项') }}</p>
      <div v-if="providerTotal > pageSize" class="row pages">
        <ElButton native-type="button" class="btn btn-sm" :disabled="providerPage === 1 || !!reading" @click="searchProviders(providerPage - 1)">{{ tr('上一页') }}</ElButton>
        <span>{{ providerPage }} / {{ Math.ceil(providerTotal / pageSize) }}</span>
        <ElButton native-type="button" class="btn btn-sm" :disabled="providerPage * pageSize >= providerTotal || !!reading" @click="searchProviders(providerPage + 1)">{{ tr('下一页') }}</ElButton>
      </div>
    </div>

    <div v-else class="connect-form step-reveal" :inert="!!leaving">
      <div class="row provider-heading">
        <div>
          <strong>{{ providerName }}</strong>
          <p v-if="azure && upstream && !deploymentError" class="hint">{{ azureSummary(destination, upstream, protocols, azure.identity || credential.badgeLabel) }}</p>
          <p v-else class="hint">{{ destination }} · {{ credential.badgeLabel }}</p>
        </div>
        <a class="btn btn-sm" :href="routeHash('catalog', { tab: 'providers', model: provider.id })" target="_blank" rel="opener">
          {{ tr('管理供应商') }}<ArrowUpRight :size="14" />
        </a>
      </div>
      <div v-if="needsKey && !override" class="field">
        <label for="quick-key">{{ tr('供应商托管 API Key') }}</label>
        <div class="key-input-row">
          <ElInput id="quick-key" ref="keyInput" v-model="keyDraft" class="mono" type="password" show-password autocomplete="new-password" spellcheck="false"
            :disabled="locked" @input="val => (keyFilled = !!val)" />
          <ElButton type="primary" native-type="button" :disabled="blocked || !maySave" @click="saveKey()">
            {{ tr('保存凭据') }}
          </ElButton>
        </div>
        <ElDisclosure v-if="inherited.length" class="hint" :title="tr('保存后，{0} 个继承凭据的接入点将优先使用这把 Key。', inherited.length)">
          <span class="mono">{{ inherited.map(row => packages.routing ? row.id : row.upstreamModel || row.modelId).join(' · ') }}</span>
        </ElDisclosure>
      </div>
      <p v-else-if="override" class="hint">{{ tr('此接入点使用独立凭据，供应商凭据保持不变。') }}</p>
      <p v-if="notice === 'saved'" role="status" class="hint">{{ tr('供应商凭据已保存。') }}</p>
      <p v-if="notice === 'found'" role="status" class="hint">{{ packages.routing ? tr('原 ID 下已查到相同的线路配置，请核对后继续。') : tr('已查到相同的线路配置，请核对后继续。') }}</p>

      <div class="row models-heading">
        <strong>{{ tr('选择一个对话模型') }}</strong>
        <ElButton v-if="!azure" size="small" native-type="button" :disabled="locked || !!reading || (needsKey && !override && keyFilled && !maySave)" :aria-busy="reading === 'discovery'" @click="discoverWithKey">
          <RefreshCw v-if="reading === 'discovery'" :size="14" /><Compass v-else :size="14" /><span>{{ tr('发现模型') }}</span>
        </ElButton>
      </div>
      <p v-if="azure" class="hint">{{ tr('Azure 请直接填写部署名或选择已接入的部署。') }}</p>
      <p v-else class="hint">{{ keyFilled ? tr('点击「保存凭据」保存密钥，或直接点「发现模型」自动保存并获取清单。') : tr('发现模型只获取清单，不发起推理。也可直接手填。') }}</p>
      <div v-if="choices.length > 12" class="search-field model-filter">
        <ElInput v-model="modelFilter" type="search" clearable maxlength="256" autocomplete="off"
          :placeholder="tr('筛选上游型号或接入点')" :aria-label="tr('筛选上游型号或接入点')">
          <template #prefix><Search :size="15" aria-hidden="true" /></template>
        </ElInput>
      </div>
      <div v-if="choices.length" class="chip-grid quick-options">
        <button v-for="choice in filteredModels.slice(0, 24)" :key="choice.id" class="chip-toggle model-chip" type="button"
          :disabled="locked" :class="{ active: choice.id === upstream }" :aria-pressed="choice.id === upstream"
          @click="pickUpstream(choice)">
          <span class="mono">{{ choice.id }}</span>
          <span v-if="choice.lines.length" class="line-count">
            {{ packages.routing && choice.lines.length === 1 ? tr('复用 {0}', choice.lines[0].id) : tr('{0} 条线路', choice.lines.length) }}
          </span>
          <ElTag v-else type="success" effect="light" size="small" class="new-label">{{ tr('NEW') }}</ElTag>
        </button>
        <p v-if="filteredModels.length > 24" class="hint">{{ tr('共 {0} 项，显示前 24 项。可继续筛选。', filteredModels.length) }}</p>
        <p v-else-if="!filteredModels.length" class="hint">{{ tr('没有匹配的上游型号。可更改筛选或手填型号。') }}</p>
      </div>
      <div class="form-grid">
        <div class="field">
          <label for="quick-upstream">{{ azure ? tr('Azure 部署名') : packages.routing ? tr('上游型号或推理接入点 ID') : tr('上游型号') }}</label>
          <ElInput id="quick-upstream" class="mono" :model-value="upstream" :disabled="locked" autocomplete="off" maxlength="256"
            @update:model-value="typeUpstream" @keydown.enter.prevent="!pinned && matchModel(upstream)" />
        </div>
        <div v-if="!deploymentError && (safeId(upstream) || model)" class="field">
          <div class="row model-label">
            <label>{{ tr('模型型号') }}</label>
            <ElButton v-if="model" class="btn btn-sm btn-ghost" native-type="button" :disabled="locked" @click="clearModel">{{ tr('清除选择') }}</ElButton>
          </div>
          <CatalogPicker :model-value="model?.id || ''" :items="model ? [model] : []" :label="tr('模型型号')" :load-page="findModels"
            :disabled="locked || !!reading || !safeId(upstream)" create-kind="models" @update:model-value="matchModel(upstream, $event)" @create="createChoice" />
        </div>
      </div>
      <p v-if="editorWarning" class="hint" role="status">{{ editorWarning }}</p>
      <p v-if="deploymentError" class="hint" role="alert">{{ deploymentError }}</p>
      <div v-else-if="safeId(upstream) && !model && !reading" class="hint">
        {{ candidates.length > 1 ? tr('匹配到多个型号，请手选。') : tr('未匹配到对话型号，请选择或新增。') }}
        <div v-if="candidates.length > 1" class="chip-grid">
          <button v-for="id in candidates" :key="id" type="button" class="chip-toggle mono" :disabled="locked" @click="matchModel(upstream, id)">{{ id }}</button>
        </div>
      </div>
      <template v-if="model && safeId(upstream)">
        <p v-if="needsRouteChoice" class="hint" role="status">{{ tr('同一型号有多条相似线路，请在扩展能力中打开「多上游主备与路由治理」后选择。') }}</p>
        <div v-if="packages.routing && matching.length > 1 && !addingEndpoint" class="field">
          <label for="quick-route">{{ tr('多条线路匹配，请选择接入点。') }}</label>
          <ElSelect
            id="quick-route"
            class="mono"
            :model-value="endpointId"
            :disabled="locked || !!reading"
            :placeholder="tr('未选择')"
            :aria-label="tr('多条线路匹配，请选择接入点。')"
            :teleported="false"
            popper-class="zw-select-popper"
            @update:model-value="selectRoute($event)"
          >
            <ElOption v-for="ep in matching" :key="ep.id" :value="ep.id" :label="ep.id" />
          </ElSelect>
        </div>
        <div v-if="creating || selected" class="field">
          <div class="row model-label">
            <label id="quick-protocol">{{ tr('原生协议') }}</label>
            <ElButton v-if="matching.length && packages.routing" native-type="button" class="btn btn-ghost btn-sm" :disabled="locked || !!reading"
              @click="addingEndpoint ? chooseRoute() : newEndpoint()">
              {{ addingEndpoint ? tr('复用已有接入点') : tr('另建接入点') }}
            </ElButton>
          </div>
          <div class="chip-grid protocols" role="group" aria-labelledby="quick-protocol">
            <template v-if="selected">
              <span v-for="api in selected.protocols" :key="api" class="chip-toggle fixed-protocol mono" role="checkbox" aria-checked="true" aria-readonly="true">
                <Check :size="13" aria-hidden="true" />{{ api }}
              </span>
            </template>
            <template v-else>
              <button v-for="api in options" :key="api" type="button" class="chip-toggle mono" :disabled="locked || !!reading"
                :class="{ active: protocols.includes(api) }" :aria-pressed="protocols.includes(api)" @click="toggleProtocol(api)">
                <Check v-if="protocols.includes(api)" :size="13" aria-hidden="true" />{{ api }}
              </button>
            </template>
          </div>
          <p v-if="creating && !protocols.length" role="alert" class="hint">{{ tr('请至少选择一个原生协议。') }}</p>
        </div>
        <p v-if="creating && containsModelSecret(newId)" role="alert" class="hint">{{ tr('请勿输入完整 API Key。') }}</p>
        <p v-else-if="creating && !validNewId" role="alert" class="hint">{{ tr('请检查上游型号名称后再继续。') }}</p>
        <p v-else-if="creating && idInUse" role="alert" class="hint">{{ packages.routing ? tr('此 ID 已存在，请返回选择已有项或更换 ID。') : tr('线路配置不一致，请在路由治理中核对。') }}</p>
        <div v-if="aliases.length > 1" class="field">
          <label for="quick-name">{{ tr('调用名') }}</label>
          <ElSelect
            id="quick-name"
            v-model="publicName"
            class="mono"
            :disabled="locked || !!reading"
            :placeholder="tr('未选择')"
            :aria-label="tr('调用名')"
            :teleported="false"
            popper-class="zw-select-popper"
          >
            <ElOption v-for="name in aliases" :key="name" :value="name" :label="name" />
          </ElSelect>
        </div>
        <div v-if="selected || (creating && validNewId && !idInUse)" class="sub-box summary">
          <div v-if="selected" class="row reuse-line">
            <strong>{{ packages.routing ? tr('复用接入点 {0}', selected.id) : tr('复用已有接入点') }}</strong>
            <a class="btn btn-sm" :href="routeHash('catalog', { tab: 'endpoints', endpointId: selected.id })" target="_blank" rel="opener">
              {{ tr('管理接入点') }}<ArrowUpRight :size="14" />
            </a>
          </div>
          <strong v-else>{{ tr('将新增上游线路') }}</strong>
          <p v-if="selected && !selected.enabled" class="hint">{{ tr('接入点已停用，请在「模型与渠道」核对后启用。') }}</p>
          <p v-else-if="selected && maySave" class="hint">{{ tr('保存后将用新凭据校验接入点。') }}</p>
          <div v-else-if="checking || selected?.validationStatus === 'failed'" class="row hint">
            {{ validation }}
            <ElButton native-type="button" class="btn btn-sm" :aria-busy="reading === 'provider'" :disabled="locked || !!reading" @click="refresh()">
              <RefreshCw :size="14" />{{ tr('重新检查') }}
            </ElButton>
          </div>
          <ElDisclosure v-if="selected" :key="selected.id" class="hint" :title="tr('接入点详情')">
            <dl class="endpoint-data">
              <dt>{{ tr('供应商') }}</dt><dd>{{ providerName }}<template v-if="packages.routing"> · {{ provider.id }}</template></dd>
              <dt>{{ tr('上游型号') }}</dt><dd class="mono">{{ upstream }}</dd>
              <dt>{{ tr('原生协议') }}</dt><dd>{{ selected.protocols.join(' · ') }}</dd>
              <dt>{{ tr('凭据方式') }}</dt><dd>{{ override ? formatCredentialSummary(selected, true).badgeLabel : (needsKey ? tr('沿用供应商凭据') : tr('沿用已保存的供应商凭据。')) }}</dd>
              <dt>{{ tr('状态') }}</dt><dd>{{ selected.enabled ? tr('已启用') : tr('已停用') }} · {{ maySave ? tr('尚未校验') : validation }}</dd>
            </dl>
          </ElDisclosure>
          <div v-if="publicModel">{{ tr('对外调用名') }} <strong class="mono">{{ publicModel }}</strong></div>
          <div v-else-if="!published.length">{{ tr('下一步设置用户调用时填写的模型名。') }}</div>
          <ElDisclosure v-if="packages.routing && selectedRoutes.length" class="hint" :open="!!preview" :title="tr('故障切换顺序（主 → 备）')">
            <div v-for="(route, index) in selectedRoutes" :key="index" class="route-preview">
              <div class="row">
                <span>{{ tr('对外调用名') }}</span><strong class="mono">{{ route.name }}</strong>
                <ElTag v-if="!route.active" type="info" effect="light" size="small">{{ tr('已下架') }}</ElTag>
                <span>{{ route.protocols.join(' · ') }}</span>
              </div>
              <ol class="row">
                <li v-for="(id, position) in route.order" :key="id" class="row">
                  <ArrowRight v-if="position" :size="13" aria-hidden="true" />
                  <span class="route-id mono" :class="{current: id === selected?.id}">
                    {{ id }} <strong v-if="id === selected?.id">({{ tr('当前') }})</strong>
                  </span>
                </li>
              </ol>
            </div>
          </ElDisclosure>
          <span v-if="preview" class="hint">{{ tr('检查通过，确认后将创建该线路并进入下一步上架与设价。') }}</span>
        </div>
      </template>
      <p v-if="!validRevision" class="hint">{{ tr('未取得配置版本，无法安全保存。请刷新或检查服务版本。') }}</p>
    </div>
    <ElAlert v-if="errorText" type="warning" :closable="false" show-icon>
      <div class="alert-row">
        <div>{{ errorText }} {{ detail }}</div>
        <ElButton v-if="!provider && failure !== 'sensitive'" native-type="button" class="btn btn-sm" @click="searchProviders()">{{ tr('重试') }}</ElButton>
        <ElButton v-else-if="failure === 'discovery' && !keyFilled" native-type="button" class="btn btn-sm" :disabled="locked"
          @click="discover"><RefreshCw :size="14" />{{ tr('重试') }}</ElButton>
        <ElButton v-else-if="provider && ['provider','models','changed'].includes(failure)" native-type="button" class="btn btn-sm"
          :aria-busy="reading === 'provider'" :disabled="locked" @click="refresh()"><RefreshCw :size="14" />{{ tr('重新检查') }}</ElButton>
      </div>
    </ElAlert>
    <div class="row actions">
      <template v-if="leaving">
        <span class="discard-hint">{{ tr('离开后会丢弃本次未保存的接入信息。') }}</span>
        <ElButton ref="stayButton" native-type="button" class="btn" @click="leaving = ''">{{ tr('继续编辑') }}</ElButton>
        <ElButton native-type="button" class="btn btn-danger" @click="discard">{{ tr('放弃并离开') }}</ElButton>
      </template>
      <template v-else>
        <ElButton native-type="button" class="btn" :disabled="busy" @click="cancel">{{ tr('取消') }}</ElButton>
        <span v-if="reading" class="loading-note hint" role="status">{{ tr('加载中…') }}</span>
        <template v-if="canManage && provider">
          <ElButton v-if="pending" native-type="button" class="btn btn-primary" :disabled="busy" @click="run('verify', reconcile, true)">{{ packages.routing ? tr('按原 ID 查询') : tr('查询保存结果') }}</ElButton>
          <template v-else-if="preview">
            <ElButton native-type="button" class="btn" :disabled="busy" @click="preview = null">{{ tr('返回修改') }}</ElButton>
            <ElButton native-type="button" class="btn btn-primary" :disabled="busy" @click="submit(false)">{{ tr('确认创建并继续') }}</ElButton>
          </template>
          <ElButton v-else-if="needsKey && !override" native-type="button" class="btn btn-primary" :disabled="blocked || !maySave" @click="saveKey">
            {{ reuse ? tr('保存凭据并继续') : tr('保存凭据') }}
          </ElButton>
          <ElButton v-else-if="!creating" type="primary" native-type="button" :disabled="blocked || !reuse" @click="proceed">{{ tr('下一步') }}</ElButton>
          <ElButton v-else type="primary" native-type="button" :disabled="blocked || !mayImport" @click="createAndContinue">{{ tr('下一步') }}</ElButton>
        </template>
      </template>
    </div>
  </div>
  <CatalogEditor v-if="canManage" :visible="editing" ref="editor" :data="editorChoices" :load-all="() => true"
    :return-label="tr('快速接入')" @open="showEditor(true)" @close="showEditor(false)"
    @busy="emit('busy', $event)" @toast="editorNotice" />
</template>

<style scoped src="./catalog.css"></style>
<style scoped>
.quick-connect, .connect-form { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-4); overflow-wrap: anywhere; }
.quick-connect { min-height: 100%; grid-template-rows: minmax(min-content, 1fr); }
.connect-form { align-content: start; }
.row { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-3); }
.search-field { flex: 1 1 210px; min-width: 0; }
.provider-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 220px), 1fr)); gap: var(--space-3); }
.provider-group { display: flex; align-items: center; border: 1px solid var(--border); border-radius: var(--radius-md); padding-right: var(--space-2); }
.provider-group:focus-within, .provider-group:hover { border-color: var(--accent); background: var(--accent-soft); }
.provider-option {
  display: grid;
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
  gap: var(--space-1);
  text-align: left;
  font: inherit;
  font-size: var(--font-size-13);
  color: var(--text);
  padding: var(--space-4);
  border: 0;
  border-radius: var(--radius-md);
  background: transparent;
  cursor: pointer;
}
.provider-option span, .hint { font-size: var(--font-size-12); line-height: 1.5; color: var(--text-secondary); margin: 0; }
.provider-heading, .models-heading, .model-label, .reuse-line { justify-content: space-between; }
.key-input-row { display: flex; align-items: center; gap: var(--space-3); flex: 1 1 0; min-width: 0; }
.key-input-row .el-input { flex: 1 1 auto; min-width: 0; }
.models-heading { border-top: 1px solid var(--border-subtle); padding-top: var(--space-4); }
.quick-options { gap: var(--space-3); }
.quick-options .hint { width: 100%; }
.chip-toggle { overflow-wrap: anywhere; min-width: 0; max-width: 100%; }
.model-chip { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-1) var(--space-3); position: relative; padding: var(--space-3) var(--space-4); text-align: start; border-radius: var(--radius-lg); }
.model-chip:has(.new-label) { padding-right: var(--space-7); }
.model-chip .new-label {
  position: absolute;
  right: 2px;
  top: -6px;
  height: auto;
  padding: var(--space-1) var(--space-2);
  border: 1.5px solid var(--surface);
  border-radius: var(--radius-full);
  background: var(--ok);
  color: var(--surface);
  font: var(--weight-semibold) var(--font-size-12)/1 var(--font-sans);
  box-shadow: var(--shadow-segment);
}
.line-count { font-size: var(--font-size-12); }
.model-chip:not(.active) .line-count { color: var(--accent-soft-text); }
.model-label .btn { height: auto; min-height: 0; padding-block: 0; font-size: var(--font-size-12); color: var(--accent-soft-text); }
.quick-connect .form-grid label, .model-label { display: flex; align-items: center; min-height: 28px; line-height: 20px; }
.quick-connect .field { min-width: 0; }
.quick-connect a { text-decoration: none; }
.protocols .chip-toggle { display: inline-flex; align-items: center; gap: var(--space-2); }
.fixed-protocol, .current { color: var(--accent-soft-text); border-color: var(--accent-soft); background: var(--accent-soft); cursor: default; }
.summary { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); font-size: var(--font-size-13); }
.endpoint-data { display: grid; grid-template-columns: auto 1fr; gap: var(--space-2) var(--space-5); margin: var(--space-3) var(--space-4) 0; }
.endpoint-data dd { margin: 0; color: var(--text); }
.route-preview { padding: var(--space-3) 0 0; }
.route-preview ol { list-style: none; margin: var(--space-2) 0; padding: 0; }
.route-preview li { min-width: 0; flex-wrap: nowrap; }
.route-preview svg { flex-shrink: 0; }
.route-id { padding: var(--space-2) var(--space-3); border: 1px solid var(--border-subtle); border-radius: var(--radius-sm); }
.route-id:not(.current) { background: var(--surface); }
.route-id strong { white-space: nowrap; }
.actions { justify-content: flex-end; border-top: 1px solid var(--border-subtle); padding-top: var(--space-4); }
.actions .btn:first-child:not(:last-child), .discard-hint { margin-right: auto; }
.discard-hint { font-size: var(--font-size-13); }
.pages { justify-content: center; }
.alert-row { display: flex; flex-wrap: wrap; gap: var(--space-3); align-items: center; }
@media (pointer: coarse) {
  .chip-toggle:not(.fixed-protocol), .model-label .btn, .quick-connect .form-grid label { min-height: 40px; }
}
</style>
