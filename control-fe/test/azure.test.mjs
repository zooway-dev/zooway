import test from 'node:test'
import assert from 'node:assert/strict'
import { azureAddress, azureDeployment, azureProtocols, azureSummary } from '../src/components/catalog/azure.js'
import { formatCredentialSummary } from '../src/utils/format.js'
import { setLocale } from '../src/i18n/index.js'

test('Azure 仅认公有云资源根域、OpenAI v1 与经典部署地址，不猜测模型能力', () => {
  for (const host of ['provider.openai.azure.com', 'provider.services.ai.azure.com']) {
    const origin = 'https://' + host
    for (const path of ['', '/', '/openai/v1', '/openai/v1/chat/completions', '/openai/v1/responses']) {
      assert.deepEqual(azureAddress(origin + path), { host, origin, version: 'v1' })
    }
    for (const query of ['', '?api-version=2024-10-21']) {
      const classic = azureAddress(origin + '/openai/deployments/sales-4.1_n/chat/completions' + query)
      assert.deepEqual(classic, { host, origin, version: '2024-10-21', deployment: 'sales-4.1_n' })
      assert.deepEqual(azureProtocols(classic), ['openai-chat'])
      assert.equal(azureAddress(origin, classic.version).version, classic.version)
    }
    assert.deepEqual(azureProtocols(azureAddress(origin)), ['openai-chat', 'openai-responses'])
    for (const path of ['//', '/openai/v1/../v1', '/openai/v1?api-version=beta', '/openai/v1#',
      '/openai/deployments/a%2Fb/chat/completions', '/openai/deployments/../chat/completions',
      '/openai/deployments/name/chat/completions?api-version=preview', '/api/projects/x', '/models', '/anthropic/v1/messages']) {
      assert.ok(azureAddress(origin + path).error)
    }
    for (const text of ['https://example@' + host, origin + ':443', 'http://' + host, origin + '.invalid', 'https://sub.' + host]) {
      assert.ok(azureAddress(text).error)
    }
  }
  assert.equal(azureDeployment('valid-model.1'), true)
  assert.equal(azureDeployment('x'.repeat(65)), false)
  assert.equal(azureDeployment('..'), false)
})

test('Azure 身份只展示别名，切换中英文保留资源和部署名', () => {
  const provider = { credentialMode: 'identity', providerAuth: { mode: 'azure', azure: { version: 'v1', identity: 'sales' } } }
  for (const lang of ['zh-CN', 'en']) {
    setLocale(lang)
    const summary = formatCredentialSummary(provider)
    assert.equal(summary.badgeLabel, lang === 'en' ? 'Azure identity' : 'Azure 身份')
    assert.equal(summary.detail, 'sales')
    assert.equal(azureSummary('provider.openai.azure.com', 'prod', ['openai-chat'], summary.detail),
      'provider.openai.azure.com · prod · Chat · sales')
    assert.ok(azureAddress('https://example.invalid').error.includes(lang === 'en' ? 'Paste' : '粘贴'))
  }
})
