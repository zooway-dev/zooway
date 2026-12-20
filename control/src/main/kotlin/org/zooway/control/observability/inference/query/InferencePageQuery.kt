package org.zooway.control.observability.inference.query

import org.zooway.common.i18n.uiText
import org.zooway.common.catalog.InferenceApi
import org.zooway.common.media.MediaApi
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.accounts.auth.PORTAL_MEMBERS
import org.zooway.control.http.missing
import org.zooway.control.observability.InferenceLocalRead
import org.zooway.control.observability.InferenceReadBudget
import org.zooway.control.observability.inference.model.INFERENCE_READ_BATCH
import org.zooway.control.observability.inference.model.LEGACY_SEARCH_EVENTS
import org.zooway.control.observability.inference.model.MAX_SEARCH_REQUESTS
import org.zooway.control.observability.inference.model.PortalDelivery
import org.zooway.control.observability.inference.model.inferenceStorageMinute
import org.zooway.control.observability.inference.model.searchTooBroad
import org.zooway.control.observability.store.requestHistoryDays
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.PreparedStatementCallback
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.node.ObjectNode

internal data class RequestPage(val items: List<Map<String, Any?>>, val total: Long, val page: Int, val size: Int,
                               val events: List<ObjectNode>? = null,
                               @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                               val code: String? = null,
                               @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                               val detail: String? = null)
private const val FIELDS = """r.request_id AS "requestId",r.occurred_at AS "timestamp",r.api,
            r.public_model AS "publicModel",r.http_status AS "httpStatus",r.duration_ms AS "durationMs",r.usage_tokens AS "usageTokens",
            (r.usage_tokens<0 AND r.usage_expected=-1 AND r.usage_attempts='{}'::jsonb) AS lookup_usage """
private val nativeApis = InferenceApi.IDS + MediaApi.entries.map { it.id }

@Repository
internal class InferencePageQuery(private val db: JdbcTemplate, tx: TransactionTemplate) : InferenceLocalRead {
    private val sql = NamedParameterJdbcTemplate(db)
    private val read = TransactionTemplate(requireNotNull(tx.transactionManager)).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        timeout = 5
    }

    private val committed = TransactionTemplate(requireNotNull(read.transactionManager),read).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    override fun <T : Any> committedRead(read: () -> T) = page(committed,null,read)

    fun historyDays(first: Instant, to: Instant, args: MutableMap<String,Any>) =
        InferenceReadBudget.local { requestHistoryDays(db, first, to, args) }

    fun referencedBodies(scope: String, params: Map<String,Any>, hasArchive: Boolean, matches: MutableSet<String>, word: String,
                         restored: (ByteArray, String, ByteArray, String) -> Boolean) = committedRead {
        sql.scanReferences(scope, params, hasArchive, matches, word, restored)
    }

    fun eligibleReferences(scope: String, args: Map<String, Any>, ids: Array<String>): Set<String?> =
        InferenceReadBudget.local { sql.queryForList("SELECT r.request_id FROM report_model_request r WHERE $scope AND r.request_id=ANY(CAST(:refs AS text[]))",
            args + ("refs" to ids), String::class.java).toSet() }

    fun requirePortalAccess(team: UUID, user: UUID) {
        val visible = InferenceReadBudget.local { db.queryForObject("""SELECT EXISTS(SELECT FROM $PORTAL_MEMBERS m JOIN account_user u ON m.user_id=u.id
            JOIN account_team t ON t.id=m.team_id WHERE m.team_id=? AND m.user_id=? AND NOT m.deleted
            AND NOT t.deleted AND u.status='active' AND NOT u.deleted AND u.show_inference_logs)""", Boolean::class.java, team, user) == true }
        if (visible != true) missing()
    }

    fun finalAttempt(team: UUID, user: UUID, request: String, captureEnabled: Boolean, oldest: Timestamp): Pair<PortalDelivery, Boolean> {
        val bucket = GatewayRequestId.createdAt(request)?.let { it.epochSecond/10 }
        val params = mutableListOf<Any>(Timestamp.from(inferenceStorageMinute(oldest.toInstant())),oldest,request,team.toString(),user.toString(),oldest)
        if (bucket != null) params.add(bucket)
        return db.query("""SELECT r.attempt_id,r.public_model,
        ($captureEnabled AND EXISTS (SELECT FROM report_inference_frame p WHERE p.request_id=r.request_id AND p.piece=0
            AND NOT p.deleted AND p.storage_at>=? AND p.occurred_at>=?)),r.api
        FROM report_model_request r WHERE r.request_id=? AND r.team_id=? AND r.user_id=? AND r.key_id<>'' AND r.finished AND NOT r.deleted AND r.occurred_at>=?
        ${if (bucket != null) "AND r.request_bucket=?" else ""}""",
            { row, _ -> PortalDelivery(row.getString(1),row.getString(2),row.getString(4)) to row.getBoolean(3) },*params.toTypedArray()).singleOrNull() ?: missing()
    }

    private fun applyRemainingTimeout() {
        val millis = InferenceReadBudget.remaining(Duration.ofSeconds(5)).toMillis().coerceAtLeast(1)
        db.queryForObject("SELECT set_config('statement_timeout',?,true)",String::class.java,"${millis}ms")
    }

    private fun <T : Any> page(template: TransactionTemplate, verify: (() -> Unit)?, work: () -> T): T = requireNotNull(template.execute {
        applyRemainingTimeout()
        if (verify != null) {
            verify()
            applyRemainingTimeout()
        }
        work()
    })

    private fun order(rank: String?) =
        (rank?.let { "$it DESC NULLS LAST," } ?: "") + "r.occurred_at DESC,r.request_id DESC"

    fun keywordCandidates(predicates: List<String>, args: Map<String,Any>): List<String> = committedRead {
        sql.query("""SELECT r.request_id FROM report_model_request r
            WHERE ${predicates.joinToString(" AND ")} LIMIT ${MAX_SEARCH_REQUESTS+1}""",args) { row,_ -> row.getString(1) }
    }

    fun finishedTraces(ids: List<String>, cutoff: Instant): List<String> = committedRead {
        db.queryForList("""SELECT payload FROM report_trace_event WHERE request_id=ANY(?::text[])
            AND event_day>=? AND occurred_at>=? AND service='gateway' AND event_name='gateway_request_finished'
            AND NOT deleted LIMIT ?""", String::class.java, ids.toTypedArray(),
            cutoff.atZone(ZoneOffset.UTC).toLocalDate(), Timestamp.from(cutoff), ids.size).filterNotNull()
    }

    fun local(number: Int, size: Int, args: Map<String,Any>, filters: List<String>, rank: String?,
              verify: () -> Unit): RequestPage = page(read,verify) {
        val where = filters.joinToString(" AND ")
        val total = requireNotNull(sql.queryForObject("SELECT count(*) FROM report_model_request r WHERE $where",args,Long::class.java))
        applyRemainingTimeout()
        val rows = sql.queryForList("SELECT $FIELDS FROM report_model_request r WHERE $where ORDER BY ${order(rank)} LIMIT :size OFFSET :offset",args)
        RequestPage(withLedgerUsage(rows),total,number,size)
    }

    /** Only final, authorized page rows reach the ledger. A partial or conflicting usage-only receipt stays unknown. */
    fun withLedgerUsage(rows: List<Map<String,Any?>>): List<Map<String,Any?>> {
        val (native, chat) = rows.filter { it["lookup_usage"] == true }.partition { (it.getValue("api") as String) in nativeApis }
        val totals = mutableMapOf<String,Long>()
        if (chat.isNotEmpty()) {
            applyRemainingTimeout()
            chatTotals(chat.map { it.getValue("requestId") as String }.toTypedArray(), totals)
        }
        if (native.isNotEmpty()) {
            applyRemainingTimeout()
            nativeTotals(native.map { it.getValue("requestId") as String }.toTypedArray(), totals)
        }
        return rows.map { row ->
            val clean = row - "lookup_usage"
            val total = totals[row.getValue("requestId") as String]
            if (total == null) clean else clean + ("usageTokens" to total)
        }
    }

    private fun chatTotals(ids: Array<String>, totals: MutableMap<String,Long>) {
        // Same evidence as TPM reconciliation: include every supplier attempt, counting each input token once.
        // A compacted successful outcome retains its fingerprint and represents exactly one delivered attempt.
        db.query("""WITH wanted AS (SELECT id, coalesce(billing_uuid_week(id),
                    (SELECT ledger_week FROM billing_reference_week WHERE kind='request' AND reference=id AND NOT deleted)) AS week
                FROM unnest(?::text[]) AS page(id))
            SELECT b.request_id, CASE WHEN b.outcome_fact->>'dispatched'='false' THEN CASE WHEN a.n=0 AND b.delivered_attempt_id='' THEN 0 END
                WHEN a.complete AND (b.delivered_attempt_id='' OR a.has_delivered)
                    AND (b.outcome_fact->'attemptCount'=to_jsonb(a.n) OR
                        (b.outcome_fact='{}'::jsonb AND b.sale_amount>=0 AND a.n=1))
                    AND a.tokens<=9223372036854775807 THEN a.tokens::bigint END AS tokens
            FROM wanted JOIN billing_request b ON b.ledger_week=wanted.week AND b.request_id=wanted.id
            CROSS JOIN LATERAL (SELECT count(*) AS n,
                bool_and(usage_status='consistent' AND purchase_status<>'conflicting_records'
                    AND cache_hit>=0 AND cache_miss>=0 AND output_tokens>=0) AS complete,
                bool_or(attempt_id=b.delivered_attempt_id) AS has_delivered,
                sum(cache_hit::numeric+cache_miss+output_tokens) AS tokens
                FROM billing_attempt WHERE ledger_week=b.ledger_week AND request_id=b.request_id AND NOT deleted) a
            WHERE NOT b.deleted AND octet_length(b.outcome_fingerprint)>0 AND b.sale_status NOT IN ('conflicting_records','wallet_dispatch_conflict')
                AND NOT jsonb_exists(b.outcome_fact,'_conflict')""", RowCallbackHandler { row ->
            row.getObject("tokens", Long::class.javaObjectType)?.let { totals[row.getString("request_id")] = it }
        }, ids)
    }

    private fun nativeTotals(ids: Array<String>, totals: MutableMap<String,Long>) {
        // These native endpoints represent one supplier operation per HTTP create. A realtime session can
        // have any number of later turn receipts and has no full-mode session-wide final token count.
        db.query("""WITH items AS (SELECT n.*,count(*) OVER (PARTITION BY n.request_id) AS item_count
                FROM billing_native_usage n WHERE n.request_id=ANY(?::text[]) AND NOT n.deleted)
            SELECT request_id,payload->>'api' AS api, u->'total_tokens' AS total, u->'input_tokens' AS input,
                u->'prompt_tokens' AS prompt,u->'output_tokens' AS output,u->'completion_tokens' AS completion,
                u#>'{input_token_details,cached_tokens}' AS input_cache,u#>'{prompt_tokens_details,cached_tokens}' AS prompt_cache
            FROM items CROSS JOIN LATERAL (SELECT coalesce(payload#>'{usage,reported}',payload->'usage') AS u) meter
            WHERE item_count=1 AND evidence_rank=2 AND conflict_payload='{}'::jsonb AND payload->'usageFinal'='true'::jsonb
                AND event_kind IN ('inference_upstream_result','media_upstream_result')
                AND origin->>'requestId'=request_id""", RowCallbackHandler { row ->
            nativeTotal(row)?.let { totals[row.getString("request_id")] = it }
        }, ids)
    }

    private fun nativeTotal(row: ResultSet): Long? {
        // Read JSON scalar text so a missing field and a malformed/quoted counter cannot both become zero.
        fun count(name: String): Long? {
            val raw = row.getString(name)?.takeUnless { it == "null" } ?: return null
            return raw.toLongOrNull()?.takeIf { it >= 0 } ?: -1L
        }
        fun aliases(first: String, second: String): Long? {
            val a = count(first)
            val b = count(second)
            return if (a != null && b != null && a != b) -1L else a ?: b
        }
        val total = count("total")
        val reads = aliases("input","prompt")
        val writes = aliases("output","completion")
        val cache = aliases("input_cache","prompt_cache")
        if (listOfNotNull(total,reads,writes,cache).any { it < 0 }) return null
        if (cache != null && cache > (reads ?: total ?: Long.MAX_VALUE)) return null
        if (total != null && ((reads ?: 0) > total || (writes ?: 0) > total)) return null
        val derived = when {
            reads != null && writes != null -> if (reads <= Long.MAX_VALUE - writes) reads + writes else return null
            row.getString("api") == InferenceApi.EMBEDDINGS.id -> reads
            row.getString("api") == MediaApi.ARK_VIDEO.id -> writes
            else -> null
        }
        if (total != null && derived != null && total != derived) return null
        return total ?: derived
    }

    fun batch(args: Map<String,Any>, filters: List<String>, rank: String?, local: String, last: Map<String,Any?>?,
              verify: () -> Unit): List<Map<String,Any?>> = page(committed,verify) {
        // Both tuple comparison and ordering use the same NULLS LAST sentinel for nullable TTFT.
        val score = rank?.let { "coalesce(($it), '-9223372036854775808'::bigint)" }
        val params = args.toMutableMap()
        var where = filters.joinToString(" AND ")
        if (last != null) {
            params["lastTime"] = requireNotNull(last["timestamp"])
            params["lastId"] = requireNotNull(last["requestId"])
            if (score != null) params["lastRank"] = requireNotNull(last["page_rank"])
            val left = score?.let { "$it," }.orEmpty()
            val right = if (score == null) "" else ":lastRank,"
            where += " AND (${left}r.occurred_at,r.request_id) < (${right}:lastTime,:lastId)"
        }
        sql.queryForList("""SELECT $FIELDS,$local AS present,${score ?: "0"} AS page_rank FROM report_model_request r
            WHERE $where ORDER BY ${order(score)} LIMIT $INFERENCE_READ_BATCH""",params)
    }
}

/** Only local bytes are restored inside the JDBC cursor. Return unresolved identities for a later ES scan. */
private fun NamedParameterJdbcTemplate.scanReferences(
    scope: String, params: Map<String,Any>, hasArchive: Boolean, matches: MutableSet<String>, word: String,
    restored: (ByteArray, String, ByteArray, String) -> Boolean,
): Set<Pair<String,String>> {
    val refs = linkedSetOf<Pair<String,String>>()
    val query = """WITH candidates AS (
        SELECT r.request_id, d.attempt_id FROM report_model_request r JOIN report_inference_piece d ON d.request_id=r.request_id
        WHERE $scope AND NOT d.deleted AND d.event_name='send_to_provider_delta' AND d.event_index=0 AND d.piece=0
          AND d.occurred_at>=:bodySince AND d.occurred_at<:to)
        SELECT c.request_id,c.attempt_id,d.raw,d.complete,s.attempt_id,s.raw,s.complete,s.in_range
        FROM candidates c CROSS JOIN LATERAL (
            SELECT string_agg(body,''::bytea ORDER BY piece) AS raw,
                   bool_and(elastic_id='') AND min(piece)=0 AND max(piece)+1=count(*) AND bool_or(complete) AS complete
            FROM report_inference_piece WHERE request_id=c.request_id AND attempt_id=c.attempt_id AND NOT deleted
              AND event_name='send_to_provider_delta' AND event_index=0 AND occurred_at>=:bodySince AND occurred_at<:to) d
        LEFT JOIN LATERAL (
            SELECT attempt_id,string_agg(body,''::bytea ORDER BY piece) AS raw,
                   bool_and(elastic_id='') AND min(piece)=0 AND max(piece)+1=count(*) AND bool_or(complete) AS complete,
                   min(occurred_at)>=:bodySince AS in_range
            FROM report_inference_piece WHERE request_id=c.request_id AND NOT deleted AND event_name='chat_requesting'
              AND event_index=0 AND occurred_at>=:sourceSince AND occurred_at<:to GROUP BY attempt_id) s ON true"""
    execute(query, params, PreparedStatementCallback { statement ->
        // The PostgreSQL driver uses its server-side cursor only inside a transaction. No request-sized N+1 round trips.
        statement.fetchSize = 4
        statement.executeQuery().use { rows ->
            while (rows.next()) {
                val request = rows.getString(1)
                if (request in matches) continue
                if (!rows.getBoolean(4) || !rows.getBoolean(7)) {
                    if (hasArchive) refs += request to rows.getString(2)
                    if (refs.size > LEGACY_SEARCH_EVENTS) searchTooBroad(uiText("inference.references"))
                    continue
                }
                val source = rows.getBytes(6)
                // The normal PG body predicate already finds these requests within this same time window.
                if (rows.getBoolean(8) && word in source.toString(Charsets.UTF_8)) continue
                if (restored(rows.getBytes(3),rows.getString(5),source,word)) {
                    matches += request
                    if (matches.size > MAX_SEARCH_REQUESTS) searchTooBroad(uiText("inference.outbound", MAX_SEARCH_REQUESTS))
                }
            }
        }
    })
    return refs
}
