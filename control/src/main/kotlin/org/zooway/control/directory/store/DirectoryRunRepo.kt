package org.zooway.control.directory.store

import org.zooway.control.audit.AuditAttempt
import org.zooway.control.directory.DirectoryConfirmation
import org.zooway.control.directory.DirectoryRunKey
import org.zooway.control.directory.DirectorySource
import org.zooway.control.http.conflict
import java.sql.Timestamp
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

@Repository
internal class DirectoryRunRepo(private val db: JdbcTemplate) {
    private val json = JsonMapper.shared()

    fun create(source: DirectorySource, id: UUID, mode: String, operation: String, audit: AuditAttempt): DirectoryRunKey {
        val details = mapOf("operation" to operation, "providerVersion" to source.providerVersion.toString())
        val created = db.queryForObject("""INSERT INTO directory_sync_run(id,source_id,mode,config_version,details,audit_id,audit_time)
            VALUES (?,?,?,?,?::jsonb,?,?) RETURNING create_time""", Timestamp::class.java, id, source.id, mode,
            source.version, json.writeValueAsString(details), audit.id, audit.created)
        return DirectoryRunKey(id, checkNotNull(created), audit)
    }

    fun finish(key: DirectoryRunKey, status: String, stats: Map<String,Any?>, digest: String,
               details: Map<String,Any?>, reason: String): Boolean =
        db.update("""UPDATE directory_sync_run SET status=?,diff_digest=?,stats=?::jsonb,details=details || ?::jsonb,
            error_summary=?,last_update_time=clock_timestamp() WHERE id=? AND create_time=? AND status='running'""",
            status,digest,json.writeValueAsString(stats),json.writeValueAsString(details),reason,key.id,key.created) == 1

    fun interrupted(source: String): DirectoryRunKey? =
        db.query("""SELECT r.id,r.create_time,r.audit_id,r.audit_time FROM directory_sync_run r
            JOIN directory_sync_source s ON s.id=r.source_id AND s.active_run_id=r.id
            WHERE r.source_id=? AND r.status='running' AND NOT r.deleted""", { row,_ ->
            DirectoryRunKey(row.getObject(1,UUID::class.java),row.getTimestamp(2),AuditAttempt(row.getLong(3),row.getTimestamp(4)))
        }, source).singleOrNull()

    fun confirm(source: DirectorySource, approval: DirectoryConfirmation, digest: String, successor: UUID) {
        if (approval.configVersion != source.version || approval.diffDigest != digest) conflict("Preview differs from the current directory. Preview again.")
        val used = db.update("""UPDATE directory_sync_run SET details=details || jsonb_build_object('confirmedBy',?::text),
            last_update_time=clock_timestamp() WHERE id=? AND source_id=? AND mode='dry_run'
            AND NOT deleted AND status IN ('succeeded','tripped_guardrail') AND config_version=? AND diff_digest=?
            AND details->>'providerVersion'=? AND NOT jsonb_exists(details,'confirmedBy')""",successor.toString(),approval.runId,
            source.id,source.version,digest,source.providerVersion.toString())
        if (used != 1) conflict("Directory confirmation requires an unused matching preview for this source and version.")
    }
}
