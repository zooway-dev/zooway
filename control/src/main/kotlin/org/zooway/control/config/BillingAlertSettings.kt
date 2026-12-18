package org.zooway.control.config

import java.time.Duration
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("control.billing")
class BillingAlertSettings(
    val holdAlertAfter: Duration,
    val reportStallAfter: Duration,
)

@ConfigurationProperties("control.billing.dashboard")
class BillingDashboardSettings(val usdRates: String = "")

@ConfigurationProperties("control.alerts")
class AlertDispatchSettings(
    val interval: Duration = Duration.ofMinutes(1),
    val deliveryInterval: Duration = Duration.ofSeconds(5),
)
