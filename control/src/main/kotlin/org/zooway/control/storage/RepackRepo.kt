package org.zooway.control.storage

import org.zooway.common.i18n.UiLanguage
import org.zooway.common.i18n.uiText
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.http.ControlProblem
import java.sql.DriverManager
import java.time.LocalDate
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

private val repackDetails = listOf("repack.start", "repack.lock", "repack.exit", "repack.switch",
    "repack.confirmedExit", "repack.extension", "repack.executable", "repack.version", "repack.manual",
    "repack.online", "repack.space", "repack.spaceUnknown", "storage.repack", "storage.lock", "storage.unknownWeek")

private const val runnerLock = 21470522716488523L

@Repository
internal class RepackRepo(
    private val db: JdbcTemplate,
    private val source: ControlDatabaseSettings,
    private val mapper: ObjectMapper,
) {
    fun enqueue(id: UUID, week: LocalDate, operatorId: UUID, acknowledgeExtraDisk: Boolean): Int =
        db.update("""INSERT INTO storage_repack_job(id,ledger_week,operator_id,acknowledge_extra_disk)
            VALUES (?,?,?,?) ON CONFLICT DO NOTHING""",id,week,operatorId,acknowledgeExtraDisk)

    fun job(id: UUID): Map<String,Any> = db.query("""SELECT id,ledger_week,operator_id,status,results::text,
        create_time,started_at,finished_at FROM storage_repack_job WHERE id=? AND NOT deleted""", { row,_ ->
        mapOf("id" to row.getString(1),"week" to row.getString(2),"operatorId" to row.getString(3),
            "status" to row.getString(4),"tables" to results(row.getString(5)),
            "createdAt" to row.getTimestamp(6).toInstant(),"startedAt" to row.getTimestamp(7).toInstant(),
            "finishedAt" to row.getTimestamp(8).toInstant())
    },id).singleOrNull() ?: throw ControlProblem(HttpStatus.NOT_FOUND,"REPACK_JOB_UNKNOWN","jobId",uiText("repack.unknown"))

    // The scheduled worker runs independently of any viewer. Translate only known, generated
    // details in the deserialized response, never the durable results or user-controlled values.
    private fun results(json: String) = mapper.readTree(json).also { tables ->
        val language = UiLanguage.current()
        for (table in tables) {
            val node = table.get("detail") ?: continue
            if (table !is ObjectNode) continue
            val detail = if (node.isString) node.stringValue() else continue
            if (detail.isBlank()) continue
            val localized = repackDetails.firstNotNullOfOrNull { key ->
                language.recorded(key, detail).takeIf { it != detail }
            }
            if (localized != null) table.put("detail", localized)
        }
    }

    fun tryLockRunner(): Boolean =
        db.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean::class.java, runnerLock) == true

    fun runnerConnected(id: UUID): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM pg_stat_activity WHERE datid=
            (SELECT oid FROM pg_database WHERE datname=current_database()) AND application_name IN (?, 'pg_repack'))""",
            Boolean::class.java,repackApplication(id)) == true

    fun failInterrupted(id: UUID): Int =
        db.update("""UPDATE storage_repack_job SET status='failed',finished_at=clock_timestamp(),
                results=(SELECT coalesce(jsonb_agg(CASE WHEN item->>'status' IN ('queued','running') THEN item||
                  jsonb_build_object('status','failed','detail',?::text,'finishedAt',clock_timestamp())
                  ELSE item END ORDER BY ord),'[]'::jsonb) FROM jsonb_array_elements(results) WITH ORDINALITY AS t(item,ord)),
                last_update_time=statement_timestamp() WHERE id=? AND status='interrupted' AND NOT deleted""",
            uiText("repack.confirmedExit"), id)

    // Competing Controls hold this lock for the entire child process, not just its launch. This
    // connection never occupies the main pool. Closing its session relinquishes the advisory lock.
    fun withCoordinator(run: (connected: () -> Boolean) -> Unit) {
        DriverManager.getConnection(source.jdbcUrl, source.dbUser, source.dbPassword).use { owner ->
            val acquired = owner.prepareStatement("SELECT pg_try_advisory_lock(?)").use { stmt ->
                stmt.setLong(1, runnerLock)
                stmt.executeQuery().use { it.next() && it.getBoolean(1) }
            }
            if (acquired) run { owner.isValid(2) }
        }
    }

    fun interrupt(id: UUID) {
        db.update("""UPDATE storage_repack_job SET status='interrupted',last_update_time=statement_timestamp()
            WHERE id=? AND status='running'""", id)
    }

    fun start(id: UUID, tables: List<Map<String,Any>>) {
        db.update("""UPDATE storage_repack_job SET status='running',started_at=clock_timestamp(),results=?::jsonb,
            last_update_time=statement_timestamp() WHERE id=? AND status='queued'""",mapper.writeValueAsString(tables),id)
    }

    fun save(id: UUID,tables: List<Map<String,Any>>,status: String) {
        val changed=db.update("""UPDATE storage_repack_job SET results=?::jsonb,status=?,finished_at=
            CASE WHEN ?='running' THEN finished_at ELSE clock_timestamp() END,last_update_time=statement_timestamp()
            WHERE id=? AND status='running'""",mapper.writeValueAsString(tables),status,status,id)
        check(changed==1) { "Ledger repack ownership changed" }
    }
}
