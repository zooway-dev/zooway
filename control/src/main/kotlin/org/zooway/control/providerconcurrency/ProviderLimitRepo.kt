package org.zooway.control.providerconcurrency

import org.zooway.common.concurrency.ProviderConcurrency.Lease
import org.zooway.control.config.DeploymentTime
import org.zooway.control.taskconcurrency.providerLoanCount
import org.zooway.control.taskconcurrency.providerTaskCount
import org.zooway.control.taskconcurrency.providerUnallocated
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

internal data class PriorGrant(val key: String, val pod: String, val granted: Int, val remaining: Int, val expires: Long)

@Repository
internal class ProviderLimitRepo(private val db: JdbcTemplate) {
    companion object {
        fun forGrants(pool: DataSource) = ProviderLimitRepo(JdbcTemplate(pool))
    }

    fun list() = db.providerLimits()

    fun createOrReopen(key: String) {
        // Creating or reopening a pool starts with the database defaults; an existing live pool keeps its settings.
        db.update("""INSERT INTO provider_concurrency(provider_concurrency_key) VALUES (?) ON CONFLICT(provider_concurrency_key)
            DO UPDATE SET total=DEFAULT,base_percent=DEFAULT,grant_percent=DEFAULT,deleted=false,last_update_time=clock_timestamp()
            WHERE provider_concurrency.deleted""", key)
    }

    fun update(key: String, config: ProviderConcurrencyConfig): Int =
        db.update("""UPDATE provider_concurrency SET total=coalesce(?,total),base_percent=coalesce(?,base_percent),
            grant_percent=coalesce(?,grant_percent),last_update_time=clock_timestamp() WHERE provider_concurrency_key=? AND NOT deleted""",
            config.total, config.basePercent, config.grantPercent, key)

    fun remove(key: String): Int =
        db.update("UPDATE provider_concurrency SET deleted=true,last_update_time=clock_timestamp() WHERE provider_concurrency_key=? AND NOT deleted", key)

    private fun resource(row: ResultSet, @Suppress("UNUSED_PARAMETER") index: Int) = Resource(row.getString("provider_concurrency_key"), row.getInt("total"),
        row.getInt("base_percent"), row.getInt("grant_percent"), row.getLong("allocation_round"),
        (row.getArray("members").array as Array<*>).map { it as String }, row.getInt("base_budget"), row.getInt("mobile_budget"),
        row.getLong("task_demand_round"), row.getInt("draining_base"), row.getLong("base_drain_until_ms"), row.getLong("share_revision"))

    fun time() = db.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint", Long::class.java)!!

    fun version() = db.queryForObject("SELECT nextval('provider_concurrency_version')", Long::class.java)!!

    fun recordHeartbeat(pod: String, round: Long, now: Long, counts: String, sampled: Boolean) {
        val seen = Instant.ofEpochMilli(now)
        db.update("""INSERT INTO provider_concurrency_pod(pod_id,heartbeat_day,seen_round,in_flight,sampled_at,last_update_time)
            VALUES (?,?,?,?::jsonb,?,?) ON CONFLICT (pod_id,heartbeat_day) DO UPDATE
            SET seen_round=excluded.seen_round,in_flight=excluded.in_flight,sampled_at=excluded.sampled_at,deleted=false,last_update_time=excluded.last_update_time
            WHERE provider_concurrency_pod.last_update_time<=excluded.last_update_time""",
            pod, seen.atZone(DeploymentTime.zone).toLocalDate(), round, counts,
            Timestamp(if (sampled) now else 0), Timestamp.from(seen))
    }

    fun due(round: Long): List<String> =
        db.query("""SELECT provider_concurrency_key FROM provider_concurrency
            WHERE NOT deleted AND allocation_round<? ORDER BY provider_concurrency_key""", { row, _ -> row.getString(1) }, round)

    fun members(round: Long): List<String> =
        db.query("""SELECT pod_id FROM provider_concurrency_latest_pod
            WHERE seen_round>=? ORDER BY pod_id""", { row, _ -> row.getString(1) }, round - 1)

    fun lockRefresh(key: String, round: Long, hasReturns: Boolean): Resource? =
        db.query("""SELECT * FROM provider_concurrency WHERE provider_concurrency_key=? AND NOT deleted
            AND (allocation_round<? OR ?) FOR UPDATE SKIP LOCKED""", ::resource, key, round, hasReturns).singleOrNull()

    fun returnGrants(key: String, pod: String, now: Long, returns: List<Pair<UUID, Int>>): Int =
        db.update("""UPDATE provider_concurrency_grant g
            SET remaining=r.remainder,last_update_time=clock_timestamp() FROM (
                SELECT id,min(n) AS remainder FROM unnest(?::uuid[],?::int[]) u(id,n) GROUP BY id
            ) r WHERE g.request_id=r.id AND g.provider_concurrency_key=? AND g.pod_id=? AND NOT g.deleted
            AND g.remaining>r.remainder AND g.expires_at_ms>?""", returns.map { it.first }.toTypedArray(),
            returns.map { it.second }.toTypedArray(),key,pod,now)

    fun allocations(): List<Resource> = db.query("SELECT * FROM provider_concurrency WHERE NOT deleted", ::resource)

    fun bindings(resources: Map<String, *>) = db.poolBindings(resources)

    fun tasksOnly(key: String) = db.tasksOnly(key)

    fun taskCount(key: String) = db.providerTaskCount(key)

    fun loanCount(key: String, now: Long) = db.providerLoanCount(key, now)

    fun unallocated(key: String, shared: Long, now: Long) = db.providerUnallocated(key, shared, now)

    fun publish(next: Resource) {
        db.update("""UPDATE provider_concurrency SET allocation_round=?,members=?::text[],base_budget=?,mobile_budget=?,share_revision=share_revision+1,
            draining_base=?,base_drain_until_ms=?,last_update_time=clock_timestamp() WHERE provider_concurrency_key=?""", next.round, next.members.toTypedArray(), next.baseBudget,
            next.mobileBudget, next.drainingBase, next.baseDrainUntil, next.key)
    }

    fun absorbIntoBase(key: String, increases: Map<String, Int>, now: Long) {
        // Under this pool's existing lock, consume each Pod's earliest-expiring live grants first.
        // The cumulative sum tells how much of the increased base is still available for this grant.
        db.update("""WITH coverage AS (
            SELECT g.request_id,g.allocation_round,g.remaining,p.extra,
                sum(g.remaining) OVER (PARTITION BY g.pod_id ORDER BY g.expires_at_ms,g.request_id
                    ROWS UNBOUNDED PRECEDING) - g.remaining AS preceding
            FROM provider_concurrency_grant g JOIN unnest(?::text[],?::int[]) p(pod_id,extra) USING(pod_id)
            WHERE g.provider_concurrency_key=? AND NOT g.deleted AND g.remaining>0 AND g.expires_at_ms>?
        ) UPDATE provider_concurrency_grant g
            SET remaining=g.remaining-least(c.remaining,c.extra-c.preceding)::integer,last_update_time=clock_timestamp()
            FROM coverage c WHERE c.preceding<c.extra AND g.request_id=c.request_id AND g.allocation_round=c.allocation_round""",
            increases.keys.toTypedArray(),increases.values.toTypedArray(),key,now)
    }

    fun liveGrants(pod: String, now: Long, key: String? = null): Map<String, List<Lease>> {
        val sql = """SELECT provider_concurrency_key,request_id,remaining,granted_at_ms,expires_at_ms FROM provider_concurrency_grant
            WHERE NOT deleted AND pod_id=? AND remaining>0 AND expires_at_ms>?"""
        val byKey = key?.let { " AND provider_concurrency_key=?" }.orEmpty()
        val parameters = listOfNotNull<Any>(pod, now, key).toTypedArray()
        return db.query("$sql$byKey ORDER BY expires_at_ms,request_id", { row, _ ->
            row.getString(1) to Lease(row.getString(2), row.getInt(3), row.getLong(4), row.getLong(5))
        }, *parameters).groupBy({ it.first }, { it.second })
    }

    fun advanceRevision(key: String): Long = db.queryForObject("""UPDATE provider_concurrency
        SET share_revision=share_revision+1,last_update_time=clock_timestamp() WHERE provider_concurrency_key=? RETURNING share_revision""", Long::class.java, key)!!

    fun lockGrant(key: String): Resource? =
        db.query("""SELECT * FROM provider_concurrency WHERE provider_concurrency_key=? AND NOT deleted
            FOR UPDATE NOWAIT""", ::resource, key).singleOrNull()

    fun prior(id: UUID): PriorGrant? =
        db.query("SELECT provider_concurrency_key,pod_id,granted,remaining,expires_at_ms FROM provider_concurrency_grant WHERE request_id=? AND NOT deleted",
            { row, _ -> PriorGrant(row.getString(1), row.getString(2), row.getInt(3), row.getInt(4), row.getLong(5)) }, id).singleOrNull()

    fun podSeen(pod: String, round: Long) =
        db.queryForObject("SELECT EXISTS(SELECT FROM provider_concurrency_pod WHERE pod_id=? AND NOT deleted AND seen_round>=?)",
            Boolean::class.java, pod, round - 1) == true

    fun issue(id: UUID, resource: Resource, pod: String, awarded: Int, now: Long): Int =
        db.update("""INSERT INTO provider_concurrency_grant(request_id,provider_concurrency_key,pod_id,allocation_round,granted,remaining,granted_at_ms,expires_at_ms)
            VALUES (?,?,?,?,?,?,?,?) ON CONFLICT (request_id,allocation_round) DO NOTHING""", id, resource.key, pod, resource.round, awarded, awarded, now, now + PROVIDER_GRANT_TTL_MS)
}

/** A fully preallocated resource can lend a slot on its next refresh after a real job asks for capacity. */
internal fun noteTaskConcurrencyDemand(db: JdbcTemplate, endpoint: String) {
    db.update("""WITH minute AS (SELECT floor(extract(epoch FROM statement_timestamp())/60)::bigint AS n)
        UPDATE provider_concurrency p SET task_demand_round=minute.n,last_update_time=clock_timestamp()
        FROM minute JOIN catalog_endpoint e ON e.id=? AND NOT e.deleted
        WHERE p.provider_concurrency_key=e.provider_concurrency_key
        AND NOT p.deleted AND p.base_percent=100 AND p.task_demand_round<minute.n""", endpoint)
}

internal fun JdbcTemplate.lockTaskPool(endpoint: String, now: Long): Pair<String, Long>? {
    // The normal burst allocator locks this same provider row. Already published Pod shares cannot be spent on a job again.
    return query("""SELECT p.provider_concurrency_key,p.total::bigint-p.base_budget-
        CASE WHEN p.base_drain_until_ms>? THEN p.draining_base ELSE 0 END FROM provider_concurrency p
        JOIN catalog_endpoint e USING(provider_concurrency_key) WHERE e.id=? AND NOT e.deleted AND NOT p.deleted
        FOR UPDATE OF p""", { r, _ -> r.getString(1) to r.getLong(2) }, now, endpoint).singleOrNull()
}
