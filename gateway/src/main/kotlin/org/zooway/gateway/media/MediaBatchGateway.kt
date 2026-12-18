package org.zooway.gateway.media

import org.zooway.common.config.HttpClientPools
import org.zooway.common.access.AccessSnapshot
import org.zooway.common.config.MODEL_API_PREFIX
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaBatch
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.context.withAttempt
import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.access.businessId
import org.zooway.gateway.api.paths.MediaEndpoints
import org.zooway.gateway.api.paths.taskPath
import org.zooway.gateway.config.GatewayAccountSettings
import org.zooway.gateway.config.GatewayMediaSettings
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.control.controlRequestTrace
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.routing.GatewayConcurrencyDenied
import org.zooway.gateway.tasks.TaskAdmissionDenied
import jakarta.annotation.PreDestroy
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.util.retry.Retry
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.node.ObjectNode

@Component
internal class MediaBatchGateway(private val accounts: ManagedAccess, private val generation: MediaGeneration,
                                private val transport: MediaTransport, mapper: ObjectMapper,
                                private val inFlight: InFlightCalls,
                                pools: HttpClientPools, accountsConfig: GatewayAccountSettings, gateway: GatewaySettings, mediaConfig: GatewayMediaSettings,
                                reporting: LogReportingSettings) {
    private val controlTimeout = accountsConfig.timeout
    private val timeout = gateway.requestTimeout
    private val pollInterval = mediaConfig.batchPollInterval

    private val log = LoggerFactory.getLogger(javaClass)
    private val sorted = mapper.writer().with(JsonNodeFeature.WRITE_PROPERTIES_SORTED)
    private val http = pools.controlClient().baseUrl(accountsConfig.controlUrl.toString()).filter(controlRequestTrace)
        .defaultHeaders { it.setBearerAuth(accountsConfig.serviceToken) }.codecs {
            it.defaultCodecs().maxInMemorySize((mediaConfig.maxJsonBytes.toLong() + 65536).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }.build()
    private val workType = object : ParameterizedTypeReference<MediaBatch.Work<ObjectNode>>() {}
    private val results = MediaBatchResults(reporting.directory.resolve("media-batch-results"), mapper, http, controlTimeout)
    private val shutdownTimeout = reporting.shutdownTimeout
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var closing = false

    init { require(pollInterval.toMillis() > 0) { "Media batch polling interval must be at least 1 ms" } }

    private fun identity(exchange: ServerWebExchange): Mono<AccessSnapshot.Client> {
        exchange.response.headers.cacheControl = "no-store"
        return accounts.identity()
    }

    fun create(exchange: ServerWebExchange): Mono<ResponseEntity<JsonNode>> {
        val headers = exchange.request.headers
        val submission = identity(exchange).flatMap { client ->
            val key = headers["Idempotency-Key"]?.singleOrNull()?.takeIf { identifier(it) }
                ?: invalid("Expected one Idempotency-Key of 1 to 128 characters")
            val business = headers.businessId().orEmpty()
            transport.json.request(exchange.request.body).flatMap { input -> submit(client, key, business, input, headers) }
        }.map { response -> ResponseEntity.accepted().body(response) }
        return Mono.deferContextual { context ->
            val started = context.get<GatewayAttempts>(GatewayAttempts::class.java).startedAt
            val remaining = Duration.between(Instant.now(), started.plus(timeout))
            val expired = Mono.error<ResponseEntity<JsonNode>>(ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT,"Media batch submission deadline expired"))
            if (remaining.isPositive) submission.timeout(remaining,expired) else expired
        }
    }

    private fun submit(client: AccessSnapshot.Client, key: String, business: String, input: ObjectNode, headers: HttpHeaders): Mono<JsonNode> {
        val items = input.path("items")
        if (!items.isArray || items.size() !in 1..100) invalid("Expected 1 to 100 media batch items")
        val ids = (0 until items.size()).map { index ->
            items.get(index).path("custom_id").takeIf { it.isString }?.stringValue()?.takeIf(::identifier)
                ?: invalid("Invalid media batch custom_id")
        }
        if (ids.distinct().size != ids.size) invalid("Each media batch custom_id must be unique")
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update(business.toByteArray(Charsets.UTF_8))
        hash.update(0.toByte())
        DigestOutputStream(OutputStream.nullOutputStream(), hash).use { output -> sorted.writeValue(output, input) }
        val fingerprint = HexFormat.of().formatHex(hash.digest())
        return Flux.range(0, ids.size).concatMap { index -> prepare(headers, ids[index], items.get(index)) }
            .collectList().flatMap { authorized -> save(client.teamId().toString(), MediaBatch.Submission(key, fingerprint, client.keyId(), authorized)) }
    }

    private fun prepare(headers: HttpHeaders, custom: String, row: JsonNode): Mono<MediaBatch.Item<ObjectNode>> {
        val body = row.get("body") as? ObjectNode
        val model = body?.get("model")?.takeIf { it.isString }?.stringValue()?.takeIf { it.isNotBlank() && it.length <= 256 }
        val path = row.path("url").asString("")
        val api = MediaEndpoints.create[path] ?: MediaEndpoints.create[MODEL_API_PREFIX + path]
        val taskPath = api?.taskPath?.removePrefix(MODEL_API_PREFIX)
        fun rejected(status: Int, message: String) = MediaBatch.Item<ObjectNode>(custom, api?.id, model, null, taskPath, null, status, message)
        if (api == null || body == null || model == null || row.path("method").asString("POST") != "POST")
            return Mono.just(rejected(400, "Expected a media generation POST, body and model"))
        return generation.route(headers, model, api).map { route ->
            MediaBatch.Item(custom, api.id, model, route.endpoints.first(), taskPath, body, null, null)
        }.onErrorResume(ResponseStatusException::class.java) { error ->
            if (error.statusCode.is4xxClientError) Mono.just(rejected(error.statusCode.value(), error.reason ?: "Media access denied"))
            else Mono.error(error)
        }
    }

    private fun save(owner: String, batch: MediaBatch.Submission<ObjectNode>) =
        http.post().uri("/internal/media-batches/teams/{team}", owner).bodyValue(batch).retrieve()
            .bodyToMono(JsonNode::class.java).confirmed()

    fun list(exchange: ServerWebExchange, limit: Int, after: UUID?) =
        identity(exchange).flatMap { client ->
            http.get().uri { builder ->
                val uri = builder.path("/internal/media-batches/teams/{team}").queryParam("limit", limit)
                after?.let { uri.queryParam("after", it) }
                uri.build(client.teamId())
            }.retrieve().bodyToMono(JsonNode::class.java).confirmed()
        }

    fun batch(exchange: ServerWebExchange, id: UUID) = get(exchange, "/{id}", id)

    fun item(exchange: ServerWebExchange, id: UUID, item: UUID) = get(exchange, "/{id}/items/{item}", id, item)

    private fun get(exchange: ServerWebExchange, path: String, vararg ids: UUID) =
        identity(exchange).flatMap { client ->
            http.get().uri("/internal/media-batches/teams/{team}$path", client.teamId(), *ids).retrieve().bodyToMono(JsonNode::class.java).confirmed()
        }

    private fun <T : Any> Mono<T>.confirmed() = timeout(controlTimeout).onErrorMap { error ->
        if (error is WebClientResponseException && error.statusCode.value() in setOf(400,403,404,409))
            ResponseStatusException(error.statusCode, "Media batch request rejected")
        else ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Media batch store unavailable", error)
    }

    @EventListener(ApplicationReadyEvent::class)
    fun startWorkers() {
        repeat(2) { workers.launch { poll() } }
        workers.launch {
            while (isActive && !closing) {
                results.pending().onErrorResume { error -> log.warn("Media result scan failed",error); Mono.empty() }.awaitSingleOrNull()
                delay(pollInterval.toMillis())
            }
        }
    }

    @EventListener(ContextClosedEvent::class)
    fun stopClaiming() { closing = true }

    @PreDestroy
    fun stopWorkers() {
        workers.cancel()
        runCatching { results.pending().block(shutdownTimeout) }
            .onFailure { log.warn("Media batch shutdown ended with pending results",it) }
    }

    private suspend fun poll() {
        while (workers.isActive && !closing) {
            val worked = inFlight.track(incomingRequest = true) { operation -> claimOne(operation) }
                .onErrorResume { error ->
                    if (!closing) log.warn("Media batch worker unavailable ({})", error.javaClass.simpleName)
                    Mono.empty()
                }.awaitSingleOrNull()
            if (worked != true) delay(pollInterval.toMillis())
        }
    }

    private fun claimOne(operation: InFlightCalls.Operation): Mono<Boolean> {
        val claim = http.post().uri("/internal/media-batches/claim?leaseMs={lease}", timeout.toMillis() + 5000)
            .retrieve().bodyToMono(workType).timeout(controlTimeout)
        return operation.interruptible(claim).flatMap { work -> execute(work, operation).thenReturn(true) }
    }

    private fun execute(work: MediaBatch.Work<ObjectNode>, operation: InFlightCalls.Operation): Mono<Void> {
        val api = MediaApi.entries.first { it.id == work.api() }
        val ref = AttemptRef(work.requestId().toString(), work.attemptId().toString())
        val attempts = GatewayAttempts(work.startedAt(), ref)
        val deadline = work.startedAt().toEpochMilli() + timeout.toMillis()
        val generationCall = generation.generate(work.teamId().toString(), work.endpoint(), work.model(), api, work.body(), deadline, work.keyId())
        return operation.interruptible(generationCall)
            .map { reply ->
                if (reply.notDispatched) attempts.confirmNotDispatched()
                val dispatched = attempts.sealDispatch()
                val unknown = dispatched && reply.json == null && reply.providerStatus == null
                MediaBatch.Completion(work.attemptId(), reply.status.value(), dispatched, unknown, reply.json,
                    if (reply.status.is2xxSuccessful) null else reply.providerMessage ?: "Media generation failed")
            }.onErrorResume(Exception::class.java) { error ->
                if (error is TaskAdmissionDenied || error is GatewayConcurrencyDenied) return@onErrorResume Mono.error(error)
                val known = error as? ResponseStatusException
                val status = known?.statusCode?.value() ?: if (error is TimeoutException) 504 else 502
                val dispatched = attempts.sealDispatch()
                Mono.just(MediaBatch.Completion(work.attemptId(), status, dispatched, dispatched, null,
                    known?.reason ?: if (status == 504) "Media request timed out" else "Media generation result unavailable"))
            }.flatMap { done ->
                results.publish(work.requestId(),done)
            }.onErrorResume({ it is TaskAdmissionDenied || it is GatewayConcurrencyDenied }) {
                http.put().uri("/internal/media-batches/items/{id}/defer?attempt={attempt}", work.requestId(), work.attemptId())
                    .retrieve().toBodilessEntity().timeout(controlTimeout).then().retryWhen(Retry.backoff(2, Duration.ofMillis(200)))
            }.contextWrite { it.put(GatewayAttempts::class.java, attempts).withAttempt(ref) }
    }

    private fun identifier(value: String) = value.length in 1..128 && value.all { c ->
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.'
    }
    private fun invalid(reason: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, reason)
}
