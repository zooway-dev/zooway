package org.zooway.gateway.api

import org.zooway.gateway.access.Playground
import org.zooway.gateway.api.paths.ChatEndpoints
import java.util.UUID
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange

@RestController
internal class PlaygroundController(private val playground: Playground) {
    @PostMapping(ChatEndpoints.PLAYGROUND)
    fun send(exchange: ServerWebExchange, @PathVariable team: UUID) = playground.send(exchange, team)
}
