package org.zooway.control.customerrate

import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.observability.GatewayRequestId
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class TokenWindowQuery(private val db: JdbcTemplate) {
    fun actual(ids: List<String>): Map<String, Long> {
        val received = db.rateTokenReceipts(ids)
        val buckets = ids.mapNotNull { GatewayRequestId.createdAt(it)?.epochSecond?.div(10) }.distinct()
        if (buckets.isNotEmpty()) db.query("""SELECT request_id,usage_tokens FROM report_model_request
            WHERE request_bucket=ANY(?::bigint[]) AND request_id=ANY(?::text[]) AND (usage_expected<>-1 OR usage_attempts<>'{}') AND NOT deleted""",
            { r,_ -> r.getString(1) to r.getLong(2) },buckets.toTypedArray(),ids.toTypedArray()).forEach { (id,n) -> received[id] = n }
        val possibleFiles = ids.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
        if (possibleFiles.isNotEmpty()) {
            db.batchTokenUsage(possibleFiles).forEach { (id, actual) -> received[id] = actual }
        }
        return received
    }
}

internal fun JdbcTemplate.rateTokenReceipts(ids: List<String>): MutableMap<String, Long> =
    query("SELECT request_id,actual FROM customer_rate_token_window WHERE request_id=ANY(?::text[]) AND NOT deleted",
        { r,_ -> r.getString(1) to r.getLong(2) },ids.toTypedArray()).toMap().toMutableMap()

// Read the session owner and its recent callback address in one snapshot.
internal fun JdbcTemplate.meteredSessionBinding(s: RealtimeFunding): Pair<String, String?>? =
    query("""SELECT f.rate_session->>'boot',n.callback_url FROM customer_rate_token_window f
        LEFT JOIN LATERAL (SELECT callback_url FROM customer_rate_node WHERE boot_id::text=f.rate_session->>'boot'
            AND NOT deleted AND last_update_time>=now()-interval '24 hours' ORDER BY heartbeat_day DESC LIMIT 1) n ON true
        WHERE f.request_id=? AND f.key_id=? AND f.rate_session->>'request'=? AND f.rate_session->>'team'=?
            AND f.rate_session->>'model'=? AND f.rate_session->>'endpoint'=? AND NOT f.deleted
            AND f.create_time>clock_timestamp()-interval '305 seconds'""",
        {r,_ -> r.getString(1) to r.getString(2)},s.holdId(1),s.key(),s.requestId(),s.team().toString(),s.model(),s.endpoint()).singleOrNull()
