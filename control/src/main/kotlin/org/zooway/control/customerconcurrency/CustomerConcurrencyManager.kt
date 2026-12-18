package org.zooway.control.customerconcurrency

import org.zooway.common.concurrency.CustomerConcurrency.*
import org.zooway.common.concurrency.CustomerConcurrencyLimit
import org.zooway.common.id.UuidV7
import org.zooway.control.customerconcurrency.store.CustomerLimitRepo
import org.zooway.control.customerconcurrency.store.Occupied
import org.zooway.control.customerconcurrency.store.leaseReturnRows
import org.zooway.control.customerconcurrency.store.reusedOperation
import org.zooway.control.http.badInput
import java.sql.SQLException
import java.time.LocalDate
import java.util.UUID
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

private const val REQUEST_BUDGET_MS = 305_000L

private const val HOT_ADMISSION_MS = 60_000L

@Service
internal class CustomerConcurrencyManager(
    private val limits: CustomerLimitRepo,
    transactions: TransactionTemplate,
) {
    private val transactions = TransactionTemplate(transactions.transactionManager!!).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    fun prepareExpiry(day: LocalDate) = limits.prepareExpiry(transactions, day)

    fun acquire(acquire: Acquire, revisions: Map<UUID, Long>): Reply =
        try {
            transactions.execute { allocate(acquire, revisions) }
        } catch (failure: DataAccessException) {
            // PostgreSQL reports a statement deadline as query_canceled. The transaction already rolled back.
            if ((failure.mostSpecificCause as? SQLException)?.sqlState != "57014") throw failure
            denied("stale", revisions.keys.first())
        }

    private fun allocate(request: Acquire, revisions: Map<UUID, Long>): Reply {
        val ids = revisions.keys.toTypedArray()
        limits.setStatementDeadline(request.deadlineMs())
        val rules = limits.lockRules(request.operationId(), ids)
        val current = rules.associateBy { it.ruleId() }
        for ((id, revision) in revisions) if (current[id]?.revision() != revision) return denied("stale", id)
        if (rules.any { it.teamId() != rules.first().teamId() } || rules.distinctBy { it.scope() }.size != rules.size)
            badInput("Expected at most one limit per scope for the same team")
        val now = databaseNow()
        if (request.deadlineMs() <= now) return denied("stale", revisions.keys.first())
        replay(request, revisions, now)?.let { return it }
        val occupied = limits.occupied(ids, now)
        val leases = mutableListOf<Lease>()
        for (rule in rules) {
            val lease = nextLease(rule, occupied[rule.ruleId()], now, request.deadlineMs()) ?: return denied("exhausted", rule.ruleId())
            leases.add(lease)
        }
        // Hot and on-demand rules can expire on different days. Keep their replay record together
        // until the last rule expires, while capacity is still returned at each rule's own expiry.
        val operationExpiry = leases.maxOf { it.expiresAtMs() }
        limits.grant(request, leases, operationExpiry)
        return Reply("granted", null, leases)
    }

    private fun nextLease(rule: CustomerConcurrencyLimit, used: Occupied?, now: Long, deadline: Long): Lease? {
        val free = rule.limit() - (used?.total ?: 0L)
        if (free <= 0) return null
        val reservable = rule.limit().toLong() * rule.preallocatePercent() / 100 - (used?.reusable ?: 0L)
        val hot = minOf(reservable, free, rule.batchSize().toLong())
        if (hot <= 0) return Lease(rule.ruleId(), rule.revision(), UuidV7.create(), 1, false, 0, deadline)
        val admissionEnd = now + HOT_ADMISSION_MS
        val expiry = maxOf(admissionEnd + REQUEST_BUDGET_MS, deadline)
        return Lease(rule.ruleId(), rule.revision(), UuidV7.create(), hot.toInt(), true, admissionEnd, expiry)
    }

    private fun replay(request: Acquire, revisions: Map<UUID, Long>, now: Long): Reply? {
        val stored = limits.stored(request)
        if (stored.isEmpty()) return null
        if (stored.associate { it.first.ruleId() to it.first.revision() } != revisions) reusedOperation()
        for ((lease, remaining) in stored) {
            if (lease.slots() != remaining || lease.expiresAtMs() <= now || (lease.reusable() && lease.availableUntilMs() <= now))
                return denied("stale", lease.ruleId())
        }
        return Reply("granted", null, stored.map { it.first })
    }

    fun release(release: Release) {
        val returns = leaseReturnRows(release)
        transactions.executeWithoutResult { limits.release(returns) }
    }

    fun report(sample: UsageSample) {
        val now = databaseNow()
        if (sample.sampledAtMs() > now + 45_000) badInput("Customer concurrency sample time is in the future")
        if (sample.sampledAtMs() < now - 45_000) return
        limits.report(sample, now)
    }

    internal fun databaseNow(): Long = limits.databaseNow()

    private fun denied(status: String, ruleId: UUID) = Reply(status, ruleId, emptyList())
}
