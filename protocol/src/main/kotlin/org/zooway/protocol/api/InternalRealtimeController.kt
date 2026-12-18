package org.zooway.protocol.api

import org.zooway.common.delegation.RealtimeCall
import org.zooway.common.delegation.RealtimeWebSocket
import org.zooway.common.observability.AttemptRef
import org.zooway.protocol.realtime.RealtimeProtocol
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

@RestController
internal class InternalRealtimeController(private val protocol: RealtimeProtocol) {
    @GetMapping("/internal/realtime")
    fun connect(exchange: ServerWebExchange): Mono<Void> = Mono.deferContextual { context ->
        RealtimeWebSocket.validate(exchange)
        val endpoint = exchange.request.queryParams["endpoint"]?.singleOrNull()
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected one endpoint")
        val attempt = context.getOrDefault<AttemptRef>(AttemptRef::class.java, null)
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing attempt identity")
        protocol.execute(exchange, endpoint, RealtimeCall.from(exchange.request.headers, attempt))
    }
}
