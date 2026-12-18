package org.zooway.gateway.api

import org.zooway.gateway.access.ManagedAccess
import org.zooway.gateway.api.paths.ModelEndpoints
import org.zooway.gateway.routing.GatewayModels
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ServerWebExchange
import reactor.core.publisher.Mono

@RestController
internal class ModelsController(private val access: ManagedAccess, private val models: GatewayModels) {
    @GetMapping(ModelEndpoints.MODELS)
    fun models(exchange: ServerWebExchange): Mono<Map<String, Any>> {
        val visible = access.visible(exchange.request.headers, models)
        return visible.map { names ->
            val items = names.map { mapOf("id" to it, "object" to "model") }
            mapOf("object" to "list", "data" to items)
        }
    }
}
