package org.zooway.control.config

import java.math.BigDecimal
import java.time.Duration
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("control.prepaid.lease")
internal data class PrepaidLeaseSettings(
    val teamCap: BigDecimal = BigDecimal("64"),
    val podCap: BigDecimal = BigDecimal.ZERO,
    val initialRequests: Int = 16,
    val minRequests: Int = 4,
    val maxRequests: Int = 1024,
    val ttl: Duration = Duration.ofSeconds(60),
    val grace: Duration = Duration.ofMinutes(10),
) {
    init {
        require(teamCap.signum() > 0 && podCap.signum() >= 0)
        require(minRequests in 1..initialRequests && initialRequests in 1..maxRequests)
        require(ttl.isPositive && ttl <= Duration.ofSeconds(60))
        require(grace >= Duration.ofSeconds(305))
    }
}
