<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { Copy, KeyRound, Play, Plus, Shield, SlidersHorizontal, Terminal, Trash2, X } from 'lucide-vue-next'
import { keyPrefix, validKeyTag } from '../utils/modelKey.js'
import PaginationBar from '../components/PaginationBar.vue'
import ClientSetupDrawer from '../components/ClientSetupDrawer.vue'
import ContextTip from '../components/ContextTip.vue'
import { formatInt, formatTime, portalApi, session } from '../api/client.js'
import { formatExactDecimal, formatSummaryMoney, isUnknownSentinel, resolveModelApiUrls } from '../utils/format.js'

const clientSetup = ref(null)
const props = defineProps({
  team: { type: Object, required: true },
})
const emit = defineEmits(['toast', 'open-playground'])

const loading = ref(false)
const keys = ref([])
const createDialog = ref(null)
const guardrailDialog = ref(null)
const expiryChanged = ref(false)
const revokeTarget = ref(null)
const revokeDialog = ref(null)
const issuedSecret = ref(null)
const issuing = ref(false)
const copying = ref(false)
const copyFailed = ref(false)

const form = reactive({
  name: '',
  keyTag: '',
  retryEnabled: true,
  affinityEnabled: false,
  allowProtocolConversion: false,
  expirePreset: 'never', // 'never' | '7d' | '30d' | '90d'
  budgetPeriod: 'monthly',
  budgetCurrency: 'CNY',
  budgetLimit: '',
  rpmLimit: '',
  tpmLimit: '',
  allowedIpsText: '',
  restrictModels: false,
  allowedModels: [],
})

const invalidTag = computed(() => !!form.keyTag && !validKeyTag(form.keyTag))
const editingKey = ref(null)
const guardForm = reactive({
  expirePreset: 'never',
  budgetPeriod: 'monthly',
  budgetCurrency: 'CNY',
  budgetLimit: '',
  rpmLimit: '',
  tpmLimit: '',
  allowedIpsText: '',
  restrictModels: false,
  allowedModels: [],
})


const page = ref(1)
const pageSize = ref(10)
const teamKeys = computed(() => keys.value.filter(k => k.teamId === props.team.id))
const pagedKeys = computed(() => teamKeys.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value))
const teamModels = computed(() => props.team?.models || [])
const apiUrls = computed(() => resolveModelApiUrls(session.modelApiBase))
const ownsKey = key => session.mode === 'demo' || key.userId === session.user?.id || key.ownerUserId === session.user?.id

watch(() => form.retryEnabled, (val) => {
  if (!val) form.affinityEnabled = false
})

function computeExpiresAt(preset) {
  if (!preset || preset === 'never') return null
  const days = preset === '7d' ? 7 : preset === '30d' ? 30 : 90
  return new Date(Date.now() + days * 86400_000).toISOString()
}

function fmtExpire(iso) {
  if (!iso) return '永不过期'
  const diffDays = Math.ceil((new Date(iso).getTime() - Date.now()) / 86400_000)
  if (diffDays <= 0) return '已过期'
  return `${diffDays} 天后过期`
}

function parseIpListScan(text) {
  const s = String(text || '')
  const out = []
  let cur = ''
  for (let i = 0; i < s.length; i++) {
    const ch = s[i]
    if (ch === ',' || ch === '\n' || ch === '\r' || ch === ' ' || ch === '\t') {
      if (cur) { out.push(cur); cur = '' }
    } else {
      cur += ch
    }
  }
  if (cur) out.push(cur)
  return Array.from(new Set(out))
}

function hasBudgetLimit(k) {
  if (!k || isUnknownSentinel(k.budgetLimit)) return false
  const n = Number(k.budgetLimit)
  return Number.isFinite(n) && n > 0
}

function budgetPct(k) {
  if (!hasBudgetLimit(k)) return 0
  const used = Math.max(0, Number(k.budgetUsed || 0))
  const lim = Number(k.budgetLimit)
  return Math.min(100, Math.round((used / lim) * 100))
}

function hasPositiveLimit(val) {
  if (val == null || isUnknownSentinel(val)) return false
  const n = Number(val)
  return Number.isFinite(n) && n > 0
}

let keyListRevision = 0
async function load() {
  const revision = ++keyListRevision
  const team = props.team
  keys.value = []
  loading.value = true
  try {
    const result = await portalApi.listKeys({ teamId: team.id, scope: team.teamAdmin ? 'team' : undefined })
    if (revision === keyListRevision) keys.value = result
  } catch (e) {
    if (revision === keyListRevision) emit('toast', e.message, 'danger')
  } finally {
    if (revision === keyListRevision) loading.value = false
  }
}

function openCreate() {
  Object.assign(form, {
    name: '',
    keyTag: '',
    retryEnabled: true,
    affinityEnabled: false,
    allowProtocolConversion: false,
    expirePreset: 'never',
    budgetPeriod: 'monthly',
    budgetCurrency: 'CNY',
    budgetLimit: '',
    rpmLimit: '',
    tpmLimit: '',
    allowedIpsText: '',
    restrictModels: false,
    allowedModels: teamModels.value.slice(0, 2),
  })
  issuedSecret.value = null
  copyFailed.value = false
  createDialog.value?.showModal()
}

async function submitCreate() {
  if (issuing.value || issuedSecret.value || invalidTag.value || !form.name.trim()) return
  const payload = {
    teamId: props.team.id,
    name: form.name.trim(),
    retryEnabled: form.retryEnabled,
    affinityEnabled: form.affinityEnabled,
    allowProtocolConversion: form.allowProtocolConversion,
    budgetPeriod: form.budgetPeriod,
    budgetCurrency: form.budgetCurrency,
    allowedModels: form.restrictModels ? [...form.allowedModels] : [],
  }
  if (form.keyTag) payload.keyTag = form.keyTag
  const exp = computeExpiresAt(form.expirePreset)
  if (exp) payload.expiresAt = exp
  const budgetStr = String(form.budgetLimit || '').trim()
  if (budgetStr) payload.budgetLimit = budgetStr
  const rpmStr = String(form.rpmLimit || '').trim()
  if (rpmStr) payload.rpmLimit = Number.parseInt(rpmStr, 10)
  const tpmStr = String(form.tpmLimit || '').trim()
  if (tpmStr) payload.tpmLimit = Number.parseInt(tpmStr, 10)
  const ips = parseIpListScan(form.allowedIpsText)
  if (ips.length > 256) {
    emit('toast', 'IP 白名单最多配置 256 条', 'danger')
    return
  }
  if (ips.length) payload.allowedIps = ips

  issuing.value = true
  try {
    const res = await portalApi.createKey(payload)
    issuedSecret.value = {
      ...res,
      name: form.name.trim(),
      allowedModels: form.restrictModels ? [...form.allowedModels] : [],
    }
    await load()
    emit('toast', 'API Key 已签发，请立即妥善保存明文凭证')
  } catch (e) {
    emit('toast', e.message, 'danger')
  } finally {
    issuing.value = false
  }
}

function closeCreate() {
  if (issuing.value || copying.value) return
  if (issuedSecret.value && !window.confirm('已将 API Key 保存到安全位置？关闭后无法再次查看完整密钥。')) return
  createDialog.value?.close()
  issuedSecret.value = null
}

async function copyIssued(tryNow) {
  if (!issuedSecret.value || copying.value) return
  copying.value = true
  copyFailed.value = false
  const keyId = issuedSecret.value.id
  try {
    await navigator.clipboard.writeText(issuedSecret.value.apiKey)
  } catch {
    copyFailed.value = true
    return
  } finally {
    copying.value = false
  }
  if (!tryNow) {
    emit('toast', '已复制 API Key，请妥善保存')
    return
  }
  // 只传记录 ID，密钥由用户粘贴进当前调试页。
  issuedSecret.value = null
  createDialog.value?.close()
  emit('open-playground', { keyId })
}

function openGuardrails(k) {
  expiryChanged.value = false
  editingKey.value = k
  Object.assign(guardForm, {
    expirePreset: k.expiresAt ? '30d' : 'never',
    budgetPeriod: k.budgetPeriod || 'monthly',
    budgetCurrency: k.budgetCurrency || 'CNY',
    budgetLimit: hasBudgetLimit(k) ? String(k.budgetLimit) : '',
    rpmLimit: hasPositiveLimit(k.rpmLimit) ? String(k.rpmLimit) : '',
    tpmLimit: hasPositiveLimit(k.tpmLimit) ? String(k.tpmLimit) : '',
    allowedIpsText: (k.allowedIps || []).join('\n'),
    restrictModels: Boolean(k.allowedModels?.length),
    allowedModels: k.allowedModels?.length ? [...k.allowedModels] : teamModels.value.slice(0, 2),
  })
  guardrailDialog.value?.showModal()
}

async function saveGuardrails() {
  if (!editingKey.value) return
  const ips = parseIpListScan(guardForm.allowedIpsText)
  if (ips.length > 256) {
    emit('toast', 'IP 白名单最多配置 256 条', 'danger')
    return
  }
  const budgetStr = String(guardForm.budgetLimit || '').trim()
  const rpmStr = String(guardForm.rpmLimit || '').trim()
  const tpmStr = String(guardForm.tpmLimit || '').trim()

  const payload = {
    budgetCurrency: guardForm.budgetCurrency,
    budgetPeriod: guardForm.budgetPeriod,
    budgetLimit: budgetStr ? budgetStr : '-1',
    rpmLimit: rpmStr ? Number.parseInt(rpmStr, 10) : -1,
    tpmLimit: tpmStr ? Number.parseInt(tpmStr, 10) : -1,
    allowedModels: guardForm.restrictModels ? [...guardForm.allowedModels] : [],
    allowedIps: ips,
  }
  if (expiryChanged.value) {
    if (guardForm.expirePreset === 'never') {
      payload.neverExpires = true
    } else {
      payload.expiresAt = computeExpiresAt(guardForm.expirePreset)
    }
  }

  try {
    await portalApi.updateKeyGuardrails(editingKey.value.id, payload)
    guardrailDialog.value?.close()
    await load()
    emit('toast', '已更新 Key 安全护栏规则')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function togglePolicy(key, patch) {
  const next = {
    retryEnabled: patch.retryEnabled ?? key.retryEnabled,
    affinityEnabled: patch.affinityEnabled ?? key.affinityEnabled,
  }
  if (!next.retryEnabled) next.affinityEnabled = false
  try {
    await portalApi.updateKeyPolicy(key.id, next)
    key.retryEnabled = next.retryEnabled
    key.affinityEnabled = next.affinityEnabled
    emit('toast', `已更新 ${key.name} 的路由策略`)
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function toggleProtocolConversion(key, enabled) {
  try {
    await portalApi.setKeyProtocolConversion(key.id, enabled)
    key.allowProtocolConversion = enabled
    key.protocolConversionEffective = enabled && !!props.team?.allowProtocolConversion
    emit('toast', enabled ? `已开启 ${key.name} 的协议转换开关` : `已关闭 ${key.name} 的协议转换开关`)
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

function askRevoke(key) {
  revokeTarget.value = key
  revokeDialog.value?.showModal()
}

async function confirmRevoke() {
  if (!revokeTarget.value) return
  try {
    await portalApi.revokeKey(revokeTarget.value.id)
    emit('toast', `已吊销 ${revokeTarget.value.name}（各 Gateway 最多 30 秒生效）`)
    revokeDialog.value?.close()
    await load()
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function copyText(val, label = '内容') {
  try {
    await navigator.clipboard.writeText(val)
    emit('toast', `已复制${label}`)
  } catch {
    emit('toast', '复制失败', 'warn')
  }
}

function toggleModelInList(arr, modelId) {
  const idx = arr.indexOf(modelId)
  if (idx >= 0) arr.splice(idx, 1)
  else arr.push(modelId)
}

onMounted(load)
watch(() => [props.team.id, props.team.teamAdmin, session.mode], load)
</script>

<template>
  <div>
    <ClientSetupDrawer ref="clientSetup" :team="team" />
    <div class="page-head">
      <div>
        <h1>API Key 管理与安全护栏</h1>
        <p>为团队 <strong>{{ team.name }}</strong> 签发调用凭证，可独立配置单 Key 预算上限、RPM/TPM 限速、IP 白名单、有效期、模型白名单与协议转换。</p>
      </div>
      <div style="display: flex; gap: 8px; flex-wrap: wrap">
        <button class="btn" type="button" @click="clientSetup?.open()">
          <Terminal :size="14" /> 接入我的软件
        </button>
        <button class="btn btn-primary" type="button" @click="openCreate">
          <Plus :size="15" :stroke-width="2" />
          <span>新建 API Key</span>
        </button>
      </div>
    </div>

    <div class="card">
      <div class="table-wrap">
        <table class="data-table keys-table">
          <thead>
            <tr>
              <th>名称与标识</th>
              <th>预算护栏 / 有效期</th>
              <th>模型 / IP / 限速</th>
              <th>故障重试 / 协议转换</th>
              <th style="text-align: right">近 24h 调用</th>
              <th style="text-align: right">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="k in pagedKeys" :key="k.id">
              <td>
                <div style="font-weight: 600">{{ k.name }}</div>
                <div class="key-meta mono">
                  <span>{{ k.keyPrefix || k.id }}</span>
                  <span v-if="formatTime(k.lastUsedAt) !== '—'">{{ formatTime(k.lastUsedAt) }}</span>
                </div>
              </td>
              <td style="min-width: 170px">
                <template v-if="hasBudgetLimit(k)">
                  <div class="num" style="font-size: 12px; display: flex; justify-content: space-between; margin-bottom: 4px">
                    <span :title="formatExactDecimal(k.budgetLimit, k.budgetCurrency || 'CNY')">{{ k.budgetPeriod === 'daily' ? '日限' : '月限' }} {{ formatSummaryMoney(k.budgetLimit, k.budgetCurrency || 'CNY') }}</span>
                    <strong>{{ budgetPct(k) }}%</strong>
                  </div>
                  <div class="mini-track">
                    <div class="mini-fill" :style="{ width: budgetPct(k) + '%', background: budgetPct(k) >= 80 ? 'var(--danger)' : 'var(--accent)' }" />
                  </div>
                </template>
                <span v-else class="badge">预算不限</span>
                <div style="font-size: 12px; color: var(--text-muted); margin-top: 4px">{{ fmtExpire(k.expiresAt) }}</div>
              </td>
              <td>
                <div style="display: flex; flex-wrap: wrap; gap: 4px">
                  <span class="badge" :class="k.allowedModels?.length ? 'badge-brand' : ''">
                    {{ k.allowedModels?.length ? `限定 ${k.allowedModels.length} 个模型` : '全部授权模型' }}
                  </span>
                  <span v-if="k.allowedIps?.length" class="badge badge-info">IP 白名单 {{ k.allowedIps.length }}</span>
                </div>
                <div class="num key-limits">
                  <span>RPM：{{ hasPositiveLimit(k.rpmLimit) ? `${formatInt(k.rpmLimit)}/min` : '无限制' }}</span>
                  <span>TPM：{{ hasPositiveLimit(k.tpmLimit) ? `${formatInt(k.tpmLimit)}/min` : '无限制' }}</span>
                </div>
              </td>
              <td>
                <div style="display: flex; flex-direction: column; gap: 6px">
                  <label class="switch-label">
                    <input class="switch" type="checkbox" role="switch" :checked="k.retryEnabled" :disabled="!ownsKey(k)" @change="togglePolicy(k, { retryEnabled: $event.target.checked })" />
                    <span>有序重试</span>
                  </label>
                  <label class="switch-label" :style="{ opacity: k.retryEnabled ? 1 : 0.48 }">
                    <input class="switch" type="checkbox" role="switch" :checked="k.affinityEnabled" :disabled="!ownsKey(k) || !k.retryEnabled" @change="togglePolicy(k, { affinityEnabled: $event.target.checked })" />
                    <span>渠道亲和</span>
                  </label>
                  <label class="switch-label">
                    <input class="switch" type="checkbox" role="switch" :checked="!!k.allowProtocolConversion" :disabled="!ownsKey(k)" @change="toggleProtocolConversion(k, $event.target.checked)" />
                    <span>协议转换</span>
                    <span v-if="k.protocolConversionEffective" class="badge badge-ok" style="font-size: 10.5px">已生效</span>
                    <span v-else-if="k.allowProtocolConversion" class="badge badge-warn" style="font-size: 10.5px" title="团队级协议转换未开启">待团队开启</span>
                  </label>
                </div>
              </td>
              <td class="num" style="text-align: right; font-weight: 600; white-space: nowrap">
                {{ k.requests24h == null || k.requests24h < 0 ? '未知' : formatInt(k.requests24h) }}
              </td>
              <td style="text-align: right; white-space: nowrap">
                <div style="display: inline-flex; align-items: center; gap: 4px">
                  <button class="btn btn-sm" type="button" title="在 Playground 使用此 Key 在线试调" @click="emit('open-playground', { keyId: k.id })">
                    <Play :size="12" /> 试调
                  </button>
                  <button class="btn btn-sm" type="button" @click="clientSetup?.open(k.allowedModels || [])" title="根据此 Key 的授权生成软件配置">
                    <Terminal :size="13" /> 接入向导
                  </button>
                  <button :disabled="!ownsKey(k)" class="btn btn-sm btn-ghost btn-icon" type="button" aria-label="配置安全护栏" @click="openGuardrails(k)" title="配置护栏">
                    <SlidersHorizontal :size="13" />
                  </button>
                  <button class="btn btn-sm btn-ghost btn-icon" type="button" style="color: var(--danger)" :disabled="!ownsKey(k)" aria-label="吊销 API Key" @click="askRevoke(k)" title="吊销 Key">
                    <Trash2 :size="13" />
                  </button>
                </div>
              </td>
            </tr>
            <tr v-if="!pagedKeys.length">
              <td colspan="6" class="empty-state">当前团队暂无 API Key，点击右上角「新建 API Key」签发。</td>
            </tr>
          </tbody>
        </table>
      </div>
      <PaginationBar v-model:page="page" v-model:page-size="pageSize" :total="teamKeys.length" />
    </div>

    <div class="alert alert-info" style="margin-top: 14px; display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap">
      <span>
        <strong>兼容客户端余额查询：</strong>ChatBox / NextChat / Cherry Studio 等客户端可直接携带普通模型 Key 查询
        <code class="mono">{{ apiUrls.rootNoSlash }}/v1/dashboard/billing/subscription</code> 与
        <code class="mono">{{ apiUrls.rootNoSlash }}/v1/dashboard/billing/usage</code>（亦支持省略 <code class="mono">/v1</code>；支持 <code class="mono">start_date</code> / <code class="mono">end_date</code>，不含诊断 Key）。
      </span>
      <button class="btn btn-sm" type="button" @click="copyText(`${apiUrls.rootNoSlash}/v1/dashboard/billing/subscription`, '余额查询地址')">
        <Copy :size="12" /> 复制地址
      </button>
    </div>

    <!-- Create Key Modal -->
    <dialog ref="createDialog" class="modal modal-lg" @click.self="closeCreate" @cancel.prevent="closeCreate">
      <form class="modal-inner" @submit.prevent="submitCreate">
        <div class="modal-header">
          <h3><KeyRound :size="16" style="vertical-align: -2px; margin-right: 6px; color: var(--accent)" />{{ issuedSecret ? 'API Key 签发成功 · 一键接入' : '新建 API Key 与安全护栏' }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" :disabled="issuing || copying" @click="closeCreate"><X :size="16" /></button>
        </div>

        <div v-if="issuedSecret" class="modal-body">
          <div class="alert alert-warn" style="margin: 0">
            请先妥善保存 API Key，关闭后无法再次查看。复制并去试调会关闭此窗口，请在下一页手动粘贴。
          </div>
          <div v-if="copyFailed" class="alert alert-danger" role="alert">复制失败，请选中下方完整密钥手动复制并保存。</div>
          <div class="secret-box">
            <code class="mono" style="word-break: break-all">{{ issuedSecret.apiKey }}</code>
            <button class="btn btn-sm btn-primary" type="button" :disabled="copying" @click="copyIssued(false)">
              <Copy :size="13" /> 复制 Key
            </button>
          </div>
          <button class="btn" type="button" @click="clientSetup?.open(issuedSecret.allowedModels)">
            <Terminal :size="14" /> 接入我的软件
          </button>
          <p class="hint">配置只含占位符，完整 Key 请在此处单独复制并保存。</p>
        </div>

        <div v-else class="modal-body">
          <div class="field">
            <label>Key 名称</label>
            <input v-model="form.name" class="input" placeholder="如：生产客服系统 / 临时评测 Key" required />
          </div>
          <div class="field">
            <label for="new-key-tag">业务标签（可选）</label>
            <input id="new-key-tag" v-model="form.keyTag" class="input mono" placeholder="如 userapi-dev"
              autocomplete="off" autocapitalize="none" spellcheck="false" :aria-invalid="invalidTag" aria-describedby="key-tag-hint" />
            <small id="key-tag-hint" class="hint" :style="invalidTag ? { color: 'var(--danger)' } : null">只允许 1～16 位小写字母、数字和连字符，首尾不能是连字符。</small>
            <small v-if="!invalidTag" class="hint">格式预览 <code class="mono">{{ keyPrefix(form.keyTag) }}&lt;43 位随机串&gt;</code></small>
          </div>

          <div class="grid-3">
            <div class="field">
              <label>有效期</label>
              <select v-model="form.expirePreset" class="select">
                <option value="never">永不过期</option>
                <option value="7d">7 天后自动失效</option>
                <option value="30d">30 天后自动失效</option>
                <option value="90d">90 天后自动失效</option>
              </select>
            </div>
            <div class="field" style="grid-column: span 2">
              <label>单 Key 预算上限（留空不限）</label>
              <div style="display: flex; gap: 6px">
                <select v-model="form.budgetPeriod" class="select" style="width: 88px">
                  <option value="daily">每日</option>
                  <option value="monthly">每月</option>
                </select>
                <select v-model="form.budgetCurrency" class="select" style="width: 84px">
                  <option value="CNY">CNY</option>
                  <option value="USD">USD</option>
                </select>
                <input v-model="form.budgetLimit" class="input num" type="text" inputmode="decimal" placeholder="如 500 或 1200.50（留空不限）" />
              </div>
            </div>
          </div>

          <div class="grid-2">
            <div class="field">
              <label>单 Key RPM 限速（次/分，留空不限）</label>
              <input v-model="form.rpmLimit" class="input num" type="text" inputmode="numeric" placeholder="如 120" />
            </div>
            <div class="field">
              <label>单 Key TPM 限速（Tokens/分，留空不限）</label>
              <input v-model="form.tpmLimit" class="input num" type="text" inputmode="numeric" placeholder="如 240000（留空不限）" />
            </div>
          </div>

          <div class="field">
            <label>允许来源 IP / CIDR 白名单（每行或逗号分隔，最多 256 条，留空不限）</label>
            <textarea v-model="form.allowedIpsText" class="textarea mono" rows="3" placeholder="10.20.0.0/16&#10;203.0.113.18" />
          </div>

          <div class="field">
            <label style="display: flex; align-items: center; gap: 8px; cursor: pointer">
              <input v-model="form.restrictModels" class="switch" type="checkbox" role="switch" />
              <span><Shield :size="13" style="vertical-align: -2px; color: var(--accent)" /> 开启模型白名单限制（防止凭证泄露误调高价模型）</span>
            </label>
            <div v-if="form.restrictModels" class="model-check-grid">
              <label v-for="m in teamModels" :key="m" class="m-chip" :class="{ active: form.allowedModels.includes(m) }">
                <input type="checkbox" :checked="form.allowedModels.includes(m)" @change="toggleModelInList(form.allowedModels, m)" />
                <span class="mono">{{ m }}</span>
              </label>
            </div>
          </div>

          <div style="display: flex; gap: 16px; flex-wrap: wrap; align-items: center; padding-top: 4px">
            <label class="switch-label"><input v-model="form.retryEnabled" class="switch" type="checkbox" role="switch" /><span>开启有序故障重试</span></label>
            <label class="switch-label" :style="{ opacity: form.retryEnabled ? 1 : 0.48 }">
              <input v-model="form.affinityEnabled" class="switch" type="checkbox" role="switch" :disabled="!form.retryEnabled" /><span>开启渠道亲和</span>
            </label>
            <ContextTip
              title="故障重试与渠道亲和怎么选？"
              :sections="[
                {
                  heading: '推荐策略',
                  items: [
                    '有序故障重试（推荐开启）：当主渠道触发 429/5xx 且尚未返回首帧时，网关自动切换到备用渠道提升可用性。',
                    '渠道亲和（长上下文 / 多轮对话推荐）：在保证故障切换的前提下，同一 Key 优先路由到同一上游站，大幅提高 Prompt Cache 缓存命中率。',
                  ],
                },
              ]"
            />
            <label class="switch-label">
              <input v-model="form.allowProtocolConversion" class="switch" type="checkbox" role="switch" />
              <span>允许协议转换（团队级：{{ team.allowProtocolConversion ? '已开' : '未开' }}）</span>
            </label>
          </div>
        </div>

        <div class="modal-footer">
          <template v-if="issuedSecret">
            <button class="btn" type="button" :disabled="copying || issuing" @click="closeCreate">稍后使用</button>
            <button class="btn btn-primary" type="button" :disabled="copying" @click="copyIssued(true)">
              <Play :size="13" /> 复制并去试调
            </button>
          </template>
          <template v-else>
            <button class="btn" type="button" :disabled="issuing" @click="closeCreate">取消</button>
            <button class="btn btn-primary" type="submit" :disabled="issuing || invalidTag || (form.restrictModels && !form.allowedModels.length)">{{ issuing ? '签发中…' : '签发 API Key' }}</button>
          </template>
        </div>
      </form>
    </dialog>

    <!-- Edit Guardrails Modal -->
    <dialog ref="guardrailDialog" class="modal" @click.self="guardrailDialog?.close()">
      <form class="modal-inner" @submit.prevent="saveGuardrails">
        <div class="modal-header">
          <h3>配置 Key 安全护栏 · {{ editingKey?.name }}</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" @click="guardrailDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <div class="field">
            <label>有效期（当前：{{ fmtExpire(editingKey?.expiresAt) }}）</label>
            <select v-model="guardForm.expirePreset" class="select" @change="expiryChanged = true">
              <option value="never">设为永不过期</option>
              <option value="7d">重置为 7 天后过期</option>
              <option value="30d">重置为 30 天后过期</option>
              <option value="90d">重置为 90 天后过期</option>
            </select>
            <div class="sub" style="margin-top: 3px">未改动下拉项将保持原有到期时间；切为「永不过期」将显式清除过期限制。</div>
          </div>
          <div class="field">
            <label>单 Key 预算上限（留空提交 "-1" 清除为无限制）</label>
            <div style="display: flex; gap: 6px">
              <select v-model="guardForm.budgetPeriod" class="select" style="width: 88px">
                <option value="daily">每日</option>
                <option value="monthly">每月</option>
              </select>
              <select v-model="guardForm.budgetCurrency" class="select" style="width: 84px">
                <option value="CNY">CNY</option>
                <option value="USD">USD</option>
              </select>
              <input v-model="guardForm.budgetLimit" class="input num" type="text" inputmode="decimal" placeholder="留空清除为无限制" />
            </div>
          </div>
          <div class="grid-2">
            <div class="field">
              <label>单 Key RPM 限速（留空清除为无限制）</label>
              <input v-model="guardForm.rpmLimit" class="input num" type="text" inputmode="numeric" placeholder="留空表示无限制" />
            </div>
            <div class="field">
              <label>单 Key TPM 限速（留空清除为无限制）</label>
              <input v-model="guardForm.tpmLimit" class="input num" type="text" inputmode="numeric" placeholder="留空表示无限制" />
            </div>
          </div>
          <div class="field">
            <label>IP / CIDR 白名单（清空即不限制来源 IP，最多 256 条）</label>
            <textarea v-model="guardForm.allowedIpsText" class="textarea mono" rows="3" placeholder="10.20.0.0/16, 203.0.113.18" />
          </div>
          <div class="field">
            <label style="display: flex; align-items: center; gap: 8px; cursor: pointer">
              <input v-model="guardForm.restrictModels" type="checkbox" />
              <span>启用允许模型白名单（取消勾选将清空限制）</span>
            </label>
            <div v-if="guardForm.restrictModels" class="model-check-grid">
              <label v-for="m in teamModels" :key="m" class="m-chip" :class="{ active: guardForm.allowedModels.includes(m) }">
                <input type="checkbox" :checked="guardForm.allowedModels.includes(m)" @change="toggleModelInList(guardForm.allowedModels, m)" />
                <span class="mono">{{ m }}</span>
              </label>
            </div>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="guardrailDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit" :disabled="guardForm.restrictModels && !guardForm.allowedModels.length">保存护栏</button>
        </div>
      </form>
    </dialog>

    <!-- Revoke Confirmation Modal -->
    <dialog ref="revokeDialog" class="modal" @click.self="revokeDialog?.close()">
      <div class="modal-inner">
        <div class="modal-header">
          <h3>吊销 API Key</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" @click="revokeDialog?.close()"><X :size="16" /></button>
        </div>
        <div class="modal-body">
          <p style="margin: 0">确定吊销 <strong>{{ revokeTarget?.name }}</strong>（<code class="mono">{{ revokeTarget?.keyPrefix }}</code>）吗？吊销后各 Gateway 节点<strong>最多 30 秒内生效</strong>，生效后该 Key 的调用将返回 401，且不可恢复。</p>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="revokeDialog?.close()">取消</button>
          <button class="btn btn-danger" type="button" @click="confirmRevoke">确认吊销</button>
        </div>
      </div>
    </dialog>
  </div>
</template>

<style scoped>
.switch-label { display: inline-flex; align-items: center; gap: 6px; font-size: 12.5px; cursor: pointer; white-space: nowrap; }
.switch-label > span { white-space: nowrap; }
.key-meta { display: flex; flex-wrap: wrap; gap: 2px 10px; font-size: 12px; color: var(--text-muted); margin-top: 2px; }
.key-meta > span { white-space: nowrap; }
.keys-table td:first-child { overflow-wrap: anywhere; }
.key-meta > span:first-child { white-space: normal; }
@media (max-width: 1359px) {
  table.keys-table th, table.keys-table td { padding-inline: 9px; }
}
.key-limits { display: flex; flex-wrap: wrap; gap: 2px 10px; font-size: 12px; color: var(--text-muted); margin-top: 4px; }
.key-limits > span { white-space: nowrap; }
.mini-track { height: 5px; border-radius: 999px; background: rgba(118, 118, 128, 0.14); overflow: hidden; }
.mini-fill { height: 100%; border-radius: 999px; }
.grid-3 { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; }
.grid-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
@media (max-width: 720px) { .grid-3, .grid-2 { grid-template-columns: 1fr; } }
.secret-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 14px;
  border-radius: 10px;
  background: #f6f7f9;
  border: 1px solid var(--border);
}
.model-check-grid { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 8px; }
.m-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 9px;
  border-radius: 7px;
  border: 1px solid var(--border);
  background: var(--surface-subtle);
  font-size: 11.5px;
  cursor: pointer;
}
.m-chip.active { background: rgba(0, 113, 227, 0.1); border-color: var(--accent); color: var(--accent); }
</style>
