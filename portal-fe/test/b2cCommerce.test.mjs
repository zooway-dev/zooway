import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import {
  addDecimalStrings,
  buildLowBalanceAlertPayload,
  buildRechargeOrderPayload,
  buildRechargeReturnUrls,
  compareDecimalStrings,
  computeOfferBonusPreview,
  filterRechargeChannels,
  filterRechargeOffers,
  formatIdentityPreset,
  formatMinorCurrency,
  formatReferralSkipReason,
  isSafeSiteUrl,
  isSocialIdentityProvider,
  isTurnstileSceneActive,
  minorToDecimalString,
  parseInviteCodeFromUrl,
  parseNativeDownloadError,
  sanitizeSiteSettings,
  validateRechargeDecimal,
} from '../src/utils/format.js'

function storage() {
  const values = new Map()
  return { getItem: k => values.get(k) ?? null, setItem: (k, v) => values.set(k, v), removeItem: k => values.delete(k) }
}

function page(data, code = 200, message = '') {
  return Response.json({ code, data, message }, { headers: { 'X-Request-Id': 'req-portal-b2c' } })
}

test('exact decimal string comparison, addition, and custom recharge validation avoid float precision loss', () => {
  assert.equal(compareDecimalStrings('100.00', '100'), 0)
  assert.equal(compareDecimalStrings('299.99', '300.00'), -1)
  assert.equal(compareDecimalStrings('999999999999.99', '999999999999.98'), 1)
  assert.equal(addDecimalStrings('999999999999.0001', '0.9999'), '1000000000000.0000')

  assert.deepEqual(
    validateRechargeDecimal('300.00', { min: '50.00', max: '5000.00', currency: 'CNY' }),
    { ok: true, value: '300.00' },
  )
  assert.equal(validateRechargeDecimal('49.99', { min: '50.00', max: '5000.00', currency: 'CNY' }).ok, false)
  assert.equal(validateRechargeDecimal('5000.01', { min: '50.00', max: '5000.00', currency: 'CNY' }).ok, false)
  assert.equal(validateRechargeDecimal('100.005', { min: '50.00', max: '5000.00', currency: 'CNY' }).ok, false)
  assert.equal(validateRechargeDecimal('100.5', { min: '100', max: '5000', currency: 'JPY' }).ok, false)
  assert.equal(validateRechargeDecimal('500', { min: '100', max: '5000', currency: 'JPY' }).ok, true)

  const customOffer = { mode: 'custom', amount: '50.00', maxAmount: '5000.00', bonusThreshold: '300.00', bonusAmount: '30.00' }
  assert.equal(computeOfferBonusPreview(customOffer, '299.99'), '0')
  assert.equal(computeOfferBonusPreview(customOffer, '300.00'), '30.00')
})

test('recharge channel & offer filtering enforces currency match and Creem fixed + creemProductId constraint', () => {
  const channels = [
    { channel: 'epay', currencies: ['CNY'], payTypes: ['alipay', 'wxpay'], testMode: false },
    { channel: 'stripe', currencies: ['CNY', 'USD'], payTypes: [], testMode: false },
    { channel: 'creem', currencies: ['USD'], payTypes: [], testMode: true },
  ]
  const offers = [
    { id: 'f-cny', currency: 'CNY', mode: 'fixed', amount: '100.00', bonusAmount: '10.00', enabled: true, creemProductId: '' },
    { id: 'c-cny', currency: 'CNY', mode: 'custom', amount: '50.00', maxAmount: '500.00', bonusThreshold: '200.00', bonusAmount: '20.00', enabled: true, creemProductId: '' },
    { id: 'f-usd-creem', currency: 'USD', mode: 'fixed', amount: '50.00', bonusAmount: '5.00', enabled: true, creemProductId: 'prod_usd_50' },
    { id: 'f-usd-no-prod', currency: 'USD', mode: 'fixed', amount: '20.00', bonusAmount: '0', enabled: true, creemProductId: '' },
    { id: 'c-usd', currency: 'USD', mode: 'custom', amount: '10.00', maxAmount: '100.00', bonusThreshold: '50.00', bonusAmount: '5.00', enabled: true, creemProductId: 'prod_ignored' },
  ]

  assert.deepEqual(filterRechargeChannels(channels, 'CNY').map(c => c.channel), ['epay', 'stripe'])
  assert.deepEqual(filterRechargeChannels(channels, 'USD').map(c => c.channel), ['stripe', 'creem'])
  assert.deepEqual(filterRechargeOffers(offers, 'USD', 'creem').map(o => o.id), ['f-usd-creem'])
  assert.deepEqual(filterRechargeOffers(offers, 'USD', 'stripe').map(o => o.id), ['f-usd-creem', 'f-usd-no-prod', 'c-usd'])
})

test('buildRechargeOrderPayload and buildRechargeReturnUrls enforce Creem and EPay rules', () => {
  const httpsLoc = { protocol: 'https:', origin: 'https://portal.example.com', pathname: '/' }
  const creemUrls = buildRechargeReturnUrls(httpsLoc, 'creem')
  assert.equal(creemUrls.successUrl, 'https://portal.example.com/?rechargeReturn=1#/billing')
  assert.equal(creemUrls.cancelUrl, undefined)

  const epayUrls = buildRechargeReturnUrls(httpsLoc, 'epay')
  assert.equal(epayUrls.successUrl.includes('&'), false)
  assert.ok(epayUrls.cancelUrl)

  const httpLoc = { protocol: 'http:', origin: 'http://127.0.0.1:4173', pathname: '/' }
  assert.deepEqual(buildRechargeReturnUrls(httpLoc, 'stripe'), { successUrl: undefined, cancelUrl: undefined })

  const creemPayload = buildRechargeOrderPayload({
    teamId: 'team-1',
    offer: { id: 'o-1', mode: 'fixed', currency: 'USD', amount: '50.00', creemProductId: 'prod_usd_50' },
    channel: 'creem',
    payType: 'alipay',
    successUrl: 'https://portal.example.com/?rechargeReturn=1#/billing',
    cancelUrl: 'https://portal.example.com/?rechargeReturn=cancel#/billing',
  })
  assert.deepEqual(creemPayload, {
    teamId: 'team-1',
    offerId: 'o-1',
    channel: 'creem',
    successUrl: 'https://portal.example.com/?rechargeReturn=1#/billing',
  })
  assert.equal('cancelUrl' in creemPayload, false)
  assert.equal('payType' in creemPayload, false)

  const epayCustom = buildRechargeOrderPayload({
    teamId: 'team-1',
    offer: { id: 'o-2', mode: 'custom', currency: 'CNY', amount: '50.00', maxAmount: '500.00' },
    channel: 'epay',
    customAmount: '123.45',
    payType: 'wxpay',
    successUrl: 'https://portal.example.com/?rechargeReturn=1#/billing',
  })
  assert.deepEqual(epayCustom, {
    teamId: 'team-1',
    offerId: 'o-2',
    channel: 'epay',
    amount: '123.45',
    payType: 'wxpay',
    successUrl: 'https://portal.example.com/?rechargeReturn=1#/billing',
  })

  assert.throws(() => buildRechargeOrderPayload({
    teamId: 'team-1',
    offer: { id: 'o-1', mode: 'fixed', currency: 'CNY', amount: '100.00', creemProductId: '' },
    channel: 'creem',
  }))
  assert.throws(() => buildRechargeOrderPayload({
    teamId: 'team-1',
    offer: { id: 'o-1', mode: 'fixed', currency: 'CNY', amount: '100.00' },
    channel: 'epay',
    successUrl: 'https://portal.example.com/?a=1&b=2',
  }))
})

test('minor currency formatting, invite code URL parsing, social presets, and referral skip reasons', () => {
  assert.equal(minorToDecimalString('10700', 'USD'), '107.00')
  assert.equal(minorToDecimalString('700', 'USD'), '7.00')
  assert.equal(minorToDecimalString('50', 'CNY'), '0.50')
  assert.equal(minorToDecimalString('500', 'JPY'), '500')
  assert.equal(minorToDecimalString(null, 'USD'), null)
  assert.equal(minorToDecimalString('-1', 'USD'), null)
  assert.equal(formatMinorCurrency('5350', 'USD'), '$53.50')
  assert.equal(formatMinorCurrency('350', 'USD'), '$3.50')
  assert.equal(formatMinorCurrency(null, 'USD'), null)

  assert.equal(parseInviteCodeFromUrl('?ref=ALEX2026', '#/models'), 'ALEX2026')
  assert.equal(parseInviteCodeFromUrl('', '#/models?ref=HASH_REF_01'), 'HASH_REF_01')
  assert.equal(parseInviteCodeFromUrl('?ref=bad%20code', ''), '')
  assert.equal(parseInviteCodeFromUrl('', ''), '')

  assert.equal(formatReferralSkipReason('no_matching_personal_wallet'), '尚未登记同币种个人预付钱包')
  assert.equal(formatReferralSkipReason('reward_cap_or_zero_rate'), '已达返佣上限或比例为 0')
  assert.equal(formatReferralSkipReason(''), '—')
  assert.equal(formatReferralSkipReason('custom_reason'), 'custom_reason')

  assert.equal(formatIdentityPreset('oauth2', 'github'), 'GitHub 登录')
  assert.equal(formatIdentityPreset('oauth2', 'linuxdo'), 'Linux.do 登录')
  assert.equal(isSocialIdentityProvider({ kind: 'oauth2', preset: 'github' }), true)
  assert.equal(isSocialIdentityProvider({ kind: 'oauth2', preset: 'linuxdo' }), true)
  assert.equal(isSocialIdentityProvider({ kind: 'oauth2', preset: 'feishu' }), false)
})

test('portalApi B2C recharge, referral, and social inviteCode endpoints hit exact live routes and update demo wallet', async t => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  localStorage.setItem('llm_portal_mode', 'demo')
  const { portalApi, session, setMode } = await import('../src/api/client.js')
  setMode('demo')

  const teamId = session.user.teams[0].id
  const balanceBefore = String((await portalApi.getWallet(teamId)).balance)
  const created = await portalApi.createRechargeOrder({
    teamId,
    offerId: 'offer-cny-100',
    channel: 'creem',
  })
  assert.equal(created.status, 'pending')
  assert.equal(created.amount, '100.00')
  assert.equal(created.bonusAmount, '10.00')

  const paid = await portalApi.simulateDemoRechargePaid(created.orderId)
  assert.equal(paid.status, 'paid')
  assert.ok(paid.providerPaidMinor)
  const walletAfter = await portalApi.getWallet(teamId)
  assert.equal(walletAfter.balance, addDecimalStrings(balanceBefore, '110.00'))

  const refDemo = await portalApi.getReferralCenter({ page: 1, size: 50 })
  assert.equal(refDemo.inviteCode, 'ALEX2026')
  assert.equal(refDemo.records.items.some(r => r.reason === 'no_matching_personal_wallet'), true)

  // Live mode payload verification
  setMode('live')
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, method: init?.method || 'GET', body: init?.body ? JSON.parse(init.body) : null, credentials: init?.credentials })
    if (url === '/portal/v1/api/account/identity/oauth2/start') return page({ authorizationUrl: 'https://github.com/login/oauth/authorize?state=s1' })
    if (url === '/portal/v1/api/account/registration/confirm') return page({ userId: 'u-new' })
    if (url === '/portal/v1/api/billing/recharge/options') return page({ channels: [], offers: [] })
    if (url === '/portal/v1/api/billing/recharge/orders') return page({ orderId: 'o-live', status: 'pending', currency: 'USD', amount: '50.00', bonusAmount: '5.00', checkoutUrl: 'https://creem.io/c/1' })
    if (url.startsWith('/portal/v1/api/billing/recharge/orders?')) return page({ items: [], total: 0, page: 1, size: 20 })
    if (url === '/portal/v1/api/billing/recharge/orders/o-live') return page({ orderId: 'o-live', status: 'paid' })
    if (url === '/portal/v1/api/billing/referrals?page=1&size=50') return page({ inviteCode: 'CODE1', invitedCount: 1, creditedByCurrency: [], records: { page: 1, size: 50, total: 0, items: [] } })
    throw new Error(`Unexpected URL: ${url}`)
  })

  await portalApi.startExternalLogin('oauth2', 'github-social', 'https://portal.example.com/', 'REF123')
  assert.deepEqual(calls.at(-1).body, { providerId: 'github-social', redirectUri: 'https://portal.example.com/', inviteCode: 'REF123' })
  assert.equal(calls.at(-1).credentials, 'same-origin')

  await portalApi.confirmRegistration({ email: 'u@example.com', code: '123456', password: 'StrongPassword#2026', inviteCode: 'REF123' })
  assert.equal(calls.at(-1).body.inviteCode, 'REF123')

  await portalApi.getRechargeOptions()
  await portalApi.createRechargeOrder({ teamId: 't-1', offerId: 'o-1', channel: 'creem', successUrl: 'https://portal.example.com/' })
  await portalApi.listRechargeOrders('t-1', { channel: 'creem', status: 'paid', page: 1, size: 20 })
  assert.equal(calls.at(-1).url, '/portal/v1/api/billing/recharge/orders?teamId=t-1&page=1&size=20&status=paid&channel=creem')
  const detail = await portalApi.getRechargeOrder('o-live')
  assert.equal(detail.status, 'paid')
  const refLive = await portalApi.getReferralCenter({ page: 1, size: 50 })
  assert.equal(refLive.inviteCode, 'CODE1')
})

test('site white-label URL validation, Turnstile scene gating, CSV native error parsing, and low-balance alert payload', () => {
  assert.equal(isSafeSiteUrl('https://cdn.example.com/logo.svg'), true)
  assert.equal(isSafeSiteUrl('http://localhost:8080/terms'), true)
  assert.equal(isSafeSiteUrl('/assets/mark.svg'), true)
  assert.equal(isSafeSiteUrl('javascript:alert(1)'), false)
  assert.equal(isSafeSiteUrl('//evil.example/x'), false)
  assert.equal(isSafeSiteUrl('/%2fevil'), false)
  assert.equal(isSafeSiteUrl('https://user:pass@example.com/x'), false)

  const sanitized = sanitizeSiteSettings({
    siteName: '  ',
    logoUrl: 'javascript:bad',
    faviconUrl: '/favicon.svg',
    termsUrl: 'https://acme.example/terms',
    privacyUrl: '//evil.example/privacy',
    supportUrl: '/support',
    footerText: '© Acme AI',
  })
  assert.equal(sanitized.siteName, 'Zooway')
  assert.equal(sanitizeSiteSettings({ siteName: 'AI Gateway' }).siteName, 'AI Gateway')
  assert.equal(sanitizeSiteSettings({ siteName: 'Acme Cloud' }).siteName, 'Acme Cloud')
  assert.equal(sanitized.logoUrl, '')
  assert.equal(sanitized.faviconUrl, '/favicon.svg')
  assert.equal(sanitized.termsUrl, 'https://acme.example/terms')
  assert.equal(sanitized.privacyUrl, '')
  assert.equal(sanitized.supportUrl, '/support')

  assert.equal(isTurnstileSceneActive({ enabled: false, siteKey: 'pk_1', protectSignup: true }, 'signup'), false)
  assert.equal(isTurnstileSceneActive({ enabled: true, siteKey: '', protectSignup: true }, 'signup'), false)
  assert.equal(isTurnstileSceneActive({ enabled: true, siteKey: 'pk_1', protectSignup: true, protectCheckin: false }, 'signup'), true)
  assert.equal(isTurnstileSceneActive({ enabled: true, siteKey: 'pk_1', protectSignup: true, protectCheckin: false }, 'checkin'), false)

  assert.equal(
    parseNativeDownloadError(400, JSON.stringify({ code: 400, data: null, message: '导出超过 50,000 行，请缩小时间范围后重试。' }), 'application/json'),
    '导出超过 50,000 行，请缩小时间范围后重试。',
  )
  assert.equal(parseNativeDownloadError(429, '', 'text/plain'), '当前并发导出已满，请稍后重试。')

  const alertPayload = buildLowBalanceAlertPayload({
    enabled: true,
    threshold: '12.345678',
    cooldownMinutes: '60',
    notifyEmail: true,
    emailRecipientsText: 'Admin@Acme.test,\nops@acme.test',
    webhookUrl: 'https://hooks.acme.test/low',
    clearWebhook: false,
  })
  assert.deepEqual(alertPayload, {
    enabled: true,
    threshold: '12.345678',
    cooldownMinutes: 60,
    notifyEmail: true,
    emailRecipients: ['admin@acme.test', 'ops@acme.test'],
    clearWebhook: false,
    webhookUrl: 'https://hooks.acme.test/low',
  })
  assert.throws(() => buildLowBalanceAlertPayload({
    enabled: true, threshold: '10', cooldownMinutes: '59', notifyEmail: true,
  }))
  assert.throws(() => buildLowBalanceAlertPayload({
    enabled: true, threshold: '10', cooldownMinutes: '60', notifyEmail: false, webhookUrl: '', clearWebhook: false,
  }))
  assert.throws(() => buildLowBalanceAlertPayload({
    enabled: false, threshold: '10', cooldownMinutes: '60', notifyEmail: true, webhookUrl: 'https://a.test/h', clearWebhook: true,
  }))
})

test('portalApi commercial polish routes handle native CSV downloads, password reset, contacts, checkin, and low-balance alerts', async t => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  const { portalApi, session, setMode } = await import('../src/api/client.js')
  setMode('live')
  session.token = 'lgs_live_token'

  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, method: init?.method || 'GET', body: init?.body ? JSON.parse(init.body) : null })
    if (url === '/portal/v1/api/settings/site') return page({ siteName: 'Acme Cloud', footerText: 'Footer', termsUrl: '/terms' })
    if (url === '/portal/v1/api/settings/public') return page({ enabled: true, siteKey: 'site_1', protectSignup: true, protectPasswordReset: true, protectCheckin: false })
    if (url === '/portal/v1/api/account/password-reset/email') return page(null)
    if (url === '/portal/v1/api/account/password-reset/confirm') return page(null)
    if (url === '/portal/v1/api/account/me/contacts/email-verification') return page(null)
    if (url === '/portal/v1/api/account/me/contacts') return page(null)
    if (url === '/portal/v1/api/account/me') return page({ id: 'u1', login: 'demo', email: 'new@acme.test', teams: [] })
    if (url === '/portal/v1/api/billing/checkin/status') return page({ enabled: true, currency: 'CNY', minAmount: '1.00', maxAmount: '1.00', today: '2026-12-11', signedToday: false, walletCurrency: 'CNY', currencyMatches: true, streak: 0, records: [] })
    if (url === '/portal/v1/api/billing/checkin') return page({ day: '2026-12-11', currency: 'CNY', amount: '1.00', streak: 1 })
    if (url.startsWith('/portal/v1/api/account/teams/t1/billing/requests/export?')) {
      return new Response('\uFEFFrequest_id,sale_amount\r\nreq-1,0.123456\r\n', {
        status: 200,
        headers: { 'Content-Type': 'text/csv; charset=utf-8', 'Content-Disposition': 'attachment; filename="team-requests.csv"' },
      })
    }
    if (url.startsWith('/portal/v1/api/account/teams/t1/wallet/entries/export?')) {
      return new Response(JSON.stringify({ code: 400, data: null, message: '导出超过 50,000 行，请缩小时间范围后重试。' }), {
        status: 400,
        headers: { 'Content-Type': 'application/json' },
      })
    }
    if (url === '/portal/v1/api/account/teams/t1/wallet/low-balance-alert') return page({ teamId: 't1', enabled: true, threshold: '50.00', cooldownMinutes: 120, notifyEmail: true, emailRecipients: [], webhookConfigured: true, webhookMask: '****' })
    if (url === '/portal/v1/api/account/teams/t1/wallet/low-balance-alert/test') return page({ eventId: 'evt-1', status: 'delivered', error: '' })
    throw new Error(`Unexpected URL: ${url}`)
  })

  const site = await portalApi.getSiteSettings()
  assert.equal(site.siteName, 'Acme Cloud')
  const pub = await portalApi.getPublicSettings()
  assert.equal(pub.protectPasswordReset, true)

  await portalApi.requestPasswordResetEmail('demo@acme.test', 'ts_token_1')
  assert.deepEqual(calls.at(-1).body, { email: 'demo@acme.test', turnstileToken: 'ts_token_1' })
  await portalApi.confirmPasswordReset({ email: 'demo@acme.test', code: 'CODE123', newPassword: 'NewStrongPassword#2026' })
  await portalApi.requestContactEmailVerification('new@acme.test')
  await portalApi.updateContacts('new@acme.test', '+8613800138000', 'VERIFY43')
  assert.deepEqual(calls.at(-2).body, { email: 'new@acme.test', phone: '+8613800138000', code: 'VERIFY43' })

  const st = await portalApi.getCheckinStatus()
  assert.equal(st.currencyMatches, true)
  const claimed = await portalApi.claimCheckin()
  assert.equal(claimed.amount, '1.00')

  const csv = await portalApi.exportTeamBillingRequests('t1', { from: '2026-12-01T00:00:00+08:00', to: '2026-12-12T00:00:00+08:00' })
  assert.equal(csv.filename, 'team-requests.csv')
  assert.equal((await csv.blob.text()).includes('0.123456'), true)

  await assert.rejects(
    portalApi.exportTeamWalletEntries('t1', { from: '2026-12-01T00:00:00+08:00', to: '2026-12-12T00:00:00+08:00' }),
    err => err.status === 400 && err.message.includes('50,000'),
  )

  await portalApi.saveLowBalanceAlert('t1', { enabled: true, threshold: '50.00', cooldownMinutes: 120, notifyEmail: true, emailRecipients: [], clearWebhook: false })
  const testRes = await portalApi.testLowBalanceAlert('t1')
  assert.equal(testRes.status, 'delivered')

  // Verify Turnstile widget stays lazy when disabled
  const widgetSrc = readFileSync(new URL('../src/components/TurnstileWidget.vue', import.meta.url), 'utf8')
  assert.equal(widgetSrc.includes('if (!active.value || isDemo.value) return'), true)
  const keysSrc = readFileSync(new URL('../src/views/KeysView.vue', import.meta.url), 'utf8')
  assert.equal(keysSrc.includes('/v1/dashboard/billing/subscription'), true)
})
