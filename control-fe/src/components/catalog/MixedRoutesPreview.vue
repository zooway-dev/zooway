<script setup>
import { tr } from '../../i18n/index.js'
import { ElAlert, ElTag, ElTooltip } from '../../utils/ui.js'
import { formatTokenLimit } from '../../utils/format.js'
import { useWorkspace } from '../../utils/workspace.js'

const packages = useWorkspace()
defineProps({ preview: { type: Object, required: true }, publicModel: { type: String, required: true } })

function tokenLimit(value) {
  const limit = Number(value)
  return Number.isSafeInteger(limit) && limit > 0 ? tr('{0} Token', formatTokenLimit(limit)) : tr('未知')
}
</script>

<template>
  <section class="mixed-preview" role="status">
    <strong>{{ tr('跨型号主备预览 · {0}', publicModel) }}</strong>
    <div v-for="route in preview.routes" :key="route.api" class="mixed-protocol">
      <strong class="mono">{{ route.api }}</strong>
      <span>{{ tr('共同上下文 {0}，最多输出 {1}', tokenLimit(route.specs?.contextWindow), tokenLimit(route.specs?.maxOutputTokens)) }}</span>
      <ol>
        <li v-for="row in route.candidates" :key="row.endpointId">
          <ElTooltip :content="row.endpointId" :disabled="!packages.routing">
            <span class="mono" :tabindex="packages.routing ? 0 : undefined">{{ row.providerId }} · {{ row.modelId }}</span>
          </ElTooltip>
          <ElTag v-if="row.publicQuote" type="info" effect="light" size="small">{{ tr('计入前台展示价') }}</ElTag>
        </li>
      </ol>
    </div>
    <p class="sub">{{ tr('仅普通文本可跨型号切换。工具、多模态和依赖历史状态的请求保留主型号。') }}</p>
    <ElAlert type="warning" :closable="false" show-icon>{{ tr('请求内容可能发往以上不同供货商，结果和费用可能变化。每次尝试按实际线路核算采购成本，收费团队仍按原调用名和合同结算。') }}</ElAlert>
  </section>
</template>

<style scoped>
.mixed-preview { display: grid; gap: var(--space-3); max-width: 100%; overflow-wrap: anywhere; }
.mixed-protocol { display: grid; gap: var(--space-2); }
.mixed-preview ol { margin: 0; padding-inline-start: var(--space-6); }
.mixed-preview p { margin: 0; }
</style>
