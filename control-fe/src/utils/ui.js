export * from '../../../common-fe/src/utils/ui.js'

// Settlement and billing UI only expose CNY and USD.
export const CURRENCY_CODES = ['CNY', 'USD']
export const CURRENCY_OPTIONS = [
  { label: 'CNY (¥)', value: 'CNY' },
  { label: 'USD ($)', value: 'USD' },
]

export function currencyFilterOptions(allLabel) {
  return [{ label: allLabel, value: '' }, ...CURRENCY_OPTIONS]
}
