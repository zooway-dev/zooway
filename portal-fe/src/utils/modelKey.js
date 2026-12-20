export function validKeyTag(tag) {
  if (!tag || tag.length > 16 || tag.startsWith('-') || tag.endsWith('-')) return false
  for (const char of tag) {
    if (char === '-' || (char >= 'a' && char <= 'z') || (char >= '0' && char <= '9')) continue
    return false
  }
  return true
}

export function keyPrefix(tag) {
  return tag ? `sk-${tag}-` : 'sk-'
}

export function personalKey(key, userId, teamId) {
  return !!userId && key.teamId === teamId && (key.userId ?? key.ownerUserId) === userId
}

// The record also carries guardrails and activity. Keep the searchable projection narrow.
export function keyOption({ id, name, keyPrefix, keyTag }) {
  return {
    id,
    label: [name, keyPrefix].filter(Boolean).join(' · '),
    detail: [id, keyTag].filter(Boolean).join(' · '),
  }
}

export function validModelKey(key) {
  if (!key.startsWith('sk-')) return false
  const start = key.length - 43
  if (start !== 3 && (start < 5 || start > 20 || key[start - 1] !== '-' || !validKeyTag(key.slice(3, start - 1)))) return false
  for (let i = start; i < key.length; i++) {
    const c = key[i]
    if (c === '-' || c === '_' || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) continue
    return false
  }
  return true
}
