package org.zooway.protocol

import org.zooway.common.bootstrap.ReactiveNodeConfiguration
import org.zooway.common.config.configureIoUring
import org.zooway.common.observability.context.AttemptMdcAccessor
import org.zooway.protocol.catalog.ProviderProperties
import org.zooway.protocol.config.ProtocolBodySettings
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Import

@SpringBootApplication
@Import(ReactiveNodeConfiguration::class)
@EnableConfigurationProperties(ProviderProperties::class, ProtocolBodySettings::class)
class ProtocolApplication {
    init {
        AttemptMdcAccessor.register()
    }
}

fun main(args: Array<String>) {
    configureIoUring()
    runApplication<ProtocolApplication>(*args)
}
