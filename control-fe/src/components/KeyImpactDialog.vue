<script setup>
import { tr } from '../i18n/index.js'
import { computed, ref, watch } from 'vue'
import { X } from 'lucide-vue-next'
import { adminSession, controlApi, fmtTime } from '../api/client.js'

const emit = defineEmits(['applied'])
const dialog = ref(null)
const target = ref(null)
const impact = ref(null)
const pending = ref(false)
const submitting = ref(false)
const error = ref('')
const activeKeys = computed(() => impact.value?.keys.filter(k => k.requests24h > 0) || [])
const sourceLabels = { get manual() { return tr('手工添加') }, get directory() { return tr('目录同步') }, get import() { return tr('组织导入') } }
const teams = computed(() => new Map(impact.value?.memberships.map(m => [m.teamId, m.teamName])))
const removal = computed(() => Boolean(target.value?.teamId))
const canSubmit = computed(() => impact.value && !submitting.value &&
  (removal.value ? impact.value.removesManualSource : impact.value.willDisableAccount))
const action = computed(() => !removal.value ? tr('确认停用账号') : impact.value?.willLoseTeamAccess ? tr('确认移出团队') : tr('仅移除手工资格'))
let revision = 0

function reset() {
  revision++
  target.value = impact.value = null
  error.value = ''
  pending.value = submitting.value = false
}

watch(() => [adminSession.userId, adminSession.mode], () => {
  reset()
  dialog.value?.close()
}, { flush: 'sync' })

async function open(user, team = null, reason = '') {
  if (submitting.value || !user?.id) return
  reset()
  const current = revision
  const teamId = team?.id
  target.value = { userId: user.id, login: user.login, teamId, teamName: team?.name, reason: reason.trim() }
  dialog.value?.showModal()
  pending.value = true
  try {
    const check = await controlApi.keyImpact(user.id, teamId)
    if (revision !== current) return
    if (check?.scope !== (teamId ? 'team' : 'account') || check.willDisableAccount !== !teamId ||
        !Array.isArray(check.memberships) || !Array.isArray(check.keys) ||
        (teamId && [...check.memberships, ...check.keys].some(row => row.teamId !== teamId))) {
      throw new Error(tr('未取得匹配的影响范围，请关闭后重试。'))
    }
    impact.value = check
  } catch (e) {
    if (revision === current) error.value = e.message
  } finally {
    if (revision === current) pending.value = false
  }
}

async function confirm() {
  if (!canSubmit.value) return
  const current = revision
  const { teamId, userId, reason } = target.value
  submitting.value = true
  try {
    if (teamId) await controlApi.removeTeamMember(teamId, userId)
    else await controlApi.setUserStatus(userId, 'disabled', reason)
    if (current !== revision) return
    emit('applied', { teamId, userId, removed: impact.value.willLoseTeamAccess })
    reset()
    dialog.value?.close()
  } catch (e) {
    if (revision !== current) return
    submitting.value = false
    impact.value = null
    error.value = tr('{0} 请先刷新并核对成员和 Key 状态后再操作。', e.message)
  }
}

defineExpose({ open })
</script>

<template>
  <dialog ref="dialog" :aria-label="tr('撤权影响预检')" class="modal modal-lg" @close="reset" @cancel="event => submitting && event.preventDefault()">
    <div v-if="target" class="modal-inner">
      <header class="modal-header">
        <h3>{{ removal ? tr('移出团队') : tr('停用账号') }} · {{ target.login }}</h3>
        <button class="btn btn-ghost btn-icon" :disabled="submitting" type="button" :aria-label="tr('关闭预检')" @click="dialog.close()"><X :size="16" /></button>
      </header>
      <div class="modal-body">
        <p v-if="pending" role="status">{{ tr('正在检查成员来源和有效 Key…') }}</p>
        <p v-if="error" class="alert alert-danger" role="alert">{{ error }}</p>
        <template v-if="impact">
          <div class="alert" :class="activeKeys.length ? 'alert-danger' : 'alert-warn'">
            <template v-if="!removal">{{ tr('整号停用，影响所有团队。会话和 Key 将被撤销，关联运营资格也会停用。{0}', target.reason) }}</template>
            <template v-else-if="!impact.removesManualSource">{{ tr('此成员没有手工资格，请到对应目录或导入来源调整。') }}</template>
            <template v-else-if="impact.willLoseTeamAccess">{{ tr('仅退出「{0}」，该团队的 Key 将被撤销。其他团队和账号不受影响。', target.teamName) }}</template>
            <template v-else>{{ tr('只移除「{0}」的手工资格。其他来源仍有效，保留成员资格与 Key。', target.teamName) }}</template>
          </div>
          <div class="sources">
            <span v-for="m in impact.memberships" :key="m.teamId" class="badge">
              {{ m.teamName }} · {{ m.sources.map(s => sourceLabels[s] || tr('其他来源')).join(tr('、')) }}
            </span>
          </div>
          <strong>{{ tr('受影响的普通有效 Key 共 {0} 把，近 24 小时有调用的 {1} 把', impact.keys.length, activeKeys.length) }}</strong>
          <div v-if="impact.keys.length" class="table-wrap">
            <table class="data-table">
              <thead><tr><th>{{ tr('名称 / 掩码') }}</th><th>{{ tr('团队') }}</th><th>{{ tr('近 24 小时请求') }}</th><th>{{ tr('最近使用') }}</th></tr></thead>
              <tbody>
                <tr v-for="k in impact.keys" :key="k.id">
                  <td>{{ k.name || tr('未命名') }}<div class="mono sub">{{ k.keyPrefix }}</div></td>
                  <td>{{ teams.get(k.teamId) || k.teamId }}</td>
                  <td><span class="badge num" :class="{ 'badge-danger': k.requests24h > 0 }">{{ k.requests24h }}</span></td>
                  <td class="num" :title="k.lastUsedAt">{{ k.lastUsedAt ? fmtTime(k.lastUsedAt) : tr('无记录') }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p class="hint">{{ tr('清单不含诊断或在线体验 Key。撤销前请先迁移仍在使用的应用，恢复账号不会恢复已撤销的 Key。') }}</p>
        </template>
      </div>
      <footer class="modal-footer">
        <button type="button" class="btn" :disabled="submitting" @click="dialog.close()">{{ tr('取消') }}</button>
        <button v-if="canSubmit || submitting" type="button" class="btn btn-danger" :disabled="submitting" @click="confirm">
          {{ submitting ? tr('提交中…') : action }}
        </button>
      </footer>
    </div>
  </dialog>
</template>

<style scoped>
.sources { display: flex; flex-wrap: wrap; gap: 6px; }
.table-wrap { flex-shrink: 0; }
p { margin: 0; }
</style>
