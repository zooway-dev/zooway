package org.zooway.control.observability.ingest

import org.zooway.control.events.id
import org.zooway.control.events.time
import org.zooway.control.observability.store.LOCK_REPORT_IDS
import java.sql.Timestamp
import java.time.LocalDate
import java.time.ZoneOffset
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

@Repository
internal class ModelRequestRepo(
    private val db: JdbcTemplate, private val mapper: ObjectMapper, private val tx: TransactionTemplate,
) {
    fun store(batch: List<Array<Any?>>, undated: Set<String>) {
        if (batch.isEmpty()) return
        if (undated.isEmpty()) insert(batch)
        else tx.executeWithoutResult {
            // Previously spooled IDs carry no clock. Serialize only these IDs so two Control replicas agree
            // on their first recorded window, even if the second receipt carries a different event time.
            val ids = undated.toTypedArray()
            db.query(LOCK_REPORT_IDS, { _, _ -> Unit }, "report_model_request", ids)
            val known = db.query("SELECT request_id,request_bucket FROM report_model_request WHERE request_id=ANY(?::text[])",
                { r,_ -> r.getString(1) to r.getLong(2) }, ids).toMap().toMutableMap()
            for (row in batch) {
                val id = row[0] as String
                if (id in undated) row[1] = known.getOrPut(id) { row[1] as Long }
            }
            insert(batch)
        }
    }

    private fun insert(batch: List<Array<Any?>>) {
        val links = batch.mapNotNull { row ->
            if (row[11] != true) return@mapNotNull null
            val started = LocalDate.ofEpochDay(Math.floorDiv(row[1] as Long, 8640L))
            val finished = (row[3] as Timestamp).toInstant().atZone(ZoneOffset.UTC).toLocalDate()
            if (finished == started) null else finished to started
        }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
        if (links.isEmpty()) { upsert(batch); return }
        tx.executeWithoutResult {
            db.batchUpdate("""INSERT INTO report_request_day_link(finished_day,request_day)
                VALUES (?,?) ON CONFLICT DO NOTHING""", links.map { arrayOf<Any>(it.first, it.second) })
            upsert(batch)
        }
    }

    private fun upsert(batch: List<Array<Any?>>) = db.batchUpdate("""INSERT INTO report_model_request AS r
        (request_id,request_bucket,attempt_id,occurred_at,api,team_id,user_id,key_id,public_model,http_status,duration_ms,
         finished,route_stats,attempt_stats) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb)
        ON CONFLICT (request_id,request_bucket) DO UPDATE SET
        attempt_id=CASE WHEN r.finished THEN r.attempt_id ELSE excluded.attempt_id END,
        occurred_at=CASE WHEN r.finished THEN r.occurred_at ELSE excluded.occurred_at END,
        api=CASE WHEN r.finished THEN r.api ELSE excluded.api END,
        team_id=CASE WHEN r.finished THEN r.team_id WHEN excluded.finished OR excluded.team_id<>'' THEN excluded.team_id ELSE r.team_id END,
        user_id=CASE WHEN r.finished THEN r.user_id ELSE excluded.user_id END,
        key_id=CASE WHEN r.finished THEN r.key_id ELSE excluded.key_id END,
        public_model=CASE WHEN r.finished THEN r.public_model ELSE excluded.public_model END,
        http_status=CASE WHEN r.finished THEN r.http_status ELSE excluded.http_status END,
        duration_ms=CASE WHEN r.finished THEN r.duration_ms ELSE excluded.duration_ms END,
        finished=r.finished OR excluded.finished,route_stats=excluded.route_stats || r.route_stats,
        attempt_stats=excluded.attempt_stats || r.attempt_stats,last_update_time=clock_timestamp()
        WHERE NOT r.deleted AND ((NOT r.finished AND excluded.finished)
          OR (excluded.route_stats || r.route_stats)<>r.route_stats OR (excluded.attempt_stats || r.attempt_stats)<>r.attempt_stats)""",batch)

    fun lockUsage(ids: Array<String>, days: Array<Long>): List<Pair<String, StoredUsage>> =
        db.query("""SELECT r.request_id,r.usage_attempts,r.usage_expected,r.usage_delivered_attempt,r.usage_tokens
            FROM unnest(?::text[],?::bigint[]) AS i(id,bucket) JOIN report_model_request r
              ON r.request_id=i.id AND r.request_bucket=i.bucket
            WHERE NOT r.deleted AND r.request_bucket BETWEEN ? AND ? ORDER BY r.request_id FOR UPDATE OF r""", { r,_ ->
            r.getString(1) to StoredUsage(mapper.readTree(r.getString(2)) as ObjectNode,r.getInt(3),r.getString(4),r.getLong(5))
        },ids,days,days.min(),days.max())

    fun updateUsage(changed: Map<String, StoredUsage>, windows: List<Long>) {
            db.update("""UPDATE report_model_request r SET usage_expected=i.expected,usage_delivered_attempt=i.delivered,
                usage_attempts=i.pieces::jsonb,usage_tokens=i.total,last_update_time=clock_timestamp()
                FROM unnest(?::text[],?::bigint[],?::integer[],?::text[],?::text[],?::bigint[]) i(id,bucket,expected,delivered,pieces,total)
                WHERE r.request_id=i.id AND r.request_bucket=i.bucket AND r.request_bucket BETWEEN ? AND ?""",
                changed.keys.toTypedArray(),windows.toTypedArray(),changed.values.map { it.expected }.toTypedArray(),
                changed.values.map { it.delivered }.toTypedArray(),changed.values.map { it.pieces.toString() }.toTypedArray(),
                changed.values.map { it.total }.toTypedArray(),windows.min(),windows.max())
    }
}
