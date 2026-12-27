// A 200 response covers success, dry runs, and a rollback. Only trust corresponding
// rows in request order, never copy arbitrary server fields into the result table.
export function importReport(dryRun, items, result) {
  const unknown = { state: 'unconfirmed', dryRun, items: [] }
  if (!Array.isArray(result?.items) || result.items.length !== items.length) return unknown
  const rows = []
  for (const [index, item] of items.entries()) {
    const row = result.items[index]
    const kind = typeof item?.kind === 'string' ? item.kind : null
    const id = typeof item?.id === 'string' ? item.id.trim() : null
    if (row?.index !== index || (row.kind ?? null) !== kind || (row.id ?? null) !== id) return unknown
    if (typeof row.valid !== 'boolean') return unknown
    if (row.valid && (!id || !['provider', 'endpoint'].includes(kind) || row.error != null)) return unknown
    if (!row.valid && (typeof row.error !== 'string' || !row.error.trim())) return unknown
    rows.push({ index, kind, id, valid: row.valid, error: row.error })
  }
  const valid = rows.every(row => row.valid)
  if (result.dryRun !== dryRun || result.applied !== (!dryRun && valid)) return { ...unknown, items: rows }
  return { state: valid ? (dryRun ? 'prechecked' : 'applied') : 'failed', dryRun, items: rows }
}
