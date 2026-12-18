package org.zooway.gateway.api

import org.zooway.gateway.api.paths.ModelEndpoints
import org.zooway.gateway.batch.BatchGateway
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange

@RestController
internal class BatchController(private val batch: BatchGateway) {
    @PostMapping(ModelEndpoints.FILES)
    fun upload(exchange: ServerWebExchange) = batch.upload(exchange)

    @GetMapping(ModelEndpoints.FILES)
    fun files(exchange: ServerWebExchange) = batch.list(exchange, "file")

    @GetMapping(ModelEndpoints.FILES + "/{id}")
    fun file(exchange: ServerWebExchange, @PathVariable id: String) = batch.lookup(exchange, "file", id)

    @GetMapping(ModelEndpoints.FILES + "/{id}/content")
    fun content(exchange: ServerWebExchange, @PathVariable id: String) = batch.content(exchange, id)

    @DeleteMapping(ModelEndpoints.FILES + "/{id}")
    fun delete(exchange: ServerWebExchange, @PathVariable id: String) = batch.delete(exchange, id)

    @PostMapping(ModelEndpoints.BATCHES)
    fun create(exchange: ServerWebExchange) = batch.create(exchange)

    @GetMapping(ModelEndpoints.BATCHES)
    fun batches(exchange: ServerWebExchange) = batch.list(exchange, "batch")

    @GetMapping(ModelEndpoints.BATCHES + "/{id}")
    fun get(exchange: ServerWebExchange, @PathVariable id: String) = batch.lookup(exchange, "batch", id)

    @PostMapping(ModelEndpoints.BATCHES + "/{id}/cancel")
    fun cancel(exchange: ServerWebExchange, @PathVariable id: String) = batch.lookup(exchange, "batch", id, cancel = true)
}
