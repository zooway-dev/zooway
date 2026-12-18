package org.zooway.control.maintenance

import org.zooway.control.maintenance.partition.DailyPartitions
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate

internal data class DayLeaf(val member: DailyPartitions, val name: String, val oid: Long, val bounds: String,
                           val start: Instant, val end: Instant, val tableBytes: Long, val indexBytes: Long,
                           val estimatedRows: Long)

internal fun JdbcTemplate.dailyLeaves(members: List<DailyPartitions>, names: List<String>? = null): List<DayLeaf> {
    fun instant(position: Int): String {
        val field = "split_part(bounds,chr(39),$position)"
        return """CASE parent WHEN 'report_model_request' THEN to_timestamp($field::bigint*10)
            WHEN 'report_trace_event' THEN $field::date::timestamp AT TIME ZONE 'UTC'
            WHEN 'billing_evidence' THEN $field::date::timestamp AT TIME ZONE 'UTC'
            ELSE $field::timestamptz END"""
    }
    val byParent = members.associateBy { it.parent }
    val args = mutableListOf<Any>(byParent.keys.toTypedArray())
    val filter = if (names == null) "" else {
        args.add(names.toTypedArray())
        "AND c.relname=ANY(?::text[])"
    }
    return query("""SELECT parent,name,bounds,${instant(2)},${instant(4)},pg_table_size(oid),pg_indexes_size(oid),estimate,oid FROM
        (SELECT p.relname AS parent,c.relname AS name,c.oid,c.reltuples::bigint AS estimate,
                pg_get_expr(c.relpartbound,c.oid) AS bounds
         FROM pg_inherits i JOIN pg_class c ON c.oid=i.inhrelid JOIN pg_class p ON p.oid=i.inhparent
         WHERE p.relnamespace=current_schema()::regnamespace AND p.relnamespace=c.relnamespace
           AND p.relname=ANY(?::text[]) AND c.relkind='r' $filter) children
         WHERE bounds LIKE 'FOR VALUES FROM (%' ORDER BY 4,parent,name""", { r, _ ->
        DayLeaf(byParent.getValue(r.getString(1)), r.getString(2), r.getLong(9), r.getString(3), r.getTimestamp(4).toInstant(),
            r.getTimestamp(5).toInstant(), r.getLong(6), r.getLong(7), r.getLong(8))
    }, *args.toTypedArray()).filter { it.member.managedName(it.name) }
}

internal fun JdbcTemplate.dayTableBytes(name: String): Long =
    queryForObject("SELECT pg_total_relation_size(?::regclass)", Long::class.java, name)!!
