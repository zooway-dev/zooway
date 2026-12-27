import assert from 'node:assert/strict'
import test from 'node:test'
import { featureIndex, rejectSearch, searchFeatures, searchRequestId, searchShortcut } from '../src/utils/featureSearch.js'

const id = '01abcd78-1456-789a-abcd-0123456789ab'

test('feature search ranks exact titles, prefixes and substrings in permitted menu order', () => {
  const groups = [
    { title: '', items: [{ id: 'b', label: '售后账单' }, { id: 'a', label: '账单列表' }, { id: 'c', label: '账单查询' }] },
    { title: '成本中心', items: [{ id: 'billing.requests', label: '全部账单' }, { id: 'b', label: '售后账单' }] },
    { title: '站点配置', items: [{ id: 'observability', label: '全链路诊断', unavailable: true }] },
  ]
  const index = featureIndex(groups)
  const matches = term => searchFeatures(index, term).map(hit => hit.item.id)
  assert.deepEqual(matches('账单'), ['billing.requests', 'a', 'c', 'b'])
  for (const term of [' Billing ', 'All bills', '成本中心']) assert.deepEqual(matches(term), ['billing.requests'])
  for (const term of ['', '  ', 'trace', '全链路诊断', '站点配置', 'observability']) assert.deepEqual(matches(term), [])
})

test('English menus resolve Chinese titles and aliases without a hidden-page fallback', () => {
  const index = featureIndex([{ title: 'Models', items: [
    { id: 'catalog.endpoints', label: 'Connected models', tab: 'endpoints' },
    { id: 'catalog.models', label: 'Model', tab: 'models' },
  ] }])
  for (const term of ['模型与渠道', '接入模型', 'endpoint', 'connected MODELS']) {
    assert.equal(searchFeatures(index, term)[0].item.tab, 'endpoints')
  }
  assert.equal(searchFeatures(index, '模型型号')[0].item.tab, 'models')
  assert.deepEqual(searchFeatures(index, 'billing'), [])
})

test('request shortcuts accept one canonical GatewayRequestId or one matching header only', () => {
  for (const variant of '89ab') {
    const value = id.slice(0, 19) + variant + id.slice(20)
    for (const input of [value, 'X-Request-Id: ' + value, '  x-request-ID:\t' + value + ' ']) {
      assert.equal(searchRequestId(input), value)
    }
  }
  for (const input of [id.toUpperCase(), id.slice(1), id + 'a', id.replace('789a', '489a'),
    id.replace('-abcd-', '-cbcd-'), id.replace('-', '_'), id.replace('d', '-'), id.slice(0, 35) + 'g',
    'request=' + id, 'GET / ' + id, 'X-Request-Id:' + id + '\n', id + '\r' + id,
    'X-Request-Id:' + id + ' X-Request-Id:' + id]) assert.equal(searchRequestId(input), '', input)
  const known = [{ requestId: 'req_example' }]
  assert.equal(searchRequestId('req_example'), '')
  assert.equal(searchRequestId('req_unknown', known), '')
  assert.equal(searchRequestId('X-Request-Id: req_example', known), 'req_example')
  for (const input of ['sk-placeholder', 'lgo_example', 'lgs_example', 'Bearer example', 'a'.repeat(129), 'a\nb']) {
    assert.equal(rejectSearch(input), true)
    assert.equal(searchRequestId(input, [{ requestId: input }]), '')
  }
})

test('Ctrl/Command K leaves inputs, composition, repeats and handled events untouched', () => {
  const event = { key: 'k', ctrlKey: true, metaKey: false }
  assert.equal(searchShortcut(event), true)
  assert.equal(searchShortcut({ ...event, key: 'K', ctrlKey: false, metaKey: true }), true)
  for (const override of [{ repeat: true }, { defaultPrevented: true }, { keyCode: 229 }, { isComposing: true },
    { altKey: true }, { shiftKey: true }, { ctrlKey: false }, { metaKey: true }, { key: 'j' },
    { target: { isContentEditable: true } }, { target: { closest: () => ({}) } }]) {
    assert.equal(searchShortcut({ ...event, ...override }), false)
  }
})
