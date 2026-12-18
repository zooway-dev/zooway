package org.zooway.control.customerconcurrency

import org.zooway.common.concurrency.CustomerConcurrency.*
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.badInput
import org.zooway.control.observability.traffic.GrantMetrics
import java.time.Instant
import org.springframework.stereotype.Service

@Service
internal class CustomerConcurrencyService(private val manager: CustomerConcurrencyManager) {
    fun acquire(acquire: Acquire): Reply {
        validatePod(acquire.podId())
        if (acquire.operationId() == null || acquire.deadlineMs() <= 0) badInput("Missing operation ID or deadline")
        val needs = acquire.rules()
        if (needs == null || needs.size !in 1..4 || needs.any { it?.ruleId() == null || it.revision() <= 0 })
            badInput("Expected one to four customer limits with revisions")
        val revisions = needs.associate { it.ruleId() to it.revision() }
        if (revisions.size != needs.size) badInput("Repeated customer limit")
        // Nightly maintenance already prepares tomorrow and the following day. An unusually long
        // configured Gateway deadline can need a later partition; create it outside the allocation transaction.
        if (acquire.deadlineMs() != Long.MAX_VALUE && acquire.deadlineMs() > System.currentTimeMillis() + 86_400_000L) {
            val expiryDay = Instant.ofEpochMilli(acquire.deadlineMs()).atZone(DeploymentTime.zone).toLocalDate()
            manager.prepareExpiry(expiryDay)
        }
        return GrantMetrics.measure("customer", Reply::status) { manager.acquire(acquire, revisions) }
    }

    fun release(release: Release) {
        validatePod(release.podId())
        val leases = release.leases()
        if (leases == null || leases.any { it?.leaseId() == null || it.remaining() < 0 }) badInput("Invalid lease return")
        manager.release(release)
    }

    fun report(sample: UsageSample) {
        validatePod(sample.podId())
        val counts = sample.leases()
        if (counts == null || counts.size !in 1..256 || counts.any { it?.leaseId() == null || it.inFlight() < 0 }) {
            badInput("Expected up to 256 nonnegative customer lease counts")
        }
        manager.report(sample)
    }

    private fun validatePod(pod: String?) {
        if (pod.isNullOrBlank() || pod.length > 256 || pod.any(Char::isISOControl)) badInput("Invalid Pod identity")
    }
}
