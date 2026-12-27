<script setup>
import { computed, ref, watch } from 'vue'
import { ArrowLeft, BriefcaseBusiness, Building2, Check, LayoutGrid, Store } from 'lucide-vue-next'
import { adminSession, controlApi } from '../../api/client.js'
import { tr } from '../../i18n/index.js'
import { sitePresetChange, sitePresets } from '../../utils/navigation.js'
import { ElAlert, ElButton } from '../../utils/ui.js'

const props = defineProps({
  welcome: Boolean,
  showBack: Boolean,
})
const emit = defineEmits(['later', 'toast', 'applied', 'back'])
const options = computed(() => {
  const choices = sitePresets()
  if (!props.welcome) return choices
  const welcomeCopy = {
    internal: {
      label: tr('公司内部员工'),
      note: tr('给团队与部门使用，只统计用量和采购成本，不收费。'),
    },
    b2c: {
      label: tr('个人付费用户'),
      note: tr('开放自助注册与在线充值，按实际用量扣费。'),
    },
    b2b: {
      label: tr('签约客户'),
      note: tr('按客户管理合同价、授信额度与交付成本。'),
    },
  }
  return Object.entries(welcomeCopy).map(([id, copy]) => ({
    ...choices.find(item => item.id === id),
    ...copy,
  }))
})
const icons = { internal: Building2, b2b: BriefcaseBusiness, b2c: Store, full: LayoutGrid }
function currentChoice() {
  return options.value.some(item => item.id === adminSession.sitePreset) ? adminSession.sitePreset : ''
}
const selected = ref(currentChoice())
const editable = computed(() => controlApi.canEditSiteNavigation())
const busy = ref(false)
const error = ref('')
watch(() => adminSession.sitePreset, () => { selected.value = currentChoice() })

async function save() {
  if (busy.value) return
  if (props.welcome && !editable.value) {
    emit('applied')
    return
  }
  if (!editable.value || !selected.value) return
  if (selected.value === adminSession.sitePreset) {
    if (props.welcome) emit('applied')
    return
  }
  busy.value = true
  error.value = ''
  try {
    if (await controlApi.saveSitePreset(selected.value)) {
      emit('toast', tr('已更新站点默认场景。'))
      emit('applied')
    }
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <section class="card scenario" :class="{ 'scenario-welcome': welcome }">
    <div class="scenario-head">
      <h2>{{ welcome ? tr('准备把模型提供给谁？') : tr('站点默认场景') }}</h2>
      <p class="sub">
        {{ welcome
          ? tr('决定全站默认首页与精简菜单，可在设置中更改，不会自动开放模型。')
          : tr('这会调整全站的默认菜单和首页。不会发布模型、授权用户或改变已有计费规则。') }}
      </p>
    </div>
    <div class="choices" :class="{ welcome }" role="radiogroup" :aria-label="tr('站点默认场景')">
      <label v-for="option in options" :key="option.id" class="choice-card" :class="{ selected: selected === option.id }">
        <input v-model="selected" type="radio" name="site-preset" :value="option.id" :disabled="busy || !editable" />
        <span class="choice-top">
          <span class="choice-icon" aria-hidden="true">
            <component :is="icons[option.id]" :size="17" :stroke-width="1.8" />
          </span>
          <span class="choice-radio" aria-hidden="true">
            <Check v-if="selected === option.id" :size="12" :stroke-width="2.6" />
          </span>
        </span>
        <strong>{{ option.label }}</strong>
        <span class="choice-note">{{ option.note }}</span>
      </label>
    </div>
    <p v-if="selected && adminSession.sitePreset && selected !== adminSession.sitePreset" class="sub" role="status">
      {{ sitePresetChange(adminSession.sitePreset, selected) }}
      {{ tr('只有企业内部自建场景可新建内部部门。既有团队的结算方式不变。') }}
    </p>
    <p v-else-if="!welcome && !selected && adminSession.sitePreset === 'solo'" class="sub">{{ tr('当前沿用个人自用场景，选择并应用其他场景后将无法切回。') }}</p>
    <ElAlert v-if="error" class="scenario-alert" type="error" :closable="false" show-icon role="alert">
      {{ error }}
    </ElAlert>
    <footer>
      <div v-if="welcome" class="footer-left">
        <ElButton v-if="showBack" :disabled="busy" @click="emit('back')">
          <ArrowLeft :size="14" aria-hidden="true" />
          <span>{{ tr('上一步') }}</span>
        </ElButton>
        <span class="sub">
          {{ !editable ? tr('仅运维管理员可更改站点默认场景。') : selected ? tr('稍后可在系统设置的「导航管理」中更改。') : tr('选择一项后即可进入工作台。') }}
        </span>
      </div>
      <ElButton
        v-if="welcome"
        type="primary"
        :disabled="busy || (editable && !selected)"
        @click="save"
      >
        {{ busy ? tr('保存中…') : tr('进入工作台') }}
      </ElButton>
      <ElButton
        v-else-if="editable"
        type="primary"
        :disabled="busy || !selected || selected === adminSession.sitePreset"
        @click="save"
      >
        {{ busy ? tr('保存中…') : tr('应用') }}
      </ElButton>
    </footer>
  </section>
</template>

<style scoped>
.scenario {
  min-width: 0;
  padding: 20px 22px;
  margin-bottom: 16px;
}
.scenario-welcome {
  padding: 22px 26px;
  border-radius: 14px;
  margin-bottom: 0;
  min-height: var(--wizard-card-height, 400px);
  display: flex;
  flex-direction: column;
}
.scenario-head h2 {
  font-size: 16.5px;
  font-weight: 650;
  letter-spacing: -0.015em;
  margin: 0;
}
.scenario-head p {
  margin: 5px 0 0;
}

.choices {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
  margin: 16px 0 18px;
}
.choices:not(.welcome) .choice-card {
  min-width: 0;
  padding-inline: 12px;
  overflow-wrap: anywhere;
}
.choices.welcome {
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  margin: 12px 0;
}
.choices.welcome .choice-card {
  padding: 11px 15px;
}
.choices.welcome .choice-top {
  margin-bottom: 7px;
}
.choices.welcome .choice-icon {
  width: 28px;
  height: 28px;
}
.choice-card {
  display: flex;
  flex-direction: column;
  position: relative;
  padding: 14px 15px;
  border: 1.5px solid var(--border);
  border-radius: 11px;
  background: var(--surface);
  cursor: pointer;
  transition: border-color var(--dur-fast) var(--ease-apple), background-color var(--dur-fast) var(--ease-apple), box-shadow var(--dur-fast) var(--ease-apple);
}
.choice-card:hover:not(:has(input:disabled)) {
  border-color: rgba(0, 113, 227, 0.35);
  background: rgba(0, 113, 227, 0.02);
}
.choice-card:has(input:disabled) {
  cursor: default;
}
.choice-card input {
  position: absolute;
  opacity: 0;
  width: 1px;
  height: 1px;
}
.choice-card:focus-within {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}
.choice-card.selected {
  border-color: var(--accent);
  background: var(--accent-soft);
  box-shadow: 0 0 0 3px rgba(0, 113, 227, 0.08);
}

.choice-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}
.choice-icon {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  display: inline-grid;
  place-items: center;
  background: var(--surface-subtle);
  border: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  transition: background-color var(--dur-fast) var(--ease-apple), color var(--dur-fast) var(--ease-apple), border-color var(--dur-fast) var(--ease-apple);
}
.choice-card.selected .choice-icon {
  background: rgba(0, 113, 227, 0.14);
  border-color: rgba(0, 113, 227, 0.22);
  color: var(--accent);
}
.choice-radio {
  width: 18px;
  height: 18px;
  border-radius: 999px;
  border: 1.5px solid var(--border-strong);
  display: inline-grid;
  place-items: center;
  background: var(--surface);
  color: #ffffff;
  transition: background-color var(--dur-fast) var(--ease-apple), border-color var(--dur-fast) var(--ease-apple);
}
.choice-card.selected .choice-radio {
  background: var(--accent);
  border-color: var(--accent);
}

.choice-card strong {
  font-size: 14px;
  font-weight: 600;
  color: var(--text);
  line-height: 1.35;
}
.choice-card.selected strong {
  color: var(--accent-soft-text);
}
.choice-note {
  display: block;
  margin-top: 5px;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--text-secondary);
}

.scenario-alert {
  margin-bottom: 14px;
}

footer {
  margin-top: auto;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 12px;
  flex-wrap: wrap;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
}
.footer-left {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 12px;
  margin-right: auto;
}

@media (max-width: 1100px) {
  .choices {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 640px) {
  .scenario-welcome {
    min-height: 0;
    padding: 18px;
  }
  .choices, .choices.welcome {
    grid-template-columns: 1fr;
  }
}
</style>
