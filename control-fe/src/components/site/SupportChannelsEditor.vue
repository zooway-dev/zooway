<script setup>
import { computed, nextTick, ref, shallowReactive, shallowRef, useId } from 'vue'
import { ArrowDown, ArrowUp, ChevronDown, Crop, Headset, Plus, Trash2, Undo2, Upload } from 'lucide-vue-next'
import { tr } from '../../i18n/index.js'
import { channelDraft, channelLimit, compressSupportImage, savedSupportImage, validateImageBudget } from '../../utils/supportChannels.js'
import { supportSchemes } from '../../../../common-fe/src/utils/supportMedia.js'
import ChannelThumbnail from './ChannelThumbnail.vue'
import SupportImageCropper from './SupportImageCropper.vue'
import { ElButton, ElCheckbox, ElInput } from '../../utils/ui.js'

defineProps({ disabled: Boolean })
const channels = defineModel({ type: Array, required: true })
const busy = defineModel('busy', { type: Boolean, required: true })
const editing = ref(null)
const contactId = useId()
const issue = ref('')
const selected = computed(() => channels.value.find(row => row.key === editing.value))
// Draft-only sources follow the row when reordered and never enter the settings payload.
const originals = shallowReactive(new WeakMap())
const crop = shallowRef(null)

function toggle(row) {
  issue.value = ''
  editing.value = editing.value === row.key ? null : row.key
}

async function add() {
  if (channels.value.length >= channelLimit) return
  const row = { ...channelDraft(), key: Symbol() }
  channels.value.push(row)
  toggle(row)
  await nextTick()
  document.getElementById('support-channel-name')?.focus()
}

function move(index, offset) {
  const [item] = channels.value.splice(index, 1)
  channels.value.splice(index + offset, 0, item)
}

function remove(index) {
  const [removed] = channels.value.splice(index, 1)
  if (editing.value === removed.key) toggle(removed)
}

function upload(event, row) {
  const file = event.target.files[0]
  event.target.value = ''
  if (file) setImage(row, { file })
}

function editCrop(row) {
  issue.value = ''
  try {
    const source = originals.get(row) ?? { file: savedSupportImage(row.imageUrl), full: row.imageUrl }
    crop.value = { row, source }
  } catch (error) {
    issue.value = error.message
  }
}

function clearImage(row) {
  originals.delete(row)
  row.imageUrl = ''
  issue.value = ''
}

async function setImage(row, source, area = null) {
  if (busy.value) return
  busy.value = true
  issue.value = ''
  try {
    const imageUrl = !area && source.full ? source.full : await compressSupportImage(source.file, area)
    validateImageBudget(channels.value.map(other => other === row ? { imageUrl } : other))
    originals.set(row, { file: source.file, full: source.full ?? imageUrl, area })
    row.imageUrl = imageUrl
    crop.value = null
  } catch (error) {
    issue.value = error instanceof DOMException ? tr('图片无法读取，请重新选择。') : error.message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <fieldset class="support-editor" :disabled="disabled || busy">
    <div class="support-heading">
      <h3><Headset :size="15" /> {{ tr('支持渠道') }} <small>{{ channels.length }} / {{ channelLimit }}</small></h3>
      <ElButton class="btn btn-sm" :disabled="channels.length >= channelLimit" @click="add">
        <Plus :size="14" /> {{ tr('添加渠道') }}
      </ElButton>
    </div>
    <p class="hint">{{ tr('门户顶栏按此顺序展示渠道。关闭“对游客可见”后，仅登录用户可见。未添加时隐藏入口。') }}</p>
    <div v-for="(row, i) in channels" :key="row.key" class="contact" :class="{ expanded: selected === row }">
      <div class="contact-head">
        <ElButton class="btn btn-ghost summary" :aria-expanded="selected === row" :aria-controls="contactId + '-' + i" @click="toggle(row)">
          <ChannelThumbnail :value="row.imageUrl" />
          <span>{{ row.name || tr('新渠道') }}</span>
          <ChevronDown :size="14" />
        </ElButton>
        <ElCheckbox v-model="row.guestVisible" class="visibility" :disabled="disabled || busy">
          {{ tr('对游客可见') }}
        </ElCheckbox>
        <div class="actions">
          <ElButton class="btn btn-sm btn-icon btn-ghost" :disabled="!i" :aria-label="tr('上移')" @click="move(i, -1)"><ArrowUp :size="15" /></ElButton>
          <ElButton class="btn btn-sm btn-icon btn-ghost" :disabled="i === channels.length - 1" :aria-label="tr('下移')" @click="move(i, 1)"><ArrowDown :size="15" /></ElButton>
          <ElButton class="btn btn-sm btn-icon btn-ghost delete" :aria-label="tr('删除')" @click="remove(i)"><Trash2 :size="14" /></ElButton>
        </div>
      </div>
      <div v-if="selected === row" :id="contactId + '-' + i" class="contact-fields form-grid">
        <div class="field">
          <label for="support-channel-name">{{ tr('渠道名称') }} *</label>
          <ElInput id="support-channel-name" v-model="row.name" :maxlength="32" required :disabled="disabled || busy" :placeholder="tr('例如，售前咨询')" />
        </div>
        <div class="field">
          <label for="support-channel-note">{{ tr('说明') }}</label>
          <ElInput id="support-channel-note" v-model="row.note" :maxlength="120" :disabled="disabled || busy" :placeholder="tr('群号、账号或值班时间')" />
        </div>
        <div class="field form-wide">
          <label :for="row.imageUrl.startsWith('data:') ? 'channel-file' : 'support-channel-image'">{{ tr('渠道图片') }}</label>
          <div class="image-row">
            <template v-if="row.imageUrl.startsWith('data:')">
              <ElButton class="btn btn-sm crop-image" @click="editCrop(row)"><Crop :size="13" />{{ tr('裁剪') }}</ElButton>
              <ElButton v-if="originals.get(row)?.area" class="btn btn-sm restore-image" @click="setImage(row, originals.get(row))"><Undo2 :size="13" />{{ tr('恢复整图') }}</ElButton>
              <ElButton class="btn btn-sm remove-image" @click="clearImage(row)">{{ tr('移除图片') }}</ElButton>
            </template>
            <ElInput v-else id="support-channel-image" v-model.trim="row.imageUrl" :maxlength="2048" :disabled="disabled || busy" :placeholder="tr('图片网址或站内路径')" />
            <input id="channel-file" class="file" type="file" accept="image/png,image/jpeg,image/webp" @change="upload($event, row)" />
            <label for="channel-file" class="btn btn-sm"><Upload :size="13" />{{ busy ? tr('正在压缩…') : tr('上传图片') }}</label>
          </div>
          <div class="hint">{{ tr('建议上传 PNG、JPEG 或 WebP，原图最多 10 MiB。可裁剪二维码，保存时只保留压缩图。') }}</div>
          <div class="hint">{{ tr('压缩后每张图片最多 128 KiB，合计最多 512 KiB。') }}</div>
          <div class="hint">{{ tr('图片网址和站内路径每张最多 512 KiB。外链需允许后台和门户跨域读取。') }}</div>
          <div v-if="issue && !crop" role="alert" class="issue">{{ issue }}</div>
        </div>
        <div class="field form-wide">
          <label for="support-channel-link">{{ tr('跳转链接') }}</label>
          <ElInput id="support-channel-link" v-model.trim="row.linkUrl" :maxlength="2048" :disabled="disabled || busy" :placeholder="tr('留空时仅展示，不可点击')" />
          <div class="hint">{{ tr('网页将在新窗口打开。客户端链接直接唤起应用。') }}</div>
          <div class="hint schemes">{{ supportSchemes.join(' · ') }}</div>
        </div>
      </div>
    </div>
  </fieldset>
  <SupportImageCropper v-if="crop" :file="crop.source.file" :initial="crop.source.area" :busy="busy" :issue="issue"
    @cancel="crop = null; issue = ''" @apply="setImage(crop.row, crop.source, $event)" />
</template>

<style scoped>
.support-editor { border: 0; border-top: 1px solid var(--border); padding: var(--space-5) 0 0; margin: 0; min-width: 0; }
.support-heading, .support-heading h3, .contact-head, .actions, .image-row { display: flex; align-items: center; gap: var(--space-3); }
.support-heading { justify-content: space-between; flex-wrap: wrap; }
.support-heading h3 { font-size: var(--font-size-14); margin: 0; }
small, .hint, .issue { font-size: var(--font-size-12); color: var(--text-muted); font-weight: var(--weight-regular); line-height: 1.5; }
.hint { margin: var(--space-2) 0; }
.contact { border: 1px solid var(--border); border-radius: var(--radius-md); margin-top: var(--space-3); }
.contact.expanded { border-color: var(--border-strong); }
.contact-head { padding: var(--space-3); flex-wrap: wrap; }
.summary { flex: 1 1 140px; min-width: 0; height: auto; padding: var(--space-1) var(--space-2); justify-content: flex-start; color: var(--text); }
.summary span { overflow-wrap: anywhere; white-space: normal; line-height: 1.5; }
.summary[aria-expanded="true"] svg { transform: rotate(180deg); }
.visibility { --el-checkbox-font-size: var(--font-size-12); }
.actions { gap: var(--space-1); margin-left: auto; }
.delete:hover, .issue { color: var(--danger); }
.contact-fields { padding: var(--space-5); border-top: 1px solid var(--border-subtle); }
.image-row { flex-wrap: wrap; }
.image-row .el-input { flex: 1 1 180px; width: auto; min-width: 0; }
.image-row label { cursor: pointer; }
.file { width: 1px; height: 1px; position: absolute; clip-path: inset(50%); }
.file:focus-visible + label { outline: 2px solid var(--accent); outline-offset: 2px; }
.schemes { overflow-wrap: anywhere; }
@media (width < 600px) {
  .summary { flex-basis: 100%; }
}
</style>
