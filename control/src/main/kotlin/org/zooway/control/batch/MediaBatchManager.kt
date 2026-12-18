package org.zooway.control.batch

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.WalletReservation
import org.zooway.common.id.UuidV7
import org.zooway.common.media.MediaBatch
import org.zooway.control.config.MediaTaskSettings
import org.zooway.control.http.badInput
import org.zooway.control.tasks.MediaBatchRepo
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal enum class MediaResultEvidence { REJECTION_RECOVERED, PROVIDER_ONLY, MISSING }

internal open class MediaBatchManager(
    private val repo: MediaBatchRepo,
    private val mapper: ObjectMapper,
    private val settings: MediaTaskSettings,
    private val accept: (JsonNode) -> Boolean,
    private val reserve: (WalletReservation.Request, BillingMode) -> WalletReservation.Grant,
) {
    @Transactional
    open fun create(team: UUID, batch: MediaBatch.Submission<ObjectNode>): Map<String, Any> {
        if (batch.items().size !in 1..100 || batch.idempotencyKey().length !in 1..128 || batch.fingerprint().length != 64)
            badInput("Invalid media batch")
        val proposed = UuidV7.create()
        val fresh = repo.register(proposed, team, batch)
        val id = if (fresh) {
            repo.insertItems(batch.items().mapIndexed { index, item -> itemRow(proposed,index,item) })
            proposed
        } else {
            val known = repo.existing(team, batch.idempotencyKey())
            if (known == null) throw ResponseStatusException(HttpStatus.FORBIDDEN, "Media batch key unavailable")
            if (known["fingerprint"] != batch.fingerprint())
                throw ResponseStatusException(HttpStatus.CONFLICT, "Idempotency-Key already identifies a different media batch")
            known.getValue("id") as UUID
        }
        return mapOf("id" to id, "item_count" to batch.items().size)
    }

    private fun itemRow(batch: UUID, position: Int, item: MediaBatch.Item<ObjectNode>): Array<Any> {
        val rejected = item.rejectedStatus()
        if (item.customId().length !in 1..128 || (rejected != null && rejected !in 400..499) ||
            (rejected == null && (item.endpoint().isNullOrBlank() || item.model().isNullOrBlank() || item.api().isNullOrBlank() || item.body() == null)))
            badInput("Invalid media batch item")
        return arrayOf(UuidV7.create(), UuidV7.create(), batch, position, item.customId(), item.api().orEmpty(), item.model().orEmpty(), item.endpoint().orEmpty(),
            item.taskPath().orEmpty(), item.body()?.let(mapper::writeValueAsString) ?: "{}", if (rejected == null) "queued" else "failed",
            rejected ?: -1, item.error().orEmpty(), settings.batchQueueTimeout.toMillis())
    }

    @Transactional
    open fun dispatchSync(item: UUID, attempt: UUID, input: WalletReservation.Request): WalletReservation.Grant {
        if (input.requestId() != item.toString() || input.endpointIds().size != 1) badInput("Invalid batch item authorization")
        val policy = repo.lockDispatch(item, attempt, input)
        if (policy == null) throw ResponseStatusException(HttpStatus.CONFLICT,"Media batch claim unavailable")
        val grant = reserve(input, BillingMode.parse(policy))
        // The wallet can wait on a different request. Recheck the absolute cutoff under the item lock before granting its one POST.
        val sent = repo.startDispatch(item)
        if (sent != 1) throw ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,"Queue deadline expired before dispatch")
        return grant
    }

    /** A provider receipt can restore a definitive HTTP rejection. Usage alone cannot reconstruct a missing image. */
    open fun recoverSyncReceipt(request: UUID): MediaResultEvidence {
        val recorded = repo.receipt(request) ?: return MediaResultEvidence.MISSING
        val (attempt,reason,status) = recorded
        if (reason == "upstream_error" && status in 400..599) {
            finish(request,MediaBatch.Completion(attempt,status,true,false,null,"Provider returned HTTP $status"))
            return MediaResultEvidence.REJECTION_RECOVERED
        }
        return MediaResultEvidence.PROVIDER_ONLY
    }

    @Transactional
    open fun finish(item: UUID, done: MediaBatch.Completion<ObjectNode>) {
        if (done.status() !in 100..599) badInput("Invalid media response status")
        // An ambiguous transport error proves neither delivery nor failure. Keep the permit until the
        // receipt lookup runs; a later definitive result can then settle without conflicting delivery evidence.
        if (done.outcomeUnknown()) {
            repo.markUnknown(item, done)
            return
        }
        val success = done.status() in 200..299 && done.result() != null
        val updated = repo.complete(item, done, success, done.result()?.let(mapper::writeValueAsString)) ?: return
        if (updated["task_path"] != "") return
        val status = updated.getValue("state")
        val delivery = when (status) {
            "succeeded" -> "delivered"
            else -> "undelivered"
        }
        val accepted = (updated.getValue("started_at") as java.sql.Timestamp).toInstant()
        val event = mapper.createObjectNode().put("schemaVersion",2).put("event","native_delivery").put("service","gateway")
            .put("timestamp",Instant.now().toString()).put("startedAt",accepted.toString()).put("requestId",item.toString())
            .put("attemptId",done.attemptId().toString()).put("teamId",updated.getValue("team_id").toString())
            .put("api",updated.getValue("api").toString()).put("publicModel",updated.getValue("public_model").toString())
            .put("endpointId",updated.getValue("endpoint_id").toString()).put("httpStatus",done.status())
            .put("delivery",delivery).put("dispatched",done.dispatched())
        if (success) event.put("deliveredAttemptId", done.attemptId().toString())
        event.put("accountingMode",updated.getValue("accounting_mode").toString())
        check(accept(event)) { "Invalid media batch delivery evidence" }
    }
}
