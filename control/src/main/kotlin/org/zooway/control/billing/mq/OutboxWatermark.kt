package org.zooway.control.billing.mq

import org.zooway.common.billing.mq.BillingMqStatus
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.util.concurrent.atomic.AtomicReference

internal class OutboxWatermark(private val maximum: Long, val freshFor: Duration) {
    data class Sample(val day: LocalDate, val count: Long, val daily: Long, val oldest: Instant?,
                      val writable: Boolean, val validUntil: Long)
    private val sample = AtomicReference(Sample(LocalDate.MIN,-1,-1,null,false,0))
    init { require(maximum > 0) }

    fun hasPending() = sample.get().count > 0L

    fun failed() { sample.updateAndGet { it.copy(writable=false) } }

    fun refresh(measured: Sample) {
        // A fresh cross-replica snapshot reconciles increments racing the query. This is an admission watermark.
        sample.set(measured)
    }

    fun changed(day: LocalDate, delta: Long) {
        sample.updateAndGet { s ->
            if (s.count < 0) return@updateAndGet s
            val n = maxOf(0L,s.count+delta)
            s.copy(count=n, daily=if (day==s.day) maxOf(0L,s.daily+delta) else s.daily,
                oldest=if (n==0L) null else s.oldest ?: Instant.now())
        }
    }

    fun status(kafkaUp: Boolean, downSince: Instant?, now: Instant = Instant.now()): BillingMqStatus {
        val s = sample.get()
        val accepting = s.writable && System.nanoTime()-s.validUntil < 0 &&
            (s.day != now.atZone(UTC).toLocalDate() || s.daily < maximum)
        val state = when {
            kafkaUp && s.count == 0L -> "healthy"
            kafkaUp -> "recovering"
            accepting -> "degraded_outbox"
            else -> "unavailable"
        }
        fun age(start: Instant?) = start?.let { maxOf(0L,Duration.between(it,now).seconds) } ?: 0L
        return BillingMqStatus(state,s.count,s.daily,maximum,s.oldest,maxOf(age(downSince),age(s.oldest)),accepting)
    }
}
