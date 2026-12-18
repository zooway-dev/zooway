package org.zooway.common.observability.reporting

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectWriter

class BillingSpoolFull : ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Billing evidence unavailable: local billing writer is busy")

/** Count both promised receipts and queued writes, including the write currently inside the filesystem. */
internal class LocalBillingSpool(private val capacity: Int, stallMillis: Long,
                                 private val closeFiles: (drained: Boolean) -> Unit = {},
                                 private val append: (Int, String) -> Unit) {
    private val stallNanos = TimeUnit.MILLISECONDS.toNanos(stallMillis)
    private val occupied = AtomicInteger()
    private val work = ConcurrentLinkedQueue<Runnable>()
    @Volatile private var writingSince = 0L
    private val stopped = CompletableFuture<Boolean>()
    private val worker: Thread

    init {
        require(capacity in 3..65536) { "ZOOWAY_BILLING_SPOOL_CAPACITY must be 3..65536" }
        require(stallMillis > 0) { "ZOOWAY_BILLING_SPOOL_STALL_MS must be positive" }
        worker = Thread.ofPlatform().daemon().name("billing-spool-writer").start(::run)
    }

    fun acquire(count: Int) {
        require(count > 0)
        val started = writingSince
        if (started != 0L && System.nanoTime() - started >= stallNanos) throw BillingSpoolFull()
        var used = occupied.get()
        while (used <= capacity - count) {
            val previous = occupied.compareAndExchange(used, used + count)
            if (previous == used) return
            used = previous
        }
        throw BillingSpoolFull()
    }

    fun release(count: Int) {
        if (count > 0 && occupied.addAndGet(-count) == CLOSING) LockSupport.unpark(worker)
    }

    fun enqueue(task: Runnable) {
        work.add(task)
        LockSupport.unpark(worker)
    }

    fun write(route: Int, json: String) {
        writingSince = System.nanoTime()
        var reported = false
        while (!stopped.isDone) {
            try {
                append(route, json)
                writingSince = 0L
                return
            } catch (failure: Exception) {
                if (stopped.isDone) break
                if (!reported) log.error("billing_spool_append_retry reason={}", failure.javaClass.simpleName)
                reported = true
                // Keep the immutable line and its credit. Only the disk writer sleeps.
                Thread.sleep(100)
            }
        }
        throw InterruptedException("Billing spool shutdown deadline reached")
    }

    private fun run() {
        try {
            drain()
            val drained = !stopped.isDone
            if (!drained) Thread.interrupted()
            // Close, rename and directory lock release can all wait for the filesystem. Only this daemon
            // touches them, including when a blocked append finally returns after the shutdown deadline.
            closeFiles(drained)
            stopped.complete(drained)
        } catch (failure: Exception) {
            log.error("billing_spool_close_failed reason={}", failure.javaClass.simpleName)
            stopped.complete(false)
        }
    }

    private fun drain() {
        while (!stopped.isDone) {
            val next = work.poll()
            if (next == null) {
                if (occupied.get() == CLOSING) return
                LockSupport.park(this)
                continue
            }
            try {
                next.run()
            } catch (failure: Exception) {
                if (stopped.isDone) return
                // A faulty stream callback must not strand other requests' accepted receipts.
                log.error("billing_spool_callback_failed reason={}", failure.javaClass.simpleName)
            }
        }
    }

    fun stop(timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
        occupied.getAndUpdate { it or CLOSING }
        LockSupport.unpark(worker)
        // Logback can enter stop() on an already interrupted thread. Keep the original deadline on every wakeup.
        var interrupted = false
        try {
            while (true) {
                try {
                    return stopped.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                } catch (_: TimeoutException) {
                    val pending = occupied.get() - CLOSING
                    if (stopped.complete(false)) {
                        // Interrupting a platform thread in a FileChannel can itself wait for native I/O.
                        Thread.ofVirtual().name("billing-spool-interrupt").start(worker::interrupt)
                        log.error("billing_spool_stop_timeout occupied={}", pending)
                    }
                    return stopped.join()
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(LocalBillingSpool::class.java)
        private const val CLOSING = 1 shl 30
        val active = AtomicReference<LocalBillingSpool?>()
    }
}

/** Closing returns only unused slots. The worker owns every submitted slot until append returns. */
class BillingReservation internal constructor(private val spool: LocalBillingSpool, records: Int) : AutoCloseable {
    private val remaining = AtomicInteger(records)

    internal fun submit(route: Int, json: String) {
        var slots = remaining.get()
        while (slots > 0) {
            val previous = remaining.compareAndExchange(slots, slots - 1)
            if (previous == slots) {
                spool.enqueue {
                    spool.write(route, json)
                    spool.release(1)
                }
                return
            }
            slots = previous
        }
        error("Billing receipt exceeded its reservation")
    }

    override fun close() = spool.release(remaining.getAndSet(0))
}

typealias BillingStreamWriter = (Map<String, Any?>, ObjectWriter) -> Unit

/** One reusable slot per socket. A close racing a supplier frame always runs after that frame. */
class BillingStream internal constructor(private val spool: LocalBillingSpool, private val emit: BillingStreamWriter) {
    private val state = AtomicReference<CompletableFuture<Void>?>()

    fun submit(action: (BillingStreamWriter) -> Unit): CompletableFuture<Void> {
        val done = CompletableFuture<Void>()
        if (!state.compareAndSet(null, done))
            return CompletableFuture.failedFuture(IllegalStateException("Billing stream is closed or already writing"))
        spool.enqueue {
            val failure = runCatching { action(emit) }.exceptionOrNull()
            state.compareAndSet(done, null)
            if (failure == null) done.complete(null) else done.completeExceptionally(failure)
        }
        // Reactor may cancel its view while an accepted frame is already writing.
        return done.copy()
    }

    fun finish(action: (BillingStreamWriter) -> Unit) {
        val pending = state.getAndSet(CLOSED)
        if (pending === CLOSED) return
        val finish = Runnable { try { action(emit) } finally { spool.release(1) } }
        if (pending == null) spool.enqueue(finish)
        else pending.whenComplete { _, _ -> spool.enqueue(finish) }
    }

    private companion object {
        val CLOSED = CompletableFuture.completedFuture<Void>(null)
    }
}
