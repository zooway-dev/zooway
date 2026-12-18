package org.zooway.gateway.config

import org.springframework.boot.context.properties.ConfigurationProperties
import java.net.URI
import java.time.Duration
import org.springframework.util.unit.DataSize

@ConfigurationProperties("gateway.accounts")
class GatewayAccountSettings(
    val controlUrl: URI,
    val serviceToken: String,
    val snapshotTtl: Duration = Duration.ofSeconds(30),
    val webSessionTtl: Duration = Duration.ofSeconds(30),
    val refreshInterval: Duration? = null,
    val timeout: Duration = Duration.ofSeconds(2),
    val maxSnapshotSize: DataSize = DataSize.ofMegabytes(16),
    val rateCallbackUrl: String = "",
    val trustedProxies: String = "",
    val affinityCacheTtl: Duration = Duration.ofSeconds(5),
) {
    internal val trustedNetworks = trustedProxies.split(',').map(String::trim).filter(String::isNotEmpty)
        .map(org.zooway.common.access.IpNetwork::parse)
}

@ConfigurationProperties("gateway.prepaid-lease")
class GatewayPrepaidLeaseSettings(
    val podId: String,
    val heartbeat: Duration = Duration.ofSeconds(2),
    val heartbeatTimeout: Duration = Duration.ofSeconds(1),
    val idleTimeout: Duration = Duration.ofSeconds(10),
    val acquireTimeout: Duration = Duration.ofSeconds(5),
) {
    init {
        require(podId.isNotBlank() && podId.length <= 128 && podId.none(Char::isISOControl)) {
            "The prepaid lease Pod ID must be a nonblank identifier of at most 128 characters"
        }
        require(heartbeat.isPositive && heartbeatTimeout.isPositive && idleTimeout.isPositive && acquireTimeout.isPositive)
    }
}
