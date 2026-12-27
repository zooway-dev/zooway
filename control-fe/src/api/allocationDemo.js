import { sampleLabel, tr as translate } from '../i18n/demo.js'
// Demonstration amounts are split from the existing team examples. No live account or credential is used.
export function demoCostKeys(base, filter, trafficKeys = [], tr = translate) {
  const cents = n => Math.round(n * 100) / 100
  const teams = base.byTeam.filter(t => !filter.teamId || t.id === filter.teamId)
  const keys = []
  for (const team of teams) {
    const users = base.byUser.filter(u => u.teamId === team.id)
    const example = [
      { keyId: 'a71f0901', keyName: tr('客服对话生产 Key'), tag: 'support-chat', user: users[0]?.user, model: users[0]?.topModel },
      { keyId: 'a71f0900', keyName: tr('客服对话生产 Key'), tag: 'support-chat', user: users[0]?.user, model: users[0]?.topModel, deleted: true },
      { keyId: 'playground-' + team.id, keyName: tr('在线体验'), playground: true, user: users[1]?.user, model: 'qwen4-max' },
    ]
    const items = users.length > 1 ? example : users.length ? [
      { keyId: team.id + '-key', keyName: tr('生产服务'), tag: 'userapi-prod', user: users[0].user, model: users[0].topModel },
    ] : [{ keyName: tr('未归属 Key'), model: 'deepseek-flash' }]
    // Allocate by differences so rounding the split never leaves a cent behind.
    let start = 0
    for (const [index, item] of items.entries()) {
      const end = items.length === 1 ? 1 : [0.7, 0.9, 1][index]
      const part = (n, round = cents) => round(round(n * end) - round(n * start))
      const revenue = part(team.revenue)
      const cost = part(team.cost)
      const source = trafficKeys.find(k => k.teamId === team.id && k.id === item.keyId)
      keys.push({ deleted: false, expired: false, playground: false, ...item,
        teamId: team.id, teamName: team.name, keyName: source?.name || item.keyName,
        keyPrefix: source?.prefix || (item.tag ? `sk-${item.tag}-Abcd••••${item.deleted ? '0011' : '3322'}` : null),
        revenue, cost, profit: cents(revenue - cost), requests: part(team.requests, Math.round), pending: 0 })
      start = end
    }
  }
  base.currency = filter.currency || 'CNY'
  base.byKey = keys.filter(k => (!filter.keyTag || k.tag === filter.keyTag) && (!filter.publicModel || k.model === filter.publicModel))
  const sum = (rows, field) => cents(rows.reduce((total, row) => total + row[field], 0))
  const totals = rows => {
    const revenue = sum(rows, 'revenue')
    const cost = sum(rows, 'cost')
    return { revenue, cost, requests: sum(rows, 'requests'), profit: cents(revenue - cost), marginPct: revenue ? (revenue - cost) * 100 / revenue : null }
  }
  base.byTeam = teams.flatMap(team => {
    const rows = base.byKey.filter(key => key.teamId === team.id)
    return rows.length ? [{ ...team, ...totals(rows) }] : []
  })
  if (filter.teamId || filter.orgTeamId || filter.publicModel || filter.keyTag || filter.tier || filter.billingMode) {
    const total = totals(base.byKey)
    base.summary = { requests: total.requests, revenue: total.revenue, purchaseCost: total.cost, grossProfit: total.profit, grossMarginPct: total.marginPct }
    base.byUser = base.byUser.flatMap(user => {
      const rows = base.byKey.filter(k => k.teamId === user.teamId && k.user === user.user)
      return rows.length ? [{ ...user, ...totals(rows), keyCount: rows.length }] : []
    })
    base.byModelCost = base.byModelCost.flatMap(model => {
      const rows = base.byKey.filter(k => k.model === model.publicModel)
      return rows.length ? [{ ...model, ...totals(rows), alert: '' }] : []
    })
    base.byProviderCost = []
    base.tierSummary = []
    base.dailyTrend = []
  } else {
    base.summary = { ...base.summary, requests: sum(base.byKey, 'requests') }
  }
}

// Cost examples cover a week. Keep identities outside the 24h leaderboard available for direct drill-down.
export function demoTrafficOptions({ analytics, costAnalytics }) {
  const catalog = analytics.filterOptions
  const sample = { ...costAnalytics }
  demoCostKeys(sample, {}, analytics.byKey, sampleLabel)
  catalog.keys = [...analytics.byKey]
  for (const row of sample.byKey) {
    if (!catalog.teams.some(t => t.id === row.teamId)) catalog.teams.push(sample.byTeam.find(t => t.id === row.teamId))
    if (!row.keyId || catalog.keys.some(k => k.id === row.keyId)) continue
    catalog.keys.push({
      id: row.keyId, name: row.keyName, prefix: row.keyPrefix, ownerUser: row.user,
      teamId: row.teamId, team: row.teamName, models: [row.model],
      requests: Math.round(row.requests / 7), s4xx: 0, s5xx: 0, successRate: 1,
    })
  }
}

export function demoCostCsv(filter, rows) {
  const columns = ['from', 'to', 'currency', 'teamId', 'teamName', 'user', 'keyId', 'keyName', 'keyPrefix', 'playground',
    'deleted', 'expired', 'requests', 'tokens', 'revenue', 'cost', 'profit', 'marginPct', 'pending']
  const field = value => {
    const text = String(value ?? '')
    const guard = typeof value === 'string' && '=+-@\t\r\n'.includes(text[0]) ? "'" : ''
    return '"' + guard + text.replaceAll('"', '""') + '"'
  }
  const lines = rows.map(row => columns.map(k => field(row[k] ?? filter[k])).join(','))
  return { filename: 'demo-cost-keys.csv', blob: new Blob(['\uFEFF', columns.join(','), '\r\n', lines.join('\r\n')], { type: 'text/csv' }) }
}

// Only illustrative examples for offline demo. The live view always shows the common BusinessPoolGrants result.
export function demoPoolImpact(demo, id, draft) {
  const before = demo.businessPools
  const after = [{ ...draft, id }, ...before.filter(p => p.id !== id)]
  const sample = (rows, businessId, target = draft) => {
    const matched = rows.filter(p => p.publicModel === target.publicModel && p.api === target.api)
    if (!matched.length && !businessId) return { allowed: true, scope: 'publication', endpoints: [] }
    const pool = matched.find(p => p.teamId === target.teamId && p.groupId === target.groupId && p.businessId === businessId) ||
      matched.find(p => !p.teamId && !p.groupId && p.businessId === businessId)
    return { allowed: Boolean(pool?.endpoints?.length), poolId: pool?.id, endpoints: pool?.endpoints || [],
      scope: !pool ? 'none' : pool.teamId ? 'team' : pool.groupId ? 'group' : 'platform' }
  }
  const samples = [['draft', draft.businessId], ['other', 'example-other'], ['legacy', null]].map(([kind, businessId]) => ({
    kind, businessId, before: sample(before, businessId), after: sample(after, businessId),
  }))
  const lost = samples[2].before.allowed && !samples[2].after.allowed
  const platform = { ...draft, teamId: null, groupId: null }
  const platformDefaultLost = sample(before, null, platform).allowed && !sample(after, null, platform).allowed
  const old = before.find(p => p.id === id && !p.businessId)
  const moved = old && (old.api !== draft.api || old.publicModel !== draft.publicModel ||
    old.teamId !== draft.teamId || old.groupId !== draft.groupId)
  const previousDefaultLost = moved && sample(before, null, old).allowed && !sample(after, null, old).allowed
    ? { publicModel: old.publicModel, api: old.api, teamId: old.teamId, groupId: old.groupId, newlyDeniedCalls: 14 } : null
  return { samples, legacyCalls: 32, unknownCalls: 2, newlyDeniedCalls: lost ? 32 : 0, platformDefaultLost, previousDefaultLost }
}
