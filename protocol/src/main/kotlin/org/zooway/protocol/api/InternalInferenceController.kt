package org.zooway.protocol.api

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.delegation.ATTEMPT_RESULT_HEADER
import org.zooway.common.delegation.INFERENCE_PATH
import org.zooway.common.delegation.MEDIA_GATEWAY_START
import org.zooway.common.delegation.MEDIA_PREPAID_LIMITS
import org.zooway.common.delegation.NOT_DISPATCHED
import org.zooway.common.delegation.inferenceFailure
import org.zooway.protocol.inference.InferenceProtocol
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono
import tools.jackson.databind.ObjectMapper

@RestController
internal class InternalInferenceController(private val protocol: InferenceProtocol, private val mapper: ObjectMapper) {
    @PostMapping("$INFERENCE_PATH/{endpoint}/{operation}", consumes = ["application/json"])
    fun execute(@PathVariable endpoint: String, @PathVariable operation: String,
                @RequestHeader("X-Gateway-Inference-Owner") team: UUID, @RequestHeader(MEDIA_GATEWAY_START) accepted: Instant,
                @RequestHeader("X-Request-Deadline-Ms") deadline: Long, exchange: ServerWebExchange): Mono<Void> {
        val api = InferenceApi.entries.firstOrNull { it.id == operation } ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val limits = exchange.request.headers.getFirst(MEDIA_PREPAID_LIMITS)?.let { mapper.readValue(it, MediaPrepaidLimits::class.java) }
        return protocol.json.request(exchange.request.body).doOnError { exchange.response.headers.set(ATTEMPT_RESULT_HEADER, NOT_DISPATCHED) }
            .flatMap { body ->
                val model = body.path("model").asString("")
                protocol.execute(endpoint, api, model, team, accepted, deadline, body, limits, admitted = true)
            }.flatMap { reply ->
                if (reply.notDispatched) exchange.response.headers.set(ATTEMPT_RESULT_HEADER, NOT_DISPATCHED)
                reply.write(exchange.response, mapper)
            }.onErrorResume(Exception::class.java) { inferenceFailure(exchange.response, mapper, it) }
    }
}
