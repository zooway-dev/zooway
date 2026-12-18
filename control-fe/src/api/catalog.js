import { maskManagedCredential } from '../utils/format.js'
import { demoProbeEstimate, mergeProbeReceipt, supportedProbeProtocols } from '../utils/probe.js'
import { demoBuild, uuid } from './http.js'

// The catalog uses a catch-all route. Preserve separators and encode each name segment.
function catalogPath(id) {
  const parts = id.split('/')
  if (parts.some(part => !part || part === '.' || part === '..')) throw new Error('目录标识包含无效路径段')
  return parts.map(encodeURIComponent).join('/')
}

export function createCatalogApi({ adminSession, liveRequest }, demo) {
  return {
    // Settings: Model Key Headers, Model API Base URL, System Prompt Prefixes
    async getModelKeyHeaders() {
      if (demoBuild && adminSession.mode === 'demo') return JSON.parse(JSON.stringify(adminSession.demo.modelKeyHeaders))
      return liveRequest('/settings/model-key-headers', { scope: 'security' })
    },
    async saveModelKeyHeaders(payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.modelKeyHeaders = JSON.parse(JSON.stringify(payload))
        return
      }
      return liveRequest('/settings/model-key-headers', { scope: 'security', method: 'PUT', body: payload })
    },
    async getModelApiBase() {
      if (demoBuild && adminSession.mode === 'demo') return { baseUrl: adminSession.demo.modelApiBase || '/gateway/' }
      return liveRequest('/settings/model-api-base', { scope: 'operations' })
    },
    async saveModelApiBase(baseUrl) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.modelApiBase = baseUrl || '/gateway/'
        return { baseUrl: adminSession.demo.modelApiBase }
      }
      return liveRequest('/settings/model-api-base', { scope: 'operations', method: 'PUT', body: { baseUrl } })
    },
    async checkModelApiBase(origin = '') {
      if (demoBuild && adminSession.mode === 'demo') {
        const checkedUrl = new URL(adminSession.demo.modelApiBase || '/gateway/', origin || window.location.origin).toString()
        return { ok: true, code: 'OK', checkedUrl, httpStatus: 200 }
      }
      return liveRequest('/settings/model-api-base/check', { scope: 'operations', method: 'POST', body: origin ? { origin } : {} })
    },
    async listSystemPromptPrefixes() {
      if (demoBuild && adminSession.mode === 'demo') return JSON.parse(JSON.stringify(adminSession.demo.systemPromptPrefixes || []))
      return liveRequest('/outbound/system-prompt-prefixes', { scope: 'catalog' })
    },
    async saveSystemPromptPrefix(scope, target, prefix) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo.systemPromptPrefixes
        const idx = list.findIndex(x => x.scope === scope && (x.target || '') === (target || ''))
        const rec = { scope, target: target || '', prefix }
        if (idx >= 0) list.splice(idx, 1, rec)
        else list.push(rec)
        return
      }
      const q = target ? `?target=${encodeURIComponent(target)}` : ''
      return liveRequest(`/outbound/system-prompt-prefixes/${encodeURIComponent(scope)}${q}`, { scope: 'catalog', method: 'PUT', body: { prefix } })
    },
    async deleteSystemPromptPrefix(scope, target = '') {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.systemPromptPrefixes = (adminSession.demo.systemPromptPrefixes || []).filter(x => !(x.scope === scope && (x.target || '') === (target || '')))
        return
      }
      const q = target ? `?target=${encodeURIComponent(target)}` : ''
      return liveRequest(`/outbound/system-prompt-prefixes/${encodeURIComponent(scope)}${q}`, { scope: 'catalog', method: 'DELETE' })
    },

    // Channel health, bulk import, Kimi prepaid batch
    async listChannelHealth() {
      if (demoBuild && adminSession.mode === 'demo') return JSON.parse(JSON.stringify(adminSession.demo.channelHealth || []))
      return liveRequest('/catalog/channel-health', { scope: 'catalog' })
    },
    async markChannelCredentialRotated(endpointId, expectedEpoch) {
      if (demoBuild && adminSession.mode === 'demo') {
        const row = (adminSession.demo.channelHealth || []).find(r => r.endpointId === endpointId)
        if (row) { row.state = 'CLOSED'; row.consecutiveFailures = 0; row.lastError = ''; row.epoch = Number(row.epoch || 0) + 1 }
        return
      }
      return liveRequest(`/catalog/channel-health/${encodeURIComponent(endpointId)}/credential-rotated`, {
        scope: 'catalog', method: 'POST', body: { expectedEpoch },
      })
    },
    async importChannels({ dryRun = true, items = [] }) {
      if (demoBuild && adminSession.mode === 'demo') {
        return {
          dryRun,
          valid: items.every(it => it && it.kind && it.id),
          results: items.map((it, index) => ({
            index,
            kind: it?.kind || 'unknown',
            id: it?.id || '',
            valid: Boolean(it?.kind && it?.id),
            error: (it?.kind && it?.id) ? null : '缺少 kind 或 id 字段',
          })),
        }
      }
      return liveRequest('/catalog/channel-import', { scope: 'catalog', method: 'POST', body: { dryRun, items } })
    },
    async getPrepaidBatch(teamId, publicModel, endpointId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const key = `${teamId}::${publicModel}::${endpointId}`
        return adminSession.demo.prepaidBatches?.[key] || {
          teamId, publicModel, endpointId, enabled: false, ready: true, missingFields: [], reasons: [],
        }
      }
      const q = new URLSearchParams({ publicModel, endpointId })
      return liveRequest(`/catalog/prepaid-batch/${encodeURIComponent(teamId)}?${q}`, { scope: 'catalog' })
    },
    async savePrepaidBatch(teamId, publicModel, endpointId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const key = `${teamId}::${publicModel}::${endpointId}`
        adminSession.demo.prepaidBatches[key] = { teamId, publicModel, endpointId, enabled: true, ready: true, missingFields: [], reasons: [] }
        return adminSession.demo.prepaidBatches[key]
      }
      return liveRequest(`/catalog/prepaid-batch/${encodeURIComponent(teamId)}`, {
        scope: 'catalog', method: 'PUT', body: { publicModel, endpointId },
      })
    },
    async deletePrepaidBatch(teamId, publicModel, endpointId) {
      if (demoBuild && adminSession.mode === 'demo') {
        delete adminSession.demo.prepaidBatches[`${teamId}::${publicModel}::${endpointId}`]
        return
      }
      const q = new URLSearchParams({ publicModel, endpointId })
      return liveRequest(`/catalog/prepaid-batch/${encodeURIComponent(teamId)}?${q}`, { scope: 'catalog', method: 'DELETE' })
    },
    async deleteBusinessPoolRouting(id) {
      if (demoBuild && adminSession.mode === 'demo') {
        const p = adminSession.demo.businessPools.find(x => x.id === id)
        if (p) delete p.routing
        return
      }
      return liveRequest(`/accounts/business-pools/${encodeURIComponent(id)}/routing`, { scope: 'catalog', method: 'DELETE' })
    },

    // Customer Rate Limits & 10s Key Rate History
    async getTeamRateLimits(teamId) {
      if (demoBuild && adminSession.mode === 'demo') return { ...(adminSession.demo.customerRateLimits?.teams?.[teamId] || { rpmLimit: -1, tpmLimit: -1 }) }
      return liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}/customer-rate-limits`, { scope: 'accounts' })
    },
    async saveTeamRateLimits(teamId, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.customerRateLimits.teams[teamId] = { ...payload }
        return
      }
      return liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}/customer-rate-limits`, { scope: 'accounts', method: 'PUT', body: payload })
    },
    async getMemberRateLimits(teamId, memberId) {
      if (demoBuild && adminSession.mode === 'demo') return { ...(adminSession.demo.customerRateLimits?.members?.[`${teamId}:${memberId}`] || { rpmLimit: -1, tpmLimit: -1 }) }
      return liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}/members/${encodeURIComponent(memberId)}/customer-rate-limits`, { scope: 'accounts' })
    },
    async saveMemberRateLimits(teamId, memberId, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.customerRateLimits.members[`${teamId}:${memberId}`] = { ...payload }
        return
      }
      return liveRequest(`/accounts/teams/${encodeURIComponent(teamId)}/members/${encodeURIComponent(memberId)}/customer-rate-limits`, { scope: 'accounts', method: 'PUT', body: payload })
    },
    async getCustomerRateHistory(keyId, { from, to }) {
      if (demoBuild && adminSession.mode === 'demo') {
        const toMs = to && Number.isFinite(Date.parse(to)) ? Math.floor(Date.parse(to) / 10000) * 10000 : Math.floor(Date.now() / 10000) * 10000
        const fromMs = from && Number.isFinite(Date.parse(from)) ? Math.floor(Date.parse(from) / 10000) * 10000 : toMs - 170_000
        const count = 18
        const span = Math.max(10_000, toMs - fromMs)
        const step = Math.max(10_000, Math.floor(span / count / 10000) * 10000)
        const buckets = Array.from({ length: count }, (_, i) => ({
          bucketStart: new Date(fromMs + i * step).toISOString(),
          rpm: 30 + (i % 5) * 12,
          tpm: 18000 + (i % 4) * 9500,
          rejectedRpm: i === 12 ? 2 : 0,
          rejectedTpm: 0,
        }))
        return { keyId, from: new Date(fromMs).toISOString(), to: new Date(toMs).toISOString(), bucketSeconds: 10, items: buckets }
      }
      const q = new URLSearchParams({ from, to })
      return liveRequest(`/analytics/customer-rates/${encodeURIComponent(keyId)}?${q}`, { scope: 'audit' })
    },

    // [EXISTING] GET /admin/catalog/{kind}
    async listCatalog(kind, filters) {
      if (demoBuild && adminSession.mode === 'demo') {
        let all = [...(adminSession.demo[kind] || [])]
        if (kind === 'models') {
          const names = new Map(adminSession.demo.vendors.map(v => [v.id, v.name]))
          all = all.map(model => ({ ...model, vendorName: names.get(model.vendorId) }))
        }
        if (!filters) return all
        const { q = '', page = 1, size = 50 } = filters
        const rows = all.filter(row => [row.id, row.publicModel, row.name, row.displayName, row.modelCode, row.modelId, row.providerId, row.vendorId, row.vendorName]
          .some(value => value != null && String(value).toLowerCase().includes(q.toLowerCase())))
        return { items: rows.slice((page - 1) * size, page * size), total: rows.length, page, size }
      }
      const query = filters ? '?' + new URLSearchParams({ page: 1, size: 50, ...filters }) : ''
      return liveRequest(`/catalog/${kind}${query}`, { scope: 'catalog' })
    },
    async deleteCatalog(kind, id) {
      if (demoBuild && adminSession.mode === 'demo') {
        const field = kind === 'publications' ? 'publicModel' : 'id'
        adminSession.demo[kind] = (adminSession.demo[kind] || []).filter(row => row[field] !== id)
        adminSession.demo.catalogRevision++
        return
      }
      await liveRequest(`/catalog/${encodeURIComponent(kind)}/${catalogPath(id)}`, { scope: 'catalog', method: 'DELETE' })
    },

    // [EXISTING] PUT /admin/catalog/{kind}/{id}
    async saveCatalog(kind, id, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo[kind]
        const key = kind === 'publications' ? 'publicModel' : 'id'
        const idx = list.findIndex(item => item[key] === id)
        const prev = idx >= 0 ? list[idx] : {}
        const next = { ...prev, ...payload, [key]: id }
        if (kind === 'providers' || kind === 'endpoints') {
          const fallbackMode = kind === 'endpoints' ? 'inherit' : 'none'
          if (payload.managedApiKey) {
            next.credentialMode = 'managed'
            next.credentialMask = maskManagedCredential(payload.managedApiKey)
            next.credentialKeyVersion = 'v1'
            next.apiKeyEnv = ''
          } else if (payload.clearManagedApiKey === true) {
            next.credentialMode = fallbackMode
            next.credentialMask = null
            next.credentialKeyVersion = null
            next.apiKeyEnv = ''
          } else if (typeof payload.apiKeyEnv === 'string') {
            if (payload.apiKeyEnv.trim()) {
              next.credentialMode = 'env'
              next.credentialMask = null
              next.credentialKeyVersion = null
              next.apiKeyEnv = payload.apiKeyEnv.trim()
            } else {
              next.credentialMode = fallbackMode
              next.credentialMask = null
              next.credentialKeyVersion = null
              next.apiKeyEnv = ''
            }
          }
          delete next.managedApiKey
          delete next.clearManagedApiKey
        }
        if (idx >= 0) list.splice(idx, 1, next)
        else list.unshift(next)
        adminSession.demo.catalogRevision++
        return
      }
      await liveRequest(`/catalog/${kind}/${catalogPath(id)}`, { scope: 'catalog', method: 'PUT', body: payload })
    },

    // [EXISTING] GET /admin/catalog/task-retry-rules (with ETag)
    async getTaskRetryRules() {
      if (demoBuild && adminSession.mode === 'demo') {
        return { data: JSON.parse(JSON.stringify(adminSession.demo.taskRetryRules)), etag: `"catalog-${adminSession.demo.catalogRevision}"` }
      }
      return liveRequest('/catalog/task-retry-rules', { scope: 'catalog', returnMeta: true })
    },

    // [EXISTING] PUT /admin/catalog/task-retry-rules (with If-Match)
    async saveTaskRetryRules(rules, etag) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.taskRetryRules = JSON.parse(JSON.stringify(rules))
        adminSession.demo.catalogRevision++
        return
      }
      const headers = etag ? { 'If-Match': etag } : {}
      await liveRequest('/catalog/task-retry-rules', { scope: 'catalog', method: 'PUT', body: rules, headers })
    },

    // [EXISTING] GET /admin/catalog/chat-failover (with ETag)
    async getChatFailover() {
      if (demoBuild && adminSession.mode === 'demo') {
        return { data: JSON.parse(JSON.stringify(adminSession.demo.chatFailover)), etag: `"catalog-${adminSession.demo.catalogRevision}"` }
      }
      return liveRequest('/catalog/chat-failover', { scope: 'catalog', returnMeta: true })
    },

    // [EXISTING] PUT /admin/catalog/chat-failover (with If-Match)
    async saveChatFailover(policy, etag) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.chatFailover = JSON.parse(JSON.stringify(policy))
        adminSession.demo.catalogRevision++
        return
      }
      const headers = etag ? { 'If-Match': etag } : {}
      await liveRequest('/catalog/chat-failover', { scope: 'catalog', method: 'PUT', body: policy, headers })
    },

    // [EXISTING] GET / PUT / DELETE /admin/accounts/business-pools
    async listBusinessPools() {
      if (demoBuild && adminSession.mode === 'demo') return [...adminSession.demo.businessPools]
      return liveRequest('/accounts/business-pools', { scope: 'catalog' })
    },
    async previewBusinessPool(id, payload) {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoPoolImpact(adminSession.demo, id, payload)
      return liveRequest(`/accounts/business-pools/${encodeURIComponent(id)}/preview`, { scope: 'catalog', method: 'POST', body: payload })
    },
    async saveBusinessPool(id, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const idx = adminSession.demo.businessPools.findIndex(p => p.id === id)
        const next = { id, ...payload }
        if (idx >= 0) adminSession.demo.businessPools.splice(idx, 1, next)
        else adminSession.demo.businessPools.unshift(next)
        return
      }
      await liveRequest(`/accounts/business-pools/${encodeURIComponent(id)}`, { scope: 'catalog', method: 'PUT', body: payload })
    },
    async deleteBusinessPool(id) {
      if (demoBuild && adminSession.mode === 'demo') {
        const idx = adminSession.demo.businessPools.findIndex(p => p.id === id)
        if (idx >= 0) adminSession.demo.businessPools.splice(idx, 1)
        return
      }
      await liveRequest(`/accounts/business-pools/${encodeURIComponent(id)}`, { method: 'DELETE' })
    },

    // [EXISTING] GET / PUT / DELETE /admin/provider-concurrency
    async listProviderConcurrency() {
      if (demoBuild && adminSession.mode === 'demo') return JSON.parse(JSON.stringify(adminSession.demo.providerConcurrency))
      return liveRequest('/provider-concurrency')
    },
    async saveProviderConcurrency(key, config) {
      if (demoBuild && adminSession.mode === 'demo') {
        const prev = adminSession.demo.providerConcurrency[key]
        adminSession.demo.providerConcurrency[key] = { ...config, liveUsage: prev?.liveUsage || { inFlight: 0, baseAllocated: Math.floor(config.total * config.basePercent / 100), mobileGranted: 0, durableTasks: 0, pods: 2 } }
        return
      }
      await liveRequest(`/provider-concurrency/${encodeURIComponent(key)}`, { method: 'PUT', body: config })
    },
    async deleteProviderConcurrency(key) {
      if (demoBuild && adminSession.mode === 'demo') {
        delete adminSession.demo.providerConcurrency[key]
        return
      }
      await liveRequest(`/provider-concurrency/${encodeURIComponent(key)}`, { method: 'DELETE' })
    },

    // [EXISTING] GET / PUT / DELETE /admin/accounts/customer-concurrency-limits
    async listCustomerConcurrency() {
      if (demoBuild && adminSession.mode === 'demo') return [...adminSession.demo.customerConcurrency]
      return liveRequest('/accounts/customer-concurrency-limits', { scope: 'catalog' })
    },
    async saveCustomerConcurrency(ruleId, config) {
      if (demoBuild && adminSession.mode === 'demo') {
        const idx = adminSession.demo.customerConcurrency.findIndex(r => r.ruleId === ruleId)
        const next = { ruleId, revision: idx >= 0 ? adminSession.demo.customerConcurrency[idx].revision + 1 : 1, ...config }
        if (idx >= 0) adminSession.demo.customerConcurrency.splice(idx, 1, next)
        else adminSession.demo.customerConcurrency.unshift(next)
        return
      }
      await liveRequest(`/accounts/customer-concurrency-limits/${encodeURIComponent(ruleId)}`, { method: 'PUT', body: config })
    },
    async deleteCustomerConcurrency(ruleId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const idx = adminSession.demo.customerConcurrency.findIndex(r => r.ruleId === ruleId)
        if (idx >= 0) adminSession.demo.customerConcurrency.splice(idx, 1)
        return
      }
      await liveRequest(`/accounts/customer-concurrency-limits/${encodeURIComponent(ruleId)}`, { method: 'DELETE' })
    },

    // [PROPOSED] Outbound Security & Protocol Extensions (headers / generators / proxy / isolation)
    async getOutboundSecurity() {
      if (demoBuild && adminSession.mode === 'demo') {
        return { supported: true, data: JSON.parse(JSON.stringify(adminSession.demo.outboundSecurity)) }
      }
      try {
        return { supported: true, data: await liveRequest('/outbound/security', { scope: 'catalog' }) }
      } catch (e) {
        if (e.status === 404) {
          return { supported: false, data: JSON.parse(JSON.stringify(adminSession.demo.outboundSecurity)) }
        }
        throw e
      }
    },
    async saveOutboundSecurity(policy) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.outboundSecurity = JSON.parse(JSON.stringify(policy))
        return { supported: true }
      }
      await liveRequest('/outbound/security', { scope: 'catalog', method: 'PUT', body: policy })
      return { supported: true }
    },
    async saveOutboundTarget(kind, id, patch) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo[kind] || []
        const target = list.find(x => x.id === id)
        if (target) Object.assign(target, JSON.parse(JSON.stringify(patch)))
        return { supported: true }
      }
      try {
        await liveRequest(`/outbound/${kind}/${encodeURIComponent(id)}`, { scope: 'catalog', method: 'PUT', body: patch })
        return { supported: true }
      } catch (e) {
        if (e.status === 404) return { supported: false }
        throw e
      }
    },

    invokePlayground(input) {
      return liveRequest('/diagnostics/playground/invoke', { scope: 'catalog', method: 'POST', body: input })
    },

    // Endpoint liveness and wire compatibility.
    async getEndpointProbe(endpointId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const existing = adminSession.demo.endpointProbes?.[endpointId]
        if (existing?.probedAt || existing?.appliedCompat) return { supported: true, data: JSON.parse(JSON.stringify(existing)) }
        return { supported: true, data: null }
      }
      try {
        const data = await liveRequest(`/catalog/endpoints/${encodeURIComponent(endpointId)}/probe`, { scope: 'catalog' })
        if (!data?.probedAt) return { supported: true, data: data?.appliedCompat ? { appliedCompat: data.appliedCompat } : null }
        return { supported: true, data: { ...mergeProbeReceipt(data, data.receipt), upstreamRequestId: data.providerRequestId } }
      } catch (e) {
        if (e.status === 404) return { supported: false, data: null }
        throw e
      }
    },
    async estimateEndpointProbe(endpointId, protocol, publicModel) {
      if (!supportedProbeProtocols.has(protocol)) throw new Error('此协议尚无可用的自动体检方案。')
      if (demoBuild && adminSession.mode === 'demo') return demoProbeEstimate(adminSession.demo, endpointId, protocol, publicModel)
      return liveRequest(`/diagnostics/endpoints/${encodeURIComponent(endpointId)}/estimate`, {
        scope: 'catalog', method: 'POST', body: { protocol, publicModel },
      })
    },
    async probeReceipt(endpointId, report) {
      const { requestId, taskId } = report
      if (demoBuild && adminSession.mode === 'demo') {
        const video = report.protocol.endsWith('video')
        return { requestId, taskId, taskStatus: 'succeeded', elapsedMs: 2250, purchaseStatus: 'priced',
          currency: 'CNY', amount: report.estimate.amount, usage: video ? { duration: 2 } : { image_count: 1 } }
      }
      const query = new URLSearchParams({ requestId })
      if (taskId) query.set('taskId', taskId)
      const data = await liveRequest(`/catalog/endpoints/${encodeURIComponent(endpointId)}/probe/receipt?${query}`, { scope: 'catalog' })
      return data.receipt
    },
    async runEndpointProbe(endpointId, protocol, confirmation) {
      if (!confirmation || confirmation.blocked || confirmation.endpointId !== endpointId || confirmation.protocol !== protocol) {
        throw new Error('请核对接入点和协议后重新确认预计费用。')
      }
      if (demoBuild && adminSession.mode === 'demo') {
        if (confirmation.media) {
          const asyncTask = protocol.endsWith('video') || protocol === 'dashscope-image-async'
          const state = asyncTask ? 'processing' : 'pass'
          const report = { protocol, media: true, state, estimate: confirmation, requestId: uuid(), probedAt: new Date().toISOString(),
            appliedCompat: adminSession.demo.endpointProbes[endpointId]?.appliedCompat,
            latencyMs: 185, cases: [{ field: 'base_liveness', status: state }], detail: '模拟检测，不产生费用。' }
          if (asyncTask) report.taskId = 'demo-' + uuid()
          adminSession.demo.endpointProbes[endpointId] = report
          return { supported: true, data: report }
        }
        const saved = adminSession.demo.endpointProbes?.[endpointId]
        const preset = saved?.probedAt && saved.protocol === protocol && !saved.media ? saved : null
        const nowIso = new Date().toISOString()
        const report = preset
          ? { ...JSON.parse(JSON.stringify(preset)), probedAt: nowIso, protocol }
          : {
              probedAt: nowIso,
              protocol,
              httpStatus: 200,
              latencyMs: 318,
              upstreamRequestId: `probe-${Math.random().toString(36).slice(2, 8)}`,
              cases: [
                { field: 'base_liveness', label: '基础对话连通', status: 'pass', latencyMs: 318, detail: `HTTP 200 · ${endpointId} 可达`, suggestion: null },
                { field: 'stream_options.include_usage', label: '流式用量回传 (stream_options)', status: 'pass', latencyMs: 342, detail: '终态 chunk 正常回传 usage', suggestion: null },
                { field: 'tools / tool_choice', label: '工具调用 (Function Calling)', status: 'pass', latencyMs: 390, detail: 'tool_calls 正常', suggestion: null },
                { field: 'response_format.json_schema', label: '结构化输出 (json_schema)', status: 'pass', latencyMs: 365, detail: '合法 JSON 返回', suggestion: null },
                { field: 'max_completion_tokens', label: '新版输出上限 (max_completion_tokens)', status: 'pass', latencyMs: 326, detail: '兼容正常', suggestion: null },
                { field: 'role: developer', label: '新版角色 (role: developer)', status: 'fail', latencyMs: 132, detail: 'HTTP 400: role developer not accepted', suggestion: { type: 'rewrite', field: 'role: developer -> system', desc: '出站前自动降级为 system' } },
                { field: 'reasoning_effort', label: '思考深度参数 (reasoning_effort)', status: 'ignored', latencyMs: 330, detail: '未报错，上游静默忽略', suggestion: null },
                { field: 'prompt_caching', label: 'Prompt 缓存命中回传', status: 'pass', latencyMs: 298, detail: 'cached_tokens 正常回传', suggestion: null },
              ],
              appliedCompat: { stripFields: [], rewriteRules: [], hideUnrequestedUsageFrame: false },
            }
        report.estimate = confirmation
        if (saved?.appliedCompat) report.appliedCompat = JSON.parse(JSON.stringify(saved.appliedCompat))
        report.requestId = uuid()
        adminSession.demo.endpointProbes[endpointId] = JSON.parse(JSON.stringify(report))
        return { supported: true, data: report }
      }
      try {
        const data = await liveRequest(`/diagnostics/endpoints/${encodeURIComponent(endpointId)}/probe`, {
          scope: 'catalog',
          method: 'POST',
          body: { protocol, publicModel: confirmation.publicModel, confirmation },
        })
        return { supported: true, data: { ...data, upstreamRequestId: data.providerRequestId } }
      } catch (e) {
        if (e.status === 404) return { supported: false, data: null }
        throw e
      }
    },
    async applyEndpointCompat(endpointId, compatTransform) {
      if (demoBuild && adminSession.mode === 'demo') {
        const report = adminSession.demo.endpointProbes[endpointId] ||= {}
        report.appliedCompat = JSON.parse(JSON.stringify(compatTransform))
        return { supported: true }
      }
      try {
        await liveRequest(`/catalog/endpoints/${encodeURIComponent(endpointId)}/compat-transform`, {
          scope: 'catalog',
          method: 'PUT',
          body: compatTransform,
        })
        return { supported: true }
      } catch (e) {
        if (e.status === 404) return { supported: false }
        throw e
      }
    },

    // Catalog: Provider Upstream Model Discovery (catalog)
    async discoverProviderModels(providerId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const prov = (adminSession.demo.providers || []).find(p => p.id === providerId)
        if (!prov) return { providerId, ok: false, httpStatus: 404, message: '供应商不存在。', models: [] }
        const presetModels = adminSession.demo.discoveredModels?.[providerId]
        const models = presetModels || [
          { id: `${providerId}-chat-v1`, owned_by: providerId, created: 1762000000 },
          { id: `${providerId}-mini-v1`, owned_by: providerId, created: 1763000000 },
        ]
        return { providerId, ok: true, httpStatus: 200, models: JSON.parse(JSON.stringify(models)) }
      }
      return liveRequest(`/diagnostics/providers/${encodeURIComponent(providerId)}/discover-models`, {
        scope: 'catalog', method: 'POST',
      })
    },
  }
}
