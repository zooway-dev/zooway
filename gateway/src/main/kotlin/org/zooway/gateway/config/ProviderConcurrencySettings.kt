package org.zooway.gateway.config

import java.time.Duration
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("gateway.provider-concurrency")
class ProviderConcurrencySettings(
    val podName: String,
    val busyBackoff: Duration,
    val timeout: Duration = Duration.ofSeconds(1),
)

@ConfigurationProperties("gateway.customer-concurrency")
class CustomerConcurrencySettings(
    val podName: String,
)
