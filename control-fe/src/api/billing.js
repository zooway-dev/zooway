import { tr } from '../i18n/index.js'
import { addDecimalStrings, compareDecimalStrings, formatNativeUsageSummary, maskManagedCredential } from '../utils/format.js'
import { columnHeaders, demoBuild, demoColumns, demoListPage, uuid } from './http.js'
import { hasTextRates } from '../utils/pricingCard.js'

function previewDemoPriceSync(state, payload) {
  const feed = state.priceSyncDemoCatalog?.[payload.source] || []
  const cards = state.pricing?.cards || []
  const latestCard = cardId => cards.find(c => (c.card_id || c.cardId) === cardId) || null
  const targets = Array.isArray(payload.targets) ? payload.targets : []
  const scaleRate = (raw, fxStr) => {
    if (raw == null) return null
    const n = Number(raw) * Number(fxStr || 1)
    if (!Number.isFinite(n)) return String(raw)
    let s = n.toFixed(6)
    while (s.includes('.') && (s.endsWith('0') || s.endsWith('.'))) s = s.slice(0, -1)
    return s
  }
  const makeRow = (srcRow, cardId) => {
    const card = cardId ? latestCard(cardId) : null
    const currency = payload.currency || card?.currency || 'USD'
    const fx = payload.fxRate || (currency === 'USD' ? '1' : '7.20')
    const mult = payload.multiplier || String(card?.multiplier ?? '1')
    const converted = srcRow.upstream && !srcRow.reason
      ? Object.fromEntries(Object.entries(srcRow.upstream).map(([k, v]) => [k, scaleRate(v, fx)]))
      : null
    const currentRates = card ? {
      cacheMiss: card.cache_miss != null ? String(card.cache_miss) : null,
      output: card.output != null ? String(card.output) : null,
      cacheHit: card.cache_hit != null ? String(card.cache_hit) : null,
      cacheWrite: card.cache_write != null ? String(card.cache_write) : null,
      cacheWrite1h: card.cache_write_1h != null ? String(card.cache_write_1h) : null,
    } : null
    const fieldChanges = {}
    if (converted) {
      for (const k of ['cacheMiss', 'output', 'cacheHit', 'cacheWrite', 'cacheWrite1h']) {
        const before = currentRates?.[k]
        const after = converted[k] ?? before
        if (after == null) fieldChanges[k] = 'unknown'
        else if (before == null) fieldChanges[k] = 'added'
        else {
          const cmp = compareDecimalStrings(after, before)
          fieldChanges[k] = cmp > 0 ? 'increased' : cmp < 0 ? 'decreased' : 'unchanged'
        }
      }
    }
    const vals = Object.values(fieldChanges)
    const changeType = srcRow.reason
      ? 'manual_review'
      : !card
        ? 'added'
        : (vals.includes('increased') && vals.includes('decreased'))
          ? 'mixed'
          : vals.includes('increased')
            ? 'increased'
            : vals.includes('decreased')
              ? 'decreased'
              : vals.includes('added')
                ? 'added'
                : 'unchanged'
    const applyItem = converted && card ? {
      ...Object.fromEntries(Object.entries(converted).filter(([, v]) => v != null)),
      cardId,
      currency,
      multiplier: mult,
      expectedVersionId: card.version_id || `ver-demo-${cardId}`,
    } : null
    return {
      provider: srcRow.provider || '',
      modelId: srcRow.modelId,
      cardId: cardId || null,
      currency,
      fxRate: fx,
      multiplier: mult,
      upstream: srcRow.upstream,
      current: card ? {
        versionId: card.version_id || `ver-demo-${cardId}`,
        currency: card.currency,
        multiplier: String(card.multiplier ?? '1'),
        rates: currentRates,
        native: card.native_rates || {},
      } : null,
      converted,
      fieldChanges,
      changeType,
      reason: srcRow.reason || '',
      candidateBindings: (srcRow.candidateBindings || []).filter(b => !payload.purpose || b.purpose === payload.purpose),
      applyItem,
      nativeMultiplierChanged: false,
    }
  }
  const selected = targets.length
    ? targets.map(t => {
        const found = feed.find(r => r.modelId === t.modelId && (!t.provider || r.provider === t.provider))
        if (!found) throw Object.assign(new Error(tr('未找到上游模型 {0}', t.modelId)), { status: 400 })
        return makeRow(found, t.cardId)
      })
    : feed.slice(((payload.page || 1) - 1) * (payload.size || 50), (payload.page || 1) * (payload.size || 50)).map(r => makeRow(r, null))
  return {
    source: payload.source,
    sourceCurrency: 'USD',
    unit: 'PER_MILLION_TOKENS',
    total: targets.length ? targets.length : feed.length,
    page: payload.page || 1,
    size: payload.size || 50,
    items: selected,
  }
}

const pricingKeys = { cards: 'card_id', endpoints: 'endpoint_id', models: 'public_model', diagnostics: 'public_model', groups: 'group_id', teams: 'team_id' }

function demoPricingHistory(state, resource, id) {
  const all = state.pricing[resource] || []
  const rows = resource === 'diagnostics' ? all.filter(row => row.team_id === state.teams?.find(team => team.diagnostic)?.id) : all
  const key = pricingKeys[resource]
  if (!id) return Array.from(new Set(rows.map(row => row[key])), value => ({ id: value }))
  const now = Date.now()
  return rows.filter(row => row[key] === id)
    .sort((a, b) => Date.parse(b.effective_at) - Date.parse(a.effective_at))
    .map(row => ({
      ...demoColumns(row), started: Date.parse(row.effective_at) <= now,
      versionId: row.version_id || [resource, id, row.effective_at].join('/'),
    }))
}

function checkDemoPricing(state, resource, params, payload, demo) {
  const history = demoPricingHistory(state, resource, params.id)
  const occupied = history.some(row => resource !== 'endpoints' || row.purpose === params.purpose)
  const cardId = resource === 'models' ? payload.rules[0]?.cardId : payload.cardId
  const card = cardId && demoPricingHistory(state, 'cards', cardId).find(row => row.started)
  if (resource === 'diagnostics') {
    const team = state.teams?.find(row => row.diagnostic)
    const terms = demoPricingHistory(state, 'teams', payload.teamId).find(row => row.started)
    const quote = demo.demoDiagnosticQuote(state, team, params.id, Date.now())
    const currency = team?.billingMode === 'PREPAID' ? team.wallet?.currency : team?.wallet?.creditCurrency
    if (!params.createOnly || !hasTextRates(card) || payload.teamId !== team?.id || !quote.authorized || quote.rule ||
        (terms?.versionId || null) !== payload.expectedTermsVersionId || currency && card?.currency !== currency) {
      throw Object.assign(new Error(tr('配置已变化，请刷新后重新确认。')), { status: 409 })
    }
  }
  if (occupied || resource !== 'cards' && (!card || card.versionId !== params.expectedCardVersionId ||
      String(state.catalogRevision) !== String(params.expectedCatalogRevision))) {
    throw Object.assign(new Error(tr('配置已变化，请刷新后重新确认。')), { status: 409 })
  }
}

export function createBillingApi({ adminSession, liveRequest, liveDownload, hasPerm }, demo) {
  const taskReadScope = () => hasPerm('finance') ? 'finance' : hasPerm('audit') ? 'audit' : 'operations'
  async function walletHistory(teamId, kind, options = {}) {
    const { page, size, limit, offset, state, from, to, reference, requestId } = options
    const numbered = page != null || size != null || reference != null || requestId != null
    if (numbered && (limit != null || offset != null)) throw new Error(tr('按页或按单号查询时，请去掉 limit 和 offset。'))
    const paging = numbered ? { page: page ?? 1, size: size ?? 50 } : { limit: limit ?? 50, offset: offset ?? 0 }
    if (demoBuild && adminSession.mode === 'demo') {
      const list = adminSession.demo.teams.find(t => t.id === teamId)?.wallet?.[kind] || []
      const time = row => Date.parse(row.createTime || row.createdAt)
      const rows = list.filter(row => (!state || row.state === state) &&
        (kind !== 'entries' || (reference ? ['funding', 'receipt'].includes(row.kind) : row.kind !== 'receipt')) &&
        (!requestId || row.requestId === requestId) && (!reference || row.reference === reference) &&
        (!from || time(row) >= Date.parse(from)) && (!to || time(row) < Date.parse(to)))
        .sort((a,b) => time(b) - time(a) || (a.kind || '').localeCompare(b.kind || '') ||
          (a.reference || a.requestId || '').localeCompare(b.reference || b.requestId || ''))
      return numbered ? demoListPage(rows, paging.page, paging.size) : rows.slice(paging.offset, paging.offset + paging.limit)
    }
    const q = new URLSearchParams(paging)
    for (const [key, value] of Object.entries({ state, from, to, reference, requestId })) if (value) q.set(key, value)
    const data = await liveRequest(`/billing/wallets/${encodeURIComponent(teamId)}/${kind}?${q}`, { scope: 'finance', headers: columnHeaders })
    if (numbered && (!Array.isArray(data?.items) || !Number.isSafeInteger(data.total) ||
        data.page !== paging.page || data.size !== paging.size)) {
      throw new Error(tr('无法核实钱包分页结果，请检查服务版本后重试。'))
    }
    return data
  }
  return {
    // [EXISTING] Admin Wallets
    async getTeamWallet(teamId) {
      if (demoBuild && adminSession.mode === 'demo') return adminSession.demo.teams.find(t => t.id === teamId)?.wallet || null
      return liveRequest(`/billing/wallets/${encodeURIComponent(teamId)}`, { scope: 'finance' })
    },
    async getPostpaidSummary(teamId) {
      if (demoBuild && adminSession.mode === 'demo') return adminSession.demo.teams.find(t => t.id === teamId)?.wallet?.postpaid || []
      return liveRequest(`/billing/wallets/${encodeURIComponent(teamId)}/postpaid`, { scope: 'finance' })
    },
    async configureWallet(teamId, billingMode, currency, opts = {}) {
      const body = typeof billingMode === 'object'
        ? { ...billingMode }
        : {
            billingMode,
            currency: billingMode === 'PREPAID' ? (currency || null) : (opts.creditCurrency || currency || null),
            ...(opts.prepaidReserveMode ? { prepaidReserveMode: opts.prepaidReserveMode } : {}),
            ...(opts.creditLimit !== undefined ? { creditLimit: opts.creditLimit } : {}),
            ...(opts.creditCurrency !== undefined ? { creditCurrency: opts.creditCurrency } : {}),
          }
      if (demoBuild && adminSession.mode === 'demo') {
        const t = adminSession.demo.teams.find(x => x.id === teamId)
        if (t) {
          t.billingMode = body.billingMode || t.billingMode
          t.wallet.billingMode = t.billingMode
          if (body.prepaidReserveMode) t.wallet.prepaidReserveMode = body.prepaidReserveMode
          if (t.billingMode === 'POSTPAID') {
            t.wallet.creditLimit ??= '-1'
            if (body.creditLimit != null) demo.demoCreditChange(adminSession, t, body)
            t.wallet.creditUsed = t.wallet.postpaid?.find(r => r.currency === t.wallet.creditCurrency)?.outstanding ?? '0'
          }
          if (t.billingMode === 'PREPAID') {
            t.wallet.currency = body.currency || t.wallet.currency || 'CNY'
            t.wallet.balance = t.wallet.balance ?? '0'
            t.wallet.reserved = t.wallet.reserved ?? '0'
            t.wallet.available = t.wallet.available ?? '0'
          }
        }
        return
      }
      await liveRequest(`/billing/wallets/${encodeURIComponent(teamId)}`, {
        scope: 'finance',
        method: 'PUT',
        body,
      })
    },
    async fundWallet(teamId, reference, payload) {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoWalletEntry(adminSession.demo, teamId, 'funding', reference, payload)
      await liveRequest(`/billing/wallets/${encodeURIComponent(teamId)}/entries/${encodeURIComponent(reference)}`, { scope: 'finance', method: 'PUT', body: payload })
    },
    async recordPostpaidReceipt(teamId, reference, payload) {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoWalletEntry(adminSession.demo, teamId, 'receipt', reference, payload)
      await liveRequest(`/billing/wallets/${encodeURIComponent(teamId)}/receipts/${encodeURIComponent(reference)}`, { scope: 'finance', method: 'PUT', body: payload })
    },
    listAdminWalletEntries: (teamId, options) => walletHistory(teamId, 'entries', options),
    listAdminWalletReservations: (teamId, options) => walletHistory(teamId, 'reservations', options),
    async releaseWalletHold(teamId, requestId, reason) {
      if (demoBuild && adminSession.mode === 'demo') {
        const data = adminSession.demo
        const wallet = data.teams.find(t => t.id === teamId)?.wallet
        const hold = wallet?.reservations?.find(r => r.requestId === requestId)
        if (hold?.state !== 'held') throw new Error(tr('冻结记录已变化，请重新核对。'))
        hold.state = 'released'
        hold.reason = reason
        wallet.reserved = addDecimalStrings(wallet.reserved, '-' + hold.amount)
        wallet.available = addDecimalStrings(wallet.available, hold.amount)
        data.alerts.frozenTeams = data.alerts.frozenTeams.filter(f => f.teamId !== teamId || f.oldestRequestId !== requestId)
        const bill = data.billingDetails?.[requestId]
        if (bill) bill.hold_state = 'released'
        return
      }
      await liveRequest(`/billing/wallets/${encodeURIComponent(teamId)}/reservations/${encodeURIComponent(requestId)}/release`, { scope: 'finance', method: 'PUT', body: { reason } })
    },

    // [EXISTING] Pricing
    async pricingPreview(input = {}) {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoPricingPreview(adminSession.demo, input)
      const params = new URLSearchParams()
      for (const [name, value] of Object.entries(input)) {
        if (value != null && value !== '') params.set(name, value)
      }
      return liveRequest(`/pricing/preview?${params}`, { scope: 'pricing' })
    },
    async getEndpointCosts(at, id) {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoEndpointCosts(adminSession.demo, at, id, !!id && !at && hasPerm('pricing'))
      const query = new URLSearchParams()
      if (at) query.set('at', at)
      if (id) query.set('id', id)
      return liveRequest(`/pricing/endpoint-costs${query.size ? '?' + query : ''}`, { scope: 'pricing' })
    },
    async listPricingHistory(resource, id = '') {
      if (demoBuild && adminSession.mode === 'demo') return demoPricingHistory(adminSession.demo, resource, id)
      const q = id ? `?id=${encodeURIComponent(id)}` : ''
      return liveRequest(`/pricing/${resource}${q}`, { scope: 'pricing', headers: columnHeaders })
    },
    async getPricingPage(resource, id, page, size) {
      if (demoBuild && adminSession.mode === 'demo') {
        const all = adminSession.demo.pricing[resource] || []
        return demoListPage(id ? all.filter(row => row[pricingKeys[resource]] === id) : all, page, size)
      }
      const query = new URLSearchParams({ page: String(page), size: String(size) })
      if (id) query.set('id', id)
      return liveRequest(`/pricing/${resource}?${query}`, { scope: 'pricing' })
    },
    async publishPricing(resource, params, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        if (params.createOnly || resource === 'diagnostics') checkDemoPricing(adminSession.demo, resource, params, payload, demo)
        const effectiveAt = payload.effectiveAt || new Date().toISOString()
        const versionId = uuid()
        const version = { version_id: versionId, effective_at: effectiveAt }
        const list = adminSession.demo.pricing[resource] ??= []
        if (resource === 'groups') list.unshift({ ...version, group_id: params.id, discount: String(payload.discount) })
        else if (resource === 'teams') list.unshift({ ...version, team_id: params.id, group_id: payload.groupId, tags: payload.tags || [] })
        else if (resource === 'cards') list.unshift({ ...version, card_id: params.id, currency: payload.currency,
          cache_hit: payload.rates.cacheHit, cache_miss: payload.rates.cacheMiss, cache_write: payload.rates.cacheWrite,
          cache_write_1h: payload.rates.cacheWrite1h, output: payload.rates.output,
          multiplier: String(payload.multiplier), native_rates: payload.rates.native || {} })
        else if (resource === 'endpoints') list.unshift({ ...version, endpoint_id: params.id, purpose: params.purpose, mode: payload.mode, card_id: payload.cardId, currency: payload.currency, multiplier: String(payload.multiplier) })
        else if (resource === 'models') list.unshift({ ...version, public_model: params.id, guest_mode: payload.guestMode, guest_card_id: payload.guestCardId, undelivered_policy: payload.undeliveredPolicy, rules: payload.rules || [] })
        else if (resource === 'diagnostics') list.unshift({ ...version, public_model: params.id, team_id: payload.teamId, card_id: payload.cardId })
        return { versionId, effectiveAt }
      }
      const q = new URLSearchParams(params).toString()
      return liveRequest(`/pricing/${resource}?${q}`, { scope: 'pricing', method: 'POST', body: payload })
    },
    async listPrepaidMediaLimits() {
      if (demoBuild && adminSession.mode === 'demo') return JSON.parse(JSON.stringify(adminSession.demo.prepaidMediaLimits || []))
      return liveRequest('/pricing/prepaid-media', { scope: 'pricing' })
    },
    async savePrepaidMediaLimit(id, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo.prepaidMediaLimits
        const idx = list.findIndex(x => x.id === id)
        const rec = { id, ...payload }
        if (idx >= 0) list.splice(idx, 1, rec)
        else list.unshift(rec)
        return rec
      }
      return liveRequest(`/pricing/prepaid-media/${encodeURIComponent(id)}`, { scope: 'pricing', method: 'PUT', body: payload })
    },
    async deletePrepaidMediaLimit(id) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.prepaidMediaLimits = (adminSession.demo.prepaidMediaLimits || []).filter(x => x.id !== id)
        return
      }
      return liveRequest(`/pricing/prepaid-media/${encodeURIComponent(id)}`, { scope: 'pricing', method: 'DELETE' })
    },

    // [EXISTING] Billing Alerts, Pending, Detail, Recheck, Adjust, Reconcile, Native Usage, Batches, Tasks
    async getBillingAlerts() {
      if (demoBuild && adminSession.mode === 'demo') return JSON.parse(JSON.stringify(adminSession.demo.alerts))
      return liveRequest('/billing/alerts', { scope: 'finance' })
    },
    async listPendingBilling() {
      if (demoBuild && adminSession.mode === 'demo') return [...adminSession.demo.pendingBilling]
      return liveRequest('/billing/pending?limit=100', { scope: 'finance' })
    },
    async getBillingOpsPage(resource, page, size, status = '', { from, to } = {}) {
      if (!['pending', 'tasks'].includes(resource)) throw new Error(tr('未知账务列表'))
      if (demoBuild && adminSession.mode === 'demo') {
        const rows = resource === 'pending' ? adminSession.demo.pendingBilling
          : adminSession.demo.tasks.filter(t => !status || t.task_status === status)
        return demoListPage(rows, page, size)
      }
      const query = new URLSearchParams({ page: String(page), size: String(size) })
      if (status) query.set('status', status)
      if (from) query.set('from', from)
      if (to) query.set('to', to)
      return liveRequest(`/billing/${resource}?${query}`, { scope: resource === 'tasks' ? taskReadScope() : 'finance' })
    },
    async listBillingRequests({ teamId, memberId, from, to, status, pendingOnly = false, publicModel, protocol, endpointId, credentialKind, lossEndpoint, lossCurrency, page = 1, size = 50 } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        return demo.demoBillingRequests(adminSession.demo, { teamId, memberId, from, to, status, pendingOnly, publicModel, protocol, endpointId, credentialKind, lossEndpoint, lossCurrency, page, size })
      }
      const query = new URLSearchParams({ page: String(page), size: String(size) })
      if (pendingOnly) query.set('pendingOnly', 'true')
      const filters = { teamId, memberId, from, to, status, publicModel, protocol, endpointId, credentialKind, lossEndpoint, lossCurrency }
      for (const [name, value] of Object.entries(filters)) if (value) query.set(name, value)
      return liveRequest(`/billing/requests?${query}`, { scope: 'finance' })
    },
    async listNativeUsage({ requestId, endpointId, from, to, page = 1, size = 50 } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        const rows = (adminSession.demo.nativeUsage || []).filter(r =>
          (!requestId || r.requestId === requestId) &&
          (!endpointId || r.endpointId === endpointId))
        return { total: rows.length, page, size, items: rows.slice((page - 1) * size, page * size) }
      }
      // Control returns a list, not a counted page. One extra row determines whether Next is available.
      const offset = (page - 1) * size
      const q = new URLSearchParams({ limit: String(size + 1), offset: String(offset) })
      for (const [k, v] of Object.entries({ requestId, endpointId, from, to })) if (v) q.set(k, v)
      const raw = await liveRequest(`/billing/native-usage?${q}`, { scope: 'finance' })
      const list = Array.isArray(raw) ? raw : (Array.isArray(raw?.items) ? raw.items : [])
      const items = list.slice(0, size).map(row => {
        const payload = row?.payload || {}
        const usage = payload?.usage && typeof payload.usage === 'object' ? payload.usage : null
        const usageSummary = formatNativeUsageSummary(usage)
        return {
          requestId: row.requestId || row.request_id || '',
          attemptId: row.attemptId || row.attempt_id || '',
          billingId: row.billingId || row.billing_id || '',
          endpointId: row.endpointId || row.endpoint_id || '',
          publicModel: row.publicModel || payload.publicModel || '',
          eventKind: row.eventKind || row.event_kind || '',
          status: row.status || row.sale_status || '',
          unit: row.unit || row.metric || row.key || payload.api || row.event_kind || '—',
          quantity: row.quantity ?? row.value ?? payload.resultCount ?? (usageSummary || '—'),
          usageSummary,
          saleAmount: row.saleAmount ?? row.sale_amount ?? null,
          saleCurrency: row.saleCurrency || row.sale_currency || 'CNY',
          recordedAt: row.recordedAt || row.observedAt || row.observed_at || row.eventTime || row.createdAt || '',
        }
      })
      return {
        total: raw?.total ?? (list.length <= size && (items.length || !offset) ? offset + items.length : null),
        hasMore: raw?.total != null ? offset + size < raw.total : list.length > size,
        page,
        size,
        items,
      }
    },
    async getBatchDetail(batchId) {
      if (demoBuild && adminSession.mode === 'demo') {
        return adminSession.demo.batches?.[batchId] || { id: batchId, status: 'not_found' }
      }
      return liveRequest(`/billing/batches/${encodeURIComponent(batchId)}`, { scope: 'finance' })
    },
    async recheckBatch(batchId) {
      if (demoBuild && adminSession.mode === 'demo') return { ok: true }
      return liveRequest(`/billing/batches/${encodeURIComponent(batchId)}/recheck`, { scope: 'finance', method: 'POST' })
    },
    async getSupplierStatement(endpointId, reference) {
      if (demoBuild && adminSession.mode === 'demo') {
        const row = adminSession.demo.supplierStatements.find(s => s.endpointId === endpointId && s.reference === reference)
        return row ? { statement: row, reference, receivedAt: row.updatedAt } : null
      }
      const q = new URLSearchParams({ endpointId, reference })
      return liveRequest(`/billing/supplier-statements?${q}`, { scope: 'finance' })
    },
    async saveSupplierStatement(statement, reference) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.supplierStatements.unshift({ ...statement, reference, updatedAt: new Date().toISOString() })
        return { saved: true }
      }
      const q = new URLSearchParams({ reference })
      return liveRequest(`/billing/supplier-statements?${q}`, { scope: 'finance', method: 'PUT', body: statement })
    },
    async getBillingRequest(requestId) {
      if (demoBuild && adminSession.mode === 'demo') {
        const row = demoColumns(adminSession.demo.billingDetails?.[requestId] || { request_id: requestId })
        return { ...row, attempts: (row.attempts || []).map(demoColumns), adjustments: (row.adjustments || []).map(demoColumns) }
      }
      return liveRequest(`/billing/requests/${encodeURIComponent(requestId)}`, { headers: columnHeaders })
    },
    async recheckBilling(requestId) {
      if (demoBuild && adminSession.mode === 'demo') return
      await liveRequest(`/billing/requests/${encodeURIComponent(requestId)}/recheck`, { scope: 'finance', method: 'POST' })
    },
    async adjustBilling(requestId, adjustmentId, payload) {
      if (demoBuild && adminSession.mode === 'demo') return
      await liveRequest(`/billing/requests/${encodeURIComponent(requestId)}/adjustments/${encodeURIComponent(adjustmentId)}`, { scope: 'finance', method: 'PUT', body: payload })
    },
    async reconcileSupplier(statement) {
      if (demoBuild && adminSession.mode === 'demo') {
        return {
          status: 'matched',
          endpointId: statement.endpointId,
          confirmedAttempts: 1240,
          pendingAttempts: 0,
          difference: { cacheHitTokens: 0, cacheMissTokens: 0, cacheWriteTokens: 0, cacheWrite1hTokens: 0, outputTokens: 0, amount: '0.00' },
          nativeComparison: statement.nativeUsage && Object.keys(statement.nativeUsage).length
            ? Object.fromEntries(Object.entries(statement.nativeUsage).map(([k, v]) => [k, { reported: v, observed: v, delta: '0' }]))
            : {},
        }
      }
      const result = await liveRequest('/billing/reconciliation', { scope: 'finance', method: 'POST', body: statement })
      return { ...result, difference: { ...result.tokenDelta, amount: result.amountDelta } }
    },
    async listBillingTasks(filter = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        return adminSession.demo.tasks.filter(t => (!filter.status || t.task_status === filter.status) && (!filter.team || t.team_id === filter.team))
      }
      const q = new URLSearchParams()
      if (filter.team) q.set('team', filter.team)
      if (filter.status) q.set('status', filter.status)
      if (filter.from) q.set('from', filter.from)
      if (filter.to) q.set('to', filter.to)
      q.set('limit', '50')
      return liveRequest(`/billing/tasks?${q.toString()}`, { scope: taskReadScope(), headers: columnHeaders })
    },
    async getTaskAttempts(requestId) {
      if (demoBuild && adminSession.mode === 'demo') {
        return [
          { retry_number: 0, attempt_id: 'att_01', started_at: new Date(Date.now() - 14 * 60_000).toISOString(), provider_status: 429, outcome: 'retry_pending', provider_message: 'Rate limit exceeded' },
        ]
      }
      return liveRequest(`/billing/tasks/${encodeURIComponent(requestId)}/attempts`, { scope: taskReadScope(), headers: columnHeaders })
    },
    async releaseTaskConcurrency(requestId, reason) {
      const auditReason = String(reason || '').trim()
      if (!requestId || !auditReason) throw new Error(tr('请填写核查结论与操作原因（将写入审计日志）'))
      if (demoBuild && adminSession.mode === 'demo') {
        const task = adminSession.demo.tasks.find(t => t.submission_request_id === requestId)
        if (!task) throw new Error(tr('任务已变化，请重新查询。'))
        task.concurrency_held = false
        task.concurrency_released = true
        task.concurrency_releasable = false
        return
      }
      await liveRequest(`/billing/tasks/${encodeURIComponent(requestId)}/release-concurrency`, {
        scope: 'operations',
        method: 'POST',
        body: { reason: auditReason },
      })
    },

    async listRedemptions({ page = 1, size = 50, status = 'all', q = '' } = {}) {
      if (demoBuild && adminSession.mode === 'demo') return { supported: true, items: JSON.parse(JSON.stringify(adminSession.demo.redemptions || [])) }
      const params = new URLSearchParams({ page: String(page), size: String(size), status, q })
      return { supported: true, ...await liveRequest(`/redemptions?${params}`, { scope: 'finance' }) }
    },
    async generateRedemptions({ prefix = 'LGW', label = tr('运营发卡'), amount = '100', currency = 'CNY', count = 5, expireDays = 30 }) {
      const amountStr = String(amount ?? '').trim()
      if (demoBuild && adminSession.mode === 'demo') {
        const created = []
        const now = Date.now()
        const expiresAt = expireDays ? new Date(now + Number(expireDays) * 86400_000).toISOString() : null
        for (let i = 0; i < Math.min(50, Math.max(1, Number(count))); i++) {
          const rand = Math.random().toString(36).slice(2, 8).toUpperCase()
          const rec = {
            code: `${String(prefix || 'LGW').toUpperCase()}-${rand}`,
            label: label || tr('运营发卡'),
            amount: amountStr,
            currency: currency || 'CNY',
            status: 'unused',
            expiresAt,
            redeemedTeam: null,
            redeemedAt: null,
            createdAt: new Date().toISOString(),
          }
          adminSession.demo.redemptions.unshift(rec)
          created.push(rec)
        }
        return { supported: true, items: created }
      }
      const items = await liveRequest('/redemptions/batch', {
        scope: 'finance',
        method: 'POST',
        body: { prefix, label, amount: amountStr, currency: currency || 'CNY', count: Number(count), expireDays: Number(expireDays) },
      })
      return { supported: true, items }
    },
    async revokeRedemption(code) {
      if (demoBuild && adminSession.mode === 'demo') {
        const target = adminSession.demo.redemptions.find(r => r.code === code)
        if (target && target.status === 'unused') target.status = 'revoked'
        return { supported: true }
      }
      await liveRequest(`/redemptions/${encodeURIComponent(code)}/revoke`, { scope: 'finance', method: 'POST' })
      return { supported: true }
    },

    // B2C Commerce: Payment Channels, Recharge Offers, Recharge Orders, Manual Complete, Referrals (finance)
    async listRechargeChannels() {
      if (demoBuild && adminSession.mode === 'demo') {
        return demo.demoChannelReadiness(adminSession.demo)
      }
      return liveRequest('/billing/recharge/channels', { scope: 'finance' })
    },
    async saveRechargeChannel(channel, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo.rechargeChannels || (adminSession.demo.rechargeChannels = [])
        let target = list.find(c => c.channel === channel)
        if (!target) {
          target = { channel, version: 0, enabled: false, publicBaseUrl: '', testMode: false, allowedRedirectOrigins: [], gatewayUrl: '', pid: '', payTypes: [], currencies: [], credentials: {} }
          list.push(target)
        }
        const nextCreds = { ...(target.credentials || {}) }
        for (const cleared of payload.clearCredentials || []) delete nextCreds[cleared]
        for (const field of ['merchantKey', 'secretKey', 'webhookSecret', 'apiKey']) {
          if (payload[field]) {
            nextCreds[field] = { configured: true, mask: maskManagedCredential(payload[field]), version: 'v1' }
          }
        }
        Object.assign(target, {
          version: (target.version || 0) + 1,
          enabled: payload.enabled ?? target.enabled,
          publicBaseUrl: payload.publicBaseUrl ?? target.publicBaseUrl,
          allowedRedirectOrigins: payload.allowedRedirectOrigins ?? target.allowedRedirectOrigins,
          currencies: payload.currencies ?? target.currencies,
          credentials: nextCreds,
        })
        if (channel === 'epay') {
          target.gatewayUrl = payload.gatewayUrl ?? target.gatewayUrl
          target.pid = payload.pid ?? target.pid
          target.payTypes = payload.payTypes ?? target.payTypes
        } else if (channel === 'creem') {
          target.testMode = payload.testMode ?? target.testMode
        }
        return JSON.parse(JSON.stringify(target))
      }
      return liveRequest(`/billing/recharge/channels/${encodeURIComponent(channel)}`, {
        scope: 'finance', method: 'PUT', body: payload,
      })
    },
    async listRechargeOffers() {
      if (demoBuild && adminSession.mode === 'demo') {
        return JSON.parse(JSON.stringify((adminSession.demo.rechargeOffers || []).slice().sort((a, b) => (a.sortOrder ?? 0) - (b.sortOrder ?? 0))))
      }
      return liveRequest('/billing/recharge/offers', { scope: 'finance' })
    },
    async createRechargeOffer(payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const rec = { id: uuid(), ...payload, creemProductId: payload.creemProductId || '' }
        adminSession.demo.rechargeOffers.push(rec)
        return JSON.parse(JSON.stringify(rec))
      }
      return liveRequest('/billing/recharge/offers', { scope: 'finance', method: 'POST', body: payload })
    },
    async updateRechargeOffer(id, payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        const target = (adminSession.demo.rechargeOffers || []).find(o => o.id === id)
        if (!target) throw Object.assign(new Error(tr('充值档位不存在')), { status: 404 })
        Object.assign(target, payload)
        if (payload.creemProductId !== undefined && payload.creemProductId !== null) {
          target.creemProductId = payload.creemProductId
        }
        return JSON.parse(JSON.stringify(target))
      }
      return liveRequest(`/billing/recharge/offers/${encodeURIComponent(id)}`, { scope: 'finance', method: 'PUT', body: payload })
    },
    async firstPaidUsage(publicModel) {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoFirstPaidUsage(adminSession.demo, publicModel)
      const query = new URLSearchParams({ publicModel })
      return liveRequest(`/billing/recharge/first-paid-usage?${query}`, { scope: 'finance' })
    },
    async retailIssues({ issue, from, to, page, size }) {
      if (demoBuild && adminSession.mode === 'demo') return demo.demoRetailIssues(adminSession.demo, { issue, from, to, page, size })
      const query = new URLSearchParams({ issue, from, to, page: String(page), size: String(size) })
      return liveRequest(`/billing/recharge/issues?${query}`, { scope: 'finance' })
    },
    async listRechargeOrders({ teamId = '', status = '', channel = '', from, to, page = 1, size = 20 } = {}) {
      const p = Math.max(1, Number(page) || 1)
      const s = Math.max(1, Math.min(200, Number(size) || 20))
      if ((p - 1) * s > 10000) {
        throw Object.assign(new Error(tr('翻页超过 10,000 条上限，请缩小筛选范围。')), { status: 400 })
      }
      if (demoBuild && adminSession.mode === 'demo') {
        let rows = [...(adminSession.demo.rechargeOrders || [])]
        if (from && to) rows = rows.filter(r => Date.parse(r.createTime) >= Date.parse(from) && Date.parse(r.createTime) < Date.parse(to))
        if (teamId) rows = rows.filter(r => r.teamId === teamId)
        if (status) rows = rows.filter(r => r.status === status)
        if (channel) rows = rows.filter(r => r.channel === channel)
        return {
          items: JSON.parse(JSON.stringify(rows.slice((p - 1) * s, p * s))),
          total: rows.length,
          page: p,
          size: s,
        }
      }
      const q = new URLSearchParams({ page: String(p), size: String(s) })
      if (teamId) q.set('teamId', teamId)
      if (status) q.set('status', status)
      if (channel) q.set('channel', channel)
      if (from && to) { q.set('from', from); q.set('to', to) }
      return liveRequest(`/billing/recharge/orders?${q}`, { scope: 'finance' })
    },
    async getRechargeOrder(id) {
      if (demoBuild && adminSession.mode === 'demo') {
        const found = (adminSession.demo.rechargeOrders || []).find(r => r.orderId === id)
        if (!found) throw Object.assign(new Error(tr('充值订单不存在')), { status: 404 })
        return JSON.parse(JSON.stringify(found))
      }
      return liveRequest(`/billing/recharge/orders/${encodeURIComponent(id)}`, { scope: 'finance' })
    },
    async completeRechargeOrder(id, { providerTradeNo, note }) {
      if (demoBuild && adminSession.mode === 'demo') {
        const list = adminSession.demo.rechargeOrders || []
        const target = list.find(r => r.orderId === id)
        if (!target) throw Object.assign(new Error(tr('充值订单不存在')), { status: 404 })
        const trade = String(providerTradeNo || '').trim()
        if (target.channel === 'creem' && (!trade.startsWith('ord_') || trade.length <= 4)) {
          throw Object.assign(new Error(tr('Creem 补单请填写已核实的订单流水 ord_… 。')), { status: 400 })
        }
        if (list.some(r => r.orderId !== id && r.providerTradeNo && r.providerTradeNo === trade)) {
          throw Object.assign(new Error(tr('该第三方流水号已用于其他充值订单。')), { status: 409 })
        }
        if (target.status === 'paid' && target.providerTradeNo && target.providerTradeNo !== trade) {
          throw Object.assign(new Error(tr('订单已使用另一笔第三方流水入账。')), { status: 409 })
        }
        if (target.status !== 'paid') target.manuallyCompleted = true
        target.status = 'paid'
        target.providerTradeNo = trade
        target.paidAt = target.paidAt || new Date().toISOString()
        return JSON.parse(JSON.stringify(target))
      }
      return liveRequest(`/billing/recharge/orders/${encodeURIComponent(id)}/complete`, {
        scope: 'finance', method: 'POST', body: { providerTradeNo, note },
      })
    },
    async getReferralPolicy() {
      if (demoBuild && adminSession.mode === 'demo') {
        return JSON.parse(JSON.stringify(adminSession.demo.referralPolicy || { enabled: false, mode: 'first_recharge', rate: '0', perOrderCap: '-1', lifetimeCap: '-1' }))
      }
      return liveRequest('/billing/referrals/policy', { scope: 'finance' })
    },
    async saveReferralPolicy(payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.referralPolicy = { ...(adminSession.demo.referralPolicy || {}), ...payload }
        return JSON.parse(JSON.stringify(adminSession.demo.referralPolicy))
      }
      return liveRequest('/billing/referrals/policy', { scope: 'finance', method: 'PUT', body: payload })
    },
    async listReferralRecords({ inviterId = '', page = 1, size = 20 } = {}) {
      const p = Math.max(1, Number(page) || 1)
      const s = Math.max(1, Math.min(200, Number(size) || 20))
      if ((p - 1) * s > 10000) {
        throw Object.assign(new Error(tr('翻页超过 10,000 条上限，请缩小查询范围。')), { status: 400 })
      }
      if (demoBuild && adminSession.mode === 'demo') {
        let rows = [...(adminSession.demo.referralRecords || [])]
        if (inviterId) rows = rows.filter(r => r.inviterId === inviterId)
        return {
          items: JSON.parse(JSON.stringify(rows.slice((p - 1) * s, p * s))),
          total: rows.length,
          page: p,
          size: s,
        }
      }
      const q = new URLSearchParams({ page: String(p), size: String(s) })
      if (inviterId) q.set('inviterId', inviterId)
      return liveRequest(`/billing/referrals/records?${q}`, { scope: 'finance' })
    },

    // Native Financial CSV Downloads (finance)
    async exportBillingRequests({ from, to, teamId = '', status = '' } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        const rows = Object.values(adminSession.demo.billingDetails || {}).filter(r =>
          (!teamId || teamId === r.team_id) && (!status || status === r.sale_status) && (!from || r.accepted_at >= from) && (!to || r.accepted_at < to),
        )
        const lines = ['\uFEFFrequest_id,team_id,public_model,event_time,sale_status,sale_currency,sale_amount,sale_adjustment']
        for (const r of rows) {
          lines.push([r.request_id, r.team_id, r.public_model, r.accepted_at, r.sale_status, r.sale_currency || 'CNY', r.sale_amount ?? '0', '0'].join(','))
        }
        return {
          blob: new Blob([lines.join('\r\n') + '\r\n'], { type: 'text/csv; charset=utf-8' }),
          contentType: 'text/csv; charset=utf-8',
          filename: 'billing-requests.csv',
          requestId: 'demo-export',
        }
      }
      const q = new URLSearchParams()
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      if (teamId) q.set('teamId', teamId)
      if (status) q.set('status', status)
      return liveDownload(`/billing/requests/export?${q}`, { scope: 'finance' })
    },
    async exportRechargeOrders({ from, to, teamId = '', channel = '', status = '' } = {}) {
      if (demoBuild && adminSession.mode === 'demo') {
        const rows = (adminSession.demo.rechargeOrders || []).filter(r =>
          (!teamId || r.teamId === teamId) && (!channel || r.channel === channel) && (!status || r.status === status) && (!from || r.createTime >= from) && (!to || r.createTime < to),
        )
        const lines = ['\uFEFForder_id,team_id,payer_id,offer_id,channel,currency,amount,bonus_amount,status,provider_trade_no,create_time,expires_at,paid_at']
        for (const r of rows) {
          lines.push([r.orderId, r.teamId, r.payerId, r.offerId, r.channel, r.currency, r.amount, r.bonusAmount, r.status, r.providerTradeNo || '', r.createTime, r.expiresAt || '', r.paidAt || ''].join(','))
        }
        return {
          blob: new Blob([lines.join('\r\n') + '\r\n'], { type: 'text/csv; charset=utf-8' }),
          contentType: 'text/csv; charset=utf-8',
          filename: 'recharge-orders.csv',
          requestId: 'demo-export',
        }
      }
      const q = new URLSearchParams()
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      if (teamId) q.set('teamId', teamId)
      if (channel) q.set('channel', channel)
      if (status) q.set('status', status)
      return liveDownload(`/billing/recharge/orders/export?${q}`, { scope: 'finance' })
    },

    // Daily Check-in Bonus Policy (finance)
    async getCheckinPolicy() {
      if (demoBuild && adminSession.mode === 'demo') {
        return JSON.parse(JSON.stringify(adminSession.demo.checkinPolicy || { enabled: false, currency: 'CNY', minAmount: '1.00', maxAmount: '1.00' }))
      }
      return liveRequest('/billing/checkin/policy', { scope: 'finance' })
    },
    async saveCheckinPolicy(payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        adminSession.demo.checkinPolicy = { ...(adminSession.demo.checkinPolicy || {}), ...payload }
        return JSON.parse(JSON.stringify(adminSession.demo.checkinPolicy))
      }
      return liveRequest('/billing/checkin/policy', { scope: 'finance', method: 'PUT', body: payload })
    },

    // Upstream Pricing Sync Preview & Atomic Apply (pricing)
    async previewPriceSync(payload) {
      if (demoBuild && adminSession.mode === 'demo') {
        return previewDemoPriceSync(adminSession.demo, payload)
      }
      return liveRequest('/pricing/sync/preview', { scope: 'pricing', method: 'POST', body: payload })
    },
    async applyPriceSync(items) {
      if (demoBuild && adminSession.mode === 'demo') {
        const versions = {}
        for (const item of items || []) {
          const versionId = uuid()
          const effectiveAt = item.effectiveAt || new Date().toISOString()
          const existing = (adminSession.demo.pricing?.cards || []).find(c => c.card_id === item.cardId)
          adminSession.demo.pricing.cards.unshift({
            card_id: item.cardId,
            version_id: versionId,
            currency: item.currency,
            multiplier: item.multiplier || existing?.multiplier || '1',
            cache_hit: item.cacheHit ?? existing?.cache_hit ?? null,
            cache_miss: item.cacheMiss ?? existing?.cache_miss ?? null,
            cache_write: item.cacheWrite ?? existing?.cache_write ?? null,
            cache_write_1h: item.cacheWrite1h ?? existing?.cache_write_1h ?? null,
            output: item.output ?? existing?.output ?? null,
            native_rates: existing?.native_rates || {},
            effective_at: effectiveAt,
          })
          versions[item.cardId] = { versionId, effectiveAt }
        }
        return { versions }
      }
      return liveRequest('/pricing/sync/apply', { scope: 'pricing', method: 'POST', body: { items } })
    },
  }
}
