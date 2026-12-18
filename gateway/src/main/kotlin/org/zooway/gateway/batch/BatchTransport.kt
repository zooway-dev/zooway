package org.zooway.gateway.batch

import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.DelegationSettings
import org.zooway.common.delegation.ATTEMPT_RESULT_HEADER
import org.zooway.common.delegation.NOT_DISPATCHED
import org.zooway.common.delegation.BatchDelegation
import org.zooway.common.delegation.ProviderTaskError
import org.zooway.common.observability.AttemptRef
import org.zooway.gateway.config.GatewaySettings
import org.zooway.gateway.tasks.TaskDispatchFailure
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.zooway.gateway.billing.admitBilling
import org.zooway.common.billing.mq.BillingMqMessage
import org.springframework.stereotype.Component
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientRequestException
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.util.UriComponentsBuilder
import org.springframework.web.util.UriUtils
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

internal data class BatchMetadata(val json: ObjectNode, val status: HttpStatusCode)

internal class BatchUpstreamError(
    override val status: HttpStatusCode, val bytes: ByteArray, val contentType: MediaType?, val retryAfter: String?,
    override val providerError: ProviderTaskError?, override val notDispatched: Boolean = false
) : RuntimeException(), TaskDispatchFailure

@Component
internal class BatchTransport(
    private val embedded: BatchDelegation?,
    pools: HttpClientPools, gateway: GatewaySettings, delegation: DelegationSettings,
    private val mapper: ObjectMapper
) {
    private val base = gateway.protocolBaseUrl

    private val reader = mapper.readerFor(ObjectNode::class.java)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val remote = pools.internalClient().defaultHeaders { it.setBearerAuth(delegation.gatewayToken) }
        .codecs { it.defaultCodecs().maxInMemorySize(1024 * 1024) }.build()

    fun <T : Any> exchange(
        endpointId: String, method: HttpMethod, path: String, publicModel: String, deadlineMs: Long,
        body: Flux<DataBuffer> = Flux.empty(), filename: String? = null, consume: (ClientResponse) -> Mono<T>,
    ): Mono<T> {
        if (embedded != null) return embedded.exchange(endpointId, method, path, publicModel, deadlineMs, body, filename, consume).admitBilling(endpointId)
        val uri = UriComponentsBuilder.fromUri(base).pathSegment("internal", "batch", endpointId).path(path).build().encode().toUri()
        return Mono.deferContextual { context ->
            val request = remote.method(method).uri(uri).headers { headers ->
                context.getOrEmpty<String>(BillingMqMessage.KEY_HEADER).ifPresent { headers.set(BillingMqMessage.KEY_HEADER,it) }
                headers.set("X-Gateway-Public-Model", UriUtils.encode(publicModel, Charsets.UTF_8))
                headers.set("X-Request-Deadline-Ms", deadlineMs.toString())
                filename?.let { headers.set("X-Gateway-Batch-Filename", UriUtils.encode(it, Charsets.UTF_8)) }
                context.getOrEmpty<AttemptRef>(AttemptRef::class.java).ifPresent {
                    headers.set("X-Request-Id", it.requestId())
                    headers.set("X-Attempt-Id", it.attemptId())
                }
            }
            val outbound = when {
                method == HttpMethod.POST && path == "/files" -> request.contentType(MediaType.APPLICATION_OCTET_STREAM).body(body, DataBuffer::class.java)
                method == HttpMethod.POST && path == "/batches" -> request.contentType(MediaType.APPLICATION_JSON).body(body, DataBuffer::class.java)
                else -> request
            }
            outbound.exchangeToMono(consume)
        }.onErrorMap(WebClientRequestException::class.java) {
            ResponseStatusException(HttpStatus.BAD_GATEWAY, "Protocol service unavailable", it)
        }.admitBilling(endpointId)
    }

    fun metadata(
        endpointId: String, method: HttpMethod, path: String, publicModel: String, deadlineMs: Long,
        body: Flux<DataBuffer> = Flux.empty(), filename: String? = null,
    ): Mono<BatchMetadata> = exchange(endpointId, method, path, publicModel, deadlineMs, body, filename) { response ->
        response.bodyToMono(ByteArray::class.java).defaultIfEmpty(ByteArray(0)).map { bytes ->
            val status = response.statusCode()
            if (!status.is2xxSuccessful) {
                val headers = response.headers().asHttpHeaders()
                throw BatchUpstreamError(status, bytes, headers.contentType, headers.getFirst(HttpHeaders.RETRY_AFTER),
                    ProviderTaskError.fromProtocol(headers), status.value() == 503 && method == HttpMethod.POST &&
                        path == "/batches" && headers.getFirst(ATTEMPT_RESULT_HEADER) == NOT_DISPATCHED)
            }
            val json = if (method == HttpMethod.DELETE && bytes.isEmpty()) mapper.createObjectNode() else parseMetadata(bytes)
            BatchMetadata(json, status)
        }.onErrorMap(DataBufferLimitException::class.java) {
            ResponseStatusException(HttpStatus.BAD_GATEWAY, "Batch metadata exceeds the response limit", it)
        }
    }

    private fun parseMetadata(bytes: ByteArray): ObjectNode = try {
        reader.readValue<ObjectNode?>(bytes) ?: throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Missing batch metadata")
    } catch (error: JacksonException) {
        throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid batch metadata", error)
    }
}
