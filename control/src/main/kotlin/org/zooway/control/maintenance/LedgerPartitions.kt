package org.zooway.control.maintenance

import org.zooway.control.billing.ledger.ledgerParents
import org.zooway.control.billing.ledger.registerLedgerWeek
import java.time.LocalDate
import java.time.DayOfWeek
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate

/** Old weekly partitions are only detached by the operator after carrying forward receivables. */
internal fun prepareLedgerPartitions(db: JdbcTemplate, tx: TransactionTemplate, today: LocalDate) {
    val current = today.with(DayOfWeek.MONDAY)
    for (offset in -1L..2L) prepareLedgerWeek(db, tx, current.plusWeeks(offset))
}

internal fun prepareLedgerWeek(db: JdbcTemplate, tx: TransactionTemplate, start: LocalDate) {
    require(start.dayOfWeek == DayOfWeek.MONDAY)
    val end = start.plusWeeks(1)
    tx.executeWithoutResult {
        // The manifest and every child commit together. A detached week retains its manifest.
        // Concurrent maintainers arbitrate on this one new week. Normal same-week postings only read the manifest.
        val inserted = db.registerLedgerWeek(start)
        if (inserted == 0) return@executeWithoutResult
        db.limitPartitionLockWait()
        db.createLedgerPartitions(ledgerParents, start, end)
    }
}
