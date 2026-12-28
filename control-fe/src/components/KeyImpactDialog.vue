<script setup>
import { tr } from '../i18n/index.js'
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ChevronLeft, RefreshCw, X } from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime, hasPerm } from '../api/client.js'
import { ElAlert, ElButton, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ user: Object, team: Object, reason: String })
const emit = defineEmits(['applied', 'back', 'busy'])
const target = ref(null)
const impact = ref(null)
const pending = ref(false)
const submitting = ref(false)
const error = ref('')
const activeKeys = computed(() => impact.value?.keys.filter(k => k.requests24h > 0) || [])
const sourceLabels = { get manual() { return tr('手工添加') }, get directory() { return tr('目录同步') }, get import() { return tr('组织导入') } }
const teams = computed(() => new Map(impact.value?.memberships.map(m => [m.teamId, m.teamName])))
const removal = computed(() => Boolean(target.value?.teamId))
const applicable = computed(() => hasPerm('accounts') && !!impact.value &&
  (removal.value ? impact.value.removesManualSource : impact.value.willDisableAccount))
const canSubmit = computed(() => applicable.value && !pending.value && !submitting.value)
const action = computed(() => !removal.value ? tr('确认停用账号') : impact.value?.willLoseTeamAccess ? tr('确认移出团队') : tr('仅移除手工资格'))
let revision = 0

function reset() {
  revision++
  target.value = impact.value = null
  error.value = ''
  pending.value = submitting.value = false
}

watch(() => [adminSession.userId, adminSession.mode, hasPerm('accounts'), hasPerm('security'), props.user?.id, props.team?.id], () => {
  reset()
  emit('back')
}, { flush: 'sync' })
onBeforeUnmount(reset)
onMounted(() => open(props.user, props.team, props.reason))

async function open(user, team = null, reason = '') {
  if (submitting.value || !user?.id || !hasPerm('accounts')) return
  reset()
  target.value = { userId: user.id, login: user.login, teamId: team?.id, teamName: team?.name, reason: reason.trim() }
  await checkImpact()
}

async function checkImpact() {
  if (pending.value || submitting.value || !target.value || !hasPerm('accounts')) return
  const current = ++revision
  const { userId, teamId } = target.value
  error.value = ''
  pending.value = true
  try {
    const check = await controlApi.keyImpact(userId, teamId)
    if (revision !== current) return
    if (check?.scope !== (teamId ? 'team' : 'account') || check.willDisableAccount !== !teamId ||
        !Array.isArray(check.memberships) || !Array.isArray(check.keys) ||
        (check.userId && check.userId !== userId) ||
        check.memberships.some(m => !m?.teamId || !Array.isArray(m.sources) || teamId && m.teamId !== teamId) ||
        check.keys.some(k => !k?.id || !k.teamId || !check.memberships.some(m => m.teamId === k.teamId)) ||
        (teamId && (check.memberships.length !== 1 || check.removesManualSource !== check.memberships[0].sources.includes('manual')))) {
      throw new Error(tr('未取得匹配的影响范围，请重新检查。'))
    }
    impact.value = check
  } catch (e) {
    if (revision !== current) return
    impact.value = null
    error.value = e.message
  } finally {
    if (revision === current) pending.value = false
  }
}

async function confirm() {
  if (!canSubmit.value) return
  const current = revision
  const { teamId, userId, reason } = target.value
  submitting.value = true
  emit('busy', true)
  try {
    if (teamId) await controlApi.removeTeamMember(teamId, userId)
    else await controlApi.setUserStatus(userId, 'disabled', reason)
    if (current !== revision) return
    emit('applied', { teamId, userId, removed: impact.value.willLoseTeamAccess })
    reset()
  } catch (e) {
    if (revision !== current) return
    submitting.value = false
    impact.value = null
    error.value = tr('{0} 请先刷新并核对成员和 Key 状态后再操作。', e.message)
  } finally {
    emit('busy', false)
  }
}
</script>

<template>
    <section v-if="target" :aria-label="tr('撤权影响预检')" class="impact step-reveal" :class="removal ? 'member-impact' : 'modal-inner'">
      <header class="modal-header">
        <ElButton v-if="!removal" class="btn btn-ghost btn-sm modal-back" :disabled="submitting" @click="emit('back')">
          <ChevronLeft :size="16" />{{ tr('返回账号详情') }}
        </ElButton>
        <h3>{{ removal ? tr('移出团队') : tr('停用账号') }} · {{ target.login }}</h3>
        <ElButton v-if="removal" class="btn btn-ghost btn-icon" :disabled="submitting" :aria-label="tr('关闭预检')" @click="emit('back')"><X :size="16" /></ElButton>
      </header>
      <div class="modal-body" :aria-busy="pending">
        <p v-if="pending && !impact" role="status" class="loading-note">{{ tr('正在检查成员来源和有效 Key…') }}</p>
        <ElAlert v-if="error" type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
        <template v-if="impact">
          <ElAlert :type="activeKeys.length ? 'error' : 'warning'" :closable="false" show-icon>
            <template v-if="!removal">{{ tr('整号停用，影响所有团队。会话和 Key 将被撤销，关联运营资格也会停用。{0}', target.reason) }}</template>
            <template v-else-if="!impact.removesManualSource">{{ tr('此成员没有手工资格，请到对应目录或导入来源调整。') }}</template>
            <template v-else-if="impact.willLoseTeamAccess">{{ tr('仅退出「{0}」，该团队的 Key 将被撤销。其他团队和账号不受影响。', target.teamName) }}</template>
            <template v-else>{{ tr('只移除「{0}」的手工资格。其他来源仍有效，保留成员资格与 Key。', target.teamName) }}</template>
          </ElAlert>
          <div class="sources">
            <ElTag v-for="m in impact.memberships" :key="m.teamId" type="info" effect="light" size="small">
              {{ m.teamName }} · {{ m.sources.map(s => sourceLabels[s] || tr('其他来源')).join(tr('、')) }}
            </ElTag>
          </div>
          <strong>{{ tr('受影响的普通有效 Key 共 {0} 把，近 24 小时有调用的 {1} 把', impact.keys.length, activeKeys.length) }}</strong>
          <div v-if="impact.keys.length" class="table-wrap" tabindex="0" role="region" :aria-label="tr('受影响的 API Key')">
            <ElTable class="zw-table" table-layout="auto" :data="impact.keys" row-key="id">
              <ElTableColumn :label="tr('名称 / 掩码')">
                <template #default="{ row: k }">
                  {{ k.name || tr('未命名') }}<div class="mono sub">{{ k.keyPrefix }}</div>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('团队')">
                <template #default="{ row: k }">{{ teams.get(k.teamId) || k.teamId }}</template>
              </ElTableColumn>
              <ElTableColumn :label="tr('近 24 小时请求')">
                <template #default="{ row: k }">
                  <ElTag :type="k.requests24h > 0 ? 'danger' : 'info'" effect="light" size="small" class="num">{{ k.requests24h }}</ElTag>
                </template>
              </ElTableColumn>
              <ElTableColumn :label="tr('最近使用')">
                <template #default="{ row: k }">
                  <ElTooltip :content="k.lastUsedAt" :disabled="!k.lastUsedAt">
                    <span class="num">{{ k.lastUsedAt ? fmtTime(k.lastUsedAt) : tr('无记录') }}</span>
                  </ElTooltip>
                </template>
              </ElTableColumn>
            </ElTable>
          </div>
          <p class="hint">{{ tr('清单不含诊断或在线体验 Key。撤销前请先迁移仍在使用的应用，恢复账号不会恢复已撤销的 Key。') }}</p>
        </template>
      </div>
      <footer class="modal-footer">
        <ElButton class="btn" :disabled="submitting" @click="emit('back')">{{ tr('取消') }}</ElButton>
        <ElButton v-if="!submitting" class="btn" :disabled="pending" :aria-busy="pending" @click="checkImpact">
          <RefreshCw :size="14" />{{ tr('重新检查影响') }}
        </ElButton>
        <ElButton v-if="applicable" class="btn btn-danger" :disabled="!canSubmit" @click="confirm">
          {{ submitting ? tr('提交中…') : action }}
        </ElButton>
      </footer>
    </section>
</template>

<style scoped>
.sources { display: flex; flex-wrap: wrap; gap: var(--space-2); }
.impact { min-width: 0; white-space: normal; overflow-wrap: anywhere; }
.member-impact { background: var(--surface-subtle); border-radius: var(--radius-md); }
.member-impact .modal-body { max-height: 46dvh; }
.member-impact .modal-body > * { flex-shrink: 0; }
.member-impact .modal-header { gap: var(--space-3); }
.member-impact .modal-header h3 { min-width: 0; }
.impact .el-tag { height: auto; white-space: normal; line-height: 1.45; padding-block: var(--space-1); }
.impact .modal-body { min-width: 0; }
.impact .modal-body[aria-busy="true"] > :not(.loading-note) { opacity: 0.65; }
.impact .table-wrap { overflow-x: auto; flex-shrink: 0; max-width: 100%; }
.impact :deep(table) { min-width: 620px; table-layout: fixed; }
.impact :deep(th:nth-child(3)) { width: 124px; }
.impact :deep(th:last-child) { width: 168px; }
.impact :deep(td:last-child .cell) { white-space: nowrap; }
.modal-footer { flex-wrap: wrap; }
.modal-footer .btn { white-space: normal; }
p { margin: 0; }
</style>
