package org.zooway.control.maintenance.partition

import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.lockDayParent(parent: String) {
    // Two replicas may discover the same missing child. Serialize maintainers only for this parent and transaction.
    execute("SET LOCAL lock_timeout = '1s'")
    execute("SELECT pg_advisory_xact_lock('$parent'::regclass::oid::bigint)")
}

internal fun JdbcTemplate.createDayTable(name: String, parent: String, start: String, end: String) {
    execute("CREATE TABLE $name PARTITION OF $parent FOR VALUES FROM ('$start') TO ('$end')")
}

internal fun JdbcTemplate.dropExpiredDay(name: String) = execute("DROP TABLE IF EXISTS $name")

internal fun JdbcTemplate.dropSnapshotDay(name: String) = execute("DROP TABLE $name")

// Freeze a retiring day before taking a final receipt snapshot or changing its partition bounds.
internal fun JdbcTemplate.lockDayLeaf(child: String) = execute("LOCK TABLE $child IN SHARE MODE")
