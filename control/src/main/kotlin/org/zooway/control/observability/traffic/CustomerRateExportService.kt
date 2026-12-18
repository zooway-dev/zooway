package org.zooway.control.observability.traffic

import org.zooway.control.customerrate.CustomerRateRepo
import org.zooway.control.observability.elastic.ElasticLogs
import org.zooway.control.observability.external.ExternalObservability
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

@Service
internal class CustomerRateExportService(
    external: ExternalObservability,
    private val history: CustomerRateHistoryQuery,
    private val rates: CustomerRateRepo,
) {
    private val target = external.elastic
    val enabled = target != null
    private val log = LoggerFactory.getLogger(javaClass)

    // Only the export worker reads or changes these values. ES owns the durable, cross-Pod checkpoint.
    private var confirmedThrough = 0L
    private var nextPending = 0L

    fun poll(draining: Boolean) {
        val elastic = target ?: return
        val now = Instant.now()
        val closed = now.epochSecond / 10
        val end = if (draining) closed else closed - closed % WINDOWS_PER_BATCH
        if (!draining && end <= confirmedThrough) return
        try {
            val oldest = history.oldest(now)
            val first = (elastic.customerRateCursor() ?: oldest).coerceIn(oldest,end)
            if (first < end || draining) export(elastic, oldest, first, end, now, draining)
            confirmedThrough = end
        } catch (e: Exception) {
            if (!Thread.currentThread().isInterrupted)
                log.warn("customer_rate_export_retry through={} reason={}", Instant.ofEpochSecond(end*10), e.javaClass.simpleName)
        }
    }

    private fun export(elastic: ElasticLogs, oldest: Long, first: Long, end: Long, now: Instant, draining: Boolean) {
        // A late attempt may complete a previously priced sale. Recheck two waiting windows per ten seconds of cadence.
        val limit = if (draining) 2 else 2 * WINDOWS_PER_BATCH
        val pending = elastic.pendingRateWindows(maxOf(oldest, nextPending), end, limit)
        val changed = (history.exportWindows(oldest, first, end, now) + pending).toSortedSet()
        val batches = changed.groupBy { it / WINDOWS_PER_BATCH }.values
        val last = batches.lastOrNull()
        // During catch-up make the newest minute visible first. Advance the cursor only in chronological order.
        val newest = last?.takeIf { end - first > WINDOWS_PER_BATCH && it.last() / WINDOWS_PER_BATCH == (end - 1) / WINDOWS_PER_BATCH }
        if (newest != null) publish(elastic, newest)
        var checkpoint = first
        for (batch in batches) {
            if (batch !== newest) publish(elastic, batch)
            val next = if (batch === last) end else batch.last() + 1
            if (next > checkpoint) {
                elastic.advanceCustomerRates(next)
                checkpoint = next
            }
        }
        if (checkpoint < end) elastic.advanceCustomerRates(end)
        nextPending = if (pending.size == limit) pending.last() + 1 else oldest
    }

    private fun publish(elastic: ElasticLogs, windows: List<Long>) {
        val versions = history.dirtyVersions(windows.first(), windows.last() + 1)
        elastic.storeCustomerRates(history.points(windows.first(), windows.last() + 1))
        rates.confirmVersions(versions)
    }

    private companion object { const val WINDOWS_PER_BATCH = 6 }
}
