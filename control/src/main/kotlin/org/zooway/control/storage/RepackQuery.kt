package org.zooway.control.storage

import org.zooway.common.i18n.uiText
import org.zooway.control.billing.ledger.ledgerLeafNames
import org.zooway.control.billing.ledger.ledgerParents
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.listPage
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import java.time.LocalDate
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

private const val repackActive = "status IN ('queued','running','interrupted') AND NOT deleted"
private val repackStatuses = setOf("queued", "running", "interrupted", "completed", "skipped_lock_timeout", "failed")

internal data class RepackWork(val id: UUID, val week: LocalDate, val status: String, val acknowledge: Boolean)

internal data class PhysicalLeaf(val qualified: String, val bytes: Long, val node: Long)

@Component
internal class RepackQuery(private val db: JdbcTemplate) {
    // Count and page share a snapshot. Do not fetch the operator, raw results, table names or commands for a list.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun jobs(week: LocalDate?, status: String?, window: HistoryWindow?, page: Int, size: Int): Map<String, Any> {
        val conditions = mutableListOf("NOT deleted")
        val args = mutableListOf<Any>()
        if (week != null) {
            ledgerLeafNames(week)
            conditions += "ledger_week=?"
            args += week
        }
        if (status != null) {
            if (status !in repackStatuses) badInput(uiText("repack.status"))
            conditions += "status=?"
            args += status
        }
        if (window != null) {
            conditions += "create_time>=? AND create_time<?"
            args += window.fromSql
            args += window.toSql
        }
        val from = "FROM storage_repack_job WHERE ${conditions.joinToString(" AND ")}"
        return db.listPage(ControlListPage(page, size), "SELECT count(*) $from",
            "SELECT id::text AS id,ledger_week::text AS week,status,create_time AS created_at $from ORDER BY create_time DESC,id DESC", args)
    }

    fun activeJobId(): String =
        db.query("SELECT id FROM storage_repack_job WHERE $repackActive", { row,_ -> row.getString(1) }).singleOrNull().orEmpty()

    fun busy(): Boolean =
        db.queryForObject("SELECT EXISTS(SELECT FROM storage_repack_job WHERE $repackActive)", Boolean::class.java) == true

    fun extension(): String =
        db.query("SELECT extversion FROM pg_extension WHERE extname='pg_repack'",
            { row, _ -> row.getString(1) }).singleOrNull().orEmpty()

    fun postmasterPid() =
        db.queryForObject("""SELECT CASE WHEN has_function_privilege(
                'pg_catalog.pg_read_file(text,bigint,bigint,boolean)','EXECUTE')
                THEN pg_read_file('postmaster.pid',0,4096,true) ELSE '' END""",String::class.java)

    fun tablespaces() =
        db.query("SELECT DISTINCT pg_tablespace_location(oid) FROM pg_tablespace",
                { row, _ -> row.getString(1).orEmpty() })

    fun candidate() = db.query("""SELECT id,ledger_week,status,acknowledge_extra_disk FROM storage_repack_job
        WHERE $repackActive AND status<>'interrupted'""", { row,_ ->
        RepackWork(row.getObject(1,UUID::class.java),row.getObject(2,LocalDate::class.java),row.getString(3),row.getBoolean(4)) }).singleOrNull()

    fun leaf(name: String): PhysicalLeaf = db.query("""SELECT format('%I.%I',current_schema(),c.relname),
        pg_total_relation_size(c.oid),pg_relation_filenode(c.oid)::bigint FROM pg_class c JOIN pg_inherits i ON i.inhrelid=c.oid
        JOIN pg_class parent ON parent.oid=i.inhparent AND parent.relnamespace=c.relnamespace
        WHERE c.relnamespace=current_schema()::regnamespace AND c.relname=? AND parent.relname=ANY(?::text[])""",
        { r,_-> PhysicalLeaf(r.getString(1),r.getLong(2),r.getLong(3)) },name,ledgerParents.toTypedArray()).single()
}
