package org.zooway.gateway.api

import org.zooway.gateway.api.paths.ModelEndpoints

import org.zooway.gateway.realtime.RealtimeGateway
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange

@RestController
internal class RealtimeController(private val realtime: RealtimeGateway) {
    @GetMapping(ModelEndpoints.REALTIME)
    fun connect(exchange: ServerWebExchange) = realtime.connect(exchange)
}
