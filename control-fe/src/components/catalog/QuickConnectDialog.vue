<script setup>
import EditorDialog from '../../../../common-fe/src/components/EditorDialog.vue'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ChevronLeft, ExternalLink, X } from 'lucide-vue-next'
import { hasPerm } from '../../api/client.js'
import { locale, tr } from '../../i18n/index.js'
import { operatorGuide } from '../../utils/navigation.js'
import { ElButton } from '../../utils/ui.js'
import QuickConnect from './QuickConnect.vue'
import QuickDelivery from './QuickDelivery.vue'

const props = defineProps({ initialTarget: { type: Object, required: true }, embedded: Boolean, startDelivery: Boolean, initialSection: String })
const emit = defineEmits(['close', 'target', 'navigate', 'busy'])
const dialog = ref(null)
const heading = ref(null)
const body = ref(null)
const busy = ref(false)
const editing = ref(false)
const connect = ref(null)
const deliveryView = ref(null)
const upstream = ref({ ...props.initialTarget })
const delivery = ref(props.startDelivery && upstream.value.endpointId && upstream.value.modelId && upstream.value.protocol ? upstream.value : null)
const section = ref(props.startDelivery ? props.initialSection : '')
const stepNumber = computed(() => delivery.value ? 3 : connect.value?.canBack ? 2 : 1)
const stepTitle = computed(() => {
  if (delivery.value) return tr('上架、定价与交付')
  return connect.value?.canBack ? tr('选择模型并接入') : tr('选择或新建供应商')
})
let providerFilter
let upstreamScroll = 0

function select(target) {
  upstream.value = { ...upstream.value, ...target }
  emit('target', { ...target, providerId: upstream.value.providerId, upstreamModel: upstream.value.upstreamModel,
    teamId: hasPerm('accounts') ? target.teamId : '' })
}

function continueWith(target) {
  upstreamScroll = body.value?.scrollTop || 0
  providerFilter = connect.value.providerFilter()
  section.value = ''
  delivery.value = target
  select(target)
}

function cancel() {
  if (busy.value) return
  if (deliveryView.value) deliveryView.value.cancel()
  else if (editing.value) connect.value.closeEditor()
  else if (connect.value) connect.value.cancel()
  else emit('close')
}

function navigate(page, params) {
  if (busy.value || !hasPerm('catalog')) return
  emit('close')
  emit('navigate', page, params)
}

watch(delivery, async () => {
  await nextTick()
  if (body.value) body.value.scrollTop = 0
  heading.value?.focus()
})
watch(busy, value => emit('busy', value), { flush: 'sync' })
onMounted(() => {
  if (!props.embedded) dialog.value.showModal()
  heading.value?.focus()
})
onBeforeUnmount(() => { if (!props.embedded) dialog.value.close() })
defineExpose({ cancel })
</script>

<template>
  <component :is="embedded ? 'section' : EditorDialog" ref="dialog" class="quick-dialog"
    :class="embedded ? 'modal-inner' : 'modal modal-lg'" :aria-labelledby="editing ? undefined : 'connect-step'"
    :close-on-click-modal="embedded ? undefined : false" @cancel="cancel">
    <div class="modal-inner">
      <header v-show="!editing" class="modal-header" :class="{ 'has-back': !delivery && connect?.canBack }">
        <ElButton v-if="!delivery && connect?.canBack" native-type="button" class="btn btn-ghost btn-sm modal-back"
          :disabled="busy || connect?.backLocked" @click="connect.backToProviders()">
          <ChevronLeft :size="16" />{{ tr('供应商列表') }}
        </ElButton>
        <h3 id="connect-step" ref="heading" tabindex="-1">
          <span class="sub">{{ stepNumber }} / 3</span>
          {{ stepTitle }}
        </h3>
        <a class="btn btn-ghost btn-sm" :href="operatorGuide(locale, delivery ? 'publish-and-deliver' : 'quick-upstream')"
          target="_blank" rel="noopener noreferrer" :aria-label="tr('使用手册')">
          <span>{{ tr('使用手册') }}</span><ExternalLink :size="14" aria-hidden="true" />
        </a>
        <ElButton native-type="button" class="btn btn-ghost btn-icon" :aria-label="tr('关闭')" :disabled="busy" @click="cancel">
          <X :size="16" />
        </ElButton>
      </header>
      <div ref="body" :class="editing ? 'modal-inner' : 'modal-body'">
        <QuickConnect v-if="!delivery" ref="connect" :initial-target="upstream" :initial-filter="providerFilter" @busy="busy = $event" @editing="editing = $event"
          @loaded="body.scrollTop = upstreamScroll" @close="emit('close')" @ready="continueWith" />
        <QuickDelivery v-else ref="deliveryView" class="step-reveal" :initial-target="delivery" :initial-section="section" @busy="busy = $event"
          @target="select" @back="delivery = null" @close="emit('close')" @navigate="navigate" />
      </div>
    </div>
  </component>
</template>

<style scoped>
.quick-dialog .modal-header { gap: var(--space-3); }
.quick-dialog h3 { display: flex; align-items: baseline; gap: var(--space-3); min-width: 0; }
.quick-dialog .modal-header a { margin-left: auto; white-space: normal; text-decoration: none; }
.quick-dialog h3 span { white-space: nowrap; font-weight: var(--weight-medium); }
.quick-dialog .modal-body {
  min-height: 0;
  display: flex;
  flex-direction: column;
  scroll-padding-bottom: var(--space-9);
}
.quick-dialog :deep(:is(.quick-connect, .quick-delivery) > .actions) {
  position: sticky;
  bottom: calc(-1 * var(--space-6));
  z-index: var(--z-base);
  background: var(--surface);
  border-top: 1px solid var(--border-subtle);
  padding-block: var(--space-4);
  margin-bottom: calc(-1 * var(--space-6));
}
@media (width < 600px) {
  .quick-dialog .modal-header, .quick-dialog .modal-body { padding: var(--space-4); }
  .quick-dialog :deep(:is(.quick-connect, .quick-delivery) > .actions) {
    bottom: calc(-1 * var(--space-4));
    margin-bottom: calc(-1 * var(--space-4));
  }
  .quick-dialog .modal-header a span { display: none; }
  .quick-dialog .has-back { flex-wrap: wrap; }
  .quick-dialog .has-back h3 { order: 1; flex-basis: 100%; }
}
</style>
