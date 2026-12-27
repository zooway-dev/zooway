import { computed, ref, shallowRef, watch } from 'vue'
import { portalApi } from '../api/client.js'
import { tr } from '../i18n/index.js'
import { authorizedModels, protocolOrder } from './clientSetup.js'

export const guardrailDefaults = {
  expireLocal: '',
  budgetPeriod: 'monthly',
  budgetCurrency: 'CNY',
  budgetLimit: '',
  rpmLimit: '',
  tpmLimit: '',
  allowedIpsText: '',
  restrictModels: false,
}

// An internal department has no monetary budget. Omit all three fields even
// when a form still holds a previous team's draft. Rate limits stay independent.
export function budgetFields(team, form, editing = false) {
  if (team.internalUse) return {}
  const fields = { budgetCurrency: form.budgetCurrency, budgetPeriod: form.budgetPeriod }
  const limit = String(form.budgetLimit ?? '').trim()
  if (limit || editing) fields.budgetLimit = limit || '-1'
  return fields
}

// Control treats an empty allowlist as unrestricted. Never trim or drop selected names on submit.
export function modelRestrictionError(input, grantedNames) {
  if (!input.restrictModels) return ''
  if (!input.allowedModels.length) return tr('请至少选择一个模型。')
  if (input.allowedModels.length > 1024) return tr('每把 API Key 最多可选 1,024 个模型。')
  if (input.allowedModels.some(name => !grantedNames.has(name))) return tr('请移除已不在团队授权范围内的模型。')
  return ''
}

export function parseIpListScan(text) {
  const s = String(text || '')
  const out = []
  let cur = ''
  for (let i = 0; i < s.length; i++) {
    const ch = s[i]
    if (ch === ',' || ch === '\n' || ch === '\r' || ch === ' ' || ch === '\t') {
      if (cur) { out.push(cur); cur = '' }
    } else {
      cur += ch
    }
  }
  if (cur) out.push(cur)
  return Array.from(new Set(out))
}


// Check the exact publication. Media and Batch are not present in the chat-only catalog.
export function useKeyTarget(team, target) {
  const targetLoading = ref(false)
  const checkedModel = shallowRef(null)
  const targetError = computed(() => {
    const { publicModel, protocol } = target.value || {}
    return !!publicModel && !targetLoading.value && (checkedModel.value?.name !== publicModel ||
      (!!protocol && !checkedModel.value.protocols.includes(protocol)))
  })
  const needsConversion = computed(() => !!checkedModel.value?.converted?.includes(target.value?.protocol))
  let revision = 0

  async function checkTarget() {
    const ticket = ++revision
    const { publicModel, protocol } = target.value || {}
    checkedModel.value = null
    targetLoading.value = !!publicModel && !!team().models?.includes(publicModel)
    if (!targetLoading.value) return
    try {
      if (protocolOrder.includes(protocol)) {
        const [model] = await authorizedModels(portalApi, team(), [publicModel], () => ticket === revision)
        if (ticket === revision) checkedModel.value = model
      } else {
        const item = await portalApi.getModelDetail(publicModel, team().id)
        if (ticket === revision && item?.publicModel === publicModel && item.protocols?.length) {
          checkedModel.value = { name: item.publicModel, protocols: item.protocols }
        }
      }
    } catch {
      // The button stays disabled until this publication can be verified.
    } finally {
      if (ticket === revision) targetLoading.value = false
    }
  }

  watch([() => target.value?.publicModel, () => target.value?.protocol, () => team().id,
    () => team().models, () => team().allowProtocolConversion], (_, __, onCleanup) => {
    onCleanup(() => { revision++ })
    checkTarget()
  }, { immediate: true, flush: 'sync' })
  return { checkedModel, targetLoading, targetError, needsConversion, checkTarget }
}
