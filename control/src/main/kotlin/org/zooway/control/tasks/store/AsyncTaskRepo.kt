package org.zooway.control.tasks.store

import org.springframework.stereotype.Repository
import org.zooway.common.billing.BillingMode
import org.zooway.common.tasks.BatchResource
import org.zooway.control.db.UNASSIGNED_UUID
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper

// Submission and attempt writes use the same JdbcTemplate and transaction as the caller.
internal fun JdbcTemplate.insertPendingSubmission(
    id: UUID, attempt: UUID, owner: UUID, batch: Boolean, endpoint: String, model: String, file: String?,
    createdAt: Long, api: String, body: ByteArray, deadline: Instant, accounting: BillingMode,
): Int =
    update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,purpose,input_file_id,
        created_at_ms,submission_request_id,submission_attempt_id,submission_api,submission_body,task_status,next_recovery_at,poll_deadline,accounting_mode)
        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,'pending_submission',now()+interval '5 minutes',?,?) ON CONFLICT DO NOTHING""",
        id.toString(), owner, if (batch) "batch" else "media", endpoint, model, if (batch) "batch" else "media_task",
        file.orEmpty(), createdAt, id, attempt, api, body, java.sql.Timestamp.from(deadline), accounting.wire)

internal fun JdbcTemplate.saveSubmissionLimits(id: UUID, limits: String) {
    update("""UPDATE async_task_resource SET last_update_time=clock_timestamp(), submission_media_limits=?::jsonb
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=?""", limits, id)
}

internal fun JdbcTemplate.dispatchSubmission(id: UUID, expectedAttempt: UUID, attempt: UUID, retry: Boolean): Boolean {
    val eligible = if (retry) "task_status='retry_pending' AND status_observed_at<=now()-interval '5 minutes'"
                   else "task_status='pending_submission' AND dispatch_started_at=TIMESTAMPTZ 'epoch'"
    // Claim and journal the POST together. A lost acknowledgement grants no second dispatch for that attempt.
    return update("""WITH dispatched AS (UPDATE async_task_resource SET last_update_time=clock_timestamp(), submission_attempt_id=?, dispatch_started_at=now(),
        task_status='pending_submission',status_observed_at=now(),submission_trace='{}',
        submission_retries=submission_retries+?,next_recovery_at=now()+interval '5 minutes'
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=? AND submission_attempt_id=? AND upstream_id='' AND NOT deleted
        AND submission_body<>''::bytea AND poll_deadline>clock_timestamp() AND $eligible RETURNING submission_retries)
        INSERT INTO async_task_attempt(request_id,attempt_id,retry_number) SELECT ?,?,submission_retries FROM dispatched""",
        attempt, if (retry) 1 else 0, id, expectedAttempt, id, attempt) == 1
}

// Claim due jobs in one statement so concurrent recovery workers take disjoint sets.
internal fun <T : Any> JdbcTemplate.claimSubmissionRecovery(endpoints: Set<String>, row: RowMapper<T>): List<T> =
    query("""WITH due AS (SELECT id FROM async_task_resource WHERE upstream_id='' AND NOT deleted
        AND poll_deadline>now()
        AND next_recovery_at<>TIMESTAMPTZ 'epoch' AND next_recovery_at<=now() AND endpoint_id=ANY(?::text[]) ORDER BY next_recovery_at,id LIMIT 8 FOR UPDATE SKIP LOCKED)
        , claimed AS (UPDATE async_task_resource b SET last_update_time=clock_timestamp(), next_recovery_at=now()+interval '1 minute' FROM due WHERE b.id=due.id RETURNING b.*)
        SELECT c.*,nullif(a.provider_status,-1) AS provider_status,nullif(a.provider_message,'') AS provider_message FROM claimed c LEFT JOIN async_task_attempt a
        ON a.request_id=c.submission_request_id AND a.attempt_id=c.submission_attempt_id AND NOT a.deleted""",
        row, endpoints.toTypedArray())

internal fun JdbcTemplate.recordSubmissionResult(
    id: UUID, attempt: UUID, state: String, status: Int?, message: String?,
): Int {
    val retry = state == "retry_pending"
    val lookup = state == "acceptance_unknown"
    return update("""WITH changed AS (UPDATE async_task_resource SET last_update_time=clock_timestamp(),
        task_status=CASE WHEN ? AND timed_out_at<>TIMESTAMPTZ 'epoch' THEN 'acceptance_unknown' ELSE ? END,status_observed_at=now(),
        submission_body=CASE WHEN ? THEN submission_body ELSE ''::bytea END,
        next_recovery_at=CASE WHEN timed_out_at<>TIMESTAMPTZ 'epoch' THEN TIMESTAMPTZ 'epoch'
            WHEN ? OR (? AND (kind='batch' OR submission_trace<>'{}'::jsonb)
            AND dispatch_started_at>now()-interval '1 day') THEN now()+interval '5 minutes' ELSE TIMESTAMPTZ 'epoch' END
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=? AND submission_attempt_id=? AND upstream_id='' AND NOT deleted AND dispatch_started_at<>TIMESTAMPTZ 'epoch'
        AND (task_status='pending_submission' OR (task_status='acceptance_unknown' AND submission_body<>''::bytea)
            OR (task_status='retry_pending' AND NOT ? AND EXISTS (SELECT FROM async_task_attempt a
                WHERE a.request_id=submission_request_id AND a.attempt_id=submission_attempt_id AND a.provider_status=? AND NOT a.deleted)))
        RETURNING submission_request_id,submission_attempt_id,task_status)
        UPDATE async_task_attempt a SET last_update_time=clock_timestamp(), outcome=changed.task_status,observed_at=now(),provider_status=?,provider_message=coalesce(?,'')
        FROM changed WHERE a.request_id=changed.submission_request_id AND a.attempt_id=changed.submission_attempt_id AND NOT a.deleted""",
        retry, state, retry, retry, lookup, id, attempt, retry, status, status ?: -1, message)
}

// The result update already holds the task row. Only a definite rejection ends pending metering.
internal fun JdbcTemplate.confirmRejection(id: UUID): Boolean =
    update("""UPDATE async_task_resource SET last_update_time=clock_timestamp(),
        meter_status=CASE WHEN meter_status='pending' THEN 'not_billable' ELSE meter_status END
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=? AND task_status='rejected'
        AND upstream_id='' AND NOT deleted AND NOT EXISTS (SELECT FROM async_task_attempt
            WHERE request_id=submission_request_id AND (provider_task_id<>'' OR provider_status>=500
                OR provider_status IN (408,409) OR outcome IN ('awaiting_response','acceptance_unknown')))""", id) == 1

internal fun JdbcTemplate.retainUnknownSubmission(id: UUID) {
    update("""UPDATE async_task_resource SET last_update_time=clock_timestamp(), task_status='acceptance_unknown',
        next_recovery_at=CASE WHEN timed_out_at=TIMESTAMPTZ 'epoch' AND (kind='batch' OR submission_trace<>'{}'::jsonb)
            THEN now()+interval '5 minutes' ELSE TIMESTAMPTZ 'epoch' END
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=?""", id)
}

internal fun JdbcTemplate.recordLookupMiss(id: UUID, attempt: UUID) {
    // The five-minute scan can race the original HTTP callback. Keep its body through one more scan
    // to let a definitive reply schedule a retry. A missing receipt on its own can never grant a POST.
    update("""WITH checked AS (UPDATE async_task_resource SET last_update_time=clock_timestamp(), task_status='acceptance_unknown',
        status_observed_at=CASE WHEN task_status='pending_submission' THEN now() ELSE status_observed_at END,
        submission_body=CASE WHEN task_status='pending_submission' THEN submission_body ELSE ''::bytea END,
        next_recovery_at=CASE WHEN (task_status='pending_submission' AND submission_body<>''::bytea)
            OR ((kind='batch' OR submission_trace<>'{}'::jsonb) AND dispatch_started_at>now()-interval '1 day')
            THEN now()+interval '5 minutes' ELSE TIMESTAMPTZ 'epoch' END
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=? AND submission_attempt_id=? AND upstream_id='' AND NOT deleted AND dispatch_started_at<>TIMESTAMPTZ 'epoch'
        AND next_recovery_at<>TIMESTAMPTZ 'epoch' AND next_recovery_at<=now()+interval '1 minute' AND task_status IN ('pending_submission','acceptance_unknown')
        RETURNING submission_request_id,submission_attempt_id)
        UPDATE async_task_attempt a SET last_update_time=clock_timestamp(), outcome='acceptance_unknown',observed_at=now() FROM checked
        WHERE a.request_id=checked.submission_request_id AND a.attempt_id=checked.submission_attempt_id AND NOT a.deleted AND a.outcome='awaiting_response'""", id, attempt)
}

internal fun JdbcTemplate.bindTaskReceipt(
    request: UUID, attempt: UUID, team: UUID, resource: BatchResource, origin: String?,
): Int {
    // HTTP completion and JSONL replay can bind competing attempts at the same time. Take the same single
    // task row as recordSubmissionResult(), before updating an attempt. Only the first receipt binds the customer resource.
    return queryForObject("""WITH known AS (SELECT b.submission_request_id,b.upstream_id FROM async_task_resource b WHERE b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=? AND NOT b.deleted
        AND b.team_id=? AND b.kind=? AND b.endpoint_id=? AND b.public_model=? AND b.submission_api=?
        AND b.input_file_id=? AND b.dispatch_started_at<>TIMESTAMPTZ 'epoch'
        AND (b.submission_attempt_id=? OR EXISTS (SELECT FROM async_task_attempt a
            WHERE a.request_id=b.submission_request_id AND a.attempt_id=? AND NOT a.deleted)) FOR UPDATE OF b),
        receipt AS (UPDATE async_task_attempt a SET last_update_time=clock_timestamp(), provider_task_id=?,outcome='accepted',observed_at=now()
            FROM known WHERE a.request_id=known.submission_request_id AND a.attempt_id=? AND NOT a.deleted AND a.provider_task_id='')
        , bound AS (UPDATE async_task_resource b SET last_update_time=clock_timestamp(), id=?,upstream_id=?,media_submission=?::jsonb,task_status='accepted',
        meter_status=CASE WHEN b.task_status='rejected' AND b.meter_status='not_billable' THEN 'pending' ELSE b.meter_status END,
        submission_attempt_id=?,status_observed_at=now(),next_poll_at=CASE WHEN kind='media' AND timed_out_at<>TIMESTAMPTZ 'epoch'
        THEN TIMESTAMPTZ 'epoch' ELSE now() END,next_recovery_at=TIMESTAMPTZ 'epoch',submission_body=''::bytea
        FROM known WHERE b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=known.submission_request_id AND b.upstream_id=''
        AND NOT EXISTS (SELECT FROM async_task_resource bound WHERE bound.kind=? AND bound.endpoint_id=?
            AND bound.upstream_id<>'' AND bound.upstream_id=?) RETURNING 1),
        conflict AS (UPDATE async_task_resource b SET last_update_time=clock_timestamp(), conflicting_provider_task_id=? FROM known
            WHERE b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=known.submission_request_id AND known.upstream_id<>'' AND known.upstream_id<>?
            AND b.conflicting_provider_task_id='')
        SELECT count(*)::integer FROM bound""", Int::class.java,
        request, team, resource.kind(), resource.endpointId(), resource.publicModel(), resource.mediaSubmission()?.api() ?: "openai-batch",
        resource.inputFileId().orEmpty(), attempt, attempt, resource.upstreamId(), attempt, resource.id(), resource.upstreamId(), origin ?: "{}", attempt,
        resource.kind(), resource.endpointId(), resource.upstreamId(), resource.upstreamId(), resource.upstreamId())!!
}

internal fun JdbcTemplate.saveTaskTrace(
    request: UUID, attempt: UUID, owner: UUID, endpoint: String, api: String, model: String, trace: String,
) {
    // Log replay and the live Gateway may report the same header after the original request has finished.
    update("""UPDATE async_task_resource SET last_update_time=clock_timestamp(), submission_trace=?::jsonb,
        next_recovery_at=CASE WHEN task_status='acceptance_unknown' AND timed_out_at=TIMESTAMPTZ 'epoch'
        THEN greatest(now(),dispatch_started_at+interval '5 minutes') ELSE next_recovery_at END
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=? AND submission_attempt_id=? AND team_id=? AND kind='media' AND endpoint_id=? AND NOT deleted
        AND submission_api=? AND public_model=? AND upstream_id='' AND submission_trace='{}'::jsonb
        AND dispatch_started_at<>TIMESTAMPTZ 'epoch' AND task_status IN ('pending_submission','acceptance_unknown')""",
        trace, request, attempt, owner, endpoint, api, model)
}

internal fun JdbcTemplate.observeTaskStatus(
    id: String, team: UUID?, kind: String?, state: String, queuePoll: Boolean,
): UUID? =
    query("""UPDATE async_task_resource SET last_update_time=clock_timestamp(), task_status=?, status_observed_at=now(),
        next_poll_at=CASE WHEN ? AND meter_status='review' AND timed_out_at<>TIMESTAMPTZ 'epoch' THEN now() ELSE next_poll_at END
        WHERE id=? AND upstream_id<>'' AND NOT deleted
        AND (?::uuid IS NULL OR (team_id=? AND kind=?)) AND task_status IN ('accepted','queued','running','unknown') AND task_status<>?
        AND NOT (task_status='running' AND ?='queued') RETURNING nullif(submission_request_id,'$UNASSIGNED_UUID')""", { row, _ -> row.getObject(1, UUID::class.java) },
        state, queuePoll, id, team, team, kind, state, state).singleOrNull()

internal fun JdbcTemplate.insertTaskFile(team: UUID, kind: String, id: String, resource: BatchResource) {
    update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,upstream_id,purpose,input_file_id,created_at_ms)
        VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""", id, team, kind, resource.endpointId(), resource.publicModel(),
        resource.upstreamId(), resource.purpose(), resource.inputFileId().orEmpty(), resource.createdAt())
}

internal fun JdbcTemplate.deleteTaskResource(team: UUID, kind: String, id: String) {
    update("""UPDATE async_task_resource b SET last_update_time=clock_timestamp(), deleted=true WHERE team_id=? AND kind=? AND id=? AND NOT b.deleted
        AND (kind='file' OR (kind='media' AND (concurrency_released_at<>TIMESTAMPTZ 'epoch'
            OR (concurrency_customer_operation_id='$UNASSIGNED_UUID' AND concurrency_provider_key='')) AND EXISTS ($CONFIRMED_MEDIA_RESULT)))""", team, kind, id)
}

internal fun JdbcTemplate.lockMediaReceipt(
    endpoint: String, native: String, team: String?, model: String?, api: String?, creation: Pair<UUID, UUID>?,
): Pair<String, Boolean>? {
    // Creation and GET receipts can compete for the same slot. Observe release and change state under one row lock.
    val args = mutableListOf<Any?>(endpoint, native, team, model, api)
    val original = if (creation == null) "" else {
        args += creation.first
        args += creation.second
        "AND submission_request_id=? AND submission_attempt_id=?"
    }
    return query("""SELECT id,
        concurrency_released_at=TIMESTAMPTZ 'epoch' AND (concurrency_provider_key<>'' OR concurrency_customer_operation_id<>'$UNASSIGNED_UUID')
        FROM async_task_resource WHERE kind='media' AND endpoint_id=? AND upstream_id<>'' AND upstream_id=? AND team_id::text=? AND public_model=?
        AND submission_api=? AND NOT deleted $original FOR UPDATE""",
        { r,_ -> r.getString(1) to r.getBoolean(2) }, *args.toTypedArray()).singleOrNull()
}

internal fun JdbcTemplate.confirmTaskMeter(id: String, state: String) {
    update("""UPDATE async_task_resource SET meter_status=?,last_update_time=clock_timestamp()
        WHERE id=? AND NOT deleted AND meter_status IN ('pending','review') AND meter_status<>?""", state, id, state)
}

// One statement assigns each due task to one Pod. An interrupted poll becomes eligible again.
internal fun <T : Any> JdbcTemplate.claimMediaPoll(endpoints: Set<String>, row: RowMapper<T>): List<T> =
    query("""WITH due AS (SELECT id FROM async_task_resource
        WHERE NOT deleted AND kind='media' AND upstream_id<>'' AND meter_status='pending' AND poll_deadline>now()
        AND next_poll_at<=now() AND endpoint_id=ANY(?::text[])
        ORDER BY next_poll_at,id LIMIT 8 FOR UPDATE SKIP LOCKED)
        UPDATE async_task_resource b SET last_update_time=clock_timestamp(), next_poll_at=now()+interval '1 minute' FROM due WHERE b.id=due.id
        RETURNING b.id,b.team_id,b.upstream_id,b.endpoint_id,b.public_model,b.media_submission""", row, endpoints.toTypedArray())

// A single statement leases due jobs across Gateway Pods. A crashed worker releases its jobs by expiry.
internal fun <T : Any> JdbcTemplate.claimBatchMeterJobs(endpoints: Set<String>, mapper: RowMapper<T>): List<T> =
    query("""WITH due AS (SELECT id FROM async_task_resource WHERE kind='batch' AND NOT deleted AND (
        (meter_status='pending' AND poll_deadline>now()) OR
        (meter_status='review' AND timed_out_at<>TIMESTAMPTZ 'epoch' AND next_poll_at<>TIMESTAMPTZ 'epoch' AND late_meter_claims<3))
        AND upstream_id<>'' AND endpoint_id=ANY (?::text[]) AND next_poll_at<=now() ORDER BY next_poll_at,id LIMIT 2 FOR UPDATE SKIP LOCKED)
        UPDATE async_task_resource b SET last_update_time=clock_timestamp(), next_poll_at=now()+interval '10 minutes',
        late_meter_claims=CASE WHEN b.meter_status='review' THEN b.late_meter_claims+1 ELSE b.late_meter_claims END
        FROM due,async_task_resource f
        WHERE b.id=due.id AND f.id=b.input_file_id AND f.team_id=b.team_id
        RETURNING b.id,b.upstream_id,f.upstream_id,b.endpoint_id,b.public_model,nullif(b.submission_request_id,'$UNASSIGNED_UUID')""",
        mapper, endpoints.toTypedArray())

internal fun JdbcTemplate.markBatchMeterReview(id: String) =
    update("UPDATE async_task_resource SET last_update_time=clock_timestamp(), meter_status='review' WHERE id=?", id)

// A page import and a concurrent finish must agree on the booked rows. Each locks the same job
// until the caller commits its page or finishes checking the evidence and returning unused holds.
internal fun JdbcTemplate.lockBatchForImport(job: String) {
    queryForList("SELECT id FROM async_task_resource WHERE id=? FOR UPDATE", String::class.java, job)
}

internal fun JdbcTemplate.lockBatchForSettlement(id: String) =
    queryForList("""SELECT submission_request_id,submission_attempt_id,accounting_mode,
        team_id,concurrency_key_id,created_at_ms FROM async_task_resource WHERE id=? AND NOT deleted FOR UPDATE""", id).singleOrNull()

// Zero claims can mean a new recheck was requested while the previous poll was still running.
// Preserve its due time on incomplete evidence. An unscheduled job keeps its epoch sentinel.
internal fun JdbcTemplate.finishBatchMetering(id: String, accounted: Boolean) =
    update("""UPDATE async_task_resource SET last_update_time=clock_timestamp(), meter_status=?,
        next_poll_at=CASE WHEN NOT ? AND meter_status='review' AND late_meter_claims<3
            THEN next_poll_at ELSE TIMESTAMPTZ 'epoch' END
        WHERE kind='batch' AND id=? AND (meter_status='pending' OR (meter_status='review'
            AND (timed_out_at<>TIMESTAMPTZ 'epoch' OR ?))) AND NOT deleted""",
        if (accounted) "collected" else "review", accounted, id, accounted)

internal fun JdbcTemplate.deferBatchMetering(id: String) =
    update("""UPDATE async_task_resource SET last_update_time=clock_timestamp(), next_poll_at=now()+interval '1 minute'
        WHERE kind='batch' AND id=? AND meter_status='pending' AND NOT deleted""", id)

internal fun JdbcTemplate.requestBatchRecheck(id: String) =
    update("""UPDATE async_task_resource SET last_update_time=clock_timestamp(),
        late_meter_claims=0, meter_status=CASE WHEN poll_deadline<=now() THEN 'review' ELSE 'pending' END,
        next_poll_at=CASE WHEN upstream_id='' THEN TIMESTAMPTZ 'epoch' ELSE now() END
        WHERE kind='batch' AND id=? AND meter_status<>'collected' AND NOT deleted""", id)

internal fun <T : Any> JdbcTemplate.expireDueBatches(mapper: RowMapper<T>): List<T> =
    query("""WITH due AS (SELECT id FROM async_task_resource WHERE kind='batch' AND NOT deleted
        AND poll_deadline>TIMESTAMPTZ 'epoch' AND poll_deadline<=now() AND timed_out_at=TIMESTAMPTZ 'epoch'
        AND meter_status<>'collected' AND task_status<>'rejected' ORDER BY poll_deadline,id LIMIT 64 FOR UPDATE SKIP LOCKED)
        UPDATE async_task_resource b SET meter_status='review', timed_out_at=now(),
        next_poll_at=CASE WHEN upstream_id<>'' AND (
            (status_observed_at>=poll_deadline AND task_status IN ('accepted','succeeded','failed','cancelled','expired'))
            OR (meter_status='review' AND next_poll_at BETWEEN poll_deadline AND now()))
            THEN now() ELSE TIMESTAMPTZ 'epoch' END,
        next_recovery_at=TIMESTAMPTZ 'epoch',submission_body=''::bytea,last_update_time=clock_timestamp()
        FROM due WHERE b.id=due.id RETURNING b.id,b.submission_request_id,b.endpoint_id,
        coalesce(($BATCH_TIMEOUT_RELEASE),false)""", mapper)

// Each timeout worker takes a disjoint page. Keep those rows locked through receipt replay and
// the final marking so a concurrent collector cannot settle the same task between those steps.
internal fun <T : Any> JdbcTemplate.lockExpiredMediaTasks(mapper: RowMapper<T>): List<T> =
    query("""SELECT submission_request_id,endpoint_id,upstream_id,dispatch_started_at<>TIMESTAMPTZ 'epoch'
        FROM async_task_resource WHERE kind='media' AND NOT deleted AND poll_deadline>TIMESTAMPTZ 'epoch'
        AND poll_deadline<=now() AND timed_out_at=TIMESTAMPTZ 'epoch' AND meter_status<>'collected'
        AND task_status<>'rejected' ORDER BY poll_deadline,id LIMIT 64 FOR UPDATE SKIP LOCKED""", mapper)

internal fun <T : Any> JdbcTemplate.reviewExpiredMediaTasks(requests: Array<UUID>, mapper: RowMapper<T>): List<T> =
    query("""UPDATE async_task_resource SET meter_status='review',timed_out_at=now(),next_poll_at=TIMESTAMPTZ 'epoch',
        next_recovery_at=TIMESTAMPTZ 'epoch',submission_body=DEFAULT,last_update_time=clock_timestamp()
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=ANY(?::uuid[]) AND meter_status<>'collected'
        RETURNING submission_request_id,endpoint_id""", mapper, requests)

internal fun JdbcTemplate.rejectUnsentMediaTasks(requests: List<UUID>): List<UUID> =
    query("""UPDATE async_task_resource SET task_status='rejected',meter_status='not_billable',next_poll_at=TIMESTAMPTZ 'epoch',
        next_recovery_at=TIMESTAMPTZ 'epoch',submission_body=DEFAULT,status_observed_at=now(),last_update_time=clock_timestamp()
        WHERE kind='media' AND submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=ANY(?::uuid[]) AND upstream_id=''
        AND dispatch_started_at=TIMESTAMPTZ 'epoch' AND task_status='pending_submission' AND NOT deleted RETURNING submission_request_id""",
        { r, _ -> r.getObject(1, UUID::class.java) }, requests.toTypedArray())

internal data class TaskPermitOwner(val team: UUID, val key: UUID?, val model: String, val endpoint: String, val released: Boolean)

internal fun JdbcTemplate.lockTaskPermitOwner(requestId: UUID): TaskPermitOwner? =
    query("""SELECT team_id,nullif(concurrency_key_id,'$UNASSIGNED_UUID'),public_model,endpoint_id,concurrency_released_at<>TIMESTAMPTZ 'epoch'
        FROM async_task_resource WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=? AND kind IN ('batch','media') AND NOT deleted FOR UPDATE""", { r, _ ->
        TaskPermitOwner(r.getObject(1, UUID::class.java), r.getObject(2, UUID::class.java), r.getString(3), r.getString(4), r.getBoolean(5))
    }, requestId).singleOrNull()

internal fun JdbcTemplate.bindTaskPermit(requestId: UUID, keyId: UUID, customer: UUID?, provider: String?) {
    update("""UPDATE async_task_resource SET concurrency_key_id=?,concurrency_customer_operation_id=?,concurrency_provider_key=?,last_update_time=clock_timestamp()
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=?""", keyId, customer ?: UUID(0, 0), provider.orEmpty(), requestId)
}

internal fun JdbcTemplate.releaseTaskPermits(requestIds: List<UUID>, reviewedReason: String?): List<Pair<UUID, Long>> =
    query("""UPDATE async_task_resource SET concurrency_released_at=clock_timestamp(),concurrency_release_reason=coalesce(?,''),last_update_time=clock_timestamp()
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=ANY(?::uuid[])
        AND concurrency_key_id<>'$UNASSIGNED_UUID' AND concurrency_released_at=TIMESTAMPTZ 'epoch' AND (conflicting_provider_task_id='' OR ?::text IS NOT NULL)
        RETURNING nullif(concurrency_customer_operation_id,'$UNASSIGNED_UUID'),
            floor(extract(epoch FROM concurrency_released_at)*1000)::bigint""",
        { r, _ -> r.getObject(1, UUID::class.java)?.let { it to r.getLong(2) } }, reviewedReason, requestIds.toTypedArray(), reviewedReason).filterNotNull()

// The list is a point-in-time hint. Recheck this same rule under the existing row lock before release.
internal const val TASK_SLOT_RELEASED = "b.concurrency_released_at<>TIMESTAMPTZ 'epoch'"
internal const val TASK_SLOT_HELD = """NOT ($TASK_SLOT_RELEASED)
    AND (b.concurrency_provider_key<>'' OR b.concurrency_customer_operation_id<>'$UNASSIGNED_UUID')"""
internal const val TASK_SLOT_RELEASABLE = """($TASK_SLOT_HELD) AND b.submission_request_id<>'$UNASSIGNED_UUID'
    AND b.concurrency_key_id<>'$UNASSIGNED_UUID' AND octet_length(b.submission_body)=0
    AND (b.timed_out_at<>TIMESTAMPTZ 'epoch' OR b.task_status IN ('acceptance_unknown','unknown')
        OR (b.conflicting_provider_task_id<>'' AND b.task_status IN ('succeeded','failed','cancelled','expired','rejected')))"""

internal data class TaskPermitState(val releasable: Boolean, val released: Boolean, val reason: String?)

internal fun JdbcTemplate.lockTaskPermitState(requestId: UUID): TaskPermitState? =
    query("""SELECT ($TASK_SLOT_RELEASABLE),($TASK_SLOT_RELEASED),nullif(concurrency_release_reason,'')
        FROM async_task_resource b
        WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=? AND kind IN ('batch','media') AND (NOT deleted OR concurrency_release_reason<>'')
        FOR UPDATE""", { r, _ ->
        TaskPermitState(r.getBoolean(1),r.getBoolean(2),r.getString(3))
    }, requestId).singleOrNull()

@Repository
internal class AsyncTaskRepo(private val db: JdbcTemplate) {
    fun markMediaMeterCollected(task: String) {
        db.update("""UPDATE async_task_resource SET meter_status='collected',last_update_time=clock_timestamp()
            WHERE id=? AND meter_status<>'collected' AND NOT deleted""", task)
    }
}
