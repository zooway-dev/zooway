import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'
import { resolveDemoModeEnabled } from './src/utils/format.js'

const target = process.env.CONTROL_FE_GATEWAY_URL || 'http://127.0.0.1:8080'
const proxy = {
  '/admin/v1/api/': target,
  '/portal/v1/api/settings/site': target,
}

export default defineConfig(({ command, mode }) => {
  const env = loadEnv(mode, process.cwd(), 'VITE_ENABLE_DEMO_MODE')
  const isProd = command === 'build' || mode === 'production'
  const demo = resolveDemoModeEnabled({ ...env, PROD: isProd, DEV: !isProd })
  if (mode === 'pages' && !demo) throw new Error('Pages requires VITE_ENABLE_DEMO_MODE=true')
  return {
    define: { __DEMO_BUILD__: demo, __STATIC_DEMO__: mode === 'pages' },
    plugins: [vue()],
    resolve: { dedupe: ['vue', 'lucide-vue-next', 'element-plus'] },
    // Coalesce shared icons and Element Plus primitives without oversized chunks.
    build: {
      rolldownOptions: {
        output: {
          codeSplitting: {
            groups: [
              { name: 'translations', test: '/i18n/en/' },
              { name: 'icons', test: 'lucide-vue-next', minShareCount: 2 },
              { name: 'element-plus', test: 'element-plus', minShareCount: 2 },
            ],
          },
        },
      },
    },
    server: { port: 5174, proxy, watch: { usePolling: true, interval: 500 } },
    preview: { port: 4174, proxy },
  }
})
