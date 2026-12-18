package org.zooway.protocol.api

import org.zooway.common.delegation.ATTEMPT_RESULT_HEADER
import org.zooway.common.delegation.NOT_DISPATCHED
import org.zooway.common.delegation.ProviderTaskError
import org.zooway.common.observability.reporting.BillingSpoolFull
import org.zooway.common.tasks.BatchJsonlLimits
import org.zooway.protocol.batch.BATCH_PROVIDER_HEADER
import org.zooway.protocol.batch.BatchProtocol
import org.zooway.protocol.http.ProtocolHttpHandler
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.reactive.function.BodyExtractors
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.util.UriUtils
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper

@RestController
@RequestMapping("/internal/batch/{endpointId}")
internal class InternalBatchController(private val protocol: BatchProtocol, private val mapper: ObjectMapper) {
    @RequestMapping("/{*path}", method = [RequestMethod.GET, RequestMethod.POST, RequestMethod.DELETE])
    fun execute(@PathVariable endpointId: String, @PathVariable path: String, exchange: ServerWebExchange): Mono<Void> = Mono.defer {
        val request = exchange.request
        val headers = request.headers
        fun header(name: String): String? {
            val values = headers[name] ?: return null
            val value = values.singleOrNull() ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Duplicate delegation header")
            return try { UriUtils.decode(value, Charsets.UTF_8) } catch (_: IllegalArgumentException) {
                throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid delegation header")
            }
        }
        val deadline = headers["X-Request-Deadline-Ms"]?.singleOrNull()?.toLongOrNull() ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        val publicModel = header("X-Gateway-Public-Model") ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        if (request.method.name() == "POST" && path == "/files") {
            if (headers.contentType?.isCompatibleWith(MediaType.APPLICATION_OCTET_STREAM) != true) throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
            if (headers.contentLength > BatchJsonlLimits.MAX_FILE_BYTES) throw ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE)
        }
        // ProtocolHttpHandler admitted this HTTP request before routing. Keep its original deadline through the upload and write.
        protocol.execute(endpointId, request.method, path, publicModel, deadline, request.body, header("X-Gateway-Batch-Filename"), checkAdmission = false) { upstream ->
            val response = exchange.response
            response.statusCode = upstream.statusCode()
            val allowed = listOf(HttpHeaders.CONTENT_TYPE, HttpHeaders.CONTENT_DISPOSITION, HttpHeaders.RETRY_AFTER,
                BATCH_PROVIDER_HEADER, ProviderTaskError.HEADER)
            allowed.forEach { name -> upstream.headers().asHttpHeaders().getFirst(name)?.let { response.headers.set(name, it) } }
            response.writeWith(upstream.body(BodyExtractors.toDataBuffers()))
        }
    }.onErrorResume(ResponseStatusException::class.java) { failure ->
        val response = exchange.response
        if (response.isCommitted) return@onErrorResume Mono.error(failure)
        response.headers.remove(ProviderTaskError.HEADER)
        if (failure is BillingSpoolFull) response.headers.set(ATTEMPT_RESULT_HEADER, NOT_DISPATCHED)
        response.statusCode = failure.statusCode
        response.headers.contentType = MediaType.APPLICATION_JSON
        val body = mapOf("error" to mapOf("message" to (failure.reason ?: "Batch operation failed"),
            "type" to if (failure.statusCode.is4xxClientError) "invalid_request_error" else "server_error"))
        response.writeWith(Mono.just(response.bufferFactory().wrap(mapper.writeValueAsBytes(body))))
    }
}
