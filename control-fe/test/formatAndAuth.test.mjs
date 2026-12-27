import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  alignToTenSecondsIso,
  assembleInferenceAttempts,
  buildDayWindow,
  buildTenSecondWindow,
  calendarPresetRange,
  createRelativeRange,
  formatChargeMoney,
  formatSummaryMoney,
  formatDecimalMoney,
  formatExactDecimal,
  formatNativeMetric,
  formatPriceRate,
  formatTokenLimit,
  parseTokenLimit,
  tokenLimitDraft,
  resolveTimeRange,
  shiftTimeRange,
  zonedDateTimeToIso,
} from '../src/utils/format.js'

test('列表兼容两种 K 口径，输入单位固定 1024，切换绝不改变原始整数', () => {
  for (const [value, label] of [[0, '0'], [1025, '1025'], [131072, '128K'], [128000, '128K'], [1000000, '1000K'], [393216, '384K']]) {
    assert.equal(formatTokenLimit(value), label)
    assert.equal(formatTokenLimit(String(value)), label)
  }
  for (const value of [-1, '-1', null, undefined, '', NaN, Infinity, 0.5]) assert.equal(formatTokenLimit(value, '?'), '?')
  for (const value of [1, 1023, 1024, 1025, 128000, 131072, 393216, 1000000, Number.MAX_SAFE_INTEGER]) {
    for (const kilo of [false, true]) assert.equal(parseTokenLimit(tokenLimitDraft(value, kilo), kilo), String(value))
  }
  assert.equal(tokenLimitDraft('128000', true), '125')
  assert.equal(tokenLimitDraft('1025', true), '1.0009765625')
  assert.equal(parseTokenLimit('1.5', true), '1536')
  assert.equal(parseTokenLimit('0.000976562500', true), '1')
  assert.equal(parseTokenLimit('1.5', false), null)
  assert.equal(parseTokenLimit(' ', true), '')
  for (const value of ['0', '-1', '1e3', '3.4.5', '0.1', '10000000000000000', '9'.repeat(4096)]) {
    assert.equal(parseTokenLimit(value, true), null)
  }
})

test('汇总按分显示，单笔在万分之一以下保留两位有效数字，临界值按原文判断', () => {
  const cases = [
    ['0', '¥0.00', '¥0.00'],
    ['-0.000000', '¥0.00', '¥0.00'],
    ['999.58506832', '¥999.59', '¥999.5851'],
    ['0.41493168', '¥0.41', '¥0.4149'],
    ['-1.526', '-¥1.53', '-¥1.526'],
    ['0.01', '¥0.01', '¥0.01'],
    ['0.004', '< ¥0.01', '¥0.004'],
    ['-0.004', '> -¥0.01', '-¥0.004'],
    ['0.009999999999999999999999', '< ¥0.01', '¥0.01'],
    ['0.2400', '¥0.24', '¥0.24'],
    ['0.0053028', '< ¥0.01', '¥0.0053'],
    ['0.0001782', '< ¥0.01', '¥0.0002'],
    ['0.0001', '< ¥0.01', '¥0.0001'],
    ['0.00007620', '< ¥0.01', '¥0.000076'],
    ['0.00006350', '< ¥0.01', '¥0.000064'],
    ['0.00000180', '< ¥0.01', '¥0.0000018'],
    ['0.0000999', '< ¥0.01', '¥0.0001'],
    ['-0.0000995', '> -¥0.01', '-¥0.0001'],
    ['-0.00000105', '> -¥0.01', '-¥0.0000011'],
    ['0.00006349999999999999999', '< ¥0.01', '¥0.000063'],
    ['1.005', '¥1.01', '¥1.005'],
    ['1.23445', '¥1.23', '¥1.2345'],
    ['999999999999999999.99995', '¥1,000,000,000,000,000,000.00', '¥1,000,000,000,000,000,000.00'],
  ]
  for (const [raw, total, charge] of cases) {
    assert.equal(formatSummaryMoney(raw), total, raw)
    assert.equal(formatChargeMoney(raw), charge, raw)
  }
  assert.equal(formatSummaryMoney('-0.0001', 'USD'), '> -$0.01')
  assert.equal(formatChargeMoney('0.00007620', 'USD'), '$0.000076')
  assert.equal(formatSummaryMoney('1.245', 'EUR'), 'EUR 1.25')
})

test('极长有效位、未知金额、真实负一和原文精度互不干扰', () => {
  for (const format of [formatSummaryMoney, formatChargeMoney]) {
    for (const unknown of [null, undefined, '', -1, '-1.00', '-1.00000000']) assert.equal(format(unknown), '—')
    assert.equal(format('-1', 'CNY', { sentinelUnknown: false }), '-¥1.00')
    assert.equal(format('-1.00000000000000000001'), '-¥1.00')
  }
  const zeros = '0'.repeat(1200)
  assert.equal(formatSummaryMoney('0.' + zeros + '125'), '< ¥0.01')
  assert.equal(formatChargeMoney('0.' + zeros + '125'), '¥0.' + zeros + '13')
  assert.equal(formatChargeMoney('0.' + zeros + '104'), '¥0.' + zeros + '1')
  const huge = '123'.repeat(400)
  const grouped = '123' + ',123'.repeat(399)
  assert.equal(formatSummaryMoney(huge + '.014999999999999999'), '¥' + grouped + '.01')
  assert.equal(formatChargeMoney(huge + '.014999999999999999'), '¥' + grouped + '.015')
  assert.equal(formatExactDecimal('0.0000762000', 'CNY'), '¥0.0000762000')
  assert.equal(formatDecimalMoney('0.0000762000'), '¥0.0000762')
})

test('原生费项显示中文，保留计费档位和自定义键', () => {
  const expected = {
    textInput: '文本输入', audioInput: '音频输入', textOutput: '文本输出', audioOutput: '音频输出',
    cachedTextInput: '文本缓存命中', cachedAudioInput: '音频缓存命中', videoInputImage: '视频输入图片',
    'videoOutputTokens.withVideo': '视频输出 Token（含视频输入）', 'videoOutputTokens.withoutVideo': '视频输出 Token（无视频输入）',
    'videoSecond.720p': '生成视频 720p', 'imageInput.qima_input_2k': '千问 2K 输入图片', 'imageOutput.custom': '输出图片 custom',
    'flex.cacheHit': '弹性档 · 缓存命中', 'fast.output': '快速档 · 输出', 'scale.cacheWrite1h': '保障包 · 缓存写入（1 小时）',
    'fast.custom': 'fast.custom', 'vendor.audio': 'vendor.audio', searchCall: '联网搜索',
  }
  for (const [key, name] of Object.entries(expected)) assert.equal(formatNativeMetric(key), name)
})

function page(data, code = 200, message = '') {
  return Response.json({ code, data, message }, { headers: { 'X-Request-Id': 'req-test-7scope' } })
}

function storage() {
  const values = new Map()
  return { getItem: k => values.get(k) ?? null, setItem: (k, v) => values.set(k, v), removeItem: k => values.delete(k) }
}

test('control decimal helpers keep exact trailing digits and handle -1/0 rates', () => {
  assert.equal(formatExactDecimal('-1.5260000000000000002', 'CNY'), '-¥1.5260000000000000002')
  assert.equal(formatExactDecimal('-1.5260000000000000004', 'CNY'), '-¥1.5260000000000000004')
  assert.equal(formatPriceRate('-1', 'CNY'), '未配置')
  assert.equal(formatPriceRate('0', 'CNY'), '免费')
})

test('10-second rate window aligns timestamps to exact 10s boundaries', () => {
  const iso = alignToTenSecondsIso(Date.parse('2026-05-01T08:00:17.842Z'))
  assert.equal(iso, '2026-05-01T08:00:10.000Z')
  const win = buildTenSecondWindow(15)
  assert.equal(Date.parse(win.from) % 10000, 0)
  assert.equal(Date.parse(win.to) % 10000, 0)
  assert.equal(Date.parse(win.to) - Date.parse(win.from), 15 * 60_000)

  const dayWin = buildDayWindow('2026-05-01', '2026-05-03', 'Asia/Shanghai')
  assert.equal(dayWin.days, 3)
  assert.equal(dayWin.from, '2026-05-01T00:00:00+08:00')
  assert.equal(dayWin.to, '2026-05-04T00:00:00+08:00')
})

test('assembleInferenceAttempts collects send_to_provider outbound events alongside sse_answer', () => {
  const res = assembleInferenceAttempts([
    { attemptId: 'att-9', event: 'send_to_provider', captureStatus: 'verified', complete: true, outboundChanges: { stripped: ['user'] } },
    { attemptId: 'att-9', event: 'sse_answer', payload: { partIndex: 0, final: true, parts: [{ type: 'text', at: 'choices/0', op: 'append', value: 'ok' }] } },
  ])
  assert.equal(res.length, 1)
  assert.equal(res[0].outboundEvents.length, 1)
  assert.equal(res[0].outboundEvents[0].captureStatus, 'verified')
  assert.equal(res[0].candidates[0].parts[0].value, 'ok')
})

test('all 7 single-scope operators are admitted in live mode and checked by hasPerm/hasAnyPerm', async t => {
  globalThis.localStorage = storage()
  globalThis.sessionStorage = storage()
  localStorage.setItem('llm_control_mode', 'live')
  const { adminSession, clearAdminSession, hasAnyPerm, hasPerm, setAdminMode, setAdminTokens } = await import('../src/api/client.js')
  await setAdminMode('live')

  const singleScopes = ['catalog', 'accounts', 'security', 'pricing', 'finance', 'audit', 'operations']
  t.mock.method(globalThis, 'fetch', async (path, init) => {
    assert.equal(path, '/admin/v1/api/auth/session')
    const tok = init.headers.Authorization.slice(7)
    if (tok === 'empty-role') {
      return page({ userId: 'u-empty', login: 'nobody', catalog: false, accounts: false, permissions: [] })
    }
    return page({
      userId: `u-${tok}`,
      login: `op.${tok}`,
      catalog: tok === 'catalog',
      accounts: tok === 'accounts',
      permissions: [tok],
      timeZone: 'Asia/Shanghai',
    })
  })

  for (const scope of singleScopes) {
    clearAdminSession()
    assert.equal(await setAdminTokens('', scope), true)
    assert.equal(adminSession.signedIn, true)
    assert.equal(hasPerm(scope), true)
    assert.equal(hasAnyPerm([scope, 'nonexistent']), true)
    const other = singleScopes.find(s => s !== scope)
    assert.equal(hasPerm(other), false)
  }

  clearAdminSession()
  await assert.rejects(setAdminTokens('', 'empty-role'), { status: 401 })
  assert.equal(adminSession.signedIn, false)
})

test('control Grafana-style time ranges resolve exact offsets, 10s alignment, and window shifting', () => {
  assert.equal(zonedDateTimeToIso('2026-12-01T14:25:17', 'Asia/Shanghai'), '2026-12-01T14:25:17+08:00')

  const fixedNow = new Date('2026-12-03T10:00:00+08:00')
  const yest = calendarPresetRange('yesterday', 'Asia/Shanghai', fixedNow)
  const res = resolveTimeRange(yest, { timeZone: 'Asia/Shanghai', now: fixedNow })
  assert.equal(res.from, '2026-12-02T00:00:00+08:00')
  assert.equal(res.to, '2026-12-03T00:00:00+08:00')
  assert.equal(res.hours, 24)

  const aligned = resolveTimeRange(
    { mode: 'absolute', startLocal: '2026-12-02T10:00:17', endLocal: '2026-12-02T10:30:29' },
    { timeZone: 'Asia/Shanghai', alignSeconds: 10 },
  )
  assert.equal(Date.parse(aligned.from) % 10000, 0)
  assert.equal(Date.parse(aligned.to) % 10000, 0)

  const rel24 = createRelativeRange('24h', 'Asia/Shanghai', fixedNow)
  const prev = shiftTimeRange(rel24, -1, { timeZone: 'Asia/Shanghai', now: fixedNow })
  assert.equal(prev.mode, 'absolute')
  assert.equal(prev.startLocal, '2026-12-01T10:00')
  assert.equal(prev.endLocal, '2026-12-02T10:00')
})
