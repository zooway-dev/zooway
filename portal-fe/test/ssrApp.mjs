import { createSSRApp as createVueApp } from 'vue'
import { ID_INJECTION_KEY, ZINDEX_INJECTION_KEY } from 'element-plus'

// Each SSR render owns its Element Plus counters, including nested selects and poppers.
export function createSSRApp(component, props) {
  const app = createVueApp(component, props)
  app.provide(ID_INJECTION_KEY, { prefix: 1, current: 0 })
  app.provide(ZINDEX_INJECTION_KEY, { current: 0 })
  return app
}
