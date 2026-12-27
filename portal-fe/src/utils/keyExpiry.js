import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { tr } from '../i18n/index.js'
import { formatDateTimeLocal, zonedDateTimeToIso } from './format.js'

const minute = 60_000
const hour = 60 * minute
const day = 24 * hour
const durations = { '1h': hour, '1d': day, '7d': 7 * day, '30d': 30 * day, '90d': 90 * day }

// Relative durations start at submission. "Keep" preserves even the fractional seconds of a saved instant.
export function keyExpiryFields({ expirePreset, expireLocal }, timeZone, editing, now = Date.now()) {
  if (editing && expirePreset === 'keep') return {}
  if (expirePreset === 'never') return editing ? { neverExpires: true } : {}
  if (Object.hasOwn(durations, expirePreset)) {
    return { expiresAt: new Date(now + durations[expirePreset]).toISOString() }
  }
  if (expirePreset !== 'custom' || !expireLocal) return null
  // datetime-local can represent a wall time skipped by a daylight saving change.
  const local = expireLocal.length === 16 ? expireLocal + ':00' : expireLocal
  if (local.length !== 19) return null
  const iso = zonedDateTimeToIso(local, timeZone)
  if (!iso.startsWith(local) || !(Date.parse(iso) > now)) return null
  return { expiresAt: new Date(iso).toISOString() }
}

export function exactExpiry(iso, timeZone) {
  if (!iso || !Number.isFinite(Date.parse(iso))) return ''
  return formatDateTimeLocal(iso, timeZone, true).replace('T', ' ') + ' · ' + timeZone
}

export function teamExpired(team, now = Date.now()) {
  return !!team.expiresAt && Date.parse(team.expiresAt) <= now
}

// The team deadline affects calls, but must never replace the Key's own editable expiry.
export function teamExpiryNotice(team, now, timeZone, keyExpiry) {
  const deadline = exactExpiry(team.expiresAt, timeZone)
  if (!deadline) return ''
  if (teamExpired(team, now)) return tr('团队授权已于 {0} 到期。请切换团队或联系管理员续期。', [deadline])
  if (keyExpiry && Date.parse(keyExpiry) <= Date.parse(team.expiresAt)) return ''
  return tr('团队授权截至 {0}。到期后此团队无法发起新的模型调用。', [deadline])
}

export function keyLifetime(iso, now = Date.now()) {
  if (!iso) return tr('永不过期')
  const left = Date.parse(iso) - now
  if (!Number.isFinite(left)) return tr('未知')
  if (left <= 0) return tr('已过期')
  if (left < minute) return tr('不足 1 分钟后过期')
  if (left > day) return tr('{0} 天后过期', [Math.ceil(left / day)])
  const minutes = Math.ceil(left / minute)
  if (minutes < 60) return tr('{0} 分钟后过期', [minutes])
  const hours = Math.floor(minutes / 60)
  return minutes % 60 ? tr('{0} 小时 {1} 分钟后过期', [hours, minutes % 60]) : tr('{0} 小时后过期', [hours])
}

// One local timer per visible page. Recheck at the nearest expiry even between minute updates.
export function useKeyTime(keys, team) {
  const now = ref(Date.now())
  const deadlines = computed(() => [team().expiresAt, ...keys.value.map(key => key.expiresAt)])
  let timer
  function update() {
    clearTimeout(timer)
    now.value = Date.now()
    let delay = Infinity
    for (const deadline of deadlines.value) {
      const left = Date.parse(deadline) - now.value
      if (left > 0) delay = Math.min(delay, left, minute)
    }
    if (Number.isFinite(delay)) timer = setTimeout(update, delay)
  }
  onMounted(() => {
    watch(deadlines, update, { immediate: true })
    window.addEventListener('focus', update)
  })
  onBeforeUnmount(() => {
    clearTimeout(timer)
    window.removeEventListener('focus', update)
  })
  return now
}
