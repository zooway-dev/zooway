package org.zooway.control.batch

import org.zooway.control.batch.manifest.BATCH_HISTORY_JOIN
import org.zooway.control.batch.manifest.BATCH_HISTORY_LINE
import org.zooway.control.billing.ledger.BATCH_LINE_ID_SQL
import org.zooway.control.db.UNASSIGNED_UUID
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

internal fun JdbcTemplate.batchMeterTotals(id: String) =
    queryForMap("""SELECT count(*) FILTER (WHERE m.delivered=1) AS ok,
        count(*) FILTER (WHERE m.delivered=0) AS failed,count(*) AS items,
        CASE WHEN count(*) FILTER(WHERE m.usage_tokens<0)>0 THEN -1 ELSE coalesce(sum(m.usage_tokens::numeric),0) END AS measured,
        count(*) FILTER (WHERE m.delivered=1 AND CASE b.accounting_mode WHEN 'off' THEN false
            WHEN 'usage-only' THEN m.usage_tokens<0 ELSE a.usage_status IS DISTINCT FROM 'consistent' END) AS missing_usage
        FROM batch_meter_item m JOIN async_task_resource b ON b.id=m.batch_id
        LEFT JOIN billing_attempt a ON b.accounting_mode='full' AND a.request_id=m.request_id AND a.attempt_id=m.request_id AND NOT a.deleted
        WHERE m.batch_id=? AND NOT m.deleted""", id)

internal fun JdbcTemplate.expectedBatchRows(id: String, parent: UUID?): Long? =
    queryForObject("""SELECT coalesce((SELECT k.row_count::bigint FROM async_task_resource b
        JOIN async_task_resource f ON f.id=b.input_file_id AND f.team_id=b.team_id AND f.endpoint_id=b.endpoint_id
        $BATCH_HISTORY_JOIN WHERE b.id=?),
        (SELECT nullif(count(*),0) FROM billing_request WHERE hold_batch_parent<>'$UNASSIGNED_UUID' AND hold_batch_parent=?))""",
        Long::class.java, id, parent)

internal data class BatchTerms(
    val team: UUID, val model: String, val endpoint: String, val submitted: Instant, val key: UUID?,
    val parent: UUID?, val file: String?, val held: Boolean, val mode: String,
)

@Repository
internal class BatchTaskQuery(private val db: JdbcTemplate) {
    fun terms(id: String): BatchTerms? =
        db.query("""SELECT b.team_id,b.public_model,b.endpoint_id,b.created_at_ms,
            nullif(b.concurrency_key_id,'$UNASSIGNED_UUID'),nullif(b.submission_request_id,'$UNASSIGNED_UUID'),k.file_id,
            EXISTS(SELECT FROM billing_request h WHERE h.hold_batch_parent<>'$UNASSIGNED_UUID' AND h.hold_batch_parent=b.submission_request_id), b.accounting_mode FROM async_task_resource b
            LEFT JOIN async_task_resource f ON f.id=b.input_file_id AND f.team_id=b.team_id AND f.endpoint_id=b.endpoint_id
            LEFT $BATCH_HISTORY_JOIN
            WHERE b.kind='batch' AND b.id=? AND NOT b.deleted""", { r, _ ->
                BatchTerms(r.getObject(1, UUID::class.java), r.getString(2), r.getString(3), Instant.ofEpochMilli(r.getLong(4)),
                    r.getObject(5, UUID::class.java), r.getObject(6, UUID::class.java), r.getString(7), r.getBoolean(8), r.getString(9))
            }, id).singleOrNull()

    fun lineIdentities(job: String, terms: BatchTerms, hashes: List<String>): Map<String,String> {
        // Already-booked, unfunded jobs used a NUL separator. Reuse the recorded bill on replay.
        // All new rows use the same identity as file wallet holds, including uncapped postpaid jobs.
        return db.query("""WITH ids AS (
            SELECT custom_hash,$BATCH_LINE_ID_SQL AS canonical,
                'batch-'||encode(sha256(convert_to(?,'UTF8')||decode('00','hex')||convert_to(custom_hash,'UTF8')),'hex') AS previous
            FROM unnest(?::text[]) h(custom_hash))
            SELECT i.custom_hash,coalesce(booked.request_id,i.canonical) FROM ids i
            LEFT JOIN batch_meter_item booked ON booked.batch_id=? AND booked.request_id=i.previous
            WHERE (NOT ? OR EXISTS(SELECT FROM billing_request w WHERE w.hold_batch_parent<>'$UNASSIGNED_UUID'
                AND w.hold_batch_parent=? AND w.hold_batch_custom_hash=i.custom_hash))
              AND (?::text IS NULL OR EXISTS($BATCH_HISTORY_LINE))""",
            { r,_ -> r.getString(1) to r.getString(2) },terms.parent?.toString() ?: job,job,hashes.toTypedArray(),job,
            terms.held,terms.parent,terms.file,terms.endpoint,terms.file).toMap()
    }

    // The admin API returns the JDBC column names as map keys. Keep both original deadline fields.
    fun reconciliation(id: String): Map<String, Any?>? =
        db.queryForList("""SELECT id,team_id,public_model,endpoint_id,meter_status,next_poll_at,
            poll_deadline AS batch_poll_deadline,timed_out_at AS batch_timed_out_at,concurrency_released_at,concurrency_release_reason,
            (SELECT count(*) FROM batch_meter_item WHERE batch_id=b.id AND NOT deleted) AS imported_items
            FROM async_task_resource b WHERE kind='batch' AND id=? AND NOT b.deleted""", id).singleOrNull()
}
