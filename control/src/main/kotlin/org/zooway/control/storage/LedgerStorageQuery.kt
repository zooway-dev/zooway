package org.zooway.control.storage

import org.zooway.control.billing.ledger.ledgerParents
import java.time.LocalDate
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper

@Component
internal class LedgerStorageQuery(private val db: JdbcTemplate, private val mapper: ObjectMapper) {
    fun weeks(): List<Map<String, Any>> = inventory(null)

    internal fun inventory(week: LocalDate?): List<Map<String, Any>> {
        val filter = if (week == null) "" else "AND w.ledger_week=?"
        val args = if (week == null) emptyArray() else arrayOf(week)
        // Metadata and cached check only. Never count or scan customer ledger rows on the overview page.
        val rows = db.query("""SELECT w.ledger_week,w.archived,w.last_check::text,
            w.ledger_week=date_trunc('week',now() AT TIME ZONE 'UTC')::date AS current_week,
            p.parent,p.parent||'_w_'||to_char(w.ledger_week,'YYYYMMDD') AS expected_name,r.oid IS NOT NULL AS present,
            format('%I.%I',current_schema(),p.parent||'_w_'||to_char(w.ledger_week,'YYYYMMDD')) AS qualified,
            coalesce(r.reltuples,-1)::bigint AS estimated_rows,
            coalesce(pg_table_size(r.oid),0) AS table_bytes,coalesce(pg_indexes_size(r.oid),0) AS index_bytes,
            EXISTS(SELECT FROM pg_inherits i WHERE i.inhrelid=r.oid AND i.inhparent=to_regclass(p.parent)) AS attached
            FROM billing_ledger_week w CROSS JOIN unnest(?::text[]) p(parent)
            LEFT JOIN pg_class r ON r.relnamespace=current_schema()::regnamespace AND r.relkind='r'
             AND r.relname=p.parent||'_w_'||to_char(w.ledger_week,'YYYYMMDD')
            WHERE NOT w.deleted $filter ORDER BY w.ledger_week DESC,p.parent""",
            { row, _ ->
                val leaf = mapOf("parent" to row.getString("parent"), "name" to row.getString("expected_name"), "present" to row.getBoolean("present"),
                    "attached" to row.getBoolean("attached"), "estimatedRows" to row.getLong("estimated_rows"),
                    "tableBytes" to row.getLong("table_bytes"), "indexBytes" to row.getLong("index_bytes"),
                    "manualCommand" to manualRepack(row.getString("qualified")))
                val state = if (row.getBoolean("archived")) "detached" else if (row.getBoolean("current_week")) "current" else "online"
                LedgerPart(row.getObject("ledger_week", LocalDate::class.java), state, row.getString("last_check"), leaf)
            }, ledgerParents.toTypedArray(), *args)
        return rows.groupBy { it.week }.map { (w, parts) ->
            val sizes = parts.map { (it.leaf.getValue("tableBytes") as Long) + (it.leaf.getValue("indexBytes") as Long) }
            mapOf("week" to w.toString(), "state" to parts.first().state, "leaves" to parts.map { it.leaf },
                "lastCheck" to mapper.readTree(parts.first().check), "totalBytes" to sizes.sum(),
                "requiredExtraBytes" to sizes.max() * 2)
        }
    }

    private data class LedgerPart(val week: LocalDate, val state: String, val check: String, val leaf: Map<String, Any>)
}
