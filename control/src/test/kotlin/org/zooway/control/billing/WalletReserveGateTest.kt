package org.zooway.control.billing

import org.zooway.common.billing.WalletReservation
import org.zooway.control.billing.wallet.WalletReserveGate
import org.zooway.control.http.ControlProblem
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class WalletReserveGateTest {
    @Test fun `busy reserve never enters PG and an aborted transaction returns its permit`() {
        val gate = WalletReserveGate(1, 0, Duration.ofMillis(200))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = CompletableFuture.runAsync {
            assertThrows(IllegalStateException::class.java) {
                gate.run {
                    entered.countDown()
                    check(release.await(4, TimeUnit.SECONDS))
                    throw IllegalStateException("transaction aborted")
                }
            }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val busy = assertThrows(ControlProblem::class.java) { gate.run { error("unexpected database access") } }
            assertEquals(503, busy.statusCode.value())
            assertEquals(WalletReservation.BUSY, busy.body.properties?.get("code"))
            assertEquals(1L, gate.refusalCount(WalletReserveGate.Refusal.callers_full))
        } finally { release.countDown() }
        first.get(2, TimeUnit.SECONDS)
        assertEquals("reserved", gate.run { "reserved" })
    }

    @Test fun `waiting for a borrower and failing to open its transaction have separate counters`() {
        val gate = WalletReserveGate(1, 1, Duration.ofMillis(40))
        gate.run {
            CompletableFuture.runAsync {
                assertThrows(ControlProblem::class.java) { gate.run { error("no PG permit") } }
            }.get(2, TimeUnit.SECONDS)
        }
        assertThrows(ControlProblem::class.java) {
            gate.run { throw org.springframework.transaction.CannotCreateTransactionException("test unavailable pool") }
        }
        assertEquals(1L, gate.refusalCount(WalletReserveGate.Refusal.borrower_timeout))
        assertEquals(1L, gate.refusalCount(WalletReserveGate.Refusal.tx_create_failed))
        assertEquals(0L, gate.refusalCount(WalletReserveGate.Refusal.pg_lock_timeout))
        assertTrue(gate.metrics().getValue("wallet_admission_borrower_timeout_elapsed_microseconds_total") >= 35_000)
    }

    @Test fun `a short burst waits for the single borrower and the next excess caller receives busy`() {
        val gate = WalletReserveGate(1, 1, Duration.ofSeconds(3))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = CompletableFuture.runAsync {
            gate.run { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        }
        val second = CompletableFuture<Boolean>()
        val waiting = Thread.ofPlatform().unstarted {
            try { second.complete(gate.run { gate.onAdmissionThread }) }
            catch (e: Exception) { second.completeExceptionally(e) }
        }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            waiting.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (waiting.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals(Thread.State.TIMED_WAITING, waiting.state)
            val full = assertThrows(ControlProblem::class.java) { gate.run { error("third caller must not reach PG") } }
            assertEquals(WalletReservation.BUSY, full.body.properties?.get("code"))
        } finally { release.countDown() }
        first.get(2, TimeUnit.SECONDS)
        assertTrue(second.get(2, TimeUnit.SECONDS))
        assertFalse(gate.onAdmissionThread)
    }
}
