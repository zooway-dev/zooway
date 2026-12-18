package org.zooway.gateway.config

import org.zooway.common.config.HttpClientPools
import org.springframework.boot.web.server.autoconfigure.ServerProperties
import org.springframework.cloud.gateway.config.HttpClientCustomizer
import org.springframework.cloud.gateway.config.HttpClientFactory
import org.springframework.cloud.gateway.config.HttpClientProperties
import org.springframework.cloud.gateway.config.HttpClientSslConfigurer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import reactor.netty.resources.ConnectionProvider

@Configuration(proxyBeanMethods = false)
internal class GatewayHttpClientConfiguration {
    /** SCG still applies its SSL, proxy, timeouts and customizers to the shared internal forwarding pool. */
    @Bean
    fun gatewayHttpClientFactory(properties: HttpClientProperties, server: ServerProperties, ssl: HttpClientSslConfigurer,
                                 customizers: List<HttpClientCustomizer>, pools: HttpClientPools): HttpClientFactory =
        object : HttpClientFactory(properties, server, ssl, customizers) {
            override fun buildConnectionProvider(properties: HttpClientProperties): ConnectionProvider = pools.internalPool
        }
}
