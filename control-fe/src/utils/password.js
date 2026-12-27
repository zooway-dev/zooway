import { tr } from '../i18n/index.js'

// Match Control's PasswordHashClient, including Kotlin String.length and UTF-8 byte length.
export function passwordIssue(password) {
  if (password.includes('\0')) return tr('密码不能包含空字符。')
  if (password.length < 12) return tr('密码至少需要 12 个字符。')
  if (new TextEncoder().encode(password).length > 72) return tr('密码按 UTF-8 编码最多 72 字节。')
  return ''
}
