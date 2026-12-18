package org.zooway.common.delegation

import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.server.reactive.ServerHttpResponse
import org.springframework.web.reactive.function.client.ClientResponse
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import tools.jackson.core.JacksonException
import tools.jackson.core.json.JsonFactory
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

open class HttpReply(val status: HttpStatusCode, val type: MediaType?, val json: ObjectNode?, private val bytes: ByteArray?,
                     val retryAfter: String? = null) {
    var maskProviderError = false
    var notDispatched = false
    var providerRequestId: String? = null
    var providerError: ProviderTaskError? = null
    val providerStatus: Int? get() = providerError?.status
    val providerMessage: String? get() = providerError?.message

    fun write(to: ServerHttpResponse, mapper: ObjectMapper): Mono<Void> {
        to.statusCode = status
        val masked = maskProviderError && providerError != null
        to.headers.contentType = if (masked) MediaType.APPLICATION_JSON else type ?: MediaType.APPLICATION_JSON
        retryAfter?.let { to.headers.set(HttpHeaders.RETRY_AFTER, it) }
        val body = if (masked) maskedProviderError else bytes ?: mapper.writeValueAsBytes(json)
        return to.writeWith(Mono.just(to.bufferFactory().wrap(body)))
    }
}

fun localError(mapper: ObjectMapper, error: Throwable, nested: Boolean = false, openAi: Boolean = false): Pair<HttpStatusCode, ByteArray> {
    val failure = error as? ResponseStatusException
    val status = failure?.statusCode ?: if (error is java.util.concurrent.TimeoutException) HttpStatus.GATEWAY_TIMEOUT else HttpStatus.INTERNAL_SERVER_ERROR
    val code = when (status.value()) {
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "NotFound"
        413 -> "RequestTooLarge"
        415 -> "UnsupportedMediaType"
        else -> if (status.is4xxClientError) "InvalidParameter" else "ServiceUnavailable"
    }
    val body = mapper.createObjectNode()
    val details = if (nested) body.putObject("error") else body
    details.put("code", code).put("message", failure?.reason ?: "Media request failed")
    if (openAi) {
        val errorType = when (status.value()) {
            401 -> "authentication_error"
            403 -> "permission_error"
            else -> if (status.is4xxClientError) "invalid_request_error" else "server_error"
        }
        details.put("type", errorType).putNull("param")
    }
    return status to mapper.writeValueAsBytes(body)
}

open class HttpResponseReader<T : HttpReply>(protected val mapper: ObjectMapper, private val maxBytes: Int,
    private val create: (HttpStatusCode, MediaType?, ObjectNode?, ByteArray?, String?) -> T) {
    // Catalog names can contain non-ASCII characters. Keep the internal HTTP metadata on a single ASCII line.
    private val headerWriter = mapper.writer().without(SerializationFeature.INDENT_OUTPUT).with(JsonWriteFeature.ESCAPE_NON_ASCII)
    fun headerValue(metadata: Any): String = headerWriter.writeValueAsString(metadata)

    // A single inline image can exceed Jackson's default 20M-character string limit. The byte cap below
    // already bounds the complete document, including all inline images. Other constraints keep their defaults.
    private val factory = JsonFactory.builder().streamReadConstraints(mapper.tokenStreamFactory().streamReadConstraints()
        .rebuild().maxStringLength(maxBytes).build()).build()
    private val reader = JsonMapper.builder(factory).build().readerFor(ObjectNode::class.java)
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
            DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

    init { require(maxBytes > 0) }

    fun request(body: Flux<DataBuffer>): Mono<ObjectNode> = joined(body, HttpStatus.CONTENT_TOO_LARGE).map { parse(it, HttpStatus.BAD_REQUEST) }
    fun savedRequest(bytes: ByteArray): ObjectNode = parse(bytes, HttpStatus.BAD_REQUEST)

    fun delegated(response: ClientResponse, audio: Boolean = false): Mono<T> = body(response).map { bytes ->
        if (!response.statusCode().is2xxSuccessful) return@map response.reply(null, bytes).also { reply ->
            val headers = response.headers().asHttpHeaders()
            reply.notDispatched = headers.getFirst(ATTEMPT_RESULT_HEADER) == NOT_DISPATCHED
            reply.providerError = ProviderTaskError.fromProtocol(headers)
        }
        if (audio) audioReply(response, bytes) else response.reply(parse(bytes, HttpStatus.BAD_GATEWAY), null)
    }

    protected fun audioReply(response: ClientResponse, bytes: ByteArray): T {
        val type = response.headers().contentType().orElse(MediaType.APPLICATION_OCTET_STREAM)
        if (bytes.isEmpty() || type.type != "audio" && !MediaType.APPLICATION_OCTET_STREAM.isCompatibleWith(type))
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, "Expected an audio response")
        return create(response.statusCode(), type, null, bytes, null)
    }

    protected fun body(response: ClientResponse) = joined(response.bodyToFlux(DataBuffer::class.java), HttpStatus.BAD_GATEWAY)

    protected fun ClientResponse.reply(json: ObjectNode?, bytes: ByteArray?, status: HttpStatusCode = statusCode()) =
        create(status, headers().contentType().orElse(null), json, bytes, headers().asHttpHeaders().getFirst(HttpHeaders.RETRY_AFTER))

    private fun joined(body: Flux<DataBuffer>, tooLarge: HttpStatus): Mono<ByteArray> = DataBufferUtils.join(body, maxBytes).map { buffer ->
        try { ByteArray(buffer.readableByteCount()).also(buffer::read) } finally { DataBufferUtils.release(buffer) }
    }.defaultIfEmpty(ByteArray(0)).publishOn(Schedulers.parallel())
        .onErrorMap(DataBufferLimitException::class.java) { ResponseStatusException(tooLarge, "Media JSON exceeds the size limit") }

    protected fun parse(bytes: ByteArray, status: HttpStatus): ObjectNode = try {
        reader.readValue<ObjectNode?>(bytes) ?: throw ResponseStatusException(status, "Expected a media JSON object")
    } catch (_: JacksonException) { throw ResponseStatusException(status, "Invalid media JSON object") }
}
