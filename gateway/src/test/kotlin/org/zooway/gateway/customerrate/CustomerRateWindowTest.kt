package org.zooway.gateway.customerrate

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.access.CustomerRates
import org.zooway.common.billing.WalletReservation
import org.zooway.gateway.http.CustomerRateDenied
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class CustomerRateWindowTest {
    val team=UUID.randomUUID()
    val user=UUID.randomUUID()
    val one=AccessSnapshot.Client(UUID.randomUUID(),user,team,false,false,1,null)
    val two=AccessSnapshot.Client(UUID.randomUUID(),user,team,false,false,1,null)
    val other=AccessSnapshot.Client(UUID.randomUUID(),UUID.randomUUID(),team,false,false,1,null)
    val window=CustomerRateWindow()

    @Test fun chatEstimateAppliesPrefixAllowanceOncePerPossibleAttempt() {
        val bounds = List(2) { CustomerRates.Bound(131072, 8192) }
        fun request(bytes: Long?) = WalletReservation.Request(team, "request", "m", "openai-chat",
            listOf("A", "B"), Instant.EPOCH, "gateway", one.keyId(), 64L, bytes)
        assertEquals(478L, estimateChatTpm(request(286), bounds, retry = false))
        assertEquals(956L, estimateChatTpm(request(286), bounds, retry = true))
        for (bytes in listOf(null, -1L, 131072L, Long.MAX_VALUE)) {
            assertEquals(131072L + 64, estimateChatTpm(request(bytes), bounds, retry = false))
        }
    }

    private fun install(bucket: Long) {
        val rules=mapOf(CustomerRates.team(team) to CustomerRates.Limits(2,147),
            CustomerRates.member(team,user) to CustomerRates.Limits(1,147))
        window.install(CustomerRates.Snapshot(bucket,bucket*10000,rules,emptyMap()),System.nanoTime()+10_000_000_000L)
    }

    @Test fun `local rejections distinguish request and token rates without changing client errors`() {
        install(9)
        window.request(one)
        val rpm = assertThrows(CustomerRateDenied::class.java) { window.request(one) }
        val tpm = assertThrows(CustomerRateDenied::class.java) { window.tokens(one,listOf("cost")) { 148 } }
        assertEquals(429, rpm.statusCode.value())
        assertEquals(429, tpm.statusCode.value())
        assertEquals("Customer request rate limit reached", rpm.reason)
        assertEquals("Customer token limit reached", tpm.reason)
        assertEquals("rpm_exhausted", rpm.failureCode)
        assertEquals("tpm_exhausted", tpm.failureCode)
    }

    @Test fun `parallel keys cannot independently spend the same member share and a refusal consumes no team slot`() {
        install(9)
        Executors.newFixedThreadPool(8).use { pool ->
            val codes=pool.invokeAll((1..32).map { n -> Callable {
                try { window.request(if(n%2==0) one else two); 200 }
                catch(rejected: ResponseStatusException) { rejected.statusCode.value() }
            } }).map { it.get() }
            assertEquals(1,codes.count { it==200 })
            assertEquals(31,codes.count { it==429 })
        }
        install(9)
        window.request(other)
        assertEquals(429,assertThrows(ResponseStatusException::class.java) { window.request(other) }.statusCode.value())
    }

    @Test fun `a newly enabled dimension cannot spend an unlimited previous snapshot`() {
        val client=AccessSnapshot.Client(one.keyId(),user,team,false,false,1,null,null,emptySet(),5,false,emptySet(),1,1)
        install(7) // Contains team and member grants, but no Key grant.
        assertEquals(429,assertThrows(ResponseStatusException::class.java) { window.request(client) }.statusCode.value())
        assertEquals(429,assertThrows(ResponseStatusException::class.java) { window.tokens(client,listOf("fresh")) { 1 } }.statusCode.value())
        window.request(other)
    }

    @Test fun `known usage refunds the original bucket once and unknown receipts retain the estimate`() {
        install(7)
        window.tokens(one,listOf("a")) { 144 }
        window.actual(mapOf("a" to -1))
        assertThrows(ResponseStatusException::class.java) { window.tokens(two,listOf("b")) { 144 } }
        repeat(2) { window.actual(mapOf("a" to 3)) }
        window.tokens(two,listOf("b")) { 144 }
        assertThrows(ResponseStatusException::class.java) { window.tokens(one,listOf("c")) { 1 } }
        install(8)
        window.tokens(one,listOf("c")) { 147 }
        window.actual(mapOf("b" to 0))
        assertThrows(ResponseStatusException::class.java) { window.tokens(one,listOf("d")) { 1 } }
    }

    @Test fun `a missing return route blocks only TPM metered voice and consumes no quota`() {
        val rules = mapOf(CustomerRates.team(team) to CustomerRates.Limits(1, 300000))
        window.install(CustomerRates.Snapshot(2, 20000, rules, emptyMap(), false), System.nanoTime()+10_000_000_000L)
        window.request(one)
        assertEquals(503, assertThrows(ResponseStatusException::class.java) { window.realtimeTokens(one, listOf("rt-1")) }.statusCode.value())
        assertEquals(300000L, window.tokens(one, listOf("chat")) { 300000 })
        val unlimited = AccessSnapshot.Client(UUID.randomUUID(), user, UUID.randomUUID(), false, false, 1, null)
        assertEquals(-1L, window.realtimeTokens(unlimited, listOf("rt-free")))
    }

    @Test fun `realtime repeated arm and speculative two round VAD grants are atomic across windows`() {
        install(7)
        window.tokens(one,listOf("rt-first")) { 80 }
        assertThrows(ResponseStatusException::class.java) { window.tokens(one,listOf("rt-first","rt-second")) { 80 } }
        install(8)
        window.tokens(one,listOf("rt-first","rt-second")) { 80 }
        assertEquals(listOf("rt-second"),window.pending())
        assertThrows(ResponseStatusException::class.java) { window.tokens(one,listOf("rt-third")) { 68 } }
    }
}
