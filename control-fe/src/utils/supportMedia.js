import { isSafeSiteUrl } from './format.js'

export const inlineImageLimit = 128 * 1024
export const urlImageLimit = 512 * 1024
const clients = ['dingtalk:', 'feishu:', 'lark:', 'msteams:', 'wxwork:', 'slack:', 'tg:']
export const supportSchemes = ['https://', 'http://', 'mailto:', ...clients.map(scheme => scheme + '//')]

export function supportLink(value) {
  if (!value || value.length > 2048 || value.trim() !== value) return ''
  try {
    for (const c of decodeURIComponent(value)) {
      const n = c.codePointAt(0)
      if (c === '\\' || n <= 31 || (n >= 127 && n <= 159)) return ''
    }
    const url = new URL(value)
    if (url.username || url.password) return ''
    if (url.protocol === 'mailto:') {
      const address = decodeURIComponent(url.pathname)
      const [local, host, extra] = address.split('@')
      return local && host && extra === undefined && !local.startsWith('/') && !address.includes(' ') ? 'client' : ''
    }
    if (!value.slice(url.protocol.length).startsWith('//') || !url.hostname) return ''
    if (clients.includes(url.protocol)) return 'client'
    if (url.protocol === 'http:' || url.protocol === 'https:') return 'web'
  } catch { /* Ignore malformed addresses, including invalid escapes. */ }
  return ''
}

export function imageAddress(value) {
  if (!isSafeSiteUrl(value) || (!value.startsWith('/') && supportLink(value) !== 'web')) return false
  try {
    const path = decodeURIComponent(new URL(value, 'https://site.local').pathname).toLowerCase()
    return !path.endsWith('.svg') && !path.endsWith('.svgz')
  } catch {
    return false
  }
}

function rasterHeader(prefix) {
  if (prefix.startsWith('\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR')) return 'image/png'
  if (prefix.startsWith('\xff\xd8\xff')) return 'image/jpeg'
  if (prefix.startsWith('RIFF') && prefix.slice(8, 15) === 'WEBPVP8' && [' ', 'L', 'X'].includes(prefix[15])) return 'image/webp'
  return ''
}

export async function rasterType(blob) {
  const bytes = new Uint8Array(await blob.slice(0, 16).arrayBuffer())
  return rasterHeader(String.fromCharCode(...bytes))
}

export function inlineImageSize(url) {
  if (!url.startsWith('data:')) return 0
  if (url.length > 32 + Math.ceil(inlineImageLimit / 3) * 4) return Infinity
  try {
    const bytes = atob(url.slice(url.indexOf(',') + 1))
    const type = rasterHeader(bytes.slice(0, 16))
    if (type && url.startsWith(`data:${type};base64,`)) return bytes.length
  } catch { /* Invalid Base64 input. */ }
  return -1
}

export function imageData(blob) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(reader.result)
    reader.onerror = () => reject(reader.error)
    reader.readAsDataURL(blob)
  })
}

// Fetch without cookies, cap the actual stream (Content-Length can be absent) and never render URL-supplied SVG.
export async function loadSupportImage(value, signal) {
  if (!value) return ''
  if (value.startsWith('data:')) {
    const size = inlineImageSize(value)
    if (size < 1 || size > inlineImageLimit) throw new TypeError()
    return value
  }
  if (!imageAddress(value)) throw new TypeError()
  const response = await fetch(value, { signal: AbortSignal.any([signal, AbortSignal.timeout(10000)]),
    credentials: 'omit', referrerPolicy: 'no-referrer', cache: 'no-store' })
  if (!response.ok || !response.body) throw new TypeError()
  const reader = response.body.getReader()
  const chunks = []
  let size = 0
  try {
    while (true) {
      const { value: chunk, done } = await reader.read()
      if (done) break
      size += chunk.byteLength
      if (size > urlImageLimit) throw new RangeError()
      chunks.push(chunk)
    }
  } catch (error) {
    await reader.cancel()
    throw error
  }
  const blob = new Blob(chunks)
  const type = await rasterType(blob)
  if (!type) throw new TypeError()
  return imageData(blob.slice(0, size, type))
}
