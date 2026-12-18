package org.zooway.control.providerconcurrency

import org.zooway.common.concurrency.ProviderConcurrency.*
import org.zooway.control.http.badInput
import org.zooway.control.observability.traffic.GrantMetrics
import java.util.UUID
import org.springframework.stereotype.Service

@Service
internal class ProviderConcurrencyService(
    private val manager: ProviderConcurrencyManager,
    private val grants: ProviderGrantManager,
) {
    private fun validPod(pod: String?) {
        if (pod.isNullOrBlank() || pod.length > 256 || pod.any(Char::isISOControl)) badInput("Invalid Gateway process ID")
    }

    private fun requestId(value: String?): UUID {
        if (value?.length != 36) badInput("Invalid grant request ID")
        return try { UUID.fromString(value) } catch (_: IllegalArgumentException) { badInput("Invalid grant request ID") }
    }

    fun refresh(body: Refresh): Snapshot {
        validPod(body.podId())
        val counts = body.inFlight()
        if (counts != null && counts.any { (key,n) -> key.length !in 1..256 || n < 0 }) badInput("Invalid provider usage")
        val returns = body.returns().orEmpty().groupBy({ it.providerConcurrencyKey() ?: badInput("Missing provider concurrency key") }, {
            if (it.remaining() < 0) badInput("Invalid remaining provider concurrency")
            requestId(it.requestId()) to it.remaining()
        })
        return manager.refresh(body, returns)
    }

    fun grant(body: Grant): Reply {
        validPod(body.podId())
        if (body.providerConcurrencyKey().isNullOrBlank()) badInput("Missing provider concurrency key")
        val id = requestId(body.requestId())
        return GrantMetrics.measure("provider", Reply::status) {
            grants.grant(body, id)
        }
    }
}
