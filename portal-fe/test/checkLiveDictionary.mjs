import { checkLiveDictionary } from '../../tests/checkLiveDictionary.mjs'
import { english, demoEnglish } from '../src/i18n/messages.js'

// VendorLogo also recognizes the operator's Chinese vendor name in live mode.
checkLiveDictionary(english, demoEnglish, { vendorName: '阿里巴巴' })
