package org.zooway.control.billing.ledger

import org.zooway.control.billing.ledgerRequest
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.readEvidence(
    journal: BillingEvidenceJournal,
    request: String,
    firstSeen: Instant,
): BillingEvidenceJournal.Page {
    val day = journal.activeDay(request, firstSeen) ?: return BillingEvidenceJournal.Page(emptyList(), expired = true)
    val local = query("""SELECT payload FROM billing_evidence WHERE evidence_day=? AND request_id=? AND NOT deleted
            ORDER BY event,attempt_key,fingerprint""", { row,_ -> journal.decode(row.getString(1)) },
        day, request)
    return BillingEvidenceJournal.Page(local, expired = false)
}

internal fun JdbcTemplate.readAttempts(
    facts: ChatBillingFacts,
    request: String,
    conflictsOnly: Boolean,
): Map<String, AttemptFacts> = query(
    """SELECT * FROM billing_attempt WHERE ${ledgerRequest()} AND ${if (conflictsOnly) "usage_status='conflicting_records' AND" else ""} NOT deleted""",
    { row, _ -> row.getString("attempt_id") to facts.attemptRow(row) }, request).toMap()
