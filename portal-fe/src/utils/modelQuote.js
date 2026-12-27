import { tr } from '../i18n/index.js'
import { compareDecimalStrings, formatDecimalMoney, formatNativeMetric, formatNativeUnit, isExactZero, isUnknownSentinel } from './format.js'

const textRateLabels = [
  { key: 'cacheHit', get label() { return tr('缓存命中输入') } },
  { key: 'cacheMiss', get label() { return tr('未命中输入') } },
  { key: 'cacheWrite', get label() { return tr('缓存写入 (5m)') } },
  { key: 'cacheWrite1h', get label() { return tr('缓存写入 (1h)') } },
  { key: 'output', get label() { return tr('输出生成') } },
]

function unitPrice(raw, currency) {
  if (raw == null || raw === '' || typeof raw === 'object' || isUnknownSentinel(raw)) return null
  // 演示目录中的媒体单价已带计量单位。
  if (String(raw).includes('/')) return String(raw)
  return isExactZero(raw) ? tr('免费') : formatDecimalMoney(raw, currency)
}

function rateBounds(rates, key, native) {
  if (!rates) return []
  const read = row => native ? row?.native?.[key] : row?.[key]
  // 渠道报价的上下界各是一张完整价卡。固定价、合同价和游客聚合价直接是单张价卡。
  const flat = read(rates)
  return [read(rates.min) ?? flat?.min ?? flat, read(rates.max) ?? flat?.max]
}

function rateValue([lower, upper], currency, guestMode, suffix) {
  const lo = unitPrice(lower, currency)
  const hi = unitPrice(upper, currency)
  if (!lo && !hi) return null
  const withUnit = value => suffix && !value.includes('/') ? `${value} ${suffix}` : value
  if (lo && hi && compareDecimalStrings(lower, upper) !== 0) {
    const summary = lo === tr('免费') ? tr('免费起') : tr('{0} 起', [withUnit(lo)])
    return { summary, detail: tr('{0}（最高 {1}）', [summary, withUnit(hi)]) }
  }
  let summary = withUnit(lo || hi)
  if (guestMode === 'MIN' && summary !== tr('免费')) summary += tr(' 起')
  if (guestMode === 'AVG') summary = tr('平均 {0}', [summary])
  if (guestMode === 'MAX') summary = tr('最高 {0}', [summary])
  return { summary, detail: summary }
}

function priceTable(entry, nativeUnits, guestMode) {
  const tokenUnit = tr('每百万 Token')
  const currency = entry.currency || 'CNY'
  const rates = entry.payableRates || entry.rates
  const row = (key, label, native = false) => {
    const unit = native ? formatNativeUnit(nativeUnits?.[key]) : ''
    const suffix = unit ? `/ ${unit}` : ''
    const bounds = rateBounds(rates, key, native)
    const payable = rateValue(bounds, currency, guestMode, suffix)
    return {
      key, label, unit: native ? suffix : tokenUnit,
      list: rateValue(rateBounds(entry.listRates, key, native), currency, '', suffix)?.detail,
      payable: payable?.detail,
      summary: payable?.summary,
      paid: bounds.some(value => compareDecimalStrings(value, '0') > 0),
    }
  }
  const text = textRateLabels.map(({ key, label }) => row(key, label)).filter(r => r.payable)
  const keys = new Set([...Object.keys((rates?.min || rates)?.native || {}), ...Object.keys(rates?.max?.native || {})])
  const native = Array.from(keys, key => row(key, formatNativeMetric(key), true)).filter(r => r.payable)
  const labels = { cacheMiss: tr('输入'), cacheHit: tr('缓存命中'), output: tr('输出') }
  const main = Object.keys(labels).map(key => text.find(r => r.key === key)).filter(Boolean)
  // 成本加价会把缺失的文本费项补零。纯按量收费的摘要与详情都只展示原生费项。
  const paidNative = native.filter(r => r.paid)
  const useNative = !text.length || (paidNative.length > 0 && !text.some(r => r.paid))
  const summary = useNative ? (paidNative.length ? paidNative : native).slice(0, 2) : (main.length ? main : text)
  const items = summary.map(r => ({ label: labels[r.key] || r.label, val: r.summary }))
  const search = useNative ? null : native.find(r => r.key === 'searchCall')?.summary
  return { currency, text, native, items, search, useNative, unit: useNative ? tr('按量计费') : tokenUnit }
}

export function modelQuote(item, team) {
  if (!item) return null
  const raw = item?.category === 'batch' ? item.price
    : team ? item?.teamQuote || item?.price : item?.guestQuote || item?.guestPrice || item?.price
  // Internal usage has no customer price, even if a public listing also carries a price.
  if (team?.internalUse || raw?.mode === 'INTERNAL') {
    return team ? { mode: 'INTERNAL', discount: null, tables: [] } : null
  }
  if (!raw || raw.mode === 'NONE' || raw.aggregation === 'NONE') return null
  const mode = raw.mode || raw.aggregation || ''
  const prices = Array.isArray(raw.prices) ? raw.prices : [raw]
  const tables = prices.map(p => priceTable(p, raw.nativeUnits, team ? '' : mode)).filter(t => t.items.length)
  const discount = raw.discount ?? raw.appliedDiscount ?? null
  return tables.length ? { mode, discount, tables } : null
}
