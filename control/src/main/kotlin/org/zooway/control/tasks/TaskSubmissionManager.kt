package org.zooway.control.tasks

import org.zooway.common.billing.BillingMode
import org.zooway.common.billing.WalletReservation
import org.zooway.control.taskconcurrency.TaskConcurrencyDenied
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper

internal class TaskSpendingDenied(val failure: ResponseStatusException) : RuntimeException(failure)

internal class TaskSubmissionManager(
    private val submissions: TaskSubmissionRepo,
    private val media: MediaBatchRepo,
    private val mapper: ObjectMapper,
    private val tx: TransactionTemplate,
    private val reserve: (WalletReservation.Request, BillingMode) -> WalletReservation.Grant,
    private val reject: (UUID, Boolean) -> Unit,
) {
    private val admission = TransactionTemplate(tx.transactionManager!!).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    fun prepare(id: UUID, attempt: UUID,
                owner: UUID, api: String, endpoint: String,
                model: String, file: String?, createdAt: Long,
                body: ByteArray, keyId: UUID, gatewayInstance: String, rateEstimate: Long?,
                batch: Boolean, deadline: Instant): WalletReservation.Grant {
        return admission.execute {
            if (!batch && !media.mediaClaimEligible(id, attempt, dispatching = false))
                throw ResponseStatusException(HttpStatus.CONFLICT, "Media batch claim expired")
            // Work queued before a deployment keeps the billing contract of its original batch.
            val accounting = if (batch) BillingMode.current else
                media.accountingMode(id, attempt)?.let(BillingMode::parse) ?: BillingMode.current
            val inserted = submissions.insertPendingSubmission(id, attempt, owner, batch, endpoint, model, file,
                createdAt, api, body, deadline, accounting)
            if (inserted == 0) throw ResponseStatusException(HttpStatus.CONFLICT, "Duplicate submission")
            val grant = try {
                submissions.acquire(id, owner, keyId, model, endpoint)
                reserve(WalletReservation.Request(owner, id.toString(), model, api, listOf(endpoint),
                    Instant.ofEpochMilli(createdAt), gatewayInstance, keyId).withRateEstimate(rateEstimate), accounting)
            } catch (denied: TaskConcurrencyDenied) {
                throw denied
            } catch (rejected: ResponseStatusException) {
                throw TaskSpendingDenied(rejected)
            }
            grant.mediaLimits()?.let { limits -> submissions.saveSubmissionLimits(id, mapper.writeValueAsString(limits)) }
            grant
        }
    }

    fun dispatch(id: UUID, expectedAttempt: UUID,
                 attempt: UUID): Boolean {
        val retry = attempt != expectedAttempt
        return tx.execute { transaction ->
            if (!retry && !media.mediaClaimEligible(id, expectedAttempt, dispatching = true)) return@execute false
            val sent = submissions.dispatchSubmission(id, expectedAttempt, attempt, retry)
            if (!sent) transaction.setRollbackOnly()
            sent
        } == true
    }

    fun result(id: UUID, attempt: UUID, requested: String, status: Int?, message: String?) {
        // Only a real outcome or the withdrawal of this attempt's queued retry can alter its disposition.
        tx.executeWithoutResult {
            // A paid diagnostic authorizes exactly one creation, including after a Pod restart.
            val state = if (requested == "retry_pending" && submissions.diagnosticTask(id)) {
                if (status in 400..499 && status != 408 && status != 409) "rejected" else "acceptance_unknown"
            } else requested
            val changed = submissions.recordSubmissionResult(id, attempt, state, status, message)
            if (changed == 1 && state == "rejected") {
                val definitive = status == null || status in 400..499 && status != 408 && status != 409
                val confirmed = definitive && submissions.confirmRejection(id)
                if (confirmed) {
                    submissions.release(id)
                    submissions.releaseRejectedBatch(id)
                } else {
                    // A last 429 cannot disprove acceptance of an earlier 5xx. Retain the slot and search only for a receipt.
                    submissions.retainUnknownSubmission(id)
                }
                reject(id, !confirmed)
            }
        }
    }
}
