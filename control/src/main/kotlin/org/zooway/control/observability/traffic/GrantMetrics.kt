package org.zooway.control.observability.traffic

import org.zooway.common.metrics.BusinessMetrics
import org.zooway.control.billing.lease.PrepaidLeaseService
import org.zooway.control.billing.wallet.WalletReserveGate
import jakarta.annotation.PreDestroy
import java.util.concurrent.atomic.LongAdder
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException

@Component
internal class GrantMetrics(wallet: WalletReserveGate, leases: PrepaidLeaseService,
                            mq: org.zooway.common.billing.mq.BillingMqStatusSource? = null) {
    private val registration = BusinessMetrics.register(BusinessMetrics.Module.CONTROL) {
        counters.mapValues { it.value.sum() } + wallet.metrics() + leases.metrics() + mq?.status()?.metrics().orEmpty()
    }
    @PreDestroy fun stop() = registration.close()

    companion object {
        private val counters = listOf("provider","customer").flatMap { resource ->
            listOf("granted","exhausted","stale","busy","error").map { result -> "${resource}_grants_${result}_total" }
        }.associateWith { LongAdder() }

        fun <T> measure(resource: String, status: (T) -> String, grant: () -> T): T {
            var outcome = "error"
            try {
                val reply = grant()
                outcome = status(reply)
                return reply
            } catch (failure: ResponseStatusException) {
                if (failure.statusCode == HttpStatus.SERVICE_UNAVAILABLE) outcome = "busy"
                throw failure
            } finally {
                (counters["${resource}_grants_${outcome}_total"] ?: counters.getValue("${resource}_grants_error_total")).increment()
            }
        }
    }
}
