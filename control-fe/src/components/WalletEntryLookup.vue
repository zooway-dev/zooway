<script setup>
import { ref } from 'vue'
import { fmtTime } from '../api/client.js'
import { tr } from '../i18n/index.js'
import { formatExactDecimal } from '../utils/format.js'
import { ElAlert, ElButton, ElDisclosure, ElInput } from '../utils/ui.js'
import { entryDirection, readEntryReference } from '../utils/walletEntry.js'

const props = defineProps({ teamId: { type: String, required: true } })
const reference = ref('')
const entries = ref(null)
const busy = ref(false)
const error = ref('')
let revision = 0

function changeReference(value) {
  ++revision
  reference.value = value
  error.value = ''
  entries.value = null
  busy.value = false
}

async function lookup() {
  if (busy.value || !reference.value.trim()) return
  const current = ++revision
  busy.value = true
  entries.value = null
  error.value = ''
  try {
    const rows = await readEntryReference(props.teamId, reference.value)
    if (current === revision) entries.value = rows
  } catch (e) {
    if (current === revision) error.value = e.message
  } finally {
    if (current === revision) busy.value = false
  }
}
</script>

<template>
  <ElDisclosure :title="tr('按原凭证号查充值或回款')">
    <div class="u-stack u-gap-3">
      <form class="entry-lookup" @submit.prevent="lookup">
        <label for="wallet-reference">{{ tr('原凭证号') }}</label>
        <ElInput id="wallet-reference" :model-value="reference" class="mono" clearable @update:model-value="changeReference"
          :placeholder="tr('粘贴确认入账时生成的完整凭证号')" />
        <ElButton class="btn" native-type="submit" :loading="busy" :disabled="!reference.trim()">{{ tr('查询') }}</ElButton>
      </form>
      <ElAlert v-if="error" type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
      <ElAlert v-else-if="entries && !entries.length" type="info" :closable="false" show-icon role="status">
        {{ tr('本团队在线账本未查到该凭证。请核对原号和归档，勿直接换号入账。') }}
      </ElAlert>
      <div v-for="row in entries" :key="row.kind" class="u-break-all" role="status">
        <strong class="num">{{ entryDirection(row) }} · {{ row.currency }} {{ formatExactDecimal(row.amount) }}</strong>
        <div>{{ fmtTime(row.createTime || row.createdAt) }} · {{ row.reason }}</div>
      </div>
    </div>
  </ElDisclosure>
</template>

<style scoped>
.entry-lookup { display: flex; align-items: center; gap: var(--space-3); }
.entry-lookup .el-input { flex: 1; min-width: 0; }
</style>
