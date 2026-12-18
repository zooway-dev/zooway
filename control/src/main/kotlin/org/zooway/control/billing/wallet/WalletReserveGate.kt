package org.zooway.control.billing.wallet

import org.zooway.common.billing.WalletReservation
import org.zooway.control.http.ControlProblem
import java.sql.SQLException
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.support.TransactionSynchronizationManager

/** Bounds both JDBC borrowers and the servlet threads that can wait for a borrower. */
internal class WalletReserveGate(limit: Int, maxWaiters: Int, timeout: Duration) {
    internal enum class Refusal { callers_full, borrower_timeout, tx_create_failed, pg_lock_timeout, interrupted }
    private val log = LoggerFactory.getLogger(javaClass)
    private class Counter {
        val count = AtomicLong()
        val micros = AtomicLong()
        val nextLog = AtomicLong(System.nanoTime())
    }
    private val refusals = Refusal.entries.associateWith { Counter() }
    private val callers = Semaphore(Math.addExact(limit, maxWaiters.also { require(it >= 0) }))
    private val borrowers = Semaphore(limit.also { require(it > 0) }, true)
    private val waitNanos = timeout.toNanos().also { require(it > 0) }
    private val executing = ThreadLocal<Boolean>()
    val onAdmissionThread: Boolean get() = executing.get() == true

    // Two simultaneous servlet requests must never claim the last PG permit. Only an admitted
    // servlet thread waits, before it starts its transaction, and relinquishes its slot on timeout.
    fun <T> run(action: () -> T): T {
        check(!onAdmissionThread && !TransactionSynchronizationManager.isActualTransactionActive()) {
            "Wallet admission must enter its dedicated pool before starting a transaction"
        }
        val start = System.nanoTime()
        if (!callers.tryAcquire()) busy(Refusal.callers_full, start)
        try {
            if (!borrowers.tryAcquire(waitNanos, TimeUnit.NANOSECONDS)) busy(Refusal.borrower_timeout, start)
            executing.set(true)
            try {
                return action()
            } finally {
                executing.remove()
                borrowers.release()
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            busy(Refusal.interrupted, start, interrupted)
        } catch (failure: RuntimeException) {
            if (failure is CannotCreateTransactionException) busy(Refusal.tx_create_failed, start, failure)
            if (generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().any { it.sqlState == "55P03" })
                busy(Refusal.pg_lock_timeout, start, failure)
            throw failure
        } finally { callers.release() }
    }

    fun refusalCount(reason: Refusal): Long = refusals.getValue(reason).count.get()
    fun metrics(): Map<String, Long> = buildMap {
        for ((reason, counter) in refusals) {
            put("wallet_admission_${reason}_total", counter.count.get())
            put("wallet_admission_${reason}_elapsed_microseconds_total", counter.micros.get())
        }
    }

    private fun busy(reason: Refusal, start: Long, cause: Throwable? = null): Nothing {
        val now = System.nanoTime()
        val counter = refusals.getValue(reason)
        val total = counter.count.incrementAndGet()
        val elapsed = TimeUnit.NANOSECONDS.toMicros(now - start)
        counter.micros.addAndGet(elapsed)
        val next = counter.nextLog.get()
        if (now - next >= 0 && counter.nextLog.compareAndSet(next, now + TimeUnit.SECONDS.toNanos(1)))
            log.warn("wallet_admission_busy reason={} elapsedMicros={} total={}", reason, elapsed, total)
        throw ControlProblem(HttpStatus.SERVICE_UNAVAILABLE, WalletReservation.BUSY, "wallet",
            "Wallet admission is busy. Retry this request later.", cause)
    }
}
