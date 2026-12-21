package org.zooway.gateway.providerconcurrency

import org.zooway.common.concurrency.ProviderConcurrency.*
import org.zooway.gateway.config.ProviderConcurrencySettings
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.IntStream
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Mono
import reactor.core.publisher.Sinks

class ProviderConcurrencyAdmissionTest {
    private class Control(var snapshot: () -> Mono<Snapshot>, var onGrant: (Grant) -> Mono<Reply> = { error("Unexpected grant") }) : ProviderConcurrencyControl {
        val refreshes = CopyOnWriteArrayList<Refresh>()
        val grants = CopyOnWriteArrayList<Grant>()
        override fun refresh(request: Refresh): Mono<Snapshot> {
            refreshes.add(request)
            return snapshot()
        }
        override fun grant(request: Grant): Mono<Reply> {
            grants.add(request)
            return onGrant(request)
        }
    }

    private fun view(base: Int, round: Long = 8, version: Long = 10, until: Long = deadline()) = Snapshot(
        round, version, until, mapOf("a" to "shared", "b" to "shared"), mapOf("shared" to Share(base, base, emptyList(), until, 0)),
    )
    private fun share(base: Int, target: Int, leases: List<Lease>) = Share(base, target, leases, Long.MAX_VALUE, 0)
    private fun deadline() = System.currentTimeMillis() + 30_000
    private fun gateway(control: ProviderConcurrencyControl, backoff: Long = 1_000) = ProviderConcurrencyAdmission(control, ProviderConcurrencySettings("pod", Duration.ofMillis(backoff)))

    @Test
    fun `readiness waits for local installation and the recovery tick shares the heartbeat`() {
        val pending = Sinks.one<Snapshot>()
        val control = Control({ pending.asMono() })
        val gateway = gateway(control)
        val tick = gateway.recoverSnapshot() // Spring resubscribes to the same publisher.
        val heartbeat = gateway.refresh().toFuture()
        val recovery = tick.toFuture()
        assertFalse(gateway.snapshotReady)
        assertEquals(1, control.refreshes.size)
        pending.tryEmitValue(view(0)).orThrow()
        heartbeat.get(2, TimeUnit.SECONDS)
        recovery.get(2, TimeUnit.SECONDS)
        assertTrue(gateway.snapshotReady)
        tick.block()
        assertEquals(1, control.refreshes.size)
    }

    @Test
    fun `failed initial heartbeat stays unready and the recovery tick respects backoff`() {
        val control = Control({ Mono.error(TimeoutException()) })
        val gateway = gateway(control, backoff = 30_000)
        gateway.refresh().block()
        control.snapshot = { Mono.just(view(1)) }
        gateway.recoverSnapshot().block()
        assertFalse(gateway.snapshotReady)
        assertSame(ProviderConcurrencyDecision.NoSnapshot, gateway.acquire("a", deadline()).block())
        assertEquals(1, control.refreshes.size)
    }

    @Test
    fun `one flight for competing endpoints and local reuse after exhaustion`() {
        val waiting = Sinks.one<Reply>()
        val control = Control({ Mono.just(view(1)) }, { waiting.asMono() })
        val gateway = gateway(control)
        val first = gateway.acquire("a", deadline()).block() as ProviderConcurrencyDecision.Granted
        val concurrent = (1..30).map { gateway.acquire(if (it % 2 == 0) "a" else "b", deadline()).toFuture() }
        val grant = control.grants.single()
        assertEquals("shared", grant.providerConcurrencyKey())
        assertEquals(control.refreshes.single().podId(), grant.podId())
        val now = System.currentTimeMillis()
        val share = share(1, 6, listOf(Lease(grant.requestId(), 5, now, now + 305_000)))
        waiting.tryEmitValue(Reply("granted", 8, 11, share)).orThrow()
        val decisions = concurrent.map { it.get(2, TimeUnit.SECONDS) }
        val granted = decisions.filterIsInstance<ProviderConcurrencyDecision.Granted>()
        assertEquals(5, granted.size)
        assertEquals(25, decisions.count { it == ProviderConcurrencyDecision.Full })
        control.onGrant = { Mono.just(Reply("exhausted", 8, 12, share)) }
        repeat(10) { assertSame(ProviderConcurrencyDecision.Full, gateway.acquire("a", deadline()).block()) }
        assertEquals(2, control.grants.size)
        first.permit.release()
        first.permit.release()
        val reused = gateway.acquire("b", deadline()).block() as ProviderConcurrencyDecision.Granted
        assertSame(ProviderConcurrencyDecision.Full, gateway.acquire("a", deadline()).block())
        assertEquals(2, control.grants.size)
        reused.permit.release()
        granted.forEach { it.permit.release() }
    }

    @Test
    fun `a newer snapshot permits borrowing returned capacity within the same minute`() {
        val pending = Sinks.one<Reply>()
        val control = Control({ Mono.just(view(0)) }, { pending.asMono() })
        val gateway = gateway(control)
        val first = gateway.acquire("a", deadline()).toFuture()
        // Control already processed the refresh when the older exhausted reply reaches this Pod.
        control.snapshot = { Mono.just(view(0, version = 12)) }
        gateway.refresh().block()
        val empty = share(0, 0, emptyList())
        pending.tryEmitValue(Reply("exhausted", 8, 11, empty)).orThrow()
        assertSame(ProviderConcurrencyDecision.Full, first.get(2, TimeUnit.SECONDS))
        assertFalse(gateway.knownFull("b"))

        control.onGrant = { Mono.just(Reply("exhausted", 8, 13, empty)) }
        repeat(10) { assertSame(ProviderConcurrencyDecision.Full, gateway.acquire("b", deadline()).block()) }
        gateway.refresh().block() // Replaying version 12 cannot trigger another grant.
        assertTrue(gateway.knownFull("b"))
        assertSame(ProviderConcurrencyDecision.Full, gateway.acquire("a", deadline()).block())
        assertEquals(2, control.grants.size)

        control.snapshot = { Mono.just(view(0, version = 14)) }
        control.onGrant = { grant ->
            val lease = Lease(grant.requestId(), 1, System.currentTimeMillis(), deadline())
            Mono.just(Reply("granted", 8, 15, share(0, 1, listOf(lease))))
        }
        gateway.refresh().block()
        assertFalse(gateway.knownFull("a"))
        val granted = gateway.acquire("b", deadline()).block() as ProviderConcurrencyDecision.Granted
        granted.permit.release()
        assertEquals(3, control.grants.size)
    }

    @Test
    fun `release gaps are returned before HTTP without resurrecting a loan from an older snapshot`() {
        val local = LocalProviderConcurrency()
        val loan = Lease("loan", 5, 10_000, 315_000)
        val share = share(20, 25, listOf(loan))
        local.apply(10, share)
        assertEquals(25L, IntStream.range(0, 200).parallel().filter { local.reserve(12_000) }.count())
        assertTrue(local.prepareReturns("pool", 60_000).isEmpty())
        local.apply(11, share)
        local.release()
        local.release()
        val promised = listOf(Return("pool", "loan", 3))
        assertEquals(promised, local.prepareReturns("pool", 120_000))
        assertFalse(local.reserve(122_000))
        local.apply(13, share) // Fresh grant response in flight while the return ACK was lost.
        local.apply(12, share(100, 100, emptyList()))
        assertFalse(local.reserve(122_000))
        assertEquals(promised, local.prepareReturns("pool", 180_000))
        local.apply(14, share(20, 23, listOf(Lease("loan", 3, 10_000, 315_000))))
        assertTrue(local.prepareReturns("pool", 240_000).isEmpty())
        local.release()
        assertTrue(local.reserve(314_999))
        assertFalse(local.reserve(315_000))
        repeat(3) { local.release() }
        assertFalse(local.reserve(315_001)) // 20 still-running attempts, base 20, loan retired.
        local.release()
        assertTrue(local.reserve(315_001))
    }

    @Test
    fun `a locked pool keeps its original base deadline and an older pool revision cannot revive a returned loan`() {
        val local = LocalProviderConcurrency()
        local.apply(10, Share(1, 2, listOf(Lease("loan", 1, 10, 300)), 100, 1))
        assertTrue(local.reserve(99))
        assertTrue(local.reserve(99))
        local.release()
        assertFalse(local.reserve(100))
        assertEquals(0L to 1L, local.shares(101))
        assertTrue(local.prepareReturns("pool", 101).isEmpty())
        local.release()
        assertEquals(listOf(Return("pool", "loan", 0)), local.prepareReturns("pool", 101))
        local.apply(11, Share(1, 1, emptyList(), 100, 2))
        local.apply(12, Share(1, 2, listOf(Lease("loan", 1, 10, 300)), 100, 1))
        assertFalse(local.reserve(101))
    }

    @Test
    fun `lost grant acknowledgment retries its original key and busy requests stay local`() {
        val control = Control({ Mono.just(view(0)) }, { Mono.error(IllegalStateException("lost reply")) })
        val gateway = gateway(control, 250)
        assertSame(ProviderConcurrencyDecision.Full, gateway.acquire("a", deadline()).block())
        assertSame(ProviderConcurrencyDecision.Full, gateway.acquire("b", deadline()).block())
        assertEquals(1, control.grants.size)
        control.snapshot = { Mono.just(view(0, round = 9, version = 11)) }
        gateway.refresh().block()
        control.onGrant = { grant ->
            val now = System.currentTimeMillis()
            val share = share(0, 1, listOf(Lease(grant.requestId(), 1, now, now + 305_000)))
            Mono.just(Reply("granted", 9, 12, share))
        }
        val decision = Mono.delay(Duration.ofMillis(300)).flatMap { gateway.acquire("a", deadline()) }.block() as ProviderConcurrencyDecision.Granted
        val first = control.grants.first()
        assertEquals(8L, first.round())
        assertEquals(listOf(first, first), control.grants)
        decision.permit.release()
    }

    @Test
    fun `only a definitive stale reply permits a new grant ID for the current round`() {
        val control = Control({ Mono.just(view(0)) }, { Mono.error(IllegalStateException("lost reply")) })
        val gateway = gateway(control, 25)
        assertSame(ProviderConcurrencyDecision.Full, gateway.acquire("a", deadline()).block())
        val original = control.grants.single()
        control.snapshot = { Mono.just(view(0, round = 9, version = 11)) }
        gateway.refresh().block()
        control.onGrant = { request ->
            if (request == original) Mono.just(Reply("stale", 9, 12, null)) else {
                val lease = Lease(request.requestId(), 1, System.currentTimeMillis(), deadline())
                Mono.just(Reply("granted", 9, 13, share(0, 1, listOf(lease))))
            }
        }
        val decision = Mono.delay(Duration.ofMillis(40)).flatMap { gateway.acquire("b", deadline()) }.block()
        (decision as ProviderConcurrencyDecision.Granted).permit.release()
        assertEquals(listOf(8L, 8L, 9L), control.grants.map { it.round() })
        assertEquals(original, control.grants[1])
        assertNotEquals(original.requestId(), control.grants.last().requestId())
    }

    @Test
    fun `managed starts closed and only a valid unbound endpoint is unlimited`() {
        val control = Control({ Mono.error(IllegalStateException("offline")) })
        val offline = gateway(control)
        assertSame(ProviderConcurrencyDecision.NoSnapshot, offline.acquire("no-binding", deadline()).block())
        assertSame(ProviderConcurrencyDecision.NoSnapshot, offline.acquire("no-binding", deadline()).block())
        assertEquals(1, control.refreshes.size)
        val good = gateway(Control({ Mono.just(view(0)) }))
        assertSame(ProviderConcurrencyDecision.Unlimited, good.acquire("no-binding", deadline()).block())
        val expired = assertThrows(ResponseStatusException::class.java) { good.acquire("no-binding", System.currentTimeMillis()).block() }
        assertEquals(504, expired.statusCode.value())
    }

    @Test
    fun `a short waiter times out without cancelling the grant another request needs`() {
        val waiting = Sinks.one<Reply>()
        val control = Control({ Mono.just(view(0)) }, { waiting.asMono() })
        val gateway = gateway(control)
        gateway.refresh().block()
        val short = gateway.acquire("a", System.currentTimeMillis() + 150).toFuture()
        val longer = gateway.acquire("b", deadline()).toFuture()
        val failure = assertThrows(ExecutionException::class.java) { short.get(3, TimeUnit.SECONDS) }
        assertEquals(504, (failure.cause as ResponseStatusException).statusCode.value())
        val grant = control.grants.single()
        val now = System.currentTimeMillis()
        val share = share(0, 1, listOf(Lease(grant.requestId(), 1, now, now + 305_000)))
        waiting.tryEmitValue(Reply("granted", 8, 11, share)).orThrow()
        (longer.get(2, TimeUnit.SECONDS) as ProviderConcurrencyDecision.Granted).permit.release()
        assertEquals(1, control.grants.size)
    }

    @Test
    fun `the first request in a new round can borrow after refreshing a stale grant`() {
        val control = Control({ Mono.just(view(0)) })
        val gateway = gateway(control)
        gateway.refresh().block()
        control.snapshot = { Mono.just(view(0, round = 9, version = 12)) }
        control.onGrant = { grant ->
            if (grant.round() == 8L) Mono.just(Reply("stale", 9, 11, null)) else {
                val now = System.currentTimeMillis()
                val share = share(0, 1, listOf(Lease(grant.requestId(), 1, now, now + 305_000)))
                Mono.just(Reply("granted", 9, 13, share))
            }
        }
        (gateway.acquire("b", deadline()).block() as ProviderConcurrencyDecision.Granted).permit.release()
        assertEquals(listOf(8L, 9L), control.grants.map { it.round() })
        assertEquals(2, control.refreshes.size)
    }

    @Test
    fun `deadline recovers an unreported attempt and late execution reports cannot release twice`() {
        val local = LocalProviderConcurrency()
        local.apply(1, share(1, 1, emptyList()))
        assertTrue(local.reserve(System.currentTimeMillis()))
        val recovered = CountDownLatch(1)
        val releases = AtomicInteger()
        val permit = ProviderConcurrencyPermit(System.currentTimeMillis() + 50) {
            local.release()
            releases.incrementAndGet()
            recovered.countDown()
        }
        assertTrue(recovered.await(3, TimeUnit.SECONDS))
        assertTrue(local.reserve(System.currentTimeMillis()))
        permit.release()
        permit.release()
        assertFalse(local.reserve(System.currentTimeMillis()))
        assertEquals(1, releases.get())
    }
}
