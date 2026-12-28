<script setup>
import { computed, ref, watch } from 'vue'
import { ArrowUpRight, RotateCcw, Search, SlidersHorizontal, X } from 'lucide-vue-next'
import { locale, tr } from '../../i18n/index.js'
import { ElAlert, ElButton, ElDialog, ElDisclosure, ElInput, ElSegmented, ElSwitch } from '../../utils/ui.js'
import NavigationChoices from './NavigationChoices.vue'
import { featureIndex, rejectSearch, searchFeatures, searchRequestId } from '../../utils/featureSearch.js'
import { defaultSiteNavigation, effectiveNavigation } from '../../utils/navigation.js'
import { enabledPackages, packageOptions, workspaceLayout } from '../../utils/workspace.js'

const props = defineProps({
  groups: { type: Array, default: () => [] },
  preferences: { type: Object, required: true },
  siteDefaults: { type: Object, default: () => defaultSiteNavigation() },
  siteGroups: { type: Array, default: () => [] },
  preset: { type: String, default: '' },
  syncState: { type: Object, default: null },
  legacyNavigation: { type: Object, default: null },
  canConfigure: Boolean,
  canConfigureSite: Boolean,
  canTrace: Boolean,
  traces: { type: Array, default: () => [] },
  inline: Boolean,
})
const emit = defineEmits([
  'close', 'navigate', 'sync',
  'pin', 'hide', 'fold', 'restore',
  'site-pin', 'site-hide', 'site-fold', 'site-restore',
])

const scope = ref('personal') // 'personal' | 'site'
watch(() => props.canConfigureSite, allowed => {
  if (!allowed) scope.value = 'personal'
})

const scopeOptions = computed(() => [
  { value: 'personal', label: tr('我的导航偏好') },
  { value: 'site', label: tr('站点全局默认') },
])

const query = ref('')
const search = ref(null)
const visible = ref(true)
const rejected = ref(false)
const selected = ref(0)
const index = computed(() => featureIndex(props.groups))
const searching = computed(() => rejected.value || !!query.value.trim())
const results = computed(() => {
  if (props.inline || rejected.value) return []
  if (!searching.value) return index.value
  const requestId = props.canTrace && searchRequestId(query.value, props.traces)
  if (requestId) {
    const trace = index.value.find(entry => entry.item.id === 'observability')
    return trace ? [{ ...trace, requestId }] : []
  }
  return searchFeatures(index.value, query.value)
})
const current = computed(() => results.value[selected.value])
const announcement = computed(() => {
  if (rejected.value) return tr('请只输入一行内容，勿粘贴密钥或整段日志。')
  if (!current.value) return props.canTrace ? tr('没有匹配的功能。按请求号查询时，请粘贴完整的 UUIDv7。') : tr('没有匹配的功能')
  return tr('共 {0} 项，当前第 {1} 项，{2}', results.value.length, selected.value + 1, current.value.item.label)
})

function focusSearch() {
  search.value?.focus()
}
function focusOnOpen() {
  // ElDialog moves focus to its container on the next tick after open-auto-focus.
  requestAnimationFrame(focusSearch)
}
defineExpose({ focusSearch })

watch(results, () => { selected.value = 0 }, { flush: 'sync' })
watch([results, selected], ([options, index]) => {
  if (options.length) document.getElementById('feature-option-' + index)?.scrollIntoView({ block: 'nearest' })
}, { flush: 'post' })

function updateQuery(value) {
  rejected.value = rejectSearch(value)
  query.value = rejected.value ? '' : value
}

function paste(event) {
  // An input flattens line breaks before emitting input. Check user-initiated paste first.
  const text = event.clipboardData?.getData('text/plain')
  if (text && rejectSearch(text)) {
    event.preventDefault()
    updateQuery(text)
  }
}

function onSearchKey(event) {
  if (event.isComposing || event.keyCode === 229 || !current.value) return
  if (event.key === 'Enter') {
    event.preventDefault()
    if (!event.repeat) choose(current.value)
  } else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
    event.preventDefault()
    const count = results.value.length
    selected.value = (selected.value + (event.key === 'ArrowDown' ? 1 : -1) + count) % count
  }
}

// Dispatch only after the dialog and its focus trap have closed.
let pending
function choose({ item, requestId }) {
  if (!visible.value || !item || item.unavailable) return
  pending = { id: item.id, requestId }
  visible.value = false
}

function closedDialog() {
  emit('close', pending)
}

const isSiteScope = computed(() => props.inline && props.canConfigureSite && scope.value === 'site')
const options = computed(packageOptions)
const switches = computed(() => enabledPackages(props.preset, props.siteDefaults, isSiteScope.value ? null : props.preferences))
const visibleGroups = computed(() => {
  const groups = isSiteScope.value && props.siteGroups.length ? props.siteGroups : props.groups
  return workspaceLayout(groups, props.preset, switches.value)
})
const closed = ref('')
watch(scope, () => { closed.value = '' })
function togglePackage(id, enabled) {
  closed.value = enabled ? '' : id
  emit('sync', { scope: scope.value, type: 'package', id, enabled })
}
const sync = computed(() => props.syncState?.[scope.value])
const unavailable = computed(() => Boolean(sync.value && !sync.value.confirmed))
const resetOptions = computed(() => [
  { id: 'packages', label: tr('扩展能力跟随站点'), active: Boolean(props.preferences.packages) },
  { id: 'pins', label: tr('置顶跟随站点'), active: props.preferences.customPins },
  { id: 'hidden', label: tr('隐藏项跟随站点'), active: props.preferences.customHidden },
  { id: 'folds', label: tr('分组展开跟随站点'), active: props.preferences.customFolds || Object.keys(props.preferences.folds || {}).length },
].filter(option => option.active))

function syncAction(type, id) {
  emit('sync', { scope: scope.value, type, id })
}

function describe(value) {
  const groups = visibleGroups.value
  const items = groups.flatMap(group => group.items)
  const separator = locale.value === 'en' ? ', ' : '、'
  const names = ids => ids?.map(id => items.find(item => item.id === id)?.label).filter(Boolean).join(separator)
  const describeIds = ids => ids ? names(ids) || tr('无') : tr('跟随站点')
  const folds = groups.filter(group => Object.hasOwn(value.folds || {}, group.id))
    .map(group => value.folds[group.id] ? tr('折叠{0}', group.title) : tr('展开{0}', group.title))
  const packages = options.value.filter(item => Object.hasOwn(value.packages || {}, item.id))
    .map(item => value.packages[item.id] ? tr('显示{0}', item.label) : tr('隐藏{0}', item.label))
  const layout = tr('置顶 {0} · 隐藏 {1} · 分组 {2}', describeIds(value.pins), describeIds(value.hidden),
    folds.join(separator) || (isSiteScope.value ? tr('按场景') : tr('跟随站点')))
  return [layout, ...packages].join(' · ')
}

const draftDescription = computed(() => isSiteScope.value ? describe(props.siteDefaults) : describe({
  pins: props.preferences.customPins ? props.preferences.pins : undefined,
  hidden: props.preferences.customHidden ? props.preferences.hidden : undefined,
  folds: props.preferences.folds,
  packages: props.preferences.packages,
}))
const personalEffective = computed(() => effectiveNavigation(props.preferences, props.siteDefaults))
const activeState = computed(() => (isSiteScope.value ? (props.siteDefaults || defaultSiteNavigation()) : personalEffective.value))
const personalHasOverrides = computed(() => resetOptions.value.length > 0)
const siteHasCustom = computed(() =>
  Boolean(props.siteDefaults?.packages || props.siteDefaults?.pins?.length || props.siteDefaults?.hidden?.length || Object.keys(props.siteDefaults?.folds || {}).length),
)

function open(id, filter) {
  emit('navigate', id, filter)
}

function onTogglePin(id) {
  emit(isSiteScope.value ? 'site-pin' : 'pin', id)
}

function onToggleHide(id) {
  emit(isSiteScope.value ? 'site-hide' : 'hide', id)
}

function onToggleFold(group) {
  emit(isSiteScope.value ? 'site-fold' : 'fold', group)
}

function onRestore() {
  emit(isSiteScope.value ? 'site-restore' : 'restore')
}
</script>

<template>
  <!-- Inline Card Mode: embedded directly under Settings -> Navigation -->
  <section v-if="inline" class="card nav-prefs-card" :aria-label="tr('导航偏好配置')">
    <header class="card-header nav-prefs-head">
      <div>
        <h2 class="u-inline-row-group">
          <SlidersHorizontal :size="15" class="u-accent" />
          <span>{{ isSiteScope ? tr('站点全局默认导航') : tr('我的导航偏好') }}</span>
        </h2>
        <div class="sub">
          <template v-if="isSiteScope">
            {{ tr('为全站管理员设置默认置顶、默认隐藏项与分组展开状态；每位管理员仍可在「我的导航偏好」中独立覆盖。') }}
          </template>
          <template v-else>
            {{ tr('自定义当前账号的侧栏置顶、隐藏项与分组展开状态；未改动的项目自动继承站点全局默认。隐藏菜单不影响访问权限。') }}
          </template>
        </div>
      </div>
      <div class="nav-prefs-controls">
        <ElSegmented
          v-if="canConfigureSite"
          v-model="scope"
          size="small"
          :options="scopeOptions"
          :aria-label="tr('导航配置作用域')"
        />
        <ElButton size="small" text
          class="btn btn-sm btn-ghost"
          native-type="button"
          :disabled="unavailable || (isSiteScope ? !siteHasCustom : !personalHasOverrides)"
          @click="onRestore"
        >
          <RotateCcw :size="13" />
          <span>{{ isSiteScope ? tr('重置全局默认') : tr('恢复为站点默认') }}</span>
        </ElButton>
      </div>
    </header>
    <div class="card-body">
      <ElAlert v-if="sync?.error || unavailable" class="nav-conflict" type="warning" :closable="false" show-icon role="alert">
        <div class="nav-conflict-body">
          <strong>{{ sync.error || tr('尚未读取导航设置，请先重试。') }}</strong>
          <template v-if="sync.latest">
            <div>{{ tr('服务器设置 · {0}', describe(sync.latest)) }}</div>
            <div>{{ tr('我的草稿 · {0}', draftDescription) }}</div>
            <div class="nav-prefs-controls">
              <ElButton size="small" class="btn btn-sm" native-type="button" :disabled="sync.saving" @click="syncAction('discard')">{{ tr('采用服务器设置') }}</ElButton>
              <ElButton size="small" type="primary" class="btn btn-sm btn-primary" native-type="button" :disabled="sync.saving" @click="syncAction('retry')">{{ tr('保存我修改的项目') }}</ElButton>
            </div>
          </template>
          <ElButton size="small" v-else native-type="button" class="btn btn-sm" :disabled="sync.saving" @click="syncAction('reload')">{{ tr('重新读取导航') }}</ElButton>
        </div>
      </ElAlert>
      <div v-else-if="sync" class="nav-sync sub" role="status">
        <span>{{ isSiteScope ? tr('自动保存。全站管理员下次刷新时生效，个人偏好保留。') : tr('自动保存到本人账号，其他设备刷新后同步。') }}</span>
        <strong v-if="sync.saving">{{ tr('正在保存导航…') }}</strong>
        <strong v-else-if="sync.saved">{{ tr('导航已保存') }}</strong>
      </div>
      <div v-if="!isSiteScope && !unavailable && !sync?.error && (legacyNavigation || resetOptions.length)" class="nav-prefs-controls nav-reset">
        <ElButton size="small" v-if="legacyNavigation" native-type="button" class="btn btn-sm" :disabled="sync?.saving" @click="syncAction('import')">
          {{ tr('导入本机旧偏好') }}
        </ElButton>
        <ElButton size="small" text v-for="option in resetOptions" :key="option.id" class="btn btn-ghost btn-sm" native-type="button" @click="syncAction('inherit', option.id)">
          {{ option.label }}
        </ElButton>
      </div>
      <section v-if="!unavailable" class="package-grid" :aria-label="tr('扩展能力')">
        <p class="sub">{{ tr('开关只控制菜单和表单显示，不改变访问权限或正在运行的规则。') }}</p>
        <div v-for="option in options" :key="option.id" class="package-row" :data-package="option.id">
          <div>
            <strong>{{ option.label }}</strong>
            <div class="sub">{{ option.note }}</div>
            <div v-if="closed === option.id && !switches[option.id]" role="status" class="package-note">
              {{ tr('相关入口已隐藏。已生效的策略仍会执行，重新打开即可查看。') }}
            </div>
          </div>
          <ElSwitch :model-value="switches[option.id]" :aria-label="option.label"
            :disabled="!!sync?.error" @change="togglePackage(option.id, $event)" />
        </div>
      </section>
      <ElDisclosure v-if="!unavailable" class="arrange-links" :title="tr('调整菜单置顶、隐藏和展开方式')">
        <NavigationChoices :groups="visibleGroups" :state="activeState"
          @open="item => open(item.route || item.id, item.tab ? { tab: item.tab } : undefined)"
          @pin="onTogglePin" @hide="onToggleHide" @fold="onToggleFold" />
      </ElDisclosure>
    </div>
  </section>

  <ElDialog v-else v-model="visible" append-to-body :title="tr('全部功能')" class="all-features"
    width="var(--dialog-md)" top="8vh" :show-close="false"
    @open-auto-focus="focusOnOpen" @closed="closedDialog">
    <template #header>
      <div class="feature-header">
        <h2>{{ tr('全部功能') }}</h2>
        <ElButton text size="small" class="btn btn-sm btn-ghost btn-icon" :aria-label="tr('关闭')" @click="visible = false">
          <X :size="16" />
        </ElButton>
      </div>
    </template>
    <ElInput ref="search" :model-value="query" container-role="combobox" aria-autocomplete="list" autocomplete="off" clearable
      :aria-label="tr('搜索功能')" aria-expanded="true" aria-controls="feature-results"
      :aria-activedescendant="current ? 'feature-option-' + selected : undefined" :spellcheck="false"
      :placeholder="canTrace ? tr('输入页面名称或完整的 UUIDv7 请求号') : tr('输入页面名称')"
      @update:model-value="updateQuery" @paste="paste" @keydown="onSearchKey">
      <template #prefix><Search :size="16" aria-hidden="true" /></template>
    </ElInput>
    <div class="feature-announcement" role="status" aria-live="polite">{{ announcement }}</div>
    <div id="feature-results" class="feature-scroll" role="listbox" :aria-label="tr('搜索结果')">
      <div v-if="!current" class="feature-empty" aria-hidden="true">{{ announcement }}</div>
      <div v-for="(result, i) in results" :id="'feature-option-' + i" :key="result.item.id"
        role="option" class="feature-option" :aria-selected="i === selected" @mousedown.prevent @click="choose(result)">
        <component :is="result.item.icon" :size="16" aria-hidden="true" />
        <div class="feature-label">
          <span v-if="result.title && result.title !== result.item.label">{{ result.title }} - </span>
          <strong>{{ result.item.label }}</strong>
          <span v-if="result.requestId" class="mono">{{ result.requestId }}</span>
        </div>
        <ArrowUpRight :size="14" aria-hidden="true" />
      </div>
    </div>
    <template v-if="canConfigure" #footer>
      <ElButton text class="btn btn-ghost" @click="choose({ item: { id: 'settings.navigation' } })">
        {{ tr('导航与功能') }} <ArrowUpRight :size="14" />
      </ElButton>
    </template>
  </ElDialog>
</template>

<style scoped>
.nav-prefs-head { flex-wrap: wrap; gap: var(--space-3); }
.package-grid { margin-top: var(--space-5); }
.package-grid p { margin: var(--space-2) 0; }
.package-row { display: flex; gap: var(--space-5); justify-content: space-between; align-items: center; padding: var(--space-4) 0; border-bottom: 1px solid var(--border-subtle); }
.package-row .sub, .package-note { margin-top: var(--space-2); }
.package-note { color: var(--text-secondary); font-size: var(--font-size-13); }
.arrange-links { margin-top: var(--space-5); }
.nav-prefs-controls { display: flex; align-items: center; gap: var(--space-3); flex-wrap: wrap; }
.nav-conflict { margin-bottom: var(--space-4); }
.nav-conflict-body { display: grid; gap: var(--space-3); overflow-wrap: anywhere; }
.nav-sync, .nav-reset { display: flex; flex-wrap: wrap; gap: var(--space-3); margin-bottom: var(--space-3); align-items: center; }
.nav-sync strong { color: var(--accent-soft-text); }
.nav-prefs-controls .el-button + .el-button { margin-left: 0; }
.feature-header, .feature-option { display: flex; align-items: center; gap: var(--space-3); }
.feature-header { justify-content: space-between; }
.feature-header h2 { margin: 0; font-size: var(--font-size-16); }
.feature-scroll {
  height: min(420px, max(64px, 84dvh - 204px));
  margin-top: var(--space-3);
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-gutter: stable;
}
.feature-announcement { position: absolute; height: 1px; width: 1px; overflow: hidden; clip-path: inset(50%); }
.feature-empty { padding: var(--space-6) var(--space-3) var(--space-5); color: var(--text-secondary); text-align: center; }
.feature-option { border-radius: var(--radius-sm); padding: var(--space-3); cursor: pointer; overflow-wrap: anywhere; }
.feature-option:hover { background: var(--surface-hover); }
.feature-option[aria-selected="true"] { color: var(--accent-soft-text); background: var(--accent-soft); }
.feature-option strong { font-weight: var(--weight-semibold); }
.feature-label { flex: 1; min-width: 0; line-height: 1.45; }
.feature-label span { color: var(--text-secondary); }
.feature-label .mono { display: block; font-size: var(--font-size-12); }
.feature-option svg { flex-shrink: 0; }
</style>
