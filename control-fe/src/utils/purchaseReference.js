import { tr } from '../i18n/index.js'

// Per million tokens, checked 2026-12-26. Sources and rate tiers: docs/control-billing.md.
// Exact base model IDs only. Never infer a rate from the public name or the upstream alias.
const peak = () => tr('高峰时段参考价（保存后按固定单价计算）')
const standard = () => tr('标准推理参考价')
const prices = new Map([
  ['deepseek-flash', { basis: peak, currency: 'CNY', cacheMiss: '2', cacheHit: '0.04', output: '8' }],
  ['deepseek-v4-pro', { basis: peak, currency: 'CNY', cacheMiss: '9.0', cacheHit: '0.30', output: '27.0' }],
  ['kimi-k3.1-pro', { basis: standard, currency: 'CNY', cacheMiss: '13.00', cacheHit: '1.30', output: '68.00',
    cacheWrite: '13.00', cacheWrite1h: '26.00' }],
  ['kimi-k3', { basis: standard, currency: 'CNY', cacheMiss: '20.00', cacheHit: '2.00', output: '100.00',
    cacheWrite: '20.00', cacheWrite1h: '40.00' }],
  ['qwen4-max', { basis: () => tr('北京地域参考价'), currency: 'CNY', cacheMiss: '10', cacheHit: '0.5', output: '30' }],
  ['gemini-2.5-pro', { basis: () => tr('输入不超过 20 万 Token 的参考价（保存后按固定单价计算）'),
    currency: 'USD', cacheMiss: '1.25', cacheHit: '0.125', output: '10.00' }],
])

export const referenceRates = ['cacheMiss', 'cacheHit', 'output']

export function purchaseReference(modelId, shared) {
  if (shared?.currency) return { ...shared, basis: () => tr('型号参考采购价') }
  return prices.get(modelId) || null
}

// Keep cents and sub-cent rates as text through editing, submission and demo storage.
export function mergePurchaseReference(previous, patch) {
  const invalid = () => { throw new Error(tr('参考采购价请使用 CNY 或 USD，单价为非负十进制数，整数最多 24 位，小数最多 18 位。')) }
  if (!patch || typeof patch !== 'object' || Array.isArray(patch)) invalid()
  const current = { currency: 'CNY', ...previous }
  for (const [field, value] of Object.entries(patch)) {
    if (field !== 'currency' && !referenceRates.includes(field)) invalid()
    if (value == null) continue
    if (typeof value !== 'string') invalid()
    if (field === 'currency') {
      if (value !== 'USD' && value !== 'CNY') invalid()
    } else if (value) {
      const [whole, fraction = ''] = value.split('.')
      if (!whole || whole.length > 24 || fraction.length > 18 || value.endsWith('.') ||
          value.indexOf('.') !== value.lastIndexOf('.') || [...whole, ...fraction].some(c => c < '0' || c > '9')) invalid()
    }
    current[field] = value
  }
  return referenceRates.some(key => current[key]) ? current : null
}
