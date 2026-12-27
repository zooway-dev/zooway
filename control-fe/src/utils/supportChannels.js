import { tr } from '../i18n/index.js'
import { imageAddress, imageData, inlineImageLimit, inlineImageSize, rasterType, supportLink } from '../../../common-fe/src/utils/supportMedia.js'

export const channelLimit = 8
const uploadLimit = 10 * 1024 * 1024
const totalLimit = 512 * 1024

export function channelDraft(source = {}) {
  return {
    name: source.name || '',
    note: source.note || '',
    imageUrl: source.imageUrl || '',
    linkUrl: source.linkUrl || '',
    guestVisible: source.guestVisible !== false,
  }
}

export function validateImageBudget(channels) {
  let total = 0
  for (const channel of channels) {
    const size = inlineImageSize(channel.imageUrl)
    if (size < 0) throw new Error(tr('请上传 PNG、JPEG 或 WebP 图片，不支持 SVG。'))
    total += size
    if (size > inlineImageLimit || total > totalLimit) throw new Error(tr('压缩后每张图片最多 128 KiB，合计最多 512 KiB。'))
  }
}

export function supportChanges(channels, saved = []) {
  if (channels.length > channelLimit) throw new Error(tr('最多添加 {0} 个支持渠道。', [channelLimit]))
  const clean = channels.map(channel => {
    const row = channelDraft(channel)
    for (const key of ['name', 'note', 'imageUrl', 'linkUrl']) row[key] = row[key].trim()
    if (!row.name || row.name.length > 32 || row.note.length > 120) throw new Error(tr('请填写渠道名称，名称限 32 字，说明限 120 字。'))
    if (row.linkUrl && !supportLink(row.linkUrl)) throw new Error(tr('请检查跳转链接，仅支持网页、邮件和指定的即时通讯应用。'))
    if (row.imageUrl && !row.imageUrl.startsWith('data:') && !imageAddress(row.imageUrl)) {
      throw new Error(tr('请输入有效的图片地址，不支持 SVG。'))
    }
    return row
  })
  validateImageBudget(clean)
  return JSON.stringify(clean) === JSON.stringify(saved.map(channelDraft)) ? {} : { supportChannels: clean }
}

export async function validateSupportFile(file) {
  if (file.size > uploadLimit) throw new Error(tr('请选择不超过 10 MiB 的图片。'))
  if (!(await rasterType(file))) throw new Error(tr('请上传 PNG、JPEG 或 WebP 图片，不支持 SVG。'))
}

// The crop uses the original pixel grid, even when the editor shows a scaled-down preview.
export function cropSquare(width, height, size, x, y) {
  const max = Math.min(width, height)
  const side = Math.min(max, Math.max(32, Math.round(size)))
  return {
    size: side,
    x: Math.max(0, Math.min(width - side, Math.round(x ?? (width - side) / 2))),
    y: Math.max(0, Math.min(height - side, Math.round(y ?? (height - side) / 2))),
  }
}

export function savedSupportImage(url) {
  const size = inlineImageSize(url)
  if (size < 1 || size > inlineImageLimit) throw new Error(tr('图片无法读取，请重新选择。'))
  const bytes = Uint8Array.from(atob(url.slice(url.indexOf(',') + 1)), c => c.charCodeAt(0))
  return new Blob([bytes], { type: url.slice(5, url.indexOf(';')) })
}

export async function compressSupportImage(file, crop = null) {
  await validateSupportFile(file)
  const bitmap = await createImageBitmap(file)
  try {
    const area = crop && cropSquare(bitmap.width, bitmap.height, crop.size, crop.x, crop.y)
    const width = area?.size ?? bitmap.width
    const height = area?.size ?? bitmap.height
    const canvas = document.createElement('canvas')
    const ctx = canvas.getContext('2d')
    for (const limit of [768, 576, 384, 256]) {
      const scale = Math.min(1, limit / Math.max(width, height))
      canvas.width = Math.max(1, Math.round(width * scale))
      canvas.height = Math.max(1, Math.round(height * scale))
      ctx.drawImage(bitmap, area?.x ?? 0, area?.y ?? 0, width, height, 0, 0, canvas.width, canvas.height)
      // Keep sharp QR edges when lossless encoding fits. Re-encoding also removes camera metadata.
      for (const type of ['image/png', 'image/webp']) {
        const blob = await new Promise(resolve => canvas.toBlob(resolve, type, 0.9))
        if (blob && blob.size <= inlineImageLimit) return imageData(blob)
      }
    }
    throw new Error(tr('图片压缩后仍过大，请换用尺寸更小的图片。'))
  } finally {
    bitmap.close()
  }
}
