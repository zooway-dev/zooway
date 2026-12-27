import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { reactive } from 'vue'
import { createAccountsApi } from '../src/api/accounts.js'
import { inlineImageLimit, loadSupportImage, supportLink, urlImageLimit } from '../../common-fe/src/utils/supportMedia.js'
import { sanitizeSiteSettings } from '../src/utils/format.js'

const path = '/settings/site/support-channels'
function fixture(liveFetch) {
  const session = reactive({ token: '', mode: 'live', authRevision: 0, siteSettings: sanitizeSiteSettings() })
  const setToken = token => { session.token = token }
  const api = createAccountsApi({ session, setToken, liveFetch })
  return { session, setToken, api }
}

test('both portal headers keep support keys distinct from Vue’s numeric branch keys', () => {
  const app = readFileSync(new URL('../src/App.vue', import.meta.url), 'utf8')
  const headers = app.split('<SupportChannels').slice(1)
  assert.equal(headers.length, 2)
  for (const header of headers) {
    assert.ok(header.slice(0, header.indexOf('>')).includes(':key="`support-${session.authRevision}`"'))
  }
})

test('no first-paint details, one request for both headers, and no cache across logins', async () => {
  const calls = []
  const { session, api, setToken } = fixture(async url => {
    calls.push(url)
    if (url === '/settings/site') return { hasSupportChannels: true, supportChannels: ['ignored'] }
    if (url === '/account/session') return null
    return [{ name: session.token ? 'On duty' : 'Sales', linkUrl: session.token ? 'tg://join' : '' }]
  })
  assert.deepEqual(await api.getSupportChannels(), [])
  const site = await api.getSiteSettings()
  assert.equal(site.hasSupportChannels, true)
  assert.equal('supportChannels' in site, false)
  assert.deepEqual(calls, ['/settings/site'])
  const [a, b] = await Promise.all([api.getSupportChannels(), api.getSupportChannels()])
  assert.equal(a, b)
  assert.equal(a[0].info.name, 'Sales')
  assert.equal(a[0].link, '')
  assert.equal(await api.getSupportChannels(), a)
  assert.deepEqual(calls, ['/settings/site', path])
  setToken('member')
  assert.equal(session.siteSettings.hasSupportChannels, false)
  await api.getSiteSettings()
  assert.equal((await api.getSupportChannels())[0].link, 'client')
  await api.logout()
  assert.equal(session.siteSettings.hasSupportChannels, false)
  await api.getSiteSettings()
  assert.equal((await api.getSupportChannels())[0].info.name, 'Sales')
  assert.equal(calls.filter(url => url === path).length, 3)
})

test('late visibility and detail responses cannot restore a signed-out user’s channels', async () => {
  let resolve, signal
  const { session, api, setToken } = fixture((url, options) => {
    signal = options?.signal
    return new Promise(done => { resolve = done })
  })
  setToken('first')
  const site = api.getSiteSettings()
  setToken('')
  resolve({ hasSupportChannels: true })
  await site
  assert.equal(session.siteSettings.hasSupportChannels, false)
  setToken('second')
  session.siteSettings.hasSupportChannels = true
  const pending = api.getSupportChannels()
  setToken('')
  assert.equal(signal.aborted, true)
  resolve([{ name: 'Internal', guestVisible: false }])
  assert.deepEqual(await pending, [])
  assert.deepEqual(await api.getSupportChannels(), [])
  assert.equal(session.siteSettings.hasSupportChannels, false)
})

test('retry failed reads and hide a stale entry when the visible list becomes empty', async () => {
  let count = 0
  const { session, api } = fixture(async () => {
    if (++count === 1) throw new Error('offline')
    return []
  })
  session.siteSettings.hasSupportChannels = true
  await assert.rejects(api.getSupportChannels())
  assert.deepEqual(await api.getSupportChannels(), [])
  assert.equal(count, 2)
  assert.equal(session.siteSettings.hasSupportChannels, false)
})

test('web, client and display-only destinations are distinct', () => {
  for (const scheme of ['dingtalk', 'feishu', 'lark', 'msteams', 'wxwork', 'slack', 'tg']) {
    assert.equal(supportLink(`${scheme}://open?team=1`), 'client')
  }
  assert.equal(supportLink('mailto:help@example.org?subject=Hello%20there'), 'client')
  assert.equal(supportLink('https://example.org/'), 'web')
  assert.equal(supportLink('http://example.org/'), 'web')
  for (const url of ['', '/here', '//example.org', 'blob:url', 'https://name@example.org', 'dingtalk:open',
    'mailto:bad', 'mailto:a@example.org%0aBcc:bad', 'javascript:alert(1)', 'file:///test', 'data:text/html,hi']) {
    assert.equal(supportLink(url), '', url)
  }
})

test('do not render disguised SVGs or read unbounded external images, and never send cookies', async t => {
  let requests = 0
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    assert.equal(options.credentials, 'omit')
    assert.equal(options.referrerPolicy, 'no-referrer')
    ++requests
    return new Response(url === '/huge' ? new Uint8Array(urlImageLimit + 1) : '<svg/>', { headers: { 'Content-Type': 'image/png' } })
  })
  const load = value => loadSupportImage(value, new AbortController().signal)
  for (const value of ['/qr.SVG?v=1', '/image.%73vg', '//external', 'data:image/svg+xml;base64,PHN2Zy8+', 'data:image/jpeg;base64,PHN2Zy8+']) {
    await assert.rejects(load(value))
  }
  assert.equal(requests, 0)
  await assert.rejects(load('/qr.png'), TypeError)
  await assert.rejects(load('/huge'), RangeError)
  assert.equal(requests, 2)
})

test('linked images may stream up to 512 KiB while embedded uploads stay at 128 KiB', async t => {
  assert.equal(inlineImageLimit, 128 * 1024)
  assert.equal(urlImageLimit, 512 * 1024)
  const jpeg = Buffer.alloc(urlImageLimit)
  jpeg.set([255, 216, 255])
  const load = value => loadSupportImage(value, new AbortController().signal)
  const data = size => 'data:image/jpeg;base64,' + jpeg.subarray(0, size).toString('base64')
  assert.equal(await load(data(inlineImageLimit)), data(inlineImageLimit))
  await assert.rejects(load(data(inlineImageLimit + 1)), TypeError)
  t.mock.method(globalThis, 'fetch', async url => new Response(new ReadableStream({
    start(controller) {
      controller.enqueue(jpeg.subarray(0, inlineImageLimit + 1))
      controller.enqueue(jpeg.subarray(inlineImageLimit + 1))
      if (url === '/extra') controller.enqueue(new Uint8Array(1))
      controller.close()
    },
  })))
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'FileReader')
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, 'FileReader', previous)
    else delete globalThis.FileReader
  })
  globalThis.FileReader = class {
    readAsDataURL(blob) {
      this.result = [blob.type, blob.size]
      this.onload()
    }
  }
  assert.deepEqual(await load('https://example.org/contact.jpg'), ['image/jpeg', urlImageLimit])
  await assert.rejects(load('/extra'), RangeError)
})
