package org.zooway.gateway.config

import java.net.URI
import java.time.Duration
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.util.unit.DataSize

@ConfigurationProperties("gateway")
class GatewaySettings(
    val protocolMode: String,
    val protocolBaseUrl: URI,
    val requestTimeout: Duration,
    val chatModel: String = "",
    val providerEnabled: Map<String, Boolean> = emptyMap(),
    val diagnosticMetadataTimeout: Duration = Duration.ofSeconds(5),
    val sseGroupDiagnostics: Boolean = false,
    val bailianEnabled: Boolean = true,
) {
    init { require(diagnosticMetadataTimeout.isPositive) { "gateway.diagnostic-metadata-timeout must be positive" } }
}

@ConfigurationProperties("gateway.media")
class GatewayMediaSettings(
    val maxJsonBytes: Int = 67108864,
    val batchPollInterval: Duration = Duration.ofSeconds(10),
)

@ConfigurationProperties("gateway.routing")
class GatewayRoutingSettings(
    val metricInterval: Duration = Duration.ofSeconds(10),
)

@ConfigurationProperties("gateway.tasks")
class GatewayTaskSettings(
    val recoveryInterval: Duration,
)

class GatewayNodeSettings(
    @param:Value("\${zooway.instance-id}") val instanceId: String,
    @param:Value("\${spring.http.codecs.max-in-memory-size}") val requestBodyLimit: DataSize,
)
