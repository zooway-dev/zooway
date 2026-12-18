package org.zooway.control.maintenance

import java.time.LocalDate
import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.prepareHistoryMonths(parent: String, first: LocalDate) {
    queryForList("""SELECT prepare_history_month(?,(?::date + n * interval '1 month')::date)
        FROM generate_series(0,2) n""", parent, first)
}

internal fun JdbcTemplate.lockHistoryParent(parent: String) {
    queryForList("SELECT pg_advisory_xact_lock(?::regclass::oid::bigint)", parent)
}

internal fun JdbcTemplate.limitPartitionLockWait() {
    execute("SET LOCAL lock_timeout = '1s'")
}

internal fun JdbcTemplate.createLedgerPartitions(parents: List<String>, start: LocalDate, end: LocalDate) {
    val suffix = start.toString().replace("-", "")
    for (table in parents) {
        // The explicit bounds survive DETACH. PG can validate ATTACH without scanning a large archive under its parent lock.
        val storage = if (table == "billing_request" || table == "billing_attempt") " WITH (fillfactor=100)" else ""
        execute("""CREATE TABLE ${table}_w_$suffix PARTITION OF $table
            (CHECK (ledger_week >= DATE '$start' AND ledger_week < DATE '$end')) FOR VALUES FROM ('$start') TO ('$end')$storage""")
    }
}

internal fun JdbcTemplate.dropHistoryMonth(child: String) {
    execute("DROP TABLE $child")
}

internal fun JdbcTemplate.lockOutboxDay(child: String) {
    execute("LOCK TABLE $child IN SHARE MODE")
}
