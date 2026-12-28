<script setup>
import { tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, onMounted, ref } from 'vue'
import { Copy, Mail, RefreshCw, Send } from 'lucide-vue-next'
import { adminSession, controlApi } from '../api/client.js'
import { ElButton, ElAlert, ElInput } from '../utils/ui.js'

const settings = ref(null)
const email = ref('')
const action = ref('')
const busy = computed(() => !!action.value)
const error = ref('')
const notice = ref('')
const checklist = computed(() => {
  // Only copy deployment variable names. Exclude values and any SMTP server response.
  const names = settings.value?.missing?.filter(name => typeof name === 'string' && name.startsWith('CONTROL_SIGNUP_SMTP_')
    && [...name].every(c => c === '_' || (c >= 'A' && c <= 'Z'))) || []
  return names.length ? [tr('请补齐 Control 邮件服务配置，更新部署后再试发。'), ...names].join('\n') : ''
})

async function check() {
  if (busy.value) return
  action.value = 'check'
  error.value = notice.value = ''
  try {
    settings.value = await controlApi.testEmailSettings()
  } catch (e) {
    settings.value = null
    error.value = e.message
  } finally {
    action.value = ''
  }
}

async function send() {
  if (busy.value || !settings.value?.configured || !email.value.trim()) return
  action.value = 'send'
  error.value = notice.value = ''
  try {
    const result = await controlApi.sendTestEmail(email.value.trim())
    if (!result?.sent) throw new Error(tr('未确认邮件是否发出，请先检查邮箱。'))
    notice.value = adminSession.mode === 'demo' ? demoHints.mailSent : tr('邮件已提交到发信服务，请查收收件箱或垃圾箱。')
  } catch (e) {
    error.value = e.message
  } finally {
    action.value = ''
  }
}

async function copyMissing() {
  if (!checklist.value) return
  try {
    await navigator.clipboard.writeText(checklist.value)
    notice.value = tr('已复制缺项清单。')
  } catch {
    notice.value = tr('请手动选中上方清单复制。')
  }
}

onMounted(check)
</script>

<template>
  <section class="card">
    <div class="card-header">
      <div>
        <h2><Mail :size="15" /> {{ tr('邮件试发') }}</h2>
        <div class="sub">{{ tr('检查注册验证码和余额提醒共用的发信服务。读取配置不会发送邮件。') }}</div>
      </div>
      <ElButton class="btn btn-sm" :disabled="busy" :aria-busy="action === 'check'" @click="check"><RefreshCw :size="13" /> {{ tr('重新检查') }}</ElButton>
    </div>
    <div class="card-body">
      <ElAlert v-if="settings && !settings.configured" type="warning" :closable="false" show-icon>
        <strong>{{ tr('发信配置不完整') }}</strong>
        <pre v-if="checklist">{{ checklist }}</pre>
        <ElButton v-if="checklist" class="btn btn-sm" :disabled="busy" @click="copyMissing">
          <Copy :size="13" /> {{ tr('复制缺项清单给部署人员') }}
        </ElButton>
      </ElAlert>
      <form v-else-if="settings" @submit.prevent="send">
        <label class="field">{{ tr('收件邮箱') }}
          <ElInput v-model.trim="email" type="email" required :maxlength="254" :disabled="busy" :placeholder="tr('请输入可查收的邮箱')" />
        </label>
        <ElButton class="btn btn-primary" native-type="submit" :disabled="busy || !email" :aria-busy="action === 'send'" :class="{ 'loading-note': action === 'send' }">
          <Send v-if="action !== 'send'" :size="14" /> {{ tr('发送测试邮件') }}
        </ElButton>
        <p class="hint">{{ adminSession.mode === 'demo' ? demoHints.mail : tr('每次发送 1 封。') }}
          <template v-if="settings.hourlyLimit != null">{{ tr('每小时上限 {0} 封。', settings.hourlyLimit) }}</template>
        </p>
      </form>
      <p v-else-if="busy" class="loading-note" role="status">{{ tr('正在读取配置…') }}</p>
      <ElAlert v-if="error" class="mail-alert" type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
      <ElAlert v-if="notice" class="mail-alert" type="info" :closable="false" show-icon role="status">{{ notice }}</ElAlert>
    </div>
  </section>
</template>

<style scoped>
form { display: flex; flex-wrap: wrap; align-items: end; gap: var(--space-3); max-width: 640px; }
label { flex: 1 1 260px; margin: 0; }
.hint { width: 100%; margin: 0; }
.mail-alert { margin-top: var(--space-3); }
pre { white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
