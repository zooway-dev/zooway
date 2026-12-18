package org.zooway.control.customerconcurrency.store

import org.zooway.common.concurrency.CustomerConcurrency.*
import org.zooway.common.concurrency.CustomerConcurrencyLimit
import org.zooway.control.maintenance.partition.DailyPartitions
import java.time.LocalDate
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.server.ResponseStatusException

internal data class Occupied(val total: Long, val reusable: Long)
internal data class TaskLimit(val id: UUID, val revision: Long, val scope: String, val limit: Int)

@Repository
internal class CustomerLimitRepo(private val db: JdbcTemplate) {
    fun list() = db.customerConcurrencyLimits()

    fun teamExists(team: UUID) = db.limitTeamExists(team)
    fun keyExists(key: UUID, team: UUID) = db.limitKeyExists(key, team)
    fun modelExists(model: String, team: UUID) = db.limitModelExists(model, team)
    fun endpointExists(endpoint: String) = db.limitEndpointExists(endpoint)

    fun ruleId(team: UUID, scope: String, target: String): UUID? =
        db.queryForList("""SELECT rule_id FROM customer_concurrency_limit
            WHERE team_id=? AND scope=? AND target=?""", UUID::class.java, team, scope, target).singleOrNull()

    fun save(ruleId: UUID, scope: String, team: UUID, target: String, limit: Int, preallocatePercent: Int, batchSize: Int): Int =
        db.update("""INSERT INTO customer_concurrency_limit AS old
            (rule_id,scope,team_id,target,max_concurrent,preallocate_percent,batch_size) VALUES (?,?,?,?,?,?,?)
            ON CONFLICT (rule_id) DO UPDATE SET last_update_time=clock_timestamp(), max_concurrent=excluded.max_concurrent,
            preallocate_percent=excluded.preallocate_percent,batch_size=excluded.batch_size,deleted=false,
            revision=old.revision+CASE WHEN old.deleted OR (old.max_concurrent,old.preallocate_percent,old.batch_size)
                IS DISTINCT FROM (excluded.max_concurrent,excluded.preallocate_percent,excluded.batch_size) THEN 1 ELSE 0 END
            WHERE (old.scope,old.team_id,old.target)=(excluded.scope,excluded.team_id,excluded.target)""",
            ruleId, scope, team, target, limit, preallocatePercent, batchSize)

    fun remove(ruleId: UUID): Int =
        db.update("UPDATE customer_concurrency_limit SET last_update_time=clock_timestamp(), deleted=true,revision=revision+1 WHERE rule_id=? AND NOT deleted", ruleId)

    fun prepareExpiry(transactions: TransactionTemplate, day: LocalDate) {
        DailyPartitions.CUSTOMER_LEASES.maintain(db, transactions, day, day, dropExpired = false)
    }

    fun setStatementDeadline(deadlineMs: Long) {
        // A stalled editor or another Control replica must not tie up this account connection past the request.
        db.queryForObject("""SELECT set_config('statement_timeout',
            least(2147483647,greatest(1,?::bigint - floor(extract(epoch FROM clock_timestamp())*1000)::bigint))::text,true)""",
            String::class.java, deadlineMs)
    }

    fun lockRules(operation: UUID, ids: Array<UUID>): List<CustomerConcurrencyLimit> {
        // Two Control replicas could both observe the last free place. Lock only the affected rules, in the
        // same order for overlapping requests, then count the committed leases in a new READ COMMITTED statement.
        // A reused operation with different rules and deadlines can reach disjoint rule rows and expiry days.
        // Hold its identity only for this transaction; the next statement can see a competing commit.
        return db.query("""WITH operation AS MATERIALIZED (SELECT pg_advisory_xact_lock(71002,hashtext(?)))
            SELECT $RULE_FIELDS FROM customer_concurrency_limit CROSS JOIN operation
            WHERE rule_id=ANY(?::uuid[]) AND NOT deleted ORDER BY rule_id FOR UPDATE OF customer_concurrency_limit""",
            { row, _ -> readCustomerRule(row) }, operation.toString(), ids)
    }

    fun occupied(ids: Array<UUID>, now: Long): Map<UUID, Occupied> =
        db.query("""SELECT rule_id,sum(remaining),coalesce(sum(remaining) FILTER (WHERE reusable),0)
            FROM customer_concurrency_lease WHERE rule_id=ANY(?::uuid[]) AND NOT deleted AND remaining>0
            AND operation_expires_at_ms>? AND expires_at_ms>? GROUP BY rule_id""", { row, _ ->
            row.getObject(1, UUID::class.java) to Occupied(row.getLong(2), row.getLong(3))
        }, ids, now, now).toMap()

    fun grant(request: Acquire, leases: List<Lease>, operationExpiry: Long) {
        db.batchUpdate("""INSERT INTO customer_concurrency_lease
            (lease_id,operation_id,rule_id,revision,granted,remaining,reusable,available_until_ms,expires_at_ms,
             pod_id,deadline_ms,operation_expires_at_ms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""", leases.map {
            arrayOf<Any>(it.leaseId(), request.operationId(), it.ruleId(), it.revision(), it.slots(), it.slots(),
                it.reusable(), it.availableUntilMs(), it.expiresAtMs(), request.podId(), request.deadlineMs(), operationExpiry)
        })
    }

    fun stored(request: Acquire): List<Pair<Lease, Int>> =
        db.query("""SELECT rule_id,revision,lease_id,granted,reusable,available_until_ms,expires_at_ms,
            remaining,pod_id,deadline_ms
            FROM customer_concurrency_lease WHERE operation_id=? AND NOT deleted ORDER BY rule_id""", { row, _ ->
            if (row.getString("pod_id") != request.podId() || row.getLong("deadline_ms") != request.deadlineMs()) reusedOperation()
            val lease = Lease(row.getObject(1, UUID::class.java), row.getLong(2), row.getObject(3, UUID::class.java),
                row.getInt(4), row.getBoolean(5), row.getLong(6), row.getLong(7))
            lease to row.getInt(8)
        }, request.operationId())

    fun release(returns: List<Array<Any>>) {
        // Replays and reordered partial returns can only lower remaining. Ownership includes the Pod's boot ID.
        db.batchUpdate("""UPDATE customer_concurrency_lease l SET last_update_time=clock_timestamp(), remaining=?
            WHERE l.lease_id=? AND l.pod_id=? AND NOT l.deleted AND l.remaining>?""", returns)
    }

    fun report(sample: UsageSample, now: Long) {
        val counts = sample.leases()
        val at = java.sql.Timestamp(minOf(sample.sampledAtMs(), now))
        // Sample up to 256 grants with one update. A return in progress takes precedence over a diagnostic reading.
        db.update("""WITH observed AS (
            SELECT l.lease_id,l.operation_expires_at_ms,v.used FROM unnest(?::uuid[],?::integer[]) v(id,used)
            JOIN customer_concurrency_lease l ON l.lease_id=v.id
            WHERE l.pod_id=? AND l.reusable AND l.remaining>0 AND l.operation_expires_at_ms>? AND l.expires_at_ms>? AND l.granted>=v.used
            AND NOT l.deleted AND l.sampled_at<?
            FOR UPDATE OF l SKIP LOCKED)
            UPDATE customer_concurrency_lease l SET last_update_time=clock_timestamp(), sampled_in_flight=least(observed.used,l.remaining),sampled_at=?
            FROM observed WHERE l.lease_id=observed.lease_id AND l.operation_expires_at_ms=observed.operation_expires_at_ms""",
            counts.map { it.leaseId() }.toTypedArray(), counts.map { it.inFlight() }.toTypedArray(), sample.podId(), now, now, at, at)
    }

    fun databaseNow(): Long =
        db.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint", Long::class.java)!!
}

internal fun reusedOperation(): Nothing = throw ResponseStatusException(HttpStatus.CONFLICT, "Operation ID already used for another acquire")

// Prepare the ordered bind values before borrowing a connection for the batch.
internal fun leaseReturnRows(release: Release) = release.leases().sortedBy { it.leaseId() }.map {
    arrayOf<Any>(it.remaining(), it.leaseId(), release.podId(), it.remaining())
}

internal fun JdbcTemplate.lockTaskLimits(team: UUID, key: UUID, model: String, endpoint: String): List<TaskLimit> {
    // A short lease and a job can race for the last place. Both take the same rule rows in UUID order before counting leases.
    return query("""SELECT rule_id,revision,scope,max_concurrent FROM customer_concurrency_limit WHERE team_id=? AND NOT deleted
        AND (scope='team' OR (scope='api_key' AND target=?) OR (scope='public_model' AND target=?) OR (scope='endpoint' AND target=?))
        ORDER BY rule_id FOR UPDATE""", { r, _ -> TaskLimit(r.getObject(1, UUID::class.java), r.getLong(2), r.getString(3), r.getInt(4)) },
        team, key.toString(), model, endpoint)
}

internal fun JdbcTemplate.taskLimitUsage(rules: List<TaskLimit>, now: Long): Map<UUID, Long> =
    query("""SELECT rule_id,sum(remaining) FROM customer_concurrency_lease WHERE rule_id=ANY(?::uuid[])
        AND remaining>0 AND NOT deleted AND operation_expires_at_ms>? AND expires_at_ms>? GROUP BY rule_id""",
        { r, _ -> r.getObject(1, UUID::class.java) to r.getLong(2) }, rules.map { it.id }.toTypedArray(), now, now).toMap()

internal fun JdbcTemplate.issueTaskLeases(operation: UUID, rules: List<TaskLimit>, now: Long) {
    // These individual leases spend the same capacity as a short request. Their original job owns the terminal release.
    batchUpdate("""INSERT INTO customer_concurrency_lease(lease_id,operation_id,rule_id,revision,granted,remaining,reusable,
        available_until_ms,expires_at_ms,pod_id,deadline_ms,operation_expires_at_ms)
        VALUES (gateway_uuid_v7(),?,?,?,1,1,false,0,?,'task',?,?)""",
        rules.map { arrayOf<Any>(operation, it.id, it.revision, Long.MAX_VALUE, now, Long.MAX_VALUE) })
}

// One task can hold several rules. Every operation returned by the task update must move off the open partition.
internal fun JdbcTemplate.releaseTaskLeases(operations: List<Pair<UUID, Long>>): Set<UUID> =
    query("""UPDATE customer_concurrency_lease l SET remaining=0,expires_at_ms=greatest(l.deadline_ms,i.at),
        operation_expires_at_ms=greatest(l.deadline_ms,i.at),last_update_time=clock_timestamp()
        FROM unnest(?::uuid[],?::bigint[]) i(op,at) WHERE l.operation_id=i.op AND l.operation_expires_at_ms=?
        RETURNING l.operation_id""",{ r,_ -> r.getObject(1,UUID::class.java) },operations.map { it.first }.toTypedArray(),
        operations.map { it.second }.toTypedArray(),Long.MAX_VALUE).toSet()
