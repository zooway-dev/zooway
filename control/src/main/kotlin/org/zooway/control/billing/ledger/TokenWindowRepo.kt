package org.zooway.control.billing.ledger

import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.conflict
import java.time.LocalDate
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

/** Admission has already succeeded on the Gateway. Persist only the evidence needed for async usage reconciliation. */
internal fun JdbcTemplate.recordRateTokens(key: UUID, request: WalletReservation.Request) {
    val estimate = request.rateEstimate() ?: return
    require(estimate >= 0)
    val id = request.requestId()
    // A queued video ID dates the enqueue, potentially days before admission.
    val idTime = if (request.api() == "ark-video") null else GatewayRequestId.createdAt(id)
    var day = (idTime ?: request.acceptedAt())?.atZone(DeploymentTime.zone)?.toLocalDate() ?: conflict("Missing TPM admission time")
    if (idTime == null) {
        // The primary key includes the day. Two Controls could otherwise reserve one ID twice
        // across midnight. Serialize just this ID until the reservation transaction commits.
        query("SELECT pg_advisory_xact_lock('customer_rate_token_window'::regclass::oid::int,hashtext(?))",
            { _, _ -> Unit }, id)
        day = query("SELECT admission_day FROM customer_rate_token_window WHERE request_id=?",
            { row, _ -> row.getObject(1,LocalDate::class.java) },id).singleOrNull() ?: day
    }
    val inserted = update("""INSERT INTO customer_rate_token_window(request_id,admission_day,key_id,estimated)
        SELECT ?,?,?,? WHERE ?::date BETWEEN (statement_timestamp() AT TIME ZONE ?)::date-1 AND (statement_timestamp() AT TIME ZONE ?)::date+1
        ON CONFLICT(request_id,admission_day) DO NOTHING""",id,day,key,estimate,day,DeploymentTime.postgresZone,DeploymentTime.postgresZone)
    if (inserted == 0 && queryForObject("""SELECT EXISTS(SELECT FROM customer_rate_token_window
        WHERE request_id=? AND admission_day=? AND key_id=? AND estimated=? AND NOT deleted)""",
            Boolean::class.java,id,day,key,estimate) != true) conflict("Expired or different TPM reservation")
}

/** Round IDs have no date. Take the same advisory locks as single admissions before choosing
 * each round's original day, so overlapping WebSocket callbacks on two Controls agree at midnight. */
internal fun JdbcTemplate.recordRealtimeRateRounds(session: RealtimeFunding, rounds: IntRange) {
    val ids = rounds.map(session::holdId).toTypedArray()
    val estimate = RealtimeFunding.MAX_INPUT + RealtimeFunding.MAX_OUTPUT
    val day = session.startedAt().atZone(DeploymentTime.zone).toLocalDate()
    query("""SELECT pg_advisory_xact_lock('customer_rate_token_window'::regclass::oid::int,h)
        FROM (SELECT DISTINCT hashtext(id) h FROM unnest(?::text[]) i(id) ORDER BY h) ordered""",{ _,_ -> Unit },ids)
    update("""INSERT INTO customer_rate_token_window(request_id,admission_day,key_id,estimated)
        SELECT i.id,?::date,?,? FROM unnest(?::text[]) i(id)
        LEFT JOIN customer_rate_token_window w ON w.request_id=i.id
        WHERE w.request_id IS NULL AND ?::date BETWEEN (statement_timestamp() AT TIME ZONE ?)::date-1
            AND (statement_timestamp() AT TIME ZONE ?)::date+1 ORDER BY i.id ON CONFLICT DO NOTHING""",
        day,session.key(),estimate,ids,day,DeploymentTime.postgresZone,DeploymentTime.postgresZone)
    val count = queryForObject("""SELECT count(*) FROM customer_rate_token_window WHERE request_id=ANY(?::text[])
        AND key_id=? AND estimated=? AND NOT deleted""",Int::class.java,ids,session.key(),estimate)
    if (count != ids.size) conflict("Expired or different TPM reservation")
}

internal fun JdbcTemplate.reconcileChatTokens(id: String) {
    val week = query("SELECT ledger_week FROM billing_request WHERE request_id=? AND NOT deleted",{ r,_ -> r.getObject(1,LocalDate::class.java) },id).singleOrNull() ?: return
    reconcileChatTokens(setOf(id), mapOf(id to OpenChatRow(week,java.time.Instant.EPOCH)))
}

internal fun JdbcTemplate.reconcileChatTokens(ids: Set<String>, opened: Map<String,OpenChatRow>) {
    if (ids.isEmpty()) return
    // A request with no TPM admission row needs no aggregate over billing_attempt, including for retired Keys.
    val demand = queryForList("""SELECT DISTINCT request_id FROM customer_rate_token_window
        WHERE request_id=ANY(?::text[]) AND NOT deleted""",String::class.java,ids.toTypedArray()).filterNotNull()
    if (demand.isEmpty()) return
    for ((week,group) in demand.groupBy { opened.getValue(it).week }) update("""WITH result AS (
        SELECT r.request_id,coalesce(CASE WHEN octet_length(r.outcome_fingerprint)>0 AND NOT jsonb_exists(r.outcome_fact,'_conflict') THEN
            CASE WHEN r.outcome_fact->>'dispatched'='false' AND a.n=0 THEN 0
            WHEN a.n=coalesce((r.outcome_fact->>'attemptCount')::int,1) AND a.complete THEN a.tokens END END,-1) AS tokens
        FROM billing_request r CROSS JOIN LATERAL (
            SELECT count(*) AS n,bool_and(usage_status='consistent' AND cache_hit>=0 AND cache_miss>=0 AND output_tokens>=0) AS complete,
                sum(nullif(cache_hit,-1)::numeric+nullif(cache_miss,-1)+nullif(output_tokens,-1)) AS tokens
            FROM billing_attempt WHERE request_id=r.request_id AND ledger_week=r.ledger_week AND NOT deleted
        ) a WHERE r.ledger_week=? AND r.request_id=ANY(?::text[]) AND NOT r.deleted)
        UPDATE customer_rate_token_window w SET last_update_time=clock_timestamp(),actual=result.tokens FROM result
        WHERE w.request_id=result.request_id AND NOT w.deleted AND w.actual IS DISTINCT FROM result.tokens""",week,group.toTypedArray())
}

internal fun JdbcTemplate.attachRateSession(session: RealtimeFunding): Int =
    update("""UPDATE customer_rate_token_window SET
        rate_session=jsonb_build_object('request',?::text,'boot',?::text,'team',?::text,'model',?::text,'endpoint',?::text),
        last_update_time=clock_timestamp() WHERE request_id=? AND key_id=? AND NOT deleted AND
        (rate_session='{}' OR rate_session=jsonb_build_object('request',?::text,'boot',?::text,'team',?::text,'model',?::text,'endpoint',?::text))""",
        session.requestId(),session.rateBoot(),session.team(),session.model(),session.endpoint(),session.holdId(1),session.key(),
        session.requestId(),session.rateBoot(),session.team(),session.model(),session.endpoint())

internal fun JdbcTemplate.releaseUnusedRateRound(s: RealtimeFunding, id: String) {
    update("""UPDATE customer_rate_token_window w SET actual=0,last_update_time=clock_timestamp()
        WHERE w.request_id=? AND w.key_id=? AND w.actual=-1 AND NOT w.deleted AND EXISTS(
        SELECT FROM customer_rate_token_window f WHERE f.request_id=? AND f.key_id=w.key_id
        AND f.rate_session->>'request'=? AND f.rate_session->>'team'=? AND NOT f.deleted)""",
        id,s.key(),s.holdId(1),s.requestId(),s.team().toString())
}

internal fun JdbcTemplate.updateReportedTokens(actual: Map<String, Long>) {
    // The original admission row also identifies TPM-limited calls after a Key's limit changes.
    update("""UPDATE customer_rate_token_window w SET actual=i.tokens,last_update_time=clock_timestamp()
        FROM unnest(?::text[],?::bigint[]) i(id,tokens) WHERE w.request_id=i.id AND w.actual<>i.tokens AND NOT w.deleted""",
        actual.keys.toTypedArray(),actual.values.toTypedArray())
}

internal fun JdbcTemplate.updateNativeTokens(request: String, actual: Long) {
    update("UPDATE customer_rate_token_window SET last_update_time=clock_timestamp(), actual=? WHERE request_id=? AND actual IS DISTINCT FROM ?",
        actual, request, actual)
}

// Part of releaseWalletHolds' single writable CTE. Only the locked holds actually released
// by that statement may cancel a pending estimate, and only if no round was dispatched.
internal const val RELEASE_UNDISPATCHED_TOKENS = """
        UPDATE customer_rate_token_window w SET actual=0,last_update_time=clock_timestamp()
        FROM released r WHERE w.request_id=r.request_id AND w.actual=-1 AND r.reason IN ('not_dispatched','unused_vad_slot')"""

@Repository
internal class TokenWindowRepo(private val db: JdbcTemplate) {
    fun recordRateTokens(key: UUID, request: WalletReservation.Request) = db.recordRateTokens(key, request)
    fun updateNativeTokens(request: String, actual: Long) = db.updateNativeTokens(request, actual)
    fun reconcileChatTokens(id: String) = db.reconcileChatTokens(id)
    fun reconcileChatTokens(ids: Set<String>, opened: Map<String, OpenChatRow>) = db.reconcileChatTokens(ids, opened)
    fun recordRealtimeRateRounds(session: RealtimeFunding, rounds: IntRange) = db.recordRealtimeRateRounds(session, rounds)
    fun attachRateSession(session: RealtimeFunding) = db.attachRateSession(session)
    fun releaseUnusedRateRound(s: RealtimeFunding, id: String) = db.releaseUnusedRateRound(s, id)

    fun applyUsage(windows: Collection<Long>, actual: Map<String, Long>) {
        if (windows.isNotEmpty()) db.dirtyRateBuckets(windows)
        if (actual.isNotEmpty()) db.updateReportedTokens(actual)
    }
}
