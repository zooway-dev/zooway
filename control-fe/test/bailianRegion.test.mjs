import assert from 'node:assert/strict'
import { test } from 'node:test'
import { bailianLocation, bailianOrigin, bailianRegions, selectBailianRegion } from '../src/utils/bailian.js'
import { buildCredentialPatch } from '../src/utils/format.js'

test('Bailian workspace and shared hosts round-trip without reclassifying a compatible provider', () => {
  for (const region of bailianRegions) {
    const provider = { id: 'bailian.account', baseUrl: bailianOrigin(region, 'studio-1') }
    assert.equal(provider.baseUrl, `https://studio-1.${region.code}.maas.aliyuncs.com`)
    assert.deepEqual(bailianLocation(provider), { region, workspace: 'studio-1' })
    if (region.shared) {
      provider.baseUrl = bailianOrigin(region, '')
      assert.deepEqual(bailianLocation(provider), { region, workspace: '' })
    } else {
      assert.throws(() => bailianOrigin(region, ''), error => error.message.includes('业务空间 ID'))
    }
  }
  const baseUrl = 'https://dashscope.aliyuncs.com'
  assert.equal(bailianLocation({ publicModel: 'sample' }), null)
  assert.equal(bailianLocation({ id: 'bailian-beijing', baseUrl }).region.code, 'cn-beijing')
  assert.equal(bailianLocation({ id: 'bailian-beijing', baseUrl: '' }), null)
  assert.equal(bailianLocation({ id: 'bailian-compat', baseUrl }), null)
  for (const id of ['bad.host', 'bad/workspace', '-test', 'test-', 'x'.repeat(64)]) {
    assert.throws(() => bailianOrigin(bailianRegions[0], id), error => error.message.includes('业务空间 ID'))
  }
})

test('changing region clears both key sources and saves only the selected workspace through the catalog client', async t => {
  const memory = { getItem: () => null, setItem() {}, removeItem() {} }
  globalThis.localStorage = memory
  globalThis.sessionStorage = memory
  const { adminSession, controlApi } = await import('../src/api/client.js')
  adminSession.mode = 'live'
  adminSession.catalogToken = 'fixture-session'
  const form = { name: '' }
  selectBailianRegion(form, bailianRegions.find(r => r.code === 'cn-beijing'))
  Object.assign(form, { workspace: 'old', apiKeyEnv: 'BJ_FIXTURE', managedApiKey: 'old-fixture' })
  selectBailianRegion(form, bailianRegions.find(r => r.code === 'ap-southeast-1'))
  assert.equal(form.managedApiKey, '')
  assert.equal(form.apiKeyEnv, '')
  assert.equal(form.workspace, '')
  assert.equal(form.name, '阿里云百炼（新加坡）')
  let saved
  t.mock.method(globalThis, 'fetch', async (url, init) => {
    if (init.method === 'PUT') {
      assert.equal(url, '/admin/v1/api/catalog/providers/bailian.ap-southeast-1')
      const body = JSON.parse(init.body)
      assert.equal(body.baseUrl, 'https://sg-one.ap-southeast-1.maas.aliyuncs.com')
      assert.equal(body.apiKeyEnv, 'SG_FIXTURE')
      assert.ok(!Object.hasOwn(body, 'managedApiKey'))
      saved = { id: form.id, ...body }
      return Response.json({ code: 200, data: null, message: '' })
    }
    assert.equal(url, '/admin/v1/api/catalog/providers')
    return Response.json({ code: 200, data: [saved], message: '' })
  })
  await controlApi.saveCatalog('providers', form.id, {
    name: form.name, baseUrl: bailianOrigin(form.region, 'sg-one'),
    ...buildCredentialPatch({ action: 'env', apiKeyEnv: 'SG_FIXTURE' }),
  })
  const [row] = await controlApi.listCatalog('providers')
  assert.deepEqual(bailianLocation(row), { region: form.region, workspace: 'sg-one' })
  // Returning to the generic provider form follows the same first-use default.
  Object.assign(form, { credAction: 'env', apiKeyEnv: 'SG_FIXTURE', managedApiKey: '<temporary>' })
  selectBailianRegion(form, null)
  assert.equal(form.credAction, 'managed')
  assert.equal(form.apiKeyEnv, '')
  assert.equal(form.managedApiKey, '')
  assert.equal(form.region, null)
})
