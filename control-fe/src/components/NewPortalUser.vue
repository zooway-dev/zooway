<script setup>
import { X } from 'lucide-vue-next'
import { tr } from '../i18n/index.js'
import { ElAlert, ElButton, ElInput } from '../utils/ui.js'

defineProps({ draft: { type: Object, required: true }, embedded: Boolean, department: String, busy: Boolean, error: String })
const emit = defineEmits(['cancel', 'submit'])
</script>

<template>
  <form class="new-portal-user step-reveal" :class="embedded ? 'inline-account' : 'modal-inner'" @submit.prevent="emit('submit')">
    <div class="modal-header">
      <h3>{{ department ? tr('新建员工账号') : tr('创建门户用户') }}</h3>
      <ElButton class="btn btn-ghost btn-sm btn-icon" native-type="button" :aria-label="tr('关闭')" @click="emit('cancel')" :disabled="busy">
        <X :size="16" :stroke-width="1.8" />
      </ElButton>
    </div>
    <div class="modal-body">
      <p v-if="department" class="hint">{{ tr('开户成功后会选中新员工，点击「添加成员」才会加入部门「{0}」。', department) }}</p>
      <p v-else-if="embedded" class="hint">{{ tr('开户成功后会选中新用户，点击「添加成员」才会加入团队。') }}</p>
      <ElAlert v-if="error" type="error" :closable="false" show-icon role="alert">{{ error }}</ElAlert>
      <div class="form-grid">
        <label class="field">{{ tr('登录名') }}<ElInput v-model="draft.login" autocomplete="off" required :maxlength="80" :disabled="busy" /></label>
        <label class="field">{{ tr('初始密码') }}<ElInput v-model="draft.password" autocomplete="new-password" type="password" show-password required :minlength="12" :disabled="busy" /><span class="field-focus-tip">{{ tr('至少 12 位') }}</span></label>
        <label class="field">{{ tr('邮箱') }}<ElInput v-model="draft.email" type="email" :disabled="busy" /><span class="field-focus-tip">{{ tr('可选') }}</span></label>
        <label class="field">{{ tr('手机号') }}<ElInput v-model="draft.phone" class="mono" :placeholder="tr('如：{0}', '+8613800138000')" :disabled="busy" /><span class="field-focus-tip">{{ tr('可选，以 + 开头') }}</span></label>
      </div>
    </div>
    <div class="modal-footer">
      <ElButton class="btn" native-type="button" @click="emit('cancel')" :disabled="busy">{{ tr('取消') }}</ElButton>
      <ElButton class="btn btn-primary" native-type="submit" :disabled="busy">{{ tr('开户') }}</ElButton>
    </div>
  </form>
</template>

<style scoped>
.inline-account { border: 1px solid var(--border); border-radius: var(--radius-md); overflow: hidden; scroll-margin-top: var(--space-4); }
.inline-account .modal-body { overflow: visible; }
</style>
