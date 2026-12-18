<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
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
  Trash2,
  X,
} from 'lucide-vue-next'
import { adminSession, controlApi, fmtMoney, fmtTime } from '../api/client.js'
import { addDecimalStrings, formatExactDecimal, formatSummaryMoney, isUnknownSentinel } from '../utils/format.js'
import PaginationBar from '../components/PaginationBar.vue'

const emit = defineEmits(['toast'])

const activeTab = ref('redemptions')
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
  label: '体验活动赠金',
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
  targetScope: 'all',
  title: '',
  content: '',
})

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

const liveTargets = ref({})
const targetScopeLabels = computed(() => adminSession.mode === 'demo' ? (adminSession.demo?.inboxTargets || {}) : liveTargets.value)
const redemptionStates = { unused: '未使用', redeemed: '已核销', revoked: '已作废', expired: '已过期' }

const clCatMeta = {
  protocol: { label: '协议与入口', cls: 'badge-info' },
  model: { label: '新模型上架', cls: 'badge-ok' },
  feature: { label: '网关能力', cls: 'badge-info' },
  pricing: { label: '价格调整', cls: 'badge-warn' },
  deprecation: { label: '下线预告', cls: 'badge-danger' },
}

const inboxCatMeta = {
  release: { label: '发布与上新', cls: 'badge-info' },
  billing: { label: '账务与额度', cls: 'badge-warn' },
  ops: { label: '协议与运维', cls: '' },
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
  const revision = ++redemptionLoad
  const result = await controlApi.listRedemptions({ page: page.value, size: pageSize.value, status: statusFilter.value, q: searchText.value })
  if (revision !== redemptionLoad) return
  redemptions.value = result.items
  redemptionTotal.value = result.total ?? result.items.length
  redemptionSummary.value = result.summary || []
}

async function load() {
  try {
    const [, aRes, iRes, cRes, destinations] = await Promise.all([
      loadRedemptions(),
      controlApi.listAdminAnnouncements(),
      controlApi.listInboxCampaigns(),
      controlApi.listAdminChangelog(),
      adminSession.mode === 'live' ? controlApi.listInboxTargets() : [],
    ])
    liveTargets.value = Object.fromEntries(destinations.map(r => [r.scope, r.label]))
    announcements.value = aRes.items || []
    inboxCampaigns.value = iRes.items || []
    changelog.value = cRes.items || []
  } catch (e) {
    emit('toast', `加载数据失败：${e.message}`, 'danger')
  }
}

async function generateBatch() {
  const amtStr = String(genModal.amount ?? '').trim()
  if (!amtStr || !(Number(amtStr) > 0) || Number(genModal.count) <= 0) {
    emit('toast', '请填写有效的十进制面额与生成数量', 'warn')
    return
  }
  try {
    const res = await controlApi.generateRedemptions({
      prefix: genModal.prefix.trim() || 'LGW',
      label: genModal.label.trim() || '运营发卡',
      amount: amtStr,
      currency: genModal.currency || 'CNY',
      count: Number(genModal.count),
      expireDays: Number(genModal.expireDays),
    })
    genDialog.value?.close()
    page.value = 1
    await load()
    emit('toast', `已批量生成 ${res.items?.length || genModal.count} 张兑换码`)
  } catch (e) {
    emit('toast', `生成失败：${e.message}`, 'danger')
  }
}

async function revokeCode(code) {
  try {
    await controlApi.revokeRedemption(code)
    await load()
    emit('toast', `兑换码 ${code} 已作废`)
  } catch (e) {
    emit('toast', `作废失败：${e.message}`, 'danger')
  }
}

function openAnnModal(existing = null) {
  if (existing) Object.assign(annModal, { ...existing })
  else Object.assign(annModal, { id: '', title: '', level: 'info', scope: 'all', content: '', active: true })
  annDialog.value?.showModal()
}

async function saveAnnouncement() {
  if (!annModal.title.trim() || !annModal.content.trim()) {
    emit('toast', '请填写公告标题与正文内容', 'warn')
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
    emit('toast', annModal.active ? '平台公告已发布至 Portal 顶部横幅' : '平台公告已保存（暂不展示）')
  } catch (e) {
    emit('toast', `保存公告失败：${e.message}`, 'danger')
  }
}

async function toggleAnn(ann) {
  try {
    await controlApi.saveAdminAnnouncement({ ...ann, active: !ann.active })
    await load()
    emit('toast', `公告「${ann.title}」已${ann.active ? '下线' : '上线展示'}`)
  } catch (e) {
    emit('toast', `更新失败：${e.message}`, 'danger')
  }
}

async function deleteAnnouncement(ann) {
  if (!window.confirm(`确认删除公告「${ann.title}」？`)) return
  try {
    await controlApi.deleteAdminAnnouncement(ann.id)
    await load()
    emit('toast', '公告已删除')
  } catch (e) {
    emit('toast', `删除失败：${e.message}`, 'danger')
  }
}

function openInboxModal() {
  inboxDialog.value?.showModal()
}

function openGenModal() {
  genDialog.value?.showModal()
}

async function sendInbox() {
  if (!inboxModal.title.trim() || !inboxModal.content.trim()) {
    emit('toast', '请填写站内信标题与正文', 'warn')
    return
  }
  try {
    await controlApi.sendInboxCampaign({
      category: inboxModal.category,
      targetScope: inboxModal.targetScope,
      targetLabel: targetScopeLabels.value[inboxModal.targetScope] || inboxModal.targetScope,
      title: inboxModal.title.trim(),
      content: inboxModal.content.trim(),
    })
    inboxDialog.value?.close()
    inboxModal.title = ''
    inboxModal.content = ''
    await load()
    emit('toast', '站内信已定向投递至目标租户收件箱')
  } catch (e) {
    emit('toast', `发送失败：${e.message}`, 'danger')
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
    emit('toast', '请填写发布标题与概要说明', 'warn')
    return
  }
  const models = clModal.modelsText.split(',').map(s => s.trim()).filter(Boolean)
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
    emit('toast', clModal.published ? '发布历史已公开至 Portal 时间线' : '发布历史已存为草稿（暂不对客户公开）')
  } catch (e) {
    emit('toast', `保存失败：${e.message}`, 'danger')
  }
}

async function toggleClPublished(item) {
  try {
    await controlApi.saveAdminChangelog({ ...item, published: !item.published })
    await load()
    emit('toast', `发布记录「${item.version}」已${item.published ? '撤回隐藏' : '公开至 Portal'}`)
  } catch (e) {
    emit('toast', `切换状态失败：${e.message}`, 'danger')
  }
}

async function deleteChangelog(item) {
  if (!window.confirm(`确认删除发布记录「${item.version} · ${item.title}」？`)) return
  try {
    await controlApi.deleteAdminChangelog(item.id)
    await load()
    emit('toast', '发布记录已删除')
  } catch (e) {
    emit('toast', `删除失败：${e.message}`, 'danger')
  }
}

async function copyCode(code) {
  try {
    await navigator.clipboard.writeText(code)
    emit('toast', `已复制兑换码 ${code}`)
  } catch {
    emit('toast', '复制失败', 'warn')
  }
}

onMounted(load)
watch(() => adminSession.mode, load)
watch([page, pageSize, statusFilter, searchText], () => {
  if (adminSession.mode === 'live') loadRedemptions().catch(e => emit('toast', e.message, 'danger'))
})
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>通知与发布中心</h1>
        <p>
          统一管理租户站内信定向推送、面向客户公开的发布历史（Changelog）、Portal 顶部公告横幅与批量兑换码发行。
        </p>
      </div>
      <div style="display: flex; align-items: center; gap: 10px; flex-wrap: wrap">
        <div class="tabs" style="margin: 0; overflow: visible">
          <button type="button" class="tab-btn" :class="{ active: activeTab === 'inbox' }" @click="activeTab = 'inbox'">
            <Mail :size="13" style="margin-right: 4px; vertical-align: -2px" />站内信推送 ({{ inboxCampaigns.length }})
          </button>
          <button type="button" class="tab-btn" :class="{ active: activeTab === 'changelog' }" @click="activeTab = 'changelog'">
            <History :size="13" style="margin-right: 4px; vertical-align: -2px" />发布历史 ({{ changelog.length }})
          </button>
          <button type="button" class="tab-btn" :class="{ active: activeTab === 'announcements' }" @click="activeTab = 'announcements'">
            <Megaphone :size="13" style="margin-right: 4px; vertical-align: -2px" />平台公告 ({{ announcements.filter(a => a.active).length }})
          </button>
          <button type="button" class="tab-btn" :class="{ active: activeTab === 'redemptions' }" @click="activeTab = 'redemptions'">
            <Gift :size="13" style="margin-right: 4px; vertical-align: -2px" />兑换码管理
          </button>
        </div>

        <button v-if="activeTab === 'inbox'" class="btn btn-primary" type="button" @click="openInboxModal()">
          <Send :size="14" /><span>定向推送站内信</span>
        </button>
        <button v-else-if="activeTab === 'changelog'" class="btn btn-primary" type="button" @click="openClModal()">
          <Plus :size="14" /><span>新增发布记录</span>
        </button>
        <button v-else-if="activeTab === 'announcements'" class="btn btn-primary" type="button" @click="openAnnModal()">
          <Plus :size="14" /><span>新建平台公告</span>
        </button>
        <button v-else class="btn btn-primary" type="button" @click="openGenModal()">
          <Plus :size="14" /><span>批量生成兑换码</span>
        </button>
      </div>
    </div>

    <!-- 1. Inbox Campaigns Tab -->
    <template v-if="activeTab === 'inbox'">
      <section class="card" style="overflow: hidden">
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>分类</th>
                <th>标题与正文摘要</th>
                <th>投递范围</th>
                <th style="text-align: right">已读 / 触达</th>
                <th>发送时间</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="c in inboxCampaigns" :key="c.id">
                <td style="white-space: nowrap">
                  <span class="badge" :class="inboxCatMeta[c.category]?.cls || ''">{{ inboxCatMeta[c.category]?.label || c.category }}</span>
                </td>
                <td style="max-width: 480px">
                  <div style="font-weight: 600; color: var(--text)">{{ c.title }}</div>
                  <div style="font-size: 12px; color: var(--text-secondary); margin-top: 3px; line-height: 1.5">{{ c.content }}</div>
                </td>
                <td><span class="badge">{{ c.targetLabel }}</span></td>
                <td class="num" style="text-align: right; white-space: nowrap">
                  <strong>{{ c.readCount }}</strong> / {{ c.sentCount }}
                  <span style="font-size: 11.5px; color: var(--text-muted); margin-left: 4px">
                    ({{ c.sentCount ? Math.round((c.readCount / c.sentCount) * 100) : 0 }}%)
                  </span>
                </td>
                <td class="num" style="white-space: nowrap">{{ fmtTime(c.sentAt) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>

    <!-- 2. Changelog Tab -->
    <template v-else-if="activeTab === 'changelog'">
      <section class="card" style="overflow: hidden">
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>日期 / 版本</th>
                <th>类型</th>
                <th>发布标题与变更要点</th>
                <th>涉及模型</th>
                <th>Portal 可见性</th>
                <th style="text-align: right">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="rel in changelog" :key="rel.id">
                <td class="num" style="white-space: nowrap">
                  <div style="font-weight: 600">{{ rel.date }}</div>
                  <div class="mono" style="font-size: 11.5px; color: var(--text-muted)">{{ rel.version }}</div>
                </td>
                <td style="white-space: nowrap">
                  <span class="badge" :class="clCatMeta[rel.category]?.cls || ''">{{ clCatMeta[rel.category]?.label || rel.category }}</span>
                </td>
                <td style="max-width: 430px">
                  <div style="font-weight: 600; color: var(--text)">{{ rel.title }}</div>
                  <div style="font-size: 12px; color: var(--text-secondary); margin-top: 3px; line-height: 1.5">{{ rel.summary }}</div>
                </td>
                <td>
                  <div style="display: flex; gap: 4px; flex-wrap: wrap">
                    <span v-for="m in rel.models || []" :key="m" class="badge mono">{{ m }}</span>
                  </div>
                </td>
                <td style="white-space: nowrap">
                  <span class="badge" :class="rel.published ? 'badge-ok' : ''">{{ rel.published ? '已公开展示' : '草稿隐藏' }}</span>
                </td>
                <td style="text-align: right; white-space: nowrap">
                  <button class="btn btn-sm" type="button" style="margin-right: 6px" @click="openClModal(rel)">
                    <Edit3 :size="12" /><span>编辑</span>
                  </button>
                  <button class="btn btn-sm" type="button" style="margin-right: 6px" @click="toggleClPublished(rel)">
                    {{ rel.published ? '撤回草稿' : '公开展示' }}
                  </button>
                  <button class="btn btn-sm btn-danger btn-icon" type="button" title="删除" @click="deleteChangelog(rel)">
                    <Trash2 :size="12" />
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>

    <!-- 3. Announcements Tab -->
    <template v-else-if="activeTab === 'announcements'">
      <section class="card" style="overflow: hidden">
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>公告标题与正文</th>
                <th>视觉级别</th>
                <th>可见范围</th>
                <th>状态</th>
                <th>最后更新</th>
                <th style="text-align: right">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="a in announcements" :key="a.id">
                <td style="max-width: 480px">
                  <div style="font-weight: 600; color: var(--text)">{{ a.title }}</div>
                  <div style="font-size: 12.5px; color: var(--text-secondary); margin-top: 3px; line-height: 1.5">{{ a.content }}</div>
                </td>
                <td>
                  <span class="badge" :class="a.level === 'danger' ? 'badge-danger' : a.level === 'warn' ? 'badge-warn' : 'badge-info'">
                    {{ a.level === 'danger' ? '紧急故障' : a.level === 'warn' ? '维护预告' : '平台动态' }}
                  </span>
                </td>
                <td>
                  <span class="badge">{{ a.scope === 'all' ? '全站（含游客）' : '仅登录租户' }}</span>
                </td>
                <td>
                  <span class="badge" :class="a.active ? 'badge-ok' : ''">{{ a.active ? 'Portal 展示中' : '已下线' }}</span>
                </td>
                <td class="num">{{ fmtTime(a.updatedAt) }}</td>
                <td style="text-align: right; white-space: nowrap">
                  <button class="btn btn-sm" type="button" style="margin-right: 6px" @click="openAnnModal(a)">
                    <Edit3 :size="12" /><span>编辑</span>
                  </button>
                  <button class="btn btn-sm" type="button" style="margin-right: 6px" @click="toggleAnn(a)">
                    {{ a.active ? '下线隐藏' : '上线展示' }}
                  </button>
                  <button class="btn btn-sm btn-danger btn-icon" type="button" title="删除" @click="deleteAnnouncement(a)">
                    <Trash2 :size="12" />
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>

    <!-- 4. Redemptions Tab -->
    <template v-else>
      <section class="kpi-grid" style="margin-bottom: 16px">
        <div class="kpi-card">
          <div class="kpi-label">累计发行兑换码</div>
          <div class="kpi-value num">{{ redStats.total }}</div>
          <div class="kpi-sub">支持租户门户「钱包与账单」自助核销</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">待核销可用</div>
          <div class="kpi-value num" style="color: var(--accent)">{{ redStats.unusedCount }} 张</div>
          <div class="kpi-sub num">合计待核销面额
            <span :title="redemptionAmount('unused', redStats.unusedAmt, formatExactDecimal)">{{ redemptionAmount('unused', redStats.unusedAmt) }}</span>
          </div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">已核销入账</div>
          <div class="kpi-value num" style="color: #166534" :title="redemptionAmount('redeemed', redStats.redeemedAmt, formatExactDecimal)">{{ redemptionAmount('redeemed', redStats.redeemedAmt) }}</div>
          <div class="kpi-sub num">共核销 {{ redStats.redeemedCount }} 张</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">已作废</div>
          <div class="kpi-value num">{{ redStats.revokedCount }}</div>
          <div class="kpi-sub">作废后立即禁止核销</div>
        </div>
      </section>

      <section class="card" style="overflow: hidden">
        <div class="toolbar">
          <div class="tabs" style="margin: 0; overflow: visible">
            <button type="button" class="tab-btn" :class="{ active: statusFilter === 'all' }" @click="statusFilter = 'all'; page = 1">全部</button>
            <button type="button" class="tab-btn" :class="{ active: statusFilter === 'unused' }" @click="statusFilter = 'unused'; page = 1">未使用</button>
            <button type="button" class="tab-btn" :class="{ active: statusFilter === 'redeemed' }" @click="statusFilter = 'redeemed'; page = 1">已核销</button>
            <button type="button" class="tab-btn" :class="{ active: statusFilter === 'revoked' }" @click="statusFilter = 'revoked'; page = 1">已作废</button>
          </div>
          <input v-model="searchText" class="input" style="max-width: 260px" placeholder="搜索兑换码 / 批次备注 / 团队…" @input="page = 1" />
        </div>

        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>兑换码</th>
                <th>批次标签</th>
                <th style="text-align: right">面额</th>
                <th>状态</th>
                <th>核销团队与时间</th>
                <th>有效期至</th>
                <th style="text-align: right">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r in pagedRedemptions" :key="r.code">
                <td><code class="mono" style="font-weight: 600">{{ r.code }}</code></td>
                <td>{{ r.label }}</td>
                <td class="num" style="text-align: right; font-weight: 600" :title="isUnknownSentinel(r.amount) ? '—' : formatExactDecimal(r.amount, r.currency)">{{ formatSummaryMoney(r.amount, r.currency) }}</td>
                <td>
                  <span class="badge" :class="r.status === 'unused' ? 'badge-ok' : r.status === 'redeemed' ? 'badge-info' : 'badge-danger'">
                    {{ redemptionStates[r.status] || r.status }}
                  </span>
                </td>
                <td>
                  <template v-if="r.redeemedTeam">
                    <div>{{ r.redeemedTeam }}</div>
                    <div style="font-size: 11.5px; color: var(--text-muted)">{{ fmtTime(r.redeemedAt) }}</div>
                  </template>
                  <span v-else style="color: var(--text-muted)">—</span>
                </td>
                <td class="num">{{ r.expiresAt ? fmtTime(r.expiresAt) : '永久有效' }}</td>
                <td style="text-align: right; white-space: nowrap">
                  <button class="btn btn-sm" type="button" style="margin-right: 6px" @click="copyCode(r.code)">
                    <Copy :size="12" /><span>复制</span>
                  </button>
                  <button v-if="r.status === 'unused'" class="btn btn-sm btn-danger" type="button" @click="revokeCode(r.code)">
                    <Ban :size="12" /><span>作废</span>
                  </button>
                </td>
              </tr>
              <tr v-if="!pagedRedemptions.length">
                <td colspan="7" style="text-align: center; padding: 32px; color: var(--text-muted)">暂无符合条件的兑换码</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="adminSession.mode === 'live' ? redemptionTotal : filteredRedemptions.length" />
      </section>
    </template>

    <!-- Send Inbox Modal -->
    <dialog ref="inboxDialog" class="modal" @click.self="inboxDialog?.close()">
      <form class="modal-inner" @submit.prevent="sendInbox">
        <div class="modal-header">
          <h3>定向推送租户站内信</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="inboxDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="alert alert-info" style="margin: 0">
            <strong>适用场景：</strong>向指定客户群或团队<strong>一次性定向发送</strong>账务提醒、配额调整或故障说明，消息进入租户 Portal「站内信」收件箱（发送后不可撤回；如需全站长期顶部提示请使用「平台公告」）。
          </div>
          <div class="form-grid">
            <div class="field">
              <label for="ibx-scope">投递目标</label>
              <select id="ibx-scope" v-model="inboxModal.targetScope" class="select">
                <option v-for="(label, key) in targetScopeLabels" :key="key" :value="key">{{ label }}</option>
              </select>
            </div>
            <div class="field">
              <label for="ibx-cat">消息分类</label>
              <select id="ibx-cat" v-model="inboxModal.category" class="select">
                <option value="release">发布与上新</option>
                <option value="billing">账务与额度</option>
                <option value="ops">协议与运维</option>
              </select>
            </div>
          </div>
          <div class="field">
            <label for="ibx-title">站内信标题</label>
            <input id="ibx-title" v-model="inboxModal.title" class="input" placeholder="如：Gemini 2.5 Pro 已开放原生协议" required />
          </div>
          <div class="field">
            <label for="ibx-content">正文内容</label>
            <textarea id="ibx-content" v-model="inboxModal.content" class="textarea" rows="4" placeholder="输入推送给目标团队/用户的详细通知内容…" required />
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="inboxDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit">立即投递</button>
        </div>
      </form>
    </dialog>

    <!-- Add/Edit Changelog Modal -->
    <dialog ref="clDialog" class="modal" @click.self="clDialog?.close()">
      <form class="modal-inner" @submit.prevent="saveChangelog">
        <div class="modal-header">
          <h3>{{ clModal.id ? '编辑发布历史记录' : '新增发布历史记录' }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="clDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div style="display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px">
            <div class="field">
              <label for="cl-date">发布日期</label>
              <input id="cl-date" v-model="clModal.date" class="input num" type="date" required />
            </div>
            <div class="field">
              <label for="cl-ver">版本号</label>
              <input id="cl-ver" v-model="clModal.version" class="input mono" placeholder="v2026.11.5" required />
            </div>
            <div class="field">
              <label for="cl-cat">变更分类</label>
              <select id="cl-cat" v-model="clModal.category" class="select">
                <option value="protocol">协议与入口</option>
                <option value="model">新模型上架</option>
                <option value="feature">网关能力</option>
                <option value="pricing">价格调整</option>
                <option value="deprecation">下线预告</option>
              </select>
            </div>
          </div>
          <div class="field">
            <label for="cl-title">发布标题</label>
            <input id="cl-title" v-model="clModal.title" class="input" placeholder="简明概括本次上架、协议变更或调价" required />
          </div>
          <div class="field">
            <label for="cl-sum">概要说明</label>
            <textarea id="cl-sum" v-model="clModal.summary" class="textarea" rows="2" required />
          </div>
          <div class="field">
            <label for="cl-models">涉及公开模型（逗号分隔）</label>
            <input id="cl-models" v-model="clModal.modelsText" class="input mono" placeholder="gemini-2.5-pro, gemini-2.5-flash" />
          </div>
          <div class="field">
            <label for="cl-hl">变更要点（每行一条）</label>
            <textarea id="cl-hl" v-model="clModal.highlightsText" class="textarea" rows="3" placeholder="每行填写一条关键变更说明…" />
          </div>
          <div class="field">
            <label>可见性与发布状态</label>
            <div class="tabs" style="margin: 0; width: fit-content">
              <button type="button" class="tab-btn" :class="{ active: clModal.published }" @click="clModal.published = true">公开发布</button>
              <button type="button" class="tab-btn" :class="{ active: !clModal.published }" @click="clModal.published = false">仅存为草稿</button>
            </div>
            <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 4px">
              {{ clModal.published ? '提交后将展示在租户 Portal 左侧「发布历史」时间线中，所有访问者可见。' : '仅保存在后台列表，不会对外展示；适合提前起草版本日志，待上线时再一键公开。' }}
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="clDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit">{{ clModal.published ? (clModal.id ? '保存并公开' : '立即发布记录') : '存为草稿' }}</button>
        </div>
      </form>
    </dialog>

    <!-- Batch Generate Redemption Modal -->
    <dialog ref="genDialog" class="modal" @click.self="genDialog?.close()">
      <form class="modal-inner" @submit.prevent="generateBatch">
        <div class="modal-header">
          <h3>批量生成兑换码</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="genDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field">
              <label for="gen-prefix">码段前缀</label>
              <input id="gen-prefix" v-model="genModal.prefix" class="input mono" placeholder="LGW" required />
            </div>
            <div class="field">
              <label for="gen-label">批次标签</label>
              <input id="gen-label" v-model="genModal.label" class="input" placeholder="如：新客体验赠金" required />
            </div>
          </div>
          <div style="display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px">
            <div class="field">
              <label for="gen-amt">单张面额（十进制）</label>
              <input id="gen-amt" v-model="genModal.amount" class="input num" type="text" inputmode="decimal" required placeholder="100" />
            </div>
            <div class="field">
              <label for="gen-cur">币种</label>
              <select id="gen-cur" v-model="genModal.currency" class="select mono">
                <option value="CNY">CNY</option>
                <option value="USD">USD</option>
              </select>
            </div>
            <div class="field">
              <label for="gen-cnt">生成张数</label>
              <input id="gen-cnt" v-model.number="genModal.count" class="input num" type="number" min="1" max="50" required />
            </div>
            <div class="field">
              <label for="gen-exp">有效天数 (0=永久)</label>
              <input id="gen-exp" v-model.number="genModal.expireDays" class="input num" type="number" min="0" required />
            </div>
          </div>
          <div class="alert alert-info" style="margin: 0">
            <span>本次将生成 <strong>{{ genModal.count }}</strong> 张面额 <strong>{{ fmtMoney(genModal.amount, genModal.currency) }}</strong> 的兑换码；租户在 Portal「钱包与账单 → 兑换码充值」核销后将实时入账。</span>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="genDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit">立即生成</button>
        </div>
      </form>
    </dialog>

    <!-- Announcement Modal -->
    <dialog ref="annDialog" class="modal" @click.self="annDialog?.close()">
      <form class="modal-inner" @submit.prevent="saveAnnouncement">
        <div class="modal-header">
          <h3>{{ annModal.id ? '编辑平台公告' : '新建平台公告' }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="annDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="field">
            <label for="ann-title">公告短标题</label>
            <input id="ann-title" v-model="annModal.title" class="input" placeholder="如：模型上新 / 维护通知" required />
          </div>
          <div class="form-grid">
            <div class="field">
              <label for="ann-level">提示级别</label>
              <select id="ann-level" v-model="annModal.level" class="select">
                <option value="info">平台动态 (蓝色)</option>
                <option value="warn">维护预告 (琥珀色)</option>
                <option value="danger">紧急故障 (红色)</option>
              </select>
            </div>
            <div class="field">
              <label for="ann-scope">展示范围</label>
              <select id="ann-scope" v-model="annModal.scope" class="select">
                <option value="all">全站（含游客模型广场）</option>
                <option value="authenticated">仅登录后租户控制台</option>
              </select>
            </div>
          </div>
          <div class="field">
            <label for="ann-content">公告正文</label>
            <textarea id="ann-content" v-model="annModal.content" class="textarea" rows="3" placeholder="输入将展示在 Portal 顶部横幅中的简明说明…" required />
          </div>
          <div class="field">
            <label>发布状态</label>
            <div class="tabs" style="margin: 0; width: fit-content">
              <button type="button" class="tab-btn" :class="{ active: annModal.active }" @click="annModal.active = true">发布上线</button>
              <button type="button" class="tab-btn" :class="{ active: !annModal.active }" @click="annModal.active = false">{{ annModal.id ? '下线 / 暂不展示' : '存为草稿' }}</button>
            </div>
            <div style="font-size: 11.5px; color: var(--text-muted); margin-top: 4px">
              {{ annModal.active ? '提交后将实时展示在 Portal 顶部横幅，面向所选范围的所有租户可见。' : '仅保存在公告列表，不会在 Portal 顶部横幅显示；适合提前准备维护预告或撤下旧公告。' }}
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="annDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit">
            {{ annModal.active ? (annModal.id ? '保存并发布' : '立即发布公告') : (annModal.id ? '保存并下线' : '存为草稿') }}
          </button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.toolbar {
  padding: 13px 16px;
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
</style>
