import { checkLiveDictionary } from '../../tests/checkLiveDictionary.mjs'
import demoOnly from '../src/i18n/en/demoOnly.js'

globalThis.__DEMO_BUILD__ = false
const { english } = await import('../src/i18n/en.js')
checkLiveDictionary(english, demoOnly)
