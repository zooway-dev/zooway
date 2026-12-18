<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { Pencil, Plus, RefreshCw, Trash2, X } from 'lucide-vue-next'
import PaginationBar from '../components/PaginationBar.vue'
import ContextTip from '../components/ContextTip.vue'
import { adminSession, controlApi, uuid } from '../api/client.js'

const emit = defineEmits(['navigate', 'toast'])

const tab = ref('provider')
const loading = ref(false)
const providerMap = ref({})
const customerRules = ref([])
const teams = ref([])
const provPage = ref(1)
const provPageSize = ref(10)
const custPage = ref(1)
const custPageSize = ref(10)

const providerEntries = computed(() => Object.entries(providerMap.value || {}))
const pagedProviders = computed(() => providerEntries.value.slice((provPage.value - 1) * provPageSize.value, provPage.value * provPageSize.value))
const pagedCustomers = computed(() => customerRules.value.slice((custPage.value - 1) * custPageSize.value, custPage.value * custPageSize.value))

const provDialog = ref(null)
const provForm = reactive({ key: '', isNew: true, total: 100, basePercent: 80, grantPercent: 20, endpointsText: '' })

const custDialog = ref(null)
const custForm = reactive({ ruleId: '', scope: 'team', teamId: '', target: '', limit: 20, preallocatePercent: 0, batchSize: 5 })

async function load() {
  loading.value = true
  try {
    const [p, c, t] = await Promise.all([
      controlApi.listProviderConcurrency().catch(() => ({})),
      controlApi.listCustomerConcurrency().catch(() => []),
      controlApi.listTeams().catch(() => []),
    ])
    providerMap.value = p || {}
    customerRules.value = c || []
    teams.value = t || []
  } finally {
    loading.value = false
  }
}

function openProv(key = null, cfg = null) {
  provForm.isNew = !key
  provForm.key = key || ''
  provForm.total = cfg?.total ?? 100
  provForm.basePercent = cfg?.basePercent ?? 80
  provForm.grantPercent = cfg?.grantPercent ?? 20
  provForm.endpointsText = (cfg?.endpoints || []).join(', ')
  provDialog.value?.showModal()
}

async function saveProv() {
  try {
    const endpoints = provForm.endpointsText.split(',').map(s => s.trim()).filter(Boolean)
    await controlApi.saveProviderConcurrency(provForm.key.trim(), {
      total: Number(provForm.total),
      basePercent: Number(provForm.basePercent),
      grantPercent: Number(provForm.grantPercent),
      endpoints,
    })
    provDialog.value?.close()
    await load()
    emit('toast', '供应商并发池配置已保存')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function deleteProv(key) {
  try {
    await controlApi.deleteProviderConcurrency(key)
    await load()
    emit('toast', `已删除供应商并发池 ${key}`)
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

function openCust(rule = null) {
  custForm.ruleId = rule?.ruleId || uuid()
  custForm.scope = rule?.scope || 'team'
  custForm.teamId = rule?.teamId || teams.value[0]?.id || ''
  custForm.target = rule?.target || ''
  custForm.limit = rule?.limit ?? 20
  custForm.preallocatePercent = rule?.preallocatePercent ?? 0
  custForm.batchSize = rule?.batchSize ?? 5
  custDialog.value?.showModal()
}

async function saveCust() {
  try {
    await controlApi.saveCustomerConcurrency(custForm.ruleId, {
      scope: custForm.scope,
      teamId: custForm.teamId,
      target: custForm.scope === 'team' ? null : custForm.target.trim(),
      limit: Number(custForm.limit),
      preallocatePercent: Number(custForm.preallocatePercent),
      batchSize: Number(custForm.batchSize),
    })
    custDialog.value?.close()
    await load()
    emit('toast', '客户并发限额已保存')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

async function deleteCust(ruleId) {
  try {
    await controlApi.deleteCustomerConcurrency(ruleId)
    await load()
    emit('toast', '客户并发规则已移除')
  } catch (e) {
    emit('toast', e.message, 'danger')
  }
}

function teamName(id) {
  return teams.value.find(t => t.id === id)?.name || id
}

onMounted(load)
watch(() => adminSession.mode, load)
</script>

<template>
  <div>
    <div class="page-head">
      <div>
        <h1>并发调度管理</h1>
        <p>分别管理跨团队共享的上游供应商并发池（按分钟预分 + 305s 机动补领）与按团队配置的 4 维客户并发限额。</p>
      </div>
      <button class="btn" type="button" @click="load" :disabled="loading">
        <RefreshCw :size="14" :stroke-width="1.8" :class="{ spin: loading }" />
        <span>刷新</span>
      </button>
    </div>

    <div class="tabs">
      <button class="tab-btn" :class="{ active: tab === 'provider' }" type="button" @click="tab = 'provider'">供应商共享并发 ({{ Object.keys(providerMap).length }})</button>
      <button class="tab-btn" :class="{ active: tab === 'customer' }" type="button" @click="tab = 'customer'">客户并发限额 ({{ customerRules.length }})</button>
    </div>

    <template v-if="tab === 'provider'">
      <div class="card">
        <div class="card-header">
          <h2 style="display: inline-flex; align-items: center; gap: 6px">
            <span>供应商资源池 (providerConcurrencyKey)</span>
            <ContextTip
              title="供应商共享并发与动态补领说明"
              summary="多个 Gateway 实例共享同一供应商并发总额，防止压垮上游触发 429。"
              :sections="[
                {
                  heading: '核心参数含义',
                  items: [
                    '基础比例（如 80%）：按各在线 Pod 权重预先分配的保底在途名额。',
                    '补领比例（如 20%）：留在公共机动池中，高负载 Pod 用完基础份额后可按批临时借调（单次租约默认 305 秒，带心跳续租）。',
                    '持久任务：包含视频生成、文件 Batch 等跨请求占用的长任务名额。',
                  ],
                },
              ]"
            />
          </h2>
          <button class="btn btn-primary btn-sm" type="button" @click="openProv()">
            <Plus :size="14" :stroke-width="2" />
            <span>新增资源池</span>
          </button>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>资源键</th>
                <th>总额与分配</th>
                <th>实时水位</th>
                <th>绑定 Endpoints</th>
                <th style="text-align: right">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="[key, cfg] in pagedProviders" :key="key">
                <td class="mono" style="font-weight: 600; white-space: nowrap">{{ key }}</td>
                <td class="num" style="white-space: nowrap">
                  <div><strong>{{ cfg.total }}</strong></div>
                  <div style="font-size: 11px; color: var(--text-muted); margin-top: 2px">
                    基础 {{ cfg.basePercent }}% · 补领 {{ cfg.grantPercent ?? '—' }}%
                  </div>
                </td>
                <td style="min-width: 175px">
                  <template v-if="cfg.liveUsage">
                    <div style="display: flex; justify-content: space-between; gap: 8px; font-size: 11.5px; margin-bottom: 4px; white-space: nowrap" class="num">
                      <span>在途 {{ cfg.liveUsage.inFlight == null || cfg.liveUsage.inFlight < 0 ? '未知' : cfg.liveUsage.inFlight }}/{{ cfg.total }}</span>
                      <span>任务 {{ cfg.liveUsage.durableTasks == null || cfg.liveUsage.durableTasks < 0 ? '未知' : cfg.liveUsage.durableTasks }} · {{ cfg.liveUsage.pods }}P</span>
                    </div>
                    <div class="meter">
                      <div class="meter-fill" :style="{ width: cfg.liveUsage.inFlight > 0 ? Math.min(100, Math.round((cfg.liveUsage.inFlight / Math.max(1, cfg.total)) * 100)) + '%' : '0%' }" />
                    </div>
                  </template>
                  <span v-else style="color: var(--text-muted); font-size: 12px">实时后端仅返回静态配置</span>
                </td>
                <td style="max-width: 220px">
                  <div style="display: flex; flex-wrap: wrap; gap: 3px">
                    <span v-for="ep in cfg.endpoints || []" :key="ep" class="badge mono">{{ ep }}</span>
                  </div>
                </td>
                <td style="text-align: right; white-space: nowrap">
                  <button class="btn btn-sm" type="button" @click="openProv(key, cfg)">
                    <Pencil :size="13" :stroke-width="1.8" />
                    <span>编辑</span>
                  </button>
                  <button class="btn btn-sm btn-danger btn-icon" style="margin-left: 4px" type="button" title="删除资源池" aria-label="删除资源池" @click="deleteProv(key)">
                    <Trash2 :size="13" :stroke-width="1.8" />
                  </button>
                </td>
              </tr>
              <tr v-if="!providerEntries.length">
                <td colspan="5" class="empty-state">暂无供应商并发配置。</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="provPage" v-model:page-size="provPageSize" :total="providerEntries.length" />
      </div>
    </template>

    <template v-else>
      <div class="card">
        <div class="card-header">
          <h2>客户并发限额（team / api_key / public_model / endpoint）</h2>
          <button class="btn btn-primary btn-sm" type="button" @click="openCust()">
            <Plus :size="14" :stroke-width="2" />
            <span>新增限额规则</span>
          </button>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>团队</th>
                <th>维度与目标</th>
                <th>上限</th>
                <th>热点预分 / 批大小</th>
                <th>版本</th>
                <th style="text-align: right">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="r in pagedCustomers" :key="r.ruleId">
                <td>{{ teamName(r.teamId) }}</td>
                <td>
                  <span class="badge badge-brand">{{ r.scope }}</span>
                  <span class="mono" style="margin-left: 6px">{{ r.target || '（整团队）' }}</span>
                </td>
                <td class="num" style="font-weight: 700">{{ r.limit }}</td>
                <td class="num">{{ r.preallocatePercent }}% / 批 {{ r.batchSize }}</td>
                <td class="num">v{{ r.revision }}</td>
                <td style="text-align: right; white-space: nowrap">
                  <button class="btn btn-sm" type="button" @click="openCust(r)">
                    <Pencil :size="13" :stroke-width="1.8" />
                    <span>编辑</span>
                  </button>
                  <button class="btn btn-sm btn-danger" style="margin-left: 6px" type="button" @click="deleteCust(r.ruleId)">
                    <Trash2 :size="13" :stroke-width="1.8" />
                    <span>删除</span>
                  </button>
                </td>
              </tr>
              <tr v-if="!customerRules.length">
                <td colspan="6" class="empty-state">暂无客户并发限额规则。</td>
              </tr>
            </tbody>
          </table>
        </div>
        <PaginationBar v-model:page="custPage" v-model:page-size="custPageSize" :total="customerRules.length" />
      </div>
    </template>

    <dialog ref="provDialog" class="modal" @click.self="provDialog?.close()">
      <form class="modal-inner" @submit.prevent="saveProv">
        <div class="modal-header">
          <h3>{{ provForm.isNew ? '新增' : '编辑' }}供应商共享并发池</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="provDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>
        <div class="modal-body">
          <div class="field">
            <label>providerConcurrencyKey</label>
            <input v-model="provForm.key" class="input mono" :disabled="!provForm.isNew" required placeholder="例如：deepseek-main-acct" />
          </div>
          <div class="form-grid">
            <div class="field"><label>总额 (total)</label><input v-model.number="provForm.total" class="input num" type="number" min="0" required /></div>
            <div class="field"><label>基础预分比例 (0-100%)</label><input v-model.number="provForm.basePercent" class="input num" type="number" min="0" max="100" required /></div>
            <div class="field"><label>单次高峰补领比例 (grantPercent, 1-100%)</label><input v-model.number="provForm.grantPercent" class="input num" type="number" min="1" max="100" required /></div>
          </div>
          <div class="field">
            <label>绑定 Endpoint ID（逗号分隔；每个在线 endpoint 只能属于一个资源池）</label>
            <input v-model="provForm.endpointsText" class="input mono" required placeholder="primary-chat, backup-chat" />
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="provDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit">保存</button>
        </div>
      </form>
    </dialog>

    <dialog ref="custDialog" class="modal" @click.self="custDialog?.close()">
      <form class="modal-inner" @submit.prevent="saveCust">
        <div class="modal-header">
          <h3>配置客户并发限额</h3>
          <button class="btn btn-ghost btn-sm btn-icon" type="button" aria-label="关闭" @click="custDialog?.close()">
            <X :size="16" :stroke-width="1.8" />
          </button>
        </div>
        <div class="modal-body">
          <div class="form-grid">
            <div class="field">
              <label>团队</label>
              <select v-model="custForm.teamId" class="select" required>
                <option v-for="t in teams" :key="t.id" :value="t.id">{{ t.name }}</option>
              </select>
            </div>
            <div class="field">
              <label>限额维度 (scope)</label>
              <select v-model="custForm.scope" class="select">
                <option value="team">team（团队总并发）</option>
                <option value="api_key">api_key（单 Key）</option>
                <option value="public_model">public_model（公开模型）</option>
                <option value="endpoint">endpoint（团队对单渠道）</option>
              </select>
            </div>
          </div>
          <div v-if="custForm.scope !== 'team'" class="field">
            <label>目标值 (target)</label>
            <input v-model="custForm.target" class="input mono" required placeholder="填写 Key UUID / 公开模型名 / endpoint ID" />
          </div>
          <div class="form-grid">
            <div class="field"><label>并发上限 (limit)</label><input v-model.number="custForm.limit" class="input num" type="number" min="0" required /></div>
            <div class="field"><label>热点预分比例 (%)</label><input v-model.number="custForm.preallocatePercent" class="input num" type="number" min="0" max="100" required /></div>
            <div class="field"><label>预分批大小</label><input v-model.number="custForm.batchSize" class="input num" type="number" min="1" required /></div>
          </div>
        </div>
        <div class="modal-footer">
          <button class="btn" type="button" @click="custDialog?.close()">取消</button>
          <button class="btn btn-primary" type="submit">保存规则</button>
        </div>
      </form>
    </dialog>
  </div>
</template>

<style scoped>
.meter {
  height: 6px;
  border-radius: 999px;
  background: rgba(118, 118, 128, 0.14);
  overflow: hidden;
}
.meter-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--accent);
}
</style>
