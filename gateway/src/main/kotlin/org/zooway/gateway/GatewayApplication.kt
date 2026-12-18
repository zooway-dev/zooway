package org.zooway.gateway

import org.zooway.common.bootstrap.ReactiveNodeConfiguration
import org.zooway.common.config.configureIoUring
import org.zooway.common.observability.context.AttemptMdcAccessor
import org.zooway.gateway.config.GatewayNodeSettings
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication
import org.springframework.cloud.gateway.config.HttpClientCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import

@ConfigurationPropertiesScan("org.zooway.gateway.config")
@SpringBootApplication
@Import(ReactiveNodeConfiguration::class, GatewayNodeSettings::class)
class GatewayApplication {
    @Bean
    fun singleAttemptHttpClient(): HttpClientCustomizer = HttpClientCustomizer { it.disableRetry(true) }

    init {
        AttemptMdcAccessor.register()
    }
}

fun main(args: Array<String>) {
    configureIoUring()
    runApplication<GatewayApplication>(*args)
}
