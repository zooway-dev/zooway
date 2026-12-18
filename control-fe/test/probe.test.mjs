import assert from 'node:assert/strict'
import { test } from 'node:test'
import { localProbe, probeLabel, probeSummary } from '../src/utils/probe.js'

test('old and new local blocks do not count as supplier failures', () => {
  const old = { field: 'image_url', capability: 'vision', localProfile: 'prepaid-single-text-generation', status: 'fail', supported: false }
  assert.equal(localProbe(old), true)
  assert.equal(probeLabel(old), '图片理解')
  const summary = probeSummary([old, { status: 'blocked' }, { status: 'ignored' }, { status: 'pass' }, { status: 'fail' }])
  assert.deepEqual(summary, { passed: false, text: '1 项上游报错 · 2 项本地拦截 · 1 项效果未确认' })
  assert.equal(probeSummary([old]).text, '1 项本地拦截')
  assert.equal(probeSummary([]).passed, false)
  assert.equal(probeSummary([{ status: 'pass' }]).passed, true)
  assert.notEqual(probeLabel({ field: 'tools' }), probeLabel({ field: 'tool_choice.function' }))
})
