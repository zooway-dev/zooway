package org.zooway.control.observability.ingest

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class ReportSourceRepo(private val db: JdbcTemplate) {
    fun confirmedBillingOffset(role: String, instance: String, segment: String): Long? =
        db.queryForList("""SELECT confirmed_offset FROM report_source WHERE role=? AND instance=? AND stream='billing'
                AND segment=? AND NOT deleted""",Long::class.java,role,instance,segment).singleOrNull()

    fun pendingBilling(role: String, instance: String): List<Triple<String, Long, Long>> =
        db.query("""SELECT segment,confirmed_offset,observed_offset FROM report_source WHERE role=? AND instance=?
            AND stream='billing' AND NOT deleted AND confirmed_offset<observed_offset""",
            { r,_ -> Triple(r.getString(1),r.getLong(2),r.getLong(3)) },role,instance)

    fun clearPendingBilling(role: String, instance: String, segment: String) {
        db.update("""UPDATE report_source SET observed_offset=confirmed_offset,pending_since='epoch',last_update_time=clock_timestamp()
                WHERE role=? AND instance=? AND stream='billing' AND segment=? AND NOT deleted""",role,instance,segment)
    }

    private companion object { const val MATCH = "role=? AND instance=? AND stream=? AND segment=?" }

    fun synchronousCommit() = db.execute("SET LOCAL synchronous_commit = on")

    fun reserve(source: ReportSourceCursor, end: Long, digest: ByteArray) {
        if (source.externalEnd == 0L) db.update("""UPDATE report_source SET external_end=?,external_sha256=?,
            last_update_time=clock_timestamp() WHERE id=?""",end,digest,source.id)
    }

    fun offset(key: Array<String>, observed: Long?): ReportReceipt {
        if (observed != null && observed > 0) observeBacklog(key, observed)
        return db.query("SELECT confirmed_offset,deleted FROM report_source WHERE $MATCH", { row, _ ->
            if (row.getBoolean("deleted")) ReportReceipt(410) else ReportReceipt(200, row.getLong("confirmed_offset"))
        }, *key).singleOrNull() ?: ReportReceipt(404)
    }

    fun lockSource(key: Array<String>, offset: Long): ReportSourceCursor? {
        if (offset == 0L) db.update("""INSERT INTO report_source(role,instance,stream,segment)
            VALUES (?,?,?,?) ON CONFLICT (role,instance,stream,segment) DO NOTHING""",*key)
        return db.query("""SELECT id,confirmed_offset,pending_line,deleted,external_end,external_sha256
            FROM report_source WHERE $MATCH FOR UPDATE""", { row,_ ->
            ReportSourceCursor(row.getLong(1),row.getLong(2),row.getBytes(3),row.getBoolean(4),row.getLong(5),row.getBytes(6))
        },*key).singleOrNull()
    }

    fun checkRange(source: ReportSourceCursor, start: Long, end: Long, digest: ByteArray): ReportReceipt? = when {
        source.deleted -> ReportReceipt(410)
        start > source.confirmed -> ReportReceipt(409,source.confirmed)
        end == start -> ReportReceipt(204,source.confirmed)
        start < source.confirmed -> replay(source,start,end,digest)
        source.externalEnd != 0L && source.externalEnd != end ->
            ReportReceipt(409,start,start,source.externalEnd)
        source.externalEnd != 0L && !source.externalDigest.contentEquals(digest) -> ReportReceipt(409,start)
        else -> null
    }

    fun acknowledge(source: ReportSourceCursor, offset: Long, end: Long, digest: ByteArray, batch: ReportChunk,
                            observed: Long?): ReportReceipt {
        db.update("""INSERT INTO report_batch(source_id,start_offset,end_offset,sha256,complete_events,expired_events)
                VALUES (?,?,?,?,?,?)""", source.id, offset, end, digest, batch.complete, batch.expired)
        db.update("""UPDATE report_source SET last_update_time=clock_timestamp(), external_end=0,external_sha256=''::bytea,
                confirmed_offset=?,pending_line=?,observed_offset=greatest(observed_offset,?),
                pending_since=CASE WHEN greatest(observed_offset,?)>? THEN statement_timestamp() ELSE TIMESTAMPTZ 'epoch' END WHERE id=?""",
                end, batch.tail, observed ?: end, observed ?: end, end, source.id)
        return ReportReceipt(204,end)
    }

    /** The producer can report a growing file independently of a rejected billing batch. Only new bytes move the high-water mark. */
    private fun observeBacklog(key: Array<String>, observed: Long) {
        db.update("""INSERT INTO report_source(role,instance,stream,segment,observed_offset,pending_since)
            VALUES (?,?,?,?,?,statement_timestamp())
            ON CONFLICT (role,instance,stream,segment) DO UPDATE SET last_update_time=clock_timestamp(), observed_offset=excluded.observed_offset,
                pending_since=coalesce(nullif(report_source.pending_since,TIMESTAMPTZ 'epoch'),statement_timestamp())
            WHERE NOT report_source.deleted AND excluded.observed_offset>greatest(report_source.observed_offset,report_source.confirmed_offset)""",
            *key, observed)
    }

    private fun replay(source: ReportSourceCursor, start: Long, end: Long, digest: ByteArray): ReportReceipt {
        // The digest of an acknowledged range remains the authority for retransmission after archival.
        val original = db.query("""SELECT start_offset,end_offset,sha256 FROM report_batch
            WHERE source_id=? AND start_offset<=? ORDER BY start_offset DESC LIMIT 1""",
            { r, _ -> Triple(r.getLong(1), r.getLong(2), r.getBytes(3)) }, source.id, start).single()
        if (original.first != start || original.second != end) {
            // A different slicing cannot be verified from a whole-batch digest; ask for the original range.
            return ReportReceipt(409, source.confirmed, original.first, original.second)
        }
        if (original.third.contentEquals(digest)) return ReportReceipt(204, source.confirmed)
        // lockSource serializes replays of this segment. Repeated digests keep their first observation,
        // including a retired entry, just as the original composite primary key did.
        db.update("""UPDATE report_batch SET last_update_time=clock_timestamp(),
            conflicts=conflicts || jsonb_build_object('receivedSha256',encode(?,'hex'),'observedAt',now(),
                'createTime',statement_timestamp(),'lastUpdateTime',statement_timestamp(),'deleted',false)
            WHERE source_id=? AND start_offset=? AND end_offset=?
            AND NOT EXISTS (SELECT FROM jsonb_array_elements(conflicts) c WHERE c->>'receivedSha256'=encode(?,'hex'))""",
            digest, source.id, start, end, digest)
        return ReportReceipt(409, source.confirmed)
    }
}
