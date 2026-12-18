package org.zooway.gateway.billing

import org.zooway.common.billing.PrepaidLease
import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.gateway.observability.GatewayAttempts
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal class LocalPrepaidLeaseTest {
    private val monday = Instant.parse("2026-12-07T00:00:00Z")
    private val serverTime = monday.minusSeconds(30)
    private val unit = BigDecimal("0.00000825600000000000001")
    private val tail = BigDecimal("0.00000000000000000000009")
    private val budget = unit.multiply(BigDecimal.valueOf(17)) + tail
    private val grant = PrepaidLease.Grant("leased",GatewayRequestId.createUuid(serverTime),"CNY",budget,unit,512,monday,serverTime)
    private val key = PrepaidQuoteKey(UUID.randomUUID(),"fast","openai-chat",listOf("a","b"),512)

    @Test fun chatLeaseKeySeparatesLongerAndExternalInputs() {
        fun quote(bytes: Long?) = PrepaidQuoteKey(WalletReservation.Request(key.team, "request", key.model,
            key.api, key.candidates.reversed(), serverTime, "gateway", null, key.maxOutput, bytes))
        assertEquals(key, quote(null))
        assertEquals(quote(286), quote(286))
        assertEquals(3, setOf(quote(286), quote(287), quote(null)).size)
    }

    @Test fun `parallel spends cannot exceed their block and the exact decimal tail returns once`() {
        val lease = LocalPrepaidLease(key,grant,"holder",1000,2000)
        val callers = (1..256).map { GatewayAttempts(serverTime) }
        Executors.newFixedThreadPool(8).use { pool ->
            val jobs = callers.map { attempt -> Callable { lease.spend(attempt,3000) } }
            assertEquals(17,pool.invokeAll(jobs).count { it.get() != null })
        }
        val receipts = callers.mapNotNull(GatewayAttempts::finishLease)
        assertEquals(17,receipts.size)
        assertEquals(budget - tail,receipts.sumOf { it.amount })
        assertNull(lease.unused())
        lease.close()
        val firstReturn = lease.unused()
        assertEquals(PrepaidLease.Returned(grant.leaseId(),tail),firstReturn)
        assertNull(lease.spend(GatewayAttempts(serverTime),3000))
        assertEquals(firstReturn,lease.unused())
    }

    @Test fun `cancellation before attaching a receipt restores the exact slot`() {
        val lease = LocalPrepaidLease(key,grant,"holder",1000,2000)
        val cancelled = GatewayAttempts(serverTime)
        assertNull(cancelled.finishLease())
        assertThrows(CancellationException::class.java) { lease.spend(cancelled,3000) }
        lease.close()
        assertEquals(0,budget.compareTo(lease.unused()!!.unused()))
    }

    @Test fun `loss of a grant reply never extends authority past Monday or the server deadline`() {
        val rtt = Duration.ofSeconds(5).toNanos()
        val lease = LocalPrepaidLease(key,grant,"holder",0,rtt)
        val request = GatewayAttempts(serverTime.plusSeconds(20))
        assertNotNull(lease.spend(request,rtt + 100))
        assertEquals(serverTime.plusNanos(100),request.finishLease()!!.usedAt)
        assertNull(lease.spend(GatewayAttempts(monday),rtt + 100))
        assertNull(lease.spend(GatewayAttempts(serverTime),Duration.ofSeconds(30).toNanos()))
    }
}
