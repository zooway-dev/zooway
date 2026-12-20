<script setup>
import { tr } from '../i18n/index.js'
import { demoHints } from '../i18n/demoHints.js'
import { computed, onMounted, ref } from 'vue'
import { Copy, Mail, RefreshCw, Send } from 'lucide-vue-next'
import { adminSession, controlApi } from '../api/client.js'

const settings = ref(null)
const email = ref('')
const busy = ref(false)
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
  busy.value = true
  error.value = notice.value = ''
  settings.value = null
  try {
    settings.value = await controlApi.testEmailSettings()
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}

async function send() {
  if (busy.value || !settings.value?.configured || !email.value.trim()) return
  busy.value = true
  error.value = notice.value = ''
  try {
    const result = await controlApi.sendTestEmail(email.value.trim())
    if (!result?.sent) throw new Error(tr('未确认邮件是否发出，请先检查邮箱。'))
    notice.value = adminSession.mode === 'demo' ? demoHints.mailSent : tr('邮件已提交到发信服务，请查收收件箱或垃圾箱。')
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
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
      <button type="button" class="btn btn-sm" :disabled="busy" @click="check"><RefreshCw :size="13" /> {{ tr('重新检查') }}</button>
    </div>
    <div class="card-body">
      <div v-if="settings && !settings.configured" class="alert alert-warn">
        <strong>{{ tr('发信配置不完整') }}</strong>
        <pre v-if="checklist">{{ checklist }}</pre>
        <button v-if="checklist" class="btn btn-sm" type="button" @click="copyMissing">
          <Copy :size="13" /> {{ tr('复制缺项清单给部署人员') }}
        </button>
      </div>
      <form v-else-if="settings" @submit.prevent="send">
        <label class="field">{{ tr('收件邮箱') }}
          <input v-model.trim="email" class="input" type="email" required maxlength="254" :disabled="busy" :placeholder="tr('请输入可查收的邮箱')" />
        </label>
        <button class="btn btn-primary" type="submit" :disabled="busy || !email"><Send :size="14" /> {{ tr('发送测试邮件') }}</button>
        <p class="hint">{{ adminSession.mode === 'demo' ? demoHints.mail : tr('每次发送 1 封。') }}
          <template v-if="settings.hourlyLimit != null">{{ tr('每小时上限 {0} 封。', settings.hourlyLimit) }}</template>
        </p>
      </form>
      <p v-else-if="busy" role="status">{{ tr('正在读取配置…') }}</p>
      <p v-if="error" class="alert alert-danger" role="alert">{{ error }}</p>
      <p v-if="notice" class="alert alert-info" role="status">{{ notice }}</p>
    </div>
  </section>
</template>

<style scoped>
form { display: flex; flex-wrap: wrap; align-items: end; gap: 10px; max-width: 640px; }
label { flex: 1 1 260px; margin: 0; }
.hint { width: 100%; margin: 0; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
