import assert from 'node:assert/strict'
import { test } from 'node:test'
import {
  assembleInferenceAttempts,
  buildDayWindow,
  calendarPresetRange,
  createRelativeRange,
  formatCount,
  formatDecimalMoney,
  formatDurationMs,
  formatChargeMoney,
  formatSummaryMoney,
  formatExactDecimal,
  formatNativeMetric,
  formatPctRatio,
  formatPriceRate,
  isEpochDate,
  isHigherPrecision,
  resolveModelApiUrls,
  resolveTimeRange,
  shiftTimeRange,
  zonedDateTimeToIso,
} from '../src/utils/format.js'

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

test('financial decimals preserve distinct trailing digits and distinguish -1 from 0', () => {
  const a = '-1.5260000000000000002'
  const b = '-1.5260000000000000004'
  assert.notEqual(formatExactDecimal(a, 'CNY'), formatExactDecimal(b, 'CNY'))
  assert.equal(formatExactDecimal(a, 'CNY'), '-¥1.5260000000000000002')
  assert.equal(formatExactDecimal(b, 'CNY'), '-¥1.5260000000000000004')
  assert.equal(isHigherPrecision(a, 4), true)
  assert.equal(isHigherPrecision('12.3400', 4), false)
  assert.equal(formatDecimalMoney(a, 'CNY', { minFrac: 2, maxFrac: 4 }), '-¥1.526')

  assert.equal(formatPriceRate('-1', 'CNY'), '未配置')
  assert.equal(formatPriceRate(null, 'CNY'), '未配置')
  assert.equal(formatPriceRate('0', 'CNY'), '免费')
  assert.equal(formatPriceRate('0.0000', 'USD'), '免费')
  assert.equal(formatPriceRate('0.1250000000000000007', 'USD'), '$0.1250000000000000007')
})

test('sentinels distinguish -1 unknown from real 0 and detect 1970-01-01 epoch date', () => {
  assert.equal(formatCount(-1), '未知')
  assert.equal(formatCount(0), '0')
  assert.equal(formatDurationMs(-1), '未知')
  assert.equal(formatDurationMs(0), '0 ms')
  assert.equal(formatPctRatio(-1), '未知')
  assert.equal(formatPctRatio(0), '0.00%')
  assert.equal(isEpochDate('1970-01-01'), true)
  assert.equal(isEpochDate('1970-01-01T00:00:00Z'), true)
  assert.equal(isEpochDate('2026-03-15'), false)
})

test('deployment timezone windows build half-open [from, to) ranges with offsets', () => {
  const sh = buildDayWindow('2026-05-01', '2026-05-07', 'Asia/Shanghai')
  assert.equal(sh.days, 7)
  assert.equal(sh.from, '2026-05-01T00:00:00+08:00')
  assert.equal(sh.to, '2026-05-08T00:00:00+08:00')

  const utc = buildDayWindow('2026-05-01', '2026-05-01', 'UTC')
  assert.equal(utc.days, 1)
  assert.equal(utc.from, '2026-05-01T00:00:00+00:00')
  assert.equal(utc.to, '2026-05-02T00:00:00+00:00')
})

test('resolveModelApiUrls normalizes same-origin, root domain, and custom subpath prefixes', () => {
  const same = resolveModelApiUrls('/gateway/', 'https://portal.acme.test')
  assert.equal(same.v1, 'https://portal.acme.test/gateway/v1')
  assert.equal(same.rootNoSlash, 'https://portal.acme.test/gateway')
  assert.equal(same.geminiModels, 'https://portal.acme.test/gateway/v1beta/models')
  assert.equal(same.realtimeWs, 'wss://portal.acme.test/gateway/v1/realtime')

  const root = resolveModelApiUrls('https://api.acme.test/', 'https://portal.acme.test')
  assert.equal(root.v1, 'https://api.acme.test/v1')
  assert.equal(root.chatCompletions, 'https://api.acme.test/v1/chat/completions')

  const sub = resolveModelApiUrls('https://gw.acme.test/llm/edge', 'https://portal.acme.test')
  assert.equal(sub.v1, 'https://gw.acme.test/llm/edge/v1')
  assert.equal(sub.messages, 'https://gw.acme.test/llm/edge/v1/messages')
})

test('assembleInferenceAttempts merges sse_answer append/replace parts across candidates and falls back to sse_chunk', () => {
  const attempts = assembleInferenceAttempts([
    {
      attemptId: 'att-1',
      event: 'sse_answer',
      payload: {
        partIndex: 0,
        ttftMs: 210,
        parts: [
          { type: 'reasoning', at: 'choices/0/reasoning', op: 'append', value: 'think ' },
          { type: 'text', at: 'choices/0/text', op: 'append', value: 'Hello ' },
          { type: 'text', at: 'choices/1/text', op: 'append', value: 'draft' },
        ],
      },
    },
    {
      attemptId: 'att-1',
      event: 'sse_answer',
      payload: {
        partIndex: 1,
        final: true,
        interrupted: false,
        downstreamDetached: true,
        finishReasons: { '0': 'stop', '1': 'length' },
        parts: [
          { type: 'reasoning', at: 'choices/0/reasoning', op: 'append', value: 'done' },
          { type: 'text', at: 'choices/0/text', op: 'append', value: 'world!' },
          { type: 'text', at: 'choices/1/text', op: 'replace', value: 'authoritative snapshot' },
        ],
      },
    },
    {
      attemptId: 'att-legacy',
      event: 'sse_chunk',
      sseDelta: 'legacy-',
    },
    {
      attemptId: 'att-legacy',
      event: 'sse_chunk',
      sseDelta: 'text',
    },
  ])

  assert.equal(attempts.length, 2)
  const first = attempts[0]
  assert.equal(first.mode, 'sse_answer')
  assert.equal(first.downstreamDetached, true)
  assert.equal(first.ttftMs, 210)
  assert.deepEqual(first.finishReasons, { '0': 'stop', '1': 'length' })
  assert.equal(first.candidates.length, 2)
  assert.equal(first.candidates[0].parts.find(p => p.type === 'reasoning')?.value, 'think done')
  assert.equal(first.candidates[0].parts.find(p => p.type === 'text')?.value, 'Hello world!')
  assert.equal(first.candidates[1].parts[0].value, 'authoritative snapshot')

  const legacy = attempts[1]
  assert.equal(legacy.mode, 'sse_chunk')
  assert.equal(legacy.chunkText, 'legacy-text')
})

test('Grafana-style absolute time ranges handle timezone conversion, calendar presets, and shifting', () => {
  const iso = zonedDateTimeToIso('2026-12-01T09:30', 'Asia/Shanghai')
  assert.equal(iso, '2026-12-01T09:30:00+08:00')

  const fixedNow = new Date('2026-12-03T08:15:00+08:00')
  const twoDays = calendarPresetRange('day_before_to_yesterday', 'Asia/Shanghai', fixedNow)
  assert.equal(twoDays.mode, 'absolute')
  assert.equal(twoDays.startLocal, '2026-12-01T00:00')
  assert.equal(twoDays.endLocal, '2026-12-03T00:00')
  const resolved = resolveTimeRange(twoDays, { timeZone: 'Asia/Shanghai', now: fixedNow })
  assert.equal(resolved.from, '2026-12-01T00:00:00+08:00')
  assert.equal(resolved.to, '2026-12-03T00:00:00+08:00')
  assert.equal(resolved.days, 2)

  const rel = createRelativeRange('6h', 'Asia/Shanghai', fixedNow)
  const shiftedBack = shiftTimeRange(rel, -1, { timeZone: 'Asia/Shanghai', now: fixedNow })
  assert.equal(shiftedBack.mode, 'absolute')
  assert.equal(shiftedBack.endLocal, '2026-12-03T02:15')
  assert.equal(shiftedBack.startLocal, '2026-12-02T20:15')
})
