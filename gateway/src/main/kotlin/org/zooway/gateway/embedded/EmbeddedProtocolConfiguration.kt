package org.zooway.gateway.embedded

import org.zooway.protocol.embedded.EmbeddedProtocol
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["gateway.protocol-mode"], havingValue = "embedded")
@Import(EmbeddedProtocol::class)
internal class EmbeddedProtocolConfiguration
