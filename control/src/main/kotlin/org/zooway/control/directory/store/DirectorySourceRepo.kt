package org.zooway.control.directory.store

import org.zooway.control.directory.DirectoryLease
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.MAX_DIRECTORY_ENTRIES
import org.zooway.control.directory.NO_RUN
import org.zooway.control.http.conflict
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class DirectorySourceRepo(private val db: JdbcTemplate) {
    // Lock only the source during edits. The operator singleton and provider follow in this order.
    fun locked(id: String): DirectorySource? =
        db.query("""SELECT s.*,p.last_update_time AS provider_version FROM directory_sync_source s
            JOIN external_identity_provider p ON p.id=s.identity_provider_id WHERE NOT s.deleted AND s.id=? FOR UPDATE OF s""",
            DirectorySourceRow, id).singleOrNull()

    fun insert(s: DirectorySource): Boolean =
        db.update("""INSERT INTO directory_sync_source(id,name,kind,identity_provider_id,authoritative_for_disable,
                enabled,schedule_interval_minutes,max_disable_ratio,max_disable_min_count,secret_env,config)
                VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT DO NOTHING""", s.id,s.name,s.kind,s.providerId,s.authoritative,
                s.enabled,s.intervalMinutes,s.maxDisableRatio,s.maxDisableMinCount,s.secretEnv,s.config.toString()) == 1

    fun update(s: DirectorySource) {
        db.update("""UPDATE directory_sync_source SET name=?,authoritative_for_disable=?,enabled=?,schedule_interval_minutes=?,
                max_disable_ratio=?,max_disable_min_count=?,secret_env=?,config=?::jsonb,config_version=config_version+1,
                lease_owner='',lease_epoch=lease_epoch+1,lease_until='epoch',active_run_id=?,next_run_at='epoch',
                last_update_time=clock_timestamp() WHERE id=?""",s.name,s.authoritative,s.enabled,s.intervalMinutes,
                s.maxDisableRatio,s.maxDisableMinCount,s.secretEnv,s.config.toString(),NO_RUN,s.id)
    }

    fun available(id: String, mode: String): Boolean =
        db.queryForObject("""SELECT lease_until<=clock_timestamp() AND (?<>'scheduled' OR next_run_at<=clock_timestamp())
            FROM directory_sync_source WHERE id=?""",Boolean::class.java,mode,id) == true

    fun claim(id: String, owner: String, run: UUID): Long =
        requireNotNull(db.queryForObject("""UPDATE directory_sync_source SET lease_owner=?,lease_epoch=lease_epoch+1,
            active_run_id=?,lease_until=clock_timestamp()+interval '5 minutes',next_run_at=clock_timestamp()+interval '5 minutes',
            last_update_time=clock_timestamp() WHERE id=? RETURNING lease_epoch""",Long::class.java,owner,run,id))

    // Renewal can never revive an expired lease. Even the final page must pass this fence.
    fun renew(run: DirectoryLease) {
        val changed = db.update("""UPDATE directory_sync_source SET lease_until=clock_timestamp()+interval '5 minutes',
            next_run_at=clock_timestamp()+interval '5 minutes',last_update_time=clock_timestamp() WHERE id=? AND config_version=?
            AND lease_epoch=? AND lease_owner=? AND active_run_id=? AND lease_until>clock_timestamp() AND enabled AND NOT deleted""",
            run.source.id,run.source.version,run.epoch,run.owner,run.key.id)
        if (changed != 1) conflict("Directory lease expired or was replaced.")
    }

    fun observeGrants(id: String, grants: Set<String>) {
        db.update("UPDATE directory_sync_source SET observed_grants=?,last_update_time=clock_timestamp() WHERE id=?",
            grants.sorted().toTypedArray(),id)
    }

    fun release(run: DirectoryLease) {
        db.update("""UPDATE directory_sync_source SET lease_owner='',lease_until='epoch',active_run_id=?,
            next_run_at=clock_timestamp()+schedule_interval_minutes*interval '1 minute',last_update_time=clock_timestamp()
            WHERE id=? AND lease_epoch=? AND lease_owner=? AND active_run_id=?""",NO_RUN,run.source.id,run.epoch,run.owner,run.key.id)
    }

    // A SCIM mutation already owns the source row. Reserve and release in its business transaction
    // so concurrent Controls share the limit and a failed create or delete leaves the count unchanged.
    fun reserveScimObject(source: String) {
        val updated = db.update("""UPDATE directory_sync_source SET scim_object_count=scim_object_count+1,
            last_update_time=statement_timestamp() WHERE id=? AND scim_object_count<?""",source,MAX_DIRECTORY_ENTRIES)
        if (updated != 1) conflict("This SCIM source has reached its limit of $MAX_DIRECTORY_ENTRIES Users and Groups.")
    }

    fun releaseScimObject(source: String) {
        db.update("""UPDATE directory_sync_source SET scim_object_count=scim_object_count-1,
            last_update_time=statement_timestamp() WHERE id=?""",source)
    }
}
