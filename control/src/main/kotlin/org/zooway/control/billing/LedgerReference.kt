package org.zooway.control.billing

/** One bound request ID. PostgreSQL evaluates the uncorrelated lookup once and prunes to its
 * original week, including for Batch/Realtime references whose text does not encode a date. */
internal fun ledgerRequest(alias: String = ""): String {
    val prefix = if (alias.isEmpty()) "" else "$alias."
    return """(${prefix}request_id,${prefix}ledger_week)=(SELECT k.id,coalesce(billing_uuid_week(k.id),
        (SELECT ledger_week FROM billing_reference_week WHERE kind='request' AND reference=k.id))
        FROM (VALUES (?::text)) k(id))"""
}
