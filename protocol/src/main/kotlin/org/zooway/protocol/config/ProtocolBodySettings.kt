package org.zooway.protocol.config

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.util.unit.DataSize

@ConfigurationProperties("protocol")
class ProtocolBodySettings(
    val maxNonStreamResponseSize: DataSize,
    val maxDelegationRequestSize: DataSize,
)
