package org.zooway.gateway.api

import org.zooway.gateway.api.paths.ModelEndpoints

import org.zooway.gateway.media.MediaBatchGateway
import java.util.UUID
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange

@RestController
@RequestMapping(ModelEndpoints.MEDIA_BATCHES)
internal class MediaBatchController(private val batches: MediaBatchGateway) {
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun create(exchange: ServerWebExchange) = batches.create(exchange)

    @GetMapping
    fun list(exchange: ServerWebExchange, @RequestParam(defaultValue = "25") limit: Int, @RequestParam(required = false) after: UUID?) =
        batches.list(exchange, limit, after)

    @GetMapping("/{id}")
    fun batch(exchange: ServerWebExchange, @PathVariable id: UUID) = batches.batch(exchange, id)

    @GetMapping("/{id}/items/{item}")
    fun item(exchange: ServerWebExchange, @PathVariable id: UUID, @PathVariable item: UUID) = batches.item(exchange, id, item)
}
