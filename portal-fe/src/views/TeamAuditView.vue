<script setup>
import { ElAlert, ElButton, ElOption, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../../../common-fe/src/utils/ui.js'
import { tr, useMessage } from '../i18n/index.js'
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { RefreshCw, ShieldCheck } from 'lucide-vue-next'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import TimeRangePicker from '../../../common-fe/src/components/TimeRangePicker.vue'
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
const adminRole = computed(() => props.team.internalUse ? tr('部门管理员') : tr('团队管理员'))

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
  if (actorType === 'portal_user') return { label: tr('团队成员'), cls: 'primary' }
  if (actorType === 'operator') return { label: tr('平台运营'), cls: 'info' }
  return { label: actorType || tr('用户'), cls: 'info' }
}

function auditStatusBadge(status) {
  const n = Number(status)
  if (n === -1) return { label: tr('进行中 / 中断'), cls: 'warning' }
  if (n >= 200 && n < 300) return { label: String(n), cls: 'success' }
  if (n >= 400) return { label: String(n), cls: 'danger' }
  return { label: status == null ? '—' : String(status), cls: 'info' }
}

function targetLabel(type) {
  if (type === 'user') return tr('用户')
  if (type === 'team_member') return tr('团队成员')
  if (type === 'team') return props.team.internalUse ? tr('部门') : tr('团队')
  if (type === 'business_pool') return tr('路由池')
  if (type === 'redemption') return tr('兑换码')
  if (type === 'api_key') return 'API Key'
  return type
}

function summaryPairs(summary) {
  if (summary == null || summary === '') return []
  if (typeof summary === 'string') return [{ k: '', v: summary }]
  if (typeof summary === 'object') {
    return Object.entries(summary).map(([k, v]) => {
      if (k === 'teamAdmin') return { k: tr('成员角色'), v: v === true ? adminRole.value : v === false ? tr('普通成员') : tr('未知') }
      return { k, v: typeof v === 'object' && v !== null ? JSON.stringify(v) : String(v) }
    })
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
        <h1>{{ team.internalUse ? tr('部门操作记录') : tr('团队操作审计') }}</h1>
        <p>{{ tr('查看') }} <strong style="color: var(--text)">{{ team.name }}</strong> {{ tr('内 API Key 生命周期、协议转换、业务池偏好、成员变更与兑换码核销记录（最长 93 天）。') }}</p>
      </div>
      <ElButton v-if="team.teamAdmin" class="btn" :disabled="loading" @click="load">
        <RefreshCw :size="14" :class="{ spin: loading }" />
        <span>{{ tr('刷新') }}</span>
      </ElButton>
    </div>

    <div v-if="!team.teamAdmin" class="card empty-state" style="max-width: 600px; margin: 16px auto">
      <ShieldCheck :size="28" style="color: var(--text-muted)" />
      <div style="font-size: 15px; font-weight: 600; color: var(--text)">{{ tr('仅{0}可查阅本组操作记录', [adminRole]) }}</div>
      <p class="sub" style="margin: 0; max-width: 460px">{{ tr('你是「{0}」的普通成员。如需调整角色，请联系平台管理员。', [team.name]) }}</p>
    </div>

    <section v-else class="card">
      <div class="card-header">
        <div>
          <h2><ShieldCheck :size="15" style="color: var(--accent)" /> {{ tr('关键操作流水') }}</h2>
          <div class="sub">{{ tr('仅展示本组可见的关键操作。超过 10,000 条时，请缩小时间范围。') }}</div>
        </div>
      </div>
      <div class="filter-bar table-filters audit-filters">
        <ElSelect id="audit-actor-picker" class="audit-actor mono" v-model="filter.userId"
          filterable allow-create default-first-option clearable :value-on-clear="''"
          :aria-label="tr('操作人')" :placeholder="tr('搜索或输入操作人 ID')" :aria-invalid="invalidUserId"
          :aria-describedby="invalidUserId ? 'audit-actor-error' : undefined" @change="submitSearch">
          <ElOption v-for="actor in actorOptions" :key="actor.id" :value="actor.id" :label="actor.id" />
        </ElSelect>
        <ElSelect class="audit-actions" :empty-values="[null, undefined]" v-model="filter.action" :aria-label="tr('按操作动作筛选')"
          @change="submitSearch">
          <ElOption value="" :label="tr('全部关键动作')" />
          <ElOption v-for="a in PORTAL_AUDIT_ACTIONS" :key="a.value" :value="a.value" :label="a.label" />
        </ElSelect>
        <TimeRangePicker
          v-model="range"
          align="left"
          :presets="presets"
          :time-zone="tz"
          :max-days="93"
        />
        <ElButton class="btn btn-primary" :disabled="loading || !windowValid || invalidUserId" @click="submitSearch">{{ tr('查询') }}</ElButton>
      </div>
      <p v-if="invalidUserId" class="sub audit-error" id="audit-actor-error" role="status">{{ tr('请填写操作人的完整用户 UUID。') }}</p>

      <div v-if="errorMsg" class="card-pad" style="padding-bottom: 0">
        <ElAlert :closable="false" show-icon type="warning" style="margin: 0">{{ errorMsg }}</ElAlert>
      </div>

      <div class="table-wrap filtered-table">
        <ElTable class="zw-table audit-table" table-layout="auto" :data="items" row-key="id">
          <ElTableColumn :label="tr('时间 / ID')">
            <template #default="{ row }">
              <div style="white-space: nowrap">
                <div class="num">{{ formatTime(row.createdAt) }}</div>
                <div class="mono sub">#{{ row.id }}</div>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作人')">
            <template #default="{ row }">
              <div style="display: flex; align-items: center; gap: 5px; flex-wrap: nowrap">
                <ElTag size="small" :type="actorLabel(row.actorType).cls">{{ actorLabel(row.actorType).label }}</ElTag>
              </div>
              <ElTooltip v-if="row.actorType === 'portal_user'" :content="row.userId || '—'"><div class="mono sub audit-ell" style="margin-top: 2px">{{ row.userId || '—' }}</div></ElTooltip>
              <div v-else class="sub" style="margin-top: 2px; white-space: nowrap">{{ tr('平台运营（身份脱敏）') }}</div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('操作动作 / 状态')">
            <template #default="{ row }">
              <div class="audit-action-head">
                <span style="font-weight: 550">{{ formatPortalAuditAction(row.action) }}</span>
                <ElTag size="small" v-if="row.status != null" :type="auditStatusBadge(row.status).cls">{{ auditStatusBadge(row.status).label }}</ElTag>
              </div>
              <ElTooltip :content="row.action"><div class="mono sub audit-action-code">{{ row.action }}</div></ElTooltip>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('目标资源')">
            <template #default="{ row }">
              <div class="audit-target-row">
                <ElTag size="small" type="info" v-if="row.targetType">{{ targetLabel(row.targetType) }}</ElTag>
                <ElTooltip :content="row.targetId || '—'"><span class="mono audit-ell" style="font-size: 11.5px">{{ row.targetId || '—' }}</span></ElTooltip>
              </div>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="tr('变更摘要')">
            <template #default="{ row }">
              <div style="min-width: 170px">
                <div v-if="summaryPairs(row.summary).length" class="summary-chips">
                  <span v-for="(kv, idx) in summaryPairs(row.summary)" :key="idx" class="summary-chip mono">
                    <template v-if="kv.k"><strong>{{ kv.k }}:</strong> </template>{{ kv.v }}
                  </span>
                </div>
                <span v-else class="sub">—</span>
              </div>
            </template>
          </ElTableColumn>
          <template #empty><span v-if="!loading">{{ tr('选定时间窗内暂无团队操作审计记录。') }}</span></template>
        </ElTable>
      </div>
      <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="total" />
    </section>
  </div>
</template>

<style scoped>
.audit-filters .audit-actions { flex: 1 1 190px; max-width: 300px; }
.audit-filters .audit-actor { flex: 1 1 220px; max-width: 360px; }
.audit-error { margin: 0 20px 12px; color: var(--danger); }
.view-stack { display: flex; flex-direction: column; gap: 16px; }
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
  gap: 8px;
  max-width: 244px;
}
.audit-target-row .el-tag { flex: none; }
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
