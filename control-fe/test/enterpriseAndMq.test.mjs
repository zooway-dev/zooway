import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import {
  buildCredentialPatch,
  buildOrgTreeRows,
  evaluateRunForceConfirm,
  findMissingDefaultPoolGroups,
  formatCredentialSummary,
  formatIdentityPreset,
  formatMqBanner,
  formatNativeUsageSummary,
  hasPlatformDefaultPool,
  isNamedPoolMissingPlatformDefault,
  isPlatformDefaultPool,
  maskManagedCredential,
  parseExternalAuthCallback,
  parseOptionalPositiveInt,
  resolveDemoModeEnabled,
  resolveEffectiveMode,
} from '../src/utils/format.js'

function storage() {
  const values = new Map()
  return { getItem: k => values.get(k) ?? null, setItem: (k, v) => values.set(k, v), removeItem: k => values.delete(k) }
}

function page(data, code = 200, message = '') {
  return Response.json({ code, data, message }, { headers: { 'X-Request-Id': 'req-test-ent' } })
}

test('formatMqBanner hides null/healthy and formats recovering (-1 sentinel), degraded_outbox, and unavailable', () => {
  assert.equal(formatMqBanner(null), null)
  assert.equal(formatMqBanner({ state: 'healthy', pendingCount: 0 }), null)

  const recUnknown = formatMqBanner({ state: 'recovering', pendingCount: -1, degradedSeconds: 0 })
  assert.equal(recUnknown.tone, 'info')
  assert.equal(recUnknown.role, 'status')
  assert.equal(recUnknown.detail.includes('首次水位取样'), true)

  const recBacklog = formatMqBanner({ state: 'recovering', pendingCount: 4200, degradedSeconds: 75 })
  assert.equal(recBacklog.detail.includes('4,200'), true)
  assert.equal(recBacklog.detail.includes('1 分 15 秒'), true)

  const deg = formatMqBanner({
    state: 'degraded_outbox',
    pendingCount: 1500,
    dailyPendingCount: 1200,
    dailyMaxPending: 1000000,
    degradedSeconds: 180,
    acceptingOutbox: true,
  })
  assert.equal(deg.tone, 'warn')
  assert.equal(deg.title, '账务暂存 PostgreSQL')
  assert.equal(deg.detail.includes('1,200 / 1,000,000'), true)
  assert.equal(deg.detail.includes('总待投 1,500'), true)

  const unavailCap = formatMqBanner({
    state: 'unavailable',
    dailyPendingCount: 1000000,
    dailyMaxPending: 1000000,
    degradedSeconds: 600,
    acceptingOutbox: false,
  })
  assert.equal(unavailCap.tone, 'danger')
  assert.equal(unavailCap.role, 'alert')
  assert.equal(unavailCap.title.includes('暂停接收新请求'), true)
  assert.equal(unavailCap.detail.includes('已触及水位'), true)
})

test('parseExternalAuthCallback handles OIDC code, DingTalk authCode, error, and empty search', () => {
  assert.equal(parseExternalAuthCallback(''), null)
  assert.deepEqual(parseExternalAuthCallback('?code=abc&state=st1'), { ok: true, code: 'abc', state: 'st1' })
  assert.deepEqual(parseExternalAuthCallback('?authCode=dt_123&state=st2'), { ok: true, code: 'dt_123', state: 'st2' })
  assert.deepEqual(parseExternalAuthCallback('?error=access_denied&error_description=cancelled&state=st3'), {
    ok: false,
    error: 'access_denied',
    errorDescription: 'cancelled',
    state: 'st3',
  })
  assert.equal(formatIdentityPreset('oauth2', 'feishu'), '飞书扫码')
  assert.equal(formatIdentityPreset('oauth2', 'dingtalk'), '钉钉扫码')
  assert.equal(formatIdentityPreset('oauth2', 'wecom'), '企业微信扫码')
  assert.equal(formatIdentityPreset('ldap', ''), 'LDAP 域账号')
})

test('buildOrgTreeRows orders parent before children and promotes orphans safely', () => {
  const rows = buildOrgTreeRows([
    { id: 'child-b', name: '子部门B', parentTeamId: 'root-1' },
    { id: 'orphan', name: '独立部', parentTeamId: 'missing-parent' },
    { id: 'root-1', name: '总部', parentTeamId: null },
    { id: 'grandchild', name: '孙组', parentTeamId: 'child-b' },
  ])
  const ids = rows.map(r => `${r.team.id}:${r.depth}:${r.childCount}`)
  assert.deepEqual(ids, ['orphan:0:0', 'root-1:0:1', 'child-b:1:1', 'grandchild:2:0'])
})

test('evaluateRunForceConfirm strictly requires mode=dry_run and flags non-dry_run guardrails for preview first', () => {
  const dryGuardrail = {
    mode: 'dry_run',
    status: 'tripped_guardrail',
    diffDigest: 'sha-1',
    details: { missing_scopes: ['od-1'] },
  }
  assert.deepEqual(evaluateRunForceConfirm(dryGuardrail), { canConfirm: true, needsPreviewFirst: false })

  const scheduledGuardrail = {
    mode: 'scheduled',
    status: 'tripped_guardrail',
    diffDigest: 'sha-1',
    details: { missing_scopes: ['od-1'] },
  }
  assert.deepEqual(evaluateRunForceConfirm(scheduledGuardrail), { canConfirm: false, needsPreviewFirst: true })

  const manualGuardrail = {
    mode: 'manual',
    status: 'tripped_guardrail',
    diffDigest: 'sha-1',
    details: { missing_candidates: [{ scope: 'od-1', subject: 'u-1' }] },
  }
  assert.deepEqual(evaluateRunForceConfirm(manualGuardrail), { canConfirm: false, needsPreviewFirst: true })

  const alreadyConfirmed = {
    mode: 'dry_run',
    status: 'tripped_guardrail',
    diffDigest: 'sha-1',
    details: { confirmedBy: 'run-2' },
  }
  assert.deepEqual(evaluateRunForceConfirm(alreadyConfirmed), { canConfirm: false, needsPreviewFirst: false })

  const failedRun = { mode: 'dry_run', status: 'failed', diffDigest: 'sha-1', details: {} }
  assert.deepEqual(evaluateRunForceConfirm(failedRun), { canConfirm: false, needsPreviewFirst: false })
})

test('managed credential helpers mask, validate visible ASCII, and emit non-conflicting patches', () => {
  assert.equal(maskManagedCredential('short8'), '****')
  assert.equal(maskManagedCredential('sk-test-1234567890'), 'sk-t****7890')

  assert.deepEqual(buildCredentialPatch({ action: 'keep', managedApiKey: 'ignored', apiKeyEnv: 'IGNORED' }), {})
  assert.deepEqual(buildCredentialPatch({ action: 'managed', managedApiKey: 'sk-valid-key-0001' }), { managedApiKey: 'sk-valid-key-0001' })
  assert.throws(() => buildCredentialPatch({ action: 'managed', managedApiKey: 'has space' }))
  assert.throws(() => buildCredentialPatch({ action: 'managed', managedApiKey: '' }))

  assert.deepEqual(buildCredentialPatch({ action: 'env', apiKeyEnv: '  DEEPSEEK_API_KEY  ' }), { apiKeyEnv: 'DEEPSEEK_API_KEY' })
  assert.deepEqual(buildCredentialPatch({ action: 'clear', currentMode: 'managed' }), { clearManagedApiKey: true })
  assert.deepEqual(buildCredentialPatch({ action: 'clear', currentMode: 'env' }), { apiKeyEnv: '' })

  const m = formatCredentialSummary({ credentialMode: 'managed', credentialMask: 'sk-a****9999', credentialKeyVersion: 'v1' }, false)
  assert.equal(m.badgeLabel, '托管 Key')
  assert.equal(m.detail, 'sk-a****9999 (v1)')
  const inh = formatCredentialSummary({ credentialMode: 'inherit' }, true)
  assert.equal(inh.badgeLabel, '沿用供应商')
})

test('controlApi hydrates mqStatus on session load/refresh and supports live enterprise login & forceConfirm', async t => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  localStorage.setItem('llm_control_mode', 'live')
  const { adminSession, clearAdminSession, controlApi, refreshAdminSession, setAdminMode, setAdminTokens } = await import('../src/api/client.js')
  await setAdminMode('live')

  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    calls.push({ url, method: init?.method || 'GET', credentials: init?.credentials, body: init?.body })
    if (url === '/admin/v1/api/auth/session') {
      return page({
        userId: 'u-sec',
        login: 'ops.sec',
        permissions: ['security', 'accounts', 'audit'],
        timeZone: 'Asia/Shanghai',
        mqStatus: { state: 'degraded_outbox', pendingCount: 30, dailyPendingCount: 30, dailyMaxPending: 1000000, degradedSeconds: 45, acceptingOutbox: true },
      })
    }
    if (url === '/admin/v1/api/auth/identity/providers') {
      return page([{ id: 'feishu-corp', name: '飞书扫码', kind: 'oauth2', preset: 'feishu' }])
    }
    if (url === '/admin/v1/api/auth/identity/oauth2/callback') {
      return page({ sessionToken: 'lgo_from_feishu' })
    }
    if (url === '/admin/v1/api/accounts/directory-sources/wecom-hr/runs') {
      return page({ runId: 'run-new', sourceId: 'wecom-hr', status: 'succeeded', details: { confirmedPreview: 'run-old' } })
    }
    if (url.startsWith('/admin/v1/api/analytics/cost?')) {
      return page({ orgTeamId: 'team-root', orgAttribution: 'current_tree', summary: {}, byTeam: [] })
    }
    if (url.startsWith('/admin/v1/api/accounts/users?page=')) {
      return page({ page: 1, size: 200, total: 2, items: [{ id: 'u-1', login: 'alice' }, { id: 'u-2', login: 'bob' }] })
    }
    if (url.startsWith('/admin/v1/api/accounts/teams?page=')) {
      const p = Number(new URLSearchParams(url.split('?')[1]).get('page'))
      return page({
        page: p,
        size: 200,
        total: 1250,
        items: Array.from({ length: 200 }, (_, i) => ({ id: `t-${p}-${i}`, name: `Dept ${p}-${i}` })),
      })
    }
    if (url.startsWith('/admin/v1/api/billing/native-usage?')) {
      return page([
        {
          request_id: 'req-native-1',
          attempt_id: 'att-1',
          billing_id: 'bill-1',
          endpoint_id: 'ep-video',
          event_kind: 'task_settled',
          sale_status: 'priced',
          sale_amount: '5.00',
          sale_currency: 'CNY',
          observed_at: '2026-12-09T12:00:00Z',
          payload: { publicModel: 'wan2.1-t2v', api: 'video-generation', resultCount: 1, usage: { duration_seconds: 10 } },
        },
      ])
    }
    throw new Error(`Unexpected fetch: ${url}`)
  })

  // Public provider discovery works without token & uses same-origin credentials
  const provs = await controlApi.discoverIdentityProviders()
  assert.equal(provs.length, 1)
  assert.equal(calls.at(-1).credentials, 'same-origin')

  // OAuth2 callback works without prior token
  const cbRes = await controlApi.completeExternalLogin('oauth2', 'feishu-corp', 'st-1', 'code-1')
  assert.equal(cbRes.sessionToken, 'lgo_from_feishu')

  // Session hydration captures mqStatus
  assert.equal(await setAdminTokens('', cbRes.sessionToken), true)
  assert.equal(adminSession.mqStatus?.state, 'degraded_outbox')
  const refreshed = await refreshAdminSession()
  assert.equal(refreshed?.dailyPendingCount, 30)

  // forceConfirm payload forwards runId + configVersion + diffDigest
  const confirmed = await controlApi.triggerDirectoryRun('wecom-hr', {
    dryRun: false,
    forceConfirm: { runId: 'run-old', configVersion: 2, diffDigest: 'sha-xyz' },
  })
  assert.equal(confirmed.details.confirmedPreview, 'run-old')
  const reqBody = JSON.parse(calls.find(c => c.url.endsWith('/wecom-hr/runs')).body)
  assert.deepEqual(reqBody, {
    dryRun: false,
    forceConfirm: { runId: 'run-old', configVersion: 2, diffDigest: 'sha-xyz' },
  })

  // Cost analytics passes orgTeamId once (no duplicate currency param)
  await controlApi.getCostAnalytics({ range: '7d', currency: 'CNY', orgTeamId: 'team-root' })
  const costCall = calls.find(c => c.url.startsWith('/admin/v1/api/analytics/cost?'))
  assert.equal(costCall.url.includes('orgTeamId=team-root'), true)
  assert.equal(costCall.url.split('currency=CNY').length - 1, 1)

  // listUsers & listTeams use bounded pagination (?page=&size=200), stop early or cap at 5 pages with truncated flag
  const users = await controlApi.listUsers()
  assert.equal(users.length, 2)
  assert.equal(users.truncated, false)
  assert.equal(users.total, 2)
  assert.equal(calls.some(c => c.url === '/admin/v1/api/accounts/users?page=1&size=200'), true)
  assert.equal(calls.some(c => c.url === '/admin/v1/api/accounts/users'), false)

  const teams = await controlApi.listTeams()
  assert.equal(teams.length, 1000)
  assert.equal(teams.truncated, true)
  assert.equal(teams.total, 1250)
  const teamPageCalls = calls.filter(c => c.url.startsWith('/admin/v1/api/accounts/teams?page='))
  assert.equal(teamPageCalls.length, 5)
  assert.equal(calls.some(c => c.url === '/admin/v1/api/accounts/teams'), false)

  // listNativeUsage normalizes snake_case array payloads from Live backend
  const nativeRes = await controlApi.listNativeUsage({ requestId: 'req-native-1' })
  assert.equal(nativeRes.total, 1)
  assert.equal(nativeRes.items.length, 1)
  assert.equal(nativeRes.items[0].requestId, 'req-native-1')
  assert.equal(nativeRes.items[0].endpointId, 'ep-video')
  assert.equal(nativeRes.items[0].publicModel, 'wan2.1-t2v')
  assert.equal(nativeRes.items[0].saleAmount, '5.00')
  assert.equal(nativeRes.items[0].usageSummary, 'duration_seconds=10')

  clearAdminSession()
  assert.equal(adminSession.mqStatus, null)

  // Demo mode mirrors backend 409 rejection when attempting forceConfirm on a scheduled run
  await setAdminMode('demo')
  await assert.rejects(
    controlApi.triggerDirectoryRun('feishu-corp', {
      dryRun: false,
      forceConfirm: {
        runId: '99110001-0000-4000-8000-000000000002',
        configVersion: 3,
        diffDigest: 'c4e98b10f571d3aa8e4c2e19a1b04f22b8c1d09f34a2e6c88a71b2d5f0e91a3c',
      },
    }),
    { status: 409 },
  )

  // Demo mode managed key save updates mask/version without retaining plaintext key
  await controlApi.saveCatalog('endpoints', 'ds-pro', { providerId: 'deepseek-official', modelId: 'deepseek-v4-pro', protocols: ['openai-chat'], enabled: true, managedApiKey: 'sk-demo-fake-key-9988' })
  const updatedEp = adminSession.demo.endpoints.find(e => e.id === 'ds-pro')
  assert.equal(updatedEp.credentialMode, 'managed')
  assert.equal(updatedEp.credentialMask, 'sk-d****9988')
  assert.equal('managedApiKey' in updatedEp, false)

  // Demo mode clearing managed key reverts endpoint to inherit
  await controlApi.saveCatalog('endpoints', 'ds-pro', { providerId: 'deepseek-official', modelId: 'deepseek-v4-pro', protocols: ['openai-chat'], enabled: true, clearManagedApiKey: true })
  const clearedEp = adminSession.demo.endpoints.find(e => e.id === 'ds-pro')
  assert.equal(clearedEp.credentialMode, 'inherit')
  assert.equal(clearedEp.credentialMask, null)

  // B11 demo team members pagination, search, and 10k offset guard
  const teamId = adminSession.demo.teams.find(x => x.members?.length)?.id
  const allMembers = await controlApi.listTeamMembers(teamId, { page: 1, size: 10 })
  assert.equal(allMembers.total >= 1, true)
  const searched = await controlApi.listTeamMembers(teamId, { page: 1, size: 10, q: allMembers.items[0].id })
  assert.equal(searched.items.length, 1)
  await assert.rejects(controlApi.listTeamMembers(teamId, { page: 202, size: 50 }), { status: 400 })
})

test('RoutingPolicyView default-pool guard detects missing platform fallback pools and sole-default edits', () => {
  const pools = [
    { id: 'p-1', teamId: '', groupId: '', publicModel: 'deepseek-v4-pro', api: 'openai-chat', businessId: 'support-chat', endpoints: ['ds-pro'] },
    { id: 'p-2', teamId: 'team-a', groupId: '', publicModel: 'deepseek-v4-pro', api: 'openai-chat', businessId: '', endpoints: ['ds-pro'] },
    { id: 'p-3', teamId: '', groupId: '', publicModel: 'claude-3-7-sonnet', api: 'anthropic-messages', businessId: '', endpoints: ['cl-1'] },
    { id: 'p-4', teamId: '', groupId: '', publicModel: 'claude-3-7-sonnet', api: 'anthropic-messages', businessId: 'vip', endpoints: ['cl-2'] },
  ]

  assert.equal(isPlatformDefaultPool(pools[0]), false)
  assert.equal(isPlatformDefaultPool(pools[1]), false) // team-scoped default is NOT platform default
  assert.equal(isPlatformDefaultPool(pools[2]), true)

  assert.equal(hasPlatformDefaultPool(pools, 'deepseek-v4-pro', 'openai-chat'), false)
  assert.equal(hasPlatformDefaultPool(pools, 'claude-3-7-sonnet', 'anthropic-messages'), true)

  const missing = findMissingDefaultPoolGroups(pools)
  assert.equal(missing.length, 1)
  assert.equal(missing[0].publicModel, 'deepseek-v4-pro')
  assert.equal(missing[0].api, 'openai-chat')
  assert.equal(missing[0].namedCount, 1)
  assert.deepEqual(missing[0].sampleEndpoints, ['ds-pro'])

  // Creating a named pool where no platform default exists triggers warning
  assert.equal(
    isNamedPoolMissingPlatformDefault(pools, { publicModel: 'deepseek-v4-pro', api: 'openai-chat', businessId: 'billing-bot', isExisting: false }),
    true,
  )
  // Creating a platform default pool itself (empty businessId) does not trigger warning
  assert.equal(
    isNamedPoolMissingPlatformDefault(pools, { publicModel: 'deepseek-v4-pro', api: 'openai-chat', businessId: '', isExisting: false }),
    false,
  )
  // Creating a named pool when platform default already exists does not trigger warning
  assert.equal(
    isNamedPoolMissingPlatformDefault(pools, { publicModel: 'claude-3-7-sonnet', api: 'anthropic-messages', businessId: 'coding', isExisting: false }),
    false,
  )
  // Editing the sole platform default pool (p-3) into a named pool DOES trigger warning
  assert.equal(
    isNamedPoolMissingPlatformDefault(pools, { id: 'p-3', publicModel: 'claude-3-7-sonnet', api: 'anthropic-messages', businessId: 'vip-2', isExisting: true }),
    true,
  )
})

test('parseOptionalPositiveInt accepts positive integer strings/numbers and rejects empty or invalid input', () => {
  assert.equal(parseOptionalPositiveInt(''), null)
  assert.equal(parseOptionalPositiveInt('   '), null)
  assert.equal(parseOptionalPositiveInt(null), null)
  assert.equal(parseOptionalPositiveInt(undefined), null)
  assert.equal(parseOptionalPositiveInt('0'), null)
  assert.equal(parseOptionalPositiveInt('-10'), null)
  assert.equal(parseOptionalPositiveInt('1.5'), null)
  assert.equal(parseOptionalPositiveInt('64px'), null)
  assert.equal(parseOptionalPositiveInt('64'), 64)
  assert.equal(parseOptionalPositiveInt(' 256 '), 256)
  assert.equal(parseOptionalPositiveInt(1024), 1024)
})

test('resolveDemoModeEnabled & resolveEffectiveMode handle explicit flags and dev/prod defaults', () => {
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: 'true', DEV: false, PROD: true }), true)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: '1', DEV: false, PROD: true }), true)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: ' TRUE ', DEV: false, PROD: true }), true)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: 'false', DEV: true, PROD: false }), false)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: '0', DEV: true, PROD: false }), false)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: ' FALSE ', DEV: true, PROD: false }), false)
  assert.equal(resolveDemoModeEnabled({ DEV: true, PROD: false }), true)
  assert.equal(resolveDemoModeEnabled({ DEV: false, PROD: true }), false)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: '', DEV: false, PROD: true }), false)
  assert.equal(resolveDemoModeEnabled({ VITE_ENABLE_DEMO_MODE: '   ', DEV: true, PROD: false }), true)

  assert.equal(resolveEffectiveMode('demo', false), 'live')
  assert.equal(resolveEffectiveMode(null, false), 'live')
  assert.equal(resolveEffectiveMode('live', false), 'live')
  assert.equal(resolveEffectiveMode('demo', true), 'demo')
  assert.equal(resolveEffectiveMode(null, true), 'demo')
  assert.equal(resolveEffectiveMode('live', true), 'live')
})

test('control client locks live mode without initializing demo state when VITE_ENABLE_DEMO_MODE=false and toggles when true', async () => {
  const prevEnv = process.env.VITE_ENABLE_DEMO_MODE
  try {
    // 1. Disabled: stale localStorage='demo' is ignored & overwritten, demo state stays null, setAdminMode('demo') stays 'live'
    globalThis.localStorage = storage()
    globalThis.sessionStorage = storage()
    localStorage.setItem('llm_control_mode', 'demo')
    process.env.VITE_ENABLE_DEMO_MODE = 'false'
    const locked = await import('../src/api/client.js?demo_switch=off')
    assert.equal(locked.DEMO_MODE_ENABLED, false)
    assert.equal(locked.adminSession.mode, 'live')
    assert.equal(localStorage.getItem('llm_control_mode'), 'live')
    assert.equal(locked.adminSession.signedIn, false)
    assert.equal(locked.adminSession.userId, '')
    assert.equal(locked.adminSession.permissions.length, 0)
    assert.equal(locked.adminSession.demo, null)

    await locked.setAdminMode('demo')
    assert.equal(locked.adminSession.mode, 'live')
    assert.equal(localStorage.getItem('llm_control_mode'), 'live')
    assert.equal(locked.adminSession.signedIn, false)
    assert.equal(locked.adminSession.demo, null)

    // 2. Enabled: allows switching freely between live and demo
    globalThis.localStorage = storage()
    globalThis.sessionStorage = storage()
    localStorage.setItem('llm_control_mode', 'live')
    process.env.VITE_ENABLE_DEMO_MODE = 'true'
    const enabled = await import('../src/api/client.js?demo_switch=on')
    assert.equal(enabled.DEMO_MODE_ENABLED, true)
    assert.equal(enabled.adminSession.mode, 'live')
    assert.equal(enabled.adminSession.signedIn, false)
    assert.ok(enabled.adminSession.demo)

    await enabled.setAdminMode('demo')
    assert.equal(enabled.adminSession.mode, 'demo')
    assert.equal(localStorage.getItem('llm_control_mode'), 'demo')
    assert.equal(enabled.adminSession.signedIn, true)
    assert.equal(enabled.adminSession.login, 'ops.root')

    await enabled.setAdminMode('live')
    assert.equal(enabled.adminSession.mode, 'live')
    assert.equal(localStorage.getItem('llm_control_mode'), 'live')
    assert.equal(enabled.adminSession.signedIn, false)
  } finally {
    if (prevEnv === undefined) delete process.env.VITE_ENABLE_DEMO_MODE
    else process.env.VITE_ENABLE_DEMO_MODE = prevEnv
  }
})

test('control views enforce safe playground default and surface operator context tips', () => {
  const playgroundSrc = readFileSync(new URL('../src/views/PlaygroundOpsView.vue', import.meta.url), 'utf8')
  assert.equal(playgroundSrc.includes('role_developer: false,'), true)
  assert.equal(playgroundSrc.includes('role_developer: true,'), false)
  assert.equal(playgroundSrc.includes('本地 profile 校验会直接返回 400'), true)

  const accountsSrc = readFileSync(new URL('../src/views/AccountsView.vue', import.meta.url), 'utf8')
  assert.equal(accountsSrc.includes("import ContextTip from '../../../common-fe/src/components/ContextTip.vue'"), true)
  assert.equal(accountsSrc.includes('"-1"'), true)
  assert.equal(accountsSrc.includes('预付同级的严格参数校验与预算冻结'), true)
  assert.equal(accountsSrc.includes('Claude Code / Codex CLI / OpenCode / WorkBuddy'), true)

  const billingSrc = [
    '../src/views/BillingOpsView.vue',
    '../src/components/billing/TaskTabs.vue',
  ].map(path => readFileSync(new URL(path, import.meta.url), 'utf8')).join('\n')
  assert.equal(billingSrc.includes('应收金额超过本次冻结金额时，系统保留冻结。'), true)
  assert.equal(billingSrc.includes('普通文本请求即使输入或输出 Token 超限，只要计量完整、凭证一致且应收不超过冻结金额，就会按实结算并释放差额。'), true)
  assert.equal(billingSrc.includes('task-id-ell'), true)
})

test('formatNativeUsageSummary formats nested usage objects and arrays without [object Object]', () => {
  assert.equal(formatNativeUsageSummary(null), '')
  assert.equal(formatNativeUsageSummary({ duration_seconds: 10 }), 'duration_seconds=10')

  const realtimeSummary = formatNativeUsageSummary({
    input_tokens: 37,
    output_tokens: 13,
    total_tokens: 50,
    input_tokens_details: { text_tokens: 30, audio_tokens: 7 },
    output_tokens_details: { text_tokens: 3, audio_tokens: 10 },
  })
  assert.equal(realtimeSummary.includes('[object Object]'), false)
  assert.equal(realtimeSummary.includes('input_tokens_details={text_tokens: 30, audio_tokens: 7}'), true)
  assert.equal(realtimeSummary.includes('output_tokens_details={text_tokens: 3, audio_tokens: 10}'), true)

  const asrSummary = formatNativeUsageSummary({
    calls: 1,
    reported: {
      prompt_tokens: 74,
      completion_tokens: 2,
      prompt_tokens_details: { cached_tokens: 0 },
      total_tokens: 76,
    },
    sizes: ['1024x1024'],
  })
  assert.equal(asrSummary.includes('[object Object]'), false)
  assert.equal(asrSummary.includes('calls=1'), true)
  assert.equal(asrSummary.includes('prompt_tokens_details: {cached_tokens: 0}'), true)
  assert.equal(asrSummary.includes('sizes=[1024x1024]'), true)
})
