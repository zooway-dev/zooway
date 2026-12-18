package org.zooway.protocol.batch

import org.zooway.common.billing.mq.BillingMqNode
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.BatchDelegation
import org.zooway.common.delegation.ProviderTaskError
import org.zooway.common.lifecycle.InFlightCalls
import org.zooway.common.observability.AttemptRef
import org.zooway.common.observability.RuntimeEvent
import org.zooway.common.observability.reporting.BillingReservation
import org.zooway.common.observability.reporting.BillingShards
import org.zooway.common.tasks.BATCH_CHAT_PATH
import org.zooway.common.tasks.batchWindowHours
import org.zooway.common.tasks.validBatchPathId
import org.zooway.protocol.billing.ProtocolFundsControl
import org.zooway.protocol.events.ProtocolEvents
import org.zooway.protocol.lifecycle.TaskCreationWindow
import org.zooway.protocol.lifecycle.untilAttemptDeadline
import org.zooway.protocol.transport.ProviderHttpClients
import org.zooway.protocol.transport.providerErrorObject
import org.zooway.protocol.transport.providerTaskError
import java.net.URI
import java.nio.charset.CharacterCodingException
import java.time.Instant
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.core.io.buffer.DefaultDataBufferFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.client.MultipartBodyBuilder
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.BodyInserters
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriComponentsBuilder
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Component
class BatchProtocol internal constructor(private val registry: BatchEndpointLookup, private val httpClients: ProviderHttpClients,
                                         private val shutdown: InFlightCalls, private val mapper: ObjectMapper,
                                         private val funds: ProtocolFundsControl,
                                         delegation: DelegationSettings) : BatchDelegation {

    private val jsonl = BatchJsonl(mapper, delegation.maxBatchLineBytes)

    override fun <T : Any> exchange(endpointId: String, method: HttpMethod, path: String, publicModel: String, deadlineMs: Long,
                           body: Flux<DataBuffer>, filename: String?, consume: (ClientResponse) -> Mono<T>): Mono<T> =
        execute(endpointId, method, path, publicModel, deadlineMs, body, filename, checkAdmission = true, consume)

    internal fun <T : Any> execute(endpointId: String, method: HttpMethod, path: String, publicModel: String, deadlineMs: Long,
                                   body: Flux<DataBuffer>, filename: String?, checkAdmission: Boolean, consume: (ClientResponse) -> Mono<T>): Mono<T> = Mono.deferContextual { context ->
        val expires = minOf(deadlineMs, System.currentTimeMillis() + 300_000)
        if (deadlineMs <= System.currentTimeMillis()) throw ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)
        if (publicModel.isBlank() || publicModel.length > 256 || publicModel.any(Char::isISOControl)) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        val kind = batchOperation(method, path)
        val batch = registry.batch(endpointId, existing = kind != BatchOperation.CREATE && kind != BatchOperation.UPLOAD)
            ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Batch endpoint unavailable")
        val route = batch.chat
        val endpoint = route.endpoint
        val provider = batch.provider
        val token = endpoint.staticKey()
            ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Batch endpoint credentials unavailable")
        val upstreamPath = if (kind == BatchOperation.USAGE) path.removeSuffix("usage") + "content" else path
        val uri = UriComponentsBuilder.fromUri(endpoint.baseUrl).path(upstreamPath).build(true).toUri()
        val attempt = context.getOrDefault<AttemptRef>(AttemptRef::class.java, null)
        fun request(type: MediaType? = null, target: URI = uri): WebClient.RequestBodySpec = httpClients.clientFor(endpoint.proxy).method(method).uri(target)
            .httpRequest { outgoing ->
                outgoing.cookies.clear()
                val headers = outgoing.headers
                headers.clear()
                if (type != null) headers.contentType = type
                headers.accept = listOf(if (kind == BatchOperation.CONTENT || kind == BatchOperation.USAGE) MediaType.ALL else MediaType.APPLICATION_JSON)
                headers.setBearerAuth(token)
                endpoint.upstreamHeaders.writeTo(headers)
            }
        fun jobReply(response: ClientResponse, pending: AtomicReference<BillingReservation?>? = null): Mono<ClientResponse> =
            readJob(response).map { job ->
                if (kind == BatchOperation.CREATE && attempt != null) accepted(job, endpointId, publicModel, attempt, pending)
                provider.publicMetadata(job)
                ClientResponse.create(response.statusCode()).header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                    .header(BATCH_PROVIDER_HEADER, endpoint.providerId).body(mapper.writeValueAsString(job)).build()
            }
        // Retain an already dispatched supplier receipt to the original deadline if the client disconnects.
        fun localCreate(spec: WebClient.RequestHeadersSpec<*>): Mono<T> = shutdown.track { operation ->
            val pending = BillingShards.reserve(1)?.let { AtomicReference<BillingReservation?>(it) }
            val result = spec.exchangeToMono { response ->
                if (response.statusCode().is2xxSuccessful) jobReply(response, pending)
                else createErrorReply(response, token, endpoint.hideProviderInErrors, creation = true)
            }
            operation.interruptible(result).untilAttemptDeadline(expires).doFinally { pending?.getAndSet(null)?.close() }
        }.cache().flatMap(consume)
        fun send(spec: WebClient.RequestHeadersSpec<*>, evidence: BatchFileEvidence? = null, digest: String? = null): Mono<T> = spec.exchangeToMono { response ->
            val ok = response.statusCode().is2xxSuccessful
            if (!ok && (kind == BatchOperation.CREATE || endpoint.hideProviderInErrors))
                return@exchangeToMono createErrorReply(response, token, endpoint.hideProviderInErrors, kind == BatchOperation.CREATE).flatMap(consume)
            val transform = ok && (kind == BatchOperation.CONTENT || kind == BatchOperation.USAGE)
            val reply = response.mutate().headers { headers ->
                headers.remove(ProviderTaskError.HEADER)
                headers.remove(BATCH_PROVIDER_HEADER)
                if (ok) headers.set(BATCH_PROVIDER_HEADER, endpoint.providerId)
                if (transform) {
                    headers.remove(HttpHeaders.CONTENT_LENGTH)
                    headers.remove(HttpHeaders.ETAG)
                    if (kind == BatchOperation.USAGE) headers.contentType = MediaType.APPLICATION_NDJSON
                }
            }
            if (transform) reply.body { original -> if (kind == BatchOperation.USAGE) jsonl.usage(original, route.format::reconcile) else jsonl.download(original, publicModel) }
            if (ok && evidence != null) {
                readJob(response).flatMap { meta ->
                    val id = meta.path("id").asString("")
                    if (!validBatchPathId(id)) throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid supplier file ID")
                    val receipt = ClientResponse.create(response.statusCode()).header(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .body(mapper.writeValueAsString(meta)).build()
                    funds.manifest(endpointId,id,endpoint.providerId,endpoint.outboundModel,requireNotNull(digest),evidence.path,attempt)
                        .then(Mono.defer { consume(receipt) })
                }
            } else if (ok && path.startsWith("/batches") && provider.supportsCreateRecovery) {
                jobReply(response).flatMap(consume)
            } else consume(reply.build())
        }
        fun upload(): Mono<T> {
            val name = filename ?: "batch.jsonl"
            if (name.length > 255 || !name.endsWith(".jsonl", ignoreCase = true) || name.any { it.isISOControl() || it == '/' || it == '\\' }) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a .jsonl filename")
            }
            return withBatchUploadFiles { file, evidence ->
                jsonl.prepare(body, file, publicModel, endpoint.outboundModel, evidence, batch::boundOutput, provider) {
                    route.validate(it, publicModel)
                }.then(Mono.fromCallable(evidence::seal).subscribeOn(Schedulers.boundedElastic())).flatMap { digest ->
                    val parts = MultipartBodyBuilder()
                    parts.part("purpose", "batch")
                    parts.part("file", FileSystemResource(file)).filename(name).contentType(MediaType.APPLICATION_OCTET_STREAM)
                    // The multipart writer sets Content-Type with the same boundary it uses for the body.
                    send(request().body(BodyInserters.fromMultipartData(parts.build())), evidence, digest)
                }
            }
        }
        val exchange = when (kind) {
            BatchOperation.UPLOAD -> upload()
            BatchOperation.CREATE -> DataBufferUtils.join(body, 1024 * 1024)
                .switchIfEmpty(Mono.error { ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing Batch definition") })
                .map { buffer ->
                    try {
                        createDefinition(buffer.decodeBatchUtf8()).also {
                            if (attempt != null) provider.mark(it, attempt.attemptId())
                        }
                    } catch (_: CharacterCodingException) {
                        throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid UTF-8 in Batch definition")
                    } finally {
                        DataBufferUtils.release(buffer)
                    }
                }
                .flatMap {
                    val spec = request(MediaType.APPLICATION_JSON).bodyValue(it)
                    if (attempt != null && provider.supportsCreateRecovery && BillingMqNode.active == null && BillingShards.localWriterActive)
                        localCreate(spec) else send(spec)
                }
            BatchOperation.FIND_ACCEPTED -> {
                val file = path.substringAfter("/accepted/").substringBefore('/')
                val window = TaskCreationWindow(path.substringAfterLast('/').toLong())
                val match = if (!provider.supportsCreateRecovery || attempt == null) Mono.empty() else
                    provider.find(file, attempt.attemptId(), window) { cursor ->
                        val list = UriComponentsBuilder.fromUri(endpoint.baseUrl).path("/batches").queryParam("limit", 20)
                        if (cursor != null) list.queryParam("after", cursor)
                        request(target = list.build(true).toUri()).retrieve().bodyToMono(ObjectNode::class.java)
                    }
                match.map { id -> ClientResponse.create(HttpStatus.OK).header(HttpHeaders.CONTENT_TYPE, "application/json")
                    .body(mapper.writeValueAsString(mapOf("id" to id, "input_file_id" to file))).build() }
                    .defaultIfEmpty(ClientResponse.create(HttpStatus.NO_CONTENT).build()).flatMap(consume)
            }
            BatchOperation.CONTENT, BatchOperation.USAGE, BatchOperation.ITEM -> send(request())
        }
        shutdown.track(incomingRequest = checkAdmission) { it.interruptible(exchange) }.untilAttemptDeadline(expires)
    }.onErrorMap(TimeoutException::class.java) { ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "Batch operation timed out") }
        .onErrorMap(WebClientRequestException::class.java) { ResponseStatusException(HttpStatus.BAD_GATEWAY, "Batch endpoint unreachable") }
        .onErrorMap(DataBufferLimitException::class.java) { ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "Batch definition too large") }

    private fun createErrorReply(response: ClientResponse, credential: String, masked: Boolean, creation: Boolean): Mono<ClientResponse> =
        response.bodyToMono(ByteArray::class.java).defaultIfEmpty(ByteArray(0)).map { bytes ->
            val upstream = response.headers().asHttpHeaders()
            val error = providerTaskError(response.statusCode().value(), upstream.contentType, bytes,
                providerErrorObject(mapper, bytes), credential)
            // Only issue the internal marker after the entire provider body arrived.
            ClientResponse.create(response.statusCode(), response.strategies()).headers { headers ->
                if (masked) headers.contentType = MediaType.APPLICATION_JSON
                else upstream.getFirst(HttpHeaders.CONTENT_TYPE)?.let { headers.set(HttpHeaders.CONTENT_TYPE, it) }
                upstream.getFirst(HttpHeaders.RETRY_AFTER)?.let { headers.set(HttpHeaders.RETRY_AFTER, it) }
                if (creation) headers.set(ProviderTaskError.HEADER, error.headerValue())
            }.body(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(if (masked) org.zooway.common.delegation.maskedProviderError else bytes))).build()
        }.onErrorMap(DataBufferLimitException::class.java) {
            ResponseStatusException(HttpStatus.BAD_GATEWAY, "Batch metadata exceeds the response limit", it)
        }

    private fun readJob(response: ClientResponse): Mono<ObjectNode> = response.bodyToMono(ByteArray::class.java)
        .switchIfEmpty(Mono.error { ResponseStatusException(HttpStatus.BAD_GATEWAY, "Missing Batch metadata") })
        .map { bytes -> jsonl.parse(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString(), HttpStatus.BAD_GATEWAY) }
        .onErrorMap(CharacterCodingException::class.java) { ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid UTF-8 in Batch metadata", it) }
        .onErrorMap(DataBufferLimitException::class.java) { ResponseStatusException(HttpStatus.BAD_GATEWAY, "Batch metadata exceeds the response limit", it) }

    private fun accepted(job: ObjectNode, endpoint: String, model: String, attempt: AttemptRef, pending: AtomicReference<BillingReservation?>?) {
        val id = job.path("id").asString("")
        val input = job.path("input_file_id").asString("")
        if (!validBatchPathId(id) || !validBatchPathId(input)) return
        val slot = if (pending == null) null else pending.getAndSet(null) ?: return
        try {
            ProtocolEvents.billing(RuntimeEvent("protocol", "batch_task_accepted", Instant.now(), attempt.requestId(), attempt.attemptId()).apply {
                put("endpointId", endpoint)
                put("publicModel", model)
                put("nativeTaskId", id)
                put("nativeInputFileId", input)
            }, reservation = slot)
        } finally {
            slot?.close()
        }
    }

    private fun createDefinition(json: String): ObjectNode {
        val request = jsonl.parse(json, HttpStatus.BAD_REQUEST)
        val fileId = request.get("input_file_id")?.takeIf { it.isString }?.stringValue()
        if (fileId == null || !validBatchPathId(fileId) || request.get("endpoint")?.takeIf { it.isString }?.stringValue() != BATCH_CHAT_PATH) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a Batch input file and $BATCH_CHAT_PATH")
        }
        val window = request.get("completion_window")?.takeIf { it.isString }?.stringValue().orEmpty()
        if (batchWindowHours(window) == null) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected completion_window between 12h and 7d")
        val metadata = request.get("metadata")?.takeUnless { it.isNull }
        if (metadata != null && (metadata !is ObjectNode || metadata.size() > 16 || metadata.properties().any { (key, value) ->
            key.codePointCount(0, key.length) > 64 || !value.isString || value.stringValue().let { it.codePointCount(0, it.length) > 512 }
        })) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid Batch metadata")
        return request
    }
}
