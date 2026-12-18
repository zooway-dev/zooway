package org.zooway.gateway.tasks.recovery

import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.media.MediaApi
import org.zooway.common.observability.context.withAttempt
import org.zooway.common.tasks.SubmissionResult
import org.zooway.common.tasks.TaskSubmission
import org.zooway.common.tasks.validBatchPathId
import org.zooway.gateway.batch.BatchResources
import org.zooway.gateway.batch.BatchTransport
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.config.GatewayTaskSettings
import org.zooway.gateway.media.MediaTaskSender
import org.zooway.gateway.media.MediaTransport
import org.zooway.gateway.observability.GatewayRequestLifecycle
import org.zooway.gateway.routing.GatewayModels
import org.zooway.gateway.tasks.SubmissionStore
import org.zooway.gateway.tasks.TaskResourceIndex
import org.zooway.gateway.tasks.TaskRetryPolicies
import org.zooway.gateway.tasks.TaskSubmissions
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.http.HttpMethod
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
internal class TaskRecovery(
    private val store: SubmissionStore,
    private val submissions: TaskSubmissions,
    private val sender: MediaTaskSender,
    private val index: TaskResourceIndex,
    private val batches: BatchResources,
    private val batchTransport: BatchTransport,
    private val media: MediaTransport,
    private val models: GatewayModels,
    private val policies: TaskRetryPolicies,
    private val events: GatewayRequestLifecycle,
    private val shutdown: InFlightCalls,
    private val mapper: ObjectMapper,
    gateway: GatewaySettings, taskConfig: GatewayTaskSettings
) {
    private val timeout = gateway.requestTimeout
    private val scanInterval = taskConfig.recoveryInterval

    private val log = LoggerFactory.getLogger(javaClass)
    private val apis = MediaApi.entries.filter { it.async }.map { it.id }.toSet() + "openai-batch"

    @Scheduled(fixedRateString = "\${gateway.tasks.recovery-interval}")
    fun recover(): Mono<Void> = Mono.defer {
        val endpoints = models.endpointsFor(apis)
        if (endpoints.isEmpty()) return@defer Mono.empty()
        val started = System.nanoTime()
        fun page() = store.due(endpoints).flatMap({ recover(it).thenReturn(true) }, 2).count()
        // Drain ready pages while this tick has time. Slower calls finish under their own deadlines.
        page().expand { count ->
            if (count > 0 && System.nanoTime() - started < scanInterval.toNanos()) page() else Mono.empty()
        }.then()
    }

    private fun recover(task: TaskSubmission): Mono<Void> = Mono.defer {
        val deadline = System.currentTimeMillis() + timeout.toMillis()
        log.info("Checking overdue task submission api={} endpoint={}", task.api(), task.endpointId())
        when {
            task.retryPending() -> retry(task, deadline)
            task.dispatchedAt() == null -> submitSaved(task, deadline)
            task.kind() == "batch" -> findBatch(task, deadline)
            else -> findMedia(task, deadline)
        }
    }.onErrorResume { error ->
        log.warn("Task recovery call failed api={} reason={}", task.api(), error.javaClass.simpleName)
        Mono.empty()
    }.contextWrite { it.withAttempt(task.attempt()) }

    private fun retry(task: TaskSubmission, deadline: Long): Mono<Void> {
        val status = requireNotNull(task.providerStatus())
        if (task.retries() >= policies.maxRetries(task.endpointId(), status, task.providerMessage())) {
            return submissions.finishRetry(task, status)
        }
        return submitSaved(task, deadline)
    }

    private fun submitSaved(task: TaskSubmission, deadline: Long): Mono<Void> =
        store.body(task.requestId()).flatMap { body -> sendSaved(task, body, deadline) }

    private fun sendSaved(task: TaskSubmission, body: ByteArray, deadline: Long): Mono<Void> {
        // The original job already owns its quota. A recovery Pod reuses the persisted spending ceiling.
        return shutdown.track(incomingRequest = true) { operation ->
            if (task.kind() == "batch") index.get(task.owner(), "file", task.inputFileId()).flatMap { file ->
                submissions.sendClaimed(task, operation) { batches.create(task.owner(), file, mapper.readValue(body, ObjectNode::class.java), deadline) }
            }.thenReturn(true)
            else submissions.sendClaimed(task, operation) { active ->
                sender.send(active, MediaApi.taskApi(active.api()), media.json.savedRequest(body), deadline, active.mediaLimits())
            }.thenReturn(true)
        }.then()
    }

    private fun findBatch(task: TaskSubmission, deadline: Long): Mono<Void> =
        index.get(task.owner(), "file", task.inputFileId()).flatMap { file ->
            val path = "/accepted/${file.upstreamId()}/${task.dispatchedAt()}"
            batchTransport.exchange(task.endpointId(), HttpMethod.GET, path, task.publicModel(), deadline) { response ->
                when {
                    response.statusCode().value() == 204 -> Mono.empty()
                    response.statusCode().is2xxSuccessful -> response.bodyToMono(ObjectNode::class.java)
                    else -> response.createException().flatMap { Mono.error(it) }
                }
            }.map { receipt ->
                val id = receipt.path("id").asString("")
                require(validBatchPathId(id) && receipt.path("input_file_id").asString("") == file.upstreamId())
                id
            }.onErrorResume { error ->
                log.warn("Batch acceptance lookup failed endpoint={} reason={}", task.endpointId(), error.javaClass.simpleName)
                Mono.empty()
            }.flatMap { id ->
                index.save(task.owner(), "batch", task.endpointId(), task.publicModel(), id, "batch", file.id())
                    .then(foundReceipt(task)).thenReturn(true)
            }.switchIfEmpty(lookupMiss(task).thenReturn(false))
        }.then()

    private fun findMedia(task: TaskSubmission, deadline: Long): Mono<Void> = media.lookup(task, deadline)
        .onErrorResume { error ->
            log.warn("Media task list unavailable endpoint={} reason={}", task.endpointId(), error.javaClass.simpleName)
            Mono.empty()
        }.flatMap { receipt ->
            val origin = receipt.submission(task.api(), task.attempt(), Instant.ofEpochMilli(task.createdAt()))
            index.save(task.owner(), "media", task.endpointId(), task.publicModel(), receipt.nativeId(), "media_task", mediaSubmission = origin)
                .then(foundReceipt(task)).thenReturn(true)
        }.switchIfEmpty(lookupMiss(task).thenReturn(false)).then()

    private fun lookupMiss(task: TaskSubmission): Mono<Void> =
        store.result(task, SubmissionResult(task.attemptId(), "lookup_miss", null, null))
            .doOnSuccess { events.submission(task, "lookup_miss") }

    private fun foundReceipt(task: TaskSubmission): Mono<Void> =
        store.accepted(task.requestId()).doOnSuccess { events.submission(task, "accepted_by_lookup") }
}
