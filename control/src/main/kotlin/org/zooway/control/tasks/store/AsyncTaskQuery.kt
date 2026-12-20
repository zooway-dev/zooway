package org.zooway.control.tasks.store

import org.springframework.stereotype.Repository
import org.zooway.common.tasks.MediaTaskPage
import org.zooway.common.tasks.BatchResource
import org.zooway.control.db.UNASSIGNED_UUID
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper

internal fun JdbcTemplate.submissionBody(id: UUID): ByteArray? =
    query("SELECT submission_body FROM async_task_resource WHERE submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=? AND submission_body<>''::bytea AND NOT deleted",
        { row, _ -> row.getBytes(1) }, id).singleOrNull()

internal fun JdbcTemplate.batchReceiptResource(
    requestId: UUID, attemptId: UUID, endpoint: String, model: String, native: String, file: String,
): Pair<UUID, BatchResource>? =
    query("""SELECT b.team_id,b.input_file_id,b.created_at_ms FROM async_task_resource b JOIN async_task_resource f
        ON b.input_file_id=f.id AND f.team_id=b.team_id AND f.endpoint_id=b.endpoint_id AND f.kind='file'
        WHERE b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=? AND NOT b.deleted AND (b.submission_attempt_id=? OR EXISTS (SELECT FROM async_task_attempt a
            WHERE a.request_id=b.submission_request_id AND a.attempt_id=? AND NOT a.deleted)) AND b.endpoint_id=? AND b.public_model=?
        AND b.kind='batch' AND f.upstream_id=?""", { r, _ ->
        val team = r.getObject(1, UUID::class.java)
        val id = BatchResource.publicId(team.toString(), "batch", endpoint, native)
        team to BatchResource(id, "batch", endpoint, model, native, "batch", r.getString(2), r.getLong(3))
    }, requestId, attemptId, attemptId, endpoint, model, file).singleOrNull()

// Read the endpoint policy in the UPDATE ... RETURNING snapshot of the claimed task (b).
internal const val BATCH_TIMEOUT_RELEASE = "SELECT batch_timeout_release_concurrency FROM catalog_endpoint WHERE id=b.endpoint_id"

// This correlated read belongs inside the UPDATE so a concurrent change cannot race a separate eligibility check.
// b is the resource being retired.
internal const val CONFIRMED_MEDIA_RESULT = """SELECT FROM billing_native_usage n
    WHERE n.endpoint_id=b.endpoint_id AND n.item_id='task:'||b.upstream_id
    AND NOT n.deleted AND n.event_kind='media_upstream_result' AND n.evidence_rank>=1"""

internal fun JdbcTemplate.listTaskResources(
    team: UUID, kind: String, limit: Int, ascending: Boolean, cursor: BatchResource?,
    purpose: String?, apis: Set<String>?, record: RowMapper<BatchResource>,
): List<BatchResource> {
    val criteria = StringBuilder("team_id=? AND kind=? AND upstream_id<>'' AND NOT deleted")
    val params = mutableListOf<Any>(team, kind)
    if (!apis.isNullOrEmpty()) {
        criteria.append(" AND media_submission->>'api'=ANY(?::text[])")
        params.add(apis.toTypedArray())
    }
    if (purpose != null) {
        criteria.append(" AND purpose=?")
        params.add(purpose)
    }
    if (cursor != null) {
        criteria.append(if (ascending) " AND (created_at_ms,id)>(?,?)" else " AND (created_at_ms,id)<(?,?)")
        params.add(cursor.createdAt())
        params.add(cursor.id())
    }
    val order = if (ascending) "created_at_ms ASC,id ASC" else "created_at_ms DESC,id DESC"
    params.add(limit)
    return query("SELECT * FROM async_task_resource WHERE $criteria ORDER BY $order LIMIT ?", record, *params.toTypedArray())
}

internal fun JdbcTemplate.mediaTaskPage(
    team: UUID, apis: Set<String>, page: Int, size: Int, record: RowMapper<BatchResource>,
): MediaTaskPage {
    val scope = "team_id=? AND kind='media' AND upstream_id<>'' AND NOT deleted AND media_submission->>'api'=ANY(?::text[])"
    val accepted = apis.toTypedArray()
    val total = queryForObject("SELECT count(*) FROM async_task_resource WHERE $scope", Long::class.java, team, accepted)!!
    val items = query("SELECT * FROM async_task_resource WHERE $scope ORDER BY created_at_ms DESC,id DESC LIMIT ? OFFSET ?",
        record, team, accepted, size, (page - 1) * size)
    return MediaTaskPage(total, items)
}

// Older unaccepted rejections still carry the default pending marker. Keep unknown and review rows protected.
internal fun JdbcTemplate.batchMeterPending(team: UUID, inputFile: String?): Boolean? =
    queryForObject("""SELECT EXISTS (SELECT FROM async_task_resource WHERE team_id=? AND kind='batch' AND NOT deleted
        AND input_file_id=? AND meter_status<>'collected'
        AND NOT (task_status='rejected' AND upstream_id='' AND meter_status IN ('pending','not_billable')))""",
        Boolean::class.java, team, inputFile)

internal fun JdbcTemplate.findTaskResource(
    team: UUID, kind: String, id: String, submission: UUID?, includeDeleted: Boolean, record: RowMapper<BatchResource>,
): BatchResource? =
    query(
        """SELECT * FROM async_task_resource WHERE team_id=? AND kind=? AND id=? AND upstream_id<>'' AND (NOT deleted OR ?)
            AND (?::uuid IS NULL OR (submission_request_id<>'$UNASSIGNED_UUID' AND submission_request_id=?))""", record, team, kind, id, includeDeleted, submission, submission).singleOrNull()

internal fun JdbcTemplate.knownMediaResult(endpoint: String, native: String): String? =
    queryForList("""SELECT payload FROM billing_native_usage WHERE endpoint_id=? AND event_kind='media_upstream_result'
        AND item_id=? AND payload->>'taskStatus' IN ('SUCCEEDED','FAILED','CANCELED','UNKNOWN') AND conflict_payload='{}'::jsonb AND NOT deleted""",
        String::class.java, endpoint, "task:$native").singleOrNull()

internal fun JdbcTemplate.mediaMeterState(
    id: String, endpoint: String, native: String, row: RowMapper<String?>,
): String? =
    query("""SELECT u.payload, b.media_submission->>'webSearchRequested' AS search_requested,
        CASE WHEN u.evidence_rank=2 AND u.conflict_payload='{}'::jsonb
        AND a.usage_status NOT IN ('missing_usage','awaiting_usage','conflicting_records') THEN 'collected' ELSE 'review' END AS state
        FROM billing_native_usage u JOIN billing_attempt a ON a.request_id=u.billing_id AND a.attempt_id=u.billing_id AND NOT a.deleted
        JOIN async_task_resource b ON b.id=? AND NOT b.deleted AND b.meter_status IN ('pending','review')
        WHERE u.endpoint_id=? AND u.event_kind='media_upstream_result' AND u.item_id=? AND NOT u.deleted""", row, id, endpoint, "task:$native").singleOrNull()

internal fun JdbcTemplate.matchesMediaTask(
    id: String, team: String?, taskId: String, endpoint: String, model: String?, api: String?,
): Boolean? =
    queryForObject("""SELECT EXISTS(SELECT FROM async_task_resource WHERE kind='media' AND id=?
        AND team_id::text=? AND upstream_id=? AND endpoint_id=? AND public_model=? AND submission_api=?)""", Boolean::class.java,
        id, team, taskId, endpoint, model, api)

@Repository
internal class AsyncTaskQuery(private val db: JdbcTemplate) {
    fun reportedMediaOwner(endpoint: String, taskId: String, teamId: String): Map<String, Any?>? =
        db.queryForList("""SELECT accounting_mode,submission_request_id,submission_attempt_id,concurrency_key_id,created_at_ms
            FROM async_task_resource WHERE endpoint_id=? AND upstream_id<>'' AND upstream_id=? AND team_id::text=?
            AND kind='media' AND NOT deleted""", endpoint, taskId, teamId)
            .singleOrNull()
}
