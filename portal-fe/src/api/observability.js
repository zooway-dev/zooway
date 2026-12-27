import { tr } from '../i18n/index.js'
import { keyPrefix, validModelKey } from '../utils/modelKey.js'
import { isUuid } from '../utils/supportReport.js'
import { demoBuild, filterByWindow } from './http.js'

// User-entered IDs and model names travel in a URL. Reject pasted credentials before building it.
export function safeHistoryText(value) {
  const text = value.trim().toLowerCase()
  if (text.length > 256 || text.startsWith('sk-') || ['bearer ', 'lgk_', 'lgs_', 'lgo_'].some(prefix => text.includes(prefix))) return false
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i)
    if (code < 32 || (code >= 127 && code <= 159)) return false
    // A pasted command can wrap a key in quotes. The shortest wire form is sk- plus 43 URL-safe characters.
    if (text.startsWith('sk-', i) && validModelKey(text.slice(i, i + 46))) return false
  }
  return true
}

function checkHistoryFilter(text, keyId = '') {
  if (keyId && !isUuid(keyId)) throw new Error(tr('请填写 Key 的 UUID，勿粘贴密钥。'))
  if (!safeHistoryText(text)) throw new Error(tr('请填写请求号或对外调用名，最多 256 个字符，勿粘贴密钥。'))
}

export function createObservabilityApi({ session, liveFetch, liveDownload }) {
  const seriesColors = ['#0071e3', '#34c759', '#ff9500', '#5856d6', '#af52de', '#8e8e93']

  function demoRows(teamId, records) {
    if (!session.user?.teams?.some(team => team.id === teamId)) throw Object.assign(new Error('HTTP 404'), { status: 404 })
    return (records?.[teamId] || []).filter(item =>
      (!item.teamId || item.teamId === teamId) && (!item.userId || item.userId === session.user.id))
  }

  return {
    async setInferenceVisibility(visible) {
      if (demoBuild && session.mode === 'demo') {
        session.demo.me.showInferenceLogs = visible
        return
      }
      const user = session.user
      await liveFetch('/account/me/inference-visibility', { method: 'PUT', body: JSON.stringify({ visible }) })
      if (user && user === session.user) user.showInferenceLogs = visible
    },

    async listInferenceLogs(teamId, { page = 1, size = 25, from, to, publicModel = '', keyId = '', outcome = '', signal } = {}) {
      publicModel = publicModel.trim()
      keyId = keyId.trim().toLowerCase()
      checkHistoryFilter(publicModel, keyId)
      if (!['', 'ok', 'error', 'unknown'].includes(outcome)) throw new Error(tr('请选择 HTTP 结果。'))
      if (demoBuild && session.mode === 'demo') {
        if (!session.user?.showInferenceLogs) throw Object.assign(new Error('HTTP 404'), { status: 404 })
        const all = filterByWindow(demoRows(teamId, session.demo.inferenceLogs), from, to, item => item.timestamp).filter(row => {
          if (publicModel && publicModel !== row.publicModel || keyId && keyId !== row.keyId) return false
          const result = row.httpStatus >= 400 ? 'error' : row.httpStatus >= 100 ? 'ok' : 'unknown'
          return !outcome || outcome === result
        })
        return { page, size, total: all.length, items: all.slice((page - 1) * size, page * size) }
      }
      const query = new URLSearchParams({ page: String(page), size: String(size) })
      if (publicModel) query.set('publicModel', publicModel)
      if (keyId) query.set('keyId', keyId)
      if (outcome) query.set('outcome', outcome)
      if (from) query.set('from', from)
      if (to) query.set('to', to)
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/inference-logs?${query}`, { signal })
    },

    async getInferenceLog(teamId, requestId, { after = '0', limit, signal } = {}) {
      checkHistoryFilter(requestId)
      if (demoBuild && session.mode === 'demo') {
        if (!session.user?.showInferenceLogs) throw Object.assign(new Error('HTTP 404'), { status: 404 })
        const detail = session.demo.inferenceLogDetails?.[requestId]
        const row = demoRows(teamId, session.demo.inferenceLogs).find(r => r.requestId === requestId)
        if (!detail || !row) throw Object.assign(new Error(tr('记录不存在。')), { status: 404 })
        const allEvents = detail.events || []
        const start = Math.max(0, Number(after) || 0)
        const cap = limit != null ? Math.max(1, Number(limit)) : 256
        const slice = allEvents.slice(start, start + cap)
        const nextCursor = start + slice.length < allEvents.length ? String(start + slice.length) : null
        return {
          requestId,
          api: row.api, publicModel: row.publicModel, httpMethod: row.httpMethod, requestPath: row.requestPath,
          events: slice,
          nextCursor,
          capture: detail.capture || null,
          code: detail.code || null,
          detail: detail.detail || null,
        }
      }
      const query = new URLSearchParams({ after: String(after ?? '0') })
      if (limit != null) query.set('limit', String(limit))
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/inference-logs/${encodeURIComponent(requestId)}?${query}`, { signal })
    },

    // [EXISTING] GET /account/teams/{team}/archives
    async listArchives(teamId, { requestId = '', keyId = '', from, to, after = '0', limit = 50, signal } = {}) {
      checkHistoryFilter(requestId, keyId)
      if (demoBuild && session.mode === 'demo') {
        let list = demoRows(teamId, session.demo.archives)
        if (requestId) list = list.filter(a => a.requestId === requestId)
        if (keyId) list = list.filter(a => a.keyId === keyId)
        if (!requestId) list = filterByWindow(list, from, to, a => a.createdAt)
        const start = Math.max(0, Number(after) || 0)
        const slice = list.slice(start, start + limit)
        const nextCursor = start + slice.length < list.length ? String(start + slice.length) : null
        return { items: slice, nextCursor }
      }
      const query = new URLSearchParams({ after: String(after ?? '0'), limit: String(limit) })
      if (requestId) query.set('requestId', requestId)
      if (keyId) query.set('keyId', keyId)
      if (from) query.set('from', from)
      if (to) query.set('to', to)
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/archives?${query}`, { signal })
    },

    // [EXISTING] GET /account/teams/{team}/archives/{id}/content
    async downloadArchive(teamId, archiveId, { signal } = {}) {
      if (demoBuild && session.mode === 'demo') {
        if (!session.user?.showInferenceLogs) {
          throw Object.assign(new Error(tr('个人推理记录已关闭，无法下载原件归档。')), { status: 404 })
        }
        const item = demoRows(teamId, session.demo.archives).find(a => a.id === archiveId)
        if (!item) throw Object.assign(new Error(tr('归档记录不存在。')), { status: 404 })
        const blob = new Blob([item.demoContent || `Demo archive ${item.id}`], { type: item.mediaType || 'text/plain;charset=utf-8' })
        return { blob, contentType: item.mediaType || 'text/plain', filename: item.filename || `${item.id}.txt`, requestId: 'demo-download', archiveComplete: item.complete !== false }
      }
      return liveDownload(`/account/teams/${encodeURIComponent(teamId)}/archives/${encodeURIComponent(archiveId)}/content`, { signal })
    },

    async listTeamTasks(teamId, { page = 1, size = 10, kind = '', scope = 'team', from, to } = {}) {
      if (demoBuild && session.mode === 'demo') {
        let items = demoRows(teamId, session.demo.tasks).filter(task => !kind || task.kind === kind)
        items = filterByWindow(items, from, to, t => t.createdAt)
        let summary
        if (scope === 'own') {
          items = items.filter(task => session.user?.id && task.ownerUserId === session.user.id)
          const counts = new Map()
          for (const { taskStatus } of items) counts.set(taskStatus, (counts.get(taskStatus) || 0) + 1)
          summary = Array.from(counts, ([status, tasks]) => ({ status, tasks }))
        }
        return { supported: true, items: items.slice((page - 1) * size, page * size), total: items.length, summary }
      }
      try {
        const query = new URLSearchParams({ page: String(page), size: String(size) })
        if (scope === 'own') query.set('scope', scope)
        if (kind) query.set('kind', kind)
        if (from) query.set('from', from)
        if (to) query.set('to', to)
        const data = await liveFetch(`/account/teams/${encodeURIComponent(teamId)}/tasks?${query}`)
        // Older servers ignore scope and return the whole team. Never label those rows as personal.
        if (scope === 'own' && !Array.isArray(data?.summary)) return { supported: false, items: [] }
        return { supported: true, ...data }
      } catch (err) {
        if (err.status === 404) return { supported: false, items: [] }
        throw err
      }
    },

    async listTeamConcurrency(teamId) {
      if (demoBuild && session.mode === 'demo') return { supported: true, items: session.demo.concurrencyLimits[teamId] || [] }
      try {
        const items = await liveFetch(`/account/teams/${encodeURIComponent(teamId)}/concurrency`)
        return { supported: true, items }
      } catch (err) {
        if (err.status === 404) return { supported: false, items: [] }
        throw err
      }
    },

    getRequestTiming(teamId, requestId, signal) {
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/analytics/requests/${encodeURIComponent(requestId)}/timing`, { signal })
    },
    // Control intersects an optional selection with the signed-in member’s keys.
    async getKeyScopedAnalytics(teamId, { range = '24h', from = '', to = '', keyIds = [] } = {}) {
      if (demoBuild && session.mode === 'demo') {
        const userId = session.user?.id
        // Strict ownership filter: only keys owned by current user in this team
        const ownedKeys = (session.demo.keys || []).filter(k => k.teamId === teamId && (!k.ownerUserId || k.ownerUserId === userId))
        const ownedSet = new Set(ownedKeys.map(k => k.id))
        const requested = Array.isArray(keyIds) && keyIds.length ? keyIds.filter(id => ownedSet.has(id)) : ownedKeys.map(k => k.id)
        const activeKeys = ownedKeys.filter(k => requested.includes(k.id))

        if (!activeKeys.length) {
          return { supported: true, ownedKeys, selectedKeyIds: [], data: null }
        }

        const fMs = from && Number.isFinite(Date.parse(from)) ? Date.parse(from) : null
        const tMs = to && Number.isFinite(Date.parse(to)) ? Date.parse(to) : null
        const hasAbs = fMs != null && tMs != null && tMs > fMs
        const factor = hasAbs
          ? Math.min(14, Math.max(0.02, (tMs - fMs) / 86400_000))
          : (range === '15m' ? 0.04 : range === '1h' ? 0.14 : range === '6h' ? 0.45 : range === '7d' ? 5.6 : 1)
        const scaleInt = (n) => (factor === 1 ? n : Math.max(0, Math.round(n * factor)))
        const scaleDec = (n) => (factor === 1 ? n : Number((n * factor).toFixed(2)))

        const datasets = activeKeys.map(k => ({
          key: k,
          data: session.demo.keyAnalytics?.[k.id] || null,
        })).filter(x => x.data)

        if (!datasets.length) {
          return {
            supported: true,
            ownedKeys,
            selectedKeyIds: activeKeys.map(k => k.id),
            data: {
              summary: { totalRequests: 0, qpsAvg: 0, successRate: 1, count2xx: 0, count4xx: 0, count5xx: 0, p95Ms: 0, avgTtftMs: 0, totalTokens: 0, cacheHitRate: 0, estimatedCost: '0.00' },
              timeSeries: [],
              non200ByModelSeries: [],
              modelTtftSeries: [],
              statusBreakdown: [],
              byModel: [],
              byKey: activeKeys.map(k => ({ id: k.id, name: k.name, prefix: k.keyPrefix, requests: 0, tokens: 0, s4xx: 0, s5xx: 0, successRate: 1, p95Ms: 0, ttftMs: 0, cost: '0.00' })),
              slowRequests: [],
            },
          }
        }

        let totalRequests = 0, count2xx = 0, count4xx = 0, count5xx = 0, totalTokens = 0, cacheHitTokens = 0, totalCost = 0
        let weightedP95 = 0, weightedTtft = 0
        const statusTotals = { '200': 0, '429': 0, '400': 0, '401/403': 0, '5xx': 0 }
        const rawTs = datasets[0].data.timeSeries
        const tsMerged = rawTs.map((p, idx) => ({
          label: p.label,
          at: hasAbs ? new Date(fMs + ((tMs - fMs) * idx) / Math.max(1, rawTs.length - 1)).toISOString() : p.at,
          total: 0,
          tokensM: 0,
          s4xx: 0,
          s5xx: 0,
        }))
        const non200Map = new Map()
        const ttftMap = new Map()
        const modelMap = new Map()
        const byKey = []
        const slowRequests = []

        for (const { key, data: d } of datasets) {
          const reqs = Math.max(1, scaleInt(d.requests))
          const c2 = scaleInt(d.count2xx)
          const c4 = scaleInt(d.count4xx)
          const c5 = scaleInt(d.count5xx)
          const toks = scaleInt(d.totalTokens)
          const hitToks = scaleInt(d.cacheHitTokens)
          const cost = scaleDec(d.cost)

          totalRequests += reqs
          count2xx += c2
          count4xx += c4
          count5xx += c5
          totalTokens += toks
          cacheHitTokens += hitToks
          totalCost += cost
          weightedP95 += d.p95Ms * reqs
          weightedTtft += d.avgTtftMs * reqs

          for (const code of Object.keys(statusTotals)) {
            statusTotals[code] += scaleInt(d.statusCounts[code] || 0)
          }

          d.timeSeries.forEach((p, idx) => {
            if (!tsMerged[idx]) return
            tsMerged[idx].total += scaleInt(p.total)
            tsMerged[idx].tokensM = Number((tsMerged[idx].tokensM + scaleDec(p.tokensM)).toFixed(2))
            tsMerged[idx].s4xx += scaleInt(p.s4xx)
            tsMerged[idx].s5xx += scaleInt(p.s5xx)
          })

          for (const s of d.non200ByModel || []) {
            const existing = non200Map.get(s.label)
            const vals = s.values.map(v => scaleInt(v))
            if (!existing) non200Map.set(s.label, { key: s.key, label: s.label, color: s.color, values: vals })
            else existing.values = existing.values.map((v, i) => v + (vals[i] || 0))
          }

          for (const s of d.modelTtft || []) {
            const existing = ttftMap.get(s.label)
            if (!existing) ttftMap.set(s.label, { key: s.key, label: s.label, color: s.color, values: [...s.values], count: 1 })
            else {
              existing.values = existing.values.map((v, i) => Math.round((v * existing.count + (s.values[i] || 0)) / (existing.count + 1)))
              existing.count += 1
            }
          }

          for (const m of d.byModel || []) {
            const mReqs = scaleInt(m.requests)
            const mToks = scaleInt(m.tokens)
            const mCost = scaleDec(m.cost)
            const cur = modelMap.get(m.publicModel)
            if (!cur) {
              modelMap.set(m.publicModel, {
                publicModel: m.publicModel,
                requests: mReqs,
                s4xx: scaleInt(m.s4xx),
                s5xx: scaleInt(m.s5xx),
                tokens: mToks,
                p95Sum: m.p95Ms * mReqs,
                ttftSum: m.ttftMs * mReqs,
                cost: mCost,
              })
            } else {
              cur.requests += mReqs
              cur.s4xx += scaleInt(m.s4xx)
              cur.s5xx += scaleInt(m.s5xx)
              cur.tokens += mToks
              cur.p95Sum += m.p95Ms * mReqs
              cur.ttftSum += m.ttftMs * mReqs
              cur.cost = Number((cur.cost + mCost).toFixed(2))
            }
          }

          byKey.push({
            id: key.id,
            name: key.name,
            prefix: key.keyPrefix,
            requests: reqs,
            tokens: toks,
            s4xx: c4,
            s5xx: c5,
            successRate: reqs ? c2 / reqs : 1,
            p95Ms: d.p95Ms,
            ttftMs: d.avgTtftMs,
            cost: cost.toFixed(2),
          })

          for (const sr of d.slowRequests || []) {
            slowRequests.push({ ...sr, keyId: key.id, keyName: key.name, keyPrefix: key.keyPrefix })
          }
        }

        const denom = Math.max(1, totalRequests)
        const statusMeta = [
          { code: '200', group: '2xx', label: tr('正常交付 (OK)') },
          { code: '429', group: '4xx', label: tr('触发并发限额或速率限制') },
          { code: '400', group: '4xx', label: tr('请求参数或 Schema 校验失败') },
          { code: '401/403', group: '4xx', label: tr('Key 无效或模型未在团队授权内') },
          { code: '5xx', group: '5xx', label: tr('服务侧临时不可用或超时') },
        ]
        const statusBreakdown = statusMeta.map(m => ({
          ...m,
          count: statusTotals[m.code],
          share: (statusTotals[m.code] / denom) * 100,
        }))

        const byModel = Array.from(modelMap.values())
          .map(m => ({
            publicModel: m.publicModel,
            requests: m.requests,
            s4xx: m.s4xx,
            s5xx: m.s5xx,
            successRate: m.requests ? Math.max(0, (m.requests - m.s4xx - m.s5xx) / m.requests) : 1,
            tokens: m.tokens,
            p95Ms: Math.round(m.p95Sum / Math.max(1, m.requests)),
            ttftMs: Math.round(m.ttftSum / Math.max(1, m.requests)),
            cost: m.cost.toFixed(2),
          }))
          .sort((a, b) => b.requests - a.requests)

        const rangeSec = range === '15m' ? 900 : range === '1h' ? 3600 : range === '6h' ? 21600 : range === '7d' ? 604800 : 86400
        return {
          supported: true,
          ownedKeys,
          selectedKeyIds: activeKeys.map(k => k.id),
          data: {
            summary: {
              totalRequests,
              qpsAvg: Number((totalRequests / rangeSec).toFixed(2)),
              successRate: count2xx / denom,
              count2xx,
              count4xx,
              count5xx,
              p95Ms: Math.round(weightedP95 / denom),
              avgTtftMs: Math.round(weightedTtft / denom),
              totalTokens,
              cacheHitRate: totalTokens ? cacheHitTokens / totalTokens : 0,
              estimatedCost: totalCost.toFixed(2),
            },
            timeSeries: tsMerged,
            non200ByModelSeries: Array.from(non200Map.values()),
            modelTtftSeries: Array.from(ttftMap.values()),
            statusBreakdown,
            byModel,
            byKey: byKey.sort((a, b) => b.requests - a.requests),
            slowRequests: slowRequests.sort((a, b) => b.durationMs - a.durationMs),
          },
        }
      }

      // Live mode: always fetch user's owned keys first to constrain UI selection,
      // and backend MUST re-verify key ownership strictly on session.userId + teamId.
      const ownedKeys = await this.listKeys({ teamId })
      const ownedIds = new Set(ownedKeys.map(k => k.id))
      const selectedKeyIds = Array.isArray(keyIds) && keyIds.length ? keyIds.filter(id => ownedIds.has(id)) : ownedKeys.map(k => k.id)
      if (!selectedKeyIds.length) {
        return { supported: true, ownedKeys, selectedKeyIds: [], data: null }
      }
      const q = new URLSearchParams({ range })
      if (keyIds.length) q.set('keyIds', selectedKeyIds.join(','))
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      try {
        const data = await liveFetch(`/account/teams/${encodeURIComponent(teamId)}/analytics/overview?${q.toString()}`)
        for (const field of ['non200ByModelSeries', 'modelTtftSeries']) {
          data[field]?.forEach((series, i) => { series.color ??= seriesColors[i % seriesColors.length] })
        }
        return { supported: true, ownedKeys, selectedKeyIds, data }
      } catch (err) {
        if (err.status === 404) return { supported: false, ownedKeys, selectedKeyIds, data: null }
        throw err
      }
    },
  }
}
