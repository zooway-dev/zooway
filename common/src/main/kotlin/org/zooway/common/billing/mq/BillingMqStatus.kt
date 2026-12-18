package org.zooway.common.billing.mq

import java.time.Instant

/** Aggregate channel health shared by the authenticated admission probe, operators and metrics. */
data class BillingMqStatus(val state: String, val pendingCount: Long, val dailyPendingCount: Long, val dailyMaxPending: Long,
                           val oldestPendingAt: Instant?, val degradedSeconds: Long, val acceptingOutbox: Boolean) {
    fun metrics(): Map<String, Long> =
        mapOf("mq_pending" to pendingCount, "mq_daily_pending" to dailyPendingCount, "mq_daily_max_pending" to dailyMaxPending,
            "mq_oldest_pending_timestamp_seconds" to (oldestPendingAt?.epochSecond ?: 0L), "mq_degraded_seconds" to degradedSeconds) +
            listOf("healthy", "recovering", "degraded_outbox", "unavailable").associate { "mq_$it" to if (it == state) 1L else 0L }
}

fun interface BillingMqStatusSource {
    fun status(): BillingMqStatus
}
