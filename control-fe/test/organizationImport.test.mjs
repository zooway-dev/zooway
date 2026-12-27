import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createAccountsApi } from '../src/api/accounts.js'

function fixture() {
  const demo = {
    teams: [],
    publications: [
      { publicModel: 'everyone', active: true, openToAllTeams: true, endpoints: [{ endpointId: 'fixture' }] },
      { publicModel: 'restricted', active: true, openToAllTeams: true, groupIds: ['another-group'], endpoints: [{ endpointId: 'fixture' }] },
      { publicModel: 'private', active: true, openToAllTeams: false, endpoints: [{ endpointId: 'fixture' }] },
    ],
    endpoints: [{ id: 'fixture', enabled: true, approvedProtocols: ['openai-chat'] }],
  }
  const adminSession = { mode: 'demo', demo, sitePreset: 'internal' }
  const api = createAccountsApi({ adminSession, hasPerm: () => true, liveRequest() { assert.fail('unexpected network request') } })
  return { adminSession, api, teams: demo.teams }
}

test('CSV previews and commits explicit internal departments without changing other teams or model grants', async () => {
  const { api, teams } = fixture()
  const raw = [
    'type,externalSourceId,externalDeptId,parentExternalDeptId,name,internalUse',
    'team,hr,child,parent,"Engineering, lab",true',
    'team,hr,parent,,Division,',
  ].join('\r\n')
  const preview = await api.importOrganization(raw, { format: 'csv' })
  assert.deepEqual(preview.items.map(row => [row.internalUse, row.billingMode]), [[true, 'POSTPAID'], [false, 'PREPAID']])
  assert.equal(teams.length, 0)
  const result = await api.importOrganization(raw, { format: 'csv', dryRun: false })
  const child = await api.getTeam(result.items[0].id)
  assert.equal(child.parentTeamId, result.items[1].id)
  assert.equal(child.name, 'Engineering, lab')
  assert.equal(child.wallet, null)
  assert.deepEqual(child.models, [])
  assert.deepEqual(child.effectiveModels, ['everyone'])
  assert.equal(teams[1].wallet.balance, '0')
  const replay = await api.importOrganization(raw, { format: 'csv', dryRun: false })
  assert.equal(teams.length, 2)
  assert.deepEqual(replay.items.map(row => row.id), result.items.map(row => row.id))
  assert.ok(replay.items.every(row => !row.changed))
})

test('only a new team row on an internal site can request the exemption and failed imports leave no partial writes', async () => {
  const { api, teams, adminSession } = fixture()
  const team = { type: 'team', externalSourceId: 'hr', externalDeptId: 'platform', name: 'Platform', internalUse: true }
  const commit = items => api.importOrganization({ items }, { dryRun: false })
  await api.importOrganization([team])
  adminSession.sitePreset = 'full'
  await assert.rejects(commit([team]))
  adminSession.sitePreset = 'internal'
  for (const invalid of [{ billingMode: 'PREPAID' }, { internalUse: 'yes' }, { creditLimit: '1' }, { type: 'member' }]) {
    await assert.rejects(commit([team, { ...team, externalDeptId: 'bad', ...invalid }]))
    assert.equal(teams.length, 0)
  }
  const result = await commit([team])
  assert.equal(result.items[0].internalUse, true)
  await assert.rejects(commit([{ ...team, internalUse: false }]))
  const existing = await api.createTeam({ name: 'Existing' })
  await assert.rejects(commit([{ type: 'team', teamId: existing.id, internalUse: true }]))
  assert.equal(teams[1].wallet.balance, '0')
  assert.equal(teams[0].internalUse, true)
  adminSession.sitePreset = 'b2b'
  assert.equal((await commit([team])).items[0].changed, false)
  assert.equal((await commit([{ ...team, internalUse: null }])).items[0].internalUse, true)
})

test('live batch import forwards the input without adding a site-wide team default', async () => {
  const calls = []
  const api = createAccountsApi({
    adminSession: { mode: 'live', sitePreset: 'internal' },
    liveRequest(path, request) { calls.push([path, request]) },
  })
  const csv = 'type,externalSourceId,externalDeptId,name\nteam,hr,operations,Operations'
  const json = { items: [{ type: 'team', externalSourceId: 'hr', externalDeptId: 'lab', name: 'Lab', internalUse: true }] }
  await api.importOrganization(csv, { format: 'csv' })
  await api.importOrganization(json, { dryRun: false })
  assert.deepEqual(calls, [
    ['/accounts/org/import?dryRun=true', { scope: 'accounts', method: 'POST', headers: { 'Content-Type': 'text/csv; charset=utf-8' }, body: csv }],
    ['/accounts/org/import?dryRun=false', { scope: 'accounts', method: 'POST', headers: { 'Content-Type': 'application/json' }, body: json }],
  ])
})
