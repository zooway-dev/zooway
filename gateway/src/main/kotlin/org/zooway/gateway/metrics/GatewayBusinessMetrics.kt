package org.zooway.gateway.metrics

import org.zooway.common.metrics.BusinessMetrics
import org.zooway.common.metrics.NodeMetrics
import org.zooway.gateway.customerconcurrency.CustomerConcurrencyAdmission
import org.zooway.gateway.providerconcurrency.ProviderConcurrencyAdmission
import org.zooway.gateway.routing.ChannelAdmission
import org.zooway.gateway.routing.GatewayConcurrency
import jakarta.annotation.PreDestroy
import org.springframework.stereotype.Component

@Component
internal class GatewayBusinessMetrics(provider: ProviderConcurrencyAdmission, customer: CustomerConcurrencyAdmission,
                                     channels: ChannelAdmission, concurrency: GatewayConcurrency,
                                     access: org.zooway.gateway.access.ManagedAccess) {
    private val registration = BusinessMetrics.register(BusinessMetrics.Module.GATEWAY) {
        val now = System.currentTimeMillis()
        provider.metrics(now) + customer.metrics(now) + channels.metrics(now) + concurrency.skipCounts() + access.snapshotMetrics() +
            ("active_sse" to NodeMetrics.sseStreams())
    }

    @PreDestroy fun stop() = registration.close()
}
