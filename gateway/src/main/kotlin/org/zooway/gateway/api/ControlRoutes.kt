package org.zooway.gateway.api

import org.zooway.gateway.api.paths.controlNamespaces
import org.zooway.gateway.control.ControlDestination
import org.zooway.gateway.control.controlPublicPathFilter
import org.zooway.gateway.config.GatewayAccountSettings
import tools.jackson.databind.ObjectMapper
import org.springframework.cloud.gateway.route.RouteLocator
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
internal class ControlRoutes {
    @Bean
    fun controlPublicRoute(builder: RouteLocatorBuilder, destination: ControlDestination,
                           accounts: GatewayAccountSettings, mapper: ObjectMapper): RouteLocator {
        val paths = controlNamespaces.flatMap { listOf(it, "$it/**") }.toTypedArray()
        val publicPath = controlPublicPathFilter(accounts.serviceToken, mapper)
        return builder.routes().route("control-public") { route ->
            route.path(*paths).filters { it.filter(publicPath) }.uri(destination.uri)
        }.build()
    }
}
