package org.zooway.control.maintenance

import java.sql.Timestamp
import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.databaseNow() = queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()

internal fun JdbcTemplate.historyMonths(parent: String) =
    query("""SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid=i.inhrelid
        WHERE i.inhparent=?::regclass AND c.relnamespace=current_schema()::regnamespace""",
        { row, _ -> row.getString(1) }, parent)

internal fun JdbcTemplate.attachedMonth(parent: String, child: String) = queryForObject("""SELECT EXISTS(SELECT FROM pg_inherits
    WHERE inhparent=?::regclass AND inhrelid=to_regclass(?))""", Boolean::class.java, parent, child) == true

internal fun JdbcTemplate.unsentOutboxRows(child: String) =
    queryForObject("SELECT count(*) FROM $child WHERE NOT sent AND NOT deleted", Long::class.java)
