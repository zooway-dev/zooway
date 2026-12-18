package org.zooway.control.observability.traffic

import org.zooway.control.billing.reports.historyWeeks
import org.zooway.control.config.DeploymentTime
import org.zooway.control.customerrate.RATE_CHAT_APIS
import org.zooway.control.customerrate.billingHasKeyCall
import org.zooway.control.customerrate.usageRateRows
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.missing
import org.zooway.control.observability.traffic.model.CustomerRatePoint
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
internal class CustomerRateHistoryQuery(private val db: JdbcTemplate) {
    private val sql = NamedParameterJdbcTemplate(db)

    fun oldest(now: Instant) = DeploymentTime.startOfDay(now, 2).epochSecond / 10

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun forKey(key: UUID, from: Instant?, to: Instant?, now: Instant = Instant.now()): Map<String,Any> {
        if (db.queryForObject("SELECT EXISTS(SELECT FROM account_api_key WHERE id=?)",Boolean::class.java,key) != true) missing()
        // The retained three local dates can span 73 hours when daylight saving ends.
        val (start,end) = HistoryWindow.require(from,to)
        if (listOf(start,end).any { it.nano != 0 || it.epochSecond % 10 != 0L } ||
            start.epochSecond/10 < oldest(now) || end.epochSecond/10 > now.epochSecond/10)
            throw ControlProblem(HttpStatus.BAD_REQUEST,"KEY_RATE_WINDOW_INVALID","from",
                "Use completed 10-second windows within today and the preceding two dates in ${DeploymentTime.zone.id}")
        return mapOf("keyId" to key, "from" to start, "to" to end, "timeZone" to DeploymentTime.zone.id, "stepSeconds" to 10,
            "points" to points(start.epochSecond/10,end.epochSecond/10,key))
    }

    /** Group each source before joining it. A retry or a native meter item cannot multiply a public HTTP request. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun points(first: Long, end: Long, key: UUID? = null, forScrape: Boolean = false): List<CustomerRatePoint> {
        if (first >= end) return emptyList()
        val window = HistoryWindow(Instant.ofEpochSecond(first*10),Instant.ofEpochSecond(end*10))
        val weeks = db.historyWeeks(window)
        val args = mapOf("first" to first,"end" to end,"lo" to window.fromSql, "hi" to window.toSql, "key" to key, "keyText" to key?.toString(), "scope" to "key/$key")
        val allocationScope = if (key == null) """CROSS JOIN LATERAL jsonb_each(e.quotas->'grants') s(scope,v)
            WHERE left(s.scope,4)='key/'""" else """CROSS JOIN LATERAL (SELECT CAST(:scope AS text) AS scope,e.quotas->'grants'->:scope AS v) s
            WHERE s.v IS NOT NULL"""
        val reportKey = if (key == null) "" else "AND r.key_id=:keyText"
        val archivedKeys = if (key == null) "jsonb_each(e.archived_calls) k(id,calls)"
            else "(SELECT CAST(:keyText AS text) AS id,e.archived_calls->:keyText AS calls) k"
        val billKey = if (key == null) "" else "AND b.key_id=:key"
        val groupBucket = if (forScrape) "w.period" else "f.bucket"
        val periods = if (forScrape) """CROSS JOIN LATERAL (SELECT CAST(:first AS bigint) AS period
            UNION ALL SELECT CAST(:end AS bigint)-1 WHERE f.bucket=CAST(:end AS bigint)-1) w""" else ""
        val roster = if (forScrape) """UNION ALL SELECT id::text,CAST(:end AS bigint)-1,0,0,0,0,NULL::numeric,NULL::numeric
            FROM account_api_key""" else ""
        return sql.query("""WITH allocations AS (
            SELECT substring(s.scope FROM 5) AS id,e.bucket,nullif((s.v->>'rpm')::bigint,-1) AS rpm,
                nullif((s.v->>'tpm')::bigint,-1) AS tpm FROM customer_rate_epoch e $allocationScope
                AND e.bucket>=:first AND e.bucket<:end AND NOT e.deleted),
            calls AS (SELECT r.key_id AS id,r.request_bucket AS bucket,count(*) AS calls,
                count(*) FILTER(WHERE r.http_status=429) AS denied,
                count(*) FILTER(WHERE r.http_status BETWEEN 200 AND 299 AND r.api IN $RATE_CHAT_APIS
                    AND r.usage_expected=-1 AND r.usage_attempts='{}'::jsonb AND NOT ${billingHasKeyCall("r.request_id","r.key_id")}) AS awaiting
                FROM report_model_request r
                WHERE r.request_bucket>=:first AND r.request_bucket<:end AND r.finished AND r.key_id<>'' AND NOT r.deleted $reportKey
                GROUP BY r.key_id,r.request_bucket
                UNION ALL SELECT k.id,e.bucket,count(*),count(*) FILTER(WHERE c.fact->>0='1'),
                    count(*) FILTER(WHERE c.fact->>0='2' AND NOT ${billingHasKeyCall("c.request","k.id")})
                FROM customer_rate_epoch e CROSS JOIN LATERAL $archivedKeys CROSS JOIN LATERAL jsonb_each(k.calls) c(request,fact)
                WHERE e.bucket>=:first AND e.bucket<:end AND e.archived_calls<>'{}' AND NOT e.deleted
                    AND NOT EXISTS (SELECT FROM report_model_request r WHERE r.request_bucket=e.bucket AND r.request_id=c.request
                        AND r.key_id=k.id AND r.finished AND NOT r.deleted) GROUP BY k.id,e.bucket),
            bills AS (SELECT b.key_id::text AS id,floor(extract(epoch FROM b.accepted_at)/10)::bigint AS bucket,
                b.ledger_week,b.request_id,b.outcome_fact,b.outcome_fingerprint,n.event_kind,n.payload,n.evidence_rank,n.conflict_payload
                FROM billing_request b LEFT JOIN billing_native_usage n ON n.billing_id=b.request_id AND NOT n.deleted
                WHERE b.ledger_week IN $weeks AND b.accepted_at>=:lo AND b.accepted_at<:hi AND b.key_id<>'00000000-0000-0000-0000-000000000000'
                AND NOT b.deleted $billKey),
            ${usageRateRows(reportKey)},
            metered AS (
                SELECT r.key_id AS id,r.bucket,
                    CASE WHEN r.usage_tokens>=0 THEN r.usage_tokens::numeric ELSE (SELECT coalesce(sum((n->>'totalTokens')::numeric),0)
                        FROM jsonb_each(r.usage_attempts) s(id,n) WHERE n->>'status'='consistent') END AS tokens,
                    CASE WHEN r.usage_tokens<0 THEN 1 ELSE 0 END AS pending FROM usage_rows r
                UNION ALL SELECT b.id,b.bucket,coalesce(a.tokens,0) AS tokens,
                    CASE WHEN octet_length(b.outcome_fingerprint)>0 AND NOT jsonb_exists(b.outcome_fact,'_conflict') AND ((a.known=a.n AND a.n>0 AND a.n=coalesce((b.outcome_fact->>'attemptCount')::int,1)) OR (b.outcome_fact->>'dispatched'='false' AND a.n=0))
                        THEN 0 ELSE 1 END AS pending
                FROM bills b CROSS JOIN LATERAL (SELECT count(*) AS n,count(*) FILTER(WHERE $knownAttempt) AS known,
                    sum(cache_hit::numeric+cache_miss+output_tokens) FILTER(WHERE $knownAttempt) AS tokens FROM billing_attempt
                    WHERE ledger_week IN $weeks AND ledger_week=b.ledger_week AND request_id=b.request_id AND NOT deleted) a
                WHERE b.event_kind IS NULL
                UNION ALL SELECT id,bucket,native.tokens,CASE WHEN native.tokens IS NULL THEN 1 ELSE 0 END
                FROM bills CROSS JOIN LATERAL (SELECT coalesce(payload->'usage'->'reported',payload->'usage') AS usage) meter
                CROSS JOIN LATERAL (SELECT CASE WHEN evidence_rank>=2 AND conflict_payload='{}'::jsonb THEN
                    coalesce($nativeTotal, $nativeInput + $nativeOutput, $nativePrompt + $nativeCompletion,
                        CASE WHEN payload->>'api'='openai-embeddings' THEN $nativePrompt END,
                        CASE WHEN payload->>'api'='ark-video' THEN $nativeCompletion END) END AS tokens) native
                WHERE event_kind IS NOT NULL AND (event_kind='realtime_response_usage' OR payload->>'api' IN ('ark-video','openai-embeddings')
                    OR jsonb_exists_any(meter.usage,ARRAY['total_tokens','input_tokens','output_tokens','prompt_tokens','completion_tokens']))),
            facts(id,bucket,calls,denied,tokens,pending,rpm,tpm) AS (
                SELECT id,bucket,0,0,0,0,rpm,tpm FROM allocations
                UNION ALL SELECT id,bucket,calls,denied,0,awaiting,NULL,NULL FROM calls
                UNION ALL SELECT id,bucket,0,0,coalesce(sum(tokens),0),sum(pending),NULL,NULL
                    FROM metered GROUP BY id,bucket $roster)
            SELECT f.id,$groupBucket AS period,sum(calls),sum(denied),sum(tokens),sum(pending),
                coalesce(sum(rpm),-1),coalesce(sum(tpm),-1),(extract(epoch FROM statement_timestamp())*1000000)::bigint
                FROM facts f $periods WHERE EXISTS(SELECT FROM account_api_key k WHERE k.id::text=f.id)
                GROUP BY f.id,period ORDER BY period,f.id""", args) { r,_ ->
            CustomerRatePoint(r.getString(1),Instant.ofEpochSecond(r.getLong(2)*10),r.getLong(3),r.getLong(4),
                r.getBigDecimal(5),r.getLong(6),r.getBigDecimal(7),r.getBigDecimal(8),r.getLong(9))
        }
    }

    /** A receipt can arrive days after admission. Its commit updates the original window in the export. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun exportWindows(oldest: Long, from: Long, end: Long, observedThrough: Instant = Instant.ofEpochSecond(end*10)): List<Long> {
        if (oldest >= end) return emptyList()
        val recentlyChanged = Instant.ofEpochSecond(maxOf(oldest,from-6)*10)
        return sql.queryForList("""SELECT bucket FROM customer_rate_epoch WHERE bucket>=:oldest AND bucket<:end AND NOT deleted
            AND (bucket>=:from OR (archived_calls<>'{}' AND last_update_time>=:changed AND last_update_time<:through))
            UNION SELECT request_bucket FROM report_model_request WHERE request_bucket>=:oldest AND request_bucket<:end
                AND finished AND key_id<>'' AND NOT deleted AND (request_bucket>=:from OR (last_update_time>=:changed AND last_update_time<:through))
            UNION SELECT bucket FROM customer_rate_dirty_bucket WHERE bucket>=:oldest AND bucket<:end AND NOT deleted
                AND (bucket>=:from OR revision>exported_revision)
            ORDER BY 1""",mapOf("from" to from,"end" to end,"oldest" to oldest,
                "changed" to java.sql.Timestamp.from(recentlyChanged),"through" to HistoryWindow.sqlBound(observedThrough)),Long::class.java).filterNotNull()
    }

    fun dirtyVersions(first: Long, end: Long): Map<Long, Long> = db.query("""SELECT bucket,revision FROM customer_rate_dirty_bucket
        WHERE bucket>=? AND bucket<? AND revision>exported_revision AND NOT deleted ORDER BY bucket""",
        { r,_ -> r.getLong(1) to r.getLong(2) },first,end).toMap()

    /** All registered Key IDs, including idle and revoked keys, belong to this private scrape target. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun prometheus(now: Instant = Instant.now()): String {
        val end = now.epochSecond/10
        val first = maxOf(oldest(now),end-6)
        val rows = points(first,end,forScrape=true).groupBy { it.windowStart.epochSecond / 10 }
        return buildString {
            fun gauge(name: String, period: String, samples: List<CustomerRatePoint>, value: (CustomerRatePoint) -> Number) {
                val metric = "zooway_customer_rate_${name}_last_$period"
                append("# TYPE ").append(metric).append(" gauge\n")
                for (row in samples) append(metric).append("{key_id=\"").append(row.keyId)
                    .append("\"} ").append(value(row)).append('\n')
            }
            for ((bucket,period) in listOf(first to "minute",end-1 to "10_seconds")) {
                val samples = rows[bucket].orEmpty()
                gauge("requests",period,samples) { it.requests }
                gauge("http_429",period,samples) { it.responses429 }
                gauge("known_tokens",period,samples) { it.knownTokens }
                gauge("pending_token_items",period,samples) { it.pendingTokenItems }
                gauge("allocated_requests",period,samples) { it.allocatedRequests }
                gauge("allocated_tokens",period,samples) { it.allocatedTokens }
            }
        }
    }

    private companion object {
        const val knownAttempt = "usage_status='consistent' AND cache_hit>=0 AND cache_miss>=0 AND output_tokens>=0"
        // Native payloads can come from compatible providers with malformed fields. Only nonnegative integral numbers count.
        private fun quantity(name: String): String {
            val value = "(meter.usage->'$name')"
            return """(CASE WHEN jsonb_typeof($value)='number' THEN CASE WHEN $value::numeric BETWEEN 0 AND 9223372036854775807
                AND trunc($value::numeric)=$value::numeric THEN $value::numeric END END)"""
        }
        val nativeTotal = quantity("total_tokens")
        val nativeInput = quantity("input_tokens")
        val nativeOutput = quantity("output_tokens")
        val nativePrompt = quantity("prompt_tokens")
        val nativeCompletion = quantity("completion_tokens")
    }
}
