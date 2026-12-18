package org.zooway.control.tasks

import org.zooway.common.billing.WalletReservation
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.common.tasks.SubmissionResult
import org.zooway.common.tasks.TaskSubmission
import org.zooway.common.tasks.batchWindowHours
import org.zooway.control.config.BatchSettings
import org.zooway.control.config.MediaTaskSettings
import org.zooway.control.events.uuidOrNull
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

@Service
internal class TaskSubmissionService(
    private val submissions: TaskSubmissionRepo,
    private val manager: TaskSubmissionManager,
    private val receipts: TaskReceiptRepo,
    private val mapper: ObjectMapper,
    private val batchSettings: BatchSettings = BatchSettings(),
    private val mediaSettings: MediaTaskSettings = MediaTaskSettings(),
) {
    fun prepare(id: UUID, attempt: UUID,
                owner: UUID, api: String, endpoint: String,
                model: String, file: String?, createdAt: Long,
                body: ByteArray, keyId: UUID, gatewayInstance: String,rateEstimate: Long?=null): WalletReservation.Grant {
        val batch = api == "openai-batch"
        if (id == UUID(0, 0) || attempt == UUID(0, 0) || batch != (file != null) || body.isEmpty() || createdAt <= 0) badInput("Invalid task submission")
        val deadline = if (batch) {
            val window = mapper.readTree(body).get("completion_window")?.asString()
            val hours = batchWindowHours(window) ?: badInput("Expected completion_window between 12h and 7d")
            Instant.ofEpochMilli(createdAt).plusSeconds(hours * 3600L).plus(batchSettings.resultGrace)
        } else Instant.ofEpochMilli(createdAt).plus(mediaSettings.executionTimeout(api))
        submissions.noteDemand(endpoint)
        return manager.prepare(id, attempt, owner, api, endpoint, model, file, createdAt, body, keyId, gatewayInstance,
            rateEstimate, batch, deadline)
    }

    fun dispatch(id: UUID, expectedAttempt: UUID, attempt: UUID) = manager.dispatch(id, expectedAttempt, attempt)

    fun body(id: UUID): ByteArray = submissions.body(id) ?: missing()

    fun remember(id: UUID, attempt: UUID, owner: UUID,
                 endpoint: String, api: String, model: String, trace: ProviderTaskTrace) {
        if (!trace.usable()) badInput("Invalid provider creation trace")
        receipts.recordTaskTrace(id, attempt, owner, endpoint, api, model, trace)
    }

    fun claim(endpoints: Set<String>): List<TaskSubmission> = submissions.claim(endpoints)

    fun result(id: UUID, result: SubmissionResult) {
        val attempt = uuidOrNull(result.attemptId()) ?: badInput("Invalid submission attempt")
        val requested = result.disposition()
        if (requested == "lookup_miss") return submissions.recordLookupMiss(id, attempt)
        val status = result.providerStatus()
        val message = result.providerMessage()
        if (requested !in setOf("retry_pending", "rejected", "acceptance_unknown") || (status != null && status !in 100..599) ||
            (requested == "retry_pending" && (status == null || status !in 400..599)) ||
            (message != null && (message.length > 1024 || '\u0000' in message))) badInput("Invalid submission result")
        manager.result(id, attempt, requested, status, message)
    }
}
