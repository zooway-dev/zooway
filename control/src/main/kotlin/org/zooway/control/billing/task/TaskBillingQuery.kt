package org.zooway.control.billing.task

import org.zooway.control.batch.manifest.BATCH_INPUT_JOIN
import org.zooway.control.catalog.teamBatchEndpoints
import org.zooway.control.db.ReceiptRows
import org.zooway.control.db.UNASSIGNED_UUID
import org.zooway.control.events.uuidOrNull
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.activeFileTask(id: String) = queryForObject("""SELECT EXISTS(SELECT FROM billing_request h
    JOIN async_task_resource j ON j.submission_request_id<>'$UNASSIGNED_UUID' AND j.submission_request_id=h.hold_batch_parent WHERE h.request_id=? AND j.meter_status IS DISTINCT FROM 'collected'
    AND j.task_status IS DISTINCT FROM 'rejected' AND NOT j.deleted)""", Boolean::class.java,id) == true

internal fun JdbcTemplate.quotedBatchFile(request: UUID, team: UUID, endpoint: String, model: String): Map<String, Any?>? =
    queryForList("""SELECT f.upstream_id,k.provider_id,m.context_window,m.max_output_tokens,
        EXISTS(SELECT FROM (${teamBatchEndpoints("job.team_id", "job.public_model")}) a WHERE a.endpoint_id=f.endpoint_id) AS allowed
        FROM async_task_resource job
        JOIN async_task_resource f ON f.id=job.input_file_id AND f.kind='file' AND f.team_id=job.team_id AND NOT f.deleted
        $BATCH_INPUT_JOIN
        JOIN catalog_endpoint e ON e.id=k.endpoint_id AND e.provider_id=k.provider_id JOIN catalog_model m ON m.id=e.model_id
        WHERE job.submission_request_id<>'$UNASSIGNED_UUID' AND job.submission_request_id=? AND job.team_id=? AND f.endpoint_id=? AND job.endpoint_id=f.endpoint_id
        AND f.public_model=job.public_model AND job.public_model=?
        AND k.outbound_model=coalesce(nullif(e.provider_endpoint_id,''),nullif(e.upstream_model,''),m.model_code) AND NOT job.deleted""",
        request, team, endpoint, model).singleOrNull()

// Archived identities still exclude separate billing of a replayed task.
internal fun JdbcTemplate.hasMediaSubmission(
    request: UUID, attempt: UUID, team: UUID, endpoint: String, model: String?, api: String?,
): Boolean =
    queryForObject("""SELECT EXISTS (SELECT FROM async_task_resource b WHERE b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=?
        AND (b.submission_attempt_id=? OR EXISTS (SELECT FROM async_task_attempt a
            WHERE a.request_id=b.submission_request_id AND a.attempt_id=?))
        AND b.team_id=? AND b.kind='media' AND b.endpoint_id=? AND b.public_model=? AND b.submission_api=?)""", Boolean::class.java,
        request, attempt, attempt, team, endpoint, model, api) == true

// A late bill belongs to the original owner even after the task was hidden.
internal fun JdbcTemplate.bindMediaOwner(endpoint: String, taskId: String, bind: (ResultSet) -> Unit): Boolean =
    query("""SELECT team_id,public_model,media_submission FROM async_task_resource
        WHERE kind='media' AND endpoint_id=? AND upstream_id<>'' AND upstream_id=?""", { r, _ ->
        bind(r)
        true
    }, endpoint, taskId).singleOrNull() == true

internal fun JdbcTemplate.nativeProviderMismatch(endpoint: String, provider: String?): Boolean =
    queryForObject("SELECT EXISTS(SELECT FROM catalog_endpoint WHERE id=? AND provider_id<>?)",
        Boolean::class.java, endpoint, provider) == true

internal fun JdbcTemplate.dispatchedHolds(candidates: Map<String,LocalDate?>, ignoreNewTask: Boolean = false): Set<String> {
    if (candidates.isEmpty()) return emptySet()
    val rows = ReceiptRows("text,date,uuid",candidates.map { (id,week) -> listOf(id,week,uuidOrNull(id)) })
    return queryForList("""WITH input AS MATERIALIZED (
        SELECT v.id,v.uid,coalesce(v.week,billing_uuid_week(v.id),
            (SELECT ref.ledger_week FROM billing_reference_week ref WHERE ref.kind='request' AND ref.reference=v.id)) week
        FROM ${rows.sql} v(id,week,uid))
        SELECT i.id FROM input i WHERE EXISTS(SELECT FROM billing_request h WHERE (h.ledger_week,h.request_id)=(i.week,i.id)
            AND (h.outcome_fact->>'dispatched'='true' OR h.outcome_fact->>'_everDispatched'='true'))
        OR EXISTS(SELECT FROM billing_attempt a WHERE (a.ledger_week,a.request_id)=(i.week,i.id)
            AND (octet_length(a.start_fingerprint)>0 OR octet_length(a.finish_fingerprint)>0))
        OR EXISTS(SELECT FROM billing_native_usage n WHERE n.request_id=i.id AND (n.payload->>'operation'='create' OR n.delivery->>'dispatched'='true'))
        OR EXISTS(SELECT FROM async_task_resource b WHERE b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=i.uid
            AND b.kind='media' AND (NOT ? OR b.dispatch_started_at<>TIMESTAMPTZ 'epoch' OR b.task_status<>'pending_submission'))""",
        String::class.java,*rows.args,ignoreNewTask).filterNotNull().toSet()
}

internal fun JdbcTemplate.hasPendingMediaTask(id: UUID?): Boolean =
    queryForObject("""SELECT EXISTS(SELECT FROM async_task_resource WHERE
        submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=? AND kind='media' AND task_status IN ('pending_submission','retry_pending','accepted','queued','running'))""",
        Boolean::class.java, id) == true

/** The outer UPDATE owns alias h and the second batch parameter identifies the metering job. */
internal const val METERED_BATCH_ROW = "SELECT FROM batch_meter_item m WHERE m.batch_id=? AND m.request_id=h.request_id AND NOT m.deleted"
