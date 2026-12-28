<script setup>
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { computed, nextTick, ref, watch } from 'vue'
import { ExternalLink, X } from 'lucide-vue-next'
import { adminSession, controlApi, refreshAdminSession } from '../api/client.js'
import { tr } from '../i18n/index.js'
import { passwordIssue } from '../utils/password.js'
import { ElButton, ElAlert, ElInput } from '../utils/ui.js'

const dialog = ref(null)
const editing = ref(false)
const busy = ref(false)
const current = ref('')
const replacement = ref('')
const error = ref('')
const portalPath = new URL('../portal/', new URL(import.meta.env.BASE_URL, window.location.origin)).pathname + '?login=1'
const issue = computed(() => passwordIssue(replacement.value) ||
  (replacement.value === current.value ? tr('关联门户密码必须与运维密码不同。') : ''))
const ready = computed(() => adminSession.canSetPortalPassword && current.value && !issue.value && !busy.value)

function clear() {
  current.value = replacement.value = error.value = ''
}

async function openSetup() {
  clear()
  editing.value = true
  await nextTick()
  dialog.value.showModal()
}

function close() {
  if (busy.value) return
  dialog.value.close()
  editing.value = false
  clear()
}

watch(() => adminSession.canSetPortalPassword, clear)

async function save() {
  if (!ready.value) return
  busy.value = true
  error.value = ''
  try {
    await controlApi.setPortalPassword(current.value, replacement.value)
  } catch (failure) {
    // A different tab may have completed setup, or this request may have lost its response.
    if (failure.status !== 400 && failure.status !== 429) await refreshAdminSession().catch(() => {})
    if (adminSession.canSetPortalPassword) error.value = failure.message || tr('请刷新页面核对门户密码是否已设置。')
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <ElButton v-if="adminSession.canSetPortalPassword" class="btn btn-sm portal-link" aria-haspopup="dialog"
    @click="openSetup">
    {{ tr('去门户') }}<ExternalLink :size="14" aria-hidden="true" />
  </ElButton>
  <a v-else class="btn btn-sm portal-link" :href="portalPath" target="_blank" rel="noopener noreferrer">
    {{ tr('去门户') }}<ExternalLink :size="14" aria-hidden="true" />
  </a>
  <span id="operator-account" class="account-label"><slot /></span>
  <EditorDialog ref="dialog" id="operator-portal-password" class="modal" aria-labelledby="portal-password-heading"
    @cancel="close">
    <form v-if="editing" class="modal-inner" @submit.prevent="save" @input="error = ''">
      <div class="modal-header">
        <h3 id="portal-password-heading">{{ tr('设置门户密码') }}</h3>
        <ElButton class="btn btn-ghost btn-icon btn-sm" :aria-label="tr('关闭')" :disabled="busy" @click="close"><X :size="16" /></ElButton>
      </div>
      <div class="modal-body">
        <template v-if="adminSession.canSetPortalPassword">
          <p class="sub">{{ tr('为「{0}」开启门户密码登录。运维密码保持不变。', adminSession.login) }}</p>
          <input type="hidden" autocomplete="username" :value="adminSession.login" />
          <div class="form-stack">
            <div class="field">
              <label for="operator-current-password">{{ tr('当前运维密码') }}</label>
              <ElInput id="operator-current-password" v-model="current" type="password" show-password
                autocomplete="current-password" required :readonly="busy" />
            </div>
            <div class="field">
              <label for="portal-new-password">{{ tr('门户密码') }}</label>
              <ElInput id="portal-new-password" v-model="replacement" type="password" show-password
                autocomplete="new-password" required :readonly="busy" :aria-invalid="Boolean(replacement && issue)"
                aria-describedby="portal-password-hint" />
              <span class="sub" id="portal-password-hint" aria-live="polite">
                {{ replacement && issue || tr('至少 12 个字符，且须与运维密码不同') }}
              </span>
            </div>
          </div>
          <ElAlert v-if="error" type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
        </template>
        <p v-else-if="adminSession.portalPasswordConfigured" role="status">{{ tr('门户密码已设置。请用「{0}」和独立密码登录门户。', adminSession.login) }}</p>
        <p v-else role="alert">{{ tr('请刷新页面核对门户密码是否已设置。') }}</p>
      </div>
      <div class="modal-footer">
        <ElButton class="btn" :disabled="busy" @click="close">{{ adminSession.canSetPortalPassword ? tr('取消') : tr('关闭') }}</ElButton>
        <ElButton v-if="adminSession.canSetPortalPassword" native-type="submit" class="btn btn-primary" :disabled="!ready">
          {{ busy ? tr('保存中…') : tr('设置门户密码') }}
        </ElButton>
        <a v-else-if="adminSession.portalPasswordConfigured" :href="portalPath" target="_blank" rel="noopener noreferrer"
          class="btn btn-primary" @click="close">{{ tr('去门户') }} <ExternalLink :size="14" aria-hidden="true" /></a>
      </div>
    </form>
  </EditorDialog>
</template>

<style scoped>
.account-label { display: inline-flex; align-items: center; min-width: 0; gap: var(--space-2); color: var(--text); }
.portal-link { display: inline-flex; align-items: center; height: 28px; text-decoration: none; white-space: nowrap; }
.portal-link:hover { text-decoration: none; }
</style>
