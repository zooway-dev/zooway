package org.zooway.gateway.customerconcurrency

import org.zooway.common.concurrency.CustomerConcurrency.Lease
import org.zooway.common.concurrency.CustomerConcurrency.LeaseUse
import org.zooway.common.concurrency.CustomerConcurrency.Return
import reactor.core.Disposables
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import reactor.util.context.Context
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

sealed interface CustomerConcurrencyDecision {
    data object Unlimited : CustomerConcurrencyDecision
    data class Full(val scope: String) : CustomerConcurrencyDecision
    data class Granted(val permit: CustomerConcurrencyPermit) : CustomerConcurrencyDecision
}

/** A request can own several dimensions. Normal completion, discard and its original deadline share one release. */
class CustomerConcurrencyPermit internal constructor(deadline: Long, context: Context, action: () -> Mono<Void>) {
    private val expiry = Disposables.swap()
    private val released = Mono.defer {
        expiry.dispose()
        action()
    }.contextWrite(context).cache()

    init {
        val delay = (deadline - System.currentTimeMillis()).coerceAtLeast(0)
        expiry.update(Schedulers.parallel().schedule({ released.subscribe() }, delay, TimeUnit.MILLISECONDS))
    }

    fun release(): Mono<Void> = released
}

/** Control reserves this entire batch for one Gateway JVM. A newly granted batch already covers its first caller. */
internal class CustomerLease(val lease: Lease) {
    private data class State(val active: Int, val reusable: Boolean)
    private val state = AtomicReference(State(1, lease.reusable()))

    fun sample(now: Long): LeaseUse? {
        val current = state.get()
        if (now >= lease.expiresAtMs() || (!current.reusable && current.active == 0)) return null
        return LeaseUse(lease.leaseId(), current.active)
    }

    fun idle(now: Long): Long {
        val current = state.get()
        if (!current.reusable || now >= lease.availableUntilMs()) return 0
        return (lease.slots() - current.active).toLong()
    }

    fun reserve(deadline: Long): Boolean {
        if (deadline > lease.expiresAtMs()) return false
        while (true) {
            val current = state.get()
            if (!current.reusable || current.active >= lease.slots() || System.currentTimeMillis() >= lease.availableUntilMs()) return false
            if (state.compareAndSet(current, current.copy(active = current.active + 1))) return true
        }
    }

    /** Stop issuing local slots first. Control can safely assign only capacity beyond these live attempts. */
    fun retire(): Return? {
        val before = state.getAndUpdate { if (it.reusable) it.copy(reusable = false) else it }
        return if (before.reusable && before.active < lease.slots()) Return(lease.leaseId(), before.active) else null
    }

    fun finish(): Return? {
        val after = state.updateAndGet { it.copy(active = it.active - 1) }
        return if (after.reusable) null else Return(lease.leaseId(), after.active)
    }
}
