<script setup>
import { tr, useMessage } from '../i18n/index.js'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { RefreshCw, ShieldCheck } from 'lucide-vue-next'
import PaginationBar from '../components/PaginationBar.vue'
import TimeRangePicker from '../components/TimeRangePicker.vue'
import SearchPicker from '../components/SearchPicker.vue'
import { formatTime, portalApi, session } from '../api/client.js'
import { isUuid } from '../utils/supportReport.js'
import {
  PORTAL_AUDIT_ACTIONS,
  createRelativeRange,
  formatPortalAuditAction,
  resolveTimeRange,
} from '../utils/format.js'

const props = defineProps({
  team: { type: Object, required: true },
})
const emit = defineEmits(['toast'])

const tz = computed(() => session.timeZone || 'Asia/Shanghai')
const range = ref(createRelativeRange('30d', tz.value))
const presets = ['24h', '7d', '30d', '90d', 'today', 'yesterday']
const filter = reactive({
  action: '',
  userId: '',
})
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const items = ref([])
const loading = ref(false)
const errorMsg = useMessage()
let revision = 0
const invalidUserId = computed(() => !!filter.userId.trim() && !isUuid(filter.userId.trim()))
// The portal has no member-directory permission. Only suggest public actor IDs from this audit page.
const actorOptions = computed(() => {
  if (!props.team.teamAdmin) return []
  const ids = new Set(items.value.filter(row =>
    row.teamId === props.team.id && row.actorType === 'portal_user' && isUuid(row.userId),
  ).map(row => row.userId))
  return [...ids].map(id => ({ id }))
})

const resolvedWindow = computed(() => resolveTimeRange(range.value, { timeZone: tz.value }))
const windowValid = computed(() => resolvedWindow.value.durationMs > 0 && resolvedWindow.value.days <= 93)
const offsetExceeded = computed(() => (page.value - 1) * pageSize.value > 10000)

function actorLabel(actorType) {
  if (actorType === 'portal_user') return { label: tr('团队成员'), cls: 'badge-brand' }
  if (actorType === 'operator') return { label: tr('平台运营'), cls: 'badge-info' }
  return { label: actorType || tr('用户'), cls: '' }
}

function auditStatusBadge(status) {
  const n = Number(status)
  if (n === -1) return { label: tr('进行中 / 中断'), cls: 'badge-warn' }
  if (n >= 200 && n < 300) return { label: String(n), cls: 'badge-ok' }
  if (n >= 400) return { label: String(n), cls: 'badge-danger' }
  return { label: status == null ? '—' : String(status), cls: '' }
}

function summaryPairs(summary) {
  if (summary == null || summary === '') return []
  if (typeof summary === 'string') return [{ k: '', v: summary }]
  if (typeof summary === 'object') {
    return Object.entries(summary).map(([k, v]) => ({
      k,
      v: typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v),
    }))
  }
  return [{ k: '', v: String(summary) }]
}

async function load() {
  const current = ++revision
  loading.value = false
  if (!props.team?.id || !props.team?.teamAdmin) {
    items.value = []
    total.value = 0
    return
  }
  if (invalidUserId.value) return
  if (!windowValid.value) {
    emit('toast', tr('团队审计查询时间窗最长为 93 天'), 'warn')
    return
  }
  if (offsetExceeded.value) {
    errorMsg.value = () => tr('当前翻页偏移超过 10,000 条上限，请缩小时间窗或增加动作/操作人筛选条件。')
    return
  }
  loading.value = true
  errorMsg.value = ''
  try {
    const res = await portalApi.listTeamAuditLogs(props.team.id, {
      from: resolvedWindow.value.from,
      to: resolvedWindow.value.to,
      action: filter.action || undefined,
      userId: filter.userId.trim().toLowerCase() || undefined,
      page: page.value,
      size: pageSize.value,
    })
    if (current !== revision) return
    items.value = Array.isArray(res?.items) ? res.items : []
    total.value = Number(res?.total ?? items.value.length)
  } catch (e) {
    if (current !== revision) return
    items.value = []
    total.value = 0
    errorMsg.value = e.message || (() => tr('加载团队操作审计失败'))
    emit('toast', errorMsg.value, 'danger')
  } finally {
    if (current === revision) loading.value = false
  }
}

function submitSearch() {
  if (page.value === 1) load()
  else page.value = 1
}

onMounted(load)
watch([() => props.team?.id, () => props.team?.teamAdmin, () => session.user?.id, () => session.mode], () => {
  revision++
  items.value = []
  total.value = 0
  filter.userId = ''
  errorMsg.value = ''
  submitSearch()
})
watch([page, pageSize], load)
</script>

<template>
  <div class="view-stack">
    <div class="page-head">
      <div>
        <h1>{{ tr('团队操作审计') }}</h1>
        <p>{{ tr('查看') }} <strong style="color: var(--text)">{{ team.name }}</strong> {{ tr('内 API Key 生命周期、协议转换、业务池偏好、成员变更与兑换码核销记录（最长 93 天）。') }}</p>
      </div>
      <button v-if="team.teamAdmin" class="btn" type="button" :disabled="loading" @click="load">
        <RefreshCw :size="14" :class="{ spin: loading }" />
        <span>{{ tr('刷新') }}</span>
      </button>
    </div>

    <div v-if="!team.teamAdmin" class="card empty-state" style="max-width: 600px; margin: 16px auto">
      <ShieldCheck :size="28" style="color: var(--text-muted)" />
      <div style="font-size: 15px; font-weight: 600; color: var(--text)">{{ tr('仅团队管理员可查阅本团队审计日志') }}</div>
      <p class="sub" style="margin: 0; max-width: 460px"> {{ tr('您当前在「{0}」为普通成员角色。如需查看团队级 API Key 创建、护栏变更与成员操作流水，请联系团队管理员授权。', [team.name]) }} </p>
    </div>

    <section v-else class="card">
      <div class="card-header">
        <div>
          <h2><ShieldCheck :size="15" style="color: var(--accent)" /> {{ tr('关键操作流水') }}</h2>
          <div class="sub">{{ tr('仅展示允许对团队管理员公开的 11 类关键操作；偏移上限 10,000 条，超出请缩小时间窗。') }}</div>
        </div>
        <div class="filter-bar">
          <TimeRangePicker
            v-model="range"
            align="left"
            :presets="presets"
            :time-zone="tz"
            :max-days="93"
          />
          <select v-model="filter.action" class="select" style="width: auto" :aria-label="tr('按操作动作筛选')" @change="submitSearch">
            <option value="">{{ tr('全部关键动作') }}</option>
            <option v-for="a in PORTAL_AUDIT_ACTIONS" :key="a.value" :value="a.value">{{ a.label }} ({{ a.value }})</option>
          </select>
          <SearchPicker id="audit-actor-picker" :items="actorOptions" :model-value="filter.userId.trim().toLowerCase()"
            :label="tr('选择本页操作人')" :hint="tr('搜索本页操作人 ID')" :disabled="loading"
            @update:model-value="filter.userId = $event" />
          <input id="audit-user-id" v-model="filter.userId" class="input mono" autocomplete="off" spellcheck="false"
            :aria-label="tr('操作人 userId（可选）')" :placeholder="tr('操作人 userId（可选）')" :aria-invalid="invalidUserId" @keyup.enter="submitSearch" />
          <button class="btn btn-primary" type="button" :disabled="loading || !windowValid || invalidUserId" @click="submitSearch">{{ tr('查询') }}</button>
          <span v-if="invalidUserId" class="sub" role="status">{{ tr('请填写操作人的完整用户 UUID。') }}</span>
        </div>
      </div>

      <div v-if="errorMsg" class="card-pad" style="padding-bottom: 0">
        <div class="alert alert-warn" style="margin: 0">{{ errorMsg }}</div>
      </div>

      <div class="table-wrap">
        <table class="data-table audit-table">
          <thead>
            <tr>
              <th>{{ tr('时间 / ID') }}</th>
              <th>{{ tr('操作人') }}</th>
              <th>{{ tr('操作动作 / 状态') }}</th>
              <th>{{ tr('目标资源') }}</th>
              <th>{{ tr('变更摘要') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in items" :key="row.id">
              <td style="white-space: nowrap">
                <div class="num">{{ formatTime(row.createdAt) }}</div>
                <div class="mono sub">#{{ row.id }}</div>
              </td>
              <td>
                <div style="display: flex; align-items: center; gap: 5px; flex-wrap: nowrap">
                  <span class="badge" :class="actorLabel(row.actorType).cls">{{ actorLabel(row.actorType).label }}</span>
                </div>
                <div v-if="row.actorType === 'portal_user'" class="mono sub audit-ell" :title="row.userId || '—'" style="margin-top: 2px">{{ row.userId || '—' }}</div>
                <div v-else class="sub" style="margin-top: 2px; white-space: nowrap">{{ tr('平台运营（身份脱敏）') }}</div>
              </td>
              <td>
                <div class="audit-action-head">
                  <span style="font-weight: 550">{{ formatPortalAuditAction(row.action) }}</span>
                  <span v-if="row.status != null" class="badge" :class="auditStatusBadge(row.status).cls">{{ auditStatusBadge(row.status).label }}</span>
                </div>
                <div class="mono sub audit-action-code" :title="row.action">{{ row.action }}</div>
              </td>
              <td>
                <div class="audit-target-row">
                  <span v-if="row.targetType" class="badge">{{ row.targetType }}</span>
                  <span class="mono audit-ell" :title="row.targetId || '—'" style="font-size: 11.5px">{{ row.targetId || '—' }}</span>
                </div>
              </td>
              <td style="min-width: 170px">
                <div v-if="summaryPairs(row.summary).length" class="summary-chips">
                  <span v-for="(kv, idx) in summaryPairs(row.summary)" :key="idx" class="summary-chip mono">
                    <template v-if="kv.k"><strong>{{ kv.k }}:</strong> </template>{{ kv.v }}
                  </span>
                </div>
                <span v-else class="sub">—</span>
              </td>
            </tr>
            <tr v-if="!items.length && !loading">
              <td colspan="5" class="empty-state">{{ tr('选定时间窗内暂无团队操作审计记录。') }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="total" />
    </section>
  </div>
</template>

<style scoped>
:deep(#audit-actor-picker) { width: min(230px, 100%); }
#audit-user-id { flex: 1 1 210px; max-width: 360px; }
.view-stack { display: flex; flex-direction: column; gap: 16px; }
.audit-table th,
.audit-table td {
  padding: 9px 10px;
}
.audit-action-head {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  white-space: nowrap;
}
.audit-action-code {
  white-space: nowrap;
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
}
.audit-target-row {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  max-width: 210px;
}
.audit-ell {
  display: block;
  max-width: 175px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.summary-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 4px;
}
.summary-chip {
  display: inline-block;
  padding: 2px 6px;
  border-radius: 5px;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  font-size: 11px;
  word-break: break-all;
}
</style>
