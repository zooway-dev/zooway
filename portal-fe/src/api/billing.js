import { tr } from '../i18n/index.js'
import { computeOfferBonusPreview, addDecimalStrings } from '../utils/format.js'
import { demoBuild, filterByWindow } from './http.js'

export function createBillingApi({ session, liveFetch, liveDownload }) {
  return {
    // [EXISTING] GET /account/teams/{team}/wallet
    async getWallet(teamId, signal) {
      if (demoBuild && session.mode === 'demo') return session.demo.wallets[teamId] || null
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/wallet`, { signal })
    },

    async getPostpaidSummary(teamId) {
      if (demoBuild && session.mode === 'demo') return session.demo.wallets[teamId]?.postpaid || []
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/wallet/postpaid`)
    },

    // [EXISTING] GET /account/teams/{team}/wallet/entries
    async getWalletEntries(teamId, { from, to, limit = 50, offset = 0 } = {}) {
      if (demoBuild && session.mode === 'demo') {
        return filterByWindow(session.demo.wallets[teamId]?.entries || [], from, to, e => e.createdAt)
      }
      const q = new URLSearchParams({ limit: String(limit), offset: String(offset) })
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/wallet/entries?${q.toString()}`)
    },

    // [EXISTING] GET /account/teams/{team}/wallet/reservations
    async getWalletReservations(teamId, { state = '', from, to, limit = 50, offset = 0 } = {}) {
      if (demoBuild && session.mode === 'demo') {
        let list = session.demo.wallets[teamId]?.reservations || []
        if (state) list = list.filter(r => r.state === state)
        if (state !== 'held' && state !== 'review') list = filterByWindow(list, from, to, r => r.createdAt)
        return list
      }
      const q = new URLSearchParams({ limit: String(limit), offset: String(offset) })
      if (state) q.set('state', state)
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/wallet/reservations?${q.toString()}`)
    },

    // [EXISTING] GET /account/teams/{team}/billing/statement
    async getBillingStatement(teamId, fromIso, toIso) {
      if (demoBuild && session.mode === 'demo') {
        const st = session.demo.statements[teamId]
        return { from: fromIso, to: toIso, timeZone: session.timeZone, ...st }
      }
      const q = new URLSearchParams({ from: fromIso, to: toIso })
      const revision = session.authRevision
      const res = await liveFetch(`/account/teams/${encodeURIComponent(teamId)}/billing/statement?${q.toString()}`)
      if (res?.timeZone && revision === session.authRevision && teamId === session.activeTeamId) session.timeZone = res.timeZone
      return res
    },

    // [EXISTING] GET /account/teams/{team}/billing/requests
    async getBillingRequests(teamId, fromIso, toIso, limit = 50, offset = 0) {
      if (demoBuild && session.mode === 'demo') {
        return filterByWindow(session.demo.billingRequests[teamId] || [], fromIso, toIso, r => r.acceptedAt)
      }
      const q = new URLSearchParams({ from: fromIso, to: toIso, limit: String(limit), offset: String(offset) })
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/billing/requests?${q.toString()}`)
    },

    async getBillingPage(teamId, resource, { page, size, from, to, state = '' }) {
      if (!['wallet/entries', 'wallet/reservations', 'billing/requests'].includes(resource)) throw new Error(tr('未知账单资源'))
      if (demoBuild && session.mode === 'demo') {
        let items = resource === 'billing/requests'
          ? (session.demo.billingRequests[teamId] || [])
          : (session.demo.wallets[teamId]?.[resource.slice('wallet/'.length)] || [])
        if (resource === 'wallet/reservations' && state) {
          items = items.filter(r => r.state === state)
        }
        if (resource === 'billing/requests') {
          items = filterByWindow(items, from, to, r => r.acceptedAt)
        } else if (resource === 'wallet/entries' || (state !== 'held' && state !== 'review')) {
          items = filterByWindow(items, from, to, r => r.createdAt)
        }
        return { total: items.length, items: items.slice((page - 1) * size, page * size) }
      }
      const query = new URLSearchParams({ page: String(page), size: String(size) })
      if (resource === 'wallet/reservations' && state) query.set('state', state)
      const needsWindow = resource !== 'wallet/reservations' || (state !== 'held' && state !== 'review')
      if (from && (needsWindow || from)) query.set('from', from)
      if (to && (needsWindow || to)) query.set('to', to)
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/${resource}?${query}`)
    },

    getRequestBilling(teamId, requestId, signal) {
      if (demoBuild && session.mode === 'demo') {
        if (!session.user?.teams?.some(team => team.id === teamId) ||
            (session.demo.me && session.demo.me.id !== session.user.id)) return Promise.resolve({ ready: false })
        const row = session.demo.billingRequests?.[teamId]?.find(r => r.requestId === requestId)
        if (!row) return Promise.resolve({ ready: false })
        const wallet = session.demo.wallets?.[teamId]
        const sale = wallet?.entries?.find(e => e.kind === 'sale' && e.requestId === requestId)
        const hold = wallet?.reservations?.find(r => r.requestId === requestId)
        return Promise.resolve({
          ready: true, requestId, publicModel: row.publicModel, acceptedAt: row.acceptedAt,
          teamId, protocol: row.protocol, credentialKind: row.credentialKind, delivered: row.delivered,
          ...(row.credentialKind === 'personal' ? { keyId: row.keyId } : {}),
          saleStatus: row.status, saleAmount: row.amount, saleCurrency: row.currency, holdState: row.holdState,
          billingMode: row.billingMode ?? '', debitedAmount: sale?.amount?.startsWith('-') ? sale.amount.slice(1) : '-1',
          debitedCurrency: sale ? wallet.currency : '', holdAmount: hold?.amount ?? '-1',
          holdCurrency: hold ? wallet.currency : '', holdWalletBacked: !!hold,
          nativeLines: row.nativeLines, cacheWrite1hTokens: row.cacheWrite1hTokens ?? -1,
          cacheHitTokens: row.cacheHitTokens ?? -1, cacheMissTokens: row.cacheMissTokens ?? -1,
          cacheWriteTokens: row.cacheWriteTokens ?? -1, outputTokens: row.outputTokens ?? -1,
        })
      }
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/billing/requests/${encodeURIComponent(requestId)}`, { signal })
    },

    async redeemCode(teamId, rawCode) {
      const code = String(rawCode || '').trim().toUpperCase()
      if (!code) throw new Error(tr('请输入兑换码'))
      if (demoBuild && session.mode === 'demo') {
        const entry = session.demo.redemptionCodes?.[code]
        if (!entry) {
          const { welcome, vip } = session.demo.redemptionExamples
          throw new Error(tr('兑换码 {0} 不存在或已过期（演示可用：{1} / {2}）', [code, welcome, vip]))
        }
        if (entry.used) throw new Error(tr('兑换码 {0} 已被核销', [code]))
        entry.used = true
        const w = session.demo.wallets[teamId]
        if (w) {
          w.balance = (Number(w.balance || 0) + entry.amount).toFixed(4)
          w.available = (Number(w.available || 0) + entry.amount).toFixed(4)
          if (!Array.isArray(w.entries)) w.entries = []
          w.entries.unshift({
            kind: 'redemption',
            reference: code,
            requestId: null,
            amount: entry.amount.toFixed(4),
            get reason() { return tr('兑换码核销 · {0}', [entry.label]) },
            createdAt: new Date().toISOString(),
          })
        }
        return { supported: true, amount: entry.amount, currency: entry.currency, label: entry.label }
      }
      const res = await liveFetch(`/account/teams/${encodeURIComponent(teamId)}/redemptions/redeem`, {
        method: 'POST', body: JSON.stringify({ code }),
      })
      return { supported: true, ...res }
    },

    // [EXISTING] B2C Online Recharge & Referral Center
    async getRechargeOptions() {
      if (demoBuild && session.mode === 'demo') {
        // The form owns its selected IDs and amounts. Leave the demo offer labels reactive.
        return session.demo.rechargeOptions || { channels: [], offers: [] }
      }
      return liveFetch('/billing/recharge/options')
    },
    async createRechargeOrder(payload) {
      if (demoBuild && session.mode === 'demo') {
        const opts = session.demo.rechargeOptions || { channels: [], offers: [] }
        const offer = opts.offers.find(o => o.id === payload.offerId)
        const ch = opts.channels.find(c => c.channel === payload.channel)
        if (!offer || !ch) throw Object.assign(new Error(tr('充值档位或支付渠道不可用')), { status: 400 })
        const amount = offer.mode === 'fixed' ? String(offer.amount) : String(payload.amount || '').trim()
        const bonusAmount = computeOfferBonusPreview(offer, amount)
        const orderId = `demo-ord-${Date.now().toString(36)}`
        const nowIso = new Date().toISOString()
        const rec = {
          orderId,
          teamId: payload.teamId,
          payerId: session.user?.id || session.demo.me.id,
          offerId: offer.id,
          channel: payload.channel,
          creemProductId: payload.channel === 'creem' ? (offer.creemProductId || '') : '',
          creemTestMode: payload.channel === 'creem' ? !!ch.testMode : false,
          providerPaidMinor: null,
          providerTaxMinor: null,
          currency: offer.currency,
          amount,
          bonusAmount,
          status: 'pending',
          providerTradeNo: '',
          createTime: nowIso,
          expiresAt: new Date(Date.now() + 30 * 60_000).toISOString(),
          paidAt: null,
        }
        if (!Array.isArray(session.demo.rechargeOrders)) session.demo.rechargeOrders = []
        session.demo.rechargeOrders.unshift(rec)
        return {
          orderId,
          status: 'pending',
          currency: offer.currency,
          amount,
          bonusAmount,
          checkoutUrl: `https://checkout.demo.local/${payload.channel}/${orderId}`,
        }
      }
      return liveFetch('/billing/recharge/orders', {
        method: 'POST',
        body: JSON.stringify(payload),
      })
    },
    async listRechargeOrders(teamId, { status = '', channel = '', page = 1, size = 20 } = {}) {
      const p = Math.max(1, Number(page) || 1)
      const s = Math.max(1, Math.min(200, Number(size) || 20))
      if ((p - 1) * s > 10000) {
        throw Object.assign(new Error(tr('翻页超过 10,000 条上限，请增加筛选条件。')), { status: 400 })
      }
      if (demoBuild && session.mode === 'demo') {
        let rows = (session.demo.rechargeOrders || []).filter(r => r.teamId === teamId)
        if (status) rows = rows.filter(r => r.status === status)
        if (channel) rows = rows.filter(r => r.channel === channel)
        return {
          items: JSON.parse(JSON.stringify(rows.slice((p - 1) * s, p * s))),
          total: rows.length,
          page: p,
          size: s,
        }
      }
      const q = new URLSearchParams({ teamId, page: String(p), size: String(s) })
      if (status) q.set('status', status)
      if (channel) q.set('channel', channel)
      return liveFetch(`/billing/recharge/orders?${q}`)
    },
    async getRechargeOrder(orderId) {
      if (demoBuild && session.mode === 'demo') {
        const found = (session.demo.rechargeOrders || []).find(r => r.orderId === orderId)
        if (!found) throw Object.assign(new Error(tr('充值订单不存在')), { status: 404 })
        return JSON.parse(JSON.stringify(found))
      }
      return liveFetch(`/billing/recharge/orders/${encodeURIComponent(orderId)}`)
    },
    async simulateDemoRechargePaid(orderId) {
      if (!demoBuild || session.mode !== 'demo') return null
      const target = (session.demo.rechargeOrders || []).find(r => r.orderId === orderId)
      if (!target) throw Object.assign(new Error(tr('充值订单不存在')), { status: 404 })
      if (target.status !== 'paid') {
        target.status = 'paid'
        target.paidAt = new Date().toISOString()
        target.providerTradeNo = target.channel === 'creem'
          ? `ord_demo_${orderId.slice(-6)}`
          : target.channel === 'stripe'
            ? `cs_demo_${orderId.slice(-6)}`
            : `epay_demo_${orderId.slice(-6)}`
        if (target.channel === 'creem') {
          const parts = String(target.amount || '0').split('.')
          const minor = BigInt(parts[0] || '0') * 100n + BigInt((parts[1] || '0').padEnd(2, '0').slice(0, 2))
          const tax = (minor * 7n) / 100n
          target.providerPaidMinor = (minor + tax).toString()
          target.providerTaxMinor = tax.toString()
        }
        const w = session.demo.wallets[target.teamId]
        if (w) {
          const credit = addDecimalStrings(target.amount, target.bonusAmount || '0')
          w.balance = addDecimalStrings(w.balance || '0', credit)
          w.available = addDecimalStrings(w.available || '0', credit)
          if (!Array.isArray(w.entries)) w.entries = []
          w.entries.unshift({
            kind: 'recharge',
            reference: target.orderId,
            requestId: null,
            amount: String(target.amount),
            currency: target.currency,
            get reason() { return tr('在线充值（{0}）', [target.channel]) },
            createdAt: target.paidAt,
          })
          if (target.bonusAmount && target.bonusAmount !== '0' && target.bonusAmount !== '0.00') {
            w.entries.unshift({
              kind: 'bonus',
              reference: target.orderId,
              requestId: null,
              amount: String(target.bonusAmount),
              currency: target.currency,
              get reason() { return tr('充值满赠奖励') },
              createdAt: target.paidAt,
            })
          }
        }
      }
      return JSON.parse(JSON.stringify(target))
    },
    async getReferralCenter({ page = 1, size = 50 } = {}) {
      const p = Math.max(1, Number(page) || 1)
      const s = Math.max(1, Math.min(200, Number(size) || 50))
      if (demoBuild && session.mode === 'demo') {
        const refData = session.demo.referrals || { inviteCode: 'DEMO2026', invitedCount: 0, creditedByCurrency: [], records: [] }
        const all = refData.records || []
        return {
          inviteCode: refData.inviteCode,
          invitedCount: refData.invitedCount,
          creditedByCurrency: JSON.parse(JSON.stringify(refData.creditedByCurrency || [])),
          records: {
            page: p,
            size: s,
            total: all.length,
            items: JSON.parse(JSON.stringify(all.slice((p - 1) * s, p * s))),
          },
        }
      }
      return liveFetch(`/billing/referrals?page=${p}&size=${s}`)
    },

    // [EXISTING] Daily Check-in Bonus
    async getCheckinStatus() {
      if (demoBuild && session.mode === 'demo') {
        return JSON.parse(JSON.stringify(session.demo.checkin || {
          enabled: false, currency: 'CNY', minAmount: '0', maxAmount: '0',
          today: new Date().toISOString().slice(0, 10), signedToday: false,
          walletCurrency: 'CNY', currencyMatches: true, streak: 0, records: [],
        }))
      }
      return liveFetch('/billing/checkin/status')
    },
    async claimCheckin(turnstileToken = '') {
      if (demoBuild && session.mode === 'demo') {
        const st = session.demo.checkin
        if (!st?.enabled) throw Object.assign(new Error(tr('平台当前未开启每日签到赠金。')), { status: 409 })
        if (st.signedToday) throw Object.assign(new Error(tr('今天已经领取过签到赠金。')), { status: 409 })
        if (!st.currencyMatches) throw Object.assign(new Error(tr('个人预付钱包币种与签到策略不一致。')), { status: 409 })
        const amount = st.minAmount || '1.00'
        const nextStreak = Number(st.streak || 0) + 1
        const rec = { day: st.today, currency: st.currency, amount, streak: nextStreak }
        st.signedToday = true
        st.streak = nextStreak
        st.records.unshift(rec)
        const personalTeamId = session.demo.me.teams[0]?.id
        const w = personalTeamId ? session.demo.wallets[personalTeamId] : null
        if (w) {
          w.balance = addDecimalStrings(w.balance || '0', amount)
          w.available = addDecimalStrings(w.available || '0', amount)
          w.entries.unshift({
            kind: 'checkin_bonus',
            reference: `checkin:${st.today}`,
            requestId: null,
            amount,
            currency: st.currency,
            get reason() { return tr('每日签到赠金（连续第 {0} 天）', [nextStreak]) },
            createdAt: new Date().toISOString(),
          })
        }
        return rec
      }
      const body = String(turnstileToken || '').trim() ? { turnstileToken: String(turnstileToken).trim() } : {}
      return liveFetch('/billing/checkin', {
        method: 'POST',
        body: JSON.stringify(body),
      })
    },

    // [EXISTING] Native Financial CSV Downloads (Portal)
    async exportTeamBillingRequests(teamId, { from, to } = {}) {
      if (demoBuild && session.mode === 'demo') {
        const rows = filterByWindow(session.demo.billingRequests[teamId] || [], from, to, r => r.acceptedAt)
        const lines = ['\uFEFFrequest_id,team_id,public_model,event_time,sale_status,sale_currency,sale_amount,sale_adjustment']
        for (const r of rows) {
          lines.push([r.requestId, teamId, r.publicModel, r.acceptedAt, r.status, r.currency || 'CNY', r.amount ?? '0', r.adjustment ?? '0'].join(','))
        }
        return {
          blob: new Blob([lines.join('\r\n') + '\r\n'], { type: 'text/csv; charset=utf-8' }),
          contentType: 'text/csv; charset=utf-8',
          filename: 'team-requests.csv',
          requestId: 'demo-export',
        }
      }
      const q = new URLSearchParams()
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      return liveDownload(`/account/teams/${encodeURIComponent(teamId)}/billing/requests/export?${q}`)
    },
    async exportTeamWalletEntries(teamId, { from, to } = {}) {
      if (demoBuild && session.mode === 'demo') {
        const w = session.demo.wallets[teamId] || { currency: 'CNY', entries: [] }
        const rows = filterByWindow(w.entries || [], from, to, e => e.createdAt)
        const lines = ['\uFEFFcreate_time,team_id,kind,reference,request_id,currency,amount,reason,operator_id']
        for (const e of rows) {
          lines.push([e.createdAt, teamId, e.kind, e.reference || '', e.requestId || '', e.currency || w.currency || 'CNY', e.amount ?? '0', `"${String(e.reason || '').replaceAll('"', '""')}"`, 'SYSTEM'].join(','))
        }
        return {
          blob: new Blob([lines.join('\r\n') + '\r\n'], { type: 'text/csv; charset=utf-8' }),
          contentType: 'text/csv; charset=utf-8',
          filename: 'wallet-entries.csv',
          requestId: 'demo-export',
        }
      }
      const q = new URLSearchParams()
      if (from) q.set('from', from)
      if (to) q.set('to', to)
      return liveDownload(`/account/teams/${encodeURIComponent(teamId)}/wallet/entries/export?${q}`)
    },

    // [EXISTING] Prepaid Team Low-Balance Alert (teamAdmin)
    async getLowBalanceAlert(teamId) {
      if (demoBuild && session.mode === 'demo') {
        const existing = session.demo.lowBalanceAlerts?.[teamId] || {
          teamId,
          enabled: false,
          threshold: '0',
          cooldownMinutes: 1440,
          notifyEmail: true,
          emailRecipients: [],
          webhookConfigured: false,
          webhookMask: '',
          lastNotifiedAt: null,
          lastTestAt: null,
          lastDeliveryStatus: '',
          lastDeliveryError: '',
        }
        return JSON.parse(JSON.stringify(existing))
      }
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/wallet/low-balance-alert`)
    },
    async saveLowBalanceAlert(teamId, payload) {
      if (demoBuild && session.mode === 'demo') {
        if (!session.demo.lowBalanceAlerts) session.demo.lowBalanceAlerts = {}
        const prev = session.demo.lowBalanceAlerts[teamId] || {
          teamId,
          enabled: false,
          threshold: '0',
          cooldownMinutes: 1440,
          notifyEmail: true,
          emailRecipients: [],
          webhookConfigured: false,
          webhookMask: '',
          lastNotifiedAt: null,
          lastTestAt: null,
          lastDeliveryStatus: '',
          lastDeliveryError: '',
        }
        const next = {
          ...prev,
          enabled: payload.enabled ?? prev.enabled,
          threshold: payload.threshold ?? prev.threshold,
          cooldownMinutes: payload.cooldownMinutes ?? prev.cooldownMinutes,
          notifyEmail: payload.notifyEmail ?? prev.notifyEmail,
          emailRecipients: payload.emailRecipients ?? prev.emailRecipients,
        }
        if (payload.clearWebhook) {
          next.webhookConfigured = false
          next.webhookMask = ''
        } else if (payload.webhookUrl) {
          next.webhookConfigured = true
          next.webhookMask = '****'
        }
        session.demo.lowBalanceAlerts[teamId] = next
        return JSON.parse(JSON.stringify(next))
      }
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/wallet/low-balance-alert`, {
        method: 'PUT',
        body: JSON.stringify(payload),
      })
    },
    async testLowBalanceAlert(teamId) {
      if (demoBuild && session.mode === 'demo') {
        const cur = await this.getLowBalanceAlert(teamId)
        if (!cur.notifyEmail && !cur.webhookConfigured) {
          throw Object.assign(new Error(tr('请先设置邮件或 Webhook。')), { status: 400 })
        }
        const nowIso = new Date().toISOString()
        const eventId = `evt-demo-${Date.now().toString(36)}`
        if (session.demo.lowBalanceAlerts?.[teamId]) {
          session.demo.lowBalanceAlerts[teamId].lastTestAt = nowIso
          session.demo.lowBalanceAlerts[teamId].lastDeliveryStatus = 'delivered'
          session.demo.lowBalanceAlerts[teamId].lastDeliveryError = ''
        }
        return { eventId, status: 'delivered', error: '' }
      }
      return liveFetch(`/account/teams/${encodeURIComponent(teamId)}/wallet/low-balance-alert/test`, {
        method: 'POST',
      })
    },
  }
}
