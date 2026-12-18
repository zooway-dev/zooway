package org.zooway.control.tasks

import org.zooway.common.billing.BillingMode
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.common.tasks.TaskSubmission
import org.zooway.control.billing.wallet.releaseUnprocessedBatch
import org.zooway.control.providerconcurrency.noteTaskConcurrencyDemand
import org.zooway.control.taskconcurrency.permit.acquireTaskConcurrency
import org.zooway.control.taskconcurrency.releaseTaskConcurrency
import org.zooway.control.tasks.store.claimSubmissionRecovery
import org.zooway.control.tasks.store.dispatchSubmission
import org.zooway.control.tasks.store.hasUncertainAttempt
import org.zooway.control.tasks.store.insertPendingSubmission
import org.zooway.control.tasks.store.recordLookupMiss
import org.zooway.control.tasks.store.recordSubmissionResult
import org.zooway.control.tasks.store.retainUnknownSubmission
import org.zooway.control.tasks.store.saveSubmissionLimits
import org.zooway.control.tasks.store.submissionBody
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper

@Repository
internal class TaskSubmissionRepo(private val db: JdbcTemplate, private val mapper: ObjectMapper) {
    fun noteDemand(endpoint: String) = noteTaskConcurrencyDemand(db, endpoint)
    fun acquire(id: UUID, owner: UUID, keyId: UUID, model: String, endpoint: String) =
        acquireTaskConcurrency(db, id, owner, keyId, model, endpoint)
    fun release(id: UUID) = releaseTaskConcurrency(db, id)
    fun releaseRejectedBatch(id: UUID) = db.releaseUnprocessedBatch(id, id.toString(), "batch_rejected")

    fun insertPendingSubmission(
        id: UUID, attempt: UUID, owner: UUID, batch: Boolean, endpoint: String, model: String, file: String?,
        createdAt: Long, api: String, body: ByteArray, deadline: Instant, accounting: BillingMode,
    ) = db.insertPendingSubmission(id, attempt, owner, batch, endpoint, model, file, createdAt, api, body, deadline, accounting)

    fun saveSubmissionLimits(id: UUID, limits: String) = db.saveSubmissionLimits(id, limits)
    fun dispatchSubmission(id: UUID, expectedAttempt: UUID, attempt: UUID, retry: Boolean) =
        db.dispatchSubmission(id, expectedAttempt, attempt, retry)
    fun body(id: UUID) = db.submissionBody(id)

    fun claim(endpoints: Set<String>): List<TaskSubmission> {
        if (endpoints.isEmpty()) return emptyList()
        return db.claimSubmissionRecovery(endpoints) { row, _ ->
            TaskSubmission(row.getString("submission_request_id"), row.getString("submission_attempt_id"),
                row.getString("team_id"), row.getString("submission_api"), row.getString("endpoint_id"), row.getString("public_model"),
                row.getString("input_file_id").ifEmpty { null }, row.getLong("created_at_ms"), row.getTimestamp("dispatch_started_at").time.takeIf { it != 0L },
                row.getString("submission_trace").takeUnless { it == "{}" }?.let { mapper.readValue(it, ProviderTaskTrace::class.java) },
                row.getInt("submission_retries"),row.getString("task_status") == "retry_pending",
                row.getObject("provider_status") as Int?,row.getString("provider_message"),
                row.getObject("concurrency_key_id", UUID::class.java).takeUnless { it == UUID(0, 0) },
                row.getString("submission_media_limits").takeUnless { it == "{}" }?.let { mapper.readValue(it, MediaPrepaidLimits::class.java) })
        }
    }

    fun diagnosticTask(id: UUID) = db.diagnosticTask(id)
    fun recordLookupMiss(id: UUID, attempt: UUID) = db.recordLookupMiss(id, attempt)
    fun recordSubmissionResult(id: UUID, attempt: UUID, state: String, status: Int?, message: String?) =
        db.recordSubmissionResult(id, attempt, state, status, message)
    fun hasUncertainAttempt(id: UUID) = db.hasUncertainAttempt(id)
    fun retainUnknownSubmission(id: UUID) = db.retainUnknownSubmission(id)
}
