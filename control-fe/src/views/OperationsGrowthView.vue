<script setup>
import RowDelete from '../components/RowDelete.vue'
import EditorDialog from '../../../common-fe/src/components/EditorDialog.vue'
import { editableDefault, locale, tr } from '../i18n/index.js'
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import {
  Ban,
  Copy,
  Edit3,
  Gift,
  History,
  Mail,
  Megaphone,
  Plus,
  Send,
  X,
} from 'lucide-vue-next'
import { adminSession, controlApi, fmtMoney, fmtTime, hasAnyPerm, hasPerm } from '../api/client.js'
import { addDecimalStrings, formatExactDecimal, formatSummaryMoney, isUnknownSentinel } from '../utils/format.js'
import CatalogPicker from '../components/catalog/CatalogPicker.vue'
import { publicationPage } from '../components/catalog/routingChoices.js'
import { containsModelSecret } from '../components/catalog/catalogOptions.js'
import PaginationBar from '../../../common-fe/src/components/PaginationBar.vue'
import { CURRENCY_OPTIONS, ElAlert, ElButton, ElDatePicker, ElInput, ElOption, ElPopconfirm, ElSegmented, ElSelect, ElTable, ElTableColumn, ElTag, ElTooltip } from '../utils/ui.js'

const props = defineProps({ initialFilter: { type: Object, default: () => ({}) } })
const emit = defineEmits(['toast'])

const canNotify = computed(() => hasPerm('operations'))
const canIssue = computed(() => hasPerm('finance'))
function resolveGrowthTab(raw) {
  if (raw === 'redemptions' && canIssue.value) return 'redemptions'
  if (['inbox', 'changelog', 'announcements'].includes(raw) && canNotify.value) return raw
  return canNotify.value ? 'inbox' : 'redemptions'
}
const activeTab = ref(resolveGrowthTab(props.initialFilter?.tab))
watch(() => props.initialFilter?.tab, next => { activeTab.value = resolveGrowthTab(next) })
const growthPageMeta = computed(() => ({
  inbox: {
    title: tr('站内信推送'),
    subtitle: tr('向全站租户、客户组、指定团队或单个用户定向发送站内通知并跟踪送达与阅读记录。'),
  },
  changelog: {
    title: tr('发布历史'),
    subtitle: tr('维护面向门户客户展示的模型上架、协议更新与价格变更时间线。'),
  },
  announcements: {
    title: tr('平台公告'),
    subtitle: tr('发布与上下线门户顶部横幅公告，向全部或指定范围用户同步重要通知。'),
  },
  redemptions: {
    title: tr('兑换码管理'),
    subtitle: tr('批量生成按币种与面额核算的充值兑换码，查看核销状态与作废过期码。'),
  },
}[activeTab.value]))
const redemptions = ref([])
const redemptionTotal = ref(0)
const redemptionSummary = ref([])
let redemptionLoad = 0
const announcements = ref([])
const inboxCampaigns = ref([])
const changelog = ref([])
const statusFilter = ref('all')
const searchText = ref('')
const page = ref(1)
const pageSize = ref(10)

const inboxDialog = ref(null)
const clDialog = ref(null)
const genDialog = ref(null)
const annDialog = ref(null)

const genModal = reactive({
  prefix: 'LGW',
  label: editableDefault(() => tr('体验活动赠金')),
  amount: '100',
  currency: 'CNY',
  count: 5,
  expireDays: 30,
})

const annModal = reactive({
  id: '',
  title: '',
  level: 'info',
  scope: 'all',
  content: '',
  active: true,
})

const inboxModal = reactive({
  category: 'release',
  kind: '',
  target: null,
  title: '',
  content: '',
})
const sending = ref(false)
const reviewed = ref('')
const draft = computed(() => JSON.stringify([inboxModal.kind, inboxModal.target?.id, inboxModal.target?.name,
  inboxModal.category, inboxModal.title, inboxModal.content]))
const reviewing = computed(() => reviewed.value === draft.value)
const reviewAction = ref(null)
const reviewCancel = ref(null)
const inboxError = ref('')
watch(draft, () => {
  reviewed.value = ''
  inboxError.value = ''
}, { flush: 'sync' })
const targetKinds = computed(() => ({
  all: tr('全站已签约租户'), group: tr('客户组'), team: tr('团队'), user: tr('用户'),
}))
function changeAudience(kind) {
  inboxModal.kind = kind
  inboxModal.target = null
}
const recipient = computed(() => {
  const { kind, target } = inboxModal
  if (kind === 'all') return { id: 'all', name: targetKinds.value.all }
  if (!['group', 'team', 'user'].includes(kind) || !target?.id.startsWith(kind + ':') || target.id.length <= kind.length + 1) return null
  return target
})
const audience = computed(() => {
  const target = recipient.value
  if (!target || target.id === 'all') return target?.name || ''
  return targetKinds.value[inboxModal.kind] + ' · ' + target.name + ' (' + target.id + ')'
})
async function recipientPage(filters) {
  const kind = inboxModal.kind
  const result = await controlApi.listInboxTargets(kind, filters)
  return { ...result, items: result.items
    .filter(({ scope }) => scope.startsWith(kind + ':') && scope.length > kind.length + 1)
    .map(({ scope, label }) => ({ id: scope, name: label })) }
}

const clModal = reactive({
  id: '',
  date: new Date().toISOString().slice(0, 10),
  version: 'v2026.11.5',
  category: 'model',
  title: '',
  summary: '',
  modelsText: '',
  highlightsText: '',
  published: true,
})

const releaseModels = computed({
  get: () => [...new Set(clModal.modelsText.split(',').map(text => text.trim()).filter(Boolean))],
  set: ids => { clModal.modelsText = ids.join(', ') },
})
const redemptionStates = {
  get unused() { return tr('未使用') },
  get redeemed() { return tr('已核销') },
  get revoked() { return tr('已作废') },
  get expired() { return tr('已过期') },
}

const clCatMeta = {
  protocol: { get label() { return tr('协议与入口') }, type: 'primary' },
  model: { get label() { return tr('新模型上架') }, type: 'success' },
  feature: { get label() { return tr('网关能力') }, type: 'primary' },
  pricing: { get label() { return tr('价格调整') }, type: 'warning' },
  deprecation: { get label() { return tr('下线预告') }, type: 'danger' },
}

const inboxCatMeta = {
  release: { get label() { return tr('发布与上新') }, type: 'primary' },
  billing: { get label() { return tr('账务与额度') }, type: 'warning' },
  ops: { get label() { return tr('协议与运维') }, type: 'info' },
}

const filteredRedemptions = computed(() => {
  const q = searchText.value.trim().toLowerCase()
  return redemptions.value.filter(r => {
    if (statusFilter.value !== 'all' && r.status !== statusFilter.value) return false
    if (!q) return true
    return r.code.toLowerCase().includes(q) || (r.label || '').toLowerCase().includes(q) || (r.redeemedTeam || '').toLowerCase().includes(q)
  })
})

const pagedRedemptions = computed(() => {
  if (adminSession.mode === 'live') return redemptions.value
  const start = (page.value - 1) * pageSize.value
  return filteredRedemptions.value.slice(start, start + pageSize.value)
})

const redStats = computed(() => {
  if (adminSession.mode === 'live') {
    const count = status => redemptionSummary.value.filter(r => !status || r.status === status).reduce((n, r) => n + r.count, 0)
    return { total: count(), unusedCount: count('unused'), redeemedCount: count('redeemed'), revokedCount: count('revoked') }
  }
  const unused = redemptions.value.filter(r => r.status === 'unused')
  const redeemed = redemptions.value.filter(r => r.status === 'redeemed')
  const revoked = redemptions.value.filter(r => r.status === 'revoked')
  return {
    total: redemptions.value.length,
    unusedCount: unused.length,
    unusedAmt: unused.reduce((s, r) => addDecimalStrings(s, r.amount), '0'),
    redeemedCount: redeemed.length,
    redeemedAmt: redeemed.reduce((s, r) => addDecimalStrings(s, r.amount), '0'),
    revokedCount: revoked.length,
  }
})

function redemptionAmount(status, demoAmount, format = formatSummaryMoney) {
  if (adminSession.mode === 'demo') return format(demoAmount, 'CNY')
  return redemptionSummary.value.filter(r => r.status === status)
    .map(r => isUnknownSentinel(r.amount) ? '—' : format(r.amount, r.currency))
    .join(' / ') || format('0', 'CNY')
}

async function loadRedemptions() {
  if (!canIssue.value) return
  const revision = ++redemptionLoad
  const result = await controlApi.listRedemptions({ page: page.value, size: pageSize.value, status: statusFilter.value, q: searchText.value })
  if (revision !== redemptionLoad) return
  redemptions.value = result.items
  redemptionTotal.value = result.total ?? result.items.length
  redemptionSummary.value = result.summary || []
}

let loadRevision = 0
async function load() {
  const revision = ++loadRevision
  try {
    const [, aRes, iRes, cRes] = await Promise.all([
      loadRedemptions(),
      canNotify.value && controlApi.listAdminAnnouncements(),
      canNotify.value && controlApi.listInboxCampaigns(),
      canNotify.value && controlApi.listAdminChangelog(),
    ])
    if (revision !== loadRevision) return
    announcements.value = aRes.items || []
    inboxCampaigns.value = iRes.items || []
    changelog.value = cRes.items || []
  } catch (e) {
    if (revision === loadRevision) emit('toast', tr('加载数据失败：{0}', e.message), 'danger')
  }
}

async function generateBatch() {
  const amtStr = String(genModal.amount ?? '').trim()
  if (!amtStr || !(Number(amtStr) > 0) || Number(genModal.count) <= 0) {
    emit('toast', tr('请填写有效的十进制面额与生成数量'), 'warn')
    return
  }
  try {
    const res = await controlApi.generateRedemptions({
      prefix: genModal.prefix.trim() || 'LGW',
      label: genModal.label.trim() || tr('运营发卡'),
      amount: amtStr,
      currency: genModal.currency || 'CNY',
      count: Number(genModal.count),
      expireDays: Number(genModal.expireDays),
    })
    genDialog.value?.close()
    page.value = 1
    await load()
    emit('toast', tr('已批量生成 {0} 张兑换码', res.items?.length || genModal.count))
  } catch (e) {
    emit('toast', tr('生成失败：{0}', e.message), 'danger')
  }
}

async function revokeCode(code) {
  try {
    await controlApi.revokeRedemption(code)
    await load()
    emit('toast', tr('兑换码 {0} 已作废', code))
  } catch (e) {
    emit('toast', tr('作废失败：{0}', e.message), 'danger')
  }
}

function openAnnModal(existing = null) {
  if (existing) Object.assign(annModal, { ...existing })
  else Object.assign(annModal, { id: '', title: '', level: 'info', scope: 'all', content: '', active: true })
  annDialog.value?.showModal()
}

async function saveAnnouncement() {
  if (!annModal.title.trim() || !annModal.content.trim()) {
    emit('toast', tr('请填写公告标题与正文内容'), 'warn')
    return
  }
  try {
    await controlApi.saveAdminAnnouncement({
      id: annModal.id || undefined,
      title: annModal.title.trim(),
      level: annModal.level,
      scope: annModal.scope,
      content: annModal.content.trim(),
      active: annModal.active,
    })
    annDialog.value?.close()
    await load()
    emit('toast', annModal.active ? tr('平台公告已发布至 Portal 顶部横幅') : tr('平台公告已保存（暂不展示）'))
  } catch (e) {
    emit('toast', tr('保存公告失败：{0}', e.message), 'danger')
  }
}

async function toggleAnn(ann) {
  try {
    await controlApi.saveAdminAnnouncement({ ...ann, active: !ann.active })
    await load()
    emit('toast', tr('公告「{0}」已{1}', ann.title, ann.active ? tr('下线') : tr('上线展示')))
  } catch (e) {
    emit('toast', tr('更新失败：{0}', e.message), 'danger')
  }
}

const deleting = ref(null)
const removing = ref(false)
watch([activeTab, announcements, changelog], () => { deleting.value = null }, { flush: 'sync' })
async function removeRecord(row) {
  if (!canNotify.value || removing.value || !row?.id || deleting.value !== row) return
  const notice = activeTab.value === 'announcements'
  if (!(notice ? announcements.value : changelog.value).includes(row)) return
  removing.value = true
  try {
    if (notice) await controlApi.deleteAdminAnnouncement(row.id)
    else await controlApi.deleteAdminChangelog(row.id)
    deleting.value = null
    await load()
    emit('toast', notice ? tr('公告已删除') : tr('发布记录已删除'))
  } catch (e) {
    emit('toast', tr('删除失败：{0}', e.message), 'danger')
  } finally {
    removing.value = false
  }
}

function openInboxModal() {
  if (!canNotify.value || sending.value) return
  inboxDialog.value?.showModal()
}

function openGenModal() {
  genDialog.value?.showModal()
}

function cancelInbox() {
  if (sending.value) return
  if (!reviewing.value) return inboxDialog.value?.close()
  reviewed.value = ''
  nextTick(() => reviewAction.value?.$el?.focus())
}

async function sendInbox(confirmed = false) {
  if (!canNotify.value || sending.value) return
  const target = recipient.value
  if (!target) {
    inboxError.value = tr('请先选择投递目标。')
    return
  }
  if (!inboxModal.title.trim() || !inboxModal.content.trim()) {
    inboxError.value = tr('请填写站内信标题与正文')
    return
  }
  if (!confirmed) {
    reviewed.value = draft.value
    await nextTick()
    reviewCancel.value?.$el?.focus()
    return
  }
  if (!reviewing.value) return
  reviewed.value = ''
  sending.value = true
  try {
    await controlApi.sendInboxCampaign({
      category: inboxModal.category,
      targetScope: target.id,
      targetLabel: target.name,
      title: inboxModal.title.trim(),
      content: inboxModal.content.trim(),
    })
    inboxDialog.value?.close()
    changeAudience('')
    inboxModal.title = ''
    inboxModal.content = ''
    await load()
    emit('toast', tr('站内信已定向投递至目标租户收件箱'))
  } catch (e) {
    inboxError.value = tr('发送失败：{0}', e.message)
  } finally {
    sending.value = false
  }
}

function openClModal(existing = null) {
  if (existing) {
    Object.assign(clModal, {
      id: existing.id,
      date: existing.date,
      version: existing.version,
      category: existing.category,
      title: existing.title,
      summary: existing.summary,
      modelsText: (existing.models || []).join(', '),
      highlightsText: (existing.highlights || []).join('\n'),
      published: existing.published !== false,
    })
  } else {
    Object.assign(clModal, {
      id: '',
      date: new Date().toISOString().slice(0, 10),
      version: 'v2026.11.5',
      category: 'model',
      title: '',
      summary: '',
      modelsText: '',
      highlightsText: '',
      published: true,
    })
  }
  clDialog.value?.showModal()
}

async function saveChangelog() {
  if (!clModal.title.trim() || !clModal.summary.trim()) {
    emit('toast', tr('请填写发布标题与概要说明'), 'warn')
    return
  }
  const models = releaseModels.value
  if (models.some(containsModelSecret)) {
    emit('toast', tr('请勿输入完整 API Key。'), 'warn')
    return
  }
  const highlights = clModal.highlightsText.split('\n').map(s => s.trim()).filter(Boolean)
  try {
    await controlApi.saveAdminChangelog({
      id: clModal.id || undefined,
      date: clModal.date,
      version: clModal.version.trim() || 'v2026.11',
      category: clModal.category,
      title: clModal.title.trim(),
      summary: clModal.summary.trim(),
      models,
      highlights,
      published: clModal.published,
    })
    clDialog.value?.close()
    await load()
    emit('toast', clModal.published ? tr('发布历史已公开至 Portal 时间线') : tr('发布历史已存为草稿（暂不对客户公开）'))
  } catch (e) {
    emit('toast', tr('保存失败：{0}', e.message), 'danger')
  }
}

async function toggleClPublished(item) {
  try {
    await controlApi.saveAdminChangelog({ ...item, published: !item.published })
    await load()
    emit('toast', tr('发布记录「{0}」已{1}', item.version, item.published ? tr('撤回隐藏') : tr('公开至 Portal')))
  } catch (e) {
    emit('toast', tr('切换状态失败：{0}', e.message), 'danger')
  }
}

async function copyCode(code) {
  try {
    await navigator.clipboard.writeText(code)
    emit('toast', tr('已复制兑换码 {0}', code))
  } catch {
    emit('toast', tr('复制失败'), 'warn')
  }
}

onMounted(load)
watch(locale, load)
watch([() => adminSession.mode, () => adminSession.userId, canNotify, canIssue], () => {
  ++redemptionLoad
  reviewed.value = ''
  deleting.value = null
  for (const dialog of [inboxDialog, clDialog, genDialog, annDialog]) dialog.value?.close()
  Object.assign(inboxModal, { kind: '', target: null, title: '', content: '' })
  activeTab.value = canIssue.value ? 'redemptions' : 'inbox'
  redemptions.value = []
  redemptionTotal.value = 0
  redemptionSummary.value = []
  announcements.value = []
  inboxCampaigns.value = []
  changelog.value = []
  load()
})
watch([page, pageSize, statusFilter, searchText], () => {
  if (adminSession.mode === 'live') loadRedemptions().catch(e => emit('toast', e.message, 'danger'))
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>{{ growthPageMeta.title }}</h1>
        <p>{{ growthPageMeta.subtitle }}</p>
      </div>
      <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
        <ElButton v-if="canNotify && activeTab === 'inbox'" class="btn btn-primary" @click="openInboxModal()">
          <Send :size="14" /><span>{{ tr('定向推送站内信') }}</span>
        </ElButton>
        <ElButton v-else-if="activeTab === 'changelog'" class="btn btn-primary" @click="openClModal()">
          <Plus :size="14" /><span>{{ tr('新增发布记录') }}</span>
        </ElButton>
        <ElButton v-else-if="activeTab === 'announcements'" class="btn btn-primary" @click="openAnnModal()">
          <Plus :size="14" /><span>{{ tr('新建平台公告') }}</span>
        </ElButton>
        <ElButton v-else-if="canIssue" class="btn btn-primary" @click="openGenModal()">
          <Plus :size="14" /><span>{{ tr('批量生成兑换码') }}</span>
        </ElButton>
      </div>
    </div>

    <!-- 1. Inbox Campaigns Tab -->
    <template v-if="activeTab === 'inbox'">
      <section class="card" style="overflow: hidden">
        <div class="table-wrap">
          <ElTable class="zw-table" table-layout="auto" :data="inboxCampaigns" row-key="id">
            <ElTableColumn :label="tr('分类')">
              <template #default="{ row: c }">
                <div style="white-space: nowrap"><ElTag :type="inboxCatMeta[c.category]?.type || 'info'" effect="light" size="small">{{ inboxCatMeta[c.category]?.label || c.category }}</ElTag></div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('标题与正文摘要')">
              <template #default="{ row: c }">
                <div style="max-width: 480px">
                  <div style="font-weight: 600; color: var(--text)">{{ c.title }}</div>
                  <div style="font-size: 12px; color: var(--text-secondary); margin-top: 3px; line-height: 1.5">{{ c.content }}</div>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('投递范围')">
              <template #default="{ row: c }">
                <ElTag type="info" effect="light" size="small">{{ c.targetLabel }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('已读 / 触达')">
              <template #default="{ row: c }">
                <div class="num" style="white-space: nowrap">
                  <strong>{{ c.readCount }}</strong> / {{ c.sentCount }}
                  <span style="font-size: 11.5px; color: var(--text-muted); margin-left: 4px">
                    ({{ c.sentCount ? Math.round((c.readCount / c.sentCount) * 100) : 0 }}%)
                  </span>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('发送时间')">
              <template #default="{ row: c }">
                <div class="num" style="white-space: nowrap">{{ fmtTime(c.sentAt) }}</div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </section>
    </template>

    <!-- 2. Changelog Tab -->
    <template v-else-if="activeTab === 'changelog'">
      <section class="card" style="overflow: hidden">
        <div class="table-wrap">
          <ElTable :data="changelog" style="width: 100%" :empty-text="tr('暂无匹配记录。')">
            <ElTableColumn :label="tr('日期 / 版本')" width="130">
              <template #default="{ row: rel }">
                <div class="num" style="font-weight: 600; white-space: nowrap">{{ rel.date }}</div>
                <div class="mono" style="font-size: 11.5px; color: var(--text-muted)">{{ rel.version }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('类型')" width="115">
              <template #default="{ row: rel }">
                <ElTag :type="clCatMeta[rel.category]?.type || 'info'" effect="light" size="small">{{ clCatMeta[rel.category]?.label || rel.category }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('发布标题与变更要点')" min-width="280">
              <template #default="{ row: rel }">
                <div style="font-weight: 600; color: var(--text)">{{ rel.title }}</div>
                <div style="font-size: 12px; color: var(--text-secondary); margin-top: 3px; line-height: 1.5">{{ rel.summary }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('涉及模型')" min-width="150">
              <template #default="{ row: rel }">
                <div style="display: flex; gap: 4px; flex-wrap: wrap">
                  <ElTag v-for="m in rel.models || []" :key="m" type="info" effect="light" size="small" class="mono">{{ m }}</ElTag>
                </div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('Portal 可见性')" width="115">
              <template #default="{ row: rel }">
                <ElTag :type="rel.published ? 'success' : 'info'" effect="light" size="small">{{ rel.published ? tr('已公开展示') : tr('草稿隐藏') }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')" width="265">
              <template #default="{ row: rel }">
                <div class="growth-row-actions">
                  <ElButton size="small" @click="openClModal(rel)">
                    <Edit3 :size="12" /><span>{{ tr('编辑') }}</span>
                  </ElButton>
                  <ElButton size="small" @click="toggleClPublished(rel)">
                    {{ rel.published ? tr('撤回草稿') : tr('公开展示') }}
                  </ElButton>
                  <RowDelete :key="rel.id" :disabled="removing" :message="tr('确认删除发布记录「{0} · {1}」？', rel.version, rel.title)"
                    @review="deleting = rel" @confirm="removeRecord(rel)" />
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </section>
    </template>

    <!-- 3. Announcements Tab -->
    <template v-else-if="activeTab === 'announcements'">
      <section class="card" style="overflow: hidden">
        <div class="table-wrap">
          <ElTable :data="announcements" style="width: 100%" :empty-text="tr('暂无匹配记录。')">
            <ElTableColumn :label="tr('公告标题与正文')" min-width="300">
              <template #default="{ row: a }">
                <div style="font-weight: 600; color: var(--text)">{{ a.title }}</div>
                <div style="font-size: 12.5px; color: var(--text-secondary); margin-top: 3px; line-height: 1.5">{{ a.content }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('视觉级别')" width="110">
              <template #default="{ row: a }">
                <ElTag :type="a.level === 'danger' ? 'danger' : a.level === 'warn' ? 'warning' : 'primary'" effect="light" size="small">
                  {{ a.level === 'danger' ? tr('紧急故障') : a.level === 'warn' ? tr('维护预告') : tr('平台动态') }}
                </ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('可见范围')" width="130">
              <template #default="{ row: a }">
                <ElTag type="info" effect="light" size="small">{{ a.scope === 'all' ? tr('全站（含游客）') : tr('仅登录租户') }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('状态')" width="115">
              <template #default="{ row: a }">
                <ElTag :type="a.active ? 'success' : 'info'" effect="light" size="small">{{ a.active ? tr('Portal 展示中') : tr('已下线') }}</ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('最后更新')" width="150">
              <template #default="{ row: a }">
                <span class="num">{{ fmtTime(a.updatedAt) }}</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')" width="265">
              <template #default="{ row: a }">
                <div class="growth-row-actions">
                  <ElButton size="small" @click="openAnnModal(a)">
                    <Edit3 :size="12" /><span>{{ tr('编辑') }}</span>
                  </ElButton>
                  <ElButton size="small" @click="toggleAnn(a)">
                    {{ a.active ? tr('下线隐藏') : tr('上线展示') }}
                  </ElButton>
                  <RowDelete :key="a.id" :disabled="removing" :message="tr('确认删除公告「{0}」？', a.title)"
                    @review="deleting = a" @confirm="removeRecord(a)" />
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
      </section>
    </template>

    <!-- 4. Redemptions Tab -->
    <template v-else>
      <section class="kpi-grid" style="margin-bottom: 16px">
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('累计发行兑换码') }}</div>
          <div class="kpi-value num">{{ redStats.total }}</div>
          <div class="kpi-sub">{{ tr('支持租户门户「钱包与账单」自助核销') }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('待核销可用') }}</div>
          <div class="kpi-value num" style="color: var(--accent)">{{ redStats.unusedCount }}</div>
          <div class="kpi-sub num">{{ tr('合计待核销面额') }}
            <span :title="redemptionAmount('unused', redStats.unusedAmt, formatExactDecimal)">{{ redemptionAmount('unused', redStats.unusedAmt) }}</span>
          </div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('已核销入账') }}</div>
          <div class="kpi-value num" style="color: #166534" :title="redemptionAmount('redeemed', redStats.redeemedAmt, formatExactDecimal)">{{ redemptionAmount('redeemed', redStats.redeemedAmt) }}</div>
          <div class="kpi-sub num">{{ tr('共核销 {0} 张', redStats.redeemedCount) }}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">{{ tr('已作废') }}</div>
          <div class="kpi-value num">{{ redStats.revokedCount }}</div>
          <div class="kpi-sub">{{ tr('作废后立即禁止核销') }}</div>
        </div>
      </section>

      <section class="card" style="overflow: hidden">
        <div class="filter-bar table-filters">
          <ElInput v-model="searchText" style="max-width: 260px" :placeholder="tr('搜索兑换码 / 批次备注 / 团队…')" @input="page = 1" />
          <div class="tabs" style="margin: 0; overflow: visible">
            <button type="button" class="tab-btn" :class="{ active: statusFilter === 'all' }" @click="statusFilter = 'all'; page = 1">{{ tr('全部') }}</button>
            <button type="button" class="tab-btn" :class="{ active: statusFilter === 'unused' }" @click="statusFilter = 'unused'; page = 1">{{ tr('未使用') }}</button>
            <button type="button" class="tab-btn" :class="{ active: statusFilter === 'redeemed' }" @click="statusFilter = 'redeemed'; page = 1">{{ tr('已核销') }}</button>
            <button type="button" class="tab-btn" :class="{ active: statusFilter === 'revoked' }" @click="statusFilter = 'revoked'; page = 1">{{ tr('已作废') }}</button>
          </div>
        </div>

        <div class="table-wrap filtered-table">
          <ElTable class="zw-table" table-layout="auto" :data="pagedRedemptions" row-key="code"
            :empty-text="tr('暂无符合条件的兑换码')">
            <ElTableColumn :label="tr('兑换码')">
              <template #default="{ row: r }"><code class="mono" style="font-weight: 600">{{ r.code }}</code></template>
            </ElTableColumn>
            <ElTableColumn :label="tr('批次标签')">
              <template #default="{ row: r }">{{ r.label }}</template>
            </ElTableColumn>
            <ElTableColumn :label="tr('面额')">
              <template #default="{ row: r }">
                <ElTooltip :content="isUnknownSentinel(r.amount) ? '—' : formatExactDecimal(r.amount, r.currency)">
                  <span class="num" style="font-weight: 600">{{ formatSummaryMoney(r.amount, r.currency) }}</span>
                </ElTooltip>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('状态')">
              <template #default="{ row: r }">
                <ElTag :type="r.status === 'unused' ? 'success' : r.status === 'redeemed' ? 'primary' : 'danger'" effect="light" size="small">
                  {{ redemptionStates[r.status] || r.status }}
                </ElTag>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('核销团队与时间')">
              <template #default="{ row: r }">
                <template v-if="r.redeemedTeam">
                  <div>{{ r.redeemedTeam }}</div>
                  <div style="font-size: 11.5px; color: var(--text-muted)">{{ fmtTime(r.redeemedAt) }}</div>
                </template>
                <span v-else style="color: var(--text-muted)">—</span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('有效期至')">
              <template #default="{ row: r }">
                <div class="num">{{ r.expiresAt ? fmtTime(r.expiresAt) : tr('永久有效') }}</div>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="tr('操作')">
              <template #default="{ row: r }">
                <div style="white-space: nowrap">
                  <ElButton class="btn btn-sm" style="margin-right: 6px" @click="copyCode(r.code)">
                    <Copy :size="12" /><span>{{ tr('复制') }}</span>
                  </ElButton>
                  <ElPopconfirm v-if="r.status === 'unused'" :key="r.code"
                    :title="tr('确认作废此兑换码？作废后将无法兑换。')" :cancel-button-text="tr('取消')" :confirm-button-text="tr('作废')"
                    @confirm="revokeCode(r.code)">
                    <template #reference>
                      <ElButton class="btn btn-sm btn-danger"><Ban :size="12" /><span>{{ tr('作废') }}</span></ElButton>
                    </template>
                  </ElPopconfirm>
                </div>
              </template>
            </ElTableColumn>
          </ElTable>
        </div>
        <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="adminSession.mode === 'live' ? redemptionTotal : filteredRedemptions.length" />
      </section>
    </template>

    <!-- Send Inbox Modal -->
    <EditorDialog ref="inboxDialog" class="modal" @cancel="cancelInbox" @close="reviewed = ''">
      <form class="modal-inner" :inert="sending" @submit.prevent="sendInbox()">
        <div class="modal-header">
          <h3>{{ tr('定向推送租户站内信') }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="cancelInbox"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <ElAlert type="info" :closable="false" show-icon>
            {{ tr('站内信适合发送账务提醒、配额调整或故障说明。请核对收件人，发送后无法撤回。如需长期展示全站通知，请使用平台公告。') }}
          </ElAlert>
          <div class="form-grid">
            <div class="field">
              <label for="ibx-scope">{{ tr('投递范围') }}</label>
              <ElSelect
                id="ibx-scope"
                :model-value="inboxModal.kind"
                :placeholder="tr('请选择')"
                :aria-label="tr('投递范围')"
                popper-class="zw-select-popper"
                :teleported="false"
                @change="changeAudience"
              >
                <ElOption v-for="(label, key) in targetKinds" :key="key" :value="key" :label="label" />
              </ElSelect>
            </div>
            <div class="field">
              <label for="ibx-cat">{{ tr('消息分类') }}</label>
              <ElSelect id="ibx-cat" v-model="inboxModal.category" :aria-label="tr('消息分类')" popper-class="zw-select-popper" :teleported="false">
                <ElOption value="release" :label="tr('发布与上新')" />
                <ElOption value="billing" :label="tr('账务与额度')" />
                <ElOption value="ops" :label="tr('协议与运维')" />
              </ElSelect>
            </div>
          </div>
          <div v-if="inboxModal.kind && inboxModal.kind !== 'all'" class="field">
            <label>{{ tr('投递目标') }}</label>
            <CatalogPicker :key="inboxModal.kind" :model-value="recipient?.id || ''" name-first
              :label="tr('投递目标')" :load-page="recipientPage" :disabled="sending"
              @select="inboxModal.target = $event" />
          </div>
          <div class="field">
            <label for="ibx-title">{{ tr('站内信标题') }}</label>
            <ElInput id="ibx-title" v-model="inboxModal.title" :placeholder="tr('如：Gemini 2.5 Pro 已开放原生协议')" required />
          </div>
          <div class="field">
            <label for="ibx-content">{{ tr('正文内容') }}</label>
            <ElInput id="ibx-content" v-model="inboxModal.content" type="textarea" :rows="4" :placeholder="tr('输入推送给目标团队/用户的详细通知内容…')" required />
          </div>
          <ElAlert v-if="inboxError" type="warning" :closable="false" show-icon role="alert">{{ inboxError }}</ElAlert>
        </div>
        <div v-if="reviewing" class="modal-footer inbox-review">
          <strong role="status">{{ tr('确认向「{0}」发送站内信？发送后无法撤回。', audience) }}</strong>
          <ElButton ref="reviewCancel" class="btn" @click="cancelInbox">{{ tr('返回修改') }}</ElButton>
          <ElButton class="btn btn-primary" :disabled="!canNotify || sending" @click="sendInbox(true)">{{ tr('确认投递') }}</ElButton>
        </div>
        <div v-else class="modal-footer">
          <ElButton class="btn" @click="cancelInbox">{{ tr('取消') }}</ElButton>
          <ElButton ref="reviewAction" class="btn btn-primary" native-type="submit" :disabled="!recipient || !canNotify || sending">{{ sending ? tr('发送中…') : tr('立即投递') }}</ElButton>
        </div>
      </form>
    </EditorDialog>

    <!-- Add/Edit Changelog Modal -->
    <EditorDialog ref="clDialog" class="modal">
      <form class="modal-inner" @submit.prevent="saveChangelog">
        <div class="modal-header">
          <h3>{{ clModal.id ? tr('编辑发布历史记录') : tr('新增发布历史记录') }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="clDialog?.close()"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <div style="display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px">
            <div class="field">
              <label for="cl-date">{{ tr('发布日期') }}</label>
              <ElDatePicker id="cl-date" v-model="clModal.date" type="date" value-format="YYYY-MM-DD" :placeholder="tr('选择日期')" :clearable="false" :teleported="false" />
            </div>
            <div class="field">
              <label for="cl-ver">{{ tr('版本号') }}</label>
              <ElInput id="cl-ver" v-model="clModal.version" class="mono" :placeholder="tr('如：{0}', 'v2026.11.5')" required />
            </div>
            <div class="field">
              <label for="cl-cat">{{ tr('变更分类') }}</label>
              <ElSelect id="cl-cat" v-model="clModal.category" :aria-label="tr('变更分类')" popper-class="zw-select-popper" :teleported="false">
                <ElOption value="protocol" :label="tr('协议与入口')" />
                <ElOption value="model" :label="tr('新模型上架')" />
                <ElOption value="feature" :label="tr('网关能力')" />
                <ElOption value="pricing" :label="tr('价格调整')" />
                <ElOption value="deprecation" :label="tr('下线预告')" />
              </ElSelect>
            </div>
          </div>
          <div class="field">
            <label for="cl-title">{{ tr('发布标题') }}</label>
            <ElInput id="cl-title" v-model="clModal.title" :placeholder="tr('简明概括本次上架、协议变更或调价')" required />
          </div>
          <div class="field">
            <label for="cl-sum">{{ tr('概要说明') }}</label>
            <ElInput id="cl-sum" v-model="clModal.summary" type="textarea" :rows="2" required />
          </div>
          <div class="field">
            <label for="cl-models">{{ tr('涉及公开模型') }}</label>
            <div class="release-models">
              <ElInput id="cl-models" v-model="clModal.modelsText" class="mono" :placeholder="tr('如：{0}', 'gemini-2.5-pro, gemini-2.5-flash')" />
              <CatalogPicker v-if="hasAnyPerm(['catalog', 'audit'])" v-model="releaseModels" append
                :label="tr('选择公开模型')" :load-page="publicationPage" />
            </div>
            <span class="field-focus-tip">{{ tr('多个模型用逗号分隔') }}</span>
          </div>
          <div class="field">
            <label for="cl-hl">{{ tr('变更要点') }}</label>
            <ElInput id="cl-hl" v-model="clModal.highlightsText" type="textarea" :rows="3" :placeholder="tr('每行填写一条关键变更说明…')" />
            <span class="field-focus-tip">{{ tr('每行一条关键变更说明') }}</span>
          </div>
          <div class="field">
            <label>{{ tr('可见性与发布状态') }}</label>
            <div class="tabs" style="margin: 0; width: fit-content">
              <button type="button" class="tab-btn" :class="{ active: clModal.published }" @click="clModal.published = true">{{ tr('公开发布') }}</button>
              <button type="button" class="tab-btn" :class="{ active: !clModal.published }" @click="clModal.published = false">{{ tr('仅存为草稿') }}</button>
            </div>
            <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 4px">
              {{ clModal.published ? tr('提交后将展示在租户 Portal 左侧「发布历史」时间线中，所有访问者可见。') : tr('仅保存在后台列表，不会对外展示；适合提前起草版本日志，待上线时再一键公开。') }}
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="clDialog?.close()">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit">{{ clModal.published ? (clModal.id ? tr('保存并公开') : tr('立即发布记录')) : tr('存为草稿') }}</ElButton>
        </div>
      </form>
    </EditorDialog>

    <!-- Batch Generate Redemption Modal -->
    <EditorDialog ref="genDialog" class="modal">
      <form class="modal-inner" @submit.prevent="generateBatch">
        <div class="modal-header">
          <h3>{{ tr('批量生成兑换码') }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="genDialog?.close()"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field">
              <label for="gen-prefix">{{ tr('码段前缀') }}</label>
              <ElInput id="gen-prefix" v-model="genModal.prefix" class="mono" :placeholder="tr('如：{0}', 'LGW')" required />
            </div>
            <div class="field">
              <label for="gen-label">{{ tr('批次标签') }}</label>
              <ElInput id="gen-label" v-model="genModal.label" :placeholder="tr('如：新客体验赠金')" required />
            </div>
          </div>
          <div class="form-grid">
            <div class="field">
              <label for="gen-amt">{{ tr('单张面额') }}</label>
              <ElInput id="gen-amt" v-model="genModal.amount" class="num" type="text" inputmode="decimal" required :placeholder="tr('如：{0}', '100')" />
              <span class="field-focus-tip">{{ tr('支持十进制精确小数') }}</span>
            </div>
            <div class="field">
              <label for="gen-cur">{{ tr('币种') }}</label>
              <ElSegmented id="gen-cur" v-model="genModal.currency" :options="CURRENCY_OPTIONS" :aria-label="tr('币种')" />
            </div>
            <div class="field">
              <label for="gen-cnt">{{ tr('生成张数') }}</label>
              <ElInput id="gen-cnt" v-model.number="genModal.count" class="num" type="number" min="1" max="50" required />
            </div>
            <div class="field">
              <label for="gen-exp">{{ tr('有效天数') }}</label>
              <ElInput id="gen-exp" v-model.number="genModal.expireDays" class="num" type="number" min="0" required />
              <span class="field-focus-tip">{{ tr('填 0 表示永久有效') }}</span>
            </div>
          </div>
          <ElAlert type="info" :closable="false" show-icon>
            <span>{{ tr('本次将生成') }} <strong>{{ genModal.count }}</strong> {{ tr('张面额') }} <strong>{{ fmtMoney(genModal.amount, genModal.currency) }}</strong> {{ tr('的兑换码；租户在 Portal「钱包与账单 → 兑换码充值」核销后将实时入账。') }}</span>
          </ElAlert>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="genDialog?.close()">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit">{{ tr('立即生成') }}</ElButton>
        </div>
      </form>
    </EditorDialog>

    <!-- Announcement Modal -->
    <EditorDialog ref="annDialog" class="modal">
      <form class="modal-inner" @submit.prevent="saveAnnouncement">
        <div class="modal-header">
          <h3>{{ annModal.id ? tr('编辑平台公告') : tr('新建平台公告') }}</h3>
          <ElButton class="btn btn-ghost btn-sm btn-icon" :aria-label="tr('关闭')" @click="annDialog?.close()"><X :size="16" /></ElButton>
        </div>
        <div class="modal-body">
          <div class="field">
            <label for="ann-title">{{ tr('公告短标题') }}</label>
            <ElInput id="ann-title" v-model="annModal.title" :placeholder="tr('如：模型上新 / 维护通知')" required />
          </div>
          <div class="form-grid">
            <div class="field">
              <label for="ann-level">{{ tr('提示级别') }}</label>
              <ElSelect id="ann-level" v-model="annModal.level" :aria-label="tr('提示级别')" popper-class="zw-select-popper" :teleported="false">
                <ElOption value="info" :label="tr('平台动态 (蓝色)')" />
                <ElOption value="warn" :label="tr('维护预告 (琥珀色)')" />
                <ElOption value="danger" :label="tr('紧急故障 (红色)')" />
              </ElSelect>
            </div>
            <div class="field">
              <label for="ann-scope">{{ tr('展示范围') }}</label>
              <ElSelect id="ann-scope" v-model="annModal.scope" :aria-label="tr('展示范围')" popper-class="zw-select-popper" :teleported="false">
                <ElOption value="all" :label="tr('全站（含游客模型广场）')" />
                <ElOption value="authenticated" :label="tr('仅登录后租户控制台')" />
              </ElSelect>
            </div>
          </div>
          <div class="field">
            <label for="ann-content">{{ tr('公告正文') }}</label>
            <ElInput id="ann-content" v-model="annModal.content" type="textarea" :rows="3" :placeholder="tr('输入将展示在 Portal 顶部横幅中的简明说明…')" required />
          </div>
          <div class="field">
            <label>{{ tr('发布状态') }}</label>
            <div class="tabs" style="margin: 0; width: fit-content">
              <button type="button" class="tab-btn" :class="{ active: annModal.active }" @click="annModal.active = true">{{ tr('发布上线') }}</button>
              <button type="button" class="tab-btn" :class="{ active: !annModal.active }" @click="annModal.active = false">{{ annModal.id ? tr('下线 / 暂不展示') : tr('存为草稿') }}</button>
            </div>
            <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 4px">
              {{ annModal.active ? tr('提交后将实时展示在 Portal 顶部横幅，面向所选范围的所有租户可见。') : tr('仅保存在公告列表，不会在 Portal 顶部横幅显示；适合提前准备维护预告或撤下旧公告。') }}
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <ElButton class="btn" @click="annDialog?.close()">{{ tr('取消') }}</ElButton>
          <ElButton class="btn btn-primary" native-type="submit">
            {{ annModal.active ? (annModal.id ? tr('保存并发布') : tr('立即发布公告')) : (annModal.id ? tr('保存并下线') : tr('存为草稿')) }}
          </ElButton>
        </div>
      </form>
    </EditorDialog>
  </div>
</template>

<style scoped>
.inbox-review { flex-wrap: wrap; }
.inbox-review strong { flex-basis: 100%; font-size: 13px; overflow-wrap: anywhere; }
.release-models { display: flex; gap: 6px; align-items: center; flex-wrap: wrap; }
.release-models :deep(.el-input) { flex: 1 1 220px; min-width: 0; }
</style>
