package org.zooway.control.providerconcurrency

import org.zooway.common.concurrency.ProviderConcurrency.*
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

@Service
internal class ProviderConcurrencyManager(
    private val limits: ProviderLimitRepo,
    transactions: TransactionTemplate,
    private val mapper: ObjectMapper,
) {
    // Once a resource lock is obtained, the next query must include a job committed by the preceding holder.
    private val tx = TransactionTemplate(transactions.transactionManager!!).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    // Base, endpoint bindings and outstanding leases in a reply must come from the same committed view.
    private val snapshotTx = TransactionTemplate(transactions.transactionManager!!).apply {
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    internal fun time() = limits.time()

    fun refresh(body: Refresh, returns: Map<String, List<Pair<UUID, Int>>>): Snapshot {
        val pod = body.podId()
        val counts = body.inFlight()
        val now = time()
        val round = now / 60_000
        limits.recordHeartbeat(pod, round, now, mapper.writeValueAsString(counts.orEmpty()), counts != null)

        val due = limits.due(round)
        val members = if (due.isEmpty()) emptyList() else limits.members(round)
        for (key in due.toSet() + returns.keys) {
            tx.executeWithoutResult { refreshPool(key, round, now, members, pod, returns[key].orEmpty()) }
        }
        return snapshotTx.execute { snapshot(pod, now, round) }
    }

    private fun refreshPool(key: String, round: Long, now: Long, members: List<String>, pod: String, returns: List<Pair<UUID, Int>>) {
        // One transaction per pool. Another refresh can publish a missed round or retry an unacknowledged return.
        val pool = limits.lockRefresh(key, round, returns.isNotEmpty()) ?: return
        // A Pod reports its remaining count. Reordered or repeated returns can only lower that value.
        val returned = if (returns.isEmpty()) 0 else limits.returnGrants(key, pod, now, returns)
        if (pool.round < round && members.isNotEmpty()) allocate(pool, round, members, now)
        else if (returned > 0) limits.advanceRevision(key)
    }

    private fun snapshot(pod: String, now: Long, round: Long): Snapshot {
        val allocations = limits.allocations()
        val held = limits.liveGrants(pod, now)
        val resources = allocations.associate { it.key to share(it, pod, held[it.key].orEmpty(), now) }
        val endpoints = limits.bindings(resources)
        return Snapshot(round, limits.version(), (round + 2) * 60_000, endpoints, resources)
    }

    private fun allocate(old: Resource, round: Long, members: List<String>, now: Long) {
        // Only these APIs create durable jobs. Chat, Realtime, synchronous media and future protocols can use Pod shares.
        val tasksOnly = limits.tasksOnly(old.key)
        // A missing heartbeat can coexist with a live SSE. All budget reads exclude expired leases
        // by deadline; an unreachable Pod's grant still consumes capacity until then.
        val next = allocation(old, round, members, now, tasksOnly)
        // When a Pod's new base covers an earlier grant, only its excess above that base still consumes the mobile budget.
        if (old.round >= 0) absorbIntoBase(old, next, now)
        limits.publish(next)
    }

    private fun allocation(old: Resource, round: Long, members: List<String>, now: Long, tasksOnly: Boolean): Resource {
        val carried = if (old.baseDrainUntil > now) old.drainingBase.toLong() else 0L
        val jobs = limits.taskCount(old.key)
        val afterJobs = (old.total.toLong() - jobs).coerceAtLeast(0)
        val target = if (tasksOnly) 0L else afterJobs * old.basePercent / 100
        // A fully preallocated mixed pool can offer one slot to new jobs once the old Pod share is safe to reuse.
        val demand = old.basePercent == 100 && old.taskDemandRound >= round - 1
        val desired = if (demand) (target - 1).coerceAtLeast(0) else target
        val uncommitted = (afterJobs - carried - limits.loanCount(old.key, now)).coerceAtLeast(0)
        val budget = minOf(desired, uncommitted).toInt()
        // A Pod can keep using the old snapshot until expiry, then finish its last short request up to 305 seconds later.
        val retiring = (old.baseBudget - budget).coerceAtLeast(0)
        val oldDeadline = if (retiring > 0) (old.round + 2) * 60_000 + 305_000 else 0L
        val drain = (carried + if (oldDeadline > now) retiring else 0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val until = if (drain == 0) 0L else maxOf(old.baseDrainUntil, oldDeadline)
        val keepRounding = jobs > 0 || carried > 0 || demand || budget != old.baseBudget
        val ordered = if (keepRounding) preserveBaseOrder(old, round, members) else members
        val mobile = if (tasksOnly) 0 else (old.total.toLong() - budget).coerceAtLeast(0).toInt()
        return old.copy(round = round, members = ordered, baseBudget = budget, mobileBudget = mobile, drainingBase = drain, baseDrainUntil = until)
    }

    private fun preserveBaseOrder(old: Resource, round: Long, members: List<String>): List<String> {
        if (members.isEmpty() || old.members.toSet() != members.toSet()) return members
        // Keep the same recipients of rounding remainders while retiring shares on these live Pods.
        // base() rotates its starting position with the round, so move each member by the same distance.
        val shift = Math.floorMod(round - old.round, members.size.toLong()).toInt()
        return old.members.takeLast(shift) + old.members.dropLast(shift)
    }

    private fun absorbIntoBase(old: Resource, next: Resource, now: Long) {
        val increases = next.members.associateWith { next.base(it) - old.base(it) }.filterValues { it > 0 }
        if (increases.isEmpty()) return
        limits.absorbIntoBase(old.key, increases, now)
    }
}
