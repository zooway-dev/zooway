package org.zooway.gateway.billing

import org.zooway.common.billing.PrepaidLease
import org.zooway.common.billing.WalletReservation
import org.zooway.gateway.observability.GatewayAttempts
import org.zooway.gateway.observability.GatewayLeaseSpend
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.TemporalAdjusters
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A block has a fixed unit price. A longer or provider-expanded input needs its own quote. */
internal data class PrepaidQuoteKey(val team: UUID, val model: String, val api: String, val candidates: List<String>,
                                    val maxOutput: Long?, val bodyBytes: Long? = null) {
    constructor(r: WalletReservation.Request) : this(r.teamId(), r.publicModel(), r.api(), r.endpointIds().sorted(),
        r.requestedMaxOutputTokens(), r.bodyBytes())
}

internal fun billingWeekStart(time: Instant): Instant = time.atZone(ZoneOffset.UTC).toLocalDate()
    .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(ZoneOffset.UTC).toInstant()

/** All spends in this block have the same quoted amount. Count permits without rounding money to cents. */
internal class LocalPrepaidLease(val key: PrepaidQuoteKey, grant: PrepaidLease.Grant, private val holder: String,
                                private val sentNanos: Long, private val receivedNanos: Long) {
    val id = requireNotNull(grant.leaseId())
    private val amount = requireNotNull(grant.amount())
    private val price = requireNotNull(grant.perRequest())
    private val serverTime = requireNotNull(grant.serverTime())
    private val validFor = Duration.between(serverTime,grant.validUntil()).toNanos()
    private val week = billingWeekStart(grant.validUntil().minusNanos(1))
    private val nextWeek = week.plus(Duration.ofDays(7))
    private val capacity: Long
    private val renewAfter: Long
    private val used = AtomicLong()
    private val assigning = AtomicInteger()
    // One spender starts a renewal. An error reopens it after the quiet interval, while this block can still pay.
    private val nextPrefetch = AtomicLong(sentNanos)
    @Volatile var sealed = false
        private set
    @Volatile var lastUseNanos = System.nanoTime()
        private set
    private val reservation = WalletReservation.Grant(true,grant.currency(),price,grant.maxOutputTokens())

    init {
        require(price.signum() > 0 && amount >= price && grant.maxOutputTokens() > 0)
        capacity = amount.divideToIntegralValue(price).min(BigDecimal.valueOf(Long.MAX_VALUE)).toLong()
        renewAfter = BigDecimal.valueOf(capacity).multiply(BigDecimal("0.70")).setScale(0,RoundingMode.CEILING).longValueExact()
    }

    fun close() { sealed = true }
    fun low() = used.get() >= renewAfter
    fun exhausted() = used.get() >= capacity
    fun beginPrefetch(now: Long): Boolean {
        val after = nextPrefetch.get()
        return low() && !sealed && !expired(now) && used.get() < capacity && after != Long.MAX_VALUE &&
            now - after >= 0 && nextPrefetch.compareAndSet(after, Long.MAX_VALUE)
    }

    fun deferPrefetch(quiet: Duration) { nextPrefetch.set(System.nanoTime() + quiet.toNanos()) }
    fun containsRequest(startedAt: Instant) = startedAt >= week && startedAt < nextWeek
    fun precedesRequestWeek(startedAt: Instant) = startedAt >= nextWeek
    // Control sampled its clock between send and receive. Count the whole RTT against the spend deadline.
    fun expired(now: Long) = now - sentNanos >= validFor

    fun spend(attempts: GatewayAttempts, now: Long): WalletReservation.Grant? {
        if (sealed) return null
        // Claim and receipt attachment are two different atomics. Recall may seal concurrently.
        // Its return becomes observable only after all entrants either attached their receipt or rolled back.
        assigning.incrementAndGet()
        try {
            if (sealed || expired(now) || !containsRequest(attempts.startedAt)) return null
            if (used.getAndUpdate { n -> if (n < capacity) n + 1 else n } >= capacity) return null
            val usedAt = serverTime.plusNanos(now - receivedNanos)
            if (!attempts.attachLease(GatewayLeaseSpend(id,price,usedAt,holder))) {
                used.decrementAndGet()
                throw CancellationException("Model request already finished before prepaid lease admission")
            }
            lastUseNanos = System.nanoTime()
            return reservation
        } finally {
            assigning.decrementAndGet()
        }
    }

    fun unused(): PrepaidLease.Returned? {
        if (!sealed || assigning.get() != 0) return null
        return PrepaidLease.Returned(id, amount - price * BigDecimal.valueOf(used.get()))
    }
}
