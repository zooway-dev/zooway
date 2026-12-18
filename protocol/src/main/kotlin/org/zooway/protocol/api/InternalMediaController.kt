package org.zooway.protocol.api

import org.zooway.common.delegation.MEDIA_BATCH_RECEIPT
import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.delegation.ATTEMPT_RESULT_HEADER
import org.zooway.common.delegation.MEDIA_ACCEPTANCE
import org.zooway.common.delegation.MEDIA_ASYNC_OPTION
import org.zooway.common.delegation.MEDIA_CREATE_TRACE
import org.zooway.common.delegation.MEDIA_GATEWAY_START
import org.zooway.common.delegation.MEDIA_PREPAID_LIMITS
import org.zooway.common.delegation.MEDIA_SUBMISSION
import org.zooway.common.delegation.MEDIA_TERMINAL_STATUS
import org.zooway.common.delegation.NOT_DISPATCHED
import org.zooway.common.delegation.ProviderTaskError
import org.zooway.common.delegation.mediaFailure
import org.zooway.common.media.MediaApi
import org.zooway.common.media.MediaSubmission
import org.zooway.common.tasks.TaskSubmission
import org.zooway.protocol.lifecycle.untilAttemptDeadline
import org.zooway.protocol.media.MediaProtocol
import java.time.Instant
import java.time.format.DateTimeParseException
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.util.UriUtils
import reactor.core.publisher.Mono
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectMapper

@RestController
@RequestMapping("/internal/media/{endpointId}/{apiId}")
internal class InternalMediaController(private val protocol: MediaProtocol, private val mapper: ObjectMapper) {
    @PostMapping("/lookup")
    fun lookup(@PathVariable endpointId: String, @PathVariable apiId: String, @RequestBody task: TaskSubmission,
               @RequestHeader("X-Request-Deadline-Ms") deadline: Long, exchange: ServerWebExchange): Mono<Void> {
        if (task.endpointId() != endpointId || task.api() != apiId) throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        return protocol.lookup(task, deadline, admitted = true).flatMap { found ->
            exchange.response.headers.contentType = MediaType.APPLICATION_JSON
            val buffer = exchange.response.bufferFactory().wrap(mapper.writeValueAsBytes(found))
            exchange.response.writeWith(Mono.just(buffer)).thenReturn(true)
        }.switchIfEmpty(Mono.fromSupplier { exchange.response.setStatusCode(HttpStatus.NO_CONTENT) }).then()
    }

    @PostMapping
    fun create(@PathVariable endpointId: String, @PathVariable apiId: String, exchange: ServerWebExchange) =
        handle(endpointId, apiId, null, exchange)

    @GetMapping("/{task}")
    fun query(@PathVariable endpointId: String, @PathVariable apiId: String, @PathVariable task: String, exchange: ServerWebExchange) =
        handle(endpointId, apiId, task, exchange)

    @DeleteMapping("/{task}")
    fun delete(@PathVariable endpointId: String, @PathVariable apiId: String, @PathVariable task: String, exchange: ServerWebExchange) =
        handle(endpointId, apiId, task, exchange, delete = true)

    @GetMapping("/{task}/evidence")
    fun evidence(@PathVariable endpointId: String, @PathVariable apiId: String, @PathVariable task: String, exchange: ServerWebExchange) =
        handle(endpointId, apiId, task, exchange, evidenceOnly = true)

    private fun handle(endpointId: String, apiId: String, task: String?, exchange: ServerWebExchange, evidenceOnly: Boolean = false,
                       delete: Boolean = false): Mono<Void> {
        val api = MediaApi.entries.firstOrNull { it.id == apiId }
        fun beforeDispatch() {
            if (task == null) exchange.response.headers.set(ATTEMPT_RESULT_HEADER, NOT_DISPATCHED)
        }
        return Mono.fromCallable {
            if (api == null) throw ResponseStatusException(HttpStatus.NOT_FOUND)
            val headers = exchange.request.headers
            fun header(name: String) = headers[name]?.singleOrNull() ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
            val deadline = header("X-Request-Deadline-Ms").toLongOrNull() ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
            val expires = minOf(deadline, System.currentTimeMillis() + 300_000)
            val model = try { UriUtils.decode(header("X-Gateway-Public-Model"), Charsets.UTF_8) }
                        catch (_: IllegalArgumentException) { throw ResponseStatusException(HttpStatus.BAD_REQUEST) }
            val owner = header("X-Gateway-Media-Owner")
            val submission = headers.getFirst(MEDIA_SUBMISSION)?.let { value ->
                try { mapper.readValue(value, MediaSubmission::class.java) } catch (_: JacksonException) {
                    throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid media submission")
                }
            }
            val request = if (task != null) protocol.execute(endpointId, api, model, owner, expires, null, task, admitted = true,
                submission = submission, delete = delete) else {
                if (!MediaType.APPLICATION_JSON.isCompatibleWith(headers.contentType)) throw ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                val started = headers[MEDIA_GATEWAY_START]?.let { values ->
                    val time = values.singleOrNull() ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
                    try { Instant.parse(time) } catch (_: DateTimeParseException) { throw ResponseStatusException(HttpStatus.BAD_REQUEST) }
                }
                val limits = headers[MEDIA_PREPAID_LIMITS]?.let { values ->
                    val raw = values.singleOrNull() ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid media reservation")
                    try { mapper.readValue(raw, MediaPrepaidLimits::class.java) ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST) }
                    catch (_: JacksonException) { throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid media reservation") }
                }
                protocol.json.request(exchange.request.body).doOnError(ResponseStatusException::class.java) { beforeDispatch() }.flatMap { payload ->
                    protocol.execute(endpointId, api, model, owner, expires, payload, null, admitted = true, gatewayStartedAt = started,
                        asyncOption = headers.getFirst(MEDIA_ASYNC_OPTION), prepaidLimits = limits)
                }
            }
            request.contextWrite { if (headers.getFirst(MEDIA_BATCH_RECEIPT)=="true")
                it.put(MEDIA_BATCH_RECEIPT,true) else it }.flatMap { reply ->
                if (reply.notDispatched) exchange.response.headers.set(ATTEMPT_RESULT_HEADER, NOT_DISPATCHED)
                if (task != null && !delete) reply.terminalTaskStatus?.let { exchange.response.headers.set(MEDIA_TERMINAL_STATUS, it) }
                reply.acceptedTask?.let { exchange.response.headers.set(MEDIA_ACCEPTANCE, protocol.json.headerValue(it)) }
                reply.createTrace?.let { exchange.response.headers.set(MEDIA_CREATE_TRACE, UriUtils.encode(protocol.json.headerValue(it), Charsets.UTF_8)) }
                reply.providerError?.let { exchange.response.headers.set(ProviderTaskError.HEADER, it.headerValue()) }
                (if (evidenceOnly) reply.evidenceOnly() else reply).write(exchange.response, mapper)
            }.untilAttemptDeadline(expires)
        }.doOnError(ResponseStatusException::class.java) { beforeDispatch() }
            // Header and body validation precede subscription to Protocol. A later network error can have created a task.
            .flatMap { it }.onErrorResume(Exception::class.java) { mediaFailure(exchange.response, mapper, api, it) }
    }
}
