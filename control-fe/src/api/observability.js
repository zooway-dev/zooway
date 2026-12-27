import { tr } from '../i18n/index.js'
import { demoReadiness } from '../utils/storefront.js'
import { demoBuild, uuid } from './http.js'
import { validateRepackHistory, validateStorageInventory, validateWeekCheck } from '../utils/storage.js'

const weekUrl = (week, action) => `/operations/storage/weeks/${encodeURIComponent(week)}/${action}`

export function createObservabilityApi({ adminSession, liveRequest, liveDownload }, demo) {
  const seriesColors = ['#0071e3', '#34c759', '#ff9500', '#5856d6', '#af52de', '#00a3c4', '#e11d48', '#10b981', '#f59e0b', '#64748b']

  function costQuery(filter) {
    const q = new URLSearchParams()
    for (const field of ['from', 'to', 'currency', 'tier', 'billingMode', 'orgTeamId', 'teamId', 'publicModel', 'keyTag']) {
      if (filter[field]) q.set(field, filter[field])
    }
    return q
  }

  return {
    // GET /admin/dashboard/summary requires PostgreSQL reporting.
    async getStorefrontReadiness() {
      if (demoBuild && adminSession.mode === 'demo') return demoReadiness(adminSession.demo)
      return liveRequest('/dashboard/readiness', { scope: 'audit' })
    },
    async getDashboardSummary() {
      if (demoBuild && adminSession.mode === 'demo') return { supported: true, data: adminSession.demo.dashboardSummary }
      try {
        return { supported: true, data: await liveRequest('/dashboard/summary') }
      } catch (e) {
        if (e.status === 404) return { supported: false, data: null }
        throw e
      }
    },

    // [PROPOSED] Traffic Analytics & Incident Triage (supports Team / User / Key / Model / Endpoint / Business filters)
    async getAnalytics(input = '24h') {
      const filter = typeof input === 'string' ? { range: input } : { range: '24h', ...input }
      const range = filter.range || '24h'
      if (demoBuild && adminSession.mode === 'demo') {
        const base = JSON.parse(JSON.stringify(adminSession.demo.analytics))
        const globalTotal = Math.max(1, base.summary.totalRequests)
        const globalSuccessRate = base.summary.successRate
        const rangeFactor = (filter.from && filter.to && Number.isFinite(Date.parse(filter.from)) && Number.isFinite(Date.parse(filter.to)))
          ? Math.min(14, Math.max(0.02, (Date.parse(filter.to) - Date.parse(filter.from)) / 86400_000))
          : (range === '15m' ? 0.04 : range === '1h' ? 0.14 : range === '6h' ? 0.45 : range === '7d' ? 5.8 : 1)
        if (filter.from && filter.to && Number.isFinite(Date.parse(filter.from)) && Number.isFinite(Date.parse(filter.to)) && base.timeSeries?.length) {
          const fMs = Date.parse(filter.from)
          const tMs = Date.parse(filter.to)
          const n = base.timeSeries.length
          base.timeSeries.forEach((pt, idx) => {
            const ts = new Date(fMs + ((tMs - fMs) * idx) / Math.max(1, n - 1))
            pt.at = ts.toISOString()
          })
        }

        // Filter keys, models, endpoints, slow requests, and cross-matrix based on active triage filters
        const hasFilter = Boolean(filter.teamId || filter.userId || filter.keyId || filter.publicModel || filter.endpointId || filter.businessId)
        const allKeys = (filter.keyId && base.filterOptions?.keys) || base.byKey || []
        const matchedKeys = allKeys.filter(k =>
          (!filter.teamId || k.teamId === filter.teamId) &&
          (!filter.userId || k.ownerUser === filter.userId) &&
          (!filter.keyId || k.id === filter.keyId) &&
          (!filter.publicModel || (k.models || []).includes(filter.publicModel)) &&
          (!filter.endpointId || (k.endpoints || []).includes(filter.endpointId)) &&
          (!filter.businessId || (k.businessIds || []).includes(filter.businessId)),
        )

        let scopeShare = 1
        if (hasFilter) {
          const keyShare = matchedKeys.reduce((s, k) => s + k.requests, 0) / globalTotal
          const modelRow = filter.publicModel ? base.byModel.find(m => m.id === filter.publicModel) : null
          const epRow = filter.endpointId ? base.byEndpoint.find(e => e.id === filter.endpointId) : null
          if (filter.keyId || filter.userId || filter.teamId || filter.businessId) {
            scopeShare = Math.max(0.01, keyShare)
            if (modelRow) scopeShare = Math.max(0.01, scopeShare * Math.min(1, (modelRow.requests / globalTotal) * 2.2))
            if (epRow) scopeShare = Math.max(0.01, scopeShare * Math.min(1, (epRow.requests / globalTotal) * 2.4))
          } else if (epRow) {
            scopeShare = epRow.requests / globalTotal
          } else if (modelRow) {
            scopeShare = modelRow.requests / globalTotal
          }
        }

        // A historical or cross-team ID must not fall through to the whole demo dataset.
        if (!matchedKeys.length && (filter.teamId || filter.userId || filter.keyId || filter.businessId)) scopeShare = 0
        const factor = rangeFactor * scopeShare
        if (factor !== 1) {
          const scaleInt = (n, min = 0) => Math.max(min, Math.round(n * factor))
          base.summary.totalRequests = scaleInt(base.summary.totalRequests, matchedKeys.length || !hasFilter ? 12 : 0)
          base.summary.count4xx = scaleInt(base.summary.count4xx)
          base.summary.count5xx = scaleInt(base.summary.count5xx)
          base.summary.count2xx = Math.max(0, base.summary.totalRequests - base.summary.count4xx - base.summary.count5xx)
          base.summary.successRate = base.summary.totalRequests > 0 ? base.summary.count2xx / base.summary.totalRequests : 1
          base.summary.qpsAvg = Number((base.summary.qpsAvg * scopeShare).toFixed(2))
          base.summary.qpsPeak = Number((base.summary.qpsPeak * scopeShare).toFixed(2))
          base.summary.totalTokens = scaleInt(base.summary.totalTokens)
          for (const p of base.timeSeries) {
            p.total = scaleInt(p.total)
            p.s4xx = scaleInt(p.s4xx)
            p.s5xx = scaleInt(p.s5xx)
            p.s2xx = Math.max(0, p.total - p.s4xx - p.s5xx)
          }
          for (const s of base.statusBreakdown) {
            s.count = s.code === '200' ? base.summary.count2xx : scaleInt(s.count)
            s.share = base.summary.totalRequests > 0 ? (s.count / base.summary.totalRequests) * 100 : 0
          }
          for (const s of base.non200ByModelSeries || []) {
            s.values = s.values.map(v => scaleInt(v))
          }
          for (const s of base.modelTokenSeries || []) {
            s.values = s.values.map(v => Number((v * factor).toFixed(2)))
          }
        }

        if (hasFilter) {
          base.byKey = matchedKeys.map(k => ({
            ...k,
            requests: Math.max(1, Math.round(k.requests * rangeFactor)),
            tokens: Math.round((k.tokens || 0) * rangeFactor),
            s4xx: Math.round(k.s4xx * rangeFactor),
            s5xx: Math.round(k.s5xx * rangeFactor),
          }))
          const allowedModels = new Set(matchedKeys.flatMap(k => k.models || []))
          base.byModel = base.byModel
            .filter(m => (!filter.publicModel || m.id === filter.publicModel) && (!matchedKeys.length || allowedModels.has(m.id)))
            .map(m => ({ ...m, requests: Math.max(1, Math.round(m.requests * factor)), tokens: Math.round((m.tokens || 0) * factor), s4xx: Math.round(m.s4xx * factor), s5xx: Math.round(m.s5xx * factor) }))
          const allowedEps = new Set(matchedKeys.flatMap(k => k.endpoints || []))
          base.byEndpoint = base.byEndpoint
            .filter(e => (!filter.endpointId || e.id === filter.endpointId) && (!matchedKeys.length || allowedEps.has(e.id)))
            .map(e => ({ ...e, requests: Math.max(1, Math.round(e.requests * factor)), s4xx: Math.round(e.s4xx * factor), s5xx: Math.round(e.s5xx * factor) }))
          const keyIds = new Set(matchedKeys.map(k => k.id))
          base.keyStatusMatrix = (base.keyStatusMatrix || []).filter(r => keyIds.has(r.keyId))
          base.slowRequests = (base.slowRequests || []).filter(r =>
            (!filter.teamId || r.teamId === filter.teamId) &&
            (!filter.userId || r.ownerUser === filter.userId) &&
            (!filter.keyId || r.keyId === filter.keyId) &&
            (!filter.publicModel || r.publicModel === filter.publicModel) &&
            (!filter.endpointId || r.endpointId === filter.endpointId) &&
            (!filter.businessId || r.businessId === filter.businessId),
          )
        } else if (rangeFactor !== 1) {
          for (const list of [base.byModel, base.byKey, base.byEndpoint]) {
            for (const row of list) {
              row.requests = Math.max(5, Math.round(row.requests * rangeFactor))
              if (row.tokens != null) row.tokens = Math.round(row.tokens * rangeFactor)
              row.s4xx = Math.max(0, Math.round(row.s4xx * rangeFactor))
              row.s5xx = Math.max(0, Math.round(row.s5xx * rangeFactor))
            }
          }
          for (const r of base.keyStatusMatrix || []) {
            r.count = Math.max(1, Math.round(r.count * rangeFactor))
          }
        }

        if (scopeShare === 0) return {
          supported: true,
          data: { ...base, byModel: [], byEndpoint: [], slowRequests: [], diagnosis: null, modelTtftSeries: [] },
        }
        // Compute Blast-Radius Diagnosis (Single-Point vs Upstream Endpoint vs Global)
        let diagnosis
        if (filter.endpointId) {
          const ep = adminSession.demo.analytics.byEndpoint.find(e => e.id === filter.endpointId)
          const affectedTeams = new Set(allKeys.filter(k => (k.endpoints || []).includes(filter.endpointId)).map(k => k.team)).size
          diagnosis = {
            severity: ep && ep.successRate < 0.99 ? 'warn' : 'info',
            scopeLabel: tr('单渠道 / 上游范围'),
            headline: tr('渠道 {0} 当前影响 {1} 个团队（成功率 {2}% vs 全局 {3}%）', filter.endpointId, affectedTeams, (Number(ep?.successRate ?? 0.99) * 100).toFixed(2), (globalSuccessRate * 100).toFixed(2)),
            detail: ep?.failoverOut > 0
              ? tr('该渠道期间已触发 {0} 次故障换站，其余备用渠道健康；若持续抖动建议降权或临时下线该接入模型。', ep.failoverOut)
              : tr('该渠道整体指标与平台基线接近，无跨渠道扩散迹象。'),
            actionLabel: tr('前往路由池与容错'),
            actionRoute: 'routing',
          }
        } else if (filter.keyId || filter.userId || filter.teamId) {
          const targetLabel = filter.keyId
            ? (allKeys.find(k => k.id === filter.keyId)?.name || filter.keyId)
            : filter.userId
              ? tr('用户 {0}', filter.userId)
              : (base.filterOptions.teams.find(t => t.id === filter.teamId)?.name || filter.teamId)
          const isSingle = Boolean(filter.keyId || filter.userId)
          diagnosis = {
            severity: base.summary.successRate < globalSuccessRate - 0.002 ? 'warn' : 'ok',
            scopeLabel: isSingle ? tr('单点客户 / Key 排查') : tr('单团队范围排查'),
            headline: tr('{0} 成功率 {1}%（全平台基线 {2}%），占平台总流量 {3}%', targetLabel, (base.summary.successRate * 100).toFixed(2), (globalSuccessRate * 100).toFixed(2), (scopeShare * 100).toFixed(1)),
            detail: isSingle
              ? tr('同模型其他团队成功率正常（>99.4%），优先判断为单点客户侧并发限额（429）或入参校验（400）问题，可直接查看下方慢请求/异常链路。')
              : tr('异常主要集中在该团队名下 1~2 把高频 Key，未向平台其他团队扩散；可继续细选具体 API Key 或前往并发调度核对限额。'),
            actionLabel: tr('检查客户并发限额'),
            actionRoute: 'concurrency',
          }
        } else if (filter.publicModel) {
          const m = adminSession.demo.analytics.byModel.find(x => x.id === filter.publicModel)
          diagnosis = {
            severity: m && m.successRate < 0.992 ? 'warn' : 'info',
            scopeLabel: tr('单模型跨团队视角'),
            headline: tr('模型 {0} 跨全部授权团队成功率 {1}%（全局 {2}%）', filter.publicModel, (Number(m?.successRate ?? 0.994) * 100).toFixed(2), (globalSuccessRate * 100).toFixed(2)),
            detail: tr('建议在下方「按接入点」标签下确认异常集中在单个上游接入点，还是该模型全部候选均受影响。'),
            actionLabel: tr('核查节点与上游池'),
            actionRoute: 'cluster',
          }
        } else {
          diagnosis = {
            severity: 'ok',
            scopeLabel: tr('全局态势基线'),
            headline: tr('全平台成功率 {0}%，无全站性 5xx 故障；429/503 局部集中于 2 把 KA 高频 Key 与 kimi-k31-pro', (globalSuccessRate * 100).toFixed(2)),
            detail: tr('收到用户报障时，可在上方快速选中「团队 / 用户 / API Key」或点击下表任意行，一键比对单点与全局基线并下钻至全链路诊断。'),
            actionLabel: tr('查看节点与 JVM 水位'),
            actionRoute: 'cluster',
          }
        }
        base.diagnosis = diagnosis
        return { supported: true, data: base }
      }
      const q = new URLSearchParams({ range })
      for (const k of ['teamId', 'userId', 'keyId', 'publicModel', 'endpointId', 'businessId', 'from', 'to']) {
        if (filter[k]) q.set(k, filter[k])
      }
      try {
        const data = await liveRequest(`/analytics/overview?${q.toString()}`)
        for (const field of ['non200ByModelSeries', 'modelTtftSeries', 'modelTokenSeries']) {
          data[field]?.forEach((series, i) => { series.color ??= seriesColors[i % seriesColors.length] })
        }
        return { supported: true, data }
      } catch (e) {
        if (e.status === 404) return { supported: false, data: null }
        throw e
      }
    },

    // Cost analytics and CSV use the same filters. Export pins the exact window returned by the report.
    async exportCostKeys(filter, rows) {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoCostCsv(filter, rows)
      return liveDownload(`/analytics/cost/keys/export?${costQuery(filter)}`)
    },
    async getCostAnalytics(filter = {}) {
      const range = filter.range || '7d'
      if (demoBuild && adminSession.mode === 'demo') {
        const base = JSON.parse(JSON.stringify(adminSession.demo.costAnalytics))
        const factor = (filter.from && filter.to && Number.isFinite(Date.parse(filter.from)) && Number.isFinite(Date.parse(filter.to)))
          ? Math.min(14, Math.max(0.05, (Date.parse(filter.to) - Date.parse(filter.from)) / (7 * 86400_000)))
          : (range === '24h' ? 0.16 : range === '30d' ? 4.2 : range === 'month' ? 3.8 : 1)
        if (filter.from && filter.to && Number.isFinite(Date.parse(filter.from)) && Number.isFinite(Date.parse(filter.to)) && base.dailyTrend?.length) {
          const fMs = Date.parse(filter.from)
          const tMs = Date.parse(filter.to)
          const n = base.dailyTrend.length
          base.dailyTrend.forEach((pt, idx) => {
            const ts = new Date(fMs + ((tMs - fMs) * idx) / Math.max(1, n - 1))
            pt.day = `${String(ts.getMonth() + 1).padStart(2, '0')}-${String(ts.getDate()).padStart(2, '0')}`
          })
        }
        const scale = (n) => Number((Number(n || 0) * factor).toFixed(2))
        if (factor !== 1) {
          base.summary.revenue = scale(base.summary.revenue)
          base.summary.purchaseCost = scale(base.summary.purchaseCost)
          base.summary.grossProfit = Number((base.summary.revenue - base.summary.purchaseCost).toFixed(2))
          base.summary.cacheSavings = scale(base.summary.cacheSavings)
          for (const d of base.dailyTrend) {
            d.revenue = scale(d.revenue)
            d.cost = scale(d.cost)
            d.profit = Number((d.revenue - d.cost).toFixed(2))
          }
          for (const t of base.tierSummary) t.revenue = scale(t.revenue)
          for (const t of base.byTeam) {
            t.revenue = scale(t.revenue)
            t.cost = scale(t.cost)
            t.profit = Number((t.revenue - t.cost).toFixed(2))
            t.requests = Math.round(t.requests * factor)
          }
          for (const u of base.byUser) {
            u.revenue = scale(u.revenue)
            u.cost = scale(u.cost)
            u.requests = Math.round(u.requests * factor)
            u.tokens = Math.round(u.tokens * factor)
          }
          for (const m of base.byModelCost) {
            m.revenue = scale(m.revenue)
            m.cost = scale(m.cost)
            m.profit = Number((m.revenue - m.cost).toFixed(2))
            m.requests = Math.round(m.requests * factor)
          }
          for (const p of base.byProviderCost) {
            p.cost = scale(p.cost)
            p.requests = Math.round(p.requests * factor)
          }
        }
        if (filter.tier) {
          base.byTeam = base.byTeam.filter(t => t.tier === filter.tier)
          base.byUser = base.byUser.filter(u => u.tier === filter.tier)
        }
        if (filter.billingMode) {
          base.byTeam = base.byTeam.filter(t => t.billingMode === filter.billingMode)
        }
        if (filter.orgTeamId) {
          base.byTeam = base.byTeam.filter(t => t.id === filter.orgTeamId || t.orgPath?.includes(`/${filter.orgTeamId}/`))
          base.orgTeamId = filter.orgTeamId
        }
        demo.demoCostKeys(base, filter, adminSession.demo.analytics.byKey)
        for (const row of base.byProviderCost) {
          row.providerName = adminSession.demo.providers.find(provider => provider.id === row.providerId)?.name
        }
        for (const row of [...base.byKey, ...base.byUser]) {
          const team = base.byTeam.find(t => t.id === row.teamId)
          if (team) Object.assign(row, { orgAttribution: team.orgAttribution, parentTeamId: team.parentTeamId,
            parentTeamName: team.parentTeamName, costCenter: team.costCenter, active: team.active })
        }
        return { supported: true, data: base }
      }
      const q = costQuery(filter)
      if (!filter.from && !filter.to) q.set('range', range)
      try {
        return { supported: true, data: await liveRequest(`/analytics/cost?${q.toString()}`, { scope: 'audit' }) }
      } catch (e) {
        if (e.status === 404) return { supported: false, data: null }
        throw e
      }
    },

    // [PROPOSED] L2 Optional External Dashboards (Grafana / Kibana Companion Links & Iframe)
    async getExternalDashboards() {
      if (demoBuild && adminSession.mode === 'demo') {
        try {
          const raw = localStorage.getItem('control.externalDashboards')
          return { supported: true, items: raw ? JSON.parse(raw) : [] }
        } catch {
          return { supported: true, items: [] }
        }
      }
      try {
        const items = await liveRequest('/observability/external-dashboards')
        return { supported: true, items: Array.isArray(items) ? items : [] }
      } catch (e) {
        if (e.status === 404) return { supported: false, items: [] }
        throw e
      }
    },
    async saveExternalDashboards(items) {
      if (demoBuild && adminSession.mode === 'demo') {
        try { localStorage.setItem('control.externalDashboards', JSON.stringify(items)) } catch {}
        return { supported: true }
      }
      try {
        await liveRequest('/observability/external-dashboards', { method: 'PUT', body: items })
        return { supported: true }
      } catch (e) {
        if (e.status === 404) return { supported: false }
        throw e
      }
    },

    async listClusterNodes(demoTopology = 'multi-pod', { from, to } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        const topo = JSON.parse(JSON.stringify(adminSession.demo.clusterTopologies[demoTopology] || adminSession.demo.clusterTopologies['multi-pod']))
        const fMs = from && Number.isFinite(Date.parse(from)) ? Date.parse(from) : null
        const tMs = to && Number.isFinite(Date.parse(to)) ? Date.parse(to) : null
        const spanMs = fMs != null && tMs != null ? Math.max(0, tMs - fMs) : 0
        if (fMs != null && tMs != null && spanMs > 0) {
          for (const node of topo.nodes || []) {
            const pts = node.series || []
            const n = pts.length
            pts.forEach((pt, idx) => {
              const d = new Date(fMs + (spanMs * idx) / Math.max(1, n - 1))
              const pad = (v) => String(v).padStart(2, '0')
              pt.t = spanMs > 86400_000
                ? `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
                : `${pad(d.getHours())}:${pad(d.getMinutes())}`
            })
          }
        }
        return {
          supported: true,
          seriesMode: fMs != null && tMs != null ? (spanMs > 30 * 60_000 ? 'peak-15m' : 'raw') : 'latest-30m',
          statusAsOf: tMs != null ? new Date(Math.min(tMs, Date.now())).toISOString() : new Date().toISOString(),
          retentionHours: 72,
          timeZone: adminSession.timeZone,
          ...topo,
        }
      }
      const q = new URLSearchParams()
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      return { supported: true, ...await liveRequest(`/cluster/nodes${q.size ? '?' + q : ''}`, { scope: 'operations' }) }
    },

    // [EXISTING] Alerting Channels & Rules
    async getAlertsData() {
      if (demoBuild && adminSession.mode === 'demo') {
        return {
          supported: true,
          channels: JSON.parse(JSON.stringify(adminSession.demo.alertChannels || [])),
          rules: JSON.parse(JSON.stringify(adminSession.demo.alertRules || [])),
          history: JSON.parse(JSON.stringify(adminSession.demo.alertHistory || [])),
        }
      }
      try {
        const res = await liveRequest('/alerts/overview', { scope: 'operations' })
        return { supported: true, ...res }
      } catch (e) {
        if (e.status === 404) return { supported: false, channels: [], rules: [], history: [] }
        throw e
      }
    },
    async saveAlertChannel(ch) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo.alertChannels
        const id = ch.id || uuid()
        const idx = list.findIndex(x => x.id === id)
        const url = URL.canParse(ch.target) && new URL(ch.target)
        if (!url || !['https:', 'http:'].includes(url.protocol) || url.username || url.password || url.hash) {
          throw new Error(tr('请填写有效的 Webhook 地址。'))
        }
        const channel = { ...ch, id, target: url.origin + '/••••' }
        if (idx >= 0) list.splice(idx, 1, { ...list[idx], ...channel })
        else list.unshift({ ...channel, lastSentAt: null, lastStatus: 'idle' })
        return { supported: true, id }
      }
      const result = await liveRequest('/alerts/channels', { scope: 'operations', method: 'PUT', body: ch })
      return { supported: true, id: result?.id }
    },
    async testAlertChannel(channelId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const ch = adminSession.demo.alertChannels.find(x => x.id === channelId)
        if (ch) {
          ch.lastSentAt = new Date().toISOString()
          ch.lastStatus = 'ok'
          adminSession.demo.alertHistory.unshift({
            id: `ah-test-${Date.now()}`,
            time: ch.lastSentAt,
            ruleName: tr('手动连通性测试'),
            severity: 'info',
            channelName: ch.name,
            summary: tr('测试消息已成功推送至 {0}', ch.name),
            delivery: 'delivered',
          })
        }
        return { supported: true }
      }
      await liveRequest(`/alerts/channels/${encodeURIComponent(channelId)}/test`, { scope: 'operations', method: 'POST' })
      return { supported: true }
    },
    async updateAlertRule(rule) {
      if (demoBuild && adminSession.mode === 'demo') {
        const idx = adminSession.demo.alertRules.findIndex(r => r.id === rule.id)
        if (idx >= 0) adminSession.demo.alertRules.splice(idx, 1, { ...rule })
        return { supported: true }
      }
      await liveRequest(`/alerts/rules/${encodeURIComponent(rule.id)}`, { scope: 'operations', method: 'PUT', body: rule })
      return { supported: true }
    },

    // [EXISTING] Observability Traces, Events & Archives
    async listTraceEvents(filter = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        // The demo view applies the filters after grouping. A route, key and response
        // frequently belong to separate events for one request.
        return { truncated: false, events: adminSession.demo.traces, items: [] }
      }
      const q = new URLSearchParams()
      for (const [k, v] of Object.entries(filter)) {
        if (v !== '' && v != null) q.set(k, String(v))
      }
      q.set('includeEvents', 'true')
      return liveRequest(`/observability/requests?${q.toString()}`, { scope: 'audit' })
    },
    async listObservabilityEvents(filter = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        return {
          items: adminSession.demo.traces.filter(e =>
            (!filter.requestId || e.requestId === filter.requestId) &&
            (!filter.event || e.event === filter.event)),
          truncated: false,
        }
      }
      const q = new URLSearchParams()
      for (const [k, v] of Object.entries(filter)) {
        if (v !== '' && v != null) q.set(k, String(v))
      }
      return liveRequest(`/observability/events?${q.toString()}`, { scope: 'audit' })
    },
    async getTraceRequest(requestId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const events = adminSession.demo.traces.filter(e => e.requestId === requestId)
        return { requestId, events, truncated: false, capture: 'full', code: null, detail: null }
      }
      const path = `/observability/requests/${encodeURIComponent(requestId)}`
      const auditRequest = liveRequest(path, { scope: 'audit' }).catch(error => {
        if (error.status === 404) return { requestId, events: [], truncated: false }
        throw error
      })
      const [audit, first] = await Promise.all([auditRequest, liveRequest(path + '/inference', { scope: 'audit' })])
      const events = [...(audit.events || []), ...(first.events || [])]
      let cursor = first.nextCursor
      while (cursor != null) {
        const page = await liveRequest(path + '/inference?after=' + encodeURIComponent(cursor), { scope: 'audit' })
        events.push(...(page.events || []))
        cursor = page.nextCursor
      }
      return {
        ...audit,
        events,
        capture: first.capture || audit.capture || null,
        code: first.code || audit.code || null,
        detail: first.detail || audit.detail || null,
      }
    },
    async listAdminArchives({ requestId = '', teamId = '', keyId = '', from, to, after = '0', limit = 50 } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        let list = adminSession.demo.archives || []
        if (requestId) list = list.filter(a => a.requestId === requestId)
        if (teamId) list = list.filter(a => a.teamId === teamId)
        if (keyId) list = list.filter(a => a.keyId === keyId)
        const start = Math.max(0, Number(after) || 0)
        const slice = list.slice(start, start + limit)
        return { items: slice, nextCursor: start + slice.length < list.length ? String(start + slice.length) : null }
      }
      const q = new URLSearchParams({ after: String(after ?? '0'), limit: String(limit) })
      if (requestId) q.set('requestId', requestId)
      if (teamId) q.set('teamId', teamId)
      if (keyId) q.set('keyId', keyId)
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      return liveRequest(`/observability/archives?${q}`, { scope: 'audit' })
    },
    async listRequestArchives(requestId) {
      if (demoBuild && adminSession.mode === 'demo') {
        return { items: (adminSession.demo.archives || []).filter(a => a.requestId === requestId) }
      }
      return liveRequest(`/observability/requests/${encodeURIComponent(requestId)}/archives`, { scope: 'audit' })
    },
    async downloadAdminArchive(requestId, archiveId) {
      if (!requestId || !archiveId) throw new Error(tr('缺少请求号或归档 ID，请重新查询归档。'))
      if (demoBuild && adminSession.mode === 'demo') {
        const item = (adminSession.demo.archives || []).find(a => a.requestId === requestId && a.id === archiveId)
        if (!item) throw Object.assign(new Error(tr('归档记录不存在')), { status: 404 })
        const blob = new Blob([item.demoContent || `Demo ${item.id}`], { type: item.mediaType || 'text/plain;charset=utf-8' })
        return { blob, contentType: item.mediaType || 'text/plain', filename: item.filename || `${item.id}.txt`, requestId: 'demo', archiveComplete: item.complete !== false }
      }
      return liveDownload(`/observability/requests/${encodeURIComponent(requestId)}/archives/${encodeURIComponent(archiveId)}/content`, { scope: 'audit' })
    },

    async getStorageInventory() {
      const data = demoBuild && adminSession.mode === 'demo'
        ? JSON.parse(JSON.stringify(adminSession.demo.storageInventory))
        : await liveRequest('/operations/storage', { scope: 'operations' })
      return validateStorageInventory(data)
    },
    async cleanupStorage(payload) {
      if (demoBuild && adminSession.mode === 'demo') return demo.cleanStorage(adminSession.demo.storageInventory, payload)
      return liveRequest('/operations/storage/cleanup', { scope: 'operations', method: 'POST', body: payload })
    },
    async precheckFinancialWeek(week) {
      const result = demoBuild && adminSession.mode === 'demo'
        ? demo.checkWeek(adminSession.demo.storageInventory, week)
        : await liveRequest(weekUrl(week, 'precheck'), { scope: 'operations', method: 'POST' })
      return validateWeekCheck(result?.check)
    },
    async archiveFinancialWeek(week, confirm) {
      if (demoBuild && adminSession.mode === 'demo') return demo.detachWeek(adminSession.demo.storageInventory, week, confirm)
      return liveRequest(weekUrl(week, 'archive'), { scope: 'operations', method: 'POST', body: { confirm } })
    },
    async dropDetachedFinancialWeek(week, backupConfirmed) {
      if (demoBuild && adminSession.mode === 'demo') return demo.dropWeek(adminSession.demo.storageInventory, week, backupConfirmed)
      return liveRequest(weekUrl(week, 'drop-detached'), { scope: 'operations', method: 'POST', body: { backupConfirmed } })
    },
    async startStorageRepack(week, acknowledgeExtraDisk) {
      if (demoBuild && adminSession.mode === 'demo') return demo.repackWeek(adminSession.demo, week, acknowledgeExtraDisk)
      return liveRequest(weekUrl(week, 'repack'), { scope: 'operations', method: 'POST', body: { acknowledgeExtraDisk } })
    },
    async listStorageRepackJobs({ week, status, from, to, page = 1, size = 10 } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        return demo.listRepackJobs(adminSession.demo, { week, status, from, to, page, size })
      }
      const params = new URLSearchParams({ page, size })
      for (const [field, value] of Object.entries({ week, status, from, to })) {
        if (value) params.set(field, value)
      }
      return validateRepackHistory(await liveRequest('/operations/storage/repack/jobs?' + params, { scope: 'operations' }))
    },
    async getStorageRepackJob(jobId) {
      if (demoBuild && adminSession.mode === 'demo') return demo.getRepackJob(adminSession.demo, jobId)
      return liveRequest('/operations/storage/repack/jobs/' + encodeURIComponent(jobId), { scope: 'operations' })
    },
    async acknowledgeRepackStop(jobId, confirm) {
      if (demoBuild && adminSession.mode === 'demo') return demo.acknowledgeStop(adminSession.demo, jobId, confirm)
      return liveRequest('/operations/storage/repack/jobs/' + encodeURIComponent(jobId) + '/acknowledge-stop', {
        scope: 'operations', method: 'POST', body: { confirm },
      })
    },
  }
}
