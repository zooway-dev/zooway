import { tr } from '../i18n/demo.js'
import { cleanupCandidates, closedOnlineWeek } from '../utils/storage.js'
import { shiftDateString } from '../utils/format.js'
import { demoListPage, uuid } from './http.js'

const manual = name => 'pg_repack --table=public.' + name + ' --no-order --no-kill-backend --no-password'

function financialWeek(week, state) {
  const leaves = ['billing_request', 'billing_attempt', 'billing_wallet_entry', 'billing_prepaid_lease'].map(parent => {
    const name = parent + '_w_' + week.replaceAll('-', '')
    return { name, parent, present: true, attached: state !== 'detached', manualCommand: manual(name),
      tableBytes: 250_000_000, indexBytes: 60_000_000, estimatedRows: 120000 }
  })
  return { week, state, leaves, totalBytes: 1_240_000_000, requiredExtraBytes: 620_000_000, lastCheck: {} }
}

export function storageInventory() {
  const days = ['2026-12-02', '2026-12-01', '2026-11-30', '2026-11-29']
  const postgres = days.flatMap((day, index) => ['inference', 'nodes'].map(family => {
    const table = family === 'nodes' ? 'runtime_node_sample' : 'report_inference_piece'
    return { day, family, table, name: table + '_d_' + day.replaceAll('-', ''), zone: 'Asia/Shanghai',
      from: day + 'T00:00:00+08:00', to: shiftDateString(day, 1) + 'T00:00:00+08:00',
      tableBytes: 165_000_000, indexBytes: 45_000_000, estimatedRows: 92100,
      canClean: index > 0, blockedBy: index ? '' : 'STORAGE_DAY_ACTIVE' }
  }))
  return {
    postgres,
    weeks: [financialWeek('2026-11-02', 'online'), financialWeek('2026-10-26', 'detached')],
    elasticsearch: {
      enabled: true,
      disk: { diskProbeStatus: 'available', availableDiskBytes: 128_849_018_880, highWatermark: '90%', highMaxHeadroom: '150gb', nodes: [] },
      indices: days.map((day, index) => ({
        name: 'llm-inference-' + day, day, family: 'inference', documents: 184200,
        primaryShards: 1, totalShards: 2, primaryBytes: 456_200_000, totalBytes: 912_400_000,
        canClean: index > 0, blockedBy: index ? '' : 'STORAGE_DAY_ACTIVE',
      })),
    },
    preflight: {
      repackSupported: true, reason: '', extensionVersion: '1.5.0', cliVersion: '1.5.0',
      availableDiskBytes: 85_899_345_920, diskProbeStatus: 'available', manualCommand: manual('<weekly_leaf>'), activeJobId: '',
    },
  }
}

export function cleanStorage(inventory, payload) {
  const { backend, day, before, confirm } = payload
  if (!confirm || !['pg', 'es'].includes(backend) || !!day === !!before) throw new Error(tr('请选择清理范围并确认'))
  const selected = cleanupCandidates(inventory, payload)
  if (selected.some(row => !row.canClean)) throw new Error(tr('所选范围含受保护的数据'))
  const objects = selected.map(row => {
    const { name, day } = row
    if (backend === 'es') return { name, day, bytes: row.totalBytes }
    const bytesBefore = row.tableBytes + row.indexBytes
    return { name, day, bytesBefore, bytesAfter: 0, releasedBytes: bytesBefore }
  })
  if (backend === 'pg') inventory.postgres = inventory.postgres.filter(row => !selected.includes(row))
  else inventory.elasticsearch.indices = inventory.elasticsearch.indices.filter(row => !selected.includes(row))
  return { objects, releasedBytes: objects.reduce((sum, row) => sum + (row.releasedBytes ?? row.bytes), 0) }
}

export function checkWeek(inventory, week) {
  const row = inventory.weeks.find(item => item.week === week)
  const eligible = closedOnlineWeek(row)
  row.lastCheck = { eligible, checkedAt: new Date().toISOString(),
    reasons: eligible ? [] : [{ code: 'current_week', detail: tr('请选择已结束且在线的财务周') }] }
  return { week, check: row.lastCheck }
}

export function detachWeek(inventory, week, confirm) {
  const row = inventory.weeks.find(item => item.week === week)
  if (!confirm || !closedOnlineWeek(row)) throw new Error(tr('请确认归档已结束的在线周'))
  row.state = 'detached'
  for (const leaf of row.leaves) leaf.attached = false
  return { week, state: row.state, releasedBytes: 0 }
}

export function dropWeek(inventory, week, backupConfirmed) {
  const row = inventory.weeks.find(item => item.week === week)
  if (!backupConfirmed || row.state !== 'detached') throw new Error(tr('请先确认已卸挂并完成外部备份'))
  const removed = row.leaves.filter(leaf => leaf.present).map(leaf => ({ name: leaf.name, bytes: leaf.tableBytes + leaf.indexBytes }))
  const releasedBytes = row.totalBytes
  for (const leaf of row.leaves) Object.assign(leaf, { present: false, tableBytes: 0, indexBytes: 0, estimatedRows: -1 })
  row.totalBytes = row.requiredExtraBytes = 0
  return { week, state: row.state, removed, releasedBytes }
}

export function repackWeek(state, week, acknowledge) {
  const { weeks, preflight } = state.storageInventory
  const row = weeks.find(item => item.week === week)
  const free = preflight.availableDiskBytes
  if (!closedOnlineWeek(row) || !preflight.repackSupported || preflight.activeJobId ||
      (free < 0 ? !acknowledge : free < row.requiredExtraBytes)) throw new Error(tr('未满足重组条件'))
  const tables = row.leaves.map(leaf => {
    const bytes = leaf.tableBytes + leaf.indexBytes
    return { table: leaf.name, status: 'completed', beforeBytes: bytes, afterBytes: bytes }
  })
  const id = uuid()
  const now = new Date().toISOString()
  const job = { id, week, operatorId: 'ops.root', status: 'completed', tables, createdAt: now, startedAt: now, finishedAt: now }
  state.repackJobs[id] = job
  return job
}

export function listRepackJobs(state, { week, status, from, to, page, size }) {
  const rows = Object.values(state.repackJobs)
    .filter(job => (!week || job.week === week) && (!status || job.status === status)
      && (!from || Date.parse(job.createdAt) >= Date.parse(from)) && (!to || Date.parse(job.createdAt) < Date.parse(to)))
    .map(({ id, week, status, createdAt }) => ({ id, week, status, createdAt }))
    .sort((a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt) || b.id.localeCompare(a.id))
  return demoListPage(rows, page, size)
}

export function getRepackJob(state, id) {
  if (!Object.hasOwn(state.repackJobs, id)) throw new Error(tr('未找到重组任务'))
  return state.repackJobs[id]
}

export function acknowledgeStop(state, id, confirm) {
  const job = getRepackJob(state, id)
  if (!confirm || job.status !== 'interrupted') throw new Error(tr('请先确认中断进程已停止'))
  job.status = 'failed'
  job.finishedAt = new Date().toISOString()
  state.storageInventory.preflight.activeJobId = ''
  return job
}
