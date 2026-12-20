<script setup>
import { computed, ref, watch } from 'vue'
import { Building2, BriefcaseBusiness, Check, LayoutGrid, Store } from 'lucide-vue-next'
import { adminSession, controlApi, hasPerm } from '../../api/client.js'
import { tr } from '../../i18n/index.js'
import { sitePresets } from '../../utils/navigation.js'

defineProps({ welcome: Boolean })
const emit = defineEmits(['later', 'toast', 'preferences'])
const options = computed(sitePresets)
const icons = { internal: Building2, b2b: BriefcaseBusiness, b2c: Store, full: LayoutGrid }
const selected = ref(adminSession.sitePreset)
const busy = ref(false)
const error = ref('')
watch(() => adminSession.sitePreset, value => { selected.value = value })

async function save() {
  if (!hasPerm('operations') || busy.value || selected.value === adminSession.sitePreset) return
  busy.value = true
  error.value = ''
  try {
    if (await controlApi.saveSitePreset(selected.value)) emit('toast', tr('已更新站点默认场景。'))
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="card scenario">
    <h2>{{ welcome ? tr('如何使用这个站点？') : tr('站点默认场景') }}</h2>
    <p class="sub">{{ tr('场景决定管理员看到的菜单顺序、首页重点和使用指引，不改变权限、模型授权或计费。') }}</p>
    <div class="choices" role="radiogroup" :aria-label="tr('站点默认场景')">
      <label v-for="option in options" :key="option.id" :class="{ selected: selected === option.id }">
        <input v-model="selected" type="radio" name="site-preset" :value="option.id" :disabled="busy || !hasPerm('operations')" />
        <strong><component :is="icons[option.id]" :size="17" />{{ option.label }}<Check v-if="selected === option.id" :size="15" /></strong>
        <span>{{ option.note }}</span>
      </label>
    </div>
    <div v-if="error" class="alert alert-danger" role="alert">{{ error }}</div>
    <footer>
      <button v-if="!welcome" type="button" class="btn" @click="emit('preferences')">{{ tr('我的导航偏好') }}</button>
      <span class="sub">{{ welcome ? tr('稍后可在系统设置的「导航管理」中更改。') : tr('个人偏好只保存在当前浏览器。') }}</span>
      <template v-if="hasPerm('operations')">
        <button v-if="welcome" type="button" class="btn btn-ghost" :disabled="busy" @click="emit('later')">{{ tr('稍后设置') }}</button>
        <button class="btn btn-primary" type="button" :disabled="busy || !selected || selected === adminSession.sitePreset" @click="save">
          {{ busy ? tr('保存中…') : tr('应用到站点') }}
        </button>
      </template>
    </footer>
  </section>
</template>

<style scoped>
.scenario { padding: 18px 20px; margin-bottom: 16px; }
.scenario h2 { font-size: 17px; margin: 0; }
.scenario p { margin: 5px 0 0; }
.choices { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; margin: 15px 0; }
.choices label { display: block; position: relative; padding: 12px; border: 1px solid var(--border); border-radius: 10px; cursor: pointer; }
.choices label:has(input:disabled) { cursor: default; }
.choices input { position: absolute; opacity: 0; width: 1px; height: 1px; }
.choices label:focus-within { outline: 2px solid var(--accent); outline-offset: 2px; }
.choices label.selected { border-color: var(--accent); background: var(--accent-soft); color: var(--accent); }
.choices strong, footer { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.choices strong { font-size: 14px; }
.choices span { display: block; margin-top: 7px; font-size: 12.5px; line-height: 1.55; color: var(--text-secondary); }
footer .sub { margin-right: auto; }
@media (max-width: 1100px) { .choices { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 540px) { .choices { grid-template-columns: 1fr; } }
</style>
