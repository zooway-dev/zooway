import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import {
  buildCheckinPolicyPayload,
  buildDiscoveredModelsImportDraft,
  buildIdentityCredentialPatch,
  buildMultiKeyChannelImportItems,
  buildPaymentChannelPayload,
  buildPriceSyncApplyItems,
  buildPriceSyncPreviewPayload,
  buildRechargeOfferPayload,
  buildReferralPolicyPayload,
  buildSiteSettingsPayload,
  buildTurnstilePayload,
  formatIdentityPreset,
  formatMinorCurrency,
  formatReferralSkipReason,
  isSafeSiteUrl,
  isSocialOAuthPreset,
  parseNativeDownloadError,
  priceSyncRowKey,
  sanitizeSiteSettings,
} from '../src/utils/format.js'

test('租户手册按局部更新保存，切换模式清空自定义链接，不覆盖站名与支持地址', () => {
  const site = sanitizeSiteSettings({ siteName: 'Acme', supportUrl: '/contact', sitePreset: 'b2c' })
  const patch = (guideMode, tenantGuideUrl, saved = site) =>
    buildSiteSettingsPayload({ ...saved, guideMode, tenantGuideUrl }, saved)
  assert.equal(Object.hasOwn(site, 'sitePreset'), false)
  assert.deepEqual(patch('official', ''), {})
  assert.deepEqual(patch('custom', '  /handbook#start '), { tenantGuideUrl: '/handbook#start' })
  assert.deepEqual(patch('hidden', '', { ...site, tenantGuideUrl: '/handbook' }), { tenantGuideUrl: '', hideTenantGuide: true })
  assert.deepEqual(patch('official', '/stale', { ...site, hideTenantGuide: true }), { hideTenantGuide: false })
  assert.deepEqual(patch('official', '/stale', { ...site, tenantGuideUrl: '/stale' }), { tenantGuideUrl: '' })
  for (const url of ['', '//example.invalid', 'https://user@example.invalid', '/%2fhost', 'javascript:bad']) {
    assert.throws(() => patch('custom', url))
  }
})

function storage() {
  const values = new Map()
  return { getItem: k => values.get(k) ?? null, setItem: (k, v) => values.set(k, v), removeItem: k => values.delete(k) }
}

function page(data, code = 200, message = '') {
  return Response.json({ code, data, message }, { headers: { 'X-Request-Id': 'req-ctrl-b2c' } })
}

test('buildPaymentChannelPayload isolates EPay/Stripe/Creem fields and handles clearCredentials safely', () => {
  const epay = buildPaymentChannelPayload('epay', {
    enabled: true,
    publicBaseUrl: 'https://api.example.com',
    allowedRedirectOriginsText: 'https://portal.example.com\n',
    currencies: ['CNY'],
    gatewayUrl: 'https://pay.example.com',
    pid: '10086',
    payTypesText: 'alipay, wxpay',
    merchantKey: 'epay-secret-val',
    testMode: true,
  })
  assert.equal(epay.merchantKey, 'epay-secret-val')
  assert.equal('testMode' in epay, false)
  assert.deepEqual(epay.payTypes, ['alipay', 'wxpay'])

  const creemClear = buildPaymentChannelPayload('creem', {
    enabled: false,
    publicBaseUrl: 'https://api.example.com',
    allowedRedirectOrigins: ['https://portal.example.com'],
    currencies: ['USD'],
    testMode: true,
    apiKey: 'creem_live_123',
    webhookSecret: '',
    clearCredentials: ['webhookSecret'],
  })
  assert.equal(creemClear.testMode, true)
  assert.equal(creemClear.apiKey, 'creem_live_123')
  assert.deepEqual(creemClear.clearCredentials, ['webhookSecret'])
  assert.equal('webhookSecret' in creemClear, false)
  assert.equal('gatewayUrl' in creemClear, false)

  assert.throws(() => buildPaymentChannelPayload('stripe', {
    secretKey: 'sk_test_1',
    clearCredentials: ['secretKey'],
  }))
})

test('buildRechargeOfferPayload preserves exact decimal strings and explicit creemProductId unlinking', () => {
  const created = buildRechargeOfferPayload({
    name: '高额自定义档',
    currency: 'cny',
    mode: 'custom',
    amount: '100.00',
    maxAmount: '123456789012.34',
    bonusThreshold: '500.50',
    bonusAmount: '50.25',
    sortOrder: 5,
    enabled: true,
  })
  assert.equal(created.currency, 'CNY')
  assert.equal(created.maxAmount, '123456789012.34')
  assert.equal(created.bonusThreshold, '500.50')
  assert.equal(created.bonusAmount, '50.25')

  const unlinked = buildRechargeOfferPayload({
    name: '标准档',
    currency: 'USD',
    mode: 'fixed',
    amount: '50.00',
    bonusAmount: '5.00',
    sortOrder: 1,
    enabled: true,
    creemProductId: '',
  }, { isEdit: true, previousCreemProductId: 'prod_old_50' })
  assert.equal(unlinked.creemProductId, '')

  assert.throws(() => buildRechargeOfferPayload({
    name: '非法商品ID',
    currency: 'USD',
    mode: 'fixed',
    amount: '50.00',
    bonusAmount: '0',
    creemProductId: 'invalid_id',
  }))
  assert.throws(() => buildRechargeOfferPayload({
    name: '超精度金额',
    currency: 'CNY',
    mode: 'fixed',
    amount: '10.005',
    bonusAmount: '0',
  }))
  assert.throws(() => buildRechargeOfferPayload({
    name: '日元小数非法档',
    currency: 'JPY',
    mode: 'fixed',
    amount: '1000.5',
    bonusAmount: '0',
  }))
  assert.throws(() => buildRechargeOfferPayload({
    name: '韩元赠金小数非法档',
    currency: 'KRW',
    mode: 'fixed',
    amount: '10000',
    bonusAmount: '500.25',
  }))
  const jpyOk = buildRechargeOfferPayload({
    name: '日元整数档',
    currency: 'JPY',
    mode: 'fixed',
    amount: '1000',
    bonusAmount: '100',
  })
  assert.equal(jpyOk.currency, 'JPY')
  assert.equal(jpyOk.amount, '1000')
})

test('buildReferralPolicyPayload handles -1 unlimited sentinels and exact decimal rates', () => {
  const unlimited = buildReferralPolicyPayload({
    enabled: true,
    mode: 'every_recharge',
    rate: '0.123456789012',
    perOrderUnlimited: true,
    perOrderCap: '99',
    lifetimeUnlimited: false,
    lifetimeCap: '1000.50',
  })
  assert.deepEqual(unlimited, {
    enabled: true,
    mode: 'every_recharge',
    rate: '0.123456789012',
    perOrderCap: '-1',
    lifetimeCap: '1000.50',
  })

  assert.throws(() => buildReferralPolicyPayload({ enabled: true, mode: 'first_recharge', rate: '1.01', perOrderUnlimited: true, lifetimeUnlimited: true }))
  assert.throws(() => buildReferralPolicyPayload({ enabled: true, mode: 'first_recharge', rate: '0.1', perOrderUnlimited: false, perOrderCap: '-5', lifetimeUnlimited: true }))
  assert.equal(formatReferralSkipReason('no_matching_personal_wallet'), '尚未登记同币种个人预付钱包')
  assert.equal(formatMinorCurrency('10700', 'USD'), '$107.00')
})

test('social OAuth2 presets and buildIdentityCredentialPatch produce exact credential payloads', () => {
  assert.equal(isSocialOAuthPreset('oauth2', 'github'), true)
  assert.equal(isSocialOAuthPreset('oauth2', 'linuxdo'), true)
  assert.equal(isSocialOAuthPreset('oauth2', 'feishu'), false)
  assert.equal(formatIdentityPreset('oauth2', 'github'), 'GitHub 登录')
  assert.equal(formatIdentityPreset('oauth2', 'linuxdo'), 'Linux.do 登录')

  assert.deepEqual(buildIdentityCredentialPatch({ kind: 'oauth2', credAction: 'keep' }), {})
  assert.deepEqual(
    buildIdentityCredentialPatch({ kind: 'oauth2', credAction: 'managed', clientSecret: 'ghs_secret_123' }),
    { clientSecret: 'ghs_secret_123' },
  )
  assert.deepEqual(
    buildIdentityCredentialPatch({ kind: 'oauth2', credAction: 'env', secretEnv: 'ZOOWAY_IDP_SECRET_GH' }),
    { secretEnv: 'ZOOWAY_IDP_SECRET_GH' },
  )
  assert.deepEqual(
    buildIdentityCredentialPatch({ kind: 'oauth2', credAction: 'clear', currentMode: 'managed' }),
    { clearClientSecret: true },
  )
  assert.deepEqual(
    buildIdentityCredentialPatch({ kind: 'oidc', credAction: 'clear', currentMode: 'environment' }),
    { secretEnv: '' },
  )
  assert.throws(() => buildIdentityCredentialPatch({ kind: 'oauth2', credAction: 'managed', clientSecret: 'bad secret' }))
})

test('buildDiscoveredModelsImportDraft and buildMultiKeyChannelImportItems generate valid channel-import payloads', () => {
  const discovered = buildDiscoveredModelsImportDraft({
    providerId: 'deepseek-official',
    selectedModels: [
      { id: 'deepseek-v4-pro', owned_by: 'deepseek' },
      { id: 'deepseek/new:preview', owned_by: 'deepseek' },
    ],
    existingModels: [{ id: 'deepseek-v4-pro', modelCode: 'deepseek-v4-pro' }],
    fallbackModelId: 'deepseek-v4-pro',
    protocols: ['openai-chat', 'openai-responses'],
  })
  assert.equal(discovered.length, 2)
  assert.deepEqual(discovered[0], {
    kind: 'endpoint',
    id: 'deepseek-official-deepseek-v4-pro',
    config: {
      providerId: 'deepseek-official',
      modelId: 'deepseek-v4-pro',
      upstreamModel: 'deepseek-v4-pro',
      protocols: ['openai-chat', 'openai-responses'],
      enabled: true,
    },
  })
  assert.equal(discovered[1].id, 'deepseek-official-deepseek-new-preview')
  assert.equal(discovered[1].config.upstreamModel, 'deepseek/new:preview')
  assert.equal(discovered[1].config.modelId, 'deepseek-v4-pro')

  const multi = buildMultiKeyChannelImportItems({
    providerId: 'deepseek-official',
    modelId: 'deepseek-v4-pro',
    upstreamModel: 'deepseek-chat',
    protocols: ['openai-chat'],
    nameTemplate: 'ds-pool-{index}',
    startIndex: 10,
    keysText: 'sk-key-one\n\n  sk-key-two  \r\n',
    enabled: true,
  })
  assert.equal(multi.length, 2)
  assert.deepEqual(multi[0], {
    kind: 'endpoint',
    id: 'ds-pool-10',
    config: {
      providerId: 'deepseek-official',
      modelId: 'deepseek-v4-pro',
      upstreamModel: 'deepseek-chat',
      protocols: ['openai-chat'],
      enabled: true,
      managedApiKey: 'sk-key-one',
    },
  })
  assert.equal(multi[1].id, 'ds-pool-11')
  assert.equal(multi[1].config.managedApiKey, 'sk-key-two')

  assert.throws(() => buildMultiKeyChannelImportItems({
    providerId: 'deepseek-official',
    modelId: 'deepseek-v4-pro',
    protocols: ['openai-chat'],
    keysText: 'valid-key\nbad key with spaces',
  }))
})

test('controlApi B2C endpoints and bounded listOperators call exact routes and propagate 409 conflicts', async t => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  const { adminSession, controlApi, setAdminMode } = await import('../src/api/client.js')
  setAdminMode('live')
  adminSession.accountsToken = 'lgo_test_token'
  adminSession.catalogToken = 'lgo_test_token'
  adminSession.permissions = ['catalog', 'accounts', 'security', 'pricing', 'finance', 'audit', 'operations']

  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, method: init?.method || 'GET', body: init?.body })
    if (url === '/admin/v1/api/accounts/operators?page=1&size=200') {
      return page({ items: [{ userId: 'op-1', login: 'admin', permissions: ['security'] }], total: 1, page: 1, size: 200 })
    }
    if (url === '/admin/v1/api/billing/recharge/channels') return page([{ channel: 'creem', version: 1, enabled: true }])
    if (url === '/admin/v1/api/billing/recharge/channels/creem') return page({ channel: 'creem', version: 2, enabled: true })
    if (url === '/admin/v1/api/billing/recharge/offers') return page([{ id: 'off-1', name: 'Pack' }])
    if (url === '/admin/v1/api/billing/recharge/orders?page=1&size=20&status=pending&channel=creem') return page({ items: [], total: 0, page: 1, size: 20 })
    if (url === '/admin/v1/api/billing/recharge/orders/ord-1/complete') return page(null, 409, '该第三方流水号已用于其他充值订单。')
    if (url === '/admin/v1/api/billing/referrals/policy') return page({ enabled: true, mode: 'first_recharge', rate: '0.1', perOrderCap: '-1', lifetimeCap: '-1' })
    if (url === '/admin/v1/api/billing/referrals/records?page=1&size=20&inviterId=u-1') return page({ items: [], total: 0, page: 1, size: 20 })
    if (url === '/admin/v1/api/diagnostics/providers/deepseek-official/discover-models') {
      return page({ providerId: 'deepseek-official', ok: true, httpStatus: 200, models: [{ id: 'deepseek-chat' }] })
    }
    throw new Error(`Unexpected fetch: ${url}`)
  })

  const ops = await controlApi.listOperators({ page: 1, size: 200 })
  assert.equal(ops.length, 1)
  assert.equal(ops.total, 1)

  const channels = await controlApi.listRechargeChannels()
  assert.equal(channels[0].channel, 'creem')
  await controlApi.saveRechargeChannel('creem', { enabled: true, testMode: true })
  await controlApi.listRechargeOffers()
  await controlApi.listRechargeOrders({ channel: 'creem', status: 'pending', page: 1, size: 20 })
  await assert.rejects(
    controlApi.completeRechargeOrder('ord-1', { providerTradeNo: 'ord_dup', note: 'check' }),
    { status: 409 },
  )
  await controlApi.getReferralPolicy()
  await controlApi.listReferralRecords({ inviterId: 'u-1', page: 1, size: 20 })

  const disc = await controlApi.discoverProviderModels('deepseek-official')
  assert.equal(disc.ok, true)
  assert.equal(calls.at(-1).method, 'POST')
  assert.equal(calls.at(-1).body, undefined)
})

test('control-fe B2C views enforce finance gating, social adminEnabled lock, secret clearing, and bounded operators', () => {
  const billingSrc = [
    '../src/views/BillingOpsView.vue',
    '../src/components/billing/PaymentSettingsTabs.vue',
    '../src/components/billing/RechargeOrdersTab.vue',
  ].map(path => readFileSync(new URL(path, import.meta.url), 'utf8')).join('\n')
  assert.equal(billingSrc.includes("const canManageFinance = computed(() => hasPerm('finance'))"), true)
  assert.equal(billingSrc.includes('clearChannelSecretInputs'), true)
  assert.equal(billingSrc.includes("tab === 'rechargeChannels' && canManageFinance"), true)
  assert.equal(billingSrc.includes('业务冲突 (409)'), true)

  const idSrc = readFileSync(new URL('../src/views/IdentityDirectoryView.vue', import.meta.url), 'utf8')
  assert.equal(idSrc.includes('adminEnabled: social ? false : metaForm.adminEnabled'), true)
  assert.equal(idSrc.includes("cfgForm.clientSecret = ''"), true)
  assert.equal(idSrc.includes('clearClientSecret'), true)
  assert.equal(idSrc.includes('minTrustLevel'), true)

  const catSrc = readFileSync(new URL('../src/components/catalog/ChannelImport.vue', import.meta.url), 'utf8')
  assert.equal(catSrc.includes('discoverProviderModels'), true)
  assert.equal(catSrc.includes("multiKeyForm.keysText = ''"), true)
  assert.equal(catSrc.includes('buildMultiKeyChannelImportItems'), true)

  const settingsSrc = readFileSync(new URL('../src/views/PlatformSettingsView.vue', import.meta.url), 'utf8')
  assert.equal(settingsSrc.includes('controlApi.listOperators({ page: opPage.value, size: opPageSize.value })'), true)
  assert.equal(settingsSrc.includes('clearTurnstileSecretInput'), true)
  assert.equal(settingsSrc.includes("id: 'site'"), true)
  assert.equal(settingsSrc.includes("id: 'turnstile'"), true)

  const pricingSrc = readFileSync(new URL('../src/views/PricingView.vue', import.meta.url), 'utf8')
  assert.equal(pricingSrc.includes('buildPriceSyncApplyItems'), true)
  assert.equal(pricingSrc.includes('controlApi.applyPriceSync'), true)
})

test('site branding, Turnstile, checkin policy, CSV errors, and upstream price sync builders enforce exact contracts', () => {
  assert.equal(sanitizeSiteSettings({ siteName: '  ' }).siteName, 'Zooway')
  assert.equal(sanitizeSiteSettings({ siteName: 'AI Gateway' }).siteName, 'AI Gateway')
  assert.equal(sanitizeSiteSettings({ siteName: 'Acme Cloud' }).siteName, 'Acme Cloud')
  assert.equal(isSafeSiteUrl('https://portal.acme.test/logo.svg'), true)
  assert.equal(isSafeSiteUrl('/assets/icon.svg'), true)
  assert.equal(isSafeSiteUrl('javascript:alert(1)'), false)
  assert.equal(isSafeSiteUrl('//evil.test/x'), false)

  const sitePayload = buildSiteSettingsPayload({
    siteName: 'Acme Gateway',
    siteSubtitle: 'Enterprise Hub',
    logoUrl: '/logo.svg',
    faviconUrl: '',
    footerText: '© Acme',
    termsUrl: 'https://acme.test/terms',
    privacyUrl: '',
    supportUrl: '/help',
  })
  assert.equal(sitePayload.siteName, 'Acme Gateway')
  assert.equal(sitePayload.privacyUrl, '')
  assert.throws(() => buildSiteSettingsPayload({ siteName: '   ' }))
  assert.throws(() => buildSiteSettingsPayload({ siteName: 'OK', logoUrl: 'javascript:bad' }))

  const tsPayload = buildTurnstilePayload({
    enabled: true,
    siteKey: '0x4AAA_demo',
    secretKey: '0x4BBB_secret',
    clearSecretKey: false,
    allowedHostnamesText: 'Portal.Acme.Test,\nai.acme.test',
    protectSignup: true,
    protectPasswordReset: true,
    protectCheckin: false,
  })
  assert.deepEqual(tsPayload.allowedHostnames, ['portal.acme.test', 'ai.acme.test'])
  assert.equal(tsPayload.secretKey, '0x4BBB_secret')
  assert.throws(() => buildTurnstilePayload({ enabled: true, siteKey: '0x4AAA', secretKey: '', clearSecretKey: false }, { secretKeyConfigured: false }))
  assert.throws(() => buildTurnstilePayload({ enabled: false, siteKey: '0x4AAA', secretKey: 's1', clearSecretKey: true }))
  assert.throws(() => buildTurnstilePayload({ enabled: false, siteKey: '', allowedHostnamesText: 'https://bad.host/path' }))

  const checkin = buildCheckinPolicyPayload({ enabled: true, currency: 'cny', minAmount: '1.25', maxAmount: '2.50' })
  assert.deepEqual(checkin, { enabled: true, currency: 'CNY', minAmount: '1.25', maxAmount: '2.50' })
  assert.throws(() => buildCheckinPolicyPayload({ enabled: true, currency: 'CNY', minAmount: '3.00', maxAmount: '2.00' }))
  assert.throws(() => buildCheckinPolicyPayload({ enabled: true, currency: 'JPY', minAmount: '10.5', maxAmount: '20' }))

  assert.equal(
    parseNativeDownloadError(429, JSON.stringify({ code: 429, data: null, message: '当前并发导出已满，请稍后重试。' }), 'application/json'),
    '当前并发导出已满，请稍后重试。',
  )

  const syncPreviewPayload = buildPriceSyncPreviewPayload({
    source: 'oneapi',
    sourceUrl: 'https://relay.acme.test/api/pricing',
    currency: 'cny',
    fxRate: '7.25',
    purpose: 'PURCHASE',
    page: 3,
    size: 50,
    targets: [{ modelId: 'chat', cardId: 'card-chat' }],
  })
  assert.equal(syncPreviewPayload.page, 1)
  assert.equal(syncPreviewPayload.currency, 'CNY')
  assert.equal(syncPreviewPayload.fxRate, '7.25')
  assert.throws(() => buildPriceSyncPreviewPayload({ source: 'oneapi', sourceUrl: '' }))
  assert.throws(() => buildPriceSyncPreviewPayload({ source: 'openrouter', currency: 'CNY', fxRate: '' }))
  assert.throws(() => buildPriceSyncPreviewPayload({ source: 'openrouter', currency: 'USD', fxRate: '2' }))

  const row1 = {
    provider: '',
    modelId: 'chat',
    cardId: 'card-chat',
    applyItem: {
      cardId: 'card-chat',
      currency: 'CNY',
      cacheMiss: '21.75',
      output: '65.25',
      multiplier: '1',
      expectedVersionId: 'ver-111',
    },
  }
  const rowNoApply = { provider: '', modelId: 'img', cardId: null, applyItem: null }
  const applyItems = buildPriceSyncApplyItems([row1, rowNoApply], [priceSyncRowKey(row1), priceSyncRowKey(rowNoApply)], '2026-12-12T00:00:00.000Z')
  assert.deepEqual(applyItems, [{
    cardId: 'card-chat',
    currency: 'CNY',
    cacheMiss: '21.75',
    output: '65.25',
    multiplier: '1',
    expectedVersionId: 'ver-111',
    effectiveAt: '2026-12-12T00:00:00.000Z',
  }])
  assert.throws(() => buildPriceSyncApplyItems([rowNoApply], [priceSyncRowKey(rowNoApply)]))
})

test('controlApi commercial polish routes handle native CSV export, checkin policy, site, turnstile, and price sync', async t => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  const { adminSession, clearAdminSession, controlApi, setAdminMode } = await import('../src/api/client.js')
  clearAdminSession()
  await setAdminMode('live')
  adminSession.accountsToken = 'lgo_live_token'
  adminSession.catalogToken = 'lgo_live_token'
  adminSession.permissions = ['catalog', 'accounts', 'security', 'pricing', 'finance', 'audit', 'operations']

  t.mock.method(globalThis, 'fetch', async (url) => {
    if (url.startsWith('/admin/v1/api/billing/requests/export?')) {
      return new Response('\uFEFFrequest_id,sale_amount\r\nreq-1,1.23004567\r\n', {
        status: 200,
        headers: { 'Content-Type': 'text/csv; charset=utf-8', 'Content-Disposition': 'attachment; filename="billing-requests.csv"' },
      })
    }
    if (url.startsWith('/admin/v1/api/billing/recharge/orders/export?')) {
      return new Response(JSON.stringify({ code: 429, data: null, message: '当前并发导出已满，请稍后重试。' }), {
        status: 429,
        headers: { 'Content-Type': 'application/json' },
      })
    }
    if (url === '/admin/v1/api/billing/checkin/policy') return page({ enabled: true, currency: 'CNY', minAmount: '1.00', maxAmount: '2.00' })
    if (url === '/admin/v1/api/pricing/sync/preview') return page({ source: 'oneapi', total: 1, page: 1, size: 50, items: [] })
    if (url === '/admin/v1/api/pricing/sync/apply') return page({ versions: { 'card-chat': { versionId: 'v2', effectiveAt: '2026-12-11T00:00:00Z' } } })
    if (url === '/admin/v1/api/settings/site') return page({ siteName: 'Acme Hub', footerText: 'Footer' })
    if (url === '/admin/v1/api/settings/turnstile') return page({ enabled: true, siteKey: 'pk_1', secretKeyConfigured: true, secretKeyMask: '****', secretKeyVersion: 'v1', allowedHostnames: [] })
    throw new Error(`Unexpected URL: ${url}`)
  })

  const csv = await controlApi.exportBillingRequests({ from: '2026-12-01T00:00:00Z', to: '2026-12-12T00:00:00Z' })
  assert.equal(csv.filename, 'billing-requests.csv')
  assert.equal((await csv.blob.text()).includes('1.23004567'), true)
  await assert.rejects(controlApi.exportRechargeOrders({ from: '2026-12-01T00:00:00Z', to: '2026-12-12T00:00:00Z' }), { status: 429 })

  const pol = await controlApi.saveCheckinPolicy({ enabled: true, currency: 'CNY', minAmount: '1.00', maxAmount: '2.00' })
  assert.equal(pol.maxAmount, '2.00')
  const prev = await controlApi.previewPriceSync({ source: 'oneapi', sourceUrl: 'https://relay.test/api/pricing' })
  assert.equal(prev.source, 'oneapi')
  const applied = await controlApi.applyPriceSync([{ cardId: 'card-chat', currency: 'CNY', cacheMiss: '21.75', output: '65.25' }])
  assert.equal(applied.versions['card-chat'].versionId, 'v2')
  const site = await controlApi.saveSiteSettings({ siteName: 'Acme Hub', footerText: 'Footer' })
  assert.equal(site.siteName, 'Acme Hub')
  assert.equal(adminSession.siteSettings.siteName, 'Acme Hub')
  const ts = await controlApi.saveTurnstileSettings({ enabled: true, siteKey: 'pk_1', secretKey: 'sk_1' })
  assert.equal(ts.secretKeyConfigured, true)
})
