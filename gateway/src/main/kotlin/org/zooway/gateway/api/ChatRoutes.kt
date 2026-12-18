package org.zooway.gateway.api

import org.zooway.gateway.api.paths.ChatEndpoints
import org.zooway.gateway.chat.ChatGateway
import org.zooway.gateway.http.rejectChatRequest
import org.springframework.cloud.gateway.route.RouteLocator
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import tools.jackson.databind.ObjectMapper

@Configuration(proxyBeanMethods = false)
internal class ChatRoutes(private val mapper: ObjectMapper) {
    @Bean
    fun modelRoutes(builder: RouteLocatorBuilder, chat: ChatGateway): RouteLocator {
        val routes = builder.routes()
        for ((path, api) in ChatEndpoints.post) {
            val target = chat.target(api)
            routes.route(api.path.replace('/', '-')) { route ->
                route.method(HttpMethod.POST).and().path(false, path)
                    .filters { chat.filters(it, target) }
                    .uri(target.uri)
            }
        }
        return routes.build()
    }

    @Bean
    fun responsesCapabilities(builder: RouteLocatorBuilder): RouteLocator {
        val lookup = rejectChatRequest(mapper, HttpStatus.NOT_FOUND, "stateful_not_supported",
            "Responses are not stored. Send the complete input to POST ${ChatEndpoints.RESPONSES}.", "response_id")
        val upgrade = rejectChatRequest(mapper, HttpStatus.UPGRADE_REQUIRED, "websocket_not_supported",
            "Use HTTP POST ${ChatEndpoints.RESPONSES} with the complete input.")
        return builder.routes()
            .route("responses-stored") { route ->
                route.method(HttpMethod.GET, HttpMethod.DELETE).and()
                    .path("${ChatEndpoints.RESPONSES}/{id}", "${ChatEndpoints.RESPONSES}/{id}/input_items")
                    .filters { it.filter(lookup) }.uri("no://op")
            }
            .route("responses-cancel") { route ->
                route.method(HttpMethod.POST).and().path("${ChatEndpoints.RESPONSES}/{id}/cancel")
                    .filters { it.filter(lookup) }.uri("no://op")
            }
            .route("responses-websocket") { route ->
                route.method(HttpMethod.GET).and().path(ChatEndpoints.RESPONSES).and()
                    .predicate { it.request.headers.upgrade.equals("websocket", ignoreCase = true) }
                    .filters { it.filter(upgrade) }.uri("no://op")
            }
            .build()
    }
}
