import { tr } from '../i18n/index.js'

export const repackStatusLabels = {
  get queued() { return tr('排队中') },
  get running() { return tr('执行中') },
  get completed() { return tr('已完成') },
  get skipped_lock_timeout() { return tr('锁等待超时，已跳过') },
  get failed() { return tr('失败') },
  get interrupted() { return tr('执行中断') },
}

// The inventory also drives destructive actions. Never treat a partial reply as an empty inventory.
function requireValue(valid, field) {
  if (!valid) throw new Error(tr('存储接口缺少字段或格式错误：') + field + tr('。请刷新盘点并核对服务版本。'))
}

function fields(value, path, names) {
  for (const name of names) requireValue(value?.[name] != null, path + '.' + name)
}

export function validateRepackHistory(data) {
  requireValue(Number.isInteger(data?.page) && data.page >= 1 && Number.isInteger(data.size) && data.size >= 1 && data.size <= 200
    && Array.isArray(data.items) && data.items.length <= data.size && Number.isInteger(data.total) && data.total >= data.items.length,
  'repack.jobs')
  for (const row of data.items) {
    fields(row, 'repack.jobs', ['id', 'week', 'status', 'createdAt'])
    requireValue(typeof row.id === 'string' && row.id && Object.hasOwn(repackStatusLabels, row.status), 'repack.jobs.id / status')
  }
  return data
}

export function validateWeekCheck(check) {
  requireValue(typeof check?.eligible === 'boolean' && Array.isArray(check.reasons) && check.checkedAt, 'check')
  return check
}

export function validateStorageInventory(data) {
  requireValue(Array.isArray(data?.postgres), 'postgres')
  requireValue(Array.isArray(data.weeks), 'weeks')
  for (const row of data.postgres) {
    fields(row, 'postgres', ['day', 'zone', 'name', 'family', 'tableBytes', 'indexBytes', 'estimatedRows', 'blockedBy'])
    requireValue(row.day && row.family && typeof row.canClean === 'boolean', 'postgres.day / family / canClean')
  }
  for (const row of data.weeks) {
    fields(row, 'weeks', ['week', 'state', 'totalBytes', 'requiredExtraBytes', 'lastCheck'])
    requireValue(['current', 'online', 'detached'].includes(row.state) && Array.isArray(row.leaves) && row.leaves.length === 4, 'weeks.state / leaves')
    requireValue(typeof row.lastCheck === 'object' && !Array.isArray(row.lastCheck), 'weeks.lastCheck')
    for (const leaf of row.leaves) {
      fields(leaf, 'weeks.leaves', ['name', 'tableBytes', 'indexBytes', 'estimatedRows', 'manualCommand'])
      requireValue(typeof leaf.present === 'boolean' && typeof leaf.attached === 'boolean', 'weeks.leaves.present / attached')
    }
    if (Object.keys(row.lastCheck).length) validateWeekCheck(row.lastCheck)
  }
  const { elasticsearch: es, preflight } = data
  requireValue(typeof es?.enabled === 'boolean', 'elasticsearch.enabled')
  requireValue(Array.isArray(es.indices), 'elasticsearch.indices')
  if (es.enabled) fields(es.disk, 'elasticsearch.disk', ['diskProbeStatus', 'availableDiskBytes'])
  for (const row of es.indices) {
    fields(row, 'elasticsearch.indices', ['day', 'name', 'family', 'documents', 'totalShards', 'totalBytes', 'blockedBy'])
    requireValue(typeof row.canClean === 'boolean', 'elasticsearch.indices.canClean')
  }
  fields(preflight, 'preflight', ['diskProbeStatus', 'availableDiskBytes', 'reason', 'manualCommand', 'activeJobId', 'extensionVersion', 'cliVersion'])
  requireValue(typeof preflight.repackSupported === 'boolean', 'preflight.repackSupported')
  return data
}

export function groupPartitionDays(partitions) {
  const days = new Map()
  for (const row of partitions) {
    const day = days.get(row.day) || { day: row.day, members: [], bytes: 0, rows: 0, protected: 0 }
    day.members.push(row)
    day.bytes += Number(row.tableBytes) + Number(row.indexBytes)
    day.rows = day.rows < 0 || row.estimatedRows < 0 ? -1 : day.rows + Number(row.estimatedRows)
    if (!row.canClean) day.protected++
    days.set(row.day, day)
  }
  return [...days.values()].sort((a, b) => b.day.localeCompare(a.day))
}

export function cleanupCandidates(inventory, { backend, family, day, before }) {
  const rows = backend === 'pg' ? inventory.postgres : inventory.elasticsearch.indices
  return rows.filter(p => p.family === family && p.day && (day ? p.day === day : p.day < before))
}

export function closedOnlineWeek(row, now = Date.now()) {
  return row.state === 'online' && Date.parse(row.week + 'T00:00:00Z') + 7 * 86400000 <= now
    && row.leaves.every(leaf => leaf.present && leaf.attached)
}
