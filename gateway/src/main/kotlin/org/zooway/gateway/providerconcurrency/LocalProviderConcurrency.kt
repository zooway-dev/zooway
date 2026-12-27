package org.zooway.gateway.providerconcurrency

import org.zooway.common.concurrency.ProviderConcurrency
import org.zooway.common.concurrency.SharedControlCall
import java.util.concurrent.atomic.AtomicReference

/** A resource can cover several endpoints. Every running attempt counts, even after its loan expires. */
internal class LocalProviderConcurrency {
    private data class Loan(val id: String, val remote: Int, val allowed: Int, val expiresAt: Long)
    private data class State(val revision: Long = -1, val version: Long = -1, val base: Int = 0,
                             val baseValidUntil: Long = 0, val loans: List<Loan> = emptyList(), val active: Int = 0) {
        fun baseAt(now: Long) = if (now < baseValidUntil) base else 0
        fun hasRoom(now: Long): Boolean {
            val availableBase = baseAt(now)
            if (active < availableBase) return true
            val borrowed = loans.sumOf { if (now < it.expiresAt) it.allowed.toLong() else 0L }
            return active < minOf(Int.MAX_VALUE.toLong(), availableBase + borrowed)
        }
    }

    private val state = AtomicReference(State())
    val borrowing = SharedControlCall()
    // Only the single in-flight grant changes the pending request and its retry state.
    var pendingGrant: ProviderConcurrency.Grant? = null
    // An exhausted reply suppresses borrowing until a newer Control snapshot, even if HTTP replies arrive out of order.
    @Volatile var exhaustedVersion: Long = -1
    @Volatile var retryAfter: Long = 0

    fun hasRoom(now: Long) = state.get().hasRoom(now)
    fun canBorrow(now: Long, snapshotVersion: Long) = now >= retryAfter && snapshotVersion > exhaustedVersion
    fun inFlight() = state.get().active

    fun shares(now: Long): Pair<Long,Long> {
        val local = state.get()
        return local.baseAt(now).toLong() to local.loans.sumOf { if (now < it.expiresAt) it.allowed.toLong() else 0L }
    }

    fun occupancy(now: Long): Double? {
        val current = state.get()
        val capacity = current.baseAt(now) + current.loans.sumOf { if (now < it.expiresAt) it.allowed.toLong() else 0L }
        if (capacity == 0L) return null
        return (current.active.toDouble() / capacity).coerceAtMost(1.0)
    }

    fun reserve(now: Long): Boolean {
        while (true) {
            val current = state.get()
            if (!current.hasRoom(now)) return false
            if (state.compareAndSet(current, current.copy(active = current.active + 1))) return true
        }
    }

    fun release() {
        state.updateAndGet { it.copy(active = it.active - 1) }
    }

    fun apply(version: Long, share: ProviderConcurrency.Share) {
        state.updateAndGet { old ->
            // A heartbeat can read the committed state just before a concurrent grant, then return after it.
            if (share.revision() < old.revision || (share.revision() == old.revision && version <= old.version)) return@updateAndGet old
            val promises = old.loans.filter { it.allowed < it.remote }.associate { it.id to it.allowed }
            val loans = share.leases().map { lease ->
                val remaining = lease.remaining()
                Loan(lease.requestId(), remaining, minOf(remaining, promises[lease.requestId()] ?: remaining), lease.expiresAtMs())
            }
            State(share.revision(), version, share.base(), share.baseValidUntilMs(), loans, old.active)
        }
    }

    /** Stop issuing idle loan slots before offering them back. A lost ACK resends the same absolute ceiling. */
    fun prepareReturns(key: String, now: Long): List<ProviderConcurrency.Return> {
        val next = state.updateAndGet { old ->
            var needed = (old.active - old.baseAt(now)).coerceAtLeast(0)
            val loans = old.loans.filter { now < it.expiresAt }.map { loan ->
                val keep = minOf(loan.allowed, needed)
                needed -= keep
                if (keep == loan.allowed) loan else loan.copy(allowed = keep)
            }
            old.copy(loans = loans)
        }
        return next.loans.filter { it.allowed < it.remote }.map { ProviderConcurrency.Return(key, it.id, it.allowed) }
    }
}
