package org.zooway.control.tasks

import org.zooway.control.db.UNASSIGNED_UUID
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

// Both claim and defer must check for prior registration in the same statement that changes the item.
internal const val MEDIA_ITEM_WITHOUT_TASK = """NOT EXISTS (SELECT FROM async_task_resource r
    WHERE r.submission_request_id<>'$UNASSIGNED_UUID' AND r.submission_request_id=i.request_id)"""

internal const val MEDIA_ITEM_RECOVERY_SOURCE = """FROM media_batch h,async_task_resource b LEFT JOIN async_task_attempt a
    ON a.request_id=b.submission_request_id AND a.attempt_id=b.submission_attempt_id AND NOT a.deleted
    WHERE i.request_id=ANY(?::uuid[]) AND b.submission_request_id<>'$UNASSIGNED_UUID' AND b.submission_request_id=i.request_id
    AND h.id=i.batch_id AND h.team_id=b.team_id AND b.kind='media' AND b.endpoint_id=i.endpoint_id
    AND b.public_model=i.public_model AND b.submission_api=i.api AND NOT b.deleted AND (b.upstream_id<>'' OR b.task_status='rejected'
    OR (b.task_status='retry_pending' AND b.poll_deadline>now()))"""

// Keep the key check and the insert together, including checks for a logically deleted key.
internal const val MEDIA_BATCH_KEY_SOURCE = "SELECT ?,team_id,id,?,?,? FROM account_api_key WHERE team_id=? AND id=? AND NOT deleted"

internal fun JdbcTemplate.batchAccountingMode(id: UUID, attempt: UUID) =
    queryForList("""SELECT h.accounting_mode FROM media_batch_item i JOIN media_batch h ON i.batch_id=h.id
        WHERE i.request_id=? AND i.attempt_id=? AND NOT i.deleted AND NOT h.deleted""",String::class.java,id,attempt).singleOrNull()

internal fun JdbcTemplate.existingMediaBatch(team: UUID, key: String) =
    queryForList("""SELECT id,fingerprint FROM media_batch
        WHERE team_id=? AND idempotency_key=? AND NOT deleted""", team, key).singleOrNull()

internal fun JdbcTemplate.syncReceipt(request: UUID) =
    query("""SELECT i.attempt_id,u.payload->>'reason',u.payload->>'httpStatus'
        FROM media_batch_item i JOIN media_batch h ON h.id=i.batch_id JOIN billing_native_usage u
        ON u.endpoint_id=i.endpoint_id AND u.event_kind='media_upstream_result' AND u.item_id='attempt:'||i.attempt_id::text
        WHERE i.request_id=? AND i.task_path='' AND u.payload->>'operation'='create' AND u.payload->>'requestId'=i.request_id::text
        AND u.payload->>'attemptId'=i.attempt_id::text AND u.payload->>'teamId'=h.team_id::text
        AND u.payload->>'api'=i.api AND u.payload->>'publicModel'=i.public_model AND u.conflict_payload='{}'::jsonb AND NOT u.deleted""",
        { r,_ -> Triple(r.getObject(1,UUID::class.java),r.getString(2),r.getString(3)?.toIntOrNull() ?: -1) },request)
        .singleOrNull() ?: query("""SELECT attempt_id,provider_receipt->>'reason',provider_receipt->>'httpStatus'
            FROM media_batch_item WHERE request_id=? AND provider_receipt<>'{}' AND NOT deleted""",
            {r,_ -> Triple(r.getObject(1,UUID::class.java),r.getString(2),r.getString(3)?.toIntOrNull() ?: -1)},request)
            .singleOrNull()
