import assert from 'node:assert/strict'
import { test } from 'node:test'
import { createAccountsApi } from '../src/api/accounts.js'
import { channelDraft, channelLimit, compressSupportImage, cropSquare, savedSupportImage, supportChanges, validateSupportFile } from '../src/utils/supportChannels.js'
import { inlineImageLimit, supportLink, supportSchemes, urlImageLimit } from '../../common-fe/src/utils/supportMedia.js'

test('support settings preserve order, distinguish omission and clear, and discard local editing keys', () => {
  const a = channelDraft({ name: 'Public', note: 'New customers' })
  const b = channelDraft({ name: 'Staff', guestVisible: false, linkUrl: 'lark://open' })
  assert.equal(a.guestVisible, true)
  assert.deepEqual(supportChanges([], []), {})
  assert.deepEqual(supportChanges([{ ...a, key: Symbol() }, b], [a, b]), {})
  assert.deepEqual(supportChanges([b, { ...a, key: Symbol() }], [a, b]), { supportChannels: [b, a] })
  assert.deepEqual(supportChanges([], [a]), { supportChannels: [] })
  assert.deepEqual(supportChanges([{ ...a, guestVisible: false }], [a]).supportChannels[0].guestVisible, false)
  assert.throws(() => supportChanges(Array(channelLimit + 1).fill(a)))
  for (const invalid of [{ name: ' ' }, { name: 'a'.repeat(33) }, { note: 'x'.repeat(121) },
    { linkUrl: 'javascript:alert(1)' }, { imageUrl: '/qr.%73vg?x=1' }, { imageUrl: 'data:image/png;base64,PHN2Zy8+' }]) {
    assert.throws(() => supportChanges([a, { ...a, ...invalid }]))
  }
  for (const scheme of supportSchemes) {
    const link = scheme + (scheme === 'mailto:' ? 'help@example.org' : 'example.org/open')
    assert.equal(supportLink(link), scheme.startsWith('http') ? 'web' : 'client')
  }
})

test('uploaded images are counted by byte length, including Base64 padding', () => {
  function image(size) {
    const bytes = Buffer.alloc(size)
    Buffer.from('89504e470d0a1a0a0000000d49484452', 'hex').copy(bytes)
    return channelDraft({ name: 'QR', imageUrl: 'data:image/png;base64,' + bytes.toString('base64') })
  }
  assert.equal(inlineImageLimit, 128 * 1024)
  assert.equal(urlImageLimit, 512 * 1024)
  const full = Array(4).fill(image(inlineImageLimit))
  assert.deepEqual(supportChanges(full).supportChannels, full)
  assert.throws(() => supportChanges([...full, image(80)]))
  assert.throws(() => supportChanges([image(inlineImageLimit + 1)]))
  const saved = savedSupportImage(full[0].imageUrl)
  assert.equal(saved.size, inlineImageLimit)
  assert.equal(saved.type, 'image/png')
  assert.throws(() => savedSupportImage(image(inlineImageLimit + 1).imageUrl))
  assert.throws(() => savedSupportImage('/external.png'))
})

test('accept raster originals through 10 MiB locally before compression', async () => {
  const limit = 10 * 1024 * 1024
  const source = new Blob([new Uint8Array([255, 216, 255]), new Uint8Array(limit - 2)])
  await validateSupportFile(source.slice(0, 5 * 1024 * 1024 + 1))
  await validateSupportFile(source.slice(0, limit))
  await assert.rejects(compressSupportImage(source), error => error.message.includes('10 MiB'))
  await assert.rejects(compressSupportImage(new Blob(['<svg/>'], { type: 'image/png' })))
})

test('crop square uses source pixels and stays inside landscape, portrait and tiny images', () => {
  assert.deepEqual(cropSquare(3840, 2160, 2160), { x: 840, y: 0, size: 2160 })
  assert.deepEqual(cropSquare(3840, 2160, 800, 1730.3, 679.7), { x: 1730, y: 680, size: 800 })
  assert.deepEqual(cropSquare(900, 1200, 2000), { x: 0, y: 150, size: 900 })
  assert.deepEqual(cropSquare(800, 1000, 2, -100, 3000), { x: 0, y: 968, size: 32 })
  assert.deepEqual(cropSquare(20, 10, 8), { x: 5, y: 0, size: 10 })
})

test('only the operations editor gets the contacts, and subsequent branding updates preserve them', async () => {
  const channels = [channelDraft({ name: 'Staff', guestVisible: false })]
  const adminSession = { mode: 'live', demo: { siteSettings: { siteName: 'Demo', supportUrl: '/old' } } }
  const api = createAccountsApi({ adminSession, liveRequest: async (path, options) => {
    assert.equal(path, '/settings/site')
    assert.equal(options.scope, 'operations')
    if (options.method === 'PUT') assert.deepEqual(options.body, { supportChannels: channels })
    return { siteName: 'Live', supportUrl: '/old', supportChannels: channels }
  } })
  const form = await api.getSiteSettings()
  form.supportChannels[0].name = 'Draft'
  assert.equal(channels[0].name, 'Staff')
  const saved = await api.saveSiteSettings({ supportChannels: channels })
  assert.deepEqual(saved.supportChannels, channels)
  assert.equal(saved.supportUrl, '/old')
  assert.equal(Object.hasOwn(adminSession.siteSettings, 'supportChannels'), false)
  adminSession.mode = 'demo'
  await api.saveSiteSettings({ supportChannels: channels })
  await api.saveSiteSettings({ siteSubtitle: 'Team' })
  assert.deepEqual((await api.getSiteSettings()).supportChannels, channels)
  assert.equal(Object.hasOwn(await api.getPublicSiteSettings(), 'supportChannels'), false)
})
