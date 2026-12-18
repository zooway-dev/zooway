package org.zooway.control.customerrate

import org.zooway.common.access.CustomerRates
import org.zooway.control.accounts.store.retainLateKeyActivity
import org.zooway.control.accounts.store.retainPartitionKeyActivity
import org.zooway.control.config.DeploymentTime
import org.zooway.control.maintenance.partition.lockDayLeaf
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper

internal data class LateKeyCall(val request: String, val bucket: Long, val at: Instant, val api: String, val status: Int,
                               val key: String, val team: String, val user: String)

@Repository
internal class CustomerRateRepo(private val db: JdbcTemplate) {
    fun nowMs() = db.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint", Long::class.java)!!

    fun refresh(pod: CustomerRates.Heartbeat, seen: Instant, url: String): String? =
        db.query("""UPDATE customer_rate_node SET last_update_time=greatest(last_update_time,?)
            WHERE boot_id=? AND heartbeat_day=? AND NOT deleted AND last_update_time>=?
              AND (callback_url=? OR (? AND callback_url<>''))
            RETURNING callback_url""", { row, _ -> row.getString(1) }, Timestamp.from(seen), pod.boot,
            seen.atZone(DeploymentTime.zone).toLocalDate(), Timestamp.from(seen.minusSeconds(86400)), url, pod.callbackUrl.isEmpty())
            .singleOrNull()

    fun lockNode(boot: UUID) {
        db.query("SELECT pg_advisory_xact_lock('customer_rate_node'::regclass::oid::int,hashtext(?))",
            { _, _ -> Unit }, boot.toString())
    }

    fun previous(boot: UUID, seen: Instant): Pair<String, Boolean>? =
        db.query("""SELECT callback_url,deleted FROM customer_rate_node
            WHERE boot_id=? AND last_update_time>=? ORDER BY heartbeat_day DESC LIMIT 1""",
            { row, _ -> row.getString(1) to row.getBoolean(2) }, boot, Timestamp.from(seen.minusSeconds(86400))).singleOrNull()

    fun bind(boot: UUID, seen: Instant, pinned: String) {
        db.update("""INSERT INTO customer_rate_node(boot_id,heartbeat_day,callback_url,last_update_time) VALUES (?,?,?,?)
            ON CONFLICT(boot_id,heartbeat_day) DO UPDATE SET
            last_update_time=greatest(customer_rate_node.last_update_time,excluded.last_update_time),callback_url=excluded.callback_url""",
            boot, seen.atZone(DeploymentTime.zone).toLocalDate(), pinned, Timestamp.from(seen))
    }

    fun lockEpoch() {
        db.execute("SELECT pg_advisory_xact_lock('customer_rate_epoch'::regclass::int,1)")
    }

    fun read(bucket: Long, json: ObjectMapper): Pair<List<UUID>, RateEpoch>? =
        db.query("SELECT owners,quotas::text FROM customer_rate_epoch WHERE bucket=? AND NOT deleted",
            { r, _ -> (r.getArray(1).array as Array<*>).map { it as UUID } to json.readValue(r.getString(2), RateEpoch::class.java) },
            bucket).singleOrNull()

    fun activeOwners(since: Long): List<UUID> =
        db.queryForList("""SELECT DISTINCT boot_id FROM customer_rate_node WHERE NOT deleted
            AND last_update_time>=? ORDER BY boot_id""", UUID::class.java, Timestamp(since)).filterNotNull()

    fun rules() = db.rateRules()

    fun bounds() = db.rateBounds()

    fun recent(bucket: Long, json: ObjectMapper) =
        db.query("""SELECT quotas::text FROM customer_rate_epoch
            WHERE bucket BETWEEN ? AND ? AND NOT deleted""",
            { r,_ -> json.readValue(r.getString(1), RateEpoch::class.java).grants },
            bucket - 5, bucket - 1)

    fun publish(bucket: Long, owners: List<UUID>, epoch: RateEpoch, json: ObjectMapper) {
        db.update("INSERT INTO customer_rate_epoch(bucket,owners,quotas) VALUES (?,?::uuid[],?::jsonb)",
            bucket, owners.toTypedArray(), json.writeValueAsString(epoch))
    }

    /** The first recorded owner of a request also wins when two reporters claim it for different Keys. */
    fun retainLate(calls: List<LateKeyCall>, oldestWindow: Long) {
        if (calls.isEmpty()) return
        db.retainLateKeyActivity(calls.map { it.key }.toTypedArray(), calls.map { it.team }.toTypedArray(),
            calls.map { it.user }.toTypedArray(), calls.map { it.at.toString() }.toTypedArray())
        val recent = calls.filter { it.bucket >= oldestWindow }.distinctBy { it.bucket to it.request }
        if (recent.isEmpty()) return
        // Seed and lock all target buckets in the same order as rate allocation before reading their archived IDs.
        val buckets = recent.map { it.bucket }.distinct().sorted().toTypedArray()
        db.update("""INSERT INTO customer_rate_epoch AS e(bucket,owners,archived_calls)
            SELECT b,'{}'::uuid[],'{}'::jsonb FROM unnest(?::bigint[]) b ORDER BY b
            ON CONFLICT(bucket) DO UPDATE SET bucket=e.bucket WHERE false""",buckets)
        db.update("""WITH items AS (
            SELECT i.bucket,i.key,i.request,jsonb_build_array(CASE WHEN status=429 THEN 1
                WHEN status BETWEEN 200 AND 299 AND api IN $RATE_CHAT_APIS THEN 2 ELSE 0 END,
                CASE WHEN k.id IS NULL THEN 0 ELSE (extract(epoch FROM at)*1000000)::bigint END) AS value
            FROM unnest(?::bigint[],?::text[],?::text[],?::text[],?::text[],?::timestamptz[],?::text[],?::integer[])
            i(bucket,request,key,team,member,at,api,status) JOIN customer_rate_epoch e ON e.bucket=i.bucket
            LEFT JOIN account_api_key k ON k.id::text=i.key AND k.team_id::text=i.team AND k.user_id::text=i.member
            WHERE NOT EXISTS(SELECT FROM jsonb_each(e.archived_calls) owner WHERE jsonb_exists(owner.value,i.request))
            AND NOT $FINISHED_RATE_CALL), by_key AS (
            SELECT bucket,key,jsonb_object_agg(request,value) AS calls FROM items GROUP BY bucket,key)
            INSERT INTO customer_rate_epoch AS e(bucket,owners,archived_calls)
            SELECT bucket,'{}'::uuid[],jsonb_object_agg(key,calls) FROM by_key GROUP BY bucket ORDER BY bucket
            ON CONFLICT(bucket) DO UPDATE SET archived_calls=$mergeKeys,last_update_time=statement_timestamp()""",
            recent.map { it.bucket }.toTypedArray(),recent.map { it.request }.toTypedArray(),recent.map { it.key }.toTypedArray(),
            recent.map { it.team }.toTypedArray(),recent.map { it.user }.toTypedArray(),recent.map { it.at.toString() }.toTypedArray(),
            recent.map { it.api }.toTypedArray(),recent.map { it.status }.toTypedArray())
    }

    // A receipt arriving during export must leave the newer revision pending.
    fun confirmVersions(versions: Map<Long, Long>) {
        if (versions.isEmpty()) return
        db.update("""UPDATE customer_rate_dirty_bucket d SET exported_revision=v.rev,last_update_time=clock_timestamp()
            FROM unnest(?::bigint[],?::bigint[]) v(bucket,rev) WHERE d.bucket=v.bucket
            AND d.revision=v.rev AND d.exported_revision<v.rev""",versions.keys.toTypedArray(),versions.values.toTypedArray())
    }
}

// Bump the revision in the original receipt transaction, in ascending bucket order.
internal fun JdbcTemplate.markDirtyRateBuckets(kept: List<Long>) {
    update("""INSERT INTO customer_rate_dirty_bucket(bucket)
            SELECT b FROM unnest(?::bigint[]) b ORDER BY b ON CONFLICT (bucket) DO UPDATE SET
            revision=customer_rate_dirty_bucket.revision+1,last_update_time=clock_timestamp()""", kept.toTypedArray())
}

// Normal requests read the summary directly. Only a shorter request-history lifetime needs
// these facts for the remaining three-day metrics window. Set union by request ID makes a replay harmless.
private const val mergeKeys = """(SELECT jsonb_object_agg(key, coalesce(excluded.archived_calls->key,'{}') || coalesce(e.archived_calls->key,'{}'))
    FROM (SELECT jsonb_object_keys(e.archived_calls || excluded.archived_calls) AS key) keys)"""

/** Called inside the transaction which drops this validated, retiring request partition. */
internal fun retainKeyActivity(db: JdbcTemplate, child: String, oldestWindow: Long) {
    // Drain writers already in the old child before taking the final snapshot. The SHARE lock
    // covers only this child. Today’s summary writes use a different partition.
    db.lockDayLeaf(child)
    db.retainPartitionKeyActivity(child)
    db.update("""WITH by_key AS (${partitionCalls(child)})
        INSERT INTO customer_rate_epoch AS e(bucket,owners,archived_calls)
        SELECT request_bucket,'{}'::uuid[],jsonb_object_agg(key_id,calls) FROM by_key GROUP BY request_bucket ORDER BY request_bucket
        ON CONFLICT (bucket) DO UPDATE SET archived_calls=$mergeKeys,last_update_time=statement_timestamp()""", oldestWindow)
}
