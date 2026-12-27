import { tr } from '../i18n/index.js'

export const quoteModes = {
  get NONE() { return tr('隐藏报价') },
  get FIXED_LIST() { return tr('统一价目卡') },
  get CONTRACT_NET() { return tr('合同净价') },
  get ENDPOINT_LIST() { return tr('跟随渠道报价') },
}

// Keep decimal input as text all the way to Control, including zero and trailing digits.
function validDecimal(s) {
  let i = s[0] === '-' || s[0] === '+' ? 1 : 0
  let sawDigit = false
  let sawDot = false
  for (; i < s.length; i++) {
    const c = s.charCodeAt(i)
    if (c >= 48 && c <= 57) { sawDigit = true; continue }
    if (c === 46 && !sawDot) { sawDot = true; continue }
    return false
  }
  return sawDigit
}

export function requiredDecString(raw, fieldLabel) {
  const s = String(raw ?? '').trim()
  if (!validDecimal(s)) throw new Error(tr('{0} 必须是合法十进制数值字符串', fieldLabel))
  return s
}

function optionalRate(raw, fieldLabel) {
  const s = String(raw ?? '').trim()
  return s ? requiredDecString(s, fieldLabel) : null
}

export function cardVersion(form, effectiveAt = null) {
  const native = {}
  for (const item of form.nativeRows || []) {
    const key = item.key.trim()
    const value = String(item.value ?? '').trim()
    if (key && value) native[key] = requiredDecString(value, tr('原生费率 {0}', key))
  }
  return {
    effectiveAt,
    currency: form.currency.trim().toUpperCase(),
    multiplier: requiredDecString(form.multiplier, tr('价目倍率')),
    rates: {
      cacheHit: optionalRate(form.cacheHit, tr('缓存命中单价')),
      cacheMiss: optionalRate(form.cacheMiss, tr('未命中单价')),
      cacheWrite: optionalRate(form.cacheWrite, tr('缓存写入 5m 单价')),
      cacheWrite1h: optionalRate(form.cacheWrite1h, tr('缓存写入 1h 单价')),
      output: optionalRate(form.output, tr('输出生成单价')),
      native,
    },
  }
}

// Prepaid text requests need all three rates. A sentinel, empty rate or malformed
// response cannot be treated as a free call, even when the multiplier is zero.
export function hasTextRates(card) {
  const rates = card?.rates ?? card
  return [card?.multiplier, rates?.cacheHit, rates?.cacheMiss, rates?.output].every(value =>
    typeof value === 'string' && !value.startsWith('-') && validDecimal(value))
}
