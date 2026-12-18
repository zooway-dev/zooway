package org.zooway.gateway.tasks

import org.zooway.common.billing.WalletReservation
import org.zooway.common.delegation.MediaReply
import org.zooway.common.delegation.ProviderTaskError
import org.zooway.common.id.UuidV7
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.observability.context.withAttempt
import org.zooway.common.observability.reporting.BillingSpoolFull
import org.zooway.common.tasks.SubmissionResult
import org.zooway.common.tasks.TaskSubmission
import org.zooway.gateway.customerrate.CustomerRateAdmission
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.observability.GatewayRequestLifecycle
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/** Public status and provider evidence can differ. Only a confirmed provider error can authorize a retry. */
internal interface TaskDispatchFailure {
    val status: HttpStatusCode
    val providerError: ProviderTaskError?
    val notDispatched: Boolean
}

@Component
internal class TaskSubmissions(
    private val store: SubmissionStore,
    private val rates: CustomerRateAdmission,
    private val policies: TaskRetryPolicies,
    private val events: GatewayRequestLifecycle,
    private val shutdown: InFlightCalls,
    private val mapper: ObjectMapper
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun <T : Any> submit(
        owner: String, endpoint: String, model: String, api: String, file: String?, request: ObjectNode,
        keyId: UUID?, fileTokens: Long? = null, send: (TaskSubmission, MediaPrepaidLimits?) -> Mono<T>
    ): Mono<T> = Mono.deferContextual { context ->
        val source = context.get<GatewayAttempts>(GatewayAttempts::class.java)
        val ref = source.current
        val task = TaskSubmission(ref.requestId(), ref.attemptId(), owner, api, endpoint, model, file,
            source.startedAt.toEpochMilli(), null, null, 0, false, null, null, keyId, null)
        val admission = WalletReservation.Request(UUID.fromString(owner), ref.requestId(), model, api, listOf(endpoint), source.startedAt, "", keyId)
        val prepare = rates.estimate(admission, fileTokens).flatMap { rated ->
            store.prepare(task, mapper.writeValueAsBytes(request), rated.rateEstimate()).doOnError { rates.rejected(ref.requestId(), it) }
        }.doOnSuccess { source.beginDispatch() }
            .doOnError { error ->
                // A lost acknowledgment may have created a durable job that another Pod will dispatch.
                if (error !is TaskAdmissionDenied && error !is TaskSpendingDenied &&
                    (error as? ResponseStatusException)?.statusCode?.is4xxClientError != true) source.beginDispatch()
            }
        dispatch(task, prepare, send)
    }

    private fun <T : Any> dispatch(task: TaskSubmission, prepare: Mono<WalletReservation.Grant>, send: (TaskSubmission, MediaPrepaidLimits?) -> Mono<T>): Mono<T> =
        shutdown.track(incomingRequest = true) { operation ->
            operation.interruptible(prepare).flatMap { grant -> sendClaimed(task, operation) { active -> send(active, grant.mediaLimits()) } }
        }.contextWrite { it.withAttempt(task.attempt()) }.cache() // Keep the original call and trace after the client leaves.

    fun <T : Any> sendClaimed(task: TaskSubmission, operation: InFlightCalls.Operation, send: (TaskSubmission) -> Mono<T>): Mono<T> {
        val next = if (task.retryPending()) UuidV7.create().toString() else task.attemptId()
        return operation.interruptible(store.dispatch(task, next)).flatMap { won ->
            if (!won) return@flatMap Mono.error(ResponseStatusException(HttpStatus.CONFLICT, "Task already claimed for submission"))
            val active = task.dispatched(next, System.currentTimeMillis())
            events.submission(active, "dispatched")
            recordOutcome(active, operation.interruptible(Mono.defer { send(active) })).contextWrite { it.withAttempt(active.attempt()) }
        }
    }

    private fun <T : Any> recordOutcome(task: TaskSubmission, call: Mono<T>): Mono<T> = call.onErrorResume { error ->
        val failure = error as? TaskDispatchFailure
        val status = failure?.status?.value() ?: (error as? ResponseStatusException)?.statusCode?.value()
        val refusedBeforeDispatch = error is BillingSpoolFull || failure?.notDispatched == true
        val provider = failure?.providerError
        recordUnconfirmed(task, status, provider?.status, provider?.message, refusedBeforeDispatch)
            .then(Mono.error(error))
    }.flatMap { reply ->
        val update = if (reply is MediaReply && reply.acceptedTask == null) {
            val knownStatus = reply.status.value().takeIf { reply.notDispatched || reply.providerStatus != null }
            recordUnconfirmed(task, knownStatus, reply.providerStatus, reply.providerMessage, reply.notDispatched)
        } else store.accepted(task.requestId()).doOnSuccess { events.submission(task, "accepted") }
        update.thenReturn(reply)
    }

    private fun recordUnconfirmed(task: TaskSubmission, status: Int?, providerStatus: Int?, message: String?,
                                  notDispatched: Boolean = false): Mono<Void> {
        val retry = providerStatus != null && task.retries() < policies.maxRetries(task.endpointId(), providerStatus, message)
        val disposition = if (notDispatched) "rejected" else if (retry) "retry_pending" else terminalFailure(status)
        return saveResult(task, disposition, providerStatus, message)
    }

    fun finishRetry(task: TaskSubmission, status: Int): Mono<Void> =
        saveResult(task, terminalFailure(status), status, task.providerMessage())

    private fun terminalFailure(status: Int?): String =
        if (status != null && status in 400..499 && status != 408 && status != 409) "rejected" else "acceptance_unknown"

    private fun saveResult(task: TaskSubmission, disposition: String, providerStatus: Int?, message: String?): Mono<Void> {
        val result = SubmissionResult(task.attemptId(), disposition, providerStatus, message)
        return store.result(task, result).doOnSuccess { events.submission(task, disposition, providerStatus) }.onErrorResume { error ->
            log.warn("Could not record task submission outcome endpoint={} result={} reason={}", task.endpointId(), disposition, error.javaClass.simpleName)
            Mono.empty()
        }
    }
}
