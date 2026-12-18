package org.zooway.gateway.tasks

import org.zooway.common.config.HttpClientPools
import org.zooway.common.billing.WalletReservation
import org.zooway.common.tasks.ProviderTaskTrace
import org.zooway.common.tasks.SubmissionResult
import org.zooway.common.tasks.TaskSubmission
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.GatewayMediaSettings
import org.zooway.gateway.config.GatewayNodeSettings
import org.zooway.gateway.control.controlRequestTrace
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

internal class TaskAdmissionDenied(status: HttpStatusCode, val scope: TaskSubmission.Denial) : ResponseStatusException(status,
    if (status.value() == 429) "Customer concurrency capacity exhausted" else "Task concurrency admission denied")
internal class TaskSpendingDenied(status: HttpStatusCode) : ResponseStatusException(status,
    if (status.value() == 402) "Insufficient available wallet balance" else "Task spending authorization denied")

internal interface SubmissionStore {
    fun prepare(task: TaskSubmission, body: ByteArray, rateEstimate: Long?): Mono<WalletReservation.Grant>
    fun dispatch(task: TaskSubmission, nextAttempt: String): Mono<Boolean>
    fun due(endpoints: Set<String>): Flux<TaskSubmission>
    fun body(id: String): Mono<ByteArray>
    fun remember(task: TaskSubmission, trace: ProviderTaskTrace): Mono<Void>
    fun accepted(id: String): Mono<Void>
    fun result(task: TaskSubmission, result: SubmissionResult): Mono<Void>
}

@Component
internal class ControlSubmissions(pools: HttpClientPools, accountsConfig: GatewayAccountSettings, mediaConfig: GatewayMediaSettings, nodeConfig: GatewayNodeSettings) : SubmissionStore {
    private val timeout = accountsConfig.timeout
    private val instance = nodeConfig.instanceId

    private val path = "/internal/task-submissions"
    private val http = pools.controlClient().baseUrl(accountsConfig.controlUrl.toString()).filter(controlRequestTrace)
        .defaultHeaders { it.setBearerAuth(accountsConfig.serviceToken) }
        // The recovery record wraps the public JSON with its bounded authorization snapshot.
        .codecs { it.defaultCodecs().maxInMemorySize((mediaConfig.maxJsonBytes.toLong() + 4096).coerceIn(1024 * 1024L, Int.MAX_VALUE.toLong()).toInt()) }.build()

    private fun <T : Any> Mono<T>.confirmed(): Mono<T> = timeout(timeout).onErrorMap({ it !is TaskAdmissionDenied && it !is TaskSpendingDenied }) {
        ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Task submission store unavailable", it)
    }

    override fun prepare(task: TaskSubmission, body: ByteArray, rateEstimate: Long?): Mono<WalletReservation.Grant> = http.put().uri { uri ->
        uri.path("$path/{id}").queryParam("attempt","{attempt}").queryParam("owner","{owner}").queryParam("api","{api}")
            .queryParam("endpoint","{endpoint}").queryParam("model","{model}").queryParam("createdAt",task.createdAt())
        rateEstimate?.let { uri.queryParam("rateEstimate",it) }
        task.inputFileId()?.let { uri.queryParam("file", it) }
        uri.queryParam("keyId", requireNotNull(task.keyId())).queryParam("gatewayInstance", "{instance}")
            .build(task.requestId(),task.attemptId(),task.owner(),task.api(),task.endpointId(),task.publicModel(),instance)
    }.contentType(MediaType.APPLICATION_OCTET_STREAM).bodyValue(body).retrieve()
        .onStatus({ it.isError }) { response ->
            val marker = response.headers().header(TaskSubmission.ADMISSION_DENIED).singleOrNull()
            val scope = TaskSubmission.Denial.values().firstOrNull { it.name == marker }
            when {
                scope != null -> Mono.just(TaskAdmissionDenied(response.statusCode(), scope))
                marker == "SPENDING" -> Mono.just(TaskSpendingDenied(response.statusCode()))
                else -> response.createException()
            }
        }.bodyToMono(WalletReservation.Grant::class.java).switchIfEmpty(Mono.error { IllegalStateException("Missing task admission") }).confirmed()

    override fun dispatch(task: TaskSubmission, nextAttempt: String): Mono<Boolean> = http.post()
        .uri("$path/{id}/dispatch?expectedAttempt={previous}&attempt={next}", task.requestId(), task.attemptId(), nextAttempt)
        .retrieve().bodyToMono(Boolean::class.java).confirmed()
    override fun body(id: String): Mono<ByteArray> = http.get().uri("$path/{id}/body", id).retrieve().bodyToMono(ByteArray::class.java).confirmed()
    override fun remember(task: TaskSubmission, trace: ProviderTaskTrace): Mono<Void> =
        http.put().uri("$path/{id}/trace?attempt={attempt}&owner={owner}&endpoint={endpoint}&api={api}&model={model}",
            task.requestId(), task.attemptId(), task.owner(), task.endpointId(), task.api(), task.publicModel())
            .bodyValue(trace).retrieve().toBodilessEntity().confirmed().then()
    override fun due(endpoints: Set<String>): Flux<TaskSubmission> = http.post().uri("$path/claim").bodyValue(endpoints)
        .retrieve().bodyToFlux(TaskSubmission::class.java).timeout(timeout)
    // Control binds the task and closes its recovery record in the same database transaction.
    override fun accepted(id: String): Mono<Void> = Mono.empty()
    override fun result(task: TaskSubmission, result: SubmissionResult): Mono<Void> =
        http.post().uri("$path/{id}/result", task.requestId()).bodyValue(result)
            .retrieve().toBodilessEntity().confirmed().then()
}
